package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioStream
import dev.hivens.libsound.StreamId
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import kotlin.math.abs

/**
 * When a change made over one connection counts as known on another, by a clock
 * that only a wait moves on.
 */
class StreamNewsTest {

    private val id = StreamId("stream")

    private val before = reading(1f, muted = false)

    private var now = 0L

    /** What a look finds from each moment on, in milliseconds. */
    private val news = sortedMapOf<Long, StreamReading<Float>?>(0L to before)

    private var isLost = false

    private val server = object : StreamServer<Float> {
        override fun readAll(): List<StreamReading<Float>>? =
            if (isLost) null else listOfNotNull(news.getValue(news.keys.last { it <= now / 1_000_000 }))

        override fun read(ids: Set<StreamId>): List<StreamReading<Float>>? = readAll()

        override fun write(writes: List<StreamWrite<Float>>): List<StreamAnswer> = error("nothing is written here")

        override fun scaled(level: Float, factor: Float): Float = level * factor

        override fun flat(like: Float, volume: Float): Float = volume

        override fun isSame(one: Float, other: Float): Boolean = abs(one - other) < 0.001f
    }

    private fun reading(level: Float?, muted: Boolean) =
        StreamReading(AudioStream(id, "player"), level, muted, StreamMemory("player"))

    private fun answerTo(level: Float?, muted: Boolean?): StreamAnswer =
        server.heardOf(StreamWrite(id, level, muted), before, { now }, { now += it })

    @Test
    fun `a change that is there at once is waited for no longer`() {
        news[0] = reading(0.5f, muted = false)
        answerTo(0.5f, null) shouldBe StreamAnswer.TAKEN
        now shouldBe 0
    }

    @Test
    fun `a mute that is heard of before its volume is not somebody else's doing`() {
        news[3] = reading(1f, muted = true)
        news[8] = reading(0.997f, muted = true)
        answerTo(0.997f, true) shouldBe StreamAnswer.TAKEN
        now shouldBe 8_000_000
    }

    @Test
    fun `what somebody set right before is passed over for what was set last`() {
        news[2] = reading(0.3f, muted = false)
        news[5] = reading(0.5f, muted = false)
        answerTo(0.5f, null) shouldBe StreamAnswer.TAKEN
        now shouldBe 5_000_000
    }

    @Test
    fun `what somebody has set since is news as well, once the time is up`() {
        news[2] = reading(0.3f, muted = false)
        answerTo(0.5f, null) shouldBe StreamAnswer.TAKEN
        (now >= 200_000_000) shouldBe true
    }

    @Test
    fun `a stream that takes a volume and does nothing about it has not answered`() {
        answerTo(0.5f, null) shouldBe StreamAnswer.NONE
    }

    @Test
    fun `half of what was asked for has not answered either`() {
        news[2] = reading(1f, muted = true)
        answerTo(0.5f, true) shouldBe StreamAnswer.NONE
    }

    @Test
    fun `a stream that goes meanwhile is not waited for, and neither is a server that does`() {
        news[4] = null
        answerTo(0.5f, null) shouldBe StreamAnswer.TAKEN
        now shouldBe 4_000_000
        isLost = true
        answerTo(0.5f, null) shouldBe StreamAnswer.NONE
        now shouldBe 4_000_000
    }
}
