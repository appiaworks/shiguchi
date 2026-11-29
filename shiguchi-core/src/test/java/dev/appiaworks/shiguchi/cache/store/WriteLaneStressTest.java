package dev.appiaworks.shiguchi.cache.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * Many producers hammer one lane with puts, evicts and epoch bumps over many keys. Each producer owns
 * its keys, so a key's submit order is well defined; the lane must apply exactly the writes whose
 * future said true, in that order, and account for every other one as a drop or a failed write.
 * Every wait is bounded.
 */
@DisplayName("WriteLane under concurrent load")
@Timeout(value = 5, unit = TimeUnit.SECONDS)
class WriteLaneStressTest {

    private static final int PRODUCERS = 8;
    private static final int KEYS_PER_PRODUCER = 64;
    private static final int ROUNDS = 20;
    private static final long WAIT_SECONDS = 4;

    /** A map-backed store: current values, an epoch, and per key the log of applied operations. */
    private static final class FakeStore {
        final Map<String, Integer> values = new ConcurrentHashMap<>();
        final Map<String, List<String>> applied = new ConcurrentHashMap<>();
        final AtomicLong epoch = new AtomicLong();

        void log(String key, String op) {
            applied.computeIfAbsent(key, k -> Collections.synchronizedList(new ArrayList<>()))
                    .add(op);
        }

        void put(String key, int seq) {
            values.put(key, seq);
            log(key, "P" + seq);
        }

        void evict(String key, int seq) {
            values.remove(key);
            log(key, "E" + seq);
        }

        void bump(String key, int seq) {
            epoch.incrementAndGet();
            log(key, "B" + seq);
        }
    }

    /** One submitted write: its label, whether it was made to throw, and its outcome. */
    private record Submitted(String key, String label, boolean throwing, CompletableFuture<Boolean> done) {}

    @Test
    @DisplayName("GIVEN producers on disjoint keys WHEN puts, evicts and epoch bumps race SHOULD apply exactly the"
            + " acknowledged writes in per-key submit order and count every other one")
    void GIVEN_producers_on_disjoint_keys_WHEN_writes_race_SHOULD_apply_acknowledged_writes_in_order()
            throws Exception {
        FakeStore store = new FakeStore();
        StoreErrors errors = new StoreErrors("stress", null);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        AtomicInteger thrownRan = new AtomicInteger();
        Scheduler scheduler = Schedulers.newSingle("write-lane-stress");
        ExecutorService producers = Executors.newFixedThreadPool(PRODUCERS);
        try {
            // small enough that the producers outrun the drain and some writes are dropped
            WriteLane lane =
                    new WriteLane(64, errors, scheduler, successes::incrementAndGet, failures::incrementAndGet);
            CyclicBarrier start = new CyclicBarrier(PRODUCERS);
            List<Future<List<Submitted>>> results = new ArrayList<>();
            for (int p = 0; p < PRODUCERS; p++) {
                int producer = p;
                results.add(producers.submit(() -> {
                    start.await(WAIT_SECONDS, TimeUnit.SECONDS);
                    List<Submitted> mine = new ArrayList<>();
                    int seq = 0;
                    for (int round = 0; round < ROUNDS; round++) {
                        for (int k = 0; k < KEYS_PER_PRODUCER; k++) {
                            String key = "p" + producer + "-k" + k;
                            int s = seq++;
                            mine.add(submit(lane, store, thrownRan, key, s));
                        }
                    }
                    return mine;
                }));
            }
            List<Submitted> all = new ArrayList<>();
            for (Future<List<Submitted>> result : results) all.addAll(result.get(WAIT_SECONDS, TimeUnit.SECONDS));
            CompletableFuture.allOf(all.stream().map(Submitted::done).toArray(CompletableFuture[]::new))
                    .get(WAIT_SECONDS, TimeUnit.SECONDS);

            int submitted = PRODUCERS * KEYS_PER_PRODUCER * ROUNDS;
            assertThat(all).hasSize(submitted);
            long acknowledged = all.stream().filter(s -> s.done().join()).count();
            long refused = submitted - acknowledged;

            // nothing lost: every write is applied, dropped, or failed, and each is counted once
            assertThat(errors.count("drop") + errors.count("put")).isEqualTo(refused);
            assertThat(errors.count("put")).isEqualTo(thrownRan.get());
            assertThat(successes.get()).isEqualTo(acknowledged);
            assertThat(failures.get()).isEqualTo(thrownRan.get());
            assertThat(all.stream().filter(s -> s.throwing() && s.done().join()))
                    .as("a write that throws is never acknowledged")
                    .isEmpty();
            assertThat(lane.pending()).isZero();

            // exact per-key order: the applied log is the acknowledged writes, in submit order
            Map<String, List<String>> expected = new ConcurrentHashMap<>();
            for (Submitted s : all) {
                if (s.done().join())
                    expected.computeIfAbsent(s.key(), k -> new ArrayList<>()).add(s.label());
            }
            assertThat(store.applied.keySet()).isEqualTo(expected.keySet());
            expected.forEach(
                    (key, labels) -> assertThat(store.applied.get(key)).as(key).containsExactlyElementsOf(labels));

            // the final value of each key is the last acknowledged put or evict on it
            for (Map.Entry<String, List<String>> e : expected.entrySet()) {
                String last = null;
                for (String label : e.getValue()) if (!label.startsWith("B")) last = label;
                Integer value = store.values.get(e.getKey());
                if (last == null || last.startsWith("E"))
                    assertThat(value).as(e.getKey()).isNull();
                else assertThat(value).as(e.getKey()).isEqualTo(Integer.parseInt(last.substring(1)));
            }
            long bumps = all.stream()
                    .filter(s -> s.label().startsWith("B") && s.done().join())
                    .count();
            assertThat(store.epoch.get()).isEqualTo(bumps);
        } finally {
            producers.shutdownNow();
            scheduler.dispose();
        }
    }

    /** Round-robins put, evict and epoch bump; every 37th write throws before it touches the store. */
    private static Submitted submit(WriteLane lane, FakeStore store, AtomicInteger thrownRan, String key, int seq) {
        if (seq % 37 == 36) {
            return new Submitted(key, "X" + seq, true, lane.submit(() -> {
                thrownRan.incrementAndGet();
                throw new IllegalStateException("backend down");
            }));
        }
        return switch (seq % 3) {
            case 0 -> new Submitted(key, "P" + seq, false, lane.submit(() -> store.put(key, seq)));
            case 1 -> new Submitted(key, "E" + seq, false, lane.submit(() -> store.evict(key, seq)));
            default -> new Submitted(key, "B" + seq, false, lane.submit(() -> store.bump(key, seq)));
        };
    }

    @Test
    @DisplayName("GIVEN a blocked lane WHEN producers overflow its queue SHOULD drop exactly the overflow, count each"
            + " drop and apply the queued writes in order once unblocked")
    void GIVEN_a_blocked_lane_WHEN_producers_overflow_it_SHOULD_drop_exactly_the_overflow() throws Exception {
        int capacity = 8;
        int perProducer = 250;
        FakeStore store = new FakeStore();
        StoreErrors errors = new StoreErrors("overflow", null);
        Scheduler scheduler = Schedulers.newSingle("write-lane-overflow");
        ExecutorService producers = Executors.newFixedThreadPool(PRODUCERS);
        CountDownLatch blocking = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            WriteLane lane = new WriteLane(capacity, errors, scheduler, () -> {}, () -> {});
            CompletableFuture<Boolean> blocker = lane.submit(() -> {
                blocking.countDown();
                if (!release.await(WAIT_SECONDS, TimeUnit.SECONDS)) throw new IllegalStateException("never released");
            });
            // the blocker has left the queue and holds the lane: the queue is empty with room for capacity
            assertThat(blocking.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();

            CyclicBarrier start = new CyclicBarrier(PRODUCERS);
            List<Future<List<Submitted>>> results = new ArrayList<>();
            for (int p = 0; p < PRODUCERS; p++) {
                String key = "p" + p;
                results.add(producers.submit(() -> {
                    start.await(WAIT_SECONDS, TimeUnit.SECONDS);
                    List<Submitted> mine = new ArrayList<>();
                    for (int seq = 0; seq < perProducer; seq++) {
                        int s = seq;
                        mine.add(new Submitted(key, "P" + s, false, lane.submit(() -> store.put(key, s))));
                    }
                    return mine;
                }));
            }
            List<Submitted> all = new ArrayList<>();
            for (Future<List<Submitted>> result : results) all.addAll(result.get(WAIT_SECONDS, TimeUnit.SECONDS));

            int submitted = PRODUCERS * perProducer;
            assertThat(lane.pending()).isEqualTo(capacity);
            assertThat(errors.count("drop")).isEqualTo(submitted - capacity);
            assertThat(all.stream().filter(s -> s.done().isDone() && !s.done().join()))
                    .as("drops complete false at once")
                    .hasSize(submitted - capacity);

            release.countDown();
            assertThat(blocker.get(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            CompletableFuture.allOf(all.stream().map(Submitted::done).toArray(CompletableFuture[]::new))
                    .get(WAIT_SECONDS, TimeUnit.SECONDS);

            Map<String, List<String>> expected = new ConcurrentHashMap<>();
            for (Submitted s : all) {
                if (s.done().join())
                    expected.computeIfAbsent(s.key(), k -> new ArrayList<>()).add(s.label());
            }
            assertThat(expected.values().stream().mapToInt(List::size).sum()).isEqualTo(capacity);
            assertThat(store.applied).isEqualTo(expected);
            assertThat(errors.count("put")).isZero();
            assertThat(lane.pending()).isZero();
        } finally {
            release.countDown();
            producers.shutdownNow();
            scheduler.dispose();
        }
    }
}
