package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import redis.embedded.RedisServer;

class RedisEnrichmentViewStoreTest {

    private static RedisServer redis;
    private static LettuceConnectionFactory connections;
    private static ReactiveStringRedisTemplate template;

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
        template = new ReactiveStringRedisTemplate(connections);
    }

    @AfterAll
    static void stopRedis() throws IOException {
        if (connections != null) connections.destroy();
        if (redis != null) redis.stop();
    }

    @Test
    @DisplayName(
            "GIVEN a root re-indexed with other dependencies WHEN replaced in Redis SHOULD unlink the old and link the new")
    void GIVEN_reindexedRoot_WHEN_replaced_SHOULD_diffDependencies() {
        RedisDependencyIndex index = new RedisDependencyIndex(template, "t1");
        EntityRef c1 = new EntityRef("customer", "c1");
        EntityRef c2 = new EntityRef("customer", "c2");
        EntityRef r1 = new EntityRef("region", "r1");

        index.replace("fp", "o1", Set.of(c1, r1)).block();
        index.replace("fp", "o2", Set.of(c1)).block();
        assertThat(index.dependentCount("fp", c1).block()).isEqualTo(2L);

        index.replace("fp", "o1", Set.of(c2, r1)).block();

        assertThat(index.dependents("fp", c1, null, 10).block().ids()).containsExactly("o2");
        assertThat(index.dependents("fp", c2, null, 10).block().ids()).containsExactly("o1");
        assertThat(index.dependentCount("fp", r1).block()).isEqualTo(1L);
        assertThat(index.dependentCount("other", c1).block()).isZero();
        assertThat(index.rootIds("fp", null, 10).block().ids()).containsExactly("o1", "o2");
    }

    @Test
    @DisplayName("GIVEN more dependents than a page WHEN paged in Redis SHOULD return them in id order by cursor")
    void GIVEN_manyDependents_WHEN_paged_SHOULD_followTheCursor() {
        RedisDependencyIndex index = new RedisDependencyIndex(template, "t2");
        EntityRef ref = new EntityRef("customer", "c1");
        for (String id : List.of("b", "a", "e", "c", "d"))
            index.replace("fp", id, Set.of(ref)).block();

        DependencyIndex.Page first = index.dependents("fp", ref, null, 2).block();
        DependencyIndex.Page second =
                index.dependents("fp", ref, first.next(), 2).block();
        DependencyIndex.Page third =
                index.dependents("fp", ref, second.next(), 2).block();

        assertThat(first.ids()).containsExactly("a", "b");
        assertThat(second.ids()).containsExactly("c", "d");
        assertThat(third.ids()).containsExactly("e");
        assertThat(third.next()).isNull();
    }

    @Test
    @DisplayName("GIVEN an indexed root WHEN removed from Redis SHOULD leave no dependency or root entry")
    void GIVEN_indexedRoot_WHEN_removed_SHOULD_leaveNothing() {
        RedisDependencyIndex index = new RedisDependencyIndex(template, "t3");
        EntityRef ref = new EntityRef("customer", "c1");
        index.replace("fp", "o1", Set.of(ref)).block();

        index.remove("fp", "o1").block();

        assertThat(index.dependentCount("fp", ref).block()).isZero();
        assertThat(index.rootIds("fp", null, 10).block().ids()).isEmpty();
        assertThat(template.keys("t3:*").collectList().block()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN roots stored in Redis WHEN read back by page SHOULD return the found ones and skip the rest")
    void GIVEN_storedRoots_WHEN_read_SHOULD_returnFound() {
        RedisRootStore store = new RedisRootStore(template, "t4");
        store.put("o1", Map.of("id", "o1", "title", "One", "version", 3)).block();
        store.put("o2", Map.of("id", "o2", "title", "Two")).block();

        Map<String, Map<String, Object>> found =
                store.get(List.of("o1", "missing", "o2")).block();

        assertThat(found).containsOnlyKeys("o1", "o2");
        assertThat(found.get("o1")).containsEntry("title", "One").containsEntry("version", 3);

        store.remove("o1").block();
        assertThat(store.get(List.of("o1")).block()).isEmpty();
        assertThat(store.asLoader().loadMapped(List.of("o2"), null).block()).containsOnlyKeys("o2");
    }
}
