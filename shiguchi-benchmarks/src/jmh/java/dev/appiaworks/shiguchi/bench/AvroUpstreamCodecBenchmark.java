package dev.appiaworks.shiguchi.bench;

import dev.appiaworks.shiguchi.avro.AvroFraming;
import dev.appiaworks.shiguchi.avro.AvroMapConverter;
import dev.appiaworks.shiguchi.avro.AvroUpstreamCodec;
import dev.appiaworks.shiguchi.config.ServiceDefinition;
import dev.appiaworks.shiguchi.config.ServiceDefinition.AvroWireFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.avro.Schema;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * {@link AvroUpstreamCodec} as the dispatcher calls it, so whatever the codec does per message around
 * the datum (building the array schema, fingerprinting) is included. {@code encode} takes a record
 * only, so run it with {@code shape=record}.
 */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Benchmark)
public class AvroUpstreamCodecBenchmark {

    private static final String SERVICE = "bench";
    private static final String COMPONENT = "Item";
    private static final String ITEM_SCHEMA =
            "{\"type\":\"record\",\"name\":\"Item\",\"namespace\":\"bench\",\"fields\":["
                    + "{\"name\":\"sku\",\"type\":\"string\"},"
                    + "{\"name\":\"name\",\"type\":[\"null\",\"string\"],\"default\":null},"
                    + "{\"name\":\"qty\",\"type\":\"long\"},"
                    + "{\"name\":\"price\",\"type\":\"double\"},"
                    + "{\"name\":\"active\",\"type\":\"boolean\"},"
                    + "{\"name\":\"category\",\"type\":{\"type\":\"record\",\"name\":\"Category\",\"fields\":["
                    + "{\"name\":\"id\",\"type\":\"int\"},{\"name\":\"name\",\"type\":\"string\"}]}}]}";

    @Param({"BINARY", "SINGLE_OBJECT"})
    public AvroWireFormat framing;

    @Param({"record", "array1", "array20"})
    public String shape;

    private AvroUpstreamCodec codec;
    private Map<String, Object> map;
    private boolean array;
    private byte[] bytes;

    @Setup(Level.Trial)
    public void setup() {
        codec = new AvroUpstreamCodec();
        ServiceDefinition definition = new ServiceDefinition();
        ServiceDefinition.AvroConfig avro = new ServiceDefinition.AvroConfig();
        avro.setWireFormat(framing);
        definition.setAvro(avro);
        codec.registerService(
                SERVICE, definition, Map.of(COMPONENT, Map.of(AvroUpstreamCodec.SCHEMA_EXTENSION, ITEM_SCHEMA)));

        map = new LinkedHashMap<>();
        map.put("sku", "SKU-0001");
        map.put("name", "Widget");
        map.put("qty", 7L);
        map.put("price", 12.5d);
        map.put("active", true);
        map.put("category", Map.of("id", 3, "name", "tools"));

        array = !shape.equals("record");
        if (array) {
            Schema item = codec.registry().find(SERVICE, COMPONENT).orElseThrow();
            int size = Integer.parseInt(shape.substring("array".length()));
            List<Object> datums = new ArrayList<>(size);
            for (int i = 0; i < size; i++) datums.add(AvroMapConverter.fromJava(map, item));
            bytes = AvroFraming.encode(datums, Schema.createArray(item), framing);
        } else {
            bytes = codec.encode(SERVICE, COMPONENT, map);
        }
        // fail the trial here, not mid-measurement, if the bytes do not decode
        decode();
    }

    @Benchmark
    public Object decode() {
        return codec.decode(SERVICE, COMPONENT, array, bytes);
    }

    @Benchmark
    public byte[] encode() {
        return codec.encode(SERVICE, COMPONENT, map);
    }
}
