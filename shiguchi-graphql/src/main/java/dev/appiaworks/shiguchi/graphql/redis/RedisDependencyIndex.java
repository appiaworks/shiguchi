package dev.appiaworks.shiguchi.graphql.redis;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.graphql.DependencyIndex;
import dev.appiaworks.shiguchi.graphql.EntityRef;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * A {@link DependencyIndex} in Redis, shared by every instance of a pipeline and by every view on
 * the same plan. Per fingerprint it keeps, under {@code <prefix>:{<fp>}}:
 *
 * <ul>
 *   <li>{@code :deps:<rootId>}, the set of entities a root was built from;
 *   <li>{@code :rev:<entity>}, the sorted set (all scores 0, paged by {@code ZRANGEBYLEX}) of the
 *       roots built from that entity;
 *   <li>{@code :roots}, the sorted set of every root;
 *   <li>{@code :ver}, a hash of each root's version;
 *   <li>{@code :tomb:<rootId>}, a removed root's tombstone holding the delete's version, expiring
 *       after the {@link #RedisDependencyIndex(ReactiveStringRedisTemplate, String, Duration) tombstone
 *       TTL}.
 * </ul>
 *
 * <p>An entity is encoded as its {@link EntityRef.Kind kind}'s initial, the name's length, a colon,
 * the name, and the id ({@code E8:Customer42}), so no name or id can be mistaken for another.
 *
 * <p>Each {@link #replaceAll replace} and {@link #remove} of one root is one Lua script, atomic and
 * version-conditional; a batch sends its scripts concurrently. {@link #drop} scans and unlinks a
 * fingerprint's keys. A view's plans live under {@code <prefix>:{view:<name>}}: {@code :plans}, a
 * hash of each fingerprint to its registration order, and {@code :retired}, the set of the plans
 * migrated away from; {@link #registerFingerprint} is one Lua script over both.
 *
 * <p>On Redis Cluster, the {@code {<fp>}} hash tag puts all of one fingerprint's keys in one slot, so
 * one plan's index lives on one shard. The replace and remove scripts need that: besides the keys
 * they declare, they touch the {@code :rev:<entity>} sets, whose names they build from a declared
 * prefix ({@code ARGV[4]}) and from members read with {@code SMEMBERS} at run time, so they cannot
 * declare them up front. Those keys carry the same hash tag as the declared ones, which Redis Cluster
 * accepts. A Redis-compatible server or proxy that only lets a script touch the keys it declares is
 * not supported. The register script declares every key it touches.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class RedisDependencyIndex implements DependencyIndex {

    /** The key prefix when none is given. */
    public static final String DEFAULT_PREFIX = "shiguchi:enrich";

    /** How long a tombstone outlives its delete by default. */
    public static final Duration DEFAULT_TOMBSTONE_TTL = Duration.ofHours(24);

    private static final String OLDER = """
            local function older(a, b)
              if #a ~= #b then return #a < #b end
              return a < b
            end
            """;

    /**
     * KEYS: deps, roots, ver, tomb. ARGV: rootId, version ('' = none), revive ('1'), rev prefix, members...
     * Also touches the undeclared {@code rev prefix .. member} keys (old members come from SMEMBERS); they
     * share the declared keys' {@code {<fp>}} hash tag, so they are in the same Cluster slot.
     */
    private static final RedisScript<Long> REPLACE = RedisScript.of(OLDER + """
            local root, v, revive, rev = ARGV[1], ARGV[2], ARGV[3] == '1', ARGV[4]
            local tomb = redis.call('GET', KEYS[4])
            if tomb then
              local newer = v == '' or tomb == '' or older(tomb, v)
              if not revive or not newer then return 0 end
              redis.call('DEL', KEYS[4])
            end
            local stored = redis.call('HGET', KEYS[3], root)
            if stored and v ~= '' and older(v, stored) then return 0 end
            if v ~= '' then redis.call('HSET', KEYS[3], root, v) end
            local nextSet = {}
            for i = 5, #ARGV do nextSet[ARGV[i]] = true end
            for _, m in ipairs(redis.call('SMEMBERS', KEYS[1])) do
              if not nextSet[m] then redis.call('ZREM', rev .. m, root) end
            end
            redis.call('DEL', KEYS[1])
            for i = 5, #ARGV do
              redis.call('ZADD', rev .. ARGV[i], 0, root)
              redis.call('SADD', KEYS[1], ARGV[i])
            end
            redis.call('ZADD', KEYS[2], 0, root)
            return 1
            """, Long.class);

    /**
     * KEYS: deps, roots, ver, tomb. ARGV: rootId, version ('' = none), ttl millis, rev prefix. Also touches
     * the undeclared {@code rev prefix .. member} keys of the members SMEMBERS returns; same hash tag, same
     * slot.
     */
    private static final RedisScript<Long> REMOVE = RedisScript.of(OLDER + """
            local root, v, ttl, rev = ARGV[1], ARGV[2], ARGV[3], ARGV[4]
            local tomb = redis.call('GET', KEYS[4])
            local stored = redis.call('HGET', KEYS[3], root)
            local floor = nil
            if tomb and tomb ~= '' then floor = tomb end
            if stored and (floor == nil or older(floor, stored)) then floor = stored end
            if v ~= '' and floor and older(v, floor) then return 0 end
            for _, m in ipairs(redis.call('SMEMBERS', KEYS[1])) do
              redis.call('ZREM', rev .. m, root)
            end
            redis.call('DEL', KEYS[1])
            redis.call('ZREM', KEYS[2], root)
            redis.call('HDEL', KEYS[3], root)
            local kept = v
            if kept == '' then kept = floor or '' end
            redis.call('SET', KEYS[4], kept, 'PX', ttl)
            return 1
            """, Long.class);

    /**
     * KEYS: plans (a hash of fingerprint to registration order), retired (a set). ARGV: fingerprint.
     * Returns the earlier, unretired fingerprints oldest first, one per line; none when a later one is
     * registered.
     */
    private static final RedisScript<String> REGISTER = RedisScript.of("""
            local fp = ARGV[1]
            local mine = redis.call('HGET', KEYS[1], fp)
            local all = redis.call('HGETALL', KEYS[1])
            local n = #all / 2
            if not mine then
              mine = n + 1
              redis.call('HSET', KEYS[1], fp, mine)
              n = n + 1
            end
            mine = tonumber(mine)
            if mine < n then return '' end
            local earlier = {}
            for i = 1, #all, 2 do
              local seq = tonumber(all[i + 1])
              if seq < mine and redis.call('SISMEMBER', KEYS[2], all[i]) == 0 then
                earlier[#earlier + 1] = {seq, all[i]}
              end
            end
            table.sort(earlier, function(a, b) return a[1] < b[1] end)
            local out = {}
            for i, e in ipairs(earlier) do out[i] = e[2] end
            return table.concat(out, '\\n')
            """, String.class);

    private static final int CONCURRENCY = 64;

    private final ReactiveStringRedisTemplate redis;
    private final String prefix;
    private final long tombstoneTtlMillis;

    /** An index under {@link #DEFAULT_PREFIX} with {@link #DEFAULT_TOMBSTONE_TTL}. */
    public RedisDependencyIndex(ReactiveStringRedisTemplate redis) {
        this(redis, DEFAULT_PREFIX);
    }

    /** An index under {@code prefix} with {@link #DEFAULT_TOMBSTONE_TTL}. */
    public RedisDependencyIndex(ReactiveStringRedisTemplate redis, String prefix) {
        this(redis, prefix, DEFAULT_TOMBSTONE_TTL);
    }

    /**
     * An index under {@code prefix} whose tombstones live {@code tombstoneTtl}: longer than a delete
     * can race a re-enrich of the same root.
     */
    public RedisDependencyIndex(ReactiveStringRedisTemplate redis, String prefix, Duration tombstoneTtl) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.prefix = Objects.requireNonNull(prefix, "prefix");
        if (tombstoneTtl == null || tombstoneTtl.isNegative() || tombstoneTtl.toMillis() < 1) {
            throw new IllegalArgumentException("tombstoneTtl must be at least 1 ms");
        }
        this.tombstoneTtlMillis = tombstoneTtl.toMillis();
    }

    private String base(String fp) {
        return prefix + ":{" + fp + "}";
    }

    private List<String> keys(String fp, String rootId) {
        String base = base(fp);
        return List.of(base + ":deps:" + rootId, base + ":roots", base + ":ver", base + ":tomb:" + rootId);
    }

    private String revPrefix(String fp) {
        return base(fp) + ":rev:";
    }

    /** The unambiguous encoding of {@code ref}: kind initial, name length, colon, name, id. */
    static String member(EntityRef ref) {
        return ref.kind().name().charAt(0) + Integer.toString(ref.name().length()) + ':' + ref.name() + ref.id();
    }

    private static String version(Long version) {
        if (version != null && version < 0) throw new IllegalArgumentException("versions are non-negative: " + version);
        return version == null ? "" : version.toString();
    }

    @Override
    public Mono<List<Boolean>> replaceAll(String fingerprint, List<Replace> replaces) {
        return Flux.fromIterable(replaces)
                .flatMapSequential(r -> replace(fingerprint, r), CONCURRENCY)
                .collectList();
    }

    private Mono<Boolean> replace(String fingerprint, Replace r) {
        List<String> args = new ArrayList<>(4 + r.dependencies().size());
        args.add(r.rootId());
        args.add(version(r.version()));
        args.add(r.revive() ? "1" : "0");
        args.add(revPrefix(fingerprint));
        for (EntityRef ref : r.dependencies()) args.add(member(ref));
        return redis.execute(REPLACE, keys(fingerprint, r.rootId()), args)
                .next()
                .map(applied -> applied == 1L)
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<Boolean> remove(String fingerprint, String rootId, Long version) {
        List<String> args =
                List.of(rootId, version(version), Long.toString(tombstoneTtlMillis), revPrefix(fingerprint));
        return redis.execute(REMOVE, keys(fingerprint, rootId), args)
                .next()
                .map(applied -> applied == 1L)
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<Long> dependentCount(String fingerprint, EntityRef ref) {
        return redis.opsForZSet().size(revPrefix(fingerprint) + member(ref)).defaultIfEmpty(0L);
    }

    @Override
    public Mono<Page> dependents(String fingerprint, EntityRef ref, String cursor, int limit) {
        return page(revPrefix(fingerprint) + member(ref), cursor, limit);
    }

    @Override
    public Mono<Page> rootIds(String fingerprint, String cursor, int limit) {
        return page(base(fingerprint) + ":roots", cursor, limit);
    }

    @Override
    public Mono<Void> drop(String fingerprint) {
        String pattern =
                base(fingerprint)
                                .replace("[", "\\[")
                                .replace("]", "\\]")
                                .replace("*", "\\*")
                                .replace("?", "\\?") + ":*";
        return redis.scan(ScanOptions.scanOptions().match(pattern).count(1000).build())
                .buffer(500)
                .concatMap(batch -> redis.unlink(batch.toArray(String[]::new)))
                .then();
    }

    @Override
    public Mono<List<String>> registerFingerprint(String viewName, String fingerprint) {
        String base = prefix + ":{view:" + viewName + "}";
        return redis.execute(REGISTER, List.of(base + ":plans", base + ":retired"), List.of(fingerprint))
                .next()
                .defaultIfEmpty("")
                .map(previous -> previous.isEmpty() ? List.of() : List.of(previous.split("\n")));
    }

    @Override
    public Mono<Void> retireFingerprint(String viewName, String fingerprint) {
        String base = prefix + ":{view:" + viewName + "}";
        return redis.opsForSet().add(base + ":retired", fingerprint).then();
    }

    private Mono<Page> page(String key, String cursor, int limit) {
        Range<String> range = cursor == null ? Range.unbounded() : Range.rightUnbounded(Range.Bound.exclusive(cursor));
        return redis.opsForZSet()
                .rangeByLex(key, range, Limit.limit().count(limit + 1))
                .collectList()
                .map(ids -> {
                    if (ids.size() <= limit) return Page.of(ids, null);
                    List<String> head = ids.subList(0, limit);
                    return Page.of(head, head.getLast());
                });
    }
}
