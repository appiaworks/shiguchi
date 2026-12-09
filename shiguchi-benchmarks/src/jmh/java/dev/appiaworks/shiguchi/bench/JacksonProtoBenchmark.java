package dev.appiaworks.shiguchi.bench;

import dev.appiaworks.protobuf.extras.ProtoJson;
import dev.appiaworks.protobuf.extras.jackson.ProtobufModule;
import dev.appiaworks.shiguchi.bench.proto.OrderResponse;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the Jackson 3 {@link ProtobufModule} costs over calling {@link ProtoJson} directly, on the
 * end-to-end order with 8 items (the fixture {@link ProtoJsonBenchmark} uses).
 *
 * <p>The module delegates to {@code ProtoJson}, so the gap between a {@code *_jackson} leg and its
 * {@code *_protoJson} twin is the adapter: the generator and parser plumbing, plus the
 * {@code String} the mapper builds from its own buffer.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
public class JacksonProtoBenchmark {

    private OrderResponse order;
    private String jsonText;
    private ProtoJson protoJson;
    private JsonMapper mapper;

    @Setup(Level.Trial)
    public void setup() {
        order = BenchOrders.order(1, 8);
        protoJson = ProtoJson.defaults();
        mapper = JsonMapper.builder().addModule(new ProtobufModule(protoJson)).build();
        jsonText = protoJson.print(order);
    }

    @Benchmark
    public String write_protoJson() {
        return protoJson.print(order);
    }

    @Benchmark
    public String write_jackson() {
        return mapper.writeValueAsString(order);
    }

    @Benchmark
    public OrderResponse read_protoJson() {
        return protoJson.parse(jsonText, OrderResponse.getDefaultInstance());
    }

    @Benchmark
    public OrderResponse read_jackson() {
        return mapper.readValue(jsonText, OrderResponse.class);
    }
}
