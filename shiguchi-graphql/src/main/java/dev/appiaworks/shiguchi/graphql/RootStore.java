package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Mono;

/**
 * The last raw copy of each root an {@link EnrichmentView} saw, for refetching roots whose type has
 * no batch loader. Opt in with {@link EnrichmentView.Builder#rootStore}; an explicit root loader or
 * the root type's own loader takes precedence. Implementations: {@link InMemoryRootStore}, {@link
 * RedisRootStore}.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public interface RootStore {

    /** Keeps {@code root}, a JSON-shaped map, as the latest copy of {@code rootId}. */
    Mono<Void> put(String rootId, Map<String, Object> root);

    /** The stored roots among {@code rootIds}; ids never stored, or removed, are absent. */
    Mono<Map<String, Map<String, Object>>> get(List<String> rootIds);

    /** Drops {@code rootId}. */
    Mono<Void> remove(String rootId);

    /** This store as a batch loader. */
    default BatchLoader asLoader() {
        return (keys, metadata) -> get(keys);
    }
}
