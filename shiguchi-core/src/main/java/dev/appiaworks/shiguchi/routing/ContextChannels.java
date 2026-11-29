package dev.appiaworks.shiguchi.routing;

import io.grpc.ManagedChannel;
import java.util.function.Consumer;

/**
 * Releases the channel a {@link ServiceEndpointContext} owns once nothing routes to it.
 *
 * <p>Each context owns one channel. A context dropped without shutting its channel down leaves
 * the channel reconnecting in the background until it is garbage-collected, when grpc-java logs
 * {@code ManagedChannelOrphanWrapper: Previous channel ... was not shutdown properly!!!}. Every
 * path that replaces a registered context, or abandons one it built, releases the old channel
 * through here.
 */
public final class ContextChannels {

    private ContextChannels() {}

    /**
     * Gracefully shuts down the channel of {@code previous}, a context that was serving and has
     * just been replaced by {@code current}: new calls are refused, in-flight calls finish. Does
     * nothing when either is {@code null}-channelled, when they are the same context, or when they
     * share the same channel instance (it is still in use). Never blocks.
     */
    public static void releaseReplaced(ServiceEndpointContext previous, ServiceEndpointContext current) {
        if (previous == null || previous == current) return;
        ManagedChannel channel = previous.getChannel();
        if (channel == null) return;
        if (current != null && channel == current.getChannel()) return;
        channel.shutdown();
    }

    /**
     * Immediately shuts down the channel of a context that never served (its registration failed,
     * or it was built only to be compared and discarded). Null-safe.
     */
    public static void releaseUnused(ServiceEndpointContext ctx) {
        releaseUnused(ctx, null);
    }

    /**
     * Like {@link #releaseUnused(ServiceEndpointContext)}, but leaves the channel open when it is
     * the same instance {@code serving} (the context that stays registered) still uses.
     */
    public static void releaseUnused(ServiceEndpointContext ctx, ServiceEndpointContext serving) {
        if (ctx == null || ctx == serving) return;
        ManagedChannel channel = ctx.getChannel();
        if (channel == null) return;
        if (serving != null && channel == serving.getChannel()) return;
        channel.shutdownNow();
    }

    /**
     * Registers a freshly built {@code ctx}, then runs {@code afterRegister} (route publication).
     * Only once both succeed is the context it displaced released, gracefully. If either throws,
     * the displaced context is put back ({@link #rollback}) and {@code ctx}'s channel shut down
     * before the exception propagates, so a failed load neither leaves a channel behind nor leaves
     * the service without the context that was serving it.
     */
    public static void register(
            GrpcRouteRegistry registry, ServiceEndpointContext ctx, Consumer<ServiceEndpointContext> afterRegister) {
        ServiceEndpointContext previous = null;
        try {
            previous = registry.putContext(ctx).orElse(null);
            afterRegister.accept(ctx);
        } catch (RuntimeException | Error e) {
            rollback(registry, ctx, previous);
            throw e;
        }
        releaseReplaced(previous, ctx);
    }

    /**
     * Undoes the registration of {@code failed}: puts {@code previous} back if {@code failed} is
     * still the registered context (removes {@code failed} when {@code previous} is {@code null}),
     * then shuts {@code failed}'s channel down unless {@code previous} shares it.
     */
    public static void rollback(
            GrpcRouteRegistry registry, ServiceEndpointContext failed, ServiceEndpointContext previous) {
        registry.restoreContext(failed, previous);
        releaseUnused(failed, previous);
    }
}
