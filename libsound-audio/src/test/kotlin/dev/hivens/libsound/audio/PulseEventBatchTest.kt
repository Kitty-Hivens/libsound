package dev.hivens.libsound.audio

import dev.hivens.libsound.StreamDirection
import dev.hivens.libsound.audio.pulse.PulseEventBatch
import dev.hivens.libsound.audio.pulse.PulseEventBatch.Kind
import dev.hivens.libsound.audio.pulse.PulseEventBatch.Outcome
import dev.hivens.libsound.audio.pulse.PulseStreamHandle
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PulseEventBatchTest {

    private val a = PulseStreamHandle(StreamDirection.PLAYBACK, 7)
    private val b = PulseStreamHandle(StreamDirection.PLAYBACK, 8)

    /** The same index on the other facility, which is a different stream. */
    private val aCapture = PulseStreamHandle(StreamDirection.CAPTURE, 7)

    private fun told(vararg events: Pair<PulseStreamHandle, Kind>) =
        PulseEventBatch.reduce(events.map { PulseEventBatch.Event(it.first, it.second) })
            .map { it.handle to it.outcome }

    @Test
    fun `a drag is one change`() {
        // Sixty events a second from somebody dragging a slider, all about one
        // stream, are one read and one thing to tell.
        told(*Array(60) { a to Kind.CHANGE }) shouldBe listOf(a to Outcome.CHANGED)
    }

    @Test
    fun `a stream that appeared and then changed is told as appeared`() {
        told(a to Kind.NEW, a to Kind.CHANGE, a to Kind.CHANGE) shouldBe listOf(a to Outcome.APPEARED)
        // And a change ahead of its own NEW, which the server does not send but a
        // reduction should not turn into two outcomes.
        told(a to Kind.CHANGE, a to Kind.NEW) shouldBe listOf(a to Outcome.APPEARED)
    }

    @Test
    fun `a removal ends the run and is told once`() {
        told(a to Kind.CHANGE, a to Kind.REMOVE, a to Kind.REMOVE) shouldBe
            listOf(a to Outcome.CHANGED, a to Outcome.GONE)
    }

    @Test
    fun `an index removed and used again keeps both halves`() {
        // A subscriber holding the first stream has to hear that it went, and
        // then about the one that took its index.
        told(a to Kind.REMOVE, a to Kind.NEW, a to Kind.CHANGE) shouldBe
            listOf(a to Outcome.GONE, a to Outcome.APPEARED)
    }

    @Test
    fun `streams keep the order they were first mentioned in`() {
        told(b to Kind.CHANGE, a to Kind.NEW, b to Kind.CHANGE, a to Kind.REMOVE) shouldBe
            listOf(b to Outcome.CHANGED, a to Outcome.APPEARED, a to Outcome.GONE)
    }

    @Test
    fun `the two facilities are never merged`() {
        told(a to Kind.CHANGE, aCapture to Kind.CHANGE) shouldBe
            listOf(a to Outcome.CHANGED, aCapture to Outcome.CHANGED)
    }

    @Test
    fun `an empty batch tells nothing`() {
        PulseEventBatch.reduce(emptyList()) shouldBe emptyList()
    }
}
