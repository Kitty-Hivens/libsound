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
 * is waited for, and a stream is looked at again right before each. So one that
 * is found anywhere but where it was last put has been put there by somebody
 * else. That stream is let go: what they set stays, and if that is only one of
 * the two, what a hush did to the other goes back at once. The hushes that had
 * it leave later streams of its application alone as well.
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
 * Some servers file by the role of a stream first, so it may be the stream of
 * another application. That the value is ours is then told by nothing but the
 * value. So a hush never sets quite what it was asked for, but [A_HAIR_BELOW] of
 * it, and a person's slider does not stop there.
 *
 * A stream that a hush has silenced is muted, and its volume goes back to the
 * same hair below what it was. A person who unmutes it hears it as before, also
 * after a crash.
 *
 * ## Who waits for whom
 *
 * Everything runs under one lock, writes included, so a fade that has been ended
 * writes nothing after the call that ended it has returned. Everything but the
 * question of a hush, which is the caller's own code. It may take locks of its
 * own, or call the mixer it is asked by. So it is asked without the lock, and
 * counts only if nothing has overtaken it, see [Held.pending].
 */
internal class StreamChanges<L : Any>(
    private val server: StreamServer<L>,
    private val timer: StreamTimer,
) : AutoCloseable {

    private val lock = ReentrantLock()

    private var isClosed = false

    /** From when the mixer begins to close, which is the last chance to give anything back. */
    private var isEnding = false

    /** Every stream that is there, for as long as there is a reason to know. */
    private val streams = LinkedHashMap<StreamId, Held<L>>()

    /** Those the server is not done with yet. */
    private val arriving = HashMap<StreamId, Arrival>()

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

    /** Whether [ask] is on its way or at work. */
    private var isAskQueued = false

    /** Whether a call to the server ended with an interrupt, which is passed on once nobody waits for it any more. */
    private var wasInterrupted = false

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
        val asked = open(hush)
        val picked = try {
            asked.filter { (_, row) -> which(row) }.map { (stream, _) -> stream }
        } catch (failure: Throwable) {
            locked { withdraw(hush) }
            throw failure
        }
        locked { begin(hush, asked.map { (stream, _) -> stream }, picked) }
        return hush
    }

    /** Ends every hush and puts back all that is still as it was written here. */
    fun restoreAll() = locked { giveBack() }

    override fun close() {
        locked {
            isEnding = true
            if (isWatching) giveBackAtLast()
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

    // -- the questions, without the lock -----------------------------------------

    /** Asks about every stream that has come since its hushes began, one question after the other. */
    private fun ask() {
        while (true) {
            val question = lock.withLock { nextQuestion() } ?: return
            val isPicked = question.hush.picks(question.row)
            unattended { locked { decide(question.stream, question.hush, isPicked, fade = null) } }
        }
    }

    // -- under the lock ----------------------------------------------------------

    private fun nextQuestion(): Question<L>? {
        val stream = streams.values.firstOrNull { it.hasQuestion }
        if (stream == null) {
            isAskQueued = false
            return null
        }
        return Question(stream, stream.pending.first { it.hasBegun }, stream.row)
    }

    /**
     * [hush] is open from here on, so that whatever ends every hush ends it too.
     * Returns the streams it has to be asked about first, with what to ask.
     */
    private fun open(hush: OpenHush): List<Pair<Held<L>, AudioStream>> {
        var asked = emptyList<Pair<Held<L>, AudioStream>>()
        locked {
            isWatching = true
            look()
            hushes += hush
            asked = streams.values.filter { it.canBeHushed }.map { it to it.row }
            asked.forEach { (stream, _) -> stream.pending += hush }
        }
        return asked
    }

    private fun begin(hush: OpenHush, asked: List<Held<L>>, picked: List<Held<L>>) {
        if (hush !in hushes) return
        hush.hasBegun = true
        asked.forEach { decide(it, hush, it in picked, hush.fade) }
        log.info("turning {} stream(s) down to {} of what they are at", picked.size, hush.to)
    }

    /** Takes in what [hush] was told about [stream], unless something has overtaken the question. */
    private fun decide(stream: Held<L>, hush: OpenHush, isPicked: Boolean, fade: Fade?) {
        if (!stream.takesAnswerOf(hush)) return
        if (isPicked) stream.holds[hush] = Hold().also { it.go(hush.to, fade, timer.nanoTime()) }
        moved += stream
    }

    /** As though [hush] had never been asked for. */
    private fun withdraw(hush: OpenHush) {
        hushes -= hush
        streams.values.forEach { if (it.takesAnswerOf(hush)) moved += it }
    }

    private fun end(hush: OpenHush) = locked {
        if (!hushes.remove(hush)) return@locked
        val time = timer.nanoTime()
        (streams.values + ended).forEach { stream ->
            if (stream.takesAnswerOf(hush)) moved += stream
            val hold = stream.holds[hush] ?: return@forEach
            hold.isEnding = true
            hold.go(1f, hush.fade.takeIf { isThere(stream) }, time)
            stream.dropOver()
            moved += stream
        }
    }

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
                if (wasInterrupted) {
                    wasInterrupted = false
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    /**
     * What the server answers to [question], or null where that throws. One call
     * that fails is not to cost the streams after it their turn.
     */
    private fun <T> attempt(question: () -> T): T? = try {
        question()
    } catch (failure: Throwable) {
        if (failure is InterruptedException) wasInterrupted = true
        log.warn("the server could not be asked: {}", failure.toString())
        null
    }

    private fun wake(time: Long) {
        val isDue = lock.withLock { (time == wakesAt).also { if (it) wakesAt = NEVER } }
        if (isDue) goOn()
    }

    /** Takes in the news and makes the next step of every fade. */
    private fun goOn() = unattended {
        locked {
            if (!isWatching) return@locked
            if (hasNews.getAndSet(false) || arriving.isNotEmpty()) look()
            val time = timer.nanoTime()
            (streams.values + ended).forEach { stream ->
                if (stream.nextStepAt <= time) {
                    stream.advance(time)
                    moved += stream
                }
                if ((stream.retryAt ?: NEVER) <= time) {
                    stream.retryAt = null
                    moved += stream
                }
            }
        }
    }

    /** For what runs on the timer, where nobody else would hear that it failed. */
    private fun unattended(work: () -> Unit) {
        try {
            work()
        } catch (failure: Exception) {
            log.warn("a step of a hush threw: {}", failure.toString())
        }
    }

    private fun choose(id: StreamId, wanted: (Held<L>) -> StreamWrite<L>): Boolean {
        var isTaken = false
        locked {
            isWatching = true
            lookAgain(id)
            send()
            val stream = streams[id] ?: return@locked
            val write = wanted(stream)
            val answer = put(write)
            isTaken = answer == StreamAnswer.TAKEN
            when (answer) {
                StreamAnswer.TAKEN, StreamAnswer.NONE -> {
                    stream.letGo()
                    write.level?.let(stream.volume::choose)
                    write.muted?.let(stream.mute::choose)
                    settle(stream, write, applied = 1f, answer)
                }
                StreamAnswer.REFUSED -> refused(stream, write, applied = 1f)
                StreamAnswer.GONE -> gone(stream, write, applied = 1f)
            }
            moved += stream
        }
        return isTaken
    }

    private fun giveBack() {
        hushes.clear()
        val time = timer.nanoTime()
        (streams.values + ended).forEach { stream ->
            stream.recall(time)
            moved += stream
        }
        send(isLast = true)
    }

    /**
     * Gives back what can be reached until nobody is here any more to do so.
     *
     * A player may have gone on to a stream that no news has come of yet. Or that
     * the server is still setting up, and hands the quiet volume to only then. So
     * one that may be handed something from here is waited for, a moment and no
     * longer.
     */
    private fun giveBackAtLast() {
        lookAndGiveBack()
        // The first time can take seconds where a program does not answer, and a
        // stream that ended meanwhile may have a successor.
        lookAndGiveBack()
        var waited = 0L
        while (waited < LAST_ARRIVAL_NANOS && isExpectingHeir()) {
            timer.pause(LOOK_AGAIN_NANOS)
            waited += LOOK_AGAIN_NANOS
            lookAndGiveBack()
        }
    }

    private fun lookAndGiveBack() {
        look()
        giveBack()
    }

    /** Whether a stream is on its way that the server may hand something from here. */
    private fun isExpectingHeir(): Boolean {
        val time = timer.nanoTime()
        return arriving.values.any { arrival ->
            arrival.isRecent(time) &&
                (streams.values + ended).any { it.isRemembered && it.memory.mayBeSharedWith(arrival.memory) }
        }
    }

    private fun look() {
        val readings = attempt { server.readAll() } ?: return
        hear(readings, streams.keys + arriving.keys)
        hasLooked = true
    }

    private fun lookAgain(id: StreamId) {
        val asked = setOf(id)
        attempt { server.read(asked) }?.let { hear(it, asked) }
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
        val arrival = arriving.getOrPut(id) {
            Arrival(if (hasLooked || !reading.isSettled) timer.nanoTime() else null, reading.memory)
        }
        val level = reading.level ?: return
        val muted = reading.muted ?: return
        if (!reading.isSettled && !isEnding) return
        val stream = Held(reading, arrival.since, Setting(level), Setting(muted))
        inherit(stream, hasNewLevel = true, hasNewMute = true)
        // At the end a value from here is known whatever else is still to come.
        // Any other stream is being set up by somebody, and is their affair.
        if (!reading.isSettled && !stream.isRemembered) return
        stream.measure()
        arriving.remove(id)
        ended.removeAll { it.id == id }
        streams[id] = stream
        if (stream.canBeHushed) stream.awaits(hushes.filterNot { it.leavesAlone(stream.memory.application) })
        moved += stream
    }

    private fun hear(stream: Held<L>, reading: StreamReading<L>) {
        stream.row = reading.stream
        val level = reading.level ?: return
        val muted = reading.muted ?: return
        val lacksLevel = stream.volume.isStillAt(level, server::isSame)
        val lacksMute = stream.mute.isStillAt(muted) { one, other -> one == other }
        if (stream.volume.isWaiting && !lacksLevel || stream.mute.isWaiting && !lacksMute) {
            // It does what it is asked again. Of two things it may have done one,
            // and the other goes out once more, with what was held back since.
            if (lacksLevel) stream.volume.missed(level) else stream.volume.arrived()
            if (lacksMute) stream.mute.missed(muted) else stream.mute.arrived()
            moved += stream
        }
        baseAfterResize(stream, level)?.let { base ->
            stream.volume = stream.volume.resized(level, base)
            stream.measure()
            moved += stream
        }
        val isNewLevel = !stream.volume.isWaiting && !server.isSame(level, stream.volume.now)
        val isNewMute = !stream.mute.isWaiting && muted != stream.mute.now
        if (!isNewLevel && !isNewMute) return
        val volume = stream.volume
        val mute = stream.mute
        if (isNewLevel) {
            stream.volume = Setting(level)
            stream.applied = 1f
        }
        if (isNewMute) stream.mute = Setting(muted)
        if (stream.isNew(timer.nanoTime())) {
            inherit(stream, isNewLevel, isNewMute)
            if (isNewLevel) stream.volume.keepChoiceOf(volume)
            if (isNewMute) stream.mute.keepChoiceOf(mute)
        } else {
            (stream.holds.keys + stream.pending).forEach { it.leaveAlone(stream.memory.application) }
            stream.letGo()
        }
        if (isNewLevel) stream.measure()
        stream.mark(timer.nanoTime())
        replaceMemory(stream, isNewLevel, isNewMute, isOurs = false)
        moved += stream
    }

    /**
     * Where a stream that goes on with another number of channels is without a
     * hush, or null for any other change.
     *
     * A server makes one volume out of those there were and gives it to every
     * channel there is now. Nobody has set anything, and what a hush took off is
     * still off, so it can be put back on. One that is louder than that comes to
     * has been set by somebody, its own application most likely.
     */
    private fun baseAfterResize(stream: Held<L>, level: L): L? {
        val now = stream.volume.now
        if (stream.applied == 1f || stream.volume.isChosen || stream.volume.isWaiting || server.isSame(level, now)) return null
        if (server.isSame(server.flat(level, 1f), server.flat(now, 1f))) return null
        val loudest = stream.row.volume
        val isOneVolume = server.isSame(level, server.flat(level, loudest))
        val isNoLouder = loudest <= stream.loudest * stream.applied * 1.001f
        return if (isOneVolume && isNoLouder) server.scaled(level, 1 / stream.applied) else null
    }

    private fun leave(id: StreamId) {
        arriving.remove(id)
        val stream = streams.remove(id) ?: return
        stream.end()
        ended += stream
    }

    private fun isThere(stream: Held<L>): Boolean = streams[stream.id] === stream

    /**
     * Gives [stream] the record of an earlier one that left the server at what
     * this one is at, for the volume, the mute or both.
     *
     * The server hands on one entry, with the volume and the mute that one stream
     * was at. So a stream that both can be from goes before two that have one
     * each. Only where there is none, as after somebody has changed one of the
     * two, is each looked for by itself.
     *
     * For the same application a volume is told by its number, as long as nothing
     * else has taken its place in the server's memory. A mute is one of two, so
     * there it is only that memory that tells.
     *
     * What another application starts at may be its own as well, since the server
     * may not file by the role at all. So there it takes both at once, the volume
     * to a hair and the mute, and as the server had them since [stream] appeared.
     * In the middle of a fade that is a step or two behind by the time the server
     * is done with the new stream.
     */
    private fun inherit(stream: Held<L>, hasNewLevel: Boolean, hasNewMute: Boolean) {
        val level = stream.volume.now
        val muted = stream.mute.now
        val (family, strangers) = (streams.values + ended)
            .filter { it !== stream && it.memory.mayBeSharedWith(stream.memory) }
            .partition { it.memory.application == stream.memory.application }
        val marked = strangers.filter { it.wasMarkedAt(level, muted, stream.since, server::isSame) }
        fun hasLevel(source: Held<L>) = source.volume.wasLeftAt(level, server::isSame)
        fun hasMute(source: Held<L>) = source.mute.wasLeftAt(muted) { one, other -> one == other }

        val whole = family.firstOrNull { hasLevel(it) && hasMute(it) } ?: marked.firstOrNull(::hasMute)
        val volumeOf = whole ?: family.firstOrNull(::hasLevel) ?: marked.firstOrNull()
        val muteOf = whole ?: family.firstOrNull(::hasMute)
        if (hasNewLevel && volumeOf != null) {
            stream.volume = volumeOf.volume.handOver(level, isInFamily = volumeOf in family)
            stream.applied = volumeOf.applied
        }
        if (hasNewMute && muteOf != null) stream.mute = muteOf.mute.handOver(muted, isInFamily = muteOf in family)
        if (hasNewLevel && volumeOf != null && volumeOf in ended) volumeOf.volume.forget()
        if (hasNewMute && muteOf != null && muteOf in ended) muteOf.mute.forget()
        stream.mark(timer.nanoTime())
    }

    /**
     * What was put on other streams of the application of [stream] is no longer
     * what the server remembers for it.
     */
    private fun replaceMemory(stream: Held<L>, hasLevel: Boolean, hasMute: Boolean, isOurs: Boolean) {
        val time = timer.nanoTime()
        (streams.values + ended).filter { it !== stream && it.memory == stream.memory }.forEach { other ->
            val hasEnded = !isThere(other)
            if (hasLevel) other.volume.replaced(time, hasEnded)
            if (hasMute) other.mute.replaced(time, hasEnded)
            // Somebody else's mute looks like ours from the first moment on.
            if (hasMute && !isOurs) other.mute.forgetWritten()
        }
    }

    /**
     * Brings the server to where every stream in [moved] is to be, one after the
     * other. Each is looked at right before it is written to. What somebody sets
     * on it between the two is lost, so nothing else comes in between.
     *
     * What was asked for and neither answered nor seen is not asked for again,
     * until it shows or until this is what everything is left at.
     */
    private fun send(isLast: Boolean = false) {
        val tried = HashSet<Held<L>>()
        while (moved.isNotEmpty()) {
            val stream = moved.minBy(::patience)
            moved -= stream
            if (stream.isUndecided) continue
            stream.own?.let { turn(it, stream.factor) }
            if (stream in tried || writeFor(stream, isLast) == null && !stream.isWaiting) continue
            if (isThere(stream)) lookAgain(stream.id)
            if (!isThere(stream) && !(server.writesToEnded && stream.holds.isEmpty())) continue
            val write = writeFor(stream, isLast) ?: continue
            val applied = appliedTo(stream)
            tried += stream
            when (val answer = put(write)) {
                StreamAnswer.TAKEN, StreamAnswer.NONE -> settle(stream, write, applied, answer)
                StreamAnswer.REFUSED -> refused(stream, write, applied)
                StreamAnswer.GONE -> gone(stream, write, applied)
            }
        }
    }

    /**
     * Whose turn it is first. A write to a process that does not answer is waited
     * for a long time, so it comes after those to everybody else, and one to the
     * same application right before it.
     */
    private fun patience(stream: Held<L>): Int = when {
        stream.own != null -> 0
        stream.isWaiting -> 3
        streams.values.any { it.isWaiting && it.memory.application == stream.memory.application } -> 2
        else -> 1
    }

    /**
     * Asks for one change. Where that throws it may have been carried out all the
     * same, and the server says so itself.
     */
    private fun put(write: StreamWrite<L>): StreamAnswer {
        attempt { server.write(listOf(write)).single() }?.let { return it }
        val done = doneOf(write) ?: return StreamAnswer.NONE
        return if (done.level == write.level && done.muted == write.muted) StreamAnswer.TAKEN else StreamAnswer.REFUSED
    }

    /** As much of [write] as the server has by now, or null where it does not say. */
    private fun doneOf(write: StreamWrite<L>): StreamWrite<L>? {
        val reading = attempt { server.read(setOf(write.id)) }?.singleOrNull() ?: return null
        return StreamWrite(
            write.id,
            write.level?.takeIf { level -> reading.level?.let { server.isSame(it, level) } ?: false },
            write.muted?.takeIf { it == reading.muted },
        )
    }

    /** By how much the volume of [stream] is to be less than without a hush, as a factor. */
    private fun appliedTo(stream: Held<L>): Float = when {
        // One of ours goes down in its samples, and one that somebody has muted
        // is silent as it is.
        stream.own != null || stream.mute.base || stream.factor == 1f -> 1f
        stream.factor == 0f -> A_HAIR_BELOW
        else -> stream.factor * A_HAIR_BELOW
    }

    /**
     * What brings the server to where [stream] is to be, or null where it is
     * there. Without what is still waited for, unless this [isLast].
     */
    private fun writeFor(stream: Held<L>, isLast: Boolean = false): StreamWrite<L>? {
        val applied = appliedTo(stream)
        val base = stream.volume.base
        val level = if (applied == 1f) base else server.scaled(base, applied)
        val muted = stream.mute.base || stream.own == null && stream.factor == 0f
        val newLevel = level.takeIf { it != stream.volume.now && (isLast || !stream.volume.isWaiting) }
        val newMute = muted.takeIf { it != stream.mute.now && (isLast || !stream.mute.isWaiting) }
        return if (newLevel == null && newMute == null) null else StreamWrite(stream.id, newLevel, newMute)
    }

    private fun turn(own: String, factor: Float) {
        OwnStreams.turn(own, this, factor)
        if (factor == 1f) turnedDown -= own else turnedDown += own
    }

    /**
     * [write] was carried out, or may still be, and the server remembers it for
     * the application. [applied] is by how much its volume is less than without a
     * hush.
     */
    private fun settle(stream: Held<L>, write: StreamWrite<L>, applied: Float, answer: StreamAnswer) {
        val time = timer.nanoTime()
        val isAnswered = answer != StreamAnswer.NONE
        if (isAnswered) {
            stream.retryAt = null
            stream.refusals = 0
        }
        write.level?.let {
            stream.volume.put(it, isAnswered, time)
            stream.applied = applied
        }
        write.muted?.let { stream.mute.put(it, isAnswered, time) }
        stream.mark(time)
        replaceMemory(stream, write.level != null, write.muted != null, isOurs = true)
    }

    /**
     * The record stays as it was, but for what was carried out of [write] all the
     * same, a mute without its volume for one. What is owed is asked for again
     * after a while, and by the next step or the end of a hush in any case.
     */
    private fun refused(stream: Held<L>, write: StreamWrite<L>, applied: Float) {
        val done = doneOf(write)
        if (done != null && (done.level != null || done.muted != null)) settle(stream, done, applied, StreamAnswer.TAKEN)
        if (writeFor(stream) == null) return
        if (stream.refusals == 0) log.info("the server did not let {} be changed", stream.id)
        stream.retryAt = timer.nanoTime() + (RETRY_NANOS shl minOf(stream.refusals, MOST_DOUBLINGS))
        stream.refusals++
    }

    /**
     * Whoever was asked for [write] does not know the stream. That may be a
     * connection that is behind, or has been lost, so only one that the server
     * does not list either has ended.
     */
    private fun gone(stream: Held<L>, write: StreamWrite<L>, applied: Float) {
        val isListed = attempt { server.read(setOf(stream.id)) }?.isNotEmpty() ?: true
        if (isListed) refused(stream, write, applied) else leave(stream.id)
    }

    private fun tidy() {
        val time = timer.nanoTime()
        val oldestArrival = arriving.values.mapNotNull { it.since }.minOrNull()
        (streams.values + ended).forEach { it.expire(time, oldestArrival) }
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
        if (!isAskQueued && streams.values.any { it.hasQuestion }) {
            isAskQueued = true
            timer.after(0, ::ask)
        }
        val time = timer.nanoTime()
        // One that takes longer is not about to be done with, and an event says
        // when it is.
        val isLookingAgain = arriving.values.any { it.isRecent(time) }
        var next = if (isLookingAgain) time + LOOK_AGAIN_NANOS else NEVER
        (streams.values + ended).forEach { stream ->
            next = minOf(next, stream.nextStepAt, stream.retryAt ?: NEVER)
            // One that is past its time already waits for a stream to arrive.
            stream.lingersUntil(after = time)?.let { next = minOf(next, it) }
        }
        if (next >= wakesAt) return
        wakesAt = next
        timer.after((next - time).coerceAtLeast(0)) { wake(next) }
    }

    internal companion object {
        /**
         * What a hush sets is this much of what it was asked for. A fortieth of a
         * decibel, which nobody hears and a mixer rounds away, and three times as
         * much as a server does.
         */
        const val A_HAIR_BELOW = 0.997f

        private const val NEVER = Long.MAX_VALUE

        private const val LOOK_AGAIN_NANOS = 10_000_000L

        /** Several times what a server takes to set a stream up, and little to whoever closes a mixer. */
        private const val LAST_ARRIVAL_NANOS = 300_000_000L

        /** How long a refusal stands before the same is asked for again, and twice as long after each. */
        private const val RETRY_NANOS = 1_000_000_000L

        /** So never more than about a minute apart. */
        private const val MOST_DOUBLINGS = 6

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

/** How long a server may take to note what a stream is at, for the next one. */
private const val BEHIND_NANOS = 200_000_000L

/** Past the longest any mixer takes to call a stream settled that nothing more is heard of. */
private const val ARRIVING_NANOS = 2_000_000_000L

/** Not a data class, because two hushes that say the same are still two. */
private class OpenHush(
    val to: Float,
    val fade: Fade?,
    private val which: (AudioStream) -> Boolean,
    private val end: (OpenHush) -> Unit,
) : Hush {

    /** False while it is asked about the streams that were there first. Until then it is asked about no other. */
    var hasBegun = false

    private val leftAlone = HashSet<String>()

    /** Somebody else has had the last word on [application]. */
    fun leaveAlone(application: String) {
        leftAlone += application
    }

    fun leavesAlone(application: String): Boolean = application in leftAlone

    /** For a stream that comes later, on a thread where nobody catches what the caller's code throws. */
    fun picks(row: AudioStream): Boolean = try {
        which(row)
    } catch (failure: Throwable) {
        log.warn("a hush could not be asked about {}: {}", row.id, failure.toString())
        false
    }

    override fun close() {
        try {
            end(this)
        } catch (failure: Exception) {
            log.warn("the end of a hush threw: {}", failure.toString())
        }
    }
}

/** Something to ask [hush] about [stream], which looked like [row] when that came up. */
private class Question<L : Any>(val stream: Held<L>, val hush: OpenHush, val row: AudioStream)

/** A stream the server is not done with yet. [since] is as in [Held.since]. */
private class Arrival(val since: Long?, val memory: StreamMemory) {

    /** Whether it may be done with any moment, and not only once its application goes on. */
    fun isRecent(time: Long): Boolean = since != null && time - since < ARRIVING_NANOS
}

/** Where a hush had a stream on the server, which is what the server remembered meanwhile. */
private class Mark<L : Any>(val level: L, val muted: Boolean) {

    /** When something else took its place, or null while nothing has. */
    var until: Long? = null
}

/** What one hush does to one stream. Each has a fade of its own, and none waits for another's. */
private class Hold {

    /** Where the hush has the stream at this moment, of where it is without any. */
    var factor = 1f
        private set

    /** Whether the hush has been closed, and this is its way back. */
    var isEnding = false

    private var way: Way? = null

    val isOver: Boolean get() = isEnding && way == null

    val nextStepAt: Long get() = way?.let { it.timeOf(it.taken + 1) } ?: Long.MAX_VALUE

    /** By a [fade], or at once where there is none. */
    fun go(to: Float, fade: Fade?, time: Long) {
        if (fade == null || fade.millis == 0L) {
            way = null
            factor = to
        } else {
            way = Way(factor, to, time, fade)
        }
    }

    fun advance(time: Long) {
        val current = way ?: return
        val step = current.stepAt(time)
        if (step == current.taken) return
        current.taken = step
        factor = current.factorAt(step)
        if (step == current.steps) way = null
    }

    fun stop() {
        way = null
    }
}

/** One stream, there or ended. */
private class Held<L : Any>(
    reading: StreamReading<L>,
    /** When it appeared, or null for one that was there before anybody looked. */
    val since: Long?,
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

    /**
     * The hushes that have yet to be asked about this stream, or are being asked.
     * One that is not in here any more when the answer comes has been overtaken:
     * the hush was closed, the stream has ended, or somebody has moved it.
     */
    val pending = LinkedHashSet<OpenHush>()

    val hasQuestion: Boolean get() = pending.any { it.hasBegun }

    /** Those of [pending] that had begun when it appeared. */
    private val awaited = HashSet<OpenHush>()

    /**
     * Whether nobody knows yet where it is to be. A player's next stream starts
     * where a hush had the last one, and is not to be heard in between.
     */
    val isUndecided: Boolean get() = awaited.isNotEmpty()

    val holds = LinkedHashMap<OpenHush, Hold>()

    /** Where its hushes have it, of where it is without any. The deepest counts. */
    val factor: Float get() = holds.values.minOfOrNull { it.factor } ?: 1f

    val nextStepAt: Long get() = holds.values.minOfOrNull { it.nextStepAt } ?: Long.MAX_VALUE

    /** By how much the volume last put on it is less than it is without a hush. */
    var applied = 1f

    /** What another application may have been handed, the latest last. */
    private val marks = ArrayDeque<Mark<L>>()

    /** Its loudest channel without a hush, linear and held to full. */
    var loudest = 1f
        private set

    /** When to ask again for what the server refused. */
    var retryAt: Long? = null

    /** How often in a row it has. */
    var refusals = 0

    val owes: Int get() = listOf(volume, mute).count { it.isOwed }

    val isHeld: Boolean get() = holds.isNotEmpty()

    /** Whether something it was asked for has neither been answered nor shown. */
    val isWaiting: Boolean get() = volume.isWaiting || mute.isWaiting

    fun isNew(time: Long): Boolean = since != null && time - since < NEW_NANOS

    /** Whether the server may hand what was written here to another stream. */
    val isRemembered: Boolean get() = volume.isRemembered || mute.isRemembered

    /** Takes note of where the server has it by now, if that is somewhere a hush has put it. */
    fun mark(time: Long) {
        val last = marks.lastOrNull()
        if (last != null && last.until == null) last.until = time
        if (applied != 1f) marks += Mark(volume.now, mute.now)
        if (marks.size > MOST_WRITTEN) marks.removeFirst()
    }

    /** Whether a stream that appeared [since] then can have been handed this [level] and this mute from here. */
    fun wasMarkedAt(level: L, muted: Boolean, since: Long?, isSame: (L, L) -> Boolean): Boolean {
        if (!volume.wasLeftAt(level, isSame)) return false
        val first = since?.let { it - BEHIND_NANOS } ?: Long.MAX_VALUE
        return marks.any { (it.until ?: Long.MAX_VALUE) >= first && it.muted == muted && isSame(it.level, level) }
    }

    /** It has just appeared, and [hushes] have to be asked about it first. */
    fun awaits(hushes: List<OpenHush>) {
        pending += hushes
        awaited += hushes.filter { it.hasBegun }
    }

    /** Whether the answer of [hush] was still waited for. From here on it is not. */
    fun takesAnswerOf(hush: OpenHush): Boolean {
        awaited -= hush
        return pending.remove(hush)
    }

    /** Takes note of how loud it is, by the row it has now. */
    fun measure() {
        loudest = row.volume / applied
    }

    fun advance(time: Long) {
        holds.values.forEach { it.advance(time) }
        dropOver()
    }

    /** Forgets the hushes that have been closed and are all the way back. */
    fun dropOver() {
        holds.values.removeIf { it.isOver }
    }

    fun letGo() {
        holds.clear()
        pending.clear()
        awaited.clear()
    }

    fun recall(time: Long) {
        letGo()
        volume.recall(time)
        mute.recall(time)
    }

    /** It is not there any more, and only the server's memory of it counts. */
    fun end() {
        pending.clear()
        awaited.clear()
        retryAt = null
        holds.values.forEach { it.stop() }
        dropOver()
        volume.end()
        mute.end()
    }

    /** The first moment after [after] at which something here is of no more use. */
    fun lingersUntil(after: Long): Long? =
        listOfNotNull(volume.lingersUntil, mute.lingersUntil).filter { it > after }.minOrNull()

    fun expire(time: Long, oldestArrival: Long?) {
        volume.expire(time, oldestArrival)
        mute.expire(time, oldestArrival)
        val first = minOf(time, oldestArrival ?: time) - LINGER_NANOS
        marks.removeIf { mark -> mark.until?.let { it < first } ?: false }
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
    var isChosen = false
        private set

    /** What the server may remember for the application from here. */
    private val written = ArrayDeque<T>()

    /** When the server took something else in its place, which takes a moment to get about. */
    private var replacedAt: Long? = null

    /** Where it was before something was put that has neither been answered nor shown, and may still be. */
    private var before: T? = null

    val isWaiting: Boolean get() = before != null

    val isOwed: Boolean get() = found != null

    private val original: T get() = found ?: base

    val isRemembered: Boolean get() = isOwed || written.isNotEmpty()

    val lingersUntil: Long? get() = replacedAt?.let { it + LINGER_NANOS }

    /** What takes a hush off it, or null where there is none on it. */
    fun wayBack(): T? = base.takeIf { it != now }

    fun choose(value: T) {
        isChosen = value != original
        base = value
    }

    fun put(value: T, isAnswered: Boolean, time: Long) {
        if (isAnswered) before = null else if (before == null) before = now
        if (found == null) found = now
        now = value
        replacedAt = null
        written += value
        if (written.size > MOST_WRITTEN) written.removeFirst()
        if (!isChosen && now == base) pay(time)
    }

    /** Whether a stream that is at [value] has yet to do what it was asked. */
    fun isStillAt(value: T, isSame: (T, T) -> Boolean): Boolean = before?.let { isSame(it, value) } ?: false

    /** What was put has shown, or something else has. */
    fun arrived() {
        before = null
    }

    /** What was put will not show, and the server still has it at [value]. */
    fun missed(value: T) {
        before = null
        now = value
        if (!isChosen && value == found) forget()
    }

    /** The same after the server has made [value] of what was put, which is [base] without a hush. */
    fun resized(value: T, base: T): Setting<T> {
        val after = Setting(value)
        after.base = base
        after.found = base
        after.written += value
        return after
    }

    /** Nothing is owed any more. */
    private fun pay(time: Long) {
        settleUp()
        replaced(time, hasEnded = false)
    }

    private fun settleUp() {
        base = original
        found = null
        isChosen = false
    }

    /** The server remembers something else for the application. For a stream that [hasEnded] that settles it. */
    fun replaced(time: Long, hasEnded: Boolean) {
        if (hasEnded) settleUp()
        if (written.isNotEmpty() && replacedAt == null) replacedAt = time
    }

    fun recall(time: Long) {
        base = original
        isChosen = false
        if (isOwed && now == base) pay(time)
    }

    /** The stream has ended. What the server has forgotten since is owed to nobody then. */
    fun end() {
        if (written.isEmpty() || replacedAt != null) settleUp()
    }

    fun forget() {
        settleUp()
        forgetWritten()
    }

    fun forgetWritten() {
        written.clear()
        replacedAt = null
    }

    /** A stream that was on its way before may still turn out to have been handed the value. */
    fun expire(time: Long, oldestArrival: Long?) {
        val end = lingersUntil ?: return
        if (time >= end && (oldestArrival == null || oldestArrival > end)) forgetWritten()
    }

    /** Whether a stream that is at [value] may have it from here, and not from before it was changed. */
    fun wasLeftAt(value: T, isSame: (T, T) -> Boolean): Boolean =
        !isSame(value, original) && written.any { isSame(it, value) }

    /**
     * The same record for another stream, which is at [value]. What was chosen
     * for one application by its name is nothing to a stream of another.
     */
    fun handOver(value: T, isInFamily: Boolean): Setting<T> {
        val heir = Setting(value)
        heir.base = if (isInFamily) base else original
        heir.found = original
        heir.isChosen = isInFamily && isChosen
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
