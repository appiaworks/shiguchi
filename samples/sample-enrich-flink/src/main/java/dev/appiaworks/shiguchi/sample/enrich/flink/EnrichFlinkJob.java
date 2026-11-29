package dev.appiaworks.shiguchi.sample.enrich.flink;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.apache.flink.api.common.functions.Partitioner;
import org.apache.flink.api.common.typeinfo.Types;
import org.apache.flink.api.java.functions.KeySelector;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.SingleOutputStreamOperator;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;

/**
 * A Flink job that enriches a stream of orders with their customers through the gateway's
 * {@link dev.appiaworks.shiguchi.graphql.Enricher}: orders are routed by customer id, batched per
 * subtask by {@link EnrichOperator}, and each batch is one {@code enrich} call. Enriched orders are the
 * main output (JSON); orders that could not be enriched go to {@link EnrichOperator#FAILED}.
 *
 * <p>{@code main} runs it on a local MiniCluster over a bounded list of orders, against the in-process
 * {@link DemoCustomerBackend}, or against your own customer service with {@code --backend host:port}.
 */
public final class EnrichFlinkJob {

    private EnrichFlinkJob() {}

    /**
     * The enrichment step: orders partitioned by customer id (one customer always on the same subtask,
     * so each subtask asks for its own share of customers), then batched and enriched.
     */
    public static SingleOutputStreamOperator<String> enrich(
            DataStream<Order> orders,
            Map<String, String> springProperties,
            int batchSize,
            Duration flushInterval,
            int parallelism) {
        return orders.partitionCustom(new ByCustomerHash(), new CustomerIdKey())
                .transform("enrich-orders", Types.STRING, new EnrichOperator(springProperties, batchSize, flushInterval))
                .setParallelism(parallelism);
    }

    /** The Spring properties that point the headless gateway at a customer service. */
    public static Map<String, String> springProperties(String host, int port) {
        return Map.of(
                "shiguchi.services[0].name", "shop",
                "shiguchi.services[0].mode", "DYNAMIC",
                "shiguchi.services[0].host", host,
                "shiguchi.services[0].port", Integer.toString(port));
    }

    /** Twelve orders over five customers, one of them the backend rejects. */
    public static List<Order> sampleOrders() {
        return List.of(
                new Order("order-1", "cust-1", 120.00),
                new Order("order-2", "cust-2", 35.50),
                new Order("order-3", "cust-1", 18.20),
                new Order("order-4", "cust-3", 250.00),
                new Order("order-5", "cust-4", 9.99),
                new Order("order-6", "cust-2", 64.00),
                new Order("order-7", "cust-5", 410.75),
                new Order("order-8", DemoCustomerBackend.FAILING_ID, 12.00),
                new Order("order-9", "cust-3", 77.30),
                new Order("order-10", "cust-4", 5.25),
                new Order("order-11", "cust-1", 99.00),
                new Order("order-12", "cust-5", 150.00));
    }

    public static void main(String[] args) throws Exception {
        String backend = null;
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equals("--backend")) backend = args[i + 1];
        }
        DemoCustomerBackend demo = null;
        Map<String, String> properties;
        if (backend == null) {
            demo = DemoCustomerBackend.start();
            properties = springProperties("localhost", demo.port());
        } else {
            int colon = backend.lastIndexOf(':');
            properties = springProperties(backend.substring(0, colon), Integer.parseInt(backend.substring(colon + 1)));
        }
        try {
            StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
            env.setParallelism(2);
            DataStream<Order> orders = env.fromData(sampleOrders()).setParallelism(1);
            SingleOutputStreamOperator<String> enriched = enrich(orders, properties, 4, Duration.ofMillis(500), 2);
            enriched.print("enriched");
            enriched.getSideOutput(EnrichOperator.FAILED).print("failed");
            env.execute("enrich-orders");
        } finally {
            if (demo != null) {
                System.out.println("backend calls: " + demo.calls());
                demo.close();
            }
        }
    }

    /** Partitions by the customer id's hash. */
    static final class ByCustomerHash implements Partitioner<String> {
        @Override
        public int partition(String customerId, int partitions) {
            return Math.floorMod(customerId.hashCode(), partitions);
        }
    }

    /** The order's customer id (a class, not a lambda, so Flink sees the key type). */
    static final class CustomerIdKey implements KeySelector<Order, String> {
        @Override
        public String getKey(Order order) {
            return order.customerId;
        }
    }
}
