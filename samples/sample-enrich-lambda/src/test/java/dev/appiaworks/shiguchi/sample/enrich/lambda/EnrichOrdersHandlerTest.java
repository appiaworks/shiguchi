package dev.appiaworks.shiguchi.sample.enrich.lambda;

import static org.assertj.core.api.Assertions.assertThat;

import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse.BatchItemFailure;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import com.amazonaws.services.lambda.runtime.events.SQSEvent.SQSMessage;
import dev.appiaworks.shiguchi.sample.enrich.lambda.proto.Customer;
import dev.appiaworks.shiguchi.sample.enrich.lambda.proto.Customers;
import dev.appiaworks.shiguchi.sample.enrich.lambda.proto.GetCustomersRequest;
import dev.appiaworks.shiguchi.sample.enrich.lambda.proto.ShopServiceGrpc;
import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The handler end to end, with no AWS and no Docker: SQS events from JSON fixtures, a real headless
 * context booted from the sample's application.yml, and an in-process gRPC backend on a random port
 * that records every GetCustomers call and fails any call asking for {@code cust-bad}.
 */
@DisplayName("SQS order enrichment handler")
class EnrichOrdersHandlerTest {

    private static final String BAD_CUSTOMER = "cust-bad";
    /** The ids of each GetCustomers call the backend received, in order. */
    private static final List<List<String>> CALLS = new CopyOnWriteArrayList<>();

    private static final JsonMapper EVENTS = JsonMapper.builder()
            .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_PROPERTIES)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private static Server backend;
    private static EnrichmentRuntime runtime;

    private final Map<String, Map<String, Object>> written = new ConcurrentHashMap<>();
    private EnrichOrdersHandler handler;

    @BeforeAll
    static void start() throws IOException {
        backend = ServerBuilder.forPort(0).addService(new Backend()).build().start();
        runtime = EnrichmentRuntime.start("--BACKEND_HOST=localhost", "--BACKEND_PORT=" + backend.getPort());
    }

    @AfterAll
    static void stop() {
        if (runtime != null) runtime.close();
        if (backend != null) backend.shutdownNow();
    }

    @BeforeEach
    void reset() {
        // One context for the whole class, as in an execution environment: start every test cold.
        runtime.caches().evictAll("Customer");
        CALLS.clear();
        handler = new EnrichOrdersHandler(runtime, written::put);
    }

    @Test
    @DisplayName("GIVEN four orders over three customers WHEN the batch is handled SHOULD call GetCustomers once with"
            + " the three distinct ids and write every order enriched")
    void GIVEN_batchWithRepeatedCustomers_WHEN_handled_SHOULD_callBackendOnceForDistinctKeys() {
        SQSBatchResponse response = handler.handleRequest(event("sqs-orders.json"), null);

        assertThat(response.getBatchItemFailures()).isEmpty();
        assertThat(CALLS).hasSize(1);
        assertThat(CALLS.get(0)).containsExactlyInAnyOrder("cust-1", "cust-2", "cust-3");
        assertThat(written).containsOnlyKeys("msg-1", "msg-2", "msg-3", "msg-4");
        assertThat(written.get("msg-3"))
                .isEqualTo(Map.of(
                        "id", "order-3", "customer", Map.of("id", "cust-1", "name", "Customer cust-1", "tier", "gold")));
    }

    @Test
    @DisplayName("GIVEN a batch already handled WHEN the same customers arrive in the next invocation SHOULD serve"
            + " them from the cache with no backend call")
    void GIVEN_warmCache_WHEN_sameKeysInvokedAgain_SHOULD_makeNoBackendCall() {
        handler.handleRequest(event("sqs-orders.json"), null);
        assertThat(CALLS).hasSize(1);
        CALLS.clear();
        written.clear();

        SQSBatchResponse response = handler.handleRequest(event("sqs-orders.json"), null);

        assertThat(response.getBatchItemFailures()).isEmpty();
        assertThat(CALLS).as("every customer was cached by the first invocation").isEmpty();
        assertThat(written).hasSize(4);
    }

    @Test
    @DisplayName("GIVEN cached customers and a customer the backend fails WHEN the batch is handled SHOULD report"
            + " exactly the messages of that customer")
    void GIVEN_failingCustomer_WHEN_handled_SHOULD_reportOnlyItsMessages() {
        handler.handleRequest(event("sqs-orders.json"), null);
        CALLS.clear();
        written.clear();

        SQSBatchResponse response = handler.handleRequest(event("sqs-orders-with-bad-customer.json"), null);

        assertThat(failedIds(response)).containsExactly("msg-6", "msg-8");
        assertThat(CALLS).as("cust-1 and cust-2 come from the cache; only the miss is fetched")
                .containsExactly(List.of(BAD_CUSTOMER));
        assertThat(written).containsOnlyKeys("msg-5", "msg-7");
    }

    @Test
    @DisplayName("GIVEN bodies that are not a JSON object WHEN the batch is handled SHOULD report them and enrich"
            + " the rest")
    void GIVEN_malformedBodies_WHEN_handled_SHOULD_reportThem() {
        SQSEvent event = event(
                message("msg-a", "{\"id\":\"order-a\",\"customerId\":\"cust-2\"}"),
                message("msg-b", "not json {"),
                message("msg-c", "[1, 2]"),
                message("msg-d", "{\"id\":\"order-d\",\"customerId\":\"cust-3\"}"));

        SQSBatchResponse response = handler.handleRequest(event, null);

        assertThat(failedIds(response)).containsExactly("msg-b", "msg-c");
        assertThat(written).containsOnlyKeys("msg-a", "msg-d");
        assertThat(((Map<?, ?>) written.get("msg-d").get("customer")).get("id")).isEqualTo("cust-3");
        assertThat(CALLS).hasSize(1);
        assertThat(CALLS.get(0)).containsExactlyInAnyOrder("cust-2", "cust-3");
    }

    @Test
    @DisplayName("GIVEN connected channels WHEN the CRaC hooks run SHOULD leave every channel idle and the next"
            + " invocation should reconnect and succeed")
    void GIVEN_connectedChannels_WHEN_restored_SHOULD_resetChannelsAndKeepWorking() throws Exception {
        handler.handleRequest(event("sqs-orders.json"), null);
        List<ManagedChannel> channels = runtime.channels();
        assertThat(channels).isNotEmpty();
        assertThat(channels).allSatisfy(c -> assertThat(c.getState(false)).isEqualTo(ConnectivityState.READY));

        handler.beforeCheckpoint(null);
        handler.afterRestore(null);

        assertThat(runtime.channels()).as("the same channels, not new ones").isEqualTo(channels);
        assertThat(channels).allSatisfy(c -> assertThat(c.getState(false)).isEqualTo(ConnectivityState.IDLE));

        runtime.caches().evictAll("Customer");
        CALLS.clear();
        written.clear();
        SQSBatchResponse response = handler.handleRequest(event("sqs-orders.json"), null);

        assertThat(response.getBatchItemFailures()).isEmpty();
        assertThat(CALLS).hasSize(1);
        assertThat(written).hasSize(4);
        assertThat(channels).allSatisfy(c -> assertThat(c.getState(false)).isEqualTo(ConnectivityState.READY));
    }

    // ------------------------------------------------------------------ fixtures

    private static List<String> failedIds(SQSBatchResponse response) {
        return response.getBatchItemFailures().stream()
                .map(BatchItemFailure::getItemIdentifier)
                .toList();
    }

    private static SQSEvent event(String fixture) {
        try (InputStream in = EnrichOrdersHandlerTest.class.getResourceAsStream("/events/" + fixture)) {
            return EVENTS.readValue(in, SQSEvent.class);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static SQSEvent event(SQSMessage... messages) {
        SQSEvent event = new SQSEvent();
        event.setRecords(List.of(messages));
        return event;
    }

    private static SQSMessage message(String id, String body) {
        SQSMessage message = new SQSMessage();
        message.setMessageId(id);
        message.setBody(body);
        return message;
    }

    /** GetCustomers: every requested customer, or INTERNAL for a call that asks for cust-bad. */
    static final class Backend extends ShopServiceGrpc.ShopServiceImplBase {
        @Override
        public void getCustomers(GetCustomersRequest request, StreamObserver<Customers> observer) {
            CALLS.add(List.copyOf(request.getIdsList()));
            if (request.getIdsList().contains(BAD_CUSTOMER)) {
                observer.onError(Status.INTERNAL
                        .withDescription("customer store down for " + BAD_CUSTOMER)
                        .asRuntimeException());
                return;
            }
            Customers.Builder reply = Customers.newBuilder();
            for (String id : request.getIdsList()) {
                reply.addItems(Customer.newBuilder()
                        .setId(id)
                        .setName("Customer " + id)
                        .setTier("gold"));
            }
            observer.onNext(reply.build());
            observer.onCompleted();
        }
    }
}
