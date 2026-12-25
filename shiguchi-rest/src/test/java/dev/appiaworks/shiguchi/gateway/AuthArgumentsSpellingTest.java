package dev.appiaworks.shiguchi.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.authz.AuthorizationRequest;
import dev.appiaworks.shiguchi.authz.AuthzRuleResolver;
import dev.appiaworks.shiguchi.routing.AuthzRuleDefinition;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import io.grpc.MethodDescriptor.MethodType;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The authorizer must see the object id the backend gets: the path's, under no other spelling. */
class AuthArgumentsSpellingTest {

    @Test
    @DisplayName("GIVEN {channel_id} and ?channelId= WHEN authorizing SHOULD drop the query's spelling")
    void given_jsonNameQuery_when_authArguments_should_dropIt() {
        assertThat(ShiguchiFilter.authArguments(Map.of("channel_id", "A"), Map.of("channelId", "B", "q", "x")))
                .isEqualTo(Map.of("channel_id", "A", "q", "x"));
    }

    @Test
    @DisplayName("GIVEN a nested camelCase path variable and a snake_case query WHEN authorizing SHOULD drop it")
    void given_protoNameQuery_when_authArguments_should_dropIt() {
        assertThat(ShiguchiFilter.authArguments(Map.of("chat.messageId", "A"), Map.of("chat.message_id", "B")))
                .isEqualTo(Map.of("chat.messageId", "A"));
    }

    @Test
    @DisplayName("GIVEN id_field channelId on a {channel_id} route WHEN ?channelId= is sent SHOULD leave the rule "
            + "unresolved, which an authorizer denies")
    void given_jsonNameRuleOnProtoNameTemplate_when_resolved_should_beUnresolved() {
        var rule = new AuthzRuleDefinition("channel", "viewer", "channelId");
        var route = RouteDefinition.builder("t.Service", "Get", MethodType.UNARY, "localhost:1")
                .authzRules(List.of(rule))
                .build();
        var arguments = ShiguchiFilter.authArguments(Map.of("channel_id", "A"), Map.of("channelId", "B"));

        var resolved = AuthzRuleResolver.resolve(new AuthorizationRequest(route, null, arguments, null));

        assertThat(resolved.checks()).isEmpty();
        assertThat(resolved.unresolved()).containsExactly(rule);
    }
}
