package dev.appiaworks.shiguchi.graphql.push;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.DescriptorValidationException;
import com.google.protobuf.Descriptors.FileDescriptor;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.cursus.MemoryPushBroker;
import dev.appiaworks.shiguchi.cursus.MemoryPushStore;
import dev.appiaworks.shiguchi.cursus.PushConnections;
import dev.appiaworks.shiguchi.cursus.PushMetrics;
import dev.appiaworks.shiguchi.cursus.PushProperties;
import dev.appiaworks.shiguchi.cursus.PushPublisher;
import dev.appiaworks.shiguchi.cursus.PushShutdown;
import dev.appiaworks.shiguchi.cursus.PushSubscriptions;
import dev.appiaworks.shiguchi.cursus.Qos;
import dev.appiaworks.shiguchi.cursus.Topic;
import dev.appiaworks.shiguchi.cursus.TopicAuthorizer;
import dev.appiaworks.shiguchi.grpc.GrpcDescriptorCache;
import dev.appiaworks.shiguchi.routing.ServiceEndpointContext;
import dev.appiaworks.shiguchi.serde.DynamicProtoSerde;
import dev.appiaworks.shiguchi.serde.SerdeSelector;
import dev.appiaworks.shiguchi.serde.StaticSerdeDetector;
import graphql.schema.DataFetchingEnvironment;
import graphql.schema.DataFetchingEnvironmentImpl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

/**
 * One published event reaching every GraphQL subscription of a topic, in process: the real fetcher
 * over the memory engine. The envelopes are counted, not executed by graphql-java, so the cost that
 * differs between runs is turning the event into the envelope. {@code typed} chooses a namespace
 * with a message type (JSON parsed into the message, then serialized to a map) over one without.
 */
@BenchmarkMode(Mode.AverageTime)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 3)
@Fork(1)
@State(Scope.Benchmark)
public class PushGraphQlFanoutBenchmark {

    @Param({"false", "true"})
    public boolean typed;

    @Param({"1", "100", "1000"})
    public int subscribers;

    @Param({"1024", "4096"})
    public int payloadBytes;

    private static final Topic TOPIC = Topic.parse("orders:1");

    private final LongAdder delivered = new LongAdder();
    private final List<Disposable> subscriptions = new ArrayList<>();
    private PushPublisher publisher;
    private byte[] payload;
    private long expected;

    @Setup(Level.Trial)
    public void setup() throws DescriptorValidationException {
        PushProperties properties = new PushProperties();
        PushProperties.Namespace ns = new PushProperties.Namespace();
        ns.setQos(Qos.AT_LEAST_ONCE);
        properties.getNamespaces().put("orders", ns);
        properties.getConnection().setKeepalive(Duration.ZERO);
        properties.getConnection().setMaxLifetime(Duration.ZERO);
        MemoryPushBroker broker = new MemoryPushBroker();
        MemoryPushStore store = new MemoryPushStore();
        PushMetrics metrics = new PushMetrics(new SimpleMeterRegistry());
        publisher = new PushPublisher(properties, store, broker, metrics);
        payload = ("{\"note\":\"" + "x".repeat(payloadBytes - 11) + "\"}").getBytes(StandardCharsets.UTF_8);

        PushSubscriptions open = new PushSubscriptions(
                properties,
                broker,
                store,
                new PushShutdown(),
                new TopicAuthorizer(null),
                new PushConnections(),
                metrics);
        PushGraphQlContributor.Field field = new PushGraphQlContributor.Field(
                "orders",
                null,
                "ordersEvents",
                "OrdersEventsEnvelope",
                typed ? noteType() : null,
                typed ? new ServiceEndpointContext(new ServiceDefinition(), null) : null);
        PushGraphQlDataFetcher fetcher = new PushGraphQlDataFetcher(
                field,
                open,
                new SerdeSelector(new StaticSerdeDetector(), new DynamicProtoSerde(new GrpcDescriptorCache())));
        DataFetchingEnvironment env = DataFetchingEnvironmentImpl.newDataFetchingEnvironment()
                .arguments(Map.of("topic", "1"))
                .build();
        for (int i = 0; i < subscribers; i++) {
            @SuppressWarnings("unchecked")
            Flux<Object> envelopes = (Flux<Object>) fetcher.get(env);
            subscriptions.add(envelopes.subscribe(envelope -> delivered.increment()));
        }
        expected = delivered.sum();
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        subscriptions.forEach(Disposable::dispose);
        subscriptions.clear();
    }

    @Benchmark
    public void publishToAll() {
        publisher.publish(TOPIC, payload, Map.of(), null).block();
        expected += subscribers;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (delivered.sum() < expected) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("delivered " + delivered.sum() + " envelopes, expected " + expected);
            }
            Thread.onSpinWait();
        }
    }

    /** {@code bench.Note { string note = 1; }}. */
    private static Descriptor noteType() throws DescriptorValidationException {
        FileDescriptorProto file = FileDescriptorProto.newBuilder()
                .setName("bench_note.proto")
                .setPackage("bench")
                .setSyntax("proto3")
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Note")
                        .addField(FieldDescriptorProto.newBuilder()
                                .setName("note")
                                .setNumber(1)
                                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)))
                .build();
        return FileDescriptor.buildFrom(file, new FileDescriptor[0]).findMessageTypeByName("Note");
    }
}
