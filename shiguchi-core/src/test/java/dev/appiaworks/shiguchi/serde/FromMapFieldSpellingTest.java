package dev.appiaworks.shiguchi.serde;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import dev.appiaworks.protobuf.extras.serde.AbstractDynamicSerializer;
import dev.appiaworks.protobuf.extras.serde.Codegen;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The generated {@code fromMap} reads a field by JSON name or proto name, as the reflective converter does. */
class FromMapFieldSpellingTest {

    private static Descriptor input;
    private static AbstractDynamicSerializer serializer;

    @BeforeAll
    static void compileSerializer() throws Exception {
        Assumptions.assumeTrue(
                Codegen.available(),
                "needs the serializer code generator: Java 25+ with protobuf-java-extras-classfile");
        input = FileDescriptor.buildFrom(
                        FileDescriptorProto.newBuilder()
                                .setName("from-map.proto")
                                .setPackage("fm")
                                .setSyntax("proto3")
                                .addMessageType(DescriptorProto.newBuilder()
                                        .setName("Input")
                                        .addField(FieldDescriptorProto.newBuilder()
                                                .setName("channel_id")
                                                .setNumber(1)
                                                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                                                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)))
                                .build(),
                        new FileDescriptor[0])
                .findMessageTypeByName("Input");
        serializer = new DynamicSerializerFactory().compileDescriptor(input);
    }

    private static Object channelId(Map<String, Object> map) {
        DynamicMessage message = serializer.fromMap(map, DynamicMessage.newBuilder(input));
        return message.getField(input.findFieldByName("channel_id"));
    }

    @Test
    @DisplayName("GIVEN a map keyed by proto name WHEN converted SHOULD set the field")
    void given_protoNameKey_when_fromMap_should_setField() {
        assertThat(channelId(Map.of("channel_id", "A"))).isEqualTo("A");
    }

    @Test
    @DisplayName("GIVEN a map keyed by both spellings WHEN converted SHOULD prefer the JSON name")
    void given_bothKeys_when_fromMap_should_preferJsonName() {
        assertThat(channelId(Map.of("channelId", "A", "channel_id", "B"))).isEqualTo("A");
    }
}
