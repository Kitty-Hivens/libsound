package dev.hivens.libsound.audio.pulse

/**
 * A burst of subscription events, reduced to what a subscriber needs told.
 *
 * The server sends an event per change, and somebody dragging a volume slider
 * produces one per pointer frame, all about the same stream. Answering each on
 * its own was a fresh read of that stream per event, which is most of a second
 * of round trips for a drag a person finishes in less. So the events that pile
 * up while one batch is being answered are answered together, and a stream that
 * changed twenty times is read once.
 *
 * Pure, so the rules are checked without a server.
 */
internal object PulseEventBatch {

    /** What the server said happened, one event. */
    enum class Kind { NEW, CHANGE, REMOVE }

    class Event(val handle: PulseStreamHandle, val kind: Kind)

    /** What a subscriber is told about one stream. */
    enum class Outcome { APPEARED, CHANGED, GONE }

    class Told(val handle: PulseStreamHandle, val outcome: Outcome)

    /**
     * The batch in the order its streams were first mentioned, each stream's
     * own events collapsed.
     *
     * Within one stream, a run of NEW and CHANGE is one outcome, read once:
     * APPEARED if the run held a NEW, CHANGED otherwise. A REMOVE ends the run
     * and is GONE, and repeats of it are one. A stream that was removed and then
     * appeared again under the same index keeps both halves, in order, because
     * a subscriber holding the first stream has to be told it went.
     *
     * Order across streams is by first mention. Two streams' events carry no
     * order a subscriber can rely on, and keeping one would mean answering the
     * same stream more than once per batch.
     */
    fun reduce(events: List<Event>): List<Told> {
        val byStream = LinkedHashMap<PulseStreamHandle, MutableList<Outcome>>()
        for (event in events) {
            val told = byStream.getOrPut(event.handle) { mutableListOf() }
            val last = told.lastOrNull()
            when (event.kind) {
                Kind.REMOVE -> if (last != Outcome.GONE) told += Outcome.GONE
                Kind.NEW -> when (last) {
                    null, Outcome.GONE -> told += Outcome.APPEARED
                    Outcome.CHANGED -> told[told.lastIndex] = Outcome.APPEARED
                    Outcome.APPEARED -> Unit
                }
                Kind.CHANGE -> when (last) {
                    null, Outcome.GONE -> told += Outcome.CHANGED
                    Outcome.APPEARED, Outcome.CHANGED -> Unit
                }
            }
        }
        return byStream.flatMap { (handle, told) -> told.map { Told(handle, it) } }
    }
}
