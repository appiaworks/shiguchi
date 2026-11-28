package dev.appiaworks.shiguchi.cache.store;

import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.FileDescriptor;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * A hash of what a cached rendering depends on: every descriptor the gateway serves, with their
 * imports, and the rendering configuration. Part of every SPRING storage key, so a schema or
 * rendering change starts the cache cold instead of serving entries of the old shape. Comments
 * ({@code source_code_info}) are left out, so editing one changes nothing.
 *
 * <p>An instance memoises the value on the identity of a registry snapshot: it is recomputed only
 * when the snapshot object changes.
 */
public final class SchemaFingerprint {

    private record Memo(Object snapshot, String value) {}

    private volatile Memo memo;

    /**
     * The fingerprint for {@code snapshot}, computed from {@code files} and {@code rendering} only when
     * {@code snapshot} is not the one seen last.
     */
    public String get(Object snapshot, Supplier<Collection<FileDescriptor>> files, Supplier<String> rendering) {
        Memo m = memo;
        if (m != null && m.snapshot() == snapshot) return m.value();
        String value = of(files.get(), rendering.get());
        memo = new Memo(snapshot, value);
        return value;
    }

    /**
     * The fingerprint of what {@code registry} serves: every registered service's descriptors and its
     * JSON print options, recomputed only when the registry's {@link GrpcRouteRegistry#snapshot()}
     * changed.
     */
    public String get(GrpcRouteRegistry registry) {
        return get(
                registry.snapshot(),
                () -> {
                    List<FileDescriptor> files = new ArrayList<>();
                    for (ServiceEndpointContext ctx : registry.contextsInStableOrder()) {
                        files.addAll(ctx.getFileDescriptors().values());
                    }
                    return files;
                },
                () -> {
                    StringBuilder rendering = new StringBuilder();
                    for (ServiceEndpointContext ctx : registry.contextsInStableOrder()) {
                        rendering
                                .append(ctx.getConfig().getName())
                                .append('=')
                                .append(ctx.getPrintOptions())
                                .append(';');
                    }
                    return rendering.toString();
                });
    }

    /** SHA-256 (hex, first 16 bytes) over the closure of {@code files} and the rendering configuration. */
    public static String of(Collection<FileDescriptor> files, String rendering) {
        TreeMap<String, FileDescriptor> closure = new TreeMap<>();
        Deque<FileDescriptor> todo = new ArrayDeque<>(files);
        while (!todo.isEmpty()) {
            FileDescriptor file = todo.pop();
            if (closure.putIfAbsent(file.getFullName(), file) == null) todo.addAll(file.getDependencies());
        }
        MessageDigest digest = Hashing.sha256();
        for (FileDescriptor file : closure.values()) {
            FileDescriptorProto proto =
                    file.toProto().toBuilder().clearSourceCodeInfo().build();
            Hashing.update(digest, proto.toByteArray());
        }
        Hashing.update(digest, (rendering == null ? "" : rendering).getBytes(StandardCharsets.UTF_8));
        return Hashing.hex(digest.digest(), 16);
    }
}
