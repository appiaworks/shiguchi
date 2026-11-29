package dev.appiaworks.shiguchi.sample.enrich.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.sample.enrich.kafka.proto.Author;
import dev.appiaworks.shiguchi.sample.enrich.kafka.proto.Book;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

/**
 * The sample as it runs by default ({@code sample.kafka.format=protobuf}): serialized {@link Book}
 * and {@link Author} records on real Kafka, documents in a real OpenSearch.
 *
 * <p>Each test uses its own book ids and authors, so the order the tests run in does not matter.
 * The number of {@code GetAuthors} calls is not asserted: how records group into polls depends on
 * partitions and timing.
 */
@SpringBootTest(
        classes = SampleEnrichKafkaApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"sample.kafka.group-id=it-protobuf", "sample.opensearch.index=books-protobuf"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS) // stop its consumers before the next class
class ProtobufPipelineIT extends ContainerPipelineSupport {

    private static final String INDEX = "books-protobuf";

    @Autowired
    AuthorBackend backend;

    @Test
    @DisplayName("GIVEN protobuf books naming known authors WHEN produced SHOULD index each with its author and deps")
    void GIVEN_protobufBooksNamingKnownAuthors_WHEN_produced_SHOULD_indexEachWithItsAuthorAndDeps() {
        send("books", "pb-1", book("pb-1", "The Dispossessed", "auth-1"), "acme");
        send("books", "pb-2", book("pb-2", "Kindred", "auth-2"), "acme");

        Map<String, Object> first = awaitDocument(INDEX, "pb-1", doc -> true);
        Map<String, Object> second = awaitDocument(INDEX, "pb-2", doc -> true);

        assertThat(first)
                .containsEntry("title", "The Dispossessed")
                .containsEntry("author", Map.of("id", "auth-1", "name", "Ursula K. Le Guin"))
                .containsEntry("deps", List.of("Author:auth-1"));
        assertThat(second)
                .containsEntry("author", Map.of("id", "auth-2", "name", "Octavia E. Butler"))
                .containsEntry("deps", List.of("Author:auth-2"));
        // The Kafka header tenant reached the backend as gRPC metadata x-tenant.
        assertThat(backend.calls())
                .anySatisfy(call -> {
                    assertThat(call.ids()).contains("auth-1");
                    assertThat(call.tenant()).isEqualTo("acme");
                });
    }

    @Test
    @DisplayName("GIVEN a protobuf book with no author WHEN produced SHOULD index it with a null author and no deps")
    void GIVEN_protobufBookWithNoAuthor_WHEN_produced_SHOULD_indexItWithNullAuthorAndNoDeps() {
        send("books", "pb-orphan", Book.newBuilder().setId("pb-orphan").setTitle("Anonymous").build().toByteArray(), "acme");

        Map<String, Object> document = awaitDocument(INDEX, "pb-orphan", doc -> true);

        assertThat(document)
                .containsEntry("title", "Anonymous")
                .containsEntry("author", null)
                .containsEntry("deps", List.of());
    }

    @Test
    @DisplayName("GIVEN the backend fails a book's author for good WHEN produced SHOULD dead-letter the original bytes and index nothing")
    void GIVEN_backendFailsAuthorForGood_WHEN_produced_SHOULD_deadLetterOriginalBytesAndIndexNothing() throws Exception {
        byte[] value = book("pb-broken", "Corrupt", "broken-7");
        send("books", "pb-broken", value, "acme");

        ConsumerRecord<String, byte[]> deadLetter = awaitDeadLetter("books-dlq", "pb-broken");

        assertThat(deadLetter.value()).isEqualTo(value);
        assertThat(header(deadLetter, BookBatchProcessor.DLQ_ERROR_HEADER))
                .contains("key=broken-7")
                .contains("INTERNAL");
        assertThat(header(deadLetter, "dlq-source")).startsWith("books-");
        assertThat(header(deadLetter, BookBatchProcessor.TENANT_HEADER)).isEqualTo("acme");
        assertThat(document(INDEX, "pb-broken")).isNull();
    }

    @Test
    @DisplayName("GIVEN a value that is not a protobuf Book WHEN produced SHOULD dead-letter it as it came")
    void GIVEN_valueThatIsNotProtobufBook_WHEN_produced_SHOULD_deadLetterItAsItCame() {
        byte[] value = "not a protobuf book".getBytes(StandardCharsets.UTF_8);
        send("books", "pb-garbage", value, "acme");

        ConsumerRecord<String, byte[]> deadLetter = awaitDeadLetter("books-dlq", "pb-garbage");

        assertThat(deadLetter.value()).isEqualTo(value);
        assertThat(header(deadLetter, BookBatchProcessor.DLQ_ERROR_HEADER)).isEqualTo("not a protobuf Book with an id");
    }

    @Test
    @DisplayName("GIVEN an indexed book WHEN its author is updated SHOULD rewrite the document with the new name")
    void GIVEN_indexedBook_WHEN_authorUpdated_SHOULD_rewriteDocumentWithNewName() {
        send("books", "pb-3", book("pb-3", "Exhalation", "auth-3"), "acme");
        awaitDocument(INDEX, "pb-3", doc -> doc.get("author") != null);

        send(
                "author-updates",
                "auth-3",
                Author.newBuilder().setId("auth-3").setName("Ted Chiang (updated)").build().toByteArray(),
                "acme");

        Map<String, Object> rewritten = awaitDocument(
                INDEX, "pb-3", doc -> "Ted Chiang (updated)".equals(((Map<?, ?>) doc.get("author")).get("name")));
        assertThat(rewritten).containsEntry("deps", List.of("Author:auth-3"));
    }

    private static byte[] book(String id, String title, String authorId) {
        return Book.newBuilder()
                .setId(id)
                .setTitle(title)
                .setAuthorId(authorId)
                .build()
                .toByteArray();
    }
}
