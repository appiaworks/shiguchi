package dev.appiaworks.shiguchi.rest;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The straight-to-wire path gives the path value to the field whichever spelling also names it. */
class DirectRequestEncoderFieldSpellingTest {

    private static Descriptor input;

    private final DirectRequestEncoder encoder = new DirectRequestEncoder(false);

    @BeforeAll
    static void buildDescriptor() throws Exception {
        input = FileDescriptor.buildFrom(
                        FileDescriptorProto.newBuilder()
                                .setName("direct-spelling.proto")
                                .setPackage("d")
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
    }

    private Object channelId(Map<String, String> query, String body) throws Exception {
        byte[] wire = encoder.encode(input, Map.of("channel_id", "A"), query, body, "*");
        assertThat(wire).as("taken by the direct path").isNotNull();
        return DynamicMessage.parseFrom(input, wire).getField(input.findFieldByName("channel_id"));
    }

    @Test
    @DisplayName("GIVEN a path variable and either query or body spelling WHEN encoded SHOULD keep the path value")
    void given_otherSpellings_when_encoded_should_keepPathValue() throws Exception {
        assertThat(channelId(Map.of("channelId", "B"), null)).isEqualTo("A");
        assertThat(channelId(Map.of("channel_id", "B"), null)).isEqualTo("A");
        assertThat(channelId(Map.of(), "{\"channelId\":\"B\"}")).isEqualTo("A");
        assertThat(channelId(Map.of(), "{\"channel_id\":\"B\"}")).isEqualTo("A");
    }
}
