package dev.appiaworks.shiguchi.rest;

import com.google.protobuf.Any;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.rpc.BadRequest;
import io.grpc.Status;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Finds the query parameters of a transcoded request that bind to nothing, so a caller's typo
 * ({@code ?pageSzie=}) can be answered with 400 instead of being silently dropped.
 *
 * <p>A parameter is known when it is one the gateway consumes itself (paging, sorting,
 * {@code fields}), is on the configured ignore list, or names a field of the request message.
 * Field names are matched the way the request map is read ({@code ProtoMapConverter.dynamicFromMap}):
 * JSON or proto spelling, dotted for a nested field ({@code ?book.title=}). A map field, or a
 * {@code Struct}, {@code Value} or {@code Any}, accepts whatever follows it, since its keys are
 * data rather than schema.
 */
public final class QueryParameterValidator {

    /** {@code BadRequest.FieldViolation.reason} of an unknown query parameter. */
    public static final String UNKNOWN_QUERY_PARAMETER = "UNKNOWN_QUERY_PARAMETER";

    private QueryParameterValidator() {}

    /** The parameters in {@code names} that bind to nothing, in the order given. */
    public static List<String> unknownParameters(
            Descriptor input, Collection<String> names, Set<String> ignoredParameters) {
        List<String> unknown = new ArrayList<>();
        for (String name : names) {
            if (GrpcRequestBuilder.isGatewayParam(name) || ignoredParameters.contains(name)) continue;
            if (!bindsToField(input, name)) unknown.add(name);
        }
        return unknown;
    }

    /**
     * {@code INVALID_ARGUMENT} listing each unknown parameter as a {@code BadRequest} field
     * violation — the same shape protovalidate failures take, so a client handles both alike.
     */
    public static BadRequestFailure failure(Descriptor input, List<String> unknown) {
        BadRequest.Builder badRequest = BadRequest.newBuilder();
        for (String name : unknown) {
            badRequest.addFieldViolations(BadRequest.FieldViolation.newBuilder()
                    .setField(name)
                    .setReason(UNKNOWN_QUERY_PARAMETER)
                    .setDescription("No field named '" + name + "' on " + input.getFullName()));
        }
        Status status = Status.INVALID_ARGUMENT.withDescription(
                (unknown.size() == 1 ? "Unknown query parameter: " : "Unknown query parameters: ")
                        + String.join(", ", unknown));
        return new BadRequestFailure(status, Any.pack(badRequest.build()));
    }

    /**
     * The parameters that name a field another parameter also names, under a different spelling,
     * with a different value: {@code ?book_id=1&bookId=2}. A field a path variable binds is left
     * out, since the path decides it.
     */
    public static List<String> ambiguousParameters(
            Descriptor input, Map<String, String> queryParams, Collection<String> pathVariables) {
        Set<String> bound =
                pathVariables.stream().map(name -> jsonPath(input, name)).collect(Collectors.toSet());
        Map<String, String> firstSpelling = new HashMap<>();
        List<String> ambiguous = new ArrayList<>();
        for (String name : queryParams.keySet()) {
            String path = jsonPath(input, name);
            if (bound.contains(path)) continue;
            String other = firstSpelling.putIfAbsent(path, name);
            if (other != null
                    && !QueryParameters.all(queryParams, other).equals(QueryParameters.all(queryParams, name))) {
                ambiguous.add(name);
            }
        }
        return ambiguous;
    }

    /** {@code INVALID_ARGUMENT} with one {@code BadRequest} violation per ambiguous parameter. */
    public static BadRequestFailure ambiguityFailure(List<String> ambiguous) {
        BadRequest.Builder badRequest = BadRequest.newBuilder();
        for (String name : ambiguous) {
            badRequest.addFieldViolations(BadRequest.FieldViolation.newBuilder()
                    .setField(name)
                    .setReason(RequestMapChecks.BINDING_CONFLICT)
                    .setDescription("Conflicting values for the field '" + name + "' names"));
        }
        Status status =
                Status.INVALID_ARGUMENT.withDescription("Conflicting values for " + String.join(", ", ambiguous));
        return new BadRequestFailure(status, Any.pack(badRequest.build()));
    }

    /**
     * The spellings of a dotted name: as given, then with every segment that names a field written as
     * its JSON name, then as its proto name.
     */
    public static Set<String> spellings(Descriptor input, String dottedName) {
        Set<String> names = new LinkedHashSet<>();
        names.add(dottedName);
        names.add(jsonPath(input, dottedName));
        names.add(path(input, dottedName, FieldDescriptor::getName));
        return names;
    }

    /** A dotted name with every segment that names a field written as its JSON name. */
    private static String jsonPath(Descriptor input, String dottedName) {
        return path(input, dottedName, FieldDescriptor::getJsonName);
    }

    private static String path(Descriptor input, String dottedName, Function<FieldDescriptor, String> spelling) {
        Descriptor type = input;
        if (dottedName.indexOf('.') < 0) {
            // the common case, without splitting and joining
            FieldDescriptor field = type == null ? null : field(type, dottedName);
            return field == null ? dottedName : spelling.apply(field);
        }
        String[] segments = dottedName.split("\\.", -1);
        for (int i = 0; i < segments.length && type != null; i++) {
            FieldDescriptor field = field(type, segments[i]);
            if (field != null) segments[i] = spelling.apply(field);
            type = field != null && field.getJavaType() == FieldDescriptor.JavaType.MESSAGE && !acceptsAnyKey(field)
                    ? field.getMessageType()
                    : null;
        }
        return String.join(".", segments);
    }

    /** The status and packed {@code BadRequest} detail of a rejected request. */
    public record BadRequestFailure(Status status, Any detail) {}

    private static boolean bindsToField(Descriptor input, String dottedName) {
        Descriptor cursor = input;
        String[] segments = dottedName.split("\\.", -1);
        for (int i = 0; i < segments.length; i++) {
            FieldDescriptor field = field(cursor, segments[i]);
            if (field == null) return false;
            boolean last = i == segments.length - 1;
            if (last || acceptsAnyKey(field)) return true;
            if (field.getJavaType() != FieldDescriptor.JavaType.MESSAGE) return false;
            cursor = field.getMessageType();
        }
        return true;
    }

    /** The field {@code name} addresses, by proto or JSON spelling; null when there is none. */
    static FieldDescriptor field(Descriptor descriptor, String name) {
        if (name.isEmpty()) return null;
        FieldDescriptor byProtoName = descriptor.findFieldByName(name);
        if (byProtoName != null) return byProtoName;
        for (FieldDescriptor fd : descriptor.getFields()) {
            if (fd.getJsonName().equals(name)) return fd;
        }
        return null;
    }

    static boolean acceptsAnyKey(FieldDescriptor field) {
        if (field.isMapField()) return true;
        if (field.getJavaType() != FieldDescriptor.JavaType.MESSAGE) return false;
        return switch (field.getMessageType().getFullName()) {
            case "google.protobuf.Struct", "google.protobuf.Value", "google.protobuf.Any" -> true;
            default -> false;
        };
    }
}
