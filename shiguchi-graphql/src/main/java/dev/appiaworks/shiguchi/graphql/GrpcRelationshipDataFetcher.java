package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Descriptors.FieldDescriptor;
import dev.appiaworks.shiguchi.config.DataLoaderConfig;
import graphql.schema.DataFetcher;
import graphql.schema.DataFetchingEnvironment;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.dataloader.DataLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * DataFetcher for GraphQL fields that are references to other types via ID.
 *
 * <p>For a field marked with {@code resolves_type} (e.g., {@code author: Author} resolved from
 * {@code authorId}), this fetcher:
 * <ol>
 *   <li>Gets the ID from the parent Map using the ID field's JSON name (camelCase)</li>
 *   <li>Delegates to the DataLoader for the resolved GraphQL type</li>
 *   <li>Returns a CompletableFuture to be resolved by the DataLoader's batch provider</li>
 * </ol>
 *
 * <p>Wired up by {@link GatewayDataFetcherRegistrar} for every {@code resolves_type} field, on
 * nested types too.
 *
 * <p>Failures: a key the backend did not return resolves to null (a list relationship to {@code
 * []}) without an error. A key whose batch failed (backend error, timeout) fails the field under
 * {@code data-loader.on-error: ERROR} (the default), so the response carries an error from {@link
 * GrpcGraphQlExceptionHandler} with {@code extensions.grpcCode}; under {@code NULL} it resolves to
 * null and only a warning is logged. A failed load is null for every shape, lists included, so a
 * client can tell it from a parent that has no children ({@code []}); that holds for the keys past
 * the per-loader error cap too, whose errors are folded into one summary error.
 *
 * <p>A blank string id (an unset proto3 {@code string}) is treated as no id: no load is scheduled.
 * A numeric {@code 0} is sent as a key, since it can be a real id.
 * Without a DataLoader registered for the type, or when no loader is available for it as the batch
 * runs, the first is a warning and null in both modes (a schema without a matching {@code
 * loader_for}); the second fails the batch's keys like any other backend failure.
 */
public class GrpcRelationshipDataFetcher implements DataFetcher<CompletableFuture<Object>> {

    private static final Logger log = LoggerFactory.getLogger(GrpcRelationshipDataFetcher.class);

    private final String idFieldJsonName; // camelCase name of the ID field in the parent Map

    private final String resolvedTypeName; // DataLoader name (the GraphQL type name)

    private final DataLoaderConfig.OnError onError;

    public GrpcRelationshipDataFetcher(String idFieldJsonName, String resolvedTypeName) {
        this(idFieldJsonName, resolvedTypeName, DataLoaderConfig.OnError.ERROR);
    }

    public GrpcRelationshipDataFetcher(
            String idFieldJsonName, String resolvedTypeName, DataLoaderConfig.OnError onError) {
        this(idFieldJsonName, resolvedTypeName, onError, false);
    }

    /**
     * @param many a {@code resolves_many} field: {@code resolvedTypeName} is the one-to-many
     *     loader's name and the value a list of children. A parent without children (or without an
     *     id) gets {@code []}; a failed batch errors the field under ERROR and gives null under
     *     NULL, so a failed load never reads as "no children".
     */
    public GrpcRelationshipDataFetcher(
            String idFieldJsonName, String resolvedTypeName, DataLoaderConfig.OnError onError, boolean many) {
        this(idFieldJsonName, resolvedTypeName, onError, many, false);
    }

    /**
     * @param idList the id field is {@code repeated}: the value is a list with one entity per id, in
     *     order; ids the backend did not return are dropped, a missing or empty list gives {@code []}.
     *     Under NULL a list with any failed id gives null, so a partial list never reads as complete
     *     (the enricher does the same). Blank ids are skipped.
     */
    public GrpcRelationshipDataFetcher(
            String idFieldJsonName,
            String resolvedTypeName,
            DataLoaderConfig.OnError onError,
            boolean many,
            boolean idList) {
        this(idFieldJsonName, resolvedTypeName, onError, many, idList, null);
    }

    /** @param idType the proto type of the id field, so an unsigned id keeps its value; may be null */
    GrpcRelationshipDataFetcher(
            String idFieldJsonName,
            String resolvedTypeName,
            DataLoaderConfig.OnError onError,
            boolean many,
            boolean idList,
            FieldDescriptor.Type idType) {
        this.idType = idType;
        this.idList = idList;
        this.idFieldJsonName = idFieldJsonName;
        this.resolvedTypeName = resolvedTypeName;
        this.onError = onError == null ? DataLoaderConfig.OnError.ERROR : onError;
        this.many = many;
    }

    private final boolean many;

    private final boolean idList;

    private final FieldDescriptor.Type idType;

    /** An idList entry whose load failed: unlike a missing one, it nulls the whole list. */
    private static final Object FAILED = new Object();

    /** A blank string id is no id: an unset proto3 string field. */
    static boolean blank(Object id) {
        return id instanceof CharSequence s && s.toString().isBlank();
    }

    /**
     * The key string of an id read from a decoded message. Java holds an unsigned proto value above
     * the signed maximum as a negative number, which a request would be refused for, so it is written
     * unsigned. Only for values from a response: a client's {@code -1} has to stay {@code -1}.
     */
    static String keyString(Object id, FieldDescriptor.Type type) {
        // an Integer can stand for a uint64 too: a JSON-coded cache reads a small negative long as one
        if ((id instanceof Integer || id instanceof Long) && type != null && ((Number) id).longValue() < 0) {
            long value = ((Number) id).longValue();
            switch (type) {
                case UINT32, FIXED32 -> {
                    return Integer.toUnsignedString((int) value);
                }
                case UINT64, FIXED64 -> {
                    return Long.toUnsignedString(value);
                }
                default -> {}
            }
        }
        return String.valueOf(id);
    }

    private Object none() {
        return many || idList ? java.util.List.of() : null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public CompletableFuture<Object> get(DataFetchingEnvironment env) {
        Object source = env.getSource();
        if (!(source instanceof Map<?, ?> sourceMap)) {
            return CompletableFuture.completedFuture(none());
        }

        Object id = sourceMap.get(idFieldJsonName);
        if (id == null || blank(id)) {
            return CompletableFuture.completedFuture(none());
        }

        DataLoader<String, Object> loader = env.getDataLoader(resolvedTypeName);
        if (loader == null) {
            log.warn(
                    "[Relationship] No DataLoader registered for type '{}' (field: {}). "
                            + "Check that a loader_for annotation targets this type in the proto.",
                    resolvedTypeName,
                    idFieldJsonName);
            return CompletableFuture.completedFuture(null);
        }

        if (idList) return loadAll(loader, id);

        String idStr = keyString(id, idType);
        log.debug("[Relationship] Scheduling DataLoader load: type={} id={}", resolvedTypeName, idStr);

        // The batch call's own timeout (data-loader.timeout, REST timeout-seconds) bounds the wait.
        // A failed key is not swallowed here: its exception reaches GrpcGraphQlExceptionHandler, so
        // the response carries an error (grpcCode, service, method) and the field is null.
        return loader.load(idStr).handle((value, failure) -> {
            if (failure == null) {
                // A failed key past the error cap: its error is in the summary, the field is null.
                if (value == BatchFailureSummary.SUPPRESSED) return null;
                return value == null ? none() : value;
            }
            if (onError == DataLoaderConfig.OnError.NULL) {
                log.warn(
                        "[Relationship] DataLoader load failed for type='{}' id={}: {}",
                        resolvedTypeName,
                        idStr,
                        failure.getMessage());
                return null;
            }
            throw failure instanceof CompletionException completion ? completion : new CompletionException(failure);
        });
    }

    /** One load per id (the DataLoader batches them), results in id order, absent ones dropped. */
    private CompletableFuture<Object> loadAll(DataLoader<String, Object> loader, Object ids) {
        if (!(ids instanceof java.util.Collection<?> collection) || collection.isEmpty()) {
            return CompletableFuture.completedFuture(java.util.List.of());
        }
        java.util.List<CompletableFuture<Object>> loads = new java.util.ArrayList<>(collection.size());
        for (Object id : collection) {
            if (id == null || blank(id)) continue;
            String idStr = keyString(id, idType);
            loads.add(loader.load(idStr).handle((value, failure) -> {
                if (failure == null) return value == BatchFailureSummary.SUPPRESSED ? FAILED : value;
                if (onError == DataLoaderConfig.OnError.NULL) {
                    log.warn(
                            "[Relationship] DataLoader load failed for type='{}' id={}: {}",
                            resolvedTypeName,
                            idStr,
                            failure.getMessage());
                    return FAILED;
                }
                throw failure instanceof CompletionException completion ? completion : new CompletionException(failure);
            }));
        }
        if (loads.isEmpty()) return CompletableFuture.completedFuture(java.util.List.of());
        return CompletableFuture.allOf(loads.toArray(new CompletableFuture[0])).thenApply(ignored -> {
            java.util.List<Object> resolved = new java.util.ArrayList<>(loads.size());
            int failed = 0;
            for (CompletableFuture<Object> load : loads) {
                Object value = load.join();
                if (value == FAILED) failed++;
                else if (value != null) resolved.add(value);
            }
            // Any id failed: null, so a partial list does not read as the complete one.
            return failed > 0 ? null : resolved;
        });
    }
}
