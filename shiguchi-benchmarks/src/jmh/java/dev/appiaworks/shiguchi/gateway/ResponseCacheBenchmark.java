package dev.appiaworks.shiguchi.gateway;

import dev.appiaworks.shiguchi.cache.store.SpringCacheStore;
import dev.appiaworks.shiguchi.cache.store.StoreErrors;
import dev.appiaworks.shiguchi.config.CacheProvider;
import dev.appiaworks.shiguchi.config.CacheVisibility;
import dev.appiaworks.shiguchi.config.RestConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import reactor.core.publisher.Mono;
import redis.embedded.RedisServer;

/**
 * A hit on the REST response cache per provider: {@code SHIGUCHI} (in-memory Caffeine),
 * {@code SPRING_MAP} (the {@code SPRING} provider over an in-process {@code ConcurrentMapCache}: the
 * store's own cost, envelope decode and epoch check, without a network) and {@code SPRING_REDIS} (the
 * same over a local embedded Redis: what a shared cache costs per hit). The entry is a {@code size}-byte
 * JSON body stored in setup; each invocation looks it up and must be served a hit.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 3)
@Measurement(iterations = 5, time = 3)
@Fork(1)
public class ResponseCacheBenchmark {

    private static final CachePolicy POLICY =
            new CachePolicy(Duration.ofHours(1), CacheVisibility.AUTO, null, Duration.ZERO, true);
    private static final ResponseCache.Key KEY =
            new ResponseCache.Key("bench.Items", "/v1/items/1", "GET|json|Bearer bench");

    @Param({"SHIGUCHI", "SPRING_MAP", "SPRING_REDIS"})
    public String provider;

    @Param({"1024", "65536"})
    public int size;

    private RedisServer redis;
    private LettuceConnectionFactory connections;
    private ResponseCache cache;
    private Mono<RenderedResponse> loader;

    @Setup
    public void setUp() throws IOException, InterruptedException {
        RestConfig rest = new RestConfig();
        rest.getResponseCache().setEnabled(true);
        byte[] body = ("{\"name\":\"" + "x".repeat(Math.max(0, size - 11)) + "\"}").getBytes(StandardCharsets.UTF_8);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        loader = Mono.fromSupplier(() -> new RenderedResponse(MediaType.APPLICATION_JSON, headers, body, null));

        if (provider.equals("SHIGUCHI")) {
            cache = new ResponseCache(rest, new SimpleMeterRegistry(), System::nanoTime);
        } else {
            rest.getResponseCache().setProvider(CacheProvider.SPRING);
            Cache backing = provider.equals("SPRING_MAP") ? new ConcurrentMapCache("bench") : redisCache();
            SpringCacheStore<RenderedResponse> store = new SpringCacheStore<>(
                    backing,
                    "bench",
                    RenderedResponseCodec.INSTANCE,
                    new StoreErrors(backing.getName(), null),
                    System::currentTimeMillis);
            cache = new ResponseCache(
                    rest,
                    new SimpleMeterRegistry(),
                    System::nanoTime,
                    store,
                    System::currentTimeMillis,
                    () -> "bench-schema",
                    () -> true);
        }
        cache.get(KEY, POLICY, loader).block();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (hit().outcome() != ResponseCache.Outcome.HIT) {
            if (System.nanoTime() > deadline) throw new IllegalStateException(provider + ": the entry never landed");
            Thread.sleep(10);
        }
    }

    private Cache redisCache() throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        redis = RedisServer.newRedisServer().port(port).build();
        redis.start();
        connections = new LettuceConnectionFactory("localhost", port);
        connections.afterPropertiesSet();
        try (var connection = connections.getConnection()) {
            connection.ping();
        }
        Cache cache = RedisCacheManager.create(connections).getCache("bench");
        cache.clear();
        return cache;
    }

    @TearDown
    public void tearDown() throws IOException {
        if (connections != null) connections.destroy();
        if (redis != null) redis.stop();
    }

    @Benchmark
    public ResponseCache.Served hit() {
        return cache.get(KEY, POLICY, loader).block();
    }
}
