package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bridges the two shapes of a protobuf {@code map<K,V>} field. The GraphQL schema exposes it as a
 * list of {@code {key, value}} entry objects (GraphQL has no map type), while the proto JSON the
 * dispatchers read and write carries a JSON object. Both directions are guided by the message
 * descriptor, recurse through nested messages, lists and map values, and build copies (graphql-java's
 * argument maps may be immutable).
 */
final class ProtoMapFieldConverter {

    private static final String KEY = "key";
    private static final String VALUE = "value";

    private ProtoMapFieldConverter() {}

    /** Request side: turns each map field's entry list into a map keyed by the entry key. */
    static Object entriesToMaps(Object value, Descriptor desc) {
        if (desc == null) return value;
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) out.add(entriesToMaps(item, desc));
            return out;
        }
        if (!(value instanceof Map<?, ?> map)) return value;
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String name = String.valueOf(e.getKey());
            FieldDescriptor field = field(desc, name);
            out.put(name, field == null ? e.getValue() : entriesToMapsField(e.getValue(), field));
        }
        return out;
    }

    private static Object entriesToMapsField(Object value, FieldDescriptor field) {
        if (field.isMapField()) {
            if (!(value instanceof List<?> entries)) return value;
            FieldDescriptor valueField = field.getMessageType().findFieldByName(VALUE);
            Map<String, Object> out = new LinkedHashMap<>();
            for (Object entry : entries) {
                if (!(entry instanceof Map<?, ?> em)) continue;
                Object k = em.get(KEY);
                if (k == null) continue;
                out.put(String.valueOf(k), entriesToMapsField0(em.get(VALUE), valueField));
            }
            return out;
        }
        return entriesToMapsField0(value, field);
    }

    private static Object entriesToMapsField0(Object value, FieldDescriptor field) {
        if (field.getJavaType() != FieldDescriptor.JavaType.MESSAGE) return value;
        return entriesToMaps(value, field.getMessageType());
    }

    /** Response side: turns each map field's JSON object into a list of {@code {key, value}} entries. */
    static Object mapsToEntries(Object value, Descriptor desc) {
        if (desc == null) return value;
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) out.add(mapsToEntries(item, desc));
            return out;
        }
        if (!(value instanceof Map<?, ?> map)) return value;
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String name = String.valueOf(e.getKey());
            FieldDescriptor field = field(desc, name);
            out.put(name, field == null ? e.getValue() : mapsToEntriesField(e.getValue(), field));
        }
        return out;
    }

    private static Object mapsToEntriesField(Object value, FieldDescriptor field) {
        if (field.isMapField()) {
            if (!(value instanceof Map<?, ?> m)) return value;
            FieldDescriptor valueField = field.getMessageType().findFieldByName(VALUE);
            List<Object> out = new ArrayList<>(m.size());
            for (Map.Entry<?, ?> e : m.entrySet()) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put(KEY, e.getKey());
                entry.put(VALUE, mapsToEntriesField0(e.getValue(), valueField));
                out.add(entry);
            }
            return out;
        }
        return mapsToEntriesField0(value, field);
    }

    private static Object mapsToEntriesField0(Object value, FieldDescriptor field) {
        if (field.getJavaType() != FieldDescriptor.JavaType.MESSAGE) return value;
        return mapsToEntries(value, field.getMessageType());
    }

    private static FieldDescriptor field(Descriptor desc, String name) {
        for (FieldDescriptor f : desc.getFields()) {
            if (f.getJsonName().equals(name) || f.getName().equals(name)) return f;
        }
        return null;
    }
}
