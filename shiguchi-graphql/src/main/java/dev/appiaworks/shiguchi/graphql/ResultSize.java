package dev.appiaworks.shiguchi.graphql;

import graphql.ExecutionResult;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * The approximate JSON size of an execution result: what the response cache weighs an entry by. It
 * counts characters of the data and extensions, not heap bytes, and ignores escaping.
 *
 * <p>Runs on every store, so it builds nothing: no JSON and no {@code toString()}. A value of a
 * type it does not know counts {@value #UNKNOWN}, whatever it holds.
 */
final class ResultSize implements BiConsumer<Object, Object> {

    static final int UNKNOWN = 16;

    private final long limit;
    private long size;

    private ResultSize(long limit) {
        this.limit = limit;
    }

    /** The size of {@code result}; the walk stops once it passes {@code limit}. */
    static long of(ExecutionResult result, long limit) {
        ResultSize walk = new ResultSize(limit);
        Object data = result.getData();
        walk.add(data);
        walk.add(result.getExtensions());
        return walk.size;
    }

    /** One map entry; {@code Map.forEach} cannot break, so past the limit this does nothing. */
    @Override
    public void accept(Object key, Object value) {
        if (size > limit) return;
        size += (key instanceof CharSequence text ? text.length() : UNKNOWN) + 4;
        add(value);
    }

    private void add(Object value) {
        if (size > limit) return;
        if (value instanceof String text) { // most leaves
            size += text.length() + 2;
            return;
        }
        switch (value) {
            case null -> size += 4;
            case CharSequence text -> size += text.length() + 2;
            case Number n -> size += 8;
            case Boolean b -> size += 4;
            case Map<?, ?> map -> {
                size += 2;
                map.forEach(this);
            }
            // by index: no iterator
            case List<?> list
            when list instanceof RandomAccess -> {
                size += 2;
                for (int i = 0, n = list.size(); i < n && size <= limit; i++) {
                    size++;
                    add(list.get(i));
                }
            }
            case Iterable<?> items -> {
                size += 2;
                for (Object item : items) {
                    size++;
                    add(item);
                    if (size > limit) break;
                }
            }
            case Object[] array -> {
                size += 2;
                for (int i = 0; i < array.length && size <= limit; i++) {
                    size++;
                    add(array[i]);
                }
            }
            case byte[] bytes -> size += bytes.length * 4L / 3 + 2;
            case Enum<?> e -> size += e.name().length() + 2;
            case UUID id -> size += 38;
            default -> size += UNKNOWN;
        }
    }
}
