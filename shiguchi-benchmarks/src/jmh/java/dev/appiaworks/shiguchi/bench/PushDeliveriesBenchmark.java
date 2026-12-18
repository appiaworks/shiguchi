package dev.appiaworks.shiguchi.bench;

import dev.appiaworks.shiguchi.cursus.MemoryPushStore;
import dev.appiaworks.shiguchi.cursus.PushConnections;
import dev.appiaworks.shiguchi.cursus.PushDeliveries;
import dev.appiaworks.shiguchi.cursus.PushEvent;
import dev.appiaworks.shiguchi.cursus.PushProperties;
import dev.appiaworks.shiguchi.cursus.Topic;
import java.nio.charset.StandardCharsets;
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
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The delivery-record path every push transport takes once per written event: {@code
 * PushConnections.Live.delivered} into {@code PushDeliveries}, alone and contended.
 *
 * <p>The events span {@code NAMESPACES} namespaces with 16 topics each and more distinct ids than
 * the recent-events table holds, so eviction is part of the cost. With {@code deliveryLog} on,
 * each delivery is also handed to the batch writer and a {@code MemoryPushStore}.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
public class PushDeliveriesBenchmark {

    private static final int NAMESPACES = 4;
    private static final int TOPICS = 16;
    private static final int EVENTS = 1 << 15; // over the 10 000 the table keeps

    @Param({"false", "true"})
    public boolean deliveryLog;

    private final PushEvent[] events = new PushEvent[EVENTS];
    private PushDeliveries deliveries;
    private PushConnections connections;

    @Setup(Level.Trial)
    public void setUp() {
        PushProperties properties = new PushProperties();
        for (int n = 0; n < NAMESPACES; n++) {
            PushProperties.Namespace namespace = new PushProperties.Namespace();
            namespace.setDeliveryLog(deliveryLog);
            properties.getNamespaces().put("ns" + n, namespace);
        }
        byte[] data = "{\"n\":1}".getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < EVENTS; i++) {
            Topic topic = Topic.parse("ns" + (i % NAMESPACES) + ":" + (i / NAMESPACES % TOPICS));
            events[i] = new PushEvent(topic, "1765843200000000" + i, data, null, null, null);
        }
        deliveries = new PushDeliveries(properties, new MemoryPushStore());
        connections = new PushConnections();
        connections.setDeliveries(deliveries);
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        deliveries.destroy();
    }

    @State(Scope.Thread)
    public static class Subscriber {
        PushConnections.Live live;
        int next;

        @Setup(Level.Trial)
        public void open(PushDeliveriesBenchmark benchmark) {
            live = benchmark.connections.open("ws", null);
        }
    }

    @Benchmark
    @Threads(1)
    public void delivered_1thread(Subscriber subscriber) {
        record(subscriber);
    }

    @Benchmark
    @Threads(8)
    public void delivered_8threads(Subscriber subscriber) {
        record(subscriber);
    }

    private void record(Subscriber subscriber) {
        subscriber.live.delivered(events[subscriber.next++ & (EVENTS - 1)]);
    }
}
