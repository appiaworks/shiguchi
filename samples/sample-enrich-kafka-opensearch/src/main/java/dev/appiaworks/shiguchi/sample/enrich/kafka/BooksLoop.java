package dev.appiaworks.shiguchi.sample.enrich.kafka;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;

/** One iteration of the {@code books} loop: poll, enrich, bulk, then commit. */
public class BooksLoop {

    private final Consumer<String, byte[]> consumer;
    private final BookBatchProcessor processor;

    public BooksLoop(Consumer<String, byte[]> consumer, BookBatchProcessor processor) {
        this.consumer = consumer;
        this.processor = processor;
    }

    /**
     * Polls one batch and processes it. Offsets are committed only after the bulk write (and the
     * dead letters) succeeded; when anything throws, nothing is committed, the consumer is moved back
     * to the start of the batch, and the exception propagates.
     *
     * @return the batch's outcome, or {@code null} when the poll returned nothing
     */
    public BookBatchProcessor.Outcome pollOnce(Duration timeout) {
        ConsumerRecords<String, byte[]> records = consumer.poll(timeout);
        if (records.isEmpty()) {
            return null;
        }
        List<ConsumerRecord<String, byte[]>> batch = new ArrayList<>(records.count());
        records.forEach(batch::add);
        BookBatchProcessor.Outcome outcome;
        try {
            outcome = processor.process(batch);
        } catch (RuntimeException e) {
            PollLoops.rewind(consumer, records);
            throw e;
        }
        consumer.commitSync(PollLoops.nextOffsets(records));
        return outcome;
    }
}
