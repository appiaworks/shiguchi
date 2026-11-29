package dev.appiaworks.shiguchi.sample.enrich.kafka;

import java.util.List;
import java.util.Map;

/**
 * Where enriched books are written. {@link OpenSearchDocumentSink} is the real one; the tests use a
 * fake, so they need no OpenSearch.
 */
public interface DocumentSink {

    /** One document to index: its id and its source. */
    record Document(String id, Map<String, Object> source) {}

    /** Creates the index with the mapping the sample relies on ({@code deps} as a keyword), if missing. */
    void ensureIndex();

    /**
     * A document the index refused for good (a mapping error, a bad value): retrying cannot help.
     *
     * @param index its position in the list given to {@link #bulk}
     * @param status the per-item HTTP status
     * @param reason the error OpenSearch gave
     */
    record Rejected(int index, int status, String reason) {}

    /**
     * Writes every document in one request. Items refused for a transient reason are retried; when
     * they still fail, or the whole request fails, it throws, and the batch is replayed.
     *
     * @return the documents refused for good, which the caller dead-letters
     */
    List<Rejected> bulk(List<Document> documents);

    /**
     * Runs {@code painlessScript} with {@code params} on every document whose {@code deps} contains
     * {@code depsTerm} (such as {@code Author:auth-1}). Throws when any document could not be updated.
     *
     * @return how many documents were updated
     */
    long updateByQuery(String depsTerm, String painlessScript, Map<String, Object> params);
}
