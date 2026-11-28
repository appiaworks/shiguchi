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
 * A {@link RootStore} in Redis: each root as JSON under {@code <prefix>:root:<name>:<rootId>}, written
 * with one {@code MSET} per batch and read back with one {@code MGET} per page. The name keeps the
 * roots of two views apart; give each view its own. On Redis Cluster, the batched commands need every
 * key of a batch in one slot: wrap the name in braces ({@code {orders}}) to hash-tag them.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class RedisRootStore implements RootStore {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    private final ReactiveStringRedisTemplate redis;
    private final String base;
    private final JsonMapper json;

    /** The key prefix when none is given. */
    public static final String DEFAULT_PREFIX = "shiguchi:enrich";

    /** A store of the roots of the view {@code name}, under {@link #DEFAULT_PREFIX}. */
    public RedisRootStore(ReactiveStringRedisTemplate redis, String name) {
        this(redis, DEFAULT_PREFIX, name);
    }

    /** A store of the roots of the view {@code name}, under {@code prefix}. */
    public RedisRootStore(ReactiveStringRedisTemplate redis, String prefix, String name) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.base = Objects.requireNonNull(prefix, "prefix") + ":root:" + Objects.requireNonNull(name, "name") + ':';
        this.json = JsonMapper.builder().build();
    }

    private String key(String rootId) {
        return base + rootId;
    }

    @Override
    public Mono<Void> put(String rootId, Map<String, Object> root) {
        return Mono.fromCallable(() -> json.writeValueAsString(root))
                .flatMap(text -> redis.opsForValue().set(key(rootId), text))
                .then();
    }

    @Override
    public Mono<Void> putAll(Map<String, Map<String, Object>> roots) {
        if (roots.isEmpty()) return Mono.empty();
        return Mono.fromCallable(() -> {
                    Map<String, String> texts = new LinkedHashMap<>();
                    for (Map.Entry<String, Map<String, Object>> e : roots.entrySet()) {
                        texts.put(key(e.getKey()), json.writeValueAsString(e.getValue()));
                    }
                    return texts;
                })
                .flatMap(texts -> redis.opsForValue().multiSet(texts))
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
