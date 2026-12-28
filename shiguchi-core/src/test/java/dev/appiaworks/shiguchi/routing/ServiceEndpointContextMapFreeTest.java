package dev.appiaworks.shiguchi.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.Any;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.ListValue;
import com.google.protobuf.Struct;
import com.google.protobuf.Timestamp;
import com.google.protobuf.Value;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ServiceEndpointContext.isMapFree")
class ServiceEndpointContextMapFreeTest {

    private final ServiceEndpointContext ctx = new ServiceEndpointContext(new ServiceDefinition(), null);

    @Test
    @DisplayName("GIVEN types with no reachable map, recursive ones included WHEN asked SHOULD answer map-free")
    void GIVEN_noReachableMap_WHEN_asked_SHOULD_answerTrue() throws Exception {
        FileDescriptor file = file();

        assertThat(ctx.isMapFree(file.findMessageTypeByName("Node"))).isTrue();
        assertThat(ctx.isMapFree(Timestamp.getDescriptor())).isTrue();
        assertThat(ctx.isMapFree(Any.getDescriptor())).isTrue();
    }

    @Test
    @DisplayName("GIVEN a map reachable directly, through a cycle or through Struct WHEN asked SHOULD answer no")
    void GIVEN_reachableMap_WHEN_asked_SHOULD_answerFalse() throws Exception {
        FileDescriptor file = file();

        // Back and Loop refer to each other, and the map is reached through Loop
        assertThat(ctx.isMapFree(file.findMessageTypeByName("Back"))).isFalse();
        assertThat(ctx.isMapFree(file.findMessageTypeByName("Loop"))).isFalse();
        assertThat(ctx.isMapFree(file.findMessageTypeByName("Tagged"))).isFalse();
        assertThat(ctx.isMapFree(Struct.getDescriptor())).isFalse();
        assertThat(ctx.isMapFree(Value.getDescriptor())).isFalse();
        assertThat(ctx.isMapFree(ListValue.getDescriptor())).isFalse();
    }

    private static FileDescriptor file() throws Exception {
        return FileDescriptor.buildFrom(
                FileDescriptorProto.newBuilder()
                        .setName("map-free-test.proto")
                        .setSyntax("proto3")
                        .setPackage("t")
                        .addMessageType(message("Node", ref("next", 1, ".t.Node")))
                        .addMessageType(message("Back", ref("loop", 1, ".t.Loop")))
                        .addMessageType(message("Loop", ref("back", 1, ".t.Back"), ref("tagged", 2, ".t.Tagged")))
                        .addMessageType(message(
                                        "Tagged",
                                        ref("tags", 1, ".t.Tagged.TagsEntry").toBuilder()
                                                .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                                                .build())
                                .toBuilder()
                                .addNestedType(message("TagsEntry", text("key", 1), text("value", 2)).toBuilder()
                                        .setOptions(MessageOptions.newBuilder().setMapEntry(true))))
                        .build(),
                new FileDescriptor[0]);
    }

    private static DescriptorProto message(String name, FieldDescriptorProto... fields) {
        var builder = DescriptorProto.newBuilder().setName(name);
        for (FieldDescriptorProto field : fields) builder.addField(field);
        return builder.build();
    }

    private static FieldDescriptorProto ref(String name, int number, String type) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(FieldDescriptorProto.Type.TYPE_MESSAGE)
                .setTypeName(type)
                .build();
    }

    private static FieldDescriptorProto text(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                .build();
    }
}
