package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioStream
import dev.hivens.libsound.DeviceId
import dev.hivens.libsound.StreamEvent
import dev.hivens.libsound.VolumeMixer
import dev.hivens.libsound.audio.pipewire.PipeWireMixer
import dev.hivens.libsound.audio.pipewire.PipeWireRegistry
import dev.hivens.libsound.audio.pulse.PulseMixer
import dev.hivens.libsound.audio.pulse.PulseStreamHandle
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * What a mixer can still do once it has changed the volume of a program that is
 * stopped, the way Ctrl+Z stops one.
 *
 * On PipeWire such a volume is the program's own to set, and the server reads
 * nothing more from the connection that asked until the program has answered.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
abstract class StoppedProgramContract {

    protected abstract val gate: String

    protected abstract fun openMixer(applicationName: String): VolumeMixer?

    /** Of this case alone, because a server remembers what it is told for good. */
    protected val run = "libsound stopped ${System.nanoTime()}"

    protected lateinit var mixer: VolumeMixer

    private val players = mutableListOf<GraphPlayer>()

    private val device: String by lazy { PulseRow.pactl("get-default-sink").trim() }

    @TempDir
    lateinit var folder: Path

    private val sound: Path by lazy { Files.write(folder.resolve("silence.wav"), twoMinutesOfSilence()) }

    @BeforeEach
    fun open() {
        val opened = openMixer(run)
        AudioTestGate.require(gate, opened != null, "no server to mix for")
        mixer = checkNotNull(opened)
        // On PulseAudio a volume is the server's own affair, and no program is asked.
        Assumptions.assumeTrue("on PipeWire" in PulseRow.pactl("info"), "this server is not PipeWire")
    }

    @AfterEach
    fun close() {
        // Skipped, and on a machine that may have none of the tools below.
        if (!::mixer.isInitialized) return
        players.forEach { it.signal("CONT") }
        mixer.close()
        if (players.isNotEmpty()) PulseRow.leaveAtFull(run)
        players.forEach { it.close() }
        PulseRow.pactl("set-sink-volume", device, "$FULL")
    }

    /** A player whose stream lives in its own process, which one of `pacat`'s does not. */
    protected inner class GraphPlayer(name: String, vararg options: String) : AutoCloseable {
        val name = "$name $run"

        internal val row = PulseRow.playing(this.name)

        private val process = ProcessBuilder(
            listOf("pw-play", "-P", "{ application.name = \"${this.name}\" }") + options + "$sound",
        ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()

        init {
            players += this
            eventually("the row of ${this.name}") { row.isListed() }
        }

        fun signal(what: String) {
            ProcessBuilder("kill", "-$what", "${process.pid()}").start().waitFor()
        }

        override fun close() {
            process.destroyForcibly().waitFor()
        }
    }

    protected fun isOfThisRun(stream: AudioStream): Boolean = run in stream.applicationName.orEmpty()

    protected fun rowOf(player: GraphPlayer): AudioStream? =
        mixer.streams().firstOrNull { it.applicationName == player.name }

    protected fun eventually(what: String, holds: () -> Boolean) {
        val deadline = System.nanoTime() + TIMEOUT_NANOS
        while (!holds()) {
            if (System.nanoTime() > deadline) throw AssertionError("never happened: $what")
            Thread.sleep(20)
        }
    }

    /** Has the mixer change a program that will not answer. */
    private fun silenceAStoppedOne() {
        GraphPlayer("stopped").signal("STOP")
        mixer.hush(which = ::isOfThisRun)
    }

    @Test
    fun `a player that starts after it is heard of, silenced, and can be set by hand`() {
        val events = CopyOnWriteArrayList<StreamEvent>()
        mixer.onStreamsChanged(events::add)
        silenceAStoppedOne()

        val later = GraphPlayer("later")
        later.row.shouldBeMuted(true)
        eventually("the mixer lists it") { rowOf(later) != null }
        eventually("a listener is told of it") {
            events.any { it is StreamEvent.Appeared && it.stream.applicationName == later.name }
        }
        mixer.restoreAll()
        later.row.shouldBeMuted(false)
        mixer.setVolume(checkNotNull(rowOf(later)).id, 0.125f) shouldBe true
        later.row.channelsShouldSettleAt(FULL / 2, FULL / 2)
        withClue("what the mixer itself says of it") { rowOf(later)?.volume shouldBe 0.125f }
    }

    @Test
    fun `a device can still be made, turned down, and given back at the close`() {
        silenceAStoppedOne()
        mixer.createVirtualSink("libsound_stopped_${System.nanoTime()}") shouldNotBe null
        val since = System.nanoTime()
        mixer.setDeviceVolume(DeviceId(device), 0.125f) shouldBe true
        withClue("it waited for the stopped program") {
            (System.nanoTime() - since < TimeUnit.SECONDS.toNanos(1)) shouldBe true
        }
        withClue("turned down") { PulseRow.isAt(deviceVolume(), FULL / 2, FULL / 2) shouldBe true }
        mixer.close()
        withClue("given back") { PulseRow.isAt(deviceVolume(), FULL, FULL) shouldBe true }
    }

    @Test
    fun `an interrupted thread changes a volume and it is given back`() {
        val player = GraphPlayer("player")
        val id = checkNotNull(rowOf(player)).id
        eventually("the player is set up") { mixer.setVolume(id, 1f) }
        Thread.currentThread().interrupt()
        val isSet = mixer.setVolume(id, 0.125f)
        withClue("the thread stays interrupted") { Thread.interrupted() shouldBe true }
        isSet shouldBe true
        mixer.restoreAll()
        player.row.channelsShouldSettleAt(FULL, FULL)
    }

    @Test
    fun `a player linked to nothing can be set by a mixer that has just opened`() {
        // Told to play to nowhere, so no session manager ever links it.
        val player = GraphPlayer("unlinked", "--target", "0")
        Thread.sleep(UNLINKED_MILLIS)
        checkNotNull(openMixer("$run second")).use { fresh ->
            val row = fresh.streams().single { it.applicationName == player.name }
            fresh.setVolume(row.id, 0.125f) shouldBe true
        }
        player.row.channelsShouldSettleAt(FULL, FULL)
    }

    private fun deviceVolume(): String =
        "Volume: " + PulseRow.pactl("get-sink-volume", device).substringAfter("Volume:").lines().first()

    private fun twoMinutesOfSilence(): ByteArray {
        val rate = 8_000
        val bytes = rate * 120 * 4
        return ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray()).putInt(16)
            putShort(1).putShort(2).putInt(rate).putInt(rate * 4).putShort(4).putShort(16)
            put("data".toByteArray()).putInt(bytes)
        }.array()
    }

    protected companion object {
        /** 100 percent, in the numbers of `pactl`. */
        const val FULL = 65_536

        private const val TIMEOUT_NANOS = 15_000_000_000L

        /** Past the time a stream that has just appeared is given to be linked. */
        private const val UNLINKED_MILLIS = 1_500L
    }
}

class PulseStoppedProgramTest : StoppedProgramContract() {

    override val gate = "pulse"

    override fun openMixer(applicationName: String): VolumeMixer? = PulseMixer.openOrNull(applicationName)
}

class PipeWireStoppedProgramTest : StoppedProgramContract() {

    override val gate = "pipewire"

    override fun openMixer(applicationName: String): VolumeMixer? = PipeWireMixer.openOrNull(applicationName)

    @Test
    fun `a connection that is behind another does not take a stream that has just begun for gone`() {
        checkNotNull(PipeWireRegistry.openOrNull("$run writer")).use { writer ->
            // Held up, as on a busy machine, until the stream is known elsewhere.
            val write = writer.loop.locked {
                val player = GraphPlayer("new")
                eventually("the mixer lists it") { rowOf(player) != null }
                StreamWrite(checkNotNull(rowOf(player)).id, listOf(1f, 1f), null)
            }
            val serial = checkNotNull(PulseStreamHandle.parse(write.id)).index.toLong()
            writer.changeStream(serial, write) shouldBe StreamAnswer.TAKEN
        }
    }
}
