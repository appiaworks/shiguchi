package dev.appiaworks.shiguchi.sample.enrich.flink;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The record the stream carries: an order that names its customer by id. A Flink POJO (public
 * no-arg constructor, public fields), so Flink serializes it without Kryo.
 */
public class Order {

    public String id;
    public String customerId;
    public double amount;

    public Order() {}

    public Order(String id, String customerId, double amount) {
        this.id = id;
        this.customerId = customerId;
        this.amount = amount;
    }

    /** The JSON-shaped item the Enricher takes: the field names the proto's JSON mapping uses. */
    Map<String, Object> toItem() {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("customerId", customerId);
        item.put("amount", amount);
        return item;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Order other
                && Objects.equals(id, other.id)
                && Objects.equals(customerId, other.customerId)
                && Double.compare(amount, other.amount) == 0;
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, customerId, amount);
    }

    @Override
    public String toString() {
        return "Order{id=" + id + ", customerId=" + customerId + ", amount=" + amount + "}";
    }
}
