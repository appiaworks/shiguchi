package dev.appiaworks.shiguchi.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.TimestampProto;
import com.google.protobuf.WrappersProto;
import dev.appiaworks.protobuf.extras.serde.WireJsonTranscoder;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.grpc.GrpcDescriptorCache;
import dev.appiaworks.shiguchi.merge.MergeSource;
import dev.appiaworks.shiguchi.merge.MergeSpec;
import dev.appiaworks.shiguchi.rest.DefaultGrpcStatusMapper;
import dev.appiaworks.shiguchi.rest.GrpcPathMatcher;
import dev.appiaworks.shiguchi.rest.GrpcRequestBuilder;
import dev.appiaworks.shiguchi.rest.GrpcResponsePaginationExtractor;
import dev.appiaworks.shiguchi.rest.MergeDispatcher;
import dev.appiaworks.shiguchi.rest.ReactiveGrpcDispatcher;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import dev.appiaworks.shiguchi.serde.DynamicProtoSerde;
import dev.appiaworks.shiguchi.serde.SerdeSelector;
import dev.appiaworks.shiguchi.serde.StaticSerdeDetector;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

/**
 * A request body that is not valid JSON is the caller's mistake: 400 {@code INVALID_ARGUMENT} on
 * every path that parses it, and nothing logged at ERROR. Runs behind WebFlux's own web handler,
 * so an error the filter lets through is the 500 and stack trace a real caller would get.
 */
@DisplayName("ShiguchiFilter malformed JSON request body")
class ShiguchiFilterMalformedBodyTest {

    private static final String SERVICE = "bad.Svc";

    private static Descriptor message;
    private static Server server;
    private static ManagedChannel channel;
    private static WebTestClient client;

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeAll
    static void start() throws Exception {
        FileDescriptor file = FileDescriptor.buildFrom(
                FileDescriptorProto.newBuilder()
                        .setName("bad.proto")
                        .setSyntax("proto3")
                        .setPackage("bad")
                        .addDependency("google/protobuf/wrappers.proto")
                        .addDependency("google/protobuf/timestamp.proto")
                        .addEnumType(EnumDescriptorProto.newBuilder()
                                .setName("Color")
                                .addValue(EnumValueDescriptorProto.newBuilder()
                                        .setName("NONE")
                                        .setNumber(0)))
                        .addMessageType(DescriptorProto.newBuilder()
                                .setName("Msg")
                                .addNestedType(DescriptorProto.newBuilder()
                                        .setName("TagsEntry")
                                        .setOptions(MessageOptions.newBuilder().setMapEntry(true))
                                        .addField(field("key", 1, FieldDescriptorProto.Type.TYPE_STRING))
                                        .addField(field("value", 2, FieldDescriptorProto.Type.TYPE_INT32)))
                                .addField(typed("child", 3, FieldDescriptorProto.Type.TYPE_MESSAGE, ".bad.Msg"))
                                .addField(field("nums", 4, FieldDescriptorProto.Type.TYPE_INT32).toBuilder()
                                        .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED))
                                .addField(
                                        typed("tags", 5, FieldDescriptorProto.Type.TYPE_MESSAGE, ".bad.Msg.TagsEntry")
                                                .toBuilder()
                                                .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED))
                                .addField(typed(
                                        "boxed",
                                        6,
                                        FieldDescriptorProto.Type.TYPE_MESSAGE,
                                        ".google.protobuf.Int32Value"))
                                .addField(typed("color", 7, FieldDescriptorProto.Type.TYPE_ENUM, ".bad.Color"))
                                .addField(typed(
                                        "at", 8, FieldDescriptorProto.Type.TYPE_MESSAGE, ".google.protobuf.Timestamp"))
                                .addField(field("note", 1, FieldDescriptorProto.Type.TYPE_STRING))
                                .addField(field("count", 2, FieldDescriptorProto.Type.TYPE_INT32)))
                        .addService(ServiceDescriptorProto.newBuilder()
                                .setName("Svc")
                                .addMethod(method("Get"))
                                .addMethod(method("Watch").setServerStreaming(true))
                                .addMethod(method("Push").setClientStreaming(true)))
                        .build(),
                new FileDescriptor[] {WrappersProto.getDescriptor(), TimestampProto.getDescriptor()});
        message = file.findMessageTypeByName("Msg");

        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name)
                .addService(ServerServiceDefinition.builder(SERVICE)
                        .addMethod(
                                grpcMethod("Get", MethodType.UNARY), ServerCalls.asyncUnaryCall((request, observer) -> {
                                    observer.onNext(request);
                                    observer.onCompleted();
                                }))
                        .addMethod(
                                grpcMethod("Watch", MethodType.SERVER_STREAMING),
                                ServerCalls.asyncServerStreamingCall((request, observer) -> {
                                    observer.onNext(request);
                                    observer.onCompleted();
                                }))
                        .addMethod(
                                grpcMethod("Push", MethodType.CLIENT_STREAMING),
                                ServerCalls.asyncClientStreamingCall(observer -> new StreamObserver<DynamicMessage>() {
                                    @Override
                                    public void onNext(DynamicMessage value) {}

                                    @Override
                                    public void onError(Throwable t) {}

                                    @Override
                                    public void onCompleted() {
                                        observer.onNext(DynamicMessage.getDefaultInstance(message));
                                        observer.onCompleted();
                                    }
                                }))
                        .build())
                .build()
                .start();
        channel = InProcessChannelBuilder.forName(name).build();

        var definition = new ServiceDefinition();
        definition.setName("svc");
        var ctx = new ServiceEndpointContext(definition, channel);
        ctx.setFileDescriptors(Map.of(file.getName(), file));
        var service = file.findServiceByName("Svc");
        ctx.setServiceByFqn(Map.of(SERVICE, service));
        Map<String, com.google.protobuf.Descriptors.MethodDescriptor> byKey = new HashMap<>();
        for (var md : service.getMethods()) byKey.put(SERVICE + "/" + md.getName(), md);
        ctx.setMethodByKey(byKey);
        var types = com.google.protobuf.util.JsonFormat.TypeRegistry.newBuilder();
        types.add(message);
        ctx.setTypeRegistry(types.build());

        ctx.addRoute(route("Get", MethodType.UNARY, "/direct", "*"));
        ctx.addRoute(route("Get", MethodType.UNARY, "/field", "note"));
        ctx.addRoute(route("Get", MethodType.UNARY, "/count-field", "count"));
        ctx.addRoute(route("Get", MethodType.UNARY, "/vars/{count}", "*"));
        ctx.addRoute(route("Watch", MethodType.SERVER_STREAMING, "/watch", "*"));
        ctx.addRoute(route("Push", MethodType.CLIENT_STREAMING, "/upload", "*"));
        ctx.addRoute(RouteDefinition.builder(SERVICE, "Get", MethodType.UNARY, "svc")
                .httpBinding("POST", "/response-body", "*")
                .httpResponseBody("note")
                .build());
        ctx.addRoute(RouteDefinition.builder("bad.Merged", "ListAll", MethodType.UNARY, "svc")
                .httpBinding("POST", "/merged", "*")
                .mergeSpec(new MergeSpec(
                        List.of(new MergeSource("", SERVICE, "Get", true), new MergeSource("", SERVICE, "Get", true)),
                        "count",
                        null,
                        null,
                        0))
                .build());
        ctx.addRoute(RouteDefinition.builder("bad.Merged", "ListSome", MethodType.UNARY, "svc")
                .httpBinding("POST", "/merged-best-effort", "*")
                .mergeSpec(new MergeSpec(
                        List.of(new MergeSource("", SERVICE, "Get", true), new MergeSource("", SERVICE, "Get", true)),
                        "count",
                        null,
                        MergeSpec.FailurePolicy.BEST_EFFORT,
                        0))
                .build());
        var registry = new GrpcRouteRegistry();
        registry.registerContext(ctx);

        var props = new GatewayProperties();
        var serde = new SerdeSelector(new StaticSerdeDetector(), new DynamicProtoSerde(new GrpcDescriptorCache()));
        var requestBuilder = new GrpcRequestBuilder();
        var authEnforcer = mock(GatewayAuthorizationEnforcer.class);
        when(authEnforcer.enforce(any(), any(), any(), any(), any())).thenReturn(Mono.empty());
        var metadataPopulator = mock(GrpcMetadataPopulator.class);
        when(metadataPopulator.build(any(), any())).thenAnswer(i -> Mono.just(new Metadata()));

        var dispatcher = new ReactiveGrpcDispatcher(
                requestBuilder, serde, new GrpcDescriptorCache(), new WireJsonTranscoder(), props);
        var filter = new ShiguchiFilter(
                registry,
                new GrpcPathMatcher(),
                dispatcher,
                metadataPopulator,
                authEnforcer,
                new DefaultGrpcStatusMapper(),
                mock(GrpcResponsePaginationExtractor.class),
                new DefaultGatewayErrorRenderer(),
                new MergeDispatcher(registry, dispatcher, serde),
                requestBuilder,
                serde,
                props);
        client = WebTestClient.bindToWebHandler(
                        exchange -> filter.filter(exchange, e -> Mono.error(new AssertionError("not a passthrough"))))
                .configureClient()
                .responseTimeout(Duration.ofSeconds(30))
                .build();
    }

    @AfterAll
    static void stop() {
        channel.shutdownNow();
        server.shutdownNow();
    }

    @BeforeEach
    void captureLogs() {
        logs.start();
        root().addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        root().detachAppender(logs);
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(
            delimiter = '|',
            value = {
                "direct wire| /direct| {bad",
                "direct wire, truncated| /direct| {\"note\":\"a\"",
                "direct wire, not an object| /direct| [1]",
                "named body field| /field| {bad",
                "path variable (decoded path)| /vars/1| {bad",
                "query parameter (decoded path)| /direct?count=1| {bad",
                "server stream| /watch| {bad",
                "merge| /merged| {bad",
                "codec path (response_body)| /response-body| {bad"
            })
    @DisplayName("GIVEN a malformed JSON body WHEN posted SHOULD answer 400 INVALID_ARGUMENT without an ERROR log")
    void GIVEN_malformedBody_WHEN_posted_SHOULD_answer400(String path, String uri, String body) {
        var result = client.post()
                .uri(uri)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange()
                .expectBody()
                .returnResult();
        String answer =
                result.getResponseBody() == null ? "" : new String(result.getResponseBody(), StandardCharsets.UTF_8);

        assertThat(result.getStatus().value()).as("status of %s", path).isEqualTo(400);
        assertThat(result.getResponseHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(answer).startsWith("{\"code\":\"INVALID_ARGUMENT\",\"message\":\"Request body: ");
        assertThat(logs.list)
                .filteredOn(e -> e.getLevel().isGreaterOrEqual(Level.ERROR))
                .isEmpty();
    }

    @ParameterizedTest(name = "{0}: {1} {2}")
    @CsvSource(
            delimiter = '!',
            quoteCharacter = '`',
            value = {
                "string for int! /direct! {\"count\":\"abc\"}",
                "object for int! /direct! {\"count\":{}}",
                "nested message! /direct! {\"child\":{\"count\":\"abc\"}}",
                "repeated element! /direct! {\"nums\":[1,\"abc\"]}",
                "map value! /direct! {\"tags\":{\"a\":\"abc\"}}",
                "wrapper! /direct! {\"boxed\":\"abc\"}",
                "timestamp! /direct! {\"at\":\"yesterday\"}",
                "named body field! /count-field! \"abc\"",
                "path variable! /vars/abc! {}",
                "query parameter! /direct?count=abc! {}",
                "server stream! /watch! {\"count\":\"abc\"}",
                "merge! /merged! {\"count\":\"abc\",\"sortFields\":[{\"field\":\"count\"}]}",
                "best-effort merge! /merged-best-effort! {\"count\":\"abc\",\"sortFields\":[{\"field\":\"count\"}]}",
                "codec path (response_body)! /response-body! {\"count\":\"abc\"}",
                "upload line! /upload! {\"count\":{}}",
                "scalar for message! /direct! {\"child\":\"x\"}",
                "scalar for nested message! /direct! {\"child\":{\"child\":5}}",
                "scalar for repeated! /direct! {\"nums\":5}",
                "scalar for map! /direct! {\"tags\":\"x\"}",
                "object for enum! /direct! {\"color\":{}}",
                "array for enum! /direct! {\"color\":[1]}",
                "unknown enum name, server stream! /watch! {\"color\":\"PURPLE\"}",
                "unknown enum name, merge! /merged! {\"color\":\"PURPLE\",\"sortFields\":[{\"field\":\"count\"}]}",
                "unknown enum name, upload line! /upload! {\"color\":\"PURPLE\"}",
                "unknown enum name, codec path (response_body)! /response-body! {\"color\":\"PURPLE\"}",
                "scalar for message, server stream! /watch! {\"child\":\"x\"}",
                "scalar for message, merge! /merged! {\"child\":\"x\",\"sortFields\":[{\"field\":\"count\"}]}"
            })
    @DisplayName("GIVEN a value of the wrong type WHEN posted SHOULD answer 400 without class names or an ERROR log")
    void GIVEN_wrongTypedValue_WHEN_posted_SHOULD_answer400(String path, String uri, String body) {
        var result = client.post()
                .uri(uri)
                .contentType(uri.equals("/upload") ? MediaType.APPLICATION_NDJSON : MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange()
                .expectBody()
                .returnResult();
        String answer =
                result.getResponseBody() == null ? "" : new String(result.getResponseBody(), StandardCharsets.UTF_8);

        assertThat(result.getStatus().value())
                .as("status of %s: %s", path, answer)
                .isEqualTo(400);
        assertThat(answer)
                .startsWith("{\"code\":\"INVALID_ARGUMENT\"")
                .doesNotContain("java.", "class ", "Exception", "com.google", "dev.appiaworks", "tools.jackson");
        assertThat(logs.list)
                .filteredOn(e -> e.getLevel().isGreaterOrEqual(Level.ERROR))
                .isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
            delimiter = '!',
            quoteCharacter = '`',
            value = {
                "scalar for message! {\"child\":\"x\"}! child",
                "scalar for repeated! {\"nums\":5}! nums",
                "scalar for map! {\"tags\":\"x\"}! tags",
                "object for enum! {\"color\":{}}! color",
                "nested! {\"child\":{\"nums\":true}}! nums"
            })
    @DisplayName("GIVEN a value of the wrong shape WHEN posted SHOULD answer 400 naming the field")
    void GIVEN_wrongShape_WHEN_posted_SHOULD_nameTheField(String what, String body, String field) {
        var result = client.post()
                .uri("/direct")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange()
                .expectBody()
                .returnResult();
        String answer =
                result.getResponseBody() == null ? "" : new String(result.getResponseBody(), StandardCharsets.UTF_8);

        assertThat(result.getStatus().value()).as(answer).isEqualTo(400);
        assertThat(answer).startsWith("{\"code\":\"INVALID_ARGUMENT\"").contains(field);
    }

    @Test
    @DisplayName("GIVEN an unknown enum name WHEN posted SHOULD answer 400 INVALID_ARGUMENT")
    void GIVEN_unknownEnumName_WHEN_posted_SHOULD_refuse() {
        client.post()
                .uri("/direct")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"color\":\"PURPLE\",\"note\":\"a\"}")
                .exchange()
                .expectStatus()
                .isBadRequest();
    }

    @Test
    @DisplayName("GIVEN a malformed NDJSON line WHEN uploaded SHOULD answer 400 INVALID_ARGUMENT without an ERROR log")
    void GIVEN_malformedLine_WHEN_uploaded_SHOULD_answer400() {
        var result = client.post()
                .uri("/upload")
                .contentType(MediaType.APPLICATION_NDJSON)
                .bodyValue("{\"note\":\"a\"}\n{bad\n")
                .exchange()
                .expectBody()
                .returnResult();

        assertThat(result.getStatus().value()).isEqualTo(400);
        assertThat(new String(result.getResponseBody(), StandardCharsets.UTF_8))
                .startsWith("{\"code\":\"INVALID_ARGUMENT\",\"message\":\"Request line: ");
        assertThat(logs.list)
                .filteredOn(e -> e.getLevel().isGreaterOrEqual(Level.ERROR))
                .isEmpty();
    }

    @Test
    @DisplayName("GIVEN a valid JSON body WHEN posted SHOULD reach the backend and answer 200")
    void GIVEN_validBody_WHEN_posted_SHOULD_answer200() {
        client.post()
                .uri("/direct")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"note\":\"a\"}")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .json("{\"note\":\"a\"}");
    }

    private static Logger root() {
        return (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    }

    private static RouteDefinition route(String method, MethodType type, String path, String body) {
        return RouteDefinition.builder(SERVICE, method, type, "svc")
                .httpBinding("POST", path, body)
                .build();
    }

    private static io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> grpcMethod(String name, MethodType type) {
        return io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(type)
                .setFullMethodName(SERVICE + "/" + name)
                .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(message))
                .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(message))
                .build();
    }

    private static FieldDescriptorProto typed(
            String name, int number, FieldDescriptorProto.Type type, String typeName) {
        return field(name, number, type).toBuilder().setTypeName(typeName).build();
    }

    private static MethodDescriptorProto.Builder method(String name) {
        return MethodDescriptorProto.newBuilder()
                .setName(name)
                .setInputType(".bad.Msg")
                .setOutputType(".bad.Msg");
    }

    private static FieldDescriptorProto field(String name, int number, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .build();
    }
}
