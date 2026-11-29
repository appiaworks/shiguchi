package dev.appiaworks.shiguchi.graphql;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Message;
import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.protobuf.extras.serde.ProtoMapConverter;
import dev.appiaworks.shiguchi.cache.store.CacheManagers;
import dev.appiaworks.shiguchi.cache.store.Envelope;
import dev.appiaworks.shiguchi.cache.store.GenerationClock;
import dev.appiaworks.shiguchi.cache.store.SpringCacheStore;
import dev.appiaworks.shiguchi.cache.store.StoreErrors;
import dev.appiaworks.shiguchi.cache.store.TaggedValueCodec;
import dev.appiaworks.shiguchi.config.CacheProvider;
import dev.appiaworks.shiguchi.config.DataLoaderConfig;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.CacheManager;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * The cross-request entity caches of the batch loaders ({@code shiguchi.graphql.data-loader.cache.<Type>}),
 * one per listed type, shared by GraphQL requests, Federation and {@link Enricher} plans.
 *
 * <p>Write to them when you learn of a change before their TTL would: {@link #put} an entity you
 * received (from a change stream, say) and the next load of that id is served it without a backend
 * call; {@link #evict} an id and the next load fetches it again. Entities are kept in the loader's
 * shape: a map keyed by the fields' JSON names, as {@link ProtoJson} writes a message. Every method is
 * a no-op returning {@code false} for a type without a cache entry. A type may be given, and its
 * {@code cache.<Type>} entry keyed, by its GraphQL name, its proto full name or a simple proto name
 * only one type carries: they all reach the same cache. The {@code *Async} variants
 * complete once the write is handed to the cache, with {@code false} when it was not (a value the
 * remote store cannot encode, a full write queue).
 *
 * <p>With {@code cache-provider: SHIGUCHI} (the default) each type is an in-memory Caffeine cache
 * sized by its {@code ttl}/{@code max-size}, with optional background refresh ({@code refresh-after}).
 * With {@code SPRING} each type is the cache {@code shiguchi-<Type>} ({@code <Type>} its GraphQL name) of the application's
 * {@link CacheManager} (the one named by {@code cache-manager}, else the primary one), shared by every
 * instance with the same {@code spring.application.name}: {@code ttl} and {@code refresh-after} apply
 * as on the built-in cache, {@code max-size} is the remote cache's business. Keys are hashed, values
 * are written in an envelope that carries their lifetimes and the write's generation, an evict leaves
 * a short-lived tombstone so a load in flight on another instance does not bring the entity back, and
 * {@link #evictAll} moves the type to a new epoch instead of clearing the remote cache. A type's
 * cache outlives schema reloads while the type is still in the schema; once every service has loaded,
 * a reload releases the caches of the types gone from it (a renamed type's old name): the built-in
 * cache's entries and metrics are dropped, and a {@code SPRING} type's remote entries expire on their
 * TTL. A {@code SPRING} type whose cache the {@link CacheManager} does not have fails startup (a type
 * that a later service brings is logged as an error and served without a cache).
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public class DataLoaderCaches {

    /** Prefix of a type's cache name, in metrics and in the Spring {@code CacheManager}. */
    public static final String CACHE_NAME_PREFIX = "shiguchi-";

    private static final Logger log = LoggerFactory.getLogger(DataLoaderCaches.class);

    /** How many spellings of type names are remembered; past it, a spelling is resolved on each call. */
    static final int MAX_REMEMBERED_NAMES = 1024;

    static final String REFRESH_METRIC = "shiguchi.graphql.dataloader.cache.refresh";

    private final DataLoaderConfig config;
    private final CacheManager cacheManager;
    private final MeterRegistry meters;
    private final Consumer<org.springframework.cache.Cache> springMetrics;
    private final Ticker ticker;
    private final String namespace;
    private final LongSupplier wallClock;
    private final Map<String, Store> stores = new ConcurrentHashMap<>();
    private final GenerationClock clock;
    /** type -> the shape its loader maps entities in, for the SPRING entries; null = the default. */
    private volatile Function<String, String> shapes = type -> null;
    /** The type names of the loaders, so a type may be given by any of its spellings; null = as written. */
    private volatile Supplier<GraphQlTypeNames> names = () -> null;
    /**
     * Type name as given -> the name its cache goes by, for the names in effect: only spellings of a
     * cached type, at most {@link #MAX_REMEMBERED_NAMES}, so a caller passing arbitrary names retains
     * none of them. Replaced, and so emptied, when the names change (a schema reload).
     */
    private volatile CacheNames cacheNames = new CacheNames(null);
    /** Types whose {@code SPRING} cache could not be opened, reported once each while serving. */
    private final Set<String> missingCaches = ConcurrentHashMap.newKeySet();

    private record CacheNames(GraphQlTypeNames names, Map<String, String> byGiven) {
        CacheNames(GraphQlTypeNames names) {
            this(names, new ConcurrentHashMap<>());
        }
    }

    /** Built-in caches only, no metrics: for use outside a Spring context. */
    public DataLoaderCaches(DataLoaderConfig config) {
        this(config, null, null, null, Ticker.systemTicker());
    }

    DataLoaderCaches(
            DataLoaderConfig config,
            CacheManager cacheManager,
            MeterRegistry meters,
            Consumer<org.springframework.cache.Cache> springMetrics,
            Ticker ticker) {
        this(config, cacheManager, null, meters, springMetrics, ticker, System::currentTimeMillis);
    }

    /**
     * @param cacheManager the manager the {@code SPRING} provider uses; required with it, ignored otherwise
     * @param meters where cache and refresh metrics go; null = none
     * @param namespace the application's name, which scopes the {@code SPRING} entries; null = "default"
     * @param springMetrics binds a Spring cache's metrics (Boot's {@code CacheMetricsRegistrar}); null = none
     * @param wallClock wall-clock milliseconds: write generations and the {@code SPRING} entries' lifetimes
     */
    DataLoaderCaches(
            DataLoaderConfig config,
            CacheManager cacheManager,
            String namespace,
            MeterRegistry meters,
            Consumer<org.springframework.cache.Cache> springMetrics,
            Ticker ticker,
            LongSupplier wallClock) {
        this.config = Objects.requireNonNull(config, "config");
        this.cacheManager = cacheManager;
        this.namespace = namespace;
        this.meters = meters;
        this.springMetrics = springMetrics;
        this.ticker = ticker == null ? Ticker.systemTicker() : ticker;
        this.wallClock = wallClock == null ? System::currentTimeMillis : wallClock;
        this.clock = new GenerationClock(this.wallClock);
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
            if (refresh.isNegative() || refresh.isZero() || refresh.compareTo(c.getTtl()) >= 0) {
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
        return store.put(Objects.requireNonNull(id, "id"), Objects.requireNonNull(entity, "entity"));
    }

    /** Caches a protobuf message, as the loader would have mapped it, as {@code type}'s entity {@code id}. */
    public boolean put(String type, String id, Message entity) {
        return put(type, id, toMap(entity));
    }

    /** Drops {@code type}'s entity {@code id}: its next load calls the backend. */
    public boolean evict(String type, String id) {
        Store store = store(type);
        if (store == null) return false;
        return store.evict(Objects.requireNonNull(id, "id"));
    }

    /** Drops every cached entity of {@code type}. */
    public boolean evictAll(String type) {
        Store store = store(type);
        if (store == null) return false;
        store.clear();
        return true;
    }

    /** {@link #put(String, String, Map)}, completing once the write is handed to the cache. */
    public Mono<Boolean> putAsync(String type, String id, Map<String, Object> entity) {
        Store store = store(type);
        if (store == null) return Mono.just(false);
        return store.putAsync(Objects.requireNonNull(id, "id"), Objects.requireNonNull(entity, "entity"));
    }

    /** {@link #put(String, String, Message)}, completing once the write is handed to the cache. */
    public Mono<Boolean> putAsync(String type, String id, Message entity) {
        return putAsync(type, id, toMap(entity));
    }

    /**
     * {@code message} as the gRPC batch loader maps a response: the gateway's mapping, not
     * {@link ProtoJson#defaults()}, which differs for 64-bit integers, enums and well-known types.
     */
    static Map<String, Object> toMap(Message message) {
        Objects.requireNonNull(message, "entity");
        // always re-read, as the loader's messages are: dynamic all the way down, even when a
        // DynamicMessage was built with generated sub-messages
        return ProtoMapConverter.dynamicToMap(toDynamic(message));
    }

    private static DynamicMessage toDynamic(Message message) {
        try {
            return DynamicMessage.parseFrom(message.getDescriptorForType(), message.toByteString());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalArgumentException(
                    "Cannot read " + message.getDescriptorForType().getFullName(), e);
        }
    }

    /** {@link #evict}, completing once the evict is handed to the cache. */
    public Mono<Boolean> evictAsync(String type, String id) {
        Store store = store(type);
        if (store == null) return Mono.just(false);
        return store.evictAsync(Objects.requireNonNull(id, "id"));
    }

    /**
     * {@link #evictAll}, completing once it took effect on this instance; with {@code SPRING}, other
     * instances follow within a second.
     */
    public Mono<Boolean> evictAllAsync(String type) {
        Store store = store(type);
        if (store == null) return Mono.just(false);
        return store.clearAsync();
    }

    /** Names the shape each type's loader maps entities in; set by the loader pipeline. */
    void shapes(Function<String, String> resolver) {
        this.shapes = resolver == null ? type -> null : resolver;
    }

    /** Names the types as the loaders do, so any spelling of a type reaches its cache; set by the loader pipeline. */
    void names(Supplier<GraphQlTypeNames> names) {
        this.names = names == null ? () -> null : names;
    }

    /**
     * {@code type}'s cache, created on first use and kept across schema reloads while the type is in
     * the schema; null when it has none. The cache goes by the type's GraphQL name: {@code type} and
     * the {@code cache.<Type>} keys may be the GraphQL name, the proto full name or an unambiguous
     * simple name. A {@code SPRING} cache the manager lacks is reported once and served without a cache.
     */
    Store store(String type) {
        try {
            return open(type);
        } catch (IllegalStateException e) {
            if (missingCaches.add(type)) {
                log.error("Data loader cache of type {} is unavailable, served uncached: {}", type, e.getMessage());
            }
            return null;
        }
    }

    /**
     * {@link #store}, but failing when the cache cannot be opened (the {@code SPRING} manager has no
     * {@code shiguchi-<Type>} cache). The loader registration opens each cached type it registers.
     */
    Store open(String type) {
        if (type == null || config.getCache().isEmpty()) return null;
        GraphQlTypeNames current = names.get();
        String name = cacheName(type, current);
        Store existing = stores.get(name);
        if (existing != null) return existing;
        DataLoaderConfig.TypeCache c = GrpcBatchDataLoaderRegistrar.configFor(config.getCache(), name, current);
        if (c == null) return null;
        return stores.computeIfAbsent(name, t -> spring() ? springStore(t, c) : caffeineStore(t, c));
    }

    /** The name {@code type}'s cache goes by: its GraphQL (loader) name, or as written without names. */
    private String cacheName(String type, GraphQlTypeNames current) {
        if (current == null) return type;
        CacheNames known = cacheNames;
        if (known.names() != current) {
            known = new CacheNames(current);
            cacheNames = known;
        }
        String remembered = known.byGiven().get(type);
        if (remembered != null) return remembered;
        String name = GrpcBatchDataLoaderRegistrar.canonicalLoaderName(type, current);
        // only a cached type's spellings are remembered: an unknown name is resolved again next time
        if (known.byGiven().size() < MAX_REMEMBERED_NAMES
                && GrpcBatchDataLoaderRegistrar.configFor(config.getCache(), name, current) != null) {
            known.byGiven().putIfAbsent(type, name);
        }
        return name;
    }

    /**
     * Releases the caches of the types not in {@code types} (the loaders' types, after a reload): the
     * built-in cache's entries are dropped and each released cache's meters removed; remote entries
     * expire on their TTL. Returns the names of the released caches.
     */
    Set<String> retain(Collection<String> types) {
        if (stores.isEmpty()) return Set.of();
        GraphQlTypeNames current = names.get();
        Set<String> kept = new HashSet<>();
        for (String type : types) {
            kept.add(current == null ? type : GrpcBatchDataLoaderRegistrar.canonicalLoaderName(type, current));
        }
        Set<String> released = new LinkedHashSet<>();
        for (String name : List.copyOf(stores.keySet())) {
            if (kept.contains(name)) continue;
            Store store = stores.remove(name);
            if (store == null) continue;
            store.release();
            removeMeters(name);
            missingCaches.remove(name);
            released.add(name);
        }
        return released;
    }

    private void removeMeters(String type) {
        if (meters == null) return;
        String cache = CACHE_NAME_PREFIX + type;
        for (Meter meter : List.copyOf(meters.getMeters())) {
            Meter.Id id = meter.getId();
            boolean refresh = REFRESH_METRIC.equals(id.getName()) && type.equals(id.getTag("type"));
            if (refresh || cache.equals(id.getTag("cache"))) meters.remove(meter);
        }
    }

    /** How many caches are open, for tests. */
    int openCaches() {
        return stores.size();
    }

    /** How many spellings of type names are remembered, for tests. */
    int rememberedNames() {
        return cacheNames.byGiven().size();
    }

    private Store springStore(String type, DataLoaderConfig.TypeCache c) {
        org.springframework.cache.Cache cache = CacheManagers.cache(
                cacheManager, CACHE_NAME_PREFIX + type, "shiguchi.graphql.data-loader.cache." + type);
        if (springMetrics != null) springMetrics.accept(cache);
        StoreErrors errors = errors(CACHE_NAME_PREFIX + type, meters);
        // type epochs are lazy: an instance that only writes (a change stream) still writes under them
        SpringCacheStore<Object> remote = new SpringCacheStore<>(
                cache,
                namespace,
                TaggedValueCodec.INSTANCE,
                errors,
                wallClock,
                null,
                name -> name.startsWith(SpringStore.EPOCH_PREFIX));
        return new SpringStore(
                type, remote, c, tombstoneTtl(config), wallClock, meters, errors, clock, () -> shapes.apply(type));
    }

    /** How long an evict's tombstone lives: longer than any load that started before it can take. */
    static Duration tombstoneTtl(DataLoaderConfig config) {
        Duration twice = config.getTimeout() == null
                ? Duration.ZERO
                : config.getTimeout().multipliedBy(2);
        Duration floor = Duration.ofSeconds(30);
        return twice.compareTo(floor) > 0 ? twice : floor;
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
     * What a lookup found, and what the store needs back when the load's result is written: for the
     * {@code SPRING} provider the epochs current at the lookup, so a result is never written under an
     * epoch that moved while the backend answered. Null when the store has nothing to carry.
     */
    record Found(Map<String, Hit> hits, Object token) {}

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

        /** An explicit write: newer than every load in flight. False when it is known to be dropped. */
        abstract boolean put(String id, Map<String, Object> entity);

        /** An explicit evict: loads in flight do not bring the id back. False when it is known to be dropped. */
        abstract boolean evict(String id);

        /** Drops every entity; loads in flight do not bring any back. */
        abstract void clear();

        /** Evicts the ids the backend no longer has, unless a write newer than {@code g0} touched them. */
        abstract void evictGone(Collection<String> ids, long g0);

        /** {@link #getAll} plus the token the result's writes carry; the built-in cache carries none. */
        Mono<Found> find(List<String> ids) {
            return getAll(ids).map(hits -> new Found(hits, null));
        }

        /** {@link #putLoaded}, completing once the writes are handed to the cache. */
        Mono<Void> putLoaded(Map<String, Map<String, Object>> entities, long g0, Object token) {
            putLoaded(entities, g0);
            return Mono.empty();
        }

        /** {@link #evictGone}, completing once the evicts are handed to the cache. */
        Mono<Void> evictGone(Collection<String> ids, long g0, Object token) {
            evictGone(ids, g0);
            return Mono.empty();
        }

        /** {@link #put}, completing with whether the write was handed to the cache. */
        Mono<Boolean> putAsync(String id, Map<String, Object> entity) {
            return Mono.just(put(id, entity));
        }

        /** {@link #evict}, completing with whether the evict was handed to the cache. */
        Mono<Boolean> evictAsync(String id) {
            return Mono.just(evict(id));
        }

        /** {@link #clear}, completing once it took effect on this instance. */
        Mono<Boolean> clearAsync() {
            clear();
            return Mono.just(true);
        }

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

        /** {@link #find}, with any failure turned into all misses and no token. */
        final Mono<Found> lookupFound(List<String> ids) {
            Mono<Found> found;
            try {
                found = find(ids);
            } catch (RuntimeException e) {
                errors.record("get", e);
                return Mono.just(new Found(Map.of(), null));
            }
            return found.onErrorResume(e -> {
                errors.record("get", e);
                return Mono.just(new Found(Map.of(), null));
            });
        }

        /** {@link #putLoaded(Map, long, Object)}, with a failure counted and dropped. */
        final Mono<Void> storeLoaded(Map<String, Map<String, Object>> entities, long g0, Object token) {
            if (entities.isEmpty()) return Mono.empty();
            try {
                return putLoaded(entities, g0, token).onErrorResume(e -> {
                    errors.record("put", e);
                    return Mono.empty();
                });
            } catch (RuntimeException e) {
                errors.record("put", e);
                return Mono.empty();
            }
        }

        /** {@link #evictGone(Collection, long, Object)}, with a failure counted and dropped. */
        final Mono<Void> dropGone(Collection<String> ids, long g0, Object token) {
            if (ids.isEmpty()) return Mono.empty();
            try {
                return evictGone(ids, g0, token).onErrorResume(e -> {
                    errors.record("put", e);
                    return Mono.empty();
                });
            } catch (RuntimeException e) {
                errors.record("put", e);
                return Mono.empty();
            }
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

        /** The type left the schema: drop what this instance holds. Remote entries expire on their TTL. */
        void release() {}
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
            // a load is not remembered in generations: only explicit writes are, so a burst of loads
            // never forgets one and raises the fence (the entry's own generation orders older loads)
            entities.forEach((id, entity) -> cache.asMap().compute(id, (k, current) -> {
                if (newerThan(k, current, g0)) return current;
                return new Entry(entity, now, g0);
            }));
        }

        @Override
        boolean put(String id, Map<String, Object> entity) {
            cache.asMap().compute(id, (k, current) -> {
                long g = generation();
                generations.put(k, g);
                return new Entry(entity, ticker.read(), g);
            });
            return true;
        }

        @Override
        boolean evict(String id) {
            cache.asMap().compute(id, (k, current) -> {
                // recorded before the entry goes: a load in flight sees it and stores nothing
                generations.put(k, generation());
                return null;
            });
            return true;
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

        @Override
        void release() {
            clear();
            generations.invalidateAll();
            refreshing.clear();
        }
    }

    /**
     * A Spring cache shared by instances, through a {@link SpringCacheStore}: keys hashed, values in
     * envelopes. Within this instance the generation checks are those of the built-in cache, under one
     * lock; across instances a load's result is not written over a remote write whose generation is
     * newer than the load's, less a clock-skew allowance. Entities are copied into plain maps and lists.
     */
    static final class SpringStore extends Store {
        /**
         * The key prefix. The remote entries outlive schema reloads, so keys carry no schema
         * fingerprint: the entity's shape travels in the value ({@link #SHAPE}), and an evict reaches the
         * id whatever shape its entry was written in.
         */
        static final String FINGERPRINT = "dl";
        /** The shape an entry carries when the type's loader names none (beans, REST). */
        static final String DEFAULT_SHAPE = FINGERPRINT;
        /** Value fields: the shape the entity was mapped in, and the entity. */
        static final String SHAPE = "$shape";

        static final String ENTITY = "$entity";
        /** Prefix of a type's epoch name; lazy, so a write-only instance writes under it. */
        static final String EPOCH_PREFIX = "type:";
        /** How far apart two instances' clocks may be for a remote write to still count as newer. */
        static final long SKEW_MILLIS = 250;

        private final String type;
        private final SpringCacheStore<Object> remote;
        private final List<String> epochNames;
        private final long ttlMillis;
        private final long refreshMillis; // 0 = never
        private final long tombstoneMillis;
        private final LongSupplier wallClock;
        private final Set<String> refreshing = ConcurrentHashMap.newKeySet();
        private final Counter success;
        private final Counter failure;
        private final Counter notFound;
        private final Object lock = new Object();
        private final Supplier<String> shape;
        private final AtomicBoolean warmed = new AtomicBoolean();
        /** id -> generation of its last write on this instance; forgetting one raises {@link #fence}. */
        private final Cache<String, Long> generations;
        /** No load that started at or before this generation stores anything. */
        private final AtomicLong fence = new AtomicLong();

        SpringStore(
                String type,
                SpringCacheStore<Object> remote,
                DataLoaderConfig.TypeCache config,
                Duration tombstoneTtl,
                LongSupplier wallClock,
                MeterRegistry meters,
                StoreErrors errors,
                GenerationClock clock,
                Supplier<String> shape) {
            super(errors, clock);
            this.type = type;
            this.remote = remote;
            this.shape = shape == null ? () -> DEFAULT_SHAPE : shape;
            this.epochNames = List.of(EPOCH_PREFIX + type);
            this.ttlMillis = config.getTtl().toMillis();
            Duration refreshAfter = config.getRefreshAfter();
            this.refreshMillis = refreshAfter == null ? 0 : refreshAfter.toMillis();
            this.tombstoneMillis = tombstoneTtl.toMillis();
            this.wallClock = wallClock;
            this.success = meters == null || refreshAfter == null ? null : counter(meters, type, "success");
            this.failure = meters == null || refreshAfter == null ? null : counter(meters, type, "failure");
            this.notFound = meters == null || refreshAfter == null ? null : counter(meters, type, "not_found");
            this.generations = Caffeine.newBuilder()
                    .maximumSize(generationsFor(config))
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

        /** The remote store, for tests. */
        SpringCacheStore<Object> remote() {
            return remote;
        }

        /** The storage key of {@code id}. */
        String key(String id) {
            return remote.key(FINGERPRINT, type, id);
        }

        private Envelope<Object> entry(Map<String, Object> entity, List<String> epochs, long generation) {
            long now = wallClock.getAsLong();
            long staleUntil = now + ttlMillis;
            long freshUntil = refreshMillis > 0 ? now + refreshMillis : staleUntil;
            Map<String, Object> value = new LinkedHashMap<>(2);
            value.put(SHAPE, currentShape());
            value.put(ENTITY, serializable(entity));
            return new Envelope<>(value, now, freshUntil, staleUntil, epochs, generation);
        }

        private String currentShape() {
            String s = shape.get();
            return s == null ? DEFAULT_SHAPE : s;
        }

        private Envelope<Object> tombstone(long generation) {
            long now = wallClock.getAsLong();
            return new Envelope<>(null, now, now, now + tombstoneMillis, List.of(), generation);
        }

        /** Whether {@code envelope} is the last write this instance made to {@code id}. */
        private boolean ours(String id, Envelope<Object> envelope) {
            Long last = generations.getIfPresent(id);
            return last != null && last == envelope.generation();
        }

        /** Whether a write on this instance newer than {@code g0} touched {@code id}. */
        private boolean newerHere(String id, long g0) {
            Long last = generations.getIfPresent(id);
            return (last != null && last >= g0) || fence.get() >= g0;
        }

        @Override
        Mono<Map<String, Hit>> getAll(List<String> ids) {
            return find(ids).map(Found::hits);
        }

        @Override
        @SuppressWarnings("unchecked")
        Mono<Found> find(List<String> ids) {
            return remote.epochs(epochNames)
                    .flatMap(epochs -> {
                        Map<String, String> byKey = new LinkedHashMap<>();
                        for (String id : ids) byKey.put(key(id), id);
                        return remote.getAll(byKey.keySet()).collectList().map(entries -> {
                            long now = wallClock.getAsLong();
                            Map<String, Hit> found = new LinkedHashMap<>();
                            String current = currentShape();
                            for (Map.Entry<String, Envelope<Object>> e : entries) {
                                Envelope<Object> envelope = e.getValue();
                                if (envelope.tombstone() || !envelope.validFor(epochs)) continue;
                                // another shape (a deploy that maps the type differently) is a miss
                                if (!(envelope.value() instanceof Map<?, ?> value)
                                        || !current.equals(value.get(SHAPE))
                                        || !(value.get(ENTITY) instanceof Map<?, ?> entity)) continue;
                                boolean stale = refreshMillis > 0 && !envelope.fresh(now);
                                found.put(byKey.get(e.getKey()), new Hit((Map<String, Object>) entity, stale));
                            }
                            return new Found(found, epochs);
                        });
                    })
                    .switchIfEmpty(Mono.fromSupplier(() -> new Found(Map.of(), null)));
        }

        @Override
        void putLoaded(Map<String, Map<String, Object>> entities, long g0) {
            remote.epochs(epochNames)
                    .flatMap(epochs -> putLoaded(entities, g0, epochs))
                    .subscribe();
        }

        @Override
        @SuppressWarnings("unchecked")
        Mono<Void> putLoaded(Map<String, Map<String, Object>> entities, long g0, Object token) {
            if (!(token instanceof List<?> epochs)) return Mono.empty();
            List<String> under = (List<String>) epochs;
            return conditionally(entities.keySet(), g0, false, id -> entry(entities.get(id), under, g0));
        }

        @Override
        void evictGone(Collection<String> ids, long g0) {
            evictGone(ids, g0, null).subscribe();
        }

        @Override
        Mono<Void> evictGone(Collection<String> ids, long g0, Object token) {
            return conditionally(ids, g0, true, id -> tombstone(generation()));
        }

        /**
         * Writes {@code write(id)} for each id no newer write touched: not on this instance since
         * {@code g0}, and not remotely since {@code g0} less the skew allowance. Completes once the
         * writes are handed to the cache, giving up on waiting after a bounded time. Only a
         * {@code remember}ed write enters {@link #generations}: loads do not, so a burst of them never
         * pushes out an explicit write's generation and raises the fence.
         */
        private Mono<Void> conditionally(
                Collection<String> ids, long g0, boolean remember, Function<String, Envelope<Object>> write) {
            Map<String, String> byKey = new LinkedHashMap<>();
            for (String id : ids) {
                if (!newerHere(id, g0)) byKey.put(key(id), id);
            }
            if (byKey.isEmpty()) return Mono.empty();
            return remote.getAll(byKey.keySet())
                    .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                    .flatMap(found -> {
                        List<Mono<Boolean>> writes = new ArrayList<>(byKey.size());
                        synchronized (lock) {
                            byKey.forEach((key, id) -> {
                                Envelope<Object> theirs = found.get(key);
                                // this instance's own writes are ordered exactly by newerHere; the
                                // allowance is for another instance's clock
                                if (theirs != null && !ours(id, theirs) && theirs.generation() >= g0 - SKEW_MILLIS)
                                    return;
                                if (newerHere(id, g0)) return;
                                Envelope<Object> envelope = write.apply(id);
                                if (remember) generations.put(id, envelope.generation());
                                writes.add(remote.putAsync(key, envelope));
                            });
                        }
                        return Flux.merge(writes)
                                .then()
                                .timeout(SpringCacheStore.READ_TIMEOUT)
                                .onErrorResume(e -> Mono.empty());
                    })
                    .publishOn(Schedulers.parallel());
        }

        @Override
        boolean put(String id, Map<String, Object> entity) {
            return now(putAsync(id, entity));
        }

        /**
         * Writes {@code entity} under the type's current epoch. When the cache refuses the write (an
         * open breaker, a full queue, a value it cannot encode) the entry it would have replaced must
         * not stay: a tombstone takes its place, and if that is refused too the type moves to a new
         * epoch, which this instance applies at once and sends when the cache is back.
         */
        @Override
        Mono<Boolean> putAsync(String id, Map<String, Object> entity) {
            warm();
            long g;
            Mono<Boolean> written;
            synchronized (lock) {
                g = generation();
                generations.put(id, g);
                // the epochs are resolved in the write lane, so an evict after this lands after it
                written = remote.putCurrent(key(id), epochNames, entry(entity, List.of(), g));
            }
            return settle(written, ok -> {
                if (!ok) invalidate(id, g);
            });
        }

        @Override
        boolean evict(String id) {
            return now(evictAsync(id));
        }

        /** Leaves a tombstone; when the cache refuses it, moves the type to a new epoch instead. */
        @Override
        Mono<Boolean> evictAsync(String id) {
            Mono<Boolean> written;
            synchronized (lock) {
                long g = generation();
                generations.put(id, g);
                written = remote.putAsync(key(id), tombstone(g));
            }
            return settle(written, ok -> {
                if (!ok) bumpType();
            });
        }

        /** Replaces the entry a refused write of generation {@code g} left behind, unless a newer write did. */
        private void invalidate(String id, long g) {
            Mono<Boolean> tombstone;
            synchronized (lock) {
                Long last = generations.getIfPresent(id);
                if (last != null && last != g) return;
                tombstone = remote.putAsync(key(id), tombstone(g));
            }
            settle(tombstone, ok -> {
                if (!ok) bumpType();
            });
        }

        private void bumpType() {
            fence.accumulateAndGet(generation(), Math::max);
            remote.bump(epochNames.get(0));
        }

        /** Reads the type's epoch once, so a write-only instance stamps the current one, not the initial. */
        private void warm() {
            if (warmed.compareAndSet(false, true)) remote.epochs(epochNames).subscribe(e -> {}, e -> {});
        }

        /**
         * {@code written} with {@code then} run on its outcome whether or not the caller subscribes; an
         * error counts as refused.
         */
        private static Mono<Boolean> settle(Mono<Boolean> written, Consumer<Boolean> then) {
            Mono<Boolean> settled = written.onErrorReturn(false).doOnNext(then).cache();
            settled.subscribe(ok -> {}, e -> {});
            return settled;
        }

        /** False when {@code result} is already known to be refused; true while it is pending. */
        private static boolean now(Mono<Boolean> result) {
            AtomicReference<Boolean> known = new AtomicReference<>();
            result.subscribe(known::set, e -> known.set(false));
            Boolean ok = known.get();
            return ok == null || ok;
        }

        @Override
        void clear() {
            // a new epoch, never Cache.clear(): on Redis that scans the keyspace
            bumpType();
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
