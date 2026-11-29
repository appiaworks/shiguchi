package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.Int64Value;
import com.google.protobuf.Timestamp;
import com.google.protobuf.TimestampProto;
import dev.appiaworks.protobuf.extras.serde.ProtoMapConverter;
import dev.appiaworks.shiguchi.cache.store.GenerationClock;
import dev.appiaworks.shiguchi.config.CacheProvider;
import dev.appiaworks.shiguchi.config.DataLoaderConfig;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import io.grpc.Metadata;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

@DisplayName("DataLoaderCaches: providers, refresh-after, metrics and the public cache API")
class DataLoaderCachesTest {

    private static final Metadata MD = new Metadata();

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
            for (String k : keys) {
                if (!k.startsWith("missing")) out.put(k, Map.of("id", k, "name", prefix + k));
            }
            return Mono.just(out);
        }
    }

    private static final class FakeTicker implements Ticker {
        final AtomicLong nanos = new AtomicLong();

        @Override
        public long read() {
            return nanos.get();
        }

        void advance(Duration d) {
            nanos.addAndGet(d.toNanos());
        }
    }

    private static DataLoaderConfig config(CacheProvider provider, Duration ttl, Duration refreshAfter) {
        DataLoaderConfig config = new DataLoaderConfig();
        config.setCacheProvider(provider);
        DataLoaderConfig.TypeCache author = new DataLoaderConfig.TypeCache();
        author.setTtl(ttl);
        author.setMaxSize(100);
        author.setRefreshAfter(refreshAfter);
        config.getCache().put("Author", author);
        return config;
    }

    private static String name(Map<String, Map<String, Object>> result, String key) {
        return (String) result.get(key).get("name");
    }

    /** The entity keys of a ConcurrentMap-backed Spring cache, without the epoch markers. */
    static List<String> entryKeys(org.springframework.cache.Cache cache) {
        return ((Map<?, ?>) cache.getNativeCache())
                .keySet().stream()
                        .map(String::valueOf)
                        .filter(k -> !k.contains("epoch:"))
                        .toList();
    }

    // ============================================================ SPRING provider

    @Test
    @DisplayName(
            "GIVEN the SPRING provider over a store-by-value cache WHEN loaded twice SHOULD make 0 calls the second time")
    void given_springProvider_when_repeated_should_serveFromSpringCache() {
        ConcurrentMapCacheManager manager = new ConcurrentMapCacheManager();
        manager.setStoreByValue(true); // values must serialize, as with Redis
        DataLoaderCaches caches = new DataLoaderCaches(
                config(CacheProvider.SPRING, Duration.ofMinutes(5), null), manager, null, null, null);
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, caches.store("Author"));

        loader.loadMapped(List.of("a1", "a2", "missing-1"), MD).block();
        Map<String, Map<String, Object>> second =
                loader.loadMapped(List.of("a1", "a2"), MD).block();

        assertThat(backend.calls).containsExactly(List.of("a1", "a2", "missing-1"));
        assertThat(name(second, "a1")).isEqualTo("v1-a1");
        DataLoaderCaches.SpringStore store = (DataLoaderCaches.SpringStore) caches.store("Author");
        List<String> keys = entryKeys(manager.getCache("shiguchi-Author"));
        assertThat(keys).containsExactlyInAnyOrder(store.key("a1"), store.key("a2")); // not-found is not cached
        assertThat(keys).noneMatch(k -> k.endsWith(":a1") || k.contains("missing-1")); // ids are hashed
        assertThat(caches.isCached("Book")).isFalse(); // only configured types
    }

    @Test
    @DisplayName("GIVEN the SPRING provider and no CacheManager WHEN created SHOULD fail at startup")
    void given_springProviderWithoutManager_when_created_should_fail() {
        DataLoaderConfig config = config(CacheProvider.SPRING, Duration.ofMinutes(5), null);
        assertThatThrownBy(() -> new DataLoaderCaches(config, null, null, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CacheManager");

        GatewayProperties props = new GatewayProperties();
        props.getGraphql().setDataLoader(config);
        new ApplicationContextRunner()
                .withBean(GatewayProperties.class, () -> props)
                .withUserConfiguration(DataLoaderCachesConfiguration.class)
                .run(ctx -> assertThat(ctx).hasFailed().getFailure().hasStackTraceContaining("no unique CacheManager"));
    }

    @Configuration
    static class TwoManagers {
        @Bean
        @Primary
        CaffeineCacheManager appCacheManager() {
            return new CaffeineCacheManager();
        }

        @Bean
        ConcurrentMapCacheManager shiguchiCacheManager() {
            return new ConcurrentMapCacheManager();
        }
    }

    @Test
    @DisplayName(
            "GIVEN a @Primary manager and cache-manager naming another WHEN loading SHOULD write only to the named one")
    void given_namedCacheManager_when_loading_should_useOnlyIt() {
        GatewayProperties props = new GatewayProperties();
        DataLoaderConfig config = config(CacheProvider.SPRING, Duration.ofMinutes(5), null);
        config.setCacheManager("shiguchiCacheManager");
        props.getGraphql().setDataLoader(config);
        new ApplicationContextRunner()
                .withBean(GatewayProperties.class, () -> props)
                .withUserConfiguration(TwoManagers.class, DataLoaderCachesConfiguration.class)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    DataLoaderCaches caches = ctx.getBean(DataLoaderCaches.class);
                    Backend backend = new Backend();
                    new CachingBatchLoader(backend, caches.store("Author"))
                            .loadMapped(List.of("a1"), MD)
                            .block();
                    CacheManager named = ctx.getBean("shiguchiCacheManager", CacheManager.class);
                    CacheManager primary = ctx.getBean("appCacheManager", CacheManager.class);
                    DataLoaderCaches.SpringStore store = (DataLoaderCaches.SpringStore) caches.store("Author");
                    assertThat(entryKeys(named.getCache("shiguchi-Author"))).containsExactly(store.key("a1"));
                    assertThat(primary.getCacheNames()).doesNotContain("shiguchi-Author");
                });

        config.setCacheManager("nope");
        new ApplicationContextRunner()
                .withBean(GatewayProperties.class, () -> props)
                .withUserConfiguration(TwoManagers.class, DataLoaderCachesConfiguration.class)
                .run(ctx -> assertThat(ctx).hasFailed().getFailure().hasStackTraceContaining("names the bean 'nope'"));
    }

    // ============================================================ refresh-after

    @Test
    @DisplayName("GIVEN refresh-after WHEN an entity is stale SHOULD serve the old value and reload it once, batched")
    void given_refreshAfter_when_stale_should_serveOldAndReloadInBackground() {
        FakeTicker ticker = new FakeTicker();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        DataLoaderCaches caches = new DataLoaderCaches(
                config(CacheProvider.SHIGUCHI, Duration.ofMinutes(10), Duration.ofMinutes(1)),
                null,
                meters,
                null,
                ticker);
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, caches.store("Author"));
        loader.loadMapped(List.of("a1", "a2"), MD).block();
        backend.calls.clear();

        ticker.advance(Duration.ofMinutes(2));
        backend.prefix = "v2-";
        Sinks.One<Map<String, Map<String, Object>>> pending = Sinks.one();
        backend.next.set(pending.asMono());

        Map<String, Map<String, Object>> stale =
                loader.loadMapped(List.of("a1", "a2"), MD).block();
        Map<String, Map<String, Object>> staleAgain =
                loader.loadMapped(List.of("a1", "a2"), MD).block(); // reload still in flight

        assertThat(name(stale, "a1")).isEqualTo("v1-a1");
        assertThat(name(staleAgain, "a2")).isEqualTo("v1-a2");
        assertThat(backend.calls).containsExactly(List.of("a1", "a2")); // one batched reload, shared

        pending.tryEmitValue(
                Map.of("a1", Map.of("id", "a1", "name", "v2-a1"), "a2", Map.of("id", "a2", "name", "v2-a2")));
        Map<String, Map<String, Object>> fresh =
                loader.loadMapped(List.of("a1", "a2"), MD).block();
        assertThat(name(fresh, "a1")).isEqualTo("v2-a1");
        assertThat(backend.calls).hasSize(1);
        assertThat(meters.get(DataLoaderCaches.REFRESH_METRIC)
                        .tags("type", "Author", "outcome", "success")
                        .counter()
                        .count())
                .isEqualTo(2.0);
    }

    @Test
    @DisplayName("GIVEN refresh-after WHEN the background reload fails SHOULD keep the old value and count the failure")
    void given_refreshAfter_when_reloadFails_should_keepOldValue() {
        FakeTicker ticker = new FakeTicker();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        DataLoaderCaches caches = new DataLoaderCaches(
                config(CacheProvider.SHIGUCHI, Duration.ofMinutes(10), Duration.ofMinutes(1)),
                null,
                meters,
                null,
                ticker);
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, caches.store("Author"));
        loader.loadMapped(List.of("a1"), MD).block();

        ticker.advance(Duration.ofMinutes(2));
        backend.next.set(Mono.error(new IllegalStateException("backend down")));
        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(), "a1")).isEqualTo("v1-a1");

        backend.prefix = "v3-";
        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(), "a1"))
                .as("still stale: the failed refresh released its claim and a new one ran")
                .isEqualTo("v1-a1");
        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(), "a1")).isEqualTo("v3-a1");
        assertThat(meters.get(DataLoaderCaches.REFRESH_METRIC)
                        .tags("type", "Author", "outcome", "failure")
                        .counter()
                        .count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("GIVEN refresh-after not shorter than the ttl WHEN created SHOULD be rejected")
    void given_refreshAfterNotBelowTtl_when_created_should_reject() {
        assertThatThrownBy(() -> new DataLoaderCaches(
                        config(CacheProvider.SHIGUCHI, Duration.ofMinutes(1), Duration.ofMinutes(1))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refresh-after");
        assertThatThrownBy(() -> new DataLoaderCaches(
                        config(CacheProvider.SHIGUCHI, Duration.ofMinutes(1), Duration.ofMinutes(5))))
                .hasMessageContaining("refresh-after");
        // SPRING honours refresh-after too, so the same rule applies
        assertThatThrownBy(() -> new DataLoaderCaches(
                        config(CacheProvider.SPRING, Duration.ofMinutes(1), Duration.ofMinutes(5)),
                        new ConcurrentMapCacheManager(),
                        null,
                        null,
                        null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refresh-after");
    }

    // ============================================================ metrics

    @Test
    @DisplayName("GIVEN a MeterRegistry WHEN the built-in cache is used SHOULD publish its stats as shiguchi-<Type>")
    void given_meters_when_used_should_publishCacheMetrics() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        DataLoaderCaches caches = new DataLoaderCaches(
                config(CacheProvider.SHIGUCHI, Duration.ofMinutes(10), null), null, meters, null, null);
        CachingBatchLoader loader = new CachingBatchLoader(new Backend(), caches.store("Author"));
        loader.loadMapped(List.of("a1"), MD).block();
        loader.loadMapped(List.of("a1"), MD).block();
        caches.store("Author"); // same store again: no second registration

        assertThat(meters.get("cache.gets")
                        .tags("cache", "shiguchi-Author", "result", "hit")
                        .functionCounter()
                        .count())
                .isEqualTo(1.0);
        assertThat(meters.get("cache.gets")
                        .tags("cache", "shiguchi-Author", "result", "miss")
                        .functionCounter()
                        .count())
                .isEqualTo(1.0);
        assertThat(meters.find("cache.size").tags("cache", "shiguchi-Author").meters())
                .hasSize(1);
    }

    @Test
    @DisplayName("GIVEN the SPRING provider and a metrics binder WHEN a cache is first used SHOULD bind it once")
    void given_springMetricsBinder_when_used_should_bindOnce() {
        List<String> bound = new ArrayList<>();
        DataLoaderCaches caches = new DataLoaderCaches(
                config(CacheProvider.SPRING, Duration.ofMinutes(10), null),
                new ConcurrentMapCacheManager(),
                null,
                c -> bound.add(c.getName()),
                null);
        caches.store("Author");
        caches.store("Author");
        assertThat(bound).containsExactly("shiguchi-Author");
    }

    // ============================================================ public API

    @Test
    @DisplayName("GIVEN put and evict WHEN loading SHOULD serve the put value with 0 calls, then refetch after evict")
    void given_putAndEvict_when_loading_should_honourThem() {
        DataLoaderCaches caches = new DataLoaderCaches(config(CacheProvider.SHIGUCHI, Duration.ofMinutes(10), null));
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, caches.store("Author"));

        assertThat(caches.put("Author", "a1", Map.of("id", "a1", "name", "pushed")))
                .isTrue();
        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(), "a1")).isEqualTo("pushed");
        assertThat(backend.calls).isEmpty();

        assertThat(caches.evict("Author", "a1")).isTrue();
        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(), "a1")).isEqualTo("v1-a1");
        assertThat(backend.calls).containsExactly(List.of("a1"));

        assertThat(caches.evictAll("Author")).isTrue();
        loader.loadMapped(List.of("a1"), MD).block();
        assertThat(backend.calls).hasSize(2);

        assertThat(caches.put("Book", "b1", Map.of())).isFalse();
        assertThat(caches.evict("Book", "b1")).isFalse();
    }

    // ============================================================ store errors, write generations, refresh outcomes

    private static DataLoaderCaches.CaffeineStore caffeineStore(
            FakeTicker ticker, Duration refreshAfter, SimpleMeterRegistry meters, int maxGenerations) {
        return new DataLoaderCaches.CaffeineStore(
                "Author",
                Caffeine.newBuilder()
                        .expireAfterWrite(Duration.ofMinutes(10))
                        .ticker(ticker)
                        .<String, DataLoaderCaches.Entry>build(),
                refreshAfter,
                ticker,
                meters,
                DataLoaderCaches.errors("shiguchi-Author", meters),
                new GenerationClock(),
                maxGenerations);
    }

    private static double storeErrors(SimpleMeterRegistry meters, String op) {
        return meters.get("shiguchi.cache.store.errors")
                .tags("cache", "shiguchi-Author", "op", op)
                .counter()
                .count();
    }

    @Test
    @DisplayName(
            "GIVEN a caffeine store that throws WHEN loading SHOULD return the backend's entities and count the errors")
    void GIVEN_a_caffeine_store_that_throws_WHEN_loading_SHOULD_return_backend_entities_and_count_errors() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        FakeTicker ticker = new FakeTicker();
        DataLoaderCaches.CaffeineStore broken =
                new DataLoaderCaches.CaffeineStore(
                        "Author",
                        Caffeine.newBuilder().<String, DataLoaderCaches.Entry>build(),
                        null,
                        ticker,
                        meters,
                        DataLoaderCaches.errors("shiguchi-Author", meters),
                        new GenerationClock(),
                        1024) {
                    @Override
                    Mono<Map<String, DataLoaderCaches.Hit>> getAll(List<String> ids) {
                        throw new IllegalStateException("cache read failed");
                    }

                    @Override
                    void putLoaded(Map<String, Map<String, Object>> entities, long g0) {
                        throw new IllegalStateException("cache write failed");
                    }
                };
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, broken);

        Map<String, Map<String, Object>> result =
                loader.loadMapped(List.of("a1", "a2"), MD).block();

        assertThat(name(result, "a1")).isEqualTo("v1-a1");
        assertThat(name(result, "a2")).isEqualTo("v1-a2");
        assertThat(backend.calls).containsExactly(List.of("a1", "a2"));
        assertThat(storeErrors(meters, "get")).isEqualTo(1.0);
        assertThat(storeErrors(meters, "put")).isEqualTo(1.0);
        assertThat(broken.errors().total()).isEqualTo(2);
    }

    @Test
    @DisplayName("GIVEN a load in flight WHEN a put or an evict lands first SHOULD keep the newer write")
    void GIVEN_a_load_in_flight_WHEN_put_or_evict_lands_first_SHOULD_keep_the_newer_write() {
        DataLoaderCaches caches = new DataLoaderCaches(config(CacheProvider.SHIGUCHI, Duration.ofMinutes(10), null));
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, caches.store("Author"));

        // put lands while the load of a1 is in flight
        Sinks.One<Map<String, Map<String, Object>>> slow = Sinks.one();
        backend.next.set(slow.asMono());
        var inFlight = loader.loadMapped(List.of("a1"), MD).toFuture();
        caches.put("Author", "a1", Map.of("id", "a1", "name", "pushed"));
        slow.tryEmitValue(Map.of("a1", Map.of("id", "a1", "name", "old-a1")));
        assertThat(name(inFlight.join(), "a1")).isEqualTo("old-a1");
        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(), "a1"))
                .as("the older backend answer did not overwrite the put")
                .isEqualTo("pushed");
        assertThat(backend.calls).hasSize(1);

        // evict lands while the load of a2 is in flight
        Sinks.One<Map<String, Map<String, Object>>> slow2 = Sinks.one();
        backend.next.set(slow2.asMono());
        var inFlight2 = loader.loadMapped(List.of("a2"), MD).toFuture();
        caches.evict("Author", "a2");
        slow2.tryEmitValue(Map.of("a2", Map.of("id", "a2", "name", "old-a2")));
        inFlight2.join();
        assertThat(name(loader.loadMapped(List.of("a2"), MD).block(), "a2"))
                .as("the evict won: the next load went to the backend")
                .isEqualTo("v1-a2");
        assertThat(backend.calls).hasSize(3);
    }

    @Test
    @DisplayName("GIVEN an id evicted from the generation map WHEN an older load completes SHOULD be fenced")
    void GIVEN_an_id_evicted_from_the_generation_map_WHEN_an_older_load_completes_SHOULD_be_fenced() {
        DataLoaderCaches.CaffeineStore store = caffeineStore(new FakeTicker(), null, null, 1);
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, store);

        Sinks.One<Map<String, Map<String, Object>>> slow = Sinks.one();
        backend.next.set(slow.asMono());
        var inFlight = loader.loadMapped(List.of("a1"), MD).toFuture();
        store.evict("a1");
        // the generation map holds one id: these writes make it forget a1's evict
        for (int i = 0; i < 50; i++) store.put("other-" + i, Map.of("id", "other-" + i));
        store.cleanUpGenerations();

        slow.tryEmitValue(Map.of("a1", Map.of("id", "a1", "name", "old-a1")));
        inFlight.join();

        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(), "a1"))
                .as("the forgotten evict still fenced the older load")
                .isEqualTo("v1-a1");
        assertThat(backend.calls).hasSize(2);
        loader.loadMapped(List.of("a1"), MD).block();
        assertThat(backend.calls).as("a load newer than the fence is stored").hasSize(2);
    }

    @Test
    @DisplayName("GIVEN a refresh where the id is gone WHEN refreshed SHOULD evict it and count not_found")
    void GIVEN_a_refresh_where_the_id_is_gone_WHEN_refreshed_SHOULD_evict_and_count_not_found() {
        FakeTicker ticker = new FakeTicker();
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        DataLoaderCaches caches = new DataLoaderCaches(
                config(CacheProvider.SHIGUCHI, Duration.ofMinutes(10), Duration.ofMinutes(1)),
                null,
                meters,
                null,
                ticker);
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, caches.store("Author"));
        loader.loadMapped(List.of("a1"), MD).block();

        ticker.advance(Duration.ofMinutes(2));
        backend.next.set(Mono.just(Map.of())); // the backend no longer has a1
        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(), "a1")).isEqualTo("v1-a1");

        backend.prefix = "v2-";
        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(), "a1"))
                .as("evicted by the refresh: loaded again")
                .isEqualTo("v2-a1");
        assertThat(backend.calls).hasSize(3);
        assertThat(meters.get(DataLoaderCaches.REFRESH_METRIC)
                        .tags("type", "Author", "outcome", "not_found")
                        .counter()
                        .count())
                .isEqualTo(1.0);
        assertThat(meters.get(DataLoaderCaches.REFRESH_METRIC)
                        .tags("type", "Author", "outcome", "failure")
                        .counter()
                        .count())
                .isZero();
    }

    @Test
    @DisplayName("GIVEN a put during a not-found refresh WHEN the refresh completes SHOULD keep the put")
    void GIVEN_a_put_during_a_not_found_refresh_WHEN_refresh_completes_SHOULD_keep_the_put() {
        FakeTicker ticker = new FakeTicker();
        DataLoaderCaches caches = new DataLoaderCaches(
                config(CacheProvider.SHIGUCHI, Duration.ofMinutes(10), Duration.ofMinutes(1)),
                null,
                null,
                null,
                ticker);
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, caches.store("Author"));
        loader.loadMapped(List.of("a1"), MD).block();

        ticker.advance(Duration.ofMinutes(2));
        Sinks.One<Map<String, Map<String, Object>>> refresh = Sinks.one();
        backend.next.set(refresh.asMono());
        loader.loadMapped(List.of("a1"), MD).block(); // stale: starts the refresh
        caches.put("Author", "a1", Map.of("id", "a1", "name", "pushed"));
        refresh.tryEmitValue(Map.of()); // the refresh finds nothing

        assertThat(name(loader.loadMapped(List.of("a1"), MD).block(), "a1")).isEqualTo("pushed");
        assertThat(backend.calls).hasSize(2);
    }

    // ============================================================ generations and put(Message)

    @Test
    @DisplayName(
            "GIVEN the built-in cache WHEN more ids load than generations are remembered SHOULD still store a load in flight")
    void GIVEN_builtIn_cache_WHEN_more_ids_load_than_generations_remembered_SHOULD_store_a_load_in_flight() {
        DataLoaderCaches.CaffeineStore store = new DataLoaderCaches.CaffeineStore(
                "Author",
                Caffeine.newBuilder().build(),
                null,
                Ticker.systemTicker(),
                null,
                DataLoaderCaches.errors("Author", null),
                new GenerationClock(),
                4);
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, store);
        Sinks.One<Map<String, Map<String, Object>>> slow = Sinks.one();
        backend.next.set(slow.asMono());
        var inFlight = loader.loadMapped(List.of("z1"), MD).toFuture();
        List<String> burst = new ArrayList<>();
        for (int i = 0; i < 10; i++) burst.add("b" + i);

        loader.loadMapped(burst, MD).block();
        store.cleanUpGenerations();
        slow.tryEmitValue(Map.of("z1", Map.of("id", "z1", "name", "v1-z1")));
        inFlight.join();

        // loads are not remembered as writes: the burst forgot none, so no fence stops z1's store
        loader.loadMapped(List.of("z1", "b0", "b9"), MD).block();
        assertThat(backend.calls).hasSize(2);
    }

    /** {@code f14.Author}: an int64, an enum and a Timestamp, the fields ProtoJson maps differently. */
    private static Descriptors.Descriptor authorDescriptor() throws Exception {
        DescriptorProtos.FileDescriptorProto proto = DescriptorProtos.FileDescriptorProto.newBuilder()
                .setName("f14.proto")
                .setPackage("f14")
                .setSyntax("proto3")
                .addDependency("google/protobuf/timestamp.proto")
                .addEnumType(DescriptorProtos.EnumDescriptorProto.newBuilder()
                        .setName("Level")
                        .addValue(DescriptorProtos.EnumValueDescriptorProto.newBuilder()
                                .setName("LEVEL_UNSPECIFIED")
                                .setNumber(0))
                        .addValue(DescriptorProtos.EnumValueDescriptorProto.newBuilder()
                                .setName("HIGH")
                                .setNumber(1)))
                .addMessageType(DescriptorProtos.DescriptorProto.newBuilder()
                        .setName("Author")
                        .addField(field("id", 1, DescriptorProtos.FieldDescriptorProto.Type.TYPE_STRING, null))
                        .addField(field("followers", 2, DescriptorProtos.FieldDescriptorProto.Type.TYPE_INT64, null))
                        .addField(field("level", 3, DescriptorProtos.FieldDescriptorProto.Type.TYPE_ENUM, ".f14.Level"))
                        .addField(field(
                                "born",
                                4,
                                DescriptorProtos.FieldDescriptorProto.Type.TYPE_MESSAGE,
                                ".google.protobuf.Timestamp")))
                .build();
        return Descriptors.FileDescriptor.buildFrom(
                        proto, new Descriptors.FileDescriptor[] {TimestampProto.getDescriptor()})
                .findMessageTypeByName("Author");
    }

    private static DescriptorProtos.FieldDescriptorProto field(
            String name, int number, DescriptorProtos.FieldDescriptorProto.Type type, String typeName) {
        DescriptorProtos.FieldDescriptorProto.Builder field = DescriptorProtos.FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(DescriptorProtos.FieldDescriptorProto.Label.LABEL_OPTIONAL);
        if (typeName != null) field.setTypeName(typeName);
        return field.build();
    }

    @Test
    @DisplayName(
            "GIVEN a protobuf entity with a generated sub-message WHEN put SHOULD cache it as the gRPC loader maps it")
    void GIVEN_a_protobuf_entity_WHEN_put_SHOULD_cache_it_as_the_grpc_loader_maps_it() throws Exception {
        Descriptors.Descriptor author = authorDescriptor();
        DynamicMessage message = DynamicMessage.newBuilder(author)
                .setField(author.findFieldByName("id"), "a1")
                .setField(author.findFieldByName("followers"), 9_007_199_254_740_993L)
                .setField(
                        author.findFieldByName("level"),
                        author.getFile().findEnumTypeByName("Level").findValueByName("HIGH"))
                .setField(
                        author.findFieldByName("born"),
                        Timestamp.newBuilder().setSeconds(1_700_000_000L).build())
                .build();
        // the loader maps what it decoded: a message dynamic all the way down
        DynamicMessage decoded = DynamicMessage.parseFrom(author, message.toByteString());
        Map<String, Object> loaderMapping = ProtoMapConverter.dynamicToMap(decoded);
        DataLoaderCaches caches = new DataLoaderCaches(config(CacheProvider.SHIGUCHI, Duration.ofMinutes(5), null));
        Backend backend = new Backend();
        CachingBatchLoader loader = new CachingBatchLoader(backend, caches.store("Author"));

        assertThat(caches.put("Author", "a1", message)).isTrue();
        Map<String, Object> cached =
                loader.loadMapped(List.of("a1"), MD).block().get("a1");

        assertThat(backend.calls).isEmpty();
        assertThat(cached).isEqualTo(loaderMapping);
        Int64Value generated = Int64Value.of(9_007_199_254_740_993L);
        assertThat(DataLoaderCaches.toMap(generated))
                .as("a generated message maps as its dynamic copy")
                .isEqualTo(ProtoMapConverter.dynamicToMap(
                        DynamicMessage.parseFrom(Int64Value.getDescriptor(), generated.toByteString())));
    }

    // ============================================================ names memo and reloads

    private static DataLoaderConfig keyedByFullName() {
        DataLoaderConfig config = new DataLoaderConfig();
        DataLoaderConfig.TypeCache author = new DataLoaderConfig.TypeCache();
        author.setTtl(Duration.ofMinutes(5));
        author.setMaxSize(100);
        config.getCache().put("acme.Author", author);
        return config;
    }

    @Test
    @DisplayName("GIVEN type names WHEN called with many unknown type names SHOULD remember none of them")
    void given_typeNames_when_unknownNames_should_rememberNone() {
        DataLoaderCaches caches = new DataLoaderCaches(keyedByFullName());
        GraphQlTypeNames names = GraphQlTypeNames.ofPrefixed(Map.of("acme.Author", "Author"));
        caches.names(() -> names);

        for (int i = 0; i < 5_000; i++) {
            assertThat(caches.isCached("Unknown" + i)).isFalse();
        }
        assertThat(caches.rememberedNames()).isZero();

        assertThat(caches.isCached("acme.Author")).isTrue();
        assertThat(caches.isCached("Author")).isTrue();
        assertThat(caches.rememberedNames()).isEqualTo(2); // both spellings of the cached type
        assertThat(caches.openCaches()).isEqualTo(1);
    }

    @Test
    @DisplayName("GIVEN more cached spellings than the memo holds WHEN all are used SHOULD remember at most the cap")
    void given_manyCachedTypes_when_used_should_capMemo() {
        DataLoaderConfig config = new DataLoaderConfig();
        int types = DataLoaderCaches.MAX_REMEMBERED_NAMES + 100;
        for (int i = 0; i < types; i++) {
            DataLoaderConfig.TypeCache c = new DataLoaderConfig.TypeCache();
            c.setMaxSize(10);
            config.getCache().put("T" + i, c);
        }
        DataLoaderCaches caches = new DataLoaderCaches(config);
        caches.names(() -> GraphQlTypeNames.IDENTITY);

        for (int i = 0; i < types; i++) {
            assertThat(caches.isCached("T" + i)).isTrue();
        }

        assertThat(caches.rememberedNames()).isEqualTo(DataLoaderCaches.MAX_REMEMBERED_NAMES);
        assertThat(caches.isCached("T" + (types - 1)))
                .as("past the cap still resolves")
                .isTrue();
    }

    @Test
    @DisplayName("GIVEN a cached type renamed by a reload WHEN the old name is released SHOULD drop its entries and"
            + " meters and serve the new name from a fresh cache")
    void given_renamedType_when_retained_should_releaseOldCache() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        DataLoaderCaches caches = new DataLoaderCaches(keyedByFullName(), null, meters, null, Ticker.systemTicker());
        AtomicReference<GraphQlTypeNames> names =
                new AtomicReference<>(GraphQlTypeNames.ofPrefixed(Map.of("acme.Author", "Author")));
        caches.names(names::get);
        assertThat(caches.put("acme.Author", "a1", Map.of("id", "a1"))).isTrue();
        DataLoaderCaches.Store old = caches.store("Author");
        assertThat(meters.find("cache.size").tag("cache", "shiguchi-Author").meters())
                .isNotEmpty();

        names.set(GraphQlTypeNames.ofPrefixed(Map.of("acme.Author", "Writer")));
        assertThat(caches.retain(Set.of("Writer"))).containsExactly("Author");

        assertThat(old.lookup(List.of("a1")).block())
                .as("the released cache holds nothing")
                .isEmpty();
        assertThat(meters.getMeters())
                .noneMatch(m -> "shiguchi-Author".equals(m.getId().getTag("cache")));
        assertThat(caches.openCaches()).isZero();
        DataLoaderCaches.Store renamed = caches.store("acme.Author");
        assertThat(renamed).isNotNull().isNotSameAs(old);
        assertThat(renamed.lookup(List.of("a1")).block()).isEmpty();
        assertThat(caches.retain(Set.of("Writer")))
                .as("a type still in the schema is kept")
                .isEmpty();
        assertThat(caches.store("Writer")).isSameAs(renamed);
    }

    @Test
    @DisplayName("GIVEN the SPRING provider and a manager without the type's cache WHEN opened SHOULD fail, and"
            + " store() SHOULD serve the type uncached")
    void given_springManagerWithoutTypeCache_when_opened_should_failButStoreServesUncached() {
        DataLoaderCaches caches = new DataLoaderCaches(
                config(CacheProvider.SPRING, Duration.ofMinutes(5), null),
                new ConcurrentMapCacheManager("other"),
                null,
                null,
                null);

        assertThatThrownBy(() -> caches.open("Author"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("shiguchi-Author");
        assertThat(caches.store("Author")).isNull();
        assertThat(caches.put("Author", "a1", Map.of("id", "a1"))).isFalse();
    }
}
