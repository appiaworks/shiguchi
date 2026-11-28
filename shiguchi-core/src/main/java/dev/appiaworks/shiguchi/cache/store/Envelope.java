package dev.appiaworks.shiguchi.cache.store;

import java.util.List;

/**
 * A stored value with its wall-clock lifetimes, the epoch nonces it was written under, and the write
 * generation that stored it. A null {@code value} is a tombstone: it reads as a miss but still
 * carries the generation of the evict that wrote it.
 *
 * @param value the value; null for a tombstone
 * @param storedAtMillis when it was stored
 * @param freshUntilMillis until when it is served without a refresh
 * @param staleUntilMillis until when it is served at all; past this it is a miss
 * @param epochs the epoch nonces current when it was written; it is valid only while they still are
 * @param generation the write generation that stored it
 * @param <V> the value type
 */
public record Envelope<V>(
        V value,
        long storedAtMillis,
        long freshUntilMillis,
        long staleUntilMillis,
        List<String> epochs,
        long generation) {

    public Envelope {
        epochs = epochs == null ? List.of() : List.copyOf(epochs);
    }

    /** A tombstone: no value, only the evict's generation. */
    public boolean tombstone() {
        return value == null;
    }

    /** Still served without a refresh at {@code nowMillis}. */
    public boolean fresh(long nowMillis) {
        return nowMillis < freshUntilMillis;
    }

    /** Past its last serving time at {@code nowMillis}. */
    public boolean expired(long nowMillis) {
        return nowMillis >= staleUntilMillis;
    }

    /** Written under exactly {@code current}. */
    public boolean validFor(List<String> current) {
        return epochs.equals(current);
    }
}
