package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Message;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.Map;
import java.util.Objects;

/**
 * One change of an entity an {@link EnrichmentView} joins: an upsert carrying the new entity, or a
 * delete. The view writes an upsert through to the type's {@link DataLoaderCaches cache} and evicts a
 * delete, then re-enriches every root built from the entity.
 *
 * @param id the entity's id, as the type's loader keys it
 * @param entity the new entity, a protobuf {@code Message} or a JSON-shaped map; null for a delete
 * @param version the change's version, folded into {@link Enriched#version()} of the roots it
 *     re-enriches; null when the change has none
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public record Change(String id, Object entity, Long version) {

    public Change {
        Objects.requireNonNull(id, "id");
        if (entity != null && !(entity instanceof Message) && !(entity instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("A change's entity is a protobuf Message or a Map, not "
                    + entity.getClass().getName());
        }
    }

    /** The entity {@code id} now is {@code entity}. */
    public static Change upsert(String id, Object entity) {
        return new Change(id, Objects.requireNonNull(entity, "entity"), null);
    }

    /** As {@link #upsert(String, Object)}, at {@code version}. */
    public static Change upsert(String id, Object entity, long version) {
        return new Change(id, Objects.requireNonNull(entity, "entity"), version);
    }

    /** The entity {@code id} is gone. */
    public static Change delete(String id) {
        return new Change(id, null, null);
    }

    /** As {@link #delete(String)}, at {@code version}. */
    public static Change delete(String id, long version) {
        return new Change(id, null, version);
    }

    /** True for a delete. */
    public boolean deleted() {
        return entity == null;
    }
}
