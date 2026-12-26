package dev.appiaworks.shiguchi.rest;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import dev.appiaworks.protobuf.extras.serde.AmbiguousJson;
import dev.appiaworks.protobuf.extras.serde.JsonFactories;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.RestConfig;
import dev.appiaworks.shiguchi.routing.ConventionArgMapper;
import io.grpc.Status;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds the proto request JSON from a mix of path variables, query parameters,
 * and request body, applying convention-based pagination/sorting/mask injection.
 *
 * Convention detection (by field name, no proto annotation required):
 *  - "page_request"  → maps ?pageSize and ?pageToken query params
 *  - "sort_fields"   → maps ?sort=field:asc,field:desc
 *  - "read_mask"     → maps ?fields=id,title (or the X-Fields header) on the REST surface;
 *                      populated from the selection set on the GraphQL surface
 *
 * Relay cursor unpacking: if an "after" param is present, it is base64-decoded and
 * the pageToken component (before ":") is used as page_request.page_token.
 *
 * Uses a self-contained Jackson 3 ObjectMapper instance, not one sourced from the Spring context,
 * so the request parsing does not depend on how the application configured its own mapper.
 */
@Component
public class GrpcRequestBuilder {

    // Not sourced from the Spring context: the request parsing must not change with the application's
    // own mapper settings. Thread-safe for all read/write operations.
    // Jackson 3 sorts properties alphabetically by default; Jackson 2 did not, so that stays off.
    // The factory carries Jackson 2's read limits and number handling. A repeated key or content
    // after the value is refused: an authorizer reading the body could take the other reading.
    private static final ObjectMapper MAPPER = JsonMapper.builder(JsonFactories.create()
                    .rebuild()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .build())
            .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /** Query params carrying paging/sorting conventions, handed to {@link ConventionArgMapper}. */
    private static final List<String> CONVENTION_PARAMS = List.of("pageSize", "first", "pageToken", "after", "sort");

    /** {@code rest.request-validation.reject-conflicting-values}. */
    private final boolean rejectConflictingValues;

    /** {@code rest.request-validation.case-insensitive-enums}. */
    private final boolean caseInsensitiveEnums;

    /** Neither optional check, the historical behaviour; what tests and standalone callers use. */
    public GrpcRequestBuilder() {
        this(false, false);
    }

    /** The checks {@code rest.request-validation} turns on, when gateway properties exist. */
    @Autowired
    public GrpcRequestBuilder(ObjectProvider<GatewayProperties> properties) {
        this(
                validation(properties) != null && validation(properties).isRejectConflictingValues(),
                validation(properties) != null && validation(properties).isCaseInsensitiveEnums());
    }

    public GrpcRequestBuilder(boolean rejectConflictingValues, boolean caseInsensitiveEnums) {
        this.rejectConflictingValues = rejectConflictingValues;
        this.caseInsensitiveEnums = caseInsensitiveEnums;
    }

    /** Whether a path or query value that contradicts the body is refused rather than taking precedence. */
    public boolean rejectsConflictingValues() {
        return rejectConflictingValues;
    }

    /** Whether an enum value name matches ignoring case. */
    public boolean caseInsensitiveEnums() {
        return caseInsensitiveEnums;
    }

    private static RestConfig.RequestValidationConfig validation(ObjectProvider<GatewayProperties> properties) {
        GatewayProperties p = properties == null ? null : properties.getIfAvailable();
        return p == null || p.getRest() == null ? null : p.getRest().getRequestValidation();
    }

    /** Legacy JSON variant of {@link #buildRequestMap} — kept for callers that need a String. */
    public String buildRequestJson(
            Descriptor inputDescriptor, Map<String, String> pathVars, Map<String, String> queryParams, String body)
            throws Exception {
        return MAPPER.writeValueAsString(buildRequestMap(inputDescriptor, pathVars, queryParams, body));
    }

    /**
     * Merges path variables, query parameters, and the request body into a request Map that
     * {@code SerdeSelector.deserializeFromMap} consumes directly — no intermediate JSON string,
     * so the body is parsed exactly once per request.
     */
    public Map<String, Object> buildRequestMap(
            Descriptor inputDescriptor, Map<String, String> pathVars, Map<String, String> queryParams, String body)
            throws Exception {
        return buildRequestMap(inputDescriptor, pathVars, queryParams, body, null);
    }

    /**
     * {@link #buildRequestMap(Descriptor, Map, Map, String)} honouring the {@code body} of the
     * route's {@code google.api.http} rule: a field name maps the whole HTTP body onto that
     * top-level request field; {@code "*"} or null maps it onto the request message itself.
     */
    public Map<String, Object> buildRequestMap(
            Descriptor inputDescriptor,
            Map<String, String> pathVars,
            Map<String, String> queryParams,
            String body,
            String bodyField)
            throws Exception {

        Map<String, Object> merged = readBody(inputDescriptor, body, bodyField);
        return overlay(merged, inputDescriptor, pathVars, queryParams);
    }

    // 1. Start with body — stream JSON directly into the map, avoiding intermediate Map allocation
    private static Map<String, Object> readBody(Descriptor inputDescriptor, String body, String bodyField) {
        Map<String, Object> merged = new HashMap<>();
        if (body != null && !body.isBlank() && !body.equals("{}")) {
            if (isNamedBodyField(bodyField)) {
                merged.put(bodyKey(inputDescriptor, bodyField), MAPPER.readValue(body, Object.class));
            } else {
                MAPPER.readerForUpdating(merged).readValue(body);
            }
            requireUnambiguous(merged, inputDescriptor);
        }
        return merged;
    }

    /** Refuses a body that can be read two ways, before the overlay folds the spellings together. */
    private static void requireUnambiguous(Map<String, Object> body, Descriptor descriptor) {
        String reason = AmbiguousJson.find(body, descriptor);
        if (reason != null) {
            throw Status.INVALID_ARGUMENT
                    .withDescription("Request body: " + reason)
                    .asRuntimeException();
        }
    }

    /** A codec-decoded request as the JSON an authorizer reads; bytes are base64. */
    public String decodedBodyJson(Map<String, Object> decodedBody) {
        return MAPPER.writeValueAsString(decodedBody);
    }

    /**
     * The request map of a merge: built for the first of {@code sources}, but the body must read one
     * way for every one of them, as each is sent what it names.
     */
    public Map<String, Object> buildMergeRequestMap(
            List<Descriptor> sources, Map<String, String> pathVars, Map<String, String> queryParams, String body)
            throws Exception {
        Map<String, Object> merged = readBody(sources.get(0), body, null);
        sources.stream().skip(1).forEach(source -> requireUnambiguous(merged, source));
        return overlay(merged, sources.get(0), pathVars, queryParams);
    }

    /** True when the rule maps the body onto one request field rather than the whole message. */
    public static boolean isNamedBodyField(String bodyField) {
        return bodyField != null && !bodyField.isBlank() && !"*".equals(bodyField);
    }

    /**
     * Same as {@link #buildRequestMap} for a body a {@link
     * RestBodyCodec} already decoded: the Map is copied, then path variables, query parameters and
     * the convention fields are overlaid exactly as for JSON.
     */
    public Map<String, Object> buildRequestMapFromDecoded(
            Descriptor inputDescriptor,
            Map<String, String> pathVars,
            Map<String, String> queryParams,
            Map<String, Object> decodedBody) {
        return buildRequestMapFromDecoded(inputDescriptor, pathVars, queryParams, decodedBody, null);
    }

    /** {@link #buildRequestMapFromDecoded(Descriptor, Map, Map, Map)} honouring the rule's {@code body} field. */
    public Map<String, Object> buildRequestMapFromDecoded(
            Descriptor inputDescriptor,
            Map<String, String> pathVars,
            Map<String, String> queryParams,
            Map<String, Object> decodedBody,
            String bodyField) {
        Map<String, Object> merged = new HashMap<>();
        if (decodedBody != null) {
            if (isNamedBodyField(bodyField)) {
                merged.put(bodyKey(inputDescriptor, bodyField), new HashMap<>(decodedBody));
            } else {
                merged.putAll(decodedBody);
            }
            requireUnambiguous(merged, inputDescriptor);
        }
        return overlay(merged, inputDescriptor, pathVars, queryParams);
    }

    /**
     * Completes a request map built for the first of {@code sources} so that every source of a
     * merge finds its values. The other sources' query bindings come first; the path variables are
     * then written for all of them, so no spelling of a query parameter can replace a path value.
     */
    public void bindSources(
            Map<String, Object> merged,
            List<Descriptor> sources,
            Map<String, String> pathVars,
            Map<String, String> queryParams) {
        sources.stream()
                .skip(1)
                .forEach(source -> queryParams.forEach((key, first) -> {
                    if (isGatewayParam(key) || isUnbindable(source, key) || !startsWithField(source, key)) return;
                    Object value = takesEveryValue(source, key) ? QueryParameters.all(queryParams, key) : first;
                    if (hasNoValue(value)) return;
                    putPath(merged, source, key, value);
                }));
        for (Descriptor source : sources) {
            pathVars.forEach((key, value) -> {
                // A source may declare {channel_id} as channelId, which the lookup by name misses.
                for (String name : List.of(key, jsonSpelling(key))) {
                    if (startsWithField(source, name)) putPath(merged, source, name, value);
                }
            });
            // The values bound above, and fields only a later source declares.
            if (caseInsensitiveEnums) RequestMapChecks.normalizeEnums(merged, source);
        }
    }

    /** {@code channel_id} as {@code channelId}, the way protobuf derives a JSON name. */
    public static String jsonSpelling(String name) {
        StringBuilder out = new StringBuilder(name.length());
        boolean upper = false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c != '_') out.append(upper ? Character.toUpperCase(c) : c);
            upper = c == '_';
        }
        return out.toString();
    }

    /** Whether a parameter of this name carries every value it was sent with, one element each. */
    public static boolean takesEveryValue(Descriptor input, String dottedName) {
        return isRepeatedScalar(RequestMapChecks.resolve(input, dottedName));
    }

    private static boolean startsWithField(Descriptor input, String dottedName) {
        return QueryParameterValidator.field(input, dottedName.split("\\.", -1)[0]) != null;
    }

    /**
     * A name no field can be read from: one with an empty segment ({@code doc_id.}), or one that
     * descends into a scalar ({@code doc_id.x}). Binding either would overwrite the field it starts
     * with, under a name the ambiguity check takes for another one.
     */
    private static boolean isUnbindable(Descriptor input, String dottedName) {
        String[] segments = dottedName.split("\\.", -1);
        Descriptor type = input;
        for (int i = 0; i < segments.length; i++) {
            if (segments[i].isEmpty()) return true;
            FieldDescriptor field = type == null ? null : QueryParameterValidator.field(type, segments[i]);
            if (field != null && i < segments.length - 1 && field.getJavaType() != FieldDescriptor.JavaType.MESSAGE) {
                return true;
            }
            type = field != null
                            && field.getJavaType() == FieldDescriptor.JavaType.MESSAGE
                            && !QueryParameterValidator.acceptsAnyKey(field)
                    ? field.getMessageType()
                    : null;
        }
        return false;
    }

    /** The request-map key of the rule's {@code body} field: its JSON name, like every overlaid key. */
    private static String bodyKey(Descriptor inputDescriptor, String bodyField) {
        FieldDescriptor field = inputDescriptor.findFieldByName(bodyField);
        return field == null ? bodyField : field.getJsonName();
    }

    private Map<String, Object> overlay(
            Map<String, Object> merged,
            Descriptor inputDescriptor,
            Map<String, String> pathVars,
            Map<String, String> queryParams) {

        // 2. Overlay query params (excluding pagination/sort which get special handling). A
        //    dotted name addresses a nested field (?book.title=), as the HTTP rule spec reads it.
        //    With reject-conflicting-values, a value that contradicts what the body already set is
        //    collected instead of silently winning; the same value twice is fine. A repeated
        //    scalar field takes every value of its name (?tags=a&tags=b), one element each.
        //    A name matching a field by proto or JSON spelling is written under the JSON name.
        List<RequestMapChecks.Conflict> conflicts = rejectConflictingValues ? new ArrayList<>() : null;
        for (var entry : queryParams.entrySet()) {
            String key = entry.getKey();
            if (isGatewayParam(key) || isUnbindable(inputDescriptor, key)) continue;
            Object value = entry.getValue();
            if (isRepeatedScalar(RequestMapChecks.resolve(inputDescriptor, key))) {
                value = QueryParameters.all(queryParams, key);
            }
            if (hasNoValue(value)) continue;
            if (conflicts != null && RequestMapChecks.conflicts(merged, inputDescriptor, key, value)) {
                conflicts.add(new RequestMapChecks.Conflict(key, "query parameter"));
            }
            putPath(merged, inputDescriptor, key, value);
        }

        // 3. Overlay path variables (highest precedence); {book.id} nests the same way.
        for (var entry : pathVars.entrySet()) {
            if (conflicts != null
                    && RequestMapChecks.conflicts(merged, inputDescriptor, entry.getKey(), entry.getValue())) {
                conflicts.add(new RequestMapChecks.Conflict(entry.getKey(), "path variable"));
            }
            putPath(merged, inputDescriptor, entry.getKey(), entry.getValue());
        }
        if (conflicts != null && !conflicts.isEmpty()) {
            throw RequestMapChecks.conflictFailure(conflicts);
        }

        // 4/5. Fold the paging and sorting query params onto their nested convention fields.
        //      Shared with the GraphQL surface so both produce the same request shape.
        for (String key : CONVENTION_PARAMS) {
            String value = queryParams.get(key);
            if (value != null && !isSetByPath(pathVars, inputDescriptor, key)) merged.put(key, value);
        }
        merged = ConventionArgMapper.applyPaging(merged, inputDescriptor);
        merged = ConventionArgMapper.applySorting(merged, inputDescriptor);

        // 6. Inject read_mask from ?fields= (the X-Fields header is folded into queryParams
        //    upstream, so both spellings arrive here as the same "fields" key)
        FieldDescriptor maskField = inputDescriptor.findFieldByName(ConventionArgMapper.READ_MASK_FIELD);
        if (maskField != null) {
            List<String> paths = parseFieldPaths(queryParams.get("fields"));
            if (!paths.isEmpty()) {
                merged.put("readMask", Map.of("paths", paths));
            }
        }

        // 7. With case-insensitive-enums, "red" becomes the declared "RED" wherever an enum sits.
        if (caseInsensitiveEnums) {
            RequestMapChecks.normalizeEnums(merged, inputDescriptor);
        }

        return merged;
    }

    /**
     * {@code ?id} binds nothing. Writing it would unset the body's {@code id} behind the back of an
     * authorizer, whose arguments do not have the name.
     */
    private static boolean hasNoValue(Object value) {
        return value == null || value instanceof List<?> list && list.isEmpty();
    }

    /** A repeated field a query string can fill: scalars and enums, not messages or maps. */
    private static boolean isRepeatedScalar(FieldDescriptor field) {
        return field != null
                && field.isRepeated()
                && !field.isMapField()
                && field.getJavaType() != FieldDescriptor.JavaType.MESSAGE;
    }

    /** Whether a path variable binds the top-level field a convention parameter is also named after. */
    private static boolean isSetByPath(Map<String, String> pathVars, Descriptor inputDescriptor, String key) {
        return pathVars.keySet().stream()
                .map(name -> QueryParameterValidator.field(inputDescriptor, name))
                .anyMatch(field -> field != null && field.getJsonName().equals(key));
    }

    /**
     * Writes {@code value} at a dotted path, creating (or descending into) nested maps; a
     * non-map value already sitting at an intermediate segment is replaced. A segment naming a
     * field by either spelling is keyed by its JSON name, and what sits under the proto name at
     * that level moves there (a nested map) or is dropped (the value being replaced). Other
     * segments, including the keys of a map or {@code Struct} field, are kept as they are.
     */
    @SuppressWarnings("unchecked")
    private static void putPath(Map<String, Object> target, Descriptor descriptor, String dottedKey, Object value) {
        Map<String, Object> cursor = target;
        Descriptor type = descriptor;
        String[] segments = dottedKey.split("\\.");
        for (int i = 0; i < segments.length; i++) {
            FieldDescriptor field = type == null ? null : QueryParameterValidator.field(type, segments[i]);
            String key = field == null ? segments[i] : field.getJsonName();
            Object existing = cursor.get(key);
            if (field != null && !field.getName().equals(key) && cursor.containsKey(field.getName())) {
                Object underProtoName = cursor.remove(field.getName());
                if (!(existing instanceof Map<?, ?>)) existing = underProtoName;
            }
            if (i == segments.length - 1) {
                cursor.put(key, value);
                return;
            }
            if (!(existing instanceof Map<?, ?>)) existing = new HashMap<String, Object>();
            cursor.put(key, existing);
            cursor = (Map<String, Object>) existing;
            type = field != null
                            && field.getJavaType() == FieldDescriptor.JavaType.MESSAGE
                            && !QueryParameterValidator.acceptsAnyKey(field)
                    ? field.getMessageType()
                    : null;
        }
    }

    /**
     * Parses a {@code ?fields=} value into FieldMask paths.
     *
     * <p>Accepts both JSON camelCase and proto snake_case segments and normalises to
     * snake_case, matching what {@code GraphQlFieldMaskInjector} produces — so a backend sees
     * one spelling regardless of which surface the request arrived on. Dotted paths are
     * normalised segment-wise ({@code author.displayName} → {@code author.display_name}).
     */
    static List<String> parseFieldPaths(String fieldsParam) {
        if (fieldsParam == null || fieldsParam.isBlank()) return List.of();

        List<String> paths = new ArrayList<>();
        for (String raw : fieldsParam.split(",")) {
            String path = raw.trim();
            if (path.isEmpty()) continue;

            StringBuilder normalised = new StringBuilder(path.length() + 4);
            for (String segment : path.split("\\.", -1)) {
                String trimmed = segment.trim();
                if (trimmed.isEmpty()) {
                    normalised.setLength(0); // malformed path (".." or trailing ".") — drop it
                    break;
                }
                if (!normalised.isEmpty()) normalised.append('.');
                normalised.append(toSnakeCase(trimmed));
            }
            if (!normalised.isEmpty() && !paths.contains(normalised.toString())) {
                paths.add(normalised.toString());
            }
        }
        return paths;
    }

    /** camelCase → snake_case; input that is already snake_case passes through unchanged. */
    private static String toSnakeCase(String name) {
        StringBuilder out = new StringBuilder(name.length() + 4);
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0 && name.charAt(i - 1) != '_') out.append('_');
                out.append(Character.toLowerCase(c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Query params the gateway consumes itself (paging, sorting, projection) rather than binding to a field. */
    static boolean isGatewayParam(String key) {
        return switch (key) {
            case "pageSize", "pageToken", "first", "after", "sort", "fields" -> true;
            default -> false;
        };
    }
}
