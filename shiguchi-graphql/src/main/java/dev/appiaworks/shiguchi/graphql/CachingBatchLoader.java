package dev.appiaworks.shiguchi.graphql;

import com.github.benmanes.caffeine.cache.Ticker;
import dev.appiaworks.shiguchi.config.DataLoaderConfig;
import io.grpc.Metadata;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Serves entities from a cross-request cache and asks the delegate only for the ids it misses.
 *
 * <p>Entities are cached by id alone, whoever asked for them, so this is only for types whose
 * entities are the same for every caller. Ids the backend did not return are not cached, and a
 * failed batch caches nothing. A load stores what it got only when no explicit put or evict of the
 * id happened since it started, so a slow backend answer never overwrites a newer write. With
 * {@code refresh-after}, a stale entity is still served and its id is reloaded in the background,
 * batched with the other stale ids of the same load and skipped when a reload of it is already
 * running; a failed reload keeps the old entity until its TTL, and an id the backend no longer
 * returns is evicted. A cache that fails is skipped: every id is loaded from the delegate.
 */
final class CachingBatchLoader implements BatchOutcome.Loader {

    private static final Logger log = LoggerFactory.getLogger(CachingBatchLoader.class);

    private final BatchLoader delegate;
    private final DataLoaderCaches.Store store;

    CachingBatchLoader(BatchLoader delegate, DataLoaderConfig.TypeCache config) {
        this(delegate, config, Ticker.systemTicker());
    }

    CachingBatchLoader(BatchLoader delegate, DataLoaderConfig.TypeCache config, Ticker ticker) {
        this(delegate, DataLoaderCaches.standalone(config, ticker));
    }

    CachingBatchLoader(BatchLoader delegate, DataLoaderCaches.Store store) {
        this.delegate = delegate;
        this.store = store;
    }

    @Override
    public Mono<Map<String, Map<String, Object>>> loadMapped(List<String> keys, Metadata metadata) {
        return loadOutcome(keys, metadata).flatMap(BatchOutcome::strict);
    }

    /**
     * Cached entities plus what the delegate loads for the rest. Only entities are cached: an id
     * the backend did not return, and one whose load failed, are asked for again next time.
     */
    @Override
    public Mono<BatchOutcome> loadOutcome(List<String> keys, Metadata metadata) {
        return store.lookupFound(keys).flatMap(lookup -> {
            Map<String, DataLoaderCaches.Hit> found = lookup.hits();
            Map<String, Map<String, Object>> hits = new LinkedHashMap<>();
            List<String> misses = new ArrayList<>();
            List<String> stale = null;
            for (String key : keys) {
                DataLoaderCaches.Hit hit = found.get(key);
                if (hit == null) {
                    misses.add(key);
                    continue;
                }
                hits.put(key, hit.entity());
                if (hit.stale()) {
                    if (stale == null) stale = new ArrayList<>();
                    stale.add(key);
                }
            }
            if (stale != null) refresh(stale, metadata, lookup.token());
            if (misses.isEmpty()) {
                return Mono.just(BatchOutcome.ok(hits));
            }
            long g0 = store.generation();
            return BatchOutcome.of(delegate, misses, metadata).flatMap(loaded -> {
                BatchOutcome result;
                if (hits.isEmpty()) {
                    result = loaded;
                } else {
                    Map<String, Map<String, Object>> merged = new LinkedHashMap<>(hits);
                    merged.putAll(loaded.entities());
                    result = new BatchOutcome(merged, loaded.failures());
                }
                return store.storeLoaded(loaded.entities(), g0, lookup.token()).thenReturn(result);
            });
        });
    }

    /**
     * Reloads the stale ids no other reload is fetching, in the background, with the reader's
     * metadata. Each id ends one way: reloaded, failed (the old entity is kept), or not returned
     * (evicted, unless a newer write landed since the reload started). The claim is released once
     * the writes are handed to the cache.
     */
    private void refresh(List<String> stale, Metadata metadata, Object token) {
        List<String> claimed = store.claimRefresh(stale);
        if (claimed.isEmpty()) return;
        long g0 = store.generation();
        BatchOutcome.of(delegate, claimed, metadata)
                .onErrorResume(e -> Mono.just(BatchOutcome.failed(claimed, e)))
                .flatMap(loaded -> {
                    List<String> gone = new ArrayList<>();
                    int failed = 0;
                    for (String id : claimed) {
                        if (loaded.entities().containsKey(id)) continue;
                        if (loaded.failures().containsKey(id)) failed++;
                        else gone.add(id);
                    }
                    int failures = failed;
                    return store.storeLoaded(loaded.entities(), g0, token)
                            .then(store.dropGone(gone, g0, token))
                            .then(Mono.fromRunnable(() -> {
                                if (!loaded.failures().isEmpty() && log.isDebugEnabled()) {
                                    log.debug(
                                            "Background refresh failed for {} cached entities; keeping the old values",
                                            loaded.failures().size(),
                                            loaded.failures()
                                                    .values()
                                                    .iterator()
                                                    .next());
                                }
                                store.refreshed(claimed, loaded.entities().size(), failures, gone.size());
                            }));
                })
                .subscribe(v -> {}, e -> {
                    log.debug("Background refresh failed; keeping the old values", e);
                    store.refreshed(claimed, 0, claimed.size(), 0);
                });
    }
}
