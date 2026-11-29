package dev.appiaworks.shiguchi.discovery;

import dev.appiaworks.shiguchi.config.DiscoveryConfig.AutoRegisterConfig;
import dev.appiaworks.shiguchi.config.DiscoveryMetadata;
import dev.appiaworks.shiguchi.config.GatewayMode;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.gateway.ScgRouteRegistrar;
import dev.appiaworks.shiguchi.grpc.GrpcProxyHandlerRegistry;
import dev.appiaworks.shiguchi.routing.ContextChannels;
import dev.appiaworks.shiguchi.routing.DynamicRouteLoader;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RestDownstreamRouteLoader;
import dev.appiaworks.shiguchi.routing.SchemaReloadListener;
import dev.appiaworks.shiguchi.routing.SchemaReloadListeners;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.routing.ServiceLoadStatus;
import dev.appiaworks.shiguchi.routing.StartupServiceSource;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Routes the services a Spring Cloud registry lists, without a {@code shiguchi.services} entry per
 * service. Every sync lists {@link DiscoveryClient#getServices()}; a service whose instances carry
 * {@code <prefix>expose=true} (any one instance is enough) is routed: a gRPC service as a DYNAMIC
 * service reached through {@code discovery-name} (schema read over reflection), a REST service as a
 * REST_DOWNSTREAM service (schema read from its OpenAPI document). A service that stays absent for
 * {@code removal-grace-syncs} consecutive syncs loses its routes again.
 *
 * <p>Never fatal: a service that cannot be loaded is logged at WARN, recorded in
 * {@link ServiceLoadStatus} and retried on the next sync. The first sync runs after the application
 * is ready.
 *
 * <p>As a {@link StartupServiceSource}, it makes code that waits for the schema (such as {@code
 * GraphQlSchemaReadiness}) wait for the first sync and for the services that sync routes. With no
 * {@link DiscoveryClient} there is no sync, and nothing to wait for.
 *
 * <p>A service is gRPC when an opted-in instance has {@code type=grpc} or, with no type, a
 * {@code grpc-port}; it is REST when it has {@code type=rest} or, with no type and no
 * {@code grpc-port}, an {@code openapi-url}/{@code openapi-path}. A service that is both is routed
 * as gRPC and the REST side is ignored with a WARN.
 *
 * <p>Trust: instance metadata is writable by whoever can register in the registry, so it can only
 * name where a service lives. The OpenAPI document must come from the instance's own host unless
 * {@code shiguchi.discovery.allow-foreign-openapi-host} is on, requests are always proxied to the
 * instance, and metadata can set no authentication or mode for the service.
 */
@Component
@ConditionalOnProperty(prefix = "shiguchi.discovery.auto-register", name = "enabled", havingValue = "true")
public class DiscoveredServiceSynchronizer implements StartupServiceSource {

    private static final Logger log = LoggerFactory.getLogger(DiscoveredServiceSynchronizer.class);

    /** What the last sync did with one registry service. */
    public enum Outcome {
        REGISTERED,
        NOT_OPTED_IN,
        EXCLUDED_BY_PATTERN,
        NO_GRPC_PORT,
        FOREIGN_OPENAPI_HOST,
        INVALID_OPENAPI_URL,
        EXPLICIT_CONFIG_WINS,
        PROBE_FAILED
    }

    /** One registry service as the last sync saw it. */
    public record Seen(String service, Outcome outcome, String detail, int instances, int missedSyncs) {}

    private record Tracked(ServiceDefinition definition, int misses) {}

    private final GatewayProperties properties;
    private final ObjectProvider<DiscoveryClient> discoveryClient;
    private final DynamicRouteLoader routeLoader;
    private final ObjectProvider<RestDownstreamRouteLoader> restLoader;
    private final GrpcRouteRegistry registry;
    private final Optional<ScgRouteRegistrar> scgRegistrar;
    private final ServiceLoadStatus loadStatus;
    private final AutoRegisteredServices holder;
    private final ObjectProvider<SchemaReloadListener> reloadListeners;
    private final ObjectProvider<GrpcProxyHandlerRegistry> proxyHandlers;

    /** What {@link #pending()} names until the first sync has listed the registry. */
    static final String FIRST_SYNC = "discovery (first registry sync)";

    private final Map<String, Tracked> tracked = new HashMap<>();
    private final List<Runnable> startupListeners = new CopyOnWriteArrayList<>();
    /** What the first completed sync routed; null until a sync has listed the registry. */
    private volatile Set<String> startupServices;
    /** What the last completed sync routed (or tried to). */
    private volatile Set<String> routedLastSync = Set.of();

    private final Set<String> warnedMixed = new HashSet<>();
    private volatile Map<String, Seen> lastSeen = Map.of();
    private volatile ScheduledExecutorService executor;

    public DiscoveredServiceSynchronizer(
            GatewayProperties properties,
            ObjectProvider<DiscoveryClient> discoveryClient,
            DynamicRouteLoader routeLoader,
            ObjectProvider<RestDownstreamRouteLoader> restLoader,
            GrpcRouteRegistry registry,
            Optional<ScgRouteRegistrar> scgRegistrar,
            ServiceLoadStatus loadStatus,
            AutoRegisteredServices holder,
            ObjectProvider<SchemaReloadListener> reloadListeners,
            ObjectProvider<GrpcProxyHandlerRegistry> proxyHandlers) {
        this.properties = properties;
        this.discoveryClient = discoveryClient;
        this.routeLoader = routeLoader;
        this.restLoader = restLoader;
        this.registry = registry;
        this.scgRegistrar = scgRegistrar;
        this.loadStatus = loadStatus;
        this.holder = holder;
        this.reloadListeners = reloadListeners;
        this.proxyHandlers = proxyHandlers;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (discoveryClient.getIfAvailable() == null) {
            log.warn("shiguchi.discovery.auto-register.enabled is true but there is no DiscoveryClient bean;"
                    + " nothing will be registered");
            return;
        }
        long millis = Math.max(100, interval().toMillis());
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "shiguchi-discovery-sync");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(this::syncQuietly, 0, millis, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void stop() {
        ScheduledExecutorService e = executor;
        if (e != null) e.shutdownNow();
    }

    /**
     * Before the first sync has listed the registry, {@link #FIRST_SYNC}; then the services that sync
     * routed which are not loaded, as long as the registry still exposes them. Empty without a
     * {@link DiscoveryClient}.
     */
    @Override
    public List<String> pending() {
        if (discoveryClient.getIfAvailable() == null) return List.of();
        Set<String> startup = startupServices;
        if (startup == null) return List.of(FIRST_SYNC);
        Set<String> current = routedLastSync;
        return startup.stream()
                .filter(current::contains)
                .filter(id -> registry.contextByServiceName(id).isEmpty())
                .sorted()
                .toList();
    }

    @Override
    public void addListener(Runnable listener) {
        startupListeners.add(Objects.requireNonNull(listener, "listener"));
    }

    private void notifyStartupListeners() {
        for (Runnable listener : startupListeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                log.debug("Startup service listener failed", e);
            }
        }
    }

    /** What the last sync saw, by service id (for the actuator endpoint). */
    public Map<String, Seen> seen() {
        return lastSeen;
    }

    private Duration interval() {
        AutoRegisterConfig cfg = config();
        return cfg.getInterval() != null
                ? cfg.getInterval()
                : properties.getClient().getDiscoveryRefresh();
    }

    private AutoRegisterConfig config() {
        return properties.getDiscovery().getAutoRegister();
    }

    private void syncQuietly() {
        try {
            sync();
        } catch (RuntimeException e) {
            log.warn("Registry sync failed: {}", e.getMessage(), e);
        }
    }

    /** One pass over the registry. Public for tests and manual triggering. */
    public synchronized void sync() {
        DiscoveryClient client = discoveryClient.getIfAvailable();
        if (client == null) return;
        List<String> ids;
        try {
            ids = client.getServices();
        } catch (RuntimeException e) {
            // A registry outage must not look like every service leaving.
            log.warn("Could not list services from the registry; keeping current routes: {}", e.getMessage());
            return;
        }
        AutoRegisterConfig cfg = config();
        String prefix = cfg.getMetadataPrefix();
        Map<String, Seen> seen = new TreeMap<>();
        Set<String> present = new HashSet<>();
        Set<String> routedThisSync = new HashSet<>();
        boolean changed = false;

        for (String id : ids == null ? List.<String>of() : ids) {
            List<ServiceInstance> instances;
            try {
                instances = client.getInstances(id);
            } catch (RuntimeException e) {
                log.warn("Could not list instances of '{}': {}", id, e.getMessage());
                // Unknown, not gone: do not count it as missed.
                if (tracked.containsKey(id)) present.add(id);
                continue;
            }
            if (instances == null) instances = List.of();
            List<ServiceInstance> optedIn = instances.stream()
                    .filter(i -> isTrue(meta(i, DiscoveryMetadata.key(prefix, DiscoveryMetadata.EXPOSE))))
                    .toList();
            int n = instances.size();

            if (optedIn.isEmpty()) {
                seen.put(
                        id, new Seen(id, Outcome.NOT_OPTED_IN, "no instance has " + exposeKey(prefix) + "=true", n, 0));
                continue;
            }
            if (isExplicit(id)) {
                seen.put(id, new Seen(id, Outcome.EXPLICIT_CONFIG_WINS, "shiguchi.services defines it", n, 0));
                present.add(id);
                continue;
            }
            if (!matchesPatterns(id, cfg)) {
                seen.put(id, new Seen(id, Outcome.EXCLUDED_BY_PATTERN, "include/exclude patterns", n, 0));
                continue;
            }
            if (optedIn.size() < n && warnedMixed.add(id + "#partial")) {
                log.warn(
                        "Service '{}': {} of {} instances carry {}=true; routing it on that basis",
                        id,
                        optedIn.size(),
                        n,
                        exposeKey(prefix));
            }
            Kind kind = classify(optedIn, prefix);
            ServiceDefinition desired;
            if (kind == Kind.GRPC) {
                warnRestSide(id, optedIn, prefix);
                desired = grpcDefinition(id, optedIn, prefix);
            } else if (kind == Kind.REST) {
                RestPick pick =
                        pickRest(id, optedIn, prefix, properties.getDiscovery().isAllowForeignOpenapiHost());
                if (pick.definition == null) {
                    seen.put(id, new Seen(id, pick.outcome, pick.detail, n, 0));
                    continue;
                }
                desired = pick.definition;
            } else {
                seen.put(
                        id,
                        new Seen(
                                id,
                                Outcome.NO_GRPC_PORT,
                                "no grpc-port, openapi-url or openapi-path metadata, and no "
                                        + DiscoveryMetadata.key(prefix, DiscoveryMetadata.TYPE),
                                n,
                                0));
                continue;
            }

            present.add(id);
            routedThisSync.add(id);
            Tracked existing = tracked.get(id);
            boolean routed =
                    existing != null && registry.contextByServiceName(id).isPresent();
            if (routed && sameTarget(existing.definition(), desired)) {
                tracked.put(id, new Tracked(existing.definition(), 0));
                seen.put(
                        id,
                        new Seen(id, Outcome.REGISTERED, existing.definition().getPathPrefix(), n, 0));
                continue;
            }
            try {
                install(desired, existing == null ? null : existing.definition());
                tracked.put(id, new Tracked(desired, 0));
                seen.put(id, new Seen(id, Outcome.REGISTERED, desired.getPathPrefix(), n, 0));
                changed = true;
            } catch (Exception e) {
                log.warn("Auto-registering '{}' failed, will retry next sync: {}", id, e.getMessage());
                loadStatus.recordFailure(id, "discovery", e);
                seen.put(id, new Seen(id, Outcome.PROBE_FAILED, String.valueOf(e.getMessage()), n, 0));
            }
        }

        int grace = Math.max(1, cfg.getRemovalGraceSyncs());
        for (var it = tracked.entrySet().iterator(); it.hasNext(); ) {
            var entry = it.next();
            String id = entry.getKey();
            if (present.contains(id)) continue;
            int misses = entry.getValue().misses() + 1;
            if (misses >= grace) {
                unload(entry.getValue().definition());
                it.remove();
                seen.remove(id);
                changed = true;
                log.info("Service '{}' missing for {} syncs; routes removed", id, misses);
            } else {
                entry.setValue(new Tracked(entry.getValue().definition(), misses));
                seen.put(
                        id,
                        new Seen(
                                id,
                                Outcome.REGISTERED,
                                "no longer opted in or listed; removed after " + grace + " missed syncs",
                                0,
                                misses));
            }
        }
        lastSeen = seen;
        routedLastSync = Set.copyOf(routedThisSync);
        if (startupServices == null) startupServices = Set.copyOf(routedThisSync);
        if (changed)
            SchemaReloadListeners.notifyAll(reloadListeners.orderedStream().toList(), log);
        // After the reload: the schema has the services this sync installed.
        notifyStartupListeners();
    }

    /** Builds the new context first, so a failed rebuild leaves the old routes in place. */
    private void install(ServiceDefinition def, ServiceDefinition replaced) throws Exception {
        ServiceEndpointContext ctx;
        if (def.isRestDownstream()) {
            RestDownstreamRouteLoader rest = restLoader.getIfAvailable();
            if (rest == null) throw new IllegalStateException("REST routing is not available (no REST loader bean)");
            ctx = rest.buildContext(def);
        } else {
            ctx = routeLoader.buildContext(def);
        }
        if (replaced != null) unload(replaced);
        ContextChannels.register(registry, ctx, c -> scgRegistrar.ifPresent(r -> r.register(c)));
        holder.add(def);
        loadStatus.recordLoaded(def.getName());
        log.info(
                "Auto-registered '{}' ({}) from the registry at {} ({} routes)",
                def.getName(),
                def.getMode(),
                def.getPathPrefix(),
                ctx.getRoutes().size());
    }

    private static boolean sameTarget(ServiceDefinition a, ServiceDefinition b) {
        return a.getMode() == b.getMode()
                && Objects.equals(a.getPathPrefix(), b.getPathPrefix())
                && Objects.equals(a.getOpenapiUrl(), b.getOpenapiUrl())
                && Objects.equals(a.getBaseUrl(), b.getBaseUrl());
    }

    private void unload(ServiceDefinition def) {
        holder.remove(def.getName());
        registry.removeContext(def.getName()).ifPresent(ctx -> {
            scgRegistrar.ifPresent(r -> r.deregister(ctx));
            GrpcProxyHandlerRegistry proxy = proxyHandlers.getIfAvailable();
            if (proxy != null) proxy.invalidate(ctx);
            if (ctx.getChannel() != null) ctx.getChannel().shutdownNow();
        });
    }

    private ServiceDefinition grpcDefinition(String id, List<ServiceInstance> optedIn, String prefix) {
        ServiceDefinition def = new ServiceDefinition();
        def.setName(id);
        def.setDiscoveryName(id);
        def.setMode(GatewayMode.DYNAMIC);
        def.setPathPrefix(pathPrefix(id, optedIn, prefix));
        return def;
    }

    private static String pathPrefix(String id, List<ServiceInstance> optedIn, String prefix) {
        String custom = optedIn.stream()
                .map(i -> meta(i, DiscoveryMetadata.key(prefix, DiscoveryMetadata.PATH_PREFIX)))
                .filter(v -> v != null && !v.isBlank())
                .findFirst()
                .orElse(null);
        return normalizePrefix(custom != null ? custom : id);
    }

    private enum Kind {
        GRPC,
        REST,
        NONE
    }

    /** A REST document picked from the instances, or why none could be used. */
    private static final class RestPick {
        ServiceDefinition definition;
        Outcome outcome = Outcome.NO_GRPC_PORT;
        String detail = "no usable REST instance (host missing)";
    }

    private static String typeOf(ServiceInstance i, String prefix) {
        String t = meta(i, DiscoveryMetadata.key(prefix, DiscoveryMetadata.TYPE));
        return t == null || t.isBlank() ? null : t.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean notBlank(String v) {
        return v != null && !v.isBlank();
    }

    private static boolean hasOpenapiKey(ServiceInstance i) {
        return notBlank(meta(i, DiscoveryMetadata.OPENAPI_URL)) || notBlank(meta(i, DiscoveryMetadata.OPENAPI_PATH));
    }

    private static boolean isGrpcInstance(ServiceInstance i, String prefix) {
        String t = typeOf(i, prefix);
        return t != null ? "grpc".equals(t) : DiscoveryMetadata.grpcPortValue(i.getMetadata()) != null;
    }

    private static boolean isRestInstance(ServiceInstance i, String prefix) {
        String t = typeOf(i, prefix);
        return t != null
                ? "rest".equals(t)
                : DiscoveryMetadata.grpcPortValue(i.getMetadata()) == null && hasOpenapiKey(i);
    }

    /** gRPC wins when any opted-in instance is gRPC. */
    private static Kind classify(List<ServiceInstance> optedIn, String prefix) {
        if (optedIn.stream().anyMatch(i -> isGrpcInstance(i, prefix))) return Kind.GRPC;
        if (optedIn.stream().anyMatch(i -> isRestInstance(i, prefix))) return Kind.REST;
        return Kind.NONE;
    }

    private static String stripBrackets(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    /**
     * The first REST instance whose document location passes the host check. Requests are always
     * proxied to the instance ({@code base-url}), never to the host of a foreign document.
     */
    private RestPick pickRest(String id, List<ServiceInstance> optedIn, String prefix, boolean allowForeign) {
        RestPick pick = new RestPick();
        for (ServiceInstance i : optedIn) {
            if (!isRestInstance(i, prefix)) continue;
            String host = i.getHost();
            if (host == null || host.isBlank()) continue;
            String bare = stripBrackets(host);
            String shown = bare.contains(":") ? "[" + bare + "]" : bare;
            String base =
                    (i.isSecure() ? "https" : "http") + "://" + shown + (i.getPort() > 0 ? ":" + i.getPort() : "");
            String url;
            String given = meta(i, DiscoveryMetadata.OPENAPI_URL);
            if (notBlank(given)) {
                url = given.trim();
                try {
                    URI u = new URI(url);
                    String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
                    if (!(scheme.equals("http") || scheme.equals("https"))
                            || u.getHost() == null
                            || u.getUserInfo() != null) {
                        throw new URISyntaxException(url, "not an absolute http(s) URL without user info");
                    }
                    if (!allowForeign && !stripBrackets(u.getHost()).equalsIgnoreCase(bare)) {
                        if (warnedMixed.add(id + "#foreign#" + url)) {
                            log.warn(
                                    "Service '{}': openapi-url {} is not on the instance's own host '{}'; rejected."
                                            + " Set shiguchi.discovery.allow-foreign-openapi-host=true to allow it",
                                    id,
                                    url,
                                    host);
                        }
                        pick.outcome = Outcome.FOREIGN_OPENAPI_HOST;
                        pick.detail = "openapi-url host '" + u.getHost() + "' is not the instance host '" + host + "'";
                        continue;
                    }
                } catch (URISyntaxException e) {
                    if (warnedMixed.add(id + "#invalid#" + url)) {
                        log.warn("Service '{}': openapi-url '{}' rejected: {}", id, url, e.getReason());
                    }
                    pick.outcome = Outcome.INVALID_OPENAPI_URL;
                    pick.detail = "openapi-url is not an absolute http(s) URL without credentials";
                    continue;
                }
            } else {
                String path = meta(i, DiscoveryMetadata.OPENAPI_PATH);
                path = notBlank(path) ? path.trim() : DiscoveryMetadata.DEFAULT_OPENAPI_PATH;
                if (!path.startsWith("/") || path.startsWith("//")) {
                    if (warnedMixed.add(id + "#invalid#" + path)) {
                        log.warn("Service '{}': openapi-path '{}' rejected: it must start with a single '/'", id, path);
                    }
                    pick.outcome = Outcome.INVALID_OPENAPI_URL;
                    pick.detail = "openapi-path must start with a single '/'";
                    continue;
                }
                url = base + path;
                try {
                    new URI(url);
                } catch (URISyntaxException e) {
                    pick.outcome = Outcome.INVALID_OPENAPI_URL;
                    pick.detail = "openapi-path is not a valid path";
                    continue;
                }
            }
            ServiceDefinition def = new ServiceDefinition();
            def.setName(id);
            def.setMode(GatewayMode.REST_DOWNSTREAM);
            def.setOpenapiUrl(url);
            def.setBaseUrl(base);
            def.setPathPrefix(pathPrefix(id, optedIn, prefix));
            pick.definition = def;
            return pick;
        }
        return pick;
    }

    static String normalizePrefix(String raw) {
        String p = raw.trim();
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p.startsWith("/") ? p : "/" + p;
    }

    private void warnRestSide(String id, List<ServiceInstance> optedIn, String prefix) {
        List<String> ignored = new ArrayList<>();
        for (ServiceInstance i : optedIn) {
            String url = meta(i, DiscoveryMetadata.OPENAPI_URL);
            String path = meta(i, DiscoveryMetadata.OPENAPI_PATH);
            if (notBlank(url)) ignored.add("openapi-url=" + url);
            else if (notBlank(path)) ignored.add("openapi-path=" + path);
            else if ("rest".equals(typeOf(i, prefix))) ignored.add("type=rest on " + i.getHost());
        }
        if (!ignored.isEmpty() && warnedMixed.add(id + "#mixed")) {
            log.warn(
                    "Service '{}' publishes gRPC and REST metadata; gRPC wins, the REST side is ignored ({})",
                    id,
                    String.join(", ", ignored));
        }
    }

    private boolean isExplicit(String id) {
        for (ServiceDefinition s : properties.getServices()) {
            if (id.equals(s.getName()) || id.equals(s.getDiscoveryName())) return true;
        }
        return false;
    }

    static boolean matchesPatterns(String id, AutoRegisterConfig cfg) {
        for (String p : cfg.getExclude()) if (glob(p).matcher(id).matches()) return false;
        if (cfg.getInclude().isEmpty()) return true;
        for (String p : cfg.getInclude()) if (glob(p).matcher(id).matches()) return true;
        return false;
    }

    private static Pattern glob(String glob) {
        StringBuilder re = new StringBuilder();
        for (char c : glob.trim().toCharArray()) {
            switch (c) {
                case '*' -> re.append(".*");
                case '?' -> re.append('.');
                default -> re.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(re.toString(), Pattern.CASE_INSENSITIVE);
    }

    private static String exposeKey(String prefix) {
        return DiscoveryMetadata.key(prefix, DiscoveryMetadata.EXPOSE);
    }

    private static boolean isTrue(String v) {
        return v != null && "true".equals(v.trim().toLowerCase(Locale.ROOT));
    }

    private static String meta(ServiceInstance i, String key) {
        // Also the Consul spelling ("shiguchi_expose"): Consul rejects dots in meta keys.
        return DiscoveryMetadata.value(i.getMetadata(), key);
    }
}
