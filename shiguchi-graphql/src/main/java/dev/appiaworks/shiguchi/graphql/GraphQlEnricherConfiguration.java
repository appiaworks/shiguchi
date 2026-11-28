package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The {@link Enricher} bean: needs no web server, so a {@code web-application-type=none} application has it too. */
@Configuration
@ConditionalOnProperty(prefix = "shiguchi.graphql", name = "enabled", matchIfMissing = true)
class GraphQlEnricherConfiguration {

    @Bean
    @ConditionalOnMissingBean(Enricher.class)
    GraphQlEnricher gatewayEnricher(
            BatchLoaderPipeline pipeline, GraphQlSchemaBuilder schema, GrpcRouteRegistry registry) {
        return new GraphQlEnricher(pipeline, schema, registry);
    }
}
