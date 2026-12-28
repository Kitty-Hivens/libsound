package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioStream
import dev.hivens.libsound.StreamDirection
import dev.hivens.libsound.StreamId
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * What [StreamChanges] needs of a sound server, and all a mixer has to supply.
 *
 * [L] is the volume of every channel of a stream in whatever form the server
 * takes it back. Two that are equal have to say so.
 */
internal interface StreamServer<L : Any> {

    /** Every stream there is, in both directions, or null where the server does not say. */
    fun readAll(): List<StreamReading<L>>?

    /** Those of [ids] that are still there, or null where the server does not say. */
    fun read(ids: Set<StreamId>): List<StreamReading<L>>?

    /**
     * Asks for all of [writes] and waits for the answers, one for each in the
     * same order.
     *
     * Where one write has a volume and a mute, a stream is muted before its
     * volume changes and unmuted after it, so that nothing in between is heard.
     */
    fun write(writes: List<StreamWrite<L>>): List<StreamAnswer>

    /** [level] times [factor], which is linear, with its balance. */
    fun scaled(level: L, factor: Float): L

    /** The linear [volume] on every channel that [like] has. */
    fun flat(like: L, volume: Float): L

    /** Whether two volumes are one, but for what the server rounds away. */
    fun isSame(one: L, other: L): Boolean

    /** Whether a stream that has ended can still be written to, for the next one of its application. */
    val writesToEnded: Boolean get() = false
}

/**
 * Whether two linear volumes are one. WirePlumber remembers six digits after
 * the point, and a thousandth of a volume is less than any mixer moves it by.
 */
internal fun isSameVolume(one: Float, other: Float): Boolean =
    abs(one - other) <= maxOf(0.000_002f, maxOf(one, other) / 1_000)

/** One stream as its server describes it at one moment. */
internal class StreamReading<L : Any>(
    val stream: AudioStream,
    /** The volume of every channel, or null while the server has not said. */
    val level: L?,
    /** Null while the server has not said. */
    val muted: Boolean?,
    val memory: StreamMemory,
    /** What [OwnStreams] calls the stream, or null for one that no sink of this process plays. */
    val own: String? = null,
    /**
     * False while the server may still be putting back what it remembers for a
     * stream that has only just appeared. What it reads until then is nobody's
     * choice.
     */
    val isSettled: Boolean = true,
)

/**
 * What a server files the volume and the mute of a stream under, for the next
 * one that has the same.
 *
 * [role] is a second name that some servers use before the first, WirePlumber
 * up to 0.5.14 among them, and that cannot be asked about. A stream of another
 * application with the same role may or may not share the memory then.
 */
internal data class StreamMemory(val application: String, val role: String? = null) {

    fun mayBeSharedWith(other: StreamMemory): Boolean =
        application == other.application || (role != null && role == other.role)

    companion object {
        /**
         * What WirePlumber goes by, out of what the stream says of itself. A
         * recording and a playback of one application are filed apart.
         */
        fun of(id: StreamId, direction: StreamDirection, property: (String) -> String?): StreamMemory {
            val name = NAMES.firstNotNullOfOrNull { key -> property(key)?.let { "$key:$it" } } ?: id.value
            return StreamMemory("$direction:$name", property("media.role")?.let { "$direction:$it" })
        }

        private val NAMES = listOf("application.id", "application.name", "media.name", "node.name")
    }
}

/** What a stream of this library tells its server that nobody but this library reads. */
internal object OwnProperties {

    /**
     * What the stream is for, where it goes without the usual property because
     * of what the server would file its volume under.
     */
    const val MEDIA_ROLE = "libsound.media.role"

    /** What [OwnStreams] calls it. */
    const val STREAM_NAME = "libsound.stream.name"
}

/** Null in either place leaves that one as it is. */
internal class StreamWrite<L : Any>(val id: StreamId, val level: L?, val muted: Boolean?)

internal enum class StreamAnswer {
    TAKEN,
    REFUSED,

    /** The stream is not there any more, as far as the connection knows that was asked. */
    GONE,

    /**
     * The request went out, and nothing came back or nothing shows. It may still
     * be carried out, and may never be: a program that is stopped does so when it
     * goes on, and a volume does nothing to encoded audio.
     */
    NONE,
}

/** When [StreamChanges] does what it does later, apart from it so that its fades can be tested without waiting. */
internal interface StreamTimer : AutoCloseable {

    fun nanoTime(): Long

    /** Runs [work] once, after [nanos] and not on the thread that asks. One at a time. */
    fun after(nanos: Long, work: () -> Unit)

    /** Waits on the thread that asks, also on an interrupted one. */
    fun pause(nanos: Long)

    /** Nothing is begun after this. What is running goes on to its end, and may be what closes this. */
    override fun close()
}

/** A thread of its own, started by the first work it is given. */
internal class StreamThread(private val name: String) : StreamTimer {

    private val lifecycle = Any()

    private var isClosed = false

    private var executor: ScheduledThreadPoolExecutor? = null

    override fun nanoTime(): Long = System.nanoTime()

    override fun after(nanos: Long, work: () -> Unit) {
        synchronized(lifecycle) {
            if (!isClosed) (executor ?: start()).schedule(work, nanos, TimeUnit.NANOSECONDS)
        }
    }

    override fun pause(nanos: Long) = pauseFor(nanos)

    private fun start() = ScheduledThreadPoolExecutor(1) { work -> Thread(work, name).apply { isDaemon = true } }
        .also {
            it.executeExistingDelayedTasksAfterShutdownPolicy = false
            executor = it
        }

    /** Without an interrupt, which would reach into the question of a hush and so into the caller's code. */
    override fun close() {
        synchronized(lifecycle) {
            isClosed = true
            executor?.shutdown()
        }
    }
}
