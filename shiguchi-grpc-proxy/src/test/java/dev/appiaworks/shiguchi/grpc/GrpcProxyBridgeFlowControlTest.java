package dev.appiaworks.shiguchi.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.Descriptors.ServiceDescriptor;
import com.google.protobuf.DynamicMessage;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The bridge between a real caller and a real backend, through {@link GrpcProxyHandlerRegistry}.
 * The in-process transport is ready only while the peer has requested messages, so what a sender
 * manages to send shows how far the proxy reads ahead of a slow receiver.
 */
@Timeout(60)
class GrpcProxyBridgeFlowControlTest {

    private static final int MESSAGES = 10_000;
    /** How far a sender may run ahead of a receiver that takes nothing. */
    private static final int READ_AHEAD_BOUND = 5;

    private static final String SERVICE = "dev.flow.Flow";
    private static final FileDescriptor FILE = buildFile();

    private static final io.grpc.MethodDescriptor<byte[], byte[]> UNARY = method("Unary", MethodType.UNARY);
    private static final io.grpc.MethodDescriptor<byte[], byte[]> SERVER_STREAM =
            method("ServerStream", MethodType.SERVER_STREAMING);
    private static final io.grpc.MethodDescriptor<byte[], byte[]> CLIENT_STREAM =
            method("ClientStream", MethodType.CLIENT_STREAMING);
    private static final io.grpc.MethodDescriptor<byte[], byte[]> BIDI = method("Bidi", MethodType.BIDI_STREAMING);

    private final List<Server> servers = new ArrayList<>();
    private final List<ManagedChannel> channels = new ArrayList<>();

    @AfterEach
    void tearDown() {
        channels.forEach(ManagedChannel::shutdownNow);
        servers.forEach(Server::shutdownNow);
    }

    @Test
    @DisplayName("GIVEN a caller that takes nothing WHEN the backend streams as fast as it is ready "
            + "SHOULD stop the backend, then deliver everything once the caller reads")
    void GIVEN_slowCaller_WHEN_serverStreaming_SHOULD_boundBackendThenDeliverAll() throws Exception {
        AtomicInteger sent = new AtomicInteger();
        ManagedChannel caller = inProcess(flooding(SERVER_STREAM, sent, null));
        Caller call = new Caller(caller, SERVER_STREAM);
        call.send(message(0));
        call.halfClose();

        awaitQuiet(sent);
        assertThat(sent.get()).isLessThanOrEqualTo(READ_AHEAD_BOUND);

        call.request(Integer.MAX_VALUE);
        assertThat(call.await().getCode()).isEqualTo(Status.Code.OK);
        assertThat(call.received()).isEqualTo(numbers(MESSAGES));
    }

    @Test
    @DisplayName("GIVEN a backend that takes nothing WHEN the caller streams as fast as it is ready "
            + "SHOULD stop the caller, then deliver everything once the backend reads")
    void GIVEN_slowBackend_WHEN_clientStreaming_SHOULD_boundCallerThenDeliverAll() throws Exception {
        Sink sink = new Sink();
        ManagedChannel caller = inProcess(sink.definition());
        AtomicInteger sent = new AtomicInteger();
        Caller call = new Caller(caller, CLIENT_STREAM, c -> c.sendWhileReady(sent, MESSAGES));
        call.request(1);

        awaitQuiet(sent);
        assertThat(sent.get()).isLessThanOrEqualTo(READ_AHEAD_BOUND);

        sink.observer.get(5, TimeUnit.SECONDS).request(Integer.MAX_VALUE);
        assertThat(call.await().getCode()).isEqualTo(Status.Code.OK);
        assertThat(sink.received).containsExactlyElementsOf(numbers(MESSAGES));
        assertThat(call.received()).containsExactly(MESSAGES);
    }

    @Test
    @DisplayName("GIVEN both sides read one message at a time WHEN a bidi call runs "
            + "SHOULD deliver every message in order without stalling")
    void GIVEN_oneAtATime_WHEN_bidiStreaming_SHOULD_deliverAllInOrder() throws Exception {
        ManagedChannel caller = inProcess(echoOneAtATime());
        AtomicInteger sent = new AtomicInteger();
        Caller call = new Caller(caller, BIDI, c -> c.sendWhileReady(sent, 5_000));
        call.onMessage = () -> call.request(1);
        call.request(1);

        assertThat(call.await().getCode()).isEqualTo(Status.Code.OK);
        assertThat(call.received()).isEqualTo(numbers(5_000));
    }

    @Test
    @DisplayName("GIVEN a unary call WHEN proxied SHOULD return the backend's response")
    void GIVEN_unaryCall_WHEN_proxied_SHOULD_returnResponse() throws Exception {
        ManagedChannel caller = inProcess(ServerServiceDefinition.builder(SERVICE)
                .addMethod(UNARY, ServerCalls.asyncUnaryCall((request, response) -> {
                    response.onNext(request);
                    response.onCompleted();
                }))
                .build());
        Caller call = new Caller(caller, UNARY);
        call.request(2);
        call.send(message(7));
        call.halfClose();

        assertThat(call.await().getCode()).isEqualTo(Status.Code.OK);
        assertThat(call.received()).containsExactly(7);
    }

    @Test
    @DisplayName("GIVEN payloads the proxy's descriptors cannot parse WHEN proxied SHOULD forward them byte for byte")
    void GIVEN_unparseablePayload_WHEN_proxied_SHOULD_forwardBytesUnchanged() throws Exception {
        // Field 1 announces five bytes and carries one.
        byte[] payload = {0x0A, 0x05, 0x61};
        ManagedChannel caller = inProcess(ServerServiceDefinition.builder(SERVICE)
                .addMethod(UNARY, ServerCalls.asyncUnaryCall((request, response) -> {
                    response.onNext(request);
                    response.onCompleted();
                }))
                .build());
        Caller call = new Caller(caller, UNARY);
        call.request(2);
        call.send(payload);
        call.halfClose();

        assertThat(call.await().getCode()).isEqualTo(Status.Code.OK);
        assertThat(call.messages).containsExactly(payload);
    }

    @Test
    @DisplayName("GIVEN a caller that half-closes without a message WHEN client streaming SHOULD reach the backend")
    void GIVEN_emptyClientStream_WHEN_halfClosed_SHOULD_completeBackend() throws Exception {
        Sink sink = new Sink();
        ManagedChannel caller = inProcess(sink.definition());
        Caller call = new Caller(caller, CLIENT_STREAM);
        call.request(1);
        call.halfClose();

        assertThat(call.await().getCode()).isEqualTo(Status.Code.OK);
        assertThat(call.received()).containsExactly(0);
    }

    @Test
    @DisplayName("GIVEN a slow caller WHEN the backend fails after some messages SHOULD deliver the status "
            + "and trailers")
    void GIVEN_slowCaller_WHEN_backendFails_SHOULD_deliverStatusAndTrailers() throws Exception {
        Metadata.Key<String> detail = Metadata.Key.of("x-detail", Metadata.ASCII_STRING_MARSHALLER);
        Metadata trailers = new Metadata();
        trailers.put(detail, "out of stock");
        ManagedChannel caller = inProcess(ServerServiceDefinition.builder(SERVICE)
                .addMethod(SERVER_STREAM, ServerCalls.asyncServerStreamingCall((request, response) -> {
                    for (int i = 0; i < 3; i++) response.onNext(message(i));
                    response.onError(Status.FAILED_PRECONDITION.asRuntimeException(trailers));
                }))
                .build());
        Caller call = new Caller(caller, SERVER_STREAM);
        call.send(message(0));
        call.halfClose();
        call.request(Integer.MAX_VALUE);

        assertThat(call.await().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(call.trailers.get(detail)).isEqualTo("out of stock");
        assertThat(call.received()).isEqualTo(numbers(3));
    }

    @Test
    @DisplayName("GIVEN a backend that takes nothing WHEN it fails SHOULD close the stalled caller with its status")
    void GIVEN_stalledCaller_WHEN_backendFails_SHOULD_closeCaller() throws Exception {
        Sink sink = new Sink();
        ManagedChannel caller = inProcess(sink.definition());
        AtomicInteger sent = new AtomicInteger();
        Caller call = new Caller(caller, CLIENT_STREAM, c -> c.sendWhileReady(sent, MESSAGES));
        call.request(1);
        awaitQuiet(sent);

        sink.observer.get(5, TimeUnit.SECONDS).onError(Status.ABORTED.asRuntimeException());

        assertThat(call.await().getCode()).isEqualTo(Status.Code.ABORTED);
    }

    @Test
    @DisplayName("GIVEN a stalled server stream WHEN the caller cancels SHOULD cancel the backend call")
    void GIVEN_stalledServerStream_WHEN_callerCancels_SHOULD_cancelBackend() throws Exception {
        AtomicInteger sent = new AtomicInteger();
        CountDownLatch cancelled = new CountDownLatch(1);
        ManagedChannel caller = inProcess(flooding(SERVER_STREAM, sent, cancelled));
        Caller call = new Caller(caller, SERVER_STREAM);
        call.send(message(0));
        call.halfClose();
        awaitQuiet(sent);

        call.cancel();

        assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(call.await().getCode()).isEqualTo(Status.Code.CANCELLED);
    }

    @Test
    @DisplayName("GIVEN a stalled client stream WHEN the caller cancels SHOULD cancel the backend call")
    void GIVEN_stalledClientStream_WHEN_callerCancels_SHOULD_cancelBackend() throws Exception {
        Sink sink = new Sink();
        ManagedChannel caller = inProcess(sink.definition());
        AtomicInteger sent = new AtomicInteger();
        Caller call = new Caller(caller, CLIENT_STREAM, c -> c.sendWhileReady(sent, MESSAGES));
        awaitQuiet(sent);

        call.cancel();

        assertThat(sink.cancelled.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    @DisplayName("GIVEN the Netty transport and a caller that takes nothing WHEN the backend streams large "
            + "messages SHOULD stop the backend, then deliver everything")
    void GIVEN_nettyAndSlowCaller_WHEN_serverStreaming_SHOULD_boundBackendThenDeliverAll() throws Exception {
        int messages = 2_000;
        int window = 64 * 1024;
        String large = "x".repeat(32 * 1024);
        AtomicInteger sent = new AtomicInteger();
        Server backend = start(NettyServerBuilder.forPort(0)
                .flowControlWindow(window)
                .addService(flooding(SERVER_STREAM, sent, null, messages, i -> message(large)))
                .build());
        ManagedChannel toBackend = track(NettyChannelBuilder.forAddress("localhost", backend.getPort())
                .flowControlWindow(window)
                .usePlaintext()
                .build());
        Server proxy = start(NettyServerBuilder.forPort(0)
                .flowControlWindow(window)
                .fallbackHandlerRegistry(proxyTo(toBackend))
                .build());
        Caller call = new Caller(
                track(NettyChannelBuilder.forAddress("localhost", proxy.getPort())
                        .flowControlWindow(window)
                        .usePlaintext()
                        .build()),
                SERVER_STREAM);
        call.send(message(0));
        call.halfClose();

        awaitQuiet(sent);
        // Two transports buffer about a window each: a few dozen 32 KiB messages, not the stream.
        assertThat(sent.get()).isBetween(1, 100);

        call.request(Integer.MAX_VALUE);
        assertThat(call.await().getCode()).isEqualTo(Status.Code.OK);
        assertThat(call.messages).hasSize(messages);
    }

    // -------------------------------------------------------------------------
    // Fixtures

    /** Caller -> proxy -> {@code backendService}, all in process; returns the caller's channel. */
    private ManagedChannel inProcess(ServerServiceDefinition backendService) throws IOException {
        String backendName = InProcessServerBuilder.generateName();
        start(InProcessServerBuilder.forName(backendName)
                .addService(backendService)
                .build());
        String proxyName = InProcessServerBuilder.generateName();
        start(InProcessServerBuilder.forName(proxyName)
                .fallbackHandlerRegistry(proxyTo(
                        track(InProcessChannelBuilder.forName(backendName).build())))
                .build());
        return track(InProcessChannelBuilder.forName(proxyName).build());
    }

    private Server start(Server server) throws IOException {
        servers.add(server);
        return server.start();
    }

    private ManagedChannel track(ManagedChannel channel) {
        channels.add(channel);
        return channel;
    }

    private static GrpcProxyHandlerRegistry proxyTo(ManagedChannel backend) {
        ServiceDefinition config = new ServiceDefinition();
        config.setName("flow-svc");
        config.setHost("localhost");
        config.setPort(9090);
        ServiceEndpointContext ctx = new ServiceEndpointContext(config, backend);
        ServiceDescriptor service = FILE.findServiceByName("Flow");
        ctx.setServiceByFqn(Map.of(SERVICE, service));
        ctx.setMethodByKey(
                service.getMethods().stream().collect(Collectors.toMap(m -> SERVICE + "/" + m.getName(), m -> m)));
        GrpcRouteRegistry routes = new GrpcRouteRegistry() {
            @Override
            public java.util.Optional<ServiceEndpointContext> contextByServiceFqn(String fqn) {
                return java.util.Optional.of(ctx);
            }
        };
        return new GrpcProxyHandlerRegistry(routes, new GrpcDescriptorCache());
    }

    private static ServerServiceDefinition flooding(
            io.grpc.MethodDescriptor<byte[], byte[]> method, AtomicInteger sent, CountDownLatch cancelled) {
        return flooding(method, sent, cancelled, MESSAGES, GrpcProxyBridgeFlowControlTest::message);
    }

    /** A server-streaming backend that sends {@code total} messages as fast as the call is ready. */
    private static ServerServiceDefinition flooding(
            io.grpc.MethodDescriptor<byte[], byte[]> method,
            AtomicInteger sent,
            CountDownLatch cancelled,
            int total,
            java.util.function.IntFunction<byte[]> messages) {
        return ServerServiceDefinition.builder(SERVICE)
                .addMethod(method, ServerCalls.asyncServerStreamingCall((request, response) -> {
                    var call = (ServerCallStreamObserver<byte[]>) response;
                    if (cancelled != null) call.setOnCancelHandler(cancelled::countDown);
                    call.setOnReadyHandler(() -> {
                        while (call.isReady() && sent.get() < total) {
                            call.onNext(messages.apply(sent.getAndIncrement()));
                            if (sent.get() == total) call.onCompleted();
                        }
                    });
                }))
                .build();
    }

    /** A bidi backend that takes one message, echoes it, and takes the next only when ready again. */
    private static ServerServiceDefinition echoOneAtATime() {
        return ServerServiceDefinition.builder(SERVICE)
                .addMethod(BIDI, ServerCalls.asyncBidiStreamingCall(response -> {
                    var call = (ServerCallStreamObserver<byte[]>) response;
                    call.disableAutoRequest();
                    var wanted = new java.util.concurrent.atomic.AtomicBoolean();
                    call.setOnReadyHandler(() -> {
                        if (wanted.compareAndSet(true, false)) call.request(1);
                    });
                    call.request(1);
                    return new StreamObserver<>() {
                        @Override
                        public void onNext(byte[] value) {
                            call.onNext(value);
                            wanted.set(true);
                            if (call.isReady() && wanted.compareAndSet(true, false)) call.request(1);
                        }

                        @Override
                        public void onError(Throwable t) {}

                        @Override
                        public void onCompleted() {
                            call.onCompleted();
                        }
                    };
                }))
                .build();
    }

    /** A client-streaming backend that reads only what the test requests, and answers the count. */
    private static final class Sink {
        final CompletableFuture<ServerCallStreamObserver<byte[]>> observer = new CompletableFuture<>();
        final List<Integer> received = new CopyOnWriteArrayList<>();
        final CountDownLatch cancelled = new CountDownLatch(1);

        ServerServiceDefinition definition() {
            return ServerServiceDefinition.builder(SERVICE)
                    .addMethod(CLIENT_STREAM, ServerCalls.asyncClientStreamingCall(response -> {
                        var call = (ServerCallStreamObserver<byte[]>) response;
                        call.disableAutoRequest();
                        call.setOnCancelHandler(cancelled::countDown);
                        observer.complete(call);
                        return new StreamObserver<>() {
                            @Override
                            public void onNext(byte[] value) {
                                received.add(number(value));
                            }

                            @Override
                            public void onError(Throwable t) {}

                            @Override
                            public void onCompleted() {
                                call.onNext(message(received.size()));
                                call.onCompleted();
                            }
                        };
                    }))
                    .build();
        }
    }

    /** A caller with hand-driven flow control. */
    private static final class Caller {
        private final ClientCall<byte[], byte[]> call;
        private final CompletableFuture<Status> closed = new CompletableFuture<>();
        final List<byte[]> messages = new CopyOnWriteArrayList<>();
        final AtomicReference<Boolean> halfClosed = new AtomicReference<>(false);
        volatile Metadata trailers;
        volatile Runnable onMessage = () -> {};

        Caller(ManagedChannel channel, io.grpc.MethodDescriptor<byte[], byte[]> method) {
            this(channel, method, c -> {});
        }

        Caller(ManagedChannel channel, io.grpc.MethodDescriptor<byte[], byte[]> method, Consumer<Caller> onReady) {
            call = channel.newCall(method, CallOptions.DEFAULT);
            call.start(
                    new ClientCall.Listener<>() {
                        @Override
                        public void onReady() {
                            onReady.accept(Caller.this);
                        }

                        @Override
                        public void onMessage(byte[] message) {
                            messages.add(message);
                            onMessage.run();
                        }

                        @Override
                        public void onClose(Status status, Metadata closingTrailers) {
                            trailers = closingTrailers;
                            closed.complete(status);
                        }
                    },
                    new Metadata());
        }

        /** Sends numbered messages while the call is ready, then half-closes. Called from onReady only. */
        synchronized void sendWhileReady(AtomicInteger sent, int total) {
            while (call.isReady() && sent.get() < total) call.sendMessage(message(sent.getAndIncrement()));
            if (sent.get() == total && halfClosed.compareAndSet(false, true)) call.halfClose();
        }

        synchronized void send(byte[] message) {
            call.sendMessage(message);
        }

        synchronized void halfClose() {
            call.halfClose();
        }

        synchronized void request(int count) {
            call.request(count);
        }

        synchronized void cancel() {
            call.cancel("test cancels", null);
        }

        Status await() throws Exception {
            return closed.get(30, TimeUnit.SECONDS);
        }

        List<Integer> received() {
            return messages.stream().map(GrpcProxyBridgeFlowControlTest::number).toList();
        }
    }

    /** Waits until the counter has not moved for half a second. */
    private static void awaitQuiet(AtomicInteger counter) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        int last = -1;
        while (System.nanoTime() < deadline) {
            int now = counter.get();
            if (now == last && now > 0) return;
            last = now;
            Thread.sleep(500);
        }
    }

    private static List<Integer> numbers(int count) {
        return IntStream.range(0, count).boxed().toList();
    }

    private static byte[] message(int number) {
        return message(Integer.toString(number));
    }

    /** The wire form of {@code Msg { data: value }}. */
    private static byte[] message(String value) {
        var type = FILE.findMessageTypeByName("Msg");
        return DynamicMessage.newBuilder(type)
                .setField(type.findFieldByName("data"), value)
                .build()
                .toByteArray();
    }

    private static int number(byte[] message) {
        var type = FILE.findMessageTypeByName("Msg");
        try {
            return Integer.parseInt(
                    (String) DynamicMessage.parseFrom(type, message).getField(type.findFieldByName("data")));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static io.grpc.MethodDescriptor<byte[], byte[]> method(String name, MethodType type) {
        return io.grpc.MethodDescriptor.<byte[], byte[]>newBuilder()
                .setType(type)
                .setFullMethodName(SERVICE + "/" + name)
                .setRequestMarshaller(Bytes.INSTANCE)
                .setResponseMarshaller(Bytes.INSTANCE)
                .build();
    }

    private enum Bytes implements io.grpc.MethodDescriptor.Marshaller<byte[]> {
        INSTANCE;

        @Override
        public InputStream stream(byte[] value) {
            return new ByteArrayInputStream(value);
        }

        @Override
        public byte[] parse(InputStream stream) {
            try {
                return stream.readAllBytes();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static FileDescriptor buildFile() {
        var service = ServiceDescriptorProto.newBuilder().setName("Flow");
        for (String[] rpc : new String[][] {
            {"Unary", "", ""}, {"ServerStream", "", "s"}, {"ClientStream", "c", ""}, {"Bidi", "c", "s"}
        }) {
            service.addMethod(MethodDescriptorProto.newBuilder()
                    .setName(rpc[0])
                    .setInputType(".dev.flow.Msg")
                    .setOutputType(".dev.flow.Msg")
                    .setClientStreaming(!rpc[1].isEmpty())
                    .setServerStreaming(!rpc[2].isEmpty()));
        }
        try {
            return FileDescriptor.buildFrom(
                    FileDescriptorProto.newBuilder()
                            .setName("flow.proto")
                            .setPackage("dev.flow")
                            .setSyntax("proto3")
                            .addMessageType(DescriptorProto.newBuilder()
                                    .setName("Msg")
                                    .addField(FieldDescriptorProto.newBuilder()
                                            .setName("data")
                                            .setNumber(1)
                                            .setType(FieldDescriptorProto.Type.TYPE_STRING)
                                            .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)))
                            .addService(service)
                            .build(),
                    new FileDescriptor[0]);
        } catch (com.google.protobuf.Descriptors.DescriptorValidationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
