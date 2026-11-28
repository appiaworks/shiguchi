package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * A {@link DependencyIndex} in Redis, shared by every instance of a pipeline. Per fingerprint it keeps
 * {@code <prefix>:<fp>:deps:<rootId>}, a set of the {@code type|id} a root was built from; {@code
 * <prefix>:<fp>:rev:<type>|<id>}, a sorted set (all scores 0, paged by {@code ZRANGEBYLEX}) of the
 * roots built from that entity; and {@code <prefix>:<fp>:roots}, the sorted set of every root.
 *
 * <p>A {@link #replace} is several commands, not a transaction: a crash between them can leave a
 * root listed under an entity it no longer depends on, which costs one needless re-enrichment, or
 * miss an entity it now depends on until the root is enriched again. Two instances must not replace
 * the same root at once; partition the roots between instances (the Kafka partitioning by key does).
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class RedisDependencyIndex implements DependencyIndex {

    /** The key prefix when none is given. */
    public static final String DEFAULT_PREFIX = "shiguchi:enrich";

    private final ReactiveStringRedisTemplate redis;
    private final String prefix;

    public RedisDependencyIndex(ReactiveStringRedisTemplate redis) {
        this(redis, DEFAULT_PREFIX);
    }

    public RedisDependencyIndex(ReactiveStringRedisTemplate redis, String prefix) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.prefix = Objects.requireNonNull(prefix, "prefix");
    }

    private String depsKey(String fp, String rootId) {
        return prefix + ':' + fp + ":deps:" + rootId;
    }

    private String revKey(String fp, String member) {
        return prefix + ':' + fp + ":rev:" + member;
    }

    private String rootsKey(String fp) {
        return prefix + ':' + fp + ":roots";
    }

    private static String member(EntityRef ref) {
        return ref.type() + '|' + ref.id();
    }

    @Override
    public Mono<Void> replace(String fingerprint, String rootId, Set<EntityRef> dependencies) {
        Set<String> next = new HashSet<>();
        for (EntityRef ref : dependencies) next.add(member(ref));
        String deps = depsKey(fingerprint, rootId);
        return redis.opsForSet().members(deps).collectList().flatMap(previous -> {
            Flux<Long> unlink = Flux.fromIterable(previous)
                    .filter(m -> !next.contains(m))
                    .concatMap(m -> redis.opsForZSet().remove(revKey(fingerprint, m), rootId));
            Flux<Boolean> link =
                    Flux.fromIterable(next).concatMap(m -> redis.opsForZSet().add(revKey(fingerprint, m), rootId, 0));
            Mono<?> rewrite = redis.delete(deps)
                    .then(next.isEmpty() ? Mono.empty() : redis.opsForSet().add(deps, next.toArray(String[]::new)));
            return unlink.thenMany(link)
                    .then(rewrite)
                    .then(redis.opsForZSet().add(rootsKey(fingerprint), rootId, 0))
                    .then();
        });
    }

    @Override
    public Mono<Void> remove(String fingerprint, String rootId) {
        String deps = depsKey(fingerprint, rootId);
        return redis.opsForSet()
                .members(deps)
                .concatMap(m -> redis.opsForZSet().remove(revKey(fingerprint, m), rootId))
                .then(redis.delete(deps))
                .then(redis.opsForZSet().remove(rootsKey(fingerprint), rootId))
                .then();
    }

    @Override
    public Mono<Long> dependentCount(String fingerprint, EntityRef ref) {
        return redis.opsForZSet().size(revKey(fingerprint, member(ref))).defaultIfEmpty(0L);
    }

    @Override
    public Mono<Page> dependents(String fingerprint, EntityRef ref, String cursor, int limit) {
        return page(revKey(fingerprint, member(ref)), cursor, limit);
    }

    @Override
    public Mono<Page> rootIds(String fingerprint, String cursor, int limit) {
        return page(rootsKey(fingerprint), cursor, limit);
    }

    private Mono<Page> page(String key, String cursor, int limit) {
        Range<String> range = cursor == null ? Range.unbounded() : Range.rightUnbounded(Range.Bound.exclusive(cursor));
        return redis.opsForZSet()
                .rangeByLex(key, range, Limit.limit().count(limit + 1))
                .collectList()
                .map(ids -> {
                    if (ids.size() <= limit) return new Page(ids, null);
                    List<String> head = ids.subList(0, limit);
                    return new Page(head, head.getLast());
                });
    }
}
