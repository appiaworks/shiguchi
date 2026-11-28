package dev.appiaworks.shiguchi.cache.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.SourceCodeInfo;
import com.google.protobuf.Descriptors.DescriptorValidationException;
import com.google.protobuf.Descriptors.FileDescriptor;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SchemaFingerprint")
class SchemaFingerprintTest {

    private static FieldDescriptorProto field(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .build();
    }

    private static FileDescriptor file(FileDescriptorProto proto) throws DescriptorValidationException {
        return FileDescriptor.buildFrom(proto, new FileDescriptor[0]);
    }

    private static FileDescriptorProto.Builder book() {
        return FileDescriptorProto.newBuilder()
                .setName("book.proto")
                .setPackage("demo")
                .setSyntax("proto3")
                .addMessageType(DescriptorProto.newBuilder().setName("Book").addField(field("title", 1)));
    }

    @Test
    @DisplayName("GIVEN a comment-only proto change WHEN fingerprinted SHOULD not change")
    void GIVEN_a_comment_only_proto_change_WHEN_fingerprinted_SHOULD_not_change() throws Exception {
        FileDescriptor plain = file(book().build());
        FileDescriptor commented = file(book().setSourceCodeInfo(SourceCodeInfo.newBuilder()
                        .addLocation(SourceCodeInfo.Location.newBuilder()
                                .addPath(4)
                                .addPath(0)
                                .setLeadingComments(" A book on the shelf.\n")))
                .build());

        assertThat(SchemaFingerprint.of(List.of(commented), "")).isEqualTo(SchemaFingerprint.of(List.of(plain), ""));
    }

    @Test
    @DisplayName("GIVEN a field added WHEN fingerprinted SHOULD change")
    void GIVEN_a_field_added_WHEN_fingerprinted_SHOULD_change() throws Exception {
        FileDescriptor before = file(book().build());
        FileDescriptorProto.Builder grown = book();
        grown.getMessageTypeBuilder(0).addField(field("author", 2));
        FileDescriptor after = file(grown.build());

        String old = SchemaFingerprint.of(List.of(before), "");
        assertThat(SchemaFingerprint.of(List.of(after), "")).isNotEqualTo(old).hasSize(32);
        assertThat(SchemaFingerprint.of(List.of(before), "type Query { a: Int }"))
                .as("the rendering is part of it")
                .isNotEqualTo(old);
    }

    @Test
    @DisplayName("GIVEN the same snapshot WHEN asked twice SHOULD compute once")
    void GIVEN_the_same_snapshot_WHEN_asked_twice_SHOULD_compute_once() throws Exception {
        FileDescriptor descriptor = file(book().build());
        SchemaFingerprint fingerprints = new SchemaFingerprint();
        AtomicInteger computed = new AtomicInteger();
        Object snapshot = new Object();

        String first = fingerprints.get(
                snapshot,
                () -> {
                    computed.incrementAndGet();
                    return List.of(descriptor);
                },
                () -> "");
        String second = fingerprints.get(
                snapshot,
                () -> {
                    computed.incrementAndGet();
                    return List.of(descriptor);
                },
                () -> "");

        assertThat(second).isEqualTo(first);
        assertThat(computed).hasValue(1);
    }
}
