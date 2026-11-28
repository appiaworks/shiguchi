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
        return new EnrichmentPlan.Builder(type, schema.relationshipResolver(), this::descriptor);
    }

    @Override
    public EnrichmentPlan fromSelection(String typeName, String selection) {
        return EnrichmentPlan.fromSelection(plan(typeName), selection);
    }

    @Override
    public Optional<BatchLoader> loader(String typeName) {
        if (!pipeline.has(typeName)) return Optional.empty();
        return Optional.of((keys, metadata) -> pipeline.load(typeName, keys, metadata));
    }

    /** The message type the schema names {@code simpleName}, from the services as they are loaded now. */
    private Descriptor descriptor(String simpleName) {
        for (ServiceEndpointContext ctx : registry.contextsInStableOrder()) {
            for (FileDescriptor file : ctx.getFileDescriptors().values()) {
                Descriptor d = EnrichmentPlan.findByName(file.getMessageTypes(), simpleName);
                if (d != null) return d;
            }
        }
        return null;
    }
}
