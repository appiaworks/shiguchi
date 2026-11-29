package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.graphql.GraphQlSchemaBuilder.Relationship;
import dev.appiaworks.shiguchi.graphql.RelationshipSource.BatchKey;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The one place relationships and batch keys are decided. It merges ordered
 * {@link RelationshipSource}s, lowest precedence first: a later source overrides an earlier one
 * on the same {@code (parent type, field name)} relationship or the same entity type's key.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "0.26.0")
public final class RelationshipResolver {

    /** The key field name a loader falls back to when its entity type declares none. */
    public static final String DEFAULT_BATCH_KEY = "id";

    private final List<RelationshipSource> sources;
    private final GraphQlTypeNames names;

    /** A resolver over {@code sources}, lowest precedence first. */
    public RelationshipResolver(List<RelationshipSource> sources) {
        this(sources, GraphQlTypeNames.IDENTITY);
    }

    private RelationshipResolver(List<RelationshipSource> sources, GraphQlTypeNames names) {
        this.sources = List.copyOf(sources);
        this.names = names;
    }

    /**
     * The same sources, naming types by {@code names}: a parent type, a target and a batch key's
     * type come out as GraphQL type names, and YAML or bean references may use either the GraphQL
     * name or the proto full name.
     */
    RelationshipResolver withNames(GraphQlTypeNames names) {
        return names == this.names ? this : new RelationshipResolver(sources, names);
    }

    /** The names in effect. */
    GraphQlTypeNames names() {
        return names;
    }

    /** A resolver that reads the proto annotations only. */
    public static RelationshipResolver annotationsOnly() {
        return new RelationshipResolver(List.of(new AnnotationRelationshipSource()));
    }

    /**
     * The annotations, then the YAML of {@code properties}, then {@code extras} (OpenAPI extensions,
     * beans), ordered by {@link RelationshipSource.Source} so a later source wins. {@code extras}
     * that are the YAML or annotation kind slot in after the built-in one of their kind.
     */
    public static RelationshipResolver of(
            dev.appiaworks.shiguchi.config.GatewayProperties properties, List<RelationshipSource> extras) {
        List<RelationshipSource> all = new ArrayList<>();
        all.add(new AnnotationRelationshipSource());
        all.add(new YamlRelationshipSource(properties));
        if (extras != null) all.addAll(extras);
        // stable sort: built-ins first inside their precedence tier
        all.sort(java.util.Comparator.comparing(RelationshipSource::source));
        return new RelationshipResolver(all);
    }

    /** The relationships declared on {@code field} of {@code parent}, merged over all sources, each carrying its source. */
    public List<Relationship> relationships(Descriptor parent, FieldDescriptor field) {
        Map<String, Relationship> merged = new LinkedHashMap<>();
        for (RelationshipSource source : sources) {
            List<Relationship> declared;
            if (source instanceof YamlRelationshipSource yaml) declared = yaml.relationships(parent, field, names);
            else if (source instanceof RelationshipDefinition bean) declared = bean.relationships(parent, field, names);
            else declared = source.relationships(parent, field);
            for (Relationship r : declared) {
                Relationship named = named(r, parent);
                merged.put(named.parentType() + "." + named.fieldName(), named);
            }
        }
        return new ArrayList<>(merged.values());
    }

    /** {@code r} with its parent and target as GraphQL type names. */
    private Relationship named(Relationship r, Descriptor parent) {
        String parentType = r.parentType();
        if (parentType == null || parentType.equals(parent.getName()) || parentType.equals(parent.getFullName())) {
            parentType = names.of(parent);
        }
        String resolved = names.canonical(r.resolvedType());
        if (java.util.Objects.equals(parentType, r.parentType())
                && java.util.Objects.equals(resolved, r.resolvedType())) {
            return r;
        }
        return new Relationship(
                parentType, r.fieldName(), r.idJsonName(), resolved, r.groupBy(), r.source(), r.idList());
    }

    /** The batch key of {@code entity}: the highest-precedence source that declares one wins. */
    public Optional<BatchKey> batchKey(Descriptor entity) {
        Optional<BatchKey> found = Optional.empty();
        for (RelationshipSource source : sources) {
            Optional<BatchKey> key = source instanceof YamlRelationshipSource yaml
                    ? yaml.batchKey(entity, names)
                    : source.batchKey(entity);
            if (key.isPresent()) found = key;
        }
        return found.map(k -> {
            String typeName = names.of(entity);
            return typeName.equals(k.typeName()) ? k : new BatchKey(typeName, k.protoField(), k.jsonName(), k.source());
        });
    }
}
