package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.RelationshipConfig;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.graphql.GraphQlSchemaBuilder.Relationship;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Reads {@code shiguchi.services[].relationships} and {@code batch-keys}: the YAML form of the
 * {@code resolves_type}, {@code resolves_many} and {@code batch_key} annotations, for teams that
 * cannot edit the protos. It sits after the annotation source, so it wins on the same field.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "0.26.0")
public final class YamlRelationshipSource implements RelationshipSource {

    private final GatewayProperties properties;

    /** A source over the services of {@code properties}, read on every call so a reload is seen. */
    public YamlRelationshipSource(GatewayProperties properties) {
        this.properties = properties;
    }

    @Override
    public Source source() {
        return Source.YAML;
    }

    /**
     * The type in {@code from} may be the GraphQL type name ({@code (shiguchi.type).name} or the
     * service prefix applied) or the proto full name; the field part is the last dot-separated part.
     */
    @Override
    public List<Relationship> relationships(Descriptor parent, FieldDescriptor field) {
        return relationships(parent, field, GraphQlTypeNames.IDENTITY);
    }

    List<Relationship> relationships(Descriptor parent, FieldDescriptor field, GraphQlTypeNames names) {
        List<Relationship> out = new ArrayList<>();
        for (ServiceDefinition service : services()) {
            for (RelationshipConfig rel : service.getRelationships()) {
                String[] parts = split(rel.getFrom());
                if (parts == null || !parts[1].equals(field.getName()) || !names.matches(parts[0], parent)) continue;
                if (blank(rel.getTo())) continue; // reported by the registrar's validation
                out.add(toRelationship(rel, names.of(parent), field.getJsonName()));
            }
        }
        return out;
    }

    /** {@code batch-keys} may be keyed by the GraphQL type name or the proto full name. */
    @Override
    public Optional<BatchKey> batchKey(Descriptor entity) {
        return batchKey(entity, GraphQlTypeNames.IDENTITY);
    }

    Optional<BatchKey> batchKey(Descriptor entity, GraphQlTypeNames names) {
        for (ServiceDefinition service : services()) {
            String name = names.lookup(service.getBatchKeys(), entity);
            if (blank(name)) continue;
            for (FieldDescriptor field : entity.getFields()) {
                if (field.getName().equals(name) || field.getJsonName().equals(name)) {
                    return Optional.of(
                            new BatchKey(names.of(entity), field.getName(), field.getJsonName(), Source.YAML));
                }
            }
        }
        return Optional.empty();
    }

    /** The relationship a config entry declares, given the parent's JSON name for the source field. */
    static Relationship toRelationship(RelationshipConfig rel, String parentType, String idJsonName) {
        if (rel.isMany()) {
            String target = rel.getTo().substring(rel.getTo().lastIndexOf('.') + 1);
            String listName = blank(rel.getField())
                    ? Character.toLowerCase(target.charAt(0)) + target.substring(1) + "s"
                    : rel.getField();
            String groupBy = blank(rel.getGroupBy()) ? "" : GrpcBatchDataLoaderRegistrar.snakeToCamel(rel.getGroupBy());
            return new Relationship(parentType, listName, idJsonName, rel.getTo(), groupBy, Source.YAML);
        }
        String name = blank(rel.getField()) ? defaultName(idJsonName) : rel.getField();
        return new Relationship(parentType, name, idJsonName, rel.getTo(), "", Source.YAML);
    }

    /** The companion field name when none is given: the id's JSON name without a trailing {@code Id}. */
    static String defaultName(String jsonName) {
        return jsonName.endsWith("Id") && jsonName.length() > 2
                ? jsonName.substring(0, jsonName.length() - 2)
                : jsonName;
    }

    /**
     * {@code [Type, field]} of a {@code Type.field} reference, or null when malformed. Split at the
     * last dot, so the type may be a proto full name ({@code shop.v1.Item.owner_id}).
     */
    static String[] split(String from) {
        if (blank(from)) return null;
        int dot = from.lastIndexOf('.');
        if (dot <= 0 || dot == from.length() - 1) return null;
        return new String[] {
            from.substring(0, dot).trim(), from.substring(dot + 1).trim()
        };
    }

    private List<ServiceDefinition> services() {
        return properties == null || properties.getServices() == null ? List.of() : properties.getServices();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    /** Batch keys of all services, for the validation. */
    Map<String, String> allBatchKeys() {
        Map<String, String> all = new java.util.LinkedHashMap<>();
        for (ServiceDefinition s : services()) all.putAll(s.getBatchKeys());
        return all;
    }
}
