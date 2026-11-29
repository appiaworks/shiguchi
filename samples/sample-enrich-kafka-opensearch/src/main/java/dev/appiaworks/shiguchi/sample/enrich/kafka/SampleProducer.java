package dev.appiaworks.shiguchi.sample.enrich.kafka;

import com.google.protobuf.Message;
import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.shiguchi.sample.enrich.kafka.proto.Author;
import dev.appiaworks.shiguchi.sample.enrich.kafka.proto.Book;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Sends JSON lines from stdin as protobuf records, so the default {@code sample.kafka.format=protobuf}
 * can be fed from a shell. Each line is one {@link Book} (or {@link Author}) in proto JSON, {@code
 * authorId} or {@code author_id} alike, and goes out serialized, keyed by its {@code id}.
 *
 * <pre>
 * ./gradlew produce --args="--topic books --header tenant=acme" &lt; books.jsonl
 * </pre>
 *
 * <p>Options: {@code --topic} (default {@code books}), {@code --type book|author} (default: {@code
 * author} when the topic name contains "author", else {@code book}), {@code --header name=value}
 * (repeatable), {@code --bootstrap-servers} (default {@code localhost:9092}). Not part of the
 * application: a dev tool, run by the Gradle task {@code produce}.
 */
public final class SampleProducer {

    private SampleProducer() {}

    public static void main(String[] args) throws Exception {
        String topic = "books";
        String type = null;
        String bootstrapServers = "localhost:9092";
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            String value = i + 1 < args.length ? args[i + 1] : null;
            switch (args[i]) {
                case "--topic" -> topic = require(args[i], value);
                case "--type" -> type = require(args[i], value);
                case "--bootstrap-servers" -> bootstrapServers = require(args[i], value);
                case "--header" -> {
                    String header = require(args[i], value);
                    int eq = header.indexOf('=');
                    if (eq <= 0) {
                        throw new IllegalArgumentException("--header takes name=value, got " + header);
                    }
                    headers.put(header.substring(0, eq), header.substring(eq + 1));
                }
                default -> throw new IllegalArgumentException("Unknown option " + args[i]);
            }
            i++;
        }
        if (type == null) {
            type = topic.contains("author") ? "author" : "book";
        }
        Message prototype =
                switch (type) {
                    case "book" -> Book.getDefaultInstance();
                    case "author" -> Author.getDefaultInstance();
                    default -> throw new IllegalArgumentException("--type is book or author, got " + type);
                };

        Properties config = new Properties();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);

        int sent = 0;
        try (KafkaProducer<String, byte[]> producer = new KafkaProducer<>(config);
                BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                if (line.isBlank()) {
                    continue;
                }
                Message message = ProtoJson.defaults().parse(line, prototype);
                String key = (String) message.getField(message.getDescriptorForType().findFieldByName("id"));
                ProducerRecord<String, byte[]> record =
                        new ProducerRecord<>(topic, key.isEmpty() ? null : key, message.toByteArray());
                headers.forEach((name, v) -> record.headers().add(name, v.getBytes(StandardCharsets.UTF_8)));
                producer.send(record).get();
                sent++;
            }
        }
        System.err.printf("Sent %d %s record(s) to %s%n", sent, type, topic);
    }

    private static String require(String option, String value) {
        if (value == null) {
            throw new IllegalArgumentException(option + " needs a value");
        }
        return value;
    }
}
