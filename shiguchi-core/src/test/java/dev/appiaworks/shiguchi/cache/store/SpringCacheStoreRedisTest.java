package dev.appiaworks.shiguchi.cache.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.cache.Cache;
import org.springframework.cache.concurrent.ConcurrentMapCache;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.serializer.GenericJacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.JdkSerializationRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import reactor.core.scheduler.Schedulers;
import redis.embedded.RedisServer;
import tools.jackson.databind.json.JsonMapper;

@DisplayName("SpringCacheStore on a RedisCacheManager")
class SpringCacheStoreRedisTest {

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

    static Stream<Arguments> serializers() {
        return Stream.of(
                Arguments.of("jdk", new JdkSerializationRedisSerializer()),
                Arguments.of("json", new GenericJacksonJsonRedisSerializer(new JsonMapper())),
                Arguments.of("string", new StringRedisSerializer()));
    }

    private static Cache cache(String name, RedisSerializer<?> values) {
        RedisCacheConfiguration config = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(Duration.ofMinutes(5))
                .serializeValuesWith(SerializationPair.fromSerializer(values));
        return RedisCacheManager.builder(connections)
                .cacheDefaults(config)
                .build()
                .getCache(name);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("serializers")
    @DisplayName("GIVEN each redis serializer WHEN codecs round trip SHOULD preserve types")
    void GIVEN_each_redis_serializer_WHEN_codecs_round_trip_SHOULD_preserve_types(
            String label, RedisSerializer<?> values) {
        // a generous timeout: under a parallel build the first read can exceed the 250 ms default
        SpringCacheStore<Object> store = new SpringCacheStore<>(
                cache("matrix-" + label, values),
                "app",
                TaggedValueCodec.INSTANCE,
                new StoreErrors("matrix", null),
                System::currentTimeMillis,
                Duration.ofSeconds(5),
                WriteLane.CAPACITY,
                Schedulers.boundedElastic());
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("long", 9_007_199_254_740_993L);
        nested.put("int", 7);
        nested.put("short", (short) 3);
        nested.put("byte", (byte) -2);
        nested.put("double", 1.5d);
        nested.put("float", 2.25f);
        nested.put("big", new BigInteger("123456789012345678901234567890"));
        nested.put("decimal", new BigDecimal("0.10"));
        nested.put("status", "ACTIVE"); // an enum travels as its name
        nested.put("flag", true);
        nested.put("none", null);
        nested.put("text", "café 😀");
        nested.put("list", List.of(1L, "two", Map.of("three", 3)));
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("nested", nested);
        long now = System.currentTimeMillis();
        String key = store.key("fp", label);
        List<String> epochs = store.epochs(List.of("global")).block(Duration.ofSeconds(5));

        assertThat(store.putAsync(key, new Envelope<>(value, now, now + 60_000, now + 120_000, epochs, 9))
                        .block(Duration.ofSeconds(5)))
                .isTrue();
        Envelope<Object> found = store.get(key).block(Duration.ofSeconds(5));

        assertThat(found).isNotNull();
        assertThat(found.value()).isEqualTo(value);
        assertThat(found.generation()).isEqualTo(9);
        assertThat(found.validFor(epochs)).isTrue();
        @SuppressWarnings("unchecked")
        Map<String, Object> back = (Map<String, Object>) ((Map<String, Object>) found.value()).get("nested");
        assertThat(back.get("long")).isInstanceOf(Long.class);
        assertThat(back.get("short")).isInstanceOf(Short.class);
        assertThat(back.get("byte")).isInstanceOf(Byte.class);
        assertThat(back.get("big")).isInstanceOf(BigInteger.class);
        assertThat(back.get("decimal")).isEqualTo(new BigDecimal("0.10"));
        assertThat(store.errors().total()).isZero();

        byte[] raw = {0, 1, (byte) 0xff, 42};
        String bytesKey = store.key("fp", label, "bytes");
        store.putAsync(bytesKey, new Envelope<>(raw, now, now + 60_000, now + 120_000, epochs, 1))
                .block(Duration.ofSeconds(5));
        assertThat((byte[]) store.get(bytesKey).block(Duration.ofSeconds(5)).value())
                .containsExactly(raw);
    }

    @Test
    @DisplayName("GIVEN redis caches with and without an entry TTL WHEN inspected SHOULD tell which expire")
    void GIVEN_redis_caches_with_and_without_a_ttl_WHEN_inspected_SHOULD_tell_which_expire() {
        Cache forever = RedisCacheManager.builder(connections)
                .cacheDefaults(RedisCacheConfiguration.defaultCacheConfig())
                .build()
                .getCache("forever");

        assertThat(CacheTtl.expires(cache("ttl", new StringRedisSerializer()))).isTrue();
        assertThat(CacheTtl.expires(forever)).isFalse();
        assertThat(CacheTtl.expires(new ConcurrentMapCache("local")))
                .as("unknown")
                .isNull();
    }

    @Test
    @DisplayName(
            "GIVEN a TTL cache WHEN a lazy epoch is bumped after an entry SHOULD create its key then, outliving the entry")
    void GIVEN_a_ttl_cache_WHEN_a_lazy_epoch_bumped_after_an_entry_SHOULD_create_its_key_outliving_the_entry() {
        Cache cache = cache("lazy", new StringRedisSerializer());
        SpringCacheStore<Object> store = new SpringCacheStore<>(
                cache,
                "app",
                TaggedValueCodec.INSTANCE,
                new StoreErrors("lazy", null),
                System::currentTimeMillis,
                Duration.ofSeconds(5),
                WriteLane.CAPACITY,
                Schedulers.boundedElastic(),
                Schedulers.parallel(),
                "global",
                name -> name.startsWith("path:"));
        byte[] epochKey = ("lazy::" + store.epochKey("path:a")).getBytes(StandardCharsets.UTF_8);
        String key = store.key("fp", "lazy");
        byte[] entryKey = ("lazy::" + key).getBytes(StandardCharsets.UTF_8);
        List<String> epochs = store.epochs(List.of("global", "path:a")).block(Duration.ofSeconds(5));
        assertThat(epochs.get(1)).isEqualTo(SpringCacheStore.INITIAL_EPOCH);
        long now = System.currentTimeMillis();
        assertThat(store.putAsync(key, new Envelope<>("v", now, now + 60_000, now + 120_000, epochs, 1))
                        .block(Duration.ofSeconds(5)))
                .isTrue();

        try (var connection = connections.getConnection()) {
            assertThat(connection.keyCommands().exists(epochKey))
                    .as("a read writes no lazy epoch")
                    .isFalse();

            store.bump("path:a");
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (!Boolean.TRUE.equals(connection.keyCommands().exists(epochKey))) {
                assertThat(System.nanoTime()).as("the bump landed").isLessThan(deadline);
                Thread.onSpinWait();
            }

            assertThat(connection.keyCommands().pTtl(epochKey))
                    .as("the epoch key expires, and no earlier than the entry written before it")
                    .isPositive()
                    .isGreaterThanOrEqualTo(connection.keyCommands().pTtl(entryKey));
        }
    }
}
