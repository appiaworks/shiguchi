package dev.appiaworks.shiguchi.sample.enrich.kafka;

import dev.appiaworks.shiguchi.graphql.Enricher;
import dev.appiaworks.shiguchi.graphql.EnrichmentPlan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
public class EnrichmentConfig {

    /**
     * The one plan every batch runs, built once at startup. {@code author} is the relationship field
     * {@code resolves_type: "Author"} gives {@code Book} (see library.proto). {@code trackDependencies()}
     * makes the result list, per book, the authors it was built from: they become the document's
     * {@code deps}, which the author-updates flow queries by.
     */
    @Bean
    EnrichmentPlan bookPlan(Enricher enricher) {
        return enricher.plan("Book")
                .include("id", "title")
                .join("author", a -> a.include("id", "name"))
                .trackDependencies()
                .build();
    }

    // A mapper of its own rather than a JsonMapper bean: a bean of that type would replace the one
    // Spring Boot configures for the application.
    @Bean
    DocumentSink documentSink(SampleProperties properties) {
        return new OpenSearchDocumentSink(properties.opensearch(), JsonMapper.builder().build());
    }
}
