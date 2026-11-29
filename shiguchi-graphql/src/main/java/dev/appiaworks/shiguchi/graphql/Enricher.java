package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Descriptors.Descriptor;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import io.grpc.Metadata;
import java.util.List;
import java.util.Optional;
import reactor.core.publisher.Mono;

/**
 * Enriches batches of messages outside a GraphQL request: a Kafka consumer, a batch job, a stream
 * operator. Each join of an {@link EnrichmentPlan} is loaded once per level for the whole batch,
 * through the same batch loaders, chunking and per-type cache as the GraphQL schema, so N items
 * over K distinct keys cost one backend call with K keys (per {@code max-batch-size} chunk), and a
 * cached type costs none for keys already loaded.
 *
 * <p>{@link #enrich} does its work on the thread that subscribes and on the transport's threads;
 * from a polling loop, {@code subscribeOn} a scheduler of your own or block outside the poll thread.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public interface Enricher {

    /**
     * Enriches {@code items} with {@code plan}. Each item is a protobuf {@code Message} of the plan's
     * type or a JSON-shaped {@code Map<String, Object>} (field names as the JSON mapping has them).
     * {@code metadata} goes to every backend call, as the headers of a GraphQL request would.
     *
     * <p>The result has one item per input item, in order. A failed load does not fail the Mono: the
     * value is {@code null} and the item's index has the error in {@link EnrichResult#failures()}.
     */
    Mono<EnrichResult> enrich(EnrichmentPlan plan, List<?> items, Metadata metadata);

    /** {@link #enrich(EnrichmentPlan, List, Metadata)} with no metadata. */
    default Mono<EnrichResult> enrich(EnrichmentPlan plan, List<?> items) {
        return enrich(plan, items, new Metadata());
    }

    /**
     * A plan builder for the message type named {@code typeName}, with relationships and related types found exactly as the schema finds them.
     *
     * <p>{@code typeName} takes the same spellings as a {@code shiguchi.graphql.data-loader.*} key:
     * the type's GraphQL name (renamed or prefixed, as in the schema), its proto full name, or a
     * simple proto name that only one loaded type carries.
     *
     * @throws IllegalArgumentException when no loaded service declares the type
     */
    EnrichmentPlan.Builder plan(String typeName);

    /** As {@link #plan(String)}, for a descriptor in hand. */
    EnrichmentPlan.Builder plan(Descriptor type);

    /** A plan from a GraphQL selection set, such as {@code "{ id books { title } }"}; see {@link EnrichmentPlan#fromSelection}. */
    EnrichmentPlan fromSelection(String typeName, String selection);

    /**
     * The batch loader of the type named {@code typeName}, through the same chunking and per-type
     * cache as {@link #enrich}; empty when no relationship declares a loader for it. {@link
     * EnrichmentView} refetches roots through it.
     */
    default Optional<BatchLoader> loader(String typeName) {
        return Optional.empty();
    }

    /**
     * {@code typeName} as the schema names the type: a proto full name or an unambiguous simple name
     * becomes the type's GraphQL name; anything else is returned as is. {@link EnrichmentView}
     * matches change streams and version fields by it.
     */
    default String canonicalTypeName(String typeName) {
        return typeName;
    }
}
