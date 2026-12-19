package dev.appiaworks.shiguchi.cursus;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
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
 * <p>The cache is a few direct-mapped slots keyed by the event's identity hash, not a map: a lone
 * subscriber pays one slot write per event instead of a concurrent-map insert (about 4 us on a
 * 1 KB frame), and a fan-out reads the slot its first subscriber filled. Two events in flight that
 * land on one slot take turns, and the one that lost is built again: the frame is a pure function
 * of the event, so sharing is only ever lost, never wrong. Two threads asking for the same event at
 * once may both build it.
 *
 * <p>The returned array is shared: it must only be read. The encoder must depend on the event
 * alone, never on who is subscribing.
 */
final class PushFrames {

    private static final int SLOTS = 64;

    private final AtomicReferenceArray<Slot> slots = new AtomicReferenceArray<>(SLOTS);
    private final Function<PushEvent, byte[]> encoder;

    PushFrames(Function<PushEvent, byte[]> encoder) {
        this.encoder = encoder;
    }

    byte[] of(PushEvent event) {
        // Fibonacci hashing spreads the identity hash over the slots.
        int index = (System.identityHashCode(event) * 0x9E3779B9) >>> (Integer.SIZE - 6);
        Slot slot = slots.get(index);
        if (slot != null && slot.event.get() == event) {
            byte[] frame = slot.frame.get();
            if (frame != null) return frame;
        }
        byte[] frame = encoder.apply(event);
        slots.lazySet(index, new Slot(event, frame));
        return frame;
    }

    private record Slot(WeakReference<PushEvent> event, WeakReference<byte[]> frame) {
        Slot(PushEvent event, byte[] frame) {
            this(new WeakReference<>(event), new WeakReference<>(frame));
        }
    }
}
