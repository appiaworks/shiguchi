package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;

/**
 * One failure of an enrichment: the join path where it happened ({@code Order.customer},
 * {@code Order.products.vendor}), the key that failed (null for a missing key) and the cause, such
 * as the {@code StatusRuntimeException} of the backend call. One exception is shared by every item
 * the failed key belongs to.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public class EnrichmentException extends RuntimeException {

    private final String path;
    private final String key;

    public EnrichmentException(String path, String key, String message, Throwable cause) {
        super(message, cause, false, false);
        this.path = path;
        this.key = key;
    }

    /** The join path, from the plan's type: {@code Order.customer}. */
    public String path() {
        return path;
    }

    /** The key whose load failed; null when the key was missing. */
    public String key() {
        return key;
    }
}
