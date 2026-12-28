package dev.hivens.libsound

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class HushDefaultsTest {

    @Test
    fun `a fade that names no steps takes one for about every 20 ms, and never none`() {
        Fade(1_000).effectiveSteps shouldBe 50
        Fade(30).effectiveSteps shouldBe 1
        Fade(5).effectiveSteps shouldBe 1
        Fade(0).effectiveSteps shouldBe 1
    }

    @Test
    fun `a number of steps is honoured up to one in 10 ms`() {
        Fade(1_000, steps = 1).effectiveSteps shouldBe 1
        Fade(1_000, steps = 100).effectiveSteps shouldBe 100
        Fade(1_000, steps = 101).effectiveSteps shouldBe 100
        Fade(1_000, steps = Int.MAX_VALUE).effectiveSteps shouldBe 100
        Fade(5, steps = 3).effectiveSteps shouldBe 1
        Fade(Long.MAX_VALUE, steps = Int.MAX_VALUE).effectiveSteps shouldBe Int.MAX_VALUE
        // What was asked for still reads back.
        Fade(1_000, steps = 101).steps shouldBe 101
    }

    @Test
    fun `a fade that is no length, or no number of steps, is refused`() {
        shouldThrow<IllegalArgumentException> { Fade(-1) }
        shouldThrow<IllegalArgumentException> { Fade(1_000, steps = 0) }
    }

    @Test
    fun `a mixer written before there was a hush turns nobody down and closes without a word`() {
        val mixer = OldMixer()
        mixer.hush { true }.use { mixer.changed.shouldBeEmpty() }
        mixer.hush(MediaRole.MUSIC, to = 0.5f, fade = Fade(100)).close()
        mixer.changed.shouldBeEmpty()
    }

    @Test
    fun `a role is asked of every stream like any other question`() {
        val asked = mutableListOf<(AudioStream) -> Boolean>()
        val mixer = object : VolumeMixer by OldMixer() {
            override fun hush(to: Float, fade: Fade?, which: (AudioStream) -> Boolean): Hush {
                asked += which
                return super.hush(to, fade, which)
            }

            override fun hush(role: MediaRole, to: Float, fade: Fade?): Hush = super.hush(role, to, fade)
        }
        mixer.hush(MediaRole.MUSIC)
        val streams = listOf(MediaRole.MUSIC, MediaRole.VIDEO, null).map { AudioStream(StreamId("$it"), null, mediaRole = it) }
        streams.filter(asked.single()).map { it.mediaRole }.shouldContainExactly(MediaRole.MUSIC)
    }

    /** What an implementation of the interface had to have before. */
    private class OldMixer : VolumeMixer {
        val changed = mutableListOf<StreamId>()

        override val capabilities: Capabilities = Capabilities.NONE
        override val isOpen: Boolean = true
        override fun streams(): List<AudioStream> = listOf(AudioStream(StreamId("one"), "player"))
        override fun setVolume(id: StreamId, volume: Float): Boolean = changed.add(id)
        override fun setMuted(id: StreamId, muted: Boolean): Boolean = changed.add(id)
        override fun moveTo(id: StreamId, device: DeviceId): Boolean = false
        override fun setDeviceVolume(device: DeviceId, volume: Float): Boolean = false
        override fun setDeviceMuted(device: DeviceId, muted: Boolean): Boolean = false
        override fun setDefaultDevice(device: DeviceId): Boolean = false
        override fun cards(): List<AudioCard> = emptyList()
        override fun setCardProfile(card: CardId, profile: String): Boolean = false
        override fun setDevicePort(device: DeviceId, port: String): Boolean = false
        override fun createVirtualSink(name: String, channels: Int): DeviceId? = null
        override fun removeVirtualSink(id: DeviceId): Boolean = false
        override fun combineSinks(name: String, devices: List<DeviceId>): DeviceId? = null
        override fun restoreAll() = Unit
        override fun onStreamsChanged(handler: (StreamEvent) -> Unit): () -> Unit = {}
        override fun meter(id: StreamId, handler: (Float) -> Unit): () -> Unit = {}
        override fun close() = Unit
    }
}
