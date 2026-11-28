package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.appiaworks.shiguchi.cache.store.SpringCacheStore;
import dev.appiaworks.shiguchi.config.GraphQlConfig;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.RouteDefinition.GraphQlOperationType;
import graphql.ExecutionResult;
import graphql.ExecutionResultImpl;
import io.grpc.MethodDescriptor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.graphql.support.DefaultExecutionGraphQlResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.util.LinkedMultiValueMap;
import reactor.core.publisher.Mono;
import redis.embedded.RedisServer;

@DisplayName("GraphQL response cache: the SPRING provider shared by instances")
class GraphQlResponseCacheSpringTest {

    private static final String STORE = "lim.Store";
    private static final String ITEM_QUERY = "query Item($id: String!) { item(id: $id) { id name } }";
    private static final String UPDATE = "mutation { updateItem(id: \"1\") { id } }";
    private static final Duration WAIT = Duration.ofSeconds(5);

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

    /** A clock the test moves by hand. */
    private static final class TestClock extends Clock {
        volatile Instant now = Instant.parse("2026-11-08T10:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }
    }

    private final TestClock clock = new TestClock();
    private final GrpcRouteRegistry registry = mock(GrpcRouteRegistry.class);
    private final GraphQlConfig.ResponseCacheConfig config = new GraphQlConfig.ResponseCacheConfig();
    private final AtomicInteger executions = new AtomicInteger();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicReference<String> fingerprint = new AtomicReference<>("schema-1");
    private final ConcurrentMapCache shared = new ConcurrentMapCache("shiguchi-graphql-responses");

    @BeforeEach
    void setUp() {
        config.setEnabled(true);
        when(registry.findByGraphQlName(anyString())).thenReturn(List.of());
        when(registry.findByGraphQlName("item")).thenReturn(List.of(route("GetItem", GraphQlOperationType.QUERY, 30)));
        when(registry.findByGraphQlName("updateItem"))
                .thenReturn(List.of(route("UpdateItem", GraphQlOperationType.MUTATION, 0)));
    }

    private static RouteDefinition route(String method, GraphQlOperationType type, int ttl) {
        return RouteDefinition.builder(STORE, method, MethodDescriptor.MethodType.UNARY, "localhost:1")
                .graphQl(Character.toLowerCase(method.charAt(0)) + method.substring(1), type)
                .cacheTtlSeconds(ttl)
                .build();
    }

    private GraphQlResponseCache cache(Cache backing) {
        SpringCacheStore<ExecutionResult> store = new SpringCacheStore<>(
                backing,
                "app",
                ExecutionResultCodec.INSTANCE,
                DataLoaderCaches.errors(backing.getName(), meters),
                clock::millis);
        return new GraphQlResponseCache(config, registry, meters, clock, () -> false, store, fingerprint::get);
    }

    private final WebGraphQlInterceptor.Chain chain = request -> Mono.fromSupplier(() -> {
        int n = executions.incrementAndGet();
        return response(request, Map.of("item", Map.of("id", "1", "name", "run " + n)), null);
    });

    private static WebGraphQlResponse response(
            WebGraphQlRequest request, Map<String, Object> data, Map<Object, Object> extensions) {
        ExecutionResultImpl.Builder result =
                ExecutionResultImpl.newExecutionResult().data(data);
        if (extensions != null) result.extensions(extensions);
        return new WebGraphQlResponse(new DefaultExecutionGraphQlResponse(request.toExecutionInput(), result.build()));
    }

    private static WebGraphQlRequest http(String query, Map<String, Object> variables) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", query);
        if (variables != null) body.put("variables", variables);
        return new WebGraphQlRequest(
                URI.create("http://gw/graphql"),
                new HttpHeaders(),
                new LinkedMultiValueMap<>(),
                null,
                Map.of(),
                body,
                "1",
                Locale.ENGLISH);
    }

    private static WebGraphQlResponse run(
            GraphQlResponseCache cache,
            WebGraphQlInterceptor.Chain chain,
            WebGraphQlRequest request,
            String user,
            String... authorities) {
        Mono<WebGraphQlResponse> mono = new GraphQlResponseCacheInterceptor(cache).intercept(request, chain);
        if (user != null) {
            mono = mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(new TestingAuthenticationToken(
                    user, "n/a", authorities.length == 0 ? new String[] {"ROLE_USER"} : authorities)));
        }
        return mono.block(WAIT);
    }

    private WebGraphQlResponse query(GraphQlResponseCache cache, String user, String... authorities) {
        return run(cache, chain, http(ITEM_QUERY, Map.of("id", "1")), user, authorities);
    }

    @SuppressWarnings("unchecked")
    private static String name(WebGraphQlResponse response) {
        Map<String, Object> data = response.getData();
        return (String) ((Map<String, Object>) data.get("item")).get("name");
    }

    private static String cacheStatus(WebGraphQlResponse response) {
        return response.getResponseHeaders().getFirst(GraphQlResponseCacheInterceptor.CACHE_STATUS);
    }

    /** Entries (not epochs) in the shared map: the write lane has landed once this grows. */
    private long entries() {
        ConcurrentMap<Object, Object> map = shared.getNativeCache();
        return map.keySet().stream()
                .filter(k -> !String.valueOf(k).contains("epoch"))
                .count();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("condition not met within " + WAIT);
            Thread.sleep(10);
        }
    }

    @Test
    @DisplayName("GIVEN SPRING WHEN one instance stores a response SHOULD serve it from another instance")
    void GIVEN_spring_WHEN_one_instance_stores_SHOULD_hit_on_another() throws Exception {
        GraphQlResponseCache a = cache(shared);
        GraphQlResponseCache b = cache(shared);

        WebGraphQlResponse first = query(a, "alice");
        await(() -> entries() == 1);
        WebGraphQlResponse second = query(b, "alice");

        assertThat(cacheStatus(first)).isEqualTo("shiguchi; fwd=miss; stored");
        assertThat(cacheStatus(second)).isEqualTo("shiguchi; hit");
        assertThat(second.getResponseHeaders().getFirst(GraphQlResponseCacheInterceptor.AGE))
                .isEqualTo("0");
        assertThat(name(second)).isEqualTo("run 1");
        assertThat(executions).hasValue(1);
        assertThat(a.size()).isZero();
    }

    @Test
    @DisplayName("GIVEN SPRING and a per-caller key WHEN alice then bob query SHOULD give each their own entry")
    void GIVEN_spring_per_caller_WHEN_alice_then_bob_SHOULD_not_share() throws Exception {
        GraphQlResponseCache cache = cache(shared);

        query(cache, "alice");
        await(() -> entries() == 1);
        WebGraphQlResponse aliceAgain = query(cache, "alice");
        WebGraphQlResponse bob = query(cache, "bob");

        assertThat(cacheStatus(aliceAgain)).isEqualTo("shiguchi; hit");
        assertThat(cacheStatus(bob)).startsWith("shiguchi; fwd=miss");
        assertThat(name(bob)).isEqualTo("run 2");
    }

    @Test
    @DisplayName("GIVEN SPRING WHEN one name queries with different authorities SHOULD NOT share an entry")
    void GIVEN_spring_WHEN_same_name_different_authorities_SHOULD_not_share() throws Exception {
        GraphQlResponseCache cache = cache(shared);

        query(cache, "alice", "ROLE_ADMIN", "ROLE_USER");
        await(() -> entries() == 1);
        WebGraphQlResponse reordered = query(cache, "alice", "ROLE_USER", "ROLE_ADMIN");
        WebGraphQlResponse fewer = query(cache, "alice", "ROLE_USER");

        assertThat(cacheStatus(reordered)).isEqualTo("shiguchi; hit");
        assertThat(cacheStatus(fewer)).startsWith("shiguchi; fwd=miss");
    }

    @Test
    @DisplayName("GIVEN SPRING and a stored response WHEN a mutation on its service runs SHOULD miss on any instance")
    void GIVEN_spring_stored_WHEN_mutation_runs_SHOULD_miss() throws Exception {
        GraphQlResponseCache a = cache(shared);
        GraphQlResponseCache b = cache(shared);
        query(a, "alice");
        await(() -> entries() == 1);

        run(a, chain, http(UPDATE, null), "alice");
        WebGraphQlResponse onA = query(a, "alice");
        // the bump reaches the shared cache through a's write lane; b reads it from there
        AtomicReference<WebGraphQlResponse> onB = new AtomicReference<>();
        await(() -> {
            onB.set(query(b, "alice"));
            return !"shiguchi; hit".equals(cacheStatus(onB.get())) || !"run 1".equals(name(onB.get()));
        });

        assertThat(cacheStatus(onA)).startsWith("shiguchi; fwd=miss");
        assertThat(name(onA)).isEqualTo("run 3"); // run 2 was the mutation
        assertThat(name(onB.get())).isNotEqualTo("run 1");
    }

    @Test
    @DisplayName("GIVEN SPRING WHEN a mutation lands while a miss is loading SHOULD NOT serve the loaded response")
    void GIVEN_spring_WHEN_mutation_during_miss_load_SHOULD_not_serve_it() throws Exception {
        AtomicReference<GraphQlResponseCache> holder = new AtomicReference<>();
        WebGraphQlInterceptor.Chain racing = request -> Mono.fromSupplier(() -> {
            int n = executions.incrementAndGet();
            if (n == 1) holder.get().evictServices(Set.of(STORE)); // the mutation path's eviction
            return response(request, Map.of("item", Map.of("id", "1", "name", "run " + n)), null);
        });
        GraphQlResponseCache cache = cache(shared);
        holder.set(cache);

        run(cache, racing, http(ITEM_QUERY, Map.of("id", "1")), "alice");
        await(() -> entries() == 1); // written, under the epochs read before the mutation
        WebGraphQlResponse next = run(cache, racing, http(ITEM_QUERY, Map.of("id", "1")), "alice");

        assertThat(cacheStatus(next)).startsWith("shiguchi; fwd=miss");
        assertThat(name(next)).isEqualTo("run 2");
    }

    @Test
    @DisplayName("GIVEN SPRING and a stored response WHEN the schema changes and reloads SHOULD miss")
    void GIVEN_spring_stored_WHEN_schema_reloads_SHOULD_miss() throws Exception {
        GraphQlResponseCache cache = cache(shared);
        query(cache, "alice");
        await(() -> entries() == 1);

        fingerprint.set("schema-2");
        cache.onSchemaReloaded();
        WebGraphQlResponse after = query(cache, "alice");

        assertThat(entries()).isGreaterThanOrEqualTo(1); // the old entry is still there, unread
        assertThat(cacheStatus(after)).startsWith("shiguchi; fwd=miss");
        assertThat(executions).hasValue(2);
    }

    @Test
    @DisplayName("GIVEN SPRING and a cache that is down WHEN queried SHOULD execute and answer fwd=miss")
    void GIVEN_spring_cache_down_WHEN_queried_SHOULD_answer_miss() {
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
        GraphQlResponseCache cache = cache(down);

        WebGraphQlResponse first = query(cache, "alice");
        WebGraphQlResponse second = query(cache, "alice");

        assertThat(cacheStatus(first)).isEqualTo("shiguchi; fwd=miss");
        assertThat(cacheStatus(second)).isEqualTo("shiguchi; fwd=miss");
        assertThat(name(second)).isEqualTo("run 2");
        assertThat(executions).hasValue(2);
    }

    @Test
    @DisplayName("GIVEN SPRING on Redis WHEN a response with extensions is stored SHOULD serve its data and extensions")
    void GIVEN_spring_on_redis_WHEN_stored_SHOULD_round_trip_data_and_extensions() throws Exception {
        Cache onRedis = RedisCacheManager.create(connections).getCache("shiguchi-graphql-responses-it");
        onRedis.clear();
        GraphQlResponseCache cache = cache(onRedis);
        Map<String, Object> data = Map.of("item", Map.of("id", "1", "name", "from redis", "count", 3L));
        Map<Object, Object> extensions = Map.of("cost", Map.of("requested", 7));
        WebGraphQlInterceptor.Chain withExtensions = request -> Mono.fromSupplier(() -> {
            executions.incrementAndGet();
            return response(request, data, extensions);
        });

        WebGraphQlResponse first = run(cache, withExtensions, http(ITEM_QUERY, Map.of("id", "1")), "alice");
        AtomicReference<WebGraphQlResponse> second = new AtomicReference<>();
        await(() -> {
            second.set(run(cache, withExtensions, http(ITEM_QUERY, Map.of("id", "1")), "alice"));
            return "shiguchi; hit".equals(cacheStatus(second.get()));
        });

        assertThat(cacheStatus(first)).isEqualTo("shiguchi; fwd=miss; stored");
        Map<String, Object> served = second.get().getData();
        assertThat(served).isEqualTo(data);
        assertThat(second.get().getExecutionResult().getExtensions()).isEqualTo(Map.of("cost", Map.of("requested", 7)));
    }
}
