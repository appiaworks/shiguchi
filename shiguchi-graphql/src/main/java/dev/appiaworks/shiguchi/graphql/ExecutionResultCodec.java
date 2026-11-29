package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.shiguchi.cache.store.TaggedValueCodec;
import dev.appiaworks.shiguchi.cache.store.ValueCodec;
import graphql.ExecutionResult;
import graphql.ExecutionResultImpl;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Stores a GraphQL response for the {@code SPRING} response cache: its {@code data} and
 * {@code extensions}, each value with its type kept by {@link TaggedValueCodec}. Errors are not
 * written; only error-free responses are cached. A value outside the codec's plain types fails
 * {@link #encode}, and the response is then served without being stored.
 */
final class ExecutionResultCodec implements ValueCodec<ExecutionResult> {

    static final ExecutionResultCodec INSTANCE = new ExecutionResultCodec();

    private static final String DATA = "d";
    private static final String EXTENSIONS = "x";

    private ExecutionResultCodec() {}

    @Override
    public byte[] encode(ExecutionResult result) {
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put(DATA, result.getData());
        Map<Object, Object> extensions = result.getExtensions();
        if (extensions != null) {
            Map<String, Object> plain = new LinkedHashMap<>();
            extensions.forEach((k, v) -> plain.put(String.valueOf(k), v));
            stored.put(EXTENSIONS, plain);
        }
        return TaggedValueCodec.INSTANCE.encode(stored);
    }

    @Override
    @SuppressWarnings("unchecked")
    public ExecutionResult decode(byte[] bytes) {
        Map<String, Object> stored = (Map<String, Object>) TaggedValueCodec.INSTANCE.decode(bytes);
        ExecutionResultImpl.Builder builder =
                ExecutionResultImpl.newExecutionResult().data(stored.get(DATA));
        Object extensions = stored.get(EXTENSIONS);
        if (extensions instanceof Map<?, ?> map) {
            builder.extensions(new LinkedHashMap<>((Map<Object, Object>) map));
        }
        return builder.build();
    }
}
