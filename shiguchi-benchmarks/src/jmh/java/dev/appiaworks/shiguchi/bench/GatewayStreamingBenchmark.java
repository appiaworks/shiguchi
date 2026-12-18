package dev.appiaworks.shiguchi.bench;

import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.Descriptors.ServiceDescriptor;
import dev.appiaworks.shiguchi.bench.proto.ListOrdersRequest;
import dev.appiaworks.shiguchi.bench.proto.OrderResponse;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerServiceDefinition;
import io.grpc.protobuf.ProtoFileDescriptorSupplier;
import io.grpc.protobuf.ProtoServiceDescriptorSupplier;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.protobuf.services.ProtoReflectionServiceV1;
import io.grpc.stub.ServerCalls;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.web.reactive.function.BodyExtractors;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * A server stream through the whole gateway over HTTP: one {@code POST /bench.Orders/List} per
 * operation, answered by {@code items} small messages as NDJSON or as server-sent events. Divide by
 * {@code items} for the cost of one item on the response path, which the unary {@link
 * GatewayHttpBenchmark} cannot show.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 3)
@Measurement(iterations = 5, time = 3)
@Fork(1)
public class GatewayStreamingBenchmark {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class GatewayApp {}

    private static final String PATH = "/bench.Orders/List";
    private static final String REQUEST_BODY = "{\"count\":1}";

    @Param({"200"})
    public int items;

    private Server backend;
    private ConfigurableApplicationContext gateway;
    private WebClient client;

    /** The proto schema server reflection serves for the dynamic service. */
    private record Schema(FileDescriptor file, ServiceDescriptor service)
            implements ProtoFileDescriptorSupplier, ProtoServiceDescriptorSupplier {
        @Override
        public FileDescriptor getFileDescriptor() {
            return file;
        }

        @Override
        public ServiceDescriptor getServiceDescriptor() {
            return service;
        }
    }

    @Setup(Level.Trial)
    public void setUp() throws Exception {
        OrderResponse order = BenchOrders.order(1, 3);
        FileDescriptor file = OrderResponse.getDescriptor().getFile();
        var list = io.grpc.MethodDescriptor.<ListOrdersRequest, OrderResponse>newBuilder()
                .setType(MethodType.SERVER_STREAMING)
                .setFullMethodName("bench.Orders/List")
                .setRequestMarshaller(ProtoUtils.marshaller(ListOrdersRequest.getDefaultInstance()))
                .setResponseMarshaller(ProtoUtils.marshaller(OrderResponse.getDefaultInstance()))
                .build();
        var descriptor = io.grpc.ServiceDescriptor.newBuilder("bench.Orders")
                .setSchemaDescriptor(new Schema(file, file.findServiceByName("Orders")))
                .addMethod(list)
                .build();
        int count = items;
        backend = ServerBuilder.forPort(0)
                .addService(ServerServiceDefinition.builder(descriptor)
                        .addMethod(list, ServerCalls.asyncServerStreamingCall((request, observer) -> {
                            for (int i = 0; i < count; i++) {
                                observer.onNext(order);
                            }
                            observer.onCompleted();
                        }))
                        .build())
                .addService(ProtoReflectionServiceV1.newInstance())
                .build()
                .start();

        gateway = new SpringApplicationBuilder(GatewayApp.class)
                .web(WebApplicationType.REACTIVE)
                .properties(
                        "server.port=0",
                        "spring.main.banner-mode=off",
                        "logging.level.root=WARN",
                        "shiguchi.ui.enabled=false",
                        "shiguchi.graphql.enabled=false",
                        "shiguchi.openapi.enabled=false",
                        "shiguchi.rest.auto-mapping=true",
                        "shiguchi.services[0].name=orders",
                        "shiguchi.services[0].mode=DYNAMIC",
                        "shiguchi.services[0].host=localhost",
                        "shiguchi.services[0].port=" + backend.getPort())
                .run();
        client = WebClient.create(
                "http://localhost:" + gateway.getEnvironment().getRequiredProperty("local.server.port"));

        // Fail here, not in the numbers, if the gateway does not stream every item.
        requireStream("application/x-ndjson", "{");
        requireStream("text/event-stream", "data:");
    }

    private void requireStream(String accept, String linePrefix) {
        String body = new String(stream(accept), StandardCharsets.UTF_8);
        long lines = body.lines().filter(line -> line.startsWith(linePrefix)).count();
        if (lines != items || !body.contains("benchmark-order-1")) {
            throw new IllegalStateException("expected " + items + " " + accept + " items, got: " + body);
        }
    }

    private byte[] stream(String accept) {
        return client.post()
                .uri(PATH)
                .header("Content-Type", "application/json")
                .header("Accept", accept)
                .bodyValue(REQUEST_BODY)
                .exchangeToMono(response -> {
                    String type =
                            String.valueOf(response.headers().asHttpHeaders().getContentType());
                    if (response.statusCode().value() != 200 || !type.startsWith(accept)) {
                        return response.createError();
                    }
                    return DataBufferUtils.join(response.body(BodyExtractors.toDataBuffers()))
                            .map(buffer -> {
                                byte[] bytes = new byte[buffer.readableByteCount()];
                                buffer.read(bytes);
                                DataBufferUtils.release(buffer);
                                return bytes;
                            });
                })
                .block(Duration.ofSeconds(30));
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (gateway != null) gateway.close();
        if (backend != null) backend.shutdownNow();
    }

    @Benchmark
    public byte[] ndjson() {
        return stream("application/x-ndjson");
    }

    @Benchmark
    public byte[] sse() {
        return stream("text/event-stream");
    }
}
