package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The enriched items, one per input item and in the same order, and what failed for which of them.
 *
 * @param items the enriched items as JSON-shaped maps; immutable, as are the maps and lists inside
 * @param failures by input index, in ascending order, every failure that touched that item (a join
 *     whose load failed, a missing key under {@link EnrichmentPlan.MissingKey#FAIL}); each is an
 *     {@link EnrichmentException} naming the join path and key. Not capped: an index absent from the
 *     map enriched cleanly
 * @param dependencies by input index, in ascending order, every entity that item was built from at
 *     every level of the plan, found or not and loaded or failed; filled only when the plan was built
 *     with {@link EnrichmentPlan.Builder#trackDependencies()}, empty otherwise
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public record EnrichResult(
        List<Map<String, Object>> items,
        Map<Integer, List<EnrichmentException>> failures,
        Map<Integer, Set<EntityRef>> dependencies) {

    /** A result without dependencies. */
    public EnrichResult(List<Map<String, Object>> items, Map<Integer, List<EnrichmentException>> failures) {
        this(items, failures, Map.of());
    }

    /** True when no item had a failure. */
    public boolean ok() {
        return failures.isEmpty();
    }
}
