package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.config.CacheProvider;
import dev.appiaworks.shiguchi.config.DataLoaderConfig;
import io.grpc.Metadata;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import redis.embedded.RedisServer;

@DisplayName("DataLoaderCaches: the SPRING provider shared by instances")
class DataLoaderCachesSpringTest {

    private static final Metadata MD = new Metadata();
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final long T0 = 1_800_000_000_000L;

    private static RedisServer redis;
    private static LettuceConnectionFactory connections;

    @BeforeAll
    static void startRedis() throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        redis = RedisServer.newRedisServer().port(port).build();
        redis.start();
        connections = new LettuceConnectionFactory("localhost", port);
        connections.afterPropertiesSet();
        // open the connection now: the first one can take longer than the store's read timeout
        try (var connection = connections.getConnection()) {
            connection.ping();
        }
    }

    @AfterAll
    static void stopRedis() throws IOException {
        if (connections != null) connections.destroy();
        if (redis != null) redis.stop();
    }

    /** Records calls; answers every key with {@code name = prefix + key}, or with what {@link #next} holds. */
    private static final class Backend implements BatchLoader {
        final List<List<String>> calls = new CopyOnWriteArrayList<>();
        volatile String prefix = "v1-";
        final AtomicReference<Mono<Map<String, Map<String, Object>>>> next = new AtomicReference<>();

        @Override
        public Mono<Map<String, Map<String, Object>>> loadMapped(List<String> keys, Metadata metadata) {
            calls.add(List.copyOf(keys));
            Mono<Map<String, Map<String, Object>>> override = next.getAndSet(null);
            if (override != null) return override;
            Map<String, Map<String, Object>> out = new LinkedHashMap<>();
            for (String k : keys) out.put(k, Map.of("id", k, "name", prefix + k));
            return Mono.just(out);
        }
    }

    private static DataLoaderConfig config(Duration ttl, Duration refreshAfter) {
        DataLoaderConfig config = new DataLoaderConfig();
        config.setCacheProvider(CacheProvider.SPRING);
        DataLoaderConfig.TypeCache author = new DataLoaderConfig.TypeCache();
        author.setTtl(ttl);
        author.setMaxSize(100);
        author.setRefreshAfter(refreshAfter);
        config.getCache().put("Author", author);
        return config;
    }

    private static DataLoaderCaches caches(
            DataLoaderConfig config, CacheManager manager, SimpleMeterRegistry meters, AtomicLong wallClock) {
        return new DataLoaderCaches(config, manager, "app", meters, null, null, wallClock::get);
    }

    private static String name(Map<String, Map<String, Object>> result, String key) {
        return (String) result.get(key).get("name");
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("condition not met within " + WAIT);
            Thread.sleep(10);
        }
    }

    /** A cache whose every operation throws, as a Redis that is down. */
    private static final class FailingManager extends ConcurrentMapCacheManager {
        @Override
        protected Cache createConcurrentMapCache(String name) {
            return new ConcurrentMapCache(name) {
                @Override
                protected Object lookup(Object key) {
                    throw new IllegalStateException("cache down");
                }

                @Override
                public void put(Object key, Object value) {
                    throw new IllegalStateException("cache down");
                }

                @Override
                public ValueWrapper putIfAbsent(Object key, Object value) {
                    throw new IllegalStateException("cache down");
                }

                @Override
                public void evict(Object key) {
                    throw new IllegalStateException("cache down");
                }
            };
        }
    }

    @Test
    @DisplayName("GIVEN the spring provider with a failing cache WHEN loading SHOULD return the backend's entities")
    void GIVEN_spring_provider_with_a_failing_cache_WHEN_loading_SHOULD_return_backend_entities() {
        DataLoaderCaches caches =
                caches(config(Duration.ofMinutes(10), null), new FailingManager(), null, new AtomicLong(T0));
        Backend backend = new Backend();
        DataLoaderCaches.Store store = caches.store("Author");
        CachingBatchLoader loader = new CachingBatchLoader(backend, store);

        Map<String, Map<String, Object>> first =
                loader.loadMapped(List.of("a1", "a2"), MD).block(WAIT);
        Map<String, Map<String, Object>> second =
                loader.loadMapped(List.of("a1"), MD).block(WAIT);

        assertThat(name(first, "a1")).isEqualTo("v1-a1");
        assertThat(name(first, "a2")).isEqualTo("v1-a2");
        assertThat(name(second, "a1")).isEqualTo("v1-a1");
        assertThat(backend.calls).containsExactly(List.of("a1", "a2"), List.of("a1"));
        assertThat(store.errors().total()).isPositive();
    }

    @Test
    @DisplayName("GIVEN the spring provider WHEN refresh-after then the ttl elapses SHOULD refresh then miss")
    void GIVEN_spring_provider_WHEN_ttl_or_refresh_after_elapses_SHOULD_miss_or_refresh() throws Exception {
        AtomicLong wallClock = new AtomicLong(T0);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        DataLoaderCaches caches = caches(
                config(Duration.ofMinutes(10), Duration.ofMinutes(1)),
                new ConcurrentMapCacheManager(),
                meters,
                wallClock);
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, caches.store("Author"));
        loader.loadMapped(List.of("a1"), MD).block(WAIT);

        wallClock.addAndGet(Duration.ofSeconds(30).toMillis());
        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(WAIT), "a1")).isEqualTo("v1-a1");
        assertThat(backend.calls).as("fresh: served from the cache").hasSize(1);

        wallClock.addAndGet(Duration.ofMinutes(2).toMillis());
        backend.prefix = "v2-";
        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(WAIT), "a1"))
                .as("stale: the old value, reloaded in the background")
                .isEqualTo("v1-a1");
        await(() ->
                meters
                        .find(DataLoaderCaches.REFRESH_METRIC)
                        .tags("type", "Author", "outcome", "success")
                        .counters()
                        .stream()
                        .anyMatch(c -> c.count() == 1.0));
        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(WAIT), "a1")).isEqualTo("v2-a1");
        assertThat(backend.calls).hasSize(2);

        wallClock.addAndGet(Duration.ofMinutes(11).toMillis());
        backend.prefix = "v3-";
        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(WAIT), "a1"))
                .as("past the ttl: a miss")
                .isEqualTo("v3-a1");
        assertThat(backend.calls).hasSize(3);
    }

    @Test
    @DisplayName("GIVEN a remote write newer than g0 minus the skew WHEN a load completes SHOULD skip its write")
    void GIVEN_a_remote_write_newer_than_g0_minus_skew_WHEN_a_load_completes_SHOULD_skip() throws Exception {
        ConcurrentMapCacheManager shared = new ConcurrentMapCacheManager();
        DataLoaderConfig config = config(Duration.ofMinutes(10), null);
        DataLoaderCaches here = caches(config, shared, null, new AtomicLong(T0));
        // the other instance's clock is 100 ms behind: its later write still counts as newer
        DataLoaderCaches there = caches(config, shared, null, new AtomicLong(T0 - 100));
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, here.store("Author"));

        Sinks.One<Map<String, Map<String, Object>>> slow = Sinks.one();
        backend.next.set(slow.asMono());
        var inFlight = loader.loadMapped(List.of("a1"), MD).toFuture();
        await(() -> backend.calls.size() == 1); // the lookup missed: the load is with the backend
        assertThat(there.putAsync("Author", "a1", Map.of("id", "a1", "name", "pushed"))
                        .block(WAIT))
                .isTrue();
        slow.tryEmitValue(Map.of("a1", Map.of("id", "a1", "name", "old-a1")));
        assertThat(name(inFlight.join(), "a1")).isEqualTo("old-a1");

        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(WAIT), "a1"))
                .as("the older load did not overwrite the other instance's put")
                .isEqualTo("pushed");
        assertThat(backend.calls).hasSize(1);
    }

    @Test
    @DisplayName("GIVEN an unencodable value WHEN putAsync SHOULD return false")
    void GIVEN_an_unencodable_value_WHEN_putAsync_SHOULD_return_false() {
        DataLoaderCaches caches =
                caches(config(Duration.ofMinutes(10), null), new ConcurrentMapCacheManager(), null, new AtomicLong(T0));

        assertThat(caches.putAsync("Author", "a1", Map.of("id", "a1", "when", new Object()))
                        .block(WAIT))
                .isFalse();
        assertThat(caches.putAsync("Author", "a1", Map.of("id", "a1")).block(WAIT))
                .isTrue();
        assertThat(caches.putAsync("Book", "b1", Map.of("id", "b1")).block(WAIT))
                .as("not a cached type")
                .isFalse();
    }

    @Test
    @DisplayName("GIVEN a put then an evict WHEN loading SHOULD call the backend, and again after evictAll")
    void GIVEN_a_put_then_an_evict_WHEN_loading_SHOULD_call_the_backend() {
        DataLoaderCaches caches =
                caches(config(Duration.ofMinutes(10), null), new ConcurrentMapCacheManager(), null, new AtomicLong(T0));
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, caches.store("Author"));

        caches.put("Author", "a1", Map.of("id", "a1", "name", "pushed")); // not awaited
        assertThat(caches.evictAsync("Author", "a1").block(WAIT)).isTrue();
        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(WAIT), "a1"))
                .as("the evict landed after the put")
                .isEqualTo("v1-a1");
        assertThat(backend.calls).hasSize(1);

        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(WAIT), "a1")).isEqualTo("v1-a1");
        assertThat(backend.calls).as("the load was stored").hasSize(1);

        assertThat(caches.evictAllAsync("Author").block(WAIT)).isTrue();
        loader.loadMapped(List.of("a1"), MD).block(WAIT);
        assertThat(backend.calls).as("a new epoch: everything misses").hasSize(2);
    }

    @Test
    @DisplayName("GIVEN two instances on one redis WHEN one puts SHOULD the other hit with identical types")
    void GIVEN_two_instances_on_one_redis_WHEN_one_puts_SHOULD_the_other_hit_with_identical_types() {
        DataLoaderConfig config = config(Duration.ofMinutes(10), null);
        DataLoaderCaches one = new DataLoaderCaches(
                config,
                RedisCacheManager.create(connections),
                "two-instances",
                null,
                null,
                null,
                System::currentTimeMillis);
        DataLoaderCaches two = new DataLoaderCaches(
                config,
                RedisCacheManager.create(connections),
                "two-instances",
                null,
                null,
                null,
                System::currentTimeMillis);
        Map<String, Object> entity = new LinkedHashMap<>();
        entity.put("id", "a1");
        entity.put("name", "pushed");
        entity.put("followers", 9_007_199_254_740_993L);
        entity.put("rank", 7);
        entity.put("score", new BigDecimal("0.10"));
        entity.put("tags", List.of("a", 1L, Map.of("n", 2)));
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, two.store("Author"));

        assertThat(one.putAsync("Author", "a1", entity).block(WAIT)).isTrue();
        Map<String, Object> found =
                loader.loadMapped(List.of("a1"), MD).block(WAIT).get("a1");

        assertThat(backend.calls).isEmpty();
        assertThat(found).isEqualTo(entity);
        assertThat(found.get("followers")).isInstanceOf(Long.class);
        assertThat(found.get("rank")).isInstanceOf(Integer.class);
        assertThat(found.get("score")).isEqualTo(new BigDecimal("0.10"));
    }
}
