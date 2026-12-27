package dev.hivens.libsound.audio

import dev.hivens.libsound.SinkConfig
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** The volume groups of one backend, and the thread their handlers are called on. */
internal class GroupVolumes : AutoCloseable {

    private val log = LoggerFactory.getLogger("libsound.Volume")

    private val groups = ConcurrentHashMap<String, GroupVolume>()

    /** Guards the two below it, and is never held while a handler runs. */
    private val lifecycle = Any()

    private var closed = false

    private var dispatch: ExecutorService? = null

    @Volatile
    private var handlerThread: Thread? = null

    /** The one volume every sink of the application and the group [config] names has, or null for no group. */
    fun of(config: SinkConfig): GroupVolume? =
        config.volumeGroup?.let { groups.computeIfAbsent(checkNotNull(config.identityOfVolume)) { GroupVolume() } }

    /** The handlers of one sink. */
    fun handlers(): Handlers = Handlers()

    /** Runs [work] on the thread of ours, or not at all once the backend is closed. */
    fun later(work: () -> Unit) = synchronized(lifecycle) {
        if (!closed) (dispatch ?: startDispatch()).execute(work)
    }

    private fun startDispatch(): ExecutorService = Executors.newSingleThreadExecutor { work ->
        Thread(work, "libsound-volume-events").apply { isDaemon = true }.also { handlerThread = it }
    }.also { dispatch = it }

    /**
     * Waits for a handler that is running, because what it does next is a call
     * into a sink, and the backend takes the connection behind it away as soon
     * as this returns. A handler that closes the backend itself is not waited
     * for, since it would be waiting for its own return.
     */
    override fun close() {
        val running = synchronized(lifecycle) {
            closed = true
            dispatch
        } ?: return
        running.shutdown()
        if (Thread.currentThread() === handlerThread) return
        ignoringFailure { running.awaitTermination(HANDLER_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
    }

    /**
     * Who asked one sink to be told.
     *
     * Called on a thread of ours and never on the one the change arrived on,
     * which is the server's own or the graph's: a handler that closed the sink
     * from there would wait for itself.
     */
    inner class Handlers {
        private val ofVolume = CopyOnWriteArrayList<(Float) -> Unit>()
        private val ofMute = CopyOnWriteArrayList<(Boolean) -> Unit>()

        fun addVolume(handler: (Float) -> Unit): () -> Unit = add(ofVolume, handler)

        fun addMute(handler: (Boolean) -> Unit): () -> Unit = add(ofMute, handler)

        fun tellVolume(volume: Float) = tell(ofVolume, volume)

        fun tellMute(muted: Boolean) = tell(ofMute, muted)

        fun clear() {
            ofVolume.clear()
            ofMute.clear()
        }

        private fun <T> add(told: MutableList<(T) -> Unit>, handler: (T) -> Unit): () -> Unit {
            // Each its own object, so the same handler given twice ends once at a time.
            val own: (T) -> Unit = { handler(it) }
            told += own
            return { told -= own }
        }

        private fun <T> tell(told: List<(T) -> Unit>, news: T) {
            if (told.isEmpty()) return
            later {
                told.forEach { handler ->
                    runCatching { handler(news) }.onFailure { log.warn("volume listener threw: {}", it.message) }
                }
            }
        }
    }

    private companion object {
        const val HANDLER_TIMEOUT_SECONDS = 2L
    }
}

/**
 * Where one group's slider is, whether it is muted, and the open sinks under it.
 *
 * Not locked here. The four that change something call into the members, which
 * take the lock their own stream lives under, so a backend calls them under one
 * lock of its choosing: a monitor of this class's own would be taken in the
 * opposite order by a change that arrives on the server's thread with that lock
 * held.
 */
internal class GroupVolume {

    /** An open stream that plays at the group's volume. */
    interface Member {
        /** Bring the stream to [volume]. */
        fun play(volume: Float)

        /**
         * Bring the stream to [volume], where somebody else moved the slider of
         * [leader] in the same group.
         */
        fun follow(volume: Float, leader: Member) = play(volume)

        /** Somebody else moved the slider to [volume]. */
        fun moved(volume: Float)

        /** Silence the stream or let it be heard. */
        fun mute(muted: Boolean)

        /** The same, where somebody else muted or unmuted the stream of [leader] in the same group. */
        fun followMute(muted: Boolean, leader: Member) = mute(muted)

        /** Somebody else muted the slider or unmuted it. */
        fun muteChanged(muted: Boolean)
    }

    private val members = CopyOnWriteArrayList<Member>()

    /** Null until somebody sets one or the system names the one it remembers. */
    @Volatile
    var volume: Float? = null
        private set

    /**
     * Null until somebody mutes or unmutes it, here or in the system's mixer.
     *
     * A stream that comes up unmuted leaves it null, since that is no choice of
     * anybody's: taken for one, it would be sent to the next stream and undo a
     * mute the system remembers for that.
     */
    @Volatile
    var muted: Boolean? = null
        private set

    fun join(member: Member) {
        members.addIfAbsent(member)
    }

    fun leave(member: Member) {
        members.remove(member)
    }

    /** The open streams beside [member]. */
    fun others(member: Member): List<Member> = members.filter { it !== member }

    /** The application's own choice. */
    fun set(volume: Float) {
        this.volume = volume
        members.forEach { it.play(volume) }
    }

    /** The application's own choice. */
    fun setMuted(muted: Boolean) {
        this.muted = muted
        members.forEach { it.mute(muted) }
    }

    /**
     * A choice made outside, on the stream of [by], which is there already.
     *
     * The others follow whatever it was. They are told only of a new volume,
     * since a person who changes the balance alone leaves the slider in place.
     */
    fun moved(volume: Float, by: Member) {
        val news = !isSame(volume, this.volume ?: 1f)
        this.volume = volume
        members.forEach { member ->
            if (member !== by) member.follow(volume, by)
            if (news) member.moved(volume)
        }
    }

    /** The stream of [by] is muted, or is not, by somebody else's doing or as the system remembers it. */
    fun foundMuted(muted: Boolean, by: Member) {
        if (muted == (this.muted ?: false)) return
        this.muted = muted
        members.forEach { member ->
            if (member !== by) member.followMute(muted, by)
            member.muteChanged(muted)
        }
    }

    companion object {
        /**
         * Whether two volumes are one. Finer than the first percent of a slider
         * with a cubic scale, which is a millionth of full.
         */
        fun isSame(one: Float, other: Float): Boolean = abs(one - other) < 0.000_001f
    }
}

/**
 * What the system is told the application is, for the sliders to be kept apart.
 *
 * A session manager files a volume under the application's id, so a group is an
 * id of its own below it. After a slash, which no application's id has: a dot
 * would make it the id another application may really go by. What people have
 * set is filed under this string, so another way to build it is every slider
 * back at full.
 */
internal val SinkConfig.identityOfVolume: String?
    get() = volumeGroup?.let { "${applicationId ?: applicationName}/${it.id}" } ?: applicationId
