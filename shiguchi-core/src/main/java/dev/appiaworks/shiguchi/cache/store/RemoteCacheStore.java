package dev.appiaworks.shiguchi.cache.store;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * A cache the gateway reaches over the network (the SPRING provider), seen as envelopes under string
 * keys. Nothing here fails a request: a read that errs, times out or finds the store skipped is a
 * miss, a write that cannot be made is dropped, and both are counted on {@link #errors()}.
 *
 * <p>Writes go through one ordered lane per store, so two writes to one key land in call order. A
 * write is done once it has been handed to the cache, not once the backend acknowledged it.
 *
 * @param <V> the cached value
 */
public interface RemoteCacheStore<V> {

    /** The envelope under {@code key}; empty on a miss, past its {@code staleUntil}, or on any error. */
    Mono<Envelope<V>> get(String key);

    /** The envelopes found among {@code keys}, read in parallel; misses are left out. */
    Flux<Map.Entry<String, Envelope<V>>> getAll(Collection<String> keys);

    /** Enqueues a write; false when the value cannot be encoded or the write is dropped. */
    boolean put(String key, Envelope<V> envelope);

    /** {@link #put}, completing true once the write was handed to the cache, false when it was not. */
    Mono<Boolean> putAsync(String key, Envelope<V> envelope);

    /** Enqueues an evict; false when it is dropped. */
    boolean evict(String key);

    /** {@link #evict}, completing true once handed to the cache. */
    Mono<Boolean> evictAsync(String key);

    /**
     * The current nonces of the named epochs, in order. A missing epoch is initialised. Empty when
     * the store cannot answer: an entry then can be neither validated nor written.
     */
    Mono<List<String>> epochs(List<String> names);

    /** Gives the epoch a new nonce, which invalidates every entry written under the old one. */
    void bump(String name);

    /** The storage key of {@code parts} under schema fingerprint {@code fingerprint}. */
    String key(String fingerprint, String... parts);

    /** This store's error counts. */
    StoreErrors errors();
}
