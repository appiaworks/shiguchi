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
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodOptions;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.WrappersProto;
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCallHandler;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * A number the backend would receive differently from how the caller wrote it is answered 400 on
 * every REST request path, and never reaches the backend.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"shiguchi.ui.enabled=false", "shiguchi.graphql.enabled=false", "shiguchi.openapi.enabled=false"})
@DisplayName("Numbers that would reach the backend changed, on the REST surface end to end (Boot 4)")
class RestNumberIntegrityEndToEndTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {}

    private static final List<DynamicMessage> RECEIVED = new CopyOnWriteArrayList<>();

    private static final FileDescriptor FILE = buildFile();
    private static final Descriptor REQUEST = FILE.findMessageTypeByName("Req");
    private static final Descriptor RESPONSE = FILE.findMessageTypeByName("Res");
    private static final Descriptor LIST = FILE.findMessageTypeByName("ListRes");
    private static final Server BACKEND = startBackend();
    private static final Path PB_FILE = writeDescriptorSet();

    @org.springframework.test.context.DynamicPropertySource
    static void backend(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("shiguchi.services[0].name", () -> "things");
        registry.add("shiguchi.services[0].mode", () -> "PB_FILE");
        registry.add("shiguchi.services[0].pb-descriptor-path", () -> PB_FILE.toString());
        registry.add("shiguchi.services[0].host", () -> "localhost");
        registry.add("shiguchi.services[0].port", () -> BACKEND.getPort());
        registry.add("shiguchi.merge.routes[0].path", () -> "/v1/merged");
        registry.add("shiguchi.merge.routes[0].method", () -> "GET");
        registry.add("shiguchi.merge.routes[0].tie-break-field", () -> "name");
        for (int i = 0; i < 2; i++) {
            String source = "shiguchi.merge.routes[0].sources[" + i + "].";
            String endpoint = "source" + i;
            registry.add(source + "endpoint", () -> "things");
            registry.add(source + "service", () -> "num.Things");
            registry.add(source + "rpc", () -> endpoint.equals("source0") ? "List" : "ListToo");
        }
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
        RECEIVED.clear();
    }

    private static final List<String> BAD_BODIES = List.of(
            "{\"id\":4294967301}",
            "{\"id\":\"4294967301\"}",
            "{\"id\":1.5}",
            "{\"id\":1.0}",
            "{\"id\":1e1}",
            "{\"id\":\"007\"}",
            "{\"id\":\"+7\"}",
            "{\"id\":\"-0\"}",
            "{\"id\":\"abc\"}",
            "{\"id\":true}",
            "{\"uid\":-1}",
            "{\"uid\":4294967296}",
            "{\"big\":-1}",
            "{\"big\":18446744073709551616}",
            "{\"ids\":[\"1\",\"01\"]}",
            "{\"ids\":5}",
            "{\"byNum\":{\"01\":\"a\"}}",
            "{\"byNum\":{\"x\":\"a\"}}",
            "{\"flag\":\"yes\"}",
            "{\"wrapped\":4294967301}",
            "{\"wrapped\":\"007\"}",
            "{\"ratio\":\"abc\"}",
            "{\"ratio\":1e400}",
            "{\"child\":{\"id\":\"007\"}}");

    /** Unary direct, unary on the Map path, server streaming and a path-variable route. */
    static Stream<Arguments> badBodies() {
        return Stream.of("/v1/direct", "/v1/paged", "/v1/stream", "/v1/items/3")
                .flatMap(path -> BAD_BODIES.stream()
                        // The path variable replaces the body's id, so what the body says never counts.
                        .filter(body -> !path.startsWith("/v1/items") || !body.startsWith("{\"id\""))
                        .map(body -> Arguments.of(path, body)));
    }

    @Test
    @DisplayName("GIVEN a bad body id the path variable replaces WHEN posted SHOULD send the path's value")
    void given_replacedBodyId_when_posted_should_sendPathValue() {
        assertThat(post("/v1/items/3", "application/json", "{\"id\":4294967301}"))
                .isEqualTo(200);
        assertThat(RECEIVED.get(0).getField(REQUEST.findFieldByName("id"))).isEqualTo(3);
    }

    @ParameterizedTest
    @MethodSource("badBodies")
    @DisplayName("GIVEN a body number the backend would read differently WHEN posted SHOULD answer 400")
    void given_changingBodyValue_when_posted_should_answer400(String path, String body) {
        assertThat(post(path, "application/json", body)).isEqualTo(400);
        assertThat(RECEIVED).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("badBodyList")
    @DisplayName("GIVEN such a value on an NDJSON line WHEN uploaded SHOULD answer 400")
    void given_changingLineValue_when_uploaded_should_answer400(String body) {
        assertThat(post("/v1/upload", "application/x-ndjson", body + "\n")).isEqualTo(400);
        assertThat(RECEIVED).isEmpty();
    }

    static List<String> badBodyList() {
        return BAD_BODIES;
    }

    @ParameterizedTest
    @MethodSource("badUris")
    @DisplayName("GIVEN such a value in a path variable or query parameter WHEN called SHOULD answer 400")
    void given_changingUriValue_when_called_should_answer400(String uri) {
        assertThat(post(uri, "application/json", "{}")).isEqualTo(400);
        assertThat(RECEIVED).isEmpty();
    }

    static Stream<String> badUris() {
        Stream<String> paths = Stream.of("4294967301", "007", "%2B7", "-0", "1.0", "1e1", "abc")
                .map(v -> "/v1/items/" + v);
        Stream<String> queries = Stream.of("/v1/direct", "/v1/paged", "/v1/stream", "/v1/items/3")
                .flatMap(path -> Stream.of(
                                "uid=-1",
                                "uid=4294967296",
                                "big=18446744073709551616",
                                "big=007",
                                "ids=1&ids=01",
                                "ids=abc",
                                "flag=yes",
                                "wrapped=007",
                                "child.id=1.0",
                                "pageSize=abc",
                                "pageSize=007",
                                "byNum.01=a")
                        .map(q -> path + "?" + q));
        return Stream.concat(paths, queries);
    }

    @ParameterizedTest
    @MethodSource("mergeQueries")
    @DisplayName("GIVEN such a value on a merge route WHEN called SHOULD answer 400")
    void given_changingValue_when_merged_should_answer400(String query) {
        assertThat(getStatus("/v1/merged?sort=name&" + query)).isEqualTo(400);
        assertThat(RECEIVED).isEmpty();
    }

    static List<String> mergeQueries() {
        return List.of("id=4294967301", "id=007", "uid=-1", "ids=1&ids=1.0", "flag=yes");
    }

    @ParameterizedTest
    @MethodSource("goodUris")
    @DisplayName("GIVEN values in range in plain decimal WHEN called SHOULD reach the backend unchanged")
    void given_plainValues_when_called_should_reachBackend(String uri) {
        assertThat(post(uri, "application/json", "{}")).isEqualTo(200);
        assertThat(RECEIVED).isNotEmpty();
        DynamicMessage request = RECEIVED.get(0);
        assertThat(request.getField(REQUEST.findFieldByName("id"))).isEqualTo(-7);
        assertThat(request.getField(REQUEST.findFieldByName("uid"))).isEqualTo(-1);
        assertThat(request.getField(REQUEST.findFieldByName("big"))).isEqualTo(-1L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/v1/direct", "/v1/paged"})
    @DisplayName("GIVEN a plain map key and page size in the query WHEN called SHOULD reach the backend with both")
    void given_mapKeyAndPageSize_when_called_should_reachBackend(String path) {
        assertThat(post(path + "?byNum.7=a&pageSize=5", "application/json", "{}"))
                .isEqualTo(200);

        DynamicMessage request = RECEIVED.get(0);
        assertThat(request.getRepeatedFieldCount(REQUEST.findFieldByName("by_num")))
                .isEqualTo(1);
        DynamicMessage page = (DynamicMessage) request.getField(REQUEST.findFieldByName("page_request"));
        assertThat(page.getField(page.getDescriptorForType().findFieldByName("page_size")))
                .isEqualTo(5);
    }

    static List<String> goodUris() {
        String query = "?uid=4294967295&big=18446744073709551615";
        return List.of(
                "/v1/items/-7" + query,
                "/v1/direct" + query + "&id=-7",
                "/v1/paged" + query + "&id=-7",
                "/v1/stream" + query + "&id=-7");
    }

    @ParameterizedTest
    @MethodSource("goodQueries")
    @DisplayName("GIVEN plain values on a merge route WHEN called SHOULD answer 200")
    void given_plainValues_when_merged_should_answer200(String query) {
        assertThat(getStatus("/v1/merged?sort=name&" + query)).isEqualTo(200);
    }

    static List<String> goodQueries() {
        return List.of("id=7&uid=4294967295&ids=1&ids=2&flag=true");
    }

    private int post(String uri, String contentType, String body) {
        return client.post()
                .uri(URI.create("http://localhost:" + environment.getRequiredProperty("local.server.port") + uri))
                .header("content-type", contentType)
                .bodyValue(body.getBytes(StandardCharsets.UTF_8))
                .exchangeToMono(r -> r.releaseBody().thenReturn(r.statusCode().value()))
                .block(Duration.ofSeconds(30));
    }

    private int getStatus(String uri) {
        return client.get()
                .uri(URI.create("http://localhost:" + environment.getRequiredProperty("local.server.port") + uri))
                .exchangeToMono(r -> r.releaseBody().thenReturn(r.statusCode().value()))
                .block(Duration.ofSeconds(30));
    }

    // ------------------------------------------------------------------ fixtures

    private static MethodDescriptorProto.Builder method(String name, String output, String path) {
        return MethodDescriptorProto.newBuilder()
                .setName(name)
                .setInputType(".num.Req")
                .setOutputType(output)
                .setOptions(MethodOptions.newBuilder()
                        .setExtension(
                                AnnotationsProto.http,
                                HttpRule.newBuilder().setPost(path).setBody("*").build()));
    }

    private static MethodOptions get(String path) {
        return MethodOptions.newBuilder()
                .setExtension(
                        AnnotationsProto.http,
                        HttpRule.newBuilder().setGet(path).build())
                .build();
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
                    .setName("num/things.proto")
                    .setPackage("num")
                    .setSyntax("proto3")
                    .addDependency("google/api/annotations.proto")
                    .addDependency("google/protobuf/wrappers.proto")
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Req")
                            .addNestedType(DescriptorProto.newBuilder()
                                    .setName("ByNumEntry")
                                    .setOptions(MessageOptions.newBuilder().setMapEntry(true))
                                    .addField(field("key", 1, FieldDescriptorProto.Type.TYPE_INT32))
                                    .addField(field("value", 2, FieldDescriptorProto.Type.TYPE_STRING)))
                            .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_INT32))
                            .addField(field("uid", 2, FieldDescriptorProto.Type.TYPE_UINT32))
                            .addField(field("big", 3, FieldDescriptorProto.Type.TYPE_UINT64))
                            .addField(field("ids", 4, FieldDescriptorProto.Type.TYPE_INT64)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED))
                            .addField(field("by_num", 5, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                                    .setTypeName(".num.Req.ByNumEntry"))
                            .addField(field("flag", 6, FieldDescriptorProto.Type.TYPE_BOOL))
                            .addField(field("wrapped", 7, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".google.protobuf.Int32Value"))
                            .addField(field("ratio", 8, FieldDescriptorProto.Type.TYPE_DOUBLE))
                            .addField(field("child", 9, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".num.Req"))
                            // The merge needs a sort key to order by.
                            .addField(field("sort_fields", 10, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                                    .setTypeName(".num.SortField"))
                            .addField(field("page_request", 11, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".num.PageRequest")))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("PageRequest")
                            .addField(field("page_size", 1, FieldDescriptorProto.Type.TYPE_INT32)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("SortField")
                            .addField(field("field", 1, FieldDescriptorProto.Type.TYPE_STRING))
                            .addField(field("sort_order", 2, FieldDescriptorProto.Type.TYPE_STRING)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Res")
                            .addField(field("name", 1, FieldDescriptorProto.Type.TYPE_STRING)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("ListRes")
                            .addField(field("items", 1, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)
                                    .setTypeName(".num.Res")))
                    .addService(ServiceDescriptorProto.newBuilder()
                            .setName("Things")
                            .addMethod(method("Direct", ".num.Res", "/v1/direct"))
                            .addMethod(method("Paged", ".num.ListRes", "/v1/paged"))
                            .addMethod(
                                    method("Stream", ".num.Res", "/v1/stream").setServerStreaming(true))
                            .addMethod(method("Item", ".num.Res", "/v1/items/{id}"))
                            .addMethod(
                                    method("Upload", ".num.Res", "/v1/upload").setClientStreaming(true))
                            .addMethod(method("List", ".num.Res", "/v1/list").setServerStreaming(true))
                            .addMethod(method("ListToo", ".num.Res", "/v1/list-too")
                                    .setServerStreaming(true))
                            // What a YAML merge route overlays: a GET the two List sources answer.
                            .addMethod(method("Merged", ".num.Res", "/v1/merged")
                                    .setServerStreaming(true)
                                    .setOptions(get("/v1/merged"))))
                    .build();
            return FileDescriptor.buildFrom(
                    proto, new FileDescriptor[] {AnnotationsProto.getDescriptor(), WrappersProto.getDescriptor()});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Path writeDescriptorSet() {
        try {
            Path path = Files.createTempFile("num-things", ".pb");
            FileDescriptorSet set = FileDescriptorSet.newBuilder()
                    .addFile(DescriptorProtos.getDescriptor().toProto())
                    .addFile(HttpProto.getDescriptor().toProto())
                    .addFile(AnnotationsProto.getDescriptor().toProto())
                    .addFile(WrappersProto.getDescriptor().toProto())
                    .addFile(FILE.toProto())
                    .build();
            Files.write(path, set.toByteArray());
            return path;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Server startBackend() {
        ServerServiceDefinition service = ServerServiceDefinition.builder("num.Things")
                .addMethod(rpc("Direct", MethodType.UNARY, RESPONSE), unary(RESPONSE))
                .addMethod(rpc("Paged", MethodType.UNARY, LIST), unary(LIST))
                .addMethod(rpc("Stream", MethodType.SERVER_STREAMING, RESPONSE), serverStream())
                .addMethod(rpc("Item", MethodType.UNARY, RESPONSE), unary(RESPONSE))
                .addMethod(rpc("Upload", MethodType.CLIENT_STREAMING, RESPONSE), upload())
                .addMethod(rpc("List", MethodType.SERVER_STREAMING, RESPONSE), serverStream())
                .addMethod(rpc("ListToo", MethodType.SERVER_STREAMING, RESPONSE), serverStream())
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
                .setFullMethodName("num.Things/" + name)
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
            RECEIVED.add(request);
            reply(observer, output);
        });
    }

    private static ServerCallHandler<DynamicMessage, DynamicMessage> serverStream() {
        return ServerCalls.asyncServerStreamingCall((request, observer) -> {
            RECEIVED.add(request);
            reply(observer, RESPONSE);
        });
    }

    private static ServerCallHandler<DynamicMessage, DynamicMessage> upload() {
        return ServerCalls.asyncClientStreamingCall(observer -> new StreamObserver<>() {
            @Override
            public void onNext(DynamicMessage value) {
                RECEIVED.add(value);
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
