package dev.appiaworks.shiguchi.cache.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

@DisplayName("SpringCacheStore")
class SpringCacheStoreTest {

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> new Thread(r, "fake-io"));

    @AfterEach
    void stopIo() {
        io.shutdownNow();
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
            return super.retrieve(key);
        }

        @Override
        public void put(Object key, Object value) {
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

        for (int i = 0; i < 5; i++) assertThat(store.get("k").block()).isNull();
        assertThat(cache.gets).hasValue(5);
        assertThat(store.errors().count("get")).isEqualTo(5);

        assertThat(store.get("k").block()).isNull();
        assertThat(cache.gets).as("skipped while open").hasValue(5);
        assertThat(store.errors().count("breaker")).isEqualTo(1);

        now.addAndGet(5_000);
        cache.failGets = false;
        store.get("k").block();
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
        assertThat(store.evictAsync("k").block()).isTrue();

        assertThat(store.get("k").block())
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
        assertThat(store.putAsync("k", envelope("v", List.of())).block()).isTrue();

        String thread =
                store.get("k").map(e -> Thread.currentThread().getName()).block();

        assertThat(thread).startsWith("parallel-");
    }

    @Test
    @DisplayName("GIVEN an envelope past staleUntil WHEN get SHOULD miss")
    void GIVEN_an_envelope_past_staleUntil_WHEN_get_SHOULD_miss() {
        SpringCacheStore<Object> store = store(new ConcurrentMapCache("c"));
        store.putAsync("k", envelope("v", List.of())).block();

        now.addAndGet(119_999);
        assertThat(store.get("k").block()).isNotNull();
        now.addAndGet(1);
        assertThat(store.get("k").block()).isNull();
    }

    @Test
    @DisplayName("GIVEN a failed bump WHEN epochs refresh SHOULD still miss older entries")
    void GIVEN_a_failed_bump_WHEN_epochs_refresh_SHOULD_still_miss_older_entries() {
        FlakyCache cache = new FlakyCache("c");
        SpringCacheStore<Object> store = store(cache);
        List<String> before = store.epochs(List.of("global")).block();
        store.putAsync("k", envelope("v", before)).block();

        AtomicBoolean refused = new AtomicBoolean(true);
        cache.failPuts = key -> refused.get() && key.toString().contains(":epoch:");
        store.bump("global");
        awaitLane(store);
        now.addAndGet(2_000); // past the local epoch cache

        List<String> after = store.epochs(List.of("global")).block();
        assertThat(after).isNotEqualTo(before);
        assertThat(store.get("k").block().validFor(after)).isFalse();

        refused.set(false);
        store.epochs(List.of("global")).block(); // sends the bump again
        awaitLane(store);
        now.addAndGet(2_000);
        assertThat(store.epochs(List.of("global")).block())
                .as("the resent bump landed: the remote value is the bumped one")
                .isEqualTo(after);
    }

    @Test
    @DisplayName("GIVEN an epoch key evicted WHEN reading an older entry SHOULD miss")
    void GIVEN_an_epoch_key_evicted_WHEN_reading_an_older_entry_SHOULD_miss() {
        ConcurrentMapCache cache = new ConcurrentMapCache("c");
        SpringCacheStore<Object> store = store(cache);
        List<String> before = store.epochs(List.of("svc:a")).block();
        store.putAsync("k", envelope("v", before)).block();

        cache.evict(store.epochKey("svc:a")); // the backend dropped the epoch (TTL, memory)
        now.addAndGet(2_000);

        List<String> after = store.epochs(List.of("svc:a")).block();
        assertThat(after).isNotEqualTo(before);
        assertThat(store.get("k").block().validFor(after)).isFalse();
    }

    @Test
    @DisplayName("GIVEN two instances initialising one epoch WHEN racing SHOULD adopt the putIfAbsent winner")
    void GIVEN_two_instances_initialising_one_epoch_WHEN_racing_SHOULD_adopt_the_putIfAbsent_winner() {
        FlakyCache cache = new FlakyCache("c");
        cache.missEpochReads = true; // both read before either wrote
        SpringCacheStore<Object> first = store(cache);
        SpringCacheStore<Object> second = store(cache);

        List<String> a = first.epochs(List.of("global")).block();
        List<String> b = second.epochs(List.of("global")).block();

        assertThat(b).isEqualTo(a);
    }

    @Test
    @DisplayName("GIVEN a value the codec cannot write WHEN put SHOULD return false and count it")
    void GIVEN_an_unencodable_value_WHEN_put_SHOULD_return_false_and_count() {
        SpringCacheStore<Object> store = store(new ConcurrentMapCache("c"));

        assertThat(store.put("k", envelope(Map.of("when", new Object()), List.of())))
                .isFalse();
        assertThat(store.putAsync("k", envelope(Map.of("when", new Object()), List.of()))
                        .block())
                .isFalse();
        assertThat(store.errors().count("put")).isEqualTo(2);
    }

    @Test
    @DisplayName("GIVEN a tombstone WHEN get SHOULD return it with its generation and no value")
    void GIVEN_a_tombstone_WHEN_get_SHOULD_return_its_generation() {
        SpringCacheStore<Object> store = store(new ConcurrentMapCache("c"));
        long t = now.get();
        store.putAsync("k", new Envelope<>(null, t, t, t + 30_000, List.of("e"), 42))
                .block();

        Envelope<Object> found = store.get("k").block();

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

    private static void awaitLane(SpringCacheStore<?> store) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        // a no-op evict queued behind everything else: once it ran, so did the earlier writes
        store.evictAsync("shiguchi:barrier").block(Duration.ofSeconds(5));
        assertThat(System.nanoTime()).isLessThan(deadline);
    }
}
