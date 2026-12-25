package dev.appiaworks.shiguchi.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Path variables and query parameters are keyed by JSON name, whichever spelling the caller used. */
@DisplayName("GrpcRequestBuilder: proto and JSON field spellings")
class GrpcRequestBuilderFieldSpellingTest {

    private static Descriptor listInput;
    private static Descriptor updateInput;
    private static Descriptor camelInput;

    private final GrpcRequestBuilder builder = new GrpcRequestBuilder();
    private final GrpcRequestBuilder strictBuilder = new GrpcRequestBuilder(true, false);

    @BeforeAll
    static void buildDescriptors() throws Exception {
        FileDescriptor file = FileDescriptor.buildFrom(
                FileDescriptorProto.newBuilder()
                        .setName("spelling.proto")
                        .setPackage("t")
                        .setSyntax("proto3")
                        .addMessageType(DescriptorProto.newBuilder()
                                .setName("ListInput")
                                .addField(string("channel_id", 1))
                                .addField(string("app_kind", 2))
                                .addField(string("page_token", 3)))
                        .addMessageType(DescriptorProto.newBuilder()
                                .setName("CamelInput")
                                .addField(string("channelId", 1)))
                        .addMessageType(DescriptorProto.newBuilder()
                                .setName("ChatMessage")
                                .addField(string("message_id", 1))
                                .addField(string("display_text", 2)))
                        .addMessageType(DescriptorProto.newBuilder()
                                .setName("UpdateInput")
                                .addField(FieldDescriptorProto.newBuilder()
                                        .setName("chat_message")
                                        .setNumber(1)
                                        .setType(FieldDescriptorProto.Type.TYPE_MESSAGE)
                                        .setTypeName(".t.ChatMessage")
                                        .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)))
                        .build(),
                new FileDescriptor[0]);
        listInput = file.findMessageTypeByName("ListInput");
        updateInput = file.findMessageTypeByName("UpdateInput");
        camelInput = file.findMessageTypeByName("CamelInput");
    }

    private static FieldDescriptorProto string(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .build();
    }

    @Test
    @DisplayName("GIVEN a query name with an empty or scalar-descending segment WHEN built SHOULD ignore it")
    void given_malformedDottedName_when_built_should_ignoreIt() throws Exception {
        for (String name : List.of("channel_id.", "channelId.", "channel_id.x", "channel_id..")) {
            var query = new LinkedHashMap<String, String>();
            query.put("channel_id", "mine");
            query.put(name, "victim");

            assertThat(builder.buildRequestMap(listInput, Map.of(), query, null))
                    .as(name)
                    .isEqualTo(Map.of("channelId", "mine"));
        }
    }

    @Test
    @DisplayName("GIVEN a merge source that has the path field the first lacks WHEN bound SHOULD use the path value")
    void given_secondSourceType_when_boundAlso_should_usePathValue() throws Exception {
        var path = Map.of("channel_id", "mine");
        var query = Map.of("channelId", "victim");
        var merged = builder.buildRequestMap(updateInput, path, query, null);

        builder.bindSources(merged, List.of(updateInput, listInput), path, query);

        assertThat(merged).containsEntry("channelId", "mine");
    }

    @Test
    @DisplayName("GIVEN a later merge source spelling the field channelId WHEN bound SHOULD keep the path value")
    void given_differentlySpelledSource_when_bound_should_keepPathValue() throws Exception {
        var path = Map.of("channel_id", "mine");
        var query = Map.of("channelId", "victim");
        for (List<Descriptor> sources : List.of(
                List.of(listInput, camelInput),
                List.of(updateInput, camelInput),
                List.of(updateInput, listInput, camelInput),
                List.of(updateInput, camelInput, listInput))) {
            var merged = builder.buildRequestMap(sources.get(0), path, query, null);

            builder.bindSources(merged, sources, path, query);

            assertThat(merged).containsEntry("channelId", "mine").doesNotContainValue("victim");
        }
    }

    @Test
    @DisplayName("GIVEN a {channel_id} path variable WHEN built SHOULD key it by the JSON name")
    void given_snakeCasePathVariable_when_built_should_useJsonName() throws Exception {
        assertThat(builder.buildRequestMap(listInput, Map.of("channel_id", "A"), Map.of(), null))
                .isEqualTo(Map.of("channelId", "A"));
    }

    @Test
    @DisplayName("GIVEN a path variable and ?channelId= WHEN built SHOULD keep only the path value")
    void given_pathAndJsonNameQuery_when_built_should_preferPath() throws Exception {
        assertThat(builder.buildRequestMap(listInput, Map.of("channel_id", "A"), Map.of("channelId", "B"), null))
                .isEqualTo(Map.of("channelId", "A"));
    }

    @Test
    @DisplayName("GIVEN a path variable and ?channel_id= WHEN built SHOULD keep only the path value")
    void given_pathAndProtoNameQuery_when_built_should_preferPath() throws Exception {
        assertThat(builder.buildRequestMap(listInput, Map.of("channel_id", "A"), Map.of("channel_id", "B"), null))
                .isEqualTo(Map.of("channelId", "A"));
    }

    @Test
    @DisplayName("GIVEN a body using either or both spellings WHEN built SHOULD keep only the path value")
    void given_bodySpellings_when_built_should_preferPath() throws Exception {
        for (String body : new String[] {
            "{\"channel_id\":\"B\"}", "{\"channelId\":\"B\"}", "{\"channel_id\":\"B\",\"channelId\":\"C\"}"
        }) {
            assertThat(builder.buildRequestMap(listInput, Map.of("channel_id", "A"), Map.of(), body))
                    .as(body)
                    .isEqualTo(Map.of("channelId", "A"));
        }
    }

    @Test
    @DisplayName("GIVEN ?app_kind= over a camelCase body WHEN built SHOULD let the query win under the JSON name")
    void given_multiWordQuery_when_built_should_useJsonName() throws Exception {
        assertThat(builder.buildRequestMap(listInput, Map.of(), Map.of("app_kind", "web"), "{\"appKind\":\"cli\"}"))
                .isEqualTo(Map.of("appKind", "web"));
    }

    @Test
    @DisplayName("GIVEN an unknown query parameter WHEN built SHOULD leave its key as sent")
    void given_unknownKey_when_built_should_keepIt() throws Exception {
        assertThat(builder.buildRequestMap(listInput, Map.of(), Map.of("not_a_field", "x"), null))
                .isEqualTo(Map.of("not_a_field", "x"));
    }

    @Test
    @DisplayName("GIVEN a {page_token} path variable and ?pageToken= WHEN built SHOULD keep the path value")
    void given_pathNamedLikeConventionParam_when_built_should_preferPath() throws Exception {
        assertThat(builder.buildRequestMap(listInput, Map.of("page_token", "A"), Map.of("pageToken", "B"), null))
                .isEqualTo(Map.of("pageToken", "A"));
    }

    @Test
    @DisplayName("GIVEN a nested path variable and a snake_case body parent WHEN built SHOULD merge into one parent")
    void given_nestedPathAndSnakeCaseParent_when_built_should_mergeIntoOne() throws Exception {
        Map<String, Object> result = builder.buildRequestMap(
                updateInput,
                Map.of("chat_message.message_id", "A"),
                Map.of("chatMessage.message_id", "B"),
                "{\"chat_message\":{\"message_id\":\"C\",\"display_text\":\"hi\"}}");

        assertThat(result).isEqualTo(Map.of("chatMessage", Map.of("messageId", "A", "display_text", "hi")));
    }

    @Test
    @DisplayName("GIVEN body: \"chat_message\" and a nested path variable WHEN built SHOULD hold one parent")
    void given_namedBodyAndNestedPath_when_built_should_holdOneParent() throws Exception {
        Map<String, Object> result = builder.buildRequestMap(
                updateInput,
                Map.of("chat_message.message_id", "A"),
                Map.of(),
                "{\"displayText\":\"hi\"}",
                "chat_message");

        assertThat(result).isEqualTo(Map.of("chatMessage", Map.of("messageId", "A", "displayText", "hi")));
    }

    @Test
    @DisplayName("GIVEN strict mode and a body contradicting the path in another spelling WHEN built SHOULD reject")
    void given_strictAndConflictAcrossSpellings_when_built_should_reject() {
        assertThatThrownBy(() -> strictBuilder.buildRequestMap(
                        listInput, Map.of("channel_id", "A"), Map.of(), "{\"channelId\":\"B\"}"))
                .isInstanceOfSatisfying(StatusRuntimeException.class, e -> {
                    assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
                    assertThat(e.getMessage()).contains("channel_id");
                });
        assertThatThrownBy(() -> strictBuilder.buildRequestMap(
                        listInput, Map.of("channel_id", "A"), Map.of("channelId", "B"), null))
                .isInstanceOf(StatusRuntimeException.class);
    }

    @Test
    @DisplayName("GIVEN strict mode and agreeing values in different spellings WHEN built SHOULD accept")
    void given_strictAndSameValueAcrossSpellings_when_built_should_accept() throws Exception {
        assertThat(strictBuilder.buildRequestMap(
                        listInput, Map.of("channel_id", "A"), Map.of("channelId", "A"), "{\"channel_id\":\"A\"}"))
                .isEqualTo(Map.of("channelId", "A"));
    }
}
