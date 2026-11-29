package dev.appiaworks.shiguchi.graphql.redis;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.graphql.DependencyIndex;
import dev.appiaworks.shiguchi.graphql.EntityRef;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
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

    private static DependencyIndex.Replace put(String root, Long version, EntityRef... deps) {
        return DependencyIndex.Replace.of(root, version, Set.of(deps), true);
    }

    private static boolean replace(DependencyIndex index, String fp, DependencyIndex.Replace r) {
        return index.replaceAll(fp, List.of(r)).block(Duration.ofSeconds(10)).getFirst();
    }

    @Test
    @DisplayName(
            "GIVEN a root re-indexed with other dependencies WHEN replaced in Redis SHOULD unlink the old and link the new")
    void GIVEN_reindexedRoot_WHEN_replaced_SHOULD_diffDependencies() {
        RedisDependencyIndex index = new RedisDependencyIndex(template, "t1");
        EntityRef c1 = EntityRef.entity("Customer", "c1");
        EntityRef c2 = EntityRef.entity("Customer", "c2");
        EntityRef r1 = EntityRef.entity("Region", "r1");

        assertThat(index.replaceAll("fp", List.of(put("o1", null, c1, r1), put("o2", null, c1)))
                        .block(Duration.ofSeconds(10)))
                .containsExactly(true, true);
        assertThat(index.dependentCount("fp", c1).block(Duration.ofSeconds(10))).isEqualTo(2L);

        replace(index, "fp", put("o1", null, c2, r1));

        assertThat(index.dependents("fp", c1, null, 10)
                        .block(Duration.ofSeconds(10))
                        .ids())
                .containsExactly("o2");
        assertThat(index.dependents("fp", c2, null, 10)
                        .block(Duration.ofSeconds(10))
                        .ids())
                .containsExactly("o1");
        assertThat(index.dependentCount("fp", r1).block(Duration.ofSeconds(10))).isEqualTo(1L);
        assertThat(index.dependentCount("other", c1).block(Duration.ofSeconds(10)))
                .isZero();
        assertThat(index.rootIds("fp", null, 10).block(Duration.ofSeconds(10)).ids())
                .containsExactly("o1", "o2");
    }

    @Test
    @DisplayName("GIVEN more dependents than a page WHEN paged in Redis SHOULD return them in id order by cursor")
    void GIVEN_manyDependents_WHEN_paged_SHOULD_followTheCursor() {
        RedisDependencyIndex index = new RedisDependencyIndex(template, "t2");
        EntityRef ref = EntityRef.entity("Customer", "c1");
        for (String id : List.of("b", "a", "e", "c", "d")) replace(index, "fp", put(id, null, ref));

        DependencyIndex.Page first = index.dependents("fp", ref, null, 2).block(Duration.ofSeconds(10));
        DependencyIndex.Page second =
                index.dependents("fp", ref, first.next(), 2).block(Duration.ofSeconds(10));
        DependencyIndex.Page third =
                index.dependents("fp", ref, second.next(), 2).block(Duration.ofSeconds(10));

        assertThat(first.ids()).containsExactly("a", "b");
        assertThat(second.ids()).containsExactly("c", "d");
        assertThat(third.ids()).containsExactly("e");
        assertThat(third.next()).isNull();
    }

    @Test
    @DisplayName("GIVEN an indexed root WHEN removed from Redis SHOULD leave only its tombstone")
    void GIVEN_indexedRoot_WHEN_removed_SHOULD_leaveOnlyTheTombstone() {
        RedisDependencyIndex index = new RedisDependencyIndex(template, "t3");
        EntityRef ref = EntityRef.entity("Customer", "c1");
        replace(index, "fp", put("o1", 4L, ref));

        assertThat(index.remove("fp", "o1", 5L).block(Duration.ofSeconds(10))).isTrue();

        assertThat(index.dependentCount("fp", ref).block(Duration.ofSeconds(10)))
                .isZero();
        assertThat(index.rootIds("fp", null, 10).block(Duration.ofSeconds(10)).ids())
                .isEmpty();
        assertThat(template.keys("t3:*").collectList().block(Duration.ofSeconds(10)))
                .containsExactly("t3:{fp}:tomb:o1");
    }

    @Test
    @DisplayName(
            "GIVEN two views sharing a Redis index WHEN an older result lands after a newer one SHOULD keep the newer set")
    void GIVEN_sharedIndex_WHEN_olderReplaceLandsLate_SHOULD_keepTheNewerSet() {
        RedisDependencyIndex a = new RedisDependencyIndex(template, "t5");
        RedisDependencyIndex b = new RedisDependencyIndex(template, "t5");
        EntityRef oldCustomer = EntityRef.entity("Customer", "c1");
        EntityRef newCustomer = EntityRef.entity("Customer", "c2");

        assertThat(replace(a, "fp", put("o1", 7L, newCustomer))).isTrue();
        assertThat(replace(b, "fp", put("o1", 6L, oldCustomer))).isFalse();
        assertThat(replace(b, "fp", put("o1", 10L, newCustomer))).isTrue();

        assertThat(a.dependents("fp", newCustomer, null, 10)
                        .block(Duration.ofSeconds(10))
                        .ids())
                .containsExactly("o1");
        assertThat(a.dependentCount("fp", oldCustomer).block(Duration.ofSeconds(10)))
                .isZero();
    }

    @Test
    @DisplayName(
            "GIVEN a removed root WHEN a re-enrich lands late in Redis SHOULD be rejected until a newer upsert revives it")
    void GIVEN_removedRoot_WHEN_lateReenrich_SHOULD_beRejectedByTheTombstone() {
        RedisDependencyIndex index = new RedisDependencyIndex(template, "t6");
        EntityRef ref = EntityRef.entity("Customer", "c1");
        replace(index, "fp", put("o1", 3L, ref));
        assertThat(index.remove("fp", "o1", 5L).block(Duration.ofSeconds(10))).isTrue();

        assertThat(replace(index, "fp", DependencyIndex.Replace.of("o1", null, Set.of(ref), false)))
                .isFalse();
        assertThat(replace(index, "fp", put("o1", 4L, ref))).isFalse();
        assertThat(index.remove("fp", "o1", 4L).block(Duration.ofSeconds(10))).isFalse();
        assertThat(index.rootIds("fp", null, 10).block(Duration.ofSeconds(10)).ids())
                .isEmpty();

        assertThat(replace(index, "fp", put("o1", 6L, ref))).isTrue();
        assertThat(index.rootIds("fp", null, 10).block(Duration.ofSeconds(10)).ids())
                .containsExactly("o1");
        assertThat(template.hasKey("t6:{fp}:tomb:o1").block(Duration.ofSeconds(10)))
                .isFalse();
    }

    @Test
    @DisplayName("GIVEN entity refs whose names and ids run together WHEN encoded SHOULD stay distinct")
    void GIVEN_ambiguousRefs_WHEN_encoded_SHOULD_stayDistinct() {
        assertThat(RedisDependencyIndex.member(EntityRef.entity("ab", "c")))
                .isNotEqualTo(RedisDependencyIndex.member(EntityRef.entity("a", "bc")));
        assertThat(RedisDependencyIndex.member(EntityRef.entity("Book", "1")))
                .isNotEqualTo(RedisDependencyIndex.member(EntityRef.custom("Book", "1")));

        RedisDependencyIndex index = new RedisDependencyIndex(template, "t7");
        replace(index, "fp", put("o1", null, EntityRef.entity("ab", "c")));
        assertThat(index.dependentCount("fp", EntityRef.entity("a", "bc")).block(Duration.ofSeconds(10)))
                .isZero();
    }

    @Test
    @DisplayName("GIVEN two fingerprints' entries WHEN one is dropped SHOULD delete it and keep the other")
    void GIVEN_entries_WHEN_dropped_SHOULD_deleteOnlyThatFingerprint() {
        RedisDependencyIndex index = new RedisDependencyIndex(template, "t8");
        EntityRef ref = EntityRef.entity("Customer", "c1");
        replace(index, "old", put("o1", 1L, ref));
        replace(index, "new", put("o1", 1L, ref));

        index.drop("old").block(Duration.ofSeconds(10));

        assertThat(index.rootIds("old", null, 10).block(Duration.ofSeconds(10)).ids())
                .isEmpty();
        assertThat(index.rootIds("new", null, 10).block(Duration.ofSeconds(10)).ids())
                .containsExactly("o1");
    }

    @Test
    @DisplayName("GIVEN roots stored in Redis WHEN read back SHOULD return the found ones per view name")
    void GIVEN_storedRoots_WHEN_read_SHOULD_returnFound() {
        RedisRootStore store = new RedisRootStore(template, "t4", "orders");
        RedisRootStore other = new RedisRootStore(template, "t4", "invoices");
        store.putAll(
                        Map.of(
                                "o1", Map.of("id", "o1", "title", "One", "version", 3),
                                "o2", Map.of("id", "o2", "title", "Two")),
                        Map.of("o1", 3L))
                .block(Duration.ofSeconds(10));
        other.put("o1", Map.of("id", "o1", "title", "Invoice"), null).block(Duration.ofSeconds(10));

        Map<String, Map<String, Object>> found =
                store.get(List.of("o1", "missing", "o2")).block(Duration.ofSeconds(10));

        assertThat(found).containsOnlyKeys("o1", "o2");
        assertThat(found.get("o1")).containsEntry("title", "One").containsEntry("version", 3);
        assertThat(other.get(List.of("o1")).block(Duration.ofSeconds(10)).get("o1"))
                .containsEntry("title", "Invoice");

        store.remove("o1").block(Duration.ofSeconds(10));
        assertThat(store.get(List.of("o1")).block(Duration.ofSeconds(10))).isEmpty();
    }

    @Test
    @DisplayName(
            "GIVEN a root stored at v2 WHEN v1 arrives late and then an unversioned copy SHOULD keep v2 and let the unversioned one through")
    void GIVEN_newerStoredRoot_WHEN_olderArrives_SHOULD_rejectIt() {
        RedisRootStore store = new RedisRootStore(template, "t9", "orders");
        assertThat(store.put("o1", Map.of("id", "o1", "title", "Two"), 2L).block(Duration.ofSeconds(10)))
                .isTrue();

        assertThat(store.put("o1", Map.of("id", "o1", "title", "One"), 1L).block(Duration.ofSeconds(10)))
                .isFalse();
        assertThat(store.putAll(Map.of("o1", Map.of("id", "o1", "title", "One")), Map.of("o1", 1L))
                        .block(Duration.ofSeconds(10)))
                .isEmpty();
        assertThat(store.get(List.of("o1")).block(Duration.ofSeconds(10)).get("o1"))
                .containsEntry("title", "Two");

        assertThat(store.put("o1", Map.of("id", "o1", "title", "Plain"), null).block(Duration.ofSeconds(10)))
                .isTrue();
        assertThat(store.put("o1", Map.of("id", "o1", "title", "One"), 1L).block(Duration.ofSeconds(10)))
                .as("the unversioned write kept v2")
                .isFalse();
        assertThat(store.put("o1", Map.of("id", "o1", "title", "Ten"), 10L).block(Duration.ofSeconds(10)))
                .isTrue();
        assertThat(store.get(List.of("o1")).block(Duration.ofSeconds(10)).get("o1"))
                .containsEntry("title", "Ten");
    }

    @Test
    @DisplayName(
            "GIVEN plans registered in order WHEN an older plan registers again SHOULD return nothing to migrate and keep retired plans out")
    void GIVEN_registeredPlans_WHEN_olderRegistersAgain_SHOULD_beSuperseded() {
        RedisDependencyIndex index = new RedisDependencyIndex(template, "t10");

        assertThat(index.registerFingerprint("orders", "a").block(Duration.ofSeconds(10)))
                .isEmpty();
        assertThat(index.registerFingerprint("orders", "b").block(Duration.ofSeconds(10)))
                .containsExactly("a");
        assertThat(index.registerFingerprint("orders", "c").block(Duration.ofSeconds(10)))
                .containsExactly("a", "b");
        assertThat(index.registerFingerprint("orders", "b").block(Duration.ofSeconds(10)))
                .as("superseded")
                .isEmpty();

        index.retireFingerprint("orders", "a").block(Duration.ofSeconds(10));
        assertThat(index.registerFingerprint("orders", "c").block(Duration.ofSeconds(10)))
                .containsExactly("b");
        assertThat(index.registerFingerprint("orders", "a").block(Duration.ofSeconds(10)))
                .isEmpty();
        assertThat(index.registerFingerprint("invoices", "a").block(Duration.ofSeconds(10)))
                .isEmpty();
    }
}
