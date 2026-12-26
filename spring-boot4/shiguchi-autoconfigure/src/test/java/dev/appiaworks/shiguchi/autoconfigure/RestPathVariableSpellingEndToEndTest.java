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
import dev.appiaworks.shiguchi.authz.GatewayAuthorizer;
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCallHandler;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/** A snake_case path variable reaches the backend, with and without {@code page_info} in the response. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"shiguchi.ui.enabled=false", "shiguchi.graphql.enabled=false", "shiguchi.openapi.enabled=false"})
@DisplayName("Path variable spelling on the REST surface end to end (Boot 4)")
class RestPathVariableSpellingEndToEndTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {
        @Bean
        GatewayAuthorizer recordingAuthorizer() {
            return request -> {
                SEEN_BY_AUTHORIZER.set(Map.copyOf(request.arguments()));
                return Mono.empty();
            };
        }
    }

    private static final AtomicReference<Map<String, Object>> SEEN_BY_AUTHORIZER = new AtomicReference<>();

    private static final FileDescriptor FILE = buildFile();
    private static final Descriptor REQUEST = FILE.findMessageTypeByName("ListMessagesRequest");
    private static final Descriptor RESPONSE = FILE.findMessageTypeByName("ListMessagesResponse");
    private static final Descriptor CHANNEL = FILE.findMessageTypeByName("Channel");
    private static final AtomicReference<String> RECEIVED = new AtomicReference<>();
    private static final Server BACKEND = startBackend();
    private static final Path PB_FILE = writeDescriptorSet();

    @org.springframework.test.context.DynamicPropertySource
    static void backend(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("shiguchi.services[0].name", () -> "messages");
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
        RECEIVED.set(null);
    }

    private String receivedAfterGet(String uri) {
        client.get().uri(uri).retrieve().bodyToMono(String.class).block(Duration.ofSeconds(30));
        return RECEIVED.get();
    }

    @Test
    @DisplayName("GIVEN /v1/channels/{channel_id}/messages and a page_info response WHEN sent SHOULD pass the id")
    void given_pageInfoResponse_when_sent_should_passPathVariable() {
        assertThat(receivedAfterGet("/v1/channels/A/messages")).isEqualTo("A");
    }

    @Test
    @DisplayName("GIVEN a path variable and either query spelling WHEN sent SHOULD pass the path value")
    void given_queryRepeatingPathField_when_sent_should_passPathVariable() {
        assertThat(receivedAfterGet("/v1/channels/A/messages?channelId=B")).isEqualTo("A");
        assertThat(receivedAfterGet("/v1/channels/A/messages?channel_id=B")).isEqualTo("A");
    }

    @Test
    @DisplayName("GIVEN a response without page_info WHEN the query repeats the path field SHOULD pass the path value")
    void given_noPageInfo_when_queryRepeatsPathField_should_passPathVariable() {
        assertThat(receivedAfterGet("/v1/channels/A")).isEqualTo("A");
        assertThat(receivedAfterGet("/v1/channels/A?channelId=B")).isEqualTo("A");
        assertThat(receivedAfterGet("/v1/channels/A?channel_id=B")).isEqualTo("A");
    }

    @Test
    @DisplayName(
            "GIVEN a body \"*\" route without page_info WHEN the body names the path field SHOULD pass the path value")
    void given_noPageInfo_when_bodyNamesPathField_should_passPathVariable() {
        for (String body : new String[] {"{\"channelId\":\"B\"}", "{\"channel_id\":\"B\"}"}) {
            RECEIVED.set(null);
            client.post()
                    .uri("/v1/channels/A")
                    .header("content-type", "application/json")
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block(Duration.ofSeconds(30));
            assertThat(RECEIVED.get()).as(body).isEqualTo("A");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/messages", "/v1/channel"})
    @DisplayName("GIVEN no path variable and two differing values for one field WHEN sent SHOULD answer 400")
    void given_differingQuerySpellings_when_sent_should_reject(String path) {
        for (String query : new String[] {"?channel_id=X&channelId=Y", "?channelId=Y&channel_id=X"}) {
            assertThat(status(path + query)).as(query).isEqualTo(400);
        }
        assertThat(RECEIVED.get()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/messages", "/v1/channel"})
    @DisplayName("GIVEN no path variable and agreeing values under both spellings WHEN sent SHOULD pass the value")
    void given_agreeingQuerySpellings_when_sent_should_passValue(String path) {
        assertThat(receivedAfterGet(path + "?channel_id=X&channelId=X")).isEqualTo("X");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/messages?channel_id=X", "/v1/channel?channel_id=X", "/v1/channel?channelId=X"})
    @DisplayName("GIVEN a query under one spelling WHEN authorizing SHOULD show the authorizer both spellings")
    void given_oneQuerySpelling_when_authorized_should_exposeBoth(String uri) {
        assertThat(receivedAfterGet(uri)).isEqualTo("X");
        assertThat(SEEN_BY_AUTHORIZER.get()).containsEntry("channel_id", "X").containsEntry("channelId", "X");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "&fields=channel_id"})
    @DisplayName("GIVEN ?channel_id.= beside ?channel_id= WHEN sent SHOULD pass the latter's value")
    void given_trailingDotName_when_sent_should_ignoreIt(String suffix) {
        assertThat(receivedAfterGet("/v1/channel?channel_id=mine&channel_id.=victim" + suffix))
                .isEqualTo("mine");
    }

    private int status(String uri) {
        return client.get()
                .uri(uri)
                .exchangeToMono(r -> r.releaseBody().thenReturn(r.statusCode().value()))
                .block(Duration.ofSeconds(30));
    }

    // ------------------------------------------------------------------ fixtures

    private static MethodDescriptorProto method(String name, String output, HttpRule.Builder rule) {
        return MethodDescriptorProto.newBuilder()
                .setName(name)
                .setInputType(".pv.ListMessagesRequest")
                .setOutputType(output)
                .setOptions(MethodOptions.newBuilder().setExtension(AnnotationsProto.http, rule.build()))
                .build();
    }

    private static FieldDescriptorProto string(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .build();
    }

    private static FileDescriptor buildFile() {
        try {
            FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                    .setName("pv/messages.proto")
                    .setPackage("pv")
                    .setSyntax("proto3")
                    .addDependency("google/api/annotations.proto")
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("ListMessagesRequest")
                            .addField(string("channel_id", 1)))
                    .addMessageType(
                            DescriptorProto.newBuilder().setName("PageInfo").addField(string("next_page_token", 1)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("ListMessagesResponse")
                            .addField(FieldDescriptorProto.newBuilder()
                                    .setName("page_info")
                                    .setNumber(1)
                                    .setType(FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".pv.PageInfo")
                                    .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)))
                    .addMessageType(
                            DescriptorProto.newBuilder().setName("Channel").addField(string("channel_id", 1)))
                    .addService(ServiceDescriptorProto.newBuilder()
                            .setName("Messages")
                            .addMethod(method(
                                    "ListMessages",
                                    ".pv.ListMessagesResponse",
                                    HttpRule.newBuilder()
                                            .setGet("/v1/channels/{channel_id}/messages")
                                            .addAdditionalBindings(
                                                    HttpRule.newBuilder().setGet("/v1/messages"))))
                            .addMethod(method(
                                    "GetChannel",
                                    ".pv.Channel",
                                    HttpRule.newBuilder()
                                            .setGet("/v1/channels/{channel_id}")
                                            .addAdditionalBindings(
                                                    HttpRule.newBuilder().setGet("/v1/channel"))))
                            .addMethod(method(
                                    "PostMessage",
                                    ".pv.Channel",
                                    HttpRule.newBuilder()
                                            .setPost("/v1/channels/{channel_id}")
                                            .setBody("*"))))
                    .build();
            return FileDescriptor.buildFrom(proto, new FileDescriptor[] {AnnotationsProto.getDescriptor()});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path writeDescriptorSet() {
        try {
            Path path = Files.createTempFile("pv-messages", ".pb");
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
        ServerServiceDefinition service = ServerServiceDefinition.builder("pv.Messages")
                .addMethod(unary("ListMessages", RESPONSE), echo(RESPONSE))
                .addMethod(unary("GetChannel", CHANNEL), echo(CHANNEL))
                .addMethod(unary("PostMessage", CHANNEL), echo(CHANNEL))
                .build();
        try {
            return ServerBuilder.forPort(0).addService(service).build().start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> unary(String name, Descriptor output) {
        return io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(MethodType.UNARY)
                .setFullMethodName("pv.Messages/" + name)
                .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(REQUEST))
                .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(output))
                .build();
    }

    private static ServerCallHandler<DynamicMessage, DynamicMessage> echo(Descriptor output) {
        return ServerCalls.asyncUnaryCall((request, observer) -> {
            RECEIVED.set((String) request.getField(REQUEST.findFieldByName("channel_id")));
            observer.onNext(DynamicMessage.getDefaultInstance(output));
            observer.onCompleted();
        });
    }
}
