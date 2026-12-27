package dev.hivens.libsound.audio.pulse

import kotlin.math.abs

/**
 * Tells what somebody else did to a stream's volume from what was done here.
 *
 * The server says that a stream changed and not who changed it, some time after
 * the change, so the stream is read back only once every request sent has been
 * answered: what is read then has all of ours in it, and where it is not what was
 * last asked for, somebody else changed it. A stream is written to only when the
 * application sets the volume or another stream of the group was moved like that,
 * so the echo of one write is never the cause of another, however fast a person
 * drags.
 *
 * Pure, so the rules are checked without a server.
 */
internal class PulseVolumeTurns(
    /** Asks the server where the stream is. The answer comes back under the number given. */
    private val read: (Long) -> Unit,
    /** Asks the server to bring every channel there, under the number given. */
    private val write: (Long, IntArray) -> Unit,
) {

    /** What a look at the stream found that nobody here knew of. */
    class News(val volume: Boolean, val mute: Boolean)

    /** Where each channel is on the server's scale, as last asked for or heard, or null before either. */
    @Volatile
    var levels: IntArray? = null
        private set

    /** Whether the stream is muted, as last asked for or heard, or null before either. */
    @Volatile
    var muted: Boolean? = null
        private set

    /** The number of the last request sent, counted from one, and of the last one answered. */
    @Volatile
    private var asked = 0L

    @Volatile
    private var answered = 0L

    /** Whether something changed that no look has gone out for yet. */
    @Volatile
    private var stirred = false

    /** Where another stream of the group went while this one had an answer to come. */
    @Volatile
    private var behind: IntArray? = null

    val waiting: Boolean get() = asked != answered

    /** For another stream, or none. The answers still on their way for the last one come too late to count. */
    fun reset() {
        levels = null
        muted = null
        stirred = false
        behind = null
        asked += 1
        answered = asked
    }

    /** Brings the stream to [levels], unless it is there. */
    fun send(levels: IntArray) {
        behind = null
        if (isAt(levels)) return
        this.levels = levels
        asked += 1
        write(asked, levels)
    }

    /**
     * Brings the stream to where somebody moved another one of its group.
     *
     * After the answer it is waiting for, where there is one. A server with flat
     * volumes moves every stream at once with the slider of the device, and
     * writing to this one what the other said would pull that slider back.
     */
    fun follow(levels: IntArray) {
        if (waiting) behind = levels else send(levels)
    }

    /** The number a mute goes out under, or null where the stream has it already. */
    fun sendMute(muted: Boolean): Long? {
        if (this.muted == muted) return null
        this.muted = muted
        asked += 1
        return asked
    }

    fun look() {
        stirred = false
        asked += 1
        read(asked)
    }

    /** The server says that something about the stream changed. */
    fun stir() {
        stirred = true
        if (!waiting) look()
    }

    /**
     * What the look sent as [number] found.
     *
     * The first reading of a stream is news as well, whenever it comes: a server
     * that has only just made the stream has nothing to say about it yet.
     */
    fun hear(number: Long, levels: IntArray, muted: Boolean): News {
        if (number != asked) return News(volume = false, mute = false)
        val news = News(volume = !isAt(levels), mute = muted != (this.muted ?: false))
        if (news.volume) {
            this.levels = levels
            behind = null
        }
        this.muted = muted
        return news
    }

    /** The request sent as [number] is done with, whatever came of it. */
    fun answer(number: Long) {
        if (number != asked) return
        answered = number
        if (stirred) return look()
        behind?.let(::send)
    }

    private fun isAt(levels: IntArray): Boolean = this.levels?.let { isSame(it, levels) } ?: false

    companion object {
        /** A volume kept as a float and rounded back can come out beside the one that was sent. */
        private const val ROUNDING = 2

        fun isSame(one: Int, other: Int): Boolean = abs(one - other) <= ROUNDING

        fun isSame(one: IntArray, other: IntArray): Boolean =
            one.size == other.size && one.indices.all { isSame(one[it], other[it]) }
    }
}
