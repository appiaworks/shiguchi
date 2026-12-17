package dev.appiaworks.protobuf.extras;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import dev.appiaworks.protobuf.extras.serde.JsonWireTranscoder;
import dev.appiaworks.protobuf.extras.serde.ProtoJsonMapping;
import dev.appiaworks.protobuf.extras.serde.WireJsonTranscoder;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A schema reload builds new descriptor instances; the caches keyed by the old ones must not keep
 * them for the life of the process.
 */
class DescriptorReleaseTest {

    @Test
    @DisplayName("GIVEN a descriptor no cache saw WHEN it is dropped SHOULD be collected (control)")
    void givenNoCache_whenDescriptorDropped_shouldBeCollected() {
        assertThat(released(descriptor -> {})).isTrue();
    }

    @Test
    @DisplayName("GIVEN a long-lived response transcoder WHEN a schema is replaced SHOULD release the old descriptors")
    void givenWireJsonTranscoder_whenSchemaReplaced_shouldReleaseDescriptors() {
        WireJsonTranscoder transcoder = new WireJsonTranscoder();

        assertThat(released(d -> assertThat(transcoder.programFor(d)).isNotNull()))
                .isTrue();
    }

    @Test
    @DisplayName("GIVEN a long-lived request transcoder WHEN a schema is replaced SHOULD release the old descriptors")
    void givenJsonWireTranscoder_whenSchemaReplaced_shouldReleaseDescriptors() {
        JsonWireTranscoder transcoder = new JsonWireTranscoder();

        assertThat(released(d -> assertThat(transcoder.programFor(d)).isNotNull()))
                .isTrue();
    }

    @Test
    @DisplayName("GIVEN a long-lived ProtoJson WHEN a schema is replaced SHOULD release the old descriptors")
    void givenProtoJson_whenSchemaReplaced_shouldReleaseDescriptors() {
        ProtoJson json = ProtoJson.builder().build();
        Assumptions.assumeTrue(json.usesCompiledSerializers(), "generated serializers need Java 25+");

        assertThat(released(d -> json.print(DynamicMessage.getDefaultInstance(d))))
                .isTrue();
    }

    @Test
    @DisplayName("GIVEN the process-wide mapping caches WHEN a schema is replaced SHOULD release the old descriptors")
    void givenMappingCaches_whenSchemaReplaced_shouldReleaseDescriptors() {
        ProtoJsonMapping.install(new ProtoJsonMapping(false, false, false, false, false, null, false, false, true));
        try {
            assertThat(released(ProtoJsonMapping::needsGatewaySerde)).isTrue();
        } finally {
            ProtoJsonMapping.install(ProtoJsonMapping.DEFAULTS);
        }
    }

    /** Whether a freshly built schema is collectable after {@code use} has seen it. */
    private static boolean released(Consumer<Descriptor> use) {
        WeakReference<Descriptor> old = useFreshSchema(use);
        // Soft references are all cleared before an OutOfMemoryError; a strong cache survives it.
        exhaustHeap();
        for (int i = 0; i < 100 && old.get() != null; i++) {
            System.gc();
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        return old.get() == null;
    }

    /** In its own frame, so no local keeps the descriptor alive. */
    private static WeakReference<Descriptor> useFreshSchema(Consumer<Descriptor> use) {
        Descriptor descriptor = schema().findMessageTypeByName("Order");
        use.accept(descriptor);
        return new WeakReference<>(descriptor);
    }

    private static void exhaustHeap() {
        List<long[]> hog = new ArrayList<>();
        try {
            while (true) hog.add(new long[1 << 20]);
        } catch (OutOfMemoryError expected) {
            hog.clear();
        }
    }

    private static FileDescriptor schema() {
        DescriptorProto line = DescriptorProto.newBuilder()
                .setName("Line")
                .addField(field("sku", 1, FieldDescriptorProto.Type.TYPE_STRING))
                .build();
        DescriptorProto order = DescriptorProto.newBuilder()
                .setName("Order")
                .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_INT64))
                .addField(field("lines", 2, FieldDescriptorProto.Type.TYPE_MESSAGE).toBuilder()
                        .setTypeName(".release.Line")
                        .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED))
                .build();
        try {
            return FileDescriptor.buildFrom(
                    FileDescriptorProto.newBuilder()
                            .setName("release.proto")
                            .setPackage("release")
                            .setSyntax("proto3")
                            .addMessageType(line)
                            .addMessageType(order)
                            .build(),
                    new FileDescriptor[0]);
        } catch (com.google.protobuf.Descriptors.DescriptorValidationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static FieldDescriptorProto field(String name, int number, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .build();
    }
}
