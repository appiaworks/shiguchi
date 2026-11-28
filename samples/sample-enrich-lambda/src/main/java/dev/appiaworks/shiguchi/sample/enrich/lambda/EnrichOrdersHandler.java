package dev.appiaworks.shiguchi.sample.enrich.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse;
import com.amazonaws.services.lambda.runtime.events.SQSBatchResponse.BatchItemFailure;
import com.amazonaws.services.lambda.runtime.events.SQSEvent;
import com.amazonaws.services.lambda.runtime.events.SQSEvent.SQSMessage;
import dev.appiaworks.shiguchi.graphql.EnrichResult;
import dev.appiaworks.shiguchi.graphql.EnrichmentException;
import io.grpc.Metadata;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.crac.Core;
import org.crac.Resource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Enriches a batch of SQS orders with their customers and reports the messages that failed, so SQS
 * redelivers only those ({@code ReportBatchItemFailures}).
 *
 * <p>Per invocation: parse each body as {@code {"id", "customerId"}}, enrich the parsed orders in one
 * call (one GetCustomers call for the distinct customer ids the cache does not hold), write the
 * enriched orders to the {@link Sink}, and return the message ids of unparseable bodies and failed
 * enrichments as batch item failures.
 *
 * <p>The handler is a CRaC {@link Resource}: with SnapStart, {@link #beforeCheckpoint} and
 * {@link #afterRestore} reset the gRPC channels, so the snapshot holds no connection and a restored
 * environment does not reuse one.
 */
public class EnrichOrdersHandler implements RequestHandler<SQSEvent, SQSBatchResponse>, Resource {

    private static final Duration TIMEOUT = Duration.ofSeconds(25);

    /**
     * CRaC keeps registered resources through weak references: without a strong one the handler
     * could be collected and its hooks never run.
     */
    private static EnrichOrdersHandler registered;

    private final EnrichmentRuntime runtime;
    private final Sink sink;
    private final JsonMapper json = JsonMapper.builder().build();

    /** The constructor Lambda calls, during the init phase (and so before the SnapStart snapshot). */
    public EnrichOrdersHandler() {
        this(EnrichmentRuntime.shared(), new LogSink());
        Core.getGlobalContext().register(this);
        registered = this;
    }

    EnrichOrdersHandler(EnrichmentRuntime runtime, Sink sink) {
        this.runtime = runtime;
        this.sink = sink;
    }

    @Override
    public SQSBatchResponse handleRequest(SQSEvent event, Context context) {
        List<SQSMessage> messages = event.getRecords() == null ? List.of() : event.getRecords();
        Set<String> failed = new LinkedHashSet<>();
        // The orders handed to the Enricher and, at the same index, the message each came from:
        // EnrichResult.failures() is keyed by the index in the list passed to enrich, which skips
        // the bodies that did not parse.
        List<Map<String, Object>> orders = new ArrayList<>();
        List<String> messageIds = new ArrayList<>();
        for (SQSMessage message : messages) {
            Map<String, Object> order = parse(message.getBody());
            if (order == null) {
                log(context, "message " + message.getMessageId() + ": body is not a JSON object");
                failed.add(message.getMessageId());
            } else {
                orders.add(order);
                messageIds.add(message.getMessageId());
            }
        }

        if (!orders.isEmpty()) {
            try {
                EnrichResult result = runtime.enricher()
                        .enrich(runtime.plan(), orders, new Metadata())
                        .block(TIMEOUT);
                for (int i = 0; i < orders.size(); i++) {
                    List<EnrichmentException> errors = result.failures().get(i);
                    if (errors == null || errors.isEmpty()) {
                        sink.write(messageIds.get(i), result.items().get(i));
                    } else {
                        log(context, "message " + messageIds.get(i) + ": " + errors.get(0).getMessage());
                        failed.add(messageIds.get(i));
                    }
                }
            } catch (RuntimeException e) {
                // The batch as a whole failed (timeout, no context): retry every parsed message.
                log(context, "enrichment failed: " + e);
                failed.addAll(messageIds);
            }
        }

        List<BatchItemFailure> failures = new ArrayList<>();
        for (String id : failed) failures.add(new BatchItemFailure(id));
        return new SQSBatchResponse(failures);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String body) {
        if (body == null) return null;
        try {
            JsonNode node = json.readTree(body);
            return node != null && node.isObject() ? json.convertValue(node, Map.class) : null;
        } catch (JacksonException e) {
            return null;
        }
    }

    private static void log(Context context, String line) {
        if (context != null && context.getLogger() != null) context.getLogger().log(line + "\n");
        else System.err.println(line);
    }

    /** Before the snapshot: close every connection, so none is captured in it. */
    @Override
    public void beforeCheckpoint(org.crac.Context<? extends Resource> context) {
        runtime.resetChannels();
    }

    /**
     * After a restore: the snapshot may be restored many times, on other hosts, long after it was
     * taken. Reset the channels so the next call resolves the backend and connects afresh. The
     * context and the DataLoader cache stay as they were.
     */
    @Override
    public void afterRestore(org.crac.Context<? extends Resource> context) {
        runtime.resetChannels();
    }
}
