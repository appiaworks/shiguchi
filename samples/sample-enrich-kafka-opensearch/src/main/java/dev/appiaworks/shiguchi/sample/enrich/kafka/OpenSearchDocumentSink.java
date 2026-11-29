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
    private final Duration retryBackoff;

    /** How many times a transiently failing request is sent, in all. */
    static final int ATTEMPTS = 3;

    public OpenSearchDocumentSink(SampleProperties.OpenSearch properties, JsonMapper json) {
        this(properties, json, Duration.ofMillis(200));
    }

    /** @param retryBackoff the pause before the first retry; it doubles for each one after */
    OpenSearchDocumentSink(SampleProperties.OpenSearch properties, JsonMapper json, Duration retryBackoff) {
        this.retryBackoff = retryBackoff;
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

    /**
     * Per item: 2xx is written; 409 (a version conflict: a newer write got there first) counts as
     * written; 429 and 5xx are sent again, up to {@link #ATTEMPTS} times in all with a doubling pause;
     * any other status is {@link Rejected rejected} for good. A whole request answered 429 or 5xx is
     * retried the same way. Whatever is still transient after the last attempt makes it throw.
     */
    @Override
    public List<Rejected> bulk(List<Document> documents) {
        List<Rejected> rejected = new ArrayList<>();
        List<Integer> pending = new ArrayList<>(documents.size());
        for (int i = 0; i < documents.size(); i++) pending.add(i);
        String lastError = null;
        for (int attempt = 1; attempt <= ATTEMPTS && !pending.isEmpty(); attempt++) {
            if (attempt > 1) pause(retryBackoff.multipliedBy(1L << (attempt - 2)));
            HttpResponse<String> response = send(HttpRequest.newBuilder(uri("/_bulk"))
                    .header("Content-Type", "application/x-ndjson")
                    .POST(HttpRequest.BodyPublishers.ofString(bulkBody(documents, pending))));
            int status = response.statusCode();
            if (retryable(status)) {
                lastError = "bulk answered " + status + " " + response.body();
                continue;
            }
            if (status / 100 != 2) {
                throw new IllegalStateException("Bulk failed: " + status + " " + response.body());
            }
            JsonNode reply = json.readTree(response.body());
            if (!reply.path("errors").asBoolean(false)) {
                pending = List.of();
                break;
            }
            List<Integer> retry = new ArrayList<>();
            int position = 0;
            for (JsonNode item : reply.path("items")) {
                if (position >= pending.size()) break;
                int index = pending.get(position++);
                JsonNode result = item.path("index");
                int itemStatus = result.path("status").asInt(200);
                if (itemStatus / 100 == 2 || itemStatus == 409) continue;
                String reason = result.path("error").path("reason").asString("status " + itemStatus);
                if (retryable(itemStatus)) {
                    retry.add(index);
                    lastError = documents.get(index).id() + ": " + reason;
                } else {
                    rejected.add(new Rejected(index, itemStatus, reason));
                }
            }
            pending = retry;
        }
        if (!pending.isEmpty()) {
            throw new IllegalStateException("Bulk still failing after " + ATTEMPTS + " attempts (" + pending.size()
                    + " documents): " + lastError);
        }
        return rejected;
    }

    private String bulkBody(List<Document> documents, List<Integer> positions) {
        StringBuilder body = new StringBuilder();
        for (int i : positions) {
            Document document = documents.get(i);
            Map<String, Object> action = Map.of("index", Map.of("_index", index, "_id", document.id()));
            body.append(json.writeValueAsString(action)).append('\n');
            body.append(json.writeValueAsString(document.source())).append('\n');
        }
        return body.toString();
    }

    private static boolean retryable(int status) {
        return status == 429 || status / 100 == 5;
    }

    /**
     * {@code conflicts=proceed} skips documents written while the update ran instead of aborting, and
     * the reply counts them as {@code version_conflicts}; those are updated by another run, up to
     * {@link #ATTEMPTS} runs in all. A reply with {@code failures} or {@code timed_out} throws, so the
     * author update is not committed and runs again.
     *
     * <p>The index is refreshed first. The query is a search, and a search sees a document only after
     * the refresh that follows its bulk (every second by default), while {@code GET _doc} sees it at
     * once. Without the refresh, a book bulk-indexed just before the update is acknowledged but not yet
     * searchable, and the update misses it for good.
     */
    @Override
    public long updateByQuery(String depsTerm, String painlessScript, Map<String, Object> params) {
        HttpResponse<String> refreshed = send(HttpRequest.newBuilder(uri("/" + index + "/_refresh"))
                .POST(HttpRequest.BodyPublishers.noBody()));
        if (refreshed.statusCode() / 100 != 2) {
            throw new IllegalStateException("Refresh before update by query failed: " + refreshed.statusCode() + " "
                    + refreshed.body());
        }
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("query", Map.of("term", Map.of("deps", depsTerm)));
        request.put("script", Map.of("lang", "painless", "source", painlessScript, "params", params));
        String body = json.writeValueAsString(request);
        long updated = 0;
        for (int attempt = 1; ; attempt++) {
            HttpResponse<String> response = send(HttpRequest.newBuilder(
                            uri("/" + index + "/_update_by_query?conflicts=proceed&refresh=true"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)));
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException(
                        "Update by query failed: " + response.statusCode() + " " + response.body());
            }
            JsonNode reply = json.readTree(response.body());
            JsonNode failures = reply.path("failures");
            if ((failures.isArray() && !failures.isEmpty()) || reply.path("timed_out").asBoolean(false)) {
                throw new IllegalStateException("Update by query on " + depsTerm + " incomplete: " + response.body());
            }
            updated += reply.path("updated").asLong(0);
            long conflicts = reply.path("version_conflicts").asLong(0);
            if (conflicts == 0) return updated;
            if (attempt >= ATTEMPTS) {
                throw new IllegalStateException("Update by query on " + depsTerm + " still had " + conflicts
                        + " version conflicts after " + ATTEMPTS + " runs");
            }
            pause(retryBackoff.multipliedBy(1L << (attempt - 1)));
        }
    }

    private static void pause(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting to retry", e);
        }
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
