package dev.appiaworks.shiguchi.bench;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.Descriptors.MethodDescriptor;
import com.google.protobuf.Descriptors.ServiceDescriptor;
import com.google.protobuf.DynamicMessage;
import dev.appiaworks.shiguchi.grpc.GrpcDescriptorCache;
import dev.appiaworks.shiguchi.grpc.GrpcProxyHandlerRegistry;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.ServerMethodDefinition;
import io.grpc.ServerServiceDefinition;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Measures GrpcProxyHandlerRegistry.lookupMethod() hot path:
 *  - baseline: builds new ServerMethodDefinition on every call
 *  - optimized: ServerMethodDefinition cached (P1-D fix)
 *
 * Also measures GrpcDescriptorCache.resolve() to isolate its cost.
 *
 * <p>The {@code bridge_*} legs forward a message through the production proxy bridge (client,
 * proxy and echoing backend all in process), so the same leg measures whatever marshalling the
 * bridge uses; run it on two commits to compare. The {@code marshal_*} legs isolate the two
 * marshallings the bridge can do per message and direction: parse and re-serialise a
 * {@code DynamicMessage}, or hand the bytes through.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Benchmark)
public class GrpcProxyBenchmark {

    private GrpcProxyHandlerRegistry handlerRegistry;
    private GrpcDescriptorCache descriptorCache;
    private ServiceEndpointContext ctx;
    private ServiceDescriptor serviceDescriptor;
    private MethodDescriptor methodDescriptor;
    private ManagedChannel channel;

    private static final String FULL_METHOD = "com.example.BenchService/GetItem";

    @Setup(Level.Trial)
    public void setup() throws Exception {
        // Channel points at a dead port on purpose: the benchmarked paths (lookupMethod,
        // descriptorCache.resolve, marshallerFor) only need a non-null channel reference —
        // no RPC is ever issued, so nothing has to be listening.
        channel = ManagedChannelBuilder.forAddress("localhost", 19999)
                .usePlaintext()
                .build();

        var itemMsg = DescriptorProto.newBuilder()
                .setName("Item")
                .addField(FieldDescriptorProto.newBuilder()
                        .setName("id")
                        .setNumber(1)
                        .setType(FieldDescriptorProto.Type.TYPE_INT64)
                        .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL));
        var requestMsg = DescriptorProto.newBuilder()
                .setName("GetItemRequest")
                .addField(FieldDescriptorProto.newBuilder()
                        .setName("id")
                        .setNumber(1)
                        .setType(FieldDescriptorProto.Type.TYPE_INT64)
                        .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL));
        var svcProto = ServiceDescriptorProto.newBuilder()
                .setName("BenchService")
                .addMethod(MethodDescriptorProto.newBuilder()
                        .setName("GetItem")
                        .setInputType(".GetItemRequest")
                        .setOutputType(".Item"));
        var fd = FileDescriptor.buildFrom(
                FileDescriptorProto.newBuilder()
                        .setName("bench.proto")
                        .setSyntax("proto3")
                        .addMessageType(itemMsg)
                        .addMessageType(requestMsg)
                        .addService(svcProto)
                        .build(),
                new FileDescriptor[0]);

        serviceDescriptor = fd.getServices().get(0);
        methodDescriptor = serviceDescriptor.getMethods().get(0);

        dev.appiaworks.shiguchi.config.ServiceDefinition def = new dev.appiaworks.shiguchi.config.ServiceDefinition();
        def.setName("bench-svc");
        def.setHost("localhost");
        def.setPort(19999);
        ctx = new ServiceEndpointContext(def, channel);
        ctx.setServiceByFqn(java.util.Map.of(serviceDescriptor.getFullName(), serviceDescriptor));
        ctx.setMethodByKey(java.util.Map.of(serviceDescriptor.getFullName() + "/GetItem", methodDescriptor));

        RouteDefinition route = RouteDefinition.builder(
                        serviceDescriptor.getFullName(),
                        "GetItem",
                        io.grpc.MethodDescriptor.MethodType.UNARY,
                        "localhost:19999")
                .httpBinding("GET", "/v1/items/{id}")
                .build();
        ctx.addRoute(route);

        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        registry.registerContext(ctx);

        descriptorCache = new GrpcDescriptorCache();
        handlerRegistry = new GrpcProxyHandlerRegistry(registry, descriptorCache);
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        channel.shutdownNow();
    }

    /** lookupMethod — first call populates cache, subsequent calls hit it (P1-D). */
    @Benchmark
    public ServerMethodDefinition<?, ?> lookupMethod_cached() {
        return handlerRegistry.lookupMethod(FULL_METHOD, "localhost");
    }

    /** GrpcDescriptorCache.resolve() — isolated cost of MethodDescriptor lookup. */
    @Benchmark
    public io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> descriptorCache_resolve() {
        return descriptorCache.resolve(
                ctx, serviceDescriptor, methodDescriptor, io.grpc.MethodDescriptor.MethodType.UNARY);
    }

    /** DynamicMessageMarshaller creation for a descriptor. */
    @Benchmark
    public DynamicMessageMarshaller marshallerFor() {
        return descriptorCache.marshallerFor(methodDescriptor.getInputType());
    }

    /** One unary call through the production bridge: request and response of the given size. */
    @Benchmark
    public byte[] bridge_unaryForward(Bridge bridge) {
        return ClientCalls.blockingUnaryCall(bridge.client, bridge.method, CallOptions.DEFAULT, bridge.payload);
    }

    /** What a DynamicMessage bridge does to one message: parse it, serialise it again. */
    @Benchmark
    public long marshal_dynamicMessage(Bridge bridge) throws IOException {
        DynamicMessage message = bridge.dynamic.parse(new ByteArrayInputStream(bridge.payload));
        return bridge.dynamic.stream(message).transferTo(OutputStream.nullOutputStream());
    }

    /** What a raw-bytes bridge does to one message. */
    @Benchmark
    public long marshal_rawBytes(Bridge bridge) throws IOException {
        byte[] message = bridge.raw.parse(new ByteArrayInputStream(bridge.payload));
        return bridge.raw.stream(message).transferTo(OutputStream.nullOutputStream());
    }

    @State(Scope.Benchmark)
    public static class Bridge {

        /** small: one row (about 30 bytes); large: 1000 rows (about 30 KB). */
        @Param({"small", "large"})
        public String size;

        byte[] payload;
        DynamicMessageMarshaller dynamic;
        io.grpc.MethodDescriptor.Marshaller<byte[]> raw;
        io.grpc.MethodDescriptor<byte[], byte[]> method;
        ManagedChannel client;
        private ManagedChannel toBackend;
        private Server backend;
        private Server proxy;

        @Setup(Level.Trial)
        public void setup() throws Exception {
            var row = DescriptorProto.newBuilder()
                    .setName("Row")
                    .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_INT64))
                    .addField(field("name", 2, FieldDescriptorProto.Type.TYPE_STRING))
                    .addField(field("score", 3, FieldDescriptorProto.Type.TYPE_DOUBLE));
            var table = DescriptorProto.newBuilder()
                    .setName("Table")
                    .addField(field("rows", 1, FieldDescriptorProto.Type.TYPE_MESSAGE)
                            .setTypeName(".bench.Row")
                            .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED));
            var file = FileDescriptor.buildFrom(
                    FileDescriptorProto.newBuilder()
                            .setName("bridge.proto")
                            .setPackage("bench")
                            .setSyntax("proto3")
                            .addMessageType(row)
                            .addMessageType(table)
                            .addService(ServiceDescriptorProto.newBuilder()
                                    .setName("Echo")
                                    .addMethod(MethodDescriptorProto.newBuilder()
                                            .setName("Echo")
                                            .setInputType(".bench.Table")
                                            .setOutputType(".bench.Table")))
                            .build(),
                    new FileDescriptor[0]);
            ServiceDescriptor service = file.getServices().get(0);
            MethodDescriptor echo = service.getMethods().get(0);
            var rowType = file.findMessageTypeByName("Row");
            var tableType = file.findMessageTypeByName("Table");

            var message = DynamicMessage.newBuilder(tableType);
            int rows = size.equals("large") ? 1000 : 1;
            for (int i = 0; i < rows; i++) {
                message.addRepeatedField(
                        tableType.findFieldByName("rows"),
                        DynamicMessage.newBuilder(rowType)
                                .setField(rowType.findFieldByName("id"), (long) i)
                                .setField(rowType.findFieldByName("name"), "row-name-" + i)
                                .setField(rowType.findFieldByName("score"), i * 1.5)
                                .build());
            }
            payload = message.build().toByteArray();

            method = io.grpc.MethodDescriptor.<byte[], byte[]>newBuilder()
                    .setType(io.grpc.MethodDescriptor.MethodType.UNARY)
                    .setFullMethodName("bench.Echo/Echo")
                    .setRequestMarshaller(Bytes.INSTANCE)
                    .setResponseMarshaller(Bytes.INSTANCE)
                    .build();

            String backendName = InProcessServerBuilder.generateName();
            backend = InProcessServerBuilder.forName(backendName)
                    .directExecutor()
                    .addService(ServerServiceDefinition.builder("bench.Echo")
                            .addMethod(method, ServerCalls.asyncUnaryCall((request, response) -> {
                                response.onNext(request);
                                response.onCompleted();
                            }))
                            .build())
                    .build()
                    .start();
            toBackend = InProcessChannelBuilder.forName(backendName)
                    .directExecutor()
                    .build();

            var definition = new dev.appiaworks.shiguchi.config.ServiceDefinition();
            definition.setName("echo-svc");
            definition.setHost("localhost");
            definition.setPort(19999);
            var ctx = new ServiceEndpointContext(definition, toBackend);
            ctx.setServiceByFqn(java.util.Map.of(service.getFullName(), service));
            ctx.setMethodByKey(java.util.Map.of(service.getFullName() + "/Echo", echo));
            ctx.addRoute(RouteDefinition.builder(
                            service.getFullName(), "Echo", io.grpc.MethodDescriptor.MethodType.UNARY, "localhost:19999")
                    .httpBinding("POST", "/v1/echo")
                    .build());
            GrpcRouteRegistry registry = new GrpcRouteRegistry();
            registry.registerContext(ctx);

            GrpcDescriptorCache cache = new GrpcDescriptorCache();
            dynamic = cache.marshallerFor(tableType);
            raw = cache.resolveRaw(ctx, service, echo, io.grpc.MethodDescriptor.MethodType.UNARY)
                    .getRequestMarshaller();

            String proxyName = InProcessServerBuilder.generateName();
            proxy = InProcessServerBuilder.forName(proxyName)
                    .directExecutor()
                    .fallbackHandlerRegistry(new GrpcProxyHandlerRegistry(registry, cache))
                    .build()
                    .start();
            client = InProcessChannelBuilder.forName(proxyName).directExecutor().build();
        }

        @TearDown(Level.Trial)
        public void tearDown() {
            client.shutdownNow();
            proxy.shutdownNow();
            toBackend.shutdownNow();
            backend.shutdownNow();
        }

        private static FieldDescriptorProto.Builder field(String name, int number, FieldDescriptorProto.Type type) {
            return FieldDescriptorProto.newBuilder()
                    .setName(name)
                    .setNumber(number)
                    .setType(type)
                    .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
        }
    }

    /** Client and backend marshalling for the bridge legs: none, so only the proxy's cost differs. */
    enum Bytes implements io.grpc.MethodDescriptor.Marshaller<byte[]> {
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
                throw new java.io.UncheckedIOException(e);
            }
        }
    }
}
