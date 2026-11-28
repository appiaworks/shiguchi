package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import reactor.core.publisher.Mono;

/**
 * Which roots an {@link EnrichmentView} built from which entities: the reverse of {@link
 * EnrichResult#dependencies()}, so a change of one entity finds every root to re-enrich. Every entry
 * lives under a plan fingerprint, so a new plan starts an index of its own. Implementations: {@link
 * InMemoryDependencyIndex}, {@link RedisDependencyIndex}.
 *
 * <p>Writes are version-conditional, so several views (or instances) can share one index: a {@link
 * #replaceAll replace} older than what is stored is rejected, and a {@link #remove remove} leaves a
 * versioned tombstone that rejects a late replace of the deleted root. Versions compare as
 * non-negative longs; a null version is "unversioned": it applies unless a tombstone forbids it, and
 * keeps the stored version.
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
     * One root's new dependency set, written by {@link #replaceAll}.
     *
     * @param rootId the root
     * @param version the version of the root the set was built from; null when unknown
     * @param dependencies exactly what the root is now built from
     * @param revive true when the root was upserted again after a delete: a tombstone older than
     *     {@code version} (or an unversioned one) is cleared instead of rejecting the write. A
     *     re-enrich, which only refetches the root, passes false, so it never resurrects a deleted root.
     */
    record Replace(String rootId, Long version, Set<EntityRef> dependencies, boolean revive) {

        public Replace {
            Objects.requireNonNull(rootId, "rootId");
            dependencies = Set.copyOf(dependencies);
        }
    }

    /**
     * Records each root's new dependency set, replacing what it was built from before, each write
     * applied atomically on its own. The result has one flag per write, in order: false when the write
     * was rejected because the stored version is newer, or a tombstone forbids it.
     */
    Mono<List<Boolean>> replaceAll(String fingerprint, List<Replace> replaces);

    /**
     * Forgets {@code rootId} (its dependencies and its place among the known roots) and leaves a
     * tombstone at {@code version}. False, with nothing changed, when the stored version or an
     * existing tombstone is newer than {@code version}.
     */
    Mono<Boolean> remove(String fingerprint, String rootId, Long version);

    /** How many roots are built from {@code ref}. */
    Mono<Long> dependentCount(String fingerprint, EntityRef ref);

    /** The roots built from {@code ref}, at most {@code limit}, after {@code cursor} (null for the first page). */
    Mono<Page> dependents(String fingerprint, EntityRef ref, String cursor, int limit);

    /**
     * Every root recorded under {@code fingerprint}, at most {@code limit}, after {@code cursor}
     * (null for the first page).
     */
    Mono<Page> rootIds(String fingerprint, String cursor, int limit);

    /** Deletes everything recorded under {@code fingerprint}: the index of a plan no longer in use. */
    Mono<Void> drop(String fingerprint);

    /**
     * Records {@code fingerprint} as the current plan of the view {@code viewName} and returns the
     * fingerprint recorded before, empty when none was. The view uses it to re-enrich from the
     * previous plan's roots after its plan changed, then {@link #drop} them.
     */
    Mono<String> recordFingerprint(String viewName, String fingerprint);

    /**
     * Whether a write at {@code incoming} may replace what is stored at {@code stored}: true when
     * either is unknown, or {@code incoming} is not older.
     */
    static boolean notOlder(Long incoming, Long stored) {
        return incoming == null || stored == null || incoming >= stored;
    }
}
