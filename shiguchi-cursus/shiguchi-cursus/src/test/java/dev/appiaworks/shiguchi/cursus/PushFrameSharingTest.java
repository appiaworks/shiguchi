package dev.appiaworks.shiguchi.cursus;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.ref.WeakReference;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.reactivestreams.Publisher;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.codec.HttpMessageWriter;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.server.HandlerStrategies;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.reactive.result.view.ViewResolver;
import org.springframework.web.reactive.socket.HandshakeInfo;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@DisplayName("Push event frames shared between subscribers")
class PushFrameSharingTest {

    private static final Topic TOPIC = Topic.parse("orders:42");

    private final PushProperties properties = new PushProperties();
    private final MemoryPushBroker broker = new MemoryPushBroker();
    private final MemoryPushStore store = new MemoryPushStore();
    private final PushMetrics metrics = new PushMetrics(new SimpleMeterRegistry());
    private final PushPublisher publisher;

    PushFrameSharingTest() {
        PushProperties.Namespace ns = new PushProperties.Namespace();
        ns.setQos(Qos.AT_LEAST_ONCE);
        properties.getNamespaces().put("orders", ns);
        properties.getConnection().setKeepalive(Duration.ZERO);
        publisher = new PushPublisher(properties, store, broker, metrics);
    }

    @Test
    @DisplayName("GIVEN one event instance WHEN its frame is asked for twice SHOULD encode it once")
    void given_one_event_when_framed_twice_should_encode_once() {
        AtomicInteger encodings = new AtomicInteger();
        PushFrames frames = new PushFrames(e -> {
            encodings.incrementAndGet();
            return PushSubscribeHandler.eventBytes(e);
        });
        PushEvent event = event("7", "{\"n\":1}", Map.of());

        byte[] first = frames.of(event);
        byte[] second = frames.of(event);

        assertThat(second).isSameAs(first).isEqualTo(PushSubscribeHandler.eventBytes(event));
        assertThat(encodings).hasValue(1);
    }

    @Test
    @DisplayName("GIVEN instances with the same id WHEN their content differs SHOULD give each its own frame")
    void given_same_id_different_content_when_framed_should_not_share() {
        PushFrames frames = new PushFrames(PushSubscribeHandler::eventBytes);
        PushEvent plain = event("7", "{\"n\":1}", Map.of());
        PushEvent direct = event("7", "{\"n\":1}", Map.of(PushConnections.DIRECT, "true"));
        PushEvent other = event("7", "{\"n\":2}", Map.of());

        assertThat(text(frames.of(plain))).isEqualTo("id: 7\nevent: orders:42\ndata: {\"n\":1}\n\n");
        assertThat(text(frames.of(direct))).isEqualTo("event: orders:42\ndata: {\"n\":1}\n\n");
        assertThat(text(frames.of(other))).isEqualTo("id: 7\nevent: orders:42\ndata: {\"n\":2}\n\n");
    }

    @Test
    @DisplayName("GIVEN a kept event WHEN no subscriber holds its frame any more SHOULD release the frame")
    void given_kept_event_when_frame_unreferenced_should_release_it() {
        PushFrames frames = new PushFrames(PushSubscribeHandler::eventBytes);
        PushEvent kept = event("7", "{\"n\":1}", Map.of());

        WeakReference<byte[]> frame = new WeakReference<>(frames.of(kept));

        awaitCollected(() -> frame.get() == null);
        assertThat(text(frames.of(kept))).isEqualTo(text(PushSubscribeHandler.eventBytes(kept)));
    }

    @Test
    @DisplayName("GIVEN a framed event WHEN the event is gone SHOULD not be kept alive by the cache")
    void given_framed_event_when_dropped_should_release_it() {
        PushFrames frames = new PushFrames(PushSubscribeHandler::eventBytes);
        PushEvent event = event("7", "{\"n\":1}", Map.of());
        byte[] frame = frames.of(event);
        WeakReference<PushEvent> ref = new WeakReference<>(event);

        event = null;

        awaitCollected(() -> ref.get() == null);
        assertThat(frame).isNotEmpty();
    }

    @Test
    @DisplayName("GIVEN two SSE subscribers WHEN an event is published SHOULD send each the frame in its own buffer")
    void given_two_sse_subscribers_when_published_should_read_independently() {
        PushSubscribeHandler handler = new PushSubscribeHandler(
                properties,
                broker,
                store,
                new TopicAuthorizer(null),
                metrics,
                new PushShutdown(),
                new PushConnections());
        List<DataBuffer> first = new CopyOnWriteArrayList<>();
        List<DataBuffer> second = new CopyOnWriteArrayList<>();
        Disposable a = sse(handler, first);
        Disposable b = sse(handler, second);

        PushEvent published = publish();
        await(() -> !first.isEmpty() && !second.isEmpty());

        String expected = text(PushSubscribeHandler.eventBytes(published));
        assertThat(first.getFirst().toString(StandardCharsets.UTF_8)).isEqualTo(expected);
        first.getFirst().read(new byte[first.getFirst().readableByteCount()]);
        assertThat(second.getFirst().toString(StandardCharsets.UTF_8)).isEqualTo(expected);
        a.dispose();
        b.dispose();
    }

    @Test
    @DisplayName("GIVEN two WebSocket subscribers WHEN an event is published SHOULD send both the same text")
    void given_two_web_sockets_when_published_should_both_get_the_event_frame() {
        PushWebSocketHandler handler = new PushWebSocketHandler(
                properties,
                broker,
                store,
                publisher,
                new TopicAuthorizer(null),
                metrics,
                new PushShutdown(),
                new PushTokenAuthenticator(null, null),
                new PushConnections());
        List<WebSocketMessage> first = new CopyOnWriteArrayList<>();
        List<WebSocketMessage> second = new CopyOnWriteArrayList<>();
        Disposable a = socket(handler, first);
        Disposable b = socket(handler, second);
        await(() -> first.size() == 2 && second.size() == 2); // connected, subscribed

        PushEvent published = publish();
        await(() -> first.size() == 3 && second.size() == 3);

        String expected = PushWebSocketHandler.eventFrame(published);
        assertThat(first.get(2).getPayloadAsText()).isEqualTo(expected);
        first.get(2).getPayload().read(new byte[first.get(2).getPayload().readableByteCount()]);
        assertThat(second.get(2).getPayloadAsText()).isEqualTo(expected);
        a.dispose();
        b.dispose();
    }

    // ---- helpers ----

    private PushEvent publish() {
        return publisher
                .publish(TOPIC, "{\"n\":\"é\"}".getBytes(StandardCharsets.UTF_8), Map.of("tenant", "acme"), "k1")
                .block();
    }

    private static PushEvent event(String id, String data, Map<String, String> attributes) {
        return new PushEvent(TOPIC, id, data.getBytes(StandardCharsets.UTF_8), attributes, null, Instant.EPOCH);
    }

    private static String text(byte[] frame) {
        return new String(frame, StandardCharsets.UTF_8);
    }

    private static Disposable sse(PushSubscribeHandler handler, List<DataBuffer> out) {
        HandlerStrategies strategies = HandlerStrategies.withDefaults();
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/push?topic=" + TOPIC).build());
        exchange.getResponse().setWriteHandler(body -> body.doOnNext(out::add).then());
        ServerResponse.Context context = new ServerResponse.Context() {
            @Override
            public List<HttpMessageWriter<?>> messageWriters() {
                return strategies.messageWriters();
            }

            @Override
            public List<ViewResolver> viewResolvers() {
                return strategies.viewResolvers();
            }
        };
        return handler.subscribe(ServerRequest.create(exchange, strategies.messageReaders()))
                .flatMap(response -> response.writeTo(exchange, context))
                .subscribe();
    }

    @SuppressWarnings("unchecked")
    private static Disposable socket(PushWebSocketHandler handler, List<WebSocketMessage> out) {
        WebSocketSession session = Mockito.mock(WebSocketSession.class);
        Mockito.when(session.getHandshakeInfo())
                .thenReturn(new HandshakeInfo(
                        URI.create("ws://gw/push/ws"), new HttpHeaders(), Mono.empty(), "push.v1.json"));
        Mockito.when(session.bufferFactory()).thenReturn(DefaultDataBufferFactory.sharedInstance);
        Function<String, WebSocketMessage> message = t -> new WebSocketMessage(
                WebSocketMessage.Type.TEXT,
                DefaultDataBufferFactory.sharedInstance.wrap(t.getBytes(StandardCharsets.UTF_8)));
        Mockito.when(session.textMessage(ArgumentMatchers.anyString()))
                .thenAnswer(inv -> message.apply(inv.getArgument(0)));
        Mockito.when(session.receive())
                .thenReturn(Flux.just(message.apply("{\"type\":\"sub\",\"topics\":[\"orders:42\"]}"))
                        .concatWith(Flux.never()));
        Mockito.when(session.close()).thenReturn(Mono.empty());
        Mockito.when(session.send(ArgumentMatchers.any()))
                .thenAnswer(inv -> Flux.from((Publisher<WebSocketMessage>) inv.getArgument(0))
                        .doOnNext(out::add)
                        .then());
        return handler.handle(session).subscribe();
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition within 10 s").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private static void awaitCollected(BooleanSupplier collected) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!collected.getAsBoolean()) {
            assertThat(System.nanoTime()).as("collected within 10 s").isLessThan(deadline);
            System.gc();
            Thread.onSpinWait();
        }
    }
}
