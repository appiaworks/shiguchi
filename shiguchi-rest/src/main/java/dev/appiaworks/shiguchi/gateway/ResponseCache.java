package dev.appiaworks.shiguchi.gateway;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.cache.store.CacheManagers;
import dev.appiaworks.shiguchi.cache.store.Envelope;
import dev.appiaworks.shiguchi.cache.store.Hashing;
import dev.appiaworks.shiguchi.cache.store.RemoteCacheStore;
import dev.appiaworks.shiguchi.cache.store.SchemaFingerprint;
import dev.appiaworks.shiguchi.cache.store.SpringCacheStore;
import dev.appiaworks.shiguchi.cache.store.StoreErrors;
import dev.appiaworks.shiguchi.config.CacheProvider;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.RestConfig;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.SchemaReloadListener;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

/**
 * The gateway's response cache and request coalescing for unary REST {@code GET}s
 * ({@code rest.response-cache}, {@code rest.coalesce-requests}).
 *
 * <p>Two jobs share one mechanism, the in-flight table: a call being made for a key is joined by
 * every caller who asks for the same key before it answers, so a burst of identical requests —
 * the moment a popular entry expires, most obviously — costs the backend one call. With the cache
 * on, the answer is then kept for the route's TTL, and for its {@code stale-while-revalidate}
 * window past that, during which it is still served while one background call refreshes it.
 *
 * <p>The key is built by the caller from everything that can change the answer: route, path and
 * query arguments, response format, and — unless the route's policy is {@code PUBLIC} — the
 * caller's forwarded identity. Lookups happen after authorization, so an entry is never read by a
 * caller the authorizer would have refused.
 *
 * <p>With {@code rest.response-cache.provider: SPRING} the entries live in a Spring {@code Cache}
 * that several instances can share. Each is written under epochs (all entries, the service, the
 * request path), and evicting bumps an epoch instead of deleting keys, so {@link #clear()} and
 * {@link #evictService} cannot count what they dropped. Coalescing stays per instance.
 */
@Component
@ApiStatus(value = ApiStatus.Status.STABLE, since = "1.0.0")
public final class ResponseCache implements SchemaReloadListener {

    /** What a key is made of; {@code service} and {@code path} are kept apart for eviction. */
    record Key(String service, String path, String rest) {}

    /** Where an answer came from, for {@code Cache-Status} and the counters. */
    enum Outcome {
        /** Served fresh from the cache. */
        HIT,
        /** Served from the cache past its TTL while a background call refreshes it. */
        STALE,
        /** This caller's own backend call. */
        MISS,
        /** Another caller's in-flight backend call, joined. */
        COALESCED
    }

    /** An answer and how it was obtained; {@code ageSeconds} is how long ago it was fetched. */
    record Served(RenderedResponse response, Outcome outcome, long ageSeconds, boolean stored) {}

    private record Entry(RenderedResponse response, long storedAt, long freshUntil, long staleUntil) {}

    /** On {@code SPRING}: where an entry is stored and the epochs read with it, null when unknown. */
    private record Lookup(String storeKey, List<String> epochs) {}

    /** A call in flight and whether its answer was stored. */
    private record Flight(CompletableFuture<RenderedResponse> future, AtomicBoolean stored) {}

    private record Memo(Object snapshot, boolean value) {}

    private static final Logger log = LoggerFactory.getLogger(ResponseCache.class);
    private static final DataSize DEFAULT_MAX_SIZE = new RestConfig.ResponseCacheConfig().getMaxSize();
    static final String GLOBAL_EPOCH = "global";
    static final String SERVICE_EPOCH = "svc:";
    static final String PATH_EPOCH = "path:";

    private final boolean enabled;
    private final boolean coalesce;
    private final long maxEntrySize;
    private final LongSupplier clock;
    private final Cache<Key, Entry> entries;
    private final Map<Key, Flight> inFlight = new ConcurrentHashMap<>();

    /**
     * Bumped by every invalidation on the local provider. A call remembers the value it started
     * under and its answer is stored only if it is unchanged: an answer fetched before a write or
     * an eviction must not be kept after it. (On {@code SPRING} the epochs read before the call do
     * this.)
     */
    private final AtomicLong generation = new AtomicLong();

    private final RemoteCacheStore<RenderedResponse> remote;
    private final LongSupplier millis;
    private final Supplier<String> fingerprint;
    private final BooleanSupplier anyServerCached;

    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong stale = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong coalesced = new AtomicLong();
    private final Map<Outcome, Counter> counters = new ConcurrentHashMap<>();
    private final MeterRegistry meterRegistry;

    /**
     * The cache on the {@code SHIGUCHI} provider, whatever {@code provider} says: without a bean
     * factory there is no cache manager to find.
     */
    public ResponseCache(GatewayProperties properties, ObjectProvider<MeterRegistry> meterRegistry) {
        this(properties.getRest(), meterRegistry.getIfAvailable(), System::nanoTime);
    }

    /**
     * The cache on the configured provider; on {@code SPRING} the cache manager and the route
     * registry are looked up in {@code beanFactory}.
     */
    @Autowired
    public ResponseCache(
            GatewayProperties properties, ObjectProvider<MeterRegistry> meterRegistry, BeanFactory beanFactory) {
        this(properties.getRest(), meterRegistry.getIfAvailable(), beanFactory, registryOf(beanFactory));
    }

    private ResponseCache(
            RestConfig rest,
            MeterRegistry meterRegistry,
            BeanFactory beanFactory,
            Supplier<GrpcRouteRegistry> registry) {
        this(
                rest,
                meterRegistry,
                System::nanoTime,
                springStore(rest, meterRegistry, beanFactory),
                System::currentTimeMillis,
                fingerprintOf(registry),
                serverCachedOf(registry, config(rest).isEnabled()));
    }

    /** Test seam: an injectable clock in nanoseconds. */
    ResponseCache(RestConfig rest, MeterRegistry meterRegistry, LongSupplier clock) {
        this(rest, meterRegistry, clock, null, System::currentTimeMillis, () -> "", () -> true);
    }

    /**
     * Test seam: the {@code SPRING} store ({@code null} = {@code SHIGUCHI}), the wall clock in
     * milliseconds its envelopes use, the schema fingerprint of its keys, and whether any route is
     * kept on this server at all (a write bumps its path's epoch only then).
     */
    ResponseCache(
            RestConfig rest,
            MeterRegistry meterRegistry,
            LongSupplier clock,
            RemoteCacheStore<RenderedResponse> remote,
            LongSupplier millis,
            Supplier<String> fingerprint,
            BooleanSupplier anyServerCached) {
        RestConfig.ResponseCacheConfig config = config(rest);
        this.remote = remote;
        this.millis = millis;
        this.fingerprint = fingerprint;
        this.anyServerCached = anyServerCached;
        this.enabled = config.isEnabled();
        this.coalesce = rest.isCoalesceRequests();
        this.maxEntrySize = config.getMaxEntrySize() == null
                ? Long.MAX_VALUE
                : config.getMaxEntrySize().toBytes();
        this.clock = clock;
        this.meterRegistry = meterRegistry;
        this.entries = Caffeine.newBuilder()
                .maximumWeight(
                        remote != null
                                ? 0
                                : config.getMaxSize() == null
                                        ? 64L << 20
                                        : config.getMaxSize().toBytes())
                // The body dominates an entry; the constant covers the key and headers.
                .weigher((Key k, Entry e) ->
                        (int) Math.min(Integer.MAX_VALUE, e.response().body().length + 256L))
                .expireAfter(new Expiry<Key, Entry>() {
                    @Override
                    public long expireAfterCreate(Key key, Entry entry, long currentTime) {
                        return Math.max(0, entry.staleUntil() - clock.getAsLong());
                    }

                    @Override
                    public long expireAfterUpdate(Key key, Entry entry, long currentTime, long currentDuration) {
                        return expireAfterCreate(key, entry, currentTime);
                    }

                    @Override
                    public long expireAfterRead(Key key, Entry entry, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .ticker(clock::getAsLong)
                .build();
    }

    private static RestConfig.ResponseCacheConfig config(RestConfig rest) {
        return rest.getResponseCache() == null ? new RestConfig.ResponseCacheConfig() : rest.getResponseCache();
    }

    /**
     * The {@code SPRING} store, or null on {@code SHIGUCHI}. Chosen by {@code provider} alone, not
     * {@code enabled}: a cache rule's {@code server-cache} stores with the cache off.
     */
    private static RemoteCacheStore<RenderedResponse> springStore(
            RestConfig rest, MeterRegistry meterRegistry, BeanFactory beanFactory) {
        RestConfig.ResponseCacheConfig config = config(rest);
        if (beanFactory == null || config.getProvider() != CacheProvider.SPRING) return null;
        org.springframework.cache.CacheManager manager = CacheManagers.resolve(
                beanFactory, config.getCacheManager(), "shiguchi.rest.response-cache.cache-manager");
        org.springframework.cache.Cache cache =
                CacheManagers.cache(manager, config.getCacheName(), "shiguchi.rest.response-cache.cache-name");
        Environment environment = beanFactory.getBeanProvider(Environment.class).getIfAvailable();
        if (config.getMaxSize() != null && !config.getMaxSize().equals(DEFAULT_MAX_SIZE)) {
            log.warn(
                    "shiguchi.rest.response-cache.max-size={} does not apply with provider SPRING;"
                            + " the cache manager bounds the cached responses",
                    config.getMaxSize());
        }
        return new SpringCacheStore<>(
                cache,
                environment == null ? null : environment.getProperty("spring.application.name"),
                codec(rest),
                errors(config.getCacheName(), meterRegistry),
                System::currentTimeMillis,
                GLOBAL_EPOCH,
                name -> name.startsWith(PATH_EPOCH));
    }

    /** The codec storing the gzipped body of the answers {@code rest.compression} sends gzipped. */
    static RenderedResponseCodec codec(RestConfig rest) {
        RestConfig.CompressionConfig compression = rest.getCompression();
        if (compression == null || !compression.isEnabled()) return RenderedResponseCodec.INSTANCE;
        long minSize =
                compression.getMinSize() == null ? 0 : compression.getMinSize().toBytes();
        return new RenderedResponseCodec(response ->
                response.body().length >= minSize && ShiguchiFilter.compressible(compression, response.contentType()));
    }

    /** Store errors, counted as {@code shiguchi.cache.store.errors{cache,op}} when Micrometer is there. */
    private static StoreErrors errors(String cacheName, MeterRegistry meters) {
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

    /** The route registry, looked up when first needed: it may be created after this bean. */
    private static Supplier<GrpcRouteRegistry> registryOf(BeanFactory beanFactory) {
        if (beanFactory == null) return () -> null;
        ObjectProvider<GrpcRouteRegistry> provider = beanFactory.getBeanProvider(GrpcRouteRegistry.class);
        return provider::getIfAvailable;
    }

    private static Supplier<String> fingerprintOf(Supplier<GrpcRouteRegistry> registry) {
        SchemaFingerprint memo = new SchemaFingerprint();
        return () -> {
            GrpcRouteRegistry r = registry.get();
            return r == null ? "" : memo.get(r);
        };
    }

    /**
     * Whether any route keeps its answers on this server, recomputed only when the routes change.
     * Without one a write has nothing to invalidate and need not cost a store write.
     */
    private static BooleanSupplier serverCachedOf(Supplier<GrpcRouteRegistry> registry, boolean enabled) {
        AtomicReference<Memo> memo = new AtomicReference<>();
        return () -> {
            GrpcRouteRegistry r = registry.get();
            if (r == null) return true;
            Object snapshot = r.snapshot();
            Memo m = memo.get();
            if (m != null && m.snapshot() == snapshot) return m.value();
            boolean any = false;
            for (RouteDefinition route : r.allRoutes()) {
                ServiceEndpointContext ctx = r.contextFor(route);
                CachePolicy policy = CachePolicy.resolve(route, ctx == null ? null : ctx.getConfig(), enabled);
                if (policy != null && policy.serverCache()) {
                    any = true;
                    break;
                }
            }
            memo.set(new Memo(snapshot, any));
            return any;
        };
    }

    /** {@code rest.response-cache.enabled}. */
    public boolean isEnabled() {
        return enabled;
    }

    /** Whether a request with this policy goes through here at all: to be cached, or to be coalesced. */
    boolean applies(CachePolicy policy) {
        return coalesce || (policy != null && policy.serverCache());
    }

    /**
     * The answer for {@code key}: from the cache when {@code policy} keeps it and a live entry
     * exists, else from {@code loader} — this caller's call, or one already in flight for the key.
     *
     * <p>The loader runs with the caller's Reactor context but is not cancelled when the caller
     * goes away: other callers may be waiting on it, and its answer is worth keeping regardless.
     */
    Mono<Served> get(Key key, CachePolicy policy, Mono<RenderedResponse> loader) {
        boolean store = policy != null && policy.serverCache();
        if (remote != null && store) {
            return Mono.deferContextual(view -> getRemote(key, policy, loader.contextWrite(Context.of(view))));
        }
        return Mono.deferContextual(view -> {
            Mono<RenderedResponse> contextual = loader.contextWrite(Context.of(view));
            if (store) {
                Entry entry = entries.getIfPresent(key);
                long now = clock.getAsLong();
                if (entry != null && now < entry.freshUntil()) {
                    return Mono.just(served(entry, Outcome.HIT, now));
                }
                if (entry != null && now < entry.staleUntil()) {
                    // Refresh once in the background; callers keep getting the stale entry meanwhile.
                    join(key, policy, true, contextual, null);
                    return Mono.just(served(entry, Outcome.STALE, now));
                }
            }
            return loaded(key, policy, store, contextual, null);
        });
    }

    /**
     * {@link #get} on {@code SPRING}: the entry and the current epochs are read together, and the
     * entry counts only when it was written under exactly those epochs.
     */
    private Mono<Served> getRemote(Key key, CachePolicy policy, Mono<RenderedResponse> contextual) {
        String storeKey = remote.key(fingerprint.get(), key.service(), key.path(), key.rest());
        Mono<Optional<Envelope<RenderedResponse>>> envelope =
                remote.get(storeKey).map(Optional::of).defaultIfEmpty(Optional.empty());
        Mono<Optional<List<String>>> epochs =
                remote.epochs(epochNames(key)).map(Optional::of).defaultIfEmpty(Optional.empty());
        return Mono.zip(envelope, epochs).flatMap(found -> {
            List<String> current = found.getT2().orElse(null);
            Envelope<RenderedResponse> stored = found.getT1().orElse(null);
            Lookup lookup = new Lookup(storeKey, current);
            if (stored != null && current != null && !stored.tombstone() && stored.validFor(current)) {
                long now = millis.getAsLong();
                if (stored.fresh(now)) {
                    return Mono.just(served(stored, Outcome.HIT, now));
                }
                if (!stored.expired(now)) {
                    // Refresh once in the background; callers keep getting the stale entry meanwhile.
                    join(key, policy, true, contextual, lookup);
                    return Mono.just(served(stored, Outcome.STALE, now));
                }
            }
            return loaded(key, policy, true, contextual, lookup);
        });
    }

    /** This caller's backend call, or the one already in flight for {@code key}. */
    private Mono<Served> loaded(
            Key key, CachePolicy policy, boolean store, Mono<RenderedResponse> contextual, Lookup lookup) {
        return Mono.defer(() -> {
            Joined joined = join(key, policy, store, contextual, lookup);
            Outcome outcome = joined.owner() ? Outcome.MISS : Outcome.COALESCED;
            count(outcome);
            Flight flight = joined.flight();
            return Mono.fromFuture(flight.future(), true)
                    .map(r -> new Served(r, outcome, 0, flight.stored().get()));
        });
    }

    /** The epochs an entry for {@code key} is written under: all entries, its service, its path (hashed). */
    static List<String> epochNames(Key key) {
        return List.of(GLOBAL_EPOCH, SERVICE_EPOCH + key.service(), pathEpoch(key.path()));
    }

    private static String pathEpoch(String path) {
        // Hashed: epoch names are stored in clear, and a request path may carry identifiers.
        return PATH_EPOCH + Hashing.sha256(path);
    }

    private record Joined(Flight flight, boolean owner) {}

    /**
     * Starts the call for {@code key}, or joins the one in flight. {@code lookup} is what a
     * {@code SPRING} read found, null on {@code SHIGUCHI}.
     */
    private Joined join(Key key, CachePolicy policy, boolean store, Mono<RenderedResponse> loader, Lookup lookup) {
        Flight mine = new Flight(new CompletableFuture<>(), new AtomicBoolean());
        Flight existing = inFlight.putIfAbsent(key, mine);
        if (existing != null) return new Joined(existing, false);
        long startedUnder = generation.get();
        loader.subscribe(
                response -> {
                    if (store && storable(response) && generation.get() == startedUnder) {
                        mine.stored().set(put(key, policy, response, lookup));
                    }
                    inFlight.remove(key, mine);
                    mine.future().complete(response);
                },
                error -> {
                    inFlight.remove(key, mine);
                    mine.future().completeExceptionally(error);
                },
                () -> {
                    // An empty loader is a writer that answered by itself; nothing to share.
                    inFlight.remove(key, mine);
                    if (!mine.future().isDone()) {
                        mine.future().completeExceptionally(new IllegalStateException("no response"));
                    }
                });
        return new Joined(mine, true);
    }

    /**
     * Keeps {@code response}. On {@code SPRING} it is written under the epochs read before the call,
     * so a write that landed meanwhile leaves it invalid, and not at all when those are unknown.
     *
     * @return whether it was kept (on {@code SPRING}: handed to the store's write lane)
     */
    private boolean put(Key key, CachePolicy policy, RenderedResponse response, Lookup lookup) {
        if (remote != null) {
            if (lookup == null || lookup.epochs() == null) return false;
            long now = millis.getAsLong();
            long fresh = now + policy.ttl().toMillis();
            long staleUntil = fresh + policy.staleWhileRevalidate().toMillis();
            return remote.put(
                    lookup.storeKey(), new Envelope<>(response, now, fresh, staleUntil, lookup.epochs(), now));
        }
        long now = clock.getAsLong();
        long fresh = now + policy.ttl().toNanos();
        long staleUntil = fresh + policy.staleWhileRevalidate().toNanos();
        entries.put(key, new Entry(response, now, fresh, staleUntil));
        return true;
    }

    /**
     * Kept only when small enough and not setting a cookie, which is one caller's alone. Only
     * {@code getFirst} is used on the headers: this class runs on Spring 6 and 7 alike.
     */
    private boolean storable(RenderedResponse response) {
        return response.body().length <= maxEntrySize && response.headers().getFirst(HttpHeaders.SET_COOKIE) == null;
    }

    private Served served(Entry entry, Outcome outcome, long now) {
        count(outcome);
        return new Served(entry.response(), outcome, Math.max(0, (now - entry.storedAt()) / 1_000_000_000L), true);
    }

    private Served served(Envelope<RenderedResponse> envelope, Outcome outcome, long nowMillis) {
        count(outcome);
        return new Served(
                envelope.value(), outcome, Math.max(0, (nowMillis - envelope.storedAtMillis()) / 1_000L), true);
    }

    private void count(Outcome outcome) {
        switch (outcome) {
            case HIT -> hits.incrementAndGet();
            case STALE -> stale.incrementAndGet();
            case MISS -> misses.incrementAndGet();
            case COALESCED -> coalesced.incrementAndGet();
        }
        if (meterRegistry != null) {
            counters.computeIfAbsent(
                            outcome,
                            o -> Counter.builder("shiguchi.rest.response.cache")
                                    .description("REST responses by where they came from")
                                    .tag("result", o.name().toLowerCase(java.util.Locale.ROOT))
                                    .register(meterRegistry))
                    .increment();
        }
    }

    /** Drops every entry for {@code path}: a write to a resource makes what was read of it stale. */
    void invalidatePath(String path) {
        // Not gated on rest.response-cache.enabled: a cache rule's server-cache may store regardless.
        if (remote != null) {
            if (anyServerCached.getAsBoolean()) remote.bump(pathEpoch(path));
            return;
        }
        // Before the entries are dropped, so a call finishing in between cannot store its answer.
        generation.incrementAndGet();
        // A caller arriving after the write must not join a call that began before it.
        inFlight.keySet().removeIf(k -> k.path().equals(path));
        if (entries.estimatedSize() == 0) return;
        entries.asMap().keySet().removeIf(k -> k.path().equals(path));
    }

    /** Drops every entry, returning how many there were; -1 when the provider cannot count them ({@code SPRING}). */
    public long clear() {
        if (remote != null) {
            remote.bump(GLOBAL_EPOCH);
            return -1;
        }
        generation.incrementAndGet();
        inFlight.clear();
        long size = entries.estimatedSize();
        entries.invalidateAll();
        return size;
    }

    /**
     * Drops every entry of one configured service, returning how many were dropped; -1 when the
     * provider cannot count them ({@code SPRING}).
     */
    public long evictService(String serviceName) {
        if (remote != null) {
            remote.bump(SERVICE_EPOCH + serviceName);
            return -1;
        }
        generation.incrementAndGet();
        inFlight.keySet().removeIf(k -> k.service().equals(serviceName));
        long before = entries.estimatedSize();
        entries.asMap().keySet().removeIf(k -> k.service().equals(serviceName));
        return before - entries.estimatedSize();
    }

    /** Counters and sizes, for the {@code gateway-cache} actuator endpoint. */
    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("coalesceRequests", coalesce);
        out.put("provider", remote == null ? CacheProvider.SHIGUCHI.name() : CacheProvider.SPRING.name());
        if (remote == null) {
            // A shared store cannot be counted.
            entries.cleanUp();
            out.put("entries", entries.estimatedSize());
            out.put(
                    "weightBytes",
                    entries.policy()
                            .eviction()
                            .map(e -> e.weightedSize().orElse(0))
                            .orElse(0L));
        }
        out.put("hits", hits.get());
        out.put("stale", stale.get());
        out.put("misses", misses.get());
        out.put("coalesced", coalesced.get());
        out.put("inFlight", inFlight.size());
        out.put("errors", remote == null ? 0L : remote.errors().total());
        return out;
    }

    /**
     * A response is derived from the schema, so a reload may change every one of them. On
     * {@code SPRING} the schema fingerprint in every key does this, for every instance.
     */
    @Override
    public void onSchemaReloaded() {
        generation.incrementAndGet();
        inFlight.clear();
        entries.invalidateAll();
    }
}
