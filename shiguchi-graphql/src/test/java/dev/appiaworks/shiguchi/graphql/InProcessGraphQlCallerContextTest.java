package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;

import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.gateway.GrpcMetadataPopulator;
import dev.appiaworks.shiguchi.gateway.UpstreamCredentialSource;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import graphql.schema.DataFetcher;
import io.grpc.Metadata;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.graphql.ExecutionGraphQlRequest;
import org.springframework.graphql.ExecutionGraphQlResponse;
import org.springframework.graphql.ExecutionGraphQlService;
import org.springframework.graphql.execution.DefaultExecutionGraphQlService;
import org.springframework.graphql.execution.GraphQlSource;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.support.DefaultExecutionGraphQlRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.util.LinkedMultiValueMap;
import reactor.core.publisher.Mono;

@DisplayName("Caller context of a GraphQL operation run in-process")
class InProcessGraphQlCallerContextTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private static final String SDL =
            "type Query { metadata(key: String!): String header(name: String!): String inProcess: Boolean }";

    private static final Metadata.Key<String> TENANT = Metadata.Key.of("x-tenant", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> PRINCIPAL =
            Metadata.Key.of("x-principal", Metadata.ASCII_STRING_MARSHALLER);

    private static GrpcMetadataPopulator populator() {
        GatewayProperties properties = new GatewayProperties();
        properties.getClient().setForwardHeaders(List.of("x-correlation-id"));
        return new GrpcMetadataPopulator(properties);
    }

    /**
     * A service whose fields report what the gateway's fetchers would send: they subscribe through
     * {@code toFuture()}, with an empty Reactor context, as the gateway's fetchers do.
     */
    private static ExecutionGraphQlService service() {
        return service(populator());
    }

    private static ExecutionGraphQlService service(GrpcMetadataPopulator populator) {
        DataFetcher<Object> metadata = env -> GraphQlMetadata.build(env.getGraphQlContext(), populator)
                .map(md -> String.valueOf(
                        md.get(Metadata.Key.of(env.getArgument("key"), Metadata.ASCII_STRING_MARSHALLER))))
                .toFuture();
        DataFetcher<Object> header = env -> {
            List<String> values =
                    GraphQlMetadata.requestHeaders(env.getGraphQlContext()).get(env.<String>getArgument("name"));
            return values == null ? null : values.get(0);
        };
        DataFetcher<Object> inProcess = env -> GraphQlRequestContext.inProcess(env.getGraphQlContext());
        GraphQlSource source = GraphQlSource.schemaResourceBuilder()
                .schemaResources(new ByteArrayResource(SDL.getBytes(StandardCharsets.UTF_8)))
                .configureRuntimeWiring(wiring -> wiring.type(
                        "Query",
                        type -> type.dataFetcher("metadata", metadata)
                                .dataFetcher("header", header)
                                .dataFetcher("inProcess", inProcess)))
                .build();
        return new InProcessExecutionGraphQlService(new DefaultExecutionGraphQlService(source));
    }

    private static ExecutionGraphQlRequest request(String document) {
        return new DefaultExecutionGraphQlRequest(document, null, Map.of(), Map.of(), "1", null);
    }

    private static Metadata tenant(String value) {
        Metadata metadata = new Metadata();
        metadata.put(TENANT, value);
        return metadata;
    }

    private static Object field(ExecutionGraphQlResponse response, String name) {
        assertThat(response.getErrors()).isEmpty();
        Map<String, Object> data = response.getData();
        return data.get(name);
    }

    @Test
    @DisplayName("GIVEN caller metadata in the Reactor context WHEN run in-process THEN the backend call carries it"
            + " and the authenticated principal")
    void GIVEN_metadata_in_reactor_context_WHEN_in_process_SHOULD_send_it_with_the_principal() {
        ExecutionGraphQlService service = service();

        ExecutionGraphQlResponse response = service.execute(
                        request("{ tenant: metadata(key: \"x-tenant\") principal: metadata(key: \"x-principal\") }"))
                .contextWrite(ctx -> ctx.put(GraphQlCallerContext.METADATA, tenant("acme")))
                .contextWrite(
                        ReactiveSecurityContextHolder.withAuthentication(new TestingAuthenticationToken("bob", "x")))
                .block(TIMEOUT);

        assertThat(field(response, "tenant")).isEqualTo("acme");
        assertThat(field(response, "principal")).isEqualTo("bob");
    }

    @Test
    @DisplayName("GIVEN caller metadata in the GraphQL context WHEN run in-process THEN the backend call carries it")
    void GIVEN_metadata_in_graphql_context_WHEN_in_process_SHOULD_send_it() {
        ExecutionGraphQlRequest request = request("{ tenant: metadata(key: \"x-tenant\") }");
        request.configureExecutionInput((input, builder) -> {
            input.getGraphQLContext().put(GraphQlCallerContext.METADATA, tenant("globex"));
            return input;
        });

        ExecutionGraphQlResponse response = service().execute(request).block(TIMEOUT);

        assertThat(field(response, "tenant")).isEqualTo("globex");
    }

    @Test
    @DisplayName("GIVEN a caller x-principal entry WHEN run in-process THEN the security context's principal is sent")
    void GIVEN_caller_principal_WHEN_in_process_SHOULD_send_the_authenticated_one() {
        Metadata spoofed = new Metadata();
        spoofed.put(PRINCIPAL, "admin");

        ExecutionGraphQlResponse response = service()
                .execute(request("{ principal: metadata(key: \"x-principal\") }"))
                .contextWrite(ctx -> ctx.put(GraphQlCallerContext.METADATA, spoofed))
                .block(TIMEOUT);

        assertThat(field(response, "principal")).isEqualTo("anonymous");
    }

    @Test
    @DisplayName("GIVEN caller headers WHEN run in-process THEN they are read as the request headers and the"
            + " forwarded ones reach the backend call")
    void GIVEN_caller_headers_WHEN_in_process_SHOULD_be_request_headers_and_forwarded() {
        Map<String, List<String>> headers = Map.of(
                "X-Correlation-Id", List.of("c-1"), "X-Other", List.of("o"), "Authorization", List.of("Bearer own"));

        ExecutionGraphQlResponse response = service()
                .execute(request("{ header: header(name: \"x-other\")"
                        + " correlation: metadata(key: \"x-correlation-id\") other: metadata(key: \"x-other\")"
                        + " authorization: metadata(key: \"authorization\") }"))
                .contextWrite(ctx -> ctx.put(GraphQlCallerContext.HEADERS, headers))
                .block(TIMEOUT);

        assertThat(field(response, "header")).isEqualTo("o");
        assertThat(field(response, "correlation")).isEqualTo("c-1");
        assertThat(field(response, "other")).isEqualTo("null");
        assertThat(field(response, "authorization")).isEqualTo("Bearer own");
    }

    private static GrpcMetadataPopulator populator(UpstreamCredentialSource source) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("source", source);
        return new GrpcMetadataPopulator(
                new GatewayProperties(), factory.getBeanProvider(UpstreamCredentialSource.class));
    }

    @Test
    @DisplayName("GIVEN a credential source that answers without a request WHEN an authenticated caller runs"
            + " in-process THEN its credential reaches the backend call")
    void GIVEN_source_answering_without_request_WHEN_in_process_SHOULD_send_its_credential() {
        UpstreamCredentialSource source = new UpstreamCredentialSource() {
            @Override
            public Mono<String> authorization(ServerHttpRequest request, Authentication authentication) {
                return Mono.error(new AssertionError("no request in-process"));
            }

            @Override
            public Mono<String> authorizationWithoutRequest(
                    Authentication authentication, RouteDefinition route, Metadata callerMetadata) {
                return Mono.just("Bearer for-" + authentication.getName());
            }
        };

        ExecutionGraphQlResponse response = service(populator(source))
                .execute(request("{ authorization: metadata(key: \"authorization\") }"))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        new TestingAuthenticationToken("bob", "x", List.of())))
                .block(TIMEOUT);

        assertThat(field(response, "authorization")).isEqualTo("Bearer for-bob");
    }

    @Test
    @DisplayName("GIVEN a credential source that needs the request WHEN an authenticated caller runs in-process"
            + " THEN the field fails rather than calling the backend without a credential")
    void GIVEN_request_only_source_WHEN_in_process_SHOULD_fail_the_field() {
        UpstreamCredentialSource requestOnly = (request, authentication) -> Mono.just("Bearer from-request");

        ExecutionGraphQlResponse response = service(populator(requestOnly))
                .execute(request("{ authorization: metadata(key: \"authorization\") }"))
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(
                        new TestingAuthenticationToken("bob", "x", List.of())))
                .block(TIMEOUT);

        assertThat(response.getErrors()).hasSize(1);
        Map<String, Object> data = response.getData();
        assertThat(data.get("authorization")).isNull();
    }

    @Test
    @DisplayName("GIVEN a web request WHEN executed THEN it is delegated without the in-process marker")
    void GIVEN_web_request_WHEN_executed_SHOULD_not_be_marked_in_process() {
        WebGraphQlRequest web = new WebGraphQlRequest(
                URI.create("http://localhost/graphql"),
                new HttpHeaders(),
                new LinkedMultiValueMap<>(),
                null,
                Map.of(),
                Map.of("query", "{ inProcess }"),
                "1",
                null);

        ExecutionGraphQlResponse response = service().execute(web).block(TIMEOUT);

        assertThat(field(response, "inProcess")).isEqualTo(false);
    }

    @Test
    @DisplayName(
            "GIVEN an ExecutionGraphQlService bean WHEN the context starts THEN it is wrapped for in-process calls")
    void GIVEN_service_bean_WHEN_context_starts_SHOULD_wrap_it() {
        ExecutionGraphQlService original = request -> Mono.empty();

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(InProcessGraphQlConfiguration.class))
                .withBean(ExecutionGraphQlService.class, () -> original)
                .run(context -> {
                    ExecutionGraphQlService bean = context.getBean(ExecutionGraphQlService.class);
                    assertThat(bean).isInstanceOf(InProcessExecutionGraphQlService.class);
                    assertThat(((InProcessExecutionGraphQlService) bean).delegate())
                            .isSameAs(original);
                });
    }
}
