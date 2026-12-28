package dev.hivens.libsound.audio

import dev.hivens.libsound.Fade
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
import kotlin.math.log10

/**
 * What every mixer has in common when it turns streams down and gives them
 * back, against a server and a clock of this test's own.
 */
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

    private fun hushAll(to: Float = 0f, fade: Fade? = null) = changes.hush(to, fade) { true }

    // -- down and back -----------------------------------------------------------

    @Test
    fun `without a fade the streams are down when the call returns, and back when the close does`() {
        val music = server.open("player")
        server.set(music, listOf(1.5f, 0.4f))
        val hush = hushAll(to = 0.5f)
        shouldBeAt(music, 0.75f, 0.2f)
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
            now / before shouldBe (0.997f plusOrMinus 0.0001f)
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
        val music = server.open("player")
        server.set(music, listOf(0.6f, 0.6f), muted = true)
        val hush = hushAll(fade = Fade(100))
        clock.pass(200)
        server.written.shouldBeEmpty()
        hush.close()
        clock.pass(200)
        shouldBeAt(music, 0.6f, 0.6f, muted = true)
    }

    @Test
    fun `a recording is not turned down, whatever it is asked`() {
        val recording = server.open("recorder", MediaRole.MUSIC, StreamDirection.CAPTURE)
        hushAll()
        shouldBeAt(recording, 1f, 1f)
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
        shouldBeAt(late, 0.1f, 0.1f)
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
        with(ModelServer(clock, filesByRole = true))
        val first = server.open("player", MediaRole.MUSIC)
        server.set(first, listOf(0.8f, 0.8f))
        val hush = hushAll()
        server.close(first)
        hear()
        hush.close()
        val other = server.open("another player", MediaRole.MUSIC)
        hear()
        shouldBeAt(other, 0.8f, 0.8f)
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

    // -- several at once ---------------------------------------------------------

    @Test
    fun `of two hushes the deeper one counts, and closing one goes back only to the other`() {
        val music = server.open("player")
        val shallow = hushAll(to = 0.5f)
        val deep = hushAll(to = 0.1f)
        shouldBeAt(music, 0.1f, 0.1f)
        val late = hushAll(to = 0.3f)
        shouldBeAt(music, 0.1f, 0.1f)
        deep.close()
        shouldBeAt(music, 0.3f, 0.3f)
        late.close()
        shouldBeAt(music, 0.5f, 0.5f)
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
        shouldBeAt(music, 0.1f, 0.1f)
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
    fun `a stream that may not be changed is let go, and nothing is owed for it`() {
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
        server.open("player")
        server.answer = StreamAnswer.NONE
        val hush = hushAll(fade = Fade(1_000, steps = 20))
        clock.pass(1_000)
        server.asked shouldBe 1
        hush.close()
        clock.pass(1_000)
        server.asked shouldBe 1
        changes.restoreAll()
        server.asked shouldBe 2
    }

    // -- what may be asked for ---------------------------------------------------

    @Test
    fun `a question that throws leaves every stream alone`() {
        val music = server.open("player")
        shouldThrow<IllegalStateException> { changes.hush(0f, null) { error("the caller's own") } }
        shouldBeAt(music, 1f, 1f)
        changes.hush(0f, null) { if (it.applicationName == "late") error("the caller's own") else true }
        val late = server.open("late")
        hear()
        shouldBeSilenced(music)
        shouldBeAt(late, 1f, 1f)
    }

    @Test
    fun `a factor outside 0 to 1 is refused`() {
        listOf(-0.1f, 1.1f, Float.NaN).forEach { shouldThrow<IllegalArgumentException> { hushAll(it) } }
    }
}
