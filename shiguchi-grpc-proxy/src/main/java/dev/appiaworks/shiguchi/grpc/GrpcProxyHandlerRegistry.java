package dev.appiaworks.shiguchi.grpc;

import com.google.protobuf.Descriptors.MethodDescriptor;
import com.google.protobuf.Descriptors.ServiceDescriptor;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.HandlerRegistry;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerMethodDefinition;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Dynamic HandlerRegistry that transparently proxies any gRPC call to the
 * downstream service that owns it.
 *
 * For each incoming call the gRPC server asks lookupMethod() with the full method
 * name (e.g. "com.example.SomeService/ListItems"). This registry resolves the
 * matching ServiceEndpointContext from GrpcRouteRegistry and returns a
 * ServerMethodDefinition whose handler bridges the call through to the downstream
 * ManagedChannel.
 *
 * All four gRPC call types (UNARY, SERVER_STREAMING, CLIENT_STREAMING, BIDI_STREAMING)
 * are handled via the same async ServerCall ↔ ClientCall bridge. Flow control is propagated in both
 * directions: the next message is requested from one side only when the other side is ready to take
 * it, so a slow reader slows down the writer instead of filling the proxy's memory.
 *
 * Messages are forwarded as the bytes received: the proxy does not parse them, so whether a payload is
 * valid protobuf is for the backend and the caller to decide.
 *
 * Inbound Metadata is forwarded to the downstream call — authorization tokens, correlation IDs
 * and any custom headers — except {@code x-principal}, which is {@code anonymous} unless the proxy runs in
 * ENFORCE mode, where it is the authenticated caller. In PASSTHROUGH this listener authenticates
 * nobody, so a caller must not be able to name its own principal.
 *
 * Registered as fallbackHandlerRegistry on the gRPC server so it handles all
 * methods not explicitly registered (i.e., everything except the reflection service).
 */
@Component
public class GrpcProxyHandlerRegistry extends HandlerRegistry {

    private static final Logger log = LoggerFactory.getLogger(GrpcProxyHandlerRegistry.class);

    private static final Metadata.Key<String> PRINCIPAL_KEY =
            Metadata.Key.of("x-principal", Metadata.ASCII_STRING_MARSHALLER);

    private final GrpcRouteRegistry registry;
    private final GrpcDescriptorCache descriptorCache;
    // Keyed by context (identity: ServiceEndpointContext does not override equals), then full method
    // name, so that entries of a replaced context are never served for the new one.
    private final Map<ServiceEndpointContext, Map<String, ServerMethodDefinition<byte[], byte[]>>> definitionCache =
            new ConcurrentHashMap<>();

    // Bumped by every invalidate(): a lookup that straddles one must not leave its entry behind.
    private final AtomicLong generation = new AtomicLong();

    public GrpcProxyHandlerRegistry(GrpcRouteRegistry registry, GrpcDescriptorCache descriptorCache) {
        this.registry = registry;
        this.descriptorCache = descriptorCache;
    }

    @Override
    public ServerMethodDefinition<?, ?> lookupMethod(String fullMethodName, String authority) {
        // fullMethodName format: "package.ServiceName/MethodName"
        int slash = fullMethodName.lastIndexOf('/');
        if (slash < 0) return null;

        String serviceFqn = fullMethodName.substring(0, slash);
        String methodName = fullMethodName.substring(slash + 1);

        long startGeneration = generation.get();
        ServiceEndpointContext ctx = registry.contextByServiceFqn(serviceFqn).orElse(null);
        // A REST_DOWNSTREAM context carries synthetic descriptors for GraphQL but has no channel:
        // there is no gRPC backend to proxy to, so the service is not exposed on the proxy port.
        if (ctx != null && ctx.getChannel() == null) return null;
        if (ctx == null) {
            log.debug("No context found for service FQN: {}", serviceFqn);
            return null;
        }

        MethodDescriptor md = ctx.lookupMethod(serviceFqn, methodName).orElse(null);
        // A method hidden by shiguchi.exposure answers like one that does not exist (UNIMPLEMENTED).
        if (md != null && ctx.isMethodHidden(serviceFqn, methodName)) {
            log.debug("Method hidden by exposure tags: {}/{}", serviceFqn, methodName);
            return null;
        }
        if (md == null) {
            log.debug("No method found: {}/{}", serviceFqn, methodName);
            return null;
        }

        ServiceDescriptor sd = ctx.getServiceByFqn().get(serviceFqn);
        ServerMethodDefinition<byte[], byte[]> definition = definitionCache
                .computeIfAbsent(ctx, k -> new ConcurrentHashMap<>())
                .computeIfAbsent(fullMethodName, k -> buildDefinition(sd, md, ctx));
        // An invalidate() ran since this lookup began: ctx may be the replaced one, and nothing would
        // evict its entry again. Drop it; a still-current context is simply rebuilt on the next call.
        if (generation.get() != startGeneration) definitionCache.remove(ctx);
        return definition;
    }

    int cachedContextCount() {
        return definitionCache.size();
    }

    @Override
    public List<ServerServiceDefinition> getServices() {
        return Collections.emptyList();
    }

    /**
     * Evicts all cached ServerMethodDefinitions for the given context.
     * Must be called before replacing the context in GrpcRouteRegistry so that
     * subsequent lookupMethod() calls rebuild definitions against the new context.
     */
    public void invalidate(ServiceEndpointContext oldCtx) {
        if (oldCtx == null) return;
        generation.incrementAndGet();
        definitionCache.remove(oldCtx);
        log.debug("Invalidated definition cache for context {}", oldCtx.target());
    }

    // -------------------------------------------------------------------------

    private ServerMethodDefinition<byte[], byte[]> buildDefinition(
            ServiceDescriptor sd, MethodDescriptor md, ServiceEndpointContext ctx) {

        io.grpc.MethodDescriptor<byte[], byte[]> grpcDesc =
                descriptorCache.resolveRaw(ctx, sd, md, resolveMethodType(md));

        return ServerMethodDefinition.create(
                grpcDesc, (serverCall, inboundHeaders) -> startBridge(serverCall, inboundHeaders, ctx, grpcDesc));
    }

    /**
     * Starts the bidirectional bridge between the inbound ServerCall and a new
     * ClientCall to the downstream channel.
     *
     * Message flow:
     *   inbound caller → ServerCall.Listener.onMessage() → clientCall.sendMessage()
     *   downstream     → ClientCall.Listener.onMessage() → serverCall.sendMessage()
     *
     * Half-close / cancel signals are propagated in the direction they originate.
     *
     * Each direction has at most one message requested and not yet forwarded. After forwarding a
     * message, the next one is requested at once if the receiving call is ready, and otherwise from
     * the receiving call's onReady.
     */
    private ServerCall.Listener<byte[]> startBridge(
            ServerCall<byte[], byte[]> serverCall,
            Metadata inboundHeaders,
            ServiceEndpointContext ctx,
            io.grpc.MethodDescriptor<byte[], byte[]> grpcDesc) {

        AtomicBoolean serverCallClosed = new AtomicBoolean(false);
        // Set when a message was forwarded and the next one has not been requested yet.
        AtomicBoolean wantRequest = new AtomicBoolean(false);
        AtomicBoolean wantResponse = new AtomicBoolean(false);

        ClientCall<byte[], byte[]> clientCall = ctx.getChannel().newCall(grpcDesc, CallOptions.DEFAULT);

        // Forward all inbound metadata to downstream (auth tokens, correlation IDs, etc.), except
        // x-principal: this listener authenticates nobody, so the caller's own claim is replaced.
        Metadata outboundHeaders = new Metadata();
        outboundHeaders.merge(inboundHeaders);
        outboundHeaders.removeAll(PRINCIPAL_KEY);
        // In ENFORCE mode the interceptor has authenticated the caller and put the name on the call's
        // context; otherwise nobody was authenticated.
        String principal = GrpcProxyServerInterceptor.PRINCIPAL.get();
        outboundHeaders.put(PRINCIPAL_KEY, principal != null ? principal : "anonymous");

        clientCall.start(
                new ClientCall.Listener<>() {
                    @Override
                    public void onHeaders(Metadata responseHeaders) {
                        serverCall.sendHeaders(responseHeaders);
                    }

                    @Override
                    public void onMessage(byte[] response) {
                        serverCall.sendMessage(response);
                        wantResponse.set(true);
                        requestIfReady(wantResponse, serverCall.isReady(), clientCall::request);
                    }

                    @Override
                    public void onReady() {
                        requestIfReady(wantRequest, clientCall.isReady(), serverCall::request);
                    }

                    @Override
                    public void onClose(Status status, Metadata trailers) {
                        if (serverCallClosed.compareAndSet(false, true)) {
                            serverCall.close(status, trailers != null ? trailers : new Metadata());
                        }
                    }
                },
                outboundHeaders);

        clientCall.request(1); // prime downstream flow control
        serverCall.request(1); // prime inbound flow control

        if (principal != null) {
            // The token expired: end the call with UNAUTHENTICATED and stop the backend call too.
            io.grpc.Context.current()
                    .addListener(
                            expired -> {
                                if (expired.cancellationCause() == GrpcProxyServerInterceptor.TOKEN_EXPIRED
                                        && serverCallClosed.compareAndSet(false, true)) {
                                    clientCall.cancel("token expired", null);
                                    serverCall.close(
                                            Status.UNAUTHENTICATED.withDescription("The bearer token expired"),
                                            new Metadata());
                                }
                            },
                            Runnable::run);
        }

        return new ServerCall.Listener<>() {
            @Override
            public void onMessage(byte[] request) {
                clientCall.sendMessage(request);
                wantRequest.set(true);
                requestIfReady(wantRequest, clientCall.isReady(), serverCall::request);
            }

            @Override
            public void onReady() {
                requestIfReady(wantResponse, serverCall.isReady(), clientCall::request);
            }

            @Override
            public void onHalfClose() {
                clientCall.halfClose();
            }

            @Override
            public void onCancel() {
                if (serverCallClosed.compareAndSet(false, true)) {
                    clientCall.cancel("upstream cancelled", null);
                }
            }

            @Override
            public void onComplete() {
                // Completed normally — downstream side closes via ClientCall.Listener.onClose
            }
        };
    }

    /**
     * Requests one message if one is wanted and the receiving side is ready. Called after forwarding
     * a message and from onReady, possibly at the same time: the compare-and-set lets one of them win,
     * and setting the flag before reading readiness means a concurrent onReady cannot be missed.
     */
    private static void requestIfReady(AtomicBoolean wanted, boolean ready, IntConsumer request) {
        if (ready && wanted.compareAndSet(true, false)) request.accept(1);
    }

    private static io.grpc.MethodDescriptor.MethodType resolveMethodType(MethodDescriptor md) {
        if (md.isClientStreaming() && md.isServerStreaming()) {
            return io.grpc.MethodDescriptor.MethodType.BIDI_STREAMING;
        }
        if (md.isClientStreaming()) return io.grpc.MethodDescriptor.MethodType.CLIENT_STREAMING;
        if (md.isServerStreaming()) return io.grpc.MethodDescriptor.MethodType.SERVER_STREAMING;
        return io.grpc.MethodDescriptor.MethodType.UNARY;
    }
}
