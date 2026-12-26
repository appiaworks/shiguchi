package dev.appiaworks.shiguchi.sample.openfga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.appiaworks.shiguchi.authz.AuthorizationRequest;
import dev.appiaworks.shiguchi.authz.ScopeGatewayAuthorizer;
import dev.appiaworks.shiguchi.routing.AuthzRuleDefinition;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.openfga.sdk.api.client.OpenFgaClient;
import dev.openfga.sdk.api.client.model.ClientCheckRequest;
import dev.openfga.sdk.api.client.model.ClientCheckResponse;
import io.grpc.MethodDescriptor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

/**
 * List-valued arguments: a batch load sends every id at once, under the request field's proto and
 * JSON names and under {@code keys}, and a repeated parameter arrives as a list. Every element needs
 * the relation.
 */
class OpenFgaGatewayAuthorizerTest {

    /** The objects the stubbed OpenFGA was asked about, in order. */
    private final List<String> asked = new ArrayList<>();

    private final OpenFgaClient client = mock(OpenFgaClient.class);

    private OpenFgaGatewayAuthorizer authorizer(Set<String> granted, OpenFgaAuthzProperties props) throws Exception {
        ClientCheckResponse allow = response(true);
        ClientCheckResponse deny = response(false);
        when(client.check(any(ClientCheckRequest.class))).thenAnswer(call -> {
            String object = call.<ClientCheckRequest>getArgument(0).getObject();
            asked.add(object);
            return CompletableFuture.completedFuture(granted.contains(object) ? allow : deny);
        });
        return new OpenFgaGatewayAuthorizer(new ScopeGatewayAuthorizer(), client, props);
    }

    private static ClientCheckResponse response(boolean allowed) {
        ClientCheckResponse response = mock(ClientCheckResponse.class);
        when(response.getAllowed()).thenReturn(allowed);
        return response;
    }

    /** A batch route with no annotation rules, mapped in configuration to {@code idArgument}. */
    private static OpenFgaAuthzProperties mapped(String idArgument) {
        OpenFgaAuthzProperties props = new OpenFgaAuthzProperties();
        props.getRoutes().put("GET /v1/orders", new RouteObjectPermission("order", "viewer", idArgument));
        return props;
    }

    private static RouteDefinition batchRoute(AuthzRuleDefinition... rules) {
        return RouteDefinition.builder(
                        "orders.OrderService",
                        "BatchGetOrders",
                        MethodDescriptor.MethodType.UNARY,
                        "localhost:50051")
                .httpBinding("GET", "/v1/orders")
                .authzRules(List.of(rules))
                .build();
    }

    /** The arguments of a nested batch load. */
    private static Map<String, Object> batch(String... ids) {
        List<String> values = Arrays.asList(ids);
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put("keys", values);
        arguments.put("order_ids", values);
        arguments.put("orderIds", values);
        return arguments;
    }

    private static AuthorizationRequest request(RouteDefinition route, Map<String, Object> arguments) {
        return AuthorizationRequest.of(
                route, new UsernamePasswordAuthenticationToken("alice", null, List.of()), arguments);
    }

    @ParameterizedTest
    @ValueSource(strings = {"order_ids", "orderIds", "keys"})
    @DisplayName("GIVEN a batch load of granted ids WHEN authorizing SHOULD check every id and allow")
    void given_batchOfGrantedIds_when_authorizing_should_checkEveryIdAndAllow(String idArgument) throws Exception {
        var authorizer = authorizer(Set.of("order:1", "order:2"), mapped(idArgument));

        assertThatCode(() -> authorizer
                        .authorize(request(batchRoute(), batch("1", "2")))
                        .block())
                .doesNotThrowAnyException();
        assertThat(asked).containsExactly("order:1", "order:2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"order_ids", "orderIds", "keys"})
    @DisplayName("GIVEN a batch load with one ungranted id WHEN authorizing SHOULD deny the whole request")
    void given_batchWithOneUngrantedId_when_authorizing_should_denyWholeRequest(String idArgument) throws Exception {
        var authorizer = authorizer(Set.of("order:1", "order:3"), mapped(idArgument));

        assertThatThrownBy(() -> authorizer
                        .authorize(request(batchRoute(), batch("1", "2", "3")))
                        .block())
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("viewer on order:2");
        assertThat(asked).containsExactly("order:1", "order:2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "", "  "})
    @DisplayName("GIVEN a batch load with one null or blank id WHEN authorizing SHOULD deny without asking OpenFGA")
    void given_batchWithOneMissingId_when_authorizing_should_denyWithoutAskingOpenFga(String element) throws Exception {
        var authorizer = authorizer(Set.of("order:1", "order:2"), mapped("order_ids"));
        String id = "null".equals(element) ? null : element;

        assertThatThrownBy(() -> authorizer
                        .authorize(request(batchRoute(), batch("1", id, "2")))
                        .block())
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("no value for 'order_ids'");
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("GIVEN a batch load with no ids WHEN authorizing SHOULD deny without asking OpenFGA")
    void given_emptyBatch_when_authorizing_should_denyWithoutAskingOpenFga() throws Exception {
        var authorizer = authorizer(Set.of(), mapped("order_ids"));

        assertThatThrownBy(() ->
                        authorizer.authorize(request(batchRoute(), batch())).block())
                .isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("GIVEN a route mapped to a single-id argument WHEN a batch load arrives SHOULD deny")
    void given_mappingToAnAbsentArgument_when_batchArrives_should_deny() throws Exception {
        var authorizer = authorizer(Set.of("order:1"), mapped("orderId"));

        assertThatThrownBy(() ->
                        authorizer.authorize(request(batchRoute(), batch("1"))).block())
                .isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("GIVEN an annotation rule and a list of granted ids WHEN authorizing SHOULD allow")
    void given_annotationRuleAndGrantedList_when_authorizing_should_allow() throws Exception {
        var authorizer = authorizer(Set.of("order:1", "order:2"), new OpenFgaAuthzProperties());
        var route = batchRoute(new AuthzRuleDefinition("order", "viewer", "order_ids"));

        assertThatCode(() -> authorizer
                        .authorize(request(route, batch("1", "2")))
                        .block())
                .doesNotThrowAnyException();
        assertThat(asked).containsExactly("order:1", "order:2");
    }

    @Test
    @DisplayName("GIVEN an annotation rule and one ungranted id in a list WHEN authorizing SHOULD deny")
    void given_annotationRuleAndOneUngrantedId_when_authorizing_should_deny() throws Exception {
        var authorizer = authorizer(Set.of("order:1"), new OpenFgaAuthzProperties());
        var route = batchRoute(new AuthzRuleDefinition("order", "viewer", "order_ids"));

        assertThatThrownBy(() -> authorizer
                        .authorize(request(route, batch("1", "2")))
                        .block())
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("viewer on order:2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "", "  "})
    @DisplayName("GIVEN an annotation rule and one null or blank id in a list WHEN authorizing SHOULD deny")
    void given_annotationRuleAndOneMissingId_when_authorizing_should_deny(String element) throws Exception {
        var authorizer = authorizer(Set.of("order:1"), new OpenFgaAuthzProperties());
        var route = batchRoute(new AuthzRuleDefinition("order", "viewer", "order_ids"));
        String id = "null".equals(element) ? null : element;

        assertThatThrownBy(() ->
                        authorizer.authorize(request(route, batch("1", id))).block())
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("Cannot authorize");
        verifyNoInteractions(client);
    }
}
