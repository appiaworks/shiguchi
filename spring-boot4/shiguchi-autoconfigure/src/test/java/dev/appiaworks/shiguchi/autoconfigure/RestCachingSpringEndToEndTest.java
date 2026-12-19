package dev.appiaworks.shiguchi.autoconfigure;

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
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.stub.ServerCalls;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * The response cache on the {@code SPRING} provider through the whole Boot 4 gateway: entries live in
 * the application's Spring {@code CacheManager}, keyed per caller unless the rule is PUBLIC, and a
 * write drops the cached read through an epoch rather than a scan.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "shiguchi.ui.enabled=false",
            "shiguchi.graphql.enabled=false",
            "shiguchi.openapi.enabled=false",
            "shiguchi.rest.response-cache.enabled=true",
            "shiguchi.rest.response-cache.provider=SPRING",
            "shiguchi.rest.resource-etags=true",
            "shiguchi.rest.compression.enabled=true",
            "shiguchi.rest.compression.min-size=1KB",
            "management.endpoints.web.exposure.include=gateway-cache"
        })
@DisplayName("Response cache on the SPRING provider end to end (Boot 4)")
class RestCachingSpringEndToEndTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {
        /** Accepts any bearer token: the cache flush needs an authenticated caller. */
        @Bean
        ReactiveJwtDecoder jwtDecoder() {
            return token ->
                    reactor.core.publisher.Mono.just(org.springframework.security.oauth2.jwt.Jwt.withTokenValue(token)
                            .header("alg", "none")
                            .subject(token)
                            .issuedAt(java.time.Instant.now())
                            .expiresAt(java.time.Instant.now().plusSeconds(3600))
                            .build());
        }

        @Bean
        CacheManager cacheManager() {
            return new ConcurrentMapCacheManager();
        }
    }

    private static final FileDescriptor FILE = buildFile();
    private static final Descriptor ITEM = FILE.findMessageTypeByName("Item");
    private static final Descriptor GET = FILE.findMessageTypeByName("GetItem");
    private static final Descriptor UPDATE = FILE.findMessageTypeByName("UpdateItem");
    private static final Descriptor DELETE = FILE.findMessageTypeByName("DeleteItem");

    /** Calls the backend received, per method. */
    private static final Map<String, AtomicInteger> CALLS = new ConcurrentHashMap<>();

    /** Version per item id; the etag is {@code v<version>}. */
    private static final Map<String, AtomicInteger> VERSIONS = new ConcurrentHashMap<>();

    private static final Server BACKEND = startBackend();
    private static final Path PB_FILE = writeDescriptorSet();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("shiguchi.services[0].name", () -> "items");
        registry.add("shiguchi.services[0].mode", () -> "PB_FILE");
        registry.add("shiguchi.services[0].pb-descriptor-path", () -> PB_FILE.toString());
        registry.add("shiguchi.services[0].host", () -> "localhost");
        registry.add("shiguchi.services[0].port", () -> BACKEND.getPort());
        registry.add("shiguchi.services[0].cache[0].methods", () -> "Get,Big");
        registry.add("shiguchi.services[0].cache[0].ttl", () -> "60s");
        registry.add("shiguchi.services[0].cache[1].methods", () -> "Shared");
        registry.add("shiguchi.services[0].cache[1].ttl", () -> "60s");
        registry.add("shiguchi.services[0].cache[1].visibility", () -> "PUBLIC");
        registry.add("shiguchi.services[0].cache[1].shared-max-age", () -> "120s");
        registry.add("shiguchi.services[0].cache[1].stale-while-revalidate", () -> "30s");
        // Slow is cacheable, but kept out of the gateway's cache: only coalescing can save its calls.
        registry.add("shiguchi.services[0].cache[2].methods", () -> "Slow");
        registry.add("shiguchi.services[0].cache[2].ttl", () -> "60s");
        registry.add("shiguchi.services[0].cache[2].server-cache", () -> "false");
    }

    @AfterAll
    static void stop() throws IOException {
        BACKEND.shutdownNow();
        Files.deleteIfExists(PB_FILE);
    }

    private WebTestClient client;
    private String baseUrl;

    @Autowired
    private Environment environment;

    @BeforeEach
    void bindClient() {
        baseUrl = "http://localhost:" + environment.getRequiredProperty("local.server.port");
        client = WebTestClient.bindToServer()
                .responseTimeout(Duration.ofSeconds(30))
                .baseUrl(baseUrl)
                .build();
    }

    private static int calls(String method) {
        return CALLS.computeIfAbsent(method, m -> new AtomicInteger()).get();
    }

    /** Sends the GET until it is a hit: the shared store's write lands after the response. */
    private void untilHit(String uri, String authorization) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (true) {
            var request = client.get().uri(uri);
            if (authorization != null) request = request.header(HttpHeaders.AUTHORIZATION, authorization);
            String status = request.exchange()
                    .expectStatus()
                    .isOk()
                    .returnResult(String.class)
                    .getResponseHeaders()
                    .getFirst("Cache-Status");
            if ("shiguchi; hit".equals(status)) return;
            if (System.nanoTime() > deadline) throw new AssertionError(uri + " never became a hit: " + status);
        }
    }

    @Test
    @DisplayName(
            "GIVEN SPRING and an AUTO rule WHEN a second caller asks after the first is cached SHOULD not get the first's entry")
    void GIVEN_spring_auto_rule_WHEN_second_caller_asks_SHOULD_miss() {
        untilHit("/v1/items/p1", "Bearer alice");

        client.get()
                .uri("/v1/items/p1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer bob")
                .exchange()
                .expectStatus()
                .isOk()
                .expectHeader()
                .valueEquals("Cache-Status", "shiguchi; fwd=miss; stored");
    }

    @Test
    @DisplayName(
            "GIVEN SPRING and a PUBLIC rule WHEN another caller asks SHOULD share the entry, still keyed on query and X-Fields")
    void GIVEN_spring_public_rule_WHEN_another_caller_asks_SHOULD_share() {
        untilHit("/v1/shared/s1", "Bearer alice");

        client.get()
                .uri("/v1/shared/s1")
                .header(HttpHeaders.AUTHORIZATION, "Bearer bob")
                .exchange()
                .expectStatus()
                .isOk()
                .expectHeader()
                .valueEquals("Cache-Status", "shiguchi; hit");
        client.get()
                .uri("/v1/shared/s1?view=full")
                .exchange()
                .expectStatus()
                .isOk()
                .expectHeader()
                .valueEquals("Cache-Status", "shiguchi; fwd=miss; stored");
        client.get()
                .uri("/v1/shared/s1")
                .header("X-Fields", "id")
                .exchange()
                .expectStatus()
                .isOk()
                .expectHeader()
                .valueEquals("Cache-Status", "shiguchi; fwd=miss; stored");
    }

    @Test
    @DisplayName("GIVEN SPRING and a cached GET WHEN a PATCH succeeds SHOULD drop the cached read")
    void GIVEN_spring_cached_get_WHEN_patched_SHOULD_drop_cached_read() {
        untilHit("/v1/items/w1", null);

        client.patch()
                .uri("/v1/items/w1")
                .header(HttpHeaders.IF_MATCH, "\"v1\"")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\":\"changed\"}")
                .exchange()
                .expectStatus()
                .isOk();

        client.get()
                .uri("/v1/items/w1")
                .exchange()
                .expectStatus()
                .isOk()
                .expectHeader()
                .valueEquals(HttpHeaders.ETAG, "\"v2\"")
                .expectHeader()
                .valueEquals("Cache-Status", "shiguchi; fwd=miss; stored");
    }

    @Test
    @DisplayName(
            "GIVEN SPRING WHEN the gateway-cache endpoint is read and deleted SHOULD name the provider and drop every entry")
    void GIVEN_spring_WHEN_cache_endpoint_read_and_deleted_SHOULD_name_provider_and_drop() {
        untilHit("/v1/items/x1", null);

        client.get()
                .uri("/actuator/gateway-cache")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.provider")
                .isEqualTo("SPRING")
                .jsonPath("$.entries")
                .doesNotExist();
        client.delete()
                .uri("/actuator/gateway-cache")
                .header(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer ops")
                .exchange()
                .expectStatus()
                .isOk();

        client.get()
                .uri("/v1/items/x1")
                .exchange()
                .expectStatus()
                .isOk()
                .expectHeader()
                .valueEquals("Cache-Status", "shiguchi; fwd=miss; stored");
    }

    // ---------------------------------------------------------------- the gRPC backend

    /**
     * lib.Items: Get (GET /v1/items/{id}), Shared (GET /v1/shared/{id}), Big (GET /v1/big/{id}, a
     * 5 KB name), Slow (GET /v1/slow/{id}, answers after 300 ms), Update (PATCH
     * /v1/items/{item.id}, body "item", ABORTED on a stale etag) and Delete (DELETE
     * /v1/items/{id}, FAILED_PRECONDITION on a stale etag). Items carry {@code etag = v<version>}.
     */
    private static FileDescriptor buildFile() {
        try {
            FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                    .setName("lib/items.proto")
                    .setSyntax("proto3")
                    .setPackage("lib")
                    .addDependency("google/api/annotations.proto")
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Item")
                            .addField(string("id", 1))
                            .addField(string("name", 2))
                            .addField(string("etag", 3)))
                    .addMessageType(
                            DescriptorProto.newBuilder().setName("GetItem").addField(string("id", 1)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("UpdateItem")
                            .addField(FieldDescriptorProto.newBuilder()
                                    .setName("item")
                                    .setNumber(1)
                                    .setType(FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".lib.Item")
                                    .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("DeleteItem")
                            .addField(string("id", 1))
                            .addField(string("etag", 2)))
                    .addService(ServiceDescriptorProto.newBuilder()
                            .setName("Items")
                            .addMethod(method(
                                    "Get", "GetItem", HttpRule.newBuilder().setGet("/v1/items/{id}")))
                            .addMethod(method(
                                    "Shared", "GetItem", HttpRule.newBuilder().setGet("/v1/shared/{id}")))
                            .addMethod(method(
                                    "Big", "GetItem", HttpRule.newBuilder().setGet("/v1/big/{id}")))
                            .addMethod(method(
                                    "Slow", "GetItem", HttpRule.newBuilder().setGet("/v1/slow/{id}")))
                            .addMethod(method(
                                    "Update",
                                    "UpdateItem",
                                    HttpRule.newBuilder()
                                            .setPatch("/v1/items/{item.id}")
                                            .setBody("item")))
                            .addMethod(method(
                                    "Delete",
                                    "DeleteItem",
                                    HttpRule.newBuilder().setDelete("/v1/items/{id}"))))
                    .build();
            return FileDescriptor.buildFrom(proto, new FileDescriptor[] {AnnotationsProto.getDescriptor()});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static FieldDescriptorProto.Builder string(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }

    private static MethodDescriptorProto.Builder method(String name, String input, HttpRule.Builder rule) {
        return MethodDescriptorProto.newBuilder()
                .setName(name)
                .setInputType(".lib." + input)
                .setOutputType(".lib.Item")
                .setOptions(MethodOptions.newBuilder().setExtension(AnnotationsProto.http, rule.build()));
    }

    private static Path writeDescriptorSet() {
        try {
            Path path = Files.createTempFile("lib-items", ".pb");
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

    private static io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> descriptor(String name, Descriptor input) {
        return io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(MethodType.UNARY)
                .setFullMethodName("lib.Items/" + name)
                .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(input))
                .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(ITEM))
                .build();
    }

    private static String str(DynamicMessage message, String field) {
        return (String) message.getField(message.getDescriptorForType().findFieldByName(field));
    }

    private static DynamicMessage item(String id, String name) {
        int version = VERSIONS.computeIfAbsent(id, k -> new AtomicInteger(1)).get();
        return DynamicMessage.newBuilder(ITEM)
                .setField(ITEM.findFieldByName("id"), id)
                .setField(ITEM.findFieldByName("name"), name)
                .setField(ITEM.findFieldByName("etag"), "v" + version)
                .build();
    }

    private static ServerCalls.UnaryMethod<DynamicMessage, DynamicMessage> reading(
            String method, java.util.function.Function<String, String> name, long delayMillis) {
        return (request, observer) -> {
            CALLS.computeIfAbsent(method, m -> new AtomicInteger()).incrementAndGet();
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            String id = str(request, "id");
            observer.onNext(item(id, name.apply(id)));
            observer.onCompleted();
        };
    }

    private static Server startBackend() {
        ServerServiceDefinition service = ServerServiceDefinition.builder("lib.Items")
                .addMethod(descriptor("Get", GET), ServerCalls.asyncUnaryCall(reading("Get", id -> "item " + id, 0)))
                .addMethod(
                        descriptor("Shared", GET),
                        ServerCalls.asyncUnaryCall(reading("Shared", id -> "shared " + id, 0)))
                .addMethod(
                        descriptor("Big", GET), ServerCalls.asyncUnaryCall(reading("Big", id -> "x".repeat(5000), 0)))
                .addMethod(
                        descriptor("Slow", GET), ServerCalls.asyncUnaryCall(reading("Slow", id -> "slow " + id, 300)))
                .addMethod(descriptor("Update", UPDATE), ServerCalls.asyncUnaryCall((request, observer) -> {
                    CALLS.computeIfAbsent("Update", m -> new AtomicInteger()).incrementAndGet();
                    DynamicMessage changes = (DynamicMessage) request.getField(UPDATE.findFieldByName("item"));
                    String id = str(changes, "id");
                    AtomicInteger version = VERSIONS.computeIfAbsent(id, k -> new AtomicInteger(1));
                    String etag = str(changes, "etag");
                    if (!etag.isEmpty() && !etag.equals("v" + version.get())) {
                        observer.onError(Status.ABORTED
                                .withDescription("etag " + etag + " is not current")
                                .asRuntimeException());
                        return;
                    }
                    version.incrementAndGet();
                    observer.onNext(item(id, str(changes, "name")));
                    observer.onCompleted();
                }))
                .addMethod(descriptor("Delete", DELETE), ServerCalls.asyncUnaryCall((request, observer) -> {
                    String id = str(request, "id");
                    AtomicInteger version = VERSIONS.computeIfAbsent(id, k -> new AtomicInteger(1));
                    String etag = str(request, "etag");
                    if (!etag.isEmpty() && !etag.equals("v" + version.get())) {
                        observer.onError(Status.FAILED_PRECONDITION
                                .withDescription("etag " + etag + " is not current")
                                .asRuntimeException());
                        return;
                    }
                    observer.onNext(item(id, "deleted"));
                    observer.onCompleted();
                }))
                .build();
        try {
            return ServerBuilder.forPort(0).addService(service).build().start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
