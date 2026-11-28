package dev.appiaworks.shiguchi.graphql;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.google.protobuf.Message;
import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.config.CacheProvider;
import dev.appiaworks.shiguchi.config.DataLoaderConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.CacheManager;

/**
 * The cross-request entity caches of the batch loaders ({@code shiguchi.graphql.data-loader.cache.<Type>}),
 * one per listed type, shared by GraphQL requests, Federation and {@link Enricher} plans.
 *
 * <p>Write to them when you learn of a change before their TTL would: {@link #put} an entity you
 * received (from a change stream, say) and the next load of that id is served it without a backend
 * call; {@link #evict} an id and the next load fetches it again. Entities are kept in the loader's
 * shape: a map keyed by the fields' JSON names, as {@link ProtoJson} writes a message. Every method is
 * a no-op returning {@code false} for a type without a cache entry.
 *
 * <p>With {@code cache-provider: SHIGUCHI} (the default) each type is an in-memory Caffeine cache
 * sized by its {@code ttl}/{@code max-size}, with optional background refresh ({@code refresh-after}).
 * With {@code SPRING} each type is the cache {@code shiguchi-<Type>} of the application's
 * {@link CacheManager} (the one named by {@code cache-manager}, else the primary one), and the
 * per-type sizes, TTLs and refresh do not apply. The caches outlive schema reloads.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public class DataLoaderCaches {

    private static final Logger log = LoggerFactory.getLogger(DataLoaderCaches.class);

    /** Prefix of a type's cache name, in metrics and in the Spring {@code CacheManager}. */
    public static final String CACHE_NAME_PREFIX = "shiguchi-";

    static final String REFRESH_METRIC = "shiguchi.graphql.dataloader.cache.refresh";

    private final DataLoaderConfig config;
    private final CacheManager cacheManager;
    private final MeterRegistry meters;
    private final Consumer<org.springframework.cache.Cache> springMetrics;
    private final Ticker ticker;
    private final Map<String, Store> stores = new ConcurrentHashMap<>();

    /** Built-in caches only, no metrics: for use outside a Spring context. */
    public DataLoaderCaches(DataLoaderConfig config) {
        this(config, null, null, null, Ticker.systemTicker());
    }

    /**
     * @param cacheManager the manager the {@code SPRING} provider uses; required with it, ignored otherwise
     * @param meters where cache and refresh metrics go; null = none
     * @param springMetrics binds a Spring cache's metrics (Boot's {@code CacheMetricsRegistrar}); null = none
     */
    DataLoaderCaches(
            DataLoaderConfig config,
            CacheManager cacheManager,
            MeterRegistry meters,
            Consumer<org.springframework.cache.Cache> springMetrics,
            Ticker ticker) {
        this.config = Objects.requireNonNull(config, "config");
        this.cacheManager = cacheManager;
        this.meters = meters;
        this.springMetrics = springMetrics;
        this.ticker = ticker == null ? Ticker.systemTicker() : ticker;
        validate();
    }

    private boolean spring() {
        return config.getCacheProvider() == CacheProvider.SPRING;
    }

    private void validate() {
        if (spring() && cacheManager == null) {
            throw new IllegalStateException("shiguchi.graphql.data-loader.cache-provider is SPRING but no CacheManager"
                    + " bean is available: enable caching (@EnableCaching with spring.cache.type) or declare one");
        }
        config.getCache().forEach((type, c) -> {
            Duration refresh = c.getRefreshAfter();
            if (refresh == null) return;
            if (spring()) {
                log.warn(
                        "shiguchi.graphql.data-loader.cache.{}.refresh-after is ignored: the SPRING cache provider"
                                + " does not refresh entries",
                        type);
            } else if (refresh.isNegative() || refresh.isZero() || refresh.compareTo(c.getTtl()) >= 0) {
                throw new IllegalStateException("shiguchi.graphql.data-loader.cache." + type + ".refresh-after ("
                        + refresh + ") must be positive and shorter than its ttl (" + c.getTtl() + ")");
            }
        });
    }

    /** Whether {@code type} has a cache entry, so the other methods act on it. */
    public boolean isCached(String type) {
        return store(type) != null;
    }

    /** Caches {@code entity}, a map keyed by JSON field names, as {@code type}'s entity {@code id}. */
    public boolean put(String type, String id, Map<String, Object> entity) {
        Store store = store(type);
        if (store == null) return false;
        store.put(Objects.requireNonNull(id, "id"), Objects.requireNonNull(entity, "entity"));
        return true;
    }

    /** Caches a protobuf message, as the loader would have mapped it, as {@code type}'s entity {@code id}. */
    public boolean put(String type, String id, Message entity) {
        Objects.requireNonNull(entity, "entity");
        return put(type, id, ProtoJson.defaults().toMap(entity));
    }

    /** Drops {@code type}'s entity {@code id}: its next load calls the backend. */
    public boolean evict(String type, String id) {
        Store store = store(type);
        if (store == null) return false;
        store.evict(Objects.requireNonNull(id, "id"));
        return true;
    }

    /** Drops every cached entity of {@code type}. */
    public boolean evictAll(String type) {
        Store store = store(type);
        if (store == null) return false;
        store.clear();
        return true;
    }

    /** {@code type}'s cache, created on first use and kept across schema reloads; null when it has none. */
    Store store(String type) {
        if (type == null) return null;
        DataLoaderConfig.TypeCache c = config.getCache().get(type);
        if (c == null) return null;
        return stores.computeIfAbsent(type, t -> spring() ? springStore(t) : caffeineStore(t, c));
    }

    private Store springStore(String type) {
        org.springframework.cache.Cache cache = cacheManager.getCache(CACHE_NAME_PREFIX + type);
        if (cache == null) {
            throw new IllegalStateException("The CacheManager has no cache " + CACHE_NAME_PREFIX + type
                    + " (shiguchi.graphql.data-loader.cache." + type + "); list it in spring.cache.cache-names"
                    + " or let the manager create caches on demand");
        }
        if (springMetrics != null) springMetrics.accept(cache);
        return new SpringStore(cache);
    }

    private Store caffeineStore(String type, DataLoaderConfig.TypeCache c) {
        Caffeine<Object, Object> builder = Caffeine.newBuilder()
                .maximumSize(c.getMaxSize())
                .expireAfterWrite(c.getTtl())
                .ticker(ticker);
        if (meters != null) builder.recordStats();
        Cache<String, Entry> cache = builder.build();
        if (meters != null) CaffeineCacheMetrics.monitor(meters, cache, CACHE_NAME_PREFIX + type);
        return new CaffeineStore(type, cache, c.getRefreshAfter(), ticker, meters);
    }

    /** A standalone built-in cache (no metrics), for a {@link CachingBatchLoader} built by hand. */
    static Store standalone(DataLoaderConfig.TypeCache c, Ticker ticker) {
        Cache<String, Entry> cache = Caffeine.newBuilder()
                .maximumSize(c.getMaxSize())
                .expireAfterWrite(c.getTtl())
                .ticker(ticker)
                .build();
        return new CaffeineStore("", cache, c.getRefreshAfter(), ticker, null);
    }

    /** A cached entity; {@code stale} when it is old enough to be refreshed. */
    record Hit(Map<String, Object> entity, boolean stale) {}

    /** One type's cache. */
    abstract static class Store {
        abstract Hit get(String id);

        abstract void put(String id, Map<String, Object> entity);

        abstract void evict(String id);

        abstract void clear();

        void putAll(Map<String, Map<String, Object>> entities) {
            entities.forEach(this::put);
        }

        /** The ids of {@code stale} not already being refreshed, now marked as being refreshed. */
        List<String> claimRefresh(Collection<String> stale) {
            return List.of();
        }

        void refreshed(Collection<String> ids, int succeeded, int failed) {}
    }

    private record Entry(Map<String, Object> entity, long loadedAt) {}

    private static final class CaffeineStore extends Store {
        private final Cache<String, Entry> cache;
        private final long refreshAfterNanos; // 0 = never
        private final Ticker ticker;
        private final Set<String> refreshing = ConcurrentHashMap.newKeySet();
        private final Counter success;
        private final Counter failure;

        CaffeineStore(
                String type, Cache<String, Entry> cache, Duration refreshAfter, Ticker ticker, MeterRegistry meters) {
            this.cache = cache;
            this.refreshAfterNanos = refreshAfter == null ? 0 : refreshAfter.toNanos();
            this.ticker = ticker;
            this.success = meters == null || refreshAfter == null ? null : counter(meters, type, "success");
            this.failure = meters == null || refreshAfter == null ? null : counter(meters, type, "failure");
        }

        private static Counter counter(MeterRegistry meters, String type, String outcome) {
            return Counter.builder(REFRESH_METRIC)
                    .description("Background reloads of stale cached entities, per entity")
                    .tag("type", type)
                    .tag("outcome", outcome)
                    .register(meters);
        }

        @Override
        Hit get(String id) {
            Entry e = cache.getIfPresent(id);
            if (e == null) return null;
            boolean stale = refreshAfterNanos > 0 && ticker.read() - e.loadedAt() >= refreshAfterNanos;
            return new Hit(e.entity(), stale);
        }

        @Override
        void put(String id, Map<String, Object> entity) {
            cache.put(id, new Entry(entity, ticker.read()));
        }

        @Override
        void evict(String id) {
            cache.invalidate(id);
        }

        @Override
        void clear() {
            cache.invalidateAll();
        }

        @Override
        List<String> claimRefresh(Collection<String> stale) {
            List<String> claimed = new ArrayList<>(stale.size());
            for (String id : stale) {
                if (refreshing.add(id)) claimed.add(id);
            }
            return claimed;
        }

        @Override
        void refreshed(Collection<String> ids, int succeeded, int failed) {
            refreshing.removeAll(ids);
            if (success != null && succeeded > 0) success.increment(succeeded);
            if (failure != null && failed > 0) failure.increment(failed);
        }
    }

    /** A Spring cache: values are copied into plain {@link LinkedHashMap}s and lists, so they serialize. */
    private static final class SpringStore extends Store {
        private final org.springframework.cache.Cache cache;

        SpringStore(org.springframework.cache.Cache cache) {
            this.cache = cache;
        }

        @Override
        @SuppressWarnings("unchecked")
        Hit get(String id) {
            org.springframework.cache.Cache.ValueWrapper w = cache.get(id);
            return w != null && w.get() instanceof Map<?, ?> m ? new Hit((Map<String, Object>) m, false) : null;
        }

        @Override
        void put(String id, Map<String, Object> entity) {
            cache.put(id, serializable(entity));
        }

        @Override
        void evict(String id) {
            cache.evict(id);
        }

        @Override
        void clear() {
            cache.clear();
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> serializable(Map<String, Object> map) {
        Map<String, Object> copy = new LinkedHashMap<>(map.size() * 4 / 3 + 1);
        map.forEach((k, v) -> copy.put(k, serializableValue(v)));
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static Object serializableValue(Object v) {
        if (v instanceof Map<?, ?> m) return serializable((Map<String, Object>) m);
        if (v instanceof List<?> l) {
            List<Object> copy = new ArrayList<>(l.size());
            for (Object o : l) copy.add(serializableValue(o));
            return copy;
        }
        return v;
    }
}
