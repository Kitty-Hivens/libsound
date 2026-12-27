package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSource
import dev.hivens.libsound.Capability
import dev.hivens.libsound.PcmEncoding
import dev.hivens.libsound.SourceConfig
import dev.hivens.libsound.audio.javasound.JavaSoundBackend
import dev.hivens.libsound.audio.javasound.JavaSoundSink
import dev.hivens.libsound.audio.javasound.JavaSoundSource
import dev.hivens.libsound.testing.AudioSourceContract
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.TargetDataLine
import javax.sound.sampled.AudioFormat as JavaAudioFormat
import kotlin.concurrent.thread
import kotlin.math.abs

private fun captureLineAvailable(): Boolean = runCatching {
    AudioSystem.isLineSupported(
        DataLine.Info(TargetDataLine::class.java, JavaAudioFormat(48_000f, 16, 2, true, false)),
    )
}.getOrDefault(false)

/**
 * The gate is its own name, and that is the point.
 *
 * JavaSound captures from whatever the JVM calls the default input, and on a
 * developer's machine that is a microphone in a room. A suite that opened it on
 * every run would be recording people who did not agree to it, so this one skips
 * unless a run names `javasound-capture` in LIBSOUND_REQUIRE. CI names it,
 * because a container's default input is a null sink's monitor and there is no
 * room to record.
 */
private fun gateCapture() {
    AudioTestGate.require(
        "javasound-capture",
        captureLineAvailable() && AudioTestGate.isRequired("javasound-capture"),
        "the JavaSound capture suite opens the default input, so it runs only when a run asks for it",
    )
}

/** The capture contract, against the backend that exists everywhere. */
class JavaSoundSourceContractTest : AudioSourceContract() {

    @BeforeEach
    fun gate() = gateCapture()

    override fun newSource(): AudioSource = JavaSoundSource()
}

class JavaSoundSourceTest {

    private val format = AudioFormat(48_000, 2)

    @BeforeEach
    fun gate() = gateCapture()

    @Test
    fun `a read is paced by the device rather than handed back at once`() {
        // The rule the shared contract cannot check, because a fake produces on
        // command. Only a real line makes a second of audio take a second.
        JavaSoundSource().use { source ->
            source.open(format)
            val half = ByteArray(format.sampleRate / 2 * format.bytesPerFrame)
            val startedAt = System.nanoTime()
            source.read(half, 0, half.size)
            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000
            (elapsedMillis > 250) shouldBe true
            source.framePosition() shouldBeGreaterThan 0L
        }
    }

    @Test
    fun `a source turned down to nothing hands back silence while something plays`() {
        hearing { source, played ->
            playing(played, volume = 1f) {
                source.open(format)
                heardLoudly(source)
                source.setVolume(0f)
                peakOf(source) shouldBe 0
                source.setVolume(1f)
                heardLoudly(source)
            }
        }
    }

    @Test
    fun `a wide output turned down to nothing is silent`() {
        val wide = AudioFormat(48_000, 2, PcmEncoding.S32LE)
        hearing { source, _ ->
            Assumptions.assumeTrue(JavaSoundSink().use { it.accepts(wide) }, "this JVM has no 32-bit output line")
            source.open(format)
            playing(wide, volume = 1f) { heardLoudly(source) }
            playing(wide, volume = 0f) {
                source.flush()
                // Past what the line and the server still held of the loud one.
                peakOf(source, millis = 500)
                peakOf(source) shouldBe 0
            }
        }
    }

    @Test
    fun `an output muted through another sink of its group is silent and comes back as loud`() {
        hearing { source, played ->
            val group = GroupVolume()
            val other = JavaSoundSink(slider = group)
            playing(played, volume = 1f, slider = group) {
                source.open(format)
                heardLoudly(source)
                other.setMuted(true)
                // Past what the line and the server still held of the loud one.
                peakOf(source, millis = 1_000)
                peakOf(source) shouldBe 0
                other.volume() shouldBe 1f
                other.setMuted(false)
                heardLoudly(source)
            }
        }
    }

    private fun hearing(body: (AudioSource, AudioFormat) -> Unit) = JavaSoundSource().use { body(it, format) }

    /** Runs [body] while a sink of the same backend plays a loud square wave. */
    private fun playing(shape: AudioFormat, volume: Float, slider: GroupVolume = GroupVolume(), body: () -> Unit) {
        val wave = ByteBuffer.allocate(shape.sampleRate / 50 * shape.bytesPerFrame).order(ByteOrder.LITTLE_ENDIAN)
        var sample = 0
        while (wave.hasRemaining()) {
            val high = sample++ / shape.channels / 50 % 2 == 0
            if (shape.encoding == PcmEncoding.S32LE) {
                wave.putInt(if (high) Int.MAX_VALUE / 2 else -Int.MAX_VALUE / 2)
            } else {
                wave.putShort(if (high) Short.MAX_VALUE.toInt().div(2).toShort() else (-Short.MAX_VALUE / 2).toShort())
            }
        }
        val running = AtomicBoolean(true)
        JavaSoundSink(slider = slider).use { sink ->
            sink.setVolume(volume)
            sink.open(shape)
            val player = thread { while (running.get()) sink.write(wave.array(), 0, wave.capacity()) }
            try {
                body()
            } finally {
                running.set(false)
                player.join()
            }
        }
    }

    /** Waits for the player to be heard, since the two devices start on their own time. */
    private fun heardLoudly(source: AudioSource) {
        val heard = (1..50).any { peakOf(source) > Short.MAX_VALUE / 8 }
        withClue("the default input does not carry what this JVM plays") { heard shouldBe true }
    }

    private fun peakOf(source: AudioSource, millis: Int = 100): Int {
        val taken = ByteArray(format.sampleRate * millis / 1_000 * format.bytesPerFrame)
        source.read(taken, 0, taken.size)
        val samples = ByteBuffer.wrap(taken).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return (0 until samples.limit()).maxOf { abs(samples.get(it).toInt()) }
    }

    @Test
    fun `the fallback claims nothing it cannot do`() {
        JavaSoundSource().use { source ->
            // The same absences as the output side, and one more: a
            // TargetDataLine reports what is waiting and never what went past
            // unread, so there is no overrun count to offer.
            (Capability.CAPTURE in source.capabilities) shouldBe true
            (Capability.DEVICE_POSITION in source.capabilities) shouldBe true
            (Capability.STREAM_VOLUME in source.capabilities) shouldBe false
            (Capability.STREAM_IDENTITY in source.capabilities) shouldBe false
            (Capability.DEVICE_SELECTION in source.capabilities) shouldBe false
            source.open(format)
            source.overrunFrames() shouldBe 0L
        }
    }

    @Test
    fun `the backend hands out a source and closes it with everything else`() {
        val backend = checkNotNull(JavaSoundBackend.createOrNull())
        val source = backend.createSource(SourceConfig(applicationName = "libsound capture test"))
        source.open(format)
        source.isOpen shouldBe true
        // Closing the backend closes what it handed out, on both sides.
        backend.close()
        source.isOpen shouldBe false
    }
}
