package dev.appiaworks.shiguchi.logging;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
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

    @AfterEach
    void resetProcessWideSetting() {
        LogThrottle.configure(true, 10, Duration.ofMinutes(1));
    }

    private static java.util.List<String> run(LogThrottle throttle, int calls) {
        Logger logger = (Logger) LoggerFactory.getLogger("throttle-config-test");
        logger.setLevel(Level.INFO);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (int i = 0; i < calls; i++) {
                throttle.warn(logger, "failed {}", i);
            }
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    @DisplayName("Given the throttle is disabled, should log every WARN with no suppression line")
    void GIVEN_throttleDisabled_WHEN_warn_SHOULD_passEveryWarnThrough() {
        LogThrottle.configure(false, 10, Duration.ofMinutes(1));

        assertThat(run(new LogThrottle(), 50)).hasSize(50).noneMatch(m -> m.startsWith("Suppressed"));
    }

    @Test
    @DisplayName("Given a custom burst, should let a no-arg instance admit that many WARNs per window")
    void GIVEN_customBurst_WHEN_warnOnNoArgInstance_SHOULD_honourIt() {
        LogThrottle.configure(true, 3, Duration.ofMinutes(1));

        assertThat(run(new LogThrottle(), 8)).containsExactly("failed 0", "failed 1", "failed 2");
    }

    @Test
    @DisplayName("Given a custom window, should open a new window for a no-arg instance once it has passed")
    void GIVEN_customWindow_WHEN_windowPasses_SHOULD_admitAgain() throws InterruptedException {
        LogThrottle.configure(true, 1, Duration.ofMillis(50));
        LogThrottle throttle = new LogThrottle();

        assertThat(run(throttle, 3)).containsExactly("failed 0");
        Thread.sleep(120);
        assertThat(run(throttle, 1)).containsExactly("Suppressed 2 earlier warnings from this source", "failed 0");
    }

    @Test
    @DisplayName("Given an explicit burst and window, should keep them whatever the process-wide setting says")
    void GIVEN_explicitConstructor_WHEN_processWideSettingChanges_SHOULD_keepItsOwnValues() {
        LogThrottle.configure(false, 1, Duration.ofMinutes(1));

        assertThat(run(new LogThrottle(2, Duration.ofMinutes(1)), 5)).containsExactly("failed 0", "failed 1");
    }
}
