package dev.appiaworks.shiguchi.graphql;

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
 * is applied to it twice.
 */
final class InProcessExecutionGraphQlService implements ExecutionGraphQlService {

    private final ExecutionGraphQlService delegate;

    InProcessExecutionGraphQlService(ExecutionGraphQlService delegate) {
        this.delegate = delegate;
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
            return delegate.execute(request);
        });
    }
}
