package dev.appiaworks.shiguchi.sample.enrich.kafka;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * A headless Kafka consumer that enriches {@code Book} records with their author through the
 * gateway's {@code Enricher} and indexes them in OpenSearch.
 *
 * <p>No web server starts ({@code spring.main.web-application-type: none}): the application keeps
 * the gateway's services, GraphQL schema, batch loaders, per-type caches and the {@code Enricher},
 * and leaves out its HTTP routes. The JVM stays up on the consumer threads of {@link KafkaRunner}
 * and the in-process gRPC server.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class SampleEnrichKafkaApplication {

    public static void main(String[] args) {
        SpringApplication.run(SampleEnrichKafkaApplication.class, args);
    }
}
