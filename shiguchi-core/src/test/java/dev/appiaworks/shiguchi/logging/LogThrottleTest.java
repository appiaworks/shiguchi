package dev.appiaworks.shiguchi.logging;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

@DisplayName("LogThrottle")
class LogThrottleTest {

    @Test
    @DisplayName("Given more calls than the burst, should WARN the burst, then report the suppressed count")
    void GIVEN_moreCallsThanTheBurst_WHEN_warn_SHOULD_suppressAndReportTheCount() {
        AtomicLong now = new AtomicLong();
        LogThrottle throttle = new LogThrottle(2, Duration.ofSeconds(1), now::get);
        Logger logger = (Logger) LoggerFactory.getLogger("throttle-test");
        logger.setLevel(Level.INFO);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (int i = 0; i < 5; i++) {
                throttle.warn(logger, "failed {}", i);
            }
            now.set(Duration.ofSeconds(1).toNanos());
            throttle.warn(logger, "failed {}", 5);
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(appender.list)
                .extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("failed 0", "failed 1", "Suppressed 3 earlier warnings from this source", "failed 5");
    }
}
