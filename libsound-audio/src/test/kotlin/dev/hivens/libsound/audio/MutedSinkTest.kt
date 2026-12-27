package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.DeviceId
import dev.hivens.libsound.MediaRole
import dev.hivens.libsound.PcmEncoding
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.SourceConfig
import dev.hivens.libsound.StreamId
import dev.hivens.libsound.VolumeMixer
import dev.hivens.libsound.audio.pipewire.PipeWireBackend
import dev.hivens.libsound.audio.pulse.PulseBackend
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A sink in no volume group with nothing to hear in it, as everybody else has
 * it: muted, or opened and not fed.
 *
 * Its stream is recorded and its volumes are read with the desktop's own tools,
 * since a sink that is asked answers with what it was told.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
abstract class MutedSinkTest {

    /** Of this run alone: a server remembers a volume by the application as well. */
    private val name = "libsound muted sink ${System.nanoTime()}"
    private val stereo = AudioFormat(48_000, 2)
    private val opened = mutableListOf<AutoCloseable>()

    /** Where nobody hears what is played. */
    private val quiet = DeviceId("libsound_muted_${System.nanoTime()}")

    private lateinit var backend: AudioBackend
    private lateinit var mixer: VolumeMixer

    protected abstract fun connect(application: String): AudioBackend

    /** The volumes and the mute the server has for the stream of [application]. */
    protected abstract fun volumesOf(application: String): List<String>

    @BeforeEach
    fun open() {
        backend = connect(name).also(opened::add)
        mixer = checkNotNull(VolumeMixers.open(name)) { "no mixer available" }.also(opened::add)
        mixer.createVirtualSink(quiet.value) shouldBe quiet
    }

    @AfterEach
    fun close() = opened.asReversed().forEach { runCatching { it.close() } }

    @Test
    fun `a muted sink is silent, and as loud as it was once the mute is off`() {
        // Silence is not zero in the second of them.
        for (encoding in listOf(PcmEncoding.S16LE, PcmEncoding.U8)) withClue(encoding.name) {
            val application = "$name $encoding"
            val player = Player(application, encoding)
            val ear = Ear(streamOf(application))
            ear.awaitPeak(TONE)
            player.sink.setMuted(true)
            ear.awaitPeak(0)
            ear.loudestOf(tenths = 5) shouldBe 0
            player.sink.setMuted(false)
            ear.awaitPeak(TONE)
        }
    }

    @Test
    fun `a sink muted before it opens is silent from the start, and so is its next stream`() {
        val player = Player(name, muted = true)
        val first = streamOf(name)
        Ear(first).loudestOf(tenths = 5) shouldBe 0
        player.reopen()
        val ear = Ear(streamOf(name, after = first))
        ear.loudestOf(tenths = 5) shouldBe 0
        player.sink.setMuted(false)
        ear.awaitPeak(TONE)
    }

    @Test
    fun `a sink nobody has fed yet is silent`() {
        for (encoding in listOf(PcmEncoding.S16LE, PcmEncoding.U8)) withClue(encoding.name) {
            val application = "$name unfed $encoding"
            val sink = backend.createSink(SinkConfig(application, mediaRole = ROLE, device = quiet)).also(opened::add)
            sink.open(AudioFormat(stereo.sampleRate, stereo.channels, encoding))
            Ear(streamOf(application)).loudestOf(tenths = 5) shouldBe 0
        }
    }

    @Test
    fun `a mute and the end of one leave the volumes and the mute on the server alone`() {
        val player = Player(name)
        try {
            player.sink.setVolume(0.5f)
            val ear = Ear(streamOf(name))
            ear.awaitPeak(TONE / 2)
            val before = volumesOf(name)
            player.sink.setMuted(true)
            ear.awaitPeak(0)
            volumesOf(name) shouldBe before
            player.sink.setMuted(false)
            ear.awaitPeak(TONE / 2)
            volumesOf(name) shouldBe before
        } finally {
            player.sink.setVolume(1f)
            DesktopTools.awaitNoted()
        }
    }

    @Test
    fun `a sink closed while it is muted leaves the next application of its role as loud as ever`() {
        val player = Player(name)
        val ear = Ear(streamOf(name))
        ear.awaitPeak(TONE)
        player.sink.setMuted(true)
        ear.awaitPeak(0)
        DesktopTools.awaitNoted()
        player.close()

        val somebodyElse = "$name somebody else"
        playWithTheDesktopsOwn(somebodyElse)
        Ear(streamOf(somebodyElse)).awaitPeak(TONE)
    }

    private fun streamOf(application: String, after: StreamId? = null): StreamId {
        val deadline = System.nanoTime() + TIMEOUT_NANOS
        while (System.nanoTime() < deadline) {
            mixer.streams().firstOrNull { it.applicationName == application && it.id != after }?.let { return it.id }
            Thread.sleep(50)
        }
        throw AssertionError("$application has no stream in the mixer")
    }

    /** A player that sets no volume of its own, and so plays at the one the server hands it. */
    private fun playWithTheDesktopsOwn(application: String) {
        val pcm = Files.createTempFile("libsound-muted", ".raw")
        val quarter = quarterSecondOfTone(PcmEncoding.S16LE)
        Files.newOutputStream(pcm).use { out -> repeat(4 * FOREIGN_SECONDS) { out.write(quarter) } }
        val process = ProcessBuilder(
            "pacat", "--client-name=$application", "--property=media.role=${ROLE.wireName}", "--device=${quiet.value}",
            "--format=s16le", "--rate=${stereo.sampleRate}", "--channels=${stereo.channels}", pcm.toString(),
        ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        opened += AutoCloseable {
            process.destroyForcibly().waitFor()
            Files.deleteIfExists(pcm)
        }
    }

    /** A quarter of a second of a tone at half of full, which joins on to itself. */
    private fun quarterSecondOfTone(encoding: PcmEncoding): ByteArray {
        val shape = AudioFormat(stereo.sampleRate, stereo.channels, encoding)
        val frames = shape.sampleRate / 4
        val pcm = ByteBuffer.allocate(frames * shape.bytesPerFrame).order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0 until frames) {
            val value = sin(2.0 * PI * 440.0 * frame / shape.sampleRate) * 0.5
            repeat(shape.channels) {
                if (encoding == PcmEncoding.U8) {
                    pcm.put((value * 128 + 128).roundToInt().toByte())
                } else {
                    pcm.putShort((value * 32_768).roundToInt().toShort())
                }
            }
        }
        return pcm.array()
    }

    /** A sink with a tone going into it, on a device where nobody hears it. */
    private inner class Player(
        application: String,
        private val encoding: PcmEncoding = PcmEncoding.S16LE,
        muted: Boolean = false,
    ) : AutoCloseable {

        val sink = backend.createSink(SinkConfig(application, mediaRole = ROLE, device = quiet))

        @Volatile
        private var playing = false
        private var writer: Thread? = null

        init {
            opened += this
            if (muted) sink.setMuted(true)
            play()
        }

        fun reopen() {
            stop()
            play()
        }

        private fun play() {
            sink.open(AudioFormat(stereo.sampleRate, stereo.channels, encoding))
            val pcm = quarterSecondOfTone(encoding)
            playing = true
            writer = thread(name = "libsound-muted-tone", isDaemon = true) {
                runCatching { while (playing) sink.write(pcm, 0, pcm.size) }
            }
        }

        private fun stop() {
            playing = false
            writer?.join(5_000)
        }

        override fun close() {
            stop()
            sink.close()
        }
    }

    /** A recording of one stream and of nothing beside it. */
    private inner class Ear(stream: StreamId) : AutoCloseable {

        private val source = backend.createSource(
            SourceConfig("$name ear", mediaRole = ROLE, captureStream = stream),
        )
        private val tenth = ByteArray(stereo.sampleRate / 10 * stereo.bytesPerFrame)

        init {
            opened += this
            source.open(stereo)
        }

        /** Reads on until a tenth of a second is as loud as [expected], and where that is nothing, until it is silence. */
        fun awaitPeak(expected: Int) {
            val deadline = System.nanoTime() + TIMEOUT_NANOS
            var peak = peakOfNextTenth()
            while (abs(peak - expected) > expected / 30) {
                if (System.nanoTime() > deadline) throw AssertionError("the stream peaks at $peak and not at $expected")
                peak = peakOfNextTenth()
            }
        }

        fun loudestOf(tenths: Int): Int = (1..tenths).maxOf { peakOfNextTenth() }

        private fun peakOfNextTenth(): Int {
            source.read(tenth, 0, tenth.size)
            val samples = ByteBuffer.wrap(tenth).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            return (0 until samples.limit()).maxOf { abs(samples.get(it).toInt()) }
        }

        override fun close() = source.close()
    }

    private companion object {
        /** Half of full, which is where the tone peaks. */
        const val TONE = 16_384

        /**
         * One that no other suite plays under, so that a volume left behind by
         * one of them is not mistaken for this one's.
         */
        val ROLE = MediaRole.GAME

        const val TIMEOUT_NANOS = 10_000_000_000L

        /** Longer than the case that listens to it. */
        const val FOREIGN_SECONDS = 20
    }
}

class PulseMutedSinkTest : MutedSinkTest() {

    override fun connect(application: String): AudioBackend {
        val backend = PulseBackend.connectOrNull(application)
        AudioTestGate.require("pulse", backend != null, "no PulseAudio or PipeWire server reachable")
        return checkNotNull(backend)
    }

    override fun volumesOf(application: String): List<String> = PulseRow.playing(application).volumesAndMute()
}

class PipeWireMutedSinkTest : MutedSinkTest() {

    override fun connect(application: String): AudioBackend {
        Assumptions.assumeTrue(
            AudioTestGate.isRequired("pipewire-capture"),
            "a fallback here would record the default input, so it runs where pipewire-capture is named",
        )
        val backend = PipeWireBackend.connectOrNull(application)
        AudioTestGate.require("pipewire", backend != null, "no PipeWire graph reachable")
        return checkNotNull(backend)
    }

    override fun volumesOf(application: String): List<String> = GraphNode.ofApplication(application).volumesAndMute()
}
