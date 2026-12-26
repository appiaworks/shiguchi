package dev.appiaworks.shiguchi.routing;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import dev.appiaworks.protobuf.extras.serde.ExactScalars;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Maps the loosely-typed paging/sorting arguments both HTTP surfaces accept onto the nested
 * proto fields the conventions define.
 *
 * <p>REST arrives here with query-parameter strings ({@code ?pageSize=25&sort=year:desc});
 * GraphQL arrives with SDL argument values ({@code first: 25, sort: [{field, sortOrder}]}).
 * Both are normalised to the same request-map shape — {@code pageRequest.pageSize},
 * {@code pageRequest.pageToken}, and a {@code sortFields} list — so a backend sees one
 * spelling regardless of which surface the call came in on.
 *
 * <p>Nesting matters: {@code ProtoMapConverter.dynamicFromMap} matches map keys against
 * top-level field names only, so a flat {@code pageToken} key would never reach
 * {@code page_request.page_token}.
 */
public final class ConventionArgMapper {

    public static final String PAGE_REQUEST_FIELD = "page_request";
    public static final String SORT_FIELDS_FIELD = "sort_fields";
    public static final String READ_MASK_FIELD = "read_mask";

    private ConventionArgMapper() {}

    /**
     * Folds {@code pageSize} / {@code first} / {@code pageToken} / {@code after} into a nested
     * {@code pageRequest} entry, removing the flat aliases. When the request message has no
     * {@code page_request} field, an alias that is a field of the message (a flat {@code page_size},
     * say) is left as it is, and the others are removed so they never reach the backend as unknown
     * fields.
     */
    public static Map<String, Object> applyPaging(Map<String, Object> args, Descriptor inputDescriptor) {
        Object pageSize = firstInt(args.get("pageSize"), args.get("first"));
        String pageToken = asString(args.get("pageToken"));
        String afterCursor = asString(args.get("after"));

        if (pageSize instanceof Integer size && size < 0) {
            // Rejected here, once, so REST and GraphQL answer the same way instead of each backend
            // deciding what a negative page size means. 0 still passes through (backend default).
            throw io.grpc.Status.INVALID_ARGUMENT
                    .withDescription("page size must not be negative, got " + pageSize)
                    .asRuntimeException();
        }

        if (inputDescriptor.findFieldByName(PAGE_REQUEST_FIELD) == null) {
            return removeUndeclared(args, inputDescriptor, "pageSize", "first", "pageToken", "after");
        }

        if (pageSize == null && pageToken == null && afterCursor == null) return args;

        Map<String, Object> out = new HashMap<>(args);
        out.remove("pageSize");
        out.remove("first");
        out.remove("pageToken");
        out.remove("after");

        Map<String, Object> pageRequest = new HashMap<>();
        if (pageSize != null) pageRequest.put("pageSize", pageSize);
        if (pageToken != null) pageRequest.put("pageToken", pageToken);
        // The Relay cursor wins over an explicit token: it is the more specific argument.
        if (afterCursor != null) pageRequest.put("pageToken", unpackCursor(afterCursor));

        if (!pageRequest.isEmpty()) out.put("pageRequest", pageRequest);
        return out;
    }

    /**
     * Renames the {@code sort} argument to the {@code sortFields} field the convention defines.
     * Accepts either the REST string form ({@code "year:desc,author"}) or the GraphQL list form
     * (a list of {@code {field, sortOrder}} maps). When the request message has no
     * {@code sort_fields} field, the argument is dropped unless the message has its own
     * {@code sort} field.
     */
    public static Map<String, Object> applySorting(Map<String, Object> args, Descriptor inputDescriptor) {
        Object sort = args.get("sort");
        if (sort == null) return args;

        if (inputDescriptor.findFieldByName(SORT_FIELDS_FIELD) == null) {
            return removeUndeclared(args, inputDescriptor, "sort");
        }

        Map<String, Object> out = new HashMap<>(args);
        out.remove("sort");

        List<Map<String, String>> sortFields = sort instanceof String s ? parseSortString(s) : normaliseSortList(sort);
        dropUndeclaredSortOrder(sortFields, inputDescriptor);
        if (!sortFields.isEmpty()) out.put("sortFields", sortFields);
        return out;
    }

    /** Removes the named arguments that are not fields of the message, by proto or JSON name. */
    private static Map<String, Object> removeUndeclared(
            Map<String, Object> args, Descriptor inputDescriptor, String... names) {
        Map<String, Object> out = null;
        for (String name : names) {
            if (!args.containsKey(name)
                    || inputDescriptor.getFields().stream()
                            .anyMatch(f -> name.equals(f.getName()) || name.equals(f.getJsonName()))) {
                continue;
            }
            if (out == null) out = new HashMap<>(args);
            out.remove(name);
        }
        return out == null ? args : out;
    }

    /**
     * A {@code sort_order} enum of the service's own may not declare the convention's value names.
     * The name is left out, as binding would refuse it as the caller's mistake.
     */
    private static void dropUndeclaredSortOrder(List<Map<String, String>> sortFields, Descriptor inputDescriptor) {
        FieldDescriptor list = inputDescriptor.findFieldByName(SORT_FIELDS_FIELD);
        if (list.getJavaType() != FieldDescriptor.JavaType.MESSAGE) return;
        FieldDescriptor order = list.getMessageType().findFieldByName("sort_order");
        if (order == null || order.getJavaType() != FieldDescriptor.JavaType.ENUM) return;
        sortFields.forEach(field -> {
            if (order.getEnumType().findValueByName(field.get("sortOrder")) == null) field.remove("sortOrder");
        });
    }

    /** Parses the REST {@code ?sort=field:asc,other:desc} spelling. */
    static List<Map<String, String>> parseSortString(String sortParam) {
        List<Map<String, String>> sortFields = new ArrayList<>();
        for (String part : sortParam.split(",")) {
            String[] kv = part.trim().split(":");
            String field = kv[0].trim();
            if (field.isEmpty()) continue;
            Map<String, String> sf = new HashMap<>();
            sf.put("field", field);
            sf.put("sortOrder", isDescending(kv) ? "SORT_ORDER_DESC" : "SORT_ORDER_ASC");
            sortFields.add(sf);
        }
        return sortFields;
    }

    /**
     * Normalises the GraphQL {@code [SortFieldInput]} spelling, tolerating a bare enum name or a
     * single (non-list) input object.
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, String>> normaliseSortList(Object sort) {
        List<?> entries = sort instanceof List<?> list ? list : List.of(sort);
        List<Map<String, String>> sortFields = new ArrayList<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> m)) continue;
            Object field = m.get("field");
            if (field == null || field.toString().isBlank()) continue;
            Object order = m.get("sortOrder");
            String orderName = order == null ? "SORT_ORDER_ASC" : order.toString();
            if (!orderName.startsWith("SORT_ORDER_")) {
                orderName = "desc".equalsIgnoreCase(orderName) ? "SORT_ORDER_DESC" : "SORT_ORDER_ASC";
            }
            Map<String, String> sf = new HashMap<>();
            sf.put("field", field.toString());
            sf.put("sortOrder", orderName);
            sortFields.add(sf);
        }
        return sortFields;
    }

    private static boolean isDescending(String[] kv) {
        return kv.length > 1 && "desc".equalsIgnoreCase(kv[1].trim());
    }

    /**
     * Base64 Relay cursor → the page-token component before the {@code ":"} separator. Anything
     * that is not a well-formed {@code base64(token:index)} cursor is a raw token and passes
     * through: an unpadded token (an {@code endCursor} from before cursors were unified) can still
     * be valid base64 and decode to binary garbage, so decoding must be strict and need a colon.
     */
    static String unpackCursor(String base64Cursor) {
        try {
            String decoded = java.nio.charset.StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(
                            java.util.Base64.getDecoder().decode(base64Cursor)))
                    .toString();
            int colon = decoded.lastIndexOf(':');
            return colon > 0 ? decoded.substring(0, colon) : base64Cursor;
        } catch (Exception e) {
            return base64Cursor; // treat as a raw token if it is not a synthetic cursor
        }
    }

    /**
     * The first candidate that was sent. One that is not exactly an int32 is passed on as it is, for
     * binding the request message to refuse; truncating or dropping it here would hide it.
     */
    private static Object firstInt(Object... candidates) {
        for (Object c : candidates) {
            if (c == null || (c instanceof String s && s.isBlank())) continue;
            if (ExactScalars.isInteger(FieldDescriptor.Type.INT32, c)) return Integer.parseInt(c.toString());
            return c;
        }
        return null;
    }

    private static String asString(Object value) {
        if (value == null) return null;
        String s = value.toString();
        return s.isBlank() ? null : s;
    }
}
