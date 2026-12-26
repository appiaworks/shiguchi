package dev.appiaworks.protobuf.extras.serde;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.OneofDescriptor;
import dev.appiaworks.protobuf.extras.ProtoScalarCodec;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * Finds what lets a parsed request object be read two ways: one field under both its proto and its
 * JSON name, or values for two members of one oneof. It follows the descriptor, so the keys of a
 * {@code map} field, a {@code Struct} or a {@code Value} are data and are left alone. Two equal keys
 * are not visible in a parsed object; the parser has to refuse those.
 */
@ApiStatus(value = ApiStatus.Status.INTERNAL)
public final class AmbiguousJson {
    private AmbiguousJson() {}

    /** Why {@code value}, read as a {@code type} message, is ambiguous; null when it is not. */
    public static String find(Object value, Descriptor type) {
        if (!(value instanceof Map<?, ?> object) || object.isEmpty() || isFreeForm(type)) return null;
        Map<OneofDescriptor, String> chosen = null;
        for (FieldDescriptor field : type.getFields()) {
            String name = field.getName();
            String jsonName = field.getJsonName();
            boolean byJsonName = object.containsKey(jsonName);
            boolean byName = !name.equals(jsonName) && object.containsKey(name);
            if (byJsonName && byName) {
                return "'" + name + "' and '" + jsonName + "' both name the field " + field.getFullName();
            }
            if (!byJsonName && !byName) continue;
            Object child = object.get(byJsonName ? jsonName : name);
            if (child == null) continue;
            OneofDescriptor oneof = field.getRealContainingOneof();
            if (oneof != null) {
                if (chosen == null) chosen = new HashMap<>(2);
                String other = chosen.put(oneof, name);
                if (other != null) {
                    return "'" + other + "' and '" + name + "' are members of the oneof " + oneof.getFullName();
                }
            }
            if (field.getJavaType() != FieldDescriptor.JavaType.MESSAGE) continue;
            String nested = findNested(child, field);
            if (nested != null) return nested;
        }
        return null;
    }

    private static String findNested(Object value, FieldDescriptor field) {
        Collection<?> values = null;
        Descriptor type = field.getMessageType();
        if (field.isMapField() && value instanceof Map<?, ?> entries) {
            FieldDescriptor entryValue = type.findFieldByNumber(2);
            if (entryValue.getJavaType() != FieldDescriptor.JavaType.MESSAGE) return null;
            type = entryValue.getMessageType();
            values = entries.values();
        } else if (value instanceof Collection<?> items) {
            values = items;
        }
        if (values == null) return find(value, type);
        for (Object item : values) {
            String found = find(item, type);
            if (found != null) return found;
        }
        return null;
    }

    /** A message whose JSON object is not keyed by its field names. */
    private static boolean isFreeForm(Descriptor type) {
        switch (type.getFullName()) {
            case "google.protobuf.Struct", "google.protobuf.Value", "google.protobuf.ListValue" -> {
                return true;
            }
            default -> {
                ProtoScalarCodec codec = ProtoJsonMapping.codecFor(type);
                return codec != null && codec.schema().shape() == ProtoScalarCodec.JsonShape.ANY;
            }
        }
    }
}
