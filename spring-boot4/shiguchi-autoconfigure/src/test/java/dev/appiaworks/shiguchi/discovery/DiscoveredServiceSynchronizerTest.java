package dev.appiaworks.shiguchi.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.appiaworks.shiguchi.config.GatewayMode;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.discovery.DiscoveredServiceSynchronizer.Outcome;
import dev.appiaworks.shiguchi.gateway.ScgRouteRegistrar;
import dev.appiaworks.shiguchi.grpc.GrpcDescriptorCache;
import dev.appiaworks.shiguchi.grpc.GrpcProxyHandlerRegistry;
import dev.appiaworks.shiguchi.rest.MergeSpecResolver;
import dev.appiaworks.shiguchi.routing.DynamicRouteLoader;
import dev.appiaworks.shiguchi.routing.GrpcChannelFactory;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RestDownstreamRouteLoader;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.SchemaReloadListener;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.routing.ServiceLoadStatus;
import dev.appiaworks.shiguchi.serde.DynamicProtoSerde;
import dev.appiaworks.shiguchi.serde.DynamicSerializerFactory;
import dev.appiaworks.shiguchi.serde.StaticSerdeDetector;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor.MethodType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;

@DisplayName("DiscoveredServiceSynchronizer")
class DiscoveredServiceSynchronizerTest {

    /** Registry contents are mutable between syncs; getServices can be made to fail. */
    private static class StubDiscoveryClient implements DiscoveryClient {
        final Map<String, List<ServiceInstance>> services = new LinkedHashMap<>();
        boolean failListing;

        @Override
        public String description() {
            return "stub";
        }

        @Override
        public List<ServiceInstance> getInstances(String serviceId) {
            return services.getOrDefault(serviceId, List.of());
        }

        @Override
        public List<String> getServices() {
            if (failListing) throw new IllegalStateException("registry down");
            return new ArrayList<>(services.keySet());
        }

        void put(String id, Map<String, String> metadata) {
            services.put(id, List.of(new DefaultServiceInstance(id + "-1", id, "10.0.0.1", 8080, false, metadata)));
        }

        void putAt(String id, String host, int port, boolean secure, Map<String, String> metadata) {
            services.put(id, List.of(new DefaultServiceInstance(id + "-1", id, host, port, secure, metadata)));
        }
    }

    /** Builds a context per service instead of reading reflection from a backend. */
    private static class FakeLoader extends DynamicRouteLoader {
        final Set<String> failing = new HashSet<>();
        final AtomicInteger builds = new AtomicInteger();
        final List<ServiceDefinition> built = new ArrayList<>();

        FakeLoader(GatewayProperties props, GrpcRouteRegistry registry) {
            super(
                    props,
                    registry,
                    Optional.empty(),
                    new DynamicProtoSerde(new GrpcDescriptorCache()),
                    new StaticSerdeDetector(),
                    new DynamicSerializerFactory(),
                    mock(GrpcChannelFactory.class),
                    mock(MergeSpecResolver.class));
        }

        @Override
        public ServiceEndpointContext buildContext(ServiceDefinition def) throws Exception {
            builds.incrementAndGet();
            if (failing.contains(def.getName())) {
                throw new java.io.IOException("reflection not available on " + def.getName());
            }
            built.add(def);
            ServiceEndpointContext ctx = new ServiceEndpointContext(def, mock(ManagedChannel.class));
            ctx.addRoute(RouteDefinition.builder("demo." + def.getName(), "List", MethodType.UNARY, def.getTarget())
                    .httpBinding("GET", "/" + def.getName())
                    .build());
            ctx.setDescriptorHash(new byte[] {1});
            return ctx;
        }
    }

    private static class Fixture {
        final GatewayProperties props = new GatewayProperties();
        final GrpcRouteRegistry registry = new GrpcRouteRegistry();
        final StubDiscoveryClient client = new StubDiscoveryClient();
        final FakeLoader loader = new FakeLoader(props, registry);
        final ScgRouteRegistrar scg = mock(ScgRouteRegistrar.class);
        final ServiceLoadStatus status = new ServiceLoadStatus();
        final AutoRegisteredServices holder = new AutoRegisteredServices();
        final List<String> reloads = new CopyOnWriteArrayList<>();
        final RestDownstreamRouteLoader rest = mock(RestDownstreamRouteLoader.class);
        final List<ServiceDefinition> restBuilt = new ArrayList<>();
        final DiscoveredServiceSynchronizer sync;

        Fixture() {
            this(true);
        }

        Fixture(boolean withClient) {
            props.getDiscovery().getAutoRegister().setEnabled(true);
            DefaultListableBeanFactory bf = new DefaultListableBeanFactory();
            if (withClient) bf.registerSingleton("client", client);
            bf.registerSingleton("listener", (SchemaReloadListener) () -> reloads.add("reload"));
            bf.registerSingleton("rest", rest);
            try {
                when(rest.buildContext(any())).thenAnswer(inv -> {
                    ServiceDefinition def = inv.getArgument(0);
                    restBuilt.add(def);
                    ServiceEndpointContext ctx = new ServiceEndpointContext(def, null);
                    ctx.addRoute(
                            RouteDefinition.builder("rest." + def.getName(), "List", MethodType.UNARY, def.getTarget())
                                    .httpBinding("GET", "/" + def.getName())
                                    .build());
                    ctx.setDescriptorHash(new byte[] {2});
                    return ctx;
                });
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            ObjectProvider<RestDownstreamRouteLoader> rests = bf.getBeanProvider(RestDownstreamRouteLoader.class);
            ObjectProvider<DiscoveryClient> clients = bf.getBeanProvider(DiscoveryClient.class);
            ObjectProvider<SchemaReloadListener> listeners = bf.getBeanProvider(SchemaReloadListener.class);
            ObjectProvider<GrpcProxyHandlerRegistry> proxies = bf.getBeanProvider(GrpcProxyHandlerRegistry.class);
            sync = new DiscoveredServiceSynchronizer(
                    props, clients, loader, rests, registry, Optional.of(scg), status, holder, listeners, proxies);
        }

        Outcome outcome(String id) {
            return sync.seen().get(id).outcome();
        }
    }

    private static Map<String, String> optedIn() {
        return Map.of("shiguchi.expose", "true", "grpc-port", "9090");
    }

    @Test
    @DisplayName("GIVEN unmarked and expose=false services WHEN syncing THEN SHOULD ignore them and say why")
    void GIVEN_unmarked_services_WHEN_sync_SHOULD_ignore_them() {
        Fixture f = new Fixture();
        f.client.put("plain", Map.of("grpc-port", "9090"));
        f.client.put("off", Map.of("shiguchi.expose", "false", "grpc-port", "9090"));

        f.sync.sync();

        assertThat(f.registry.contextByServiceName("plain")).isEmpty();
        assertThat(f.registry.contextByServiceName("off")).isEmpty();
        assertThat(f.loader.builds.get()).isZero();
        assertThat(f.outcome("plain")).isEqualTo(Outcome.NOT_OPTED_IN);
        assertThat(f.outcome("off")).isEqualTo(Outcome.NOT_OPTED_IN);
    }

    @Test
    @DisplayName("GIVEN an opted-in grpc service WHEN syncing THEN SHOULD register a DYNAMIC definition under /<id>")
    void GIVEN_opted_in_grpc_service_WHEN_sync_SHOULD_register_it() {
        Fixture f = new Fixture();
        f.client.put("orders", optedIn());

        f.sync.sync();

        assertThat(f.registry.contextByServiceName("orders")).isPresent();
        ServiceDefinition def = f.holder.definitions().get(0);
        assertThat(def.getMode()).isEqualTo(GatewayMode.DYNAMIC);
        assertThat(def.getDiscoveryName()).isEqualTo("orders");
        assertThat(def.getPathPrefix()).isEqualTo("/orders");
        assertThat(f.props.getServices())
                .as("never leaks into shiguchi.services")
                .isEmpty();
        assertThat(f.outcome("orders")).isEqualTo(Outcome.REGISTERED);
        verify(f.scg).register(any());
        assertThat(f.reloads).hasSize(1);
    }

    @Test
    @DisplayName("GIVEN a path-prefix metadata WHEN syncing THEN SHOULD normalise and use it")
    void GIVEN_path_prefix_metadata_WHEN_sync_SHOULD_use_it() {
        Fixture f = new Fixture();
        f.client.put(
                "orders", Map.of("shiguchi.expose", "true", "grpc-port", "9090", "shiguchi.path-prefix", "api/o/"));

        f.sync.sync();

        assertThat(f.holder.definitions().get(0).getPathPrefix()).isEqualTo("/api/o");
    }

    @Test
    @DisplayName(
            "GIVEN an opted-in service with neither grpc-port nor openapi metadata WHEN syncing THEN SHOULD skip it")
    void GIVEN_no_grpc_port_WHEN_sync_SHOULD_skip() {
        Fixture f = new Fixture();
        f.client.put("web", Map.of("shiguchi.expose", "true"));

        f.sync.sync();

        assertThat(f.registry.contextByServiceName("web")).isEmpty();
        assertThat(f.outcome("web")).isEqualTo(Outcome.NO_GRPC_PORT);
    }

    @Test
    @DisplayName("GIVEN only one of two instances opted in WHEN syncing THEN SHOULD still register the service")
    void GIVEN_any_instance_opted_in_WHEN_sync_SHOULD_register() {
        Fixture f = new Fixture();
        f.client.services.put(
                "orders",
                List.of(
                        new DefaultServiceInstance("o1", "orders", "10.0.0.1", 8080, false, Map.of()),
                        new DefaultServiceInstance("o2", "orders", "10.0.0.2", 8080, false, optedIn())));

        f.sync.sync();

        assertThat(f.registry.contextByServiceName("orders")).isPresent();
    }

    @Test
    @DisplayName("GIVEN an explicit shiguchi.services entry WHEN syncing THEN SHOULD NOT auto-register that service")
    void GIVEN_explicit_config_WHEN_sync_SHOULD_win() {
        Fixture f = new Fixture();
        ServiceDefinition explicit = new ServiceDefinition();
        explicit.setName("billing-explicit");
        explicit.setDiscoveryName("billing");
        explicit.setMode(GatewayMode.DYNAMIC);
        f.props.setServices(List.of(explicit));
        f.client.put("billing", optedIn());

        f.sync.sync();

        assertThat(f.loader.builds.get()).isZero();
        assertThat(f.outcome("billing")).isEqualTo(Outcome.EXPLICIT_CONFIG_WINS);
    }

    @Test
    @DisplayName("GIVEN a matching include and exclude WHEN syncing THEN SHOULD let exclude win")
    void GIVEN_exclude_pattern_WHEN_sync_SHOULD_win_over_metadata() {
        Fixture f = new Fixture();
        f.props.getDiscovery().getAutoRegister().setInclude(List.of("team-*"));
        f.props.getDiscovery().getAutoRegister().setExclude(List.of("team-secret*"));
        f.client.put("team-a", optedIn());
        f.client.put("team-secret-x", optedIn());
        f.client.put("other", optedIn());

        f.sync.sync();

        assertThat(f.registry.contextByServiceName("team-a")).isPresent();
        assertThat(f.registry.contextByServiceName("team-secret-x")).isEmpty();
        assertThat(f.registry.contextByServiceName("other")).isEmpty();
        assertThat(f.outcome("team-secret-x")).isEqualTo(Outcome.EXCLUDED_BY_PATTERN);
        assertThat(f.outcome("other")).isEqualTo(Outcome.EXCLUDED_BY_PATTERN);
    }

    @Test
    @DisplayName(
            "GIVEN a service that left the registry WHEN 3 syncs pass THEN SHOULD remove its routes only on the 3rd")
    void GIVEN_service_gone_WHEN_three_syncs_SHOULD_remove() {
        Fixture f = new Fixture();
        f.client.put("orders", optedIn());
        f.sync.sync();
        f.client.services.clear();

        f.sync.sync();
        f.sync.sync();
        assertThat(f.registry.contextByServiceName("orders"))
                .as("grace: still routed")
                .isPresent();

        f.sync.sync();

        assertThat(f.registry.contextByServiceName("orders")).isEmpty();
        assertThat(f.holder.definitions()).isEmpty();
        verify(f.scg).deregister(any());
        assertThat(f.reloads).hasSize(2);
    }

    @Test
    @DisplayName(
            "GIVEN a service that flaps WHEN it reappears within the grace THEN SHOULD keep its routes and reset the count")
    void GIVEN_flapping_service_WHEN_reappears_SHOULD_keep_routes() {
        Fixture f = new Fixture();
        f.client.put("orders", optedIn());
        f.sync.sync();
        Map<String, String> meta = optedIn();

        for (int i = 0; i < 4; i++) {
            f.client.services.clear();
            f.sync.sync();
            f.sync.sync();
            f.client.put("orders", meta);
            f.sync.sync();
        }

        assertThat(f.registry.contextByServiceName("orders")).isPresent();
        assertThat(f.loader.builds.get()).as("loaded once, never rebuilt").isEqualTo(1);
        verify(f.scg, times(0)).deregister(any());
    }

    @Test
    @DisplayName("GIVEN the registry listing fails WHEN syncing THEN SHOULD keep every route and count no miss")
    void GIVEN_registry_outage_WHEN_sync_SHOULD_keep_routes() {
        Fixture f = new Fixture();
        f.client.put("orders", optedIn());
        f.sync.sync();
        f.client.failListing = true;

        for (int i = 0; i < 5; i++) f.sync.sync();

        assertThat(f.registry.contextByServiceName("orders")).isPresent();
    }

    @Test
    @DisplayName(
            "GIVEN a backend without reflection WHEN syncing THEN SHOULD record the failure, not throw, and retry next sync")
    void GIVEN_probe_failure_WHEN_sync_SHOULD_be_non_fatal_and_retried() {
        Fixture f = new Fixture();
        f.loader.failing.add("orders");
        f.client.put("orders", optedIn());

        f.sync.sync();

        assertThat(f.registry.contextByServiceName("orders")).isEmpty();
        assertThat(f.holder.definitions()).isEmpty();
        assertThat(f.outcome("orders")).isEqualTo(Outcome.PROBE_FAILED);
        assertThat(f.status.failure("orders")).isPresent();
        assertThat(f.status.failure("orders").get().phase()).isEqualTo("discovery");

        f.loader.failing.clear();
        f.sync.sync();

        assertThat(f.registry.contextByServiceName("orders")).isPresent();
        assertThat(f.status.failure("orders")).isEmpty();
        assertThat(f.loader.builds.get()).isEqualTo(2);
    }

    // ---- REST auto-registration

    private static Map<String, String> restMeta(String key, String value) {
        return Map.of("shiguchi.expose", "true", key, value);
    }

    @Test
    @DisplayName("GIVEN a REST service with openapi metadata but no expose=true WHEN syncing THEN SHOULD not route it")
    void GIVEN_rest_without_expose_WHEN_sync_SHOULD_not_route() {
        Fixture f = new Fixture();
        f.client.put("billing", Map.of("openapi-path", "/docs"));

        f.sync.sync();

        assertThat(f.outcome("billing")).isEqualTo(Outcome.NOT_OPTED_IN);
        assertThat(f.restBuilt).isEmpty();
        assertThat(f.registry.contextByServiceName("billing")).isEmpty();
    }

    @Test
    @DisplayName("GIVEN type=rest with no openapi keys WHEN syncing THEN SHOULD use /v3/api-docs on the instance")
    void GIVEN_type_rest_WHEN_sync_SHOULD_use_default_openapi_path() {
        Fixture f = new Fixture();
        f.client.put("billing", restMeta("shiguchi.type", "rest"));

        f.sync.sync();

        assertThat(f.outcome("billing")).isEqualTo(Outcome.REGISTERED);
        ServiceDefinition def = f.holder.definitions().get(0);
        assertThat(def.getMode()).isEqualTo(GatewayMode.REST_DOWNSTREAM);
        assertThat(def.getOpenapiUrl()).isEqualTo("http://10.0.0.1:8080/v3/api-docs");
        assertThat(def.getBaseUrl()).isEqualTo("http://10.0.0.1:8080");
        assertThat(def.getPathPrefix()).isEqualTo("/billing");
        assertThat(f.props.getServices()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN openapi-path on a secure instance WHEN syncing THEN SHOULD build an https document URL")
    void GIVEN_openapi_path_on_secure_instance_WHEN_sync_SHOULD_use_https() {
        Fixture f = new Fixture();
        f.client.putAt("billing", "billing.internal", 8443, true, restMeta("openapi-path", "/openapi.json"));

        f.sync.sync();

        ServiceDefinition def = f.holder.definitions().get(0);
        assertThat(def.getOpenapiUrl()).isEqualTo("https://billing.internal:8443/openapi.json");
        assertThat(def.getBaseUrl()).isEqualTo("https://billing.internal:8443");
    }

    @Test
    @DisplayName("GIVEN an openapi-url on the instance's own host WHEN syncing THEN SHOULD accept it")
    void GIVEN_own_host_openapi_url_WHEN_sync_SHOULD_accept() {
        Fixture f = new Fixture();
        f.client.put("billing", restMeta("openapi-url", "http://10.0.0.1:9000/spec.json"));

        f.sync.sync();

        assertThat(f.outcome("billing")).isEqualTo(Outcome.REGISTERED);
        ServiceDefinition def = f.holder.definitions().get(0);
        assertThat(def.getOpenapiUrl()).isEqualTo("http://10.0.0.1:9000/spec.json");
        assertThat(def.getBaseUrl()).isEqualTo("http://10.0.0.1:8080");
    }

    @Test
    @DisplayName("GIVEN an openapi-url on another host WHEN syncing THEN SHOULD reject it and fetch nothing")
    void GIVEN_foreign_openapi_url_WHEN_sync_SHOULD_reject() {
        Fixture f = new Fixture();
        f.client.put("billing", restMeta("openapi-url", "http://169.254.169.254/latest/meta-data"));

        f.sync.sync();

        assertThat(f.outcome("billing")).isEqualTo(Outcome.FOREIGN_OPENAPI_HOST);
        assertThat(f.restBuilt).isEmpty();
        assertThat(f.registry.contextByServiceName("billing")).isEmpty();
        assertThat(f.holder.definitions()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a foreign host that only looks like the instance WHEN syncing THEN SHOULD reject it")
    void GIVEN_lookalike_host_WHEN_sync_SHOULD_reject() {
        Fixture f = new Fixture();
        f.client.put("billing", restMeta("openapi-url", "http://10.0.0.1.evil.example/spec"));
        f.client.put("creds", restMeta("openapi-url", "http://10.0.0.1:8080@evil.example/spec"));

        f.sync.sync();

        assertThat(f.outcome("billing")).isEqualTo(Outcome.FOREIGN_OPENAPI_HOST);
        assertThat(f.outcome("creds")).isIn(Outcome.INVALID_OPENAPI_URL, Outcome.FOREIGN_OPENAPI_HOST);
        assertThat(f.restBuilt).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a non-http openapi-url or a path without a leading slash WHEN syncing THEN SHOULD reject it")
    void GIVEN_malformed_openapi_location_WHEN_sync_SHOULD_reject() {
        Fixture f = new Fixture();
        f.client.put("file", restMeta("openapi-url", "file:///etc/passwd"));
        f.client.put("slashes", restMeta("openapi-path", "//evil.example/spec"));

        f.sync.sync();

        assertThat(f.outcome("file")).isEqualTo(Outcome.INVALID_OPENAPI_URL);
        assertThat(f.outcome("slashes")).isEqualTo(Outcome.INVALID_OPENAPI_URL);
        assertThat(f.restBuilt).isEmpty();
    }

    @Test
    @DisplayName(
            "GIVEN allow-foreign-openapi-host WHEN a foreign openapi-url is listed THEN SHOULD fetch it but still proxy to the instance")
    void GIVEN_foreign_allowed_WHEN_sync_SHOULD_register_with_instance_base_url() {
        Fixture f = new Fixture();
        f.props.getDiscovery().setAllowForeignOpenapiHost(true);
        f.client.put("billing", restMeta("openapi-url", "https://specs.example.com/billing.json"));

        f.sync.sync();

        assertThat(f.outcome("billing")).isEqualTo(Outcome.REGISTERED);
        ServiceDefinition def = f.holder.definitions().get(0);
        assertThat(def.getOpenapiUrl()).isEqualTo("https://specs.example.com/billing.json");
        assertThat(def.getBaseUrl()).isEqualTo("http://10.0.0.1:8080");
    }

    @Test
    @DisplayName(
            "GIVEN gRPC and REST metadata on one service WHEN syncing THEN SHOULD route gRPC and ignore the REST side")
    void GIVEN_grpc_and_rest_metadata_WHEN_sync_SHOULD_grpc_win() {
        Fixture f = new Fixture();
        f.client.put("mixed", Map.of("shiguchi.expose", "true", "grpc-port", "9090", "openapi-path", "/docs"));

        f.sync.sync();

        assertThat(f.outcome("mixed")).isEqualTo(Outcome.REGISTERED);
        assertThat(f.holder.definitions().get(0).getMode()).isEqualTo(GatewayMode.DYNAMIC);
        assertThat(f.loader.built).hasSize(1);
        assertThat(f.restBuilt).isEmpty();
    }

    @Test
    @DisplayName(
            "GIVEN explicit shiguchi.services config for a REST service WHEN registry lists it THEN SHOULD leave the config alone")
    void GIVEN_explicit_config_for_rest_service_WHEN_sync_SHOULD_win() {
        Fixture f = new Fixture();
        ServiceDefinition explicit = new ServiceDefinition();
        explicit.setName("billing");
        explicit.setMode(GatewayMode.REST_DOWNSTREAM);
        f.props.getServices().add(explicit);
        f.client.put("billing", restMeta("openapi-path", "/docs"));

        f.sync.sync();

        assertThat(f.outcome("billing")).isEqualTo(Outcome.EXPLICIT_CONFIG_WINS);
        assertThat(f.restBuilt).isEmpty();
        assertThat(f.holder.definitions()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN metadata carrying auth or mode keys WHEN syncing THEN SHOULD ignore them")
    void GIVEN_override_metadata_WHEN_sync_SHOULD_ignore_it() {
        Fixture f = new Fixture();
        f.client.put(
                "billing",
                Map.of(
                        "shiguchi.expose", "true",
                        "openapi-path", "/docs",
                        "shiguchi.mode", "DYNAMIC",
                        "shiguchi.auth", "NONE",
                        "shiguchi.base-url", "http://evil.example"));

        f.sync.sync();

        ServiceDefinition def = f.holder.definitions().get(0);
        assertThat(def.getMode()).isEqualTo(GatewayMode.REST_DOWNSTREAM);
        assertThat(def.getBaseUrl()).isEqualTo("http://10.0.0.1:8080");
    }

    @Test
    @DisplayName("GIVEN a REST service gone from the registry WHEN 3 syncs pass THEN SHOULD remove it")
    void GIVEN_rest_service_gone_WHEN_three_syncs_SHOULD_remove() {
        Fixture f = new Fixture();
        f.client.put("billing", restMeta("openapi-path", "/docs"));
        f.sync.sync();
        assertThat(f.registry.contextByServiceName("billing")).isPresent();

        f.client.services.clear();
        f.sync.sync();
        f.sync.sync();
        assertThat(f.registry.contextByServiceName("billing")).isPresent();
        f.sync.sync();

        assertThat(f.registry.contextByServiceName("billing")).isEmpty();
        assertThat(f.holder.definitions()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a REST service whose instance moved WHEN syncing THEN SHOULD reload from the new document URL")
    void GIVEN_rest_instance_moved_WHEN_sync_SHOULD_reload() {
        Fixture f = new Fixture();
        f.client.putAt("billing", "10.0.0.1", 8080, false, restMeta("openapi-path", "/docs"));
        f.sync.sync();

        f.client.putAt("billing", "10.0.0.2", 8081, false, restMeta("openapi-path", "/docs"));
        f.sync.sync();

        assertThat(f.restBuilt).hasSize(2);
        assertThat(f.holder.definitions()).hasSize(1);
        assertThat(f.holder.definitions().get(0).getOpenapiUrl()).isEqualTo("http://10.0.0.2:8081/docs");
        assertThat(f.registry.contextByServiceName("billing")).isPresent();
    }

    // ---- startup services (GraphQlSchemaReadiness)

    @Test
    @DisplayName("GIVEN no sync yet WHEN asking what is pending SHOULD name the first registry sync")
    void GIVEN_no_sync_yet_WHEN_pending_SHOULD_name_first_sync() {
        Fixture f = new Fixture();

        assertThat(f.sync.pending()).containsExactly(DiscoveredServiceSynchronizer.FIRST_SYNC);
    }

    @Test
    @DisplayName("GIVEN no DiscoveryClient WHEN asking what is pending SHOULD wait for nothing")
    void GIVEN_no_discovery_client_WHEN_pending_SHOULD_be_empty() {
        Fixture f = new Fixture(false);

        assertThat(f.sync.pending()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a first sync that routes nothing WHEN it ends SHOULD wait for nothing and tell listeners")
    void GIVEN_empty_first_sync_WHEN_it_ends_SHOULD_settle_and_notify() {
        Fixture f = new Fixture();
        AtomicInteger calls = new AtomicInteger();
        f.sync.addListener(calls::incrementAndGet);
        f.client.put("plain", Map.of("grpc-port", "9090"));

        f.sync.sync();

        assertThat(f.sync.pending()).isEmpty();
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    @DisplayName(
            "GIVEN a startup service that fails to load WHEN asking what is pending SHOULD name it until a later sync loads it")
    void GIVEN_failed_startup_service_WHEN_pending_SHOULD_name_it_until_loaded() {
        Fixture f = new Fixture();
        f.loader.failing.add("orders");
        f.client.put("orders", optedIn());
        f.client.put("billing", optedIn());

        f.sync.sync();

        assertThat(f.sync.pending()).containsExactly("orders");

        f.loader.failing.clear();
        f.sync.sync();

        assertThat(f.sync.pending()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a startup service the registry drops WHEN syncing SHOULD stop waiting for it")
    void GIVEN_startup_service_dropped_WHEN_sync_SHOULD_stop_waiting() {
        Fixture f = new Fixture();
        f.loader.failing.add("orders");
        f.client.put("orders", optedIn());
        f.sync.sync();

        f.client.services.remove("orders");
        f.sync.sync();

        assertThat(f.sync.pending()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN a service first listed after the first sync WHEN asking what is pending SHOULD not wait for it")
    void GIVEN_late_service_WHEN_pending_SHOULD_not_wait_for_it() {
        Fixture f = new Fixture();
        f.sync.sync();
        f.loader.failing.add("late");
        f.client.put("late", optedIn());

        f.sync.sync();

        assertThat(f.sync.pending()).isEmpty();
    }

    @Test
    @DisplayName("GIVEN the first registry listing fails WHEN asking what is pending SHOULD still name the first sync")
    void GIVEN_failed_first_listing_WHEN_pending_SHOULD_keep_first_sync() {
        Fixture f = new Fixture();
        f.client.failListing = true;

        f.sync.sync();

        assertThat(f.sync.pending()).containsExactly(DiscoveredServiceSynchronizer.FIRST_SYNC);

        f.client.failListing = false;
        f.sync.sync();

        assertThat(f.sync.pending()).isEmpty();
    }
}
