package dev.appiaworks.shiguchi.routing;

import dev.appiaworks.protobuf.extras.api.ApiStatus;
import java.util.List;

/**
 * A source of services that are not under {@code shiguchi.services} but that code waiting for the
 * schema at startup should still wait for, such as the services discovery auto-registration finds on
 * its first registry sync.
 *
 * <p>The source says what it is still waiting for. Until it has settled (its first sync has not run
 * yet), {@link #pending()} names a placeholder for that step, so a timeout message says what is
 * missing. Once settled, it names the services it found then that have not loaded. Services that
 * turn up later are not startup services and are never listed.
 */
@ApiStatus(value = ApiStatus.Status.EXPERIMENTAL, since = "1.0.0")
public interface StartupServiceSource {

    /** What is still awaited: a placeholder before the source settles, then the services not loaded. */
    List<String> pending();

    /**
     * Registers a callback run, on the source's thread, whenever {@link #pending()} may have changed.
     * The callback must not block.
     */
    void addListener(Runnable listener);
}
