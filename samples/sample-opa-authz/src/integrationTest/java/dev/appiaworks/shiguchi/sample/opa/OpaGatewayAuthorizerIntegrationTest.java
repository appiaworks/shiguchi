package dev.appiaworks.shiguchi.sample.opa;

import dev.appiaworks.shiguchi.authz.AuthorizationRequest;
import dev.appiaworks.shiguchi.authz.ScopeGatewayAuthorizer;
import dev.appiaworks.shiguchi.routing.AuthzRuleDefinition;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import io.grpc.MethodDescriptor;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.reactive.function.client.WebClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;
import reactor.test.StepVerifier;

/**
 * {@link OpaGatewayAuthorizer} against a real OPA in a container, loaded with the sample's own
 * {@code policy.rego} and {@code data.json}: the input document the gateway builds, the policy that
 * reads it and the response the authorizer parses are checked together, which the unit tests (a stubbed
 * OPA) cannot do.
 *
 * <p>Every deny case gives the caller the route's scope, and the assertions check the message: "Denied
 * by policy" means OPA was asked and said no, so a deny from the in-process scope gate cannot pass for one.
 */
class OpaGatewayAuthorizerIntegrationTest {

    private static final String IMAGE = "openpolicyagent/opa:1.23.0";
    private static final String SCOPE = "orders:read";

    private static GenericContainer<?> opa;

    @BeforeAll
    static void startOpa() {
        opa = new GenericContainer<>(IMAGE)
                .withCopyFileToContainer(MountableFile.forHostPath(Path.of("policy.rego")), "/policy/policy.rego")
                .withCopyFileToContainer(MountableFile.forHostPath(Path.of("data.json")), "/policy/data.json")
                // OPA 1.x listens on localhost only unless told otherwise; the mapped port needs all interfaces.
                .withCommand("run", "--server", "--addr=0.0.0.0:8181", "/policy/policy.rego", "/policy/data.json")
                .withExposedPorts(8181)
                .waitingFor(Wait.forHttp("/health").forPort(8181));
        opa.start();
    }

    @AfterAll
    static void stopOpa() {
        if (opa != null) {
            opa.stop();
        }
    }

    private static OpaGatewayAuthorizer authorizer(String decisionPath) {
        OpaAuthzProperties props = new OpaAuthzProperties();
        props.setEnabled(true);
        props.setUrl("http://" + opa.getHost() + ":" + opa.getMappedPort(8181));
        props.setDecisionPath(decisionPath);
        // Generous: the first query compiles the policy, and CI runners are slow.
        props.setTimeout(Duration.ofSeconds(10));
        return new OpaGatewayAuthorizer(new ScopeGatewayAuthorizer(), WebClient.builder(), props);
    }

    private static RouteDefinition getOrderRoute() {
        return RouteDefinition.builder(
                        "orders.OrderService", "GetOrder", MethodDescriptor.MethodType.UNARY, "localhost:50051")
                .httpBinding("GET", "/v1/orders/{orderId}")
                .authScopes(List.of(SCOPE))
                .authzRules(List.of(new AuthzRuleDefinition("order", "viewer", "order_id")))
                .build();
    }

    private static Authentication user(String name) {
        return new UsernamePasswordAuthenticationToken(
                name, null, List.of(new SimpleGrantedAuthority("SCOPE_" + SCOPE)));
    }

    private static Authentication jwtUser(String subject, List<String> groups) {
        Jwt jwt = Jwt.withTokenValue("token")
                .header("alg", "none")
                .subject(subject)
                .claim("groups", groups)
                .build();
        return new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("SCOPE_" + SCOPE)));
    }

    private static AuthorizationRequest getOrder(Authentication caller, String orderId) {
        return AuthorizationRequest.of(
                getOrderRoute(), caller, orderId == null ? Map.of() : Map.of("orderId", orderId));
    }

    private static void assertDeniedByPolicy(OpaGatewayAuthorizer authorizer, AuthorizationRequest request) {
        StepVerifier.create(authorizer.authorize(request))
                .expectErrorMatches(e -> e instanceof AccessDeniedException
                        && e.getMessage().startsWith("Denied by policy"))
                .verify(Duration.ofSeconds(30));
    }

    @Test
    @DisplayName("GIVEN alice owns order 42 WHEN she reads it SHOULD be allowed, ownership implying viewer")
    void GIVEN_owner_WHEN_reading_SHOULD_allow() {
        StepVerifier.create(authorizer("gateway/authz/allow").authorize(getOrder(user("alice"), "42")))
                .expectComplete()
                .verify(Duration.ofSeconds(30));
    }

    @Test
    @DisplayName("GIVEN carol has no grant on order 42 WHEN she reads it SHOULD be denied by the policy")
    void GIVEN_noGrant_WHEN_reading_SHOULD_denyByPolicy() {
        assertDeniedByPolicy(authorizer("gateway/authz/allow"), getOrder(user("carol"), "42"));
    }

    @Test
    @DisplayName("GIVEN a JWT whose groups claim holds auditors WHEN bob reads order 42 SHOULD be allowed through the group grant")
    void GIVEN_groupClaim_WHEN_reading_SHOULD_allowThroughGroupGrant() {
        StepVerifier.create(authorizer("gateway/authz/allow")
                        .authorize(getOrder(jwtUser("bob", List.of("auditors")), "42")))
                .expectComplete()
                .verify(Duration.ofSeconds(30));
    }

    @Test
    @DisplayName("GIVEN a JWT without the auditors group WHEN bob reads order 42 SHOULD be denied by the policy")
    void GIVEN_noGroupClaim_WHEN_reading_SHOULD_denyByPolicy() {
        assertDeniedByPolicy(
                authorizer("gateway/authz/allow"), getOrder(jwtUser("bob", List.of("support")), "42"));
    }

    @Test
    @DisplayName("GIVEN alice owns order 42 only WHEN she reads order 99 SHOULD be denied by the policy")
    void GIVEN_otherOwner_WHEN_reading_SHOULD_denyByPolicy() {
        assertDeniedByPolicy(authorizer("gateway/authz/allow"), getOrder(user("alice"), "99"));
    }

    @Test
    @DisplayName("GIVEN a request without the order id WHEN alice reads SHOULD be denied by the policy, never allowed")
    void GIVEN_unresolvedId_WHEN_reading_SHOULD_denyByPolicy() {
        assertDeniedByPolicy(authorizer("gateway/authz/allow"), getOrder(user("alice"), null));
    }

    @Test
    @DisplayName("GIVEN a decision path no rule defines WHEN the owner reads SHOULD be denied, an undefined rule never reading as permission")
    void GIVEN_undefinedRule_WHEN_reading_SHOULD_deny() {
        assertDeniedByPolicy(authorizer("gateway/authz/undefined_rule"), getOrder(user("alice"), "42"));
    }
}
