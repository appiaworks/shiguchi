package dev.appiaworks.shiguchi.gateway;

import dev.appiaworks.shiguchi.config.GatewayProperties;
import dev.appiaworks.shiguchi.config.RequestIdConfig;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

/**
 * Gives every request an id ({@code shiguchi.request-id.*}).
 *
 * <p>The caller's {@code X-Request-Id} when they sent one, otherwise a fresh UUID. It goes into
 * the Reactor context, onto the exchange, onto the response so the caller can quote it, and into
 * the access log.
 *
 * <p>SLF4J's {@link MDC} holds it under {@code requestId} only while the rest of the chain is being
 * subscribed to, on the subscribing thread. A line logged there carries it. A line logged later,
 * from a backend callback, has no id rather than another request's: MDC is thread-local, and an
 * event-loop thread serves many requests at once. To have the id on every thread, register a
 * {@code ThreadLocalAccessor} for it and set {@code spring.reactor.context-propagation=auto}
 * (see docs/operations/observability.md).
 *
 * <p>Runs first ({@link Ordered#HIGHEST_PRECEDENCE}) so everything downstream sees the same id. On
 * an internet-facing gateway set {@code trust-inbound: false} to ignore what the caller sent; a
 * supplied id is trimmed to 128 printable characters either way.
 */
@Component
@ConditionalOnProperty(prefix = "shiguchi.request-id", name = "enabled", havingValue = "true", matchIfMissing = true)
@Order(RequestIdFilter.ORDER)
public class RequestIdFilter implements WebFilter {

    /** First: everything after it, rejections included, should be attributable to a request. */
    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE;

    /** Reactor context key and MDC key holding the current request id. */
    public static final String REQUEST_ID_KEY = "requestId";

    /** Exchange attribute, for code that has the exchange but not the Reactor context. */
    public static final String REQUEST_ID_ATTR = RequestIdFilter.class.getName() + ".requestId";

    private final String headerName;
    private final boolean echoInResponse;
    private final boolean trustInbound;

    public RequestIdFilter(GatewayProperties properties) {
        RequestIdConfig config = properties.getRequestId();
        this.headerName = config.getHeader();
        this.echoInResponse = config.isIncludeInResponse();
        this.trustInbound = config.isTrustInbound();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String requestId = resolve(exchange);
        exchange.getAttributes().put(REQUEST_ID_ATTR, requestId);
        if (echoInResponse) {
            exchange.getResponse().getHeaders().set(headerName, requestId);
        }

        Mono<Void> next = Mono.defer(() -> chain.filter(exchange));
        // Scoped to the subscribe call and undone on the same thread: a doFinally would run on
        // whichever thread completes the request, leaving the id behind here and removing some
        // other request's id there.
        return Mono.<Void>from(subscriber -> {
                    String previous = MDC.get(REQUEST_ID_KEY);
                    MDC.put(REQUEST_ID_KEY, requestId);
                    try {
                        next.subscribe(subscriber);
                    } finally {
                        if (previous == null) {
                            MDC.remove(REQUEST_ID_KEY);
                        } else {
                            MDC.put(REQUEST_ID_KEY, previous);
                        }
                    }
                })
                .contextWrite(Context.of(REQUEST_ID_KEY, requestId));
    }

    /**
     * The caller's id when it is trusted and present, else a new one.
     *
     * <p>{@code trust-inbound: false} matters on an internet-facing gateway: the id reaches logs,
     * so a caller who picks it can make two unrelated requests look like one, or write awkward
     * things into a log line someone later greps.
     */
    private String resolve(ServerWebExchange exchange) {
        if (trustInbound) {
            String inbound = exchange.getRequest().getHeaders().getFirst(headerName);
            if (inbound != null && !inbound.isBlank()) {
                return sanitize(inbound);
            }
        }
        return UUID.randomUUID().toString();
    }

    /**
     * Keeps a caller-supplied id printable and bounded: log-injection characters out, length
     * capped. A caller that sends something stranger gets a truncated, scrubbed version of it
     * rather than a rejected request — the id is for correlation, not authorization.
     */
    private static String sanitize(String value) {
        String trimmed = value.length() > 128 ? value.substring(0, 128) : value;
        StringBuilder clean = new StringBuilder(trimmed.length());
        for (char c : trimmed.toCharArray()) {
            clean.append(c >= 0x20 && c < 0x7f ? c : '_');
        }
        return clean.toString();
    }
}
