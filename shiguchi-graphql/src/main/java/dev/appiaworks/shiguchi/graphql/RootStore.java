package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The last raw copy of each root an {@link EnrichmentView} saw, for refetching roots whose type has
 * no batch loader. Opt in with {@link EnrichmentView.Builder#rootStore}; an explicit root loader or
 * the root type's own loader takes precedence. Implementations: {@link InMemoryRootStore}, {@link
 * dev.appiaworks.shiguchi.graphql.redis.RedisRootStore}.
 *
 * <p>Writes are version-conditional, as {@link DependencyIndex} writes are: a copy older than the
 * stored one is rejected, so a late, older upsert never replaces a newer copy. Versions compare as
 * non-negative longs; a null version is "unversioned": it is written and keeps the stored version.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public interface RootStore {

    /**
     * Keeps {@code root}, a JSON-shaped map, as the latest copy of {@code rootId} at {@code version}
     * (null when unknown), atomically: false, with nothing changed, when the stored copy's version is
     * newer.
     */
    Mono<Boolean> put(String rootId, Map<String, Object> root, Long version);

    /**
     * Keeps every root of {@code roots}, keyed by root id, as {@link #put} does, each at its version in
     * {@code versions} (absent when unknown); one round trip where the store allows it. The result is
     * the ids written. By default, the puts one after another.
     */
    default Mono<Set<String>> putAll(Map<String, Map<String, Object>> roots, Map<String, Long> versions) {
        return Flux.fromIterable(roots.entrySet())
                .concatMap(e -> put(e.getKey(), e.getValue(), versions.get(e.getKey()))
                        .filter(Boolean::booleanValue)
                        .map(applied -> e.getKey()))
                .collect(LinkedHashSet<String>::new, Set::add)
                .map(Set::copyOf);
    }

    /** The stored roots among {@code rootIds}; ids never stored, or removed, are absent. */
    Mono<Map<String, Map<String, Object>>> get(List<String> rootIds);

    /** Drops {@code rootId}. */
    Mono<Void> remove(String rootId);

    /** This store as a batch loader. */
    default BatchLoader asLoader() {
        return (keys, metadata) -> get(keys);
    }
}
