package dev.appiaworks.shiguchi.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.MethodDescriptor;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

@DisplayName("GrpcLoggingInterceptor")
class GrpcLoggingInterceptorTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(GrpcLoggingInterceptor.class);
    private final Level original = logger.getLevel();

    @AfterEach
    void restoreLevel() {
        logger.setLevel(original);
    }

    private static final MethodDescriptor.Marshaller<byte[]> MARSHALLER = new MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(byte[] value) {
            return new ByteArrayInputStream(value);
        }

        @Override
        public byte[] parse(InputStream stream) {
            return new byte[0];
        }
    };

    private static final MethodDescriptor<byte[], byte[]> METHOD = MethodDescriptor.<byte[], byte[]>newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName("demo.Svc/Get")
            .setRequestMarshaller(MARSHALLER)
            .setResponseMarshaller(MARSHALLER)
            .build();

    private final ClientCall<byte[], byte[]> inner = new ClientCall<>() {
        @Override
        public void start(Listener<byte[]> listener, io.grpc.Metadata headers) {}

        @Override
        public void request(int numMessages) {}

        @Override
        public void cancel(String message, Throwable cause) {}

        @Override
        public void halfClose() {}

        @Override
        public void sendMessage(byte[] message) {}
    };

    private final Channel next = new Channel() {
        @Override
        public <A, B> ClientCall<A, B> newCall(MethodDescriptor<A, B> method, CallOptions options) {
            @SuppressWarnings("unchecked")
            ClientCall<A, B> call = (ClientCall<A, B>) inner;
            return call;
        }

        @Override
        public String authority() {
            return "test";
        }
    };

    @Test
    @DisplayName("GIVEN neither DEBUG nor TRACE WHEN a call is intercepted SHOULD return the unwrapped call")
    void given_levelsOff_when_intercepted_should_returnPlainCall() {
        logger.setLevel(Level.INFO);

        var call = new GrpcLoggingInterceptor().interceptCall(METHOD, CallOptions.DEFAULT, next);

        assertThat(call).isSameAs(inner);
    }

    @Test
    @DisplayName("GIVEN DEBUG WHEN a call is intercepted SHOULD wrap it to log start and end")
    void given_debug_when_intercepted_should_wrapCall() {
        logger.setLevel(Level.DEBUG);

        var call = new GrpcLoggingInterceptor().interceptCall(METHOD, CallOptions.DEFAULT, next);

        assertThat(call).isNotSameAs(inner);
    }
}
