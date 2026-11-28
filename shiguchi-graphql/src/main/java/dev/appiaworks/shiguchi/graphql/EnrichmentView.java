package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Message;
import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import io.grpc.Metadata;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * A materialized view of enriched roots, kept current as the roots and the entities they join
 * change: the incremental counterpart of {@link Enricher#enrich}. It enriches every root it is fed
 * with the plan, records which entities each root was built from in a {@link DependencyIndex}, and
 * when one of those entities changes, writes the change through to the {@link DataLoaderCaches
 * cache}, finds the roots built from it, at any depth of the plan, refetches them and enriches them
 * again. Every result is an {@link Enriched} on {@link #output()}: write it under its root id to the
 * sink (an OpenSearch index, a table), with its {@link Enriched#version() version} as an external
 * version.
 *
 * <pre>{@code
 * EnrichmentView view = EnrichmentView.builder(enricher, enricher.fromSelection("Order", "{ id customer { name } }"))
 *         .roots(orders)                       // Flux<Order>
 *         .changes("Customer", customerChanges) // Flux<Change>
 *         .index(new RedisDependencyIndex(redis))
 *         .caches(caches)
 *         .build();
 * view.output().concatMap(sink::write).subscribe();
 * }</pre>
 *
 * <p><b>Changes.</b> {@link Builder#changes} takes the entity type as the plan's relationships name
 * it: the {@code loader_for} type of a relationship. For the children of a one-to-many relationship,
 * send the change of the group: the type is the loader name ({@code Book#by:authorId}) and the id
 * the parent key, as {@link EntityRef} documents. Changes are coalesced for {@link Builder#coalesce}
 * so a burst on one entity re-enriches each of its roots once.
 *
 * <p><b>Refetching roots.</b> A change re-enriches roots the view no longer holds, so it reads them
 * again: through {@link Builder#rootLoader}, else the root type's own batch loader ({@link
 * Enricher#loader}), else the {@link Builder#rootStore} copies; {@link Builder#build()} fails when
 * none applies. A root a refetch does not find is skipped.
 *
 * <p><b>Fan-out.</b> An entity more than {@link Builder#maxFanOut} roots are built from is not
 * propagated: the view emits an {@link Overflow} on {@link #overflow()} instead, for the caller to
 * handle in bulk (an {@code _update_by_query}, a scheduled {@link #reenrichAll()}).
 *
 * <p><b>Plan changes.</b> The index lives under the plan's {@link #fingerprint()}. After deploying a
 * new plan, run {@link #reenrichFrom(String)} with the previous fingerprint: it re-enriches every
 * root the old index knew under the new plan and drops the old entries, at {@link
 * Builder#reenrichPerSecond} roots a second.
 *
 * <p>Delivery is at least once: a crash between enriching and writing redoes the work on restart,
 * and two results for one root may reach the sink out of order, which the external version settles.
 * Subscribe to {@link #output()} once.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class EnrichmentView {

    /**
     * An entity whose change was not propagated because more than {@link Builder#maxFanOut} roots
     * are built from it.
     */
    public record Overflow(EntityRef ref, long dependents) {}

    private record Tagged(EntityRef ref, Long version) {}

    private final Enricher enricher;
    private final EnrichmentPlan plan;
    private final String rootType;
    private final String fingerprint;
    private final BatchLoader rootLoader;
    private final RootStore rootStore;
    private final Flux<?> roots;
    private final Flux<String> rootDeletes;
    private final List<Map.Entry<String, Flux<Change>>> changes;
    private final DependencyIndex index;
    private final DataLoaderCaches caches;
    private final Map<String, String> versionFields;
    private final String idField;
    private final Duration coalesce;
    private final int pageSize;
    private final long maxFanOut;
    private final int reenrichPerSecond;
    private final Metadata metadata;
    private final MeterRegistry meters;
    private final Counter missingRoots;
    private final Sinks.Many<Overflow> overflow = Sinks.many().multicast().directBestEffort();

    private EnrichmentView(Builder b, BatchLoader rootLoader) {
        this.enricher = b.enricher;
        this.plan = b.plan.withDependencies();
        this.rootType = b.plan.typeName();
        this.fingerprint = b.fingerprint != null ? b.fingerprint : fingerprint(b.plan);
        this.rootLoader = rootLoader;
        this.rootStore = b.rootStore;
        this.roots = b.roots;
        this.rootDeletes = b.rootDeletes;
        this.changes = List.copyOf(b.changes);
        this.index = b.index != null ? b.index : new InMemoryDependencyIndex();
        this.caches = b.caches;
        this.versionFields = Map.copyOf(b.versionFields);
        this.idField = b.idField;
        this.coalesce = b.coalesce;
        this.pageSize = b.pageSize;
        this.maxFanOut = b.maxFanOut;
        this.reenrichPerSecond = b.reenrichPerSecond;
        this.metadata = b.metadata;
        this.meters = b.meters;
        this.missingRoots = meters == null
                ? null
                : Counter.builder("shiguchi.enrich.view.missing.roots")
                        .description("Roots a change re-enriches that the root loader no longer finds")
                        .tag("type", rootType)
                        .register(meters);
    }

    /** A builder of a view enriching with {@code plan}; dependency tracking is turned on for it. */
    public static Builder builder(Enricher enricher, EnrichmentPlan plan) {
        return new Builder(enricher, plan);
    }

    /** The fingerprint the index entries of this view live under. */
    public String fingerprint() {
        return fingerprint;
    }

    /**
     * The fingerprint of {@code plan}: the first 16 hex digits of the SHA-256 of its {@link
     * EnrichmentPlan#toString()}, which lists its type, kept fields and joins at every depth.
     */
    public static String fingerprint(EnrichmentPlan plan) {
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256").digest(plan.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Every enriched or deleted root: the roots as they arrive, the root deletes, and the roots each
     * change re-enriches. Subscribe once; the view does its work while this is subscribed.
     */
    public Flux<Enriched> output() {
        Flux<Enriched> fromRoots = roots.bufferTimeout(pageSize, coalesce).concatMap(this::ingest);
        Flux<Enriched> fromDeletes = rootDeletes.concatMap(id -> index.remove(fingerprint, id)
                .then(rootStore == null ? Mono.empty() : rootStore.remove(id))
                .thenReturn(Enriched.deleted(id)));
        Flux<Enriched> fromChanges = Flux.merge(changes.stream()
                        .map(e -> e.getValue().map(c -> apply(e.getKey(), c)))
                        .toList())
                .bufferTimeout(pageSize, coalesce)
                .concatMap(this::propagate);
        return Flux.merge(fromRoots, fromDeletes, fromChanges);
    }

    /** The entities whose change was not propagated for exceeding {@link Builder#maxFanOut}. */
    public Flux<Overflow> overflow() {
        return overflow.asFlux();
    }

    /** Re-enriches every root in the index under this view's plan, at {@link Builder#reenrichPerSecond}. */
    public Flux<Enriched> reenrichAll() {
        return reenrich(fingerprint, false);
    }

    /**
     * Re-enriches every root recorded under {@code previousFingerprint} under this view's plan, then
     * drops its entries from the old fingerprint: the migration after a plan change.
     */
    public Flux<Enriched> reenrichFrom(String previousFingerprint) {
        Objects.requireNonNull(previousFingerprint, "previousFingerprint");
        return reenrich(previousFingerprint, !previousFingerprint.equals(fingerprint));
    }

    private Flux<Enriched> reenrich(String source, boolean dropSource) {
        return index.rootIds(source, null, pageSize)
                .expand(p -> p.next() == null ? Mono.empty() : index.rootIds(source, p.next(), pageSize))
                .filter(p -> !p.ids().isEmpty())
                .concatMap(p -> {
                    Map<String, Long> targets = new LinkedHashMap<>();
                    for (String id : p.ids()) targets.put(id, null);
                    Flux<Enriched> work = refetch(targets);
                    if (dropSource) {
                        work = work.concatWith(Flux.fromIterable(p.ids())
                                .concatMap(id -> index.remove(source, id))
                                .then(Mono.empty()));
                    }
                    long pause = p.ids().size() * 1000L / reenrichPerSecond;
                    return pause <= 0
                            ? work
                            : work.concatWith(
                                    Mono.delay(Duration.ofMillis(pause)).then(Mono.empty()));
                });
    }

    private Flux<Enriched> ingest(List<?> batch) {
        List<Map<String, Object>> items = new ArrayList<>(batch.size());
        List<String> ids = new ArrayList<>(batch.size());
        for (Object root : batch) {
            Map<String, Object> map = toMap(root);
            Object id = map.get(idField);
            if (id == null) {
                throw new IllegalArgumentException(
                        "A root of " + rootType + " has no '" + idField + "' field; set idField");
            }
            items.add(map);
            ids.add(String.valueOf(id));
        }
        Mono<Void> keep = Flux.range(0, items.size())
                .concatMap(i -> {
                    if (caches != null && caches.isCached(rootType)) caches.put(rootType, ids.get(i), items.get(i));
                    return rootStore == null ? Mono.empty() : rootStore.put(ids.get(i), items.get(i));
                })
                .then();
        return keep.thenMany(enrichAndIndex(items, ids, Map.of()));
    }

    private Tagged apply(String type, Change change) {
        if (caches != null) {
            if (change.deleted()) {
                caches.evict(type, change.id());
            } else if (change.entity() instanceof Message m) {
                caches.put(type, change.id(), m);
            } else {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) change.entity();
                caches.put(type, change.id(), map);
            }
        }
        return new Tagged(new EntityRef(type, change.id()), change.version());
    }

    private Flux<Enriched> propagate(List<Tagged> batch) {
        Map<EntityRef, Long> refs = new LinkedHashMap<>();
        for (Tagged t : batch) refs.merge(t.ref(), t.version() == null ? Long.MIN_VALUE : t.version(), Math::max);
        return Flux.fromIterable(refs.entrySet())
                .concatMap(e -> index.dependentCount(fingerprint, e.getKey()).flatMapMany(count -> {
                    String type = e.getKey().type();
                    if (meters != null) {
                        DistributionSummary.builder("shiguchi.enrich.view.fanout")
                                .description("Roots one entity change re-enriches")
                                .tag("type", type)
                                .register(meters)
                                .record(count);
                    }
                    if (count > maxFanOut) {
                        if (meters != null) {
                            Counter.builder("shiguchi.enrich.view.overflow")
                                    .description("Entity changes not propagated for exceeding max-fan-out")
                                    .tag("type", type)
                                    .register(meters)
                                    .increment();
                        }
                        overflow.emitNext(
                                new Overflow(e.getKey(), count),
                                Sinks.EmitFailureHandler.busyLooping(Duration.ofMillis(100)));
                        return Flux.empty();
                    }
                    Long version = e.getValue() == Long.MIN_VALUE ? null : e.getValue();
                    return dependents(e.getKey()).map(id -> new Tagged(new EntityRef(rootType, id), version));
                }))
                .collect(
                        LinkedHashMap<String, Long>::new,
                        (targets, t) -> targets.merge(
                                t.ref().id(), t.version() == null ? Long.MIN_VALUE : t.version(), Math::max))
                .flatMapMany(targets -> {
                    Map<String, Long> clean = new LinkedHashMap<>();
                    targets.forEach((id, v) -> clean.put(id, v == Long.MIN_VALUE ? null : v));
                    return refetch(clean);
                });
    }

    private Flux<String> dependents(EntityRef ref) {
        return index.dependents(fingerprint, ref, null, pageSize)
                .expand(p -> p.next() == null ? Mono.empty() : index.dependents(fingerprint, ref, p.next(), pageSize))
                .concatMapIterable(DependencyIndex.Page::ids);
    }

    /** Refetches {@code targets} (root id to the version of the change behind it) in pages and re-enriches them. */
    private Flux<Enriched> refetch(Map<String, Long> targets) {
        List<String> all = new ArrayList<>(targets.keySet());
        List<List<String>> pages = new ArrayList<>();
        for (int i = 0; i < all.size(); i += pageSize) pages.add(all.subList(i, Math.min(all.size(), i + pageSize)));
        return Flux.fromIterable(pages)
                .concatMap(page -> rootLoader
                        .loadMapped(List.copyOf(page), metadata)
                        .defaultIfEmpty(Map.of())
                        .flatMapMany(found -> {
                            List<Map<String, Object>> items = new ArrayList<>(page.size());
                            List<String> ids = new ArrayList<>(page.size());
                            for (String id : page) {
                                Map<String, Object> root = found.get(id);
                                if (root == null) {
                                    if (missingRoots != null) missingRoots.increment();
                                    continue;
                                }
                                items.add(root);
                                ids.add(id);
                            }
                            return enrichAndIndex(items, ids, targets);
                        }));
    }

    private Flux<Enriched> enrichAndIndex(
            List<Map<String, Object>> items, List<String> ids, Map<String, Long> versions) {
        if (items.isEmpty()) return Flux.empty();
        return enricher.enrich(plan, items, metadata)
                .flatMapMany(result -> Flux.range(0, ids.size()).concatMap(i -> {
                    String id = ids.get(i);
                    Map<String, Object> item =
                            i < result.items().size() ? result.items().get(i) : items.get(i);
                    Set<EntityRef> deps = result.dependencies().getOrDefault(i, Set.of());
                    List<Throwable> failures = result.failures().getOrDefault(i, List.of());
                    Long version = max(walk(item, plan, rootType, null), versions.get(id));
                    return index.replace(fingerprint, id, deps)
                            .thenReturn(new Enriched(id, item, version, failures, false));
                }));
    }

    private Long walk(Map<?, ?> item, EnrichmentPlan p, String type, Long acc) {
        String field = versionFields.get(type);
        if (field != null) acc = max(acc, version(item.get(field)));
        if (p == null) return acc;
        for (EnrichmentPlan.Join j : p.joins()) {
            EnrichmentPlan child = j.child();
            String childType = child != null && child.type() != null ? child.typeName() : j.name();
            Object value = item.get(j.name());
            if (value instanceof Map<?, ?> m) {
                acc = walk(m, child, childType, acc);
            } else if (value instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) acc = walk(m, child, childType, acc);
                }
            }
        }
        return acc;
    }

    /** A version field's value as a number: an integer, a numeric string, or an RFC 3339 timestamp in epoch millis. */
    static Long version(Object value) {
        if (value instanceof Number n) return n.longValue();
        if (value instanceof String s && !s.isEmpty()) {
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException notNumber) {
                try {
                    return OffsetDateTime.parse(s).toInstant().toEpochMilli();
                } catch (DateTimeParseException notTimestamp) {
                    return null;
                }
            }
        }
        return null;
    }

    private static Long max(Long a, Long b) {
        if (a == null) return b;
        if (b == null) return a;
        return Math.max(a, b);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toMap(Object root) {
        if (root instanceof Message m) return ProtoJson.defaults().toMap(m);
        if (root instanceof Map<?, ?> map) return (Map<String, Object>) map;
        throw new IllegalArgumentException("A root is a protobuf Message or a Map, not "
                + (root == null ? "null" : root.getClass().getName()));
    }

    /** Builds an {@link EnrichmentView}. */
    public static final class Builder {

        private final Enricher enricher;
        private final EnrichmentPlan plan;
        private BatchLoader rootLoader;
        private RootStore rootStore;
        private Flux<?> roots = Flux.empty();
        private Flux<String> rootDeletes = Flux.empty();
        private final List<Map.Entry<String, Flux<Change>>> changes = new ArrayList<>();
        private DependencyIndex index;
        private DataLoaderCaches caches;
        private final Map<String, String> versionFields = new HashMap<>();
        private String idField = "id";
        private Duration coalesce = Duration.ofSeconds(1);
        private int pageSize = 500;
        private long maxFanOut = 100_000;
        private int reenrichPerSecond = 1000;
        private Metadata metadata = new Metadata();
        private MeterRegistry meters;
        private String fingerprint;

        private Builder(Enricher enricher, EnrichmentPlan plan) {
            this.enricher = Objects.requireNonNull(enricher, "enricher");
            this.plan = Objects.requireNonNull(plan, "plan");
        }

        /** The loader that refetches roots by id when a change re-enriches them. */
        public Builder rootLoader(BatchLoader rootLoader) {
            this.rootLoader = Objects.requireNonNull(rootLoader, "rootLoader");
            return this;
        }

        /** Keeps the last copy of each root, and refetches from it when no root loader applies. */
        public Builder rootStore(RootStore rootStore) {
            this.rootStore = Objects.requireNonNull(rootStore, "rootStore");
            return this;
        }

        /** The roots, new or changed: protobuf messages or JSON-shaped maps carrying the {@link #idField}. */
        public Builder roots(Flux<?> roots) {
            this.roots = Objects.requireNonNull(roots, "roots");
            return this;
        }

        /** The ids of deleted roots: each forgets its index entries and emits {@link Enriched#deleted}. */
        public Builder rootDeletes(Flux<String> rootDeletes) {
            this.rootDeletes = Objects.requireNonNull(rootDeletes, "rootDeletes");
            return this;
        }

        /** The changes of the entities of {@code type}; call once per type. */
        public Builder changes(String type, Flux<Change> changes) {
            this.changes.add(
                    Map.entry(Objects.requireNonNull(type, "type"), Objects.requireNonNull(changes, "changes")));
            return this;
        }

        /** Where the dependencies live; an {@link InMemoryDependencyIndex} by default. */
        public Builder index(DependencyIndex index) {
            this.index = Objects.requireNonNull(index, "index");
            return this;
        }

        /** The caches changes write through to, and roots are put in when their type is cached. */
        public Builder caches(DataLoaderCaches caches) {
            this.caches = Objects.requireNonNull(caches, "caches");
            return this;
        }

        /**
         * The field holding {@code type}'s version, read from the enriched item at every level of the
         * plan; the field must be among the plan's kept fields.
         */
        public Builder versionField(String type, String field) {
            versionFields.put(Objects.requireNonNull(type, "type"), Objects.requireNonNull(field, "field"));
            return this;
        }

        /** The root field holding its id; {@code id} by default. */
        public Builder idField(String idField) {
            this.idField = Objects.requireNonNull(idField, "idField");
            return this;
        }

        /** How long roots and changes are gathered into one batch; 1 second by default. */
        public Builder coalesce(Duration coalesce) {
            if (coalesce == null || coalesce.isZero() || coalesce.isNegative()) {
                throw new IllegalArgumentException("coalesce must be positive");
            }
            this.coalesce = coalesce;
            return this;
        }

        /** The most roots enriched, refetched or paged in one go; 500 by default. */
        public Builder pageSize(int pageSize) {
            if (pageSize < 1) throw new IllegalArgumentException("pageSize must be positive");
            this.pageSize = pageSize;
            return this;
        }

        /** The most roots one change re-enriches before it becomes an {@link Overflow}; 100 000 by default. */
        public Builder maxFanOut(long maxFanOut) {
            if (maxFanOut < 1) throw new IllegalArgumentException("maxFanOut must be positive");
            this.maxFanOut = maxFanOut;
            return this;
        }

        /** The pace of {@link #reenrichAll()} and {@link #reenrichFrom}; 1000 roots a second by default. */
        public Builder reenrichPerSecond(int reenrichPerSecond) {
            if (reenrichPerSecond < 1) throw new IllegalArgumentException("reenrichPerSecond must be positive");
            this.reenrichPerSecond = reenrichPerSecond;
            return this;
        }

        /** The gRPC metadata every load carries. */
        public Builder metadata(Metadata metadata) {
            this.metadata = Objects.requireNonNull(metadata, "metadata");
            return this;
        }

        /** Where the view's meters register; none by default. */
        public Builder meterRegistry(MeterRegistry meters) {
            this.meters = Objects.requireNonNull(meters, "meters");
            return this;
        }

        /** Overrides the {@link EnrichmentView#fingerprint(EnrichmentPlan) plan's fingerprint}. */
        public Builder fingerprint(String fingerprint) {
            this.fingerprint = Objects.requireNonNull(fingerprint, "fingerprint");
            return this;
        }

        /**
         * The view.
         *
         * @throws IllegalStateException when no root loader applies: none given, the root type has no
         *     batch loader, and no root store is set
         */
        public EnrichmentView build() {
            BatchLoader loader = rootLoader;
            if (loader == null) loader = enricher.loader(plan.typeName()).orElse(null);
            if (loader == null && rootStore != null) loader = rootStore.asLoader();
            if (loader == null) {
                throw new IllegalStateException("No way to refetch " + plan.typeName()
                        + " roots: set rootLoader or rootStore, or declare a batch loader for the type");
            }
            return new EnrichmentView(this, loader);
        }
    }
}
