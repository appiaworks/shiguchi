package dev.appiaworks.shiguchi.sample.enrich.lambda;

import dev.appiaworks.shiguchi.graphql.DataLoaderCaches;
import dev.appiaworks.shiguchi.graphql.Enricher;
import dev.appiaworks.shiguchi.graphql.EnrichmentPlan;
import dev.appiaworks.shiguchi.graphql.GraphQlSchemaReadiness;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import io.grpc.ManagedChannel;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Everything that lives as long as the execution environment: the headless Spring context, the
 * {@link Enricher} with its per-type caches, and the plan, built once. Lambda creates the handler
 * during the init phase, so with SnapStart all of this is in the snapshot and a restored environment
 * starts warm.
 */
public final class EnrichmentRuntime implements AutoCloseable {

    private static final Duration READY_TIMEOUT = Duration.ofSeconds(30);

    private static volatile EnrichmentRuntime shared;

    private final ConfigurableApplicationContext context;
    private final Enricher enricher;
    private final DataLoaderCaches caches;
    private final GrpcRouteRegistry routes;
    private final EnrichmentPlan plan;

    private EnrichmentRuntime(ConfigurableApplicationContext context) {
        this.context = context;
        this.enricher = context.getBean(Enricher.class);
        this.caches = context.getBean(DataLoaderCaches.class);
        this.routes = context.getBean(GrpcRouteRegistry.class);
        // STATIC services are in the schema as soon as the context is up, so this returns at once;
        // with a DYNAMIC service it waits for the backend instead of letting the SnapStart snapshot
        // capture a schema without its types.
        context.getBean(GraphQlSchemaReadiness.class).await(READY_TIMEOUT);
        // One plan for every invocation: the order's id plus its customer, joined through the
        // GetCustomers batch loader. Plans are immutable and safe to share.
        this.plan = enricher.plan("Order")
                .include("id")
                .join("customer", customer -> customer.include("id", "name", "tier"))
                .build();
    }

    /** The environment's runtime, created on first use and reused by every later invocation. */
    public static EnrichmentRuntime shared() {
        EnrichmentRuntime runtime = shared;
        if (runtime == null) {
            synchronized (EnrichmentRuntime.class) {
                runtime = shared;
                if (runtime == null) shared = runtime = start();
            }
        }
        return runtime;
    }

    /**
     * Boots a new context. {@code args} are Spring command-line arguments, which outrank
     * {@code application.yml}: tests pass {@code --BACKEND_PORT=...} here.
     */
    public static EnrichmentRuntime start(String... args) {
        ConfigurableApplicationContext context = new SpringApplicationBuilder(EnrichmentApplication.class)
                .web(WebApplicationType.NONE)
                .logStartupInfo(false)
                .run(args);
        return new EnrichmentRuntime(context);
    }

    public Enricher enricher() {
        return enricher;
    }

    public EnrichmentPlan plan() {
        return plan;
    }

    public DataLoaderCaches caches() {
        return caches;
    }

    /** The distinct gRPC channels of every configured service (REST_DOWNSTREAM services have none). */
    public List<ManagedChannel> channels() {
        Set<ManagedChannel> channels = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ServiceEndpointContext service : routes.allContexts()) {
            ManagedChannel channel = service.getChannel();
            if (channel != null) channels.add(channel);
        }
        return List.copyOf(channels);
    }

    /**
     * Drops every connection: each channel shuts down its transports and name resolver and goes
     * IDLE, and the next call resolves the backend again and opens a fresh connection. The channels,
     * the context and the caches are kept. Called before the snapshot (so it holds no sockets) and
     * after a restore (the restored copy's sockets, DNS answers and backoff state are stale).
     *
     * @return how many channels were reset
     */
    public int resetChannels() {
        List<ManagedChannel> channels = channels();
        for (ManagedChannel channel : channels) {
            channel.enterIdle();
            channel.resetConnectBackoff();
        }
        return channels.size();
    }

    @Override
    public void close() {
        context.close();
    }
}
