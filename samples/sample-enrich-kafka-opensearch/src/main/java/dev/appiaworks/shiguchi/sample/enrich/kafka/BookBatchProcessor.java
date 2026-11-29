package dev.appiaworks.shiguchi.sample.enrich.kafka;

import com.google.protobuf.InvalidProtocolBufferException;
import dev.appiaworks.shiguchi.graphql.EnrichResult;
import dev.appiaworks.shiguchi.graphql.Enricher;
import dev.appiaworks.shiguchi.graphql.EnrichmentException;
import dev.appiaworks.shiguchi.graphql.EnrichmentPlan;
import dev.appiaworks.shiguchi.graphql.EntityRef;
import dev.appiaworks.shiguchi.sample.enrich.kafka.proto.Book;
import io.grpc.Metadata;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns one polled batch of {@code books} records into one {@code _bulk} write plus dead letters.
 *
 * <ol>
 *   <li>Decode each value, as {@code sample.kafka.format} says. With {@code protobuf} (the default)
 *       it is a serialized {@link Book}, handed to the enricher as the message itself; with {@code
 *       json} it is a JSON object, handed over as a map. A value that does not decode, or has no
 *       {@code id}, is dead-lettered with its original bytes.
 *   <li>Enrich with the one plan, one {@link Enricher#enrich} call per tenant (the Kafka header
 *       {@code tenant} goes to the backend as gRPC metadata {@code x-tenant}). Within a call, every
 *       author the batch names is loaded in one {@code GetAuthors}, minus those in the cache.
 *   <li>When any failure is transient (a gRPC {@code UNAVAILABLE}, {@code DEADLINE_EXCEEDED},
 *       {@code RESOURCE_EXHAUSTED} or {@code ABORTED}: the backend is down, not the record bad), the
 *       whole batch throws {@link TransientFailureException}, so an outage is retried rather than
 *       dead-lettered and committed.
 *   <li>Each other item with a failure (by index in {@link EnrichResult#failures()}) goes to {@code
 *       books-dlq} with the error in the {@code dlq-error} header; the rest become documents with a
 *       {@code deps} array, written in one {@link DocumentSink#bulk} call. A document OpenSearch
 *       rejects for good (a mapping error, say) is dead-lettered too, so one bad document cannot
 *       stall the partition.
 * </ol>
 *
 * <p>It throws when the bulk or a dead-letter send fails: the caller then does not commit, and the
 * batch is read again (at-least-once). Documents are indexed by book id, so a replay overwrites
 * rather than duplicates.
 *
 * <p><b>Tenants and the cache.</b> The {@code Author} cache is keyed by author id alone; the tenant
 * header is not part of the key. The sample assumes an author id names the same author for every
 * tenant ({@code x-tenant} is for routing and accounting at the backend). If a backend can return a
 * different author for the same id per tenant, make the ids tenant-qualified ({@code acme/auth-1}) or
 * turn the cache off; otherwise one tenant's author is served to another.
 */
public class BookBatchProcessor {

    private static final Logger log = LoggerFactory.getLogger(BookBatchProcessor.class);

    public static final String TENANT_HEADER = "tenant";
    public static final String DLQ_ERROR_HEADER = "dlq-error";
    static final Metadata.Key<String> X_TENANT = Metadata.Key.of("x-tenant", Metadata.ASCII_STRING_MARSHALLER);
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    /** Thrown when a failure in the batch is transient: the batch is not committed and is read again. */
    public static final class TransientFailureException extends RuntimeException {
        TransientFailureException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** What one batch came to. */
    public record Outcome(int indexed, int deadLettered) {}

    private final Enricher enricher;
    private final EnrichmentPlan plan;
    private final DocumentSink sink;
    private final Producer<String, byte[]> dlqProducer;
    private final String dlqTopic;
    private final Duration enrichTimeout;
    private final SampleProperties.Format format;
    private final JsonMapper json;

    public BookBatchProcessor(
            Enricher enricher,
            EnrichmentPlan plan,
            DocumentSink sink,
            Producer<String, byte[]> dlqProducer,
            String dlqTopic,
            Duration enrichTimeout,
            SampleProperties.Format format,
            JsonMapper json) {
        this.enricher = enricher;
        this.plan = plan;
        this.sink = sink;
        this.dlqProducer = dlqProducer;
        this.dlqTopic = dlqTopic;
        this.enrichTimeout = enrichTimeout;
        this.format = format;
        this.json = json;
    }

    public Outcome process(List<ConsumerRecord<String, byte[]>> records) {
        List<DocumentSink.Document> documents = new ArrayList<>();
        List<ConsumerRecord<String, byte[]>> documentRecords = new ArrayList<>();
        List<ProducerRecord<String, byte[]>> deadLetters = new ArrayList<>();

        // Decode, and group the good records by tenant: metadata is per enrich call.
        Map<String, List<Integer>> byTenant = new LinkedHashMap<>();
        List<Object> decoded = new ArrayList<>(records.size());
        for (int i = 0; i < records.size(); i++) {
            ConsumerRecord<String, byte[]> record = records.get(i);
            Object book = decode(record.value());
            decoded.add(book);
            if (book == null) {
                deadLetters.add(deadLetter(
                        record,
                        format == SampleProperties.Format.PROTOBUF
                                ? "not a protobuf Book with an id"
                                : "not a JSON object with an id"));
            } else {
                byTenant.computeIfAbsent(tenant(record), t -> new ArrayList<>()).add(i);
            }
        }

        for (Map.Entry<String, List<Integer>> group : byTenant.entrySet()) {
            List<Integer> indexes = group.getValue();
            // Book messages or maps: the enricher takes either, and returns JSON-shaped maps.
            List<Object> items = new ArrayList<>(indexes.size());
            for (int i : indexes) {
                items.add(decoded.get(i));
            }
            Metadata metadata = new Metadata();
            if (group.getKey() != null) {
                metadata.put(X_TENANT, group.getKey());
            }
            // Block: this is the poll thread, and waiting here is the back-pressure. The batch must
            // finish within max.poll.interval.ms.
            EnrichResult result = enricher.enrich(plan, items, metadata).block(enrichTimeout);

            for (List<EnrichmentException> failures : result.failures().values()) {
                if (GrpcFailures.anyTransient(failures)) {
                    throw new TransientFailureException(
                            "Transient enrichment failure, batch will be retried: " + describe(failures),
                            failures.getFirst());
                }
            }
            for (int j = 0; j < items.size(); j++) {
                ConsumerRecord<String, byte[]> record = records.get(indexes.get(j));
                List<EnrichmentException> failures = result.failures().get(j);
                if (failures != null && !failures.isEmpty()) {
                    deadLetters.add(deadLetter(record, describe(failures)));
                } else {
                    documents.add(document(
                            result.items().get(j), result.dependencies().getOrDefault(j, Set.of())));
                    documentRecords.add(record);
                }
            }
        }

        int indexed = documents.size();
        if (!documents.isEmpty()) {
            for (DocumentSink.Rejected rejected : sink.bulk(documents)) {
                deadLetters.add(deadLetter(
                        documentRecords.get(rejected.index()),
                        "index rejected (" + rejected.status() + "): " + rejected.reason()));
                indexed--;
            }
        }
        send(deadLetters);
        log.info("Batch of {}: {} indexed, {} dead-lettered", records.size(), indexed, deadLetters.size());
        return new Outcome(indexed, deadLetters.size());
    }

    /** A {@link Book} (protobuf) or a map (json) with an id, or {@code null} for a dead letter. */
    private Object decode(byte[] value) {
        if (value == null) {
            return null; // a tombstone
        }
        if (format == SampleProperties.Format.PROTOBUF) {
            try {
                Book book = Book.parseFrom(value);
                // proto3: an unset string reads as "", so an empty id means none was sent
                return book.getId().isEmpty() ? null : book;
            } catch (InvalidProtocolBufferException e) {
                return null;
            }
        }
        try {
            Map<String, Object> book = json.readValue(value, MAP);
            return book != null && book.get("id") instanceof String ? book : null;
        } catch (JacksonException e) {
            return null;
        }
    }

    private static String tenant(ConsumerRecord<String, byte[]> record) {
        Header header = record.headers().lastHeader(TENANT_HEADER);
        return header == null || header.value() == null
                ? null
                : new String(header.value(), StandardCharsets.UTF_8);
    }

    /** The enriched item plus {@code deps}: every entity it was built from, as {@code Type:id}. */
    private static DocumentSink.Document document(Map<String, Object> item, Set<EntityRef> dependencies) {
        Map<String, Object> source = new LinkedHashMap<>(item);
        source.put(
                "deps",
                dependencies.stream()
                        .map(ref -> ref.name() + ":" + ref.id())
                        .sorted()
                        .toList());
        return new DocumentSink.Document((String) item.get("id"), source);
    }

    private static String describe(List<EnrichmentException> failures) {
        List<String> parts = new ArrayList<>();
        for (EnrichmentException e : failures) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            parts.add(e.path() + " key=" + e.key() + ": " + cause.getMessage());
        }
        return String.join("; ", parts);
    }

    /** The record as it came, original key and bytes, plus where it came from and why it failed. */
    private ProducerRecord<String, byte[]> deadLetter(ConsumerRecord<String, byte[]> record, String error) {
        RecordHeaders headers = new RecordHeaders(record.headers().toArray());
        headers.add(DLQ_ERROR_HEADER, error.getBytes(StandardCharsets.UTF_8));
        headers.add(
                "dlq-source",
                (record.topic() + "-" + record.partition() + "@" + record.offset()).getBytes(StandardCharsets.UTF_8));
        return new ProducerRecord<>(dlqTopic, null, record.key(), record.value(), headers);
    }

    /** Sends every dead letter and waits for all of them: a lost dead letter must stop the commit too. */
    private void send(List<ProducerRecord<String, byte[]>> deadLetters) {
        List<Future<?>> sent = new ArrayList<>(deadLetters.size());
        for (ProducerRecord<String, byte[]> record : deadLetters) {
            sent.add(dlqProducer.send(record));
        }
        for (Future<?> future : sent) {
            try {
                future.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while sending dead letters", e);
            } catch (ExecutionException e) {
                throw new IllegalStateException("Dead letter send failed", e.getCause());
            }
        }
    }
}
