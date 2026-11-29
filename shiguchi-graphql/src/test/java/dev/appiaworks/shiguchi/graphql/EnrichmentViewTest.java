package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import dev.appiaworks.shiguchi.config.DataLoaderConfig;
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
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import reactor.util.concurrent.Queues;

class EnrichmentViewTest {

    private static final Descriptor ORDER = orderDescriptor();
    private static final Duration COALESCE = Duration.ofSeconds(1);
    /** A change waits one window to be gathered and one in its root's lane. */
    private static final Duration PROPAGATE = COALESCE.multipliedBy(2);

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
        roots = sink();
        rootDeletes = sink();
        customerChanges = sink();
        regionChanges = sink();
        region("r1", "North", 4);
        region("r2", "South", 1);
        customer("c1", "Ada", "r1", 5);
        customer("c2", "Bob", "r2", 1);
    }

    /** A sink a second view can subscribe after the first one cancels. */
    private static <T> Sinks.Many<T> sink() {
        return Sinks.many().multicast().onBackpressureBuffer(Queues.SMALL_BUFFER_SIZE, false);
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

    private void region(String id, String name, Object version) {
        regions.put(id, Map.of("id", id, "name", name, "version", version));
    }

    private void customer(String id, String name, String regionId, long version) {
        customers.put(id, Map.of("id", id, "name", name, "regionId", regionId, "version", version));
    }

    private Map<String, Object> order(String id, String customerId, Object version) {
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
        return plan(loader(customers, customerCalls), "id", "title", "version");
    }

    private EnrichmentPlan plan(BatchLoader customerLoader, String... rootFields) {
        return EnrichmentPlan.of(ORDER)
                .include(rootFields)
                .joinWith(
                        "customer",
                        customerLoader,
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
                .changes(EntityRef.Kind.CUSTOM, "customer", customerChanges.asFlux())
                .changes(EntityRef.Kind.CUSTOM, "region", regionChanges.asFlux())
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

    @SuppressWarnings("unchecked")
    private static String customerName(Enriched e) {
        Map<String, Object> customer = (Map<String, Object>) e.item().get("customer");
        return customer == null ? null : (String) customer.get("name");
    }

    private void clearCalls() {
        orderCalls.clear();
        customerCalls.clear();
        regionCalls.clear();
    }

    private static double count(SimpleMeterRegistry meters, String name) {
        return meters.get("shiguchi.enrich.view." + name).counter().count();
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("GIVEN roots built from a region two levels down WHEN the region changes SHOULD refetch and re-enrich"
            + " exactly the roots built from it, with one load per level")
    void GIVEN_regionTwoLevelsDown_WHEN_itChanges_SHOULD_reenrichItsRootsOnly() {
        EnrichmentView view = view(plan()).partitions(1).build();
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
                    region("r1", "Northeast", 7L);
                    regionChanges.tryEmitNext(Change.upsert("r1", regions.get("r1"), 7));
                })
                .thenAwait(PROPAGATE)
                .expectNextCount(2)
                .then(() -> {
                    assertThat(out).extracting(Enriched::rootId).containsExactlyInAnyOrder("o1", "o2");
                    assertThat(out).extracting(EnrichmentViewTest::regionName).containsOnly("Northeast");
                    assertThat(out).extracting(Enriched::version).containsOnly(1L);
                    assertThat(orderCalls).hasSize(1);
                    assertThat(orderCalls.get(0)).containsExactlyInAnyOrder("o1", "o2");
                    assertThat(customerCalls).hasSize(1);
                    assertThat(regionCalls).hasSize(1);
                })
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN a burst of changes on one entity within the coalescing window SHOULD re-enrich each root once,"
            + " and skip a change older than one already applied")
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
                .thenAwait(PROPAGATE)
                .assertNext(e -> assertThat(e.version()).isEqualTo(1L))
                .expectNoEvent(Duration.ofSeconds(5))
                .then(() -> {
                    assertThat(orderCalls).hasSize(1);
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1"), 3));
                })
                .expectNoEvent(Duration.ofSeconds(5))
                .then(() -> assertThat(orderCalls).hasSize(1))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN a dependency that changes while its root is being enriched WHEN the result lands SHOULD"
            + " re-enrich it so the output carries the change")
    void GIVEN_changeDuringInFlightEnrich_WHEN_resultLands_SHOULD_reflectTheChange() {
        AtomicBoolean raced = new AtomicBoolean();
        BatchLoader racing = (keys, md) -> {
            customerCalls.add(List.copyOf(keys));
            Map<String, Map<String, Object>> snapshot = new LinkedHashMap<>();
            for (String k : keys) {
                Map<String, Object> v = customers.get(k);
                if (v != null) snapshot.put(k, v);
            }
            if (raced.compareAndSet(false, true)) {
                customer("c1", "Ada Lovelace", "r1", 6);
                customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1"), 6));
            }
            return Mono.just(snapshot);
        };
        EnrichmentView view = view(plan(racing, "id", "title", "version")).build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1)))
                .thenAwait(COALESCE)
                .assertNext(e -> {
                    assertThat(e.rootId()).isEqualTo("o1");
                    assertThat(customerName(e)).isEqualTo("Ada Lovelace");
                })
                .thenCancel()
                .verify(Duration.ofSeconds(10));
        assertThat(customerCalls).hasSizeGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("GIVEN a root another view deletes while this one re-enriches it WHEN the re-enrich lands SHOULD"
            + " lose to the tombstone and emit nothing")
    void GIVEN_crossViewDeleteDuringReenrich_WHEN_itLands_SHOULD_loseToTheTombstone() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        String fp = EnrichmentView.fingerprint(plan());
        AtomicBoolean deleted = new AtomicBoolean();
        BatchLoader orderLoader = (keys, md) -> {
            orderCalls.add(List.copyOf(keys));
            if (deleted.compareAndSet(false, true)) index.remove(fp, "o1", 5L).block(Duration.ofSeconds(10));
            Map<String, Map<String, Object>> found = new LinkedHashMap<>();
            for (String k : keys) if (orders.containsKey(k)) found.put(k, orders.get(k));
            return Mono.just(found);
        };
        EnrichmentView view =
                view(plan()).rootLoader(orderLoader).meterRegistry(meters).build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(1)
                .then(() -> customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1"), 6)))
                .thenAwait(PROPAGATE)
                .expectNoEvent(Duration.ofSeconds(5))
                .then(() -> {
                    assertThat(orderCalls).hasSize(1);
                    assertThat(count(meters, "stale")).isEqualTo(1.0);
                    assertThat(index.rootIds(fp, null, 10)
                                    .block(Duration.ofSeconds(10))
                                    .ids())
                            .isEmpty();
                    assertThat(index.dependentCount(fp, EntityRef.custom("customer", "c1"))
                                    .block(Duration.ofSeconds(10)))
                            .isZero();
                })
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN a root deleted on this view while it is re-enriched WHEN both land SHOULD emit the re-enrich"
            + " and then the delete")
    void GIVEN_deleteDuringReenrich_WHEN_bothLand_SHOULD_endDeleted() {
        AtomicBoolean deleted = new AtomicBoolean();
        BatchLoader orderLoader = (keys, md) -> {
            if (deleted.compareAndSet(false, true)) rootDeletes.tryEmitNext("o1");
            Map<String, Map<String, Object>> found = new LinkedHashMap<>();
            for (String k : keys) if (orders.containsKey(k)) found.put(k, orders.get(k));
            return Mono.just(found);
        };
        EnrichmentView view = view(plan()).rootLoader(orderLoader).build();
        String fp = view.fingerprint();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(1)
                .then(() -> customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1"), 6)))
                .thenAwait(PROPAGATE)
                .assertNext(e -> assertThat(e.ok()).isTrue())
                .thenAwait(COALESCE)
                .expectNext(Enriched.deleted("o1", null))
                .then(() -> assertThat(index.rootIds(fp, null, 10)
                                .block(Duration.ofSeconds(10))
                                .ids())
                        .isEmpty())
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN bad roots and an index that fails for one root WHEN processed SHOULD skip or fail just those"
            + " roots and keep the output alive")
    void GIVEN_badRootsAndIndexError_WHEN_processed_SHOULD_keepOutputAlive() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        DependencyIndex failing = new DependencyIndex() {
            @Override
            public Mono<List<Boolean>> replaceAll(String fingerprint, List<Replace> replaces) {
                for (Replace r : replaces) {
                    if (r.rootId().equals("bad")) return Mono.error(new IllegalStateException("index down for bad"));
                }
                return index.replaceAll(fingerprint, replaces);
            }

            @Override
            public Mono<Boolean> remove(String fingerprint, String rootId, Long version) {
                return index.remove(fingerprint, rootId, version);
            }

            @Override
            public Mono<Long> dependentCount(String fingerprint, EntityRef ref) {
                return index.dependentCount(fingerprint, ref);
            }

            @Override
            public Mono<Page> dependents(String fingerprint, EntityRef ref, String cursor, int limit) {
                return index.dependents(fingerprint, ref, cursor, limit);
            }

            @Override
            public Mono<Page> rootIds(String fingerprint, String cursor, int limit) {
                return index.rootIds(fingerprint, cursor, limit);
            }

            @Override
            public Mono<Void> drop(String fingerprint) {
                return index.drop(fingerprint);
            }

            @Override
            public Mono<List<String>> registerFingerprint(String viewName, String fingerprint) {
                return index.registerFingerprint(viewName, fingerprint);
            }

            @Override
            public Mono<Void> retireFingerprint(String viewName, String fingerprint) {
                return index.retireFingerprint(viewName, fingerprint);
            }
        };
        EnrichmentView view =
                view(plan()).index(failing).partitions(1).meterRegistry(meters).build();
        List<Enriched> out = new ArrayList<>();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> {
                    roots.tryEmitNext("not a root");
                    roots.tryEmitNext(Map.of("title", "no id"));
                    emitRoots(order("o1", "c1", 1), order("bad", "c1", 1));
                })
                .thenAwait(COALESCE)
                .recordWith(() -> out)
                .expectNextCount(2)
                .then(() -> {
                    Enriched good = out.stream()
                            .filter(e -> e.rootId().equals("o1"))
                            .findFirst()
                            .orElseThrow();
                    Enriched bad = out.stream()
                            .filter(e -> e.rootId().equals("bad"))
                            .findFirst()
                            .orElseThrow();
                    assertThat(good.ok()).isTrue();
                    assertThat(bad.failed()).isTrue();
                    assertThat(bad.failures()).singleElement().isInstanceOf(EnrichmentException.class);
                    assertThat(count(meters, "invalid.roots")).isEqualTo(2.0);
                    assertThat(count(meters, "failed.roots")).isEqualTo(1.0);
                    emitRoots(order("o2", "c2", 1));
                })
                .thenAwait(COALESCE)
                .assertNext(e -> {
                    assertThat(e.rootId()).isEqualTo("o2");
                    assertThat(e.ok()).isTrue();
                })
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN two views on one in-memory index WHEN the older root lands after the newer one SHOULD reject"
            + " it and keep the newer dependencies")
    void GIVEN_twoViewsOneIndex_WHEN_olderRootLandsLate_SHOULD_keepTheNewerSet() {
        Sinks.Many<Object> rootsB = sink();
        SimpleMeterRegistry metersB = new SimpleMeterRegistry();
        EnrichmentView a = view(plan()).build();
        EnrichmentView b =
                view(plan()).roots(rootsB.asFlux()).meterRegistry(metersB).build();
        String fp = a.fingerprint();
        assertThat(b.fingerprint()).isEqualTo(fp);

        StepVerifier.withVirtualTime(() -> a.output())
                .then(() -> emitRoots(order("o1", "c2", 7)))
                .thenAwait(COALESCE)
                .assertNext(e -> assertThat(e.version()).isEqualTo(7L))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
        StepVerifier.withVirtualTime(() -> b.output())
                .then(() -> rootsB.tryEmitNext(order("o1", "c1", 6)))
                .thenAwait(COALESCE)
                .expectNoEvent(Duration.ofSeconds(5))
                .thenCancel()
                .verify(Duration.ofSeconds(10));

        assertThat(count(metersB, "stale")).isEqualTo(1.0);
        assertThat(index.dependents(fp, EntityRef.custom("customer", "c2"), null, 10)
                        .block(Duration.ofSeconds(10))
                        .ids())
                .containsExactly("o1");
        assertThat(index.dependentCount(fp, EntityRef.custom("customer", "c1")).block(Duration.ofSeconds(10)))
                .isZero();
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
                .then(() -> assertThat(index.dependentCount(fp, EntityRef.custom("customer", "c1"))
                                .block(Duration.ofSeconds(10)))
                        .isEqualTo(1L))
                .then(() -> emitRoots(order("o1", "c2", 2)))
                .thenAwait(COALESCE)
                .expectNextCount(1)
                .then(() -> {
                    assertThat(index.dependentCount(fp, EntityRef.custom("customer", "c1"))
                                    .block(Duration.ofSeconds(10)))
                            .isZero();
                    assertThat(index.dependentCount(fp, EntityRef.custom("region", "r1"))
                                    .block(Duration.ofSeconds(10)))
                            .isZero();
                    assertThat(index.dependentCount(fp, EntityRef.custom("customer", "c2"))
                                    .block(Duration.ofSeconds(10)))
                            .isEqualTo(1L);
                    assertThat(index.dependentCount(fp, EntityRef.custom("region", "r2"))
                                    .block(Duration.ofSeconds(10)))
                            .isEqualTo(1L);
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1")));
                })
                .thenAwait(PROPAGATE)
                .expectNoEvent(Duration.ofSeconds(5))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName(
            "GIVEN a customer delete WHEN propagated SHOULD re-enrich its roots without it, at the root's" + " version")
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
                .thenAwait(PROPAGATE)
                .assertNext(e -> {
                    assertThat(e.rootId()).isEqualTo("o1");
                    assertThat(e.item().get("customer")).isNull();
                    assertThat(e.version()).isEqualTo(1L);
                    assertThat(e.deleted()).isFalse();
                })
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN a root delete WHEN applied SHOULD emit a tombstone, evict the root's cache entry and forget"
            + " its dependencies")
    void GIVEN_rootDelete_WHEN_applied_SHOULD_emitTombstoneAndForget() {
        DataLoaderConfig config = new DataLoaderConfig();
        config.getCache().put("Order", new DataLoaderConfig.TypeCache());
        DataLoaderCaches caches = new DataLoaderCaches(config);
        EnrichmentView view = view(plan()).caches(caches).build();
        String fp = view.fingerprint();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1), order("o2", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(2)
                .then(() -> {
                    assertThat(caches.store("Order").getAll(List.of("o1")).block(Duration.ofSeconds(10)))
                            .containsKey("o1");
                    rootDeletes.tryEmitNext("o1");
                })
                .thenAwait(COALESCE)
                .assertNext(e -> {
                    assertThat(e).isEqualTo(Enriched.deleted("o1", null));
                    assertThat(e.deleted()).isTrue();
                })
                .then(() -> {
                    assertThat(caches.store("Order").getAll(List.of("o1")).block(Duration.ofSeconds(10)))
                            .doesNotContainKey("o1");
                    assertThat(caches.store("Order").getAll(List.of("o2")).block(Duration.ofSeconds(10)))
                            .containsKey("o2");
                    assertThat(index.dependentCount(fp, EntityRef.custom("customer", "c1"))
                                    .block(Duration.ofSeconds(10)))
                            .isEqualTo(1L);
                    assertThat(index.rootIds(fp, null, 10)
                                    .block(Duration.ofSeconds(10))
                                    .ids())
                            .containsExactly("o2");
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1")));
                })
                .thenAwait(PROPAGATE)
                .assertNext(e -> assertThat(e.rootId()).isEqualTo("o2"))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN versions on the root and its dependencies WHEN enriched SHOULD carry the root's version, and"
            + " fold in dependency timestamps only for a timestamp root")
    void GIVEN_versionsAtEveryLevel_WHEN_enriched_SHOULD_carryTheRootVersion() {
        EnrichmentView view = view(plan()).build();
        List<Enriched> out = new ArrayList<>();
        StepVerifier.withVirtualTime(() -> view.output())
                // order 3, customer c1 5, region r1 4: the root's wins
                .then(() -> emitRoots(order("o1", "c1", 3)))
                .thenAwait(COALESCE)
                .assertNext(e -> assertThat(e.version()).isEqualTo(3L))
                .then(() -> emitRoots(order("o1", "c1", 8)))
                .thenAwait(COALESCE)
                .assertNext(e -> assertThat(e.version()).isEqualTo(8L))
                .then(() -> emitRoots(order("o2", "c1", "2026-11-28T09:00:00Z")))
                .thenAwait(COALESCE)
                .assertNext(e -> assertThat(e.version()).isEqualTo(1_795_856_400_000L))
                // a region change with an RFC 3339 version: folds into o2 only
                .then(() -> {
                    region("r1", "North", "2026-11-28T10:00:00Z");
                    regionChanges.tryEmitNext(Change.upsert("r1", regions.get("r1")));
                })
                .thenAwait(PROPAGATE)
                .recordWith(() -> out)
                .expectNextCount(2)
                .then(() -> {
                    Map<String, Long> versions = new LinkedHashMap<>();
                    for (Enriched e : out) versions.put(e.rootId(), e.version());
                    assertThat(versions).containsOnly(Map.entry("o1", 8L), Map.entry("o2", 1_795_860_000_000L));
                })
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
                .thenAwait(PROPAGATE)
                .expectNoEvent(Duration.ofSeconds(5))
                .then(() -> {
                    assertThat(overflows)
                            .containsExactly(new EnrichmentView.Overflow(EntityRef.custom("customer", "c1"), 3));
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
    @DisplayName("GIVEN a root the root loader no longer finds WHEN a change re-enriches it SHOULD skip it, count it"
            + " and drop it from the index")
    void GIVEN_rootGoneFromLoader_WHEN_reenriched_SHOULD_skipAndCount() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        EnrichmentView view = view(plan()).meterRegistry(meters).build();
        String fp = view.fingerprint();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1), order("o2", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(2)
                .then(() -> {
                    orders.remove("o2");
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1")));
                })
                .thenAwait(PROPAGATE)
                .assertNext(e -> assertThat(e.rootId()).isEqualTo("o1"))
                .expectNoEvent(Duration.ofSeconds(5))
                .then(() -> {
                    assertThat(count(meters, "missing.roots")).isEqualTo(1.0);
                    assertThat(index.rootIds(fp, null, 10)
                                    .block(Duration.ofSeconds(10))
                                    .ids())
                            .containsExactly("o1");
                })
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN roots indexed under a previous plan WHEN reenrichFrom runs SHOULD re-enrich them under the new"
            + " plan on the output and move their entries to the new fingerprint")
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
        EnrichmentView newView = EnrichmentView.builder(enricher(), newPlan)
                .rootLoader(loader(orders, orderCalls))
                .index(index)
                .coalesce(COALESCE)
                .partitions(1)
                .pageSize(2)
                .build();
        assertThat(newView.fingerprint()).isNotEqualTo(oldView.fingerprint());
        clearCalls();

        List<Long> queued = new CopyOnWriteArrayList<>();
        List<Enriched> out = new ArrayList<>();
        StepVerifier.withVirtualTime(() -> newView.output())
                .then(() -> newView.reenrichFrom(oldView.fingerprint()).subscribe(queued::add))
                .thenAwait(Duration.ofSeconds(10))
                .recordWith(() -> out)
                .expectNextCount(3)
                .thenCancel()
                .verify(Duration.ofSeconds(10));

        assertThat(queued).containsExactly(3L);
        assertThat(out).extracting(Enriched::rootId).containsExactly("o1", "o2", "o3");
        assertThat(out.get(0).item()).containsOnlyKeys("id", "version", "customer");
        assertThat(orderCalls).containsExactly(List.of("o1", "o2"), List.of("o3"));
        assertThat(index.rootIds(oldView.fingerprint(), null, 10)
                        .block(Duration.ofSeconds(10))
                        .ids())
                .isEmpty();
        assertThat(index.dependentCount(oldView.fingerprint(), EntityRef.custom("region", "r1"))
                        .block(Duration.ofSeconds(10)))
                .isZero();
        assertThat(index.rootIds(newView.fingerprint(), null, 10)
                        .block(Duration.ofSeconds(10))
                        .ids())
                .containsExactly("o1", "o2", "o3");
        assertThat(index.dependentCount(newView.fingerprint(), EntityRef.custom("customer", "c1"))
                        .block(Duration.ofSeconds(10)))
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
                .changes(EntityRef.Kind.CUSTOM, "customer", customerChanges.asFlux())
                .coalesce(COALESCE)
                .build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> roots.tryEmitNext(Map.of("id", "o9", "customerId", "c1", "title", "T", "version", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(1)
                .then(() -> {
                    assertThat(store.get(List.of("o9")).block(Duration.ofSeconds(10)))
                            .containsKey("o9");
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1")));
                })
                .thenAwait(PROPAGATE)
                .assertNext(e -> assertThat(e.item()).containsEntry("title", "T"))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN plans WHEN fingerprinted SHOULD be stable per join shape, ignore kept fields and dependency"
            + " tracking, and differ across shapes")
    void GIVEN_plans_WHEN_fingerprinted_SHOULD_beStable() {
        String fp = EnrichmentView.fingerprint(plan());
        assertThat(fp).hasSize(16).isEqualTo(EnrichmentView.fingerprint(plan().withDependencies()));
        assertThat(EnrichmentView.fingerprint(plan(loader(customers, customerCalls), "id")))
                .isEqualTo(fp);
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
        EntityRef ref = EntityRef.custom("customer", "c1");
        for (String id : List.of("b", "a", "d", "c", "e"))
            index.replaceAll("fp", List.of(DependencyIndex.Replace.of(id, null, Set.of(ref), true)))
                    .block(Duration.ofSeconds(10));
        DependencyIndex.Page first = index.dependents("fp", ref, null, 2).block(Duration.ofSeconds(10));
        assertThat(first.ids()).containsExactly("a", "b");
        DependencyIndex.Page second =
                index.dependents("fp", ref, first.next(), 2).block(Duration.ofSeconds(10));
        assertThat(second.ids()).containsExactly("c", "d");
        DependencyIndex.Page third =
                index.dependents("fp", ref, second.next(), 2).block(Duration.ofSeconds(10));
        assertThat(third.ids()).containsExactly("e");
        assertThat(third.next()).isNull();
        assertThat(index.rootIds("other", null, 2).block(Duration.ofSeconds(10)).ids())
                .isEmpty();
    }

    @Test
    @DisplayName("GIVEN an in-memory index WHEN a removed root's late re-enrich lands SHOULD reject it until a newer"
            + " upsert revives it")
    void GIVEN_inMemoryTombstone_WHEN_lateReenrich_SHOULD_rejectUntilRevived() {
        EntityRef ref = EntityRef.custom("customer", "c1");
        index.replaceAll("fp", List.of(DependencyIndex.Replace.of("o1", 3L, Set.of(ref), true)))
                .block(Duration.ofSeconds(10));
        assertThat(index.remove("fp", "o1", 5L).block(Duration.ofSeconds(10))).isTrue();

        assertThat(index.replaceAll("fp", List.of(DependencyIndex.Replace.of("o1", null, Set.of(ref), false)))
                        .block(Duration.ofSeconds(10)))
                .containsExactly(false);
        assertThat(index.replaceAll("fp", List.of(DependencyIndex.Replace.of("o1", 4L, Set.of(ref), true)))
                        .block(Duration.ofSeconds(10)))
                .containsExactly(false);
        assertThat(index.remove("fp", "o1", 4L).block(Duration.ofSeconds(10))).isFalse();
        assertThat(index.replaceAll("fp", List.of(DependencyIndex.Replace.of("o1", 6L, Set.of(ref), true)))
                        .block(Duration.ofSeconds(10)))
                .containsExactly(true);
        assertThat(index.rootIds("fp", null, 10).block(Duration.ofSeconds(10)).ids())
                .containsExactly("o1");
    }

    @Test
    @DisplayName("GIVEN a root stored at v2 WHEN v1 arrives late SHOULD keep v2 in the root store, and a later"
            + " dependency change SHOULD re-enrich from v2")
    void GIVEN_rootAtV2_WHEN_v1ArrivesLate_SHOULD_keepV2() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        InMemoryRootStore store = new InMemoryRootStore();
        EnrichmentView view = EnrichmentView.builder(enricher(), plan())
                .rootStore(store)
                .roots(roots.asFlux())
                .changes(EntityRef.Kind.CUSTOM, "customer", customerChanges.asFlux())
                .index(index)
                .versionField("Order", "version")
                .coalesce(COALESCE)
                .partitions(1)
                .meterRegistry(meters)
                .build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> roots.tryEmitNext(Map.of("id", "o1", "customerId", "c1", "title", "Two", "version", 2)))
                .thenAwait(COALESCE)
                .assertNext(e -> assertThat(e.version()).isEqualTo(2L))
                .then(() -> roots.tryEmitNext(Map.of("id", "o1", "customerId", "c1", "title", "One", "version", 1)))
                .thenAwait(COALESCE)
                .then(() -> {
                    assertThat(store.get(List.of("o1"))
                                    .block(Duration.ofSeconds(10))
                                    .get("o1"))
                            .containsEntry("title", "Two");
                    assertThat(count(meters, "stale")).isEqualTo(1.0);
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1")));
                })
                .thenAwait(PROPAGATE)
                .assertNext(e -> {
                    assertThat(e.item()).containsEntry("title", "Two");
                    assertThat(e.version()).isEqualTo(2L);
                })
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN an indexed root its loader no longer finds WHEN a dependency change refetches it SHOULD emit"
            + " it as deleted and remove it from the index")
    void GIVEN_rootGoneFromLoader_WHEN_refetched_SHOULD_emitDeleted() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        EnrichmentView view = view(plan()).partitions(1).meterRegistry(meters).build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1), order("o2", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(2)
                .then(() -> {
                    orders.remove("o1");
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1")));
                })
                .thenAwait(PROPAGATE)
                .assertNext(e -> {
                    assertThat(e.rootId()).isEqualTo("o1");
                    assertThat(e.deleted()).isTrue();
                    assertThat(e.version()).isNull();
                })
                .assertNext(e -> {
                    assertThat(e.rootId()).isEqualTo("o2");
                    assertThat(e.ok()).isTrue();
                })
                .then(() -> {
                    assertThat(index.rootIds(view.fingerprint(), null, 10)
                                    .block(Duration.ofSeconds(10))
                                    .ids())
                            .containsExactly("o2");
                    assertThat(count(meters, "missing.roots")).isEqualTo(1.0);
                })
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    /** A customer loader that fails with {@code status} while {@code down} says so. */
    private BatchLoader flakyCustomers(java.util.function.BooleanSupplier down, io.grpc.Status status) {
        BatchLoader healthy = loader(customers, customerCalls);
        return (keys, md) -> {
            if (down.getAsBoolean()) {
                customerCalls.add(List.copyOf(keys));
                return Mono.error(status.asRuntimeException());
            }
            return healthy.loadMapped(keys, md);
        };
    }

    @Test
    @DisplayName("GIVEN a customer backend down for two attempts WHEN a root is enriched SHOULD retry and emit the"
            + " complete document, never a partial one")
    void GIVEN_backendDownTwice_WHEN_enriched_SHOULD_retryToTheCompleteDocument() {
        java.util.concurrent.atomic.AtomicInteger outages = new java.util.concurrent.atomic.AtomicInteger(2);
        EnrichmentPlan plan = plan(
                flakyCustomers(() -> outages.getAndDecrement() > 0, io.grpc.Status.UNAVAILABLE),
                "id",
                "title",
                "version");
        EnrichmentView view =
                view(plan).retry(3, Duration.ofMillis(100)).partitions(1).build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1)))
                .thenAwait(COALESCE)
                .thenAwait(Duration.ofSeconds(2))
                .assertNext(e -> {
                    assertThat(e.ok()).isTrue();
                    assertThat(e.failures()).isEmpty();
                    assertThat(customerName(e)).isEqualTo("Ada");
                    assertThat(regionName(e)).isEqualTo("North");
                })
                .then(() -> assertThat(customerCalls).hasSize(3))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN an indexed root WHEN its customer backend stays down past the retries SHOULD emit it as failed"
            + " and leave its index entry as it was")
    void GIVEN_persistentOutage_WHEN_retriesRunOut_SHOULD_emitFailedAndKeepTheIndex() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        AtomicBoolean down = new AtomicBoolean();
        EnrichmentPlan plan = plan(flakyCustomers(down::get, io.grpc.Status.UNAVAILABLE), "id", "title", "version");
        EnrichmentView view = view(plan)
                .retry(2, Duration.ofMillis(100))
                .partitions(1)
                .meterRegistry(meters)
                .build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1)))
                .thenAwait(COALESCE)
                .assertNext(e -> assertThat(customerName(e)).isEqualTo("Ada"))
                .then(() -> {
                    down.set(true);
                    customerCalls.clear();
                    emitRoots(order("o1", "c2", 2));
                })
                .thenAwait(COALESCE)
                .thenAwait(Duration.ofSeconds(2))
                .assertNext(e -> {
                    assertThat(e.rootId()).isEqualTo("o1");
                    assertThat(e.failed()).isTrue();
                    assertThat(e.failures()).isNotEmpty();
                    assertThat(e.failures().getFirst().getCause()).isInstanceOf(io.grpc.StatusRuntimeException.class);
                })
                .then(() -> {
                    assertThat(customerCalls).hasSize(3);
                    String fp = view.fingerprint();
                    assertThat(index.dependents(fp, EntityRef.custom("customer", "c1"), null, 10)
                                    .block(Duration.ofSeconds(10))
                                    .ids())
                            .containsExactly("o1");
                    assertThat(index.dependents(fp, EntityRef.custom("customer", "c2"), null, 10)
                                    .block(Duration.ofSeconds(10))
                                    .ids())
                            .isEmpty();
                    assertThat(count(meters, "failed.roots")).isEqualTo(1.0);
                })
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN a customer backend answering NOT_FOUND WHEN a root is enriched SHOULD emit it at once, with"
            + " the failure attached")
    void GIVEN_permanentFailure_WHEN_enriched_SHOULD_emitWithFailures() {
        EnrichmentPlan plan = plan(flakyCustomers(() -> true, io.grpc.Status.NOT_FOUND), "id", "title", "version");
        EnrichmentView view =
                view(plan).retry(3, Duration.ofMillis(100)).partitions(1).build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1)))
                .thenAwait(COALESCE)
                .assertNext(e -> {
                    assertThat(e.failed()).isFalse();
                    assertThat(e.item()).containsEntry("title", "Order o1");
                    assertThat(e.failures())
                            .singleElement()
                            .satisfies(f -> assertThat(f.path()).contains("customer"));
                })
                .then(() -> assertThat(customerCalls).hasSize(1))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    /** The shared in-memory index, whose dependents pages fail for {@code ref} while {@code failing} says so. */
    private DependencyIndex flakyDependents(EntityRef ref, java.util.function.BooleanSupplier failing) {
        return new DependencyIndex() {
            @Override
            public Mono<List<Boolean>> replaceAll(String fingerprint, List<Replace> replaces) {
                return index.replaceAll(fingerprint, replaces);
            }

            @Override
            public Mono<Boolean> remove(String fingerprint, String rootId, Long version) {
                return index.remove(fingerprint, rootId, version);
            }

            @Override
            public Mono<Long> dependentCount(String fingerprint, EntityRef r) {
                return index.dependentCount(fingerprint, r);
            }

            @Override
            public Mono<Page> dependents(String fingerprint, EntityRef r, String cursor, int limit) {
                if (r.equals(ref) && failing.getAsBoolean()) {
                    return Mono.error(new java.io.UncheckedIOException(new java.io.IOException("index down")));
                }
                return index.dependents(fingerprint, r, cursor, limit);
            }

            @Override
            public Mono<Page> rootIds(String fingerprint, String cursor, int limit) {
                return index.rootIds(fingerprint, cursor, limit);
            }

            @Override
            public Mono<Void> drop(String fingerprint) {
                return index.drop(fingerprint);
            }

            @Override
            public Mono<List<String>> registerFingerprint(String viewName, String fingerprint) {
                return index.registerFingerprint(viewName, fingerprint);
            }

            @Override
            public Mono<Void> retireFingerprint(String viewName, String fingerprint) {
                return index.retireFingerprint(viewName, fingerprint);
            }
        };
    }

    @Test
    @DisplayName("GIVEN more dependents than one page WHEN the entity changes SHOULD page through them and re-enrich"
            + " every root once")
    void GIVEN_dependentsOverManyPages_WHEN_propagated_SHOULD_pageThroughThem() {
        EnrichmentView view = view(plan()).pageSize(2).partitions(1).build();
        List<Enriched> out = new ArrayList<>();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(
                        order("o1", "c1", 1), order("o2", "c1", 1), order("o3", "c1", 1), order("o4", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(4)
                .then(() -> customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1"))))
                .thenAwait(PROPAGATE.multipliedBy(2))
                .recordWith(() -> out)
                .expectNextCount(4)
                .expectNoEvent(PROPAGATE)
                .then(() ->
                        assertThat(out).extracting(Enriched::rootId).containsExactlyInAnyOrder("o1", "o2", "o3", "o4"))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN two changed entities feeding the same roots WHEN propagated in one batch SHOULD re-enrich each"
            + " root once")
    void GIVEN_entitiesSharingRoots_WHEN_propagated_SHOULD_dedupeWithinThePageWindow() {
        EnrichmentView view = view(plan()).partitions(1).build();
        List<Enriched> out = new ArrayList<>();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1), order("o2", "c1", 1), order("o3", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(3)
                .then(() -> {
                    clearCalls();
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1")));
                    regionChanges.tryEmitNext(Change.upsert("r1", regions.get("r1")));
                })
                .thenAwait(PROPAGATE)
                .recordWith(() -> out)
                .expectNextCount(3)
                .expectNoEvent(PROPAGATE)
                .then(() -> {
                    assertThat(out).extracting(Enriched::rootId).containsExactlyInAnyOrder("o1", "o2", "o3");
                    assertThat(orderCalls).hasSize(1);
                })
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN an index whose dependents read fails twice WHEN a change propagates SHOULD retry the page and"
            + " re-enrich the roots")
    void GIVEN_dependentsReadFailsTwice_WHEN_propagated_SHOULD_retryThePage() {
        java.util.concurrent.atomic.AtomicInteger failures = new java.util.concurrent.atomic.AtomicInteger(2);
        EnrichmentView view = view(plan())
                .index(flakyDependents(EntityRef.custom("customer", "c1"), () -> failures.getAndDecrement() > 0))
                .retry(3, Duration.ofMillis(100))
                .partitions(1)
                .build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(1)
                .then(() -> customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1"))))
                .thenAwait(PROPAGATE.plusSeconds(2))
                .assertNext(e -> assertThat(e.rootId()).isEqualTo("o1"))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("GIVEN an index whose dependents read keeps failing for one entity WHEN a batch of changes propagates"
            + " SHOULD count the failed propagation and still re-enrich the other entity's roots")
    void GIVEN_dependentsReadKeepsFailing_WHEN_propagated_SHOULD_countAndGoOn() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        EnrichmentView view = view(plan())
                .index(flakyDependents(EntityRef.custom("customer", "c1"), () -> true))
                .retry(1, Duration.ofMillis(100))
                .partitions(1)
                .meterRegistry(meters)
                .build();
        StepVerifier.withVirtualTime(() -> view.output())
                .then(() -> emitRoots(order("o1", "c1", 1), order("o2", "c2", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(2)
                .then(() -> {
                    customerChanges.tryEmitNext(Change.upsert("c1", customers.get("c1")));
                    customerChanges.tryEmitNext(Change.upsert("c2", customers.get("c2")));
                })
                .thenAwait(PROPAGATE.plusSeconds(2))
                .assertNext(e -> assertThat(e.rootId()).isEqualTo("o2"))
                .then(() -> assertThat(count(meters, "failed.propagations")).isEqualTo(1.0))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
    }

    /** The old plan (named "orders") has indexed o1, o2, o3; returns its fingerprint. */
    private String indexUnderTheOldPlan() {
        EnrichmentView oldView = view(plan()).name("orders").build();
        StepVerifier.withVirtualTime(() -> oldView.output())
                .then(() -> emitRoots(order("o1", "c1", 1), order("o2", "c2", 1), order("o3", "c1", 1)))
                .thenAwait(COALESCE)
                .expectNextCount(3)
                .thenCancel()
                .verify(Duration.ofSeconds(10));
        clearCalls();
        return oldView.fingerprint();
    }

    /** A plan joining only the customer, so its fingerprint differs from {@link #plan()}. */
    private EnrichmentPlan customerOnlyPlan(BatchLoader customerLoader) {
        return EnrichmentPlan.of(ORDER)
                .include("id", "version")
                .joinWith("customer", customerLoader, "customerId", c -> c.include("name"))
                .build();
    }

    /** A view named "orders" with no root stream: it only migrates and re-enriches. */
    private EnrichmentView migratingView(EnrichmentPlan plan) {
        return EnrichmentView.builder(enricher(), plan)
                .name("orders")
                .rootLoader(loader(orders, orderCalls))
                .index(index)
                .coalesce(COALESCE)
                .partitions(1)
                .pageSize(2)
                .retry(2, Duration.ofMillis(100))
                .build();
    }

    @Test
    @DisplayName("GIVEN a plan migration stopped after its first page WHEN the view starts again SHOULD keep the old"
            + " index until the resumed migration re-enriched every root, then drop and retire it")
    void GIVEN_migrationStoppedMidway_WHEN_restarted_SHOULD_resumeAndOnlyThenDropTheOldIndex() {
        String oldFp = indexUnderTheOldPlan();
        EnrichmentView first = migratingView(customerOnlyPlan(loader(customers, customerCalls)));
        String newFp = first.fingerprint();

        StepVerifier.withVirtualTime(() -> first.output())
                .expectNextCount(2)
                .thenCancel()
                .verify(Duration.ofSeconds(10));

        assertThat(orderCalls).containsExactly(List.of("o1", "o2"));
        assertThat(index.rootIds(oldFp, null, 10).block(Duration.ofSeconds(10)).ids())
                .containsExactly("o1", "o2", "o3");
        assertThat(index.registerFingerprint("orders", newFp).block(Duration.ofSeconds(10)))
                .containsExactly(oldFp);

        clearCalls();
        EnrichmentView restarted = migratingView(customerOnlyPlan(loader(customers, customerCalls)));
        List<Enriched> out = new ArrayList<>();
        StepVerifier.withVirtualTime(() -> restarted.output())
                .thenAwait(Duration.ofSeconds(10))
                .recordWith(() -> out)
                .expectNextCount(3)
                .thenAwait(Duration.ofSeconds(10))
                .thenCancel()
                .verify(Duration.ofSeconds(10));

        assertThat(out).extracting(Enriched::rootId).containsExactly("o1", "o2", "o3");
        assertThat(index.rootIds(oldFp, null, 10).block(Duration.ofSeconds(10)).ids())
                .isEmpty();
        assertThat(index.rootIds(newFp, null, 10).block(Duration.ofSeconds(10)).ids())
                .containsExactly("o1", "o2", "o3");
        assertThat(index.registerFingerprint("orders", newFp).block(Duration.ofSeconds(10)))
                .isEmpty();
    }

    @Test
    @DisplayName("GIVEN roots that keep failing during a plan migration WHEN it runs SHOULD keep the old index and"
            + " leave the old plan to migrate on the next start")
    void GIVEN_rootsFailingDuringMigration_WHEN_migrated_SHOULD_keepTheOldIndex() {
        String oldFp = indexUnderTheOldPlan();
        EnrichmentView view = migratingView(customerOnlyPlan(flakyCustomers(() -> true, io.grpc.Status.UNAVAILABLE)));

        List<Enriched> out = new ArrayList<>();
        StepVerifier.withVirtualTime(() -> view.output())
                .thenAwait(Duration.ofSeconds(10))
                .recordWith(() -> out)
                .expectNextCount(2)
                .thenAwait(Duration.ofSeconds(10))
                .expectNoEvent(Duration.ofSeconds(10))
                .thenCancel()
                .verify(Duration.ofSeconds(10));

        assertThat(out).allMatch(Enriched::failed);
        assertThat(index.rootIds(oldFp, null, 10).block(Duration.ofSeconds(10)).ids())
                .containsExactly("o1", "o2", "o3");
        assertThat(index.registerFingerprint("orders", view.fingerprint()).block(Duration.ofSeconds(10)))
                .containsExactly(oldFp);
    }

    @Test
    @DisplayName("GIVEN a newer plan registered and migrated WHEN an instance on the old plan restarts SHOULD not"
            + " migrate the newer plan's roots back")
    void GIVEN_newerPlanRegistered_WHEN_anOldPlanInstanceRestarts_SHOULD_notMigrateBack() {
        String oldFp = indexUnderTheOldPlan();
        EnrichmentView newView = migratingView(customerOnlyPlan(loader(customers, customerCalls)));
        StepVerifier.withVirtualTime(() -> newView.output())
                .thenAwait(Duration.ofSeconds(10))
                .expectNextCount(3)
                .thenAwait(Duration.ofSeconds(10))
                .thenCancel()
                .verify(Duration.ofSeconds(10));
        clearCalls();

        EnrichmentView oldAgain = migratingView(plan());
        assertThat(oldAgain.fingerprint()).isEqualTo(oldFp);
        StepVerifier.withVirtualTime(() -> oldAgain.output())
                .expectSubscription()
                .expectNoEvent(Duration.ofSeconds(10))
                .thenCancel()
                .verify(Duration.ofSeconds(10));

        assertThat(orderCalls).isEmpty();
        assertThat(index.rootIds(newView.fingerprint(), null, 10)
                        .block(Duration.ofSeconds(10))
                        .ids())
                .containsExactly("o1", "o2", "o3");
        assertThat(index.rootIds(oldFp, null, 10).block(Duration.ofSeconds(10)).ids())
                .isEmpty();
        assertThat(index.registerFingerprint("orders", oldFp).block(Duration.ofSeconds(10)))
                .isEmpty();
    }
}
