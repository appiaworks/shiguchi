package dev.appiaworks.shiguchi.rest;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.DynamicMessage;
import dev.appiaworks.protobuf.extras.serde.ExactScalars;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.serde.SerdeSelector;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.Map;

/**
 * Turns the fields a caller sent into the request message. A value the field cannot take (a word
 * for a number, an unknown enum name, an object for a scalar, a string for a message or a list) is the caller's mistake: {@code INVALID_ARGUMENT} (400).
 *
 * <p>Only for client input; a backend's response that does not fit its schema is not the caller's
 * fault. The converter's own message names Java classes, so it stays in the cause.
 */
public final class ClientInput {

    private ClientInput() {}

    public static DynamicMessage toMessage(
            SerdeSelector serde, Map<String, Object> fields, Descriptor type, ServiceEndpointContext ctx) {
        return toMessage(serde, fields, type, ctx, "Request: ");
    }

    static DynamicMessage toMessage(
            SerdeSelector serde,
            Map<String, Object> fields,
            Descriptor type,
            ServiceEndpointContext ctx,
            String prefix) {
        String mismatch = RequestShape.firstMismatch(fields, type);
        if (mismatch != null) {
            throw new Rejected(Status.INVALID_ARGUMENT.withDescription(prefix + mismatch));
        }
        requireExactScalars(fields, type, prefix);
        try {
            return serde.deserializeFromMap(ExactScalars.keepUnknownEnumNumbers(fields, type), type, ctx);
        } catch (StatusRuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new Rejected(Status.INVALID_ARGUMENT
                    .withDescription(prefix + "a value does not match the type of its field")
                    .withCause(e));
        }
    }

    /**
     * Refuses a scalar the backend would receive as another value than the one written, which is the
     * one an authorizer saw, an enum name the type does not declare, and a second member of a oneof;
     * see {@link ExactScalars}. A {@code REST_DOWNSTREAM} backend's own spelling of an enum value
     * ({@code originals}, empty for gRPC) is declared too: GraphQL takes it for a parameter.
     */
    public static void requireExactScalars(
            Map<String, Object> fields, Descriptor type, Map<String, Map<String, String>> originals) {
        requireExactScalars(EnumValueTranslator.toProto(fields, type, originals), type, "Request: ");
    }

    static void requireExactScalars(Map<String, Object> fields, Descriptor type, String prefix) {
        String inexact = ExactScalars.find(fields, type);
        if (inexact != null) {
            throw new Rejected(Status.INVALID_ARGUMENT.withDescription(prefix + inexact));
        }
    }

    /** Lets {@link MergeDispatcher} tell the caller's mistake from a source that failed. */
    static final class Rejected extends StatusRuntimeException {
        private static final long serialVersionUID = 1L;

        private Rejected(Status status) {
            super(status);
        }
    }
}
