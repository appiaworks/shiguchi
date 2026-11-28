package dev.appiaworks.shiguchi.graphql.starter;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldOptions;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodOptions;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import dev.appiaworks.shiguchi.graphql.DataLoaderCaches;
import dev.appiaworks.shiguchi.graphql.EnrichResult;
import dev.appiaworks.shiguchi.graphql.Enricher;
import dev.appiaworks.shiguchi.graphql.EnrichmentPlan;
import dev.appiaworks.shiguchi.proto.FieldRule;
import dev.appiaworks.shiguchi.proto.GraphQlProto;
import dev.appiaworks.shiguchi.proto.GraphQlRule;
import dev.appiaworks.shiguchi.proto.GraphQlRule.Op;
import dev.appiaworks.shiguchi.serde.DynamicMessageMarshaller;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.ServerCalls;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Enrichment in an application with no web server, as a stream consumer runs it: a Kafka-like batch
 * of JSON records goes through the autoconfigured {@link Enricher} over a real in-process gRPC
 * backend, one batch call per join, metadata forwarded, and a second batch served from the
 * per-type cache.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
            "shiguchi.ui.enabled=false",
            "shiguchi.openapi.enabled=false",
            "shiguchi.graphql.data-loader.cache.Customer.ttl=10m"
        })
@DisplayName("Enrichment in a headless application end to end (Boot 4)")
class GraphQlEnrichmentHeadlessEndToEndTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {}

    private static final FileDescriptor FILE = buildFile();
    private static final Descriptor ORDER = FILE.findMessageTypeByName("Order");
    private static final Descriptor ORDERS = FILE.findMessageTypeByName("Orders");
    private static final Descriptor LIST_REQUEST = FILE.findMessageTypeByName("ListRequest");
    private static final Descriptor CUSTOMER = FILE.findMessageTypeByName("Customer");
    private static final Descriptor CUSTOMERS = FILE.findMessageTypeByName("Customers");
    private static final Descriptor GET_CUSTOMERS_REQUEST = FILE.findMessageTypeByName("GetCustomersRequest");
    private static final List<List<String>> BATCH_CALLS = new CopyOnWriteArrayList<>();
    /** The metadata each backend method last received, by full method name. */
    private static final Map<String, Metadata> SEEN = new ConcurrentHashMap<>();

    private static final Server BACKEND = startBackend();
    private static final Path PB_FILE = writeDescriptorSet();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("shiguchi.services[0].name", () -> "shop");
        registry.add("shiguchi.services[0].mode", () -> "PB_FILE");
        registry.add("shiguchi.services[0].pb-descriptor-path", () -> PB_FILE.toString());
        registry.add("shiguchi.services[0].host", () -> "localhost");
        registry.add("shiguchi.services[0].port", () -> BACKEND.getPort());
    }

    @AfterAll
    static void stop() throws IOException {
        BACKEND.shutdownNow();
        Files.deleteIfExists(PB_FILE);
    }

    @Autowired
    private ApplicationContext context;

    @Autowired
    private Enricher enricher;

    @Autowired
    private DataLoaderCaches caches;

    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void reset() {
        BATCH_CALLS.clear();
        SEEN.clear();
        caches.evictAll("Customer");
    }

    /** What a Kafka poll hands over: one JSON value per record. */
    private static List<String> records(int from, int to) {
        List<String> values = new ArrayList<>();
        for (int n = from; n <= to; n++) {
            values.add("{\"id\":\"order-" + n + "\",\"customerId\":\"cust-" + (n % 3 + 1) + "\"}");
        }
        return values;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parse(List<String> values) {
        return values.stream()
                .map(v -> (Map<String, Object>) json.readValue(v, Map.class))
                .toList();
    }

    @Test
    @DisplayName("GIVEN webEnvironment NONE WHEN the context starts SHOULD run without a web server and expose the"
            + " Enricher and DataLoaderCaches beans")
    void given_headlessApp_when_started_should_haveNoWebServer() {
        assertThat(context.getClass().getName()).doesNotContain("Web");
        assertThat(context.getEnvironment().getProperty("spring.cloud.gateway.server.webflux.enabled"))
                .isEqualTo("false");
        assertThat(caches.isCached("Customer")).isTrue();
        assertThat(caches.isCached("Order")).isFalse();
    }

    @Test
    @DisplayName("GIVEN a batch of six JSON records over three customers WHEN enriched SHOULD join every customer from"
            + " one batch call carrying the metadata, and serve the next batch from the cache")
    void given_kafkaLikeBatch_when_enriched_should_batchOnceAndCache() throws Exception {
        EnrichmentPlan plan = enricher.plan("Order")
                .include("id")
                .join("customer", c -> c.include("id", "name"))
                .build();
        Metadata md = new Metadata();
        md.put(Metadata.Key.of("x-tenant", Metadata.ASCII_STRING_MARSHALLER), "acme");

        EnrichResult result = enricher.enrich(plan, parse(records(1, 6)), md).block(Duration.ofSeconds(30));

        assertThat(result.failures()).isEmpty();
        assertThat(result.items()).hasSize(6);
        assertThat(json.writeValueAsString(result.items().get(0)))
                .isEqualTo("{\"id\":\"order-1\",\"customer\":{\"id\":\"cust-2\",\"name\":\"Customer cust-2\"}}");
        for (int i = 0; i < 6; i++) {
            Map<?, ?> customer = (Map<?, ?>) result.items().get(i).get("customer");
            assertThat(customer.get("id")).isEqualTo("cust-" + ((i + 1) % 3 + 1));
        }
        assertThat(BATCH_CALLS).hasSize(1);
        assertThat(BATCH_CALLS.get(0)).containsExactlyInAnyOrder("cust-1", "cust-2", "cust-3");
        assertThat(SEEN.get("rel.Shop/GetCustomers").get(Metadata.Key.of("x-tenant", Metadata.ASCII_STRING_MARSHALLER)))
                .isEqualTo("acme");

        BATCH_CALLS.clear();
        EnrichResult next = enricher.enrich(plan, parse(records(7, 12)), md).block(Duration.ofSeconds(30));
        assertThat(next.failures()).isEmpty();
        assertThat(BATCH_CALLS).as("every customer cached by the first batch").isEmpty();
        assertThat(((Map<?, ?>) next.items().get(5).get("customer")).get("name"))
                .isEqualTo("Customer cust-1");
    }

    @Test
    @DisplayName("GIVEN the selection form WHEN enriched with a blank key SHOULD skip it and call the backend once")
    void given_selectionWithBlankKey_when_enriched_should_skipIt() {
        EnrichmentPlan plan = enricher.fromSelection("Order", "{ id customer { name } }");
        List<String> values = new ArrayList<>(records(1, 2));
        values.add("{\"id\":\"order-x\",\"customerId\":\"  \"}");

        EnrichResult result = enricher.enrich(plan, parse(values)).block(Duration.ofSeconds(30));

        assertThat(result.failures()).isEmpty();
        assertThat(result.items().get(2).get("customer")).isNull();
        assertThat(BATCH_CALLS).hasSize(1);
        assertThat(BATCH_CALLS.get(0)).containsExactlyInAnyOrder("cust-2", "cust-3");
    }

    // ------------------------------------------------------------------ fixtures

    /**
     * rel.Shop/ListOrders(ListRequest{count, same_customer}) returns Orders{items: Order{id, customer_id
     * -> Customer}}, bound as query orders; rel.Shop/GetCustomers(ids) returns Customers{items}, the
     * loader for Customer.
     */
    private static FileDescriptor buildFile() {
        try {
            FieldOptions idKey = FieldOptions.newBuilder()
                    .setExtension(
                            GraphQlProto.field,
                            FieldRule.newBuilder().setId(true).setBatchKey(true).build())
                    .build();
            FieldOptions resolvesCustomer = FieldOptions.newBuilder()
                    .setExtension(
                            GraphQlProto.field,
                            FieldRule.newBuilder()
                                    .setId(true)
                                    .addResolvesType("Customer")
                                    .build())
                    .build();
            FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                    .setName("rel/shop.proto")
                    .setSyntax("proto3")
                    .setPackage("rel")
                    .addDependency("shiguchi/graphql.proto")
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Customer")
                            .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_STRING, null)
                                    .setOptions(idKey))
                            .addField(field("name", 2, FieldDescriptorProto.Type.TYPE_STRING, null)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Order")
                            .addField(field("id", 1, FieldDescriptorProto.Type.TYPE_STRING, null))
                            .addField(field("customer_id", 2, FieldDescriptorProto.Type.TYPE_STRING, null)
                                    .setJsonName("customerId")
                                    .setOptions(resolvesCustomer)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("ListRequest")
                            .addField(field("count", 1, FieldDescriptorProto.Type.TYPE_INT32, null))
                            .addField(field("same_customer", 2, FieldDescriptorProto.Type.TYPE_BOOL, null)
                                    .setJsonName("sameCustomer")))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Orders")
                            .addField(field("items", 1, FieldDescriptorProto.Type.TYPE_MESSAGE, ".rel.Order")
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("GetCustomersRequest")
                            .addField(field("ids", 1, FieldDescriptorProto.Type.TYPE_STRING, null)
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)))
                    .addMessageType(DescriptorProto.newBuilder()
                            .setName("Customers")
                            .addField(field("items", 1, FieldDescriptorProto.Type.TYPE_MESSAGE, ".rel.Customer")
                                    .setLabel(FieldDescriptorProto.Label.LABEL_REPEATED)))
                    .addService(ServiceDescriptorProto.newBuilder()
                            .setName("Shop")
                            .addMethod(MethodDescriptorProto.newBuilder()
                                    .setName("ListOrders")
                                    .setInputType(".rel.ListRequest")
                                    .setOutputType(".rel.Orders")
                                    .setOptions(MethodOptions.newBuilder()
                                            .setExtension(
                                                    GraphQlProto.graphql,
                                                    GraphQlRule.newBuilder()
                                                            .setName("orders")
                                                            .setType(Op.QUERY)
                                                            .build())))
                            .addMethod(MethodDescriptorProto.newBuilder()
                                    .setName("GetCustomers")
                                    .setInputType(".rel.GetCustomersRequest")
                                    .setOutputType(".rel.Customers")
                                    .setOptions(MethodOptions.newBuilder()
                                            .setExtension(
                                                    GraphQlProto.graphql,
                                                    GraphQlRule.newBuilder()
                                                            .setName("customers")
                                                            .setType(Op.QUERY)
                                                            .setLoaderFor("Customer")
                                                            .setLoaderIdsField("ids")
                                                            .setLoaderResultField("items")
                                                            .build()))))
                    .build();
            return FileDescriptor.buildFrom(proto, new FileDescriptor[] {GraphQlProto.getDescriptor()});
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static FieldDescriptorProto.Builder field(
            String name, int number, FieldDescriptorProto.Type type, String typeName) {
        FieldDescriptorProto.Builder b = FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
        if (typeName != null) b.setTypeName(typeName);
        return b;
    }

    private static Path writeDescriptorSet() {
        try {
            Path path = Files.createTempFile("rel-shop", ".pb");
            FileDescriptorSet set = FileDescriptorSet.newBuilder()
                    .addFile(DescriptorProtos.getDescriptor().toProto())
                    .addFile(GraphQlProto.getDescriptor().toProto())
                    .addFile(FILE.toProto())
                    .build();
            Files.write(path, set.toByteArray());
            return path;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static DynamicMessage customer(String id) {
        return DynamicMessage.newBuilder(CUSTOMER)
                .setField(CUSTOMER.findFieldByName("id"), id)
                .setField(CUSTOMER.findFieldByName("name"), "Customer " + id)
                .build();
    }

    private static Server startBackend() {
        var list = io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(MethodType.UNARY)
                .setFullMethodName("rel.Shop/ListOrders")
                .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(LIST_REQUEST))
                .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(ORDERS))
                .build();
        var customers = io.grpc.MethodDescriptor.<DynamicMessage, DynamicMessage>newBuilder()
                .setType(MethodType.UNARY)
                .setFullMethodName("rel.Shop/GetCustomers")
                .setRequestMarshaller(DynamicMessageMarshaller.forDescriptor(GET_CUSTOMERS_REQUEST))
                .setResponseMarshaller(DynamicMessageMarshaller.forDescriptor(CUSTOMERS))
                .build();
        ServerServiceDefinition service = ServerServiceDefinition.builder("rel.Shop")
                .addMethod(list, ServerCalls.asyncUnaryCall((request, observer) -> {
                    int count = (Integer) request.getField(LIST_REQUEST.findFieldByName("count"));
                    boolean same = (Boolean) request.getField(LIST_REQUEST.findFieldByName("same_customer"));
                    DynamicMessage.Builder orders = DynamicMessage.newBuilder(ORDERS);
                    for (int n = 1; n <= count; n++) {
                        orders.addRepeatedField(
                                ORDERS.findFieldByName("items"),
                                DynamicMessage.newBuilder(ORDER)
                                        .setField(ORDER.findFieldByName("id"), "order-" + n)
                                        .setField(ORDER.findFieldByName("customer_id"), "cust-" + (same ? 1 : n))
                                        .build());
                    }
                    observer.onNext(orders.build());
                    observer.onCompleted();
                }))
                .addMethod(customers, ServerCalls.asyncUnaryCall((request, observer) -> {
                    @SuppressWarnings("unchecked")
                    List<String> ids = (List<String>) request.getField(GET_CUSTOMERS_REQUEST.findFieldByName("ids"));
                    BATCH_CALLS.add(List.copyOf(ids));
                    DynamicMessage.Builder reply = DynamicMessage.newBuilder(CUSTOMERS);
                    for (String id : ids) reply.addRepeatedField(CUSTOMERS.findFieldByName("items"), customer(id));
                    observer.onNext(reply.build());
                    observer.onCompleted();
                }))
                .build();
        try {
            ServerInterceptor capture = new ServerInterceptor() {
                @Override
                public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
                    SEEN.put(call.getMethodDescriptor().getFullMethodName(), headers);
                    return next.startCall(call, headers);
                }
            };
            return ServerBuilder.forPort(0)
                    .addService(ServerInterceptors.intercept(service, capture))
                    .build()
                    .start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
