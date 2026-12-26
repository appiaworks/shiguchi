package dev.appiaworks.protobuf.extras.serde;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.OneofDescriptor;
import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.math.BigInteger;
import java.util.Collection;
import java.util.Map;

/**
 * What a caller may send for a scalar, so that what was sent and what the message holds are the
 * same value. An integer is an integral JSON number, or a string in plain decimal
 * ({@code 0|-?[1-9][0-9]*}), in range for its field; {@code 1.0}, {@code 1e1}, {@code "007"},
 * {@code "+7"} and {@code "-0"} are refused although proto3 JSON allows them. A caller checking the
 * request as sent, such as an authorizer, would otherwise see another value than the backend.
 * Strict input does not change this.
 *
 * <p>For the same reason a string or bytes field takes only a JSON string: a number or bool there
 * would be dropped, or respelled. And only one member of a oneof may have a value, since the message
 * keeps just one of them.
 */
@ApiStatus(value = ApiStatus.Status.INTERNAL)
public final class ExactScalars {
    private ExactScalars() {}

    private static final BigInteger UINT64_MAX = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    private static final long UINT32_MAX = 0xFFFF_FFFFL;

    /**
     * Why a value of {@code value}, read as a {@code type} message (or the scalar form of a wrapper
     * type), is refused; null when none is. Unknown keys and free-form types are left alone.
     */
    public static String find(Object value, Descriptor type) {
        if (isWrapper(type)) {
            FieldDescriptor wrapped = type.findFieldByNumber(1);
            return value == null ? null : singular(wrapped, value, type.getFullName());
        }
        if (!(value instanceof Map<?, ?> object)) {
            // A FieldMask reads any other value through its toString.
            return type.getFullName().equals("google.protobuf.FieldMask") && isNotText(value)
                    ? type.getFullName() + " takes a JSON string"
                    : null;
        }
        if (object.isEmpty()) return null;
        if (type.getFullName().equals("google.protobuf.FieldMask")
                && object.get("paths") instanceof Collection<?> paths
                && paths.stream().anyMatch(path -> path == null || isNotText(path))) {
            return type.getFullName() + ".paths takes JSON strings";
        }
        // The object form of a mapped google.type message has ordinary fields; other well-known
        // types are free-form or checked by their own parser.
        if (ProtoWkt.isWkt(type) && !type.getFullName().startsWith("google.type.")) return null;
        for (FieldDescriptor field : type.getFields()) {
            Object child = object.get(field.getJsonName());
            if (child != null) {
                String found = field(field, child);
                if (found != null) return found;
            }
            Object byName = null;
            if (!field.getName().equals(field.getJsonName())) {
                byName = object.get(field.getName());
                if (byName != null) {
                    String found = field(field, byName);
                    if (found != null) return found;
                }
            }
            if ((child != null || byName != null) && field.getRealContainingOneof() != null) {
                String found = laterMember(field, object);
                if (found != null) return found;
            }
        }
        return null;
    }

    /** Refuses a oneof of which {@code field} and a member declared after it both have a value. */
    private static String laterMember(FieldDescriptor field, Map<?, ?> object) {
        OneofDescriptor oneof = field.getRealContainingOneof();
        for (FieldDescriptor other : oneof.getFields()) {
            if (other.getIndex() <= field.getIndex()) continue;
            if (object.get(other.getJsonName()) != null || object.get(other.getName()) != null) {
                return "'" + field.getName() + "' and '" + other.getName() + "' are members of the oneof "
                        + oneof.getFullName();
            }
        }
        return null;
    }

    private static String field(FieldDescriptor field, Object value) {
        if (field.isMapField()) {
            FieldDescriptor key = field.getMessageType().findFieldByNumber(1);
            FieldDescriptor entryValue = field.getMessageType().findFieldByNumber(2);
            if (!(value instanceof Map<?, ?> entries)) {
                return isChecked(key) || isChecked(entryValue) ? refused(field, "takes a JSON object") : null;
            }
            for (Map.Entry<?, ?> e : entries.entrySet()) {
                String found = singular(key, String.valueOf(e.getKey()), field.getFullName());
                if (found != null) return found;
                if (e.getValue() == null) continue;
                found = singular(entryValue, e.getValue(), field.getFullName());
                if (found != null) return found;
            }
            return null;
        }
        if (field.isRepeated()) {
            if (!(value instanceof Collection<?> items)) {
                return isChecked(field) ? refused(field, "takes a JSON array") : null;
            }
            for (Object item : items) {
                if (item == null) continue;
                String found = singular(field, item, field.getFullName());
                if (found != null) return found;
            }
            return null;
        }
        return singular(field, value, field.getFullName());
    }

    private static String singular(FieldDescriptor field, Object value, String name) {
        switch (field.getType()) {
            case INT32, SINT32, SFIXED32, UINT32, FIXED32, INT64, SINT64, SFIXED64, UINT64, FIXED64 -> {
                return isInteger(field.getType(), value)
                        ? null
                        : name + " takes a whole number in range, in plain decimal";
            }
            case BOOL -> {
                return value instanceof Boolean || "true".equals(value) || "false".equals(value)
                        ? null
                        : name + " takes true or false";
            }
            case FLOAT, DOUBLE -> {
                return isFloating(field.getType(), value) ? null : name + " takes a number";
            }
            case ENUM -> {
                return !isNotText(value) || isInteger(FieldDescriptor.Type.INT32, value)
                        ? null
                        : name + " takes a value name or number";
            }
            case MESSAGE, GROUP -> {
                return find(value, field.getMessageType());
            }
            case STRING -> {
                if (isNotText(value)) return name + " takes a JSON string";
                return value instanceof CharSequence text && hasLoneSurrogate(text)
                        ? name + " takes valid Unicode text"
                        : null;
            }
            case BYTES -> {
                return isNotText(value) ? name + " takes base64 text" : null;
            }
        }
        return null;
    }

    /** A JSON value other than a string. Text and bytes also arrive as other Java types (Avro's). */
    private static boolean isNotText(Object value) {
        return value instanceof Number
                || value instanceof Boolean
                || value instanceof Map<?, ?>
                || value instanceof Collection<?>;
    }

    /** Half of a surrogate pair has no UTF-8 form: the backend would receive {@code ?} for it. */
    private static boolean hasLoneSurrogate(CharSequence text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isSurrogate(c)) continue;
            if (Character.isLowSurrogate(c) || i + 1 == text.length() || !Character.isLowSurrogate(text.charAt(i + 1)))
                return true;
            i++;
        }
        return false;
    }

    /** Whether {@code value} is exactly a value of the integer type: no rounding, wrapping or respelling. */
    public static boolean isInteger(FieldDescriptor.Type type, Object value) {
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            return inRange(type, ((Number) value).longValue());
        }
        if (value instanceof BigInteger big) return inRange(type, big);
        if (!(value instanceof CharSequence text) || !isPlainDecimal(text)) return false;
        // 18 digits always fit a long; anything past 20 characters fits no integer field.
        if (text.length() <= 18) return inRange(type, Long.parseLong(text, 0, text.length(), 10));
        return text.length() <= 20 && inRange(type, new BigInteger(text.toString()));
    }

    /** {@code 0|-?[1-9][0-9]*}, ASCII digits only. */
    public static boolean isPlainDecimal(CharSequence text) {
        int length = text.length();
        if (length == 0) return false;
        if (length == 1 && text.charAt(0) == '0') return true;
        int i = text.charAt(0) == '-' ? 1 : 0;
        if (i == length || text.charAt(i) == '0') return false;
        for (; i < length; i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /**
     * Whether {@code value} is a number or numeric text the float or double field holds, so not one
     * that overflows into infinity; or the text {@code NaN}, {@code Infinity} or {@code -Infinity}.
     */
    public static boolean isFloating(FieldDescriptor.Type type, Object value) {
        if (value instanceof Number n) return fits(type, n.doubleValue());
        if (!(value instanceof CharSequence sequence)) return false;
        String text = sequence.toString();
        if (text.equals("NaN") || text.equals("Infinity") || text.equals("-Infinity")) return true;
        if (text.isEmpty()) return false;
        for (int i = 0; i < text.length(); i++) {
            if ("0123456789+-.eE".indexOf(text.charAt(i)) < 0) return false;
        }
        try {
            return fits(type, Double.parseDouble(text));
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean fits(FieldDescriptor.Type type, double v) {
        return type == FieldDescriptor.Type.FLOAT ? Float.isFinite((float) v) : Double.isFinite(v);
    }

    private static boolean inRange(FieldDescriptor.Type type, long v) {
        return switch (type) {
            case INT32, SINT32, SFIXED32 -> v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE;
            case UINT32, FIXED32 -> v >= 0 && v <= UINT32_MAX;
            case UINT64, FIXED64 -> v >= 0;
            default -> true;
        };
    }

    private static boolean inRange(FieldDescriptor.Type type, BigInteger v) {
        if (type == FieldDescriptor.Type.UINT64 || type == FieldDescriptor.Type.FIXED64) {
            return v.signum() >= 0 && v.compareTo(UINT64_MAX) <= 0;
        }
        return v.bitLength() < 64 && inRange(type, v.longValue());
    }

    private static boolean isChecked(FieldDescriptor field) {
        return switch (field.getType()) {
            case STRING, BYTES, MESSAGE, GROUP, ENUM -> false;
            default -> true;
        };
    }

    private static boolean isWrapper(Descriptor type) {
        return type.getFullName().startsWith("google.protobuf.")
                && type.getName().endsWith("Value")
                && type.getFields().size() == 1
                && !type.getName().equals("ListValue");
    }

    private static String refused(FieldDescriptor field, String expected) {
        return field.getFullName() + " " + expected;
    }
}
