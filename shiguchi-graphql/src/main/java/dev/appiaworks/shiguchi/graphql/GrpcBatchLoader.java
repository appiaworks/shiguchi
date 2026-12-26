package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Descriptors;
import dev.appiaworks.shiguchi.cache.store.SchemaFingerprint;
import dev.appiaworks.shiguchi.rest.ReactiveGrpcDispatcher;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Reactive batch loader for gRPC endpoints that support batching.
 *
 * <p>Given a list of string IDs, dispatches a single gRPC call and returns a
 * {@code Mono<Map<K,V>>} keyed by entity ID. Absent keys produce no entry; the DataLoader
 * maps them to null automatically via {@code registerMappedBatchLoader}.
 *
 * <p>Server-streaming RPCs ({@code returns (stream T)}) are collected via
 * {@code dispatchStreamingToMap}; unary RPCs extract a repeated field from the response.
 */
public class GrpcBatchLoader implements BatchLoader {
    private static final Logger log = LoggerFactory.getLogger(GrpcBatchLoader.class);

    private final RouteDefinition route;
    private final ServiceEndpointContext ctx;
    private final ReactiveGrpcDispatcher dispatcher;
    private final String batchKeyJsonName;
    private final String batchResultJsonName;
    private final String entityKeyJsonName;
    private final Duration timeout;
    private volatile String shapeFingerprint;

    public GrpcBatchLoader(
            RouteDefinition route,
            ServiceEndpointContext ctx,
            ReactiveGrpcDispatcher dispatcher,
            String batchKeyJsonName,
            String batchResultJsonName,
            String entityKeyJsonName) {
        this(route, ctx, dispatcher, batchKeyJsonName, batchResultJsonName, entityKeyJsonName, Duration.ofSeconds(10));
    }

    /** {@code timeout} bounds one batch call; past it the call fails with a {@code TimeoutException}. */
    public GrpcBatchLoader(
            RouteDefinition route,
            ServiceEndpointContext ctx,
            ReactiveGrpcDispatcher dispatcher,
            String batchKeyJsonName,
            String batchResultJsonName,
            String entityKeyJsonName,
            Duration timeout) {
        this.timeout = timeout;
        this.route = route;
        this.ctx = ctx;
        this.dispatcher = dispatcher;
        this.batchKeyJsonName = batchKeyJsonName;
        this.batchResultJsonName = batchResultJsonName;
        this.entityKeyJsonName = entityKeyJsonName;
    }

    public Mono<Map<String, Map<String, Object>>> loadMapped(List<String> keys, Metadata metadata) {
        return loadItems(keys, metadata).map(this::byEntityKey);
    }

    /**
     * The entities the batch call returned, in the order the backend sent them: the dispatch, the
     * timeout and the error mapping shared by the by-id loader and {@link GrpcGroupedBatchLoader}.
     */
    @SuppressWarnings("unchecked")
    Mono<List<Map<String, Object>>> loadItems(List<String> keys, Metadata metadata) {
        log.debug("[BatchLoader] Dispatching batch for route={} keys={}", route.getGraphQlName(), keys);

        // The pipeline hands over a list it owns and never touches again, so it is sent as it is.
        Map<String, Object> requestArgs = Map.of(batchKeyJsonName, keys);

        if (route.getMethodType() == MethodDescriptor.MethodType.SERVER_STREAMING) {
            // Streaming batch RPC: each stream item is one entity; collect into map keyed by entity key.
            return dispatcher
                    .dispatchStreamingToMap(route, ctx, requestArgs, metadata)
                    .timeout(timeout)
                    .collectList()
                    .map(items -> {
                        log.debug("[BatchLoader] Got {} results for route={}", items.size(), route.getGraphQlName());
                        return items;
                    })
                    .onErrorMap(io.grpc.StatusRuntimeException.class, this::backendError)
                    .doOnError(ex -> log.warn(
                            "[BatchLoader] Batch load failed for route={}: {}",
                            route.getGraphQlName(),
                            ex.getMessage()));
        }

        // Unary batch RPC: single response contains a repeated result field.
        return dispatcher
                .dispatchToMap(route, ctx, requestArgs, metadata)
                .timeout(
                        timeout,
                        Mono.error(new java.util.concurrent.TimeoutException(
                                "Batch gRPC call timed out for route: " + route.getGraphQlName())))
                .map(response -> {
                    List<Map<String, Object>> items =
                            (List<Map<String, Object>>) response.getOrDefault(batchResultJsonName, List.of());
                    log.debug("[BatchLoader] Got {} results for route={}", items.size(), route.getGraphQlName());
                    return items;
                })
                .onErrorMap(io.grpc.StatusRuntimeException.class, this::backendError)
                .doOnError(ex -> log.warn(
                        "[BatchLoader] Batch load failed for route={}: {}", route.getGraphQlName(), ex.getMessage()));
    }

    /**
     * The shape this loader maps entities in, for cache entries shared across deploys: the entity
     * message's descriptor closure plus the service's configuration. Coarse on purpose (any change to
     * those files or to the service's config gives a new shape); null when the method is unknown.
     */
    String shapeFingerprint() {
        String fingerprint = shapeFingerprint;
        if (fingerprint != null) return fingerprint;
        Descriptors.Descriptor entity = entityDescriptor();
        if (entity == null) return null;
        String config = ctx.getConfig() == null ? "" : SchemaFingerprint.shapeOf(ctx.getConfig());
        fingerprint = SchemaFingerprint.of(List.of(entity.getFile()), entity.getFullName() + "\n" + config);
        shapeFingerprint = fingerprint;
        return fingerprint;
    }

    /** The message one entity is: a stream item, or an item of the response's result field. */
    private Descriptors.Descriptor entityDescriptor() {
        if (ctx == null) return null;
        Descriptors.MethodDescriptor method = ctx.lookupMethod(route.getFullServiceName(), route.getMethodName())
                .orElse(null);
        if (method == null) return null;
        Descriptors.Descriptor output = method.getOutputType();
        if (route.getMethodType() == MethodDescriptor.MethodType.SERVER_STREAMING) return output;
        for (Descriptors.FieldDescriptor field : output.getFields()) {
            if (field.getJsonName().equals(batchResultJsonName)
                    && field.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE) {
                return field.getMessageType();
            }
        }
        return null;
    }

    /** A gRPC failure with the service and method it came from, so the error a client sees names its backend. */
    private GrpcBackendException backendError(io.grpc.StatusRuntimeException failure) {
        return new GrpcBackendException(
                route.getFullServiceName(), route.getMethodName(), failure, ctx == null ? null : ctx.getTypeRegistry());
    }

    /**
     * How a key read from an entity's {@code jsonName} field is written, so that it equals the key
     * that asked for it: unsigned fields unsigned.
     */
    Function<Object, String> keyFunction(String jsonName) {
        Descriptors.Descriptor entity = entityDescriptor();
        Descriptors.FieldDescriptor.Type type = null;
        if (entity != null) {
            for (Descriptors.FieldDescriptor field : entity.getFields()) {
                if (field.getJsonName().equals(jsonName)) type = field.getType();
            }
        }
        Descriptors.FieldDescriptor.Type keyType = type;
        return key -> GrpcRelationshipDataFetcher.keyString(key, keyType);
    }

    /** The items by their key field, the first of a repeated key winning. */
    private Map<String, Map<String, Object>> byEntityKey(List<Map<String, Object>> items) {
        Map<String, Map<String, Object>> byKey = new LinkedHashMap<>(items.size() * 4 / 3 + 1);
        Function<Object, String> keyOf = keyFunction(entityKeyJsonName);
        for (Map<String, Object> item : items) {
            byKey.putIfAbsent(keyOf.apply(item.get(entityKeyJsonName)), item);
        }
        return byKey;
    }
}
