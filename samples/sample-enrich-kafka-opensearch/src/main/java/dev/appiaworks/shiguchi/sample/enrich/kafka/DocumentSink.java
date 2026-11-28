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

    /** Writes every document in one request; throws when any of them was not written. */
    void bulk(List<Document> documents);

    /**
     * Runs {@code painlessScript} with {@code params} on every document whose {@code deps} contains
     * {@code depsTerm} (such as {@code Author:auth-1}).
     *
     * @return how many documents were updated
     */
    long updateByQuery(String depsTerm, String painlessScript, Map<String, Object> params);
}
