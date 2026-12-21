package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.shiguchi.config.DataLoaderConfig;
import dev.appiaworks.shiguchi.config.FederationConfig;
import dev.appiaworks.shiguchi.gateway.GrpcMetadataPopulator;
import dev.appiaworks.shiguchi.logging.LogThrottle;
import graphql.GraphQLError;
import graphql.GraphqlErrorBuilder;
import graphql.execution.DataFetcherExceptionHandlerParameters;
import graphql.execution.DataFetcherResult;
import graphql.schema.DataFetchingEnvironment;
import io.grpc.Metadata;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Handles the two Apollo Federation protocol queries:
 *
 *   _service { sdl }        — returns this subgraph's SDL so a router can stitch schemas
 *   _entities(representations) — resolves a batch of typed entity representations by ID
 *
 * Both are registered as DGS data fetchers by {@link GatewayDataFetcherRegistrar} when
 * federation is enabled.
 *
 * _entities protocol (Federation v1/v2):
 *   Each representation is a JSON object with at least __typename and the @key field(s).
 *   Representations are grouped by __typename, dispatched through the {@link BatchLoaderPipeline}
 *   (de-duplicated, cached and split like every other batch load; the loader is gRPC or REST),
 *   then reassembled in the original input order (null for unresolved entries).
 */
public class FederationDataFetcher {

    private static final Logger log = LoggerFactory.getLogger(FederationDataFetcher.class);
    private final LogThrottle warnings = new LogThrottle();

    private final GraphQlSchemaBuilder schemaBuilder;
    private final BatchLoaderPipeline pipeline;
    private final GrpcMetadataPopulator metadataPopulator;
    private final int maxRepresentations;

    public FederationDataFetcher(GraphQlSchemaBuilder schemaBuilder, GrpcBatchDataLoaderRegistrar loaderRegistrar) {
        this(schemaBuilder, loaderRegistrar, null);
    }

    public FederationDataFetcher(
            GraphQlSchemaBuilder schemaBuilder,
            GrpcBatchDataLoaderRegistrar loaderRegistrar,
            RestBatchDataLoaderRegistrar restLoaderRegistrar) {
        this(schemaBuilder, loaderRegistrar, restLoaderRegistrar, null);
    }

    /** With a populator the entity loads carry the caller's metadata exactly as the other GraphQL calls do. */
    public FederationDataFetcher(
            GraphQlSchemaBuilder schemaBuilder,
            GrpcBatchDataLoaderRegistrar loaderRegistrar,
            RestBatchDataLoaderRegistrar restLoaderRegistrar,
            GrpcMetadataPopulator metadataPopulator) {
        this(
                schemaBuilder,
                new BatchLoaderPipeline(loaderRegistrar, restLoaderRegistrar, new DataLoaderConfig()),
                metadataPopulator);
    }

    /** The entity loads go through the shared pipeline: de-duplicated, cached and split as configured. */
    FederationDataFetcher(
            GraphQlSchemaBuilder schemaBuilder, BatchLoaderPipeline pipeline, GrpcMetadataPopulator metadataPopulator) {
        this(schemaBuilder, pipeline, metadataPopulator, new FederationConfig().getMaxRepresentations());
    }

    /** {@code maxRepresentations} caps one {@code _entities} call; 0 or negative means no cap. */
    public FederationDataFetcher(
            GraphQlSchemaBuilder schemaBuilder,
            BatchLoaderPipeline pipeline,
            GrpcMetadataPopulator metadataPopulator,
            int maxRepresentations) {
        this.schemaBuilder = schemaBuilder;
        this.pipeline = pipeline;
        this.metadataPopulator = metadataPopulator;
        this.maxRepresentations = maxRepresentations;
    }

    /** Data fetcher for Query._service — returns { sdl: "..." }. */
    public Object fetchService(DataFetchingEnvironment env) {
        return Map.of("sdl", schemaBuilder.getGeneratedSdl());
    }

    /**
     * Data fetcher for Query._entities — resolves representations to entity objects.
     *
     * Returns the entities, each element corresponding to the input representation at the same
     * index (null when unresolvable). When the loads of a type fail, that type's positions stay
     * null and the result carries one error for the type (the first failure of its batch), so the
     * entities of the other types still come back. A call with more representations than
     * {@code max-representations} loads nothing and returns a null result with one error.
     */
    public CompletableFuture<DataFetcherResult<List<Object>>> fetchEntities(DataFetchingEnvironment env) {
        List<Map<String, Object>> representations = env.getArgument("representations");
        if (representations == null || representations.isEmpty()) {
            return CompletableFuture.completedFuture(
                    DataFetcherResult.<List<Object>>newResult().data(List.of()).build());
        }

        if (maxRepresentations > 0 && representations.size() > maxRepresentations) {
            GraphqlErrorBuilder<?> tooMany = GraphqlErrorBuilder.newError()
                    .message("_entities accepts at most " + maxRepresentations + " representations per call, got "
                            + representations.size())
                    .extensions(Map.of("code", "TOO_MANY_REPRESENTATIONS"));
            if (env.getExecutionStepInfo() != null)
                tooMany.path(env.getExecutionStepInfo().getPath());
            if (env.getField() != null) tooMany.location(env.getField().getSourceLocation());
            return CompletableFuture.completedFuture(DataFetcherResult.<List<Object>>newResult()
                    .error(tooMany.build())
                    .build());
        }

        Mono<Metadata> metadata = GraphQlMetadata.build(env.getGraphQlContext(), metadataPopulator)
                .cache();

        // Group indices by __typename so we can batch per type
        Map<String, List<Integer>> indicesByType = new LinkedHashMap<>();
        Map<String, List<String>> idsByType = new LinkedHashMap<>();
        Map<String, String> typeToKeyField = schemaBuilder.getFederationKeys();

        for (int i = 0; i < representations.size(); i++) {
            Map<String, Object> rep = representations.get(i);
            String typeName = (String) rep.get("__typename");
            if (typeName == null) {
                warnings.warn(log, "[Federation] Representation at index {} missing __typename; skipping", i);
                continue;
            }
            String keyField = typeToKeyField.get(typeName);
            if (keyField == null) {
                warnings.warn(log, "[Federation] No @key registered for type '{}'; skipping", printable(typeName));
                continue;
            }
            Object idObj = rep.get(keyField);
            // A blank string key is no key (an unset proto3 string): no backend call, the entity is null.
            if (idObj == null || GrpcRelationshipDataFetcher.blank(idObj)) {
                warnings.warn(
                        log,
                        "[Federation] Representation for type '{}' missing key field '{}'; skipping",
                        typeName,
                        keyField);
                continue;
            }
            String id = String.valueOf(idObj);
            indicesByType.computeIfAbsent(typeName, k -> new ArrayList<>()).add(i);
            idsByType.computeIfAbsent(typeName, k -> new ArrayList<>()).add(id);
        }

        // Dispatch per type and assemble results
        Object[] results = new Object[representations.size()];

        List<GraphQLError> errors = Collections.synchronizedList(new ArrayList<>());
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (Map.Entry<String, List<Integer>> entry : indicesByType.entrySet()) {
            String typeName = entry.getKey();
            List<Integer> indices = entry.getValue();
            List<String> ids = idsByType.get(typeName);

            if (!pipeline.has(typeName)) {
                warnings.warn(
                        log,
                        "[Federation] No batch loader for type '{}'; {} representations will be null",
                        typeName,
                        ids.size());
                continue;
            }

            CompletableFuture<Void> f = GraphQlRequestContext.withCaller(
                            env.getGraphQlContext(), metadata.flatMap(md -> pipeline.loadOutcome(typeName, ids, md)))
                    .toFuture()
                    .thenAccept(outcome -> {
                        Map<String, Map<String, Object>> entityMap = outcome.entities();
                        if (outcome.hasFailures()) {
                            errors.add(entityError(
                                    env, outcome.failures().values().iterator().next()));
                        }
                        for (int j = 0; j < indices.size(); j++) {
                            int resultIdx = indices.get(j);
                            String id = ids.get(j);
                            results[resultIdx] = entityMap.get(id);
                        }
                    })
                    .exceptionally(ex -> {
                        warnings.warn(
                                log, "[Federation] Batch load failed for type '{}': {}", typeName, ex.getMessage());
                        errors.add(entityError(env, ex));
                        return null;
                    });
            futures.add(f);
        }

        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                .thenApply(v -> {
                    List<Object> list = new ArrayList<>(representations.size());
                    for (Object r : results) list.add(r);
                    return DataFetcherResult.<List<Object>>newResult()
                            .data(list)
                            .errors(new ArrayList<>(errors))
                            .build();
                });
    }

    /** The GraphQL error of a failed entity load, shaped like the other backend errors (grpcCode, ...). */
    private static GraphQLError entityError(DataFetchingEnvironment env, Throwable failure) {
        GraphQLError error = GrpcGraphQlExceptionHandler.toGraphQlError(
                DataFetcherExceptionHandlerParameters.newExceptionParameters()
                        .dataFetchingEnvironment(env)
                        .exception(failure)
                        .build(),
                false);
        if (error != null) return error;
        GraphqlErrorBuilder<?> fallback =
                GraphqlErrorBuilder.newError().message("Entity load failed: " + failure.getMessage());
        if (env.getExecutionStepInfo() != null)
            fallback.path(env.getExecutionStepInfo().getPath());
        if (env.getField() != null) fallback.location(env.getField().getSourceLocation());
        return fallback.build();
    }

    /** A client-chosen value, safe to put on one log line: control characters escaped, length capped. */
    private static String printable(String value) {
        int end = Math.min(value.length(), 128);
        StringBuilder out = new StringBuilder(end);
        for (int i = 0; i < end; i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c) || c == 0x2028 || c == 0x2029) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return end < value.length() ? out.append("...").toString() : out.toString();
    }
}
