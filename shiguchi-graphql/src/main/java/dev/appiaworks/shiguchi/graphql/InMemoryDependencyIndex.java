package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import reactor.core.publisher.Mono;

/** A {@link DependencyIndex} in this JVM's heap: the default, for tests and a single instance. */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class InMemoryDependencyIndex implements DependencyIndex {

    private static final class Shard {
        final Map<String, Set<EntityRef>> forward = new ConcurrentHashMap<>();
        final Map<EntityRef, NavigableSet<String>> reverse = new ConcurrentHashMap<>();
        final NavigableSet<String> roots = new ConcurrentSkipListSet<>();
    }

    private final Map<String, Shard> shards = new ConcurrentHashMap<>();

    private Shard shard(String fingerprint) {
        return shards.computeIfAbsent(fingerprint, f -> new Shard());
    }

    @Override
    public Mono<Void> replace(String fingerprint, String rootId, Set<EntityRef> dependencies) {
        return Mono.fromRunnable(() -> {
            Shard shard = shard(fingerprint);
            synchronized (shard) {
                Set<EntityRef> next = Set.copyOf(dependencies);
                Set<EntityRef> previous = shard.forward.put(rootId, next);
                if (previous != null) {
                    for (EntityRef ref : previous) {
                        if (!next.contains(ref)) unlink(shard, ref, rootId);
                    }
                }
                for (EntityRef ref : next) {
                    shard.reverse
                            .computeIfAbsent(ref, r -> new ConcurrentSkipListSet<>())
                            .add(rootId);
                }
                shard.roots.add(rootId);
            }
        });
    }

    @Override
    public Mono<Void> remove(String fingerprint, String rootId) {
        return Mono.fromRunnable(() -> {
            Shard shard = shard(fingerprint);
            synchronized (shard) {
                Set<EntityRef> previous = shard.forward.remove(rootId);
                if (previous != null) {
                    for (EntityRef ref : previous) unlink(shard, ref, rootId);
                }
                shard.roots.remove(rootId);
            }
        });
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

    private static Page page(NavigableSet<String> ids, String cursor, int limit) {
        if (ids == null) return new Page(List.of(), null);
        NavigableSet<String> tail = cursor == null ? ids : ids.tailSet(cursor, false);
        List<String> out = new ArrayList<>(Math.min(limit, 64));
        for (String id : tail) {
            if (out.size() == limit) return new Page(out, out.getLast());
            out.add(id);
        }
        return new Page(out, null);
    }
}
