package dev.appiaworks.shiguchi.sample.enrich.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The requests {@link OpenSearchDocumentSink} sends, against a JDK HTTP server standing in for OpenSearch. */
class OpenSearchDocumentSinkTest {

    record Request(String method, String uri, String contentType, String body) {}

    private final JsonMapper json = JsonMapper.builder().build();
    private final List<Request> requests = new ArrayList<>();
    private HttpServer server;
    private volatile int status = 200;
    private volatile String reply = "{}";
    private OpenSearchDocumentSink sink;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(new Request(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().toString(),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    body));
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, out.length);
            try (OutputStream stream = exchange.getResponseBody()) {
                stream.write(out);
            }
        });
        server.start();
        sink = new OpenSearchDocumentSink(
                new SampleProperties.OpenSearch("http://127.0.0.1:" + server.getAddress().getPort(), "books"), json);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    @DisplayName("GIVEN two documents WHEN bulk is called SHOULD send one NDJSON _bulk request indexing each by id")
    void GIVEN_two_documents_WHEN_bulk_SHOULD_send_one_ndjson_request() {
        reply = "{\"errors\":false,\"items\":[]}";
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("id", "b-1");
        source.put("deps", List.of("Author:auth-1"));

        sink.bulk(List.of(new DocumentSink.Document("b-1", source), new DocumentSink.Document("b-2", Map.of("id", "b-2"))));

        assertThat(requests).hasSize(1);
        Request request = requests.getFirst();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.uri()).isEqualTo("/_bulk");
        assertThat(request.contentType()).isEqualTo("application/x-ndjson");
        assertThat(request.body()).endsWith("\n");
        String[] lines = request.body().split("\n");
        assertThat(lines).hasSize(4);
        assertThat(json.readTree(lines[0]).path("index").path("_id").asString()).isEqualTo("b-1");
        assertThat(json.readTree(lines[0]).path("index").path("_index").asString()).isEqualTo("books");
        assertThat(json.readTree(lines[1]).path("deps").get(0).asString()).isEqualTo("Author:auth-1");
        assertThat(json.readTree(lines[2]).path("index").path("_id").asString()).isEqualTo("b-2");
    }

    @Test
    @DisplayName("GIVEN OpenSearch reports a failed document WHEN bulk is called SHOULD throw")
    void GIVEN_bulk_reply_with_errors_WHEN_bulk_SHOULD_throw() {
        reply = "{\"errors\":true,\"items\":[{\"index\":{\"_id\":\"b-1\",\"status\":400,"
                + "\"error\":{\"type\":\"mapper_parsing_exception\",\"reason\":\"bad field\"}}}]}";

        assertThatThrownBy(() -> sink.bulk(List.of(new DocumentSink.Document("b-1", Map.of("id", "b-1")))))
                .hasMessageContaining("b-1: bad field");
    }

    @Test
    @DisplayName("GIVEN an author rename WHEN updateByQuery is called SHOULD send a term query on deps with the painless script")
    void GIVEN_author_rename_WHEN_updateByQuery_SHOULD_send_term_query_and_script() {
        reply = "{\"updated\":3}";

        long updated = sink.updateByQuery("Author:auth-1", AuthorUpdatesLoop.RENAME_SCRIPT, Map.of("name", "New Name"));

        assertThat(updated).isEqualTo(3);
        Request request = requests.getFirst();
        assertThat(request.uri()).isEqualTo("/books/_update_by_query?conflicts=proceed&refresh=true");
        JsonNode body = json.readTree(request.body());
        assertThat(body.path("query").path("term").path("deps").asString()).isEqualTo("Author:auth-1");
        assertThat(body.path("script").path("source").asString()).isEqualTo(AuthorUpdatesLoop.RENAME_SCRIPT);
        assertThat(body.path("script").path("params").path("name").asString()).isEqualTo("New Name");
    }

    @Test
    @DisplayName("GIVEN the index already exists WHEN ensureIndex is called SHOULD map deps as a keyword and not throw")
    void GIVEN_existing_index_WHEN_ensureIndex_SHOULD_not_throw() {
        status = 400;
        reply = "{\"error\":{\"type\":\"resource_already_exists_exception\"},\"status\":400}";

        sink.ensureIndex();

        Request request = requests.getFirst();
        assertThat(request.method()).isEqualTo("PUT");
        assertThat(request.uri()).isEqualTo("/books");
        assertThat(json.readTree(request.body()).path("mappings").path("properties").path("deps").path("type").asString())
                .isEqualTo("keyword");
    }
}
