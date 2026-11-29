package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import io.grpc.Metadata;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import reactor.core.publisher.Mono;

/**
 * The {@link Enricher} of a gateway application: plans see the relationships the GraphQL schema
 * has, and loads go through the schema's {@link BatchLoaderPipeline}, so chunking, concurrency and
 * the per-type cache ({@code shiguchi.graphql.data-loader.cache.<Type>}) are shared with GraphQL
 * requests. A bean whenever GraphQL is on, with or without a web server; an {@link Enricher} bean
 * of your own replaces it.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public class GraphQlEnricher implements Enricher {

    private final GraphQlSchemaBuilder schema;
    private final GrpcRouteRegistry registry;
    private final EnrichmentExecutor executor;
    private final BatchLoaderPipeline pipeline;

    public GraphQlEnricher(BatchLoaderPipeline pipeline, GraphQlSchemaBuilder schema, GrpcRouteRegistry registry) {
        this.pipeline = pipeline;
        this.schema = schema;
        this.registry = registry;
        this.executor = new EnrichmentExecutor(EnrichmentExecutor.Loaders.of(pipeline));
    }

    @Override
    public Mono<EnrichResult> enrich(EnrichmentPlan plan, List<?> items, Metadata metadata) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(items, "items");
        return executor.enrich(plan, items, metadata);
    }

    @Override
    public EnrichmentPlan.Builder plan(String typeName) {
        Descriptor type = descriptor(typeName);
        if (type == null) {
            throw new IllegalArgumentException("No loaded service declares a message type " + typeName);
        }
        return plan(type);
    }

    @Override
    public EnrichmentPlan.Builder plan(Descriptor type) {
        // read now, not at construction: services and relationship sources load after this bean
        RelationshipResolver resolver = schema.relationshipResolver();
        if (resolver.names() == GraphQlTypeNames.IDENTITY) {
            // no schema built yet: name the types as the loaders do
            resolver = resolver.withNames(pipeline.typeNames());
        }
        return new EnrichmentPlan.Builder(type, resolver, this::descriptor);
    }

    @Override
    public EnrichmentPlan fromSelection(String typeName, String selection) {
        return EnrichmentPlan.fromSelection(plan(typeName), selection);
    }

    @Override
    public Optional<BatchLoader> loader(String typeName) {
        String name = canonicalTypeName(typeName);
        if (!pipeline.has(name)) return Optional.empty();
        return Optional.of((keys, metadata) -> pipeline.load(name, keys, metadata));
    }

    @Override
    public String canonicalTypeName(String typeName) {
        return GrpcBatchDataLoaderRegistrar.canonicalLoaderName(typeName, names());
    }

    /** The names in effect: the schema's once it is built, the loaders' before. */
    private GraphQlTypeNames names() {
        GraphQlTypeNames names = schema.typeNames();
        return names == GraphQlTypeNames.IDENTITY ? pipeline.typeNames() : names;
    }

    /**
     * The message type {@code name} names, from the services as they are loaded now: a proto full
     * name (a leading dot allowed), a GraphQL type name (renamed or prefixed), or a simple proto name.
     */
    private Descriptor descriptor(String name) {
        if (name == null || name.isEmpty()) return null;
        String full = name.startsWith(".") ? name.substring(1) : name;
        Descriptor d = byFullName(full);
        if (d != null) return d;
        GraphQlTypeNames names = names();
        String fullName = names.fullNameOf(names.canonical(name));
        if (fullName != null && (d = byFullName(fullName)) != null) return d;
        for (ServiceEndpointContext ctx : registry.contextsInStableOrder()) {
            for (FileDescriptor file : ctx.getFileDescriptors().values()) {
                d = EnrichmentPlan.findByName(file.getMessageTypes(), name);
                if (d != null) return d;
            }
        }
        return null;
    }

    private Descriptor byFullName(String fullName) {
        if (fullName.indexOf('.') < 0) return null; // a simple name: no package, not nested
        for (ServiceEndpointContext ctx : registry.contextsInStableOrder()) {
            for (FileDescriptor file : ctx.getFileDescriptors().values()) {
                String pkg = file.getPackage();
                if (!pkg.isEmpty() && !fullName.startsWith(pkg + ".")) continue;
                String rest = pkg.isEmpty() ? fullName : fullName.substring(pkg.length() + 1);
                Descriptor d = nested(file.getMessageTypes(), rest);
                if (d != null) return d;
            }
        }
        return null;
    }

    private static Descriptor nested(List<Descriptor> types, String path) {
        int dot = path.indexOf('.');
        String head = dot < 0 ? path : path.substring(0, dot);
        for (Descriptor t : types) {
            if (!t.getName().equals(head)) continue;
            return dot < 0 ? t : nested(t.getNestedTypes(), path.substring(dot + 1));
        }
        return null;
    }
}
