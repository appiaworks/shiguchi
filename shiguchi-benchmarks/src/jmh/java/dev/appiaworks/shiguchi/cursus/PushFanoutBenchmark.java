package dev.appiaworks.shiguchi.cursus;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.reactivestreams.Publisher;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.codec.HttpMessageWriter;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.server.HandlerStrategies;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.reactive.result.view.ViewResolver;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.HandshakeInfo;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * One published event reaching every live SSE or WebSocket subscriber of a topic, in process: the
 * real handlers over the memory engine, with the network replaced by a counting sink. One
 * operation is one publish until all {@code subscribers} have been handed their frame, so the
 * per-subscriber cost of building the frame is what differs between runs.
 *
 * <p>{@code PushBenchmark}'s delivery legs go over a socket and wait for the first subscriber
 * only, which hides that cost.
 */
@BenchmarkMode(Mode.AverageTime)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 3)
@Fork(1)
@State(Scope.Benchmark)
public class PushFanoutBenchmark {

    @Param({"sse", "ws"})
    public String transport;

    @Param({"1", "100", "1000"})
    public int subscribers;

    @Param({"1024", "4096"})
    public int payloadBytes;

    private static final Topic TOPIC = Topic.parse("orders:1");

    private final LongAdder delivered = new LongAdder();
    private final List<Disposable> connections = new ArrayList<>();
    private PushPublisher publisher;
    private byte[] payload;
    private long expected;

    @Setup(Level.Trial)
    public void setup() {
        PushProperties properties = new PushProperties();
        PushProperties.Namespace ns = new PushProperties.Namespace();
        ns.setQos(Qos.AT_LEAST_ONCE);
        properties.getNamespaces().put("orders", ns);
        properties.getConnection().setKeepalive(Duration.ZERO);
        properties.getConnection().setMaxLifetime(Duration.ZERO);
        MemoryPushBroker broker = new MemoryPushBroker();
        MemoryPushStore store = new MemoryPushStore();
        PushMetrics metrics = new PushMetrics(new SimpleMeterRegistry());
        publisher = new PushPublisher(properties, store, broker, metrics);
        payload = ("{\"note\":\"" + "x".repeat(payloadBytes - 11) + "\"}").getBytes(StandardCharsets.UTF_8);

        if (transport.equals("sse")) {
            PushSubscribeHandler handler = new PushSubscribeHandler(
                    properties,
                    broker,
                    store,
                    new TopicAuthorizer(null),
                    metrics,
                    new PushShutdown(),
                    new PushConnections());
            for (int i = 0; i < subscribers; i++) {
                connections.add(sse(handler));
            }
        } else {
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
            for (int i = 0; i < subscribers; i++) {
                connections.add(handler.handle(new Socket()).subscribe());
            }
            // "connected" and "subscribed" on every socket.
            await(2L * subscribers);
        }
        expected = delivered.sum();
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        connections.forEach(Disposable::dispose);
        connections.clear();
    }

    @Benchmark
    public void publishToAll() {
        publisher.publish(TOPIC, payload, Map.of(), null).block();
        expected += subscribers;
        await(expected);
    }

    private void await(long count) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (delivered.sum() < count) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("delivered " + delivered.sum() + " frames, expected " + count);
            }
            Thread.onSpinWait();
        }
    }

    private Disposable sse(PushSubscribeHandler handler) {
        HandlerStrategies strategies = HandlerStrategies.withDefaults();
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/push?topic=" + TOPIC).build());
        exchange.getResponse()
                .setWriteHandler(body -> body.doOnNext(this::consume).then());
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

    private void consume(DataBuffer buffer) {
        if (buffer.readableByteCount() > 0) {
            delivered.increment();
        }
    }

    /** A socket that subscribes to the topic once and counts the text messages sent to it. */
    private final class Socket implements WebSocketSession {
        private final Map<String, Object> attributes = new ConcurrentHashMap<>();
        private final HandshakeInfo handshake =
                new HandshakeInfo(URI.create("ws://gw/push/ws"), new HttpHeaders(), Mono.empty(), "push.v1.json");

        @Override
        public String getId() {
            return "bench";
        }

        @Override
        public HandshakeInfo getHandshakeInfo() {
            return handshake;
        }

        @Override
        public DataBufferFactory bufferFactory() {
            return DefaultDataBufferFactory.sharedInstance;
        }

        @Override
        public Map<String, Object> getAttributes() {
            return attributes;
        }

        @Override
        public Flux<WebSocketMessage> receive() {
            return Flux.just(textMessage("{\"type\":\"sub\",\"topics\":[\"" + TOPIC + "\"]}"))
                    .concatWith(Flux.never());
        }

        @Override
        public Mono<Void> send(Publisher<WebSocketMessage> messages) {
            return Flux.from(messages)
                    .doOnNext(m -> {
                        if (m.getType() == WebSocketMessage.Type.TEXT) {
                            consume(m.getPayload());
                        }
                    })
                    .then();
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public Mono<Void> close(CloseStatus status) {
            return Mono.empty();
        }

        @Override
        public Mono<CloseStatus> closeStatus() {
            return Mono.never();
        }

        @Override
        public WebSocketMessage textMessage(String payload) {
            return message(WebSocketMessage.Type.TEXT, payload.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public WebSocketMessage binaryMessage(Function<DataBufferFactory, DataBuffer> factory) {
            return new WebSocketMessage(WebSocketMessage.Type.BINARY, factory.apply(bufferFactory()));
        }

        @Override
        public WebSocketMessage pingMessage(Function<DataBufferFactory, DataBuffer> factory) {
            return new WebSocketMessage(WebSocketMessage.Type.PING, factory.apply(bufferFactory()));
        }

        @Override
        public WebSocketMessage pongMessage(Function<DataBufferFactory, DataBuffer> factory) {
            return new WebSocketMessage(WebSocketMessage.Type.PONG, factory.apply(bufferFactory()));
        }

        private WebSocketMessage message(WebSocketMessage.Type type, byte[] bytes) {
            return new WebSocketMessage(type, bufferFactory().wrap(bytes));
        }
    }
}
