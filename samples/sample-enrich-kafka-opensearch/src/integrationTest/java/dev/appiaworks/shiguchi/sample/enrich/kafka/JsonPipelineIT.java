package dev.appiaworks.shiguchi.sample.enrich.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

/**
 * The sample with {@code sample.kafka.format=json}: JSON objects on real Kafka. It reads topics of
 * its own, so it never sees the protobuf records of {@link ProtobufPipelineIT}.
 */
@SpringBootTest(
        classes = SampleEnrichKafkaApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
            "sample.kafka.format=json",
            "sample.kafka.group-id=it-json",
            "sample.kafka.books-topic=books-json",
            "sample.kafka.author-updates-topic=author-updates-json",
            "sample.kafka.dlq-topic=books-json-dlq",
            "sample.opensearch.index=books-json"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS) // stop its consumers before the next class
class JsonPipelineIT extends ContainerPipelineSupport {

    private static final String INDEX = "books-json";

    @Test
    @DisplayName("GIVEN a JSON book naming a known author WHEN produced SHOULD index it with its author and deps")
    void GIVEN_jsonBookNamingKnownAuthor_WHEN_produced_SHOULD_indexItWithItsAuthorAndDeps() {
        send("books-json", "json-1", utf8("{\"id\":\"json-1\",\"title\":\"Dune\",\"authorId\":\"auth-2\"}"), "acme");

        Map<String, Object> document = awaitDocument(INDEX, "json-1", doc -> true);

        assertThat(document)
                .containsEntry("title", "Dune")
                .containsEntry("author", Map.of("id", "auth-2", "name", "Octavia E. Butler"))
                .containsEntry("deps", List.of("Author:auth-2"));
    }

    @Test
    @DisplayName("GIVEN a JSON object with no id WHEN produced SHOULD dead-letter it as it came")
    void GIVEN_jsonObjectWithNoId_WHEN_produced_SHOULD_deadLetterItAsItCame() {
        byte[] value = utf8("{\"title\":\"no id\"}");
        send("books-json", "json-no-id", value, "acme");

        ConsumerRecord<String, byte[]> deadLetter = awaitDeadLetter("books-json-dlq", "json-no-id");

        assertThat(deadLetter.value()).isEqualTo(value);
        assertThat(header(deadLetter, BookBatchProcessor.DLQ_ERROR_HEADER)).isEqualTo("not a JSON object with an id");
    }

    @Test
    @DisplayName("GIVEN an indexed JSON book WHEN a JSON author update arrives SHOULD rewrite the document")
    void GIVEN_indexedJsonBook_WHEN_jsonAuthorUpdateArrives_SHOULD_rewriteDocument() {
        send("books-json", "json-3", utf8("{\"id\":\"json-3\",\"title\":\"Stories of Your Life\",\"authorId\":\"auth-3\"}"), "acme");
        awaitDocument(INDEX, "json-3", doc -> doc.get("author") != null);

        send("author-updates-json", "auth-3", utf8("{\"id\":\"auth-3\",\"name\":\"T. Chiang\"}"), "acme");

        awaitDocument(INDEX, "json-3", doc -> "T. Chiang".equals(((Map<?, ?>) doc.get("author")).get("name")));
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
