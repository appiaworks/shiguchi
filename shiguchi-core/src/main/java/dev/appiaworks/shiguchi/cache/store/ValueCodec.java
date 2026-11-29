package dev.appiaworks.shiguchi.cache.store;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Turns a cached value into bytes and back. The store wraps them in its envelope format, whose first
 * byte is a format version, and keys entries with {@link #version()}, so a codec change starts cold.
 *
 * @param <V> the value type
 */
public interface ValueCodec<V> {

    /** The bytes of {@code value}; throws when the value holds a type the codec cannot write. */
    byte[] encode(V value);

    /** The value {@link #encode} wrote. */
    V decode(byte[] bytes);

    /** Part of every storage key: bump it when the encoding changes. */
    default int version() {
        return 1;
    }

    /**
     * The bytes of what a cache returned for a stored payload: the {@code byte[]} itself, or the Base64
     * text the store writes when the cache's value serializer only takes strings.
     */
    static byte[] bytes(Object stored) {
        if (stored instanceof byte[] b) return b;
        if (stored instanceof String s) return Base64.getDecoder().decode(s.getBytes(StandardCharsets.US_ASCII));
        throw new IllegalArgumentException("not a stored payload: "
                + (stored == null ? "null" : stored.getClass().getName()));
    }
}
