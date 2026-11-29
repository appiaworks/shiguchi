package dev.appiaworks.shiguchi.sample.enrich.flink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.flink.api.common.JobExecutionResult;
import org.apache.flink.api.common.eventtime.Watermark;
import org.apache.flink.api.common.eventtime.WatermarkGenerator;
import org.apache.flink.api.common.eventtime.WatermarkOutput;
import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.configuration.Configuration;
import org.apache.flink.configuration.RestartStrategyOptions;
import org.apache.flink.core.execution.JobClient;
import org.apache.flink.runtime.testutils.MiniClusterResourceConfiguration;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.SingleOutputStreamOperator;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.streaming.api.functions.ProcessFunction;
import org.apache.flink.streaming.api.functions.sink.v2.DiscardingSink;
import org.apache.flink.test.junit5.MiniClusterExtension;
import org.apache.flink.util.CloseableIterator;
import org.apache.flink.util.Collector;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs the enrichment job on a Flink MiniCluster (one TaskManager, two slots, parallelism 2) over a
 * bounded list of orders, against the in-process customer backend.
 *
 * <p>Each job starts and closes its own Spring context (the last subtask to close closes it), so the
 * customer cache never carries from one test to the next.
 */
class EnrichFlinkJobTest {

    private static final int PARALLELISM = 2;
    /** Long enough that only the batch size and the end of input flush, which keeps batches exact. */
    private static final Duration NO_TIMER_FLUSH = Duration.ofMinutes(5);

    @RegisterExtension
    static final MiniClusterExtension FLINK = new MiniClusterExtension(new MiniClusterResourceConfiguration.Builder()
            .setNumberTaskManagers(1)
            .setNumberSlotsPerTaskManager(PARALLELISM)
            .build());

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static DemoCustomerBackend backend;

    @BeforeAll
    static void startBackend() throws Exception {
        backend = DemoCustomerBackend.start();
    }

    @AfterAll
    static void stopBackend() throws Exception {
        backend.close();
    }

    @BeforeEach
    void clearCalls() {
        backend.clearCalls();
    }

    @Test
    @DisplayName("GIVEN orders over five customers WHEN the job runs at parallelism 2 SHOULD emit every order with its customer, loading each customer once in batched calls")
    void GIVEN_orders_over_five_customers_WHEN_the_job_runs_at_parallelism_2_SHOULD_emit_every_order_enriched_in_batched_calls()
            throws Exception {
        List<Order> orders = EnrichFlinkJob.sampleOrders().stream()
                .filter(o -> !o.customerId.equals(DemoCustomerBackend.FAILING_ID))
                .toList();

        Run run = run(orders, 4);

        assertThat(run.failed).isEmpty();
        assertThat(run.enriched).hasSize(orders.size());
        for (Order order : orders) {
            Map<String, Object> out = run.enrichedById().get(order.id);
            assertThat(out).as(order.id).isNotNull();
            assertThat(out).containsEntry("customerId", order.customerId).containsEntry("amount", order.amount);
            @SuppressWarnings("unchecked")
            Map<String, Object> customer = (Map<String, Object>) out.get("customer");
            assertThat(customer)
                    .containsEntry("id", order.customerId)
                    .containsEntry("name", DemoCustomerBackend.known(order.customerId).getName())
                    .containsEntry("tier", DemoCustomerBackend.known(order.customerId).getTier());
        }

        List<List<String>> calls = backend.calls();
        assertThat(calls).isNotEmpty();
        // Batched: at most one backend call per enrich call, never one per order.
        assertThat(calls.size()).isLessThanOrEqualTo(run.batches);
        assertThat(calls.size()).isLessThan(orders.size());
        // Each call asks for distinct ids, and no customer is asked for twice (the cache serves repeats).
        List<String> every = calls.stream().flatMap(List::stream).toList();
        for (List<String> call : calls) assertThat(call).doesNotHaveDuplicates();
        assertThat(every).doesNotHaveDuplicates();
        assertThat(new HashSet<>(every)).isEqualTo(Set.of("cust-1", "cust-2", "cust-3", "cust-4", "cust-5"));
    }

    @Test
    @DisplayName("GIVEN ten orders of one customer WHEN they are enriched in batches of three SHOULD call the backend once and serve the later batches from the cache")
    void GIVEN_ten_orders_of_one_customer_WHEN_they_are_enriched_in_batches_of_three_SHOULD_call_the_backend_once()
            throws Exception {
        List<Order> orders = new ArrayList<>();
        for (int i = 1; i <= 10; i++) orders.add(new Order("order-" + i, "cust-3", i));

        Run run = run(orders, 3);

        assertThat(run.enriched).hasSize(10);
        assertThat(run.failed).isEmpty();
        // One customer, so one subtask: batches of 3, 3, 3 and 1.
        assertThat(run.batches).isEqualTo(4);
        assertThat(backend.calls()).containsExactly(List.of("cust-3"));
    }

    @Test
    @DisplayName("GIVEN a batch with a cached customer and one the backend rejects WHEN it is enriched SHOULD send only the rejected order to the side output")
    void GIVEN_a_batch_with_a_cached_customer_and_a_rejected_one_WHEN_it_is_enriched_SHOULD_send_only_the_rejected_order_to_the_side_output()
            throws Exception {
        // A good customer routed to the same subtask as the failing one, so they share a batch.
        String good = sameSubtaskAs(DemoCustomerBackend.FAILING_ID);
        // One source subtask feeds this enrich subtask over one channel, so the order is kept.
        List<Order> orders = List.of(
                new Order("warm-up-1", good, 1.0), // batch 1: loads and caches the good customer
                new Order("warm-up-2", good, 2.0),
                new Order("good", good, 3.0), // batch 2: the good customer comes from the cache...
                new Order("bad", DemoCustomerBackend.FAILING_ID, 4.0)); // ...so its call holds only cust-bad

        Run run = run(orders, 2);

        assertThat(run.batches).isEqualTo(2);
        assertThat(run.enrichedById().keySet()).containsExactlyInAnyOrder("warm-up-1", "warm-up-2", "good");
        assertThat(run.failed).hasSize(1);
        FailedOrder failed = run.failed.get(0);
        assertThat(failed.orderId).isEqualTo("bad");
        assertThat(failed.customerId).isEqualTo(DemoCustomerBackend.FAILING_ID);
        assertThat(failed.error).contains(DemoCustomerBackend.FAILING_ID);
        assertThat(backend.calls()).containsExactly(List.of(good), List.of(DemoCustomerBackend.FAILING_ID));
    }

    @Test
    @DisplayName("GIVEN two enrich subtasks on one TaskManager WHEN the job runs SHOULD create the Spring context once and close it when the last subtask closes")
    void GIVEN_two_enrich_subtasks_on_one_TaskManager_WHEN_the_job_runs_SHOULD_share_one_context_and_close_it_last()
            throws Exception {
        int creations = SharedSpringContext.creations();
        int acquisitions = SharedSpringContext.acquisitions();
        assertThat(SharedSpringContext.isOpen()).isFalse();

        Run run = run(EnrichFlinkJob.sampleOrders(), 4);

        assertThat(run.enriched).hasSize(11);
        assertThat(run.failed).hasSize(1);
        assertThat(SharedSpringContext.creations()).isEqualTo(creations + 1);
        assertThat(SharedSpringContext.acquisitions()).isEqualTo(acquisitions + PARALLELISM);
        assertThat(SharedSpringContext.references()).isZero();
        assertThat(SharedSpringContext.isOpen()).isFalse();
    }

    @Test
    @DisplayName("GIVEN timestamped orders and a watermark after each WHEN they are batched SHOULD keep each order's timestamp and emit none behind a watermark")
    void GIVEN_timestamped_orders_WHEN_they_are_batched_SHOULD_keep_timestamps_and_emit_none_late() throws Exception {
        List<Order> orders = new ArrayList<>();
        for (int i = 1; i <= 6; i++) orders.add(new Order("order-" + i, "cust-" + (i % 3 + 1), i));

        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(PARALLELISM);
        // One watermark right after each order (its timestamp less 1 ms), so watermarks pass while
        // orders sit in a batch that the size of 100 never fills.
        WatermarkStrategy<Order> perOrder = WatermarkStrategy.<Order>forGenerator(context -> new WatermarkAfterEach())
                .withTimestampAssigner((order, previous) -> (long) (order.amount * 1000));
        DataStream<Order> source = env.fromData(orders)
                .setParallelism(1)
                .assignTimestampsAndWatermarks(perOrder)
                .setParallelism(1);
        DataStream<String> checked = EnrichFlinkJob.enrich(
                        source,
                        EnrichFlinkJob.springProperties("localhost", backend.port()),
                        100,
                        NO_TIMER_FLUSH,
                        PARALLELISM)
                .process(new EventTimeCheck());

        List<String> seen = new ArrayList<>();
        try (CloseableIterator<String> out = checked.collectAsync()) {
            JobClient client = env.executeAsync("enrich-event-time-test");
            out.forEachRemaining(seen::add);
            client.getJobExecutionResult().get();
        }

        assertThat(seen)
                .containsExactlyInAnyOrder(
                        "order-1@1000", "order-2@2000", "order-3@3000", "order-4@4000", "order-5@5000", "order-6@6000");
    }

    @Test
    @DisplayName("GIVEN a batch whose customer store is down WHEN it is enriched SHOULD fail the job instead of sending the orders to the side output")
    void GIVEN_a_batch_whose_customer_store_is_down_WHEN_it_is_enriched_SHOULD_fail_the_job() {
        List<Order> orders = List.of(
                new Order("good", "cust-1", 1.0), new Order("down", DemoCustomerBackend.DOWN_ID, 2.0));

        Configuration configuration = new Configuration();
        configuration.set(RestartStrategyOptions.RESTART_STRATEGY, "disable");
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment(configuration);
        env.setParallelism(PARALLELISM);
        SingleOutputStreamOperator<String> enriched = EnrichFlinkJob.enrich(
                env.fromData(orders).setParallelism(1),
                EnrichFlinkJob.springProperties("localhost", backend.port()),
                10,
                NO_TIMER_FLUSH,
                PARALLELISM);
        enriched.sinkTo(new DiscardingSink<>());
        enriched.getSideOutput(EnrichOperator.FAILED).sinkTo(new DiscardingSink<>());

        assertThatThrownBy(() -> env.execute("enrich-transient-test"))
                .hasStackTraceContaining("Transient enrichment failure")
                .hasStackTraceContaining(DemoCustomerBackend.DOWN_ID);
    }

    /** Emits a watermark of the order's timestamp less 1 ms right after each order. */
    private static final class WatermarkAfterEach implements WatermarkGenerator<Order> {
        @Override
        public void onEvent(Order order, long timestamp, WatermarkOutput output) {
            output.emitWatermark(new Watermark(timestamp - 1));
        }

        @Override
        public void onPeriodicEmit(WatermarkOutput output) {}
    }

    /** Passes on {@code id@timestamp}, or {@code id@late} when the order lost its timestamp or trails the watermark. */
    private static final class EventTimeCheck extends ProcessFunction<String, String> {
        @Override
        public void processElement(String json, Context context, Collector<String> out) {
            String id = (String) JSON.readValue(json, Map.class).get("id");
            Long timestamp = context.timestamp();
            boolean late = timestamp == null || timestamp < context.timerService().currentWatermark();
            out.collect(id + "@" + (late ? "late" : timestamp));
        }
    }

    private static String sameSubtaskAs(String customerId) {
        EnrichFlinkJob.ByCustomerHash partitioner = new EnrichFlinkJob.ByCustomerHash();
        int target = partitioner.partition(customerId, PARALLELISM);
        for (int i = 1; i <= 5; i++) {
            String candidate = "cust-" + i;
            if (partitioner.partition(candidate, PARALLELISM) == target) return candidate;
        }
        throw new IllegalStateException("no known customer shares a subtask with " + customerId);
    }

    private static Run run(List<Order> orders, int batchSize) throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.setParallelism(PARALLELISM);
        DataStream<Order> source = env.fromData(orders).setParallelism(1);
        SingleOutputStreamOperator<String> enriched = EnrichFlinkJob.enrich(
                source,
                EnrichFlinkJob.springProperties("localhost", backend.port()),
                batchSize,
                NO_TIMER_FLUSH,
                PARALLELISM);

        Run run = new Run();
        try (CloseableIterator<String> main = enriched.collectAsync();
                CloseableIterator<FailedOrder> side =
                        enriched.getSideOutput(EnrichOperator.FAILED).collectAsync()) {
            JobClient client = env.executeAsync("enrich-orders-test");
            main.forEachRemaining(run.enriched::add);
            side.forEachRemaining(run.failed::add);
            JobExecutionResult result = client.getJobExecutionResult().get();
            run.batches = result.getAccumulatorResult(EnrichOperator.BATCHES);
        }
        return run;
    }

    private static final class Run {
        final List<String> enriched = new ArrayList<>();
        final List<FailedOrder> failed = new ArrayList<>();
        int batches;

        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> enrichedById() {
            Map<String, Map<String, Object>> byId = new java.util.HashMap<>();
            for (String json : enriched) {
                Map<String, Object> item = JSON.readValue(json, Map.class);
                byId.put((String) item.get("id"), item);
            }
            return byId;
        }
    }
}
