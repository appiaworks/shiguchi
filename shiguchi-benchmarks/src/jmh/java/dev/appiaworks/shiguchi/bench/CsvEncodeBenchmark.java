package dev.appiaworks.shiguchi.bench;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.util.JsonFormat;
import dev.appiaworks.protobuf.extras.ProtoCsv;
import dev.appiaworks.shiguchi.bench.proto.BatchResponse;
import dev.appiaworks.shiguchi.rest.CsvRestBodyCodec;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * A {@code text/csv} list response: {@code encode} is what the gateway does per response,
 * {@code planOnly} and {@code rowsOnly} split it into building the column layout from the
 * descriptor and writing the rows with a layout already built.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(1)
@State(Scope.Benchmark)
public class CsvEncodeBenchmark {

    @Param({"1", "20"})
    int rows;

    /** The read mask; empty takes every column. */
    @Param({"", "id,name,score,created_at"})
    String fields;

    private final CsvRestBodyCodec codec = new CsvRestBodyCodec(true);
    private final Descriptor type = BatchResponse.getDescriptor();
    private Map<String, Object> response;
    private Map<String, String> options;
    private ProtoCsv.Options csvOptions;
    private ProtoCsv plan;

    @Setup
    @SuppressWarnings("unchecked")
    public void setup() throws Exception {
        BatchResponse.Builder b = BatchResponse.newBuilder();
        for (int i = 0; i < rows; i++) b.addItems(BenchOrders.order(i + 1, 3));
        response = JsonMapper.shared().readValue(JsonFormat.printer().print(b), Map.class);
        options = fields.isEmpty() ? Map.of() : Map.of("fields", fields);
        List<String> paths = fields.isEmpty() ? List.of() : Arrays.asList(fields.split(","));
        csvOptions = new ProtoCsv.Options(null, paths, true, true);
        plan = ProtoCsv.of(type, csvOptions);
        if (!Arrays.equals(plan.write(response), codec.encode(response, type, options))) {
            throw new IllegalStateException("The codec and the plan disagree");
        }
    }

    @Benchmark
    public byte[] encode() {
        return codec.encode(response, type, options);
    }

    @Benchmark
    public ProtoCsv planOnly() {
        return ProtoCsv.of(type, csvOptions);
    }

    @Benchmark
    public byte[] rowsOnly() {
        return plan.write(response);
    }
}
