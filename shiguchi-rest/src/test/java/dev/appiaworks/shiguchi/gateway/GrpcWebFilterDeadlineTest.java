package dev.appiaworks.shiguchi.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@DisplayName("gRPC-Web filter and client.default-deadline")
class GrpcWebFilterDeadlineTest {

    private static final ScheduledExecutorService LATER = Executors.newSingleThreadScheduledExecutor();
    private static final AtomicReference<Deadline> SEEN = new AtomicReference<>();

    private static FileDescriptor file;
    private static Server server;
    private static ManagedChannel channel;

    @BeforeAll
    static void start() throws Exception {
        file = FileDescriptor.buildFrom(
                FileDescriptorProto.newBuilder()
                        .setName("web.proto")
                        .setSyntax("proto3")
                        .setPackage("web")
                        .addMessageType(DescriptorProto.newBuilder().setName("Msg"))
                        .addService(ServiceDescriptorProto.newBuilder()
                                .setName("Svc")
                                .addMethod(method("Get"))
                                .addMethod(method("Watch").setServerStreaming(true)))
                        .build(),
                new FileDescriptor[0]);
        var msg = DynamicMessage.getDefaultInstance(file.findMessageTypeByName("Msg"));
        var service = ServerServiceDefinition.builder("web.Svc")
                .addMethod(
                        grpcMethod("Get", io.grpc.MethodDescriptor.MethodType.UNARY),
                        ServerCalls.asyncUnaryCall((DynamicMessage req, StreamObserver<DynamicMessage> observer) -> {
                            SEEN.set(Context.current().getDeadline());
                            observer.onNext(msg);
                            observer.onCompleted();
                        }))
                .addMethod(
                        grpcMethod("Watch", io.grpc.MethodDescriptor.MethodType.SERVER_STREAMING),
                        ServerCalls.asyncServerStreamingCall(
                                (DynamicMessage req, StreamObserver<DynamicMessage> observer) -> {
                                    SEEN.set(Context.current().getDeadline());
                                    observer.onNext(msg);
                                    LATER.schedule(
                                            Context.ROOT.wrap(() -> {
                                                if (((ServerCallStreamObserver<?>) observer).isCancelled()) return;
                                                observer.onNext(msg);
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
    }

    @AfterAll
    static void stop() {
        channel.shutdownNow();
        server.shutdownNow();
        LATER.shutdownNow();
    }

    @Test
    @DisplayName("GIVEN no configured deadline WHEN a unary gRPC-Web call is made SHOULD send a 30 s deadline")
    void GIVEN_noConfiguredDeadline_WHEN_unaryGrpcWeb_SHOULD_sendThirtySeconds() {
        SEEN.set(null);

        call("Get", new GatewayProperties());

        assertThat(SEEN.get()).isNotNull();
        assertThat(SEEN.get().timeRemaining(TimeUnit.MILLISECONDS)).isBetween(20_000L, 30_000L);
    }

    @Test
    @DisplayName("GIVEN a short default deadline WHEN a gRPC-Web stream outlives it SHOULD end OK")
    void GIVEN_shortDeadline_WHEN_grpcWebStreamOutlivesIt_SHOULD_endOk() {
        SEEN.set(null);
        var properties = new GatewayProperties();
        properties.getClient().setDefaultDeadline(Duration.ofMillis(300));

        String body = call("Watch", properties);

        assertThat(SEEN.get()).isNull();
        // Two empty data frames, then the OK trailers.
        assertThat(body).contains("grpc-status:0");
        assertThat(body).startsWith("\0\0\0\0\0\0\0\0\0\0");
    }

    private static String call(String method, GatewayProperties properties) {
        var ctx = mock(ServiceEndpointContext.class);
        var config = new ServiceDefinition();
        config.setName("svc");
        var md = file.findServiceByName("Svc").findMethodByName(method);
        when(ctx.lookupMethod("web.Svc", method)).thenReturn(Optional.of(md));
        when(ctx.isMethodExposed("web.Svc", method)).thenReturn(true);
        when(ctx.getConfig()).thenReturn(config);
        when(ctx.getChannel()).thenReturn(channel);
        var registry = mock(GrpcRouteRegistry.class);
        when(registry.contextByServiceFqn("web.Svc")).thenReturn(Optional.of(ctx));
        when(registry.findBySourceMethod("svc", "web.Svc", method))
                .thenReturn(Optional.of(mock(RouteDefinition.class)));
        var enforcer = mock(GatewayAuthorizationEnforcer.class);
        when(enforcer.enforce(any(), any(), any(), any(), any())).thenReturn(Mono.empty());
        var populator = mock(GrpcMetadataPopulator.class);
        when(populator.build(any(), any())).thenReturn(Mono.just(new Metadata()));
        var filter = new GrpcWebFilter(registry, populator, enforcer, properties);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/web.Svc/" + method)
                .contentType(MediaType.parseMediaType("application/grpc-web+proto"))
                .body(new String(new char[] {0, 0, 0, 0, 0})));

        filter.filter(exchange, mock(WebFilterChain.class)).block(Duration.ofSeconds(10));
        return exchange.getResponse().getBodyAsString().block(Duration.ofSeconds(10));
    }

    private static MethodDescriptorProto.Builder method(String name) {
        return MethodDescriptorProto.newBuilder()
                .setName(name)
                .setInputType(".web.Msg")
                .setOutputType(".web.Msg");
    }

    private static io.grpc.MethodDescriptor<DynamicMessage, DynamicMessage> grpcMethod(
            String name, io.grpc.MethodDescriptor.MethodType type) {
        var marshaller = DynamicMessageMarshaller.forDescriptor(file.findMessageTypeByName("Msg"));
        return io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(type)
                .setFullMethodName("web.Svc/" + name)
                .setRequestMarshaller(marshaller)
                .setResponseMarshaller(marshaller)
                .build();
    }
}
