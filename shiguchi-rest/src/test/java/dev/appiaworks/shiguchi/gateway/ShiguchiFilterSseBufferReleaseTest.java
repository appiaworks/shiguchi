package dev.appiaworks.shiguchi.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.rest.GrpcPathMatcher;
import dev.appiaworks.shiguchi.rest.GrpcRequestBuilder;
import dev.appiaworks.shiguchi.rest.GrpcResponsePaginationExtractor;
import dev.appiaworks.shiguchi.rest.GrpcStatusMapper;
import dev.appiaworks.shiguchi.rest.MergeDispatcher;
import dev.appiaworks.shiguchi.rest.ReactiveGrpcDispatcher;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.netty.buffer.PooledByteBufAllocator;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.NettyDataBuffer;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.web.server.adapter.DefaultServerWebExchange;
import org.springframework.web.server.i18n.AcceptHeaderLocaleContextResolver;
import org.springframework.web.server.session.DefaultWebSessionManager;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SynchronousSink;

/**
 * A client that stops reading a server stream and then disconnects must not strand the pooled
 * buffers already framed for it.
 */
@DisplayName("ShiguchiFilter streaming buffer release")
class ShiguchiFilterSseBufferReleaseTest {

    @Test
    @DisplayName("GIVEN SSE with keepalives and a slow client WHEN it disconnects SHOULD release every frame buffer")
    void given_sseWithKeepAlive_when_slowClientDisconnects_should_releaseEveryBuffer() {
        assertThat(leakedAfterDisconnect(MediaType.TEXT_EVENT_STREAM, Duration.ofHours(1)))
                .isEmpty();
    }

    @Test
    @DisplayName("GIVEN SSE without keepalives and a slow client WHEN it disconnects SHOULD release every frame buffer")
    void given_sseWithoutKeepAlive_when_slowClientDisconnects_should_releaseEveryBuffer() {
        assertThat(leakedAfterDisconnect(MediaType.TEXT_EVENT_STREAM, Duration.ZERO))
                .isEmpty();
    }

    @Test
    @DisplayName("GIVEN NDJSON and a slow client WHEN it disconnects SHOULD release every frame buffer")
    void given_ndjson_when_slowClientDisconnects_should_releaseEveryBuffer() {
        assertThat(leakedAfterDisconnect(MediaType.APPLICATION_NDJSON, Duration.ofHours(1)))
                .isEmpty();
    }

    /** Streams to a client that reads one frame and hangs up; returns the reference counts left over. */
    private static List<Integer> leakedAfterDisconnect(MediaType accept, Duration keepAlive) {
        var buffers = new NettyDataBufferFactory(new PooledByteBufAllocator(false));
        var allocated = new ArrayList<NettyDataBuffer>();

        var registry = new GrpcRouteRegistry();
        var service = new ServiceDefinition();
        service.setName("inventory");
        var ctx = new ServiceEndpointContext(service, null);
        ctx.addRoute(RouteDefinition.builder(
                        "inventory", "watch", MethodDescriptor.MethodType.SERVER_STREAMING, "inventory.Inventory")
                .httpBinding("GET", "/watch")
                .build());
        registry.registerContext(ctx);

        var properties = new GatewayProperties();
        properties.getRest().getStreaming().setSseKeepalive(keepAlive);

        var authEnforcer = mock(GatewayAuthorizationEnforcer.class);
        when(authEnforcer.enforce(any(), any(), any(), any(), any())).thenReturn(Mono.empty());
        var metadataPopulator = mock(GrpcMetadataPopulator.class);
        when(metadataPopulator.build(any(), any())).thenReturn(Mono.just(new Metadata()));
        var dispatcher = mock(ReactiveGrpcDispatcher.class);
        when(dispatcher.dispatchStreamingFrames(
                        any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(Flux.range(0, 10).handle((Integer i, SynchronousSink<DataBuffer> sink) -> {
                    var buffer = (NettyDataBuffer) buffers.allocateBuffer(64);
                    buffer.write("data: {}\n\n".getBytes(StandardCharsets.UTF_8));
                    allocated.add(buffer);
                    sink.next(buffer);
                }));

        var filter = new ShiguchiFilter(
                registry,
                new GrpcPathMatcher(),
                dispatcher,
                metadataPopulator,
                authEnforcer,
                mock(GrpcStatusMapper.class),
                mock(GrpcResponsePaginationExtractor.class),
                mock(GatewayErrorRenderer.class),
                mock(MergeDispatcher.class),
                mock(GrpcRequestBuilder.class),
                mock(dev.appiaworks.shiguchi.serde.SerdeSelector.class),
                properties);

        var response = new MockServerHttpResponse(buffers);
        var client = new BaseSubscriber<DataBuffer>() {
            @Override
            protected void hookOnSubscribe(Subscription subscription) {
                request(1);
            }

            @Override
            protected void hookOnNext(DataBuffer frame) {
                DataBufferUtils.release(frame);
            }
        };
        response.setWriteHandler(body -> Mono.fromRunnable(() -> body.subscribe(client)));
        var exchange = new DefaultServerWebExchange(
                MockServerHttpRequest.get("/watch").accept(accept).build(),
                response,
                new DefaultWebSessionManager(),
                ServerCodecConfigurer.create(),
                new AcceptHeaderLocaleContextResolver());

        filter.filter(exchange, ignored -> Mono.error(new AssertionError("route not matched")))
                .block(Duration.ofSeconds(10));
        client.cancel();

        assertThat(allocated).as("frames reached the client").isNotEmpty();
        return allocated.stream()
                .map(buffer -> buffer.getNativeBuffer().refCnt())
                .filter(count -> count > 0)
                .toList();
    }
}
