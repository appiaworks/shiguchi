package dev.appiaworks.shiguchi.testing.redis;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import org.testcontainers.containers.GenericContainer;
import redis.embedded.RedisServer;

/**
 * A real Redis for a test class: embedded by default, a container when {@value #IMAGE_PROPERTY} names an image.
 *
 * <p>{@code test} runs every Redis test on embedded-redis (Redis 5 on Windows, 6.x elsewhere), so the normal
 * build needs no Docker. {@code integrationTest} sets {@value #IMAGE_PROPERTY} (the {@code redisImage} Gradle
 * property, default in the root build) and runs the same classes, tagged {@value #TAG}, against a current Redis
 * or Valkey in a container, where Lettuce speaks RESP3. Connect to {@link #host()} and {@link #port()}: a
 * container's port is mapped, and its host is not always {@code localhost}.
 *
 * <p>Shared by the modules listed in the root build's {@code redisTestModules}, which add this directory to
 * their test sources; it is never published.
 */
public final class TestRedis {

    /** The system property naming the image to run; embedded-redis when it is unset or blank. */
    public static final String IMAGE_PROPERTY = "shiguchi.test.redis.image";

    /** The JUnit tag of the classes {@code integrationTest} runs. */
    public static final String TAG = "redis";

    private final RedisServer embedded;
    private final GenericContainer<?> container;
    private final String host;
    private final int port;

    private TestRedis(RedisServer embedded, GenericContainer<?> container, String host, int port) {
        this.embedded = embedded;
        this.container = container;
        this.host = host;
        this.port = port;
    }

    /** Starts a Redis of its own: one per call, empty, stopped by {@link #stop()}. */
    public static TestRedis start() throws IOException {
        String image = System.getProperty(IMAGE_PROPERTY, "").trim();
        if (image.isEmpty()) {
            int port = freePort();
            RedisServer server = RedisServer.newRedisServer().port(port).build();
            server.start();
            return new TestRedis(server, null, "localhost", port);
        }
        GenericContainer<?> container = new GenericContainer<>(image).withExposedPorts(6379);
        container.start();
        return new TestRedis(null, container, container.getHost(), container.getMappedPort(6379));
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    /** {@code redis://host:port}, for properties that take a URL. */
    public String url() {
        return "redis://" + host + ":" + port;
    }

    public void stop() throws IOException {
        if (embedded != null) {
            embedded.stop();
        } else {
            container.stop();
        }
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
