package dev.appiaworks.shiguchi.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.api.AnnotationsProto;
import com.google.api.HttpBody;
import com.google.api.HttpBodyProto;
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
import dev.appiaworks.shiguchi.authz.GatewayAuthorizer;
import dev.appiaworks.shiguchi.rest.RestBodyCodec;
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCallHandler;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/** An ambiguous request body is answered 400 on every REST request path, and never reaches the backend. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "shiguchi.ui.enabled=false",
            "shiguchi.graphql.enabled=false",
            "shiguchi.openapi.enabled=false",
            "shiguchi.rest.csv.enabled=true"
        })
@DisplayName("Ambiguous request bodies on the REST surface end to end (Boot 4)")
class RestAmbiguousBodyEndToEndTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {
        @Bean
        GatewayAuthorizer recordingAuthorizer() {
            return request -> {
                SEEN_BODY.set(request.body());
                return Mono.empty();
            };
        }

        /** A binary-looking codec: {@code userId|child.userId}. */
        @Bean
        RestBodyCodec pipeCodec() {
            return new RestBodyCodec() {
                @Override
                public String mediaType() {
                    return "application/x-pipe";
                }

                @Override
                public boolean supports(String mediaType) {
                    return mediaType().equals(mediaType);
                }

                @Override
                public Map<String, Object> decode(byte[] body, Descriptor requestType) {
                    String[] parts = new String(body, StandardCharsets.UTF_8).split("\\|", -1);
                    return Map.of("userId", parts[0], "child", Map.of("userId", parts[1]));
                }

                @Override
                public byte[] encode(Map<String, Object> response, Descriptor responseType) {
                    return "ok".getBytes(StandardCharsets.UTF_8);
                }
            };
        }
    }

    private static final AtomicReference<String> SEEN_BODY = new AtomicReference<>();
    private static final AtomicInteger BACKEND_CALLS = new AtomicInteger();

    private static final FileDescriptor FILE = buildFile();
    private static final Descriptor REQUEST = FILE.findMessageTypeByName("Req");
    private static final Descriptor RESPONSE = FILE.findMessageTypeByName("Res");
    private static final Descriptor PAGED = FILE.findMessageTypeByName("Paged");
    private static final Server BACKEND = startBackend();
    private static final Path PB_FILE = writeDescriptorSet();

    @org.springframework.test.context.DynamicPropertySource
    static void backend(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("shiguchi.services[0].name", () -> "things");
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

    private WebClient client;

    @Autowired
    private Environment environment;

    @BeforeEach
    void setup() {
        client = WebClient.create("http://localhost:" + environment.getRequiredProperty("local.server.port"));
        BACKEND_CALLS.set(0);
        SEEN_BODY.set(null);
    }

    static String[] bodies() {
        return new String[] {
            "{\"userId\":\"a\",\"userId\":\"b\"}",
            "{\"userId\":\"a\",\"user_id\":\"b\"}",
            "{\"user_id\":null,\"userId\":\"b\"}",
            "{\"userId\":\"a\",\"user_id\":null}",
            "{\"child\":{\"userId\":\"a\",\"user_id\":\"b\"}}",
            "{\"unknown\":{\"k\":1,\"k\":2}}",
            "{\"userId\":\"a\"} {\"userId\":\"b\"}",
        };
    }

    /** Unary direct, unary on the Map path, server streaming, response_body and HttpBody output. */
    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> routes() {
        return java.util.stream.Stream.of("/v1/direct", "/v1/paged", "/v1/stream", "/v1/field", "/v1/raw-out")
                .flatMap(path -> java.util.Arrays.stream(bodies())
                        .map(body -> org.junit.jupiter.params.provider.Arguments.of(path, body)));
    }

    @ParameterizedTest
    @MethodSource("routes")
    @DisplayName("GIVEN an ambiguous JSON body WHEN posted SHOULD answer 400 without calling the backend")
    void given_ambiguousBody_when_posted_should_answer400(String path, String body) {
        assertThat(status(path, "application/json", body)).isEqualTo(400);
        assertThat(BACKEND_CALLS.get()).isZero();
    }

    @ParameterizedTest
    @MethodSource("bodies")
    @DisplayName("GIVEN an ambiguous NDJSON line WHEN uploaded SHOULD answer 400")
    void given_ambiguousLine_when_uploaded_should_answer400(String body) {
        assertThat(status("/v1/upload", "application/x-ndjson", body + "\n")).isEqualTo(400);
    }

    @ParameterizedTest
    @MethodSource("routes")
    @DisplayName("GIVEN an unambiguous JSON body WHEN posted SHOULD reach the backend")
    void given_unambiguousBody_when_posted_should_reachBackend(String path, String ignored) {
        assertThat(status(path, "application/json", "{\"userId\":\"a\",\"child\":{\"user_id\":\"b\"}}"))
                .isEqualTo(200);
        assertThat(BACKEND_CALLS.get()).isOne();
    }

    @Test
    @DisplayName("GIVEN a codec request WHEN authorizing SHOULD show the authorizer the decoded body as JSON")
    void given_codecRequest_when_authorized_should_exposeDecodedJson() {
        assertThat(status("/v1/direct", "application/x-pipe", "a|b")).isEqualTo(200);
        assertThat(SEEN_BODY.get()).contains("\"userId\":\"a\"").contains("\"child\":{\"userId\":\"b\"}");
    }

    @Test
    @DisplayName("GIVEN an empty codec request WHEN authorizing SHOULD show an empty body")
    void given_emptyCodecRequest_when_authorized_should_exposeEmptyBody() {
        assertThat(status("/v1/direct", "application/x-pipe", "")).isEqualTo(200);
        assertThat(SEEN_BODY.get()).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("bodies")
    @DisplayName("GIVEN an ambiguous JSON body and a CSV stream response WHEN posted SHOULD answer 400")
    void given_ambiguousBodyAndCsvStream_when_posted_should_answer400(String body) {
        Integer status = client.post()
                .uri("/v1/stream")
                .header("content-type", "application/json")
                .header("accept", "text/csv")
                .bodyValue(body.getBytes(StandardCharsets.UTF_8))
                .exchangeToMono(r -> r.releaseBody().thenReturn(r.statusCode().value()))
                .block(Duration.ofSeconds(30));
        assertThat(status).isEqualTo(400);
        assertThat(BACKEND_CALLS.get()).isZero();
    }

    @Test
    @DisplayName("GIVEN a CSV request body WHEN posted SHOULD answer 400 before authorizing")
    void given_csvRequest_when_posted_should_answer400() {
        assertThat(status("/v1/direct", "text/csv", "userId\na\n")).isEqualTo(400);
        assertThat(SEEN_BODY.get()).isNull();
        assertThat(BACKEND_CALLS.get()).isZero();
    }

    private int status(String path, String contentType, String body) {
        return client.post()
                .uri(path)
                .header("content-type", contentType)
                .bodyValue(body.getBytes(StandardCharsets.UTF_8))
                .exchangeToMono(r -> r.releaseBody().thenReturn(r.statusCode().value()))
                .block(Duration.ofSeconds(30));
    }

    // ------------------------------------------------------------------ fixtures

    private static MethodDescriptorProto.Builder method(String name, String output, String path) {
        return MethodDescriptorProto.newBuilder()
                .setName(name)
                .setInputType(".amb.Req")
                .setOutputType(output)
                .setOptions(MethodOptions.newBuilder()
                        .setExtension(
                                AnnotationsProto.http,
                                HttpRule.newBuilder()
                                        .setPost(path)
                                        .setBody("*")
                                        .setResponseBody(name.equals("Field") ? "name" : "")
                                        .build()));
    }

    private static FieldDescriptorProto.Builder field(String name, int number, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }

    private static FileDescriptor buildFile() {
        try {
            FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                    .setName("amb/things.proto")
                    .setPackage("amb")
                    .setSyntax("proto3")
                    .addDependency("google/api/annotations.proto")
                    .addDependency("google/api/httpbody.proto")
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Req")
                            .addField(field("user_id", 1, FieldDescriptorProto.Type.TYPE_STRING))
                            .addField(field("child", 2, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".amb.Req")))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Res")
                            .addField(field("name", 1, FieldDescriptorProto.Type.TYPE_STRING)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("PageInfo")
                            .addField(field("next_page_token", 1, FieldDescriptorProto.Type.TYPE_STRING)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Paged")
                            .addField(field("page_info", 1, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".amb.PageInfo")))
                    .addService(ServiceDescriptorProto.newBuilder()
                            .setName("Things")
                            .addMethod(method("Direct", ".amb.Res", "/v1/direct"))
                            .addMethod(method("Paged", ".amb.Paged", "/v1/paged"))
                            .addMethod(
                                    method("Stream", ".amb.Res", "/v1/stream").setServerStreaming(true))
                            .addMethod(method("Field", ".amb.Res", "/v1/field"))
                            .addMethod(method("RawOut", ".google.api.HttpBody", "/v1/raw-out"))
                            .addMethod(
                                    method("Upload", ".amb.Res", "/v1/upload").setClientStreaming(true)))
                    .build();
            return FileDescriptor.buildFrom(
                    proto, new FileDescriptor[] {AnnotationsProto.getDescriptor(), HttpBodyProto.getDescriptor()});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path writeDescriptorSet() {
        try {
            Path path = Files.createTempFile("amb-things", ".pb");
            FileDescriptorSet set = FileDescriptorSet.newBuilder()
                    .addFile(DescriptorProtos.getDescriptor().toProto())
                    .addFile(HttpProto.getDescriptor().toProto())
                    .addFile(AnnotationsProto.getDescriptor().toProto())
                    .addFile(com.google.protobuf.AnyProto.getDescriptor().toProto())
                    .addFile(HttpBodyProto.getDescriptor().toProto())
                    .addFile(FILE.toProto())
                    .build();
            Files.write(path, set.toByteArray());
            return path;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Server startBackend() {
        ServerServiceDefinition service = ServerServiceDefinition.builder("amb.Things")
                .addMethod(rpc("Direct", MethodType.UNARY, RESPONSE), unary(RESPONSE))
                .addMethod(rpc("Paged", MethodType.UNARY, PAGED), unary(PAGED))
                .addMethod(rpc("Stream", MethodType.SERVER_STREAMING, RESPONSE), serverStream())
                .addMethod(rpc("Field", MethodType.UNARY, RESPONSE), unary(RESPONSE))
                .addMethod(rpc("RawOut", MethodType.UNARY, HttpBody.getDescriptor()), unary(HttpBody.getDescriptor()))
                .addMethod(rpc("Upload", MethodType.CLIENT_STREAMING, RESPONSE), upload())
                .build();
        try {
            return ServerBuilder.forPort(0).addService(service).build().start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> rpc(
            String name, MethodType type, Descriptor output) {
        return io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(type)
                .setFullMethodName("amb.Things/" + name)
                .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(REQUEST))
                .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(output))
                .build();
    }

    private static void reply(StreamObserver<DynamicMessage> observer, Descriptor output) {
        observer.onNext(DynamicMessage.getDefaultInstance(output));
        observer.onCompleted();
    }

    private static ServerCallHandler<DynamicMessage, DynamicMessage> unary(Descriptor output) {
        return ServerCalls.asyncUnaryCall((request, observer) -> {
            BACKEND_CALLS.incrementAndGet();
            reply(observer, output);
        });
    }

    private static ServerCallHandler<DynamicMessage, DynamicMessage> serverStream() {
        return ServerCalls.asyncServerStreamingCall((request, observer) -> {
            BACKEND_CALLS.incrementAndGet();
            reply(observer, RESPONSE);
        });
    }

    private static ServerCallHandler<DynamicMessage, DynamicMessage> upload() {
        return ServerCalls.asyncClientStreamingCall(observer -> new StreamObserver<>() {
            @Override
            public void onNext(DynamicMessage value) {
                BACKEND_CALLS.incrementAndGet();
            }

            @Override
            public void onError(Throwable t) {}

            @Override
            public void onCompleted() {
                reply(observer, RESPONSE);
            }
        });
    }
}
