package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * A {@link RootStore} in Redis: each root as JSON under {@code <prefix>:root:<rootId>}, read back
 * with one {@code MGET} per page.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class RedisRootStore implements RootStore {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    private final ReactiveStringRedisTemplate redis;
    private final String prefix;
    private final JsonMapper json;

    public RedisRootStore(ReactiveStringRedisTemplate redis) {
        this(redis, RedisDependencyIndex.DEFAULT_PREFIX);
    }

    public RedisRootStore(ReactiveStringRedisTemplate redis, String prefix) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.prefix = Objects.requireNonNull(prefix, "prefix");
        this.json = JsonMapper.builder().build();
    }

    private String key(String rootId) {
        return prefix + ":root:" + rootId;
    }

    @Override
    public Mono<Void> put(String rootId, Map<String, Object> root) {
        return Mono.fromCallable(() -> json.writeValueAsString(root))
                .flatMap(text -> redis.opsForValue().set(key(rootId), text))
                .then();
    }

    @Override
    public Mono<Map<String, Map<String, Object>>> get(List<String> rootIds) {
        if (rootIds.isEmpty()) return Mono.just(Map.of());
        List<String> keys = new ArrayList<>(rootIds.size());
        for (String id : rootIds) keys.add(key(id));
        return redis.opsForValue().multiGet(keys).map(values -> {
            Map<String, Map<String, Object>> found = new LinkedHashMap<>();
            for (int i = 0; i < rootIds.size() && i < values.size(); i++) {
                String text = values.get(i);
                if (text != null) found.put(rootIds.get(i), json.readValue(text, MAP));
            }
            return found;
        });
    }

    @Override
    public Mono<Void> remove(String rootId) {
        return redis.delete(key(rootId)).then();
    }
}
