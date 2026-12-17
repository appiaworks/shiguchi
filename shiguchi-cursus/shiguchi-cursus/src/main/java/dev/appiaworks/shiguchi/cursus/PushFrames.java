package dev.appiaworks.shiguchi.cursus;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.util.function.Function;

/**
 * The wire bytes of an event on one transport, built once and shared by the subscribers it fans out
 * to: the engines hand every live subscriber of an instance the same {@link PushEvent}.
 *
 * <p>Events are matched by identity, so another instance (a replay, a group member's copy) gets its
 * own frame even when its id is the same. Both sides are held weakly: the cache keeps neither an
 * event nor a frame alive, whatever a history store keeps. A frame nothing references any more is
 * simply built again.
 *
 * <p>The returned array is shared: it must only be read. The encoder must depend on the event
 * alone, never on who is subscribing.
 */
final class PushFrames {

    private final Cache<PushEvent, byte[]> cache =
            Caffeine.newBuilder().weakKeys().weakValues().build();
    private final Function<PushEvent, byte[]> encoder;

    PushFrames(Function<PushEvent, byte[]> encoder) {
        this.encoder = encoder;
    }

    byte[] of(PushEvent event) {
        return cache.get(event, encoder);
    }
}
