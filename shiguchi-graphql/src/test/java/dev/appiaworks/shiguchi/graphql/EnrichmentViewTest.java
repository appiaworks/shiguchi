package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import io.grpc.Metadata;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

class EnrichmentViewTest {

    private static final Descriptor ORDER = orderDescriptor();
    private static final Duration COALESCE = Duration.ofSeconds(1);

    /** The backends: orders, customers and regions by id, each load recorded. */
    private final Map<String, Map<String, Object>> orders = new ConcurrentHashMap<>();

    private final Map<String, Map<String, Object>> customers = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> regions = new ConcurrentHashMap<>();
    private final List<List<String>> orderCalls = new CopyOnWriteArrayList<>();
    private final List<List<String>> customerCalls = new CopyOnWriteArrayList<>();
    private final List<List<String>> regionCalls = new CopyOnWriteArrayList<>();

    private final InMemoryDependencyIndex index = new InMemoryDependencyIndex();
    private Sinks.Many<Object> roots;
    private Sinks.Many<String> rootDeletes;
    private Sinks.Many<Change> customerChanges;
    private Sinks.Many<Change> regionChanges;

    @BeforeEach
    void setUp() {
        roots = Sinks.many().unicast().onBackpressureBuffer();
        rootDeletes = Sinks.many().unicast().onBackpressureBuffer();
        customerChanges = Sinks.many().unicast().onBackpressureBuffer();
        regionChanges = Sinks.many().unicast().onBackpressureBuffer();
        region("r1", "North", 4);
        region("r2", "South", 1);
        customer("c1", "Ada", "r1", 5);
        customer("c2", "Bob", "r2", 1);
    }

    // ------------------------------------------------------------------ fixture

    private static Descriptor orderDescriptor() {
        FileDescriptorProto file = FileDescriptorProto.newBuilder()
                .setName("view_test.proto")
                .setPackage("viewtest")
                .setSyntax("proto3")
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Order")
                        .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_STRING))
                        .addField(field("customer_id", 2, FieldDescriptorProto.Type.TYPE_STRING))
                        .addField(field("title", 3, FieldDescriptorProto.Type.TYPE_STRING))
                        .addField(field("version", 4, FieldDescriptorProto.Type.TYPE_INT64)))
                .build();
        try {
            return FileDescriptor.buildFrom(file, new FileDescriptor[0]).findMessageTypeByName("Order");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static FieldDescriptorProto field(String name, int number, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                .build();
    }

    private void region(String id, String name, long version) {
        regions.put(id, Map.of("id", id, "name", name, "version", version));
    }

    private void customer(String id, String name, String regionId, long version) {
        customers.put(id, Map.of("id", id, "name", name, "regionId", regionId, "version", version));
    }

    private Map<String, Object> order(String id, String customerId, long version) {
        Map<String, Object> order = new LinkedHashMap<>();
        order.put("id", id);
        order.put("customerId", customerId);
        order.put("title", "Order " + id);
        order.put("version", version);
        orders.put(id, order);
        return order;
    }

    private static BatchLoader loader(Map<String, Map<String, Object>> backend, List<List<String>> calls) {
        return (keys, md) -> {
            calls.add(List.copyOf(keys));
            Map<String, Map<String, Object>> found = new LinkedHashMap<>();
            for (String k : keys) {
                Map<String, Object> v = backend.get(k);
                if (v != null) found.put(k, v);
            }
            return Mono.just(found);
        };
    }

    /** An enricher over the plan executor with no relationship loaders: the plans use joinWith only. */
    private static Enricher enricher() {
        EnrichmentExecutor executor = new EnrichmentExecutor(new EnrichmentExecutor.Loaders() {
            @Override
            public Mono<BatchOutcome> byId(String type, List<String> keys, Metadata md, int chunkSize) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Mono<GroupedOutcome> grouped(String name, List<String> keys, Metadata md, int chunkSize) {
                throw new UnsupportedOperationException();
            }
        });
        return new Enricher() {
            @Override
            public Mono<EnrichResult> enrich(EnrichmentPlan plan, List<?> items, Metadata metadata) {
                return executor.enrich(plan, items, metadata);
            }

            @Override
            public EnrichmentPlan.Builder plan(String typeName) {
                throw new UnsupportedOperationException();
            }

            @Override
            public EnrichmentPlan.Builder plan(Descriptor type) {
                return EnrichmentPlan.of(type);
            }

            @Override
            public EnrichmentPlan fromSelection(String typeName, String selection) {
                throw new UnsupportedOperationException();
            }
        };
    }

    /** Order -> customer (joinWith) -> region (joinWith): two levels below the root. */
    private EnrichmentPlan plan() {
        return EnrichmentPlan.of(ORDER)
                .include("id", "title", "version")
                .joinWith(
                        "customer",
                        loader(customers, customerCalls),
                        "customerId",
                        c -> c.include("name", "version")
                                .joinWith(
                                        "region",
                                        loader(regions, regionCalls),
                                        "regionId",
                                        r -> r.include("name", "version")))
                .build();
    }

    private EnrichmentView.Builder view(EnrichmentPlan plan) {
        return EnrichmentView.builder(enricher(), plan)
                .rootLoader(loader(orders, orderCalls))
                .roots(roots.asFlux())
                .rootDeletes(rootDeletes.asFlux())
                .changes("customer", customerChanges.asFlux())
                .changes("region", regionChanges.asFlux())
                .index(index)
                .versionField("Order", "version")
                .versionField("customer", "version")
                .versionField("region", "version")
                .coalesce(COALESCE);
    }

    private void emitRoots(Map<?, ?>... items) {
        for (Map<?, ?> item : items) roots.tryEmitNext(item);
    }

    @SuppressWarnings("unchecked")
    private static String regionName(Enriched e) {
        Map<String, Object> customer = (Map<String, Object>) e.item().get("customer");
        return customer == null ? null : (String) ((Map<String, Object>) customer.get("region")).get("name");
    }

    private void clearCalls() {
        orderCalls.clear();
        customerCalls.clear();
        regionCalls.clear();
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("GIVEN roots built from a region two levels down WHEN the region changes SHOULD refetch and re-enrich"
            + " exactly the roots built from it, with one load per level")
    void GIVEN_regionTwoLevelsDown_WHEN_itChanges_SHOULD_reenrichItsRootsOnly() {
        EnrichmentView view = view(plan()).build();
        List<Enriched> out = new ArrayList<>();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1), order("o2", "c1", 1), order("o3", "c2", 1)))
                .thenAwait(COALESCE)
                .recordWith(() -> out)
                .expectNextCount(3)
                .then(() -> {
                    assertThat(out).extracting(Enriched::rootId).containsExactly("o1", "o2", "o3");
                    assertThat(out)
                            .extracting(EnrichmentViewTest::regionName)
                            .containsExactly("North", "North", "South");
                    out.clear();
                    clearCalls();
                    region("r1", "Northeast", 7);
                    regionChanges.tryEmitNext(Change.upsert("r1", regions.get("r1"), 7));
                })
                .thenAwait(COALESCE)
                .expectNextCount(2)
                .then(() -> {
                    assertThat(out).extracting(Enriched::rootId).containsExactlyInAnyOrder("o1", "o2");
                    assertThat(out).extracting(EnrichmentViewTest::regionName).containsOnly("Northeast");
                    assertThat(out).extracting(Enriched::version).containsOnly(7L);
                    assertThat(orderCalls).hasSize(1);
                    assertThat(orderCalls.get(0)).containsExactlyInAnyOrder("o1", "o2");
                    assertThat(customerCalls).hasSize(1);
                    assertThat(regionCalls).hasSize(1);
                })
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN a burst of changes on one entity within the coalescing window SHOULD re-enrich each root once")
    void GIVEN_burstOfChanges_WHEN_coalesced_SHOULD_reenrichOnce() {
        EnrichmentView view = view(plan()).build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(1)
                .then(() -> {
                    clearCalls();
                    for (int v = 10; v < 15; v++)
                        customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1"), v));
                })
                .thenAwait(COALESCE)
                .assertNext(e -> assertThat(e.version()).isEqualTo(14L))
                .expectNoEvent(Duration.ofSeconds(5))
                .then(() -> assertThat(orderCalls).hasSize(1))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName(
            "GIVEN a root re-sent with another customer WHEN indexed SHOULD drop the old dependency and add the new")
    void GIVEN_rootMovedToAnotherCustomer_WHEN_reindexed_SHOULD_diffDependencies() {
        EnrichmentView view = view(plan()).build();
        String fp = view.fingerprint();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(1)
                .then(() -> assertThat(index.dependentCount(fp, new EntityRef("customer", "c1"))
                                .block())
                        .isEqualTo(1L))
                .then(() -> emitRoots(order("o1", "c2", 2)))
                .thenAwait(COALESCE)
                .expectNextCount(1)
                .then(() -> {
                    assertThat(index.dependentCount(fp, new EntityRef("customer", "c1"))
                                    .block())
                            .isZero();
                    assertThat(index.dependentCount(fp, new EntityRef("region", "r1"))
                                    .block())
                            .isZero();
                    assertThat(index.dependentCount(fp, new EntityRef("customer", "c2"))
                                    .block())
                            .isEqualTo(1L);
                    assertThat(index.dependentCount(fp, new EntityRef("region", "r2"))
                                    .block())
                            .isEqualTo(1L);
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1")));
                })
                .thenAwait(COALESCE)
                .expectNoEvent(Duration.ofSeconds(5))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName(
            "GIVEN a customer delete WHEN propagated SHOULD re-enrich its roots without it, at the delete's version")
    void GIVEN_customerDeleted_WHEN_propagated_SHOULD_reenrichWithoutIt() {
        EnrichmentView view = view(plan()).build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(1)
                .then(() -> {
                    customers.remove("c1");
                    customerChanges.tryEmitNext(Change.delete("c1", 9));
                })
                .thenAwait(COALESCE)
                .assertNext(e -> {
                    assertThat(e.rootId()).isEqualTo("o1");
                    assertThat(e.item().get("customer")).isNull();
                    assertThat(e.version()).isEqualTo(9L);
                    assertThat(e.deleted()).isFalse();
                })
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN a root delete WHEN applied SHOULD emit a tombstone and forget the root's dependencies")
    void GIVEN_rootDelete_WHEN_applied_SHOULD_emitTombstoneAndForget() {
        EnrichmentView view = view(plan()).build();
        String fp = view.fingerprint();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1), order("o2", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(2)
                .then(() -> rootDeletes.tryEmitNext("o1"))
                .assertNext(e -> {
                    assertThat(e).isEqualTo(Enriched.deleted("o1"));
                    assertThat(e.deleted()).isTrue();
                })
                .then(() -> {
                    assertThat(index.dependentCount(fp, new EntityRef("customer", "c1"))
                                    .block())
                            .isEqualTo(1L);
                    assertThat(index.rootIds(fp, null, 10).block().ids()).containsExactly("o2");
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1")));
                })
                .thenAwait(COALESCE)
                .assertNext(e -> assertThat(e.rootId()).isEqualTo("o2"))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN versions on the root and its dependencies WHEN enriched SHOULD carry the highest of them")
    void GIVEN_versionsAtEveryLevel_WHEN_enriched_SHOULD_carryTheMax() {
        EnrichmentView view = view(plan()).build();
        StepVerifier.withVirtualTime(() -> view.output())
                // order 3, customer c1 5, region r1 4
                .then(() -> emitRoots(order("o1", "c1", 3)))
                .thenAwait(COALESCE)
                .assertNext(e -> assertThat(e.version()).isEqualTo(5L))
                // order 8 beats them
                .then(() -> emitRoots(order("o1", "c1", 8)))
                .thenAwait(COALESCE)
                .assertNext(e -> assertThat(e.version()).isEqualTo(8L))
                // a region change with an RFC 3339 version
                .then(() -> {
                    regions.put("r1", Map.of("id", "r1", "name", "North", "version", "2026-11-28T10:00:00Z"));
                    regionChanges.tryEmitNext(Change.upsert("r1", regions.get("r1")));
                })
                .thenAwait(COALESCE)
                .assertNext(e -> assertThat(e.version()).isEqualTo(1_795_860_000_000L))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN an entity more roots than maxFanOut are built from WHEN it changes SHOULD emit an overflow"
            + " and re-enrich nothing")
    void GIVEN_fanOutAboveMax_WHEN_entityChanges_SHOULD_overflow() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        EnrichmentView view = view(plan()).maxFanOut(2).meterRegistry(meters).build();
        List<EnrichmentView.Overflow> overflows = new CopyOnWriteArrayList<>();
        view.overflow().subscribe(overflows::add);
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1), order("o2", "c1", 1), order("o3", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(3)
                .then(() -> {
                    clearCalls();
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1")));
                })
                .thenAwait(COALESCE)
                .expectNoEvent(Duration.ofSeconds(5))
                .then(() -> {
                    assertThat(overflows)
                            .containsExactly(new EnrichmentView.Overflow(new EntityRef("customer", "c1"), 3));
                    assertThat(orderCalls).isEmpty();
                    assertThat(meters.get("shiguchi.enrich.view.overflow")
                                    .counter()
                                    .count())
                            .isEqualTo(1.0);
                    assertThat(meters.get("shiguchi.enrich.view.fanout")
                                    .summary()
                                    .max())
                            .isEqualTo(3.0);
                })
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName(
            "GIVEN a root the root loader no longer finds WHEN a change re-enriches it SHOULD skip it and count it")
    void GIVEN_rootGoneFromLoader_WHEN_reenriched_SHOULD_skipAndCount() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        EnrichmentView view = view(plan()).meterRegistry(meters).build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1), order("o2", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(2)
                .then(() -> {
                    orders.remove("o2");
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1")));
                })
                .thenAwait(COALESCE)
                .assertNext(e -> assertThat(e.rootId()).isEqualTo("o1"))
                .expectNoEvent(Duration.ofSeconds(5))
                .then(() -> assertThat(meters.get("shiguchi.enrich.view.missing.roots")
                                .counter()
                                .count())
                        .isEqualTo(1.0))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN roots indexed under a previous plan WHEN reenrichFrom runs SHOULD re-enrich them under the new"
            + " plan and move their entries to the new fingerprint")
    void GIVEN_previousPlan_WHEN_reenrichFrom_SHOULD_migrate() {
        EnrichmentView oldView = view(plan()).build();
        StepVerifier.withVirtualTime(() -> oldView.output())
                .then(() -> emitRoots(order("o1", "c1", 1), order("o2", "c2", 1), order("o3", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(3)
                .thenCancel()
                .verify(Duration.ofSeconds(10));

        EnrichmentPlan newPlan = EnrichmentPlan.of(ORDER)
                .include("id", "version")
                .joinWith("customer", loader(customers, customerCalls), "customerId", c -> c.include("name"))
                .build();
        EnrichmentView newView = view(newPlan).pageSize(2).build();
        assertThat(newView.fingerprint()).isNotEqualTo(oldView.fingerprint());
        clearCalls();

        List<Enriched> out =
                newView.reenrichFrom(oldView.fingerprint()).collectList().block(Duration.ofSeconds(10));

        assertThat(out).extracting(Enriched::rootId).containsExactly("o1", "o2", "o3");
        assertThat(out.get(0).item()).containsOnlyKeys("id", "version", "customer");
        assertThat(orderCalls).containsExactly(List.of("o1", "o2"), List.of("o3"));
        assertThat(index.rootIds(oldView.fingerprint(), null, 10).block().ids()).isEmpty();
        assertThat(index.dependentCount(oldView.fingerprint(), new EntityRef("region", "r1"))
                        .block())
                .isZero();
        assertThat(index.rootIds(newView.fingerprint(), null, 10).block().ids()).containsExactly("o1", "o2", "o3");
        assertThat(index.dependentCount(newView.fingerprint(), new EntityRef("customer", "c1"))
                        .block())
                .isEqualTo(2L);
    }

    @Test
    @DisplayName(
            "GIVEN no root loader and no root store WHEN built SHOULD fail; GIVEN a root store SHOULD refetch from it")
    void GIVEN_noRootLoader_WHEN_built_SHOULD_needARootStore() {
        assertThatThrownBy(() -> EnrichmentView.builder(enricher(), plan()).build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("rootStore");

        InMemoryRootStore store = new InMemoryRootStore();
        EnrichmentView view = EnrichmentView.builder(enricher(), plan())
                .rootStore(store)
                .roots(roots.asFlux())
                .changes("customer", customerChanges.asFlux())
                .coalesce(COALESCE)
                .build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> roots.tryEmitNext(Map.of("id", "o9", "customerId", "c1", "title", "T", "version", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(1)
                .then(() -> {
                    assertThat(store.get(List.of("o9")).block()).containsKey("o9");
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1")));
                })
                .thenAwait(COALESCE)
                .assertNext(e -> assertThat(e.item()).containsEntry("title", "T"))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName(
            "GIVEN plans WHEN fingerprinted SHOULD be stable per plan, ignore dependency tracking, and differ across plans")
    void GIVEN_plans_WHEN_fingerprinted_SHOULD_beStable() {
        String fp = EnrichmentView.fingerprint(plan());
        assertThat(fp).hasSize(16).isEqualTo(EnrichmentView.fingerprint(plan().withDependencies()));
        assertThat(EnrichmentView.fingerprint(
                        EnrichmentPlan.of(ORDER).include("id").build()))
                .isNotEqualTo(fp);
        assertThat(view(plan()).fingerprint("custom").build().fingerprint()).isEqualTo("custom");
    }

    @Test
    @DisplayName("GIVEN version values WHEN parsed SHOULD read numbers, numeric strings and RFC 3339 timestamps")
    void GIVEN_versionValues_WHEN_parsed_SHOULD_readThem() {
        assertThat(EnrichmentView.version(12)).isEqualTo(12L);
        assertThat(EnrichmentView.version("42")).isEqualTo(42L);
        assertThat(EnrichmentView.version("1970-01-01T00:00:01.5Z")).isEqualTo(1500L);
        assertThat(EnrichmentView.version("soon")).isNull();
        assertThat(EnrichmentView.version(null)).isNull();
    }

    @Test
    @DisplayName("GIVEN an in-memory index WHEN paged SHOULD page in id order by cursor")
    void GIVEN_inMemoryIndex_WHEN_paged_SHOULD_pageByCursor() {
        EntityRef ref = new EntityRef("customer", "c1");
        for (String id : List.of("b", "a", "d", "c", "e"))
            index.replace("fp", id, Set.of(ref)).block();
        DependencyIndex.Page first = index.dependents("fp", ref, null, 2).block();
        assertThat(first.ids()).containsExactly("a", "b");
        DependencyIndex.Page second =
                index.dependents("fp", ref, first.next(), 2).block();
        assertThat(second.ids()).containsExactly("c", "d");
        DependencyIndex.Page third =
                index.dependents("fp", ref, second.next(), 2).block();
        assertThat(third.ids()).containsExactly("e");
        assertThat(third.next()).isNull();
        assertThat(index.rootIds("other", null, 2).block().ids()).isEmpty();
    }
}
