package dev.appiaworks.shiguchi.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import dev.appiaworks.shiguchi.cache.store.RemoteCacheStore;
import dev.appiaworks.shiguchi.cache.store.SpringCacheStore;
import dev.appiaworks.shiguchi.cache.store.StoreErrors;
import dev.appiaworks.shiguchi.config.CacheProvider;
import dev.appiaworks.shiguchi.config.CacheVisibility;
import dev.appiaworks.shiguchi.config.RestConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import reactor.core.publisher.Mono;
import redis.embedded.RedisServer;

/** The response cache on the {@code SPRING} provider: a shared Spring {@code Cache} with epochs. */
@DisplayName("Response cache on SPRING")
class ResponseCacheSpringTest {

    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final CachePolicy POLICY =
            new CachePolicy(Duration.ofSeconds(60), CacheVisibility.AUTO, null, Duration.ofSeconds(30), true);
    private static final ResponseCache.Key ITEM_1 =
            new ResponseCache.Key("lib.Items", "/v1/items/1", "GET|json|Bearer secret-token");

    private static RedisServer redis;
    private static LettuceConnectionFactory connections;

    @BeforeAll
    static void startRedis() throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        redis = RedisServer.newRedisServer().port(port).build();
        redis.start();
        connections = new LettuceConnectionFactory("localhost", port);
        connections.afterPropertiesSet();
        // open the connection now: the first one can take longer than the store's read timeout
        try (var connection = connections.getConnection()) {
            connection.ping();
        }
    }

    @AfterAll
    static void stopRedis() throws IOException {
        if (connections != null) connections.destroy();
        if (redis != null) redis.stop();
    }

    private final AtomicLong millis = new AtomicLong(1_800_000_000_000L);
    private final AtomicReference<String> fingerprint = new AtomicReference<>("schema-1");
    private final ConcurrentMapCache shared = new ConcurrentMapCache("shiguchi-rest-responses");
    private final AtomicInteger calls = new AtomicInteger();

    private static RestConfig restConfig() {
        RestConfig rest = new RestConfig();
        rest.getResponseCache().setEnabled(true);
        rest.getResponseCache().setProvider(CacheProvider.SPRING);
        return rest;
    }

    private ResponseCache cache(Cache backing, String app, BooleanSupplier anyServerCached) {
        SpringCacheStore<RenderedResponse> store = new SpringCacheStore<>(
                backing, app, RenderedResponseCodec.INSTANCE, new StoreErrors(backing.getName(), null), millis::get);
        return cache(store, anyServerCached);
    }

    private ResponseCache cache(RemoteCacheStore<RenderedResponse> store, BooleanSupplier anyServerCached) {
        return new ResponseCache(
                restConfig(),
                new SimpleMeterRegistry(),
                System::nanoTime,
                store,
                millis::get,
                fingerprint::get,
                anyServerCached);
    }

    private ResponseCache cache(Cache backing) {
        return cache(backing, "app", () -> true);
    }

    private static RenderedResponse response(String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.add("X-Version", "7");
        headers.add("X-Version", "8");
        return new RenderedResponse(
                MediaType.APPLICATION_JSON, headers, body.getBytes(StandardCharsets.UTF_8), "\"res-etag\"");
    }

    private Mono<RenderedResponse> loader() {
        return Mono.fromSupplier(() -> response("{\"name\":\"run " + calls.incrementAndGet() + "\"}"));
    }

    private ResponseCache.Served get(ResponseCache cache, ResponseCache.Key key) {
        return cache.get(key, POLICY, loader()).block(WAIT);
    }

    private static String body(ResponseCache.Served served) {
        return new String(served.response().body(), StandardCharsets.UTF_8);
    }

    /** Entries (not epochs) in the shared map: the write lane has landed once this grows. */
    private long entries(ConcurrentMapCache cache) {
        ConcurrentMap<Object, Object> map = cache.getNativeCache();
        return map.keySet().stream()
                .filter(k -> !String.valueOf(k).contains("epoch"))
                .count();
    }

    /** Stores {@code key} through {@code cache} and waits for the write to land. */
    private void stored(ResponseCache cache, ResponseCache.Key key) throws InterruptedException {
        long before = entries(shared);
        ResponseCache.Served served = get(cache, key);
        assertThat(served.outcome()).isEqualTo(ResponseCache.Outcome.MISS);
        assertThat(served.stored()).isTrue();
        await(() -> entries(shared) > before);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("condition not met within " + WAIT);
            Thread.sleep(10);
        }
    }

    @Test
    @DisplayName("GIVEN SPRING WHEN one instance stores a response SHOULD serve it as a hit on another, with its age")
    void GIVEN_spring_WHEN_one_instance_stores_SHOULD_hit_on_another() throws Exception {
        ResponseCache a = cache(shared);
        ResponseCache b = cache(shared);

        stored(a, ITEM_1);
        millis.addAndGet(12_000);
        ResponseCache.Served onB = get(b, ITEM_1);

        assertThat(onB.outcome()).isEqualTo(ResponseCache.Outcome.HIT);
        assertThat(onB.ageSeconds()).isEqualTo(12);
        assertThat(body(onB)).isEqualTo("{\"name\":\"run 1\"}");
        assertThat(calls).hasValue(1);
    }

    @Test
    @DisplayName("GIVEN SPRING and an entry past its TTL WHEN read within stale-while-revalidate SHOULD serve it STALE")
    void GIVEN_spring_past_ttl_WHEN_read_within_swr_SHOULD_serve_stale() throws Exception {
        ResponseCache cache = cache(shared);
        stored(cache, ITEM_1);
        millis.addAndGet(70_000);

        ResponseCache.Served served = get(cache, ITEM_1);

        assertThat(served.outcome()).isEqualTo(ResponseCache.Outcome.STALE);
        assertThat(body(served)).isEqualTo("{\"name\":\"run 1\"}");
        await(() -> calls.get() == 2);
    }

    @Test
    @DisplayName(
            "GIVEN SPRING WHEN a write invalidates a path SHOULD drop that path for every service and nothing else")
    void GIVEN_spring_WHEN_path_invalidated_SHOULD_drop_only_that_path() throws Exception {
        ResponseCache cache = cache(shared);
        ResponseCache.Key otherService = new ResponseCache.Key("lib.Other", "/v1/items/1", "GET|json");
        ResponseCache.Key otherPath = new ResponseCache.Key("lib.Items", "/v1/items/2", "GET|json");
        stored(cache, ITEM_1);
        stored(cache, otherService);
        stored(cache, otherPath);

        cache.invalidatePath("/v1/items/1");

        assertThat(get(cache, ITEM_1).outcome()).isEqualTo(ResponseCache.Outcome.MISS);
        assertThat(get(cache, otherService).outcome()).isEqualTo(ResponseCache.Outcome.MISS);
        assertThat(get(cache, otherPath).outcome()).isEqualTo(ResponseCache.Outcome.HIT);
    }

    @Test
    @DisplayName(
            "GIVEN SPRING and no route kept on the server WHEN a write invalidates a path SHOULD not touch the store")
    void GIVEN_spring_no_server_cached_route_WHEN_path_invalidated_SHOULD_not_bump() {
        @SuppressWarnings("unchecked")
        RemoteCacheStore<RenderedResponse> store = mock(RemoteCacheStore.class);
        ResponseCache cache = cache(store, () -> false);

        cache.invalidatePath("/v1/items/1");

        verify(store, never()).bump(anyString());
    }

    @Test
    @DisplayName("GIVEN SPRING and a cache that is down WHEN read SHOULD answer from the backend and count the errors")
    void GIVEN_spring_cache_down_WHEN_read_SHOULD_answer_from_backend() {
        Cache down = new ConcurrentMapCache("down") {
            @Override
            protected Object lookup(Object key) {
                throw new IllegalStateException("cache down");
            }

            @Override
            public void put(Object key, Object value) {
                throw new IllegalStateException("cache down");
            }

            @Override
            public ValueWrapper putIfAbsent(Object key, Object value) {
                throw new IllegalStateException("cache down");
            }
        };
        ResponseCache cache = cache(down);

        ResponseCache.Served first = get(cache, ITEM_1);
        ResponseCache.Served second = get(cache, ITEM_1);

        assertThat(first.outcome()).isEqualTo(ResponseCache.Outcome.MISS);
        assertThat(first.stored()).isFalse();
        assertThat(body(second)).isEqualTo("{\"name\":\"run 2\"}");
        assertThat((Long) cache.stats().get("errors")).isPositive();
    }

    @Test
    @DisplayName("GIVEN SPRING WHEN two applications share one cache SHOULD not serve each other's entries")
    void GIVEN_spring_two_app_names_WHEN_sharing_a_cache_SHOULD_not_share() throws Exception {
        ResponseCache orders = cache(shared, "orders", () -> true);
        ResponseCache billing = cache(shared, "billing", () -> true);

        stored(orders, ITEM_1);

        assertThat(get(billing, ITEM_1).outcome()).isEqualTo(ResponseCache.Outcome.MISS);
    }

    @Test
    @DisplayName("GIVEN SPRING WHEN the schema fingerprint changes SHOULD miss the entries of the old schema")
    void GIVEN_spring_WHEN_fingerprint_changes_SHOULD_miss() throws Exception {
        ResponseCache cache = cache(shared);
        stored(cache, ITEM_1);

        fingerprint.set("schema-2");
        cache.onSchemaReloaded();

        assertThat(get(cache, ITEM_1).outcome()).isEqualTo(ResponseCache.Outcome.MISS);
    }

    @Test
    @DisplayName("GIVEN SPRING WHEN cleared SHOULD return -1, miss every entry and leave the cache itself alone")
    void GIVEN_spring_WHEN_cleared_SHOULD_bump_not_clear() throws Exception {
        AtomicBoolean clearCalled = new AtomicBoolean();
        ConcurrentMapCache watched = new ConcurrentMapCache("shiguchi-rest-responses") {
            @Override
            public void clear() {
                clearCalled.set(true);
                super.clear();
            }
        };
        ResponseCache cache = cache(watched);
        get(cache, ITEM_1);
        await(() -> entries(watched) > 0);

        long cleared = cache.clear();

        assertThat(cleared).isEqualTo(-1);
        assertThat(clearCalled).isFalse();
        assertThat(get(cache, ITEM_1).outcome()).isEqualTo(ResponseCache.Outcome.MISS);
    }

    @Test
    @DisplayName("GIVEN SPRING WHEN one service is evicted SHOULD return -1 and miss only that service's entries")
    void GIVEN_spring_WHEN_service_evicted_SHOULD_miss_only_that_service() throws Exception {
        ResponseCache cache = cache(shared);
        ResponseCache.Key other = new ResponseCache.Key("lib.Other", "/v1/other/1", "GET|json");
        stored(cache, ITEM_1);
        stored(cache, other);

        long evicted = cache.evictService("lib.Items");

        assertThat(evicted).isEqualTo(-1);
        assertThat(get(cache, ITEM_1).outcome()).isEqualTo(ResponseCache.Outcome.MISS);
        assertThat(get(cache, other).outcome()).isEqualTo(ResponseCache.Outcome.HIT);
    }

    @Test
    @DisplayName(
            "GIVEN SPRING WHEN stats are read SHOULD name the provider and leave out what a shared store cannot count")
    void GIVEN_spring_WHEN_stats_SHOULD_name_provider() {
        ResponseCache cache = cache(shared);

        assertThat(cache.stats())
                .containsEntry("provider", "SPRING")
                .containsEntry("errors", 0L)
                .doesNotContainKeys("entries", "weightBytes");
    }

    @Test
    @DisplayName(
            "GIVEN SPRING WHEN an entry is stored SHOULD keep neither the caller's credentials nor the path in clear")
    void GIVEN_spring_WHEN_stored_SHOULD_not_keep_credentials_or_path_in_clear() throws Exception {
        ResponseCache cache = cache(shared);
        stored(cache, ITEM_1);
        cache.invalidatePath("/v1/items/1");

        ConcurrentMap<Object, Object> map = shared.getNativeCache();
        assertThat(map.keySet())
                .isNotEmpty()
                .allSatisfy(key -> assertThat(String.valueOf(key))
                        .doesNotContain("secret-token")
                        .doesNotContain("/v1/items"));
    }

    @Test
    @DisplayName("GIVEN SPRING on Redis WHEN a response is stored SHOULD serve its headers, body, tags and gzip back")
    void GIVEN_spring_on_redis_WHEN_stored_SHOULD_round_trip() throws Exception {
        Cache onRedis = RedisCacheManager.create(connections).getCache("shiguchi-rest-responses-it");
        onRedis.clear();
        ResponseCache cache = cache(onRedis);

        ResponseCache.Served first = get(cache, ITEM_1);
        AtomicReference<ResponseCache.Served> second = new AtomicReference<>();
        await(() -> {
            second.set(get(cache, ITEM_1));
            return second.get().outcome() == ResponseCache.Outcome.HIT;
        });

        RenderedResponse served = second.get().response();
        assertThat(first.stored()).isTrue();
        assertThat(served.contentType()).isEqualTo(MediaType.APPLICATION_JSON);
        assertThat(served.headers().get("X-Version")).containsExactly("7", "8");
        assertThat(new String(served.body(), StandardCharsets.UTF_8)).matches("\\{\"name\":\"run \\d+\"}");
        assertThat(served.resourceEtag()).isEqualTo("\"res-etag\"");
        assertThat(served.hashTag())
                .isEqualTo(new RenderedResponse(MediaType.APPLICATION_JSON, new HttpHeaders(), served.body(), null)
                        .hashTag());
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(served.gzipped()))) {
            assertThat(gzip.readAllBytes()).isEqualTo(served.body());
        }
    }
}
