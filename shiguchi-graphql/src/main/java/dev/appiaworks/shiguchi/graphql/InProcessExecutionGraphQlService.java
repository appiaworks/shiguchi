package dev.appiaworks.shiguchi.graphql;

import java.util.function.Supplier;
import org.springframework.graphql.ExecutionGraphQlRequest;
import org.springframework.graphql.ExecutionGraphQlResponse;
import org.springframework.graphql.ExecutionGraphQlService;
import org.springframework.graphql.server.WebGraphQlRequest;
import reactor.core.publisher.Mono;

/**
 * Wraps the application's {@link ExecutionGraphQlService} so an operation run in-process gets
 * what {@link GatewayRequestContextInterceptor} gives an HTTP or WebSocket operation. An
 * in-process operation is one whose request is not a {@link WebGraphQlRequest}.
 *
 * <p>Spring's {@code WebGraphQlHandler} passes the {@link WebGraphQlRequest} itself to this
 * service once its interceptors have run, so a web operation is delegated unchanged and nothing
 * is applied to it twice. That covers the query limits too: {@link GraphQlLimitsInterceptor} has
 * already priced and charged a web operation, so only an in-process one is limited here.
 */
final class InProcessExecutionGraphQlService implements ExecutionGraphQlService {

    private final ExecutionGraphQlService delegate;
    private final Supplier<GraphQlLimitsInterceptor> limits;

    InProcessExecutionGraphQlService(ExecutionGraphQlService delegate) {
        this(delegate, () -> null);
    }

    /**
     * @param limits the query limits, looked up per operation (so the bean is resolved lazily); null
     *     when they are off
     */
    InProcessExecutionGraphQlService(ExecutionGraphQlService delegate, Supplier<GraphQlLimitsInterceptor> limits) {
        this.delegate = delegate;
        this.limits = limits;
    }

    ExecutionGraphQlService delegate() {
        return delegate;
    }

    @Override
    public Mono<ExecutionGraphQlResponse> execute(ExecutionGraphQlRequest request) {
        if (request instanceof WebGraphQlRequest) {
            return delegate.execute(request);
        }
        return Mono.deferContextual(view -> {
            request.configureExecutionInput((input, builder) -> {
                GraphQlRequestContext.saveInProcess(input.getGraphQLContext(), view);
                return input;
            });
            GraphQlLimitsInterceptor interceptor = limits.get();
            return interceptor == null
                    ? delegate.execute(request)
                    : interceptor.executeInProcess(request, delegate::execute);
        });
    }
}
