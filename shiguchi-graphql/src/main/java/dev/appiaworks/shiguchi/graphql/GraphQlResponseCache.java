package dev.appiaworks.shiguchi.graphql;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.RemovalCause;
import dev.appiaworks.shiguchi.cache.store.Envelope;
import dev.appiaworks.shiguchi.cache.store.Hashing;
import dev.appiaworks.shiguchi.cache.store.RemoteCacheStore;
import dev.appiaworks.shiguchi.cache.store.SchemaFingerprint;
import dev.appiaworks.shiguchi.config.GraphQlConfig;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.SchemaReloadListener;
import graphql.ExecutionResult;
import graphql.language.Definition;
import graphql.language.Document;
import graphql.language.Field;
import graphql.language.OperationDefinition;
import graphql.language.Selection;
import graphql.parser.Parser;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.util.unit.DataSize;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Mono;

/**
 * The GraphQL response cache: whole query responses kept for the TTL of the methods behind their
 * root fields ({@code (shiguchi.method).cache_ttl_seconds}), keyed by document, operation,
 * variables, the {@code vary-headers} and, when the key is per caller, the principal's name and
 * granted authorities. {@link GraphQlResponseCacheInterceptor} decides per request; this class
 * holds the entries, the parsed shape of each document and the counters.
 *
 * <p>A response whose approximate JSON size ({@link ResultSize}) exceeds {@code max-entry-size} is
 * not stored. With the {@code SHIGUCHI} provider the entries live in memory on each instance, bounded
 * by {@code max-entries} and {@code max-size}, dropped once past their TTL and stale window, and a
 * schema reload empties them. With {@code SPRING} they live in a Spring
 * cache shared by every instance on it: a mutation bumps the epoch of each service it touched (a
 * root field the cache cannot read bumps the global one), every entry records the epochs current
 * when its lookup ran and is valid only while they still are, and every storage key carries the
 * schema fingerprint, so a schema change starts cold.
 *
 * <p>Identical misses that overlap on one instance share one execution ({@link Flight}). Evicting a
 * service detaches its flights: what they answer is not stored and no later caller joins them.
 */
class GraphQlResponseCache implements SchemaReloadListener {

    private static final Logger log = LoggerFactory.getLogger(GraphQlResponseCache.class);
    static final String METER = "shiguchi.graphql.response.cache";
    static final String GLOBAL_EPOCH = "global";
    static final String SERVICE_EPOCH = "svc:";
    private static final int ENTRY_OVERHEAD = 256;

    enum Outcome {
        HIT,
        STALE,
        MISS,
        /** Answered by the execution another caller's miss started. */
        COALESCED
    }

    /** One cached response: the result, the services it came from, and its clock. */
    static final class Entry {
        final ExecutionResult result;
        final Set<String> services;
        final Instant storedAt;
        final Instant expiresAt;
        final Instant staleUntil;
        /** Approximate bytes it holds; only an in-memory entry is weighed. */
        final long size;

        Entry(ExecutionResult result, Set<String> services, Instant storedAt, Duration ttl, Duration swr, long size) {
            this(
                    result,
                    services,
                    storedAt,
                    storedAt.plus(ttl),
                    storedAt.plus(ttl).plus(swr),
                    size);
        }

        Entry(
                ExecutionResult result,
                Set<String> services,
                Instant storedAt,
                Instant expiresAt,
                Instant staleUntil,
                long size) {
            this.result = result;
            this.services = Set.copyOf(services);
            this.storedAt = storedAt;
            this.expiresAt = expiresAt;
            this.staleUntil = staleUntil;
            this.size = size;
        }

        boolean fresh(Instant now) {
            return now.isBefore(expiresAt);
        }

        boolean servableStale(Instant now) {
            return now.isBefore(staleUntil);
        }

        long ageSeconds(Instant now) {
            return Math.max(0, Duration.between(storedAt, now).getSeconds());
        }
    }

    /**
     * What a lookup found ({@code entry}, null on a miss) and what storing the response needs back:
     * the storage key and, for {@code SPRING}, the epochs current at the lookup, null when the store
     * could not tell them (nothing is then written).
     */
    record Lookup(String storeKey, Entry entry, List<String> epochs) {}

    /**
     * One execution in progress under a storage key, shared by the callers that missed on it. It is
     * cancelled once every one of them has cancelled.
     */
    static final class Flight {
        final Set<String> services;
        final CompletableFuture<WebGraphQlResponse> answer = new CompletableFuture<>();
        final Disposable.Swap execution = Disposables.swap();
        private final AtomicInteger callers = new AtomicInteger(1);
        /** Whether the answer was stored; written before {@link #answer} completes. */
        volatile boolean stored;

        private Flight(Set<String> services) {
            this.services = services;
        }
    }

    /** A flight joined; {@code lead} for the caller that has to start its execution. */
    record Joined(Flight flight, boolean lead) {}

    /** One operation of a document: its kind and the names of its root fields, or opaque. */
    record OperationShape(OperationDefinition.Operation type, List<String> rootFields, boolean opaque) {}

    /**
     * What the interceptor does with one request. {@code ttl} is null when the query cannot be
     * cached (a root field without a route or without a TTL); {@code services} are the gRPC
     * services behind the root fields, what a mutation evicts; {@code evictAll} marks a mutation
     * whose root selection the cache could not read (a fragment at the root).
     */
    record Plan(
            OperationDefinition.Operation type,
            Duration ttl,
            Set<String> services,
            boolean perCaller,
            boolean evictAll) {}

    private final GraphQlConfig.ResponseCacheConfig config;
    private final GrpcRouteRegistry registry;
    private final Clock clock;
    private final BooleanSupplier callerDecisions;
    private final Cache<String, Entry> entries;
    /** In memory: service to the keys of the entries that came from it, so an eviction reads no other. */
    private final ConcurrentHashMap<String, Set<String>> byService = new ConcurrentHashMap<>();

    private final Cache<String, Map<String, OperationShape>> shapes;
    private final RemoteCacheStore<ExecutionResult> remote;
    private final Supplier<String> fingerprint;
    private final ConcurrentHashMap<String, Flight> inFlight = new ConcurrentHashMap<>();
    private final Map<Outcome, Counter> counters = new EnumMap<>(Outcome.class);
    private final Map<Outcome, AtomicLong> counts = new EnumMap<>(Outcome.class);

    GraphQlResponseCache(GraphQlConfig.ResponseCacheConfig config, GrpcRouteRegistry registry, MeterRegistry meters) {
        this(config, registry, meters, Clock.systemUTC());
    }

    GraphQlResponseCache(
            GraphQlConfig.ResponseCacheConfig config, GrpcRouteRegistry registry, MeterRegistry meters, Clock clock) {
        this(config, registry, meters, clock, () -> false);
    }

    /**
     * @param callerDecisions true while a custom {@code GatewayAuthorizer} or any
     *     {@code GatewayPolicy} bean is active, or a nested loader's route has scopes or rules: every
     *     entry is then keyed per caller, whatever the root routes declare, since a hit is served
     *     before those checks run
     */
    GraphQlResponseCache(
            GraphQlConfig.ResponseCacheConfig config,
            GrpcRouteRegistry registry,
            MeterRegistry meters,
            Clock clock,
            BooleanSupplier callerDecisions) {
        this(config, registry, meters, clock, callerDecisions, null, null);
    }

    /**
     * @param remote the {@code SPRING} store; null keeps the entries in memory ({@code SHIGUCHI})
     * @param fingerprint the schema fingerprint in every storage key; null = the registry's
     */
    GraphQlResponseCache(
            GraphQlConfig.ResponseCacheConfig config,
            GrpcRouteRegistry registry,
            MeterRegistry meters,
            Clock clock,
            BooleanSupplier callerDecisions,
            RemoteCacheStore<ExecutionResult> remote,
            Supplier<String> fingerprint) {
        this.callerDecisions = callerDecisions;
        this.config = config;
        this.registry = registry;
        this.clock = clock;
        this.remote = remote;
        if (fingerprint != null) {
            this.fingerprint = fingerprint;
        } else {
            SchemaFingerprint memo = new SchemaFingerprint();
            this.fingerprint = () -> memo.get(registry);
        }
        this.entries = entries(remote == null ? config.getMaxEntries() : 0);
        this.shapes = Caffeine.newBuilder().maximumSize(config.getMaxEntries()).build();
        for (Outcome o : Outcome.values()) {
            counts.put(o, new AtomicLong());
            if (meters != null) {
                counters.put(
                        o,
                        Counter.builder(METER)
                                .description("GraphQL responses by where they came from")
                                .tag("result", o.name().toLowerCase(Locale.ROOT))
                                .register(meters));
            }
        }
    }

    /**
     * Bounded by {@code max-size} and {@code maxEntries} together: Caffeine takes one bound, so no
     * entry weighs less than its share {@code max-size / maxEntries}. An entry goes once past its
     * stale window.
     */
    private Cache<String, Entry> entries(long maxEntries) {
        long maxBytes = bytes(config.getMaxSize(), 64L << 20);
        int share = maxEntries > 0 ? (int) Math.clamp(maxBytes / maxEntries, 1, Integer.MAX_VALUE) : 1;
        long maxWeight = maxEntries > maxBytes / share ? maxBytes : maxEntries * share;
        return Caffeine.newBuilder()
                .executor(Runnable::run)
                .removalListener(this::unindex)
                .maximumWeight(maxWeight)
                .weigher((String key, Entry entry) ->
                        (int) Math.clamp(entry.size + ENTRY_OVERHEAD, share, Integer.MAX_VALUE))
                .expireAfter(new Expiry<String, Entry>() {
                    @Override
                    public long expireAfterCreate(String key, Entry entry, long currentTime) {
                        // millisecond clock: no Instant per call on the read path
                        long leftMillis = entry.staleUntil.toEpochMilli() - clock.millis();
                        return leftMillis <= 0 ? 0 : TimeUnit.MILLISECONDS.toNanos(leftMillis);
                    }

                    @Override
                    public long expireAfterUpdate(String key, Entry entry, long currentTime, long currentDuration) {
                        return expireAfterCreate(key, entry, currentTime);
                    }

                    @Override
                    public long expireAfterRead(String key, Entry entry, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .ticker(() -> TimeUnit.MILLISECONDS.toNanos(clock.millis()))
                .build();
    }

    private static long bytes(DataSize size, long fallback) {
        return size == null ? fallback : size.toBytes();
    }

    Clock clock() {
        return clock;
    }

    Duration staleWhileRevalidate() {
        Duration swr = config.getStaleWhileRevalidate();
        return swr == null || swr.isNegative() ? Duration.ZERO : swr;
    }

    // ------------------------------------------------------------------ planning

    /**
     * Reads the document (parsed once per distinct text, kept alongside the entries) and resolves
     * its root fields against the current routes. Null when the document does not parse or names
     * no single operation: graphql-java reports that, the cache stays out of the way.
     */
    Plan plan(String document, String operationName) {
        Map<String, OperationShape> ops = shapes.get(document, GraphQlResponseCache::shapesOf);
        if (ops == null || ops.isEmpty()) return null;
        OperationShape shape;
        if (operationName != null && !operationName.isEmpty()) {
            shape = ops.get(operationName);
        } else {
            shape = ops.size() == 1 ? ops.values().iterator().next() : null;
        }
        if (shape == null) return null;
        if (shape.opaque()) {
            return new Plan(shape.type(), null, Set.of(), false, true);
        }
        Set<String> services = new LinkedHashSet<>();
        // A custom authorizer or any policy decides per caller on routes with no scopes or rules
        // too (tags only, or nothing): a shared entry would skip them for the second principal.
        boolean perCaller = config.isVaryByPrincipal() || callerDecisions.getAsBoolean();
        boolean cacheable = !shape.rootFields().isEmpty();
        int ttl = Integer.MAX_VALUE;
        for (String field : shape.rootFields()) {
            List<RouteDefinition> routes = registry.findByGraphQlName(field);
            if (routes.isEmpty()) {
                cacheable = false;
                continue;
            }
            for (RouteDefinition route : routes) {
                services.add(route.getFullServiceName());
                if (route.getCacheTtlSeconds() <= 0) cacheable = false;
                else ttl = Math.min(ttl, route.getCacheTtlSeconds());
                // Scopes and authz rules both decide per caller: a shared entry would serve a hit
                // without the authorizer ever running for the second principal.
                if (!route.getAuthScopes().isEmpty() || !route.getAuthzRules().isEmpty()) perCaller = true;
            }
        }
        Duration duration = cacheable && ttl != Integer.MAX_VALUE ? Duration.ofSeconds(ttl) : null;
        return new Plan(shape.type(), duration, services, perCaller, false);
    }

    private static Map<String, OperationShape> shapesOf(String document) {
        Document parsed;
        try {
            parsed = Parser.parse(document);
        } catch (RuntimeException e) {
            log.debug("Response cache cannot read a document, leaving it to the engine: {}", e.toString());
            return Map.of();
        }
        Map<String, OperationShape> ops = new LinkedHashMap<>();
        for (Definition<?> definition : parsed.getDefinitions()) {
            if (!(definition instanceof OperationDefinition op)) continue;
            List<String> fields = new ArrayList<>();
            boolean opaque = false;
            if (op.getSelectionSet() != null) {
                for (Selection<?> selection : op.getSelectionSet().getSelections()) {
                    if (selection instanceof Field field) fields.add(field.getName());
                    else opaque = true;
                }
            }
            String name = op.getName() == null ? "" : op.getName();
            ops.put(name, new OperationShape(op.getOperation(), List.copyOf(fields), opaque));
        }
        return ops;
    }

    // ------------------------------------------------------------------ keys

    /**
     * SHA-256 over the length-prefixed document, operation, variables in canonical form, caller and
     * varying headers.
     *
     * @param caller {@link #caller} of the principal on a per-caller plan; empty on a shared one
     * @param varying {@link #varying} of the request: one part per {@code vary-headers} entry
     */
    static String key(
            String document, String operationName, Map<String, Object> variables, String caller, List<String> varying) {
        StringBuilder canonical = new StringBuilder();
        canonical(variables, canonical);
        String[] parts = new String[4 + varying.size()];
        parts[0] = document;
        parts[1] = operationName == null ? "" : operationName;
        parts[2] = canonical.toString();
        parts[3] = caller == null ? "" : caller;
        for (int i = 0; i < varying.size(); i++) parts[4 + i] = varying.get(i);
        return Hashing.sha256(parts);
    }

    /**
     * The caller part of a per-caller key: the principal's name and a hash of its sorted granted
     * authorities, so one name holding different authorities (a token re-issued with fewer roles)
     * never shares an entry.
     */
    static String caller(String name, Collection<String> authorities) {
        String[] sorted =
                authorities.stream().filter(java.util.Objects::nonNull).sorted().toArray(String[]::new);
        return Hashing.sha256(name == null ? "" : name, Hashing.sha256(sorted));
    }

    /**
     * One key part per {@code vary-headers} entry: {@code name=value[,value...]} with the name in
     * lower case, or the bare name when the request does not carry the header (so a missing header
     * and an empty one differ).
     */
    List<String> varying(org.springframework.http.HttpHeaders headers) {
        List<String> names = config.getVaryHeaders();
        if (names == null || names.isEmpty()) return List.of();
        List<String> parts = new ArrayList<>(names.size());
        for (String name : names) {
            String lower = name.toLowerCase(Locale.ROOT);
            List<String> values = headers.get(name);
            parts.add(values == null ? lower : lower + "=" + String.join(",", values));
        }
        return parts;
    }

    /** A deterministic rendering of the variables: maps by sorted key, so field order never matters. */
    static void canonical(Object value, StringBuilder sb) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            map.forEach((k, v) -> sorted.put(String.valueOf(k), v));
            sb.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> e : sorted.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                quote(e.getKey(), sb);
                sb.append(':');
                canonical(e.getValue(), sb);
            }
            sb.append('}');
        } else if (value instanceof Iterable<?> list) {
            sb.append('[');
            boolean first = true;
            for (Object item : list) {
                if (!first) sb.append(',');
                first = false;
                canonical(item, sb);
            }
            sb.append(']');
        } else if (value instanceof Number || value instanceof Boolean) {
            sb.append(value);
        } else {
            quote(value.toString(), sb);
        }
    }

    private static void quote(String s, StringBuilder sb) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\');
            sb.append(c);
        }
        sb.append('"');
    }

    // ------------------------------------------------------------------ entries

    /** Whether entries live in a Spring cache shared across instances. */
    boolean remote() {
        return remote != null;
    }

    /**
     * Finds the entry under {@code key}. In memory this completes at once; on {@code SPRING} the entry
     * and the epochs of the plan's services are read in parallel, and an entry written under other
     * epochs reads as a miss. Never empty, never an error: a store that cannot answer is a miss.
     */
    Mono<Lookup> lookup(String key, Plan plan) {
        if (remote == null) {
            return Mono.just(new Lookup(key, entries.getIfPresent(key), null));
        }
        String storeKey = remote.key(fingerprint.get(), key);
        Mono<Optional<Envelope<ExecutionResult>>> envelope =
                remote.get(storeKey).map(Optional::of).defaultIfEmpty(Optional.empty());
        Mono<Optional<List<String>>> epochs =
                remote.epochs(epochNames(plan.services())).map(Optional::of).defaultIfEmpty(Optional.empty());
        return Mono.zip(envelope, epochs).map(found -> {
            List<String> current = found.getT2().orElse(null);
            Envelope<ExecutionResult> stored = found.getT1().orElse(null);
            Entry entry = null;
            if (stored != null && current != null && !stored.tombstone() && stored.validFor(current)) {
                entry = new Entry(
                        stored.value(),
                        plan.services(),
                        Instant.ofEpochMilli(stored.storedAtMillis()),
                        Instant.ofEpochMilli(stored.freshUntilMillis()),
                        Instant.ofEpochMilli(stored.staleUntilMillis()),
                        0);
            }
            return new Lookup(storeKey, entry, current);
        });
    }

    /**
     * Stores {@code result} for what {@code lookup} found. On {@code SPRING} it is written under the
     * epochs read at the lookup, so a mutation that landed while the query ran leaves it invalid; it
     * is not written at all when those epochs are unknown or the value cannot be encoded. Under either
     * provider a result larger than {@code max-entry-size} is not stored.
     *
     * @return whether it was stored (on {@code SPRING}: handed to the store's write lane)
     */
    boolean store(Lookup lookup, ExecutionResult result, Plan plan) {
        Duration ttl = plan.ttl();
        long maxEntrySize = bytes(config.getMaxEntrySize(), 1L << 20);
        long size = ResultSize.of(result, maxEntrySize);
        if (size > maxEntrySize) return false;
        if (remote == null) {
            Entry entry = new Entry(result, plan.services(), clock.instant(), ttl, staleWhileRevalidate(), size);
            entries.put(lookup.storeKey(), entry);
            // after the put: a removal of the value it replaced re-checks the entries and keeps the key
            index(lookup.storeKey(), entry);
            return true;
        }
        if (lookup.epochs() == null) return false;
        long now = clock.millis();
        long freshUntil = now + ttl.toMillis();
        Envelope<ExecutionResult> envelope = new Envelope<>(
                result, now, freshUntil, freshUntil + staleWhileRevalidate().toMillis(), lookup.epochs(), now);
        return remote.put(lookup.storeKey(), envelope);
    }

    // ------------------------------------------------------------------ flights

    /**
     * What callers must have in common to share an execution: the storage key (document, variables,
     * caller, vary headers) and, on {@code SPRING}, the epochs their lookup saw.
     */
    static String flightKey(Lookup lookup) {
        return lookup.epochs() == null ? lookup.storeKey() : lookup.storeKey() + lookup.epochs();
    }

    /** Joins the execution in flight under {@code key}, or claims the right to start it. */
    Joined join(String key, Set<String> services) {
        Flight mine = new Flight(services);
        Flight flight = inFlight.compute(key, (k, running) -> {
            if (running == null) return mine;
            running.callers.incrementAndGet();
            return running;
        });
        return new Joined(flight, flight == mine);
    }

    /** Claims the one background refresh of {@code key}; null when an execution is already running. */
    Flight claim(String key, Set<String> services) {
        Flight mine = new Flight(services);
        return inFlight.putIfAbsent(key, mine) == null ? mine : null;
    }

    /** One caller of {@code flight} cancelled; the last one to leave cancels the execution. */
    void leave(String key, Flight flight) {
        if (flight.callers.decrementAndGet() == 0) {
            // a caller that joined in between keeps it going
            inFlight.computeIfPresent(key, (k, f) -> f == flight && f.callers.get() == 0 ? null : f);
            if (flight.callers.get() == 0) flight.execution.dispose();
        }
    }

    /**
     * Ends {@code flight} with its answer. In memory {@code store} runs unless an eviction detached
     * the flight meanwhile, atomically with {@link #evictServices}, so nothing evicted is stored
     * afterwards. On {@code SPRING} it always runs: the epochs make a late write invalid.
     */
    boolean land(String key, Flight flight, BooleanSupplier store) {
        if (remote != null) {
            // removed after the write, so a caller arriving meanwhile joins instead of starting over
            try {
                return store.getAsBoolean();
            } finally {
                inFlight.remove(key, flight);
            }
        }
        boolean[] stored = {false};
        inFlight.computeIfPresent(key, (k, f) -> {
            if (f != flight) return f;
            stored[0] = store.getAsBoolean();
            return null;
        });
        return stored[0];
    }

    /** Ends a flight that has nothing to store. */
    void drop(String key, Flight flight) {
        inFlight.remove(key, flight);
    }

    /** The epochs an entry built from {@code services} depends on: the global one first, then each service's, sorted. */
    static List<String> epochNames(Set<String> services) {
        List<String> names = new ArrayList<>(services.size() + 1);
        names.add(GLOBAL_EPOCH);
        services.stream().sorted().forEach(s -> names.add(SERVICE_EPOCH + s));
        return names;
    }

    /** Drops every entry that came, in part or in whole, from one of these services. */
    void evictServices(Set<String> services) {
        if (services.isEmpty()) return;
        // flights first: one that lands before this is in the entries below, a later one stores nothing
        inFlight.values().removeIf(flight -> !Collections.disjoint(flight.services, services));
        if (remote != null) {
            for (String s : services) remote.bump(SERVICE_EPOCH + s);
            return;
        }
        for (String service : services) {
            Set<String> keys = byService.remove(service);
            if (keys == null) continue;
            for (String key : keys) {
                // an entry since stored from other services only is not this service's to drop
                entries.asMap().computeIfPresent(key, (k, entry) -> entry.services.contains(service) ? null : entry);
            }
        }
    }

    private void index(String key, Entry entry) {
        for (String service : entry.services) {
            byService
                    .computeIfAbsent(service, s -> ConcurrentHashMap.newKeySet())
                    .add(key);
        }
    }

    /** Removal listener: forgets a gone entry's keys, unless a newer value now holds the key. */
    private void unindex(String key, Entry gone, RemovalCause cause) {
        if (gone == null || cause == RemovalCause.REPLACED) return;
        for (String service : gone.services) {
            Set<String> keys = byService.get(service);
            if (keys != null) keys.remove(key);
        }
        Entry current = entries.asMap().get(key);
        if (current != null) index(key, current);
    }

    void invalidateAll() {
        inFlight.clear();
        if (remote != null) {
            remote.bump(GLOBAL_EPOCH);
            return;
        }
        entries.invalidateAll();
    }

    /**
     * Forgets the parsed documents and, in memory, every entry. A shared {@code SPRING} cache is left
     * alone: each instance reloads on its own, and its storage keys carry the schema fingerprint, so
     * entries of another schema are never read.
     */
    @Override
    public void onSchemaReloaded() {
        inFlight.clear();
        entries.invalidateAll();
        shapes.invalidateAll();
        log.debug("GraphQL response cache emptied after schema reload");
    }

    void record(Outcome outcome) {
        counts.get(outcome).incrementAndGet();
        Counter counter = counters.get(outcome);
        if (counter != null) counter.increment();
    }

    long count(Outcome outcome) {
        return counts.get(outcome).get();
    }

    /** Entries held in memory; always 0 on {@code SPRING}, whose cache this instance cannot count. */
    long size() {
        entries.cleanUp();
        return entries.estimatedSize();
    }
}
