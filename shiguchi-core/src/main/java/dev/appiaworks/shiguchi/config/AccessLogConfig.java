package dev.appiaworks.shiguchi.config;

import java.util.ArrayList;
import java.util.List;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request access logging on the logger {@code dev.appiaworks.shiguchi.access}: one line per
 * request with remote IP ({@code X-Forwarded-For}-aware), HTTP method, path, matched
 * gRPC route, HTTP status, gRPC status, duration, principal, and user agent.
 * Route log output to files/collectors via your logging backend's appender config.
 */
@Data
@NoArgsConstructor
public class AccessLogConfig {
    private boolean enabled = false;
    /** {@code COMMON} = single text line; {@code JSON} = one JSON object per line (ELK/Splunk-ready). */
    private Format format = Format.COMMON;
    /** Query parameters whose values are written as {@code ***}; names match ignoring case. */
    private List<String> redactQueryParams = new ArrayList<>();
    /**
     * Also attaches the fields to the log event as SLF4J key-values, so a structured log format
     * writes each one as a field of its own.
     */
    private boolean structuredFields = false;
    /**
     * Adds {@code peerAddress}, the socket peer, when the remote IP came from
     * {@code X-Forwarded-For}, and {@code aborted} when the request was cancelled before the
     * response completed.
     */
    private boolean connectionDetails = false;

    public enum Format {
        COMMON,
        JSON
    }
}
