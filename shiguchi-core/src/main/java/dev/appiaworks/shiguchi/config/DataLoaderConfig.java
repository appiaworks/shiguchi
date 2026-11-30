package dev.appiaworks.shiguchi.config;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Batching and caching of the per-type DataLoaders that resolve {@code resolves_type} fields.
 *
 * <p>DataLoaders are request-scoped: without a {@link #cache} entry every GraphQL request batches
 * its own lookups and calls the backend again. A {@code cache} entry keeps loaded entities of that
 * type across requests for {@code ttl}, keyed by entity id only, so only list types whose entities
 * are the same for every caller and change rarely (reference data). Never cache a type whose
 * backend filters or shapes results by the caller's identity.
 */
@Data
@NoArgsConstructor
public class DataLoaderConfig {

    /** Largest number of ids sent in one batch call; larger batches are split. {@code 0} = unlimited. */
    private int maxBatchSize = 0;

    /**
     * Most batch calls of one load that run at the same time once {@link #maxBatchSize} has split it.
     * {@code 0} = unbounded.
     */
    private int maxConcurrentBatches = 4;

    /**
     * Most child entities one parent key may have in a one-to-many (grouped) loader ({@code group_by}).
     * A key over the cap fails (an error on its field under {@code on-error: ERROR}). {@code 0} =
     * unlimited. The backend's response is already decoded when the cap is checked, so it protects
     * the GraphQL response and the gateway's heap after grouping, not the memory spent decoding the
     * upstream response.
     */
    private int maxChildrenPerKey = 0;

    /**
     * Window over which relationship loads of one subscription are coalesced. Every event of a
     * subscription runs its own execution, so without a window each event costs its own batch call
     * per relationship loader. With one, a subscription's loaders dispatch at most once per window:
     * loads from events arriving inside it go out as one batch, at the price of up to one window of
     * added latency per event. Queries and mutations are unaffected. {@code 0} (default) = dispatch
     * per event.
     */
    private Duration subscriptionBatchWindow = Duration.ZERO;

    /** How long one gRPC batch call may take before it fails; see {@link #onError} for what its keys then resolve to. */
    private Duration timeout = Duration.ofSeconds(10);

    /** Cross-request entity cache per GraphQL type name (the {@code loader_for} value). Empty by default. */
    private Map<String, TypeCache> cache = new LinkedHashMap<>();

    /**
     * Where the {@link #cache} entries live: {@link CacheProvider#SHIGUCHI} (default) keeps each type in
     * an in-memory Caffeine cache sized by its {@code ttl}/{@code max-size}; {@link CacheProvider#SPRING}
     * uses the cache {@code shiguchi-<Type>} of the application's Spring {@code CacheManager} for each
     * listed type, configured through {@code spring.cache.*}. The per-type {@code ttl} and
     * {@code refresh-after} apply to both (each entry carries its own lifetimes); {@code max-size} is
     * ignored by {@link CacheProvider#SPRING}, whose cache the manager bounds.
     */
    private CacheProvider cacheProvider = CacheProvider.SHIGUCHI;

    /**
     * Bean name of the {@code CacheManager} the {@link CacheProvider#SPRING} provider uses. Blank = the
     * primary (or only) {@code CacheManager}. Ignored by the {@link CacheProvider#SHIGUCHI} provider.
     */
    private String cacheManager;

    /**
     * What a failed batch load does to the fields waiting on it: {@link OnError#ERROR} (the default)
     * reports a GraphQL error on each of them, {@link OnError#NULL} resolves them to null without one.
     * In YAML quote the value ({@code "NULL"}): a bare {@code NULL} is YAML's null literal and leaves the default.
     */
    private OnError onError = OnError.ERROR;

    /**
     * Per GraphQL type settings (the {@code loader_for} name). Today only the pin that decides which
     * endpoint's loader a type uses when several endpoints declare one. Empty by default.
     */
    private Map<String, TypeConfig> types = new LinkedHashMap<>();

    public OnError getOnError() {
        return onError == null ? OnError.ERROR : onError;
    }

    /** How a failed batch load shows in the response. */
    public enum OnError {
        /** The relationship fields it failed resolve to null and carry a typed error. */
        ERROR,
        /** The relationship fields it failed resolve to null, with no error. */
        NULL
    }

    @Data
    @NoArgsConstructor
    public static class TypeConfig {
        /**
         * The service endpoint (its configured name) whose loader serves this type when more than one
         * endpoint declares a {@code loader_for} for it. It decides the loader only, not which endpoint
         * serves the Query field. Blank = no pin.
         */
        private String endpoint;
    }

    @Data
    @NoArgsConstructor
    public static class TypeCache {
        /** How long a loaded entity is served before it is fetched again. */
        private Duration ttl = Duration.ofHours(1);
        /** Most entities of this type kept in memory. Built-in provider only. */
        private long maxSize = 10_000;
        /**
         * Age after which a cached entity is reloaded in the background on its next read, while that
         * read is still served the cached value. Must be shorter than {@link #ttl}. Unset = no refresh.
         * The reload runs with the identity of the request that read the stale entity. Applies to
         * both cache providers.
         */
        private Duration refreshAfter;
    }
}
