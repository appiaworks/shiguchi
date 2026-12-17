package dev.appiaworks.shiguchi.bench;

import dev.appiaworks.shiguchi.cursus.PushConnections;
import dev.appiaworks.shiguchi.cursus.PushEvent;
import dev.appiaworks.shiguchi.cursus.PushMetrics;
import dev.appiaworks.shiguchi.cursus.PushProperties;
import dev.appiaworks.shiguchi.cursus.PushPublisher;
import dev.appiaworks.shiguchi.cursus.PushSessions;
import dev.appiaworks.shiguchi.cursus.PushShutdown;
import dev.appiaworks.shiguchi.cursus.PushSubscriptions;
import dev.appiaworks.shiguchi.cursus.Qos;
import dev.appiaworks.shiguchi.cursus.Topic;
import dev.appiaworks.shiguchi.cursus.TopicAuthorizer;
import dev.appiaworks.shiguchi.cursus.redis.RedisPushBroker;
import dev.appiaworks.shiguchi.cursus.redis.RedisPushStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import reactor.core.Disposable;

/**
 * What the Redis push store costs per operation, over an embedded Redis on loopback (so every round
 * trip is at its cheapest): a consumer-group member's wake-up, a persistent session's start, and a
 * publish through store and broker to a live subscriber.
 *
 * <pre>./gradlew :shiguchi-benchmarks:jmh -Pjmh.includes='PushStoreBenchmark'</pre>
 */
public class PushStoreBenchmark {

    private static final Duration HOUR = Duration.ofHours(1);

    /** An embedded Redis with the store on it. */
    @State(Scope.Benchmark)
    public static class Redis {
        redis.embedded.RedisServer server;
        LettuceConnectionFactory connections;
        ReactiveStringRedisTemplate template;
        RedisPushStore store;

        @Setup(Level.Trial)
        public void start() throws Exception {
            int port;
            try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
                port = socket.getLocalPort();
            }
            server = redis.embedded.RedisServer.newRedisServer().port(port).build();
            server.start();
            connections = new LettuceConnectionFactory("localhost", port);
            connections.afterPropertiesSet();
            template = new ReactiveStringRedisTemplate(connections);
            store = new RedisPushStore(template, "bench:store:");
        }

        @TearDown(Level.Trial)
        public void stop() throws Exception {
            connections.destroy();
            server.stop();
        }
    }

    private static PushProperties properties(PushProperties.Namespace ns) {
        PushProperties properties = new PushProperties();
        ns.setQos(Qos.AT_LEAST_ONCE);
        ns.setHistorySize(100);
        ns.setAuth(PushProperties.SubscribeAuth.NONE);
        properties.getNamespaces().put("bench", ns);
        return properties;
    }

    private static byte[] payload(int bytes) {
        return ("{\"note\":\"" + "x".repeat(bytes - 11) + "\"}").getBytes(StandardCharsets.UTF_8);
    }

    /** A consumer-group member woken up: with nothing for it, and with one new event. */
    @State(Scope.Benchmark)
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public static class GroupClaim {

        @Param({"NONE", "KEY"})
        public String ordering;

        private static final Topic TOPIC = Topic.parse("bench:group");
        private static final Duration DEADLINE = Duration.ofSeconds(30);

        private RedisPushStore store;
        private PushPublisher publisher;
        private PushProperties.Ordering order;
        private final byte[] event = payload(64);

        @Setup(Level.Trial)
        public void setUp(Redis redis) {
            store = redis.store;
            order = PushProperties.Ordering.valueOf(ordering);
            publisher = new PushPublisher(
                    properties(new PushProperties.Namespace()),
                    store,
                    new dev.appiaworks.shiguchi.cursus.MemoryPushBroker(),
                    new PushMetrics(new SimpleMeterRegistry()));
            claim();
        }

        private List<dev.appiaworks.shiguchi.cursus.PushStore.Claimed> claim() {
            return store.claim("workers", TOPIC, "m1", 10, DEADLINE, HOUR, order)
                    .collectList()
                    .block();
        }

        @Benchmark
        public Object idleWakeUp() {
            return claim();
        }

        @Benchmark
        public Object publishClaimAck() {
            publisher.publish(TOPIC, event, Map.of(), "k").block();
            List<dev.appiaworks.shiguchi.cursus.PushStore.Claimed> claimed = claim();
            for (var c : claimed) {
                store.ackGroup("workers", TOPIC, "m1", c.event().id()).block();
            }
            return claimed;
        }
    }

    /** A persistent session reconnecting with {@code backlog} unacknowledged events, until it has them all. */
    @State(Scope.Benchmark)
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public static class SessionStart {

        @Param({"1", "100"})
        public int backlog;

        @Param({"256", "4096"})
        public int payloadBytes;

        private static final Topic TOPIC = Topic.parse("bench:session");

        private PushSubscriptions subscriptions;

        @Setup(Level.Trial)
        public void setUp(Redis redis) {
            PushProperties.Namespace ns = new PushProperties.Namespace();
            ns.setSessionExpiry(HOUR);
            ns.setSessionKey(PushProperties.SessionKey.CLIENT);
            PushProperties properties = properties(ns);
            PushMetrics metrics = new PushMetrics(new SimpleMeterRegistry());
            RedisPushBroker broker = new RedisPushBroker(redis.template, "bench:store:");
            PushSessions sessions = new PushSessions(properties, redis.store, metrics);
            subscriptions = new PushSubscriptions(
                    properties,
                    broker,
                    redis.store,
                    new PushShutdown(),
                    new TopicAuthorizer(null),
                    new PushConnections(),
                    metrics,
                    null,
                    sessions);
            // The session's cursor first (at the head), then the events it has not seen.
            sessions.start(ns, "s1@-", TOPIC, null).block();
            PushPublisher publisher = new PushPublisher(properties, redis.store, broker, metrics);
            for (int i = 0; i < backlog; i++) {
                publisher.publish(TOPIC, payload(payloadBytes), Map.of(), null).block();
            }
        }

        @Benchmark
        public Object resume() {
            return subscriptions
                    .open("bench", null, List.of("bench:session"), null, null, "s1")
                    .take(backlog)
                    .blockLast(Duration.ofSeconds(10));
        }
    }

    /** One publish through the Redis store and broker, until the live subscriber has decoded it. */
    @State(Scope.Benchmark)
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.MICROSECONDS)
    @Warmup(iterations = 3, time = 2)
    @Measurement(iterations = 5, time = 3)
    @Fork(1)
    public static class Publish {

        @Param({"256", "4096"})
        public int payloadBytes;

        private static final Topic TOPIC = Topic.parse("bench:publish");

        private final AtomicLong delivered = new AtomicLong();
        private PushPublisher publisher;
        private Disposable subscription;
        private byte[] event;

        @Setup(Level.Trial)
        public void setUp(Redis redis) throws InterruptedException {
            RedisPushBroker broker = new RedisPushBroker(redis.template, "bench:store:");
            publisher = new PushPublisher(
                    properties(new PushProperties.Namespace()),
                    redis.store,
                    broker,
                    new PushMetrics(new SimpleMeterRegistry()));
            event = payload(payloadBytes);
            subscription = broker.subscribe(TOPIC).map(PushEvent::id).subscribe(id -> delivered.incrementAndGet());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (delivered.get() == 0) {
                if (System.nanoTime() > deadline) throw new IllegalStateException("never subscribed");
                publisher.publish(TOPIC, event, Map.of(), null).block();
                Thread.sleep(20);
            }
            Thread.sleep(200);
        }

        @TearDown(Level.Trial)
        public void tearDown() {
            subscription.dispose();
        }

        @Benchmark
        public void publishToSubscriber() {
            long next = delivered.get() + 1;
            publisher.publish(TOPIC, event, Map.of(), null).block();
            while (delivered.get() < next) {
                Thread.onSpinWait();
            }
        }
    }
}
