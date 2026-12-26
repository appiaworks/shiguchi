package dev.appiaworks.shiguchi.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import dev.appiaworks.shiguchi.authz.AuthorizationRequest;
import dev.appiaworks.shiguchi.authz.AuthzRuleResolver;
import dev.appiaworks.shiguchi.rest.QueryParameters;
import dev.appiaworks.shiguchi.routing.AuthzRuleDefinition;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import io.grpc.MethodDescriptor.MethodType;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The authorizer must see the object id the backend gets: the path's, under no other spelling. */
class AuthArgumentsSpellingTest {

    private static final Descriptor REQUEST = request();

    @Test
    @DisplayName("GIVEN {channel_id} and ?channelId= WHEN authorizing SHOULD show only the path's value")
    void given_jsonNameQuery_when_authArguments_should_dropIt() {
        assertThat(arguments(Map.of("channel_id", "A"), Map.of("channelId", "B", "q", "x")))
                .isEqualTo(Map.of("channel_id", "A", "channelId", "A", "q", "x"));
    }

    @Test
    @DisplayName("GIVEN a nested camelCase path variable and a snake_case query WHEN authorizing SHOULD use the path")
    void given_protoNameQuery_when_authArguments_should_dropIt() {
        assertThat(arguments(Map.of("chat.messageId", "A"), Map.of("chat.message_id", "B")))
                .isEqualTo(Map.of("chat.messageId", "A", "chat.message_id", "A"));
    }

    @Test
    @DisplayName("GIVEN a query under one spelling only WHEN authorizing SHOULD show the value under both")
    void given_oneSpelling_when_authArguments_should_addTheOther() {
        for (String name : List.of("tenant_id", "tenantId")) {
            assertThat(arguments(Map.of(), Map.of(name, "x"))).isEqualTo(Map.of("tenant_id", "x", "tenantId", "x"));
        }
    }

    @Test
    @DisplayName("GIVEN a field with a custom json_name bound by the path WHEN the query uses it SHOULD use the path")
    void given_customJsonName_when_queryRepeatsPathField_should_usePath() {
        assertThat(arguments(Map.of("room_id", "A"), Map.of("chamber", "B")))
                .isEqualTo(Map.of("room_id", "A", "chamber", "A"));
    }

    @Test
    @DisplayName("GIVEN no request type WHEN authorizing SHOULD leave the query names as sent")
    void given_noInputType_when_authArguments_should_notAddSpellings() {
        assertThat(ShiguchiFilter.authArguments(Map.of(), Map.of("tenant_id", "x"), List.of()))
                .isEqualTo(Map.of("tenant_id", "x"));
    }

    @Test
    @DisplayName("GIVEN id_field channelId on a {channel_id} route WHEN ?channelId= is sent SHOULD check the path id")
    void given_jsonNameRuleOnProtoNameTemplate_when_resolved_should_checkPathValue() {
        var rule = new AuthzRuleDefinition("channel", "viewer", "channelId");
        var route = RouteDefinition.builder("t.Service", "Get", MethodType.UNARY, "localhost:1")
                .authzRules(List.of(rule))
                .build();

        var resolved = AuthzRuleResolver.resolve(new AuthorizationRequest(
                route, null, arguments(Map.of("channel_id", "A"), Map.of("channelId", "B")), null));

        assertThat(resolved.unresolved()).isEmpty();
        assertThat(resolved.checks()).singleElement().asString().contains("A").doesNotContain("B");
    }

    @Test
    @DisplayName("GIVEN ?roomId= beside a field with another json_name WHEN authorizing SHOULD drop it")
    void given_unboundCamelCaseName_when_authArguments_should_dropIt() {
        assertThat(arguments(Map.of(), Map.of("roomId", "mine", "other", "y"))).isEqualTo(Map.of("other", "y"));
    }

    @Test
    @DisplayName("GIVEN a repeated field sent twice WHEN authorizing SHOULD show every value")
    void given_repeatedParameter_when_authArguments_should_listAllValues() {
        var query = QueryParameters.of(Map.of("doc_ids", List.of("mine", "victim")));

        assertThat(ShiguchiFilter.authArguments(Map.of(), query, List.of(REQUEST)))
                .containsEntry("doc_ids", List.of("mine", "victim"))
                .containsEntry("docIds", List.of("mine", "victim"));
        assertThat(ShiguchiFilter.authArguments(Map.of(), query, List.of()))
                .containsEntry("doc_ids", List.of("mine", "victim"));
    }

    private static Map<String, Object> arguments(Map<String, String> pathVars, Map<String, String> query) {
        return ShiguchiFilter.authArguments(pathVars, query, List.of(REQUEST));
    }

    private static Descriptor request() {
        var message = DescriptorProto.newBuilder().setName("Request");
        for (String name : List.of("channel_id", "tenant_id", "room_id", "q")) {
            var field = FieldDescriptorProto.newBuilder()
                    .setName(name)
                    .setNumber(message.getFieldCount() + 1)
                    .setType(FieldDescriptorProto.Type.TYPE_STRING);
            if (name.equals("room_id")) field.setJsonName("chamber");
            message.addField(field);
        }
        message.addField(FieldDescriptorProto.newBuilder()
                .setName("chat")
                .setNumber(5)
                .setType(FieldDescriptorProto.Type.TYPE_MESSAGE)
                .setTypeName(".t.Request.Chat"));
        message.addField(FieldDescriptorProto.newBuilder()
                .setName("doc_ids")
                .setNumber(6)
                .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                .setType(FieldDescriptorProto.Type.TYPE_STRING));
        message.addNestedType(DescriptorProto.newBuilder()
                .setName("Chat")
                .addField(FieldDescriptorProto.newBuilder()
                        .setName("message_id")
                        .setNumber(1)
                        .setType(FieldDescriptorProto.Type.TYPE_STRING)));
        try {
            return FileDescriptor.buildFrom(
                            FileDescriptorProto.newBuilder()
                                    .setName("t.proto")
                                    .setPackage("t")
                                    .setSyntax("proto3")
                                    .addMessageType(message)
                                    .build(),
                            new FileDescriptor[0])
                    .findMessageTypeByName("Request");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
