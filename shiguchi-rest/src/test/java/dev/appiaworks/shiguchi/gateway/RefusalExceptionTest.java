package dev.appiaworks.shiguchi.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Exceptions that refuse a request")
class RefusalExceptionTest {

    @Test
    @DisplayName("Given a client's mistake, the exception that refuses it should carry no stack trace")
    void GIVEN_clientMistake_WHEN_refusalIsCreated_SHOULD_notFillAStackTrace() {
        List<RuntimeException> refusals = List.of(
                new ShiguchiFilter.PayloadTooLargeException(2, 1),
                new ShiguchiFilter.UnsupportedMediaType("type"),
                new ShiguchiFilter.NotAcceptable("accept"),
                new GrpcWebFrames.MalformedFrameException("frame"));

        assertThat(refusals).allSatisfy(e -> assertThat(e.getStackTrace()).isEmpty());
    }
}
