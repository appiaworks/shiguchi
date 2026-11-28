package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.List;
import java.util.Set;
import reactor.core.publisher.Mono;

/**
 * Which roots an {@link EnrichmentView} built from which entities: the reverse of {@link
 * EnrichResult#dependencies()}, so a change of one entity finds every root to re-enrich. Every entry
 * lives under a plan fingerprint, so a new plan starts an index of its own. Implementations: {@link
 * InMemoryDependencyIndex}, {@link RedisDependencyIndex}.
 *
 * <p>Paging is by root id in ascending string order; a cursor is the last id of the previous page,
 * so entries removed behind the cursor do not shift the pages ahead.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public interface DependencyIndex {

    /** One page of root ids and the cursor of the next page, null after the last. */
    record Page(List<String> ids, String next) {

        public Page {
            ids = List.copyOf(ids);
        }
    }

    /**
     * Records that {@code rootId} is now built from exactly {@code dependencies}, replacing what it
     * was built from before.
     */
    Mono<Void> replace(String fingerprint, String rootId, Set<EntityRef> dependencies);

    /** Forgets {@code rootId}: its dependencies and its place among the known roots. */
    Mono<Void> remove(String fingerprint, String rootId);

    /** How many roots are built from {@code ref}. */
    Mono<Long> dependentCount(String fingerprint, EntityRef ref);

    /** The roots built from {@code ref}, at most {@code limit}, after {@code cursor} (null for the first page). */
    Mono<Page> dependents(String fingerprint, EntityRef ref, String cursor, int limit);

    /**
     * Every root recorded under {@code fingerprint}, at most {@code limit}, after {@code cursor}
     * (null for the first page).
     */
    Mono<Page> rootIds(String fingerprint, String cursor, int limit);
}
