package dev.appiaworks.protobuf.extras.serde;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.SoftReference;
import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * A concurrent cache whose keys, compared by identity, are held weakly, so that a descriptor of a
 * replaced schema is not kept for the life of the process. Internal to this library; no
 * compatibility is promised.
 *
 * <p>A compiled program or serializer refers back to its descriptor, so a strongly held one would
 * keep its own key reachable. {@link #softValues()} is for those: the entry goes when the heap needs
 * the room and nothing else uses it. {@link #strongValues()} is for values that do not.
 */
@ApiStatus(ApiStatus.Status.INTERNAL)
public final class WeakKeyCache<K, V> {

    private final ConcurrentHashMap<Object, Object> entries = new ConcurrentHashMap<>();
    private final ReferenceQueue<K> collected = new ReferenceQueue<>();
    private final boolean soft;

    private WeakKeyCache(boolean soft) {
        this.soft = soft;
    }

    public static <K, V> WeakKeyCache<K, V> strongValues() {
        return new WeakKeyCache<>(false);
    }

    public static <K, V> WeakKeyCache<K, V> softValues() {
        return new WeakKeyCache<>(true);
    }

    /** The cached value, or null. Writes nothing, so a computation may call it. */
    public V get(K key) {
        return unwrap(entries.get(new Lookup(key)));
    }

    /** The cached value, computed and stored when absent. The function must not write to this cache. */
    public V computeIfAbsent(K key, Function<? super K, ? extends V> function) {
        V known = get(key);
        if (known != null) return known;
        expunge();
        // Holds the value strongly until it is returned, whatever happens to the soft reference.
        Object[] result = new Object[1];
        entries.compute(new Key<>(key, collected), (stored, old) -> {
            V value = unwrap(old);
            if (value != null) {
                result[0] = value;
                return old;
            }
            value = function.apply(key);
            result[0] = value;
            return value == null ? null : wrap(value);
        });
        @SuppressWarnings("unchecked")
        V value = (V) result[0];
        return value;
    }

    public void put(K key, V value) {
        expunge();
        entries.put(new Key<>(key, collected), wrap(value));
    }

    public void clear() {
        entries.clear();
    }

    /**
     * The number of entries whose key is still reachable, as far as the collector has reported, and
     * whose value is still held: an entry whose soft value the collector cleared counts for nothing
     * and is dropped here.
     */
    public int size() {
        expunge();
        if (soft) {
            entries.entrySet().removeIf(entry -> ((SoftReference<?>) entry.getValue()).get() == null);
        }
        return entries.size();
    }

    private Object wrap(V value) {
        return soft ? new SoftReference<>(value) : value;
    }

    @SuppressWarnings("unchecked")
    private V unwrap(Object stored) {
        if (stored == null) return null;
        return soft ? ((SoftReference<V>) stored).get() : (V) stored;
    }

    private void expunge() {
        for (Reference<? extends K> gone = collected.poll(); gone != null; gone = collected.poll()) {
            entries.remove(gone);
        }
    }

    /** A stored key. Equal to itself, and to a lookup for the same object while that object lives. */
    private static final class Key<K> extends WeakReference<K> {

        private final int hash;

        Key(K referent, ReferenceQueue<K> queue) {
            super(referent, queue);
            this.hash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            Object referent = get();
            if (referent == null) return false;
            if (other instanceof Key<?> key) return key.get() == referent;
            return other instanceof Lookup lookup && lookup.referent == referent;
        }
    }

    /** A key for reading, which costs no reference for the collector to track. */
    private static final class Lookup {

        private final Object referent;

        Lookup(Object referent) {
            this.referent = referent;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(referent);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key<?> key && key.get() == referent;
        }
    }
}
