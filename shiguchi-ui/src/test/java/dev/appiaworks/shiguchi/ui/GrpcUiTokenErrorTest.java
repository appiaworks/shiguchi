package dev.appiaworks.shiguchi.ui;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import dev.appiaworks.protobuf.extras.serde.WireJsonTranscoder;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.OpenApiConfig;
import dev.appiaworks.shiguchi.gateway.GrpcMetadataPopulator;
import dev.appiaworks.shiguchi.grpc.GrpcDescriptorCache;
import dev.appiaworks.shiguchi.rest.GrpcRequestBuilder;
import dev.appiaworks.shiguchi.rest.ReactiveGrpcDispatcher;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.serde.DynamicProtoSerde;
import dev.appiaworks.shiguchi.serde.SerdeSelector;
import dev.appiaworks.shiguchi.serde.StaticSerdeDetector;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunctions;

/** The console's token endpoint must not echo the identity provider's response to the browser. */
@DisplayName("GrpcUiController client_credentials errors")
class GrpcUiTokenErrorTest {

    private HttpServer tokenServer;

    @AfterEach
    void stop() {
        if (tokenServer != null) {
            tokenServer.stop(0);
        }
    }

    @Test
    @DisplayName("GIVEN a rejecting identity provider WHEN exchanging SHOULD return a generic message without its body")
    void given_rejectingProvider_when_exchanging_should_returnGenericMessage() throws Exception {
        tokenServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        tokenServer.createContext("/token", exchange -> {
            byte[] bytes = "{\"error\":\"internal-idp-detail-9f3\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        tokenServer.start();
        var flow = new OpenApiConfig.SecuritySchemeConfig.OAuthFlowConfig();
        flow.setTokenUrl("http://localhost:" + tokenServer.getAddress().getPort() + "/token");
        var scheme = new OpenApiConfig.SecuritySchemeConfig();
        scheme.setType("oauth2");
        scheme.setClientCredentials(flow);
        var props = new GatewayProperties();
        props.getOpenapi().getSecuritySchemes().put("idp", scheme);
        var registry = new GrpcRouteRegistry();
        var serde = new SerdeSelector(new StaticSerdeDetector(), new DynamicProtoSerde(new GrpcDescriptorCache()));
        var dispatcher = new ReactiveGrpcDispatcher(
                new GrpcRequestBuilder(), serde, new GrpcDescriptorCache(), new WireJsonTranscoder(), props);
        var service = new GrpcUiService(
                new GrpcUiSchemaBuilder(registry),
                dispatcher,
                registry,
                props,
                "/swagger-ui.html",
                "/graphiql",
                false,
                "/push",
                "/actuator",
                new MockEnvironment());
        var controller = new GrpcUiController(service, new GrpcMetadataPopulator(props));
        var client = WebTestClient.bindToRouterFunction(RouterFunctions.route()
                        .POST("/api/auth/{scheme}/token", controller::handleClientCredentials)
                        .build())
                .configureClient()
                .responseTimeout(Duration.ofSeconds(30))
                .build();

        client.post()
                .uri("/api/auth/idp/token")
                .bodyValue(Map.of("clientId", "cid", "clientSecret", "s"))
                .exchange()
                .expectStatus()
                .isBadRequest()
                .expectBody(String.class)
                .value(body -> assertThat(body)
                        .contains(GrpcUiService.TOKEN_ERROR_MESSAGE)
                        .doesNotContain("internal-idp-detail-9f3")
                        .doesNotContain("500"));
    }
}
