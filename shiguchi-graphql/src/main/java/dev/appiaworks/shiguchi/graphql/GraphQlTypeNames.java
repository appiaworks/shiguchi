package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.MethodDescriptor;
import dev.appiaworks.protobuf.extras.serde.ProtoJsonMapping;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.reflection.GraphQlOptionReader;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The one place a proto message or enum gets its GraphQL type name.
 *
 * <p>In order: an explicit {@code (shiguchi.type).name} / {@code (shiguchi.enum_type).name}, used
 * as written; else the {@code graphql-type-prefix} of the service that reaches the type, plus the
 * proto simple name; else the simple name. Well-known types (google.protobuf, google.api, types
 * mapped to a scalar) always keep their simple name, which is never emitted as a type of its own.
 *
 * <p>When services with different prefixes reach the same type, the first service in
 * {@code shiguchi.services} declaration order wins (then services not declared there, by name), and
 * the disagreement is logged once.
 *
 * <p>Configuration keyed by a type name (YAML relationships, batch keys, field overrides, data
 * loader pins) may use either the GraphQL name or the proto full name: {@link #matches} and
 * {@link #lookup} accept both.
 */
final class GraphQlTypeNames {

    private static final Logger log = LoggerFactory.getLogger(GraphQlTypeNames.class);

    private static final Pattern GRAPHQL_NAME = Pattern.compile("[_A-Za-z][_0-9A-Za-z]*");

    /** No prefixes: every type is named by its explicit name or its simple name. */
    static final GraphQlTypeNames IDENTITY = new GraphQlTypeNames(Map.of(), GraphQlOptionReader.of(null), false);

    /** Names where each proto full name in {@code prefixed} goes by its GraphQL name there; for tests. */
    static GraphQlTypeNames ofPrefixed(Map<String, String> prefixed) {
        return new GraphQlTypeNames(Map.copyOf(prefixed), GraphQlOptionReader.of(null), true);
    }

    /** Proto full name → prefixed GraphQL name, for types a prefixed service reaches. */
    private final Map<String, String> prefixed;
    /** Proto full name → GraphQL name of every type named so far; read by {@link #canonical}. */
    private final Map<String, String> byFullName = new java.util.concurrent.ConcurrentHashMap<>();

    private final GraphQlOptionReader options;
    /** False for the shared {@link #IDENTITY}, which must not remember types across registries. */
    private final boolean remembers;

    private GraphQlTypeNames(Map<String, String> prefixed, GraphQlOptionReader options, boolean remembers) {
        this.prefixed = prefixed;
        this.options = options;
        this.remembers = remembers;
    }

    /** The GraphQL name of a message's object type. */
    String of(Descriptor descriptor) {
        String name;
        if (isWellKnown(descriptor)) {
            name = descriptor.getName();
        } else {
            String explicit = options.typeRule(descriptor).getName();
            name = !explicit.isEmpty()
                    ? validated(explicit, descriptor.getFullName(), "(shiguchi.type).name")
                    : prefixed.getOrDefault(descriptor.getFullName(), descriptor.getName());
        }
        if (remembers) byFullName.putIfAbsent(descriptor.getFullName(), name);
        return name;
    }

    /** The GraphQL name of a message's input type: its object type name plus {@code Input}. */
    String inputOf(Descriptor descriptor) {
        return of(descriptor) + "Input";
    }

    /** The GraphQL name of an enum. */
    String of(EnumDescriptor descriptor) {
        String name;
        if (isWellKnownPackage(descriptor.getFile().getPackage())) {
            name = descriptor.getName();
        } else {
            String explicit = options.enumTypeRule(descriptor).getName();
            name = !explicit.isEmpty()
                    ? validated(explicit, descriptor.getFullName(), "(shiguchi.enum_type).name")
                    : prefixed.getOrDefault(descriptor.getFullName(), descriptor.getName());
        }
        if (remembers) byFullName.putIfAbsent(descriptor.getFullName(), name);
        return name;
    }

    /**
     * A type name from configuration or an annotation (a relationship's target, a {@code loader_for},
     * a {@code parent_type}) as a GraphQL type name. A proto full name (a leading dot allowed)
     * becomes the GraphQL name of that type. A name that is already some type's GraphQL name is kept.
     * Otherwise a simple proto name that exactly one known type carries becomes that type's GraphQL
     * name, so an annotation written before a prefix or rename still finds its type. Anything else
     * is returned as is.
     */
    String canonical(String configured) {
        if (configured == null || configured.isEmpty()) return configured;
        String key = configured.startsWith(".") ? configured.substring(1) : configured;
        String name = byFullName.get(key);
        if (name == null) name = prefixed.get(key);
        if (name != null) return name;
        if (byFullName.containsValue(configured) || prefixed.containsValue(configured)) return configured;
        String unique = null;
        for (Map.Entry<String, String> e : byFullName.entrySet()) {
            String full = e.getKey();
            if (!full.substring(full.lastIndexOf('.') + 1).equals(configured)) continue;
            if (unique != null && !unique.equals(e.getValue())) return configured; // ambiguous
            unique = e.getValue();
        }
        return unique != null ? unique : configured;
    }

    /**
     * The proto full name of the message or enum named {@code graphQlName} so far, or null when no
     * known type has that GraphQL name (or several do).
     */
    String fullNameOf(String graphQlName) {
        if (graphQlName == null) return null;
        String found = null;
        for (Map<String, String> names : List.of(prefixed, byFullName)) {
            for (Map.Entry<String, String> e : names.entrySet()) {
                if (!e.getValue().equals(graphQlName)) continue;
                if (found != null && !found.equals(e.getKey())) return null; // ambiguous
                found = e.getKey();
            }
        }
        return found;
    }

    /** Whether a configured type name names {@code descriptor}, by GraphQL name or proto full name. */
    boolean matches(String configured, Descriptor descriptor) {
        if (configured == null) return false;
        String key = configured.startsWith(".") ? configured.substring(1) : configured;
        return key.equals(of(descriptor)) || key.equals(descriptor.getFullName());
    }

    /**
     * The entry of a map keyed by type name for {@code descriptor}: under its GraphQL name, else
     * under its proto full name.
     */
    <V> V lookup(Map<String, V> byTypeName, Descriptor descriptor) {
        if (byTypeName == null || byTypeName.isEmpty()) return null;
        V value = byTypeName.get(of(descriptor));
        if (value == null) value = byTypeName.get(descriptor.getFullName());
        return value;
    }

    /** Whether a message is emitted as a scalar rather than a type of its own. */
    static boolean isWellKnown(Descriptor descriptor) {
        return isWellKnownPackage(descriptor.getFile().getPackage()) || ProtoJsonMapping.isMapped(descriptor);
    }

    private static boolean isWellKnownPackage(String pkg) {
        return pkg.startsWith("google.protobuf") || pkg.startsWith("google.api");
    }

    /** Whether {@code name} is a legal GraphQL type name of the user's own (not {@code __}-reserved). */
    static boolean isValidName(String name) {
        return name != null && GRAPHQL_NAME.matcher(name).matches() && !name.startsWith("__");
    }

    private static String validated(String name, String fullName, String option) {
        if (!isValidName(name)) {
            throw new IllegalArgumentException(option + " of " + fullName + " is not a valid GraphQL type name: '"
                    + name + "' (letters, digits and underscores, not starting with a digit or '__')");
        }
        return name;
    }

    // -------------------------------------------------------------------------
    // Computing the names for a registry
    // -------------------------------------------------------------------------

    /**
     * The names for the services in {@code registry}: walks every GraphQL route's input and output
     * types (transitively) and gives each the prefix of the first service, in the order above, that
     * reaches it. REST_DOWNSTREAM services are skipped: their synthetic descriptors already carry
     * the prefix. {@code warned} dedupes the disagreement WARN across rebuilds.
     */
    static GraphQlTypeNames compute(
            GrpcRouteRegistry registry, GatewayProperties properties, GraphQlOptionReader options, Set<String> warned) {
        if (registry == null) return new GraphQlTypeNames(Map.of(), options, true);
        Map<String, String> prefixed = new HashMap<>();
        Map<String, String> owner = new HashMap<>();
        boolean anyPrefix = false;
        Set<Object> all = new LinkedHashSet<>();
        for (ServiceEndpointContext ctx : ordered(registry, properties)) {
            ServiceDefinition svc = ctx.getConfig();
            String prefix =
                    ctx.isRestDownstream() || svc.getGraphqlTypePrefix() == null ? "" : svc.getGraphqlTypePrefix();
            if (!prefix.isEmpty()) {
                anyPrefix = true;
                if (!isValidName(prefix + "A")) {
                    throw new IllegalArgumentException("graphql-type-prefix of service '" + svc.getName()
                            + "' is not a valid start of a GraphQL type name: '" + prefix + "'");
                }
            }
            Set<String> seen = new HashSet<>();
            Set<Object> types = reachable(ctx, seen);
            all.addAll(types);
            for (Object type : types) {
                String fullName;
                String simple;
                boolean explicit;
                if (type instanceof Descriptor d) {
                    fullName = d.getFullName();
                    simple = d.getName();
                    explicit = !options.typeRule(d).getName().isEmpty();
                } else {
                    EnumDescriptor e = (EnumDescriptor) type;
                    fullName = e.getFullName();
                    simple = e.getName();
                    explicit = !options.enumTypeRule(e).getName().isEmpty();
                }
                if (explicit) continue; // an explicit name wins, with no prefix
                String name = prefix + simple;
                String previous = prefixed.putIfAbsent(fullName, name);
                if (previous == null) {
                    owner.put(fullName, svc.getName());
                } else if (!previous.equals(name) && warned.add(fullName + "#prefix#" + svc.getName())) {
                    log.warn(
                            "GraphQL type prefix conflict: {} is reached by service '{}' (named {}) and service"
                                    + " '{}' (would be {}); keeping {} (the first service in shiguchi.services"
                                    + " order wins). Set (shiguchi.type).name to choose explicitly",
                            fullName,
                            owner.get(fullName),
                            previous,
                            svc.getName(),
                            name,
                            previous);
                }
            }
        }
        if (!anyPrefix) prefixed.clear();
        // Unprefixed entries equal the simple name: dropping them keeps the map small.
        Map<String, String> onlyPrefixed = new HashMap<>();
        prefixed.forEach((full, name) -> {
            String simple = full.substring(full.lastIndexOf('.') + 1);
            if (!name.equals(simple)) onlyPrefixed.put(full, name);
        });
        GraphQlTypeNames names = new GraphQlTypeNames(Map.copyOf(onlyPrefixed), options, true);
        // Name every reachable type now: validates explicit names early and lets canonical() map
        // full and simple names before the schema walk reaches them.
        for (Object type : all) {
            if (type instanceof Descriptor d) names.of(d);
            else names.of((EnumDescriptor) type);
        }
        return names;
    }

    /** Contexts in {@code shiguchi.services} declaration order, then the rest by service name. */
    private static List<ServiceEndpointContext> ordered(GrpcRouteRegistry registry, GatewayProperties properties) {
        List<ServiceEndpointContext> stable = registry.contextsInStableOrder();
        List<ServiceEndpointContext> out = new ArrayList<>(stable.size());
        if (properties != null && properties.getServices() != null) {
            for (ServiceDefinition declared : properties.getServices()) {
                for (ServiceEndpointContext ctx : stable) {
                    if (!out.contains(ctx)
                            && declared.getName() != null
                            && declared.getName().equals(ctx.getConfig().getName())) {
                        out.add(ctx);
                    }
                }
            }
        }
        for (ServiceEndpointContext ctx : stable) if (!out.contains(ctx)) out.add(ctx);
        return out;
    }

    /** Messages and enums reachable from the context's GraphQL routes, well-known types left out. */
    private static Set<Object> reachable(ServiceEndpointContext ctx, Set<String> seen) {
        Set<Object> out = new LinkedHashSet<>();
        for (RouteDefinition route : ctx.getRoutes()) {
            if (route.getGraphQlName() == null || route.getGraphQlName().isEmpty()) continue;
            Optional<MethodDescriptor> md = ctx.lookupMethod(route.getFullServiceName(), route.getMethodName());
            if (md.isEmpty()) continue;
            walk(md.get().getInputType(), seen, out);
            walk(md.get().getOutputType(), seen, out);
        }
        return out;
    }

    private static void walk(Descriptor descriptor, Set<String> seen, Set<Object> out) {
        if (isWellKnown(descriptor) || !seen.add(descriptor.getFullName())) return;
        out.add(descriptor);
        for (FieldDescriptor field : descriptor.getFields()) {
            if (field.getType() == FieldDescriptor.Type.MESSAGE) {
                walk(field.getMessageType(), seen, out);
            } else if (field.getType() == FieldDescriptor.Type.ENUM) {
                EnumDescriptor e = field.getEnumType();
                if (!isWellKnownPackage(e.getFile().getPackage()) && seen.add(e.getFullName())) out.add(e);
            }
        }
    }
}
