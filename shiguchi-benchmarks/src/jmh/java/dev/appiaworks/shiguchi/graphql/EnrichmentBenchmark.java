package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.Descriptors.ServiceDescriptor;
import com.netflix.graphql.dgs.DgsQueryExecutor;
import dev.appiaworks.shiguchi.bench.proto.Customer;
import dev.appiaworks.shiguchi.bench.proto.Customers;
import dev.appiaworks.shiguchi.bench.proto.GetCustomersRequest;
import dev.appiaworks.shiguchi.bench.proto.GetRegionsRequest;
import dev.appiaworks.shiguchi.bench.proto.ListShopOrdersRequest;
import dev.appiaworks.shiguchi.bench.proto.Region;
import dev.appiaworks.shiguchi.bench.proto.Regions;
import dev.appiaworks.shiguchi.bench.proto.ShopItem;
import dev.appiaworks.shiguchi.bench.proto.ShopOrder;
import dev.appiaworks.shiguchi.bench.proto.ShopOrders;
import graphql.ExecutionResult;
import io.grpc.MethodDescriptor;
import io.grpc.MethodDescriptor.MethodType;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerServiceDefinition;
import io.grpc.protobuf.ProtoFileDescriptorSupplier;
import io.grpc.protobuf.ProtoServiceDescriptorSupplier;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.protobuf.services.ProtoReflectionServiceV1;
import io.grpc.stub.ServerCalls;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Programmatic enrichment ({@link Enricher}) next to a GraphQL execution of the same selection, on
 * one gateway over the same reflection-served {@code bench.Shop} backend as {@code
 * GatewayGraphQlBenchmark}: N orders, each joined to its customer and the customer's region (10
 * regions), the customers spread over K distinct ids ({@code shape = NxK}).
 *
 * <ul>
 *   <li>{@code plan} — {@code Enricher.enrich} over the N orders in hand (protobuf messages, as a
 *       consumer holding decoded records has them): one batch call per level, no query parsed.
 *   <li>{@code graphql} — {@code DgsQueryExecutor} running {@code orders(count: N)} with the same
 *       nested selection, in process (no HTTP): parse, validate, execute, the per-field fetchers and
 *       the DataLoader dispatch, plus the list call that produces the N orders.
 *   <li>{@code graphql_list_only} — the list call and the N orders with no join, so {@code graphql
 *       - graphql_list_only} is what the joins cost GraphQL, read against {@code plan}.
 * </ul>
 *
 * <p>{@code cache=on} sets {@code Customer} and {@code Region} caches (an hour) and warms them in
 * setup, so {@code plan} measures the warm path (no backend call for the joins). {@code deps=on}
 * builds the plan with {@code trackDependencies()}. Setup checks that the plan answers what GraphQL
 * answers and that it made one batch call per level (cache off), so a leg that stopped batching
 * fails before it is measured.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 3)
@Measurement(iterations = 5, time = 3)
@Fork(1)
public class EnrichmentBenchmark {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class GatewayApp {}

    private static final int REGIONS = 10;

    /** Orders x distinct customers. */
    @Param({"500x5", "500x500", "10000x100"})
    public String shape;

    /** {@code on}: Customer and Region cached and warm. */
    @Param({"off", "on"})
    public String cache;

    /** {@code on}: the plan tracks each item's dependencies. */
    @Param({"off"})
    public String deps;

    private int orders;
    private int distinct;
    private Server backend;
    private ConfigurableApplicationContext gateway;
    private Enricher enricher;
    private DgsQueryExecutor graphql;
    private EnrichmentPlan plan;
    private List<ShopOrder> items;
    private String nestedQuery;
    private String listQuery;
    private final AtomicInteger customerCalls = new AtomicInteger();
    private final AtomicInteger regionCalls = new AtomicInteger();

    private record Schema(FileDescriptor file, ServiceDescriptor service)
            implements ProtoFileDescriptorSupplier, ProtoServiceDescriptorSupplier {
        @Override
        public FileDescriptor getFileDescriptor() {
            return file;
        }

        @Override
        public ServiceDescriptor getServiceDescriptor() {
            return service;
        }
    }

    ShopOrder order(int n) {
        ShopOrder.Builder b = ShopOrder.newBuilder()
                .setId("order-" + n)
                .setName("benchmark-order-" + n)
                .setActive(n % 2 == 0)
                .setScore(n * 1.5)
                .setCustomerId("cust-" + (n % distinct + 1));
        for (int i = 1; i <= 3; i++) {
            b.addItems(
                    ShopItem.newBuilder().setSku("SKU-" + n + "-" + i).setQty(i).setPrice(9.99 * i));
        }
        return b.build();
    }

    static Customer customer(String id) {
        int n = Integer.parseInt(id.substring("cust-".length()));
        return Customer.newBuilder()
                .setId(id)
                .setName("Customer " + id)
                .setEmail(id + "@example.com")
                .setTier(id.endsWith("7") ? "gold" : "silver")
                .setRegionId("region-" + (n % REGIONS + 1))
                .build();
    }

    static Region region(String id) {
        return Region.newBuilder().setId(id).setName("Region " + id).build();
    }

    @Setup(Level.Trial)
    public void setUp() throws Exception {
        String[] nk = shape.split("x");
        orders = Integer.parseInt(nk[0]);
        distinct = Integer.parseInt(nk[1]);
        startBackend();

        List<String> properties = new ArrayList<>(List.of(
                "server.port=0",
                "spring.main.banner-mode=off",
                "logging.level.root=WARN",
                "shiguchi.ui.enabled=false",
                "shiguchi.graphql.enabled=true",
                "shiguchi.openapi.enabled=false",
                "shiguchi.services[0].name=shop",
                "shiguchi.services[0].mode=DYNAMIC",
                "shiguchi.services[0].host=localhost",
                "shiguchi.services[0].port=" + backend.getPort()));
        if ("on".equals(cache)) {
            properties.addAll(List.of(
                    "shiguchi.graphql.data-loader.cache.Customer.ttl=1h",
                    "shiguchi.graphql.data-loader.cache.Customer.max-size=100000",
                    "shiguchi.graphql.data-loader.cache.Region.ttl=1h"));
        }
        gateway = new SpringApplicationBuilder(GatewayApp.class)
                .web(WebApplicationType.REACTIVE)
                .properties(properties.toArray(String[]::new))
                .run();
        enricher = gateway.getBean(Enricher.class);
        graphql = gateway.getBean(DgsQueryExecutor.class);

        EnrichmentPlan.Builder builder = enricher.plan("ShopOrder")
                .include("id", "name")
                .join("customer", c -> c.include("id", "name", "tier").join("region", r -> r.include("id", "name")));
        if ("on".equals(deps)) builder.trackDependencies();
        plan = builder.build();
        items = new ArrayList<>(orders);
        for (int n = 1; n <= orders; n++) items.add(order(n));
        String selection = "id name customer { id name tier region { id name } }";
        nestedQuery = "{ orders(count: " + orders + ") { items { " + selection + " } } }";
        listQuery = "{ orders(count: " + orders + ") { items { id name } } }";

        // Verify: same answer as GraphQL, one batch call per level when nothing is cached.
        customerCalls.set(0);
        regionCalls.set(0);
        EnrichResult r = plan();
        if (!r.failures().isEmpty()) throw new IllegalStateException("plan failures: " + r.failures());
        if ("off".equals(cache) && (customerCalls.get() != 1 || regionCalls.get() != 1)) {
            throw new IllegalStateException(
                    "expected one call per level, got customers=" + customerCalls + " regions=" + regionCalls);
        }
        if ("on".equals(deps) && r.dependencies().size() != orders) {
            throw new IllegalStateException(
                    "dependencies missing: " + r.dependencies().size());
        }
        Object viaGraphQl = graphql();
        if (!r.items().equals(viaGraphQl)) {
            throw new IllegalStateException(
                    "plan and GraphQL differ at item 0: " + r.items().get(0) + " vs " + ((List<?>) viaGraphQl).get(0));
        }
        if ("on".equals(cache)) {
            customerCalls.set(0);
            regionCalls.set(0);
            plan();
            if (customerCalls.get() != 0 || regionCalls.get() != 0) {
                throw new IllegalStateException(
                        "warm plan called the backend: customers=" + customerCalls + " regions=" + regionCalls);
            }
        }
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (gateway != null) gateway.close();
        if (backend != null) backend.shutdownNow();
    }

    @Benchmark
    public EnrichResult plan() {
        return enricher.enrich(plan, items).block(Duration.ofSeconds(60));
    }

    @Benchmark
    public Object graphql() {
        return execute(nestedQuery);
    }

    @Benchmark
    public Object graphql_list_only() {
        return execute(listQuery);
    }

    private Object execute(String query) {
        ExecutionResult result = graphql.execute(query);
        if (!result.getErrors().isEmpty())
            throw new IllegalStateException(result.getErrors().toString());
        Map<String, Object> data = result.getData();
        return ((Map<?, ?>) data.get("orders")).get("items");
    }

    private void startBackend() throws Exception {
        FileDescriptor file = ShopOrder.getDescriptor().getFile();
        var list =
                unary("bench.Shop/List", ListShopOrdersRequest.getDefaultInstance(), ShopOrders.getDefaultInstance());
        var customers = unary(
                "bench.Shop/GetCustomers", GetCustomersRequest.getDefaultInstance(), Customers.getDefaultInstance());
        var regions =
                unary("bench.Shop/GetRegions", GetRegionsRequest.getDefaultInstance(), Regions.getDefaultInstance());
        ServiceDescriptor shop = file.findServiceByName("Shop");
        io.grpc.ServiceDescriptor.Builder sd =
                io.grpc.ServiceDescriptor.newBuilder("bench.Shop").setSchemaDescriptor(new Schema(file, shop));
        // Every method the proto declares must be on the descriptor; the ones not bound below are unused here.
        List<MethodDescriptor<?, ?>> bound = List.of(list, customers, regions);
        for (var m : shop.getMethods()) {
            String full = "bench.Shop/" + m.getName();
            MethodDescriptor<?, ?> found = bound.stream()
                    .filter(b -> b.getFullMethodName().equals(full))
                    .findFirst()
                    .orElse(null);
            sd.addMethod(found != null ? found : unusedMethod(full));
        }
        ServerServiceDefinition.Builder service = ServerServiceDefinition.builder(sd.build())
                .addMethod(list, ServerCalls.asyncUnaryCall((req, obs) -> {
                    ShopOrders.Builder b = ShopOrders.newBuilder();
                    for (int n = 1; n <= req.getCount(); n++) b.addItems(order(n));
                    obs.onNext(b.build());
                    obs.onCompleted();
                }))
                .addMethod(customers, ServerCalls.asyncUnaryCall((req, obs) -> {
                    Customers.Builder b = Customers.newBuilder();
                    for (String id : req.getIdsList()) b.addItems(customer(id));
                    customerCalls.incrementAndGet();
                    obs.onNext(b.build());
                    obs.onCompleted();
                }))
                .addMethod(regions, ServerCalls.asyncUnaryCall((req, obs) -> {
                    Regions.Builder b = Regions.newBuilder();
                    for (String id : req.getIdsList()) b.addItems(region(id));
                    regionCalls.incrementAndGet();
                    obs.onNext(b.build());
                    obs.onCompleted();
                }));
        for (var m : shop.getMethods()) {
            String full = "bench.Shop/" + m.getName();
            if (bound.stream().noneMatch(b -> b.getFullMethodName().equals(full))) {
                service.addMethod(
                        unusedMethod(full),
                        ServerCalls.asyncUnaryCall(
                                (req, obs) -> obs.onError(io.grpc.Status.UNIMPLEMENTED.asRuntimeException())));
            }
        }
        backend = ServerBuilder.forPort(0)
                .addService(service.build())
                .addService(ProtoReflectionServiceV1.newInstance())
                .build()
                .start();
    }

    private final Map<String, MethodDescriptor<byte[], byte[]>> unused = new java.util.HashMap<>();

    private MethodDescriptor<byte[], byte[]> unusedMethod(String name) {
        return unused.computeIfAbsent(
                name,
                n -> MethodDescriptor.<byte[], byte[]>newBuilder()
                        .setType(MethodType.UNARY)
                        .setFullMethodName(n)
                        .setRequestMarshaller(BYTES)
                        .setResponseMarshaller(BYTES)
                        .build());
    }

    private static final MethodDescriptor.Marshaller<byte[]> BYTES = new MethodDescriptor.Marshaller<>() {
        @Override
        public java.io.InputStream stream(byte[] value) {
            return new java.io.ByteArrayInputStream(value);
        }

        @Override
        public byte[] parse(java.io.InputStream stream) {
            try {
                return stream.readAllBytes();
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }
    };

    private static <Q extends com.google.protobuf.Message, R extends com.google.protobuf.Message>
            MethodDescriptor<Q, R> unary(String name, Q request, R response) {
        return MethodDescriptor.<Q, R>newBuilder()
                .setType(MethodType.UNARY)
                .setFullMethodName(name)
                .setRequestMarshaller(ProtoUtils.marshaller(request))
                .setResponseMarshaller(ProtoUtils.marshaller(response))
                .build();
    }
}
