package dev.appiaworks.shiguchi.graphql;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.ServiceLoadStatus;
import dev.appiaworks.shiguchi.routing.StartupServiceSource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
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
 * every schema rebuild. With discovery auto-registration on (and a {@code DiscoveryClient}), it also
 * waits for the first registry sync and for every service that sync routes; services the registry
 * lists only later are not waited for. With nothing to wait for it is ready at once.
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
    private final List<StartupServiceSource> sources;
    private final Sinks.Empty<Void> sink = Sinks.empty();
    private final AtomicBoolean ready = new AtomicBoolean();

    public GraphQlSchemaReadiness(GatewayProperties properties, GrpcRouteRegistry registry, ServiceLoadStatus status) {
        this(properties, registry, status, List.of());
    }

    @Autowired
    public GraphQlSchemaReadiness(
            GatewayProperties properties,
            GrpcRouteRegistry registry,
            ServiceLoadStatus status,
            ObjectProvider<StartupServiceSource> sources) {
        this(properties, registry, status, sources.orderedStream().toList());
    }

    /** With extra startup sources, such as discovery auto-registration; each is listened to. */
    public GraphQlSchemaReadiness(
            GatewayProperties properties,
            GrpcRouteRegistry registry,
            ServiceLoadStatus status,
            List<StartupServiceSource> sources) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.status = Objects.requireNonNull(status, "status");
        this.sources = List.copyOf(Objects.requireNonNull(sources, "sources"));
        this.sources.forEach(source -> source.addListener(this::evaluate));
    }

    /**
     * Completes once the schema has every configured and startup service, at once if it already has. Never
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

    /**
     * What is not loaded right now: configured services, then what each startup source still waits
     * for (before the first discovery sync, a placeholder naming that step). Empty once all are in.
     */
    public List<String> pending() {
        List<String> out = new ArrayList<>(status.notLoaded(properties, registry));
        for (StartupServiceSource source : sources) {
            for (String name : source.pending()) {
                if (!out.contains(name)) out.add(name);
            }
        }
        return out;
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
            log.info("GraphQL schema ready: every configured and startup service is loaded");
            sink.tryEmitEmpty();
        }
    }
}
