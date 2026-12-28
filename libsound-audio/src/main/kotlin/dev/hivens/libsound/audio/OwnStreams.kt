package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioFormat
import java.lang.foreign.MemorySegment
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * How far the streams this process plays have been turned down by a hush.
 *
 * In their samples and never on the server. A slider that moves there is
 * somebody else's doing to a [GroupVolume], and the application would be told of
 * it and store it as the volume a person chose.
 *
 * One for the process, since the mixer that asks and the backend that plays know
 * nothing of each other. What they have in common is the name of the stream,
 * which travels by way of the server.
 */
internal object OwnStreams {

    /** Made up for every run, so no other process has a name that begins like it. */
    private val process = "${UUID.randomUUID()}/"

    private val counter = AtomicLong(0)

    /** Every stream a sink plays or a hush holds, guarded by itself. */
    private val streams = HashMap<String, Level>()

    /** A name for a stream that has none its server would tell a mixer. */
    fun newName(): String = process + counter.incrementAndGet()

    /** Whether [name] was made here, also for a stream that has ended since. */
    fun isOurs(name: String): Boolean = name.startsWith(process)

    /** Whether a sink of this process plays the stream called [name]. */
    fun isPlayed(name: String): Boolean = synchronized(streams) { (streams[name]?.sinks ?: 0) > 0 }

    /**
     * Turns the stream called [name] to [factor] of what it is, on behalf of
     * [holder]. The quietest of all who ask counts, and a factor of 1 is not
     * asking.
     */
    fun turn(name: String, holder: Any, factor: Float) {
        synchronized(streams) {
            val level = streams[name] ?: if (factor == 1f) return else Level().also { streams[name] = it }
            if (factor == 1f) level.asked.remove(holder) else level.asked[holder] = factor
            level.factor = level.asked.values.minOrNull() ?: 1f
            forgetUnused(name, level)
        }
    }

    fun enter(name: String): Level = synchronized(streams) {
        streams.getOrPut(name) { Level() }.also { it.sinks++ }
    }

    fun leave(name: String) {
        synchronized(streams) {
            val level = streams[name] ?: return
            level.sinks--
            forgetUnused(name, level)
        }
    }

    private fun forgetUnused(name: String, level: Level) {
        if (level.sinks <= 0 && level.asked.isEmpty()) streams.remove(name)
    }

    /** One stream, whether one sink plays it or several, as in a session on Windows. */
    class Level {
        @Volatile
        var factor = 1f

        val asked = IdentityHashMap<Any, Float>()

        var sinks = 0
    }
}

/** One sink's part in [OwnStreams]. */
internal class OwnStream {

    private var name: String? = null

    @Volatile
    private var level: OwnStreams.Level? = null

    /** Where the last samples were turned to. Only for the thread that hands samples over. */
    private var heard = 1f

    /** From here on this sink plays the stream called [name], and no other. */
    @Synchronized
    fun plays(name: String) {
        if (this.name == name) return
        end()
        level = OwnStreams.enter(name).also { heard = it.factor }
        this.name = name
    }

    @Synchronized
    fun end() {
        level = null
        name?.let(OwnStreams::leave)
        name = null
    }

    /**
     * Turns down [length] bytes that are about to be heard, in place. So never
     * the array a caller handed in, which stays theirs.
     *
     * Allocates nothing, because it runs in a callback on some backends. A new
     * level is reached over a few milliseconds and not from one sample to the
     * next, which would be a click.
     */
    fun turnDown(samples: MemorySegment, length: Long, format: AudioFormat) {
        val from = heard
        val to = level?.factor ?: 1f
        if (from == 1f && to == 1f) return
        heard = to
        val frame = format.bytesPerFrame
        val ramp = if (from == to) 0L else minOf(length, RAMP_FRAMES * frame)
        var done = 0L
        while (done < ramp) {
            val slice = minOf(SLICE_FRAMES * frame, ramp - done)
            done += slice
            SampleVolume.scale(samples, done - slice, slice, format.encoding, from + (to - from) * done / ramp)
        }
        SampleVolume.scale(samples, ramp, length - ramp, format.encoding, to)
    }

    private companion object {
        /** 21 ms at 48 kHz, which is about one step of a fade. */
        const val RAMP_FRAMES = 1_024L

        /** Short enough that the difference between two of them is not heard. */
        const val SLICE_FRAMES = 32L
    }
}
