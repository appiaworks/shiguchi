package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.config.InboundRateLimitConfig;
import dev.appiaworks.shiguchi.config.LimitsConfig;
import dev.appiaworks.shiguchi.ratelimit.InMemoryRateLimiter;
import graphql.schema.DataFetcher;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.graphql.ExecutionGraphQlResponse;
import org.springframework.graphql.ExecutionGraphQlService;
import org.springframework.graphql.ResponseError;
import org.springframework.graphql.execution.DefaultExecutionGraphQlService;
import org.springframework.graphql.execution.GraphQlSource;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.support.DefaultExecutionGraphQlRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.util.LinkedMultiValueMap;
import reactor.core.publisher.Mono;

@DisplayName("Query limits on a GraphQL operation run in-process")
class InProcessGraphQlLimitsTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    /** Three fields of cost 1. */
    private static final String QUERY = "{ a b c }";

    private final AtomicInteger fetches = new AtomicInteger();

    private ExecutionGraphQlService service(LimitsConfig limits, GraphQlCostBudget budget) {
        DataFetcher<Object> fetcher = env -> {
            fetches.incrementAndGet();
            return "x";
        };
        GraphQlSource source = GraphQlSource.schemaResourceBuilder()
                .schemaResources(new ByteArrayResource(
                        "type Query { a: String b: String c: String }".getBytes(StandardCharsets.UTF_8)))
                .configureRuntimeWiring(wiring -> wiring.type(
                        "Query",
                        type -> type.dataFetcher("a", fetcher)
                                .dataFetcher("b", fetcher)
                                .dataFetcher("c", fetcher)))
                .build();
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("source", source);
        GraphQlLimitsInterceptor interceptor = new GraphQlLimitsInterceptor(
                factory.getBeanProvider(GraphQlSource.class),
                new GraphQlCostCalculator(Map::of, limits.getDefaultListSize()),
                limits,
                budget);
        return new InProcessExecutionGraphQlService(new DefaultExecutionGraphQlService(source), () -> interceptor);
    }

    private static GraphQlCostBudget budget(int perMinute, InboundRateLimitConfig.Key key) {
        InboundRateLimitConfig keys = new InboundRateLimitConfig();
        keys.setKey(key);
        return new GraphQlCostBudget(new InMemoryRateLimiter(perMinute / 60.0, perMinute), keys, perMinute);
    }

    private static LimitsConfig maxComplexity(int max) {
        LimitsConfig limits = new LimitsConfig();
        limits.setMaxComplexity(max);
        return limits;
    }

    private static ExecutionGraphQlResponse run(ExecutionGraphQlService service, String user) {
        Mono<ExecutionGraphQlResponse> response =
                service.execute(new DefaultExecutionGraphQlRequest(QUERY, null, Map.of(), Map.of(), "1", null));
        if (user != null) {
            response = response.contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                    new TestingAuthenticationToken(user, "x", List.of())));
        }
        return response.block(TIMEOUT);
    }

    @Test
    @DisplayName("GIVEN max-complexity below the cost WHEN run in-process THEN it is refused and no fetcher runs")
    void GIVEN_max_complexity_exceeded_WHEN_in_process_SHOULD_refuse_without_fetching() {
        ExecutionGraphQlResponse response = run(service(maxComplexity(2), null), "bob");

        assertThat(response.getErrors())
                .extracting(ResponseError::getMessage)
                .containsExactly("maximum query complexity exceeded 3 > 2");
        assertThat(fetches).hasValue(0);
    }

    @Test
    @DisplayName("GIVEN a principal's spent budget WHEN it runs in-process again THEN it gets RATE_LIMITED with"
            + " retryAfter and no fetcher runs")
    void GIVEN_spent_budget_WHEN_in_process_SHOULD_be_rate_limited() {
        ExecutionGraphQlService service =
                service(new LimitsConfig(), budget(6, InboundRateLimitConfig.Key.PRINCIPAL_OR_IP));

        assertThat(run(service, "bob").getErrors()).isEmpty();
        assertThat(run(service, "bob").getErrors()).isEmpty();
        ExecutionGraphQlResponse refused = run(service, "bob");

        assertThat(refused.getErrors()).hasSize(1);
        ResponseError error = refused.getErrors().get(0);
        assertThat(error.getErrorType()).isEqualTo(GraphQlLimitsInterceptor.Classification.RATE_LIMITED);
        assertThat(error.getExtensions()).containsKey("retryAfter");
        assertThat(fetches).hasValue(6);
        assertThat(run(service, "alice").getErrors()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN rate-limit key IP WHEN run in-process, which has no client IP, THEN the budget is not charged")
    void GIVEN_ip_key_WHEN_in_process_SHOULD_not_charge() {
        ExecutionGraphQlService service = service(new LimitsConfig(), budget(6, InboundRateLimitConfig.Key.IP));

        for (int i = 0; i < 3; i++) {
            assertThat(run(service, "bob").getErrors()).isEmpty();
        }
    }

    @Test
    @DisplayName("GIVEN an anonymous caller WHEN run in-process THEN the budget is not charged")
    void GIVEN_anonymous_WHEN_in_process_SHOULD_not_charge() {
        ExecutionGraphQlService service =
                service(new LimitsConfig(), budget(6, InboundRateLimitConfig.Key.PRINCIPAL_OR_IP));

        for (int i = 0; i < 3; i++) {
            assertThat(run(service, null).getErrors()).isEmpty();
        }
    }

    @Test
    @DisplayName("GIVEN report-cost WHEN run in-process THEN the cost is answered in extensions.cost")
    void GIVEN_report_cost_WHEN_in_process_SHOULD_answer_cost() {
        LimitsConfig limits = new LimitsConfig();
        limits.setReportCost(true);

        ExecutionGraphQlResponse response = run(service(limits, null), "bob");

        assertThat(response.getErrors()).isEmpty();
        assertThat(response.getExtensions()).containsEntry("cost", 3);
    }

    @Test
    @DisplayName("GIVEN a web request WHEN it reaches the service THEN the limits are not applied again there")
    void GIVEN_web_request_WHEN_executed_SHOULD_not_be_limited_twice() {
        WebGraphQlRequest web = new WebGraphQlRequest(
                URI.create("http://localhost/graphql"),
                new HttpHeaders(),
                new LinkedMultiValueMap<>(),
                null,
                Map.of(),
                Map.of("query", QUERY),
                "1",
                null);

        ExecutionGraphQlResponse response =
                service(maxComplexity(2), null).execute(web).block(TIMEOUT);

        assertThat(response.getErrors()).isEmpty();
        assertThat(fetches).hasValue(3);
    }
}
