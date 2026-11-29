package dev.appiaworks.shiguchi.sample.enrich.kafka;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** The sample's own settings, under {@code sample.*} in {@code application.yml}. */
@ConfigurationProperties("sample")
public record SampleProperties(@DefaultValue Kafka kafka, @DefaultValue OpenSearch opensearch) {

    /**
     * @param enabled starts the consumer threads; the tests turn it off and drive the loops themselves
     * @param enrichTimeout how long one batch may take to enrich; keep it well under
     *     {@code max.poll.interval.ms}, since the poll thread waits for it
     */
    public record Kafka(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("localhost:9092") String bootstrapServers,
            @DefaultValue("book-enricher") String groupId,
            @DefaultValue("books") String booksTopic,
            @DefaultValue("author-updates") String authorUpdatesTopic,
            @DefaultValue("books-dlq") String dlqTopic,
            @DefaultValue("500") int maxPollRecords,
            @DefaultValue("2m") Duration enrichTimeout) {}

    public record OpenSearch(
            @DefaultValue("http://localhost:9200") String url, @DefaultValue("books") String index) {}
}
