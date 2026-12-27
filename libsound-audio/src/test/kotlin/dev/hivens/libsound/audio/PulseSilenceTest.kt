package dev.hivens.libsound.audio

import dev.hivens.libsound.StreamDirection
import dev.hivens.libsound.audio.pulse.PulseSilence
import dev.hivens.libsound.audio.pulse.PulseStreamHandle
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** When a stream that reads zero is taken at its word. */
class PulseSilenceTest {

    private val stream = PulseStreamHandle(StreamDirection.PLAYBACK, 7)

    private var clock = 0L
    private var reads = 0
    private val silence = PulseSilence({ clock }, { clock += it })

    /** How long it was waited until the stream could be read, for one that is silent until [knownAt]. */
    private fun waited(knownAt: Long): Long {
        val before = clock
        silence.outwait(stream) { reads++; clock < knownAt }
        return clock - before
    }

    @Test
    fun `a stream just listed is read again until its volume is known`() {
        val known = 80_000_000L
        val waited = waited(known)
        withClue("waited $waited") { (waited >= known && waited < known + PulseSilence.POLL_NANOS) shouldBe true }
    }

    @Test
    fun `a stream with a volume is read once`() {
        waited(knownAt = 0) shouldBe 0
        reads shouldBe 1
    }

    @Test
    fun `a stream still at zero after the wait is one somebody has at zero`() {
        waited(knownAt = Long.MAX_VALUE) shouldBe PulseSilence.LASTING_NANOS
        // It is known from now on, and the next change to it does not wait.
        waited(knownAt = Long.MAX_VALUE) shouldBe 0
    }

    @Test
    fun `a stream that was there all along is not waited for`() {
        silence.seen(stream)
        clock += PulseSilence.LASTING_NANOS
        waited(knownAt = Long.MAX_VALUE) shouldBe 0
    }

    @Test
    fun `a stream that ends is not waited for`() {
        silence.outwait(stream) { null }
        clock shouldBe 0
    }

    @Test
    fun `a stream that ended is new again under the same number`() {
        silence.seen(stream)
        clock += PulseSilence.LASTING_NANOS
        silence.forget(stream)
        waited(knownAt = Long.MAX_VALUE) shouldBe PulseSilence.LASTING_NANOS
    }
}
