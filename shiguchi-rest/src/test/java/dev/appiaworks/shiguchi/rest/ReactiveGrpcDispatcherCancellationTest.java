package dev.appiaworks.shiguchi.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import dev.appiaworks.protobuf.extras.serde.WireJsonTranscoder;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.grpc.GrpcDescriptorCache;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import dev.appiaworks.shiguchi.serde.DynamicProtoSerde;
import dev.appiaworks.shiguchi.serde.SerdeSelector;
import dev.appiaworks.shiguchi.serde.StaticSerdeDetector;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Cancellation and deadlines of the upstream calls {@link ReactiveGrpcDispatcher} makes: a
 * subscriber that goes away cancels its unary call, and {@code client.default-deadline} bounds
 * unary calls only. The unary methods of the backend here never answer.
 */
@DisplayName("Dispatcher upstream cancellation and default deadline")
class ReactiveGrpcDispatcherCancellationTest {

    private static final String SERVICE = "cancel.Svc";

    /** What the backend saw of one call. */
    record Seen(String method, Deadline deadline, CountDownLatch cancelled) {}

    private static final LinkedBlockingQueue<Seen> CALLS = new LinkedBlockingQueue<>();
    private static final ScheduledExecutorService LATER = Executors.newSingleThreadScheduledExecutor();

    private static FileDescriptor file;
    private static Descriptor request;
    private static Descriptor reply;
    private static Descriptor page;
    private static Server server;
    private static ManagedChannel channel;
    private static ServiceEndpointContext ctx;

    @BeforeAll
    static void start() throws Exception {
        file = FileDescriptor.buildFrom(
                FileDescriptorProto.newBuilder()
                        .setName("cancel.proto")
                        .setSyntax("proto3")
                        .setPackage("cancel")
                        .addMessageType(DescriptorProto.newBuilder()
                                .setName("Req")
                                .addField(scalar("note", 1))
                                .addField(scalar("tag", 2)))
                        .addMessageType(
                                DescriptorProto.newBuilder().setName("Reply").addField(scalar("id", 1)))
                        .addMessageType(
                                DescriptorProto.newBuilder().setName("Page").addField(scalar("page_info", 1)))
                        .addService(ServiceDescriptorProto.newBuilder()
                                .setName("Svc")
                                .addMethod(method("Get", "Reply"))
                                .addMethod(method("List", "Page"))
                                .addMethod(method("Upload", "Reply").setClientStreaming(true))
                                .addMethod(method("Watch", "Reply").setServerStreaming(true)))
                        .build(),
                new FileDescriptor[0]);
        request = file.findMessageTypeByName("Req");
        reply = file.findMessageTypeByName("Reply");
        page = file.findMessageTypeByName("Page");

        var service = ServerServiceDefinition.builder(SERVICE)
                .addMethod(
                        grpcMethod("Get", MethodType.UNARY, reply),
                        ServerCalls.asyncUnaryCall((req, observer) -> record("Get", observer)))
                .addMethod(
                        grpcMethod("List", MethodType.UNARY, page),
                        ServerCalls.asyncUnaryCall((req, observer) -> record("List", observer)))
                .addMethod(
                        grpcMethod("Upload", MethodType.CLIENT_STREAMING, reply),
                        ServerCalls.asyncClientStreamingCall(observer -> {
                            record("Upload", observer);
                            return new StreamObserver<DynamicMessage>() {
                                @Override
                                public void onNext(DynamicMessage value) {}

                                @Override
                                public void onError(Throwable t) {}

                                @Override
                                public void onCompleted() {
                                    observer.onNext(reply("uploaded"));
                                    observer.onCompleted();
                                }
                            };
                        }))
                .addMethod(
                        grpcMethod("Watch", MethodType.SERVER_STREAMING, reply),
                        ServerCalls.asyncServerStreamingCall((req, observer) -> {
                            record("Watch", observer);
                            observer.onNext(reply("first"));
                            LATER.schedule(
                                    Context.ROOT.wrap(() -> {
                                        if (((ServerCallStreamObserver<?>) observer).isCancelled()) return;
                                        observer.onNext(reply("second"));
                                        observer.onCompleted();
                                    }),
                                    900,
                                    TimeUnit.MILLISECONDS);
                        }))
                .build();

        String name = InProcessServerBuilder.generateName();
        server =
                InProcessServerBuilder.forName(name).addService(service).build().start();
        channel = InProcessChannelBuilder.forName(name).build();

        ctx = new ServiceEndpointContext(new ServiceDefinition(), channel);
        ctx.setFileDescriptors(Map.of(file.getName(), file));
        var descriptor = file.findServiceByName("Svc");
        ctx.setServiceByFqn(Map.of(SERVICE, descriptor));
        Map<String, com.google.protobuf.Descriptors.MethodDescriptor> byKey = new HashMap<>();
        for (var md : descriptor.getMethods()) byKey.put(SERVICE + "/" + md.getName(), md);
        ctx.setMethodByKey(byKey);
        var types = com.google.protobuf.util.JsonFormat.TypeRegistry.newBuilder();
        types.add(request);
        types.add(reply);
        types.add(page);
        ctx.setTypeRegistry(types.build());
    }

    @AfterAll
    static void stop() {
        channel.shutdownNow();
        server.shutdownNow();
        LATER.shutdownNow();
    }

    @BeforeEach
    void forgetCalls() {
        CALLS.clear();
    }

    /** Every unary call site of the dispatcher. */
    enum UnaryPath {
        WIRE_BOTH_WAYS(d -> d.dispatch(
                route("Get", MethodType.UNARY, "*"), ctx, Map.of(), Map.of(), "{\"note\":\"a\"}", new Metadata())),
        WIRE_RESPONSE(d ->
                d.dispatch(route("Get", MethodType.UNARY, "note"), ctx, Map.of(), Map.of(), "\"a\"", new Metadata())),
        DECODED_RESPONSE(
                d -> d.dispatch(route("List", MethodType.UNARY, "*"), ctx, Map.of(), Map.of(), "{}", new Metadata())),
        MERGE_SOURCE(
                d -> d.dispatchStreamingMessages(route("Get", MethodType.UNARY, "*"), ctx, Map.of(), new Metadata())
                        .then()),
        BY_NAME(d ->
                d.dispatchRequest(ctx, SERVICE, "Get", DynamicMessage.getDefaultInstance(request), new Metadata())),
        DIRECT_JSON(d -> d.dispatchDirect(ctx, SERVICE, "Get", "{}", new Metadata())),
        BY_ROUTE_MESSAGE(d -> d.dispatchMessage(route("Get", MethodType.UNARY, "*"), ctx, Map.of(), new Metadata()));

        final java.util.function.Function<ReactiveGrpcDispatcher, Mono<?>> call;

        UnaryPath(java.util.function.Function<ReactiveGrpcDispatcher, Mono<?>> call) {
            this.call = call;
        }
    }

    @ParameterizedTest
    @EnumSource(UnaryPath.class)
    @DisplayName("GIVEN a unary call in flight WHEN the subscriber cancels SHOULD cancel the upstream call")
    void GIVEN_unaryInFlight_WHEN_subscriberCancels_SHOULD_cancelUpstream(UnaryPath path) throws Exception {
        var subscription = path.call.apply(dispatcher(Duration.ZERO)).subscribe(v -> {}, e -> {});
        Seen seen = nextCall();

        subscription.dispose();

        assertThat(seen.cancelled().await(2, TimeUnit.SECONDS))
                .as("backend saw the cancellation of %s", path)
                .isTrue();
    }

    @ParameterizedTest
    @EnumSource(UnaryPath.class)
    @DisplayName("GIVEN no configured deadline WHEN a unary call is made SHOULD send a 30 s deadline")
    void GIVEN_noConfiguredDeadline_WHEN_unaryCall_SHOULD_sendThirtySeconds(UnaryPath path) throws Exception {
        var subscription = path.call.apply(dispatcher(null)).subscribe(v -> {}, e -> {});
        Seen seen = nextCall();
        subscription.dispose();

        assertThat(seen.deadline()).as("deadline of %s", path).isNotNull();
        assertThat(seen.deadline().timeRemaining(TimeUnit.MILLISECONDS)).isBetween(20_000L, 30_000L);
    }

    @Test
    @DisplayName("GIVEN default-deadline explicitly 0 WHEN a unary call is made SHOULD send no deadline")
    void GIVEN_zeroDeadline_WHEN_unaryCall_SHOULD_sendNoDeadline() throws Exception {
        var subscription =
                UnaryPath.BY_NAME.call.apply(dispatcher(Duration.ZERO)).subscribe(v -> {}, e -> {});
        Seen seen = nextCall();
        subscription.dispose();

        assertThat(seen.deadline()).isNull();
    }

    @Test
    @DisplayName("GIVEN a short default deadline WHEN the backend never answers SHOULD fail with DEADLINE_EXCEEDED")
    void GIVEN_shortDeadline_WHEN_backendHangs_SHOULD_failDeadlineExceeded() {
        var call = UnaryPath.BY_NAME.call.apply(dispatcher(Duration.ofMillis(300)));

        assertThatThrownBy(() -> call.block(Duration.ofSeconds(10)))
                .isInstanceOf(StatusRuntimeException.class)
                .hasMessageContaining("DEADLINE_EXCEEDED");
    }

    @Test
    @DisplayName("GIVEN a short default deadline WHEN server streams outlive it SHOULD deliver every message")
    void GIVEN_shortDeadline_WHEN_serverStreamOutlivesIt_SHOULD_deliverAll() {
        var dispatcher = dispatcher(Duration.ofMillis(300));
        var route = route("Watch", MethodType.SERVER_STREAMING, "*");
        Duration wait = Duration.ofSeconds(10);

        // NDJSON, SSE frames and a push gRPC source: the three server-streaming entry points.
        List<byte[]> ndjson = dispatcher
                .dispatchStreaming(route, ctx, Map.of(), Map.of(), "{}", new Metadata())
                .collectList()
                .block(wait);
        List<Integer> sse = dispatcher
                .dispatchStreamingFrames(
                        route,
                        ctx,
                        Map.of(),
                        Map.of(),
                        "{}",
                        new Metadata(),
                        DefaultDataBufferFactory.sharedInstance,
                        new byte[0],
                        new byte[] {10},
                        256)
                .map(buffer -> {
                    int size = buffer.readableByteCount();
                    DataBufferUtils.release(buffer);
                    return size;
                })
                .collectList()
                .block(wait);
        List<DynamicMessage> source = dispatcher
                .dispatchStreamingRequest(
                        ctx, SERVICE, "Watch", DynamicMessage.getDefaultInstance(request), new Metadata())
                .collectList()
                .block(wait);

        assertThat(ndjson).hasSize(2);
        assertThat(sse).hasSize(2);
        assertThat(source).hasSize(2);
        assertThat(CALLS).extracting(Seen::deadline).containsOnlyNulls();
    }

    @Test
    @DisplayName("GIVEN no configured deadline WHEN a client-streaming upload is made SHOULD send no deadline")
    void GIVEN_noConfiguredDeadline_WHEN_upload_SHOULD_sendNoDeadline() {
        var dispatcher = dispatcher(null);
        Duration wait = Duration.ofSeconds(10);

        dispatcher
                .dispatchClientStreaming(
                        route("Upload", MethodType.CLIENT_STREAMING, "*"),
                        ctx,
                        Map.of(),
                        Map.of(),
                        Flux.just("{}"),
                        new Metadata())
                .block(wait);
        dispatcher
                .dispatchClientStreamingDirect(ctx, SERVICE, "Upload", List.of("{}"), new Metadata())
                .block(wait);

        assertThat(CALLS).hasSize(2).extracting(Seen::deadline).containsOnlyNulls();
    }

    private static Seen nextCall() throws InterruptedException {
        Seen seen = CALLS.poll(5, TimeUnit.SECONDS);
        assertThat(seen).as("backend received the call").isNotNull();
        return seen;
    }

    /** A dispatcher with the given {@code client.default-deadline}; null leaves it unconfigured. */
    private static ReactiveGrpcDispatcher dispatcher(Duration defaultDeadline) {
        var props = new GatewayProperties();
        if (defaultDeadline != null) props.getClient().setDefaultDeadline(defaultDeadline);
        var serde = new SerdeSelector(new StaticSerdeDetector(), new DynamicProtoSerde(new GrpcDescriptorCache()));
        return new ReactiveGrpcDispatcher(
                new GrpcRequestBuilder(), serde, new GrpcDescriptorCache(), new WireJsonTranscoder(), props);
    }

    private static RouteDefinition route(String method, MethodType type, String body) {
        return RouteDefinition.builder(SERVICE, method, type, "svc")
                .httpBinding("POST", "/v1/" + method, body)
                .build();
    }

    private static void record(String method, StreamObserver<DynamicMessage> observer) {
        var cancelled = new CountDownLatch(1);
        ((ServerCallStreamObserver<DynamicMessage>) observer).setOnCancelHandler(cancelled::countDown);
        CALLS.add(new Seen(method, Context.current().getDeadline(), cancelled));
    }

    private static DynamicMessage reply(String id) {
        return DynamicMessage.newBuilder(reply)
                .setField(reply.findFieldByName("id"), id)
                .build();
    }

    private static io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> grpcMethod(
            String name, MethodType type, Descriptor response) {
        return io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(type)
                .setFullMethodName(SERVICE + "/" + name)
                .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(request))
                .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(response))
                .build();
    }

    private static MethodDescriptorProto.Builder method(String name, String output) {
        return MethodDescriptorProto.newBuilder()
                .setName(name)
                .setInputType(".cancel.Req")
                .setOutputType(".cancel." + output);
    }

    private static FieldDescriptorProto scalar(String name, int number) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .build();
    }
}
