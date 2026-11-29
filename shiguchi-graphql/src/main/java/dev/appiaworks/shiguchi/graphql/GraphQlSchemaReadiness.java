package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.ServiceLoadStatus;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import reactor.core.Exceptions;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Tells when the GraphQL schema has every configured service, for code that runs without a request
 * to wait on: an {@link Enricher} in a headless ({@code web-application-type=none}) application, a
 * Lambda init phase before its SnapStart snapshot, a stream operator before its first record.
 *
 * <p>{@code SpringApplication.run} can return before that. A backend that is not reachable at
 * startup is retried when the application is ready and then in the background every {@code
 * shiguchi.startup.retry-interval}; until it loads, its types are missing from the schema and
 * {@link Enricher#plan(String)} rejects them.
 *
 * <p>Ready means every service under {@code shiguchi.services} is loaded and the schema has been
 * rebuilt with it, batch loaders included: checked once the context has started and again after
 * every schema rebuild. With no configured service it is ready at once. Services that discovery
 * auto-registration adds are not waited for, since how many there will be is not known up front.
 * Readiness is latched: once ready it stays ready, and a backend lost later shows up as failed
 * loads, the {@code shiguchi} health indicator and the readiness probe, not here.
 *
 * <p>A bean whenever GraphQL is on, with or without a web server.
 */
@Component
@ConditionalOnProperty(prefix = "shiguchi.graphql", name = "enabled", matchIfMissing = true)
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public class GraphQlSchemaReadiness implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(GraphQlSchemaReadiness.class);

    private final GatewayProperties properties;
    private final GrpcRouteRegistry registry;
    private final ServiceLoadStatus status;
    private final Sinks.Empty<Void> sink = Sinks.empty();
    private final AtomicBoolean ready = new AtomicBoolean();

    public GraphQlSchemaReadiness(GatewayProperties properties, GrpcRouteRegistry registry, ServiceLoadStatus status) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.status = Objects.requireNonNull(status, "status");
    }

    /**
     * Completes once the schema has every configured service, at once if it already has. Never
     * errors; it may never complete when a backend never comes up, so put a timeout on it.
     */
    public Mono<Void> ready() {
        return sink.asMono();
    }

    /**
     * Blocks until {@link #ready()} completes or {@code timeout} passes. Not for an event loop
     * thread.
     *
     * @throws IllegalStateException on timeout, naming the services that have not loaded
     */
    public void await(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        if (ready.get()) return;
        try {
            ready().timeout(timeout).block();
        } catch (RuntimeException e) {
            if (!(Exceptions.unwrap(e) instanceof TimeoutException)) throw e;
            if (ready.get()) return;
            throw new IllegalStateException(
                    "GraphQL schema not ready after " + timeout + "; services not loaded: " + pending(), e);
        }
    }

    /** Whether the schema has had every configured service. */
    public boolean isReady() {
        return ready.get();
    }

    /** The configured services not loaded right now; empty once every one is. */
    public List<String> pending() {
        return status.notLoaded(properties, registry);
    }

    /** Every singleton exists: the services that load at startup are in, and the schema built from them. */
    @Override
    public void afterSingletonsInstantiated() {
        evaluate();
    }

    /** Called by {@link GatewaySchemaProvider} once a reload has rebuilt the schema. */
    void schemaRebuilt() {
        evaluate();
    }

    private void evaluate() {
        if (ready.get()) return;
        List<String> pending = pending();
        if (!pending.isEmpty()) {
            log.debug("GraphQL schema not ready yet; waiting for {}", pending);
            return;
        }
        if (ready.compareAndSet(false, true)) {
            log.info("GraphQL schema ready: every configured service is loaded");
            sink.tryEmitEmpty();
        }
    }
}
