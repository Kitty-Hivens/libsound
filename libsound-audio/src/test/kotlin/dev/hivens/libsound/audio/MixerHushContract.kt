package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.AudioStream
import dev.hivens.libsound.DeviceId
import dev.hivens.libsound.Fade
import dev.hivens.libsound.MediaRole
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.VolumeGroup
import dev.hivens.libsound.VolumeMixer
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cbrt
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A hush on a server that is there, held against what the desktop's own tools
 * say of it.
 *
 * The others are players of `pacat`, which are processes of their own. Every one
 * is left at full and unmuted, since the server keeps that for the next stream
 * of its name, and an older session manager for every stream that plays music.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
abstract class MixerHushContract {

    /** What `LIBSOUND_REQUIRE` calls the server this runs against. */
    protected abstract val gate: String

    protected abstract fun openMixer(applicationName: String): VolumeMixer?

    protected abstract fun openBackend(applicationName: String): AudioBackend?

    /** Of this case alone, because a server remembers what it is told for good. */
    protected val run = "libsound hush ${System.nanoTime()}"

    protected lateinit var mixer: VolumeMixer

    private val players = mutableListOf<Player>()

    @BeforeEach
    fun open() {
        val opened = openMixer(run)
        AudioTestGate.require(gate, opened != null, "no server to mix for")
        mixer = checkNotNull(opened)
    }

    @AfterEach
    fun close() {
        if (::mixer.isInitialized) mixer.close()
        if (players.isNotEmpty()) PulseRow.leaveAtFull(run)
        players.forEach { it.quit() }
    }

    /** Somebody else's application, playing silence in a process of its own. */
    protected inner class Player(name: String, role: String? = null) {
        val name = "$name $run"

        internal val row = PulseRow.playing(this.name)

        private val process = ProcessBuilder(
            listOfNotNull("pacat", "--client-name=${this.name}", role?.let { "--property=media.role=$it" }, "/dev/zero"),
        ).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()

        init {
            players += this
            eventually("the row of ${this.name}") { row.isListed() }
        }

        /** The end of a track, with the next one to come in a stream of its own. */
        fun stop() {
            DesktopTools.awaitNoted()
            quit()
            eventually("the row of $name to go") { !row.isListed() }
        }

        fun quit() {
            process.destroyForcibly().waitFor()
        }
    }

    protected fun isOfThisRun(stream: AudioStream): Boolean = run in stream.applicationName.orEmpty()

    /**
     * Past the moment in which a new player is still being set up. A hush turns
     * one of those down at once, whatever its fade, and what is set on it then
     * is not taken for a person's doing.
     */
    private fun awaitSetUp() = Thread.sleep(1_200)

    protected fun eventually(what: String, holds: () -> Boolean) {
        val deadline = System.nanoTime() + TIMEOUT_NANOS
        while (!holds()) {
            if (System.nanoTime() > deadline) throw AssertionError("never happened: $what")
            Thread.sleep(20)
        }
    }

    @Test
    fun `a fade takes somebody's player down through the middle to a mute, and back to its balance and past full`() {
        val player = Player("player")
        player.row.moveChannelsTo(85_196, 32_768)
        awaitSetUp()
        val hush = mixer.hush(fade = Fade(1_500), which = ::isOfThisRun)
        val onTheWay = generateSequence { player.row.channelsUnlessMuted() }.map { it[0] }.toList()
        withClue("on the way down $onTheWay") {
            (onTheWay.distinct().count { it in 10_000..80_000 } >= 3) shouldBe true
            onTheWay.zipWithNext().all { (one, next) -> next <= one } shouldBe true
        }
        hush.close()
        player.row.shouldBeMuted(false)
        withClue("it comes back by a fade as well") { (player.row.channels()[0] < 80_000) shouldBe true }
        player.row.channelsShouldSettleAt(85_196, 32_768)
    }

    @Test
    fun `without a fade a player is at the factor when the call returns, and back when the close does`() {
        val player = Player("player")
        player.row.moveChannelsTo(FULL, FULL / 2)
        val hush = mixer.hush(to = 0.125f, which = ::isOfThisRun)
        player.row.channelsShouldSettleAt(halfOf(FULL), halfOf(FULL / 2))
        player.row.shouldBeMuted(false)
        hush.close()
        player.row.channelsShouldSettleAt(FULL, FULL / 2)
    }

    /**
     * Where a hush to an eighth has a slider that was at [level]. It shows the
     * cube root, so that is half way, less the hair that marks what a hush sets.
     */
    private fun halfOf(level: Int): Int = (level * cbrt(0.125 * StreamChanges.A_HAIR_BELOW)).roundToInt()

    @Test
    fun `a question may ask the mixer for anything, also while somebody else puts everything back`() {
        val player = Player("player")
        awaitSetUp()
        val isAsked = CountDownLatch(1)
        val hushing = CompletableFuture.supplyAsync {
            mixer.hush { stream ->
                isAsked.countDown()
                Thread.sleep(300)
                mixer.setDeviceVolume(DeviceId("no such device"), 0.5f)
                mixer.streams()
                isOfThisRun(stream)
            }
        }
        isAsked.await(10, TimeUnit.SECONDS) shouldBe true
        CompletableFuture.runAsync { mixer.restoreAll() }.get(20, TimeUnit.SECONDS)
        hushing.get(20, TimeUnit.SECONDS).close()
        player.row.shouldBeMuted(false)
        player.row.channelsShouldSettleAt(FULL, FULL)
    }

    @Test
    fun `a person at the mixer during a hush has the last word, for the next track as well`() {
        val moved = Player("moved")
        val unmuted = Player("unmuted")
        val left = Player("left")
        moved.row.moveChannelsTo(60_000, 60_000)
        unmuted.row.moveChannelsTo(50_000, 40_000)
        awaitSetUp()
        val hush = mixer.hush(which = ::isOfThisRun)
        listOf(moved, unmuted, left).forEach { it.row.shouldBeMuted(true) }

        moved.row.moveChannelsTo(30_000, 20_000)
        moved.row.shouldBeMuted(false)
        unmuted.row.press(false)
        unmuted.row.channelsShouldSettleAt(50_000, 40_000)
        unmuted.stop()
        val next = Player("unmuted")
        // Past the moment in which a hush would have it down.
        Thread.sleep(300)
        next.row.isMuted() shouldBe false
        hush.close()
        left.row.shouldBeMuted(false)
        moved.row.channelsShouldSettleAt(30_000, 20_000)
        mixer.restoreAll()
        moved.row.channelsShouldSettleAt(30_000, 20_000)
        left.row.channelsShouldSettleAt(FULL, FULL)
    }

    @Test
    fun `a person who drags a slider in the middle of a fade is not fought over it`() {
        val player = Player("player")
        awaitSetUp()
        mixer.hush(fade = Fade(2_000), which = ::isOfThisRun)
        Thread.sleep(500)
        // Any one of these may come between the look and the write of a step.
        player.row.dragThrough(50_000 downTo 40_000 step 500)
        player.row.channelsShouldSettleAt(40_000, 40_000)
        Thread.sleep(2_000)
        player.row.channelsShouldSettleAt(40_000, 40_000)
        player.row.isMuted() shouldBe false
    }

    @Test
    fun `a player that starts during a hush is silenced, and is at what it was left at afterwards`() {
        val before = Player("player")
        before.row.moveChannelsTo(45_000, 45_000)
        before.stop()
        val left = if (PulseRow.isRemembered()) 45_000 else FULL
        val hush = mixer.hush(which = ::isOfThisRun)
        val player = Player("player")
        player.row.shouldBeMuted(true)
        hush.close()
        player.row.shouldBeMuted(false)
        player.row.channelsShouldSettleAt(left, left)
    }

    @Test
    fun `a player that goes on to its next track during a hush is loud again afterwards`() {
        PulseRow.assumeRemembered()
        val first = Player("player")
        first.row.moveChannelsTo(50_000, 40_000)
        val hush = mixer.hush(to = 0.125f, which = ::isOfThisRun)
        first.row.channelsShouldSettleAt(halfOf(50_000), halfOf(40_000))
        first.stop()
        val second = Player("player")
        second.row.channelsShouldSettleAt(halfOf(50_000), halfOf(40_000))
        hush.close()
        second.row.channelsShouldSettleAt(50_000, 40_000)
    }

    @Test
    fun `a player with no stream when a hush ends is loud again with its next one, and so is one turned down by name`() {
        PulseRow.assumeRemembered()
        val hushed = Player("hushed")
        val lowered = Player("lowered")
        hushed.row.moveChannelsTo(50_000, 40_000)
        val hush = mixer.hush { it.applicationName == hushed.name }
        mixer.setVolume(mixer.streams().single { it.applicationName == lowered.name }.id, 0.125f) shouldBe true
        hushed.row.shouldBeMuted(true)
        lowered.row.channelsShouldSettleAt(FULL / 2, FULL / 2)
        hushed.stop()
        lowered.stop()
        hush.close()
        mixer.restoreAll()

        val next = Player("hushed")
        next.row.channelsShouldSettleAt(50_000, 40_000)
        next.row.shouldBeMuted(false)
        Player("lowered").row.channelsShouldSettleAt(FULL, FULL)
    }

    @Test
    fun `another player with the role of a hushed one is not left silent, whatever the server files by`() {
        val music = Player("music", role = "music")
        val hush = mixer.hush { it.applicationName == music.name }
        music.row.shouldBeMuted(true)
        DesktopTools.awaitNoted()
        val other = Player("other", role = "music")
        other.row.shouldBeMuted(false)
        hush.close()
        listOf(music, other).forEach {
            it.row.shouldBeMuted(false)
            it.row.channelsShouldSettleAt(FULL, FULL)
        }
    }

    @Test
    fun `a mixer that closes in the middle of a fade leaves everybody as they were, for good`() {
        val player = Player("player")
        player.row.moveChannelsTo(60_000, 60_000)
        awaitSetUp()
        mixer.hush(fade = Fade(2_000), which = ::isOfThisRun)
        Thread.sleep(1_000)
        mixer.close()
        player.row.channelsShouldSettleAt(60_000, 60_000)
        Thread.sleep(1_500)
        player.row.channelsShouldSettleAt(60_000, 60_000)
        player.row.isMuted() shouldBe false
    }

    @Test
    fun `a stopped player keeps nobody else silent, and is itself loud again when it goes on`(@TempDir folder: Path) {
        // On PulseAudio a volume is the server's own affair, and no player is asked.
        Assumptions.assumeTrue("on PipeWire" in PulseRow.pactl("info"), "this server is not PipeWire")
        val silence = Files.write(folder.resolve("silence.wav"), twoMinutesOfSilence())
        // More than one behind the stopped one, whichever of them is asked first.
        val players = List(4) { GraphPlayer("$run player $it", silence) }
        try {
            val stopped = players[1]
            val others = players - stopped
            stopped.signal("STOP")
            val hush = mixer.hush(which = ::isOfThisRun)
            others.forEach { it.row.shouldBeMuted(true) }
            hush.close()
            others.forEach { it.row.shouldBeMuted(false) }

            mixer.hush(which = ::isOfThisRun)
            others.forEach { it.row.shouldBeMuted(true) }
            mixer.close()
            others.forEach { it.row.shouldBeMuted(false) }

            stopped.signal("CONT")
            // Past what it was asked before it stopped answering.
            Thread.sleep(1_000)
            players.forEach {
                it.row.shouldBeMuted(false)
                it.row.channelsShouldSettleAt(FULL, FULL)
            }
        } finally {
            players.forEach { it.signal("CONT") }
            PulseRow.leaveAtFull(run)
            players.forEach { it.close() }
        }
    }

    /** A player whose stream lives in its own process, which one of `pacat`'s does not. */
    private inner class GraphPlayer(name: String, sound: Path) : AutoCloseable {
        val row = PulseRow.playing(name)

        private val process = ProcessBuilder("pw-play", "-P", "{ application.name = \"$name\" }", "$sound")
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()

        init {
            eventually("the row of $name") { row.isListed() }
        }

        fun signal(name: String) {
            ProcessBuilder("kill", "-$name", "${process.pid()}").start().waitFor()
        }

        override fun close() {
            process.destroyForcibly().waitFor()
        }
    }

    private fun twoMinutesOfSilence(): ByteArray {
        val rate = 8_000
        val bytes = rate * 120 * 4
        return ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray()).putInt(16)
            putShort(1).putShort(2).putInt(rate).putInt(rate * 4).putShort(4).putShort(16)
            put("data".toByteArray()).putInt(bytes)
        }.array()
    }

    @Test
    fun `our own music goes silent for whoever listens, and neither its slider nor its handlers hear of it`() {
        Assumptions.assumeTrue(
            AudioTestGate.isRequired("$gate-capture") || AudioTestGate.isRequired("pipewire-capture"),
            "records a device this case makes; name pipewire-capture to run it",
        )
        val bus = checkNotNull(mixer.createVirtualSink("libsound_hush_${System.nanoTime()}"))
        val group = VolumeGroup("music", "Music $run")
        val backend = checkNotNull(openBackend(run))
        val heard = CopyOnWriteArrayList<Any>()
        Playing(backend, bus, group).use { music ->
            music.sink.onVolumeChanged(heard::add)
            music.sink.onMutedChanged(heard::add)
            val row = PulseRow.playing(run)
            Ear(bus, "$run ear").use { ear ->
                ear.shouldHear(LOUD)
                // By its role, which the server is not told of a stream in a group.
                mixer.streams().single { it.applicationName == run }.mediaRole shouldBe MediaRole.MUSIC
                val hush = mixer.hush(MediaRole.MUSIC, fade = Fade(300))
                ear.shouldHear(0.0)
                row.isMuted() shouldBe false
                row.channelsShouldSettleAt(FULL, FULL)
                music.sink.volume() shouldBe 1f
                hush.close()
                ear.shouldHear(LOUD)
                mixer.hush(MediaRole.MUSIC, to = 0.5f)
                ear.shouldHear(LOUD / 2)
                mixer.restoreAll()
                ear.shouldHear(LOUD)
            }
        }
        heard.shouldBeEmpty()
        backend.close()
    }

    /** A sink with a tone on it, written from one array over and over. */
    protected class Playing(backend: AudioBackend, device: DeviceId, group: VolumeGroup) : AutoCloseable {
        private val format = AudioFormat(48_000, 2)

        val sink: AudioSink = backend.createSink(
            SinkConfig(
                group.name.substringAfter(' '),
                applicationId = group.name.replace(' ', '.'),
                device = device,
                volumeGroup = group,
                mediaRole = MediaRole.MUSIC,
            ),
        ).also { it.open(format) }

        private val isPlaying = AtomicBoolean(true)

        private val writer = Thread({
            runCatching { while (isPlaying.get()) sink.write(TONE, 0, TONE.size) }
        }, "libsound-hush-suite").apply {
            isDaemon = true
            start()
        }

        override fun close() {
            isPlaying.set(false)
            sink.close()
            writer.join(TimeUnit.SECONDS.toMillis(5))
        }
    }

    protected companion object {
        /** 100 percent, in the numbers of `pactl`. */
        const val FULL = 65_536

        const val LOUD = 0.5

        private const val TIMEOUT_NANOS = 15_000_000_000L

        /** A tenth of a second of 440 Hz, which is a whole number of its waves. */
        private val TONE = ByteArray(4_800 * 4).also { pcm ->
            for (frame in 0 until 4_800) {
                val value = (sin(2 * PI * 440 * frame / 48_000) * LOUD * Short.MAX_VALUE).toInt()
                repeat(2) { channel ->
                    pcm[frame * 4 + channel * 2] = value.toByte()
                    pcm[frame * 4 + channel * 2 + 1] = (value shr 8).toByte()
                }
            }
        }
    }
}
