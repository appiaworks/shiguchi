package dev.appiaworks.shiguchi.sample.enrich.flink;

import dev.appiaworks.shiguchi.sample.enrich.flink.proto.Customer;
import dev.appiaworks.shiguchi.sample.enrich.flink.proto.CustomerServiceGrpc;
import dev.appiaworks.shiguchi.sample.enrich.flink.proto.Customers;
import dev.appiaworks.shiguchi.sample.enrich.flink.proto.GetCustomersRequest;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.Status;
import io.grpc.protobuf.services.ProtoReflectionServiceV1;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * The customer service the job enriches from, in-process on a random port: {@code GetCustomers}
 * returns the customers it knows among the ids asked for, and fails the whole call when one of them
 * is {@link #FAILING_ID} ({@code INTERNAL}, permanent) or {@link #DOWN_ID} ({@code UNAVAILABLE},
 * transient). Server reflection is on, which is how the gateway (DYNAMIC mode) reads its
 * schema. Every call's ids are recorded.
 */
public final class DemoCustomerBackend implements AutoCloseable {

    /** The id whose lookup fails, to show the side output. */
    public static final String FAILING_ID = "cust-bad";

    /** The id whose lookup fails as if the store were down, to show a transient failure. */
    public static final String DOWN_ID = "cust-down";

    private static final Map<String, Customer> CUSTOMERS = Map.of(
            "cust-1", customer("cust-1", "Ada Lovelace", "GOLD"),
            "cust-2", customer("cust-2", "Grace Hopper", "SILVER"),
            "cust-3", customer("cust-3", "Alan Turing", "GOLD"),
            "cust-4", customer("cust-4", "Edsger Dijkstra", "BRONZE"),
            "cust-5", customer("cust-5", "Barbara Liskov", "SILVER"));

    private final List<List<String>> calls = new CopyOnWriteArrayList<>();
    private final Server server;

    private DemoCustomerBackend() throws IOException {
        server = ServerBuilder.forPort(0)
                .addService(new CustomerService())
                .addService(ProtoReflectionServiceV1.newInstance())
                .build()
                .start();
    }

    public static DemoCustomerBackend start() throws IOException {
        return new DemoCustomerBackend();
    }

    public int port() {
        return server.getPort();
    }

    /** The ids of every {@code GetCustomers} call so far, in call order. */
    public List<List<String>> calls() {
        return List.copyOf(calls);
    }

    public void clearCalls() {
        calls.clear();
    }

    /** The customer the backend has for {@code id}, or {@code null}. */
    public static Customer known(String id) {
        return CUSTOMERS.get(id);
    }

    @Override
    public void close() throws InterruptedException {
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    private static Customer customer(String id, String name, String tier) {
        return Customer.newBuilder().setId(id).setName(name).setTier(tier).build();
    }

    private final class CustomerService extends CustomerServiceGrpc.CustomerServiceImplBase {
        @Override
        public void getCustomers(GetCustomersRequest request, StreamObserver<Customers> response) {
            calls.add(List.copyOf(request.getIdsList()));
            if (request.getIdsList().contains(DOWN_ID)) {
                response.onError(Status.UNAVAILABLE
                        .withDescription("customer store unavailable")
                        .asRuntimeException());
                return;
            }
            if (request.getIdsList().contains(FAILING_ID)) {
                // INTERNAL rather than UNAVAILABLE: the failure is the record's, retrying would not help.
                response.onError(Status.INTERNAL
                        .withDescription("customer store rejected " + FAILING_ID)
                        .asRuntimeException());
                return;
            }
            Customers.Builder found = Customers.newBuilder();
            for (String id : request.getIdsList()) {
                Customer c = CUSTOMERS.get(id);
                if (c != null) found.addItems(c);
            }
            response.onNext(found.build());
            response.onCompleted();
        }
    }
}
