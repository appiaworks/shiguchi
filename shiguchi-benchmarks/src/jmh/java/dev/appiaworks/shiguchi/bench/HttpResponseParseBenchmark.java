package dev.appiaworks.shiguchi.bench;

import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.grpc.GrpcDescriptorCache;
import dev.appiaworks.shiguchi.rest.HttpUpstreamDispatcher;
import dev.appiaworks.shiguchi.routing.HttpOperationBinding;
import dev.appiaworks.shiguchi.serde.DynamicProtoSerde;
import dev.appiaworks.shiguchi.serde.SerdeSelector;
import dev.appiaworks.shiguchi.serde.StaticSerdeDetector;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Parsing a JSON response of an HTTP backend into the dispatcher's Map (the private
 * {@code parseBody}, reached reflectively). Read the allocation per operation.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
public class HttpResponseParseBenchmark {

    @Param({"10", "1000"})
    public int rows;

    private HttpUpstreamDispatcher dispatcher;
    private HttpOperationBinding binding;
    private Method parseBody;
    private byte[] body;

    @Setup
    public void setUp() throws Exception {
        dispatcher = new HttpUpstreamDispatcher(
                new SerdeSelector(new StaticSerdeDetector(), new DynamicProtoSerde(new GrpcDescriptorCache())),
                new GatewayProperties(),
                Optional.empty(),
                List.of());
        binding = new HttpOperationBinding("GET", "/orders", List.of(), List.of(), false, true, false);
        parseBody = HttpUpstreamDispatcher.class.getDeclaredMethod(
                "parseBody", byte[].class, HttpOperationBinding.class);
        parseBody.setAccessible(true);
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < rows; i++) {
            if (i > 0) json.append(',');
            json.append("{\"id\":")
                    .append(i)
                    .append(",\"name\":\"order-")
                    .append(i)
                    .append("\",\"note\":\"a moderately sized note field for realism\",\"active\":true}");
        }
        body = json.append(']').toString().getBytes(StandardCharsets.UTF_8);
    }

    @Benchmark
    public Object parse() throws Exception {
        return parseBody.invoke(dispatcher, body, binding);
    }
}
