package dev.appiaworks.shiguchi.sample.enrich.kafka;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;

/** Offset bookkeeping shared by both loops. */
final class PollLoops {

    private PollLoops() {}

    /** The offsets to commit once the whole batch is done: one past the last record of each partition. */
    static <K, V> Map<TopicPartition, OffsetAndMetadata> nextOffsets(ConsumerRecords<K, V> records) {
        Map<TopicPartition, OffsetAndMetadata> offsets = new HashMap<>();
        for (TopicPartition partition : records.partitions()) {
            List<ConsumerRecord<K, V>> inPartition = records.records(partition);
            offsets.put(partition, new OffsetAndMetadata(inPartition.getLast().offset() + 1));
        }
        return offsets;
    }

    /**
     * Moves the consumer back to the first record of the batch in every partition, so the next poll
     * reads the batch again. Without it, a failed batch would be skipped by the next poll even though
     * it was never committed.
     */
    static <K, V> void rewind(Consumer<K, V> consumer, ConsumerRecords<K, V> records) {
        for (TopicPartition partition : records.partitions()) {
            consumer.seek(partition, records.records(partition).getFirst().offset());
        }
    }
}
