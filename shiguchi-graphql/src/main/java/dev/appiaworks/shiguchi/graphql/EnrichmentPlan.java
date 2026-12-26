package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.graphql.GraphQlSchemaBuilder.Relationship;
import graphql.language.Document;
import graphql.language.Field;
import graphql.language.OperationDefinition;
import graphql.language.Selection;
import graphql.language.SelectionSet;
import graphql.parser.Parser;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * What to enrich a batch of messages with: the fields to keep and the relationships to join, each
 * with a plan of its own for the entities it brings in. Built once, used for any number of
 * batches by an {@link Enricher}; immutable and thread-safe.
 *
 * <pre>{@code
 * EnrichmentPlan plan = enricher.plan("Order")
 *         .select("id", "total")
 *         .join("customer", c -> c.select("id", "name"))
 *         .join("products", p -> p.select("sku", "title")
 *                 .join("vendor", v -> v.select("name")))
 *         .onMissingKey(EnrichmentPlan.MissingKey.FAIL)
 *         .build();
 * }</pre>
 *
 * <p>A join names a relationship field as the GraphQL schema has it ({@code resolves_type},
 * {@code resolves_many}, YAML or {@link RelationshipDefinition} beans), so a plan reads like the
 * selection set of a GraphQL query, and {@link #fromSelection} builds one from such a selection.
 * {@link Builder#build()} checks every field and relationship against the descriptors and throws
 * {@link IllegalArgumentException} listing the known names when one does not exist. Proto field
 * names are accepted and normalised to their JSON names.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class EnrichmentPlan {

    /** What to do with an item whose join key is unset (absent, null or a blank string). */
    public enum MissingKey {
        /** No backend call for it; the join value is {@code null} ({@code []} for a list join). */
        SKIP,
        /** As SKIP, and the item gets a failure in {@link EnrichResult#failures()}. */
        FAIL
    }

    /** One join: a relationship (one entity by id, a list by id, or children grouped by parent) or a custom loader. */
    record Join(
            String name,
            String keyField,
            boolean many,
            boolean idList,
            String loaderName,
            BatchLoader custom,
            EnrichmentPlan child,
            String childKey,
            FieldDescriptor.Type keyType,
            FieldDescriptor.Type childKeyType) {}

    private final Descriptor type;
    private final String graphQlName; // the type's GraphQL (and loader) name; null for a custom loader's entities
    private final List<String> includes; // null = every field of the source
    private final List<Join> joins;
    private final MissingKey onMissingKey;
    private final int maxBatch;
    private final boolean trackDependencies;

    private EnrichmentPlan(
            Descriptor type,
            String graphQlName,
            List<String> includes,
            List<Join> joins,
            MissingKey onMissingKey,
            int maxBatch,
            boolean trackDependencies) {
        this.type = type;
        this.graphQlName = graphQlName;
        this.includes = includes;
        this.joins = joins;
        this.onMissingKey = onMissingKey;
        this.maxBatch = maxBatch;
        this.trackDependencies = trackDependencies;
    }

    /**
     * A plan for {@code type} whose relationships come from the proto annotations alone, and whose
     * related types are looked up in {@code type}'s file and its dependencies. Prefer {@link
     * Enricher#plan(String)}: it decides relationships and finds types exactly as the GraphQL schema
     * does (YAML relationships, beans, other services' files).
     */
    public static Builder of(Descriptor type) {
        return of(type, RelationshipResolver.annotationsOnly());
    }

    /** A plan for {@code type} with relationships decided by {@code resolver}. */
    public static Builder of(Descriptor type, RelationshipResolver resolver) {
        Objects.requireNonNull(type, "type");
        return new Builder(type, resolver, typeName -> fromFileAndDeps(type.getFile(), typeName));
    }

    /**
     * A plan from a GraphQL selection set, such as {@code "{ id books { title } }"}: a field without a
     * selection is kept, one with a selection is joined. Parsed only, never executed: aliases,
     * arguments, fragments and directives are rejected. Relationships from the annotations alone, as
     * {@link #of(Descriptor)}; {@link Enricher#fromSelection(String, String)} uses the schema's.
     */
    public static EnrichmentPlan fromSelection(Descriptor type, String selection) {
        return fromSelection(of(type), selection);
    }

    static EnrichmentPlan fromSelection(Builder builder, String selection) {
        Document document;
        try {
            document = Parser.parse(selection);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Not a GraphQL selection set: " + selection, e);
        }
        if (document.getDefinitions().size() != 1
                || !(document.getDefinitions().get(0) instanceof OperationDefinition op)
                || op.getName() != null
                || !op.getVariableDefinitions().isEmpty()
                || !op.getDirectives().isEmpty()) {
            throw new IllegalArgumentException("Expected one anonymous selection set such as \"{ id }\": " + selection);
        }
        apply(builder, op.getSelectionSet());
        return builder.build();
    }

    private static void apply(Builder builder, SelectionSet set) {
        for (Selection<?> selection : set.getSelections()) {
            if (!(selection instanceof Field field)) {
                throw new IllegalArgumentException("Only fields are supported in an enrichment selection, not "
                        + selection.getClass().getSimpleName());
            }
            if (field.getAlias() != null
                    || !field.getArguments().isEmpty()
                    || !field.getDirectives().isEmpty()) {
                throw new IllegalArgumentException(
                        "Aliases, arguments and directives are not supported (field " + field.getName() + ")");
            }
            if (field.getSelectionSet() == null) builder.select(field.getName());
            else builder.join(field.getName(), child -> apply(child, field.getSelectionSet()));
        }
    }

    /** The message type this plan enriches; null for the entities of a custom loader. */
    public Descriptor type() {
        return type;
    }

    /** The type's GraphQL name, which is also its loader's name: renamed or prefixed as the schema names it. */
    String typeName() {
        return graphQlName == null ? "?" : graphQlName;
    }

    /** The JSON names kept, in order; null when every field is kept. */
    List<String> includes() {
        return includes;
    }

    List<Join> joins() {
        return joins;
    }

    MissingKey onMissingKey() {
        return onMissingKey;
    }

    int maxBatch() {
        return maxBatch;
    }

    /** Whether results list each item's {@link EnrichResult#dependencies() dependencies}. */
    public boolean tracksDependencies() {
        return trackDependencies;
    }

    /**
     * This plan with {@link Builder#trackDependencies() dependency tracking} on: for a plan made by
     * {@link #fromSelection(Descriptor, String)} or {@link Enricher#fromSelection(String, String)}.
     */
    public EnrichmentPlan withDependencies() {
        return trackDependencies
                ? this
                : new EnrichmentPlan(type, graphQlName, includes, joins, onMissingKey, maxBatch, true);
    }

    /** The plan as a selection-like string, for logs: {@code Order[id, total] customer{Customer[name]}}. */
    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(typeName()).append(includes == null ? "[*]" : includes.toString());
        for (Join j : joins)
            sb.append(' ').append(j.name()).append('{').append(j.child()).append('}');
        return sb.toString();
    }

    private static Descriptor fromFileAndDeps(FileDescriptor file, String typeName) {
        Deque<FileDescriptor> todo = new ArrayDeque<>(List.of(file));
        Set<String> seen = new HashSet<>();
        while (!todo.isEmpty()) {
            FileDescriptor f = todo.pop();
            if (!seen.add(f.getName())) continue;
            Descriptor d = findByName(f.getMessageTypes(), typeName);
            if (d != null) return d;
            todo.addAll(f.getDependencies());
        }
        return null;
    }

    /** A message named {@code simpleName} among {@code types} or their nested types, the way the schema names types. */
    static Descriptor findByName(List<Descriptor> types, String simpleName) {
        for (Descriptor d : types) {
            if (d.getName().equals(simpleName)) return d;
        }
        for (Descriptor d : types) {
            Descriptor nested = findByName(d.getNestedTypes(), simpleName);
            if (nested != null) return nested;
        }
        return null;
    }

    /**
     * Builds a plan. Joins are checked by {@link #build()}, which throws {@link
     * IllegalArgumentException} naming the known fields or relationships when one does not exist.
     */
    public static final class Builder {

        private final Descriptor type;
        private final RelationshipResolver resolver;
        private final Function<String, Descriptor> types;
        private final List<String> includes = new ArrayList<>();
        private final List<PendingJoin> joins = new ArrayList<>();
        private MissingKey onMissingKey = MissingKey.SKIP;
        private int maxBatch;
        private boolean trackDependencies;
        private boolean selectAll;

        private record PendingJoin(String name, Consumer<Builder> child, BatchLoader loader, String keyField) {}

        Builder(Descriptor type, RelationshipResolver resolver, Function<String, Descriptor> types) {
            this.type = type;
            this.resolver = resolver == null ? RelationshipResolver.annotationsOnly() : resolver;
            this.types = types;
        }

        /**
         * Selects the fields to keep (JSON or proto names), in this order. Without any, every field is
         * kept.
         */
        public Builder select(String... fields) {
            includes.addAll(Arrays.asList(fields));
            return this;
        }

        /** Selects every field of the source, as well as the joins. */
        public Builder selectAll() {
            this.selectAll = true;
            return this;
        }

        /**
         * Joins the relationship field {@code name} ({@code customer}, {@code books}), building the
         * plan of the related type with {@code child}.
         */
        public Builder join(String name, Consumer<Builder> child) {
            joins.add(new PendingJoin(name, Objects.requireNonNull(child, "child"), null, null));
            return this;
        }

        /**
         * Joins {@code name} from a loader of your own, keyed by this type's {@code keyField} (a
         * repeated field joins a list, one entity per id); the loaded entities are kept whole.
         * Batched and chunked like a relationship, but not through the per-type cache.
         */
        public Builder joinWith(String name, BatchLoader loader, String keyField) {
            return joinWith(name, loader, keyField, Builder::selectAll);
        }

        /**
         * As {@link #joinWith(String, BatchLoader, String)}, with the fields to keep of the loaded
         * entities. Their type is unknown, so {@code child} can select and {@code joinWith}, not join.
         */
        public Builder joinWith(String name, BatchLoader loader, String keyField, Consumer<Builder> child) {
            joins.add(new PendingJoin(
                    name,
                    Objects.requireNonNull(child, "child"),
                    Objects.requireNonNull(loader, "loader"),
                    Objects.requireNonNull(keyField, "keyField")));
            return this;
        }

        /** What to do with an item whose join key is unset; SKIP by default. Applies to the whole plan. */
        public Builder onMissingKey(MissingKey policy) {
            this.onMissingKey = Objects.requireNonNull(policy, "policy");
            return this;
        }

        /**
         * At most {@code n} keys per backend call for this plan's loads, narrowing (never widening)
         * {@code shiguchi.graphql.data-loader.max-batch-size}; 0 (the default) keeps the configured size.
         */
        public Builder maxBatch(int n) {
            if (n < 0) throw new IllegalArgumentException("maxBatch must be >= 0: " + n);
            this.maxBatch = n;
            return this;
        }

        /**
         * Makes every result list, per item, the entities it was built from ({@link
         * EnrichResult#dependencies()}): what to re-enrich when one of them changes. Off by default; it
         * costs a set per item. Applies to the whole plan.
         */
        public Builder trackDependencies() {
            this.trackDependencies = true;
            return this;
        }

        /** The plan, every field and relationship checked against the descriptors. */
        public EnrichmentPlan build() {
            return build(onMissingKey, maxBatch, trackDependencies);
        }

        private EnrichmentPlan build(MissingKey rootMissing, int rootMaxBatch, boolean track) {
            List<String> kept = new ArrayList<>(includes.size());
            for (String field : includes) kept.add(jsonName(field));
            List<Join> built = new ArrayList<>(joins.size());
            Set<String> names = new HashSet<>(kept);
            for (PendingJoin pending : joins) {
                if (!names.add(pending.name())) {
                    throw new IllegalArgumentException(
                            "Field " + typeName() + "." + pending.name() + " is selected twice");
                }
                if (pending.loader() != null) {
                    Builder child = new Builder(null, resolver, types); // a custom loader's entities are untyped
                    pending.child().accept(child);
                    FieldDescriptor keyField = field(pending.keyField());
                    boolean list = keyField != null && keyField.isRepeated();
                    built.add(new Join(
                            pending.name(),
                            keyField == null ? pending.keyField() : keyField.getJsonName(),
                            false,
                            list,
                            null,
                            pending.loader(),
                            child.build(rootMissing, rootMaxBatch, track),
                            null,
                            keyField == null ? null : keyField.getType(),
                            null));
                    continue;
                }
                Relationship rel = relationship(pending.name());
                Descriptor related = types.apply(rel.resolvedType());
                if (related == null) {
                    throw new IllegalArgumentException("Relationship " + typeName() + "." + pending.name()
                            + " resolves to type " + rel.resolvedType() + ", which no loaded descriptor declares");
                }
                Builder child = new Builder(related, resolver, types);
                pending.child().accept(child);
                String childKey = rel.many()
                        ? resolver.batchKey(related)
                                .map(RelationshipSource.BatchKey::jsonName)
                                .orElse(RelationshipResolver.DEFAULT_BATCH_KEY)
                        : null;
                FieldDescriptor keyField = field(rel.idJsonName());
                built.add(new Join(
                        rel.fieldName(),
                        rel.idJsonName(),
                        rel.many(),
                        rel.idList(),
                        rel.loaderName(),
                        null,
                        child.build(rootMissing, rootMaxBatch, track),
                        childKey,
                        keyField == null ? null : keyField.getType(),
                        typeOf(related, childKey)));
            }
            return new EnrichmentPlan(
                    type,
                    type == null ? null : resolver.names().of(type),
                    selectAll || (kept.isEmpty() && built.isEmpty()) ? null : List.copyOf(kept),
                    List.copyOf(built),
                    rootMissing,
                    rootMaxBatch,
                    track);
        }

        private String typeName() {
            return type == null ? "(custom loader entity)" : type.getName();
        }

        private static FieldDescriptor.Type typeOf(Descriptor message, String jsonName) {
            for (FieldDescriptor fd : message.getFields()) {
                if (fd.getJsonName().equals(jsonName)) return fd.getType();
            }
            return null;
        }

        private FieldDescriptor field(String name) {
            if (type == null) return null;
            for (FieldDescriptor fd : type.getFields()) {
                if (fd.getJsonName().equals(name) || fd.getName().equals(name)) return fd;
            }
            throw new IllegalArgumentException("Unknown field " + type.getName() + "." + name + "; known: "
                    + type.getFields().stream()
                            .map(FieldDescriptor::getJsonName)
                            .toList());
        }

        private String jsonName(String name) {
            FieldDescriptor fd = field(name);
            return fd == null ? name : fd.getJsonName();
        }

        /** The relationship field {@code name} of this type, decided by the same resolver as the schema. */
        private Relationship relationship(String name) {
            if (type == null) {
                throw new IllegalArgumentException("Cannot join " + name
                        + " on the entities of a custom loader: their type is unknown; use joinWith");
            }
            List<String> known = new ArrayList<>();
            for (FieldDescriptor fd : type.getFields()) {
                for (Relationship r : resolver.relationships(type, fd)) {
                    if (r.fieldName().equals(name) || r.fieldName().equals(camel(name))) return r;
                    known.add(r.fieldName());
                }
            }
            throw new IllegalArgumentException("No relationship " + type.getName() + "." + name + "; known: " + known);
        }

        private static String camel(String snake) {
            StringBuilder sb = new StringBuilder(snake.length());
            boolean up = false;
            for (char c : snake.toCharArray()) {
                if (c == '_') {
                    up = true;
                } else {
                    sb.append(up ? Character.toUpperCase(c) : c);
                    up = false;
                }
            }
            return sb.toString();
        }
    }
}
