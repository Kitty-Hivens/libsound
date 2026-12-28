package dev.hivens.libsound.audio.pulse

import java.util.concurrent.ConcurrentHashMap

/**
 * Tells a stream somebody has at zero from one whose volume is not known yet.
 *
 * pipewire-pulse lists a stream before it has heard of its volume, and every
 * channel reads zero until then. Recorded, that silence would come back at the
 * next restore, and the server would remember it for the application. The two
 * look the same, so what tells them apart is time: the volume arrives moments
 * after the stream does, and a silence still there [LASTING_NANOS] after the
 * stream was first seen is what somebody chose. It is recorded and put back
 * like any other volume.
 */
internal class PulseSilence(private val nanoTime: () -> Long, private val pause: (Long) -> Unit) {

    private val firstSeen = ConcurrentHashMap<PulseStreamHandle, Long>()

    fun seen(handle: PulseStreamHandle) {
        firstSeen.putIfAbsent(handle, nanoTime())
    }

    fun forget(handle: PulseStreamHandle) {
        firstSeen.remove(handle)
    }

    /** Whether a stream that reads silent may still be one whose volume is not known. */
    fun isInDoubt(handle: PulseStreamHandle): Boolean =
        firstSeen[handle].let { it == null || nanoTime() - it < LASTING_NANOS }

    /**
     * Returns once [reading] says the stream is not silent, or it has been
     * silent for long enough to mean it, or it is gone, for which [reading]
     * answers null.
     */
    fun outwait(handle: PulseStreamHandle, reading: () -> Boolean?) {
        while (reading() == true) {
            seen(handle)
            val since = firstSeen[handle] ?: return
            if (nanoTime() - since >= LASTING_NANOS) return
            pause(POLL_NANOS)
        }
    }

    internal companion object {
        const val LASTING_NANOS = 1_000_000_000L
        const val POLL_NANOS = 20_000_000L
    }
}
