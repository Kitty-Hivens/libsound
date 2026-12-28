package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioStream
import dev.hivens.libsound.MediaRole
import dev.hivens.libsound.StreamDirection
import dev.hivens.libsound.StreamId
import java.util.concurrent.TimeUnit

/**
 * A sound server in memory, for what a real one cannot be made to do on time.
 *
 * It remembers a volume and a mute the way the real ones do, for the
 * application or for the role, and hands them to the next stream.
 */
internal class ModelServer(
    private val clock: ModelClock,
    private val filesByRole: Boolean = false,
    /** What becomes of a volume on its way into the server's memory and out of it. */
    private val kept: (Float) -> Float = { it },
) : StreamServer<List<Float>> {

    /** One write that arrived, by the name of the application. */
    data class Written(val millis: Long, val application: String, val level: List<Float>?, val muted: Boolean?)

    class Row(val application: String, val role: MediaRole?, val stream: AudioStream, val own: String?) {
        var level: List<Float> = listOf(1f, 1f)
        var muted = false
        var isSettled = true
    }

    val written = mutableListOf<Written>()

    /** How a write is answered. */
    var answer = StreamAnswer.TAKEN

    /** How a write to one stream is answered, where that is unlike the others. */
    val answers = HashMap<StreamId, StreamAnswer>()

    /** Whether it refuses every volume and takes every mute, as PulseAudio does for encoded audio. */
    var refusesVolumes = false

    /** Whether a volume it takes does nothing and shows nowhere, as with encoded audio on PipeWire. */
    var ignoresVolumes = false

    /** What the next write throws, after it has been carried out. */
    var failure: Throwable? = null

    /** What somebody else does the moment a stream has been written to. */
    var afterWrite: (StreamId) -> Unit = {}

    /** The applications of all streams it was asked to change, whether it did or not. */
    val asked = mutableListOf<String>()

    private val rows = LinkedHashMap<StreamId, Row>()

    private val memory = HashMap<String, Pair<List<Float>, Boolean>>()

    private var nextId = 1

    fun open(
        application: String,
        role: MediaRole? = null,
        direction: StreamDirection = StreamDirection.PLAYBACK,
        own: String? = null,
    ): StreamId {
        val id = StreamId("stream:${nextId++}")
        val row = Row(application, role, AudioStream(id, application, mediaRole = role, direction = direction), own)
        memory[slotOf(row)]?.let { (level, muted) ->
            row.level = level
            row.muted = muted
        }
        rows[id] = row
        return id
    }

    fun close(id: StreamId) {
        rows.remove(id)
    }

    /** Somebody other than the mixer under test, a person or the application itself. */
    fun set(id: StreamId, level: List<Float>? = null, muted: Boolean? = null) {
        val row = rows.getValue(id)
        level?.let { row.level = it.map(kept) }
        muted?.let { row.muted = it }
        memory[slotOf(row)] = row.level to row.muted
    }

    fun row(id: StreamId): Row = rows.getValue(id)

    private fun slotOf(row: Row): String = if (filesByRole && row.role != null) "role ${row.role}" else row.application

    override fun readAll(): List<StreamReading<List<Float>>> = rows.values.map { row ->
        StreamReading(
            stream = row.stream.copy(volume = row.level.max().coerceAtMost(1f), muted = row.muted),
            level = row.level,
            muted = row.muted,
            memory = StreamMemory(row.application, row.role?.name),
            own = row.own,
            isSettled = row.isSettled,
        )
    }

    override fun read(ids: Set<StreamId>): List<StreamReading<List<Float>>> = readAll().filter { it.stream.id in ids }

    override fun write(writes: List<StreamWrite<List<Float>>>): List<StreamAnswer> = writes.map { write(it) }

    private fun write(write: StreamWrite<List<Float>>): StreamAnswer {
        val row = rows[write.id] ?: return StreamAnswer.GONE
        asked += row.application
        val said = answers[write.id] ?: answer
        if (said != StreamAnswer.TAKEN) return said
        val level = write.level.takeUnless { refusesVolumes || ignoresVolumes }
        written += Written(clock.millis, row.application, level, write.muted)
        set(write.id, level, write.muted)
        afterWrite(write.id)
        failure?.let {
            failure = null
            throw it
        }
        return if (level == write.level) StreamAnswer.TAKEN else if (ignoresVolumes) StreamAnswer.NONE else StreamAnswer.REFUSED
    }

    override fun scaled(level: List<Float>, factor: Float): List<Float> = level.map { it * factor }

    override fun flat(like: List<Float>, volume: Float): List<Float> = like.map { volume }

    override fun isSame(one: List<Float>, other: List<Float>): Boolean =
        one.size == other.size && one.indices.all { isSameVolume(one[it], other[it]) }
}

/** Time that passes only when a test says so. */
internal class ModelClock : StreamTimer {

    private class Due(val at: Long, val work: () -> Unit)

    private val waiting = mutableListOf<Due>()

    private var now = 0L

    val millis: Long get() = TimeUnit.NANOSECONDS.toMillis(now)

    /** How much is waiting, which stays small however long something goes on. */
    val pending: Int get() = waiting.size

    override fun nanoTime(): Long = now

    override fun after(nanos: Long, work: () -> Unit) {
        waiting += Due(now + nanos, work)
    }

    fun pass(millis: Long) {
        val end = now + TimeUnit.MILLISECONDS.toNanos(millis)
        while (true) {
            val next = waiting.filter { it.at <= end }.minByOrNull { it.at } ?: break
            waiting -= next
            now = maxOf(now, next.at)
            next.work()
        }
        now = end
    }

    /** What happens elsewhere while somebody waits. */
    var whilePausing: () -> Unit = {}

    override fun pause(nanos: Long) {
        now += nanos
        whilePausing()
    }

    override fun close() = waiting.clear()
}
