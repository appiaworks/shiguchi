package dev.appiaworks.shiguchi.rest;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import dev.appiaworks.protobuf.extras.serde.ProtoWkt;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Checks that what a caller sent has the shape its fields need, before the request map is turned
 * into a message: an object for a message or a {@code map}, an array for a {@code repeated} field,
 * a name or number for an enum. Anything else used to be dropped without a word, and the backend
 * got a request without the caller's data.
 *
 * <p>Only the shape is checked here. Whether a scalar fits its field is the parser's business
 * (and {@code shiguchi.json.strict-input}'s), and an enum name the type does not declare is still
 * ignored, as documented. Well-known and scalar-mapped types (a Timestamp is a string) are skipped.
 */
final class RequestShape {

    private RequestShape() {}

    private static final Map<Descriptor, Map<String, FieldDescriptor>> INDEX = new ConcurrentHashMap<>();

    /** The first misshapen value as a message naming its field, or {@code null} when all fit. */
    static String firstMismatch(Map<?, ?> fields, Descriptor type) {
        return check(fields, type, "");
    }

    private static String check(Map<?, ?> fields, Descriptor type, String parent) {
        Map<String, FieldDescriptor> index = INDEX.computeIfAbsent(type, RequestShape::index);
        for (Map.Entry<?, ?> entry : fields.entrySet()) {
            Object value = entry.getValue();
            if (value == null || !(entry.getKey() instanceof String key)) continue;
            FieldDescriptor fd = index.get(key);
            if (fd == null) continue;
            String name = parent + fd.getJsonName();
            String problem = checkField(fd, value, name);
            if (problem != null) return problem;
        }
        return null;
    }

    private static String checkField(FieldDescriptor fd, Object value, String name) {
        if (fd.isMapField()) {
            if (!(value instanceof Map<?, ?> map)) return mismatch(name, "an object", value);
            FieldDescriptor valueFd = fd.getMessageType().findFieldByNumber(2);
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (e.getValue() == null) continue;
                String problem = checkSingular(valueFd, e.getValue(), name + "." + e.getKey());
                if (problem != null) return problem;
            }
            return null;
        }
        if (fd.isRepeated()) {
            if (!(value instanceof Collection<?> list)) return mismatch(name, "an array", value);
            int i = 0;
            for (Object element : list) {
                if (element != null) {
                    String problem = checkSingular(fd, element, name + "[" + i + "]");
                    if (problem != null) return problem;
                }
                i++;
            }
            return null;
        }
        return checkSingular(fd, value, name);
    }

    private static String checkSingular(FieldDescriptor fd, Object value, String name) {
        switch (fd.getJavaType()) {
            case MESSAGE -> {
                if (ProtoWkt.isWkt(fd.getMessageType())) return null;
                if (!(value instanceof Map<?, ?> map)) return mismatch(name, "an object", value);
                return check(map, fd.getMessageType(), name + ".");
            }
            case ENUM -> {
                if (value instanceof Map<?, ?> || value instanceof Collection<?>) {
                    return mismatch(name, "an enum name or number", value);
                }
            }
            default -> {}
        }
        return null;
    }

    private static Map<String, FieldDescriptor> index(Descriptor type) {
        Map<String, FieldDescriptor> index = new HashMap<>();
        for (FieldDescriptor fd : type.getFields()) {
            index.put(fd.getName(), fd);
            index.put(fd.getJsonName(), fd);
        }
        return index;
    }

    private static String mismatch(String name, String expected, Object value) {
        return "field '" + name + "' takes " + expected + ", not " + kind(value);
    }

    private static String kind(Object value) {
        if (value instanceof Map<?, ?>) return "an object";
        if (value instanceof Collection<?>) return "an array";
        if (value instanceof String) return "a string";
        if (value instanceof Boolean) return "a boolean";
        if (value instanceof Number) return "a number";
        return "that value";
    }
}
