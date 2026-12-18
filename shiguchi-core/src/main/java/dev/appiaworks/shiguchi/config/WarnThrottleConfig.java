package dev.appiaworks.shiguchi.config;

import java.time.Duration;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Limit on the WARN lines that a request can trigger (rate limiter and policy failures, merge sources, GraphQL
 * upstream errors, proto validation, BFF session lookups). At most {@code burst} lines per {@code window} and
 * source are logged at WARN; the rest go to DEBUG, and the next WARN reports how many were suppressed. Process-wide.
 */
@Data
@NoArgsConstructor
public class WarnThrottleConfig {
    /** {@code false} logs every such WARN, with no limit. */
    private boolean enabled = true;
    /** WARN lines allowed per window and source; at least 1. */
    private int burst = 10;
    /** Length of the window; positive. */
    private Duration window = Duration.ofMinutes(1);
}
