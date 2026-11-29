package dev.appiaworks.shiguchi.sample.enrich.kafka;

import com.google.protobuf.InvalidProtocolBufferException;
import dev.appiaworks.shiguchi.graphql.DataLoaderCaches;
import dev.appiaworks.shiguchi.sample.enrich.kafka.proto.Author;
import java.time.Duration;
import java.util.Map;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * One iteration of the {@code author-updates} loop. Each value is a serialized {@link Author} with
 * {@code sample.kafka.format=protobuf} (the default), or a JSON object with {@code json}; one without
 * an {@code id} is logged and skipped. For each changed author:
 *
 * <ol>
 *   <li>{@link DataLoaderCaches#put} replaces the cached author (the message itself, or the map), so the next book batch uses the new
 *       name without calling {@code GetAuthors};
 *   <li>one {@code _update_by_query} rewrites {@code author.name} in every document whose {@code deps}
 *       contains {@code Author:<id>}, so books indexed earlier catch up too.
 * </ol>
 *
 * <p>Offsets are committed after the whole batch; a failed update rewinds and propagates, as in
 * {@link BooksLoop}. Both steps are idempotent, so a replay is harmless.
 *
 * <p><b>The race it leaves open.</b> The two loops run on separate threads. A book batch that read
 * the old author (from the cache or the backend) before step 1, and whose {@code _bulk} lands after
 * step 2, indexes the old name, and nothing corrects it until the author changes again. The update
 * by query uses {@code conflicts=proceed} and runs again for the documents it skipped (see {@link
 * OpenSearchDocumentSink#updateByQuery}), which covers a bulk landing <em>during</em> it, not after.
 * Where that window matters, run the update again after the longest batch time, or key both topics
 * so one author's books and updates go through one consumer in order.
 */
public class AuthorUpdatesLoop {

    private static final Logger log = LoggerFactory.getLogger(AuthorUpdatesLoop.class);

    /** Painless: rewrite the denormalised author name in place. */
    public static final String RENAME_SCRIPT =
            "if (ctx._source.author != null) { ctx._source.author.name = params.name }";

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    private final Consumer<String, byte[]> consumer;
    private final DataLoaderCaches caches;
    private final DocumentSink sink;
    private final SampleProperties.Format format;
    private final JsonMapper json;

    public AuthorUpdatesLoop(
            Consumer<String, byte[]> consumer,
            DataLoaderCaches caches,
            DocumentSink sink,
            SampleProperties.Format format,
            JsonMapper json) {
        this.consumer = consumer;
        this.caches = caches;
        this.sink = sink;
        this.format = format;
        this.json = json;
    }

    /** @return how many author updates were applied */
    public int pollOnce(Duration timeout) {
        ConsumerRecords<String, byte[]> records = consumer.poll(timeout);
        if (records.isEmpty()) {
            return 0;
        }
        int applied = 0;
        try {
            for (ConsumerRecord<String, byte[]> record : records) {
                if (apply(record)) {
                    applied++;
                }
            }
        } catch (RuntimeException e) {
            PollLoops.rewind(consumer, records);
            throw e;
        }
        consumer.commitSync(PollLoops.nextOffsets(records));
        return applied;
    }

    private boolean apply(ConsumerRecord<String, byte[]> record) {
        return format == SampleProperties.Format.PROTOBUF ? applyProtobuf(record) : applyJson(record);
    }

    private boolean applyProtobuf(ConsumerRecord<String, byte[]> record) {
        Author author;
        try {
            author = record.value() == null ? null : Author.parseFrom(record.value());
        } catch (InvalidProtocolBufferException e) {
            author = null;
        }
        if (author == null || author.getId().isEmpty()) {
            skip(record, "not a protobuf Author with an id");
            return false;
        }
        // The message goes into the cache as is; the loader serves it like one it fetched.
        if (!caches.put("Author", author.getId(), author)) {
            warnNotCached();
        }
        rename(author.getId(), author.getName());
        return true;
    }

    private boolean applyJson(ConsumerRecord<String, byte[]> record) {
        Map<String, Object> author;
        try {
            author = record.value() == null ? null : json.readValue(record.value(), MAP);
        } catch (JacksonException e) {
            author = null;
        }
        if (author == null || !(author.get("id") instanceof String id)) {
            skip(record, "not a JSON object with an id");
            return false;
        }
        if (!caches.put("Author", id, author)) {
            warnNotCached();
        }
        Object name = author.get("name");
        rename(id, name == null ? "" : name);
        return true;
    }

    private static void skip(ConsumerRecord<String, byte[]> record, String reason) {
        log.warn(
                "Skipping author update at {}-{}@{}: {}", record.topic(), record.partition(), record.offset(), reason);
    }

    private static void warnNotCached() {
        log.warn("Author is not cached (shiguchi.graphql.data-loader.cache.Author.* unset); cache not updated");
    }

    private void rename(String id, Object name) {
        long updated = sink.updateByQuery("Author:" + id, RENAME_SCRIPT, Map.of("name", name));
        log.info("Author {} updated: cache refreshed, {} documents rewritten", id, updated);
    }
}
