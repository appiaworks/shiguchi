package dev.appiaworks.shiguchi.sample.enrich.flink;

import dev.appiaworks.shiguchi.graphql.EnrichResult;
import dev.appiaworks.shiguchi.graphql.Enricher;
import dev.appiaworks.shiguchi.graphql.EnrichmentPlan;
import io.grpc.Metadata;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.stream.Collectors;
import org.apache.flink.api.common.accumulators.IntCounter;
import org.apache.flink.streaming.api.operators.AbstractStreamOperator;
import org.apache.flink.streaming.api.operators.BoundedOneInput;
import org.apache.flink.streaming.api.operators.OneInputStreamOperator;
import org.apache.flink.streaming.runtime.streamrecord.StreamRecord;
import org.apache.flink.util.OutputTag;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/**
 * Enriches orders with their customer, in batches: each subtask buffers orders and sends the buffer
 * to the {@link Enricher} as one {@code enrich} call, which loads every distinct customer of the
 * buffer with one backend call (and none for customers already in the cache).
 *
 * <p>The buffer is flushed when it holds {@code batchSize} orders, when {@code flushInterval} has
 * passed since its first order (a processing-time timer, so a slow stream is not held back), at the
 * end of a bounded input, and before a checkpoint barrier, so it never needs to be part of the state.
 *
 * <p>A stream operator rather than a {@code RichFlatMapFunction}: a user function has no end-of-input
 * hook and cannot register timers without keyed state, and the buffer needs both.
 *
 * <p>Enriched orders go downstream as JSON; an order whose enrichment failed goes to {@link #FAILED}
 * with the reason.
 */
public class EnrichOperator extends AbstractStreamOperator<String>
        implements OneInputStreamOperator<Order, String>, BoundedOneInput {

    /** Orders whose enrichment failed, with the error. */
    public static final OutputTag<FailedOrder> FAILED = new OutputTag<>("enrich-failed") {};

    /** Accumulator: {@code enrich} calls made, summed over the subtasks. */
    public static final String BATCHES = "enrich-batches";
    /** Accumulator: orders emitted enriched. */
    public static final String ENRICHED = "enrich-enriched";
    /** Accumulator: orders sent to {@link #FAILED}. */
    public static final String FAILURES = "enrich-failed";

    private static final Duration ENRICH_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(30);

    private final HashMap<String, String> springProperties;
    private final int batchSize;
    private final long flushIntervalMillis;

    private transient boolean acquired;
    private transient Enricher enricher;
    private transient EnrichmentPlan plan;
    private transient JsonMapper json;
    private transient List<Order> buffer;
    private transient ScheduledFuture<?> flushTimer;
    private transient IntCounter batches;
    private transient IntCounter enriched;
    private transient IntCounter failed;

    /**
     * @param springProperties the properties the shared Spring context starts with when this is the
     *     first subtask of the TaskManager to open (see {@link EnrichFlinkJob#springProperties})
     * @param batchSize orders per {@code enrich} call at most
     * @param flushInterval how long a partly filled buffer waits before it is sent anyway
     */
    public EnrichOperator(Map<String, String> springProperties, int batchSize, Duration flushInterval) {
        if (batchSize < 1) throw new IllegalArgumentException("batchSize must be at least 1");
        this.springProperties = new HashMap<>(springProperties);
        this.batchSize = batchSize;
        this.flushIntervalMillis = flushInterval.toMillis();
    }

    @Override
    public void open() throws Exception {
        super.open();
        ConfigurableApplicationContext context = SharedSpringContext.acquire(springProperties);
        acquired = true;
        enricher = context.getBean(Enricher.class);
        plan = buildPlan(enricher);
        json = JsonMapper.builder().build();
        buffer = new ArrayList<>(batchSize);
        batches = new IntCounter();
        enriched = new IntCounter();
        failed = new IntCounter();
        getRuntimeContext().addAccumulator(BATCHES, batches);
        getRuntimeContext().addAccumulator(ENRICHED, enriched);
        getRuntimeContext().addAccumulator(FAILURES, failed);
    }

    /**
     * Built once per subtask: the order's own fields plus its customer. Services load from the backend
     * as the context starts; the plan is retried until {@code Order} is among their types.
     */
    private static EnrichmentPlan buildPlan(Enricher enricher) throws InterruptedException {
        long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
        while (true) {
            try {
                return enricher.plan("Order")
                        .include("id", "customerId", "amount")
                        .join("customer", c -> c.include("id", "name", "tier"))
                        .build();
            } catch (IllegalArgumentException notLoadedYet) {
                if (System.nanoTime() > deadline) throw notLoadedYet;
                Thread.sleep(100);
            }
        }
    }

    @Override
    public void processElement(StreamRecord<Order> element) throws Exception {
        buffer.add(element.getValue());
        if (buffer.size() >= batchSize) {
            flush();
        } else if (buffer.size() == 1 && flushIntervalMillis > 0) {
            long due = getProcessingTimeService().getCurrentProcessingTime() + flushIntervalMillis;
            flushTimer = getProcessingTimeService().registerTimer(due, time -> flush());
        }
    }

    /** End of a bounded input: send what is left. */
    @Override
    public void endInput() throws Exception {
        flush();
    }

    @Override
    public void finish() throws Exception {
        flush();
        super.finish();
    }

    /** Nothing buffered crosses a checkpoint, so the buffer needs no state (at-least-once on restore). */
    @Override
    public void prepareSnapshotPreBarrier(long checkpointId) throws Exception {
        flush();
        super.prepareSnapshotPreBarrier(checkpointId);
    }

    @Override
    public void close() throws Exception {
        try {
            cancelTimer();
            if (acquired) {
                acquired = false;
                SharedSpringContext.release();
            }
        } finally {
            super.close();
        }
    }

    private void flush() {
        cancelTimer();
        if (buffer == null || buffer.isEmpty()) return;
        List<Order> batch = buffer;
        buffer = new ArrayList<>(batchSize);

        List<Map<String, Object>> items = new ArrayList<>(batch.size());
        for (Order order : batch) items.add(order.toItem());
        // Blocking is fine here: this is the task's own thread, not a Reactor event loop.
        EnrichResult result = enricher.enrich(plan, items, new Metadata()).block(ENRICH_TIMEOUT);
        batches.add(1);

        for (int i = 0; i < batch.size(); i++) {
            List<Throwable> errors = result.failures().get(i);
            if (errors == null || errors.isEmpty()) {
                output.collect(new StreamRecord<>(json.writeValueAsString(result.items().get(i))));
                enriched.add(1);
            } else {
                output.collect(FAILED, new StreamRecord<>(new FailedOrder(batch.get(i), describe(errors))));
                failed.add(1);
            }
        }
    }

    private static String describe(List<Throwable> errors) {
        return errors.stream().map(Throwable::getMessage).collect(Collectors.joining("; "));
    }

    private void cancelTimer() {
        if (flushTimer != null) {
            flushTimer.cancel(false);
            flushTimer = null;
        }
    }
}
