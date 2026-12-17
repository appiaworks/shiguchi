package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.shiguchi.graphql.GraphQlResponseCache.Entry;
import dev.appiaworks.shiguchi.graphql.GraphQlResponseCache.Flight;
import dev.appiaworks.shiguchi.graphql.GraphQlResponseCache.Joined;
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
 * its root fields.
 *
 * <p>Identical misses that overlap share one execution: the first caller's response is returned as
 * is, the others get their own response around the same result. Only a result with data and no
 * errors is shared; after anything else each waiting caller runs the request itself.
 * Subscriptions and requests over WebSocket pass through untouched.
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
                return miss(request, chain, plan, lookup, view);
            });
        }));
    }

    /** Runs the query, or waits for the identical one already running. */
    private Mono<WebGraphQlResponse> miss(
            WebGraphQlRequest request, Chain chain, Plan plan, Lookup lookup, ContextView view) {
        return Mono.defer(() -> {
            String key = GraphQlResponseCache.flightKey(lookup);
            Joined joined = cache.join(key, plan.services());
            Flight flight = joined.flight();
            if (joined.lead()) {
                execute(key, flight, request, chain, plan, lookup, view);
            }
            // suppressCancel: one caller going away must not cancel the future the others wait on
            Mono<WebGraphQlResponse> answer =
                    Mono.fromFuture(flight.answer, true).doOnCancel(() -> cache.leave(key, flight));
            if (joined.lead()) {
                return answer.map(response -> missed(response, flight.stored));
            }
            return answer.filter(GraphQlResponseCacheInterceptor::cacheable)
                    // the other caller's failure is not this one's
                    .onErrorResume(error -> Mono.empty())
                    .map(response -> collapsed(request, response))
                    .switchIfEmpty(Mono.defer(() -> chain.next(request).map(own -> missed(own, false))));
        });
    }

    /**
     * Starts the execution of {@code flight} on its own subscription, under the Reactor context
     * (security included) of the caller that started it, and stores what it answers.
     */
    private void execute(
            String key,
            Flight flight,
            WebGraphQlRequest request,
            Chain chain,
            Plan plan,
            Lookup lookup,
            ContextView view) {
        flight.execution.update(Mono.defer(() -> chain.next(request))
                .doOnNext(response -> flight.stored = cache.land(key, flight, () -> store(lookup, plan, response)))
                .contextWrite(c -> c.putAll(view))
                .subscribe(
                        flight.answer::complete,
                        error -> {
                            log.debug("GraphQL response cache execution failed: {}", error.toString());
                            cache.drop(key, flight);
                            flight.answer.completeExceptionally(error);
                        },
                        () -> {
                            cache.drop(key, flight);
                            flight.answer.complete(null);
                        }));
    }

    private WebGraphQlResponse missed(WebGraphQlResponse response, boolean stored) {
        cache.record(Outcome.MISS);
        response.getResponseHeaders().set(CACHE_STATUS, stored ? "shiguchi; fwd=miss; stored" : "shiguchi; fwd=miss");
        return response;
    }

    private WebGraphQlResponse collapsed(WebGraphQlRequest request, WebGraphQlResponse shared) {
        cache.record(Outcome.COALESCED);
        WebGraphQlResponse response = new WebGraphQlResponse(
                new DefaultExecutionGraphQlResponse(request.toExecutionInput(), shared.getExecutionResult()));
        response.getResponseHeaders().set(CACHE_STATUS, "shiguchi; fwd=miss; collapsed");
        return response;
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

    /** Data and no errors; anything else is neither cached nor shared. */
    private static boolean cacheable(WebGraphQlResponse response) {
        return response.isValid() && response.getErrors().isEmpty();
    }

    private boolean store(Lookup lookup, Plan plan, WebGraphQlResponse response) {
        return cacheable(response) && cache.store(lookup, response.getExecutionResult(), plan);
    }

    /**
     * One background execution per stale entry: the first caller to find it expired runs the
     * request again under its own Reactor context (security included) and replaces the entry;
     * concurrent callers keep being served the stale copy until it lands.
     */
    private void refresh(WebGraphQlRequest request, Chain chain, Plan plan, Lookup lookup, ContextView view) {
        String key = GraphQlResponseCache.flightKey(lookup);
        Flight flight = cache.claim(key, plan.services());
        if (flight != null) {
            execute(key, flight, request, chain, plan, lookup, view);
        }
    }
}
