package dev.appiaworks.shiguchi.config;

import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Query guards on the GraphQL surface. A query beyond a limit is rejected before any backend
 * is called, with a GraphQL error naming the limit. All are off ({@code 0}) by default so
 * existing schemas keep working; a public gateway should set them.
 */
@Data
@NoArgsConstructor
public class LimitsConfig {
    /**
     * Maximum selection depth ({@code { a { b { c } } }} is 3). {@code 0} = unlimited.
     * Federation's {@code _entities} and introspection count like any other field.
     */
    private int maxDepth = 0;
    /**
     * Maximum cost of one operation. Every selected field costs its {@code cost} proto option
     * ({@code (shiguchi.graphql).cost} on a root or resolver field, {@code (shiguchi.field).cost}
     * on a message field; 1 when unset) plus the cost of the fields selected under it, and a list
     * field's whole cost is multiplied by its {@code first} argument or {@link #defaultListSize},
     * so nested lists multiply. {@code 0} = unlimited (the default: the guards are opt-in).
     */
    private int maxComplexity = 0;
    /**
     * Most items a server-streaming query may collect into its list. A stream past it fails the
     * field with an error (never truncated silently) and the upstream stream is cancelled. Applies at
     * run time, not in the cost check. Subscriptions are not buffered and not capped. {@code 0} =
     * unlimited.
     */
    private int maxStreamItems = 0;
    /**
     * Expected size of a list field whose query sends no {@code first} argument, when computing the
     * cost of an operation: the field's cost, children included, is multiplied by it.
     */
    private int defaultListSize = 10;
    /** Put the operation's computed cost in the response's {@code extensions.cost}. */
    private boolean reportCost = false;
    /** Per-caller cost budget; off by default. See {@link BudgetConfig}. */
    private BudgetConfig budget = new BudgetConfig();

    /**
     * A cost budget per caller: each operation spends its computed cost from the caller's bucket,
     * which refills at {@code per-minute} points per minute and holds at most that many. The
     * caller is the authenticated principal, else the client IP ({@code shiguchi.rate-limit.key}
     * rules), and the bucket lives in memory, or in Redis when {@code shiguchi.rate-limit.backend}
     * is {@code REDIS}. An operation over the budget is not run: the response carries a
     * {@code RATE_LIMITED} error with a {@code retryAfter} extension and a {@code Retry-After}
     * header, with HTTP 200 as GraphQL-over-HTTP expects.
     */
    @Data
    @NoArgsConstructor
    public static class BudgetConfig {
        /** Cost points a caller may spend per minute. {@code 0} = no budget. */
        private int perMinute = 0;
    }
}
