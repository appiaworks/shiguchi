package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One output of an {@link EnrichmentView}: a root enriched (first time or again), or a root deleted.
 * Write it under {@code rootId}, so a repeat (delivery is at least once) overwrites the same document.
 *
 * @param rootId the root's id; the output document's id
 * @param item the enriched root; null when {@link #deleted()}
 * @param version the highest version over the root, every entity it was built from (read from the
 *     {@link EnrichmentView.Builder#versionField version fields}) and the changes that triggered
 *     this re-enrichment; null when none is known. Write with an external version
 *     ({@code version_type=external_gte} in OpenSearch) so a stale result never overwrites a newer one
 * @param failures what failed while enriching this root, as {@link EnrichResult#failures()} lists them
 * @param deleted true when the root was deleted: remove the document
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public record Enriched(
        String rootId, Map<String, Object> item, Long version, List<Throwable> failures, boolean deleted) {

    public Enriched {
        Objects.requireNonNull(rootId, "rootId");
        failures = failures == null ? List.of() : List.copyOf(failures);
    }

    /** The tombstone of a deleted root. */
    public static Enriched deleted(String rootId) {
        return new Enriched(rootId, null, null, List.of(), true);
    }

    /** True when the root enriched without a failure. */
    public boolean ok() {
        return failures.isEmpty();
    }
}
