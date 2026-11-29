package dev.appiaworks.shiguchi.sample.enrich.kafka;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** The sample's own settings, under {@code sample.*} in {@code application.yml}. */
@ConfigurationProperties("sample")
public record SampleProperties(@DefaultValue Kafka kafka, @DefaultValue OpenSearch opensearch) {

    /**
     * @param enabled starts the consumer threads; the tests turn it off and drive the loops themselves
     * @param enrichTimeout how long one batch may take to enrich (default 30s). It must exceed the
     *     per-call {@code shiguchi.graphql.data-loader.timeout} (10s) times the join depth, since each
     *     level of joins is one loader call after the other, and stay well under Kafka's {@code
     *     max.poll.interval.ms} (5 min), since the poll thread waits for it
     * @param format how record values are encoded on {@code books} and {@code author-updates}:
     *     {@code protobuf} (the default, the generated {@code Book} and {@code Author}) or {@code json}
     */
    public record Kafka(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("protobuf") Format format,
            @DefaultValue("localhost:9092") String bootstrapServers,
            @DefaultValue("book-enricher") String groupId,
            @DefaultValue("books") String booksTopic,
            @DefaultValue("author-updates") String authorUpdatesTopic,
            @DefaultValue("books-dlq") String dlqTopic,
            @DefaultValue("500") int maxPollRecords,
            @DefaultValue("30s") Duration enrichTimeout) {}

    /** The encoding of record values on the input topics; bound from {@code protobuf} or {@code json}. */
    public enum Format {
        PROTOBUF,
        JSON
    }

    public record OpenSearch(
            @DefaultValue("http://localhost:9200") String url, @DefaultValue("books") String index) {}
}
