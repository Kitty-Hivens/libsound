package dev.hivens.libsound.audio

import dev.hivens.libsound.Fade
import dev.hivens.libsound.Hush
import dev.hivens.libsound.MediaRole
import dev.hivens.libsound.StreamDirection
import dev.hivens.libsound.StreamId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.floats.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.log10

/**
 * What every mixer has in common when it turns streams down and gives them
 * back, against a server and a clock of this test's own.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class HushTest {

    private val clock = ModelClock()
    private var server = ModelServer(clock)
    private var changes = StreamChanges(server, clock)

    /** A server that differs from the usual one, for the whole of a case. */
    private fun with(server: ModelServer) {
        this.server = server
        changes = StreamChanges(server, clock)
    }

    /** What the server tells a mixer after any change, and the moment the mixer takes for it. */
    private fun hear() {
        changes.stir()
        clock.pass(1)
    }

    private fun shouldBeAt(id: StreamId, vararg level: Float, muted: Boolean = false) {
        withClue("$id") {
            server.row(id).level shouldBe level.toList()
            server.row(id).muted shouldBe muted
        }
    }

    private fun shouldBeSilenced(id: StreamId) = withClue("$id") { server.row(id).muted shouldBe true }

    /** Where a hush to the factor [to] has a stream that was at [before], which is a hair below it. */
    private fun shouldBeDownTo(id: StreamId, to: Float, vararg before: Float) = withClue("$id") {
        server.row(id).muted shouldBe false
        server.row(id).level.size shouldBe before.size
        server.row(id).level.zip(before.toList()).forEach { (now, was) ->
            now / was shouldBe (to * StreamChanges.A_HAIR_BELOW plusOrMinus to / 10_000)
        }
    }

    private fun hushAll(to: Float = 0f, fade: Fade? = null) = changes.hush(to, fade) { true }

    // -- down and back -----------------------------------------------------------

    @Test
    fun `without a fade the streams are down when the call returns, and back when the close does`() {
        val music = server.open("player")
        server.set(music, listOf(1.5f, 0.4f))
        val hush = hushAll(to = 0.5f)
        shouldBeDownTo(music, 0.5f, 1.5f, 0.4f)
        hush.close()
        shouldBeAt(music, 1.5f, 0.4f)
    }

    @Test
    fun `silence is a mute, and leaves the slider where a person can hear nothing of the difference`() {
        val music = server.open("player")
        server.set(music, listOf(1.5f, 0.4f))
        val hush = hushAll()
        shouldBeSilenced(music)
        server.row(music).level.zip(listOf(1.5f, 0.4f)).forEach { (now, before) ->
            now / before shouldBe (StreamChanges.A_HAIR_BELOW plusOrMinus 0.0001f)
        }
        hush.close()
        shouldBeAt(music, 1.5f, 0.4f)
    }

    @Test
    fun `a fade goes down in steps equal in decibels to 60 dB, and then mutes, on time`() {
        val music = server.open("player")
        hushAll(fade = Fade(1_000, steps = 20))
        server.written.shouldBeEmpty()
        clock.pass(1_000)

        val steps = server.written.toList()
        steps.map { it.millis } shouldBe (1..20).map { it * 50L }
        val levels = steps.dropLast(1).map { checkNotNull(it.level)[0] }
        val decibels = levels.map { 20 * log10(it) }
        decibels.zipWithNext().forEach { (one, next) -> next - one shouldBe (-60f / 19 plusOrMinus 0.01f) }
        levels.last() shouldBe (0.001f plusOrMinus 0.000_01f)
        steps.dropLast(1).map { it.muted }.distinct() shouldBe listOf(null)
        steps.last().muted shouldBe true
        shouldBeSilenced(music)
    }

    @Test
    fun `left to the library a fade takes a step for every 20 ms`() {
        server.open("player")
        hushAll(to = 0.1f, fade = Fade(500))
        clock.pass(1_000)
        server.written.size shouldBe 25
        server.written.zipWithNext().map { (one, next) -> next.millis - one.millis }.distinct() shouldBe listOf(20L)
    }

    @Test
    fun `a fade comes back the way it went, unmuted from far down and exact at the end`() {
        val music = server.open("player")
        server.set(music, listOf(0.8f, 0.3f))
        val hush = hushAll(fade = Fade(400, steps = 10))
        clock.pass(400)
        server.written.clear()

        hush.close()
        shouldBeSilenced(music)
        clock.pass(400)
        val first = server.written.first()
        first.muted shouldBe false
        checkNotNull(first.level)[0] shouldBeLessThan 0.8f * 0.002f
        server.written.mapNotNull { it.level?.get(0) }.zipWithNext().forEach { (one, next) -> (next > one) shouldBe true }
        shouldBeAt(music, 0.8f, 0.3f)
    }

    @Test
    fun `a close in the middle of a fade turns round where it is`() {
        val music = server.open("player")
        val hush = hushAll(fade = Fade(1_000, steps = 20))
        clock.pass(500)
        val turned = server.row(music).level[0]
        server.written.clear()
        hush.close()
        clock.pass(1_000)
        val levels = server.written.map { checkNotNull(it.level)[0] }
        (levels.first() > turned) shouldBe true
        levels.zipWithNext().forEach { (one, next) -> (next > one) shouldBe true }
        shouldBeAt(music, 1f, 1f)
    }

    @Test
    fun `a stream somebody had muted is left alone, and stays muted`() {
        listOf(0f, 0.5f).forEach { to ->
            with(ModelServer(clock))
            val music = server.open("player")
            server.set(music, listOf(0.6f, 0.6f), muted = true)
            val hush = hushAll(to, Fade(100))
            clock.pass(200)
            server.written.shouldBeEmpty()
            hush.close()
            clock.pass(200)
            shouldBeAt(music, 0.6f, 0.6f, muted = true)
        }
    }

    @Test
    fun `every volume comes back exactly from every factor, by every fade`() {
        val fades = listOf(Fade(0), Fade(1), Fade(10, steps = 5), Fade(20, steps = 2), Fade(1_000, steps = 1), Fade(1_000))
        val volumes = listOf(listOf(0f, 0f), listOf(1f, 0f), listOf(1.5f, 0.4f), listOf(0.000_01f, 0.000_01f))
        fades.forEach { fade ->
            listOf(0f, 0.000_5f, 0.5f, 1f).forEach { to ->
                volumes.forEach { volume ->
                    with(ModelServer(clock))
                    val music = server.open("player")
                    server.set(music, volume)
                    val hush = hushAll(to, fade)
                    clock.pass(2_000)
                    withClue("$volume to $to by $fade") {
                        server.row(music).muted shouldBe (to == 0f)
                        hush.close()
                        clock.pass(5_000)
                        server.row(music).level shouldBe volume
                        server.row(music).muted shouldBe false
                        changes.outstanding shouldBe 0
                        clock.pending shouldBe 0
                    }
                }
            }
        }
    }

    @Test
    fun `a recording is not turned down, whatever it is asked`() {
        val recording = server.open("recorder", MediaRole.MUSIC, StreamDirection.CAPTURE)
        hushAll()
        shouldBeAt(recording, 1f, 1f)
    }

    // -- the question, which is the caller's own code ----------------------------

    @Test
    fun `a question that throws at the start leaves every stream alone, and nothing open`() {
        val music = server.open("player")
        shouldThrow<IllegalStateException> { changes.hush(0f, null) { error("the caller's own") } }
        changes.stir()
        withClue("it goes on looking") { clock.pending shouldBe 0 }
        server.open("late")
        hear()
        server.asked.shouldBeEmpty()
        shouldBeAt(music, 1f, 1f)
    }

    @Test
    fun `a question that throws about a later stream is a no, and is nothing to whoever closes another hush`() {
        val music = server.open("player")
        val hush = hushAll()
        changes.hush(0f, null) {
            if (it.applicationName == "late") throw NotImplementedError("the caller's own")
            false
        }
        val late = server.open("late")
        hush.close()
        shouldBeAt(music, 1f, 1f)
        hear()
        shouldBeAt(late, 1f, 1f)
    }

    @Test
    fun `a question that waits for a lock of the caller's does not hold up a close made under it`() {
        val real = StreamChanges(server, StreamThread("libsound-hush-test"))
        val theirs = ReentrantLock()
        val isAsked = CountDownLatch(1)
        val isClosed = CountDownLatch(1)
        val music = server.open("player")
        val hush = real.hush(0f, null) {
            if (it.applicationName == "late") {
                isAsked.countDown()
                theirs.withLock { true }
            } else {
                true
            }
        }
        Thread {
            theirs.withLock {
                server.open("late")
                real.stir()
                isAsked.await()
                hush.close()
            }
            isClosed.countDown()
        }.apply { isDaemon = true }.start()
        withClue("the close returned") { isClosed.await(10, TimeUnit.SECONDS) shouldBe true }
        shouldBeAt(music, 1f, 1f)
        real.close()
    }

    @Test
    fun `a question may call the mixer it is asked by`() {
        listOf<(StreamChanges<List<Float>>) -> Unit>(
            { it.setVolume(StreamId("nobody"), 0.5f) },
            { mixer -> mixer.hush(0.5f, null) { true }.close() },
            { it.stir() },
        ).forEach { call ->
            with(ModelServer(clock))
            val music = server.open("player")
            val hush = changes.hush(0f, null) {
                call(changes)
                true
            }
            shouldBeSilenced(music)
            val late = server.open("late")
            hear()
            shouldBeSilenced(late)
            hush.close()
            listOf(music, late).forEach { shouldBeAt(it, 1f, 1f) }
        }
    }

    @Test
    fun `a question that ends every hush, or the mixer, has nobody turned down after it`() {
        listOf("player", "late").forEach { name ->
            listOf<(StreamChanges<List<Float>>) -> Unit>({ it.restoreAll() }, { it.close() }).forEach { end ->
                with(ModelServer(clock))
                val music = server.open("player")
                changes.hush(0f, null) {
                    if (it.applicationName == name) end(changes)
                    true
                }
                val late = server.open("late")
                hear()
                clock.pass(1_000)
                withClue("asked about $name") { listOf(music, late).forEach { shouldBeAt(it, 1f, 1f) } }
            }
        }
    }

    @Test
    fun `what somebody sets while the question is asked is theirs`() {
        val music = server.open("player")
        val hush = changes.hush(0f, null) {
            server.set(music, listOf(0.4f, 0.4f))
            true
        }
        shouldBeAt(music, 0.4f, 0.4f)
        hush.close()
        shouldBeAt(music, 0.4f, 0.4f)
    }

    @Test
    fun `an answer that comes after the end of the stream or of the hush counts for nothing`() {
        lateinit var hush: Hush
        hush = changes.hush(0f, null) {
            if (it.applicationName == "short") server.close(it.id)
            if (it.applicationName == "late") hush.close()
            true
        }
        server.open("short")
        hear()
        val late = server.open("late")
        hear()
        server.asked.shouldBeEmpty()
        shouldBeAt(late, 1f, 1f)
    }

    @Test
    fun `a hush that is closed while another is opened gives back at once`() {
        val music = server.open("player")
        val first = hushAll()
        changes.hush(0.5f, null) {
            first.close()
            shouldBeAt(music, 1f, 1f)
            true
        }
        shouldBeDownTo(music, 0.5f, 1f, 1f)
    }

    @Test
    fun `the next track of a silenced player is not heard before the question about it is answered`() {
        val first = server.open("player")
        hushAll()
        server.close(first)
        server.written.clear()
        val second = server.open("player")
        hear()
        server.written.shouldBeEmpty()
        shouldBeSilenced(second)
    }

    // -- somebody else -----------------------------------------------------------

    @Test
    fun `a person who moves a stream in the middle of a fade keeps it, and it is not written to again`() {
        val music = server.open("player")
        val other = server.open("other")
        val hush = hushAll(fade = Fade(1_000, steps = 20))
        clock.pass(400)
        server.set(music, listOf(0.5f, 0.5f))
        hear()
        server.written.clear()
        clock.pass(1_000)
        server.written.map { it.application }.distinct() shouldBe listOf("other")
        hush.close()
        clock.pass(1_000)
        changes.restoreAll()
        shouldBeAt(music, 0.5f, 0.5f)
        shouldBeAt(other, 1f, 1f)
        server.written.map { it.application }.distinct() shouldBe listOf("other")
    }

    @Test
    fun `a person's change that no event told of is seen by the next step`() {
        val music = server.open("player")
        hushAll(fade = Fade(1_000, steps = 20))
        clock.pass(400)
        server.set(music, listOf(0.5f, 0.5f))
        server.written.clear()
        clock.pass(1_000)
        server.written.shouldBeEmpty()
        shouldBeAt(music, 0.5f, 0.5f)
    }

    @Test
    fun `a person who moves one stream while a step is written to another is not written over`() {
        val first = server.open("other")
        val music = server.open("player")
        hushAll(fade = Fade(1_000, steps = 20))
        clock.pass(400)
        server.afterWrite = { if (it == first) server.set(music, listOf(0.5f, 0.5f)) }
        clock.pass(50)
        server.afterWrite = {}
        clock.pass(1_000)
        shouldBeAt(music, 0.5f, 0.5f)
        shouldBeSilenced(first)
    }

    @Test
    fun `nor is one who does so while a hush or its close is written to another`() {
        listOf(true, false).forEach { isAtTheStart ->
            with(ModelServer(clock))
            val first = server.open("other")
            val music = server.open("player")
            val move = { id: StreamId -> if (id == first) server.set(music, listOf(0.5f, 0.5f)) }
            if (isAtTheStart) server.afterWrite = move
            val hush = hushAll(to = 0.2f)
            if (!isAtTheStart) server.afterWrite = move
            hush.close()
            shouldBeAt(first, 1f, 1f)
            shouldBeAt(music, 0.5f, 0.5f)
        }
    }

    @Test
    fun `a player that somebody has had the last word on is left alone on its next track too`() {
        val music = server.open("player")
        val hush = hushAll()
        clock.pass(5_000)
        server.set(music, muted = false)
        hear()
        server.close(music)
        val next = server.open("player")
        val other = server.open("other")
        hear()
        shouldBeAt(next, 1f, 1f)
        shouldBeSilenced(other)
        hush.close()
        hushAll()
        withClue("by another hush") { shouldBeSilenced(next) }
    }

    @Test
    fun `a mute a person puts on one of two streams of a player is what its next one has`() {
        val first = server.open("player")
        // The one the server remembers, since it was silenced last.
        server.open("player")
        val hush = hushAll()
        clock.pass(5_000)
        server.set(first, muted = false)
        hear()
        server.set(first, muted = true)
        hear()
        server.close(first)
        val third = server.open("player")
        hear()
        hush.close()
        shouldBeAt(third, 1f, 1f, muted = true)
    }

    @Test
    fun `a person who unmutes a silenced stream hears it exactly as it was`() {
        val music = server.open("player")
        server.set(music, listOf(0.7f, 0.2f))
        val hush = hushAll()
        clock.pass(5_000)
        server.set(music, muted = false)
        hear()
        shouldBeAt(music, 0.7f, 0.2f)
        hush.close()
        shouldBeAt(music, 0.7f, 0.2f)
    }

    @Test
    fun `a person who moves the slider of a silenced stream hears it where they put it`() {
        val music = server.open("player")
        val hush = hushAll()
        clock.pass(5_000)
        server.set(music, listOf(0.3f, 0.3f))
        hear()
        shouldBeAt(music, 0.3f, 0.3f)
        hush.close()
        shouldBeAt(music, 0.3f, 0.3f)
    }

    @Test
    fun `a mute pressed on a stream that is only turned down stays, and the volume goes back under it`() {
        val music = server.open("player")
        server.set(music, listOf(0.9f, 0.9f))
        val hush = hushAll(to = 0.2f)
        server.set(music, muted = true)
        hear()
        shouldBeAt(music, 0.9f, 0.9f, muted = true)
        hush.close()
        shouldBeAt(music, 0.9f, 0.9f, muted = true)
    }

    @Test
    fun `what a server rounds is not a person`() {
        listOf<(Float) -> Float>(
            // WirePlumber's six digits, and the 65536 steps of a slider that shows the cube root.
            { (it * 1_000_000).toInt() / 1_000_000f },
            { level -> Math.round(Math.cbrt(level.toDouble()) * 65_536).let { (it / 65_536.0) * (it / 65_536.0) * (it / 65_536.0) }.toFloat() },
        ).forEach { rounding ->
            with(ModelServer(clock, kept = rounding))
            val music = server.open("player")
            server.set(music, listOf(0.61f, 0.23f))
            val before = server.row(music).level
            val hush = hushAll(fade = Fade(1_000))
            repeat(50) {
                clock.pass(20)
                hear()
            }
            shouldBeSilenced(music)
            hush.close()
            repeat(60) {
                clock.pass(20)
                hear()
            }
            server.row(music).level shouldBe before.map(rounding)
        }
    }

    @Test
    fun `a volume restored by name is left where somebody has put it since`() {
        val music = server.open("player")
        changes.setVolume(music, 0.3f) shouldBe true
        changes.setMuted(music, true) shouldBe true
        server.set(music, listOf(0.5f, 0.5f))
        changes.restoreAll()
        shouldBeAt(music, 0.5f, 0.5f)
    }

    // -- streams that come and go ------------------------------------------------

    @Test
    fun `a stream that appears is turned down at once, in the middle of a fade too`() {
        server.open("player")
        val hush = hushAll(to = 0.1f, fade = Fade(1_000))
        clock.pass(300)
        val late = server.open("other")
        hear()
        shouldBeDownTo(late, 0.1f, 1f, 1f)
        hush.close()
        clock.pass(1_000)
        shouldBeAt(late, 1f, 1f)
    }

    @Test
    fun `a stream is not touched before the server is done with it`() {
        val hush = hushAll()
        val late = server.open("player").also { server.row(it).isSettled = false }
        hear()
        clock.pass(30)
        server.written.shouldBeEmpty()
        server.set(late, listOf(0.4f, 0.4f))
        server.row(late).isSettled = true
        clock.pass(30)
        shouldBeSilenced(late)
        hush.close()
        shouldBeAt(late, 0.4f, 0.4f)
    }

    @Test
    fun `what an application sets on its own new stream is where it goes back to, and no reason to let it go`() {
        val hush = hushAll()
        val late = server.open("player")
        hear()
        clock.pass(100)
        server.set(late, listOf(0.6f, 0.6f), muted = false)
        hear()
        shouldBeSilenced(late)
        hush.close()
        shouldBeAt(late, 0.6f, 0.6f)
    }

    @Test
    fun `an application that changes its stream while it is hushed is loud again afterwards`() {
        listOf(0f, 0.2f).forEach { to ->
            with(ModelServer(clock))
            val first = server.open("player")
            server.set(first, listOf(0.8f, 0.6f))
            val hush = hushAll(to)
            server.close(first)
            hear()
            val second = server.open("player")
            hear()
            server.row(second).muted shouldBe (to == 0f)
            hush.close()
            shouldBeAt(second, 0.8f, 0.6f)
        }
    }

    @Test
    fun `an application with no stream when the hush ends gets it back with its next one`() {
        listOf(0f, 0.2f).forEach { to ->
            with(ModelServer(clock))
            val first = server.open("player")
            server.set(first, listOf(0.8f, 0.6f))
            val hush = hushAll(to)
            server.close(first)
            hear()
            hush.close()
            clock.pass(60_000)
            val second = server.open("player")
            hear()
            shouldBeAt(second, 0.8f, 0.6f)
            // And it is over with that. What comes now is a person's.
            clock.pass(60_000)
            server.set(second, muted = true)
            server.close(second)
            hear()
            val third = server.open("player")
            hear()
            shouldBeAt(third, 0.8f, 0.6f, muted = true)
        }
    }

    @Test
    fun `a stream that ends in the middle of a fade leaves nothing quiet behind`() {
        val first = server.open("player")
        val hush = hushAll(fade = Fade(1_000))
        clock.pass(500)
        server.close(first)
        val second = server.open("player")
        hear()
        shouldBeSilenced(second)
        hush.close()
        clock.pass(1_000)
        shouldBeAt(second, 1f, 1f)
    }

    @Test
    fun `two streams that start at once are both given back`() {
        val first = server.open("player")
        val hush = hushAll()
        server.close(first)
        hear()
        hush.close()
        val both = List(2) { server.open("player") }
        hear()
        both.forEach { shouldBeAt(it, 1f, 1f) }
    }

    @Test
    fun `a volume set by name goes with the application to its next stream, and back at the restore`() {
        val first = server.open("player")
        changes.setVolume(first, 0.3f) shouldBe true
        server.close(first)
        hear()
        val second = server.open("player")
        hear()
        shouldBeAt(second, 0.3f, 0.3f)
        changes.restoreAll()
        shouldBeAt(second, 1f, 1f)

        changes.setVolume(second, 0.3f) shouldBe true
        server.close(second)
        hear()
        changes.restoreAll()
        val third = server.open("player")
        hear()
        withClue("a stream that came after the restore") { shouldBeAt(third, 1f, 1f) }
    }

    @Test
    fun `a stream that starts at another volume is not taken for the one that was turned down`() {
        val first = server.open("player")
        val hush = hushAll(to = 0.2f)
        server.close(first)
        hear()
        hush.close()
        val second = server.open("player").also { server.set(it, listOf(0.5f, 0.5f)) }
        hear()
        shouldBeAt(second, 0.5f, 0.5f)
    }

    @Test
    fun `where the server files by role another application is given back what it was handed`() {
        listOf(0f, 0.2f).forEach { to ->
            with(ModelServer(clock, filesByRole = true))
            val first = server.open("player", MediaRole.MUSIC)
            server.set(first, listOf(0.8f, 0.8f))
            val hush = hushAll(to)
            server.close(first)
            hear()
            hush.close()
            val both = List(2) { server.open("another player", MediaRole.MUSIC) }
            hear()
            both.forEach { shouldBeAt(it, 0.8f, 0.8f) }
        }
    }

    @Test
    fun `where the server files by role a player with a mute of ours on record has the volume of another given back too`() {
        with(ModelServer(clock, filesByRole = true))
        val first = server.open("player", MediaRole.MUSIC)
        val hush = hushAll()
        clock.pass(5)
        // Its owner has the last word on it, and the mute is all that was ours.
        server.set(first, listOf(0.45f, 0.45f))
        hear()
        server.close(first)
        val other = server.open("another player", MediaRole.MUSIC)
        hear()
        shouldBeSilenced(other)
        server.close(other)
        val second = server.open("player", MediaRole.MUSIC)
        hear()
        hush.close()
        shouldBeAt(second, 0.45f, 0.45f)
    }

    @Test
    fun `where the server files by role a player is heard again though another with that role has been let go`() {
        // The one that comes last, and the one that was let go with a stream anew.
        listOf("a third player", "player").forEach { name ->
            with(ModelServer(clock, filesByRole = true))
            val first = server.open("player", MediaRole.MUSIC)
            val hush = hushAll()
            clock.pass(5)
            server.set(first, muted = false)
            hear()
            server.close(first)
            val second = server.open("another player", MediaRole.MUSIC)
            hear()
            shouldBeSilenced(second)
            server.close(second)
            val last = server.open(name, MediaRole.MUSIC)
            hear()
            hush.close()
            withClue(name) { shouldBeAt(last, 1f, 1f) }
        }
    }

    @Test
    fun `where the server files by role a player that starts in the middle of another's fade is not left part of the way`() {
        listOf(true, false).forEach { isOnTheWayDown ->
            with(ModelServer(clock, filesByRole = true))
            server.open("player", MediaRole.MUSIC)
            val hush = hushAll(fade = Fade(1_000, steps = 20))
            if (!isOnTheWayDown) {
                clock.pass(5_000)
                hush.close()
            }
            clock.pass(310)
            val other = server.open("another player", MediaRole.MUSIC).also { server.row(it).isSettled = false }
            hear()
            // Two more steps before the server is done with the new stream.
            clock.pass(100)
            server.row(other).isSettled = true
            hear()
            hush.close()
            clock.pass(5_000)
            withClue("on the way down: $isOnTheWayDown") { shouldBeAt(other, 1f, 1f) }
        }
    }

    @Test
    fun `a step of a fade that was over before a player started is nothing it can have been handed`() {
        val music = server.open("player", MediaRole.MUSIC)
        changes.hush(0f, Fade(1_000, steps = 20)) { it.applicationName == "player" }
        clock.pass(100)
        val step = server.row(music).level
        // By a person, to the digit, and remembered for this application alone.
        val before = server.open("other", MediaRole.MUSIC)
        server.set(before, step)
        server.close(before)
        clock.pass(500)
        val next = server.open("other", MediaRole.MUSIC)
        hear()
        server.row(next).level shouldBe step
        changes.restoreAll()
        server.row(next).level shouldBe step
    }

    @Test
    fun `what a person has another application with the role at is not taken for ours`() {
        // The factor itself, the last step of a fade, and what a mute is hidden under.
        listOf(0.125f to 0.125f, 0f to 0.001f, 0f to 0.997f).forEach { (to, theirs) ->
            with(ModelServer(clock))
            val before = server.open("other", MediaRole.MUSIC)
            server.set(before, listOf(theirs, theirs))
            server.close(before)
            server.open("player", MediaRole.MUSIC)
            val hush = changes.hush(to, Fade(800)) { it.applicationName == "player" }
            clock.pass(2_000)
            val next = server.open("other", MediaRole.MUSIC)
            hear()
            shouldBeAt(next, theirs, theirs)
            hush.close()
            clock.pass(2_000)
            shouldBeAt(next, theirs, theirs)
        }
    }

    @Test
    fun `nor is what they set on it long after the hush`() {
        val first = server.open("player", MediaRole.MUSIC)
        val hush = hushAll(to = 0.125f)
        server.close(first)
        hear()
        hush.close()
        clock.pass(3_600_000)
        val other = server.open("other", MediaRole.MUSIC)
        hear()
        clock.pass(60_000)
        server.set(other, listOf(0.125f, 0.125f))
        hear()
        server.close(other)
        val next = server.open("other", MediaRole.MUSIC)
        hear()
        shouldBeAt(next, 0.125f, 0.125f)
    }

    @Test
    fun `a mute a person left on another application with the same role is theirs`() {
        val theirs = server.open("another player", MediaRole.MUSIC)
        server.set(theirs, muted = true)
        server.close(theirs)
        val music = server.open("player", MediaRole.MUSIC)
        val hush = hushAll()
        val later = server.open("another player", MediaRole.MUSIC)
        hear()
        hush.close()
        shouldBeAt(music, 1f, 1f)
        shouldBeAt(later, 1f, 1f, muted = true)
    }

    @Test
    fun `a mixer that closes reaches the stream a player has only just gone on to`() {
        listOf(true, false).forEach { isSettled ->
            with(ModelServer(clock))
            val first = server.open("player")
            hushAll(to = 0.2f)
            server.close(first)
            val second = server.open("player").also { server.row(it).isSettled = isSettled }
            val other = server.open("other").also {
                server.set(it, listOf(0.6f, 0.6f))
                server.row(it).isSettled = false
            }
            changes.stir()
            changes.close()
            withClue("settled: $isSettled") { shouldBeAt(second, 1f, 1f) }
            withClue("one that is at nothing from here") { shouldBeAt(other, 0.6f, 0.6f) }
        }
    }

    @Test
    fun `a mixer that closes waits for a stream that is about to be handed the quiet volume, a moment and no longer`() {
        listOf(true, false).forEach { isDoneInTime ->
            with(ModelServer(clock))
            val first = server.open("player")
            hushAll(to = 0.2f)
            server.close(first)
            val second = server.open("player")
            val row = server.row(second)
            val handed = row.level
            // Listed, and at full, since the session manager has not come to it.
            row.level = listOf(1f, 1f)
            row.isSettled = false
            var pauses = 0
            clock.whilePausing = {
                if (++pauses == 3 && isDoneInTime) {
                    row.level = handed
                    row.isSettled = true
                }
            }
            val start = clock.millis
            changes.close()
            clock.whilePausing = {}
            shouldBeAt(second, 1f, 1f)
            withClue("done in time: $isDoneInTime") { (clock.millis - start) shouldBe (if (isDoneInTime) 30L else 300L) }
        }
    }

    @Test
    fun `a stream that takes long to settle is given back what it was handed all the same`() {
        clock.pass(10)
        val first = server.open("player")
        val hush = hushAll(to = 0.2f)
        val second = server.open("player").also { server.row(it).isSettled = false }
        hear()
        hush.close()
        shouldBeAt(first, 1f, 1f)
        clock.pass(60_000)
        withClue("before the server is done with it") { shouldBeDownTo(second, 0.2f, 1f, 1f) }
        server.row(second).isSettled = true
        hear()
        shouldBeAt(second, 1f, 1f)
        clock.pass(5_000)
        clock.pending shouldBe 0
    }

    @Test
    fun `a stream that goes on with other channels goes back to as loud as it was, unless somebody has set them`() {
        val music = server.open("player")
        val set = server.open("other")
        server.set(music, listOf(0.8f, 0.8f))
        val hush = hushAll(to = 0.2f)
        clock.pass(5_000)
        // The server makes one volume out of those there were.
        server.set(music, List(6) { server.row(music).level.average().toFloat() })
        server.set(set, List(6) { 0.9f })
        hear()
        hush.close()
        server.row(music).level.size shouldBe 6
        server.row(music).level.forEach { it shouldBe (0.8f plusOrMinus 0.000_1f) }
        server.row(set).level shouldBe List(6) { 0.9f }
    }

    // -- several at once ---------------------------------------------------------

    @Test
    fun `of two hushes the deeper one counts, and closing one goes back only to the other`() {
        val music = server.open("player")
        val shallow = hushAll(to = 0.5f)
        val deep = hushAll(to = 0.1f)
        shouldBeDownTo(music, 0.1f, 1f, 1f)
        val late = hushAll(to = 0.3f)
        shouldBeDownTo(music, 0.1f, 1f, 1f)
        deep.close()
        shouldBeDownTo(music, 0.3f, 1f, 1f)
        late.close()
        shouldBeDownTo(music, 0.5f, 1f, 1f)
        val silent = hushAll()
        shallow.close()
        shouldBeSilenced(music)
        silent.close()
        shouldBeAt(music, 1f, 1f)
    }

    @Test
    fun `a hush opened under a deeper one does not hold its fade up`() {
        val music = server.open("player")
        hushAll(to = 0.1f, fade = Fade(1_000))
        clock.pass(500)
        hushAll(to = 0.5f)
        val now = server.row(music).level[0]
        (now < 0.5f) shouldBe true
        clock.pass(500)
        shouldBeDownTo(music, 0.1f, 1f, 1f)
    }

    @Test
    fun `a hush without a fade is down when the call returns, whatever another is in the middle of`() {
        listOf(0f, 0.5f).forEach { to ->
            with(ModelServer(clock))
            val music = server.open("player")
            hushAll(fade = Fade(10_000))
            clock.pass(100)
            hushAll(to)
            if (to == 0f) shouldBeSilenced(music) else shouldBeDownTo(music, to, 1f, 1f)
        }
    }

    @Test
    fun `a slow hush does not slow down a quick one, however much deeper it goes`() {
        val music = server.open("player")
        hushAll(to = 0.5f, fade = Fade(100))
        clock.pass(20)
        val slow = hushAll(fade = Fade(10_000))
        clock.pass(80)
        shouldBeDownTo(music, 0.5f, 1f, 1f)
        clock.pass(20_000)
        shouldBeSilenced(music)
        slow.close()
        clock.pass(20_000)
        shouldBeDownTo(music, 0.5f, 1f, 1f)
    }

    @Test
    fun `a volume set by name during a hush is what the stream is at, then and afterwards`() {
        val music = server.open("player")
        val hush = hushAll()
        changes.setVolume(music, 0.4f) shouldBe true
        shouldBeAt(music, 0.4f, 0.4f)
        hush.close()
        shouldBeAt(music, 0.4f, 0.4f)
        changes.restoreAll()
        shouldBeAt(music, 1f, 1f)
    }

    @Test
    fun `a hush on a stream set by name goes back to what was set, and a restore to what was found`() {
        val music = server.open("player")
        changes.setVolume(music, 0.4f)
        hushAll(to = 0.5f).close()
        shouldBeAt(music, 0.4f, 0.4f)
        changes.restoreAll()
        shouldBeAt(music, 1f, 1f)
    }

    // -- the end -----------------------------------------------------------------

    @Test
    fun `a restore or a close in the middle of a fade puts everything back at once, and nothing is written after it`() {
        listOf<(StreamChanges<List<Float>>) -> Unit>({ it.restoreAll() }, { it.close() }).forEach { end ->
            with(ModelServer(clock))
            val music = server.open("player")
            server.set(music, listOf(0.9f, 0.5f))
            val hush = hushAll(fade = Fade(1_000))
            clock.pass(500)
            end(changes)
            shouldBeAt(music, 0.9f, 0.5f)
            server.written.clear()
            hush.close()
            changes.stir()
            clock.pass(5_000)
            server.written.shouldBeEmpty()
            val late = server.open("other")
            hear()
            shouldBeAt(late, 1f, 1f)
        }
    }

    @Test
    fun `a closed mixer takes no more requests`() {
        val music = server.open("player")
        changes.close()
        changes.setVolume(music, 0.5f) shouldBe false
        hushAll().close()
        server.written.shouldBeEmpty()
    }

    @Test
    fun `nothing waits on once everything has gone back`() {
        val music = server.open("player")
        val hush = hushAll(fade = Fade(1_000))
        repeat(50) {
            clock.pass(20)
            hear()
        }
        withClue("wakes in the middle of a hush") { (clock.pending <= 2) shouldBe true }
        hush.close()
        clock.pass(10_000)
        shouldBeAt(music, 1f, 1f)
        clock.pending shouldBe 0
        changes.outstanding shouldBe 0
    }

    // -- a server that does not do as it is asked --------------------------------

    @Test
    fun `for a stream that may not be changed nothing is owed`() {
        val music = server.open("player")
        server.answer = StreamAnswer.REFUSED
        val hush = hushAll()
        changes.setVolume(music, 0.5f) shouldBe false
        changes.outstanding shouldBe 0
        server.answer = StreamAnswer.TAKEN
        hush.close()
        server.written.shouldBeEmpty()
    }

    @Test
    fun `a value the server would not take back is asked for again by the next restore`() {
        val music = server.open("player")
        changes.setVolume(music, 0.5f)
        server.answer = StreamAnswer.REFUSED
        changes.restoreAll()
        changes.outstanding shouldBe 1
        server.answer = StreamAnswer.TAKEN
        changes.restoreAll()
        shouldBeAt(music, 1f, 1f)
        changes.outstanding shouldBe 0
    }

    @Test
    fun `a stream that has not answered yet is not taken for one a person has moved`() {
        val music = server.open("player")
        server.answer = StreamAnswer.NONE
        val hush = hushAll()
        hear()
        // Its application wakes up, and what was asked of it is carried out.
        server.answer = StreamAnswer.TAKEN
        server.set(music, listOf(0.997f, 0.997f), muted = true)
        hear()
        hush.close()
        shouldBeAt(music, 1f, 1f)
    }

    @Test
    fun `a stream that wakes up and does half of what it was asked is brought the rest of the way`() {
        val music = server.open("player")
        clock.pass(5_000)
        server.answer = StreamAnswer.NONE
        val hush = hushAll()
        server.answer = StreamAnswer.TAKEN
        server.set(music, muted = true)
        hear()
        shouldBeAt(music, 0.997f, 0.997f, muted = true)
        hush.close()
        shouldBeAt(music, 1f, 1f)
    }

    @Test
    fun `a stream that does not answer is asked once, and once more when everything goes back`() {
        // A fade asks for the volume first and for the mute at its end.
        listOf(null to 1, Fade(1_000, steps = 20) to 2).forEach { (fade, times) ->
            with(ModelServer(clock))
            server.open("player")
            server.answer = StreamAnswer.NONE
            val hush = hushAll(fade = fade)
            clock.pass(1_000)
            server.asked.size shouldBe times
            hush.close()
            clock.pass(1_000)
            server.asked.size shouldBe times
            changes.restoreAll()
            server.asked.size shouldBe times + 1
        }
    }

    @Test
    fun `a stream that no volume does anything to is silenced all the same, and heard again after the hush`() {
        listOf(null, Fade(1_000, steps = 20)).forEach { fade ->
            with(ModelServer(clock))
            val music = server.open("player")
            server.ignoresVolumes = true
            val hush = hushAll(fade = fade)
            clock.pass(1_000)
            shouldBeSilenced(music)
            withClue("requests") { (server.asked.size <= 3) shouldBe true }
            hush.close()
            clock.pass(1_000)
            shouldBeAt(music, 1f, 1f)
            changes.restoreAll()
            changes.outstanding shouldBe 0
        }
    }

    @Test
    fun `a stream that a write takes for gone and that is still listed is given back all the same`() {
        val music = server.open("player")
        val hush = hushAll()
        // Over a connection that is behind the one that lists it, or that was lost alone.
        server.answers[music] = StreamAnswer.GONE
        hush.close()
        changes.outstanding shouldBe 2
        server.answers.clear()
        // No event follows, since nothing has changed.
        clock.pass(60_000)
        shouldBeAt(music, 1f, 1f)
        changes.outstanding shouldBe 0
    }

    @Test
    fun `a stream that is given back without ever having answered is turned down by the next hush`() {
        val music = server.open("player")
        val other = server.open("other")
        server.answers[music] = StreamAnswer.NONE
        changes.hush(0f, null) { it.id == music }
        // It goes on while the restore waits for it, and is where it was before the first write.
        server.answers.clear()
        changes.restoreAll()
        // By which the mixer goes on looking.
        changes.setVolume(other, 0.3f) shouldBe true
        hushAll()
        shouldBeSilenced(music)
    }

    @Test
    fun `one that does not answer comes after everybody else, and its application with it`() {
        val stopped = listOf(server.open("stopped"))
        val going = listOf("one", "two").map { server.open(it) }
        (stopped + server.open("stopped")).forEach { server.answers[it] = StreamAnswer.NONE }
        hushAll()
        // The first of it is how one finds out.
        server.asked shouldBe listOf("stopped", "one", "two", "stopped")
        going.forEach(::shouldBeSilenced)
        server.asked.clear()
        changes.restoreAll()
        server.asked shouldBe listOf("one", "two", "stopped", "stopped")
        going.forEach { shouldBeAt(it, 1f, 1f) }
    }

    @Test
    fun `a step that is refused costs that step, and nothing that comes after`() {
        val music = server.open("player")
        val hush = hushAll(to = 0.1f, fade = Fade(1_000, steps = 20))
        clock.pass(400)
        server.answer = StreamAnswer.REFUSED
        clock.pass(50)
        server.answer = StreamAnswer.TAKEN
        clock.pass(550)
        shouldBeDownTo(music, 0.1f, 1f, 1f)
        hush.close()
        clock.pass(1_000)
        shouldBeAt(music, 1f, 1f)
    }

    @Test
    fun `what is refused at the end of a hush is asked for again by itself, and ever less often`() {
        val music = server.open("player")
        val hush = hushAll(to = 0.1f)
        server.answer = StreamAnswer.REFUSED
        hush.close()
        server.asked.clear()
        clock.pass(600_000)
        withClue("${server.asked.size} times in ten minutes") { (server.asked.size in 5..20) shouldBe true }
        server.answer = StreamAnswer.TAKEN
        clock.pass(64_000)
        shouldBeAt(music, 1f, 1f)
        changes.outstanding shouldBe 0
    }

    @Test
    fun `a stream that takes a mute and no volume is silenced, and heard again afterwards`() {
        val music = server.open("player")
        server.refusesVolumes = true
        val hush = hushAll()
        shouldBeSilenced(music)
        hush.close()
        shouldBeAt(music, 1f, 1f)
        changes.outstanding shouldBe 0
    }

    @Test
    fun `a call that throws costs no stream its volume, and an interrupt is passed on`() {
        listOf(true, false).forEach { isAtTheStart ->
            with(ModelServer(clock))
            val streams = List(3) { server.open("player $it") }
            if (isAtTheStart) server.failure = InterruptedException("sleep interrupted")
            val hush = hushAll()
            streams.forEach(::shouldBeSilenced)
            if (!isAtTheStart) server.failure = InterruptedException("sleep interrupted")
            hush.close()
            streams.forEach { shouldBeAt(it, 1f, 1f) }
            Thread.interrupted() shouldBe true
        }
    }

    // -- what may be asked for ---------------------------------------------------

    @Test
    fun `a factor outside 0 to 1 is refused`() {
        listOf(-0.1f, 1.1f, Float.NaN).forEach { shouldThrow<IllegalArgumentException> { hushAll(it) } }
    }
}
