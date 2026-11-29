package dev.appiaworks.shiguchi.sample.enrich.kafka;

import dev.appiaworks.shiguchi.graphql.DataLoaderCaches;
import dev.appiaworks.shiguchi.graphql.Enricher;
import dev.appiaworks.shiguchi.graphql.EnrichmentPlan;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs the two consumer loops on their own threads: {@code books} (enrich, bulk, commit) and
 * {@code author-updates} (cache put, update by query, commit). Each Kafka consumer stays on the
 * thread that created it, as the client requires. A failed iteration is logged and retried after a
 * second, from the uncommitted offset.
 *
 * <p>Off when {@code sample.kafka.enabled=false}, which the tests set to drive the loops with mock
 * consumers.
 */
@Component
@ConditionalOnProperty(name = "sample.kafka.enabled", havingValue = "true", matchIfMissing = true)
public class KafkaRunner implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(KafkaRunner.class);
    private static final Duration POLL = Duration.ofSeconds(1);

    private final SampleProperties.Kafka kafka;
    private final Enricher enricher;
    private final EnrichmentPlan plan;
    private final DataLoaderCaches caches;
    private final DocumentSink sink;
    private final JsonMapper json;

    private final List<Thread> threads = new ArrayList<>();
    private final List<KafkaConsumer<String, byte[]>> consumers = new ArrayList<>();
    private KafkaProducer<String, byte[]> dlqProducer;
    private volatile boolean running;

    public KafkaRunner(
            SampleProperties properties,
            Enricher enricher,
            EnrichmentPlan bookPlan,
            DataLoaderCaches caches,
            DocumentSink sink) {
        this.kafka = properties.kafka();
        this.enricher = enricher;
        this.plan = bookPlan;
        this.caches = caches;
        this.sink = sink;
        this.json = JsonMapper.builder().build();
    }

    @Override
    public synchronized void start() {
        running = true;
        dlqProducer = new KafkaProducer<>(producerConfig());
        KafkaConsumer<String, byte[]> books = new KafkaConsumer<>(consumerConfig(kafka.groupId()));
        // A group of its own: author updates are read independently of the books' progress.
        KafkaConsumer<String, byte[]> authors = new KafkaConsumer<>(consumerConfig(kafka.groupId() + "-authors"));
        consumers.add(books);
        consumers.add(authors);

        BookBatchProcessor processor = new BookBatchProcessor(
                enricher, plan, sink, dlqProducer, kafka.dlqTopic(), kafka.enrichTimeout(), kafka.format(), json);
        BooksLoop booksLoop = new BooksLoop(books, processor);
        AuthorUpdatesLoop authorsLoop = new AuthorUpdatesLoop(authors, caches, sink, kafka.format(), json);

        threads.add(loop("books-enricher", books, kafka.booksTopic(), true, c -> booksLoop.pollOnce(POLL)));
        threads.add(loop(
                "author-updates", authors, kafka.authorUpdatesTopic(), false, c -> authorsLoop.pollOnce(POLL)));
        threads.forEach(Thread::start);
        log.info(
                "Consuming {} and {} ({}) from {}; dead letters to {}",
                kafka.booksTopic(),
                kafka.authorUpdatesTopic(),
                kafka.format(),
                kafka.bootstrapServers(),
                kafka.dlqTopic());
    }

    private Thread loop(
            String name,
            KafkaConsumer<String, byte[]> consumer,
            String topic,
            boolean ensureIndex,
            Consumer<KafkaConsumer<String, byte[]>> iteration) {
        // Not a daemon: with no web server, these threads keep the JVM up.
        return Thread.ofPlatform().name(name).daemon(false).unstarted(() -> {
            try {
                if (ensureIndex) {
                    ensureIndexWithRetry();
                }
                consumer.subscribe(List.of(topic));
                while (running) {
                    try {
                        iteration.accept(consumer);
                    } catch (WakeupException e) {
                        break;
                    } catch (RuntimeException e) {
                        log.error("{} iteration failed; retrying the batch in 1s", name, e);
                        pause();
                    }
                }
            } catch (WakeupException e) {
                // stopping
            } finally {
                consumer.close();
            }
        });
    }

    private void ensureIndexWithRetry() {
        while (running) {
            try {
                sink.ensureIndex();
                return;
            } catch (RuntimeException e) {
                log.warn("OpenSearch not ready ({}); retrying in 1s", e.getMessage());
                pause();
            }
        }
    }

    private static void pause() {
        try {
            TimeUnit.SECONDS.sleep(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        consumers.forEach(KafkaConsumer::wakeup);
        for (Thread thread : threads) {
            try {
                thread.join(Duration.ofSeconds(10));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (dlqProducer != null) {
            dlqProducer.close(Duration.ofSeconds(5));
        }
        threads.clear();
        consumers.clear();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private Properties consumerConfig(String groupId) {
        Properties config = new Properties();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.bootstrapServers());
        config.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        // At-least-once: offsets are committed by hand, after the batch is written.
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, kafka.maxPollRecords());
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        // Bytes in both formats: the processor decodes them, and a dead letter keeps them as they came.
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        return config;
    }

    private Properties producerConfig() {
        Properties config = new Properties();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.bootstrapServers());
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        return config;
    }
}
