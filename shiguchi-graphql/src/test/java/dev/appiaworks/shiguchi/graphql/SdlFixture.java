package dev.appiaworks.shiguchi.graphql;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldOptions;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MethodDescriptorProto;
import com.google.protobuf.DescriptorProtos.ServiceDescriptorProto;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.Descriptors.MethodDescriptor;
import com.google.protobuf.Descriptors.ServiceDescriptor;
import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.proto.FieldRule;
import dev.appiaworks.shiguchi.proto.GraphQlProto;
import dev.appiaworks.shiguchi.routing.GrpcRouteRegistry;
import dev.appiaworks.shiguchi.routing.RouteDefinition;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds a real {@link GrpcRouteRegistry} from programmatic descriptors, so a test runs the whole
 * SDL path ({@code GraphQlSchemaBuilder.build()}) rather than one emit method.
 */
final class SdlFixture {

    private SdlFixture() {}

    /** A GraphQL route on a method of the file's only service: QUERY unless {@code mutation}. */
    record Route(String method, String graphQlName, RouteDefinition.GraphQlOperationType type) {
        static Route query(String method, String name) {
            return new Route(method, name, RouteDefinition.GraphQlOperationType.QUERY);
        }

        static Route mutation(String method, String name) {
            return new Route(method, name, RouteDefinition.GraphQlOperationType.MUTATION);
        }
    }

    /** Registers one context per service of {@code file}, with the routes given, under {@code definition}. */
    static void register(
            GrpcRouteRegistry registry, ServiceDefinition definition, FileDescriptor file, List<Route> routes) {
        ServiceEndpointContext ctx = new ServiceEndpointContext(definition, null);
        Map<String, FileDescriptor> files = new HashMap<>();
        files.put(file.getName(), file);
        for (FileDescriptor dep : file.getDependencies()) files.put(dep.getName(), dep);
        ctx.setFileDescriptors(files);
        Map<String, ServiceDescriptor> services = new HashMap<>();
        Map<String, MethodDescriptor> methods = new HashMap<>();
        for (ServiceDescriptor service : file.getServices()) {
            services.put(service.getFullName(), service);
            for (MethodDescriptor method : service.getMethods()) {
                methods.put(service.getFullName() + "/" + method.getName(), method);
            }
        }
        ctx.setServiceByFqn(services);
        ctx.setMethodByKey(methods);
        ServiceDescriptor service = file.getServices().get(0);
        for (Route route : routes) {
            ctx.addRoute(RouteDefinition.builder(
                            service.getFullName(),
                            route.method(),
                            io.grpc.MethodDescriptor.MethodType.UNARY,
                            "localhost:0")
                    .graphQl(route.graphQlName(), route.type())
                    .build());
        }
        registry.registerContext(ctx);
    }

    static ServiceDefinition service(String name) {
        ServiceDefinition definition = new ServiceDefinition();
        definition.setName(name);
        return definition;
    }

    static GraphQlSchemaBuilder builder(GrpcRouteRegistry registry, GatewayProperties properties) {
        GraphQlSchemaBuilder builder = new GraphQlSchemaBuilder(
                registry, new RelayConnectionTransformer(), new GraphQlPaginationArgInjector(), properties);
        builder.build();
        return builder;
    }

    // ------------------------------------------------------------------ descriptor helpers

    static FieldDescriptorProto.Builder field(String name, int number, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder()
                .setName(name)
                .setNumber(number)
                .setType(type)
                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL);
    }

    static FieldDescriptorProto.Builder string(String name, int number) {
        return field(name, number, FieldDescriptorProto.Type.TYPE_STRING);
    }

    static FieldDescriptorProto.Builder message(String name, int number, String typeName) {
        return field(name, number, FieldDescriptorProto.Type.TYPE_MESSAGE).setTypeName(typeName);
    }

    static FieldDescriptorProto.Builder enumField(String name, int number, String typeName) {
        return field(name, number, FieldDescriptorProto.Type.TYPE_ENUM).setTypeName(typeName);
    }

    static FieldDescriptorProto.Builder repeated(FieldDescriptorProto.Builder field) {
        return field.setLabel(FieldDescriptorProto.Label.LABEL_REPEATED);
    }

    static FieldDescriptorProto.Builder withRule(FieldDescriptorProto.Builder field, FieldRule rule) {
        return field.setOptions(
                FieldOptions.newBuilder().setExtension(GraphQlProto.field, rule).build());
    }

    static EnumDescriptorProto.Builder enumType(String name, String... values) {
        EnumDescriptorProto.Builder e = EnumDescriptorProto.newBuilder().setName(name);
        for (int i = 0; i < values.length; i++) {
            e.addValue(EnumValueDescriptorProto.newBuilder().setName(values[i]).setNumber(i));
        }
        return e;
    }

    static MethodDescriptorProto.Builder method(String name, String input, String output) {
        return MethodDescriptorProto.newBuilder()
                .setName(name)
                .setInputType(input)
                .setOutputType(output);
    }

    static ServiceDescriptorProto.Builder serviceProto(String name, MethodDescriptorProto.Builder... methods) {
        ServiceDescriptorProto.Builder s = ServiceDescriptorProto.newBuilder().setName(name);
        for (MethodDescriptorProto.Builder m : methods) s.addMethod(m);
        return s;
    }

    static DescriptorProto.Builder messageType(String name, FieldDescriptorProto.Builder... fields) {
        DescriptorProto.Builder d = DescriptorProto.newBuilder().setName(name);
        for (FieldDescriptorProto.Builder f : fields) d.addField(f);
        return d;
    }

    static FileDescriptor build(FileDescriptorProto proto, FileDescriptor... deps) {
        try {
            return FileDescriptor.buildFrom(proto, deps);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
