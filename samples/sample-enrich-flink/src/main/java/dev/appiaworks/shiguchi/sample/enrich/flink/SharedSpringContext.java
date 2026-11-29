package dev.appiaworks.shiguchi.sample.enrich.flink;

import java.util.Map;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * One headless Spring context shared by every enrich subtask that runs in this class loader,
 * reference counted: the first {@link #acquire} starts it, the last {@link #release} closes it.
 *
 * <p>Where "this class loader" is matters. On a Flink cluster a job's classes load in a user-code
 * class loader per job and TaskManager, so the context is shared by that job's subtasks on one
 * TaskManager, and closing it at zero lets the class loader unload when the job ends. In a
 * MiniCluster (tests, {@code ./gradlew run}) everything loads from the application class path, so
 * it is one context per JVM.
 *
 * <p>This is an interim pattern: the Enricher needs the gateway's Spring wiring today. The first
 * caller's properties start the context; later callers share it as it is.
 */
public final class SharedSpringContext {

    private static ConfigurableApplicationContext context;
    private static int references;
    private static int creations;
    private static int acquisitions;

    private SharedSpringContext() {}

    /**
     * The shared context, started on first use with {@code properties} (Spring property names to
     * values, applied as command-line arguments so they win over {@code application.yml}).
     */
    public static synchronized ConfigurableApplicationContext acquire(Map<String, String> properties) {
        if (context == null) {
            context = start(properties);
            creations++;
        }
        references++;
        acquisitions++;
        return context;
    }

    /** Gives back one reference; the last one closes the context. */
    public static synchronized void release() {
        if (references == 0) return;
        if (--references == 0) {
            ConfigurableApplicationContext closing = context;
            context = null;
            closing.close();
        }
    }

    private static ConfigurableApplicationContext start(Map<String, String> properties) {
        // A TaskManager's logging belongs to Flink; Spring Boot leaves it alone unless told otherwise.
        if (System.getProperty("org.springframework.boot.logging.LoggingSystem") == null) {
            System.setProperty("org.springframework.boot.logging.LoggingSystem", "none");
        }
        String[] args = properties.entrySet().stream()
                .map(e -> "--" + e.getKey() + "=" + e.getValue())
                .toArray(String[]::new);
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        // Spring finds application.yml and the auto-configurations through the context class loader:
        // make it the one that loaded this job's classes, not the task thread's.
        thread.setContextClassLoader(SharedSpringContext.class.getClassLoader());
        try {
            return new SpringApplicationBuilder(EnrichmentApplication.class)
                    .web(WebApplicationType.NONE)
                    .bannerMode(Banner.Mode.OFF)
                    .registerShutdownHook(false)
                    .run(args);
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    /** Whether a context is running now. */
    public static synchronized boolean isOpen() {
        return context != null && context.isActive();
    }

    /** How many references are held now. */
    public static synchronized int references() {
        return references;
    }

    /** How many contexts this class loader has started. */
    public static synchronized int creations() {
        return creations;
    }

    /** How many times {@link #acquire} has been called. */
    public static synchronized int acquisitions() {
        return acquisitions;
    }
}
