package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import reactor.core.publisher.Mono;

/** A {@link RootStore} in this JVM's heap: for tests and a single instance. */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public final class InMemoryRootStore implements RootStore {

    private record Stored(Map<String, Object> root, Long version) {}

    private final Map<String, Stored> roots = new ConcurrentHashMap<>();

    @Override
    public Mono<Boolean> put(String rootId, Map<String, Object> root, Long version) {
        return Mono.fromSupplier(() -> {
            Map<String, Object> copy = Map.copyOf(root);
            boolean[] applied = {false};
            roots.compute(rootId, (id, stored) -> {
                if (stored != null && !DependencyIndex.notOlder(version, stored.version())) return stored;
                applied[0] = true;
                return new Stored(copy, version != null ? version : stored == null ? null : stored.version());
            });
            return applied[0];
        });
    }

    @Override
    public Mono<Map<String, Map<String, Object>>> get(List<String> rootIds) {
        return Mono.fromSupplier(() -> {
            Map<String, Map<String, Object>> found = new LinkedHashMap<>();
            for (String id : rootIds) {
                Stored stored = roots.get(id);
                if (stored != null) found.put(id, stored.root());
            }
            return found;
        });
    }

    @Override
    public Mono<Void> remove(String rootId) {
        return Mono.fromRunnable(() -> roots.remove(rootId));
    }
}
