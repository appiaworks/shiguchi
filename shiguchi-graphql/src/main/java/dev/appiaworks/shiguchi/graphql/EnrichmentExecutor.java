package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Message;
import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.shiguchi.graphql.EnrichmentPlan.Join;
import io.grpc.Metadata;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Runs an {@link EnrichmentPlan} over a batch, level by level: for each join, the keys of every item
 * at that level are collected and deduped, loaded in one (chunked) call, projected by the join's own
 * plan, which recurses into the next level once for all the loaded entities, and attached back.
 * Each loaded entity carries the root indexes it belongs to, so a failure at any depth lands on
 * exactly the input items it touches.
 */
final class EnrichmentExecutor {

    /** Where the entities come from: the pipeline, or a test double. */
    interface Loaders {

        Mono<BatchOutcome> byId(String type, List<String> keys, Metadata metadata, int chunkSize);

        Mono<GroupedOutcome> grouped(String name, List<String> keys, Metadata metadata, int chunkSize);

        /** Chunks of a custom loader's load running at once. */
        default int concurrency() {
            return 4;
        }

        static Loaders of(BatchLoaderPipeline pipeline) {
            return new Loaders() {
                @Override
                public Mono<BatchOutcome> byId(String type, List<String> keys, Metadata md, int chunkSize) {
                    return pipeline.loadOutcome(type, keys, md, chunkSize);
                }

                @Override
                public Mono<GroupedOutcome> grouped(String name, List<String> keys, Metadata md, int chunkSize) {
                    return pipeline.loadGrouped(name, keys, md, chunkSize);
                }

                @Override
                public int concurrency() {
                    return Math.max(1, pipeline.maxConcurrentBatches());
                }
            };
        }
    }

    private final Loaders loaders;

    EnrichmentExecutor(Loaders loaders) {
        this.loaders = loaders;
    }

    Mono<EnrichResult> enrich(EnrichmentPlan plan, List<?> batch, Metadata metadata) {
        return Mono.defer(() -> {
            Metadata md = metadata == null ? new Metadata() : metadata;
            List<Map<String, Object>> raw = new ArrayList<>(batch.size());
            List<IntBag> owners = new ArrayList<>(batch.size());
            for (int i = 0; i < batch.size(); i++) {
                raw.add(toMap(plan, batch.get(i), i));
                owners.add(IntBag.of(i));
            }
            Failures failures = new Failures(plan.tracksDependencies());
            return level(plan, plan, raw, owners, plan.typeName(), md, failures)
                    .map(items -> new EnrichResult(freezeAll(items), failures.frozen(), failures.dependencies()));
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toMap(EnrichmentPlan plan, Object item, int index) {
        if (item instanceof Message message) {
            if (plan.type() != null
                    && !message.getDescriptorForType()
                            .getFullName()
                            .equals(plan.type().getFullName())) {
                throw new IllegalArgumentException("Item " + index + " is a "
                        + message.getDescriptorForType().getFullName() + ", the plan enriches "
                        + plan.type().getFullName());
            }
            return ProtoJson.defaults().toMap(message);
        }
        if (item instanceof Map<?, ?> map) return (Map<String, Object>) map;
        throw new IllegalArgumentException("Item " + index + " is neither a protobuf Message nor a Map: "
                + (item == null ? "null" : item.getClass().getName()));
    }

    /**
     * The failures, and the dependencies when tracked, by root index; synchronized, joins of one level
     * complete on several threads.
     */
    static final class Failures {
        private final Map<Integer, List<EnrichmentException>> byIndex = new HashMap<>();
        private final Map<Integer, Set<EntityRef>> deps;

        Failures(boolean trackDependencies) {
            this.deps = trackDependencies ? new HashMap<>() : null;
        }

        boolean tracking() {
            return deps != null;
        }

        synchronized void depend(IntBag owners, EntityRef ref) {
            for (int k = 0; k < owners.n; k++) {
                deps.computeIfAbsent(owners.a[k], x -> new LinkedHashSet<>()).add(ref);
            }
        }

        synchronized Map<Integer, Set<EntityRef>> dependencies() {
            if (deps == null) return Map.of();
            TreeMap<Integer, Set<EntityRef>> sorted = new TreeMap<>();
            deps.forEach((i, set) -> sorted.put(i, Collections.unmodifiableSet(set)));
            return Collections.unmodifiableSortedMap(sorted);
        }

        synchronized void add(IntBag owners, EnrichmentException e) {
            for (int k = 0; k < owners.n; k++) {
                // an item reaching one key twice (two of its products, one vendor) gets its failure once
                List<EnrichmentException> list = byIndex.computeIfAbsent(owners.a[k], x -> new ArrayList<>(1));
                if (!list.contains(e)) list.add(e);
            }
        }

        synchronized Map<Integer, List<EnrichmentException>> frozen() {
            TreeMap<Integer, List<EnrichmentException>> sorted = new TreeMap<>();
            byIndex.forEach((i, list) -> sorted.put(i, List.copyOf(list)));
            return Collections.unmodifiableSortedMap(sorted);
        }
    }

    private Mono<List<Map<String, Object>>> level(
            EnrichmentPlan root,
            EnrichmentPlan node,
            List<Map<String, Object>> raw,
            List<IntBag> owners,
            String path,
            Metadata md,
            Failures failures) {
        if (node.joins().isEmpty() || raw.isEmpty()) return Mono.just(project(node, raw, List.of()));
        return Flux.fromIterable(node.joins())
                .flatMapSequential(j -> join(root, j, raw, owners, path + "." + j.name(), md, failures))
                .collectList()
                .map(results -> project(node, raw, results));
    }

    private static List<Map<String, Object>> project(
            EnrichmentPlan node, List<Map<String, Object>> raw, List<JoinResult> joins) {
        List<Map<String, Object>> out = new ArrayList<>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            Map<String, Object> src = raw.get(i);
            Map<String, Object> m;
            if (node.includes() == null) {
                m = new OwnedMap(src);
            } else {
                m = new OwnedMap((node.includes().size() + joins.size()) * 4 / 3 + 1);
                for (String f : node.includes()) m.put(f, src.get(f));
            }
            for (JoinResult j : joins) m.put(j.join.name(), j.valueFor(i));
            out.add(m);
        }
        return out;
    }

    /** One join at one level: the key of each entity, the projected value of each key, the failed keys. */
    static final class JoinResult {
        final Join join;
        final Object[] keys; // String, List<String> (id list) or null, per entity
        final Map<String, Object> values = new HashMap<>(); // key -> projected entity, or list for one-to-many
        final Set<String> failed = new HashSet<>();

        JoinResult(Join join, Object[] keys) {
            this.join = join;
            this.keys = keys;
        }

        /** As the GraphQL fetcher resolves it: failed = null, no key or nothing found = null ([] for lists). */
        Object valueFor(int i) {
            Object k = keys[i];
            if (k == null) return join.many() || join.idList() ? List.of() : null;
            if (k instanceof List<?> ids) {
                List<Object> list = new OwnedList(ids.size());
                for (Object id : ids) {
                    if (failed.contains(id)) return null;
                    Object v = values.get(id);
                    if (v != null) list.add(v);
                }
                return list;
            }
            if (failed.contains(k)) return null;
            Object v = values.get(k);
            return v != null ? v : (join.many() ? List.of() : null);
        }
    }

    private Mono<JoinResult> join(
            EnrichmentPlan root,
            Join j,
            List<Map<String, Object>> raw,
            List<IntBag> owners,
            String path,
            Metadata md,
            Failures failures) {
        Object[] keys = new Object[raw.size()];
        Map<String, IntBag> keyOwners = new LinkedHashMap<>();
        for (int i = 0; i < raw.size(); i++) {
            Object v = raw.get(i).get(j.keyField());
            if (j.idList() && v instanceof List<?> list) {
                List<String> ids = new ArrayList<>(list.size());
                for (Object id : list) {
                    if (usable(id)) ids.add(GrpcRelationshipDataFetcher.keyString(id, j.keyType()));
                }
                keys[i] = ids;
                for (String id : ids) owner(keyOwners, id, owners.get(i));
            } else if (!j.idList() && usable(v)) {
                String k = GrpcRelationshipDataFetcher.keyString(v, j.keyType());
                keys[i] = k;
                owner(keyOwners, k, owners.get(i));
            } else if (j.idList()) {
                // an absent id list is an empty one, never a missing key
                keys[i] = null;
            } else if (v == null || isBlank(v)) {
                if (root.onMissingKey() == EnrichmentPlan.MissingKey.FAIL) {
                    failures.add(
                            owners.get(i),
                            new EnrichmentException(path, null, "Missing key " + j.keyField() + " for " + path, null));
                }
            }
        }
        JoinResult result = new JoinResult(j, keys);
        if (keyOwners.isEmpty()) return Mono.just(result);
        if (failures.tracking()) {
            keyOwners.forEach((key, o) -> failures.depend(o, ref(j, key)));
        }
        List<String> distinct = new ArrayList<>(keyOwners.keySet());
        int size = root.maxBatch();
        if (j.many()) {
            return loaders.grouped(j.loaderName(), distinct, md, size)
                    .flatMap(o -> attach(root, j, result, o.groups(), o.failures(), keyOwners, path, md, failures));
        }
        Mono<BatchOutcome> load;
        if (j.custom() != null) {
            Function<List<String>, Mono<BatchOutcome>> call = chunk -> BatchOutcome.of(j.custom(), chunk, md);
            load = BatchLoaderPipeline.chunkedOutcome(distinct, size, loaders.concurrency(), call);
        } else {
            load = loaders.byId(j.loaderName(), distinct, md, size);
        }
        return load.flatMap(o -> attach(root, j, result, o.entities(), o.failures(), keyOwners, path, md, failures));
    }

    /** What a key of {@code j} is tracked as: a joinWith key, a one-to-many group, or an entity by id. */
    private static EntityRef ref(Join j, String key) {
        if (j.custom() != null) return EntityRef.custom(j.name(), key);
        if (j.many()) return EntityRef.group(j.loaderName(), key);
        return EntityRef.entity(j.loaderName(), key);
    }

    private static boolean usable(Object v) {
        return v != null && !isBlank(v);
    }

    private static boolean isBlank(Object v) {
        return GrpcRelationshipDataFetcher.blank(v);
    }

    private static void owner(Map<String, IntBag> keyOwners, String key, IntBag o) {
        keyOwners.computeIfAbsent(key, k -> new IntBag()).addFrom(o);
    }

    /** Records the failures, then projects (and enriches further) the loaded entities once per key. */
    @SuppressWarnings("unchecked")
    private Mono<JoinResult> attach(
            EnrichmentPlan root,
            Join j,
            JoinResult result,
            Map<String, ?> values,
            Map<String, Throwable> failed,
            Map<String, IntBag> keyOwners,
            String path,
            Metadata md,
            Failures failures) {
        for (Map.Entry<String, Throwable> f : failed.entrySet()) {
            result.failed.add(f.getKey());
            IntBag o = keyOwners.get(f.getKey());
            if (o != null) {
                Throwable cause = f.getValue();
                failures.add(
                        o,
                        new EnrichmentException(
                                path,
                                f.getKey(),
                                "Loading " + path + " failed for key " + f.getKey() + ": " + cause,
                                cause));
            }
        }
        // the loaded entities, flattened; each one owned by the root items of its key
        List<Map<String, Object>> children = new ArrayList<>();
        List<IntBag> childOwners = new ArrayList<>();
        List<String> childKey = new ArrayList<>();
        for (Map.Entry<String, ?> e : values.entrySet()) {
            IntBag o = keyOwners.get(e.getKey());
            if (o == null || result.failed.contains(e.getKey())) continue;
            if (j.many()) {
                for (Map<String, Object> c : (List<Map<String, Object>>) e.getValue()) {
                    Object childId = j.childKey() == null ? null : c.get(j.childKey());
                    if (failures.tracking() && j.child().type() != null && usable(childId)) {
                        String id = GrpcRelationshipDataFetcher.keyString(childId, j.childKeyType());
                        failures.depend(o, EntityRef.entity(j.child().typeName(), id));
                    }
                    children.add(c);
                    childOwners.add(o);
                    childKey.add(e.getKey());
                }
                result.values.put(e.getKey(), new OwnedList(((List<?>) e.getValue()).size()));
            } else if (e.getValue() != null) {
                children.add((Map<String, Object>) e.getValue());
                childOwners.add(o);
                childKey.add(e.getKey());
            }
        }
        return level(root, j.child(), children, childOwners, path, md, failures).map(projected -> {
            for (int i = 0; i < projected.size(); i++) {
                if (j.many()) ((List<Object>) result.values.get(childKey.get(i))).add(projected.get(i));
                else result.values.put(childKey.get(i), projected.get(i));
            }
            return result;
        });
    }

    /**
     * A map this executor created and nobody else holds: {@link #freeze} wraps it instead of copying it.
     * Never hand one to a loader or a caller unwrapped.
     */
    private static final class OwnedMap extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;

        OwnedMap(int capacity) {
            super(capacity);
        }

        OwnedMap(Map<String, Object> source) {
            super(source);
        }
    }

    /** The list counterpart of {@link OwnedMap}. */
    private static final class OwnedList extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;

        OwnedList(int capacity) {
            super(capacity);
        }
    }

    /**
     * Immutable all the way down; a value shared by several items stays one shared instance. The
     * executor's own containers are frozen in place, anything a caller or loader supplied is copied.
     */
    private static List<Map<String, Object>> freezeAll(List<Map<String, Object>> items) {
        Map<Object, Object> done = new IdentityHashMap<>();
        List<Map<String, Object>> out = new ArrayList<>(items.size());
        for (Map<String, Object> item : items) {
            @SuppressWarnings("unchecked")
            Map<String, Object> frozen = (Map<String, Object>) freeze(item, done);
            out.add(frozen);
        }
        return Collections.unmodifiableList(out);
    }

    private static Object freeze(Object v, Map<Object, Object> done) {
        if (!(v instanceof Map<?, ?>) && !(v instanceof List<?>)) return v;
        Object seen = done.get(v);
        if (seen != null) return seen;
        Object frozen;
        if (v instanceof OwnedMap owned) {
            for (Map.Entry<String, Object> e : owned.entrySet()) e.setValue(freeze(e.getValue(), done));
            frozen = Collections.unmodifiableMap(owned);
        } else if (v instanceof OwnedList owned) {
            owned.replaceAll(o -> freeze(o, done));
            frozen = Collections.unmodifiableList(owned);
        } else if (v instanceof Map<?, ?> m) {
            Map<String, Object> c = new LinkedHashMap<>(m.size() * 4 / 3 + 1);
            for (Map.Entry<?, ?> e : m.entrySet()) c.put((String) e.getKey(), freeze(e.getValue(), done));
            frozen = Collections.unmodifiableMap(c);
        } else {
            List<?> l = (List<?>) v;
            List<Object> c = new ArrayList<>(l.size());
            for (Object o : l) c.add(freeze(o, done));
            frozen = Collections.unmodifiableList(c);
        }
        done.put(v, frozen);
        return frozen;
    }

    /** The root item indexes an entity belongs to. */
    static final class IntBag {
        int[] a = new int[1];
        int n;
        private IntBag last;
        private Set<IntBag> sources; // identity set, only once a second source arrives

        static IntBag of(int i) {
            IntBag b = new IntBag();
            b.a[0] = i;
            b.n = 1;
            return b;
        }

        /**
         * Adds {@code o}'s indexes unless this exact bag was added before: every child of one key
         * shares its key's bag, and two of them may hold the same grandchild key.
         */
        void addFrom(IntBag o) {
            if (o == last) return;
            if (sources == null && last != null) {
                sources = Collections.newSetFromMap(new IdentityHashMap<>());
                sources.add(last);
            }
            if (sources != null && !sources.add(o)) return;
            last = o;
            if (n + o.n > a.length) a = Arrays.copyOf(a, Math.max(a.length * 2, n + o.n));
            System.arraycopy(o.a, 0, a, n, o.n);
            n += o.n;
        }
    }
}
