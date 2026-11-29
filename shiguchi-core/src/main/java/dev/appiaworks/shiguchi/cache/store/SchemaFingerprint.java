package dev.appiaworks.shiguchi.cache.store;

import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.FileDescriptor;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * A hash of what a cached rendering depends on: every descriptor the gateway serves, with their
 * imports, and the rendering configuration: each service's JSON print options and the parts of its
 * configuration that shape a response ({@link #shapeOf}: relationships, loaders, field overrides,
 * method selection, cache rules and their visibility, ...). Part of every SPRING storage key, so a
 * schema or configuration change starts the cache cold instead of serving entries of the old shape.
 * Comments ({@code source_code_info}) are left out, so editing one changes nothing; so are addresses,
 * credentials and resilience settings, which change no response.
 *
 * <p>An instance memoises the value on the identity of a registry snapshot: it is recomputed only
 * when the snapshot object changes.
 */
public final class SchemaFingerprint {

    private record Memo(Object snapshot, String value) {}

    /** The {@link ServiceDefinition} properties a cached response's shape depends on. */
    static final List<String> SHAPE_PROPERTIES = List.of(
            "mode",
            "includeMethods",
            "excludeMethods",
            "exposeTags",
            "graphqlEnabled",
            "restEnabled",
            "forwardResponseHeaders",
            "graphqlTypePrefix",
            "upstreamContent",
            "pathPrefix",
            "autoMapping",
            "jsonPrint",
            "cache",
            "fieldOverrides",
            "relationships",
            "batchKeys",
            "loaders",
            "restBatchLoaders");

    private static final Pattern SECRET = Pattern.compile("(?i).*(secret|password|token|credential|apikey).*");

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
                                .append(',')
                                .append(shapeOf(ctx.getConfig()))
                                .append(';');
                    }
                    return rendering.toString();
                });
    }

    /**
     * A canonical text of the parts of {@code service} a response's shape depends on
     * ({@link #SHAPE_PROPERTIES}): equal for equal configurations however they were built (maps in key
     * order, objects field by field in name order), and free of credentials.
     */
    public static String shapeOf(ServiceDefinition service) {
        StringBuilder out = new StringBuilder("{");
        for (String property : SHAPE_PROPERTIES) {
            out.append(property).append('=');
            write(out, read(service, field(ServiceDefinition.class, property)));
            out.append(';');
        }
        return out.append('}').toString();
    }

    private static void write(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof CharSequence text) {
            out.append('"')
                    .append(text.toString().replace("\\", "\\\\").replace("\"", "\\\""))
                    .append('"');
        } else if (value instanceof Number
                || value instanceof Boolean
                || value instanceof Enum<?>
                || value instanceof java.time.Duration) {
            out.append(value);
        } else if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            map.forEach((k, v) -> sorted.put(String.valueOf(k), v));
            out.append('{');
            sorted.forEach((k, v) -> {
                write(out, k);
                out.append(':');
                write(out, v);
                out.append(',');
            });
            out.append('}');
        } else if (value instanceof Collection<?> items) {
            out.append('[');
            for (Object item : items) {
                write(out, item);
                out.append(',');
            }
            out.append(']');
        } else if (value.getClass().getPackageName().startsWith("dev.appiaworks.shiguchi.config")) {
            TreeMap<String, Field> fields = new TreeMap<>();
            for (Class<?> c = value.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) || f.isSynthetic()) continue;
                    if (SECRET.matcher(f.getName()).matches()) continue;
                    fields.putIfAbsent(f.getName(), f);
                }
            }
            out.append(value.getClass().getSimpleName()).append('{');
            fields.forEach((name, f) -> {
                out.append(name).append('=');
                write(out, read(value, f));
                out.append(',');
            });
            out.append('}');
        } else {
            write(out, value.toString());
        }
    }

    private static Field field(Class<?> type, String name) {
        try {
            return type.getDeclaredField(name);
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException("ServiceDefinition has no property " + name, e);
        }
    }

    private static Object read(Object target, Field field) {
        try {
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "?";
        }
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
