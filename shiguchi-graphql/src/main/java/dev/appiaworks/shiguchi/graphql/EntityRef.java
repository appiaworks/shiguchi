package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.Objects;

/**
 * One entity an enriched item was built from: its type and id, as {@link EnrichResult#dependencies()}
 * lists them. {@code type} is the GraphQL type name of a relationship's entity (the {@code
 * loader_for} value, the name {@link DataLoaderCaches} keys its caches by); for the group of children
 * of a one-to-many relationship it is the loader name ({@code Book#by:authorId}) and {@code id} the
 * parent key; for a {@code joinWith} loader it is the join's name.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public record EntityRef(String type, String id) {

    public EntityRef {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(id, "id");
    }
}
