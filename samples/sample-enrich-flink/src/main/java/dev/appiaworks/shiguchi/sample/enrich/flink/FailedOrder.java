package dev.appiaworks.shiguchi.sample.enrich.flink;

/**
 * An order the Enricher could not complete, with the reason; what the side output carries. A Flink
 * POJO like {@link Order}.
 */
public class FailedOrder {

    public String orderId;
    public String customerId;
    public double amount;
    public String error;

    public FailedOrder() {}

    public FailedOrder(Order order, String error) {
        this.orderId = order.id;
        this.customerId = order.customerId;
        this.amount = order.amount;
        this.error = error;
    }

    @Override
    public String toString() {
        return "FailedOrder{orderId=" + orderId + ", customerId=" + customerId + ", amount=" + amount + ", error="
                + error + "}";
    }
}
