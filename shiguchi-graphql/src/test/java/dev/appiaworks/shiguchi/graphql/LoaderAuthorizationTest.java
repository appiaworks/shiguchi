package dev.appiaworks.shiguchi.graphql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.appiaworks.shiguchi.authz.AuthorizationRequest;
import dev.appiaworks.shiguchi.authz.GatewayAuthorizer;
import dev.appiaworks.shiguchi.authz.GatewayPolicy;
import dev.appiaworks.shiguchi.authz.ScopeGatewayAuthorizer;
import dev.appiaworks.shiguchi.config.DataLoaderConfig;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.RestBatchLoaderConfig;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.gateway.GatewayAuthorizationEnforcer;
import dev.appiaworks.shiguchi.routing.AuthzRuleDefinition;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import graphql.GraphQLContext;
import graphql.execution.ExecutionStepInfo;
import graphql.execution.ResultPath;
import graphql.language.Field;
import graphql.schema.DataFetchingEnvironment;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.access.AccessDeniedException;
import reactor.core.publisher.Mono;

/** BDD-style unit tests for the per-caller check of nested loads ({@link LoaderAuthorization}). */
@DisplayName("LoaderAuthorization")
class LoaderAuthorizationTest {

    private static final Map<String, List<String>> HEADERS = Map.of("x-test", List.of("1"));

    private static class EchoLoader implements BatchLoader {
        final List<List<String>> calls = new CopyOnWriteArrayList<>();

        @Override
        public Mono<Map<String, Map<String, Object>>> loadMapped(List<String> keys, Metadata metadata) {
            calls.add(List.copyOf(keys));
            Map<String, Map<String, Object>> out = new java.util.LinkedHashMap<>();
            for (String key : keys) out.put(key, Map.of("id", key));
            return Mono.just(out);
        }
    }

    private static RouteDefinition.Builder route() {
        return RouteDefinition.builder("pkg.Books", "Get", MethodDescriptor.MethodType.UNARY, "t:1");
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    private static GatewayAuthorizationEnforcer enforcer(List<AuthorizationRequest> seen, String deniedId) {
        GatewayAuthorizer authorizer = request -> {
            seen.add(request);
            Object id = request.arguments().get("id");
            Object keys = request.arguments().get("keys");
            boolean denied = deniedId != null
                    && (deniedId.equals(id) || (keys instanceof List<?> list && list.contains(deniedId)));
            return denied ? Mono.error(new AccessDeniedException("no")) : Mono.empty();
        };
        return new GatewayAuthorizationEnforcer(authorizer);
    }

    private static BatchLoaderPipeline pipeline(
            RouteDefinition route, EchoLoader loader, GatewayAuthorizationEnforcer e) {
        GrpcBatchDataLoaderRegistrar grpc = mock(GrpcBatchDataLoaderRegistrar.class);
        when(grpc.getLoaders()).thenReturn(Map.of("Book", loader));
        when(grpc.routeOf("Book")).thenReturn(route);
        BatchLoaderPipeline pipeline =
                new BatchLoaderPipeline(grpc, (RestBatchDataLoaderRegistrar) null, new DataLoaderConfig());
        pipeline.setAuthorization(
                new LoaderAuthorization(provider(e), grpc, (RestBatchDataLoaderRegistrar) null, provider(null)));
        return pipeline;
    }

    private static Mono<BatchOutcome> asCaller(Mono<BatchOutcome> load) {
        return load.contextWrite(c -> c.put(LoaderAuthorization.CALLER_HEADERS, HEADERS));
    }

    @Test
    @DisplayName(
            "GIVEN a scoped route WHEN the caller lacks the scope THEN every key fails and the backend is not called")
    void GIVEN_scopedRoute_WHEN_callerDenied_SHOULD_failKeysWithoutBackendCall() {
        EchoLoader loader = new EchoLoader();
        RouteDefinition route = route().authScopes(List.of("books:read")).build();
        BatchLoaderPipeline pipeline = pipeline(route, loader, enforcer(new CopyOnWriteArrayList<>(), "a"));

        BatchOutcome outcome = asCaller(pipeline.loadOutcome("Book", List.of("a", "b"), new Metadata()))
                .block();

        assertThat(outcome.entities()).isEmpty();
        assertThat(outcome.failures()).containsOnlyKeys("a", "b");
        assertThat(outcome.failures().get("a")).isInstanceOf(AccessDeniedException.class);
        assertThat(loader.calls).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a scoped route WHEN the caller is allowed THEN the keys load")
    void GIVEN_scopedRoute_WHEN_callerAllowed_SHOULD_loadKeys() {
        EchoLoader loader = new EchoLoader();
        RouteDefinition route = route().authScopes(List.of("books:read")).build();
        BatchLoaderPipeline pipeline = pipeline(route, loader, enforcer(new CopyOnWriteArrayList<>(), null));

        BatchOutcome outcome = asCaller(pipeline.loadOutcome("Book", List.of("a", "b"), new Metadata()))
                .block();

        assertThat(outcome.entities()).containsOnlyKeys("a", "b");
        assertThat(outcome.failures()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN an authz rule WHEN one key is denied THEN only that key fails and the others load")
    void GIVEN_authzRule_WHEN_oneKeyDenied_SHOULD_failOnlyThatKey() {
        EchoLoader loader = new EchoLoader();
        RouteDefinition route = route().authzRules(List.of(new AuthzRuleDefinition("book", "viewer", "id")))
                .build();
        List<AuthorizationRequest> seen = new CopyOnWriteArrayList<>();
        BatchLoaderPipeline pipeline = pipeline(route, loader, enforcer(seen, "secret"));

        BatchOutcome outcome = asCaller(pipeline.loadOutcome("Book", List.of("a", "secret"), new Metadata()))
                .block();

        assertThat(outcome.entities()).containsOnlyKeys("a");
        assertThat(outcome.failures()).containsOnlyKeys("secret");
        assertThat(loader.calls).containsExactly(List.of("a"));
        assertThat(seen).extracting(r -> r.arguments().get("id")).containsExactlyInAnyOrder("a", "secret");
        assertThat(seen).allMatch(r -> r.surface() == AuthorizationRequest.Surface.GRAPHQL);
    }

    @Test
    @DisplayName("GIVEN the default authorizer and no policy WHEN an open route is loaded THEN no check is made")
    void GIVEN_openRouteAndDefaultAuthorizer_WHEN_loaded_SHOULD_notEnforce() {
        EchoLoader loader = new EchoLoader();
        GatewayAuthorizationEnforcer enforcer = spy(new GatewayAuthorizationEnforcer(new ScopeGatewayAuthorizer()));
        BatchLoaderPipeline pipeline = pipeline(route().build(), loader, enforcer);

        BatchOutcome outcome = asCaller(pipeline.loadOutcome("Book", List.of("a"), new Metadata()))
                .block();

        assertThat(outcome.entities()).containsOnlyKeys("a");
        verify(enforcer, never()).enforce(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("GIVEN a custom authorizer WHEN it denies an open route THEN the nested load is denied")
    void GIVEN_customAuthorizer_WHEN_openRouteDenied_SHOULD_failKeysWithoutBackendCall() {
        EchoLoader loader = new EchoLoader();
        BatchLoaderPipeline pipeline = pipeline(route().build(), loader, enforcer(new CopyOnWriteArrayList<>(), "a"));

        BatchOutcome outcome = asCaller(pipeline.loadOutcome("Book", List.of("a"), new Metadata()))
                .block();

        assertThat(outcome.failures()).containsOnlyKeys("a");
        assertThat(loader.calls).isEmpty();
    }

    @Test
    @DisplayName("GIVEN only a GatewayPolicy WHEN it denies an open route THEN the nested load is denied")
    void GIVEN_denyingPolicy_WHEN_openRouteLoaded_SHOULD_failKeysWithoutBackendCall() {
        EchoLoader loader = new EchoLoader();
        GatewayPolicy policy = request -> Mono.error(new AccessDeniedException("policy"));
        @SuppressWarnings("unchecked")
        ObjectProvider<GatewayPolicy> policies = mock(ObjectProvider.class);
        when(policies.stream()).thenAnswer(i -> Stream.of(policy));
        when(policies.orderedStream()).thenAnswer(i -> Stream.of(policy));
        BatchLoaderPipeline pipeline = pipeline(
                route().build(), loader, new GatewayAuthorizationEnforcer(new ScopeGatewayAuthorizer(), policies));

        BatchOutcome outcome = asCaller(pipeline.loadOutcome("Book", List.of("a"), new Metadata()))
                .block();

        assertThat(outcome.failures()).containsOnlyKeys("a");
        assertThat(loader.calls).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a custom authorizer WHEN an open route is loaded headless THEN no check is made")
    void GIVEN_openRouteAndCustomAuthorizer_WHEN_loadedHeadless_SHOULD_notEnforce() {
        EchoLoader loader = new EchoLoader();
        List<AuthorizationRequest> seen = new CopyOnWriteArrayList<>();
        BatchLoaderPipeline pipeline = pipeline(route().build(), loader, enforcer(seen, "a"));

        BatchOutcome outcome =
                pipeline.loadOutcome("Book", List.of("a"), new Metadata()).block();

        assertThat(outcome.entities()).containsOnlyKeys("a");
        assertThat(seen).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a repeated ids loader WHEN one id is denied THEN the batch is checked once under the request"
            + " field and denied")
    void GIVEN_repeatedIdsLoader_WHEN_oneIdDenied_SHOULD_checkBatchUnderRequestFieldNames() throws Exception {
        EchoLoader loader = new EchoLoader();
        RouteDefinition route = route().loaderFor("Book", "book_ids", "books").build();
        List<AuthorizationRequest> seen = new CopyOnWriteArrayList<>();
        BatchLoaderPipeline pipeline =
                pipeline(route, loader, denying(seen, request -> contains(request, "bookIds", "secret")));

        BatchOutcome outcome = asCaller(pipeline.loadOutcome("Book", List.of("a", "secret"), new Metadata()))
                .block();

        assertThat(outcome.failures()).containsOnlyKeys("a", "secret");
        assertThat(loader.calls).isEmpty();
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).arguments())
                .containsEntry("book_ids", List.of("a", "secret"))
                .containsEntry("bookIds", List.of("a", "secret"))
                .containsEntry("keys", List.of("a", "secret"));
    }

    @Test
    @DisplayName("GIVEN a REST batch loader WHEN loaded THEN the ids are offered under its ids parameter")
    void GIVEN_restBatchLoader_WHEN_oneIdDenied_SHOULD_checkBatchUnderIdsParam() {
        RouteDefinition route = route().httpBinding("GET", "/books").build();
        List<AuthorizationRequest> seen = new CopyOnWriteArrayList<>();
        LoaderAuthorization auth = restAuthorization(
                "/books", true, denying(seen, request -> contains(request, "book_ids", "secret")), List.of(route));

        Map<String, Throwable> denied = auth.denied("Book", List.of("a", "secret"))
                .contextWrite(c -> c.put(LoaderAuthorization.CALLER_HEADERS, HEADERS))
                .block();

        assertThat(denied).containsOnlyKeys("a", "secret");
        assertThat(seen).hasSize(1);
    }

    @Test
    @DisplayName("GIVEN a single id loader WHEN one id is denied THEN each key is checked and only that key fails")
    void GIVEN_singleIdLoader_WHEN_oneIdDenied_SHOULD_failOnlyThatKey() {
        RouteDefinition route = route().httpBinding("GET", "/books/{book_id}").build();
        List<AuthorizationRequest> seen = new CopyOnWriteArrayList<>();
        LoaderAuthorization auth = restAuthorization(
                "/books/{id}",
                false,
                denying(seen, request -> "secret".equals(request.arguments().get("bookId"))),
                List.of(route));

        Map<String, Throwable> denied = auth.denied("Book", List.of("a", "secret"))
                .contextWrite(c -> c.put(LoaderAuthorization.CALLER_HEADERS, HEADERS))
                .block();

        assertThat(denied).containsOnlyKeys("secret");
        assertThat(seen).hasSize(2);
        assertThat(seen).allSatisfy(r -> assertThat(r.arguments()).containsKeys("id", "book_id", "bookId"));
    }

    @Test
    @DisplayName("GIVEN an open literal route WHEN the loader endpoint has a variable THEN the literal route is not"
            + " checked")
    void GIVEN_unrelatedOpenRoute_WHEN_wildcardMatches_SHOULD_checkOnlyTheAlignedRoute() {
        RouteDefinition byId = route().httpBinding("GET", "/books/{bookId}").build();
        RouteDefinition search = route().httpBinding("GET", "/books/search").build();
        List<AuthorizationRequest> seen = new CopyOnWriteArrayList<>();
        LoaderAuthorization auth =
                restAuthorization("/books/{id}", false, denying(seen, request -> false), List.of(search, byId));

        auth.denied("Book", List.of("a"))
                .contextWrite(c -> c.put(LoaderAuthorization.CALLER_HEADERS, HEADERS))
                .block();

        assertThat(seen).extracting(AuthorizationRequest::route).containsExactly(byId);
    }

    @Test
    @DisplayName("GIVEN a custom authorizer WHEN _entities asks for a denied id THEN the entity is not loaded")
    void GIVEN_customAuthorizer_WHEN_entitiesDenied_SHOULD_returnNullWithError() {
        EchoLoader loader = new EchoLoader();
        BatchLoaderPipeline pipeline = pipeline(route().build(), loader, enforcer(new CopyOnWriteArrayList<>(), "a"));
        GraphQlSchemaBuilder schema = mock(GraphQlSchemaBuilder.class);
        when(schema.getFederationKeys()).thenReturn(Map.of("Book", "id"));
        DataFetchingEnvironment env = mock(DataFetchingEnvironment.class);
        when(env.getArgument("representations")).thenReturn(List.of(Map.of("__typename", "Book", "id", "a")));
        when(env.getGraphQlContext()).thenReturn(GraphQLContext.newContext().build());
        ExecutionStepInfo step = mock(ExecutionStepInfo.class);
        when(step.getPath()).thenReturn(ResultPath.rootPath());
        when(env.getExecutionStepInfo()).thenReturn(step);
        when(env.getField()).thenReturn(Field.newField("_entities").build());

        var result = new FederationDataFetcher(schema, pipeline, null)
                .fetchEntities(env)
                .join();

        assertThat(result.getData()).containsExactly((Object) null);
        assertThat(result.getErrors()).hasSize(1);
        assertThat(loader.calls).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a shared response cache WHEN only a nested route is scoped THEN entries are keyed per caller")
    void GIVEN_scopedNestedRoute_WHEN_varyByPrincipalOff_SHOULD_keyTheResponseCachePerCaller() {
        GrpcBatchDataLoaderRegistrar grpc = mock(GrpcBatchDataLoaderRegistrar.class);
        when(grpc.loaderRoutes())
                .thenReturn(List.of(route().authScopes(List.of("books:read")).build()));
        GatewayAuthorizationEnforcer enforcer = new GatewayAuthorizationEnforcer(new ScopeGatewayAuthorizer());
        LoaderAuthorization auth =
                new LoaderAuthorization(provider(enforcer), grpc, (RestBatchDataLoaderRegistrar) null, provider(null));
        GatewayProperties properties = new GatewayProperties();
        properties.getGraphql().getResponseCache().setVaryByPrincipal(false);
        GrpcRouteRegistry registry = mock(GrpcRouteRegistry.class);
        when(registry.findByGraphQlName("authors"))
                .thenReturn(List.of(route().cacheTtlSeconds(60).build()));
        GraphQlResponseCache cache = new GraphQlResponseCacheConfiguration()
                .graphQlResponseCache(
                        properties,
                        registry,
                        provider(null),
                        provider(enforcer),
                        provider(auth),
                        mock(BeanFactory.class),
                        new MockEnvironment());

        assertThat(cache.plan("{ authors { book { id } } }", null).perCaller()).isTrue();
    }

    private static GatewayAuthorizationEnforcer denying(
            List<AuthorizationRequest> seen, Predicate<AuthorizationRequest> denied) {
        return new GatewayAuthorizationEnforcer(request -> {
            seen.add(request);
            return denied.test(request) ? Mono.error(new AccessDeniedException("no")) : Mono.empty();
        });
    }

    private static boolean contains(AuthorizationRequest request, String argument, String id) {
        return request.arguments().get(argument) instanceof List<?> list && list.contains(id);
    }

    /** A {@code Book} REST loader on {@code endpoint}, served by a service with {@code routes}. */
    private static LoaderAuthorization restAuthorization(
            String endpoint, boolean batch, GatewayAuthorizationEnforcer enforcer, List<RouteDefinition> routes) {
        ServiceEndpointContext ctx = mock(ServiceEndpointContext.class);
        ServiceDefinition def = new ServiceDefinition();
        def.setName("rest-svc");
        when(ctx.getConfig()).thenReturn(def);
        when(ctx.isRestDownstream()).thenReturn(true);
        when(ctx.getRoutes()).thenReturn(routes);
        GrpcRouteRegistry registry = mock(GrpcRouteRegistry.class);
        when(registry.contextsInStableOrder()).thenReturn(List.of(ctx));
        RestBatchDataLoaderRegistrar rest = mock(RestBatchDataLoaderRegistrar.class);
        when(rest.sourceOf("Book")).thenReturn(new String[] {"rest-svc", endpoint});
        RestBatchLoaderConfig config = new RestBatchLoaderConfig();
        config.setIdsParam("book_ids");
        config.setBatchEndpoint(batch);
        when(rest.configOf("Book")).thenReturn(config);
        return new LoaderAuthorization(provider(enforcer), null, rest, provider(registry));
    }

    @Test
    @DisplayName("GIVEN a scoped route WHEN loaded without a caller (headless) THEN the enforcer is never asked")
    void GIVEN_scopedRoute_WHEN_loadedHeadless_SHOULD_notEnforce() {
        EchoLoader loader = new EchoLoader();
        List<AuthorizationRequest> seen = new CopyOnWriteArrayList<>();
        RouteDefinition route = route().authScopes(List.of("books:read")).build();
        BatchLoaderPipeline pipeline = pipeline(route, loader, enforcer(seen, "a"));

        BatchOutcome outcome =
                pipeline.loadOutcome("Book", List.of("a"), new Metadata()).block();

        assertThat(outcome.entities()).containsOnlyKeys("a");
        assertThat(seen).isEmpty();
    }

    @Test
    @DisplayName(
            "GIVEN a rule on a path variable WHEN loaded THEN the key is offered under the loader ids field and the variable")
    void GIVEN_ruleOnPathVariable_WHEN_loaded_SHOULD_offerKeyUnderIdFields() {
        EchoLoader loader = new EchoLoader();
        RouteDefinition route = route().authzRules(List.of(new AuthzRuleDefinition("book", "viewer", "bookId")))
                .httpBinding("GET", "/books/{bookId}")
                .loaderFor("Book", "ids", "books")
                .build();
        List<AuthorizationRequest> seen = new CopyOnWriteArrayList<>();
        BatchLoaderPipeline pipeline = pipeline(route, loader, enforcer(seen, null));

        asCaller(pipeline.loadOutcome("Book", List.of("a"), new Metadata())).block();

        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).arguments()).containsEntry("bookId", "a").containsEntry("ids", "a");
    }

    @Test
    @DisplayName(
            "GIVEN a scoped route WHEN the denied keys were cached for another caller THEN the cache is not consulted for them")
    void GIVEN_scopedRoute_WHEN_load_SHOULD_checkBeforeTheCacheLayer() {
        EchoLoader loader = new EchoLoader();
        RouteDefinition route = route().authScopes(List.of("books:read")).build();
        BatchLoaderPipeline pipeline = pipeline(route, loader, enforcer(new CopyOnWriteArrayList<>(), "a"));

        BatchOutcome allowed =
                pipeline.loadOutcome("Book", List.of("a"), new Metadata()).block();
        BatchOutcome denied = asCaller(pipeline.loadOutcome("Book", List.of("a"), new Metadata()))
                .block();

        assertThat(allowed.entities()).containsOnlyKeys("a");
        assertThat(denied.entities()).isEmpty();
        assertThat(denied.failures()).containsOnlyKeys("a");
    }

    @Test
    @DisplayName("GIVEN a REST loader WHEN a GET route matches its endpoint THEN that route's scopes decide")
    void GIVEN_restLoader_WHEN_routeMatchesEndpoint_SHOULD_enforceThatRoute() {
        RouteDefinition route = route().authScopes(List.of("books:read"))
                .httpBinding("GET", "/books")
                .build();
        RouteDefinition other =
                route().authScopes(List.of("x")).httpBinding("POST", "/books").build();
        ServiceEndpointContext ctx = mock(ServiceEndpointContext.class);
        dev.appiaworks.shiguchi.config.ServiceDefinition def = new dev.appiaworks.shiguchi.config.ServiceDefinition();
        def.setName("rest-svc");
        when(ctx.getConfig()).thenReturn(def);
        when(ctx.isRestDownstream()).thenReturn(true);
        when(ctx.getRoutes()).thenReturn(List.of(other, route));
        GrpcRouteRegistry registry = mock(GrpcRouteRegistry.class);
        when(registry.contextsInStableOrder()).thenReturn(List.of(ctx));
        GrpcBatchDataLoaderRegistrar grpc = mock(GrpcBatchDataLoaderRegistrar.class);
        RestBatchDataLoaderRegistrar rest = mock(RestBatchDataLoaderRegistrar.class);
        when(rest.sourceOf("Book")).thenReturn(new String[] {"rest-svc", "/books?ids={ids}"});
        List<AuthorizationRequest> seen = new CopyOnWriteArrayList<>();
        LoaderAuthorization auth =
                new LoaderAuthorization(provider(enforcer(seen, "a")), grpc, rest, provider(registry));

        Map<String, Throwable> denied = auth.denied("Book", List.of("a", "b"))
                .contextWrite(c -> c.put(LoaderAuthorization.CALLER_HEADERS, HEADERS))
                .block();

        assertThat(denied).containsOnlyKeys("a", "b");
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).route()).isSameAs(route);
    }
}
