package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Message;
import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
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
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.util.retry.Retry;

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
 *         .name("orders")
 *         .roots(orders)                        // Flux<Order>
 *         .changes("Customer", customerChanges) // Flux<Change>
 *         .index(new RedisDependencyIndex(redis))   // dev.appiaworks.shiguchi.graphql.redis
 *         .caches(caches)
 *         .build();
 * view.output().concatMap(sink::write).subscribe();
 * }</pre>
 *
 * <p><b>Changes.</b> {@link Builder#changes(EntityRef.Kind, String, Flux)} names the changed
 * entities as {@link EntityRef} does: {@code changes("Customer", ...)} for the {@code loader_for}
 * type of a relationship, {@code changes(Kind.GROUP, "Book#by:authorId", ...)} for the children of a
 * one-to-many relationship (the id is the parent key), {@code changes(Kind.CUSTOM, "customer", ...)}
 * for a {@code joinWith} join. Changes are coalesced for {@link Builder#coalesce} so a burst on one
 * entity re-enriches each of its roots once; a change older than one already applied to the same
 * entity is skipped.
 *
 * <p><b>Ordering.</b> All work on one root (its upserts, its delete, the re-enriches changes cause)
 * runs in order on one of {@link Builder#partitions} lanes keyed by the root id. A change that lands
 * while a root is being enriched is caught when the enrichment completes: the view enriches the root
 * again when one of its dependencies changed in the meantime. Index writes are version-conditional
 * (see {@link DependencyIndex}), so a stale result never replaces a newer one, and a deleted root's
 * tombstone rejects a late re-enrich, also across instances sharing an index.
 *
 * <p><b>Failures.</b> A failing batch is retried ({@link Builder#retry}); when it keeps failing, its
 * roots are retried one by one, and a root that still fails comes out as {@link Enriched#failed()}
 * for a dead-letter queue. A join that fails inside an enrichment is judged by {@link
 * Builder#retryOn}: a transient failure (a backend outage) is retried the same way, and a root still
 * failing comes out as {@link Enriched#failed()} with its index entry left as it was, never as a
 * partial document that would overwrite a complete one; a permanent failure (a missing key, a
 * {@code NOT_FOUND}) comes out enriched, with its {@link Enriched#failures()}. The output does not
 * terminate on a bad root or a backend outage. Roots that are not a message of the plan's type or
 * have no id are skipped and counted.
 *
 * <p><b>Refetching roots.</b> A change re-enriches roots the view no longer holds, so it reads them
 * again: through {@link Builder#rootLoader}, else the root type's own batch loader ({@link
 * Enricher#loader}), else the {@link Builder#rootStore} copies; {@link Builder#build()} fails when
 * none applies. A root a refetch does not find is gone: it is counted, removed from the index and
 * emitted as {@link Enriched#deleted()} with a null version.
 *
 * <p><b>Fan-out.</b> An entity more than {@link Builder#maxFanOut} roots are built from is not
 * propagated: the view emits an {@link Overflow} on {@link #overflow()} instead, for the caller to
 * handle in bulk (an {@code _update_by_query}, a scheduled {@link #reenrichAll()}). Up to {@link
 * Builder#overflowBuffer} overflows wait for a slow subscriber; past that they are dropped and
 * counted.
 *
 * <p><b>Plan changes.</b> The index lives under the plan's {@link #fingerprint()}, which covers the
 * plan's joins and not its kept fields. With a {@link Builder#name}, the view records its fingerprint
 * under that name when {@link #output()} is subscribed, and when an earlier plan is not retired yet,
 * it re-enriches every root of that plan under the new one, at {@link Builder#reenrichPerSecond}
 * roots a second, and drops and retires the old entries only once every root came out of the output
 * without failing ({@link #reenrichFrom(String)} does the same by hand). A migration that fails or
 * is stopped keeps the old entries and resumes on the next start; a view whose plan is older than
 * the newest registered one does not migrate.
 *
 * <p>Enrichment loads run with the view's {@link Builder#metadata}, not a caller's: they bypass the
 * route authorization and the per-caller upstream credentials of the GraphQL endpoint. The plan is
 * fixed when the view is built.
 *
 * <p>Delivery is at least once: a crash between enriching and writing redoes the work on restart,
 * and two results for one root may reach the sink out of order, which the external version settles.
 * Subscribe to {@link #output()} once.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class EnrichmentView {

    private static final Logger log = LoggerFactory.getLogger(EnrichmentView.class);

    /** How many times one batch enriches again a root whose dependency changed while it was enriched. */
    private static final int MAX_RECHECKS = 3;

    /** How many recently changed entities the view remembers, for the recheck and the version skip. */
    private static final int RECENT_CHANGES = 65_536;

    /**
     * An entity whose change was not propagated because more than {@link Builder#maxFanOut} roots
     * are built from it.
     */
    public record Overflow(EntityRef ref, long dependents) {}

    /** One unit of work on one root. */
    private sealed interface Op permits Ingest, Delete, Reenrich {
        String id();
    }

    /** The root arrived, new or changed; {@code version} is the change's, null when it had none. */
    private record Ingest(String id, Map<String, Object> root, Long version) implements Op {}

    /** The root is gone. */
    private record Delete(String id, Long version) implements Op {}

    /**
     * A dependency of the root changed: refetch and enrich it again. {@code done}, when set, completes
     * with false when the root comes out {@link Enriched#failed() failed}, true otherwise.
     */
    private record Reenrich(String id, CompletableFuture<Boolean> done) implements Op {
        Reenrich(String id) {
            this(id, null);
        }
    }

    /** A root about to be enriched. */
    private record Target(String id, Map<String, Object> root, Long version, boolean revive) {}

    /** When an entity last changed, by the view's change sequence, and the change's version. */
    private record Seen(long seq, Long version) {}

    private final Enricher enricher;
    private final EnrichmentPlan plan;
    private final String rootType;
    private final String fingerprint;
    private final String name;
    private final BatchLoader rootLoader;
    private final RootStore rootStore;
    private final Flux<?> roots;
    private final Flux<Change> rootChanges;
    private final Flux<String> rootDeletes;
    private final List<Map.Entry<EntityRef, Flux<Change>>> changes;
    private final DependencyIndex index;
    private final DataLoaderCaches caches;
    private final Map<String, String> versionFields;
    private final String idField;
    private final Duration coalesce;
    private final int pageSize;
    private final int partitions;
    private final long maxFanOut;
    private final int reenrichPerSecond;
    private final int maxRetries;
    private final Duration minBackoff;
    private final Predicate<Throwable> retryOn;
    private final Metadata metadata;
    private final ProtoJson protoJson;
    private final MeterRegistry meters;
    private final Counter missingRoots;
    private final Counter invalidRoots;
    private final Counter failedRoots;
    private final Counter failedPropagations;
    private final Counter staleWrites;
    private final Counter overflowDropped;
    private final Map<String, DistributionSummary> fanout = new ConcurrentHashMap<>();
    private final Map<String, Counter> overflows = new ConcurrentHashMap<>();
    private final Sinks.Many<Overflow> overflow;
    private final Sinks.Many<Op> requests = Sinks.many().unicast().onBackpressureBuffer();
    private final AtomicBoolean subscribed = new AtomicBoolean();
    private final AtomicLong seq = new AtomicLong();
    /** The newest sequence the recent-change memory has forgotten; guarded by {@link #recent}. */
    private long evictedFloor;

    private final LinkedHashMap<EntityRef, Seen> recent = new LinkedHashMap<>(1024, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<EntityRef, Seen> eldest) {
            if (size() <= RECENT_CHANGES) return false;
            evictedFloor = Math.max(evictedFloor, eldest.getValue().seq());
            return true;
        }
    };

    private EnrichmentView(Builder b, BatchLoader rootLoader, Map<String, String> versionFields) {
        this.enricher = b.enricher;
        this.plan = b.plan.withDependencies();
        this.rootType = b.plan.typeName();
        this.fingerprint = b.fingerprint != null ? b.fingerprint : fingerprint(b.plan);
        this.name = b.name;
        this.rootLoader = rootLoader;
        this.rootStore = b.rootStore;
        this.roots = b.roots;
        this.rootChanges = b.rootChanges;
        this.rootDeletes = b.rootDeletes;
        this.changes = List.copyOf(b.changes);
        this.index = b.index != null ? b.index : new InMemoryDependencyIndex();
        this.caches = b.caches;
        this.versionFields = Map.copyOf(versionFields);
        this.idField = b.idField;
        this.coalesce = b.coalesce;
        this.pageSize = b.pageSize;
        this.partitions = b.partitions;
        this.maxFanOut = b.maxFanOut;
        this.reenrichPerSecond = b.reenrichPerSecond;
        this.maxRetries = b.maxRetries;
        this.minBackoff = b.minBackoff;
        this.retryOn = b.retryOn;
        this.metadata = b.metadata;
        this.protoJson = b.protoJson;
        this.meters = b.meters;
        this.overflow = Sinks.many().multicast().onBackpressureBuffer(b.overflowBuffer, false);
        this.missingRoots = counter("missing.roots", "Roots a change re-enriches that the root loader no longer finds");
        this.invalidRoots =
                counter("invalid.roots", "Roots skipped for not being a message of the plan's type or having no id");
        this.failedRoots =
                counter("failed.roots", "Roots the view gave up on after retrying, emitted as Enriched.failed");
        this.failedPropagations = counter(
                "failed.propagations",
                "Entity changes whose roots were not all re-enriched because the index kept failing");
        this.staleWrites = counter("stale", "Results and deletes the index rejected as older than what it holds");
        this.overflowDropped = counter("overflow.dropped", "Overflows dropped because the overflow subscriber lagged");
    }

    private Counter counter(String suffix, String description) {
        return meters == null
                ? null
                : Counter.builder("shiguchi.enrich.view." + suffix)
                        .description(description)
                        .tag("type", rootType)
                        .register(meters);
    }

    private static void increment(Counter counter) {
        if (counter != null) counter.increment();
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
     * The fingerprint of {@code plan}: the first 16 hex digits of the SHA-256 of its join shape: the
     * root type and, at every depth, each join's name, key field, cardinality, loader and child batch
     * key. The kept fields are not part of it, so selecting another field keeps the index.
     */
    public static String fingerprint(EnrichmentPlan plan) {
        StringBuilder shape = new StringBuilder();
        shape(plan, shape);
        try {
            byte[] digest =
                    MessageDigest.getInstance("SHA-256").digest(shape.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void shape(EnrichmentPlan p, StringBuilder out) {
        out.append(p.type() == null ? "?" : p.type().getFullName()).append('{');
        for (EnrichmentPlan.Join j : p.joins()) {
            out.append(j.name())
                    .append('|')
                    .append(j.keyField())
                    .append('|')
                    .append(j.many())
                    .append('|')
                    .append(j.idList())
                    .append('|')
                    .append(j.loaderName())
                    .append('|')
                    .append(j.childKey())
                    .append('|')
                    .append(j.custom() != null)
                    .append(':');
            if (j.child() != null) shape(j.child(), out);
            out.append(';');
        }
        out.append('}');
    }

    /**
     * Every enriched, deleted or failed root: the roots as they arrive, the root deletes, and the
     * roots each change re-enriches. Subscribe once; the view does its work while this is subscribed.
     * It does not terminate on errors: a root that keeps failing comes out as {@link
     * Enriched#failed()}. It never completes either, even when the root and change streams do, since
     * {@link #reenrichAll()} and the plan migration feed it too: subscribe to it and cancel it to stop
     * the view, never {@code blockLast()} it.
     */
    public Flux<Enriched> output() {
        if (!subscribed.compareAndSet(false, true)) {
            return Flux.error(new IllegalStateException("EnrichmentView.output() is subscribed once"));
        }
        Flux<Op> ingests = roots.<Op>handle((root, sink) -> {
            Ingest ingest = parse(root);
            if (ingest != null) sink.next(ingest);
        });
        Flux<Op> fromRootChanges = rootChanges.<Op>handle((change, sink) -> {
            if (change.deleted()) {
                sink.next(new Delete(change.id(), change.version()));
                return;
            }
            try {
                sink.next(new Ingest(change.id(), toMap(change.entity(), plan.type()), change.version()));
            } catch (IllegalArgumentException e) {
                increment(invalidRoots);
                log.warn("Skipping root change {} of {}: {}", change.id(), rootType, e.getMessage());
            }
        });
        Flux<Op> deletes = rootDeletes.map(id -> new Delete(id, null));
        List<Flux<EntityRef>> changeStreams = new ArrayList<>();
        for (Map.Entry<EntityRef, Flux<Change>> e : changes) {
            changeStreams.add(e.getValue().<EntityRef>handle((c, sink) -> {
                EntityRef ref = applySafely(e.getKey(), c);
                if (ref != null) sink.next(ref);
            }));
        }
        Flux<Op> fromChanges = Flux.merge(changeStreams)
                .bufferTimeout(pageSize, coalesce, true)
                .concatMap(this::propagateSafely);
        Flux<Op> work = Flux.merge(ingests, fromRootChanges, deletes, fromChanges, requests.asFlux());
        Flux<Enriched> lanes = work.groupBy(op -> Math.floorMod(op.id().hashCode(), partitions))
                .flatMap(
                        lane -> lane.bufferTimeout(pageSize, coalesce, true)
                                .concatMap(batch -> track(batch, processSafely(batch))),
                        partitions);
        return Flux.merge(lanes, migrate().thenMany(Flux.<Enriched>empty()));
    }

    /**
     * Registers the plan under the view's name and migrates from every earlier plan not retired yet,
     * oldest first. A superseded plan (a newer one is registered) migrates nothing. Runs inside {@link
     * #output()}, so cancelling the output stops it as a crash would: the next start resumes it.
     */
    private Mono<Void> migrate() {
        if (name == null) return Mono.empty();
        return index.registerFingerprint(name, fingerprint)
                .onErrorResume(e -> {
                    log.error("Registering the fingerprint of view {} failed", name, e);
                    return Mono.empty();
                })
                .flatMapMany(Flux::fromIterable)
                .concatMap(from -> {
                    log.info(
                            "View {} changed plan {} -> {}; re-enriching the previous plan's roots",
                            name,
                            from,
                            fingerprint);
                    return reenrichFrom(from).onErrorResume(e -> {
                        log.error(
                                "Migrating view {} from plan {} failed; its index is kept and the next start"
                                        + " resumes the migration",
                                name,
                                from,
                                e);
                        return Mono.empty();
                    });
                })
                .then();
    }

    /**
     * Completes the waiters of the batch's tracked re-enriches as its roots come out: false for a
     * failed root, true for any other result and for a root that produced none (a stale write the
     * index already holds newer).
     */
    private static Flux<Enriched> track(List<Op> batch, Flux<Enriched> out) {
        Map<String, List<CompletableFuture<Boolean>>> waiters = new HashMap<>();
        for (Op op : batch) {
            if (op instanceof Reenrich r && r.done() != null) {
                waiters.computeIfAbsent(r.id(), id -> new ArrayList<>()).add(r.done());
            }
        }
        if (waiters.isEmpty()) return out;
        return out.doOnNext(e -> {
                    List<CompletableFuture<Boolean>> done = waiters.remove(e.rootId());
                    if (done != null) done.forEach(f -> f.complete(!e.failed()));
                })
                .doOnComplete(() -> waiters.values().forEach(done -> done.forEach(f -> f.complete(true))));
    }

    /** The entities whose change was not propagated for exceeding {@link Builder#maxFanOut}. */
    public Flux<Overflow> overflow() {
        return overflow.asFlux();
    }

    /**
     * Re-enriches every root in the index under this view's plan, at {@link
     * Builder#reenrichPerSecond}: the results come out on {@link #output()}. The result is the number
     * of roots queued.
     */
    public Mono<Long> reenrichAll() {
        return pages(fingerprint)
                .concatMap(ids -> {
                    for (String id : ids) request(new Reenrich(id));
                    return pace(Mono.just((long) ids.size()), ids.size());
                })
                .reduce(0L, Long::sum);
    }

    /**
     * Re-enriches every root recorded under {@code previousFingerprint} under this view's plan: the
     * migration after a plan change. It goes a page at a time and waits for each page's roots to come
     * out of {@link #output()}, which must be subscribed. Only when every root came out (enriched,
     * deleted, or with permanent failures) does it drop the old fingerprint's entries and, for a
     * {@link Builder#name named} view, {@link DependencyIndex#retireFingerprint retire} it; when any
     * root came out {@link Enriched#failed() failed}, it fails and keeps the old entries, so running
     * it again (or the next start of a named view) resumes the migration. The result is the number of
     * roots re-enriched.
     */
    public Mono<Long> reenrichFrom(String previousFingerprint) {
        Objects.requireNonNull(previousFingerprint, "previousFingerprint");
        if (previousFingerprint.equals(fingerprint)) return reenrichAll();
        Mono<Long> migrated = pages(previousFingerprint)
                .concatMap(ids -> {
                    List<CompletableFuture<Boolean>> done = new ArrayList<>(ids.size());
                    for (String id : ids) {
                        CompletableFuture<Boolean> f = new CompletableFuture<>();
                        done.add(f);
                        request(new Reenrich(id, f));
                    }
                    Mono<Long> page = Flux.fromIterable(done)
                            .concatMap(f -> Mono.fromFuture(f, true))
                            .filter(ok -> !ok)
                            .count()
                            .flatMap(failed -> failed == 0
                                    ? Mono.just((long) ids.size())
                                    : Mono.error(new IllegalStateException(failed + " roots of plan "
                                            + previousFingerprint + " failed to re-enrich; its index is kept")));
                    return pace(page, ids.size());
                })
                .reduce(0L, Long::sum);
        Mono<Void> retire = name == null ? Mono.empty() : index.retireFingerprint(name, previousFingerprint);
        // Drop before retire: a crash in between finds nothing left to migrate on the next start.
        return migrated.flatMap(
                n -> index.drop(previousFingerprint).then(retire).thenReturn(n));
    }

    private Flux<List<String>> pages(String source) {
        return index.rootIds(source, null, pageSize)
                .expand(p -> p.next() == null ? Mono.empty() : index.rootIds(source, p.next(), pageSize))
                .map(DependencyIndex.Page::ids)
                .filter(ids -> !ids.isEmpty());
    }

    private Mono<Long> pace(Mono<Long> page, int size) {
        long pause = size * 1000L / reenrichPerSecond;
        return pause <= 0 ? page : page.delayElement(Duration.ofMillis(pause));
    }

    private void request(Op op) {
        requests.emitNext(op, Sinks.EmitFailureHandler.busyLooping(Duration.ofSeconds(5)));
    }

    /** A root as an {@link Ingest}, or null (counted) when it is not usable. */
    private Ingest parse(Object root) {
        try {
            Map<String, Object> map = toMap(root, plan.type());
            Object id = map.get(idField);
            if (id == null || id.toString().isBlank()) {
                throw new IllegalArgumentException("it has no '" + idField + "' field; set idField");
            }
            return new Ingest(id.toString(), map, null);
        } catch (IllegalArgumentException e) {
            increment(invalidRoots);
            log.warn("Skipping a root of {}: {}", rootType, e.getMessage());
            return null;
        }
    }

    private EntityRef applySafely(EntityRef stream, Change change) {
        try {
            return apply(stream, change);
        } catch (RuntimeException e) {
            log.warn("Skipping change {} of {}: {}", change.id(), stream.name(), e.toString());
            return null;
        }
    }

    /**
     * Writes a change through to the cache and records it; null when it is older than a change
     * already applied to the same entity.
     */
    private EntityRef apply(EntityRef stream, Change change) {
        EntityRef ref = EntityRef.of(stream.kind(), stream.name(), change.id());
        synchronized (recent) {
            Seen last = recent.get(ref);
            if (last != null
                    && change.version() != null
                    && last.version() != null
                    && change.version() < last.version()) {
                return null;
            }
        }
        if (caches != null && ref.kind() == EntityRef.Kind.ENTITY) {
            if (change.deleted()) {
                caches.evict(ref.name(), change.id());
            } else {
                caches.put(ref.name(), change.id(), toMap(change.entity(), null));
            }
        }
        long at = seq.incrementAndGet();
        synchronized (recent) {
            Seen last = recent.get(ref);
            Long version = last == null ? change.version() : max(last.version(), change.version());
            recent.put(ref, new Seen(at, version));
        }
        return ref;
    }

    /** True when one of {@code deps} changed after {@code since}, or the view cannot tell. */
    private boolean changedSince(long since, Set<EntityRef> deps) {
        if (seq.get() == since) return false;
        synchronized (recent) {
            if (evictedFloor > since) return true;
            for (EntityRef ref : deps) {
                Seen seen = recent.get(ref);
                if (seen != null && seen.seq() > since) return true;
            }
        }
        return false;
    }

    /**
     * The re-enriches a batch of changes causes, streamed: each entity's dependents are paged as the
     * lanes take them, each page read retried on its own, and duplicates dropped within a window of
     * {@link Builder#pageSize} ids, so memory stays bounded however many roots an entity feeds. An
     * entity whose pages keep failing is logged and counted ({@code failed.propagations}); the roots
     * already queued for it are re-enriched, the others wait for the entity's next change, and the
     * other entities of the batch go on. Never fails.
     */
    private Flux<Op> propagateSafely(List<EntityRef> batch) {
        return Flux.fromIterable(new LinkedHashSet<>(batch))
                .concatMap(ref -> propagate(ref).onErrorResume(e -> {
                    increment(failedPropagations);
                    log.error(
                            "Propagating the change of {} failed; some of its {} roots were not re-enriched",
                            ref,
                            rootType,
                            unwrap(e));
                    return Flux.empty();
                }))
                .buffer(pageSize)
                .concatMapIterable(LinkedHashSet::new)
                .map(Reenrich::new);
    }

    private Flux<String> propagate(EntityRef ref) {
        return index.dependentCount(fingerprint, ref).retryWhen(retry()).flatMapMany(count -> {
            if (meters != null) {
                fanout.computeIfAbsent(
                                ref.name(),
                                n -> DistributionSummary.builder("shiguchi.enrich.view.fanout")
                                        .description("Roots one entity change re-enriches")
                                        .tag("type", n)
                                        .register(meters))
                        .record(count);
            }
            if (count > maxFanOut) {
                if (meters != null) {
                    overflows
                            .computeIfAbsent(
                                    ref.name(),
                                    n -> Counter.builder("shiguchi.enrich.view.overflow")
                                            .description("Entity changes not propagated for exceeding max-fan-out")
                                            .tag("type", n)
                                            .register(meters))
                            .increment();
                }
                if (overflow.tryEmitNext(new Overflow(ref, count)).isFailure()) increment(overflowDropped);
                return Flux.<String>empty();
            }
            return dependents(ref);
        });
    }

    private Flux<String> dependents(EntityRef ref) {
        return dependentsPage(ref, null)
                .expand(p -> p.next() == null ? Mono.empty() : dependentsPage(ref, p.next()))
                .concatMapIterable(DependencyIndex.Page::ids);
    }

    private Mono<DependencyIndex.Page> dependentsPage(EntityRef ref, String cursor) {
        return Mono.defer(() -> index.dependents(fingerprint, ref, cursor, pageSize))
                .retryWhen(retry());
    }

    private Retry retry() {
        return Retry.backoff(maxRetries, minBackoff).filter(retryOn);
    }

    private static Throwable unwrap(Throwable e) {
        return Exceptions.isRetryExhausted(e) && e.getCause() != null ? e.getCause() : e;
    }

    /**
     * Processes one batch of a lane; never fails. A failing batch is retried, then split into its
     * roots, and a root that keeps failing comes out as {@link Enriched#failed()}.
     */
    private Flux<Enriched> processSafely(List<Op> batch) {
        List<Op> ops = collapse(batch);
        return Flux.defer(() -> process(ops))
                .collectList()
                .retryWhen(retry())
                .flatMapIterable(out -> out)
                .onErrorResume(e -> {
                    if (ops.size() > 1) {
                        return Flux.fromIterable(ops).concatMap(op -> processSafely(List.of(op)));
                    }
                    Throwable cause = unwrap(e);
                    String id = ops.getFirst().id();
                    increment(failedRoots);
                    log.warn("Giving up on root {} of {}: {}", id, rootType, cause.toString());
                    EnrichmentException failure = cause instanceof EnrichmentException ee
                            ? ee
                            : new EnrichmentException("", id, "Enriching root " + id + " failed: " + cause, cause);
                    return Flux.just(Enriched.failed(id, List.of(failure)));
                });
    }

    /** The batch with one op per root: the last upsert or delete wins, a re-enrich only adds. */
    private static List<Op> collapse(List<Op> batch) {
        Map<String, Op> byId = new LinkedHashMap<>();
        for (Op op : batch) {
            byId.merge(op.id(), op, (previous, next) -> next instanceof Reenrich ? previous : next);
        }
        return new ArrayList<>(byId.values());
    }

    private Flux<Enriched> process(List<Op> ops) {
        List<Delete> deletes = new ArrayList<>();
        List<Ingest> ingests = new ArrayList<>();
        List<String> reenrich = new ArrayList<>();
        for (Op op : ops) {
            switch (op) {
                case Delete d -> deletes.add(d);
                case Ingest i -> ingests.add(i);
                case Reenrich r -> reenrich.add(r.id());
            }
        }
        Flux<Enriched> deleted = Flux.fromIterable(deletes).concatMap(this::delete);
        Mono<List<Target>> kept = Mono.defer(() -> keep(ingests));
        return deleted.concatWith(kept.flatMapMany(upserts -> refetch(reenrich).flatMapMany(found -> {
            List<Target> all = new ArrayList<>(upserts.size() + found.targets().size());
            all.addAll(upserts);
            all.addAll(found.targets());
            return Flux.fromIterable(found.missing())
                    .concatMap(id -> delete(new Delete(id, null)))
                    .concatWith(Flux.defer(() -> enrich(all, 0)));
        })));
    }

    /**
     * Keeps the raw copy of each upserted root, version-conditionally, before enriching it, and
     * returns the roots to enrich: an upsert older than the stored copy is stale, counted and dropped,
     * so a late v1 never replaces v2 (the index would reject its result anyway). The copy is written
     * before the index on purpose: a crash in between leaves at worst an orphan copy, never an index
     * entry without one, which a later refetch would read as a delete.
     */
    private Mono<List<Target>> keep(List<Ingest> ingests) {
        if (ingests.isEmpty()) return Mono.just(List.of());
        Map<String, Map<String, Object>> copies = new LinkedHashMap<>();
        Map<String, Long> versions = new HashMap<>();
        for (Ingest i : ingests) {
            copies.put(i.id(), i.root());
            Long version = rootVersion(i.root(), i.version());
            if (version != null) versions.put(i.id(), version);
        }
        Mono<Set<String>> applied = rootStore == null ? Mono.just(copies.keySet()) : rootStore.putAll(copies, versions);
        return applied.map(written -> {
            List<Target> targets = new ArrayList<>(ingests.size());
            for (Ingest i : ingests) {
                if (!written.contains(i.id())) {
                    increment(staleWrites);
                    continue;
                }
                if (caches != null && caches.isCached(rootType)) caches.put(rootType, i.id(), i.root());
                targets.add(new Target(i.id(), i.root(), i.version(), true));
            }
            return targets;
        });
    }

    /** A root's version: its version field's, else {@code fallback} (the change's). */
    private Long rootVersion(Map<String, Object> root, Long fallback) {
        String rootField = versionFields.get(rootType);
        Long version = rootField == null ? null : version(root.get(rootField));
        return version != null ? version : fallback;
    }

    private Flux<Enriched> delete(Delete d) {
        return index.remove(fingerprint, d.id(), d.version()).flatMapMany(applied -> {
            if (!applied) {
                increment(staleWrites);
                return Flux.<Enriched>empty();
            }
            if (caches != null && caches.isCached(rootType)) caches.evict(rootType, d.id());
            Mono<Void> forget = rootStore == null ? Mono.empty() : rootStore.remove(d.id());
            return forget.thenReturn(Enriched.deleted(d.id(), d.version()));
        });
    }

    /** What a refetch found, and the ids it did not. */
    private record Refetched(List<Target> targets, List<String> missing) {}

    /**
     * Refetches {@code ids} in pages. A root not found is gone: it is counted, and deleted as a
     * {@link Delete} without a version would be, so the sink gets an {@link Enriched#deleted()}.
     */
    private Mono<Refetched> refetch(List<String> ids) {
        if (ids.isEmpty()) return Mono.just(new Refetched(List.of(), List.of()));
        List<List<String>> pages = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += pageSize) {
            pages.add(List.copyOf(ids.subList(i, Math.min(ids.size(), i + pageSize))));
        }
        List<Target> found = new ArrayList<>(ids.size());
        List<String> missing = new ArrayList<>();
        return Flux.fromIterable(pages)
                .concatMap(page -> rootLoader
                        .loadMapped(page, metadata)
                        .defaultIfEmpty(Map.of())
                        .doOnNext(loaded -> {
                            for (String id : page) {
                                Map<String, Object> root = loaded.get(id);
                                if (root == null) {
                                    increment(missingRoots);
                                    missing.add(id);
                                } else {
                                    found.add(new Target(id, root, null, false));
                                }
                            }
                        }))
                .then(Mono.fromSupplier(() -> new Refetched(List.copyOf(found), List.copyOf(missing))));
    }

    /** Enriches {@code targets}, records their dependencies, and rechecks the ones a change raced. */
    private Flux<Enriched> enrich(List<Target> targets, int attempt) {
        return enrich(targets, attempt, false);
    }

    /**
     * Enriches {@code targets}. A root with a transient failure (one whose cause {@link
     * Builder#retryOn} matches, such as a backend outage) is neither indexed nor emitted: emitting it
     * would replace a complete document with a partial one. Those roots are enriched again as one
     * batch, with the {@link Builder#retry} backoff, and come out as {@link Enriched#failed()} when
     * the retries run out, leaving the index as it was. With {@code strict}, any transient failure
     * fails the whole call with {@link TransientFailures} before anything is written, which is what
     * the retry of those roots needs.
     */
    private Flux<Enriched> enrich(List<Target> targets, int attempt, boolean strict) {
        if (targets.isEmpty()) return Flux.empty();
        List<Map<String, Object>> items = new ArrayList<>(targets.size());
        for (Target t : targets) items.add(t.root());
        long start = seq.get();
        return enricher.enrich(plan, items, metadata).flatMapMany(result -> {
            List<Target> done = new ArrayList<>(targets.size());
            List<DependencyIndex.Replace> replaces = new ArrayList<>(targets.size());
            List<Enriched> outputs = new ArrayList<>(targets.size());
            List<Target> transients = new ArrayList<>();
            Map<String, List<EnrichmentException>> transientFailures = new LinkedHashMap<>();
            String rootField = versionFields.get(rootType);
            for (int i = 0; i < targets.size(); i++) {
                Target t = targets.get(i);
                List<EnrichmentException> failures = result.failures().getOrDefault(i, List.of());
                if (anyTransient(failures)) {
                    transients.add(t);
                    transientFailures.put(t.id(), failures);
                    continue;
                }
                Map<String, Object> item =
                        i < result.items().size() ? result.items().get(i) : t.root();
                Set<EntityRef> deps = result.dependencies().getOrDefault(i, Set.of());
                Object raw = rootField == null ? null : t.root().get(rootField);
                Long rootVersion = rootVersion(t.root(), t.version());
                Long version =
                        isTimestamp(raw) ? max(rootVersion, dependencyTimestamps(item, plan, null)) : rootVersion;
                done.add(t);
                replaces.add(DependencyIndex.Replace.of(t.id(), rootVersion, deps, t.revive()));
                outputs.add(Enriched.of(t.id(), item, version, failures));
            }
            if (strict && !transients.isEmpty()) return Flux.error(new TransientFailures(transientFailures));
            return record(done, replaces, outputs, start, attempt)
                    .concatWith(Flux.defer(() -> retryTransient(transients, transientFailures, attempt)));
        });
    }

    /** Writes the dependency sets of {@code done} and emits the outputs the index accepted. */
    private Flux<Enriched> record(
            List<Target> done,
            List<DependencyIndex.Replace> replaces,
            List<Enriched> outputs,
            long start,
            int attempt) {
        if (done.isEmpty()) return Flux.empty();
        return index.replaceAll(fingerprint, replaces).flatMapMany(applied -> {
            List<Enriched> out = new ArrayList<>(done.size());
            List<Target> again = new ArrayList<>();
            for (int i = 0; i < done.size(); i++) {
                if (i >= applied.size() || !Boolean.TRUE.equals(applied.get(i))) {
                    increment(staleWrites);
                    continue;
                }
                if (attempt < MAX_RECHECKS
                        && changedSince(start, replaces.get(i).dependencies())) {
                    Target t = done.get(i);
                    again.add(new Target(t.id(), t.root(), t.version(), false));
                    continue;
                }
                out.add(outputs.get(i));
            }
            return Flux.fromIterable(out).concatWith(Flux.defer(() -> enrich(again, attempt + 1)));
        });
    }

    /**
     * Enriches again the roots that failed transiently, as one batch, until none does or the
     * retries run out; then each root still failing comes out as {@link Enriched#failed()} with its
     * last failures, and the index keeps what it had.
     */
    private Flux<Enriched> retryTransient(
            List<Target> targets, Map<String, List<EnrichmentException>> failures, int attempt) {
        if (targets.isEmpty()) return Flux.empty();
        // the first pass was attempt one: wait one backoff, then retry with the backoff doubling from there
        Flux<Enriched> again = maxRetries == 0
                ? Flux.error(new TransientFailures(failures))
                : Mono.delay(minBackoff).thenMany(Flux.defer(() -> enrich(targets, attempt, true)));
        return again.collectList()
                .retryWhen(Retry.backoff(Math.max(0, maxRetries - 1), minBackoff.multipliedBy(2))
                        .filter(TransientFailures.class::isInstance))
                .flatMapIterable(out -> out)
                .onErrorResume(e -> unwrap(e) instanceof TransientFailures, e -> {
                    Map<String, List<EnrichmentException>> last = ((TransientFailures) unwrap(e)).failures;
                    List<Enriched> gaveUp = new ArrayList<>(last.size());
                    for (Map.Entry<String, List<EnrichmentException>> f : last.entrySet()) {
                        increment(failedRoots);
                        log.warn(
                                "Giving up on root {} of {} after transient failures: {}",
                                f.getKey(),
                                rootType,
                                f.getValue().getFirst().toString());
                        gaveUp.add(Enriched.failed(f.getKey(), f.getValue()));
                    }
                    return Flux.fromIterable(gaveUp);
                });
    }

    /** Whether one of {@code failures} has a cause {@link Builder#retryOn} retries. */
    private boolean anyTransient(List<EnrichmentException> failures) {
        for (EnrichmentException f : failures) {
            if (f.getCause() != null && retryOn.test(f.getCause())) return true;
        }
        return false;
    }

    /** The roots of a batch still failing transiently, with their failures; internal to the retry. */
    private static final class TransientFailures extends RuntimeException {
        final transient Map<String, List<EnrichmentException>> failures;

        TransientFailures(Map<String, List<EnrichmentException>> failures) {
            super("transient enrichment failures", null, false, false);
            this.failures = failures;
        }
    }

    /** The latest RFC 3339 timestamp among the dependencies' version fields, below the root. */
    private Long dependencyTimestamps(Map<?, ?> item, EnrichmentPlan p, Long acc) {
        for (EnrichmentPlan.Join j : p.joins()) {
            EnrichmentPlan child = j.child();
            String childType = child != null && child.type() != null ? child.typeName() : j.name();
            Object value = item.get(j.name());
            List<?> values = value instanceof List<?> list ? list : value == null ? List.of() : List.of(value);
            for (Object o : values) {
                if (!(o instanceof Map<?, ?> m)) continue;
                String field = versionFields.get(childType);
                if (field != null && isTimestamp(m.get(field))) acc = max(acc, version(m.get(field)));
                if (child != null) acc = dependencyTimestamps(m, child, acc);
            }
        }
        return acc;
    }

    private static boolean isTimestamp(Object value) {
        if (!(value instanceof String s) || s.isEmpty()) return false;
        try {
            OffsetDateTime.parse(s);
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /**
     * A version field's value as a number: an integer, a numeric string, or an RFC 3339 timestamp in
     * epoch millis.
     */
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

    /** {@code value} as a JSON-shaped map; a message must be of {@code type} when it is set. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> toMap(Object value, Descriptor type) {
        if (value instanceof Message m) {
            if (type != null && !m.getDescriptorForType().getFullName().equals(type.getFullName())) {
                throw new IllegalArgumentException("it is a "
                        + m.getDescriptorForType().getFullName() + ", the plan enriches " + type.getFullName());
            }
            return protoJson.toMap(m);
        }
        if (value instanceof Map<?, ?> map) return (Map<String, Object>) map;
        throw new IllegalArgumentException("it is neither a protobuf Message nor a Map: "
                + (value == null ? "null" : value.getClass().getName()));
    }

    /** Builds an {@link EnrichmentView}. */
    public static final class Builder {

        private final Enricher enricher;
        private final EnrichmentPlan plan;
        private String name;
        private BatchLoader rootLoader;
        private RootStore rootStore;
        private Flux<?> roots = Flux.empty();
        private Flux<Change> rootChanges = Flux.empty();
        private Flux<String> rootDeletes = Flux.empty();
        private final List<Map.Entry<EntityRef, Flux<Change>>> changes = new ArrayList<>();
        private DependencyIndex index;
        private DataLoaderCaches caches;
        private final Map<String, String> versionFields = new HashMap<>();
        private String idField = "id";
        private Duration coalesce = Duration.ofSeconds(1);
        private int pageSize = 500;
        private int partitions = 16;
        private long maxFanOut = 100_000;
        private int reenrichPerSecond = 1000;
        private int maxRetries = 3;
        private Duration minBackoff = Duration.ofMillis(100);
        private Predicate<Throwable> retryOn = Builder::transientByDefault;
        private int overflowBuffer = 1024;
        private Metadata metadata = new Metadata();
        private ProtoJson protoJson = ProtoJson.defaults();
        private MeterRegistry meters;
        private String fingerprint;

        private Builder(Enricher enricher, EnrichmentPlan plan) {
            this.enricher = Objects.requireNonNull(enricher, "enricher");
            this.plan = Objects.requireNonNull(plan, "plan");
        }

        private static boolean transientByDefault(Throwable e) {
            Throwable t = e;
            for (int depth = 0; t instanceof EnrichmentException && t.getCause() != null && depth < 8; depth++) {
                t = t.getCause();
            }
            if (t instanceof StatusRuntimeException s)
                return transientCode(s.getStatus().getCode());
            if (t instanceof StatusException s)
                return transientCode(s.getStatus().getCode());
            return !(t instanceof IllegalArgumentException
                    || t instanceof IllegalStateException
                    || t instanceof NullPointerException
                    || t instanceof ClassCastException);
        }

        private static boolean transientCode(Status.Code code) {
            return switch (code) {
                case UNAVAILABLE, DEADLINE_EXCEEDED, RESOURCE_EXHAUSTED, ABORTED -> true;
                default -> false;
            };
        }

        /**
         * The view's name: the view records its plan's fingerprint under it in the index, and
         * migrates from the previous plan's entries when the fingerprint changed. Unset by default.
         */
        public Builder name(String name) {
            this.name = Objects.requireNonNull(name, "name");
            return this;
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

        /**
         * The roots as versioned changes: an upsert enriches the root (its version is the output's
         * version when the root has no {@link #versionField}), a delete removes it at its version.
         */
        public Builder rootChanges(Flux<Change> rootChanges) {
            this.rootChanges = Objects.requireNonNull(rootChanges, "rootChanges");
            return this;
        }

        /** The ids of deleted roots: each forgets its index entries and emits {@link Enriched#deleted}. */
        public Builder rootDeletes(Flux<String> rootDeletes) {
            this.rootDeletes = Objects.requireNonNull(rootDeletes, "rootDeletes");
            return this;
        }

        /**
         * The changes of the entities of GraphQL type {@code type} (an {@link EntityRef.Kind#ENTITY}
         * name); call once per type.
         */
        public Builder changes(String type, Flux<Change> changes) {
            return changes(EntityRef.Kind.ENTITY, type, changes);
        }

        /**
         * The changes named {@code name} of {@code kind}, as {@link EntityRef} documents: a type, a
         * one-to-many loader name (a change's id is the parent key) or a {@code joinWith} join name.
         */
        public Builder changes(EntityRef.Kind kind, String name, Flux<Change> changes) {
            this.changes.add(Map.entry(
                    EntityRef.of(Objects.requireNonNull(kind, "kind"), Objects.requireNonNull(name, "name"), "*"),
                    Objects.requireNonNull(changes, "changes")));
            return this;
        }

        /** Where the dependencies live; an {@link InMemoryDependencyIndex} by default. */
        public Builder index(DependencyIndex index) {
            this.index = Objects.requireNonNull(index, "index");
            return this;
        }

        /** The caches entity changes write through to, and roots are put in when their type is cached. */
        public Builder caches(DataLoaderCaches caches) {
            this.caches = Objects.requireNonNull(caches, "caches");
            return this;
        }

        /**
         * The field holding {@code type}'s version, by JSON or proto name. The root's is the output's
         * version and orders the index writes; a dependency's is folded in only when it and the root's
         * are both RFC 3339 timestamps (two clocks of one kind). {@link #build()} fails when a typed
         * level of the plan has no such field, or no level is {@code type}.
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

        /** How many lanes process roots concurrently, each root always on the same lane; 16 by default. */
        public Builder partitions(int partitions) {
            if (partitions < 1) throw new IllegalArgumentException("partitions must be positive");
            this.partitions = partitions;
            return this;
        }

        /** The most roots one change re-enriches before it becomes an {@link Overflow}; 100 000 by default. */
        public Builder maxFanOut(long maxFanOut) {
            if (maxFanOut < 1) throw new IllegalArgumentException("maxFanOut must be positive");
            this.maxFanOut = maxFanOut;
            return this;
        }

        /** How many overflows wait for a slow {@link #overflow()} subscriber before being dropped; 1024 by default. */
        public Builder overflowBuffer(int overflowBuffer) {
            if (overflowBuffer < 1) throw new IllegalArgumentException("overflowBuffer must be positive");
            this.overflowBuffer = overflowBuffer;
            return this;
        }

        /** The pace of {@link #reenrichAll()} and {@link #reenrichFrom}; 1000 roots a second by default. */
        public Builder reenrichPerSecond(int reenrichPerSecond) {
            if (reenrichPerSecond < 1) throw new IllegalArgumentException("reenrichPerSecond must be positive");
            this.reenrichPerSecond = reenrichPerSecond;
            return this;
        }

        /**
         * How a failing batch is retried: up to {@code maxRetries} times with exponential backoff from
         * {@code minBackoff}; 3 times from 100 ms by default. Zero retries goes straight to
         * root-by-root processing.
         */
        public Builder retry(int maxRetries, Duration minBackoff) {
            if (maxRetries < 0) throw new IllegalArgumentException("maxRetries must not be negative");
            if (minBackoff == null || minBackoff.isNegative()) {
                throw new IllegalArgumentException("minBackoff must not be negative");
            }
            this.maxRetries = maxRetries;
            this.minBackoff = minBackoff;
            return this;
        }

        /**
         * Which errors are transient, so retried: a failing batch, and a root whose enrichment
         * reported a failure (the predicate sees the {@link EnrichmentException}'s cause, the
         * backend's error). A root still failing transiently after the retries comes out as {@link
         * Enriched#failed()} and its index entry is left as it was; a root with only other failures
         * comes out enriched, with its {@link Enriched#failures()}. By default a gRPC status is
         * transient only for {@code UNAVAILABLE}, {@code DEADLINE_EXCEEDED}, {@code
         * RESOURCE_EXHAUSTED} and {@code ABORTED}; any other error is, except {@code
         * IllegalArgumentException}, {@code IllegalStateException}, {@code NullPointerException} and
         * {@code ClassCastException}, which retrying does not fix. An {@link EnrichmentException} is
         * judged by its cause.
         */
        public Builder retryOn(Predicate<Throwable> retryOn) {
            this.retryOn = Objects.requireNonNull(retryOn, "retryOn");
            return this;
        }

        /** The gRPC metadata every load carries. */
        public Builder metadata(Metadata metadata) {
            this.metadata = Objects.requireNonNull(metadata, "metadata");
            return this;
        }

        /**
         * How protobuf roots and changes become JSON-shaped maps; {@link ProtoJson#defaults()} by
         * default. Pass the gateway's configured instance so the view's documents match its JSON.
         */
        public Builder protoJson(ProtoJson protoJson) {
            this.protoJson = Objects.requireNonNull(protoJson, "protoJson");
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
         * @throws IllegalArgumentException when a {@link #versionField} names a type the plan does not
         *     reach, or a field its type does not declare
         */
        public EnrichmentView build() {
            BatchLoader loader = rootLoader;
            if (loader == null) loader = enricher.loader(plan.typeName()).orElse(null);
            if (loader == null && rootStore != null) loader = rootStore.asLoader();
            if (loader == null) {
                throw new IllegalStateException("No way to refetch " + plan.typeName()
                        + " roots: set rootLoader or rootStore, or declare a batch loader for the type");
            }
            canonicalNames();
            Map<String, String> resolved = new HashMap<>();
            Set<String> seen = new HashSet<>();
            resolveVersionFields(plan, plan.typeName(), resolved, seen);
            for (String type : versionFields.keySet()) {
                if (!seen.contains(type)) {
                    throw new IllegalArgumentException("versionField(" + type + ", ...): the plan of " + plan.typeName()
                            + " has no level of type " + type);
                }
            }
            return new EnrichmentView(this, loader, resolved);
        }

        /**
         * Entity and group change names, and version field types, as the schema names the types: a
         * proto full name or unambiguous simple name becomes the GraphQL name, which the plan's
         * levels and {@link EntityRef}s carry. Custom join names, and a version field already naming
         * an untyped level, stay as written.
         */
        private void canonicalNames() {
            for (int i = 0; i < changes.size(); i++) {
                EntityRef ref = changes.get(i).getKey();
                if (ref.kind() == EntityRef.Kind.CUSTOM) continue;
                String name = canonicalLoaderName(ref.name());
                if (!name.equals(ref.name())) {
                    changes.set(
                            i,
                            Map.entry(
                                    EntityRef.of(ref.kind(), name, ref.id()),
                                    changes.get(i).getValue()));
                }
            }
            Set<String> levels = new HashSet<>();
            resolveVersionFields(plan, plan.typeName(), new HashMap<>(), levels);
            Map<String, String> canonical = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : versionFields.entrySet()) {
                String type = levels.contains(e.getKey()) ? e.getKey() : enricher.canonicalTypeName(e.getKey());
                canonical.put(type, e.getValue());
            }
            versionFields.clear();
            versionFields.putAll(canonical);
        }

        /** A type or one-to-many loader name ({@code Type#by:field}) with the type as the schema names it. */
        private String canonicalLoaderName(String name) {
            int by = name.indexOf("#by:");
            return by < 0
                    ? enricher.canonicalTypeName(name)
                    : enricher.canonicalTypeName(name.substring(0, by)) + name.substring(by);
        }

        private void resolveVersionFields(
                EnrichmentPlan p, String type, Map<String, String> resolved, Set<String> seen) {
            seen.add(type);
            String field = versionFields.get(type);
            if (field != null && !resolved.containsKey(type)) {
                resolved.put(type, jsonName(p == null ? null : p.type(), type, field));
            }
            if (p == null) return;
            for (EnrichmentPlan.Join j : p.joins()) {
                EnrichmentPlan child = j.child();
                String childType = child != null && child.type() != null ? child.typeName() : j.name();
                resolveVersionFields(child, childType, resolved, seen);
            }
        }

        /** {@code field} of {@code type} by its JSON name; as given when the level is untyped. */
        private static String jsonName(Descriptor descriptor, String type, String field) {
            if (descriptor == null) return field;
            for (FieldDescriptor f : descriptor.getFields()) {
                if (f.getJsonName().equals(field) || f.getName().equals(field)) return f.getJsonName();
            }
            throw new IllegalArgumentException(
                    "versionField(" + type + ", " + field + "): " + descriptor.getFullName() + " has no such field");
        }
    }
}
