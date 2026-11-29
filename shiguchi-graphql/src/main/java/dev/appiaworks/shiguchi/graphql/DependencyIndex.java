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
 * InMemoryDependencyIndex}, {@link dev.appiaworks.shiguchi.graphql.redis.RedisDependencyIndex}.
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
    final class Page {

        private static final Page EMPTY = new Page(List.of(), null);

        private final List<String> ids;
        private final String next;

        private Page(List<String> ids, String next) {
            this.ids = List.copyOf(ids);
            this.next = next;
        }

        /** A page of {@code ids} followed by the page after {@code next}; null {@code next} for the last. */
        public static Page of(List<String> ids, String next) {
            return new Page(Objects.requireNonNull(ids, "ids"), next);
        }

        /** The last page, with nothing on it. */
        public static Page empty() {
            return EMPTY;
        }

        /** The root ids on this page, in ascending order. */
        public List<String> ids() {
            return ids;
        }

        /** The cursor of the next page; null after the last. */
        public String next() {
            return next;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Page p && ids.equals(p.ids) && Objects.equals(next, p.next);
        }

        @Override
        public int hashCode() {
            return Objects.hash(ids, next);
        }

        @Override
        public String toString() {
            return "Page[ids=" + ids + ", next=" + next + "]";
        }
    }

    /** One root's new dependency set, written by {@link #replaceAll}. */
    final class Replace {

        private final String rootId;
        private final Long version;
        private final Set<EntityRef> dependencies;
        private final boolean revive;

        private Replace(String rootId, Long version, Set<EntityRef> dependencies, boolean revive) {
            this.rootId = Objects.requireNonNull(rootId, "rootId");
            this.version = version;
            this.dependencies = Set.copyOf(dependencies);
            this.revive = revive;
        }

        /**
         * A write of {@code rootId}'s dependency set.
         *
         * @param rootId the root
         * @param version the version of the root the set was built from; null when unknown
         * @param dependencies exactly what the root is now built from
         * @param revive true when the root was upserted again after a delete: a tombstone older than
         *     {@code version} (or an unversioned one) is cleared instead of rejecting the write. A
         *     re-enrich, which only refetches the root, passes false, so it never resurrects a deleted
         *     root.
         */
        public static Replace of(String rootId, Long version, Set<EntityRef> dependencies, boolean revive) {
            return new Replace(rootId, version, Objects.requireNonNull(dependencies, "dependencies"), revive);
        }

        /** The root. */
        public String rootId() {
            return rootId;
        }

        /** The version of the root the set was built from; null when unknown. */
        public Long version() {
            return version;
        }

        /** Exactly what the root is now built from. */
        public Set<EntityRef> dependencies() {
            return dependencies;
        }

        /** Whether the write may clear an older (or unversioned) tombstone: an upsert after a delete. */
        public boolean revive() {
            return revive;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Replace r
                    && rootId.equals(r.rootId)
                    && Objects.equals(version, r.version)
                    && dependencies.equals(r.dependencies)
                    && revive == r.revive;
        }

        @Override
        public int hashCode() {
            return Objects.hash(rootId, version, dependencies, revive);
        }

        @Override
        public String toString() {
            return "Replace[rootId=" + rootId + ", version=" + version + ", dependencies=" + dependencies + ", revive="
                    + revive + "]";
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
     * Registers {@code fingerprint} as a plan of the view {@code viewName} and returns the plans it
     * must migrate from: the fingerprints registered for the view before it and not {@link
     * #retireFingerprint retired} yet, oldest first. Each fingerprint is registered once, in order, so
     * when a plan registered after {@code fingerprint} exists the result is empty: this plan is
     * superseded (an instance of the previous release still starting during a rolling deploy) and must
     * not migrate the newer plan's roots back. Atomic, so concurrent instances agree on the order.
     */
    Mono<List<String>> registerFingerprint(String viewName, String fingerprint);

    /**
     * Marks {@code fingerprint} as migrated away from for the view {@code viewName}: {@link
     * #registerFingerprint} stops returning it. It stays registered, so a restart of an instance still
     * on that plan sees that it is superseded.
     */
    Mono<Void> retireFingerprint(String viewName, String fingerprint);

    /**
     * Whether a write at {@code incoming} may replace what is stored at {@code stored}: true when
     * either is unknown, or {@code incoming} is not older.
     */
    static boolean notOlder(Long incoming, Long stored) {
        return incoming == null || stored == null || incoming >= stored;
    }
}
