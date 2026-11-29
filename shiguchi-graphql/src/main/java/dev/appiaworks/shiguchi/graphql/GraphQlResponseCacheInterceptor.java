package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.shiguchi.graphql.GraphQlResponseCache.Entry;
import dev.appiaworks.shiguchi.graphql.GraphQlResponseCache.Lookup;
import dev.appiaworks.shiguchi.graphql.GraphQlResponseCache.Outcome;
import dev.appiaworks.shiguchi.graphql.GraphQlResponseCache.Plan;
import graphql.language.OperationDefinition;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.graphql.server.WebGraphQlInterceptor;
import org.springframework.graphql.server.WebGraphQlRequest;
import org.springframework.graphql.server.WebGraphQlResponse;
import org.springframework.graphql.server.WebSocketGraphQlRequest;
import org.springframework.graphql.support.DefaultExecutionGraphQlResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

/**
 * Serves query responses from {@link GraphQlResponseCache} and keeps it current. A query whose
 * root fields all map to methods with {@code cache_ttl_seconds} is looked up by document,
 * operation, variables, {@code vary-headers} and (when the key is per caller) the principal's name
 * and granted authorities: a fresh entry is returned
 * without touching the engine, an expired one within {@code stale-while-revalidate} is returned
 * while one refresh runs in the background, anything else runs and is stored when it has data
 * and no errors. A mutation always runs, then evicts every entry built from the services behind
 * its root fields. Subscriptions and requests over WebSocket pass through untouched.
 *
 * <p>Every answered request carries {@code Cache-Status} (RFC 9211) and, on a hit, {@code Age}.
 */
class GraphQlResponseCacheInterceptor implements WebGraphQlInterceptor {

    private static final Logger log = LoggerFactory.getLogger(GraphQlResponseCacheInterceptor.class);
    static final String CACHE_STATUS = "Cache-Status";
    static final String AGE = "Age";
    static final String ANONYMOUS = "anonymous";

    private final GraphQlResponseCache cache;

    GraphQlResponseCacheInterceptor(GraphQlResponseCache cache) {
        this.cache = cache;
    }

    @Override
    public Mono<WebGraphQlResponse> intercept(WebGraphQlRequest request, Chain chain) {
        if (request instanceof WebSocketGraphQlRequest
                || !StringUtils.hasText(request.getDocument())
                // a multipart answer may be incremental, which is neither stored nor replayed
                || GraphQlIncrementalWebFilter.acceptsMultipart(request.getHeaders())) {
            return chain.next(request);
        }
        Plan plan = cache.plan(request.getDocument(), request.getOperationName());
        if (plan == null) {
            return chain.next(request);
        }
        if (plan.type() == OperationDefinition.Operation.MUTATION) {
            return chain.next(request).doOnNext(response -> evictAfter(plan));
        }
        if (plan.type() != OperationDefinition.Operation.QUERY || plan.ttl() == null) {
            return chain.next(request);
        }
        return Mono.deferContextual(view -> caller(plan).flatMap(caller -> {
            String key = GraphQlResponseCache.key(
                    request.getDocument(),
                    request.getOperationName(),
                    request.getVariables(),
                    caller,
                    cache.varying(request.getHeaders()));
            return cache.lookup(key, plan).flatMap(lookup -> {
                Instant now = cache.clock().instant();
                Entry entry = lookup.entry();
                if (entry != null && entry.fresh(now)) {
                    return Mono.just(serve(request, entry, now, Outcome.HIT));
                }
                if (entry != null && entry.servableStale(now)) {
                    refresh(request, chain, plan, lookup, view);
                    return Mono.just(serve(request, entry, now, Outcome.STALE));
                }
                return chain.next(request).map(response -> {
                    cache.record(Outcome.MISS);
                    boolean stored = store(lookup, plan, response);
                    response.getResponseHeaders()
                            .set(CACHE_STATUS, stored ? "shiguchi; fwd=miss; stored" : "shiguchi; fwd=miss");
                    return response;
                });
            });
        }));
    }

    private void evictAfter(Plan plan) {
        if (plan.evictAll()) {
            cache.invalidateAll();
        } else {
            cache.evictServices(plan.services());
        }
    }

    /**
     * The key's caller part: empty when the entry is shared, else the authenticated name and its
     * granted authorities ({@link GraphQlResponseCache#caller}).
     */
    private Mono<String> caller(Plan plan) {
        if (!plan.perCaller()) {
            return Mono.just("");
        }
        return ReactiveSecurityContextHolder.getContext()
                .mapNotNull(SecurityContext::getAuthentication)
                .filter(Authentication::isAuthenticated)
                .map(auth -> GraphQlResponseCache.caller(
                        auth.getName(),
                        auth.getAuthorities().stream()
                                .map(GrantedAuthority::getAuthority)
                                .toList()))
                .defaultIfEmpty(GraphQlResponseCache.caller(ANONYMOUS, List.of()));
    }

    private WebGraphQlResponse serve(WebGraphQlRequest request, Entry entry, Instant now, Outcome outcome) {
        cache.record(outcome);
        WebGraphQlResponse response =
                new WebGraphQlResponse(new DefaultExecutionGraphQlResponse(request.toExecutionInput(), entry.result));
        response.getResponseHeaders()
                .set(CACHE_STATUS, outcome == Outcome.STALE ? "shiguchi; hit; detail=stale" : "shiguchi; hit");
        response.getResponseHeaders().set(AGE, Long.toString(entry.ageSeconds(now)));
        return response;
    }

    /** Stores a response with data and no errors; anything else is never cached. */
    private boolean store(Lookup lookup, Plan plan, WebGraphQlResponse response) {
        if (!response.isValid() || !response.getErrors().isEmpty()) {
            return false;
        }
        return cache.store(lookup, response.getExecutionResult(), plan);
    }

    /**
     * One background execution per stale entry: the first caller to find it expired runs the
     * request again under its own Reactor context (security included) and replaces the entry;
     * concurrent callers keep being served the stale copy until it lands.
     */
    private void refresh(WebGraphQlRequest request, Chain chain, Plan plan, Lookup lookup, ContextView view) {
        String key = lookup.storeKey();
        if (!cache.startRefresh(key)) {
            return;
        }
        chain.next(request)
                .contextWrite(c -> c.putAll(view))
                .doFinally(signal -> cache.endRefresh(key))
                .subscribe(
                        response -> store(lookup, plan, response),
                        error -> log.debug("GraphQL response cache refresh failed: {}", error.toString()));
    }
}
