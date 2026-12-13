package dev.appiaworks.shiguchi.cache.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.test.scheduler.VirtualTimeScheduler;

@DisplayName("SpringCacheStore")
class SpringCacheStoreTest {

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> new Thread(r, "fake-io"));
    private final Scheduler blocking = Schedulers.newSingle("lane");

    @AfterEach
    void stopIo() {
        io.shutdownNow();
        blocking.dispose();
    }

    private SpringCacheStore<Object> store(Cache cache) {
        return store(cache, WriteLane.CAPACITY, Schedulers.boundedElastic());
    }

    private SpringCacheStore<Object> store(Cache cache, int laneCapacity, Scheduler blocking) {
        return new SpringCacheStore<>(
                cache,
                "app",
                TaggedValueCodec.INSTANCE,
                new StoreErrors(cache.getName(), null),
                now::get,
                SpringCacheStore.READ_TIMEOUT,
                laneCapacity,
                blocking);
    }

    private Envelope<Object> envelope(Object value, List<String> epochs) {
        long t = now.get();
        return new Envelope<>(value, t, t + 60_000, t + 120_000, epochs, 1);
    }

    /** A map cache whose reads and writes can be made to fail or hang, counting calls. */
    static class FlakyCache extends ConcurrentMapCache {
        final AtomicInteger gets = new AtomicInteger();
        final AtomicInteger puts = new AtomicInteger();
        volatile CompletableFuture<Object> heldEpochRead;
        volatile boolean failGets;
        volatile Predicate<Object> failPuts = key -> false;
        volatile boolean neverAnswer;
        volatile boolean missEpochReads;

        FlakyCache(String name) {
            super(name);
        }

        @Override
        public CompletableFuture<?> retrieve(Object key) {
            gets.incrementAndGet();
            if (neverAnswer) return new CompletableFuture<>();
            if (failGets) throw new IllegalStateException("backend down");
            if (missEpochReads && key.toString().contains(":epoch:")) return null;
            CompletableFuture<Object> held = heldEpochRead;
            if (held != null && key.toString().contains(":epoch:")) return held;
            return super.retrieve(key);
        }

        @Override
        public void put(Object key, Object value) {
            puts.incrementAndGet();
            if (failPuts.test(key)) throw new IllegalStateException("write refused");
            super.put(key, value);
        }
    }

    @Test
    @DisplayName("GIVEN a store that never answers WHEN get SHOULD miss within the timeout")
    void GIVEN_a_store_that_never_answers_WHEN_get_SHOULD_miss_within_the_timeout() {
        FlakyCache cache = new FlakyCache("c");
        SpringCacheStore<Object> store = store(cache);
        cache.neverAnswer = true;

        long start = System.nanoTime();
        Envelope<Object> found = store.get("k").block(Duration.ofSeconds(5));
        long tookMillis = (System.nanoTime() - start) / 1_000_000;

        assertThat(found).isNull();
        assertThat(tookMillis).isLessThan(2_000);
        assertThat(store.errors().count("timeout")).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN five consecutive errors WHEN get SHOULD skip the store for five seconds")
    void GIVEN_five_consecutive_errors_WHEN_get_SHOULD_skip_the_store_for_five_seconds() {
        FlakyCache cache = new FlakyCache("c");
        SpringCacheStore<Object> store = store(cache);
        cache.failGets = true;
        cache.gets.set(0); // the construction probe

        for (int i = 0; i < 5; i++)
            assertThat(store.get("k").block(Duration.ofSeconds(10))).isNull();
        assertThat(cache.gets).hasValue(5);
        assertThat(store.errors().count("get")).isEqualTo(5);

        assertThat(store.get("k").block(Duration.ofSeconds(10))).isNull();
        assertThat(cache.gets).as("skipped while open").hasValue(5);
        assertThat(store.errors().count("breaker")).isEqualTo(1);

        now.addAndGet(5_000);
        cache.failGets = false;
        store.get("k").block(Duration.ofSeconds(10));
        assertThat(cache.gets).as("tried again after five seconds").hasValue(6);
    }

    @Test
    @DisplayName("GIVEN put then evict in order WHEN spring SHOULD end evicted")
    void GIVEN_put_then_evict_in_order_WHEN_spring_SHOULD_end_evicted() {
        SpringCacheStore<Object> store = store(new ConcurrentMapCache("c"));

        for (int i = 0; i < 200; i++) {
            assertThat(store.put("k", envelope("v" + i, List.of()))).isTrue();
            assertThat(store.evict("k")).isTrue();
        }
        store.put("other", envelope("last", List.of()));
        assertThat(store.evictAsync("k").block(Duration.ofSeconds(10))).isTrue();

        assertThat(store.get("k").block(Duration.ofSeconds(10)))
                .as("the last write to k was the evict")
                .isNull();
    }

    @Test
    @DisplayName("GIVEN putCurrent after a bump WHEN read SHOULD carry the new epoch and keep call order")
    void GIVEN_putCurrent_after_a_bump_WHEN_read_SHOULD_carry_the_new_epoch_and_keep_call_order() {
        SpringCacheStore<Object> store = store(new ConcurrentMapCache("c"));
        List<String> before = store.epochs(List.of("type:A")).block(Duration.ofSeconds(5));
        store.bump("type:A");

        assertThat(store.putCurrent("k", List.of("type:A"), envelope("v", before))
                        .block(Duration.ofSeconds(5)))
                .isTrue();
        List<String> after = store.epochs(List.of("type:A")).block(Duration.ofSeconds(5));
        Envelope<Object> found = store.get("k").block(Duration.ofSeconds(5));

        assertThat(after).isNotEqualTo(before);
        assertThat(found.value()).isEqualTo("v");
        assertThat(found.validFor(after))
                .as("written under the epoch current in the lane")
                .isTrue();
        assertThat(found.validFor(before)).isFalse();

        store.putCurrent("k", List.of("type:A"), envelope("v2", List.of()));
        assertThat(store.evictAsync("k").block(Duration.ofSeconds(5))).isTrue();
        assertThat(store.get("k").block(Duration.ofSeconds(5)))
                .as("the evict after it landed after it")
                .isNull();
        assertThat(store.putCurrent("k", List.of("type:A"), envelope(new Object(), List.of()))
                        .block(Duration.ofSeconds(5)))
                .as("unencodable")
                .isFalse();
    }

    @Test
    @DisplayName(
            "GIVEN epochs never read here WHEN putCurrent SHOULD stamp a lazy one initial and drop on an eager one")
    void GIVEN_epochs_never_read_here_WHEN_putCurrent_SHOULD_stamp_a_lazy_one_initial_and_drop_on_an_eager_one() {
        ConcurrentMapCache cache = new ConcurrentMapCache("c");
        SpringCacheStore<Object> writer = lazyStore(cache, Schedulers.parallel());

        assertThat(writer.putCurrent("k", List.of("path:/a"), envelope("v", List.of()))
                        .block(Duration.ofSeconds(5)))
                .as("a write-only instance still writes under a lazy epoch")
                .isTrue();
        List<String> seen = lazyStore(cache, Schedulers.parallel())
                .epochs(List.of("path:/a"))
                .block(Duration.ofSeconds(5));
        assertThat(writer.get("k").block(Duration.ofSeconds(5)).validFor(seen))
                .as("valid for a reader of the untouched epoch")
                .isTrue();

        SpringCacheStore<Object> other = lazyStore(cache, Schedulers.parallel());
        other.bump("path:/b");
        awaitLane(other);
        assertThat(writer.putCurrent("k2", List.of("path:/b"), envelope("v", List.of()))
                        .block(Duration.ofSeconds(5)))
                .isTrue();
        List<String> bumped = other.epochs(List.of("path:/b")).block(Duration.ofSeconds(5));
        assertThat(writer.get("k2").block(Duration.ofSeconds(5)).validFor(bumped))
                .as("stamped older than the store's: a miss, never stale")
                .isFalse();

        assertThat(writer.putCurrent("k3", List.of("global"), envelope("v", List.of()))
                        .block(Duration.ofSeconds(5)))
                .as("an eager epoch never read is dropped")
                .isFalse();
        assertThat(writer.errors().count("drop")).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN a full write lane WHEN put SHOULD drop the newest and count it")
    void GIVEN_a_full_write_lane_WHEN_put_SHOULD_drop_newest_and_count() {
        Queue<Runnable> held = new ArrayDeque<>();
        Scheduler manual = Schedulers.fromExecutor(held::add);
        ConcurrentMapCache cache = new ConcurrentMapCache("c");
        SpringCacheStore<Object> store = store(cache, 2, manual);

        assertThat(store.put("k1", envelope("one", List.of()))).isTrue();
        assertThat(store.put("k2", envelope("two", List.of()))).isTrue();
        assertThat(store.put("k3", envelope("three", List.of())))
                .as("lane full")
                .isFalse();
        assertThat(store.errors().count("drop")).isEqualTo(1);

        while (!held.isEmpty()) held.poll().run();
        assertThat(cache.getNativeCache()).containsOnlyKeys("k1", "k2");
    }

    @Test
    @DisplayName("GIVEN an async retrieve WHEN it completes SHOULD continue on parallel, not the io thread")
    void GIVEN_an_async_retrieve_WHEN_it_completes_SHOULD_continue_on_parallel_not_the_io_thread() {
        ConcurrentMapCache cache = new ConcurrentMapCache("c") {
            @Override
            public CompletableFuture<?> retrieve(Object key) {
                return CompletableFuture.supplyAsync(() -> lookup(key), io);
            }
        };
        SpringCacheStore<Object> store = store(cache);
        assertThat(store.asyncRetrieve()).isTrue();
        assertThat(store.putAsync("k", envelope("v", List.of())).block(Duration.ofSeconds(10)))
                .isTrue();

        String thread =
                store.get("k").map(e -> Thread.currentThread().getName()).block(Duration.ofSeconds(10));

        assertThat(thread).startsWith("parallel-");
    }

    @Test
    @DisplayName("GIVEN an envelope past staleUntil WHEN get SHOULD miss")
    void GIVEN_an_envelope_past_staleUntil_WHEN_get_SHOULD_miss() {
        SpringCacheStore<Object> store = store(new ConcurrentMapCache("c"));
        store.putAsync("k", envelope("v", List.of())).block(Duration.ofSeconds(10));

        now.addAndGet(119_999);
        assertThat(store.get("k").block(Duration.ofSeconds(10))).isNotNull();
        now.addAndGet(1);
        assertThat(store.get("k").block(Duration.ofSeconds(10))).isNull();
    }

    @Test
    @DisplayName("GIVEN a failed bump WHEN epochs refresh SHOULD still miss older entries")
    void GIVEN_a_failed_bump_WHEN_epochs_refresh_SHOULD_still_miss_older_entries() {
        FlakyCache cache = new FlakyCache("c");
        SpringCacheStore<Object> store = store(cache);
        List<String> before = store.epochs(List.of("global")).block(Duration.ofSeconds(10));
        store.putAsync("k", envelope("v", before)).block(Duration.ofSeconds(10));

        AtomicBoolean refused = new AtomicBoolean(true);
        cache.failPuts = key -> refused.get() && key.toString().contains(":epoch:");
        store.bump("global");
        awaitLane(store);
        now.addAndGet(2_000); // past the local epoch cache

        List<String> after = store.epochs(List.of("global")).block(Duration.ofSeconds(10));
        assertThat(after).isNotEqualTo(before);
        assertThat(store.get("k").block(Duration.ofSeconds(10)).validFor(after)).isFalse();

        refused.set(false);
        store.resendPending(); // what the timer runs
        awaitLane(store);
        now.addAndGet(2_000);
        assertThat(store.epochs(List.of("global")).block(Duration.ofSeconds(10)))
                .as("the resent bump landed: the remote value is the bumped one")
                .isEqualTo(after);
    }

    @Test
    @DisplayName("GIVEN an epoch key evicted WHEN reading an older entry SHOULD miss")
    void GIVEN_an_epoch_key_evicted_WHEN_reading_an_older_entry_SHOULD_miss() {
        ConcurrentMapCache cache = new ConcurrentMapCache("c");
        SpringCacheStore<Object> store = store(cache);
        List<String> before = store.epochs(List.of("svc:a")).block(Duration.ofSeconds(10));
        store.putAsync("k", envelope("v", before)).block(Duration.ofSeconds(10));

        cache.evict(store.epochKey("svc:a")); // the backend dropped the epoch (TTL, memory)
        now.addAndGet(2_000);

        List<String> after = store.epochs(List.of("svc:a")).block(Duration.ofSeconds(10));
        assertThat(after).isNotEqualTo(before);
        assertThat(store.get("k").block(Duration.ofSeconds(10)).validFor(after)).isFalse();
    }

    @Test
    @DisplayName("GIVEN two instances initialising one epoch WHEN racing SHOULD adopt the putIfAbsent winner")
    void GIVEN_two_instances_initialising_one_epoch_WHEN_racing_SHOULD_adopt_the_putIfAbsent_winner() {
        FlakyCache cache = new FlakyCache("c");
        cache.missEpochReads = true; // both read before either wrote
        SpringCacheStore<Object> first = store(cache);
        SpringCacheStore<Object> second = store(cache);

        List<String> a = first.epochs(List.of("global")).block(Duration.ofSeconds(10));
        List<String> b = second.epochs(List.of("global")).block(Duration.ofSeconds(10));

        assertThat(b).isEqualTo(a);
    }

    @Test
    @DisplayName("GIVEN a value the codec cannot write WHEN put SHOULD return false and count it")
    void GIVEN_an_unencodable_value_WHEN_put_SHOULD_return_false_and_count() {
        SpringCacheStore<Object> store = store(new ConcurrentMapCache("c"));

        assertThat(store.put("k", envelope(Map.of("when", new Object()), List.of())))
                .isFalse();
        assertThat(store.putAsync("k", envelope(Map.of("when", new Object()), List.of()))
                        .block(Duration.ofSeconds(10)))
                .isFalse();
        assertThat(store.errors().count("put")).isEqualTo(2);
    }

    @Test
    @DisplayName("GIVEN a tombstone WHEN get SHOULD return it with its generation and no value")
    void GIVEN_a_tombstone_WHEN_get_SHOULD_return_its_generation() {
        SpringCacheStore<Object> store = store(new ConcurrentMapCache("c"));
        long t = now.get();
        store.putAsync("k", new Envelope<>(null, t, t, t + 30_000, List.of("e"), 42))
                .block(Duration.ofSeconds(10));

        Envelope<Object> found = store.get("k").block(Duration.ofSeconds(10));

        assertThat(found.tombstone()).isTrue();
        assertThat(found.generation()).isEqualTo(42);
        assertThat(found.epochs()).containsExactly("e");
    }

    @Test
    @DisplayName("GIVEN keys of two namespaces WHEN built SHOULD differ and hold no clear text of the parts")
    void GIVEN_two_namespaces_WHEN_keys_built_SHOULD_differ_and_hide_parts() {
        ConcurrentMapCache cache = new ConcurrentMapCache("responses");
        SpringCacheStore<Object> a = store(cache);
        SpringCacheStore<Object> b =
                new SpringCacheStore<>(cache, "other", TaggedValueCodec.INSTANCE, new StoreErrors("responses", null));

        String key = a.key("fp", "svc", "/v1/books", "Bearer secret");

        assertThat(key).startsWith("shiguchi:app:responses:v1:fp:").doesNotContain("secret", "/v1/books");
        assertThat(b.key("fp", "svc", "/v1/books", "Bearer secret")).isNotEqualTo(key);
        assertThat(a.key("fp", "ab", "c")).isNotEqualTo(a.key("fp", "a", "bc"));
    }

    private SpringCacheStore<Object> lazyStore(Cache cache, Scheduler timer) {
        return lazyStore(cache, timer, Schedulers.boundedElastic());
    }

    private SpringCacheStore<Object> lazyStore(Cache cache, Scheduler timer, Scheduler writes) {
        return new SpringCacheStore<>(
                cache,
                "app",
                TaggedValueCodec.INSTANCE,
                new StoreErrors(cache.getName(), null),
                now::get,
                Duration.ofSeconds(5),
                WriteLane.CAPACITY,
                writes,
                timer,
                "global",
                name -> name.startsWith("path:"));
    }

    @Test
    @DisplayName(
            "GIVEN the store down WHEN many paths are bumped SHOULD bound the pending bumps and collapse them into global")
    void GIVEN_the_store_down_WHEN_many_paths_bumped_SHOULD_bound_pending_and_collapse_into_global() {
        FlakyCache cache = new FlakyCache("c");
        VirtualTimeScheduler timer = VirtualTimeScheduler.create();
        SpringCacheStore<Object> store = lazyStore(cache, timer, blocking); // one lane thread: see awaitIdle
        List<String> before = store.epochs(List.of("global")).block(Duration.ofSeconds(5));
        assertThat(store.putAsync("k", envelope("v", before)).block(Duration.ofSeconds(5)))
                .isTrue();

        AtomicBoolean down = new AtomicBoolean(true);
        cache.failPuts = key -> down.get() && key.toString().contains(":epoch:");
        for (int i = 0; i < SpringCacheStore.MAX_PENDING_BUMPS * 3; i++) store.bump("path:" + i);
        awaitIdle();

        assertThat(store.pendingBumps()).isLessThanOrEqualTo(SpringCacheStore.MAX_PENDING_BUMPS);
        assertThat(store.errors().count("collapse")).isPositive();

        int puts = cache.puts.get();
        for (int i = 0; i < 100; i++)
            store.epochs(List.of("global", "path:x" + i)).block(Duration.ofSeconds(5));
        awaitIdle();
        assertThat(cache.puts)
                .as("a read neither resends bumps nor writes lazy epochs")
                .hasValue(puts);

        down.set(false);
        now.addAndGet(Breaker.OPEN_MILLIS);
        for (int round = 0; round < 10 && store.pendingBumps() > 0; round++) {
            timer.advanceTimeBy(Duration.ofMillis(SpringCacheStore.RESEND_MILLIS));
            awaitIdle();
        }
        assertThat(store.pendingBumps())
                .as("the timer landed every pending bump")
                .isZero();

        now.addAndGet(2_000); // past the local epoch cache: what the store holds now
        List<String> after = store.epochs(List.of("global")).block(Duration.ofSeconds(5));
        assertThat(after).isNotEqualTo(before);
        assertThat(store.get("k").block(Duration.ofSeconds(5)).validFor(after))
                .as("the collapsed bump invalidated the older entry")
                .isFalse();
    }

    @Test
    @DisplayName("GIVEN a lazy epoch never bumped WHEN read SHOULD be the initial epoch and write no key")
    void GIVEN_a_lazy_epoch_never_bumped_WHEN_read_SHOULD_be_the_initial_epoch_and_write_no_key() {
        ConcurrentMapCache cache = new ConcurrentMapCache("c");
        SpringCacheStore<Object> store = lazyStore(cache, VirtualTimeScheduler.create());

        assertThat(store.epochs(List.of("path:a")).block(Duration.ofSeconds(5)))
                .containsExactly(SpringCacheStore.INITIAL_EPOCH);
        awaitLane(store);

        assertThat(cache.getNativeCache()).doesNotContainKey(store.epochKey("path:a"));
    }

    @Test
    @DisplayName("GIVEN a bumped lazy epoch evicted WHEN reading an entry written under the bump SHOULD miss")
    void GIVEN_a_bumped_lazy_epoch_evicted_WHEN_reading_an_entry_under_the_bump_SHOULD_miss() {
        ConcurrentMapCache cache = new ConcurrentMapCache("c");
        SpringCacheStore<Object> store = lazyStore(cache, VirtualTimeScheduler.create());
        store.bump("path:a");
        awaitLane(store);
        List<String> bumped = store.epochs(List.of("path:a")).block(Duration.ofSeconds(5));
        assertThat(bumped).doesNotContain(SpringCacheStore.INITIAL_EPOCH);
        store.putAsync("k", envelope("v", bumped)).block(Duration.ofSeconds(5));

        cache.evict(store.epochKey("path:a")); // the backend dropped the bumped epoch
        now.addAndGet(2_000);

        List<String> after = store.epochs(List.of("path:a")).block(Duration.ofSeconds(5));
        assertThat(after).containsExactly(SpringCacheStore.INITIAL_EPOCH);
        assertThat(store.get("k").block(Duration.ofSeconds(5)).validFor(after)).isFalse();
    }

    @Test
    @DisplayName("GIVEN a read of an epoch started before a bump WHEN it lands after SHOULD keep the bump")
    void GIVEN_a_read_started_before_a_bump_WHEN_it_lands_after_SHOULD_keep_the_bump() throws Exception {
        FlakyCache cache = new FlakyCache("c");
        SpringCacheStore<Object> store = new SpringCacheStore<>(
                cache,
                "app",
                TaggedValueCodec.INSTANCE,
                new StoreErrors("c", null),
                now::get,
                Duration.ofSeconds(5),
                WriteLane.CAPACITY,
                Schedulers.boundedElastic());
        List<String> before = store.epochs(List.of("global")).block(Duration.ofSeconds(5));
        Object stored = cache.getNativeCache().get(store.epochKey("global"));
        now.addAndGet(2_000); // the next read goes to the store

        CompletableFuture<Object> held = new CompletableFuture<>();
        cache.heldEpochRead = held;
        CompletableFuture<List<String>> late = store.epochs(List.of("global")).toFuture();
        store.bump("global");
        awaitLane(store); // the bump landed
        List<String> bumped = store.epochs(List.of("global")).block(Duration.ofSeconds(5));
        held.complete(stored); // the old value arrives late

        assertThat(late.get(5, TimeUnit.SECONDS)).isEqualTo(bumped);
        cache.heldEpochRead = null;
        assertThat(store.epochs(List.of("global")).block(Duration.ofSeconds(5)))
                .as("the late read did not undo the bump")
                .isEqualTo(bumped)
                .isNotEqualTo(before);
    }

    @Test
    @DisplayName("GIVEN a subscriber that blocks on a write result WHEN more writes follow SHOULD not stall them")
    void GIVEN_a_blocking_subscriber_WHEN_more_writes_follow_SHOULD_not_stall_them() throws Exception {
        // The first write is held in the lane until the subscriber is attached, so its result cannot be
        // known yet and the subscriber is called back off the subscribing thread. Without the gate a
        // quick lane completes the write first, putAsync answers in place, and the subscriber blocks the
        // test thread itself, which nothing then releases.
        CountDownLatch gate = new CountDownLatch(1);
        ConcurrentMapCache cache = new ConcurrentMapCache("c") {
            @Override
            public void put(Object key, Object value) {
                if ("a".equals(key)) {
                    try {
                        if (!gate.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("gate never opened");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                super.put(key, value);
            }
        };
        SpringCacheStore<Object> store = store(cache);
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> subscriber = new AtomicReference<>();
        Thread test = Thread.currentThread();
        store.putAsync("a", envelope("1", List.of())).subscribe(ok -> {
            subscriber.set(Thread.currentThread());
            blocked.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            gate.countDown();
            assertThat(blocked.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(subscriber.get()).isNotSameAs(test);
            assertThat(subscriber.get().getName()).as("never the lane thread").doesNotStartWith("boundedElastic");

            // Later writes land although that subscriber holds a thread. Their results are not awaited
            // with block(): with a one-thread parallel pool their continuation queues behind the
            // blocked subscriber, and only the lane thread is promised to stay free.
            store.putAsync("b", envelope("2", List.of())).subscribe();
            store.putCurrent("c", List.of(), envelope("3", List.of())).subscribe();
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (!cache.getNativeCache().keySet().containsAll(List.of("a", "b", "c"))) {
                assertThat(System.nanoTime()).as("the later writes landed").isLessThan(deadline);
                Thread.sleep(5);
            }
        } finally {
            gate.countDown();
            release.countDown();
        }
    }

    @Test
    @DisplayName("GIVEN an epoch never read here WHEN putCurrent SHOULD return false and count a drop")
    void GIVEN_an_epoch_never_read_here_WHEN_putCurrent_SHOULD_return_false_and_count_a_drop() {
        ConcurrentMapCache cache = new ConcurrentMapCache("c");
        SpringCacheStore<Object> store = store(cache);

        assertThat(store.putCurrent("k", List.of("type:A"), envelope("v", List.of()))
                        .block(Duration.ofSeconds(5)))
                .isFalse();
        assertThat(store.errors().count("drop")).isEqualTo(1);
        assertThat(cache.getNativeCache()).doesNotContainKey("k");
    }

    /**
     * Waits for the lane of a store whose blocking scheduler has one thread: a task queued there runs
     * after the drain has emptied the lane. Unlike {@link #awaitLane}, it holds with the breaker open,
     * which refuses the evict before it reaches the lane.
     */
    private void awaitIdle() {
        Mono.fromRunnable(() -> {}).subscribeOn(blocking).block(Duration.ofSeconds(5));
    }

    private static void awaitLane(SpringCacheStore<?> store) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        // a no-op evict queued behind everything else: once it ran, so did the earlier writes
        store.evictAsync("shiguchi:barrier").block(Duration.ofSeconds(5));
        assertThat(System.nanoTime()).isLessThan(deadline);
    }
}
