package dev.appiaworks.shiguchi.graphql.redis;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.graphql.RootStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * A {@link RootStore} in Redis: each root under {@code <prefix>:root:<name>:<rootId>} as its version,
 * a {@code |}, and its JSON ({@code 7|{"id":"o1"}}; nothing before the bar when unversioned), written
 * by a Lua script per root that compares the stored version, and read back with one {@code MGET} per
 * page. The name keeps the roots of two views apart; give each view its own. On Redis Cluster, the
 * {@code MGET} needs every key of a page in one slot: wrap the name in braces ({@code {orders}}) to
 * hash-tag them.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class RedisRootStore implements RootStore {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    /** KEYS: the root's key. ARGV: version ('' = none), JSON. 1 when written, 0 when the stored one is newer. */
    private static final RedisScript<Long> PUT = RedisScript.of("""
            local v, json = ARGV[1], ARGV[2]
            local stored = redis.call('GET', KEYS[1])
            local sv = ''
            if stored then
              local bar = string.find(stored, '|', 1, true)
              if bar then sv = string.sub(stored, 1, bar - 1) end
            end
            if v ~= '' and sv ~= '' then
              if #v < #sv or (#v == #sv and v < sv) then return 0 end
            end
            if v == '' then v = sv end
            redis.call('SET', KEYS[1], v .. '|' .. json)
            return 1
            """, Long.class);

    private static final int CONCURRENCY = 64;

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
    public Mono<Boolean> put(String rootId, Map<String, Object> root, Long version) {
        if (version != null && version < 0) {
            return Mono.error(new IllegalArgumentException("versions are non-negative: " + version));
        }
        return Mono.fromCallable(() -> json.writeValueAsString(root))
                .flatMap(text -> redis.execute(
                                PUT, List.of(key(rootId)), List.of(version == null ? "" : version.toString(), text))
                        .next())
                .map(applied -> applied == 1L)
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<Set<String>> putAll(Map<String, Map<String, Object>> roots, Map<String, Long> versions) {
        if (roots.isEmpty()) return Mono.just(Set.of());
        return Flux.fromIterable(roots.entrySet())
                .flatMapSequential(
                        e -> put(e.getKey(), e.getValue(), versions.get(e.getKey()))
                                .filter(Boolean::booleanValue)
                                .map(applied -> e.getKey()),
                        CONCURRENCY)
                .collect(LinkedHashSet<String>::new, Set::add)
                .map(Set::copyOf);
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
                if (text != null) found.put(rootIds.get(i), json.readValue(body(text), MAP));
            }
            return found;
        });
    }

    /** The JSON after the version and its bar: a version is digits only, and a root is a JSON object. */
    private static String body(String stored) {
        int bar = stored.indexOf('|');
        if (bar < 0) return stored;
        for (int i = 0; i < bar; i++) {
            if (!Character.isDigit(stored.charAt(i))) return stored;
        }
        return stored.substring(bar + 1);
    }

    @Override
    public Mono<Void> remove(String rootId) {
        return redis.delete(key(rootId)).then();
    }
}
