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

    private final Map<String, Map<String, Object>> roots = new ConcurrentHashMap<>();

    @Override
    public Mono<Void> put(String rootId, Map<String, Object> root) {
        return Mono.fromRunnable(() -> roots.put(rootId, Map.copyOf(root)));
    }

    @Override
    public Mono<Map<String, Map<String, Object>>> get(List<String> rootIds) {
        return Mono.fromSupplier(() -> {
            Map<String, Map<String, Object>> found = new LinkedHashMap<>();
            for (String id : rootIds) {
                Map<String, Object> root = roots.get(id);
                if (root != null) found.put(id, root);
            }
            return found;
        });
    }

    @Override
    public Mono<Void> remove(String rootId) {
        return Mono.fromRunnable(() -> roots.remove(rootId));
    }
}
