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
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.reactive.function.client.WebClient;

/** CSV responses (Accept: text/csv) on unary list and server-streaming routes, in front of a real gRPC backend. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "shiguchi.ui.enabled=false",
            "shiguchi.graphql.enabled=false",
            "shiguchi.openapi.enabled=false",
            "shiguchi.rest.csv.enabled=true"
        })
@DisplayName("CSV responses on the REST surface end to end (Boot 4)")
class RestCsvEndToEndTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {}

    private static final FileDescriptor FILE = buildFile();
    private static final Descriptor ITEM = FILE.findMessageTypeByName("Item");
    private static final Descriptor LIST_REQUEST = FILE.findMessageTypeByName("ListRequest");
    private static final Descriptor LIST_RESPONSE = FILE.findMessageTypeByName("ListResponse");

    private static final Server BACKEND = startBackend();
    private static final Path PB_FILE = writeDescriptorSet();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("shiguchi.services[0].name", () -> "csv");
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
    void bindClient() {
        client = WebClient.create("http://localhost:" + environment.getRequiredProperty("local.server.port"));
    }

    private record Reply(int status, String contentType, String body) {}

    private Reply get(String uri, String accept, String... extraHeaders) {
        return client.get()
                .uri(uri)
                .headers(h -> {
                    h.add("Accept", accept);
                    for (int i = 0; i < extraHeaders.length; i += 2) {
                        h.add(extraHeaders[i], extraHeaders[i + 1]);
                    }
                })
                .exchangeToMono(r -> r.bodyToMono(String.class)
                        .defaultIfEmpty("")
                        .map(b -> new Reply(
                                r.statusCode().value(),
                                r.headers().contentType().map(Object::toString).orElse(""),
                                b)))
                .block(Duration.ofSeconds(30));
    }

    @Test
    @DisplayName("GIVEN a list response WHEN Accept is text/csv SHOULD answer one CSV row per element")
    void given_listResponse_when_acceptCsv_should_answerRowPerElement() {
        Reply reply = get("/v1/items:list?count=2", "text/csv");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.contentType()).startsWith("text/csv");
        assertThat(reply.body()).isEqualTo("id,payload\r\n0,item-0\r\n1,item-1\r\n");
    }

    @Test
    @DisplayName("GIVEN ?fields= WHEN a list is fetched as CSV SHOULD keep only those columns in that order")
    void given_fieldsParam_when_listAsCsv_should_keepOnlyThoseColumns() {
        Reply reply = get("/v1/items:list?count=2&fields=payload", "text/csv");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).isEqualTo("payload\r\nitem-0\r\nitem-1\r\n");
    }

    @Test
    @DisplayName("GIVEN the X-Fields header and header=absent WHEN a list is fetched SHOULD omit the header row")
    void given_xFieldsAndHeaderAbsent_when_listAsCsv_should_omitHeaderRow() {
        Reply reply = get("/v1/items:list?count=2", "text/csv; header=absent", "X-Fields", "payload,id");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).isEqualTo("item-0,0\r\nitem-1,1\r\n");
    }

    @Test
    @DisplayName("GIVEN a mask naming an unknown field WHEN fetched as CSV SHOULD answer 400")
    void given_unknownMaskField_when_listAsCsv_should_answer400() {
        Reply reply = get("/v1/items:list?count=1&fields=nope", "text/csv");

        assertThat(reply.status()).isEqualTo(400);
    }

    @Test
    @DisplayName(
            "GIVEN a server-streaming route WHEN Accept is text/csv SHOULD stream a header then one row per message")
    void given_streamingRoute_when_acceptCsv_should_streamHeaderThenRows() {
        Reply reply = get("/v1/items?count=3", "text/csv");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.contentType()).startsWith("text/csv");
        assertThat(reply.body()).isEqualTo("id,payload\r\n0,item-0\r\n1,item-1\r\n2,item-2\r\n");
    }

    @Test
    @DisplayName("GIVEN an empty stream WHEN Accept is text/csv SHOULD still answer the header row")
    void given_emptyStream_when_acceptCsv_should_stillAnswerHeader() {
        Reply reply = get("/v1/items?count=0", "text/csv");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).isEqualTo("id,payload\r\n");
    }

    @Test
    @DisplayName("GIVEN a mask on a streaming route WHEN Accept is text/csv SHOULD apply it to every row")
    void given_maskOnStream_when_acceptCsv_should_applyToEveryRow() {
        Reply reply = get("/v1/items?count=2&fields=payload", "text/csv");

        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body()).isEqualTo("payload\r\nitem-0\r\nitem-1\r\n");
    }

    // ---------------------------------------------------------------- the gRPC backend

    private static FileDescriptor buildFile() {
        try {
            FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                    .setName("csv/items.proto")
                    .setSyntax("proto3")
                    .setPackage("csv")
                    .addDependency("google/api/annotations.proto")
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Item")
                            .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_STRING))
                            .addField(field("payload", 2, FieldDescriptorProto.Type.TYPE_STRING)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("ListRequest")
                            .addField(field("count", 1, FieldDescriptorProto.Type.TYPE_INT32)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("ListResponse")
                            .addField(field("items", 1, FieldDescriptorProto.Type.TYPE_MESSAGE)
                                    .setTypeName(".csv.Item")
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)))
                    .addService(ServiceDescriptorProto.newBuilder()
                            .setName("ItemService")
                            .addMethod(MethodDescriptorProto.newBuilder()
                                    .setName("StreamItems")
                                    .setInputType(".csv.ListRequest")
                                    .setOutputType(".csv.Item")
                                    .setServerStreaming(true)
                                    .setOptions(get("/v1/items")))
                            .addMethod(MethodDescriptorProto.newBuilder()
                                    .setName("ListItems")
                                    .setInputType(".csv.ListRequest")
                                    .setOutputType(".csv.ListResponse")
                                    .setOptions(get("/v1/items:list"))))
                    .build();
            return FileDescriptor.buildFrom(proto, new FileDescriptor[] {AnnotationsProto.getDescriptor()});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static MethodOptions.Builder get(String path) {
        return MethodOptions.newBuilder()
                .setExtension(
                        AnnotationsProto.http,
                        HttpRule.newBuilder().setGet(path).build());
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
            Path path = Files.createTempFile("csv-items", ".pb");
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

    private static DynamicMessage item(int i) {
        return DynamicMessage.newBuilder(ITEM)
                .setField(ITEM.findFieldByName("id"), Integer.toString(i))
                .setField(ITEM.findFieldByName("payload"), "item-" + i)
                .build();
    }

    private static Server startBackend() {
        io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> stream =
                io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                        .setType(MethodType.SERVER_STREAMING)
                        .setFullMethodName("csv.ItemService/StreamItems")
                        .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(LIST_REQUEST))
                        .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(ITEM))
                        .build();
        io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> list =
                io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                        .setType(MethodType.UNARY)
                        .setFullMethodName("csv.ItemService/ListItems")
                        .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(LIST_REQUEST))
                        .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(LIST_RESPONSE))
                        .build();

        ServerServiceDefinition service = ServerServiceDefinition.builder("csv.ItemService")
                .addMethod(stream, ServerCalls.asyncServerStreamingCall((request, observer) -> {
                    int count = (int) request.getField(LIST_REQUEST.findFieldByName("count"));
                    for (int i = 0; i < count; i++) {
                        observer.onNext(item(i));
                    }
                    observer.onCompleted();
                }))
                .addMethod(list, ServerCalls.asyncUnaryCall((request, observer) -> {
                    int count = (int) request.getField(LIST_REQUEST.findFieldByName("count"));
                    DynamicMessage.Builder out = DynamicMessage.newBuilder(LIST_RESPONSE);
                    for (int i = 0; i < count; i++) {
                        out.addRepeatedField(LIST_RESPONSE.findFieldByName("items"), item(i));
                    }
                    observer.onNext(out.build());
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
