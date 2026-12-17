package dev.appiaworks.shiguchi.cursus.redis;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.cursus.PushEvent;
import dev.appiaworks.shiguchi.cursus.PushEventCodec;
import dev.appiaworks.shiguchi.cursus.PushException;
import dev.appiaworks.shiguchi.cursus.Topic;
import dev.appiaworks.shiguchi.testing.redis.TestRedis;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import reactor.core.Disposable;

@DisplayName("RedisPushStore appending and publishing in one script (real Redis)")
@Tag(TestRedis.TAG)
class RedisPushPublishScriptTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private static TestRedis redis;
    private static LettuceConnectionFactory connections;
    private static ReactiveStringRedisTemplate template;

    private final BlockingQueue<String> published = new LinkedBlockingQueue<>();
    private String prefix;
    private RedisPushStore store;
    private RedisPushBroker broker;
    private Disposable listener;
    private Topic topic;

    @BeforeAll
    static void startRedis() throws IOException {
        redis = TestRedis.start();
        connections = new LettuceConnectionFactory(redis.host(), redis.port());
        connections.afterPropertiesSet();
        template = new ReactiveStringRedisTemplate(connections);
    }

    @AfterAll
    static void stopRedis() throws IOException {
        if (connections != null) connections.destroy();
        if (redis != null) redis.stop();
    }

    @BeforeEach
    void setup() throws InterruptedException {
        prefix = "test:publish:" + UUID.randomUUID() + ":";
        store = new RedisPushStore(template, prefix);
        broker = new RedisPushBroker(template, prefix);
        topic = Topic.parse("orders:eu/a@1:b");
        listener = template.listenToChannel(prefix + "ch:" + topic).subscribe(m -> published.add(m.getMessage()));
        Thread.sleep(300);
    }

    @AfterEach
    void cleanup() {
        listener.dispose();
        broker.destroy();
    }

    private PushEvent event(boolean typed) {
        return new PushEvent(
                topic,
                null,
                "{\"n\": 1.10, \"s\":\"é😀\"}".getBytes(StandardCharsets.UTF_8),
                typed ? Map.of("from", "a\"b/é😀") : Map.of(),
                typed ? "k/\"é" : null,
                null,
                typed ? "type.googleapis.com/acme.Order" : null,
                typed ? new byte[] {10, 1, 55, -1} : null);
    }

    private String next() throws InterruptedException {
        return published.poll(5, TimeUnit.SECONDS);
    }

    @Test
    @DisplayName("GIVEN an append and publish WHEN delivered SHOULD publish exactly what encode writes")
    void given_appendAndPublish_when_delivered_should_matchEncode() throws InterruptedException {
        for (boolean typed : new boolean[] {false, true}) {
            PushEvent stored = store.appendAndPublish(event(typed), broker, 10, Duration.ofMinutes(1))
                    .block(TIMEOUT);

            assertThat(next()).isEqualTo(PushEventCodec.encode(stored));
            assertThat(store.range(topic, null, 10)
                            .map(PushEvent::id)
                            .collectList()
                            .block(TIMEOUT))
                    .contains(stored.id());
        }
    }

    @Test
    @DisplayName("GIVEN a caller's id WHEN it is refused SHOULD publish nothing")
    void given_callerId_when_refused_should_publishNothing() throws InterruptedException {
        PushEvent stored = store.appendWithIdAndPublish(event(true), 7, broker, 10, Duration.ZERO)
                .block(TIMEOUT);
        assertThat(stored.id()).isEqualTo("7-0");
        assertThat(next()).isEqualTo(PushEventCodec.encode(stored));

        assertThat(store.appendWithIdAndPublish(event(true), 7, broker, 10, Duration.ZERO)
                        .map(PushEvent::id)
                        .onErrorResume(PushException.class, e -> reactor.core.publisher.Mono.just("refused"))
                        .block(TIMEOUT))
                .isEqualTo("refused");
        assertThat(published.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    @DisplayName("GIVEN no history or a cluster store WHEN appending and publishing SHOULD still publish once")
    void given_noHistoryOrCluster_when_appendAndPublish_should_publishThroughBroker() throws InterruptedException {
        RedisPushStore cluster = new RedisPushStore(template, prefix, true);
        List<PushEvent> stored = List.of(
                store.appendAndPublish(event(false), broker, 0, Duration.ZERO).block(TIMEOUT),
                cluster.appendAndPublish(event(false), broker, 10, Duration.ZERO)
                        .block(TIMEOUT),
                cluster.appendWithIdAndPublish(event(false), Long.MAX_VALUE / 2, broker, 10, Duration.ZERO)
                        .block(TIMEOUT));

        for (PushEvent e : stored) assertThat(next()).isEqualTo(PushEventCodec.encode(e));
        assertThat(published.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }
}
