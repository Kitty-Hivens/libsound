package dev.hivens.libsound.audio

import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.VolumeGroup
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** What the sinks of a group share, and the thread that tells of it, with no server in it. */
@Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class GroupVolumesTest {

    @Test
    fun `closing waits for a handler that is running`() {
        val volumes = GroupVolumes()
        val handlers = volumes.handlers()
        val running = CountDownLatch(1)
        val done = AtomicBoolean(false)
        handlers.addVolume {
            running.countDown()
            Thread.sleep(300)
            done.set(true)
        }
        handlers.tellVolume(0.5f)
        running.await(5, TimeUnit.SECONDS) shouldBe true

        volumes.close()
        done.get() shouldBe true
    }

    @Test
    fun `a handler that closes does not wait for itself`() {
        val volumes = GroupVolumes()
        val handlers = volumes.handlers()
        val took = CountDownLatch(1)
        var millis = 0L
        handlers.addMute {
            val started = System.nanoTime()
            volumes.close()
            millis = (System.nanoTime() - started) / 1_000_000
            took.countDown()
        }
        handlers.tellMute(true)
        took.await(5, TimeUnit.SECONDS) shouldBe true
        withClue("$millis ms") { (millis < 1_000) shouldBe true }
    }

    @Test
    fun `nobody is told of anything after a close`() {
        val volumes = GroupVolumes()
        val handlers = volumes.handlers()
        val told = mutableListOf<Float>()
        handlers.addVolume(told::add)
        volumes.close()
        handlers.tellVolume(0.5f)
        Thread.sleep(100)
        told.shouldBeEmpty()
    }

    @Test
    fun `a mute found on one stream reaches the others and is news to everybody once`() {
        val group = GroupVolume()
        val one = Stream()
        val two = Stream()
        group.join(one)
        group.join(two)

        group.foundMuted(true, by = two)
        group.foundMuted(true, by = one)
        group.muted shouldBe true
        one.muted.shouldContainExactly(true)
        withClue("written back to the stream it was found on") { two.muted.shouldBeEmpty() }
        one.told.shouldContainExactly(true)
        two.told.shouldContainExactly(true)
    }

    @Test
    fun `a stream that comes up unmuted is nobody's choice`() {
        val group = GroupVolume()
        val stream = Stream()
        group.join(stream)
        group.foundMuted(false, by = stream)
        withClue("sent to the next stream it would undo a mute the system remembers") { group.muted shouldBe null }
        stream.told.shouldBeEmpty()
    }

    @Test
    fun `a mute of the application's own is told to nobody`() {
        val group = GroupVolume()
        val stream = Stream()
        group.join(stream)
        group.setMuted(true)
        stream.muted.shouldContainExactly(true)
        stream.told.shouldBeEmpty()
    }

    @Test
    fun `a stream in a group goes by the application's id and the group's`() {
        val music = VolumeGroup("music", "Music")
        SinkConfig("Example", applicationId = "com.example", volumeGroup = music).identityOfVolume shouldBe "com.example.music"
        // The name where there is no id. Another string here is every slider people have set, back at full.
        SinkConfig("Example", volumeGroup = music).identityOfVolume shouldBe "Example.music"
        SinkConfig("Example", applicationId = "com.example").identityOfVolume shouldBe "com.example"
        SinkConfig("Example").identityOfVolume shouldBe null
    }

    /** A stream that does what it is told and writes it down. */
    private class Stream : GroupVolume.Member {
        val muted = mutableListOf<Boolean>()
        val told = mutableListOf<Boolean>()

        override fun play(volume: Float) = Unit

        override fun moved(volume: Float) = Unit

        override fun mute(muted: Boolean) {
            this.muted += muted
        }

        override fun muteChanged(muted: Boolean) {
            told += muted
        }
    }
}
