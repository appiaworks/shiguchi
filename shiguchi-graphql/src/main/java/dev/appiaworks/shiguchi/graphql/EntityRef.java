package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.Objects;

/**
 * One thing an enriched item was built from, as {@link EnrichResult#dependencies()} lists them and
 * an {@link EnrichmentView} change names them. The {@link Kind} says what {@link #name()} and {@link
 * #id()} mean:
 *
 * <ul>
 *   <li>{@link Kind#ENTITY}: one entity of a by-id or id-list relationship; the name is the GraphQL
 *       type of the entity (the {@code loader_for} value, the name {@link DataLoaderCaches} keys its
 *       caches by), the id the entity's id. A child of a one-to-many relationship is listed this way
 *       too, by the child type's batch key.
 *   <li>{@link Kind#GROUP}: the children of a one-to-many relationship under one parent; the name is
 *       the loader name ({@code Book#by:authorId}), the id the parent key. A change that adds or
 *       removes a child changes the group.
 *   <li>{@link Kind#CUSTOM}: a key of a {@code joinWith} loader; the name is the join's name.
 * </ul>
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class EntityRef {

    /** What an {@link EntityRef} names. */
    public enum Kind {
        /** An entity, by GraphQL type and id. */
        ENTITY,
        /** The children of a one-to-many relationship, by loader name and parent key. */
        GROUP,
        /** A key of a {@code joinWith} loader, by join name. */
        CUSTOM
    }

    private final Kind kind;
    private final String name;
    private final String id;

    private EntityRef(Kind kind, String name, String id) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.name = Objects.requireNonNull(name, "name");
        this.id = Objects.requireNonNull(id, "id");
    }

    /** The entity {@code id} of GraphQL type {@code type}. */
    public static EntityRef entity(String type, String id) {
        return new EntityRef(Kind.ENTITY, type, id);
    }

    /** The children loaded by the one-to-many loader {@code loaderName} for {@code parentKey}. */
    public static EntityRef group(String loaderName, String parentKey) {
        return new EntityRef(Kind.GROUP, loaderName, parentKey);
    }

    /** The key {@code key} of the {@code joinWith} join {@code joinName}. */
    public static EntityRef custom(String joinName, String key) {
        return new EntityRef(Kind.CUSTOM, joinName, key);
    }

    /** A ref of {@code kind}. */
    public static EntityRef of(Kind kind, String name, String id) {
        return new EntityRef(kind, name, id);
    }

    /** What this ref names. */
    public Kind kind() {
        return kind;
    }

    /** The type, loader or join name, per {@link #kind()}. */
    public String name() {
        return name;
    }

    /** The entity id, parent key or join key, per {@link #kind()}. */
    public String id() {
        return id;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof EntityRef r && kind == r.kind && name.equals(r.name) && id.equals(r.id);
    }

    @Override
    public int hashCode() {
        return (kind.hashCode() * 31 + name.hashCode()) * 31 + id.hashCode();
    }

    @Override
    public String toString() {
        return kind + ":" + name + "/" + id;
    }
}
