package dev.appiaworks.shiguchi.grpc;

import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import io.grpc.reflection.v1.ErrorResponse;
import io.grpc.reflection.v1.FileDescriptorResponse;
import io.grpc.reflection.v1.ListServiceResponse;
import io.grpc.reflection.v1.ServerReflectionGrpc;
import io.grpc.reflection.v1.ServerReflectionRequest;
import io.grpc.reflection.v1.ServerReflectionResponse;
import io.grpc.reflection.v1.ServiceResponse;
import io.grpc.stub.StreamObserver;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.stream.Collectors;

/**
 * gRPC reflection service that aggregates descriptors from all downstream services.
 *
 * Handles listServices, fileContainingSymbol, and fileByFilename requests by
 * combining state from all ServiceEndpointContexts in GrpcRouteRegistry.
 * Duplicate proto files (e.g. google/protobuf/timestamp.proto) are deduplicated
 * by filename — the first context that provides the file wins.
 *
 * Registered as an explicit service on the gRPC proxy server so tools like
 * grpcurl, Postman, and grpcui can discover the full combined schema.
 *
 * Deliberately not a bean: it is a {@code BindableService}, so a Spring gRPC server in the same
 * application would serve it next to its own reflection service and fail on the duplicate.
 * {@link GrpcProxyServer} creates it.
 */
public class GrpcReflectionAggregator extends ServerReflectionGrpc.ServerReflectionImplBase {

    private static final int STATUS_NOT_FOUND = io.grpc.Status.Code.NOT_FOUND.value();
    private static final int STATUS_UNIMPLEMENTED = io.grpc.Status.Code.UNIMPLEMENTED.value();

    private final GrpcRouteRegistry registry;

    /** What reflection may show of a context with methods hidden by {@code shiguchi.exposure}. */
    private final Map<ServiceEndpointContext, HiddenReflectionView> hiddenViews =
            java.util.Collections.synchronizedMap(new WeakHashMap<>());

    public GrpcReflectionAggregator(GrpcRouteRegistry registry) {
        this.registry = registry;
    }

    @Override
    public StreamObserver<ServerReflectionRequest> serverReflectionInfo(
            StreamObserver<ServerReflectionResponse> responseObserver) {

        return new StreamObserver<>() {
            @Override
            public void onNext(ServerReflectionRequest request) {
                ServerReflectionResponse response = switch (request.getMessageRequestCase()) {
                    case LIST_SERVICES -> handleListServices(request);
                    case FILE_CONTAINING_SYMBOL -> handleFileContainingSymbol(request);
                    case FILE_BY_FILENAME -> handleFileByFilename(request);
                    default ->
                        errorResponse(
                                request,
                                STATUS_UNIMPLEMENTED,
                                "Request type not supported: " + request.getMessageRequestCase());
                };
                responseObserver.onNext(response);
            }

            @Override
            public void onError(Throwable t) {
                responseObserver.onError(t);
            }

            @Override
            public void onCompleted() {
                responseObserver.onCompleted();
            }
        };
    }

    // -------------------------------------------------------------------------

    private ServerReflectionResponse handleListServices(ServerReflectionRequest request) {
        List<ServiceResponse> services = registry.allContexts().stream()
                .flatMap(ctx -> visibleServices(ctx).stream())
                .distinct()
                .map(fqn -> ServiceResponse.newBuilder().setName(fqn).build())
                .collect(Collectors.toList());

        return ServerReflectionResponse.newBuilder()
                .setValidHost(request.getHost())
                .setOriginalRequest(request)
                .setListServicesResponse(
                        ListServiceResponse.newBuilder().addAllService(services).build())
                .build();
    }

    private ServerReflectionResponse handleFileContainingSymbol(ServerReflectionRequest request) {
        String symbol = request.getFileContainingSymbol();
        ServiceEndpointContext ctx = index().symbolOwners().get(symbol);
        if (ctx != null) {
            return fileDescriptorSetResponse(request, ctx);
        }
        return errorResponse(request, STATUS_NOT_FOUND, "Symbol not found: " + symbol);
    }

    private ServerReflectionResponse handleFileByFilename(ServerReflectionRequest request) {
        String filename = request.getFileByFilename();
        FileDescriptorProto fdp = index().files().get(filename);
        if (fdp == null) {
            return errorResponse(request, STATUS_NOT_FOUND, "File not found: " + filename);
        }
        return ServerReflectionResponse.newBuilder()
                .setValidHost(request.getHost())
                .setOriginalRequest(request)
                .setFileDescriptorResponse(FileDescriptorResponse.newBuilder()
                        .addFileDescriptorProto(fdp.toByteString())
                        .build())
                .build();
    }

    // -------------------------------------------------------------------------

    private ServerReflectionResponse fileDescriptorSetResponse(
            ServerReflectionRequest request, ServiceEndpointContext ctx) {

        FileDescriptorResponse.Builder builder = FileDescriptorResponse.newBuilder();
        for (FileDescriptorProto fdp : visibleFiles(ctx)) {
            builder.addFileDescriptorProto(fdp.toByteString());
        }
        return ServerReflectionResponse.newBuilder()
                .setValidHost(request.getHost())
                .setOriginalRequest(request)
                .setFileDescriptorResponse(builder.build())
                .build();
    }

    /**
     * What the lookups need, derived from every context once per registry generation: the files by
     * name (the first context providing one wins) and the context owning each symbol (likewise).
     */
    private record ReflectionIndex(
            Object generation,
            Map<String, FileDescriptorProto> files,
            Map<String, ServiceEndpointContext> symbolOwners) {}

    private volatile ReflectionIndex cachedIndex;

    private ReflectionIndex index() {
        // Read the generation before the contexts: a change in between leaves a stale tag, so the
        // next call rebuilds rather than serving an index newer than its tag claims.
        Object generation = registry.snapshot();
        ReflectionIndex current = cachedIndex;
        if (current != null && current.generation() == generation) {
            return current;
        }
        Map<String, FileDescriptorProto> files = new LinkedHashMap<>();
        Map<String, ServiceEndpointContext> owners = new java.util.HashMap<>();
        for (ServiceEndpointContext ctx : registry.allContexts()) {
            if (ctx.getRawDescriptorSet() == null) continue;
            for (FileDescriptorProto fdp : visibleFiles(ctx)) {
                files.putIfAbsent(fdp.getName(), fdp);
            }
            HiddenReflectionView view = hiddenView(ctx);
            if (view != null) {
                view.services().forEach(n -> owners.putIfAbsent(n, ctx));
                view.types().forEach(n -> owners.putIfAbsent(n, ctx));
            } else {
                ctx.getServiceByFqn().keySet().forEach(n -> owners.putIfAbsent(n, ctx));
                ctx.getFileDescriptors().values().forEach(fd -> {
                    fd.getMessageTypes().forEach(mt -> owners.putIfAbsent(mt.getFullName(), ctx));
                    fd.getEnumTypes().forEach(et -> owners.putIfAbsent(et.getFullName(), ctx));
                });
            }
        }
        ReflectionIndex built = new ReflectionIndex(generation, files, owners);
        cachedIndex = built;
        return built;
    }

    private java.util.Collection<String> visibleServices(ServiceEndpointContext ctx) {
        HiddenReflectionView view = hiddenView(ctx);
        return view != null ? view.services() : ctx.getServiceByFqn().keySet();
    }

    private List<FileDescriptorProto> visibleFiles(ServiceEndpointContext ctx) {
        HiddenReflectionView view = hiddenView(ctx);
        return view != null ? view.files() : ctx.getRawDescriptorSet().getFileList();
    }

    /** The filtered view of a context, or null when nothing in it is hidden. */
    private HiddenReflectionView hiddenView(ServiceEndpointContext ctx) {
        if (!ctx.hasHiddenMethods() || ctx.getRawDescriptorSet() == null) return null;
        return hiddenViews.computeIfAbsent(
                ctx, c -> HiddenReflectionView.of(c.getRawDescriptorSet(), c.getHiddenMethods()));
    }

    private static ServerReflectionResponse errorResponse(ServerReflectionRequest request, int code, String message) {
        return ServerReflectionResponse.newBuilder()
                .setValidHost(request.getHost())
                .setOriginalRequest(request)
                .setErrorResponse(ErrorResponse.newBuilder()
                        .setErrorCode(code)
                        .setErrorMessage(message)
                        .build())
                .build();
    }
}
