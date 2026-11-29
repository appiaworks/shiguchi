package dev.appiaworks.shiguchi.sample.enrich.kafka;

import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.lifecycle.Startables;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Kafka and OpenSearch in containers, shared by every integration test class in this JVM, plus the
 * helpers that produce records, read documents and read dead letters.
 *
 * <p>The containers start once, in the static initializer, before any Spring context: {@link
 * KafkaRunner} connects as soon as the context starts. Testcontainers removes them when the JVM
 * exits. Each test class runs its own application context (its own consumer group, topics and
 * index, see the subclasses) with the real {@link KafkaRunner}, so records go through the same
 * poll, enrich, bulk and commit loop as in production. The Author backend runs in-process on a free
 * port.
 *
 * <p>Images match {@code docker-compose.yml}. Heaps are capped at 512 MB each so both fit in a 2 GB
 * Podman machine.
 */
abstract class ContainerPipelineSupport {

    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.1.1")
            .withEnv("KAFKA_HEAP_OPTS", "-Xms256m -Xmx512m")
            // As in docker-compose.yml: books keyed by id spread over partitions, as they would in production.
            .withEnv("KAFKA_NUM_PARTITIONS", "3");

    static final GenericContainer<?> OPENSEARCH = new GenericContainer<>("opensearchproject/opensearch:3.3.0")
            .withEnv("discovery.type", "single-node")
            .withEnv("DISABLE_SECURITY_PLUGIN", "true")
            .withEnv("DISABLE_INSTALL_DEMO_CONFIG", "true")
            .withEnv("OPENSEARCH_JAVA_OPTS", "-Xms512m -Xmx512m")
            .withExposedPorts(9200)
            .waitingFor(Wait.forHttp("/_cluster/health")
                    .forPort(9200)
                    .forStatusCode(200)
                    .withStartupTimeout(Duration.ofMinutes(3)));

    static {
        Startables.deepStart(KAFKA, OPENSEARCH).join();
    }

    /** Generous: the first batch pays for consumer group join, topic creation and index creation. */
    static final Duration WAIT = Duration.ofSeconds(60);

    private static final int BACKEND_PORT = freePort();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};

    private static KafkaProducer<String, byte[]> producer;

    @DynamicPropertySource
    static void containers(DynamicPropertyRegistry registry) {
        registry.add("sample.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("sample.opensearch.url", ContainerPipelineSupport::openSearchUrl);
        registry.add("spring.grpc.server.port", () -> BACKEND_PORT);
        // Boot binds a list from one property source, so the whole entry is repeated here, not just the port.
        registry.add("shiguchi.services[0].name", () -> "library");
        registry.add("shiguchi.services[0].host", () -> "localhost");
        registry.add("shiguchi.services[0].port", () -> BACKEND_PORT);
        registry.add("shiguchi.services[0].mode", () -> "STATIC");
        registry.add(
                "shiguchi.services[0].static-service-classes[0]",
                () -> "dev.appiaworks.shiguchi.sample.enrich.kafka.proto.LibraryGrpc");
    }

    @BeforeAll
    static void openProducer() {
        Properties config = new Properties();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        producer = new KafkaProducer<>(config);
    }

    @AfterAll
    static void closeProducer() {
        producer.close(Duration.ofSeconds(5));
    }

    static String openSearchUrl() {
        return "http://" + OPENSEARCH.getHost() + ":" + OPENSEARCH.getMappedPort(9200);
    }

    /** Sends one record with the {@code tenant} header and waits for the broker to acknowledge it. */
    static void send(String topic, String key, byte[] value, String tenant) {
        RecordHeaders headers = new RecordHeaders();
        headers.add(BookBatchProcessor.TENANT_HEADER, tenant.getBytes(StandardCharsets.UTF_8));
        try {
            producer.send(new ProducerRecord<>(topic, null, key, value, headers)).get();
        } catch (Exception e) {
            throw new IllegalStateException("Could not send " + key + " to " + topic, e);
        }
    }

    /** The document's {@code _source}, waiting until it exists and {@code ready} holds for it. */
    static Map<String, Object> awaitDocument(String index, String id, Predicate<Map<String, Object>> ready) {
        AtomicReference<Map<String, Object>> found = new AtomicReference<>();
        await().atMost(WAIT).pollInterval(Duration.ofMillis(500)).until(() -> {
            Map<String, Object> source = document(index, id);
            if (source != null && ready.test(source)) {
                found.set(source);
                return true;
            }
            return false;
        });
        return found.get();
    }

    /** {@code GET /<index>/_doc/<id>}: real time, so no refresh is needed. {@code null} when absent. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> document(String index, String id) throws IOException, InterruptedException {
        HttpResponse<String> response = HTTP.send(
                HttpRequest.newBuilder(URI.create(openSearchUrl() + "/" + index + "/_doc/" + id))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 404) {
            return null; // the index or the document does not exist yet
        }
        if (response.statusCode() != 200) {
            throw new IllegalStateException("GET " + index + "/_doc/" + id + ": " + response.statusCode());
        }
        return (Map<String, Object>) JSON.readValue(response.body(), MAP).get("_source");
    }

    /** The dead letter with key {@code key} on {@code topic}, read from the start with a group of its own. */
    static ConsumerRecord<String, byte[]> awaitDeadLetter(String topic, String key) {
        Properties config = new Properties();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        config.put(ConsumerConfig.GROUP_ID_CONFIG, "it-dlq-reader-" + UUID.randomUUID());
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        try (KafkaConsumer<String, byte[]> consumer = new KafkaConsumer<>(config)) {
            consumer.subscribe(List.of(topic));
            AtomicReference<ConsumerRecord<String, byte[]>> found = new AtomicReference<>();
            await().atMost(WAIT).pollInterval(Duration.ZERO).until(() -> {
                for (ConsumerRecord<String, byte[]> record : consumer.poll(Duration.ofMillis(500))) {
                    if (key.equals(record.key())) {
                        found.set(record);
                    }
                }
                return found.get() != null;
            });
            return found.get();
        }
    }

    static String header(ConsumerRecord<String, byte[]> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
