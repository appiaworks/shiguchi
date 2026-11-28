package dev.appiaworks.shiguchi.sample.enrich.lambda;

import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/** The default {@link Sink}: one JSON line per order on stdout, which Lambda sends to CloudWatch Logs. */
public class LogSink implements Sink {

    private final JsonMapper json = JsonMapper.builder().build();

    @Override
    public void write(String messageId, Map<String, Object> order) {
        System.out.println("{\"messageId\":" + json.writeValueAsString(messageId) + ",\"order\":"
                + json.writeValueAsString(order) + "}");
    }
}
