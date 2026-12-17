package dev.appiaworks.shiguchi.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.api.AnnotationsProto;
import com.google.api.HttpProto;
import com.google.api.HttpRule;
import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodOptions;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import dev.appiaworks.shiguchi.gateway.ScgRouteRegistrar;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.handler.RoutePredicateHandlerMapping;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Which SCG route a request reaches, and what that route's predicates leave on the exchange: route
 * precedence between gateway-registered, configured and Java DSL routes, URI template variables,
 * unmatched paths and methods, and route removal and re-registration.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "shiguchi.ui.enabled=false",
            "shiguchi.graphql.enabled=false",
            "shiguchi.openapi.enabled=false",
            // Same order as the gateway's routes: configured definitions are read first.
            "spring.cloud.gateway.server.webflux.routes[0].id=user-same-order",
            "spring.cloud.gateway.server.webflux.routes[0].uri=no://op",
            "spring.cloud.gateway.server.webflux.routes[0].predicates[0]=Path=/v1/items/configured",
            // Matches the gateway's path but not its method: leaves its URI variable behind.
            "spring.cloud.gateway.server.webflux.routes[1].id=user-earlier-other-method",
            "spring.cloud.gateway.server.webflux.routes[1].uri=no://op",
            "spring.cloud.gateway.server.webflux.routes[1].order=-1",
            "spring.cloud.gateway.server.webflux.routes[1].predicates[0]=Path=/v1/items/{early}",
            "spring.cloud.gateway.server.webflux.routes[1].predicates[1]=Method=DELETE",
            // Behind every gateway route: must not leave anything behind.
            "spring.cloud.gateway.server.webflux.routes[2].id=user-later",
            "spring.cloud.gateway.server.webflux.routes[2].uri=no://op",
            "spring.cloud.gateway.server.webflux.routes[2].order=10000",
            "spring.cloud.gateway.server.webflux.routes[2].predicates[0]=Path=/v1/items/{late}"
        })
@DisplayName("SCG route lookup end to end (Boot 4)")
class RouteLookupEndToEndTest {

    private static final String PREFIX = "lib.Shelf/";

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {

        /** Runs ahead of the gateway's filter, which ends the chain. */
        static final class RouteProbe implements GlobalFilter, Ordered {
            @Override
            public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
                Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
                var headers = exchange.getResponse().getHeaders();
                headers.add("X-Route-Id", route.getId());
                headers.add(
                        "X-Uri-Vars",
                        new TreeMap<>(ServerWebExchangeUtils.getUriTemplateVariables(exchange)).toString());
                headers.add(
                        "X-Matched-Path",
                        String.valueOf(exchange.<Object>getAttribute(
                                ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ATTR)));
                headers.add(
                        "X-Matched-Path-Route",
                        String.valueOf(exchange.<Object>getAttribute(
                                ServerWebExchangeUtils.GATEWAY_PREDICATE_MATCHED_PATH_ROUTE_ID_ATTR)));
                return chain.filter(exchange);
            }

            @Override
            public int getOrder() {
                return Ordered.HIGHEST_PRECEDENCE;
            }
        }

        @Bean
        RouteProbe routeProbe() {
            return new RouteProbe();
        }

        @Bean
        RouteLocator dslRoutes(RouteLocatorBuilder builder) {
            return builder.routes()
                    .route(
                            "dsl-path-or-path",
                            r -> r.path("/dsl/a")
                                    .or()
                                    .path("/dsl/b")
                                    .filters(f -> f.setStatus(HttpStatus.ACCEPTED))
                                    .uri("no://op"))
                    .route(
                            "dsl-path-or-header",
                            r -> r.path("/dsl/c")
                                    .or()
                                    .header("X-Dsl", "yes")
                                    .filters(f -> f.setStatus(HttpStatus.ACCEPTED))
                                    .uri("no://op"))
                    .build();
        }
    }

    private static final String[] METHODS = {"GetItem", "GetSpecial", "PutSpecial", "GetPart"};
    private static final FileDescriptor FILE = buildFile();
    private static final Descriptor REQUEST = FILE.findMessageTypeByName("Req");
    private static final Server BACKEND = startBackend();
    private static final Path PB_FILE = writeDescriptorSet();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("shiguchi.services[0].name", () -> "shelf");
        registry.add("shiguchi.services[0].mode", () -> "PB_FILE");
        registry.add("shiguchi.services[0].pb-descriptor-path", () -> PB_FILE.toString());
        registry.add("shiguchi.services[0].host", () -> "localhost");
        registry.add("shiguchi.services[0].port", () -> BACKEND.getPort());
    }

    @AfterAll
    static void stop() throws IOException {
        BACKEND.shutdownNow();
        Files.deleteIfExists(PB_FILE);
    }

    private WebTestClient client;
    private String base;

    @Autowired
    private Environment environment;

    @Autowired
    private ScgRouteRegistrar registrar;

    @Autowired
    private RoutePredicateHandlerMapping handlerMapping;

    @Autowired
    private GrpcRouteRegistry routes;

    @BeforeEach
    void bindClient() {
        base = "http://localhost:" + environment.getRequiredProperty("local.server.port");
        client = WebTestClient.bindToServer()
                .responseTimeout(Duration.ofSeconds(30))
                .baseUrl(base)
                .build();
    }

    private WebTestClient.ResponseSpec get(String path) {
        return client.get().uri(URI.create(base + path)).exchange();
    }

    private static String id(String method, String verb, String path) {
        return PREFIX + method + "#" + verb + ":" + path;
    }

    private static void reached(WebTestClient.ResponseSpec response, String routeId, String vars, String matched) {
        response.expectHeader()
                .valueEquals("X-Route-Id", routeId)
                .expectHeader()
                .valueEquals("X-Uri-Vars", vars)
                .expectHeader()
                .valueEquals("X-Matched-Path", matched)
                .expectHeader()
                .valueEquals("X-Matched-Path-Route", routeId);
    }

    @Test
    @DisplayName("GIVEN the gateway auto-configuration WHEN started SHOULD look routes up path first")
    void given_autoConfiguration_when_started_should_usePathFirstLookup() {
        assertThat(handlerMapping.getClass().getSimpleName()).isEqualTo("PathFirstRoutePredicateHandlerMapping");
    }

    @Test
    @DisplayName("GIVEN a templated binding WHEN called SHOULD reach its route and keep earlier routes' variables only")
    void given_templatedBinding_when_called_should_reachItsRoute() {
        var response = get("/v1/items/i1");

        response.expectStatus().isOk().expectBody().jsonPath("$.name").isEqualTo("i1");
        reached(get("/v1/items/i1"), id("GetItem", "GET", "/v1/items/{name}"), "{early=i1}", "/v1/items/*");
    }

    @Test
    @DisplayName("GIVEN a literal and a templated binding WHEN the literal is called SHOULD keep registration order")
    void given_literalAndTemplate_when_literalCalled_should_keepRegistrationOrder() {
        reached(get("/v1/items/special"), id("GetItem", "GET", "/v1/items/{name}"), "{early=special}", "/v1/items/*");
    }

    @Test
    @DisplayName("GIVEN two methods on one path WHEN each verb is used SHOULD reach the route of the verb")
    void given_twoVerbsOnOnePath_when_called_should_reachRouteOfVerb() {
        var put = client.put()
                .uri("/v1/items/special")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .bodyValue("{}")
                .exchange();

        put.expectStatus().isOk();
        put.expectHeader().valueEquals("X-Route-Id", id("PutSpecial", "PUT", "/v1/items/special"));
    }

    @Test
    @DisplayName("GIVEN a nested template WHEN called SHOULD reach its route")
    void given_nestedTemplate_when_called_should_reachItsRoute() {
        reached(
                get("/v1/items/i1/parts/p2"),
                id("GetPart", "GET", "/v1/items/{name}/parts/{part}"),
                "{}",
                "/v1/items/*/parts/*");
    }

    @Test
    @DisplayName("GIVEN an encoded literal segment WHEN called SHOULD match as the path pattern does")
    void given_encodedSegments_when_called_should_matchLikePathPattern() {
        reached(get("/v1/items/a%20b"), id("GetItem", "GET", "/v1/items/{name}"), "{early=a b}", "/v1/items/*");
        get("/v1/it%65ms/i1").expectHeader().valueEquals("X-Route-Id", id("GetItem", "GET", "/v1/items/{name}"));
    }

    @Test
    @DisplayName("GIVEN configured routes WHEN they overlap a gateway route SHOULD be ordered as before")
    void given_configuredRoute_when_overlapping_should_keepOrder() {
        get("/v1/items/configured").expectHeader().valueEquals("X-Route-Id", "user-same-order");
    }

    @Test
    @DisplayName("GIVEN Java DSL routes joined with or() WHEN only the second predicate holds SHOULD still match")
    void given_dslOrRoute_when_secondBranchHolds_should_match() {
        get("/dsl/a").expectHeader().valueEquals("X-Route-Id", "dsl-path-or-path");
        get("/dsl/b").expectHeader().valueEquals("X-Route-Id", "dsl-path-or-path");
        client.get()
                .uri("/dsl/elsewhere")
                .header("X-Dsl", "yes")
                .exchange()
                .expectHeader()
                .valueEquals("X-Route-Id", "dsl-path-or-header");
    }

    @Test
    @DisplayName("GIVEN no matching path or method WHEN called SHOULD answer 404")
    void given_noMatch_when_called_should_answer404() {
        get("/v1/nothing").expectStatus().isNotFound();
        get("/v1/items").expectStatus().isNotFound();
        get("/v1/items/i1/parts").expectStatus().isNotFound();
        // No method predicate on user-later, so it takes what the gateway routes' methods refuse.
        client.post().uri("/v1/items/i1").exchange().expectHeader().valueEquals("X-Route-Id", "user-later");
        client.post().uri("/v1/items/i1/parts/p2").exchange().expectStatus().isNotFound();
    }

    @Test
    @DisplayName("GIVEN routes are removed and registered again WHEN called SHOULD follow the current route table")
    void given_routesRefreshed_when_called_should_followCurrentTable() {
        ServiceEndpointContext context = routes.contextByServiceName("shelf").orElseThrow();
        String part = "/v1/items/i1/parts/p2";
        try {
            registrar.deregister(context);
            awaitStatus(part, HttpStatus.NOT_FOUND);
        } finally {
            registrar.register(context);
        }
        awaitStatus(part, HttpStatus.OK);
        reached(get(part), id("GetPart", "GET", "/v1/items/{name}/parts/{part}"), "{}", "/v1/items/*/parts/*");
    }

    /** SCG rebuilds its route table after the refresh event, not within the call that publishes it. */
    private void awaitStatus(String path, HttpStatus expected) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        int status;
        do {
            status = get(path).returnResult(String.class).getStatus().value();
        } while (status != expected.value() && System.nanoTime() < deadline);
        org.assertj.core.api.Assertions.assertThat(status).isEqualTo(expected.value());
    }

    // ---------------------------------------------------------------- the gRPC backend

    /** lib.Shelf: every method takes and answers Req{name, part}; the backend echoes the request. */
    private static FileDescriptor buildFile() {
        try {
            FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                    .setName("lib/shelf.proto")
                    .setSyntax("proto3")
                    .setPackage("lib")
                    .addDependency("google/api/annotations.proto")
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Req")
                            .addField(scalar("name", 1))
                            .addField(scalar("part", 2)))
                    .addService(ServiceDescriptorProto.newBuilder()
                            .setName("Shelf")
                            .addMethod(method("GetItem", HttpRule.newBuilder().setGet("/v1/items/{name}")))
                            .addMethod(
                                    method("GetSpecial", HttpRule.newBuilder().setGet("/v1/items/special")))
                            .addMethod(method(
                                    "PutSpecial",
                                    HttpRule.newBuilder()
                                            .setPut("/v1/items/special")
                                            .setBody("*")))
                            .addMethod(
                                    method("GetPart", HttpRule.newBuilder().setGet("/v1/items/{name}/parts/{part}"))))
                    .build();
            return FileDescriptor.buildFrom(proto, new FileDescriptor[] {AnnotationsProto.getDescriptor()});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static MethodDescriptorProto.Builder method(String name, HttpRule.Builder rule) {
        return MethodDescriptorProto.newBuilder()
                .setName(name)
                .setInputType(".lib.Req")
                .setOutputType(".lib.Req")
                .setOptions(MethodOptions.newBuilder().setExtension(AnnotationsProto.http, rule.build()));
    }

    private static FieldDescriptorProto.Builder scalar(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }

    private static Path writeDescriptorSet() {
        try {
            Path path = Files.createTempFile("lib-shelf-lookup", ".pb");
            FileDescriptorSet set = FileDescriptorSet.newBuilder()
                    .addFile(DescriptorProtos.getDescriptor().toProto())
                    .addFile(HttpProto.getDescriptor().toProto())
                    .addFile(AnnotationsProto.getDescriptor().toProto())
                    .addFile(FILE.toProto())
                    .build();
            Files.write(path, set.toByteArray());
            return path;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Server startBackend() {
        ServerServiceDefinition.Builder service = ServerServiceDefinition.builder("lib.Shelf");
        for (String name : METHODS) {
            io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> md =
                    io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                            .setType(MethodType.UNARY)
                            .setFullMethodName("lib.Shelf/" + name)
                            .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(REQUEST))
                            .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(REQUEST))
                            .build();
            service.addMethod(md, ServerCalls.asyncUnaryCall((request, observer) -> {
                observer.onNext(request);
                observer.onCompleted();
            }));
        }
        try {
            return ServerBuilder.forPort(0).addService(service.build()).build().start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
