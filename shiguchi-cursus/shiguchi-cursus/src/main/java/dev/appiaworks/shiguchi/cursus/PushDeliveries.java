package dev.appiaworks.shiguchi.cursus;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * What happened to an event on its way to the subscribers. Always: delivered and dropped counts
 * per event for the most recent events on this instance. For a namespace with
 * {@code delivery-log: true}: one {@link PushDelivery} per connection and event, written to the
 * store in batches, so the counts and the per-subscriber log come from the store and span the
 * cluster. The transports report through {@link PushConnections.Live#delivered} and
 * {@link PushConnections.Live#dropped}.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "0.14.0")
public final class PushDeliveries implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(PushDeliveries.class);
    static final int RECENT_EVENTS = 10_000;
    static final int BATCH = 500;
    static final Duration BATCH_WAIT = Duration.ofMillis(500);
    /** Records waiting for the writer; past this the store is too slow and new ones are dropped. */
    static final int PENDING = 10_000;

    private static final class Counts {
        final AtomicLong delivered = new AtomicLong();
        final AtomicLong dropped = new AtomicLong();
    }

    private record EventKey(Topic topic, String id) {}

    private final PushProperties properties;
    private final PushStore store;
    private final Map<EventKey, Counts> recent = new ConcurrentHashMap<>();
    /** The keys of {@link #recent} in the order they were first recorded, for eviction. */
    private final ConcurrentLinkedQueue<EventKey> recentOrder = new ConcurrentLinkedQueue<>();

    private final AtomicInteger recentSize = new AtomicInteger();
    private final Sinks.Many<PushDelivery> pending =
            Sinks.many().unicast().onBackpressureBuffer(new LinkedBlockingQueue<>(PENDING));
    private final AtomicLong droppedRecords = new AtomicLong();
    private final Disposable writer;

    public PushDeliveries(PushProperties properties, PushStore store) {
        this.properties = properties;
        this.store = store;
        for (Map.Entry<String, PushProperties.Namespace> e :
                properties.getNamespaces().entrySet()) {
            if (e.getValue().isDeliveryLog() && !store.deliveryLog()) {
                throw new IllegalStateException("shiguchi.cursus: namespace '" + e.getKey()
                        + "' has delivery-log: true but the " + properties.getStore()
                        + " store keeps no delivery log (MEMORY and POSTGRES do)");
            }
        }
        this.writer = pending.asFlux()
                // Fair backpressure: the plain overload fails, ending the writer, when the wait elapses
                // while a slow store has not asked for another batch.
                .bufferTimeout(BATCH, BATCH_WAIT, true)
                .concatMap(batch -> store.recordDeliveries(batch).onErrorResume(err -> {
                    log.warn("Push: {} delivery record(s) not written: {}", batch.size(), err.toString());
                    return Mono.empty();
                }))
                .subscribe(v -> {}, err -> log.warn("Push: delivery log writer ended: {}", err.toString()));
    }

    /** True when {@code topic}'s namespace logs every delivery to the store. */
    public boolean logged(Topic topic) {
        PushProperties.Namespace ns = properties.namespaceOf(topic);
        return ns != null && ns.isDeliveryLog();
    }

    void delivered(PushEvent event, PushConnections.Live live) {
        record(event, live, null);
    }

    void dropped(PushEvent event, PushConnections.Live live, String reason) {
        record(event, live, reason);
    }

    /** {@code dropReason} is null for a delivery. */
    private void record(PushEvent event, PushConnections.Live live, String dropReason) {
        if (event.id() == null || event.id().isEmpty() || event.signal()) return;
        Counts counts = counts(new EventKey(event.topic(), event.id()));
        if (dropReason == null) counts.delivered.incrementAndGet();
        else counts.dropped.incrementAndGet();
        if (!logged(event.topic())) return;
        String outcome = dropReason == null ? PushDelivery.DELIVERED : "dropped:" + dropReason;
        PushDelivery delivery = new PushDelivery(
                event.topic(), event.id(), live.id(), live.principal(), live.transport(), Instant.now(), outcome);
        enqueue(delivery);
    }

    private Counts counts(EventKey key) {
        Counts counts = recent.get(key);
        if (counts != null) return counts;
        boolean[] added = new boolean[1];
        counts = recent.computeIfAbsent(key, k -> {
            added[0] = true;
            return new Counts();
        });
        if (added[0]) {
            recentOrder.add(key);
            recentSize.incrementAndGet();
            evictEldest();
        }
        return counts;
    }

    /** The compare-and-set claims one eviction, so concurrent callers do not evict below the cap. */
    private void evictEldest() {
        for (int size = recentSize.get(); size > RECENT_EVENTS; size = recentSize.get()) {
            if (recentSize.compareAndSet(size, size - 1)) recent.remove(recentOrder.poll());
        }
    }

    /** Never blocks on the store: a record the full queue refuses is counted and lost. */
    private void enqueue(PushDelivery delivery) {
        Sinks.EmitResult result = pending.tryEmitNext(delivery);
        if (result == Sinks.EmitResult.FAIL_NON_SERIALIZED) {
            long deadline = System.nanoTime() + Duration.ofSeconds(1).toNanos();
            do {
                Thread.onSpinWait();
                result = pending.tryEmitNext(delivery);
            } while (result == Sinks.EmitResult.FAIL_NON_SERIALIZED && System.nanoTime() < deadline);
        }
        if (result.isFailure()) {
            long total = droppedRecords.incrementAndGet();
            if (total % PENDING == 1) {
                log.warn("Push: delivery log cannot keep up, {} record(s) dropped so far", total);
            }
        }
    }

    /** Delivery-log records this instance dropped because the store was not taking them fast enough. */
    public long droppedRecords() {
        return droppedRecords.get();
    }

    /**
     * The deliveries of one event: counts (from the store for a logged namespace, so cluster-wide;
     * from this instance's recent events otherwise) and, for a logged namespace, the per-connection
     * log, oldest first, at most {@code limit}.
     */
    public Mono<Map<String, Object>> report(Topic topic, String id, int limit) {
        boolean logged = logged(topic);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("topic", topic.toString());
        out.put("id", id);
        out.put("logged", logged);
        out.put("scope", logged ? "cluster" : "instance");
        if (!logged) {
            Counts counts = recent.get(new EventKey(topic, id));
            out.put("delivered", counts == null ? 0L : counts.delivered.get());
            out.put("dropped", counts == null ? 0L : counts.dropped.get());
            out.put("log", List.of());
            return Mono.just(out);
        }
        return store.deliveryCounts(topic, id).flatMap(counts -> {
            long delivered = 0;
            long dropped = 0;
            for (Map.Entry<String, Long> c : counts.entrySet()) {
                if (PushDelivery.DELIVERED.equals(c.getKey())) delivered += c.getValue();
                else dropped += c.getValue();
            }
            out.put("delivered", delivered);
            out.put("dropped", dropped);
            return store.deliveries(topic, id, limit).collectList().map(entries -> {
                List<Map<String, Object>> rows = new ArrayList<>(entries.size());
                for (PushDelivery d : entries) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("connectionId", d.connectionId());
                    row.put("principal", d.principal());
                    row.put("transport", d.transport());
                    row.put("time", d.time().toString());
                    row.put("outcome", d.outcome());
                    rows.add(row);
                }
                out.put("log", rows);
                return out;
            });
        });
    }

    /** How many recent events this instance has counts for. */
    public int recentEvents() {
        return recent.size();
    }

    @Override
    public void destroy() {
        pending.tryEmitComplete();
        writer.dispose();
    }
}
