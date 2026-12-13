package dev.appiaworks.shiguchi.graphql.starter;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodOptions;
import com.google.protobuf.DescriptorProtos.OneofDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import dev.appiaworks.shiguchi.proto.GraphQlProto;
import dev.appiaworks.shiguchi.proto.GraphQlRule;
import dev.appiaworks.shiguchi.proto.GraphQlRule.Op;
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A client may send an argument as an explicit {@code null}. The request has to pass authorization and
 * reach the backend with that field unset, on the unary and on the server-streaming query path.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"shiguchi.ui.enabled=false", "shiguchi.openapi.enabled=false"})
@DisplayName("GraphQL explicit null arguments end to end (Boot 4, DGS)")
class GraphQlNullArgumentEndToEndTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {}

    private static final FileDescriptor FILE = buildFile();
    private static final Descriptor ITEM = FILE.findMessageTypeByName("Item");
    private static final Descriptor REQUEST = FILE.findMessageTypeByName("FindRequest");
    private static final List<DynamicMessage> RECEIVED = new CopyOnWriteArrayList<>();
    private static final Server BACKEND = startBackend();
    private static final Path PB_FILE = writeDescriptorSet();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("shiguchi.services[0].name", () -> "finder");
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

    @Autowired
    private Environment environment;

    @BeforeEach
    void reset() {
        RECEIVED.clear();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"findItem", "listItems"})
    @DisplayName("GIVEN null variables WHEN the query is run SHOULD call the backend with those fields unset")
    void given_nullVariables_when_queried_should_callBackendWithFieldsUnset(String field) throws Exception {
        String body = post("{\"query\":\"query($tag: String, $flag: Boolean, $limit: Int) { " + field
                + "(tag: $tag, flag: $flag, limit: $limit) { id } }\","
                + "\"variables\":{\"tag\":null,\"flag\":null,\"limit\":null}}");

        assertBackendGotNothingSet(body);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"findItem", "listItems"})
    @DisplayName("GIVEN literal null arguments WHEN the query is run SHOULD call the backend with those fields unset")
    void given_literalNulls_when_queried_should_callBackendWithFieldsUnset(String field) throws Exception {
        String body = post("{\"query\":\"{ " + field + "(tag: null, flag: null, limit: null) { id } }\"}");

        assertBackendGotNothingSet(body);
    }

    private static void assertBackendGotNothingSet(String body) {
        assertThat(body).contains("\"id\":\"1\"").doesNotContain("\"errors\"");
        assertThat(RECEIVED)
                .singleElement()
                .satisfies(request -> assertThat(request.getAllFields()).isEmpty());
        assertThat(RECEIVED.get(0).hasField(REQUEST.findFieldByName("flag"))).isFalse();
    }

    private String post(String json) throws Exception {
        URI uri = URI.create("http://localhost:" + environment.getRequiredProperty("local.server.port") + "/graphql");
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString()).body();
        }
    }

    // ---------------------------------------------------------------- the gRPC backend

    /** nl.Finder: unary Find and server-streaming List, both taking FindRequest. */
    private static FileDescriptor buildFile() {
        try {
            FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                    .setName("nl/finder.proto")
                    .setSyntax("proto3")
                    .setPackage("nl")
                    .addDependency("shiguchi/graphql.proto")
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Item")
                            .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_STRING)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("FindRequest")
                            .addField(field("tag", 1, FieldDescriptorProto.Type.TYPE_STRING))
                            .addField(field("flag", 2, FieldDescriptorProto.Type.TYPE_BOOL)
                                    .setProto3Optional(true)
                                    .setOneofIndex(0))
                            .addField(field("limit", 3, FieldDescriptorProto.Type.TYPE_INT32))
                            .addOneofDecl(OneofDescriptorProto.newBuilder().setName("_flag")))
                    .addService(ServiceDescriptorProto.newBuilder()
                            .setName("Finder")
                            .addMethod(method("Find", "findItem", false))
                            .addMethod(method("List", "listItems", true)))
                    .build();
            return FileDescriptor.buildFrom(proto, new FileDescriptor[] {GraphQlProto.getDescriptor()});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static MethodDescriptorProto.Builder method(String name, String query, boolean serverStreaming) {
        return MethodDescriptorProto.newBuilder()
                .setName(name)
                .setInputType(".nl.FindRequest")
                .setOutputType(".nl.Item")
                .setServerStreaming(serverStreaming)
                .setOptions(MethodOptions.newBuilder()
                        .setExtension(
                                GraphQlProto.graphql,
                                GraphQlRule.newBuilder()
                                        .setName(query)
                                        .setType(Op.QUERY)
                                        .build()));
    }

    private static FieldDescriptorProto.Builder field(String name, int number, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }

    private static Path writeDescriptorSet() {
        try {
            Path path = Files.createTempFile("nl-finder", ".pb");
            FileDescriptorSet set = FileDescriptorSet.newBuilder()
                    .addFile(DescriptorProtos.getDescriptor().toProto())
                    .addFile(GraphQlProto.getDescriptor().toProto())
                    .addFile(FILE.toProto())
                    .build();
            Files.write(path, set.toByteArray());
            return path;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Server startBackend() {
        ServerServiceDefinition service = ServerServiceDefinition.builder("nl.Finder")
                .addMethod(
                        rpc("Find", MethodType.UNARY),
                        ServerCalls.asyncUnaryCall(GraphQlNullArgumentEndToEndTest::answer))
                .addMethod(
                        rpc("List", MethodType.SERVER_STREAMING),
                        ServerCalls.asyncServerStreamingCall(GraphQlNullArgumentEndToEndTest::answer))
                .build();
        try {
            return ServerBuilder.forPort(0).addService(service).build().start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void answer(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
        RECEIVED.add(request);
        observer.onNext(DynamicMessage.newBuilder(ITEM)
                .setField(ITEM.findFieldByName("id"), "1")
                .build());
        observer.onCompleted();
    }

    private static io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> rpc(String name, MethodType type) {
        return io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(type)
                .setFullMethodName("nl.Finder/" + name)
                .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(REQUEST))
                .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(ITEM))
                .build();
    }
}
