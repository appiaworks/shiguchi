package dev.appiaworks.shiguchi.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.FileDescriptor;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.grpc.GrpcDescriptorCache;
import dev.appiaworks.shiguchi.routing.HttpOperationBinding;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.serde.DynamicProtoSerde;
import dev.appiaworks.shiguchi.serde.SerdeSelector;
import dev.appiaworks.shiguchi.serde.StaticSerdeDetector;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/** An HTTP upstream gets the arguments without the request message being built, so they are checked first. */
@DisplayName("HttpUpstreamDispatcher argument integrity")
class HttpUpstreamDispatcherExactScalarsTest {

    private static final String PKG = "test.exact";
    private static final AtomicInteger HITS = new AtomicInteger();

    private static DisposableServer stub;

    @BeforeAll
    static void startStub() {
        stub = HttpServer.create()
                .port(0)
                .route(r -> r.get("/ping", (req, res) -> {
                    HITS.incrementAndGet();
                    return res.header("Content-Type", "application/json")
                            .sendString(Mono.just("{\"name\":\"ok\",\"kind\":\"ADDED_LATER\"}"));
                }))
                .bindNow();
    }

    @AfterAll
    static void stopStub() {
        stub.disposeNow();
    }

    static Stream<Map<String, Object>> changingArgs() {
        return Stream.of(
                Map.of("id", "007"),
                Map.of("id", "1.0"),
                Map.of("id", 1.5),
                Map.of("id", 4294967301L),
                Map.of("uid", -1),
                Map.of("kind", "all"),
                Map.of("kind", "1"));
    }

    @ParameterizedTest
    @MethodSource("changingArgs")
    @DisplayName("GIVEN an argument the field would hold differently WHEN dispatched SHOULD refuse and send nothing")
    void given_changingArgument_when_dispatched_should_sendNothing(Map<String, Object> args) {
        int before = HITS.get();

        assertThatThrownBy(() -> dispatch(args))
                .isInstanceOfSatisfying(
                        StatusRuntimeException.class,
                        e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT));
        assertThat(HITS.get()).isEqualTo(before);
    }

    @Test
    @DisplayName("GIVEN arguments in plain decimal WHEN dispatched SHOULD reach the upstream")
    void given_plainArguments_when_dispatched_should_reachUpstream() throws Exception {
        int before = HITS.get();

        dispatch(Map.of("id", "7", "uid", 4294967295L));

        assertThat(HITS.get()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("GIVEN a response with an enum name added by the upstream WHEN bound SHOULD still succeed")
    void given_unknownEnumInResponse_when_dispatched_should_succeed() throws Exception {
        com.google.protobuf.Message answer = dispatch(Map.of("kind", "KIND_B"));

        var name = answer.getDescriptorForType().findFieldByName("name");
        assertThat(answer.getField(name)).isEqualTo("ok");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"KIND_B", "beta"})
    @DisplayName("GIVEN the published or the upstream's own spelling of a value WHEN dispatched SHOULD send it")
    void given_eitherSpelling_when_dispatched_should_reachUpstream(String kind) throws Exception {
        int before = HITS.get();

        dispatch(Map.of("kind", kind));

        assertThat(HITS.get()).isEqualTo(before + 1);
    }

    private static com.google.protobuf.Message dispatch(Map<String, Object> args) throws Exception {
        String baseUrl = "http://localhost:" + stub.port();
        RouteDefinition route = RouteDefinition.builder(PKG + ".Svc", "ping", MethodType.UNARY, baseUrl)
                .httpUpstream(baseUrl)
                .httpBinding("GET", "/ping")
                .build();
        ServiceDefinition svc = new ServiceDefinition();
        svc.setName("exact");
        var serde = new SerdeSelector(new StaticSerdeDetector(), new DynamicProtoSerde(new GrpcDescriptorCache()));
        return new HttpUpstreamDispatcher(serde, new GatewayProperties(), Optional.empty(), List.of())
                .dispatchMessage(route, context(svc, route), args, new Metadata())
                .block(Duration.ofSeconds(30));
    }

    private static FieldDescriptorProto.Builder field(String name, int number, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }

    private static ServiceEndpointContext context(ServiceDefinition svc, RouteDefinition route) throws Exception {
        FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                .setName("exact.proto")
                .setPackage(PKG)
                .setSyntax("proto3")
                .addEnumType(com.google.protobuf.DescriptorProtos.EnumDescriptorProto.newBuilder()
                        .setName("Kind")
                        .addValue(com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto.newBuilder()
                                .setName("KIND_A")
                                .setNumber(0))
                        .addValue(com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto.newBuilder()
                                .setName("KIND_B")
                                .setNumber(1)))
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Req")
                        .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_INT32))
                        .addField(field("uid", 2, FieldDescriptorProto.Type.TYPE_UINT32))
                        .addField(field("kind", 3, FieldDescriptorProto.Type.TYPE_ENUM)
                                .setTypeName("." + PKG + ".Kind")))
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Pong")
                        .addField(field("name", 1, FieldDescriptorProto.Type.TYPE_STRING))
                        .addField(field("kind", 2, FieldDescriptorProto.Type.TYPE_ENUM)
                                .setTypeName("." + PKG + ".Kind")))
                .addService(ServiceDescriptorProto.newBuilder()
                        .setName("Svc")
                        .addMethod(MethodDescriptorProto.newBuilder()
                                .setName("ping")
                                .setInputType("." + PKG + ".Req")
                                .setOutputType("." + PKG + ".Pong")))
                .build();
        FileDescriptor file = FileDescriptor.buildFrom(proto, new FileDescriptor[0]);
        var service = file.findServiceByName("Svc");
        var ctx = new ServiceEndpointContext(svc, null);
        ctx.setFileDescriptors(Map.of(file.getName(), file));
        ctx.setServiceByFqn(Map.of(service.getFullName(), service));
        ctx.setMethodByKey(Map.of(service.getFullName() + "/ping", service.findMethodByName("ping")));
        ctx.putHttpBinding("ping", new HttpOperationBinding("GET", "/ping", List.of(), List.of(), false, false, false));
        ctx.addRoute(route);
        ctx.setEnumValueOriginals(Map.of(PKG + ".Kind", Map.of("KIND_A", "alpha", "KIND_B", "beta")));
        return ctx;
    }
}
