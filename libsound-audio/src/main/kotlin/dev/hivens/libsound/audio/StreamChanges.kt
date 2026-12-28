package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioStream
import dev.hivens.libsound.Fade
import dev.hivens.libsound.Hush
import dev.hivens.libsound.StreamDirection
import dev.hivens.libsound.StreamId
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.pow

/**
 * What one mixer has changed on streams, by a volume, a mute or a hush, and how
 * it goes back.
 *
 * ## Whose change it is
 *
 * A server says that a stream changed and not who did it. Every change made here
 * is waited for, so a stream that is found anywhere but where it was last put
 * has been put there by somebody else. That stream is let go: what they set
 * stays, and if that is only one of the two, what a hush did to the other goes
 * back at once.
 *
 * Except for a stream that has only just appeared, which its application and the
 * session manager are still setting up. What they set then is where the stream
 * is without a hush, and it is turned down from there.
 *
 * ## What a stream leaves behind
 *
 * The server remembers a volume for the application and hands it to its next
 * stream. So the record of a stream that ends at a value written here outlives
 * it, and a new stream that starts at that value takes the record over.
 *
 * A stream that a hush has silenced is muted, and its volume goes back to
 * [A_HAIR_BELOW] what it was. A person who unmutes it hears it as before, also
 * after a crash. The hair is what tells our mute from a person's where a server
 * hands it to another application with the same role.
 *
 * Everything runs under one lock, writes included, so a fade that has been ended
 * writes nothing after the call that ended it has returned.
 */
internal class StreamChanges<L : Any>(
    private val server: StreamServer<L>,
    private val timer: StreamTimer,
) : AutoCloseable {

    private val lock = ReentrantLock()

    private var isClosed = false

    /** Every stream that is there, for as long as there is a reason to know. */
    private val streams = LinkedHashMap<StreamId, Held<L>>()

    /** Those the server is not done with yet, and when each appeared, as in [Held.since]. */
    private val arriving = HashMap<StreamId, Long?>()

    /** Streams that have ended, for as long as their application may be handed what was written to them. */
    private val ended = ArrayList<Held<L>>()

    private val hushes = LinkedHashSet<OpenHush>()

    /** What may have to be written, collected until [send]. */
    private val moved = LinkedHashSet<Held<L>>()

    /** The streams of this process that are turned down, one between two opens included. */
    private val turnedDown = HashSet<String>()

    /** False until all there is has been looked at once, so that what is found then does not count as new. */
    private var hasLooked = false

    /** When the timer is due, which tells the wake that is waited for from one that was overtaken. */
    private var wakesAt = NEVER

    /** Whether news of the streams is of any use. Each costs the mixer a question. */
    @Volatile
    private var isWatching = false

    private val hasNews = AtomicBoolean(false)

    private val isLookQueued = AtomicBoolean(false)

    private val owed: MutableSet<StreamId> = ConcurrentHashMap.newKeySet()

    /** How many volumes and mutes have yet to go back. */
    val outstanding: Int
        get() = lock.withLock { (streams.values + ended).sumOf { it.owes } }

    /**
     * Whether something written to the stream [id] has yet to go back. Without
     * the lock, for a mixer that asks while it holds one of its own.
     */
    fun isOwed(id: StreamId): Boolean = id in owed

    fun setVolume(id: StreamId, volume: Float): Boolean = choose(id) { stream ->
        StreamWrite(id, server.flat(stream.volume.now, volume.coerceIn(0f, 1f)), stream.mute.wayBack())
    }

    fun setMuted(id: StreamId, muted: Boolean): Boolean = choose(id) { stream ->
        StreamWrite(id, stream.volume.wayBack(), muted)
    }

    fun hush(to: Float, fade: Fade?, which: (AudioStream) -> Boolean): Hush {
        require(to in 0f..1f) { "to is a factor from 0 to 1 and not $to" }
        fade?.let(::noteSteps)
        val hush = OpenHush(to, fade, which, ::end)
        locked {
            isWatching = true
            look()
            // All of them before the first is touched, since the question is
            // the caller's own code and may throw.
            val picked = streams.values.toList().filter { it.canBeHushed && which(it.row) }
            hushes += hush
            picked.forEach { stream ->
                stream.hushes += hush
                aim(stream, fade)
            }
            log.info("turning {} stream(s) down to {} of what they are at", picked.size, to)
        }
        return hush
    }

    /** Ends every hush and puts back all that is still as it was written here. */
    fun restoreAll() = locked { giveBack() }

    override fun close() {
        locked {
            giveBack()
            isClosed = true
        }
        timer.close()
    }

    /** Something about some stream has changed. From any thread, and returns at once. */
    fun stir() {
        if (!isWatching) return
        hasNews.set(true)
        if (!isLookQueued.compareAndSet(false, true)) return
        timer.after(0) {
            isLookQueued.set(false)
            goOn()
        }
    }

    // -- under the lock ----------------------------------------------------------

    /** Runs [body] and then does what came of it, also where it throws. Nothing at all once closed. */
    private fun locked(body: () -> Unit) {
        lock.withLock {
            if (isClosed) return
            try {
                body()
            } finally {
                send()
                tidy()
                plan()
            }
        }
    }

    private fun wake(time: Long) {
        val isDue = lock.withLock { (time == wakesAt).also { if (it) wakesAt = NEVER } }
        if (isDue) goOn()
    }

    /** Takes in the news and makes the next step of every fade. */
    private fun goOn() {
        try {
            locked {
                if (!isWatching) return@locked
                if (hasNews.getAndSet(false) || arriving.isNotEmpty()) look()
                step()
            }
        } catch (failure: Exception) {
            log.warn("a step of a hush threw: {}", failure.message)
        }
    }

    private fun choose(id: StreamId, wanted: (Held<L>) -> StreamWrite<L>): Boolean {
        var isTaken = false
        locked {
            isWatching = true
            val asked = setOf(id)
            hear(server.read(asked) ?: return@locked, asked)
            send()
            val stream = streams[id] ?: return@locked
            val write = wanted(stream)
            val answer = server.write(listOf(write)).single()
            isTaken = answer == StreamAnswer.TAKEN
            if (!isTaken && answer != StreamAnswer.NONE) return@locked
            stream.letGo()
            write.level?.let(stream.volume::choose)
            write.muted?.let(stream.mute::choose)
            settle(stream, write, answer)
            moved += stream
        }
        return isTaken
    }

    private fun giveBack() {
        hushes.clear()
        // Somebody may have changed one since, and that is theirs.
        if (streams.values.any { it.owes > 0 }) look()
        val time = timer.nanoTime()
        streams.values.forEach { stream ->
            stream.recall(time)
            moved += stream
        }
        ended.forEach { stream ->
            stream.recall(time)
            if (server.writesToEnded) moved += stream
        }
        send(isLast = true)
    }

    private fun end(hush: OpenHush) = locked {
        if (!hushes.remove(hush)) return@locked
        look()
        streams.values.forEach { if (it.hushes.remove(hush)) aim(it, hush.fade) }
        ended.forEach { stream ->
            if (stream.hushes.remove(hush) && stream.hushes.isEmpty() && server.writesToEnded) {
                stream.letGo()
                moved += stream
            }
        }
    }

    private fun look() {
        val readings = server.readAll() ?: return
        hear(readings, streams.keys + arriving.keys)
        hasLooked = true
    }

    /** What the server says of the streams [asked], and of any others it names. */
    private fun hear(readings: List<StreamReading<L>>, asked: Set<StreamId>) {
        val there = readings.mapTo(HashSet()) { it.stream.id }
        asked.forEach { if (it !in there) leave(it) }
        readings.forEach { reading ->
            val stream = streams[reading.stream.id]
            if (stream == null) meet(reading) else hear(stream, reading)
        }
    }

    private fun meet(reading: StreamReading<L>) {
        val id = reading.stream.id
        if (id !in arriving) arriving[id] = if (hasLooked || !reading.isSettled) timer.nanoTime() else null
        val level = reading.level
        val muted = reading.muted
        if (level == null || muted == null || !reading.isSettled) return
        val stream = Held(reading, arriving.remove(id), Setting(level), Setting(muted))
        inherit(stream, level, muted)
        ended.removeAll { it.id == id }
        streams[id] = stream
        if (stream.canBeHushed) stream.hushes += hushes.toList().filter { it.picks(stream.row) }
        aim(stream, null)
        moved += stream
    }

    private fun hear(stream: Held<L>, reading: StreamReading<L>) {
        stream.row = reading.stream
        val level = reading.level ?: return
        val muted = reading.muted ?: return
        stream.unanswered?.let { before ->
            val hasLevel = !server.isSame(level, before.level)
            val hasMute = muted != before.muted
            if (!hasLevel && !hasMute) return
            stream.unanswered = null
            // Of two things it was asked for it may have done one. The other goes
            // out again, with what was held back since.
            if (!hasLevel) stream.volume.missed(level)
            if (!hasMute) stream.mute.missed(muted)
            moved += stream
        }
        val isNewLevel = !server.isSame(level, stream.volume.now)
        val isNewMute = muted != stream.mute.now
        if (!isNewLevel && !isNewMute) return
        // The server remembers this now, and not what an earlier stream was left at.
        ended.filter { it.memory == stream.memory }.forEach {
            if (isNewLevel) it.volume.forget()
            if (isNewMute) it.mute.forget()
        }
        val volume = stream.volume
        val mute = stream.mute
        if (isNewLevel) stream.volume = Setting(level)
        if (isNewMute) stream.mute = Setting(muted)
        if (stream.isNew(timer.nanoTime())) {
            inherit(stream, level.takeIf { isNewLevel }, muted.takeIf { isNewMute })
            if (isNewLevel) stream.volume.keepChoiceOf(volume)
            if (isNewMute) stream.mute.keepChoiceOf(mute)
        } else {
            stream.letGo()
        }
        moved += stream
    }

    private fun leave(id: StreamId) {
        arriving.remove(id)
        val stream = streams.remove(id) ?: return
        stream.fade = null
        ended += stream
    }

    /**
     * Gives [stream] the record of an earlier one that left the server at what
     * this one is at, for the volume, the mute or both.
     *
     * A volume written here is told from any other by its number. A mute is one
     * of two, so by itself it counts only for the same application.
     */
    private fun inherit(stream: Held<L>, level: L?, muted: Boolean?) {
        val others = (streams.values + ended).filter { it !== stream && it.memory.mayBeSharedWith(stream.memory) }
        val quiet = level?.let { others.firstOrNull { it.volume.wasLeftAt(level, server::isSame) } }
        val silent = muted?.let {
            others.filter { it === quiet || it.memory.application == stream.memory.application }
                .firstOrNull { it.mute.wasLeftAt(muted) { one, other -> one == other } }
        }
        if (level != null && quiet != null) {
            stream.volume = quiet.volume.handOver(level)
            if (quiet in ended) quiet.volume.forget()
        }
        if (muted != null && silent != null) {
            stream.mute = silent.mute.handOver(muted)
            if (silent in ended) silent.mute.forget()
        }
    }

    /** Sends [stream] to where its hushes want it, by a [fade] or at once. */
    private fun aim(stream: Held<L>, fade: Fade?) {
        val to = stream.hushes.minOfOrNull { it.to } ?: 1f
        if (to == (stream.fade?.to ?: stream.factor)) return
        if (fade == null || fade.millis == 0L || stream.mute.base) {
            stream.fade = null
            stream.factor = to
            moved += stream
        } else {
            stream.fade = Way(stream.factor, to, timer.nanoTime(), fade)
        }
    }

    /**
     * One stream after the other, and each is looked at right before it is
     * written to. What somebody sets on it between the two is lost, so as little
     * as possible comes in between.
     */
    private fun step() {
        val time = timer.nanoTime()
        val due = streams.values.filter { stream -> stream.fade?.let { it.stepAt(time) != it.taken } ?: false }
        due.forEach { stream ->
            val asked = setOf(stream.id)
            server.read(asked)?.let { hear(it, asked) }
            val way = stream.fade ?: return@forEach
            way.taken = way.stepAt(time)
            stream.factor = way.factorAt(way.taken)
            if (way.taken == way.steps) stream.fade = null
            moved += stream
            send()
        }
    }

    /**
     * A stream that has a write still to answer gets no other, until it has or
     * until this is what everything is left at.
     */
    private fun send(isLast: Boolean = false) {
        val changed = moved.toList()
        moved.clear()
        changed.forEach { stream -> stream.own?.let { turn(it, stream.factor) } }
        val writes = changed.filter { isLast || it.unanswered == null }
            .mapNotNull { stream -> writeFor(stream)?.let { stream to it } }
        if (writes.isEmpty()) return
        val answers = server.write(writes.map { it.second })
        writes.zip(answers).forEach { (change, answer) ->
            val (stream, write) = change
            when (answer) {
                StreamAnswer.TAKEN, StreamAnswer.NONE -> settle(stream, write, answer)
                StreamAnswer.GONE -> leave(stream.id)
                StreamAnswer.REFUSED -> {
                    log.info("the server did not let {} be changed", stream.id)
                    stream.letGo()
                }
            }
        }
    }

    /** What brings the server to where [stream] is to be, or null where it is there. */
    private fun writeFor(stream: Held<L>): StreamWrite<L>? {
        val factor = if (stream.own == null) stream.factor else 1f
        val base = stream.volume.base
        val level = when {
            // Somebody had muted it before, and silent is what it is to be.
            factor == 0f && stream.mute.base -> stream.volume.now
            factor == 0f -> server.scaled(base, A_HAIR_BELOW)
            factor == 1f -> base
            else -> server.scaled(base, factor)
        }
        val muted = stream.mute.base || factor == 0f
        val newLevel = level.takeIf { it != stream.volume.now }
        val newMute = muted.takeIf { it != stream.mute.now }
        return if (newLevel == null && newMute == null) null else StreamWrite(stream.id, newLevel, newMute)
    }

    private fun turn(own: String, factor: Float) {
        OwnStreams.turn(own, this, factor)
        if (factor == 1f) turnedDown -= own else turnedDown += own
    }

    /** [write] was carried out, or may still be, and the server remembers it for the application. */
    private fun settle(stream: Held<L>, write: StreamWrite<L>, answer: StreamAnswer) {
        val time = timer.nanoTime()
        if (answer == StreamAnswer.NONE && stream.unanswered == null) {
            stream.unanswered = Place(stream.volume.now, stream.mute.now)
        }
        write.level?.let { stream.volume.put(it, time) }
        write.muted?.let { stream.mute.put(it, time) }
        ended.filter { it !== stream && it.memory == stream.memory }.forEach {
            if (write.level != null) it.volume.pay(time)
            if (write.muted != null) it.mute.pay(time)
        }
    }

    private fun tidy() {
        val time = timer.nanoTime()
        (streams.values + ended).forEach { it.expire(time) }
        ended.removeAll { !it.isRemembered }
        if (hushes.isEmpty()) {
            val there = streams.values.mapNotNullTo(HashSet()) { it.own }
            turnedDown.filterNot(there::contains).forEach { turn(it, 1f) }
        }
        val owing = (streams.values + ended).filter { it.owes > 0 }.mapTo(HashSet()) { it.id }
        owed += owing
        owed.retainAll(owing)
        isWatching = !isClosed &&
            (hushes.isNotEmpty() || ended.isNotEmpty() || streams.values.any { it.isHeld || it.isRemembered })
        if (!isWatching) {
            streams.clear()
            arriving.clear()
            hasLooked = false
        }
    }

    private fun plan() {
        if (!isWatching) return
        val time = timer.nanoTime()
        // One that takes longer is not about to be done with, and an event says
        // when it is.
        val isLookingAgain = arriving.values.any { it != null && time - it < ARRIVING_NANOS }
        var next = if (isLookingAgain) time + LOOK_AGAIN_NANOS else NEVER
        (streams.values + ended).forEach { stream ->
            stream.fade?.let { next = minOf(next, it.timeOf(it.taken + 1)) }
            stream.volume.paidAt?.let { next = minOf(next, it + LINGER_NANOS) }
            stream.mute.paidAt?.let { next = minOf(next, it + LINGER_NANOS) }
        }
        if (next >= wakesAt) return
        wakesAt = next
        timer.after((next - time).coerceAtLeast(0)) { wake(next) }
    }

    internal companion object {
        /** A fortieth of a decibel. Nobody hears it, and a mixer rounds it away. */
        const val A_HAIR_BELOW = 0.997f

        private const val NEVER = Long.MAX_VALUE

        private const val LOOK_AGAIN_NANOS = 10_000_000L

        /** Past the longest any mixer takes to call a stream settled that nothing more is heard of. */
        private const val ARRIVING_NANOS = 2_000_000_000L

        private val notedFades: MutableSet<Fade> = ConcurrentHashMap.newKeySet()

        /** Once for each fade, since a player asks for the same one at every video. */
        private fun noteSteps(fade: Fade) {
            val asked = fade.steps ?: return
            if (asked == fade.effectiveSteps || !notedFades.add(fade)) return
            log.warn(
                "{} steps in {} ms are more than one in {} ms, so {} are used instead",
                asked, fade.millis, Fade.SHORTEST_STEP_MILLIS, fade.effectiveSteps,
            )
        }
    }
}

private val log = LoggerFactory.getLogger("libsound.Mixer")

/** 60 dB down, from where a mute is no jump any more. */
private const val FAR_DOWN = 0.001f

/** How long after it appeared a stream is still being set up, and not moved by a person. */
private const val NEW_NANOS = 1_000_000_000L

/** How long a stream may turn up that was handed a value just before it was replaced. */
private const val LINGER_NANOS = 1_000_000_000L

/** How many steps of a fade a server may be behind. */
private const val MOST_WRITTEN = 64

/** Not a data class, because two hushes that say the same are still two. */
private class OpenHush(
    val to: Float,
    val fade: Fade?,
    private val which: (AudioStream) -> Boolean,
    private val end: (OpenHush) -> Unit,
) : Hush {

    /** For a stream that comes later, on a thread where nobody catches what the caller's code throws. */
    fun picks(stream: AudioStream): Boolean = try {
        which(stream)
    } catch (failure: Exception) {
        log.warn("a hush could not be asked about {}: {}", stream.id, failure.message)
        false
    }

    override fun close() {
        try {
            end(this)
        } catch (failure: Exception) {
            log.warn("the end of a hush threw: {}", failure.message)
        }
    }
}

/** Where a stream was. */
private class Place<L : Any>(val level: L, val muted: Boolean)

/** One stream, there or ended. */
private class Held<L : Any>(
    reading: StreamReading<L>,
    /** When it appeared, or null for one that was there before anybody looked. */
    private val since: Long?,
    var volume: Setting<L>,
    var mute: Setting<Boolean>,
) {
    var row: AudioStream = reading.stream

    val id: StreamId = reading.stream.id

    val memory: StreamMemory = reading.memory

    val own: String? = reading.own

    /**
     * False for a recording, which is nobody's music, and for a stream of this
     * process whose sink has closed and which is only still listed.
     */
    val canBeHushed: Boolean =
        row.direction == StreamDirection.PLAYBACK && (own == null || OwnStreams.isPlayed(own))

    val hushes = LinkedHashSet<OpenHush>()

    /** Where its hushes have it, of where it is without any. */
    var factor = 1f

    var fade: Way? = null

    /** Where it was before a write that the server never answered, and may still be. */
    var unanswered: Place<L>? = null

    val owes: Int get() = listOf(volume, mute).count { it.isOwed }

    val isHeld: Boolean get() = factor != 1f || fade != null

    fun isNew(time: Long): Boolean = since != null && time - since < NEW_NANOS

    /** Whether the server may hand what was written here to another stream. */
    val isRemembered: Boolean get() = volume.isRemembered || mute.isRemembered

    fun expire(time: Long) {
        volume.expire(time)
        mute.expire(time)
    }

    fun letGo() {
        hushes.clear()
        fade = null
        factor = 1f
    }

    fun recall(time: Long) {
        letGo()
        volume.recall(time)
        mute.recall(time)
    }
}

/** The volume of one stream, or its mute. */
private class Setting<T : Any>(value: T) {

    /** Where the server has it, by what was last written or heard. */
    var now: T = value
        private set

    /** Where it is without a hush. */
    var base: T = value
        private set

    /** What it was before it was changed here, or null where there is nothing to go back to. */
    private var found: T? = null

    /** Whether [base] was asked for by a call that names the stream, and so outlasts a hush. */
    private var isChosen = false

    private val written = ArrayDeque<T>()

    /** When the last of it went back, for as long as that has yet to get about. */
    var paidAt: Long? = null
        private set

    val isOwed: Boolean get() = found != null

    private val original: T get() = found ?: base

    val isRemembered: Boolean get() = isOwed || paidAt != null

    fun expire(time: Long) {
        val since = paidAt ?: return
        if (time - since >= LINGER_NANOS) forget()
    }

    /** What takes a hush off it, or null where there is none on it. */
    fun wayBack(): T? = base.takeIf { it != now }

    fun choose(value: T) {
        isChosen = value != original
        base = value
    }

    fun put(value: T, time: Long) {
        if (found == null) found = now
        now = value
        paidAt = null
        written += value
        if (written.size > MOST_WRITTEN) written.removeFirst()
        if (!isChosen && now == base) pay(time)
    }

    /** What was put did not arrive, and the server still has it at [value]. */
    fun missed(value: T) {
        now = value
    }

    /** Nothing is owed any more. */
    fun pay(time: Long) {
        if (found == null) return
        base = original
        found = null
        isChosen = false
        paidAt = time
    }

    fun recall(time: Long) {
        base = original
        isChosen = false
        if (now == base) pay(time)
    }

    fun forget() {
        base = original
        found = null
        isChosen = false
        paidAt = null
        written.clear()
    }

    /** Whether a stream that is at [value] may have it from here, and not from before it was changed. */
    fun wasLeftAt(value: T, isSame: (T, T) -> Boolean): Boolean =
        isRemembered && !isSame(value, original) && written.any { isSame(it, value) }

    /** The same record for another stream, which is at [value]. */
    fun handOver(value: T): Setting<T> {
        val heir = Setting(value)
        heir.base = base
        heir.found = original
        heir.isChosen = isChosen
        heir.written += value
        return heir
    }

    /** Keeps what was asked for on a stream that the server then put elsewhere while it was new. */
    fun keepChoiceOf(earlier: Setting<T>) {
        if (!earlier.isChosen) return
        found = original
        base = earlier.base
        isChosen = true
    }
}

/** The way from one factor to another, in steps that are equal in decibels. */
private class Way(private val from: Float, val to: Float, private val start: Long, fade: Fade) {

    val steps: Int = fade.effectiveSteps

    private val nanos = TimeUnit.MILLISECONDS.toNanos(fade.millis)

    var taken = 0

    fun timeOf(step: Int): Long = start + if (step >= steps) nanos else nanos / steps * step

    /** The last step whose time has come, so one that comes late takes the place of those before it. */
    fun stepAt(time: Long): Int =
        if (time - start >= nanos) steps else ((time - start) / (nanos / steps)).toInt().coerceAtMost(steps - 1)

    fun factorAt(step: Int): Float {
        if (step >= steps) return to
        val first = if (from == 0f) minOf(FAR_DOWN, to) else from
        val last = if (to == 0f) minOf(FAR_DOWN, from) else to
        // The last step to silence is the mute, from as far down as the one before it.
        val whole = if (to == 0f) steps - 1 else steps
        return (first * (last / first).toDouble().pow(step.toDouble() / whole)).toFloat()
    }
}
