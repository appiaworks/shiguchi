package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.function.LongSupplier;
import reactor.core.publisher.Mono;

/**
 * A {@link DependencyIndex} in this JVM's heap: the default, for tests and a single instance.
 * Tombstones of removed roots are kept for {@link #InMemoryDependencyIndex(Duration) a TTL} (24
 * hours by default), longer than any delete can race a re-enrich, and swept lazily.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class InMemoryDependencyIndex implements DependencyIndex {

    /** How long a tombstone outlives its delete by default. */
    public static final Duration DEFAULT_TOMBSTONE_TTL = Duration.ofHours(24);

    /** A tombstone's version (null when the delete had none) and when it expires, in clock nanos. */
    private record Tombstone(Long version, long expiresAt) {}

    private static final class Shard {
        final Map<String, Set<EntityRef>> forward = new HashMap<>();
        final Map<String, Long> versions = new HashMap<>();
        final Map<String, Tombstone> tombstones = new HashMap<>();
        final Map<EntityRef, NavigableSet<String>> reverse = new ConcurrentHashMap<>();
        final NavigableSet<String> roots = new ConcurrentSkipListSet<>();
        long nextSweep;
    }

    private final Map<String, Shard> shards = new ConcurrentHashMap<>();
    /** Per view: its plans in registration order, and the retired ones; guarded by the map's monitor. */
    private final Map<String, Plans> plans = new HashMap<>();

    private static final class Plans {
        final List<String> order = new ArrayList<>();
        final Set<String> retired = new HashSet<>();
    }

    private final long tombstoneTtlNanos;
    private final LongSupplier clock;

    /** An index whose tombstones live {@link #DEFAULT_TOMBSTONE_TTL}. */
    public InMemoryDependencyIndex() {
        this(DEFAULT_TOMBSTONE_TTL);
    }

    /** An index whose tombstones live {@code tombstoneTtl}. */
    public InMemoryDependencyIndex(Duration tombstoneTtl) {
        this(tombstoneTtl, System::nanoTime);
    }

    InMemoryDependencyIndex(Duration tombstoneTtl, LongSupplier clock) {
        if (tombstoneTtl.isNegative() || tombstoneTtl.isZero()) {
            throw new IllegalArgumentException("tombstoneTtl must be positive");
        }
        this.tombstoneTtlNanos = tombstoneTtl.toNanos();
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    private Shard shard(String fingerprint) {
        return shards.computeIfAbsent(fingerprint, f -> new Shard());
    }

    @Override
    public Mono<List<Boolean>> replaceAll(String fingerprint, List<Replace> replaces) {
        return Mono.fromSupplier(() -> {
            Shard shard = shard(fingerprint);
            List<Boolean> applied = new ArrayList<>(replaces.size());
            synchronized (shard) {
                long now = clock.getAsLong();
                sweep(shard, now);
                for (Replace r : replaces) applied.add(replace(shard, r, now));
            }
            return applied;
        });
    }

    private static boolean replace(Shard shard, Replace r, long now) {
        String rootId = r.rootId();
        Tombstone tomb = shard.tombstones.get(rootId);
        if (tomb != null && tomb.expiresAt() - now > 0) {
            boolean newer = r.version() == null || tomb.version() == null || r.version() > tomb.version();
            if (!r.revive() || !newer) return false;
            shard.tombstones.remove(rootId);
        }
        Long stored = shard.versions.get(rootId);
        if (!DependencyIndex.notOlder(r.version(), stored)) return false;
        if (r.version() != null) shard.versions.put(rootId, r.version());
        Set<EntityRef> next = r.dependencies();
        Set<EntityRef> previous = shard.forward.put(rootId, next);
        if (previous != null) {
            for (EntityRef ref : previous) {
                if (!next.contains(ref)) unlink(shard, ref, rootId);
            }
        }
        for (EntityRef ref : next) {
            shard.reverse
                    .computeIfAbsent(ref, x -> new ConcurrentSkipListSet<>())
                    .add(rootId);
        }
        shard.roots.add(rootId);
        return true;
    }

    @Override
    public Mono<Boolean> remove(String fingerprint, String rootId, Long version) {
        return Mono.fromSupplier(() -> {
            Shard shard = shard(fingerprint);
            synchronized (shard) {
                long now = clock.getAsLong();
                sweep(shard, now);
                Tombstone tomb = shard.tombstones.get(rootId);
                Long floor =
                        tomb == null ? shard.versions.get(rootId) : max(tomb.version(), shard.versions.get(rootId));
                if (!DependencyIndex.notOlder(version, floor)) return false;
                Set<EntityRef> previous = shard.forward.remove(rootId);
                if (previous != null) {
                    for (EntityRef ref : previous) unlink(shard, ref, rootId);
                }
                shard.roots.remove(rootId);
                Long stored = shard.versions.remove(rootId);
                Long kept = version != null ? version : max(stored, tomb == null ? null : tomb.version());
                shard.tombstones.put(rootId, new Tombstone(kept, now + tombstoneTtlNanos));
                return true;
            }
        });
    }

    private static Long max(Long a, Long b) {
        if (a == null) return b;
        if (b == null) return a;
        return Math.max(a, b);
    }

    /** Drops expired tombstones, at most once per minute of the clock. */
    private static void sweep(Shard shard, long now) {
        if (now - shard.nextSweep < 0) return;
        shard.nextSweep = now + Duration.ofMinutes(1).toNanos();
        for (Iterator<Tombstone> it = shard.tombstones.values().iterator(); it.hasNext(); ) {
            if (it.next().expiresAt() - now <= 0) it.remove();
        }
    }

    private static void unlink(Shard shard, EntityRef ref, String rootId) {
        NavigableSet<String> dependents = shard.reverse.get(ref);
        if (dependents == null) return;
        dependents.remove(rootId);
        if (dependents.isEmpty()) shard.reverse.remove(ref);
    }

    @Override
    public Mono<Long> dependentCount(String fingerprint, EntityRef ref) {
        return Mono.fromSupplier(() -> {
            NavigableSet<String> dependents = shard(fingerprint).reverse.get(ref);
            return dependents == null ? 0L : (long) dependents.size();
        });
    }

    @Override
    public Mono<Page> dependents(String fingerprint, EntityRef ref, String cursor, int limit) {
        return Mono.fromSupplier(() -> page(shard(fingerprint).reverse.get(ref), cursor, limit));
    }

    @Override
    public Mono<Page> rootIds(String fingerprint, String cursor, int limit) {
        return Mono.fromSupplier(() -> page(shard(fingerprint).roots, cursor, limit));
    }

    @Override
    public Mono<Void> drop(String fingerprint) {
        return Mono.fromRunnable(() -> shards.remove(fingerprint));
    }

    @Override
    public Mono<List<String>> registerFingerprint(String viewName, String fingerprint) {
        return Mono.fromSupplier(() -> {
            synchronized (plans) {
                Plans view = plans.computeIfAbsent(viewName, v -> new Plans());
                int at = view.order.indexOf(fingerprint);
                if (at < 0) {
                    view.order.add(fingerprint);
                    at = view.order.size() - 1;
                }
                if (at < view.order.size() - 1) return List.of();
                List<String> previous = new ArrayList<>();
                for (String fp : view.order.subList(0, at)) {
                    if (!view.retired.contains(fp)) previous.add(fp);
                }
                return List.copyOf(previous);
            }
        });
    }

    @Override
    public Mono<Void> retireFingerprint(String viewName, String fingerprint) {
        return Mono.fromRunnable(() -> {
            synchronized (plans) {
                plans.computeIfAbsent(viewName, v -> new Plans()).retired.add(fingerprint);
            }
        });
    }

    private static Page page(NavigableSet<String> ids, String cursor, int limit) {
        if (ids == null) return Page.empty();
        NavigableSet<String> tail = cursor == null ? ids : ids.tailSet(cursor, false);
        List<String> out = new ArrayList<>(Math.min(limit, 64));
        for (String id : tail) {
            if (out.size() == limit) return Page.of(out, out.getLast());
            out.add(id);
        }
        return Page.of(out, null);
    }
}
