package dev.hivens.libsound.audio

import com.sun.management.ThreadMXBean
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.Fade
import dev.hivens.libsound.PcmEncoding
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.floats.plusOrMinus
import io.kotest.matchers.floats.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import java.lang.foreign.Arena
import java.lang.foreign.ValueLayout
import java.lang.management.ManagementFactory
import kotlin.math.abs

/** Streams of this process, which a hush turns down in their samples and nowhere else. */
class OwnStreamHushTest {

    private val clock = ModelClock()
    private val server = ModelServer(clock)
    private val changes = StreamChanges(server, clock)
    private val sink = OwnStream()
    private val name = OwnStreams.newName().also(sink::plays)
    private val format = AudioFormat(48_000, 2, PcmEncoding.F32LE)

    @AfterEach
    fun close() {
        changes.close()
        sink.end()
    }

    /** What the end of a period of full level samples comes out at. */
    private fun heard(sink: OwnStream = this.sink): Float = played(sink).last()

    private fun played(sink: OwnStream = this.sink, frames: Int = 2_048): List<Float> = Arena.ofConfined().use { arena ->
        val samples = arena.allocate(frames.toLong() * format.bytesPerFrame, 8)
        val count = frames * format.channels
        for (at in 0 until count) samples.setAtIndex(ValueLayout.JAVA_FLOAT, at.toLong(), 1f)
        sink.turnDown(samples, samples.byteSize(), format)
        List(count) { samples.getAtIndex(ValueLayout.JAVA_FLOAT, it.toLong()) }
    }

    private fun hear() {
        changes.stir()
        clock.pass(1)
    }

    @Test
    fun `our own stream is turned down in its samples, and its row in the mixer stays as it is`() {
        val row = server.open("us", own = name)
        val hush = changes.hush(0.25f, null) { true }
        heard() shouldBe 0.25f
        val silence = changes.hush(0f, Fade(200)) { true }
        clock.pass(100)
        heard() shouldBeLessThan 0.25f
        clock.pass(100)
        heard() shouldBe 0f
        silence.close()
        hush.close()
        clock.pass(200)
        heard() shouldBe 1f
        server.written.shouldBeEmpty()
        server.row(row).level shouldBe listOf(1f, 1f)
    }

    @Test
    fun `a new level is reached over a few milliseconds and not from one sample to the next`() {
        server.open("us", own = name)
        changes.hush(0f, null) { true }
        // From the last sample before it, which was at full.
        val samples = listOf(1f) + played()
        samples.zipWithNext().forEach { (one, next) -> abs(next - one) shouldBeLessThan 0.05f }
        samples.last() shouldBe 0f
    }

    @Test
    fun `where a period is shorter than that the next one goes on from there`() {
        listOf(32, 100, 256).forEach { frames ->
            val short = OwnStream()
            val shortName = OwnStreams.newName().also(short::plays)
            played(short, frames).last() shouldBe 1f
            listOf(0f, 0.8f, 1f).fold(1f) { from, to ->
                OwnStreams.turn(shortName, this, to)
                val samples = listOf(from) + List(2_048 / frames) { played(short, frames) }.flatten()
                val jump = samples.zipWithNext().maxOf { (one, next) -> abs(next - one) }
                withClue("in periods of $frames frames, on the way to $to") { jump shouldBeLessThan 0.05f }
                samples.last() shouldBe to
                to
            }
            short.end()
        }
    }

    @Test
    fun `a level that changes on the way is gone to from where the samples are`() {
        val short = OwnStream()
        val shortName = OwnStreams.newName().also(short::plays)
        OwnStreams.turn(shortName, this, 0f)
        val down = played(short, 512)
        OwnStreams.turn(shortName, this, 1f)
        val up = played(short, 1_024)
        abs(up.first() - down.last()) shouldBeLessThan 0.05f
        up.last() shouldBe 1f
        short.end()
    }

    @Test
    fun `a sink that opens again in the middle of a hush is not heard between its two streams`() {
        val first = server.open("us", own = name)
        val hush = changes.hush(0f, null) { true }
        heard() shouldBe 0f
        server.close(first)
        hear()
        heard() shouldBe 0f
        server.open("us", own = name)
        hear()
        heard() shouldBe 0f
        hush.close()
        heard() shouldBe 1f
    }

    @Test
    fun `a stream that is between two opens when the hush ends is given back all the same`() {
        val first = server.open("us", own = name)
        val hush = changes.hush(0f, null) { true }
        heard() shouldBe 0f
        server.close(first)
        hear()
        hush.close()
        heard() shouldBe 1f
    }

    @Test
    fun `a person who moves our slider during a hush hears us`() {
        val row = server.open("us", own = name)
        val hush = changes.hush(0f, null) { true }
        heard() shouldBe 0f
        clock.pass(5_000)
        server.set(row, listOf(0.5f, 0.5f))
        hear()
        heard() shouldBe 1f
        hush.close()
        server.row(row).level shouldBe listOf(0.5f, 0.5f)
        server.written.shouldBeEmpty()
    }

    @Test
    fun `a restore gives our own streams back at once`() {
        server.open("us", own = name)
        changes.hush(0f, Fade(1_000)) { true }
        clock.pass(500)
        heard() shouldBeLessThan 0.1f
        changes.restoreAll()
        heard() shouldBe 1f
        clock.pass(1_000)
        heard() shouldBe 1f
    }

    @Test
    fun `two mixers that turn one stream down leave it at the quieter of the two`() {
        val others = StreamChanges(server, clock)
        server.open("us", own = name)
        val one = changes.hush(0.5f, null) { true }
        val two = others.hush(0.1f, null) { true }
        heard() shouldBe (0.1f plusOrMinus 0.000_1f)
        two.close()
        heard() shouldBe 0.5f
        one.close()
        heard() shouldBe 1f
    }

    @Test
    fun `every sink of one session goes down with it, and one that joins later starts there`() {
        val beside = OwnStream().also { it.plays(name) }
        server.open("us", own = name)
        val hush = changes.hush(0.5f, null) { true }
        val late = OwnStream().also { it.plays(name) }
        listOf(sink, beside, late).forEach { heard(it) shouldBe 0.5f }
        withClue("from the first sample") { played(late).first() shouldBe 0.5f }
        hush.close()
        beside.end()
        late.end()
        heard() shouldBe 1f
    }

    @Test
    fun `a stream whose sink has closed is not turned down on the server instead`() {
        sink.end()
        server.open("us", own = name)
        changes.hush(0f, null) { true }
        server.written.shouldBeEmpty()
    }

    @Test
    fun `turning down allocates nothing, in any encoding`() {
        val threads = ManagementFactory.getThreadMXBean() as? ThreadMXBean
        Assumptions.assumeTrue(threads != null && threads.isThreadAllocatedMemorySupported, "this JVM does not count")
        val counting = checkNotNull(threads).also { it.isThreadAllocatedMemoryEnabled = true }
        val level = OwnStreams.enter(name)
        PcmEncoding.entries.forEach { encoding ->
            val shape = AudioFormat(48_000, 2, encoding)
            val period = Arena.ofAuto().allocate(PERIOD_FRAMES * shape.bytesPerFrame, 8)
            // Another level for every period, so that the way there is counted as well.
            fun turnDown(times: Int) = repeat(times) {
                level.factor = if (it % 2 == 0) 0.5f else 0.25f
                sink.turnDown(period, period.byteSize(), shape)
            }
            turnDown(WARMUP)
            val before = counting.currentThreadAllocatedBytes
            turnDown(MEASURED)
            val perPeriod = (counting.currentThreadAllocatedBytes - before) / MEASURED
            withClue("$perPeriod bytes for a period of $encoding") { (perPeriod < CEILING) shouldBe true }
        }
        level.factor = 1f
        OwnStreams.leave(name)
    }

    private companion object {
        const val PERIOD_FRAMES = 1_024L
        const val WARMUP = 5_000
        const val MEASURED = 5_000

        /** Less than one object. */
        const val CEILING = 8L
    }
}
