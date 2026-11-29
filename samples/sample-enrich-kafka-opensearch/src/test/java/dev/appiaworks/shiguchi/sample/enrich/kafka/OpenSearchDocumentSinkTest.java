package dev.appiaworks.shiguchi.sample.enrich.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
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
    /** Replies served first, one per request, before falling back to {@link #status} and {@link #reply}. */
    private final Deque<Map.Entry<Integer, String>> scripted = new ConcurrentLinkedDeque<>();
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
            Map.Entry<Integer, String> next = scripted.poll();
            byte[] out = (next == null ? reply : next.getValue()).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(next == null ? status : next.getKey(), out.length);
            try (OutputStream stream = exchange.getResponseBody()) {
                stream.write(out);
            }
        });
        server.start();
        sink = new OpenSearchDocumentSink(
                new SampleProperties.OpenSearch("http://127.0.0.1:" + server.getAddress().getPort(), "books"),
                json,
                Duration.ofMillis(1));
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
    @DisplayName("GIVEN a reply with a 400, a 409 and a 429 item WHEN bulk is called SHOULD reject the 400, accept the 409 and resend only the 429")
    void GIVEN_mixed_item_failures_WHEN_bulk_SHOULD_reject_permanent_and_retry_transient() {
        scripted.add(Map.entry(200, "{\"errors\":true,\"items\":["
                + "{\"index\":{\"_id\":\"b-1\",\"status\":400,\"error\":{\"reason\":\"bad field\"}}},"
                + "{\"index\":{\"_id\":\"b-2\",\"status\":409,\"error\":{\"reason\":\"version conflict\"}}},"
                + "{\"index\":{\"_id\":\"b-3\",\"status\":429,\"error\":{\"reason\":\"queue full\"}}}]}"));
        reply = "{\"errors\":false,\"items\":[{\"index\":{\"_id\":\"b-3\",\"status\":201}}]}";

        List<DocumentSink.Rejected> rejected = sink.bulk(List.of(
                new DocumentSink.Document("b-1", Map.of("id", "b-1")),
                new DocumentSink.Document("b-2", Map.of("id", "b-2")),
                new DocumentSink.Document("b-3", Map.of("id", "b-3"))));

        assertThat(rejected).containsExactly(new DocumentSink.Rejected(0, 400, "bad field"));
        assertThat(requests).hasSize(2);
        String[] retried = requests.get(1).body().split("\n");
        assertThat(retried).hasSize(2);
        assertThat(json.readTree(retried[0]).path("index").path("_id").asString()).isEqualTo("b-3");
    }

    @Test
    @DisplayName("GIVEN OpenSearch answers 503 every time WHEN bulk is called SHOULD try three times and throw")
    void GIVEN_persistent_503_WHEN_bulk_SHOULD_throw_after_three_attempts() {
        status = 503;
        reply = "{\"error\":\"unavailable\"}";

        assertThatThrownBy(() -> sink.bulk(List.of(new DocumentSink.Document("b-1", Map.of("id", "b-1")))))
                .hasMessageContaining("after 3 attempts");
        assertThat(requests).hasSize(OpenSearchDocumentSink.ATTEMPTS);
    }

    @Test
    @DisplayName("GIVEN an update by query that hit version conflicts WHEN updateByQuery is called SHOULD run it again and sum the updates")
    void GIVEN_version_conflicts_WHEN_updateByQuery_SHOULD_rerun() {
        scripted.add(Map.entry(200, "{}")); // the refresh
        scripted.add(Map.entry(200, "{\"updated\":2,\"version_conflicts\":1,\"failures\":[]}"));
        reply = "{\"updated\":1,\"version_conflicts\":0,\"failures\":[]}";

        long updated = sink.updateByQuery("Author:auth-1", AuthorUpdatesLoop.RENAME_SCRIPT, Map.of("name", "N"));

        assertThat(updated).isEqualTo(3);
        assertThat(requests).hasSize(3); // one refresh, then two runs
    }

    @Test
    @DisplayName("GIVEN an update by query reply with failures WHEN updateByQuery is called SHOULD throw")
    void GIVEN_update_by_query_failures_WHEN_updateByQuery_SHOULD_throw() {
        reply = "{\"updated\":1,\"failures\":[{\"cause\":{\"reason\":\"script error\"}}]}";

        assertThatThrownBy(() -> sink.updateByQuery("Author:auth-1", AuthorUpdatesLoop.RENAME_SCRIPT, Map.of("name", "N")))
                .hasMessageContaining("incomplete");
    }

    @Test
    @DisplayName("GIVEN an author rename WHEN updateByQuery is called SHOULD send a term query on deps with the painless script")
    void GIVEN_author_rename_WHEN_updateByQuery_SHOULD_send_term_query_and_script() {
        reply = "{\"updated\":3}";

        long updated = sink.updateByQuery("Author:auth-1", AuthorUpdatesLoop.RENAME_SCRIPT, Map.of("name", "New Name"));

        assertThat(updated).isEqualTo(3);
        assertThat(requests).hasSize(2);
        assertThat(requests.getFirst().method()).isEqualTo("POST");
        assertThat(requests.getFirst().uri()).isEqualTo("/books/_refresh");
        Request request = requests.get(1);
        assertThat(request.uri()).isEqualTo("/books/_update_by_query?conflicts=proceed&refresh=true");
        JsonNode body = json.readTree(request.body());
        assertThat(body.path("query").path("term").path("deps").asString()).isEqualTo("Author:auth-1");
        assertThat(body.path("script").path("source").asString()).isEqualTo(AuthorUpdatesLoop.RENAME_SCRIPT);
        assertThat(body.path("script").path("params").path("name").asString()).isEqualTo("New Name");
    }

    @Test
    @DisplayName("GIVEN the refresh fails WHEN updateByQuery is called SHOULD throw without running the update")
    void GIVEN_refresh_fails_WHEN_updateByQuery_SHOULD_throw_without_update() {
        status = 503;
        reply = "{\"error\":\"unavailable\"}";

        assertThatThrownBy(() -> sink.updateByQuery("Author:auth-1", AuthorUpdatesLoop.RENAME_SCRIPT, Map.of("name", "N")))
                .hasMessageContaining("Refresh before update by query failed");
        assertThat(requests).extracting(Request::uri).containsExactly("/books/_refresh");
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
