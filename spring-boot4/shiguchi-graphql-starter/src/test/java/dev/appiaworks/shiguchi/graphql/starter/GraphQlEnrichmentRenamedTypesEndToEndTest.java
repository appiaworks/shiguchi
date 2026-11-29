package dev.appiaworks.shiguchi.graphql.starter;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.graphql.DataLoaderCaches;
import dev.appiaworks.shiguchi.graphql.EnrichResult;
import dev.appiaworks.shiguchi.graphql.Enricher;
import dev.appiaworks.shiguchi.graphql.EnrichmentPlan;
import io.grpc.Server;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Enrichment over prefixed types: the {@code shop} service carries {@code graphql-type-prefix: Shop},
 * so the schema and the loaders name its types {@code ShopOrder} and {@code ShopCustomer}. Plans,
 * caches and the cache configuration still take the proto full name, and reach the same loader and
 * the same cache entries. Same backend as {@link GraphQlEnrichmentHeadlessEndToEndTest}.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
            "shiguchi.ui.enabled=false",
            "shiguchi.openapi.enabled=false",
            // keyed by the proto full name, not the GraphQL name ShopCustomer
            "shiguchi.graphql.data-loader.cache[rel.Customer].ttl=10m"
        })
@DisplayName("Enrichment over prefixed GraphQL type names end to end (Boot 4)")
class GraphQlEnrichmentRenamedTypesEndToEndTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class TestApp {}

    private static final List<List<String>> BATCH_CALLS = GraphQlEnrichmentHeadlessEndToEndTest.BATCH_CALLS;
    private static final Server BACKEND = GraphQlEnrichmentHeadlessEndToEndTest.startBackend();
    private static final Path PB_FILE = GraphQlEnrichmentHeadlessEndToEndTest.writeDescriptorSet();

    @DynamicPropertySource
    static void backend(DynamicPropertyRegistry registry) {
        registry.add("shiguchi.services[0].name", () -> "shop");
        registry.add("shiguchi.services[0].mode", () -> "PB_FILE");
        registry.add("shiguchi.services[0].pb-descriptor-path", () -> PB_FILE.toString());
        registry.add("shiguchi.services[0].host", () -> "localhost");
        registry.add("shiguchi.services[0].port", () -> BACKEND.getPort());
        registry.add("shiguchi.services[0].graphql-type-prefix", () -> "Shop");
    }

    @AfterAll
    static void stop() throws IOException {
        BACKEND.shutdownNow();
        Files.deleteIfExists(PB_FILE);
    }

    @Autowired
    private Enricher enricher;

    @Autowired
    private DataLoaderCaches caches;

    @BeforeEach
    void reset() {
        BATCH_CALLS.clear();
        caches.evictAll("ShopCustomer");
    }

    private static List<Map<String, Object>> orders(int from, int to) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (int n = from; n <= to; n++) {
            items.add(Map.of("id", "order-" + n, "customerId", "cust-" + (n % 3 + 1)));
        }
        return items;
    }

    @Test
    @DisplayName("GIVEN a prefixed service and a cache keyed by proto full name WHEN a plan named by full name is"
            + " enriched twice SHOULD load through the prefixed loader once and serve the second batch from the"
            + " cache")
    void GIVEN_prefixedTypesAndFullNameCacheKey_WHEN_enrichedTwice_SHOULD_loadOnceThenServeFromCache() {
        EnrichmentPlan plan = enricher.plan("rel.Order")
                .include("id")
                .join("customer", c -> c.include("id", "name"))
                .trackDependencies()
                .build();

        EnrichResult first = enricher.enrich(plan, orders(1, 6)).block(Duration.ofSeconds(30));

        assertThat(first.failures()).isEmpty();
        assertThat(((Map<?, ?>) first.items().get(0).get("customer")).get("name"))
                .isEqualTo("Customer cust-2");
        assertThat(BATCH_CALLS).hasSize(1);
        assertThat(BATCH_CALLS.get(0)).containsExactlyInAnyOrder("cust-1", "cust-2", "cust-3");
        assertThat(first.dependencies().get(0))
                .as("dependencies carry the GraphQL name")
                .anySatisfy(ref -> assertThat(ref.name()).isEqualTo("ShopCustomer"))
                .noneSatisfy(ref -> assertThat(ref.name()).isEqualTo("Customer"));

        BATCH_CALLS.clear();
        EnrichResult second = enricher.enrich(plan, orders(7, 12)).block(Duration.ofSeconds(30));

        assertThat(second.failures()).isEmpty();
        assertThat(BATCH_CALLS).as("every customer served from the cache").isEmpty();
        assertThat(((Map<?, ?>) second.items().get(5).get("customer")).get("name"))
                .isEqualTo("Customer cust-1");
    }

    @Test
    @DisplayName("GIVEN a prefixed type WHEN put in the caches by proto full name SHOULD be the entry the GraphQL"
            + " name reads, and a plan named by GraphQL name joins it without a backend call")
    void GIVEN_prefixedType_WHEN_putByFullName_SHOULD_hitSameEntryAsGraphQlName() {
        assertThat(caches.isCached("ShopCustomer")).isTrue();
        assertThat(caches.isCached("rel.Customer")).isTrue();
        assertThat(caches.isCached("Customer")).as("unambiguous simple name").isTrue();
        assertThat(caches.isCached("ShopOrder")).isFalse();

        assertThat(caches.put("rel.Customer", "cust-2", Map.of("id", "cust-2", "name", "Put by full name")))
                .isTrue();
        EnrichmentPlan plan = enricher.plan("ShopOrder")
                .include("id")
                .join("customer", c -> c.include("name"))
                .build();

        EnrichResult result = enricher.enrich(plan, orders(1, 1)).block(Duration.ofSeconds(30));

        assertThat(result.failures()).isEmpty();
        assertThat(((Map<?, ?>) result.items().get(0).get("customer")).get("name"))
                .isEqualTo("Put by full name");
        assertThat(BATCH_CALLS).isEmpty();

        assertThat(caches.evict("ShopCustomer", "cust-2")).isTrue();
        enricher.enrich(plan, orders(1, 1)).block(Duration.ofSeconds(30));
        assertThat(BATCH_CALLS).as("evicted by GraphQL name, so reloaded").hasSize(1);
    }
}
