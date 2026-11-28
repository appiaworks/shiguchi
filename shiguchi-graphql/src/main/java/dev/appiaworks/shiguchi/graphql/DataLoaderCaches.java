package dev.appiaworks.shiguchi.graphql;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.google.protobuf.Message;
import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.cache.store.GenerationClock;
import dev.appiaworks.shiguchi.cache.store.StoreErrors;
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
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.CacheManager;
import reactor.core.publisher.Mono;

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
    private final GenerationClock clock = new GenerationClock();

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
        return new SpringStore(cache, errors(CACHE_NAME_PREFIX + type, meters), clock);
    }

    private Store caffeineStore(String type, DataLoaderConfig.TypeCache c) {
        Caffeine<Object, Object> builder = Caffeine.newBuilder()
                .maximumSize(c.getMaxSize())
                .expireAfterWrite(c.getTtl())
                .ticker(ticker);
        if (meters != null) builder.recordStats();
        Cache<String, Entry> cache = builder.build();
        if (meters != null) CaffeineCacheMetrics.monitor(meters, cache, CACHE_NAME_PREFIX + type);
        return new CaffeineStore(
                type,
                cache,
                c.getRefreshAfter(),
                ticker,
                meters,
                errors(CACHE_NAME_PREFIX + type, meters),
                clock,
                generationsFor(c));
    }

    /** A standalone built-in cache (no metrics), for a {@link CachingBatchLoader} built by hand. */
    static Store standalone(DataLoaderConfig.TypeCache c, Ticker ticker) {
        Cache<String, Entry> cache = Caffeine.newBuilder()
                .maximumSize(c.getMaxSize())
                .expireAfterWrite(c.getTtl())
                .ticker(ticker)
                .build();
        return new CaffeineStore(
                "",
                cache,
                c.getRefreshAfter(),
                ticker,
                null,
                errors("", null),
                new GenerationClock(),
                generationsFor(c));
    }

    /** How many ids' write generations are remembered: forgetting one raises the type's fence. */
    static int generationsFor(DataLoaderConfig.TypeCache c) {
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1024L, 2L * c.getMaxSize()));
    }

    /** Store errors of one cache, as {@code shiguchi.cache.store.errors{cache,op}} when there is a registry. */
    static StoreErrors errors(String cacheName, MeterRegistry meters) {
        if (meters == null) return new StoreErrors(cacheName, null);
        Map<String, Counter> counters = new ConcurrentHashMap<>();
        return new StoreErrors(
                cacheName,
                (cache, op) -> counters.computeIfAbsent(
                                op,
                                o -> Counter.builder(StoreErrors.METRIC)
                                        .description(
                                                "Cache store operations that failed and were served without the cache")
                                        .tag("cache", cache)
                                        .tag("op", o)
                                        .register(meters))
                        .increment());
    }

    /** A cached entity; {@code stale} when it is old enough to be refreshed. */
    record Hit(Map<String, Object> entity, boolean stale) {}

    /**
     * One type's cache.
     *
     * <p>Writes carry a generation from the instance's {@link GenerationClock}. A load takes one
     * before it calls the backend ({@link #generation}) and its result is stored only when no
     * {@link #put}, {@link #evict} or {@link #clear} since then touched the id, so an older backend
     * answer never overwrites a newer write. A store error is never a request error: reads become
     * misses, writes no-ops, both counted on {@link #errors()}.
     */
    abstract static class Store {
        private final StoreErrors errors;
        private final GenerationClock clock;

        Store(StoreErrors errors, GenerationClock clock) {
            this.errors = errors;
            this.clock = clock;
        }

        /** The cached entities among {@code ids}; may fail, which {@link #lookup} turns into misses. */
        abstract Mono<Map<String, Hit>> getAll(List<String> ids);

        /** Stores what a load that started at generation {@code g0} returned, id by id, unless a newer write won. */
        abstract void putLoaded(Map<String, Map<String, Object>> entities, long g0);

        /** An explicit write: newer than every load in flight. */
        abstract void put(String id, Map<String, Object> entity);

        /** An explicit evict: loads in flight do not bring the id back. */
        abstract void evict(String id);

        /** Drops every entity; loads in flight do not bring any back. */
        abstract void clear();

        /** Evicts the ids the backend no longer has, unless a write newer than {@code g0} touched them. */
        abstract void evictGone(Collection<String> ids, long g0);

        /** A new write generation: what a load takes before it calls the backend. */
        final long generation() {
            return clock.next();
        }

        final StoreErrors errors() {
            return errors;
        }

        /** {@link #getAll}, with any failure turned into all misses. */
        final Mono<Map<String, Hit>> lookup(List<String> ids) {
            Mono<Map<String, Hit>> found;
            try {
                found = getAll(ids);
            } catch (RuntimeException e) {
                errors.record("get", e);
                return Mono.just(Map.of());
            }
            return found.onErrorResume(e -> {
                errors.record("get", e);
                return Mono.just(Map.of());
            });
        }

        /** {@link #putLoaded}, with a failure counted and dropped. */
        final void storeLoaded(Map<String, Map<String, Object>> entities, long g0) {
            if (entities.isEmpty()) return;
            try {
                putLoaded(entities, g0);
            } catch (RuntimeException e) {
                errors.record("put", e);
            }
        }

        /** {@link #evictGone}, with a failure counted and dropped. */
        final void dropGone(Collection<String> ids, long g0) {
            if (ids.isEmpty()) return;
            try {
                evictGone(ids, g0);
            } catch (RuntimeException e) {
                errors.record("put", e);
            }
        }

        /** The ids of {@code stale} not already being refreshed, now marked as being refreshed. */
        List<String> claimRefresh(Collection<String> stale) {
            return List.of();
        }

        /** A refresh of {@code ids} ended: so many reloaded, failed, and no longer found. */
        void refreshed(Collection<String> ids, int succeeded, int failed, int notFound) {}
    }

    /** A built-in entry; {@code generation} is the write that stored it. */
    record Entry(Map<String, Object> entity, long loadedAt, long generation) {}

    /** The built-in Caffeine cache: every generation check is atomic, inside {@code asMap().compute}. */
    static class CaffeineStore extends Store {
        private final Cache<String, Entry> cache;
        private final long refreshAfterNanos; // 0 = never
        private final Ticker ticker;
        private final Set<String> refreshing = ConcurrentHashMap.newKeySet();
        private final Counter success;
        private final Counter failure;
        private final Counter notFound;
        /** id -> generation of its last write; bounded, and forgetting an id raises {@link #fence}. */
        private final Cache<String, Long> generations;
        /** No load that started at or before this generation stores anything. */
        private final AtomicLong fence = new AtomicLong();

        CaffeineStore(
                String type,
                Cache<String, Entry> cache,
                Duration refreshAfter,
                Ticker ticker,
                MeterRegistry meters,
                StoreErrors errors,
                GenerationClock clock,
                int maxGenerations) {
            super(errors, clock);
            this.cache = cache;
            this.refreshAfterNanos = refreshAfter == null ? 0 : refreshAfter.toNanos();
            this.ticker = ticker;
            this.success = meters == null || refreshAfter == null ? null : counter(meters, type, "success");
            this.failure = meters == null || refreshAfter == null ? null : counter(meters, type, "failure");
            this.notFound = meters == null || refreshAfter == null ? null : counter(meters, type, "not_found");
            this.generations = Caffeine.newBuilder()
                    .maximumSize(maxGenerations)
                    .executor(Runnable::run)
                    .<String, Long>evictionListener((id, generation, cause) -> {
                        if (generation != null) fence.accumulateAndGet(generation, Math::max);
                    })
                    .build();
        }

        private static Counter counter(MeterRegistry meters, String type, String outcome) {
            return Counter.builder(REFRESH_METRIC)
                    .description("Background reloads of stale cached entities, per entity")
                    .tag("type", type)
                    .tag("outcome", outcome)
                    .register(meters);
        }

        /** Test seam: forgets remembered generations now rather than on the next write. */
        void cleanUpGenerations() {
            generations.cleanUp();
        }

        @Override
        Mono<Map<String, Hit>> getAll(List<String> ids) {
            Map<String, Hit> found = new LinkedHashMap<>();
            long now = ticker.read();
            for (String id : ids) {
                Entry e = cache.getIfPresent(id);
                if (e == null) continue;
                boolean stale = refreshAfterNanos > 0 && now - e.loadedAt() >= refreshAfterNanos;
                found.put(id, new Hit(e.entity(), stale));
            }
            return Mono.just(found);
        }

        /** Whether a write newer than {@code g0} touched {@code id}; called inside the id's compute. */
        private boolean newerThan(String id, Entry current, long g0) {
            if (current != null && current.generation() >= g0) return true;
            Long last = generations.getIfPresent(id);
            return (last != null && last >= g0) || fence.get() >= g0;
        }

        @Override
        void putLoaded(Map<String, Map<String, Object>> entities, long g0) {
            long now = ticker.read();
            entities.forEach((id, entity) -> cache.asMap().compute(id, (k, current) -> {
                if (newerThan(k, current, g0)) return current;
                generations.put(k, g0);
                return new Entry(entity, now, g0);
            }));
        }

        @Override
        void put(String id, Map<String, Object> entity) {
            cache.asMap().compute(id, (k, current) -> {
                long g = generation();
                generations.put(k, g);
                return new Entry(entity, ticker.read(), g);
            });
        }

        @Override
        void evict(String id) {
            cache.asMap().compute(id, (k, current) -> {
                // recorded before the entry goes: a load in flight sees it and stores nothing
                generations.put(k, generation());
                return null;
            });
        }

        @Override
        void clear() {
            fence.accumulateAndGet(generation(), Math::max);
            cache.invalidateAll();
        }

        @Override
        void evictGone(Collection<String> ids, long g0) {
            for (String id : ids) {
                cache.asMap().compute(id, (k, current) -> {
                    if (newerThan(k, current, g0)) return current;
                    generations.put(k, generation());
                    return null;
                });
            }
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
        void refreshed(Collection<String> ids, int succeeded, int failed, int gone) {
            refreshing.removeAll(ids);
            if (success != null && succeeded > 0) success.increment(succeeded);
            if (failure != null && failed > 0) failure.increment(failed);
            if (notFound != null && gone > 0) notFound.increment(gone);
        }
    }

    /** A Spring cache: values are copied into plain {@link LinkedHashMap}s and lists, so they serialize. */
    private static final class SpringStore extends Store {
        private final org.springframework.cache.Cache cache;

        SpringStore(org.springframework.cache.Cache cache, StoreErrors errors, GenerationClock clock) {
            super(errors, clock);
            this.cache = cache;
        }

        @Override
        @SuppressWarnings("unchecked")
        Mono<Map<String, Hit>> getAll(List<String> ids) {
            Map<String, Hit> found = new LinkedHashMap<>();
            for (String id : ids) {
                org.springframework.cache.Cache.ValueWrapper w = cache.get(id);
                if (w != null && w.get() instanceof Map<?, ?> m) found.put(id, new Hit((Map<String, Object>) m, false));
            }
            return Mono.just(found);
        }

        @Override
        void putLoaded(Map<String, Map<String, Object>> entities, long g0) {
            entities.forEach(this::put);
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

        @Override
        void evictGone(Collection<String> ids, long g0) {
            ids.forEach(cache::evict);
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
