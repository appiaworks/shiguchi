package dev.appiaworks.shiguchi.sample.enrich.lambda;

import java.util.Map;

/** Where enriched orders go: a queue, a table, an index. Only successfully enriched messages arrive. */
public interface Sink {

    /**
     * @param messageId the SQS message the order came from
     * @param order the enriched order, as the plan shaped it
     */
    void write(String messageId, Map<String, Object> order);
}
