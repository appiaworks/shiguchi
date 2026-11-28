package dev.appiaworks.shiguchi.sample.enrich.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.appiaworks.shiguchi.graphql.DataLoaderCaches;
import dev.appiaworks.shiguchi.graphql.Enricher;
import dev.appiaworks.shiguchi.graphql.EnrichmentPlan;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole pipeline against the real Spring context (headless, the Author backend on a random port,
 * the gateway's real Enricher, loaders and Author cache), with Kafka replaced by {@link MockConsumer}
 * / {@link MockProducer} and OpenSearch by {@link FakeSink}. No Docker.
 */
@SpringBootTest(
        classes = SampleEnrichKafkaApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "sample.kafka.enabled=false")
class BookEnrichmentPipelineTest {

    private static final TopicPartition BOOKS = new TopicPartition("books", 0);
    private static final TopicPartition AUTHOR_UPDATES = new TopicPartition("author-updates", 0);
    private static final int BACKEND_PORT = freePort();

    @DynamicPropertySource
    static void backendPort(DynamicPropertyRegistry registry) {
        registry.add("spring.grpc.server.port", () -> BACKEND_PORT);
        // Boot binds a list from one property source, so the whole entry is repeated here, not just the port.
        registry.add("shiguchi.services[0].name", () -> "library");
        registry.add("shiguchi.services[0].host", () -> "localhost");
        registry.add("shiguchi.services[0].port", () -> BACKEND_PORT);
        registry.add("shiguchi.services[0].mode", () -> "STATIC");
        registry.add(
                "shiguchi.services[0].static-service-classes[0]",
                () -> "dev.appiaworks.shiguchi.sample.enrich.kafka.proto.LibraryGrpc");
    }

    @Autowired
    Enricher enricher;

    @Autowired
    EnrichmentPlan bookPlan;

    @Autowired
    DataLoaderCaches caches;

    @Autowired
    AuthorBackend backend;

    private final JsonMapper json = JsonMapper.builder().build();
    private FakeSink sink;
    private MockConsumer<String, String> consumer;
    private MockProducer<String, String> dlq;
    private BooksLoop loop;
    private long nextOffset;

    @BeforeEach
    void setUp() {
        caches.evictAll("Author");
        backend.clearCalls();
        sink = new FakeSink();
        consumer = mockConsumer(BOOKS);
        dlq = new MockProducer<>(true, null, new StringSerializer(), new StringSerializer());
        loop = new BooksLoop(
                consumer,
                new BookBatchProcessor(enricher, bookPlan, sink, dlq, "books-dlq", Duration.ofSeconds(30), json));
        nextOffset = 0;
    }

    @Test
    @DisplayName("GIVEN a batch naming three distinct authors WHEN it is processed SHOULD make one GetAuthors call with the three and index every book")
    void GIVEN_batch_with_distinct_authors_WHEN_processed_SHOULD_make_one_GetAuthors_call_and_bulk_once() {
        addBooks("acme", "auth-1", "auth-2", "auth-1", "auth-3");

        BookBatchProcessor.Outcome outcome = loop.pollOnce(Duration.ZERO);

        assertThat(outcome).isEqualTo(new BookBatchProcessor.Outcome(4, 0));
        assertThat(backend.calls()).hasSize(1);
        assertThat(backend.calls().getFirst().ids()).containsExactlyInAnyOrder("auth-1", "auth-2", "auth-3");
        // The Kafka header `tenant` reached the backend as gRPC metadata `x-tenant`.
        assertThat(backend.calls().getFirst().tenant()).isEqualTo("acme");

        assertThat(sink.bulks).hasSize(1);
        List<DocumentSink.Document> documents = sink.bulks.getFirst();
        assertThat(documents).extracting(DocumentSink.Document::id).containsExactly("b-0", "b-1", "b-2", "b-3");
        DocumentSink.Document first = documents.getFirst();
        assertThat(first.source())
                .containsEntry("id", "b-0")
                .containsEntry("title", "Book 0")
                .containsEntry("author", Map.of("id", "auth-1", "name", "Ursula K. Le Guin"))
                .containsEntry("deps", List.of("Author:auth-1"));
        assertThat(dlq.history()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN the authors of a batch were loaded once WHEN a second batch names the same authors SHOULD make no GetAuthors call")
    void GIVEN_authors_already_loaded_WHEN_repeat_batch_processed_SHOULD_make_no_backend_call() {
        addBooks("acme", "auth-1", "auth-2", "auth-3");
        loop.pollOnce(Duration.ZERO);
        assertThat(backend.calls()).hasSize(1);
        backend.clearCalls();

        addBooks("acme", "auth-3", "auth-2", "auth-1", "auth-2");
        BookBatchProcessor.Outcome outcome = loop.pollOnce(Duration.ZERO);

        assertThat(backend.calls()).isEmpty();
        assertThat(outcome).isEqualTo(new BookBatchProcessor.Outcome(4, 0));
        assertThat(sink.bulks).hasSize(2);
        assertThat(sink.bulks.getLast().getFirst().source())
                .containsEntry("author", Map.of("id", "auth-3", "name", "Ted Chiang"));
    }

    @Test
    @DisplayName("GIVEN a batch where one author key fails to load WHEN it is processed SHOULD dead-letter exactly the records of that author and bulk the rest")
    void GIVEN_failing_author_key_WHEN_processed_SHOULD_dead_letter_those_records_and_bulk_the_rest() {
        // A failed GetAuthors call fails every key it carried, so the good authors are cached first:
        // the batch below then sends only the broken key to the backend.
        addBooks("acme", "auth-1", "auth-2");
        loop.pollOnce(Duration.ZERO);
        backend.clearCalls();
        sink.bulks.clear();

        long firstOffset = nextOffset;
        addBooks("acme", "auth-1", "broken-7", "auth-2", "broken-7");
        BookBatchProcessor.Outcome outcome = loop.pollOnce(Duration.ZERO);

        assertThat(backend.calls()).hasSize(1);
        assertThat(backend.calls().getFirst().ids()).containsExactly("broken-7");
        assertThat(outcome).isEqualTo(new BookBatchProcessor.Outcome(2, 2));

        assertThat(sink.bulks).hasSize(1);
        assertThat(sink.bulks.getFirst())
                .extracting(DocumentSink.Document::id)
                .containsExactly("b-" + firstOffset, "b-" + (firstOffset + 2));

        List<ProducerRecord<String, String>> deadLetters = dlq.history();
        assertThat(deadLetters).extracting(ProducerRecord::key)
                .containsExactly("b-" + (firstOffset + 1), "b-" + (firstOffset + 3));
        assertThat(deadLetters).allSatisfy(record -> {
            assertThat(record.topic()).isEqualTo("books-dlq");
            String error = header(record, BookBatchProcessor.DLQ_ERROR_HEADER);
            assertThat(error).contains("author").contains("broken-7");
            // The original headers travel with the dead letter.
            assertThat(header(record, BookBatchProcessor.TENANT_HEADER)).isEqualTo("acme");
        });
        // The failure was not cached: the next batch asks again.
        addBooks("acme", "broken-7");
        loop.pollOnce(Duration.ZERO);
        assertThat(backend.calls()).hasSize(2);
    }

    @Test
    @DisplayName("GIVEN a batch whose author store is down WHEN it is processed SHOULD neither dead-letter nor commit and SHOULD rewind for a retry")
    void GIVEN_transient_backend_failure_WHEN_processed_SHOULD_retry_the_batch_not_dead_letter() {
        addBooks("acme", "auth-1", "down-1", "auth-2");

        assertThatThrownBy(() -> loop.pollOnce(Duration.ZERO))
                .isInstanceOf(BookBatchProcessor.TransientFailureException.class)
                .hasMessageContaining("down-1");

        assertThat(dlq.history()).isEmpty();
        assertThat(sink.bulks).isEmpty();
        assertThat(consumer.committed(Set.of(BOOKS)).get(BOOKS)).isNull();
        assertThat(consumer.position(BOOKS)).isZero();
    }

    @Test
    @DisplayName("GIVEN OpenSearch rejects one document for good WHEN the batch is processed SHOULD dead-letter that record, index the rest and commit")
    void GIVEN_rejected_document_WHEN_processed_SHOULD_dead_letter_it_and_commit() {
        addBooks("acme", "auth-1", "auth-2", "auth-3");
        sink.rejections = documents -> List.of(new DocumentSink.Rejected(1, 400, "mapper_parsing_exception"));

        BookBatchProcessor.Outcome outcome = loop.pollOnce(Duration.ZERO);

        assertThat(outcome).isEqualTo(new BookBatchProcessor.Outcome(2, 1));
        assertThat(dlq.history()).extracting(ProducerRecord::key).containsExactly("b-1");
        assertThat(header(dlq.history().getFirst(), BookBatchProcessor.DLQ_ERROR_HEADER))
                .isEqualTo("index rejected (400): mapper_parsing_exception");
        assertThat(consumer.committed(Set.of(BOOKS)).get(BOOKS)).isEqualTo(new OffsetAndMetadata(3));
    }

    @Test
    @DisplayName("GIVEN a batch WHEN the bulk succeeds SHOULD commit the offsets only after the bulk")
    void GIVEN_batch_WHEN_bulk_succeeds_SHOULD_commit_after_bulk() {
        addBooks("acme", "auth-1", "auth-2", "auth-3");
        sink.onBulk = () -> sink.committedDuringBulk = consumer.committed(Set.of(BOOKS)).get(BOOKS);

        loop.pollOnce(Duration.ZERO);

        assertThat(sink.bulks).hasSize(1);
        assertThat(sink.committedDuringBulk).isNull();
        assertThat(consumer.committed(Set.of(BOOKS)).get(BOOKS)).isEqualTo(new OffsetAndMetadata(3));
    }

    @Test
    @DisplayName("GIVEN a batch WHEN the bulk throws SHOULD not commit and SHOULD rewind to the start of the batch")
    void GIVEN_batch_WHEN_bulk_throws_SHOULD_not_commit_and_rewind() {
        addBooks("acme", "auth-1", "auth-2", "auth-3");
        sink.onBulk = () -> {
            throw new IllegalStateException("OpenSearch down");
        };

        assertThatThrownBy(() -> loop.pollOnce(Duration.ZERO)).hasMessage("OpenSearch down");

        assertThat(consumer.committed(Set.of(BOOKS)).get(BOOKS)).isNull();
        assertThat(consumer.position(BOOKS)).isZero();

        // OpenSearch is back: the same records are read again and committed after the bulk.
        sink.onBulk = () -> {};
        nextOffset = 0;
        addBooks("acme", "auth-1", "auth-2", "auth-3");
        loop.pollOnce(Duration.ZERO);
        assertThat(sink.bulks).hasSize(1);
        assertThat(consumer.committed(Set.of(BOOKS)).get(BOOKS)).isEqualTo(new OffsetAndMetadata(3));
    }

    @Test
    @DisplayName("GIVEN an author update WHEN it is applied SHOULD update the cache so the next batch has the new name with no backend call and SHOULD update by query on Author:<id>")
    void GIVEN_author_update_WHEN_applied_SHOULD_refresh_cache_and_update_by_query() {
        addBooks("acme", "auth-1");
        loop.pollOnce(Duration.ZERO);
        assertThat(backend.calls()).hasSize(1);
        backend.clearCalls();

        MockConsumer<String, String> updates = mockConsumer(AUTHOR_UPDATES);
        updates.addRecord(record(AUTHOR_UPDATES, 0, "auth-1", "{\"id\":\"auth-1\",\"name\":\"Ursula Le Guin\"}", null));
        AuthorUpdatesLoop authorsLoop = new AuthorUpdatesLoop(updates, caches, sink, json);

        int applied = authorsLoop.pollOnce(Duration.ZERO);

        assertThat(applied).isEqualTo(1);
        assertThat(sink.updates).containsExactly(new FakeSink.Update(
                "Author:auth-1", AuthorUpdatesLoop.RENAME_SCRIPT, Map.of("name", "Ursula Le Guin")));
        assertThat(updates.committed(Set.of(AUTHOR_UPDATES)).get(AUTHOR_UPDATES))
                .isEqualTo(new OffsetAndMetadata(1));

        addBooks("acme", "auth-1");
        loop.pollOnce(Duration.ZERO);

        assertThat(backend.calls()).isEmpty();
        assertThat(sink.bulks.getLast().getFirst().source())
                .containsEntry("author", Map.of("id", "auth-1", "name", "Ursula Le Guin"))
                .containsEntry("deps", List.of("Author:auth-1"));
    }

    // --- helpers ---

    private void addBooks(String tenant, String... authorIds) {
        for (String authorId : authorIds) {
            long offset = nextOffset++;
            String value = "{\"id\":\"b-%d\",\"title\":\"Book %d\",\"authorId\":\"%s\"}".formatted(offset, offset, authorId);
            consumer.addRecord(record(BOOKS, offset, "b-" + offset, value, tenant));
        }
    }

    private static ConsumerRecord<String, String> record(
            TopicPartition tp, long offset, String key, String value, String tenant) {
        RecordHeaders headers = new RecordHeaders();
        if (tenant != null) {
            headers.add(BookBatchProcessor.TENANT_HEADER, tenant.getBytes(StandardCharsets.UTF_8));
        }
        return new ConsumerRecord<>(
                tp.topic(),
                tp.partition(),
                offset,
                0L,
                TimestampType.CREATE_TIME,
                -1,
                -1,
                key,
                value,
                headers,
                Optional.empty());
    }

    private static MockConsumer<String, String> mockConsumer(TopicPartition tp) {
        MockConsumer<String, String> consumer = new MockConsumer<>("earliest");
        consumer.assign(List.of(tp));
        consumer.updateBeginningOffsets(Map.of(tp, 0L));
        return consumer;
    }

    private static String header(ProducerRecord<String, String> record, String name) {
        return new String(record.headers().lastHeader(name).value(), StandardCharsets.UTF_8);
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Records what would have gone to OpenSearch. */
    static final class FakeSink implements DocumentSink {

        record Update(String depsTerm, String script, Map<String, Object> params) {}

        final List<List<Document>> bulks = new ArrayList<>();
        final List<Update> updates = new ArrayList<>();
        Runnable onBulk = () -> {};
        Function<List<Document>, List<Rejected>> rejections = documents -> List.of();
        OffsetAndMetadata committedDuringBulk;

        @Override
        public void ensureIndex() {}

        @Override
        public List<Rejected> bulk(List<Document> documents) {
            onBulk.run();
            bulks.add(List.copyOf(documents));
            return rejections.apply(documents);
        }

        @Override
        public long updateByQuery(String depsTerm, String painlessScript, Map<String, Object> params) {
            updates.add(new Update(depsTerm, painlessScript, Map.copyOf(params)));
            return 1;
        }
    }
}
