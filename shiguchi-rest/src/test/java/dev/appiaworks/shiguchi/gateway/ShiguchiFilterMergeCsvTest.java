package dev.appiaworks.shiguchi.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.RestConfig;
import dev.appiaworks.shiguchi.config.RestConfig.PaginationConfig;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.merge.MergeSource;
import dev.appiaworks.shiguchi.merge.MergeSpec;
import dev.appiaworks.shiguchi.rest.CsvRestBodyCodec;
import dev.appiaworks.shiguchi.rest.GrpcPathMatcher;
import dev.appiaworks.shiguchi.rest.GrpcRequestBuilder;
import dev.appiaworks.shiguchi.rest.GrpcResponsePaginationExtractor;
import dev.appiaworks.shiguchi.rest.GrpcStatusMapper;
import dev.appiaworks.shiguchi.rest.MergeDispatcher;
import dev.appiaworks.shiguchi.rest.MergeDispatcher.MergePage;
import dev.appiaworks.shiguchi.rest.ReactiveGrpcDispatcher;
import dev.appiaworks.shiguchi.rest.RestBodyCodec;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.serde.SerdeSelector;
import io.grpc.MethodDescriptor;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

/** A merge route answered as {@code text/csv}: one page of the merged rows, cursor on headers. */
@DisplayName("ShiguchiFilter merge route CSV tests")
class ShiguchiFilterMergeCsvTest {

    private final MergeDispatcher mergeDispatcher = mock(MergeDispatcher.class);
    private ShiguchiFilter withCsv;
    private ShiguchiFilter withoutCodecs;
    private GrpcRequestBuilder requestBuilder;

    @org.junit.jupiter.api.BeforeEach
    void setUp() throws Exception {
        Descriptors.Descriptor row = rowDescriptor();
        Descriptors.MethodDescriptor listMethod =
                row.getFile().findServiceByName("Svc").findMethodByName("List");

        ServiceDefinition svcDef = new ServiceDefinition();
        svcDef.setName("rows");
        svcDef.setBaseUrl("http://rows:8080");
        ServiceEndpointContext ctx = new ServiceEndpointContext(svcDef, null);
        ctx.setMethodByKey(Map.of("t.Svc/List", listMethod));

        RouteDefinition source = RouteDefinition.builder("t.Svc", "List", MethodDescriptor.MethodType.UNARY, "")
                .build();
        RouteDefinition merged = RouteDefinition.builder("t.Merged", "ListAll", MethodDescriptor.MethodType.UNARY, "")
                .httpBinding("GET", "/rows")
                .mergeSpec(new MergeSpec(
                        List.of(new MergeSource("", "t.Svc", "List", true), new MergeSource("", "t.Svc", "List", true)),
                        "",
                        null,
                        null,
                        0))
                .build();
        ctx.addRoute(source);
        ctx.addRoute(merged);
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        registry.registerContext(ctx);

        when(mergeDispatcher.rowType(any())).thenReturn(row);
        when(mergeDispatcher.dispatch(any(), any(), any()))
                .thenReturn(Mono.just(new MergePage(List.of(), "next-tok", 7)));
        when(mergeDispatcher.toMaps(any(), any(), any()))
                .thenReturn(List.of(Map.of("id", "1", "name", "a"), Map.of("id", "2", "name", "b")));

        withCsv = filter(registry, List.of(new CsvRestBodyCodec(true)));
        withoutCodecs = filter(registry, List.of());
    }

    @Test
    @DisplayName(
            "GIVEN a merge route and Accept text/csv WHEN filter called SHOULD answer a header and one row per record")
    void given_mergeRouteAndCsvAccept_when_filter_should_answerCsvPage() {
        var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/rows").header("Accept", "text/csv").build());

        withCsv.filter(exchange, ex -> Mono.error(new AssertionError("not a passthrough")))
                .block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(exchange.getResponse().getHeaders().getContentType().toString())
                .startsWith("text/csv");
        assertThat(lines(exchange)).containsExactly("id,name", "1,a", "2,b");
        assertThat(exchange.getResponse().getHeaders().getFirst("X-Next-Page-Token"))
                .isEqualTo("next-tok");
        assertThat(exchange.getResponse().getHeaders().getFirst("X-Total-Count"))
                .isEqualTo("7");
    }

    @Test
    @DisplayName("GIVEN a two-source merge WHEN requested SHOULD bind the parameters to the second source too")
    void given_twoSourceMerge_when_requested_should_bindSecondSource() {
        var exchange =
                MockServerWebExchange.from(MockServerHttpRequest.get("/rows").build());

        withoutCodecs
                .filter(exchange, ex -> Mono.error(new AssertionError("not a passthrough")))
                .block();

        verify(requestBuilder).bindSources(any(), any(), any(), any());
    }

    @Test
    @DisplayName("GIVEN ?fields=name WHEN merge CSV requested SHOULD narrow the columns to that field")
    void given_fieldsMask_when_mergeCsvRequested_should_narrowColumns() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/rows?fields=name")
                .header("Accept", "text/csv")
                .build());

        withCsv.filter(exchange, ex -> Mono.error(new AssertionError("not a passthrough")))
                .block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(lines(exchange)).containsExactly("name", "a", "b");
    }

    @Test
    @DisplayName(
            "GIVEN no CSV codec registered WHEN merge route asked for text/csv SHOULD keep the JSON path and not touch the CSV encoder")
    void given_noCsvCodec_when_mergeRouteAsksCsv_should_keepJsonPath() {
        var exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/rows").header("Accept", "text/csv").build());

        withoutCodecs
                .filter(exchange, ex -> Mono.error(new AssertionError("not a passthrough")))
                .block();

        assertThat(String.valueOf(exchange.getResponse().getHeaders().getContentType()))
                .doesNotContain("text/csv");
        verify(mergeDispatcher, never()).rowType(any());
        verify(mergeDispatcher, never()).toMaps(any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"application/json", "text/csv"})
    @DisplayName("GIVEN a body ambiguous only for the second merge source WHEN posted SHOULD answer 400")
    void given_bodyAmbiguousForSecondSource_when_merged_should_answer400(String accept) throws Exception {
        Descriptors.Descriptor row = rowDescriptor();
        var service = row.getFile().findServiceByName("Svc");
        ServiceDefinition svcDef = new ServiceDefinition();
        svcDef.setName("rows");
        svcDef.setBaseUrl("http://rows:8080");
        ServiceEndpointContext ctx = new ServiceEndpointContext(svcDef, null);
        ctx.setMethodByKey(
                Map.of("t.Svc/List", service.findMethodByName("List"), "t.Svc/Find", service.findMethodByName("Find")));
        for (String method : List.of("List", "Find")) {
            ctx.addRoute(RouteDefinition.builder("t.Svc", method, MethodDescriptor.MethodType.UNARY, "")
                    .build());
        }
        ctx.addRoute(RouteDefinition.builder("t.Merged", "Search", MethodDescriptor.MethodType.UNARY, "")
                .httpBinding("POST", "/search")
                .mergeSpec(new MergeSpec(
                        List.of(new MergeSource("", "t.Svc", "List", true), new MergeSource("", "t.Svc", "Find", true)),
                        "",
                        null,
                        null,
                        0))
                .build());
        GrpcRouteRegistry registry = new GrpcRouteRegistry();
        registry.registerContext(ctx);
        ShiguchiFilter filter = filter(registry, List.of(new CsvRestBodyCodec(true)), new GrpcRequestBuilder());
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/search")
                .header("Content-Type", "application/json")
                .header("Accept", accept)
                .body("{\"user_id\":\"a\",\"userId\":\"b\"}"));

        filter.filter(exchange, ex -> Mono.error(new AssertionError("not a passthrough")))
                .block();

        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verify(mergeDispatcher, never()).dispatch(any(), any(), any());
    }

    private static List<String> lines(MockServerWebExchange exchange) {
        String body = exchange.getResponse().getBodyAsString().block();
        return List.of(body.trim().split("\\r?\\n"));
    }

    private ShiguchiFilter filter(GrpcRouteRegistry registry, List<RestBodyCodec> codecs) {
        requestBuilder = mock(GrpcRequestBuilder.class);
        try {
            when(requestBuilder.buildRequestMap(any(), any(), any(), any())).thenReturn(Map.of());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return filter(registry, codecs, requestBuilder);
    }

    private ShiguchiFilter filter(GrpcRouteRegistry registry, List<RestBodyCodec> codecs, GrpcRequestBuilder builder) {
        GatewayProperties props = new GatewayProperties();
        RestConfig rest = new RestConfig();
        PaginationConfig pagination = new PaginationConfig();
        pagination.setNextPageTokenHeader("X-Next-Page-Token");
        pagination.setTotalCountHeader("X-Total-Count");
        rest.setPagination(pagination);
        props.setRest(rest);

        GatewayAuthorizationEnforcer authEnforcer = mock(GatewayAuthorizationEnforcer.class);
        when(authEnforcer.enforce(any(), any(), any(), any(), any())).thenReturn(Mono.empty());
        GrpcMetadataPopulator metadataPopulator = mock(GrpcMetadataPopulator.class);
        when(metadataPopulator.build(any(), any())).thenReturn(Mono.just(new io.grpc.Metadata()));
        GatewayErrorRenderer errorRenderer = mock(GatewayErrorRenderer.class);
        when(errorRenderer.render(any(), any(), any())).thenReturn("err".getBytes());
        when(errorRenderer.render(any(), any(), any(GatewayErrorDetails.class), any()))
                .thenReturn("err".getBytes());
        when(errorRenderer.contentType()).thenReturn(org.springframework.http.MediaType.APPLICATION_JSON);

        return new ShiguchiFilter(
                registry,
                new GrpcPathMatcher(),
                mock(ReactiveGrpcDispatcher.class),
                metadataPopulator,
                authEnforcer,
                (GrpcStatusMapper) new dev.appiaworks.shiguchi.rest.DefaultGrpcStatusMapper(),
                mock(GrpcResponsePaginationExtractor.class),
                errorRenderer,
                mergeDispatcher,
                builder,
                mock(SerdeSelector.class),
                props,
                codecs);
    }

    /** {@code t.Row { int64 id = 1; string name = 2; }} and {@code t.Svc.List(Row) returns (Row)}. */
    private static Descriptors.Descriptor rowDescriptor() throws Descriptors.DescriptorValidationException {
        FileDescriptorProto file = FileDescriptorProto.newBuilder()
                .setName("t.proto")
                .setPackage("t")
                .setSyntax("proto3")
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Row")
                        .addField(FieldDescriptorProto.newBuilder()
                                .setName("id")
                                .setNumber(1)
                                .setType(FieldDescriptorProto.Type.TYPE_INT64)
                                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL))
                        .addField(FieldDescriptorProto.newBuilder()
                                .setName("name")
                                .setNumber(2)
                                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)))
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Query")
                        .addField(FieldDescriptorProto.newBuilder()
                                .setName("user_id")
                                .setNumber(1)
                                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)))
                .addService(ServiceDescriptorProto.newBuilder()
                        .setName("Svc")
                        .addMethod(MethodDescriptorProto.newBuilder()
                                .setName("List")
                                .setInputType(".t.Row")
                                .setOutputType(".t.Row"))
                        .addMethod(MethodDescriptorProto.newBuilder()
                                .setName("Find")
                                .setInputType(".t.Query")
                                .setOutputType(".t.Row")))
                .build();
        return Descriptors.FileDescriptor.buildFrom(file, new Descriptors.FileDescriptor[0])
                .findMessageTypeByName("Row");
    }
}
