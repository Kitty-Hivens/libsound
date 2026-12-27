package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.Capability
import dev.hivens.libsound.MediaRole
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.VolumeGroup
import dev.hivens.libsound.audio.pipewire.PipeWireBackend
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

/**
 * An application's sliders, as the desktop has them.
 *
 * Every volume is read with the graph's own tools and moved with them, since a
 * sink that is asked answers with what it believes.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PipeWireVolumeGroupTest {

    /** Of this run alone: the session manager remembers a slider for good. */
    private val application = "dev.hivens.libsound.test.${System.nanoTime()}"
    private val music = VolumeGroup("music", "Music $application")
    private val sounds = VolumeGroup("sounds", "Sounds $application")
    private val shape = AudioFormat(48_000, 2)
    private val silence = ByteArray(4_800 * shape.bytesPerFrame)
    private val opened = mutableListOf<AutoCloseable>()

    @BeforeEach
    fun gate() {
        val answers = PipeWireBackend.connectOrNull(APP_NAME)?.also { it.close() } != null
        AudioTestGate.require("pipewire", answers, "no PipeWire graph reachable")
    }

    /** Every stream here has [application] in its name, and is put back while it is there to be. */
    @AfterEach
    fun close() {
        try {
            if (opened.isNotEmpty()) GraphNode.leaveAtFull(application)
        } finally {
            opened.asReversed().forEach { runCatching { it.close() } }
        }
    }

    /** A backend of its own, which is what the next start of the application is. */
    private fun backend(): AudioBackend = checkNotNull(PipeWireBackend.connectOrNull(APP_NAME)).also(opened::add)

    private fun AudioBackend.sink(
        group: VolumeGroup,
        playing: String = group.name,
        role: MediaRole = MediaRole.MUSIC,
    ): AudioSink = createSink(
        SinkConfig(APP_NAME, applicationId = application, mediaName = playing, mediaRole = role, volumeGroup = group),
    ).also(opened::add)

    private fun AudioSink.play() = apply {
        open(shape)
        repeat(3) { write(silence, 0, silence.size) }
    }

    @Test
    fun `a group's volume is the slider the desktop shows`() {
        val backend = backend()
        (Capability.VOLUME_GROUPS in backend.capabilities) shouldBe true
        val sink = backend.sink(music)
        sink.setVolume(0.25f)
        sink.play()
        Slider.shouldBe(music.name, 0.25f, 0.25f)
        sink.setVolume(0.5f)
        Slider.shouldBe(music.name, 0.5f, 0.5f)
    }

    @Test
    fun `a slider moved in the desktop's mixer is heard, and one moved here is not reported back`() {
        val sink = backend().sink(music).play()
        val heard = CopyOnWriteArrayList<Float>()
        val stop = sink.onVolumeChanged(heard::add)

        sink.setVolume(0.8f)
        Slider.move(music.name, 0.3f, 0.3f)
        eventually("the slider's new place") { sink.volume().isAbout(0.3f) }
        eventually("the handler") { heard.lastOrNull()?.isAbout(0.3f) == true }
        withClue("heard $heard") { heard.size shouldBe 1 }

        stop()
        // Told after the first would have been, so its answer is the wait.
        val last = CopyOnWriteArrayList<Float>()
        sink.onVolumeChanged(last::add)
        Slider.move(music.name, 0.6f, 0.6f)
        eventually("the handler that stayed") { last.lastOrNull()?.isAbout(0.6f) == true }
        withClue("heard $heard after unsubscribing") { heard.size shouldBe 1 }
    }

    @Test
    fun `where a person left the slider is where the next stream starts`() {
        val backend = backend()
        val sink = backend.sink(music)
        sink.setVolume(0.8f)
        sink.play()
        Slider.move(music.name, 0.3f, 0.6f)
        eventually("the slider's new place") { sink.volume().isAbout(0.6f) }
        sink.play()
        withClue("a reopen") { Slider.shouldBe(music.name, 0.3f, 0.6f) }
        sink.close()

        withClue("the next sink of the group") {
            val next = backend.sink(music).play()
            Slider.shouldBe(music.name, 0.3f, 0.6f)
            next.close()
        }
        withClue("the next start of the application") {
            val later = backend().sink(music).play()
            eventually("the remembered slider") { later.volume().isAbout(0.6f) }
            Slider.shouldBe(music.name, 0.3f, 0.6f)
        }
    }

    @Test
    fun `a slider past full stays there over a reopen`() {
        val sink = backend().sink(music)
        // Somewhere else first, or full is what a move nobody heard looks like.
        sink.setVolume(0.5f)
        sink.play()
        Slider.move(music.name, 1.5f, 1.5f)
        eventually("the slider's new place") { sink.volume() == 1f }
        sink.play()
        Slider.shouldBe(music.name, 1.5f, 1.5f)
    }

    @Test
    fun `a slider moved on a stream that was stopped before it ran is a person's, and stays when it runs`() {
        val sink = backend().sink(music)
        sink.setVolume(0.8f)
        val volumes = CopyOnWriteArrayList<Float>()
        val mutes = CopyOnWriteArrayList<Boolean>()
        sink.onVolumeChanged(volumes::add)
        sink.onMutedChanged(mutes::add)
        sink.open(shape)
        sink.stop()
        Slider.shouldBe(music.name, 0.8f, 0.8f)

        Slider.move(music.name, 0.3f, 0.6f)
        Slider.press(music.name, true)
        eventually("the slider's new place") { sink.volume().isAbout(0.6f) }
        eventually("the mute") { sink.isMuted() }
        sink.start()
        repeat(3) { sink.write(silence, 0, silence.size) }
        eventually("the stream to run") { sink.framePosition() > 0 }
        Slider.shouldBe(music.name, 0.3f, 0.6f)
        Slider.shouldBeMuted(music.name, true)
        withClue("heard $volumes") { volumes.size shouldBe 1 }
        mutes.shouldContainExactly(true)
    }

    @Test
    fun `a group's mute is the one beside the slider, and leaves the slider where it is`() {
        val sink = backend().sink(music)
        sink.setVolume(0.5f)
        sink.play()
        Slider.move(music.name, 0.5f, 0.5f)
        sink.setMuted(true)
        Slider.shouldBeMuted(music.name, true)
        Slider.shouldBe(music.name, 0.5f, 0.5f)
        sink.volume() shouldBe 0.5f
        sink.play()
        withClue("a reopen") { Slider.shouldBeMuted(music.name, true) }
        sink.setMuted(false)
        Slider.shouldBeMuted(music.name, false)
        Slider.shouldBe(music.name, 0.5f, 0.5f)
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
        Slider.press(music.name, true)
        eventually("the mute") { sink.isMuted() }
        eventually("the handler") { heard.isNotEmpty() }
        heard.shouldContainExactly(true)

        stop()
        // Told after the first would have been, so its answer is the wait.
        val last = CopyOnWriteArrayList<Boolean>()
        sink.onMutedChanged(last::add)
        Slider.press(music.name, false)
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
        Slider.shouldBeMuted("two ${music.name}", true)
        two.isMuted() shouldBe true
        Slider.press("two ${music.name}", false)
        Slider.shouldBeMuted("one ${music.name}", false)
        one.isMuted() shouldBe false
        val other = backend.sink(sounds).play()
        other.setMuted(true)
        Slider.shouldBeMuted("one ${music.name}", false)
    }

    @Test
    fun `a mute a person left is there at the next start, and nobody here takes it off`() {
        val first = backend().sink(music).play()
        Slider.press(music.name, true)
        eventually("the mute") { first.isMuted() }
        first.close()

        val later = backend().sink(music)
        val heard = CopyOnWriteArrayList<Boolean>()
        later.onMutedChanged(heard::add)
        later.play()
        eventually("the remembered mute") { later.isMuted() }
        Slider.shouldBeMuted(music.name, true)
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
        alone.setVolume(0.3f)
        alone.play()
        alone.setMuted(true)
        alone.play()
        withClue("muted here, and opened again") {
            alone.isMuted() shouldBe true
            alone.volume() shouldBe 0.3f
            Slider.shouldBe(name, 1f, 1f, beside = 0.3f)
            Slider.shouldBeMuted(name, false)
        }

        Slider.press(name, true)
        alone.setMuted(false)
        alone.play()
        withClue("muted by a person, let be heard here, and opened again") { Slider.shouldBeMuted(name, true) }
        alone.isMuted() shouldBe false
        heard.shouldBeEmpty()
    }

    @Test
    fun `a group of notifications turned down leaves everybody else's where they were`() {
        val everybody = "Somebody else's $application"
        val theirs = backend().createSink(
            SinkConfig("somebody else", mediaName = everybody, mediaRole = MediaRole.NOTIFICATION),
        ).also(opened::add)
        theirs.play()
        val before = Slider.of(everybody)

        val ours = backend().sink(sounds, role = MediaRole.NOTIFICATION)
        ours.setVolume(0.2f)
        ours.play()
        Slider.shouldBe(sounds.name, 0.2f, 0.2f)
        ours.close()
        theirs.play()
        withClue("the next notification of another application") { Slider.shouldBe(everybody, *before) }

        // And the other way round, where the group is at what it was left at.
        Slider.move(everybody, 0.3f, 0.3f)
        try {
            backend().sink(sounds, role = MediaRole.NOTIFICATION).play()
            Slider.shouldBe(sounds.name, 0.2f, 0.2f)
        } finally {
            Slider.move(everybody, *before)
        }
    }

    @Test
    fun `a stream in no group leaves the slider and the group's volume alone`() {
        val alone = backend().createSink(
            SinkConfig(APP_NAME, applicationId = "$application/${music.id}", mediaName = "Alone $application"),
        ).also(opened::add)
        alone.setVolume(0.3f)
        alone.play()
        Slider.shouldBe("Alone $application", 1f, 1f, beside = 0.3f)
        // On record from here, under the id the group looks for.
        DesktopTools.awaitNoted()
        backend().sink(music).play()
        Slider.shouldBe(music.name, 1f, 1f)
    }

    @Test
    fun `one group's slider is not another's`() {
        val backend = backend()
        backend.sink(music).play()
        Slider.move(music.name, 0.2f, 0.2f)
        val other = backend.sink(sounds).play()
        Slider.shouldBe(sounds.name, 1f, 1f)
        other.volume() shouldBe 1f
        other.setVolume(0.7f)
        Slider.shouldBe(music.name, 0.2f, 0.2f)
    }

    @Test
    fun `two streams of one group have one volume`() {
        val backend = backend()
        val one = backend.sink(music, "one ${music.name}").play()
        val two = backend.sink(music, "two ${music.name}").play()
        one.setVolume(0.5f)
        Slider.shouldBe("two ${music.name}", 0.5f, 0.5f)
        Slider.move("two ${music.name}", 0.3f, 0.15f)
        Slider.shouldBe("one ${music.name}", 0.3f, 0.15f)
        one.volume().isAbout(0.3f) shouldBe true
        two.volume().isAbout(0.3f) shouldBe true
        // The balance alone, which leaves the volume where it is.
        Slider.move("one ${music.name}", 0.15f, 0.3f)
        Slider.shouldBe("two ${music.name}", 0.15f, 0.3f)
    }

    @Test
    fun `a volume set here keeps the balance a person gave the stream`() {
        val sink = backend().sink(music).play()
        Slider.move(music.name, 0.4f, 0.8f)
        eventually("the slider's new place") { sink.volume().isAbout(0.8f) }
        sink.setVolume(0.4f)
        Slider.shouldBe(music.name, 0.2f, 0.4f)
        sink.setVolume(0f)
        Slider.shouldBe(music.name, 0f, 0f)
        sink.setVolume(0.6f)
        Slider.shouldBe(music.name, 0.3f, 0.6f)
    }

    private fun eventually(what: String, holds: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            if (holds()) return
            Thread.sleep(20)
        }
        throw AssertionError("never happened: $what")
    }

    private companion object {
        const val APP_NAME = "libsound volume groups"
    }
}

private fun Float.isAbout(other: Float) = abs(this - other) < 0.01f

/** One stream's volumes on the graph, by what the stream says it is playing. */
private object Slider {

    fun move(playing: String, vararg channels: Float) {
        set(playing, "channelVolumes: [ ${channels.joinToString()} ]")
        shouldBe(playing, *channels)
    }

    /** The mute beside the slider, the way a person presses it. */
    fun press(playing: String, muted: Boolean) {
        set(playing, "mute: $muted")
        shouldBeMuted(playing, muted)
    }

    fun of(playing: String): FloatArray {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (true) {
            slidersIn(node(playing)).takeIf { it.isNotEmpty() }?.let { return it }
            if (System.nanoTime() > deadline) throw AssertionError("$playing has no channel volumes")
            Thread.sleep(20)
        }
    }

    fun shouldBeMuted(playing: String, muted: Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while ("\"mute\": $muted" !in node(playing)) {
            if (System.nanoTime() > deadline) throw AssertionError("$playing is not at mute: $muted")
            Thread.sleep(20)
        }
    }

    /** What each channel is at, and the single volume beside them that no mixer shows. */
    fun shouldBe(playing: String, vararg channels: Float, beside: Float = 1f) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (true) {
            val node = node(playing)
            val sliders = slidersIn(node)
            val hidden = checkNotNull(Regex("\"volume\": ([0-9.]+)").find(node)) { "no volume" }.groupValues[1].toFloat()
            val there = sliders.size == channels.size && sliders.indices.all { sliders[it].isAbout(channels[it]) }
            if (there && hidden.isAbout(beside)) return
            if (System.nanoTime() > deadline) {
                throw AssertionError(
                    "$playing is at ${sliders.toList()} times $hidden, not at ${channels.toList()} times $beside",
                )
            }
            Thread.sleep(20)
        }
    }

    /** None for a stream that has only just appeared, where nobody has put any back. */
    private fun slidersIn(node: String): FloatArray =
        checkNotNull(Regex("\"channelVolumes\": \\[([^\\]]*)]").find(node)) { "no channel volumes" }
            .groupValues[1].split(',').filter { it.isNotBlank() }.map { it.trim().toFloat() }.toFloatArray()

    private fun set(playing: String, props: String) {
        val id = checkNotNull(Regex("\"id\": (\\d+)").find(node(playing))) { "a node with no id" }.groupValues[1]
        DesktopTools.run("pw-cli", "set-param", id, "Props", "{ $props }")
    }

    private fun node(playing: String): String = DesktopTools.run("pw-dump").split(Regex("\n  \\{\n")).single {
        "\"PipeWire:Interface:Node\"" in it && "\"media.name\": \"$playing\"" in it
    }
}
