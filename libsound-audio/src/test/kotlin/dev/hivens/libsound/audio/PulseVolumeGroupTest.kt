package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.Capability
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.SourceConfig
import dev.hivens.libsound.VolumeGroup
import dev.hivens.libsound.audio.pulse.PulseBackend
import dev.hivens.libsound.audio.pulse.PulseVolumeTurns
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * An application's sliders, as the desktop has them.
 *
 * Every volume is read with `pactl` and moved with it, since a sink that is
 * asked answers with what it believes.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PulseVolumeGroupTest {

    /** Of this run alone: the server remembers a slider for good. */
    private val application = "dev.hivens.libsound.test.${System.nanoTime()}"
    private val music = VolumeGroup("music", "Music $application")
    private val sounds = VolumeGroup("sounds", "Sounds $application")
    private val stereo = AudioFormat(48_000, 2)
    private val opened = mutableListOf<AutoCloseable>()

    @BeforeEach
    fun gate() {
        val answers = PulseBackend.connectOrNull(APP_NAME)?.also { it.close() } != null
        AudioTestGate.require("pulse", answers, "no PulseAudio or PipeWire server reachable")
    }

    /** Every stream here has [application] in its row, and is put back while it is there to be. */
    @AfterEach
    fun close() {
        try {
            if (opened.isNotEmpty()) PulseRow.leaveAtFull(application)
        } finally {
            opened.asReversed().forEach { runCatching { it.close() } }
        }
    }

    /** A backend of its own, which is what the next start of the application is. */
    private fun backend(): AudioBackend = checkNotNull(PulseBackend.connectOrNull(APP_NAME)).also(opened::add)

    private fun AudioBackend.sink(group: VolumeGroup, playing: String? = null): AudioSink = createSink(
        SinkConfig(APP_NAME, applicationId = application, mediaName = playing, volumeGroup = group),
    ).also(opened::add)

    private fun AudioSink.play(shape: AudioFormat = stereo) = apply {
        open(shape)
        val silence = ByteArray(4_800 * shape.bytesPerFrame)
        repeat(3) { write(silence, 0, silence.size) }
    }

    @Test
    fun `a sink and its backend have volume groups, and a source has none`() {
        val backend = backend()
        (Capability.VOLUME_GROUPS in backend.capabilities) shouldBe true
        (Capability.VOLUME_GROUPS in backend.sink(music).capabilities) shouldBe true
        backend.createSource(SourceConfig(APP_NAME)).use {
            (Capability.VOLUME_GROUPS in it.capabilities) shouldBe false
        }
    }

    @Test
    fun `a group's volume is the slider the desktop shows`() {
        val sink = backend().sink(music)
        sink.setVolume(0.25f)
        sink.play()
        PlayingRow.shouldBe(music.name, 0.25f, 0.25f)
        sink.setVolume(0.5f)
        PlayingRow.shouldBe(music.name, 0.5f, 0.5f)
    }

    @Test
    fun `a stream is filed under its group and shown by the group's name`() {
        backend().sink(music).play()
        // Found by the name already, which nobody gave the stream itself.
        val row = PlayingRow.of(music.name)
        withClue(row) {
            ("application.id = \"$application/music\"" in row) shouldBe true
            withClue("a role is what a server mutes music by while a call lasts") {
                Regex("(?m)^\\s*media\\.role =").containsMatchIn(row) shouldBe false
            }
            // pipewire-pulse works this one out by itself and writes it over ours.
            if ("on PipeWire" !in PulseRow.pactl("info")) {
                val key = "sink-input-by-application-id:$application/music"
                ("module-stream-restore.id = \"$key\"" in row) shouldBe true
            }
        }
    }

    @Test
    fun `a slider moved in the desktop's mixer is heard, and one moved here is not reported back`() {
        val sink = backend().sink(music).play()
        val heard = CopyOnWriteArrayList<Float>()
        val stop = sink.onVolumeChanged(heard::add)

        sink.setVolume(0.8f)
        PlayingRow.move(music.name, 0.3f, 0.3f)
        eventually("the slider's new place") { sink.volume().isAbout(0.3f) }
        eventually("the handler") { heard.lastOrNull()?.isAbout(0.3f) == true }
        withClue("heard $heard") { heard.size shouldBe 1 }

        stop()
        // Told after the first would have been, so its answer is the wait.
        val last = CopyOnWriteArrayList<Float>()
        sink.onVolumeChanged(last::add)
        PlayingRow.move(music.name, 0.6f, 0.6f)
        eventually("the handler that stayed") { last.lastOrNull()?.isAbout(0.6f) == true }
        withClue("heard $heard after unsubscribing") { heard.size shouldBe 1 }
    }

    @Test
    fun `where a person left the slider is where the next stream starts`() {
        PulseRow.assumeRemembered()
        val backend = backend()
        val sink = backend.sink(music)
        sink.setVolume(0.8f)
        sink.play()
        PlayingRow.move(music.name, 0.3f, 0.6f)
        eventually("the slider's new place") { sink.volume().isAbout(0.6f) }
        sink.play()
        withClue("a reopen") { PlayingRow.shouldBe(music.name, 0.3f, 0.6f) }
        sink.close()

        withClue("the next sink of the group") {
            val next = backend.sink(music).play()
            PlayingRow.shouldBe(music.name, 0.3f, 0.6f)
            next.close()
        }
        withClue("the next start of the application") {
            val later = backend().sink(music).play()
            eventually("the remembered slider") { later.volume().isAbout(0.6f) }
            PlayingRow.shouldBe(music.name, 0.3f, 0.6f)
        }
    }

    @Test
    fun `a slider past full stays there over a reopen`() {
        val sink = backend().sink(music)
        // Somewhere else first, or full is what a move nobody heard looks like.
        sink.setVolume(0.5f)
        sink.play()
        PlayingRow.move(music.name, 1.5f, 1.5f)
        eventually("the slider's new place") { sink.volume() == 1f }
        sink.play()
        PlayingRow.shouldBe(music.name, 1.5f, 1.5f)
    }

    @Test
    fun `a group's mute is the one beside the slider, and leaves the slider where it is`() {
        val sink = backend().sink(music)
        sink.setVolume(0.5f)
        sink.play()
        PlayingRow.move(music.name, 0.5f, 0.5f)
        sink.setMuted(true)
        PlayingRow.shouldBeMuted(music.name, true)
        PlayingRow.shouldBe(music.name, 0.5f, 0.5f)
        sink.volume() shouldBe 0.5f
        sink.play()
        withClue("a reopen") { PlayingRow.shouldBeMuted(music.name, true) }
        sink.setMuted(false)
        PlayingRow.shouldBeMuted(music.name, false)
        PlayingRow.shouldBe(music.name, 0.5f, 0.5f)
    }

    @Test
    fun `a mute pressed in the desktop's mixer is heard, and one set here is not reported back`() {
        val sink = backend().sink(music)
        sink.setMuted(false)
        sink.play()
        val heard = CopyOnWriteArrayList<Boolean>()
        val stop = sink.onMutedChanged(heard::add)

        sink.setMuted(true)
        sink.setMuted(false)
        PlayingRow.shouldBeMuted(music.name, false)
        PlayingRow.press(music.name, true)
        eventually("the mute") { sink.isMuted() }
        eventually("the handler") { heard.isNotEmpty() }
        heard.shouldContainExactly(true)

        stop()
        // Told after the first would have been, so its answer is the wait.
        val last = CopyOnWriteArrayList<Boolean>()
        sink.onMutedChanged(last::add)
        PlayingRow.press(music.name, false)
        eventually("the handler that stayed") { last.isNotEmpty() }
        last.shouldContainExactly(false)
        withClue("after unsubscribing") { heard.shouldContainExactly(true) }
    }

    @Test
    fun `two streams of one group are muted together, whichever one was`() {
        val backend = backend()
        val one = backend.sink(music, "one ${music.name}")
        one.setMuted(false)
        one.play()
        val two = backend.sink(music, "two ${music.name}").play()
        one.setMuted(true)
        PlayingRow.shouldBeMuted("two ${music.name}", true)
        two.isMuted() shouldBe true
        PlayingRow.press("two ${music.name}", false)
        PlayingRow.shouldBeMuted("one ${music.name}", false)
        one.isMuted() shouldBe false
    }

    @Test
    fun `a mute a person left is there at the next start, and nobody here takes it off`() {
        PulseRow.assumeRemembered()
        val first = backend().sink(music).play()
        PlayingRow.press(music.name, true)
        eventually("the mute") { first.isMuted() }
        first.close()

        val later = backend().sink(music)
        val heard = CopyOnWriteArrayList<Boolean>()
        later.onMutedChanged(heard::add)
        later.play()
        eventually("the remembered mute") { later.isMuted() }
        PlayingRow.shouldBeMuted(music.name, true)
        eventually("the handler, since the application did not know") { heard.isNotEmpty() }
        heard.shouldContainExactly(true)
    }

    @Test
    fun `a mute of a stream in no group shows nowhere, and the one beside its slider is a person's`() {
        val name = "Alone $application"
        val alone = backend().createSink(
            SinkConfig(APP_NAME, applicationId = "$application.alone", mediaName = name),
        ).also(opened::add)
        val heard = CopyOnWriteArrayList<Boolean>()
        alone.onMutedChanged(heard::add)
        alone.setVolume(0.5f)
        alone.play()
        alone.setMuted(true)
        alone.play()
        withClue("muted here, and opened again") {
            alone.isMuted() shouldBe true
            alone.volume() shouldBe 0.5f
            PlayingRow.shouldBe(name, 0.5f, 0.5f)
            PlayingRow.shouldBeMuted(name, false)
        }

        PlayingRow.press(name, true)
        alone.setMuted(false)
        PlayingRow.shouldBeMuted(name, true)
        alone.isMuted() shouldBe false
        heard.shouldBeEmpty()

        PulseRow.assumeRemembered()
        alone.play()
        withClue("muted by a person, let be heard here, and opened again") { PlayingRow.shouldBeMuted(name, true) }
    }

    @Test
    fun `an application that turned a stream down comes back to full and not past it`() {
        val sink = backend().sink(music).play()
        PlayingRow.move(music.name, 1.5f, 1.5f)
        sink.setVolume(0.5f)
        PlayingRow.shouldBe(music.name, 0.5f, 0.5f)
        sink.setVolume(1f)
        PlayingRow.shouldBe(music.name, 1f, 1f)
    }

    @Test
    fun `one group's slider is not another's`() {
        val backend = backend()
        backend.sink(music).play()
        PlayingRow.move(music.name, 0.2f, 0.2f)
        val other = backend.sink(sounds).play()
        PlayingRow.shouldBe(sounds.name, 1f, 1f)
        other.volume() shouldBe 1f
        other.setVolume(0.7f)
        PlayingRow.shouldBe(sounds.name, 0.7f, 0.7f)
        PlayingRow.shouldBe(music.name, 0.2f, 0.2f)
    }

    @Test
    fun `two streams of one group have one volume`() {
        val backend = backend()
        val one = backend.sink(music, "one ${music.name}").play()
        val two = backend.sink(music, "two ${music.name}").play()
        one.setVolume(0.5f)
        PlayingRow.shouldBe("two ${music.name}", 0.5f, 0.5f)
        PlayingRow.move("two ${music.name}", 0.3f, 0.15f)
        PlayingRow.shouldBe("one ${music.name}", 0.3f, 0.15f)
        one.volume().isAbout(0.3f) shouldBe true
        two.volume().isAbout(0.3f) shouldBe true
        // The balance alone, which leaves the volume where it is.
        PlayingRow.move("one ${music.name}", 0.15f, 0.3f)
        PlayingRow.shouldBe("two ${music.name}", 0.15f, 0.3f)
    }

    @Test
    fun `a balance changed on its own is no news of the volume`() {
        val sink = backend().sink(music)
        // Not a volume the server's scale gives back exactly.
        sink.setVolume(0.3f)
        sink.play()
        val heard = CopyOnWriteArrayList<Float>()
        sink.onVolumeChanged(heard::add)
        PlayingRow.move(music.name, 0.1f, 0.3f)
        PlayingRow.move(music.name, 0.3f, 0.6f)
        eventually("the volume after it") { heard.lastOrNull()?.isAbout(0.6f) == true }
        withClue("heard $heard") { heard.size shouldBe 1 }
    }

    @Test
    fun `a volume set here keeps the balance a person gave the stream`() {
        val sink = backend().sink(music).play()
        PlayingRow.move(music.name, 0.4f, 0.8f)
        eventually("the slider's new place") { sink.volume().isAbout(0.8f) }
        sink.setVolume(0.4f)
        PlayingRow.shouldBe(music.name, 0.2f, 0.4f)
        sink.setVolume(0f)
        PlayingRow.shouldBe(music.name, 0f, 0f)
        sink.setVolume(0.6f)
        PlayingRow.shouldBe(music.name, 0.3f, 0.6f)
    }

    @Test
    fun `a stereo stream after a mono one of its group plays on both sides`() {
        val backend = backend()
        val mono = backend.sink(sounds)
        mono.setVolume(0.5f)
        mono.play(AudioFormat(48_000, 1))
        PlayingRow.shouldBe(sounds.name, 0.5f)
        mono.close()

        val wide = backend.sink(sounds).play()
        PlayingRow.shouldBe(sounds.name, 0.5f, 0.5f)
        wide.setVolume(0.8f)
        PlayingRow.shouldBe(sounds.name, 0.8f, 0.8f)
    }

    @Test
    fun `a slider dragged quickly stays where it was let go`() {
        val backend = backend()
        val one = backend.sink(music, "one ${music.name}").play()
        backend.sink(music, "two ${music.name}").play()
        val index = PlayingRow.indexOf("two ${music.name}")
        val places = (1..20).map { it * 0.04f }
        val heard = CopyOnWriteArrayList<Float>()
        one.onVolumeChanged(heard::add)

        places.forEach { PlayingRow.send(index, it, it) }
        val last = places.last()
        eventually("the handler") { heard.lastOrNull()?.isAbout(last) == true }
        PlayingRow.shouldBe("one ${music.name}", last, last)
        // An echo taken for a person would have pulled it away by now.
        Thread.sleep(500)
        PlayingRow.shouldBe("one ${music.name}", last, last)
        PlayingRow.shouldBe("two ${music.name}", last, last)
        withClue("heard $heard of $places") {
            heard.all { volume -> places.any { it.isAbout(volume) } } shouldBe true
            heard.zipWithNext().all { (before, after) -> before < after } shouldBe true
        }
    }

    @Test
    fun `a stream in no group hears nothing of its slider`() {
        val alone = backend().createSink(
            SinkConfig(APP_NAME, applicationId = "$application.alone", mediaName = "Alone $application"),
        ).also(opened::add)
        val heard = CopyOnWriteArrayList<Float>()
        alone.onVolumeChanged(heard::add)
        alone.setVolume(0.8f)
        alone.play()
        PlayingRow.move("Alone $application", 0.3f, 0.3f)
        Thread.sleep(200)
        alone.volume() shouldBe 0.8f
        heard.shouldBeEmpty()
    }

    private fun eventually(what: String, holds: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            if (holds()) return
            Thread.sleep(20)
        }
        throw AssertionError("never happened: $what")
    }

    private fun Float.isAbout(other: Float) = abs(this - other) < 0.01f

    private companion object {
        const val APP_NAME = "libsound volume groups"
    }
}

/**
 * Two streams of one group against a server that answers late.
 *
 * Every request and every answer waits its turn, and which side goes next is
 * drawn by lot, so an echo arrives between any two moves of a slider sooner or
 * later. No sound server is needed, and none can be made to do this on demand.
 */
class PulseVolumeTurnsTest {

    @Test
    fun `a slider dragged on one stream moves the other and is never pushed back`() = manyTimes { draw ->
        val room = Room(draw)
        val places = (1..30).map { it * 100 }
        places.forEach {
            room.two.drag(it)
            room.someSteps()
        }
        room.settle()

        room.two.written.shouldBeEmpty()
        room.one.at shouldBe places.last()
        room.two.at shouldBe places.last()
        // Every place told of is one the person went through, in the order they did.
        room.one.told shouldBe room.one.told.distinct().sorted()
        places.containsAll(room.one.told) shouldBe true
        room.one.told.last() shouldBe places.last()
        room.two.told shouldBe room.one.told
    }

    @Test
    fun `a device slider that moves both streams at once is never pushed back`() = manyTimes { draw ->
        // What a server with flat volumes does, where a stream written to alone
        // takes the slider of the device with it.
        val room = Room(draw)
        val places = (1..30).map { it * 100 }.shuffled(draw)
        places.forEach { place ->
            room.one.drag(place)
            room.two.drag(place)
            room.someSteps()
        }
        room.settle()

        room.one.written.shouldBeEmpty()
        room.two.written.shouldBeEmpty()
        room.one.at shouldBe places.last()
        room.two.at shouldBe places.last()
        room.one.told.last() shouldBe places.last()
    }

    @Test
    fun `a mute pressed on one stream is the other's too, and ours is not taken for somebody's`() = manyTimes { draw ->
        val room = Room(draw)
        repeat(40) {
            val muted = draw.nextBoolean()
            when (listOf(null, room.one, room.two).random(draw)) {
                null -> room.group.setMuted(muted)
                room.one -> room.one.press(muted)
                else -> room.two.press(muted)
            }
            if (draw.nextBoolean()) room.group.set(draw.nextInt(1, 100) / 100f)
            room.someSteps()
        }
        room.settle()
        val last = !room.one.muted
        room.group.setMuted(last)
        room.settle()
        val told = room.one.toldMuted.size
        room.one.muted shouldBe last
        room.two.muted shouldBe last

        room.two.press(!last)
        room.settle()
        room.one.muted shouldBe !last
        withClue("once, and not for the application's own before it") { room.one.toldMuted.size shouldBe told + 1 }
        room.group.muted shouldBe !last
    }

    @Test
    fun `a volume set here is not taken for somebody else's`() = manyTimes { draw ->
        val room = Room(draw)
        repeat(30) {
            room.group.set(draw.nextInt(1, 100) / 100f)
            room.group.setMuted(draw.nextBoolean())
            room.someSteps()
        }
        room.group.set(0.5f)
        room.settle()

        room.one.at shouldBe FULL / 2
        room.two.at shouldBe FULL / 2
        room.one.told.shouldBeEmpty()
        room.two.told.shouldBeEmpty()
        room.one.toldMuted.shouldBeEmpty()
        room.two.toldMuted.shouldBeEmpty()
    }

    @Test
    fun `both streams end at one volume whoever moved them, and moves come to an end`() = manyTimes { draw ->
        val room = Room(draw)
        var fromOutside = 0
        repeat(60) {
            val place = draw.nextInt(1, 100) * 100
            val dragged = listOf(null, room.one, room.two).random(draw)
            if (dragged == null) {
                room.group.set(place / FULL.toFloat())
            } else {
                dragged.drag(place)
                fromOutside += 1
            }
            room.someSteps()
        }
        room.settle()

        room.one.at shouldBe room.two.at
        val volume = checkNotNull(room.group.volume)
        (volume * FULL).roundToInt() shouldBe room.one.at
        withClue("${room.moves} moves heard of $fromOutside made") { (room.moves <= fromOutside) shouldBe true }
    }

    @Test
    fun `a stream the server knew nothing of at first is heard once it does`() {
        val asked = mutableListOf<Long>()
        val turns = turns(asked)
        turns.look()
        turns.answer(asked.last())
        turns.levels shouldBe null

        turns.stir()
        val news = turns.hear(asked.last(), intArrayOf(400), muted = true)
        withClue("the volume it came up at") { news.volume shouldBe true }
        withClue("and the mute") { news.mute shouldBe true }
        turns.levels?.toList() shouldBe listOf(400)
    }

    @Test
    fun `a place read before a change of ours is not where the stream is`() {
        val asked = mutableListOf<Long>()
        val turns = turns(asked)
        turns.look()
        turns.hear(asked.last(), intArrayOf(100), muted = false)
        turns.answer(asked.last())

        turns.stir()
        val look = asked.last()
        turns.send(intArrayOf(500))
        turns.hear(look, intArrayOf(300), muted = true).run { volume || mute } shouldBe false
        turns.answer(look)
        turns.waiting shouldBe true
        turns.answer(asked.last())
        turns.waiting shouldBe false
        turns.levels?.toList() shouldBe listOf(500)
    }

    @Test
    fun `an answer about the last stream says nothing of the next`() {
        val asked = mutableListOf<Long>()
        val turns = turns(asked)
        turns.look()
        turns.reset()
        turns.hear(asked.last(), intArrayOf(300), muted = true).run { volume || mute } shouldBe false
        turns.levels shouldBe null
        turns.waiting shouldBe false
    }

    /** Whose requests, looks and changes alike, are written down by number. */
    private fun turns(asked: MutableList<Long>) = PulseVolumeTurns(asked::add) { number, _ -> asked += number }

    private fun manyTimes(body: (Random) -> Unit) {
        for (seed in 1..300) withClue("seed $seed") { body(Random(seed)) }
    }

    /** The two streams, the group they are in, and the way to the server and back. */
    private class Room(private val draw: Random) {
        val group = GroupVolume()
        val up = ArrayDeque<() -> Unit>()
        val down = ArrayDeque<() -> Unit>()
        var moves = 0

        /** Whether the two are in the group, before which a look only says where a stream came up. */
        var opened = false
        val one = Stream(this)
        val two = Stream(this)

        init {
            listOf(one, two).forEach { it.turns.look() }
            settle()
            listOf(one, two).forEach(group::join)
            opened = true
        }

        fun someSteps() = repeat(draw.nextInt(6)) { step() }

        fun settle() {
            var steps = 0
            while (step()) check(++steps < 100_000) { "the two never come to rest" }
        }

        private fun step(): Boolean {
            val next = listOf(up, down).filter { it.isNotEmpty() }.randomOrNull(draw) ?: return false
            next.removeFirst().invoke()
            return true
        }
    }

    /** One stream, as the server has it and as the sink does. A volume of 1 is [FULL]. */
    private class Stream(private val room: Room) : GroupVolume.Member {
        var at = FULL
            private set
        var muted = false
            private set
        val written = mutableListOf<Int>()
        val told = mutableListOf<Int>()
        val toldMuted = mutableListOf<Boolean>()

        val turns: PulseVolumeTurns = PulseVolumeTurns(::look, ::write)

        /** What a person does, straight at the server. */
        fun drag(place: Int) {
            if (place == at) return
            at = place
            room.down += { turns.stir() }
        }

        /** The same person, at the mute. */
        fun press(muted: Boolean) {
            if (muted == this.muted) return
            this.muted = muted
            room.down += { turns.stir() }
        }

        override fun play(volume: Float) = turns.send(intArrayOf((volume * FULL).roundToInt()))

        override fun follow(volume: Float, leader: GroupVolume.Member) = turns.follow(intArrayOf((volume * FULL).roundToInt()))

        override fun moved(volume: Float) {
            told += (volume * FULL).roundToInt()
        }

        override fun mute(muted: Boolean) {
            val number = turns.sendMute(muted) ?: return
            answered(number) { press(muted) }
        }

        override fun muteChanged(muted: Boolean) {
            toldMuted += muted
        }

        private fun look(number: Long) {
            room.up += {
                val found = at
                val mute = muted
                room.down += { answerLook(number, found, mute) }
            }
        }

        private fun write(number: Long, levels: IntArray) {
            written += levels[0]
            answered(number) { drag(levels[0]) }
        }

        /** The answer first and the event after it, as both servers do it. */
        private fun answered(number: Long, change: () -> Unit) {
            room.up += {
                room.down += { turns.answer(number) }
                change()
            }
        }

        private fun answerLook(number: Long, found: Int, mute: Boolean) {
            val news = turns.hear(number, intArrayOf(found), mute)
            if (room.opened && news.volume) {
                room.moves++
                room.group.moved(found / FULL.toFloat(), this)
            }
            if (room.opened && news.mute) room.group.foundMuted(mute, this)
            turns.answer(number)
        }
    }

    private companion object {
        const val FULL = 10_000
    }
}

/** One stream's row in the desktop's mixer, by what the stream says it is playing. */
private object PlayingRow {

    fun of(playing: String): String =
        PulseRow.pactl("list", "sink-inputs").split("Sink Input #").single { "media.name = \"$playing\"" in it }

    fun indexOf(playing: String): String =
        checkNotNull(Regex("^(\\d+)").find(of(playing))) { "a row with no index" }.groupValues[1]

    fun move(playing: String, vararg channels: Float) {
        send(indexOf(playing), *channels)
        shouldBe(playing, *channels)
    }

    /** The mute beside the slider, the way a person presses it. */
    fun press(playing: String, muted: Boolean) {
        PulseRow.pactl("set-sink-input-mute", indexOf(playing), if (muted) "1" else "0")
        shouldBeMuted(playing, muted)
    }

    fun shouldBeMuted(playing: String, muted: Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while ("Mute: ${if (muted) "yes" else "no"}" !in of(playing)) {
            if (System.nanoTime() > deadline) throw AssertionError("$playing is not at mute: $muted")
            Thread.sleep(20)
        }
    }

    fun send(index: String, vararg channels: Float) {
        PulseRow.pactl("set-sink-input-volume", index, *channels.map { "${levelOf(it)}" }.toTypedArray())
    }

    /** What each channel is at, waited for, since one connection hears of another's change a moment later. */
    fun shouldBe(playing: String, vararg channels: Float) {
        val wanted = channels.map(::levelOf).toIntArray()
        val deadline = System.nanoTime() + 5_000_000_000L
        while (true) {
            val row = of(playing)
            if (PulseRow.isAt(row, *wanted)) return
            if (System.nanoTime() > deadline) {
                throw AssertionError("$playing is at ${PulseRow.levelsIn(row)}, not at ${wanted.toList()}")
            }
            Thread.sleep(20)
        }
    }

    /** The server's own scale, whose cube the library's is. */
    private fun levelOf(volume: Float): Int = (cbrt(volume.toDouble()) * 65_536).roundToInt()
}
