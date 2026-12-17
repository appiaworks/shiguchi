package dev.appiaworks.shiguchi.graphql;

import graphql.ExecutionResult;
import java.util.Map;

/**
 * The approximate JSON size of an execution result: what the response cache weighs an entry by. It
 * counts characters of the data and extensions, not heap bytes, and ignores escaping.
 */
final class ResultSize {

    private ResultSize() {}

    /** The size of {@code result}; the walk stops once it passes {@code limit}. */
    static long of(ExecutionResult result, long limit) {
        Object data = result.getData();
        long size = add(data, 0, limit);
        return add(result.getExtensions(), size, limit);
    }

    private static long add(Object value, long size, long limit) {
        if (size > limit) return size;
        if (value == null || value instanceof Boolean) return size + 4;
        if (value instanceof CharSequence text) return size + text.length() + 2;
        if (value instanceof Number) return size + 8;
        if (value instanceof byte[] bytes) return size + bytes.length * 4L / 3 + 2;
        if (value instanceof Map<?, ?> map) {
            size += 2;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                size = add(e.getValue(), size + String.valueOf(e.getKey()).length() + 4, limit);
                if (size > limit) break;
            }
            return size;
        }
        if (value instanceof Iterable<?> items) {
            size += 2;
            for (Object item : items) {
                size = add(item, size + 1, limit);
                if (size > limit) break;
            }
            return size;
        }
        return size + String.valueOf(value).length() + 2;
    }
}
