package dev.appiaworks.shiguchi.avro;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.OneofDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import dev.appiaworks.shiguchi.config.ServiceDefinition.AvroWireFormat;
import dev.appiaworks.shiguchi.rest.GrpcRequestBuilder;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** What the gateway does with a decoded Avro request before the authorizer and the backend see it. */
@DisplayName("Decoded Avro requests")
class AvroDecodedRequestTest {

    @Test
    @DisplayName("GIVEN an Avro request with one oneof member WHEN decoded SHOULD be readable as JSON and accepted")
    void given_avroRequestWithOneofMember_when_decoded_should_beAccepted() throws Exception {
        Descriptor type = requestType();
        var codec = new AvroRestBodyCodec(new ProtoToAvroSchema(), AvroWireFormat.SINGLE_OBJECT);
        byte[] bytes = codec.encode(
                Map.of("userId", "u1", "data", "AQID", "child", Map.of("userId", "u2"), "first", "f"), type);

        Map<String, Object> decoded = codec.decode(bytes, type);
        var builder = new GrpcRequestBuilder();

        assertThat(builder.decodedBodyJson(decoded))
                .contains("\"u1\"")
                .contains("\"u2\"")
                .contains("AQID")
                .contains("\"f\"");
        assertThat(builder.buildRequestMapFromDecoded(type, Map.of(), Map.of(), decoded))
                .containsEntry("first", "f");
    }

    private static FieldDescriptorProto.Builder field(String name, int number, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }

    private static Descriptor requestType() throws Exception {
        FileDescriptorProto file = FileDescriptorProto.newBuilder()
                .setName("decoded.proto")
                .setPackage("d")
                .setSyntax("proto3")
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Child")
                        .addField(field("user_id", 1, FieldDescriptorProto.Type.TYPE_STRING)))
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Request")
                        .addOneofDecl(OneofDescriptorProto.newBuilder().setName("choice"))
                        .addField(field("user_id", 1, FieldDescriptorProto.Type.TYPE_STRING))
                        .addField(field("data", 2, FieldDescriptorProto.Type.TYPE_BYTES))
                        .addField(field("child", 3, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                .setTypeName(".d.Child"))
                        .addField(field("first", 4, FieldDescriptorProto.Type.TYPE_STRING)
                                .setOneofIndex(0))
                        .addField(field("second", 5, FieldDescriptorProto.Type.TYPE_STRING)
                                .setOneofIndex(0)))
                .build();
        return FileDescriptor.buildFrom(file, new FileDescriptor[0]).findMessageTypeByName("Request");
    }
}
