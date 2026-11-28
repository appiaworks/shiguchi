package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One output of an {@link EnrichmentView}: a root enriched (first time or again), a root deleted, or a
 * root the view could not enrich. Write it under {@link #rootId()}, so a repeat (delivery is at least
 * once) overwrites the same document.
 *
 * <ul>
 *   <li>Enriched: {@link #item()} is set; {@link #failures()} lists what failed inside it (a join
 *       whose load failed), and the item is still written.
 *   <li>{@link #deleted()}: remove the document, with {@link #version()} as the external version.
 *   <li>{@link #failed()}: the view gave up on this root after retrying (a bad root, a backend down
 *       longer than the retries); {@link #item()} is null and {@link #failures()} says why. Route it
 *       to a dead-letter queue; the document is left as it was.
 * </ul>
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class Enriched {

    private final String rootId;
    private final Map<String, Object> item;
    private final Long version;
    private final List<EnrichmentException> failures;
    private final boolean deleted;

    private Enriched(
            String rootId,
            Map<String, Object> item,
            Long version,
            List<EnrichmentException> failures,
            boolean deleted) {
        this.rootId = Objects.requireNonNull(rootId, "rootId");
        this.item = item;
        this.version = version;
        this.failures = failures == null ? List.of() : List.copyOf(failures);
        this.deleted = deleted;
    }

    /** A root enriched into {@code item}, with what failed inside it. */
    public static Enriched of(
            String rootId, Map<String, Object> item, Long version, List<EnrichmentException> failures) {
        return new Enriched(rootId, Objects.requireNonNull(item, "item"), version, failures, false);
    }

    /** The tombstone of a deleted root, at the delete's version (null when unknown). */
    public static Enriched deleted(String rootId, Long version) {
        return new Enriched(rootId, null, version, List.of(), true);
    }

    /** A root the view gave up on; {@code failures} must not be empty. */
    public static Enriched failed(String rootId, List<EnrichmentException> failures) {
        if (failures == null || failures.isEmpty()) throw new IllegalArgumentException("failures must not be empty");
        return new Enriched(rootId, null, null, failures, false);
    }

    /** The root's id; the output document's id. */
    public String rootId() {
        return rootId;
    }

    /** The enriched root; null when {@link #deleted()} or {@link #failed()}. */
    public Map<String, Object> item() {
        return item;
    }

    /**
     * The root's version: its {@link EnrichmentView.Builder#versionField version field}, else the
     * version of the root change behind it. When the root's version and every dependency's version
     * field are RFC 3339 timestamps, the latest of them. Null when none is known. Write with an
     * external version ({@code version_type=external_gte} in OpenSearch) so a stale result never
     * overwrites a newer one.
     */
    public Long version() {
        return version;
    }

    /** What failed for this root, as {@link EnrichResult#failures()} lists them. */
    public List<EnrichmentException> failures() {
        return failures;
    }

    /** True when the root was deleted: remove the document. */
    public boolean deleted() {
        return deleted;
    }

    /** True when the view gave up on this root: nothing to write, route it to a dead-letter queue. */
    public boolean failed() {
        return item == null && !deleted;
    }

    /** True when the root enriched without a failure. */
    public boolean ok() {
        return item != null && failures.isEmpty();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Enriched e
                && deleted == e.deleted
                && rootId.equals(e.rootId)
                && Objects.equals(item, e.item)
                && Objects.equals(version, e.version)
                && failures.equals(e.failures);
    }

    @Override
    public int hashCode() {
        return Objects.hash(rootId, item, version, failures, deleted);
    }

    @Override
    public String toString() {
        String state = deleted ? "deleted" : failed() ? "failed " + failures : "item";
        return "Enriched(" + rootId + ", " + state + (version == null ? "" : ", v" + version) + ")";
    }
}
