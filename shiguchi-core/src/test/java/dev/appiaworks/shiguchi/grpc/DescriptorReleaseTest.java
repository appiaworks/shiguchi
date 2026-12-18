package dev.appiaworks.shiguchi.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.type.LatLng;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.serde.DynamicProtoSerde;
import dev.appiaworks.shiguchi.serde.StaticSerdeDetector;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A schema reload builds a new context with new descriptor instances; once the old context is gone,
 * the gateway's long-lived caches must not keep its descriptors.
 */
class DescriptorReleaseTest {

    @Test
    @DisplayName("GIVEN a schema no cache saw WHEN its context is dropped SHOULD be collected (control)")
    void givenNoCache_whenContextDropped_shouldCollectDescriptors() throws Exception {
        assertThat(released(dynamicSchema(), "Ping", (ctx, fd) -> {}, () -> {})).isTrue();
    }

    @Test
    @DisplayName("GIVEN a cached call descriptor WHEN its context is replaced SHOULD release the old marshallers")
    void givenDescriptorCache_whenContextReplaced_shouldReleaseDescriptors() throws Exception {
        GrpcDescriptorCache cache = new GrpcDescriptorCache();

        boolean released = released(
                dynamicSchema(),
                "Ping",
                (ctx, fd) -> {
                    var service = fd.findServiceByName("Pinger");
                    cache.resolve(
                            ctx, service, service.findMethodByName("Send"), io.grpc.MethodDescriptor.MethodType.UNARY);
                },
                cache::contextCacheSize);

        assertThat(released).isTrue();
    }

    @Test
    @DisplayName("GIVEN a scanned dynamic-only schema WHEN its context is replaced SHOULD release its descriptors")
    void givenStaticSerdeDetector_whenDynamicContextReplaced_shouldReleaseDescriptors() throws Exception {
        StaticSerdeDetector detector = new StaticSerdeDetector();

        assertThat(released(dynamicSchema(), "Ping", (ctx, fd) -> detector.scan(ctx), () -> {}))
                .isTrue();
    }

    @Test
    @DisplayName(
            "GIVEN a schema served by a compiled class WHEN its context is replaced SHOULD release its descriptors")
    void givenStaticSerdeDetector_whenCompiledContextReplaced_shouldReleaseDescriptors() throws Exception {
        StaticSerdeDetector detector = new StaticSerdeDetector();
        FileDescriptorSet latLng = FileDescriptorSet.newBuilder()
                .addFile(LatLng.getDescriptor().getFile().toProto())
                .build();

        boolean released = released(
                latLng,
                "LatLng",
                (ctx, fd) -> {
                    detector.scan(ctx);
                    Assumptions.assumeTrue(
                            detector.isRegistered(fd.findMessageTypeByName("LatLng")),
                            "the compiled-class tier needs Java 25+");
                },
                () -> {});

        assertThat(released).isTrue();
    }

    /**
     * Whether the descriptors built for a context are collectable once {@code use} has seen them and
     * the context is gone. {@code maintain} runs a cache's pending clean-up.
     */
    private static boolean released(
            FileDescriptorSet fds,
            String message,
            BiConsumer<ServiceEndpointContext, FileDescriptor> use,
            Runnable maintain)
            throws Exception {
        WeakReference<Descriptor> old = loadAndUse(fds, message, use);
        for (int i = 0; i < 100 && old.get() != null; i++) {
            System.gc();
            maintain.run();
            Thread.sleep(20);
        }
        return old.get() == null;
    }

    /** In its own frame, so no local keeps the context or its descriptors alive. */
    private static WeakReference<Descriptor> loadAndUse(
            FileDescriptorSet fds, String message, BiConsumer<ServiceEndpointContext, FileDescriptor> use)
            throws Exception {
        Map<String, FileDescriptor> files = new DynamicProtoSerde(new GrpcDescriptorCache()).buildFileDescriptors(fds);
        ServiceEndpointContext ctx = new ServiceEndpointContext(null, null);
        ctx.setFileDescriptors(files);
        FileDescriptor fd = files.values().iterator().next();
        use.accept(ctx, fd);
        return new WeakReference<>(fd.findMessageTypeByName(message));
    }

    private static FileDescriptorSet dynamicSchema() {
        return FileDescriptorSet.newBuilder()
                .addFile(FileDescriptorProto.newBuilder()
                        .setName("release.proto")
                        .setPackage("release")
                        .setSyntax("proto3")
                        .addMessageType(DescriptorProto.newBuilder().setName("Ping"))
                        .addService(ServiceDescriptorProto.newBuilder()
                                .setName("Pinger")
                                .addMethod(MethodDescriptorProto.newBuilder()
                                        .setName("Send")
                                        .setInputType(".release.Ping")
                                        .setOutputType(".release.Ping"))))
                .build();
    }
}
