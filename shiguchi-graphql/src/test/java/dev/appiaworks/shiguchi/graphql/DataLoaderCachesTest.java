package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.benmanes.caffeine.cache.Ticker;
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
        assertThat(manager.getCache("shiguchi-Author").get("a1")).isNotNull();
        assertThat(manager.getCache("shiguchi-Author").get("missing-1")).isNull(); // not-found is not cached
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
                    assertThat(named.getCache("shiguchi-Author").get("a1")).isNotNull();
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
        // SPRING: warned and ignored, not rejected
        new DataLoaderCaches(
                config(CacheProvider.SPRING, Duration.ofMinutes(1), Duration.ofMinutes(5)),
                new ConcurrentMapCacheManager(),
                null,
                null,
                null);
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
}
