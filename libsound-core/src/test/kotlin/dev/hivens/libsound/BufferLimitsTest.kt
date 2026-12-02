package dev.hivens.libsound

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class BufferLimitsTest {

    @Test
    fun `a depth inside the range is taken exactly`() {
        BufferLimits.hold(BufferLimits.MIN_NANOS) shouldBe BufferLimits.MIN_NANOS
        BufferLimits.hold(123_000_000L) shouldBe 123_000_000L
        BufferLimits.hold(BufferLimits.MAX_NANOS) shouldBe BufferLimits.MAX_NANOS
    }

    @Test
    fun `a depth outside the range is moved to its edge`() {
        BufferLimits.hold(1L) shouldBe BufferLimits.MIN_NANOS
        BufferLimits.hold(Long.MAX_VALUE) shouldBe BufferLimits.MAX_NANOS
    }

    @Test
    fun `zero and below name no depth, so the profile applies`() {
        // Each backend used to floor these on its own terms, one frame here and
        // a whole ring there, so one config asked four backends for four
        // different buffers.
        BufferLimits.hold(0L) shouldBe null
        BufferLimits.hold(-40_000_000L) shouldBe null
        val config = SinkConfig(applicationName = "Example", latency = LatencyProfile.LOW, bufferNanos = 0L)
        config.effectiveBufferNanos shouldBe null
        config.targetNanos shouldBe LatencyProfile.LOW.targetNanos
    }

    @Test
    fun `both configs follow the same rule`() {
        SinkConfig(applicationName = "Example", bufferNanos = Long.MAX_VALUE).targetNanos shouldBe BufferLimits.MAX_NANOS
        SourceConfig(applicationName = "Example", bufferNanos = Long.MAX_VALUE).targetNanos shouldBe BufferLimits.MAX_NANOS
        SourceConfig(applicationName = "Example", bufferNanos = -1L).targetNanos shouldBe LatencyProfile.BALANCED.targetNanos
    }

    @Test
    fun `the range takes every profile, so no named target is ever corrected`() {
        LatencyProfile.entries.forEach { profile ->
            BufferLimits.hold(profile.targetNanos) shouldBe profile.targetNanos
        }
    }

    @Test
    fun `the requested number is kept as given, so a config still reads back what was written`() {
        val config = SinkConfig(applicationName = "Example", bufferNanos = 1L)
        config.bufferNanos shouldBe 1L
        config.effectiveBufferNanos shouldBe BufferLimits.MIN_NANOS
    }
}
