package dev.appiaworks.shiguchi.sample.openfga;

import dev.appiaworks.shiguchi.authz.AuthorizationRequest;
import dev.appiaworks.shiguchi.authz.ScopeGatewayAuthorizer;
import dev.appiaworks.shiguchi.routing.AuthzRuleDefinition;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import io.grpc.MethodDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import reactor.test.StepVerifier;

/**
 * {@link OpenFgaGatewayAuthorizer} against a real OpenFGA in a container, set up as the README does: the
 * model from step 2 ({@code model.json}, the DSL in JSON form) and the tuples from step 3. Checks what a
 * stub cannot: the computed {@code viewer: ... or owner} relation, and group membership that exists only
 * as a contextual tuple from the JWT {@code groups} claim.
 *
 * <p>Every deny case gives the caller the route's scope and an order id, and the assertions check the
 * message: "Not permitted" means OpenFGA was asked and said no, so a deny from the scope gate or the
 * missing-id check cannot pass for one.
 */
class OpenFgaGatewayAuthorizerIntegrationTest {

    private static final String IMAGE = "openfga/openfga:v1.23.0";
    private static final String SCOPE = "orders:read";
    private static final Duration WAIT = Duration.ofSeconds(30);

    private static final HttpClient HTTP =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static GenericContainer<?> openFga;
    private static OpenFgaGatewayAuthorizer authorizer;

    @BeforeAll
    static void startOpenFga() throws Exception {
        openFga = new GenericContainer<>(IMAGE)
                .withCommand("run")
                .withExposedPorts(8080)
                .waitingFor(Wait.forHttp("/healthz").forPort(8080));
        openFga.start();
        String apiUrl = "http://" + openFga.getHost() + ":" + openFga.getMappedPort(8080);

        String storeId = field(post(apiUrl + "/stores", "{\"name\":\"gateway-demo\"}"), "id");
        String modelId = field(
                post(apiUrl + "/stores/" + storeId + "/authorization-models", resource("/model.json")),
                "authorization_model_id");
        // README step 3: alice owns order 42; the auditors group may view it. Bob's membership in
        // auditors is not written: it arrives per request, from his token.
        post(apiUrl + "/stores/" + storeId + "/write", """
                {"authorization_model_id":"%s","writes":{"tuple_keys":[
                  {"user":"user:alice","relation":"owner","object":"order:42"},
                  {"user":"group:auditors#member","relation":"viewer","object":"order:42"}
                ]}}""".formatted(modelId));

        OpenFgaAuthzProperties props = new OpenFgaAuthzProperties();
        props.setEnabled(true);
        props.setApiUrl(apiUrl);
        props.setStoreId(storeId);
        props.setAuthorizationModelId(modelId);
        // Generous: CI runners are slow, and a timeout would fail closed and read as a deny.
        props.setTimeout(Duration.ofSeconds(10));
        // The client as the application builds it.
        authorizer = new OpenFgaGatewayAuthorizer(
                new ScopeGatewayAuthorizer(), new SampleOpenFgaAuthzApplication().openFgaClient(props), props);
    }

    @AfterAll
    static void stopOpenFga() {
        if (openFga != null) {
            openFga.stop();
        }
    }

    private static String post(String url, String json) throws IOException, InterruptedException {
        HttpResponse<String> response = HTTP.send(
                HttpRequest.newBuilder(URI.create(url))
                        .timeout(WAIT)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("POST " + url + " answered " + response.statusCode() + ": "
                    + response.body());
        }
        return response.body();
    }

    private static String field(String json, String name) {
        Matcher matcher = Pattern.compile("\"" + name + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        if (!matcher.find()) {
            throw new IllegalStateException("no " + name + " in " + json);
        }
        return matcher.group(1);
    }

    private static String resource(String name) throws IOException {
        try (InputStream in = OpenFgaGatewayAuthorizerIntegrationTest.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static RouteDefinition orderRoute(String httpMethod, String relation) {
        return RouteDefinition.builder(
                        "orders.OrderService", "GetOrder", MethodDescriptor.MethodType.UNARY, "localhost:50051")
                .httpBinding(httpMethod, "/v1/orders/{orderId}")
                .authScopes(List.of(SCOPE))
                .authzRules(List.of(new AuthzRuleDefinition("order", relation, "order_id")))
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

    private static AuthorizationRequest read(Authentication caller, String orderId) {
        return AuthorizationRequest.of(orderRoute("GET", "viewer"), caller, Map.of("orderId", orderId));
    }

    private static void assertAllowed(AuthorizationRequest request) {
        StepVerifier.create(authorizer.authorize(request)).expectComplete().verify(WAIT);
    }

    private static void assertNotPermitted(AuthorizationRequest request, String reason) {
        StepVerifier.create(authorizer.authorize(request))
                .expectErrorMatches(e -> e instanceof AccessDeniedException && e.getMessage().equals(reason))
                .verify(WAIT);
    }

    @Test
    @DisplayName("GIVEN alice owns order 42 WHEN she reads it SHOULD be allowed through the computed viewer-or-owner relation")
    void GIVEN_owner_WHEN_reading_SHOULD_allowThroughComputedRelation() {
        assertAllowed(read(user("alice"), "42"));
    }

    @Test
    @DisplayName("GIVEN carol has no relation to order 42 WHEN she reads it SHOULD not be permitted by OpenFGA")
    void GIVEN_noRelation_WHEN_reading_SHOULD_notBePermitted() {
        assertNotPermitted(read(user("carol"), "42"), "Not permitted: viewer on order:42");
    }

    @Test
    @DisplayName("GIVEN a JWT whose groups claim holds auditors WHEN bob reads order 42 SHOULD be allowed through the contextual tuple")
    void GIVEN_groupClaim_WHEN_reading_SHOULD_allowThroughContextualTuple() {
        assertAllowed(read(jwtUser("bob", List.of("auditors")), "42"));
    }

    @Test
    @DisplayName("GIVEN a JWT without the auditors group WHEN bob reads order 42 SHOULD not be permitted by OpenFGA")
    void GIVEN_noGroupClaim_WHEN_reading_SHOULD_notBePermitted() {
        assertNotPermitted(read(jwtUser("bob", List.of("support")), "42"), "Not permitted: viewer on order:42");
    }

    @Test
    @DisplayName("GIVEN bob views order 42 through auditors WHEN he deletes it as owner SHOULD not be permitted by OpenFGA")
    void GIVEN_viewerOnly_WHEN_actingAsOwner_SHOULD_notBePermitted() {
        AuthorizationRequest delete = AuthorizationRequest.of(
                orderRoute("DELETE", "owner"), jwtUser("bob", List.of("auditors")), Map.of("orderId", "42"));
        assertNotPermitted(delete, "Not permitted: owner on order:42");
    }

    @Test
    @DisplayName("GIVEN alice owns order 42 only WHEN she reads order 99 SHOULD not be permitted by OpenFGA")
    void GIVEN_otherOrder_WHEN_reading_SHOULD_notBePermitted() {
        assertNotPermitted(read(user("alice"), "99"), "Not permitted: viewer on order:99");
    }
}
