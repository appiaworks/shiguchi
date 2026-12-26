package dev.appiaworks.shiguchi.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import dev.appiaworks.protobuf.extras.serde.ProtoMapConverter;
import dev.appiaworks.shiguchi.rest.GrpcRequestBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** If-Match against etag and body fields that declare a {@code json_name}, checked on the decoded message. */
@DisplayName("ResourceEtags with a custom json_name")
class ResourceEtagsJsonNameTest {

    private static final String TAG = "v2";

    /** A request with a top-level etag, or one whose {@code chat_message} field holds the etag. */
    private static Descriptor request(boolean nested, String etagJsonName, String bodyJsonName) throws Exception {
        var etag = FieldDescriptorProto.newBuilder()
                .setName("etag")
                .setNumber(1)
                .setType(FieldDescriptorProto.Type.TYPE_STRING);
        if (etagJsonName != null) etag.setJsonName(etagJsonName);
        var file = FileDescriptorProto.newBuilder().setName("test.proto").setPackage("test");
        if (!nested) {
            file.addMessageType(DescriptorProto.newBuilder().setName("Request").addField(etag));
        } else {
            var body = FieldDescriptorProto.newBuilder()
                    .setName("chat_message")
                    .setNumber(1)
                    .setType(FieldDescriptorProto.Type.TYPE_MESSAGE)
                    .setTypeName(".test.ChatMessage");
            if (bodyJsonName != null) body.setJsonName(bodyJsonName);
            file.addMessageType(
                            DescriptorProto.newBuilder().setName("ChatMessage").addField(etag))
                    .addMessageType(
                            DescriptorProto.newBuilder().setName("Request").addField(body));
        }
        return FileDescriptor.buildFrom(file.build(), new FileDescriptor[0]).findMessageTypeByName("Request");
    }

    /** Binds the request, applies If-Match as the filter does, and returns the etag the backend would see. */
    private static String decodedEtag(Descriptor input, String bodyRule, String json, Map<String, String> query)
            throws Exception {
        var map = new GrpcRequestBuilder().buildRequestMap(input, Map.of(), query, json, bodyRule);
        var field = ResourceEtags.requestField(input, bodyRule);
        assertThat(field).as("etag field for If-Match").isNotNull();
        ResourceEtags.applyIfMatch(map, field, TAG);
        DynamicMessage message = ProtoMapConverter.dynamicFromMap(map, input);
        if (input.findFieldByName("etag") == null) {
            message = (DynamicMessage) message.getField(input.findFieldByName("chat_message"));
        }
        return (String) message.getField(message.getDescriptorForType().findFieldByName("etag"));
    }

    private static void assertConflict(Descriptor input, String bodyRule, String json, Map<String, String> query) {
        assertThatThrownBy(() -> decodedEtag(input, bodyRule, json, query))
                .isInstanceOfSatisfying(
                        StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
    }

    @Test
    @DisplayName("GIVEN a custom json_name etag holding another value WHEN If-Match is applied SHOULD reject")
    void given_staleValueUnderJsonName_when_applied_should_reject() throws Exception {
        var input = request(false, "version", null);

        assertConflict(input, "*", "{\"version\":\"v1\"}", Map.of());
        assertConflict(input, "*", "{\"etag\":\"v1\"}", Map.of());
        assertConflict(input, "*", "{\"etag\":\"v2\",\"version\":\"v1\"}", Map.of());
        assertConflict(input, "*", "{\"etag\":\"v1\",\"version\":\"v2\"}", Map.of());
        assertConflict(input, "*", null, Map.of("etag", "v1"));
    }

    @Test
    @DisplayName("GIVEN a custom json_name etag that is null or agrees WHEN If-Match is applied SHOULD send the tag")
    void given_nullOrEqualValue_when_applied_should_sendTag() throws Exception {
        var input = request(false, "version", null);

        for (var json : new String[] {
            "{}",
            "{\"version\":null}",
            "{\"version\":\"v2\"}",
            "{\"etag\":\"v2\"}"
        }) {
            assertThat(decodedEtag(input, "*", json, Map.of())).as(json).isEqualTo(TAG);
        }
        // both spellings of one field are refused, null included, before If-Match is looked at
        assertConflict(input, "*", "{\"etag\":\"v2\",\"version\":null}", Map.of());
    }

    @Test
    @DisplayName("GIVEN a body field with a custom json_name WHEN If-Match is applied SHOULD send the tag")
    void given_customBodyJsonName_when_applied_should_sendTag() throws Exception {
        var input = request(true, null, "payload");

        assertThat(decodedEtag(input, "chat_message", "{}", Map.of())).isEqualTo(TAG);
        assertConflict(input, "chat_message", "{\"etag\":\"v1\"}", Map.of());
    }

    @Test
    @DisplayName("GIVEN a body field whose json_name has a dot WHEN If-Match is applied SHOULD send the tag")
    void given_dottedBodyJsonName_when_applied_should_sendTag() throws Exception {
        var input = request(true, null, "chat.payload");

        assertThat(decodedEtag(input, "chat_message", "{}", Map.of())).isEqualTo(TAG);
        assertConflict(input, "chat_message", "{\"etag\":\"v1\"}", Map.of());
    }

    @Test
    @DisplayName("GIVEN a route body spelled as the json_name WHEN If-Match is applied SHOULD send the tag")
    void given_bodyRuleSpelledAsJsonName_when_applied_should_sendTag() throws Exception {
        var input = request(true, null, "payload");

        assertThat(decodedEtag(input, "payload", "{}", Map.of())).isEqualTo(TAG);
    }

    @Test
    @DisplayName("GIVEN custom json_names on the body and etag fields WHEN If-Match is applied SHOULD honour it")
    void given_bothCustomJsonNames_when_applied_should_honourIfMatch() throws Exception {
        var input = request(true, "version", "payload");

        assertThat(decodedEtag(input, "chat_message", "{\"version\":null}", Map.of()))
                .isEqualTo(TAG);
        assertThat(decodedEtag(input, "chat_message", "{\"etag\":\"v2\"}", Map.of()))
                .isEqualTo(TAG);
        assertConflict(input, "chat_message", "{\"version\":\"v1\"}", Map.of());
        assertConflict(input, "chat_message", "{}", Map.of("chat_message.etag", "v1"));
    }
}
