package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.AudioException
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSource
import dev.hivens.libsound.Capabilities
import dev.hivens.libsound.Capability
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.SourceConfig
import dev.hivens.libsound.StreamId
import dev.hivens.libsound.VolumeMixer
import dev.hivens.libsound.audio.pulse.PulseBackend
import dev.hivens.libsound.audio.pulse.PulseContext
import dev.hivens.libsound.audio.pulse.PulseMeter
import dev.hivens.libsound.audio.pulse.PulseSource
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Recording one application's output, and nothing else on the machine.
 *
 * The application recorded here is this suite: it opens a sink of its own,
 * pinned to a null sink it also creates, so the tone is inaudible and the only
 * audio in the recording is the audio this test made. That is also the honest
 * demonstration of what the feature is, which is reading another application's
 * output without that application being told.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PulsePerStreamCaptureTest {

    private val appName = "libsound per-stream capture ${ProcessHandle.current().pid()}"
    private val format = AudioFormat(48_000, 2)

    private var backend: AudioBackend? = null
    private var mixer: VolumeMixer? = null

    @BeforeEach
    fun open() {
        backend = PulseBackend.connectOrNull(appName)
        AudioTestGate.require("pulse", backend != null, "no PulseAudio or PipeWire server")
        mixer = VolumeMixers.open(appName)
        AudioTestGate.require("pulse", mixer != null, "no mixer available")
    }

    @AfterEach
    fun close() {
        mixer?.let { runCatching { it.close() } }
        backend?.let { runCatching { it.close() } }
        mixer = null; backend = null
    }

    private fun tone(): ByteArray {
        val pcm = ByteArray(format.sampleRate / 4 * format.bytesPerFrame)
        for (frame in 0 until format.sampleRate / 4) {
            val value = (sin(2.0 * PI * 440.0 * frame / format.sampleRate) * 0.5 * Short.MAX_VALUE).toInt()
            val at = frame * format.bytesPerFrame
            repeat(format.channels) { channel ->
                pcm[at + channel * 2] = (value and 0xFF).toByte()
                pcm[at + channel * 2 + 1] = ((value shr 8) and 0xFF).toByte()
            }
        }
        return pcm
    }

    @Test
    fun `one application's output is recorded, and nothing else`() {
        (Capability.PER_STREAM_CAPTURE in checkNotNull(backend).capabilities) shouldBe true
        whilePlaying(::recordAndExpectSound)
    }

    /** Runs [body] with the id of a stream of our own, a tone nobody hears. */
    private fun whilePlaying(body: (StreamId) -> Unit) {
        val backend = checkNotNull(backend)
        val mixer = checkNotNull(mixer)
        val quiet = checkNotNull(mixer.createVirtualSink("libsound_capture_target_${ProcessHandle.current().pid()}")) {
            "the server refused a null sink to play into"
        }
        val sink = backend.createSink(SinkConfig(applicationName = appName, device = quiet))
        val playing = AtomicBoolean(true)
        val player = Thread({
            runCatching {
                sink.open(format)
                val pcm = tone()
                while (playing.get()) sink.write(pcm, 0, pcm.size)
            }
        }, "libsound-capture-tone")
        player.isDaemon = true
        player.start()

        try {
            val id = eventually("our own stream in the mixer") {
                mixer.streams().firstOrNull { it.applicationName == appName && it.isOurs }?.id
            }
            body(id)
        } finally {
            playing.set(false)
            player.join(5_000)
            runCatching { sink.close() }
        }
    }

    @Test
    fun `a recording closed while it opens leaves nothing behind`() = whilePlaying { id ->
        val reader = "$appName raced"
        val config = SourceConfig(applicationName = reader, captureStream = id)
        fun source() = checkNotNull(backend).createSource(config)
        val openNanos = source().use {
            val before = System.nanoTime()
            it.open(format)
            System.nanoTime() - before
        }
        // A close at a different moment of each open, from its first line to
        // after its last.
        val raced = (0 until RACES).map { round ->
            val source = RacedSource(source())
            val closer = thread {
                val at = System.nanoTime() + openNanos * round * 5 / (RACES * 4)
                while (System.nanoTime() < at) Thread.onSpinWait()
                source.close()
            }
            runCatching { source.open(format) }
            closer.join()
            source
        }
        raced.count { it.isOpen || it.format != null } shouldBe 0
        withClue("opens that returned on a source that was closed") { raced.count { it.openedClosed } shouldBe 0 }
        eventually<Boolean>("a server without the recordings") {
            true.takeIf { checkNotNull(mixer).streams().none { it.applicationName == reader } }
        }
    }

    /** Notes an open that returned although a close had been and gone. */
    private class RacedSource(private val source: AudioSource) : AudioSource by source {
        @Volatile
        private var closedAt: Long? = null

        var openedClosed = false
            private set

        override fun open(format: AudioFormat) {
            source.open(format)
            openedClosed = closedAt?.let { System.nanoTime() - it > RETURN_NANOS } ?: false
        }

        override fun close() {
            source.close()
            closedAt = System.nanoTime()
        }
    }

    private fun recordAndExpectSound(id: StreamId) {
        val backend = checkNotNull(backend)
        backend.createSource(
            SourceConfig(applicationName = "$appName reader", captureStream = id),
        ).use { source ->
            source.open(format)
            // The target's own output, until it carries sound. Silence would
            // prove nothing, so what is asserted is that real audio arrived:
            // only the stream being recorded is producing any.
            //
            // Read until heard rather than for one fixed window. The recording
            // starts as soon as the mixer lists the stream, and nothing holds it
            // until the player has pushed audio through the null sink, so on a
            // slow runner the first half second is legitimately silence.
            (loudestUntilHeard(source) > SILENCE_THRESHOLD) shouldBe true
        }
    }

    /** The loudest sample read, a tenth of a second at a time, until one is loud or time runs out. */
    private fun loudestUntilHeard(source: AudioSource): Int {
        val tenth = ByteArray(format.sampleRate / 10 * format.bytesPerFrame)
        val deadline = System.nanoTime() + HEAR_TIMEOUT_NANOS
        var loudest = 0
        while (loudest <= SILENCE_THRESHOLD && System.nanoTime() < deadline) {
            source.read(tenth, 0, tenth.size)
            loudest = maxOf(loudest, peakOf(tenth))
        }
        return loudest
    }

    private fun peakOf(pcm: ByteArray): Int = (pcm.indices step 2).maxOf { at ->
        abs(((pcm[at + 1].toInt() shl 8) or (pcm[at].toInt() and 0xFF)).toShort().toInt())
    }

    @Test
    fun `recording a stream that is not there is refused rather than silently empty`() {
        // A source that opened against nothing and handed back silence would be
        // indistinguishable from a quiet application, which is the worst answer
        // available.
        val backend = checkNotNull(backend)
        runCatching {
            backend.createSource(
                SourceConfig(applicationName = appName, captureStream = StreamId("sink-input:999999")),
            )
        }.isFailure shouldBe true
        // And an id from the capture half of the mixer names something that has
        // no output to record.
        runCatching {
            backend.createSource(
                SourceConfig(applicationName = appName, captureStream = StreamId("source-output:1")),
            )
        }.isFailure shouldBe true
    }

    @Test
    fun `a stream that ended before the open is refused, not replaced by another input`() {
        // The id was good when the source was made, which is the ordinary case:
        // an application stops playing between a click and the recording. A
        // server left to itself links the recording to its default input.
        val backend = checkNotNull(backend)
        val mixer = checkNotNull(mixer)
        val quiet = checkNotNull(mixer.createVirtualSink("libsound_ended_${ProcessHandle.current().pid()}")) {
            "the server refused a null sink to play into"
        }
        val name = "$appName ended"
        backend.createSink(SinkConfig(applicationName = name, device = quiet)).use { sink ->
            sink.open(format)
            val pcm = tone()
            sink.write(pcm, 0, pcm.size)
            val id = eventually("the stream in the mixer") {
                mixer.streams().firstOrNull { it.applicationName == name }?.id
            }
            val config = SourceConfig(applicationName = "$appName reader", captureStream = id)
            backend.createSource(config).use { source ->
                sink.close()
                eventually("a mixer without the stream") {
                    true.takeIf { mixer.streams().none { it.id == id } }
                }
                shouldThrow<AudioException> { source.open(format) }
                source.isOpen shouldBe false
            }
        }
    }

    @Test
    fun `a stream that ends while its recording opens is refused by the server`() {
        // The source is told about an input that is not there, which is what a
        // stream ending between the question and the connect leaves it with.
        checkNotNull(PulseContext.connectOrNull("$appName race")).use { context ->
            val config = SourceConfig(applicationName = "$appName race", captureStream = StreamId("sink-input:$NO_INPUT"))
            val monitor = PulseSource.MonitorTarget(aMonitor(), NO_INPUT)
            PulseSource(context, config, Capabilities.of(Capability.CAPTURE)) { monitor }.use { source ->
                shouldThrow<AudioException> { source.open(format) }
                source.isOpen shouldBe false
            }
        }
    }

    @Test
    fun `a meter whose stream has ended is not left listening to another input`() {
        val name = "$appName meter"
        checkNotNull(PulseContext.connectOrNull(name)).use { context ->
            val meter = PulseMeter.openOrNull(context, aMonitor(), NO_INPUT, onPeak = {}, onFailure = {})
            // A meter is not told that it was refused, so there is nothing to
            // wait on. A stream the server keeps is listed well within this.
            Thread.sleep(METER_SETTLE_MILLIS)
            withClue("the server still has a recording for the meter") {
                ("application.name = \"$name\"" in output("pactl", "list", "source-outputs")) shouldBe false
            }
            meter?.close()
        }
    }

    private fun aMonitor(): String = checkNotNull(backend).captureDevices().first { it.isMonitor }.id.value

    @Test
    fun `a stream listed before it reaches a sink is waited for, not refused`() {
        // pipewire-pulse lists a stream as soon as its node is on the graph and
        // links it a moment later, and an id taken from the mixer in between used
        // to be refused as a stream that was not there. The gap is held open here
        // by a player that asks not to be linked, and closed by hand half a
        // second after the capture has started asking.
        val mixer = checkNotNull(mixer)
        requireUnroutedPlayers()
        val quiet = checkNotNull(mixer.createVirtualSink("libsound_unrouted_${ProcessHandle.current().pid()}")) {
            "the server refused a null sink to play into"
        }
        val name = "$appName unrouted"
        val node = "libsound-unrouted-${ProcessHandle.current().pid()}"
        val player = unroutedPlayer(node, name)
        try {
            val id = eventually("the unrouted stream in the mixer") {
                mixer.streams().firstOrNull { it.applicationName == name }?.id
            }
            val linker = Thread({
                Thread.sleep(LINK_DELAY_MILLIS)
                link(node, quiet.value)
            }, "libsound-capture-linker")
            linker.isDaemon = true
            linker.start()
            recordAndExpectSound(id)
            linker.join(5_000)
        } finally {
            player.destroyForcibly()
        }
    }

    @Test
    fun `a stream that never reaches a sink is refused once the wait runs out`() {
        val backend = checkNotNull(backend)
        val mixer = checkNotNull(mixer)
        requireUnroutedPlayers()
        val name = "$appName never routed"
        val player = unroutedPlayer("libsound-never-routed-${ProcessHandle.current().pid()}", name)
        try {
            val id = eventually("the unrouted stream in the mixer") {
                mixer.streams().firstOrNull { it.applicationName == name }?.id
            }
            val started = System.nanoTime()
            runCatching {
                backend.createSource(SourceConfig(applicationName = "$appName reader", captureStream = id))
            }.isFailure shouldBe true
            // Bounded, which is the half a refusal alone does not show: a wait
            // with no end would hang a consumer on a stream held off every device.
            (System.nanoTime() - started < REFUSAL_BOUND_NANOS) shouldBe true
        } finally {
            player.destroyForcibly()
        }
    }

    /**
     * Only pipewire-pulse lists a stream before it is linked, and only its own
     * tools can hold one unlinked, so the two tests above run where both are
     * true. The PipeWire row names the gate, so there a missing tool fails.
     */
    private fun requireUnroutedPlayers() {
        val pipewire = runCatching { output("pactl", "info").contains("on PipeWire") }.getOrDefault(false)
        val tools = listOf("pw-play", "pw-link").all { tool ->
            System.getenv("PATH").orEmpty().split(':').any { dir -> File(dir, tool).canExecute() }
        }
        AudioTestGate.require("pipewire", pipewire && tools, "pipewire-pulse with pw-play and pw-link")
    }

    /** A player the session manager is told to leave alone, playing ten seconds of tone. */
    private fun unroutedPlayer(node: String, name: String): Process {
        val pcm = Files.createTempFile("libsound-unrouted", ".raw")
        val quarter = tone()
        Files.newOutputStream(pcm).use { out -> repeat(UNROUTED_QUARTERS) { out.write(quarter) } }
        pcm.toFile().deleteOnExit()
        return ProcessBuilder(
            "pw-play", "--raw", "--format", "s16", "--rate", "${format.sampleRate}", "--channels", "${format.channels}",
            "-P", "{ node.autoconnect = false, node.name = \"$node\", application.name = \"$name\" }",
            pcm.toString(),
        ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
    }

    private fun link(node: String, sink: String) {
        listOf("FL", "FR").forEach { channel ->
            val exit = ProcessBuilder("pw-link", "$node:output_$channel", "$sink:playback_$channel")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                .waitFor()
            check(exit == 0) { "pw-link refused $node:output_$channel" }
        }
    }

    private fun output(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        process.waitFor()
        return text
    }

    private fun <T : Any> eventually(what: String, produce: () -> T?): T {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            produce()?.let { return it }
            Thread.sleep(50)
        }
        throw AssertionError("never appeared: $what")
    }

    private companion object {
        /** Well above the noise a null sink's monitor carries, which is none. */
        const val SILENCE_THRESHOLD = 1_000

        /** How long a recording may stay silent before the tone counts as missing. */
        const val HEAR_TIMEOUT_NANOS = 10_000_000_000L

        /** Long enough that the capture is certainly asking before the link exists. */
        const val LINK_DELAY_MILLIS = 500L

        /** The backend waits two seconds for a sink, and this leaves room for the round trips. */
        const val REFUSAL_BOUND_NANOS = 6_000_000_000L

        /** Forty quarter seconds of tone, so the player outlives the test that needs it. */
        const val UNROUTED_QUARTERS = 40

        /** An index no server in a test run gets to. */
        const val NO_INPUT = 999_999

        /** Long enough for the server to list a stream it accepted. */
        const val METER_SETTLE_MILLIS = 1_000L

        const val RACES = 40

        /** What an open may take to return once it has looked for a close for the last time. */
        const val RETURN_NANOS = 1_000_000L
    }
}
