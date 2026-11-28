package dev.appiaworks.shiguchi.sample.enrich.kafka;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link DocumentSink} over the OpenSearch REST API with {@code java.net.http}: no client library,
 * three endpoints ({@code PUT /<index>}, {@code POST /_bulk}, {@code POST /<index>/_update_by_query}).
 */
public class OpenSearchDocumentSink implements DocumentSink {

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String baseUrl;
    private final String index;
    private final JsonMapper json;

    public OpenSearchDocumentSink(SampleProperties.OpenSearch properties, JsonMapper json) {
        this.baseUrl = properties.url().replaceAll("/+$", "");
        this.index = properties.index();
        this.json = json;
    }

    /**
     * {@code deps} must be a {@code keyword}: dynamic mapping would make it {@code text}, analysed into
     * tokens, and the exact {@code term} query of {@link #updateByQuery} would match nothing.
     */
    @Override
    public void ensureIndex() {
        Map<String, Object> mapping = Map.of(
                "mappings",
                Map.of(
                        "properties",
                        Map.of(
                                "id", Map.of("type", "keyword"),
                                "title", Map.of("type", "text"),
                                "deps", Map.of("type", "keyword"),
                                "author",
                                        Map.of(
                                                "properties",
                                                Map.of(
                                                        "id", Map.of("type", "keyword"),
                                                        "name", Map.of("type", "text"))))));
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/" + index))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(mapping))));
        if (response.statusCode() / 100 != 2 && !response.body().contains("resource_already_exists_exception")) {
            throw new IllegalStateException(
                    "Creating index " + index + " failed: " + response.statusCode() + " " + response.body());
        }
    }

    @Override
    public void bulk(List<Document> documents) {
        StringBuilder body = new StringBuilder();
        for (Document document : documents) {
            Map<String, Object> action = Map.of("index", Map.of("_index", index, "_id", document.id()));
            body.append(json.writeValueAsString(action)).append('\n');
            body.append(json.writeValueAsString(document.source())).append('\n');
        }
        HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/_bulk"))
                .header("Content-Type", "application/x-ndjson")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())));
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("Bulk failed: " + response.statusCode() + " " + response.body());
        }
        // A 200 can still carry per-document failures.
        JsonNode reply = json.readTree(response.body());
        if (reply.path("errors").asBoolean(false)) {
            List<String> errors = new ArrayList<>();
            for (JsonNode item : reply.path("items")) {
                JsonNode error = item.path("index").path("error");
                if (!error.isMissingNode()) {
                    errors.add(item.path("index").path("_id").asString() + ": "
                            + error.path("reason").asString());
                }
            }
            throw new IllegalStateException("Bulk had failed documents: " + errors);
        }
    }

    @Override
    public long updateByQuery(String depsTerm, String painlessScript, Map<String, Object> params) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("query", Map.of("term", Map.of("deps", depsTerm)));
        request.put("script", Map.of("lang", "painless", "source", painlessScript, "params", params));
        HttpResponse<String> response = send(HttpRequest.newBuilder(
                        uri("/" + index + "/_update_by_query?conflicts=proceed&refresh=true"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(request))));
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException(
                    "Update by query failed: " + response.statusCode() + " " + response.body());
        }
        return json.readTree(response.body()).path("updated").asLong(0);
    }

    private URI uri(String path) {
        return URI.create(baseUrl + path);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) {
        try {
            return http.send(request.timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("OpenSearch at " + baseUrl + " unreachable: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while calling OpenSearch", e);
        }
    }
}
