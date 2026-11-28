package dev.appiaworks.shiguchi.sample.enrich.kafka;

import dev.appiaworks.shiguchi.sample.enrich.kafka.proto.Author;
import dev.appiaworks.shiguchi.sample.enrich.kafka.proto.Authors;
import dev.appiaworks.shiguchi.sample.enrich.kafka.proto.Book;
import dev.appiaworks.shiguchi.sample.enrich.kafka.proto.GetAuthorsRequest;
import dev.appiaworks.shiguchi.sample.enrich.kafka.proto.GetBookRequest;
import dev.appiaworks.shiguchi.sample.enrich.kafka.proto.LibraryGrpc;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.grpc.server.GlobalServerInterceptor;
import org.springframework.stereotype.Service;

/**
 * The author service the enrichment loads from. In a real deployment it is a separate process; it
 * runs in-process here (Spring gRPC serves it on {@code spring.grpc.server.port}) so the sample needs
 * only Kafka and OpenSearch.
 *
 * <ul>
 *   <li>{@code auth-1}, {@code auth-2} and {@code auth-3} exist; any other id is simply not returned,
 *       which leaves the record's {@code author} null (as in GraphQL), not failed.
 *   <li>An id starting with {@code broken-} fails the whole call with {@code INTERNAL}, a permanent
 *       failure, to show the dead-letter path.
 *   <li>An id starting with {@code down-} fails the whole call with {@code UNAVAILABLE}, a transient
 *       failure, to show an outage retried rather than dead-lettered.
 * </ul>
 *
 * <p>It logs, and keeps, every {@code GetAuthors} call with the {@code x-tenant} it carried, so the
 * batching and the cache are visible in the log and countable in the tests.
 */
@Service
public class AuthorBackend extends LibraryGrpc.LibraryImplBase {

    private static final Logger log = LoggerFactory.getLogger(AuthorBackend.class);

    private static final Map<String, String> AUTHORS = Map.of(
            "auth-1", "Ursula K. Le Guin",
            "auth-2", "Octavia E. Butler",
            "auth-3", "Ted Chiang");

    static final Metadata.Key<String> X_TENANT = Metadata.Key.of("x-tenant", Metadata.ASCII_STRING_MARSHALLER);
    private static final Context.Key<String> TENANT = Context.key("x-tenant");

    /** One {@code GetAuthors} call: the ids asked for and the tenant header it carried (null if none). */
    public record Call(List<String> ids, String tenant) {}

    private final List<Call> calls = new CopyOnWriteArrayList<>();

    @Override
    public void getAuthors(GetAuthorsRequest request, StreamObserver<Authors> out) {
        List<String> ids = List.copyOf(request.getIdsList());
        String tenant = TENANT.get();
        calls.add(new Call(ids, tenant));
        log.info("GetAuthors {} (tenant {})", ids, tenant);
        for (String id : ids) {
            if (id.startsWith("broken-")) {
                out.onError(Status.INTERNAL
                        .withDescription("author record corrupt: " + id)
                        .asRuntimeException());
                return;
            }
            if (id.startsWith("down-")) {
                out.onError(Status.UNAVAILABLE
                        .withDescription("author store unavailable for " + id)
                        .asRuntimeException());
                return;
            }
        }
        Authors.Builder reply = Authors.newBuilder();
        for (String id : ids) {
            String name = AUTHORS.get(id);
            if (name != null) {
                reply.addItems(Author.newBuilder().setId(id).setName(name));
            }
        }
        out.onNext(reply.build());
        out.onCompleted();
    }

    @Override
    public void getBook(GetBookRequest request, StreamObserver<Book> out) {
        out.onError(Status.UNIMPLEMENTED
                .withDescription("books arrive on the books topic; this rpc only declares the type")
                .asRuntimeException());
    }

    /**
     * Puts the caller's {@code x-tenant} header in the call's context, where {@link #getAuthors} reads
     * it. Spring gRPC applies a {@code @GlobalServerInterceptor} bean to every service it serves.
     */
    @Configuration(proxyBeanMethods = false)
    static class TenantInterceptorConfig {

        @Bean
        @GlobalServerInterceptor
        ServerInterceptor tenantServerInterceptor() {
            return new ServerInterceptor() {
                @Override
                public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
                    Context context = Context.current().withValue(TENANT, headers.get(X_TENANT));
                    return Contexts.interceptCall(context, call, headers, next);
                }
            };
        }
    }

    /** Every {@code GetAuthors} call so far, oldest first. */
    public List<Call> calls() {
        return List.copyOf(calls);
    }

    public void clearCalls() {
        calls.clear();
    }
}
