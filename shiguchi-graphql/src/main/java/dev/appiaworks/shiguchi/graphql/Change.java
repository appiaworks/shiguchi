package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Message;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.Map;
import java.util.Objects;

/**
 * One change of an entity an {@link EnrichmentView} joins, or of a root: an upsert carrying the new
 * entity, or a delete. The view writes an entity upsert through to the type's {@link DataLoaderCaches
 * cache} and evicts a delete, then re-enriches every root built from the entity.
 *
 * <p>The version orders changes of one entity: the view skips a change older than one it already
 * applied for the same entity. Of a root change it is also the output's version when the root carries
 * no {@link EnrichmentView.Builder#versionField version field}.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class Change {

    private final String id;
    private final Object entity;
    private final Long version;

    private Change(String id, Object entity, Long version) {
        this.id = Objects.requireNonNull(id, "id");
        if (entity != null && !(entity instanceof Message) && !(entity instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("A change's entity is a protobuf Message or a Map, not "
                    + entity.getClass().getName());
        }
        this.entity = entity;
        this.version = version;
    }

    /** The entity {@code id} now is {@code entity}, a protobuf {@code Message} or a JSON-shaped map. */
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

    /** The entity's id, as its type's loader keys it. */
    public String id() {
        return id;
    }

    /** The new entity, a protobuf {@code Message} or a JSON-shaped map; null for a delete. */
    public Object entity() {
        return entity;
    }

    /** The change's version; null when it has none. */
    public Long version() {
        return version;
    }

    /** True for a delete. */
    public boolean deleted() {
        return entity == null;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Change c
                && id.equals(c.id)
                && Objects.equals(entity, c.entity)
                && Objects.equals(version, c.version);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, entity, version);
    }

    @Override
    public String toString() {
        return (deleted() ? "Change.delete(" : "Change.upsert(") + id + (version == null ? "" : ", v" + version) + ")";
    }
}
