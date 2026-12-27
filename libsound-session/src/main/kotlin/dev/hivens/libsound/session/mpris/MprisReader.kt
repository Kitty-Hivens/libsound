package dev.hivens.libsound.session.mpris

import dev.hivens.libsound.Capabilities
import dev.hivens.libsound.Capability
import dev.hivens.libsound.ForeignPlayer
import dev.hivens.libsound.PlaybackState
import dev.hivens.libsound.PlayerEvent
import dev.hivens.libsound.SessionCommand
import dev.hivens.libsound.SessionReader
import dev.hivens.libsound.TrackMetadata
import dev.hivens.libsound.dbus.DBusAbi
import dev.hivens.libsound.dbus.DBusConnection
import dev.hivens.libsound.dbus.allocateUtf8
import dev.hivens.libsound.dbus.appendInt64
import dev.hivens.libsound.dbus.appendString
import dev.hivens.libsound.dbus.appendVariantBoolean
import dev.hivens.libsound.dbus.appendVariantDouble
import dev.hivens.libsound.dbus.appendVariantString
import dev.hivens.libsound.dbus.argType
import dev.hivens.libsound.dbus.next
import dev.hivens.libsound.dbus.readBoolean
import dev.hivens.libsound.dbus.readCString
import dev.hivens.libsound.dbus.readDouble
import dev.hivens.libsound.dbus.readInt32
import dev.hivens.libsound.dbus.readInt64
import dev.hivens.libsound.dbus.readString
import dev.hivens.libsound.dbus.readStringArray
import dev.hivens.libsound.dbus.recurse
import dev.hivens.libsound.dbus.recurseOrNull
import dev.hivens.libsound.session.ignoringFailure
import org.slf4j.LoggerFactory
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Everyone else's players.
 *
 * Lists whoever owns a name under the MPRIS prefix, reads their state, follows
 * it as it changes, and asks them to do things. The last part is control of
 * another application and is deliberately here: a player owning an MPRIS name
 * published a control surface and says through `CanControl` whether it means
 * it, which is a different arrangement from reaching into the sound server's
 * stream list.
 *
 * ## Reading is a round trip per player, once it is known
 *
 * A `PropertiesChanged` arrives with the changed properties in it, so a player
 * is followed for nothing after its first read, and [players] serves what it
 * already holds. What it still asks every player for is the player interface,
 * because that is where the properties the specification leaves out of change
 * signals live: `Position` above all, which moves every second and is never
 * signalled, and `CanControl`, which a player is not expected to announce. The
 * root interface is read once per player, when it is first seen.
 *
 * Every question goes on the wire before any answer is waited for, so a call
 * costs the slowest player's reply rather than the sum of them, and a player
 * that never answers costs one reply timeout however many others there are.
 *
 * ## Its own connection
 *
 * Not the publisher's. They would work on one, but a reader that shares a
 * connection with a session sees its own signals come back and has to filter
 * them out by sender, and getting that wrong is a player that watches itself.
 */
internal class MprisReader private constructor(
    private val bus: DBusConnection,
) : SessionReader {

    private val log = LoggerFactory.getLogger("libsound.Mpris")

    private val symbols = bus.symbols

    private val closed = AtomicBoolean(false)

    private val listeners = CopyOnWriteArrayList<(PlayerEvent) -> Unit>()

    /** Last known state per bus name, so a change signal can be merged into it. */
    private val known = HashMap<String, ForeignPlayer>()

    /**
     * How many times a signal has changed each row, guarded by [known].
     *
     * [players] asks every player over the bus and writes the answers back
     * afterwards, and a signal that arrives in between is newer than what it is
     * about to write. Without a mark to compare, the write puts the row back to
     * before the change, a subscriber has already been told about the change,
     * and the next unrelated signal merges onto the old value and reports the
     * change undone.
     */
    private val merges = HashMap<String, Long>()

    /**
     * How many `Seeked` signals each row has taken, guarded by [known].
     *
     * The narrower mark beside [merges], for the one field a re-read is for. A
     * signal about the track or the playback state says nothing about where in
     * the track the player is, so a position read across one is still the
     * freshest there is. A seek is the only thing newer.
     */
    private val seeks = HashMap<String, Long>()

    /** Round trips this reader has made, for the test that holds [players] to one per player. */
    private val roundTrips = AtomicLong()

    /** Unique sender to well-known name. Fixed for as long as a player lives. */
    private val owners = ConcurrentHashMap<String, String>()

    /**
     * Changes that arrived from a player while its first read was still out,
     * by the unique name of the owner being read, and guarded by [known].
     *
     * Keyed by owner rather than by name because a name can change hands while
     * a slow read is in flight, and the changes of the owner that left must not
     * land on the one that arrived. Applied in order on top of what the read
     * returns, which is correct whichever side of the read each change was on:
     * one from before it is already in the answer and applies as itself, and
     * one from after is newer than the answer.
     */
    private val appearing = HashMap<String, MutableList<(ForeignPlayer) -> ForeignPlayer>>()

    /**
     * The same kind of buffer for a player [players] is reading for the first
     * time, guarded by [known].
     *
     * Kept apart from [appearing] because the two reads can overlap, and each
     * folds its own copy over its own answer: the changes are property values,
     * so laying them down twice changes nothing. Removed when the owner leaves,
     * which is how a listing learns that the answer it is holding belongs to
     * an application that has gone, and must not be written back as a row.
     */
    private val listing = HashMap<String, MutableList<(ForeignPlayer) -> ForeignPlayer>>()

    /**
     * Events reach consumers here, never on the bus thread.
     *
     * The rule both audio backends needed: the natural response to "a player
     * changed" is to read something, and reading from the thread that would
     * deliver the answer is a loop waiting for itself.
     */
    private val dispatch = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "libsound-mpris-events").apply { isDaemon = true }
    }

    /**
     * Where a player that has just appeared is read, apart from [dispatch].
     *
     * The read is two round trips to an application that has only just claimed
     * its name, and nothing obliges it to answer. On the event thread a player
     * that took the request and never replied held every other player's events
     * for the whole reply timeout. Here it holds only its own appearance. A
     * thread per read rather than one for all, so that two such players arriving
     * together do not queue behind each other either.
     */
    private val appearances = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "libsound-mpris-appear").apply { isDaemon = true }
    }

    override val capabilities: Capabilities = Capabilities.of(Capability.SESSION_READ)

    override val isOpen: Boolean get() = !closed.get() && bus.isOpen

    override fun players(): List<ForeignPlayer> {
        if (closed.get()) return emptyList()
        val names = listNames().filter { it.startsWith(Mpris.BUS_NAME_PREFIX) }
        if (names.isEmpty()) return emptyList()
        val held = ArrayList<String>()
        val unseen = ArrayList<String>()
        val mergeMarks = HashMap<String, Long?>()
        val seekMarks = HashMap<String, Long?>()
        synchronized(known) {
            names.forEach { name ->
                if (name in known) {
                    held += name
                    mergeMarks[name] = merges[name]
                    seekMarks[name] = seeks[name]
                } else {
                    unseen += name
                }
            }
        }

        // One wave: the player interface of every held row, which is where the
        // properties no signal carries live, and the owner of every name not
        // seen yet, which is what the changes it sends from here on are keyed by.
        val first = askAll(
            held.map { Question(getAllMessage(it, Mpris.PLAYER_INTERFACE), ::replyOf) } +
                unseen.map { Question(nameOwnerMessage(it), ::stringOf) },
        )
        val heldParts = held.indices.associate { held[it] to first[it] as Reply? }
        val owned = HashMap<String, String>()
        synchronized(known) {
            unseen.forEachIndexed { at, name ->
                val owner = first[held.size + at] as String? ?: return@forEachIndexed
                owners[owner] = name
                // The bucket rather than what is in it: a row nobody has an
                // answer for yet still needs somewhere for the changes arriving
                // meanwhile to land.
                if (owner !in listing) listing[owner] = mutableListOf()
                owned[name] = owner
            }
        }

        // The second wave, for those only: both interfaces, with every change
        // the player sends meanwhile kept in [listing] to lay over the answer.
        val firstSeen = unseen.filter { it in owned }
        val second = askAll(
            firstSeen.flatMap { name ->
                listOf(
                    Question(getAllMessage(name, Mpris.PLAYER_INTERFACE), ::replyOf),
                    Question(getAllMessage(name, Mpris.ROOT_INTERFACE), ::replyOf),
                )
            },
        )

        return synchronized(known) {
            names.mapNotNull { name ->
                if (name in heldParts) {
                    placeHeld(name, heldParts[name], mergeMarks[name], seekMarks[name])
                } else {
                    val at = firstSeen.indexOf(name)
                    if (at < 0) return@mapNotNull null
                    placeFirstSeen(name, owned.getValue(name), second[2 * at] as Reply?, second[2 * at + 1] as Reply?)
                }
            }
        }
    }

    /**
     * A held row with the player interface's answer laid over it, or as it was
     * where the answer cannot be trusted. Caller holds [known].
     */
    private fun placeHeld(name: String, part: Reply?, mergeMark: Long?, seekMark: Long?): ForeignPlayer? {
        // Gone while this was asking, and the bus knows best.
        val row = known[name] ?: return null
        // No answer this time, so what the signals built stands.
        if (part == null) return row
        // Answered by an owner the name no longer has. It changed hands while
        // this was asking, and the answer describes the application that left.
        if (part.sender == null || owners[part.sender] != name) return row
        // A signal that arrived while this was asking is newer than the answer,
        // except about the position, which no signal but a seek ever carries.
        val answered = if (merges[name] == mergeMark) withPlayer(row, part.values) else row
        val placed = if (seeks[name] == seekMark) {
            answered.copy(positionMicros = part.values[Mpris.PROP_POSITION] as? Long ?: answered.positionMicros)
        } else {
            answered
        }
        known[name] = placed
        return placed
    }

    /**
     * A row for a player read here for the first time, held from now on when
     * the read was whole. Caller holds [known].
     */
    private fun placeFirstSeen(name: String, owner: String, player: Reply?, root: Reply?): ForeignPlayer? {
        val queued = listing.remove(owner)
            // The owner left while this was reading, or another read of the
            // same owner finished first and its row is the one to show.
            ?: return known[name]
        // Nobody answered, or somebody other than the owner this asked about.
        if (player == null || player.sender != owner) return known[name]
        val read = rowOf(name, player.values, root?.values.orEmpty())
        // Without the root the row would name the player by its bus suffix and
        // say it can neither be raised nor quit, and nothing would ever correct
        // that, since a held row's root is not asked again. Shown once, not
        // held, so the next listing reads it as new.
        if (root == null || root.sender != owner) return known[name] ?: read
        val row = queued.fold(known[name] ?: read) { current, change -> change(current) }
        known[name] = row
        merges[name] = (merges[name] ?: 0L) + 1
        return row
    }

    /** Round trips this reader has made since it opened. */
    internal fun roundTripsSoFar(): Long = roundTrips.get()

    override fun control(playerId: String, command: SessionCommand): Boolean {
        if (closed.get()) return false
        return Arena.ofConfined().use { call ->
            val (iface, member, argument) = when (command) {
                SessionCommand.Play -> Triple(Mpris.PLAYER_INTERFACE, "Play", null)
                SessionCommand.Pause -> Triple(Mpris.PLAYER_INTERFACE, "Pause", null)
                SessionCommand.PlayPause -> Triple(Mpris.PLAYER_INTERFACE, "PlayPause", null)
                SessionCommand.Stop -> Triple(Mpris.PLAYER_INTERFACE, "Stop", null)
                SessionCommand.Next -> Triple(Mpris.PLAYER_INTERFACE, "Next", null)
                SessionCommand.Previous -> Triple(Mpris.PLAYER_INTERFACE, "Previous", null)
                is SessionCommand.Seek -> Triple(Mpris.PLAYER_INTERFACE, "Seek", command.offsetMicros)
                is SessionCommand.SetPosition ->
                    Triple(Mpris.PLAYER_INTERFACE, "SetPosition", command.positionMicros)
                // Raise and Quit are the root's, not the player's. Both are
                // offers the target published and advertises through CanRaise
                // and CanQuit, which is why they are here at all: this asks a
                // player to do what it said it would accept.
                SessionCommand.Raise -> Triple(Mpris.ROOT_INTERFACE, "Raise", null)
                SessionCommand.Quit -> Triple(Mpris.ROOT_INTERFACE, "Quit", null)
                // The rest are properties rather than methods, so they go
                // through Properties.Set like Volume always did.
                is SessionCommand.SetVolume ->
                    return@use setProperty(call, playerId, Mpris.PLAYER_INTERFACE, Mpris.PROP_VOLUME) {
                        symbols.appendVariantDouble(call, it, command.volume)
                    }
                is SessionCommand.SetLoop ->
                    return@use setProperty(call, playerId, Mpris.PLAYER_INTERFACE, Mpris.PROP_LOOP_STATUS) {
                        symbols.appendVariantString(call, it, Mpris.loopOf(command.loop))
                    }
                is SessionCommand.SetShuffle ->
                    return@use setProperty(call, playerId, Mpris.PLAYER_INTERFACE, Mpris.PROP_SHUFFLE) {
                        symbols.appendVariantBoolean(call, it, command.shuffle)
                    }
                is SessionCommand.SetFullscreen ->
                    return@use setProperty(call, playerId, Mpris.ROOT_INTERFACE, Mpris.PROP_FULLSCREEN) {
                        symbols.appendVariantBoolean(call, it, command.fullscreen)
                    }
            }
            val message = playerCall(call, playerId, iface, member) ?: return@use false
            if (argument != null) {
                val iter = call.allocate(DBusAbi.MESSAGE_ITER_LAYOUT)
                symbols.handle("dbus_message_iter_init_append").invokeExact(message, iter) as Unit
                if (command is SessionCommand.SetPosition) {
                    // SetPosition takes the track id first, and the player drops
                    // the command when it names a track that is no longer
                    // current -- which is the whole reason it is carried. The id
                    // read off that player is the path it published, so it goes
                    // back untouched: escaping it here named a track nobody had
                    // and every seek sent from this side was discarded.
                    symbols.appendString(
                        call, iter, DBusAbi.TYPE_OBJECT_PATH, Mpris.foreignTrackPath(command.trackId),
                    )
                }
                symbols.appendInt64(call, iter, argument)
            }
            val reply = ask(message) ?: return@use false
            ignoringFailure { symbols.handle("dbus_message_unref").invokeExact(reply) as Unit }
            true
        }
    }

    override fun onChange(handler: (PlayerEvent) -> Unit): () -> Unit {
        listeners.add(handler)
        return { listeners.remove(handler) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        listeners.clear()
        // Waited for, not merely signalled. An appearance read goes through
        // downcall handles bound to the arena bus.close() is about to free.
        // Interrupted rather than left to finish, since one may be waiting on a
        // player that is never going to answer.
        appearances.shutdownNow()
        dispatch.shutdown()
        ignoringFailure { appearances.awaitTermination(2, TimeUnit.SECONDS) }
        ignoringFailure { dispatch.awaitTermination(2, TimeUnit.SECONDS) }
        bus.close()
    }

    // -- incoming --------------------------------------------------------------

    private fun handle(message: MemorySegment): Boolean {
        if ((symbols.handle("dbus_message_get_type").invokeExact(message) as Int) != DBusAbi.MESSAGE_TYPE_SIGNAL) {
            return false
        }
        val iface = readMessageString("dbus_message_get_interface", message)
        val member = readMessageString("dbus_message_get_member", message)
        return when {
            iface == "org.freedesktop.DBus" && member == "NameOwnerChanged" -> {
                onNameOwnerChanged(message); true
            }
            iface == Mpris.PROPERTIES_INTERFACE && member == "PropertiesChanged" -> {
                onPropertiesChanged(message); true
            }
            iface == Mpris.PLAYER_INTERFACE && member == "Seeked" -> {
                onSeeked(message); true
            }
            else -> false
        }
    }

    /** A player appearing or leaving, which the bus tells everyone about. */
    private fun onNameOwnerChanged(message: MemorySegment) {
        Arena.ofConfined().use { call ->
            val iter = call.allocate(DBusAbi.MESSAGE_ITER_LAYOUT)
            if ((symbols.handle("dbus_message_iter_init").invokeExact(message, iter) as Int) == 0) return
            val name = symbols.readString(call, iter) ?: return
            if (!name.startsWith(Mpris.BUS_NAME_PREFIX)) return
            symbols.next(iter)
            val oldOwner = symbols.readString(call, iter)
            symbols.next(iter)
            val newOwner = symbols.readString(call, iter)

            // This signal carries both halves of the mapping every later
            // PropertiesChanged has to resolve, so record it here. Without it
            // the first change from each player costs a GetNameOwner round trip
            // per player already known -- on the bus thread, inside a handler
            // that is documented not to block.
            oldOwner?.takeIf { it.isNotEmpty() }?.let { owners.remove(it) }
            newOwner?.takeIf { it.isNotEmpty() }?.let { owners[it] = name }

            // A name that changes hands is one application leaving and another
            // arriving under the same name, and is told as both. Kept as one
            // row, it would go on describing the application that left: the
            // reader serves what it holds, and nothing the new owner signals
            // would mention the properties it happens to share with the old.
            if (!oldOwner.isNullOrEmpty()) {
                synchronized(known) {
                    known.remove(name)
                    merges.remove(name)
                    seeks.remove(name)
                    appearing.remove(oldOwner)
                    listing.remove(oldOwner)
                    // Queued under the lock, which is what orders it against an
                    // appearance finishing on another thread: whichever takes
                    // the lock first is also first in the event queue.
                    emit(PlayerEvent.Gone(name))
                }
            }
            if (!newOwner.isNullOrEmpty()) appear(name, newOwner)
        }
    }

    /**
     * Read a player that has just claimed its name, and announce it.
     *
     * Not on the bus thread, which would block it on a round trip to somebody
     * who has only just arrived, and not on [dispatch], where a player that
     * never answers would hold every other player's events behind it. Changes
     * it sends while the read is out are kept in [appearing] and laid over the
     * answer, rather than dropped for want of a row to merge into.
     */
    private fun appear(name: String, owner: String) {
        synchronized(known) { appearing[owner] = mutableListOf() }
        runCatching {
            appearances.execute {
                val read = runCatching { read(name) }
                    .onFailure { log.debug("reading {} failed: {}", name, it.message) }
                    .getOrNull()
                synchronized(known) {
                    // Gone, or claimed by somebody else, while it was being read.
                    val queued = appearing.remove(owner) ?: return@synchronized
                    if (read == null || closed.get()) return@synchronized
                    // players() may have listed it while this was out, and then
                    // its row is the base. The queue still goes over it: every
                    // change since the appearance is in there, in order, so the
                    // last word on each property is the newest one either way.
                    val player = queued.fold(known[name] ?: read) { row, change -> change(row) }
                    known[name] = player
                    merges[name] = (merges[name] ?: 0L) + 1
                    emit(PlayerEvent.Appeared(player))
                }
            }
        }.onFailure {
            synchronized(known) { appearing.remove(owner) }
            log.debug("player appearance dropped, the reader is closing")
        }
    }

    /**
     * Merge [change] into the row of the player that [sender] owns, or keep it
     * for the read that is still out for that player. Answers the merged row,
     * or null when there is nothing to announce yet. On [dispatch]. [seek] marks
     * a change that moved the position, which [players] must not read over.
     */
    private fun update(
        sender: String,
        seek: Boolean = false,
        change: (ForeignPlayer) -> ForeignPlayer,
    ): ForeignPlayer? {
        synchronized(known) {
            listing[sender]?.add(change)
            appearing[sender]?.let { queued ->
                queued.add(change)
                return null
            }
        }
        val id = knownIdForOwner(sender) ?: return null
        return synchronized(known) {
            val previous = known[id] ?: return@synchronized null
            val updated = change(previous)
            known[id] = updated
            merges[id] = (merges[id] ?: 0L) + 1
            if (seek) seeks[id] = (seeks[id] ?: 0L) + 1
            updated
        }
    }

    private fun onPropertiesChanged(message: MemorySegment) {
        val sender = readMessageString("dbus_message_get_sender", message) ?: return
        val change = readChange(message) ?: return
        // Resolved and merged off the bus thread. Turning a sender into the
        // name it is known by can cost a round trip, and a handler that makes
        // one is a handler blocking the connection the answer has to come back
        // on, which the connection's own documentation says not to do.
        onDispatch {
            val merged = update(sender) { merge(it, change.iface, change.changed, change.invalidated) }
                ?: return@onDispatch
            deliver(PlayerEvent.Changed(merged))
        }
    }

    /** One signal's payload, read on the bus thread and carried off it. */
    private class Change(
        val iface: String,
        val changed: Map<String, Any?>,
        val invalidated: List<String>,
    )

    private fun readChange(message: MemorySegment): Change? = Arena.ofConfined().use { call ->
        val iter = call.allocate(DBusAbi.MESSAGE_ITER_LAYOUT)
        if ((symbols.handle("dbus_message_iter_init").invokeExact(message, iter) as Int) == 0) return null
        // Both interfaces, because Fullscreen is a root property and the
        // signal names the interface its properties came from.
        val iface = symbols.readString(call, iter)
        if (iface != Mpris.PLAYER_INTERFACE && iface != Mpris.ROOT_INTERFACE) return null
        symbols.next(iter)
        val changed = readVariantDict(call, iter)
        symbols.next(iter)
        // A property the player stopped carrying arrives here rather than
        // in the dictionary, since there is no new value to send. Reading
        // it is how a repeat button drawn from LoopStatus goes away again.
        val invalidated = symbols.readStringArray(call, iter)
        if (changed.isEmpty() && invalidated.isEmpty()) return null
        Change(iface, changed, invalidated)
    }

    private fun onSeeked(message: MemorySegment) {
        val sender = readMessageString("dbus_message_get_sender", message) ?: return
        val position = Arena.ofConfined().use { call ->
            val iter = call.allocate(DBusAbi.MESSAGE_ITER_LAYOUT)
            if ((symbols.handle("dbus_message_iter_init").invokeExact(message, iter) as Int) == 0) {
                return@use null
            }
            symbols.readInt64(call, iter)
        } ?: return
        onDispatch {
            val merged = update(sender, seek = true) { it.copy(positionMicros = position) } ?: return@onDispatch
            deliver(PlayerEvent.Changed(merged))
        }
    }

    /** Hand work to the dispatch thread, or drop it where the reader is closing. */
    private fun onDispatch(body: () -> Unit) {
        runCatching { dispatch.execute(body) }
            .onFailure { log.debug("signal dropped, the reader is closing") }
    }

    /**
     * Map a unique sender back to the well-known name we know it by.
     *
     * Signals carry `:1.42`, never the readable name, so without this every
     * change from every player looks like it came from nobody. Resolved by
     * asking the bus, and cached in [owners] because it does not change while a
     * player lives.
     */
    private fun knownIdForOwner(sender: String): String? {
        owners[sender]?.let { return it }
        val resolved = synchronized(known) { known.keys.toList() }
            .firstOrNull { nameOwner(it) == sender }
        if (resolved != null) owners[sender] = resolved
        return resolved
    }

    // -- reads -----------------------------------------------------------------

    /**
     * A call to a player, which fails where the player is not running.
     *
     * Some players install a service file, and the bus starts one of those for
     * any message addressed to it. A player somebody has just closed would come
     * back because a widget still holding its name asked it to pause.
     */
    private fun playerCall(call: Arena, name: String, iface: String, member: String): MemorySegment? {
        val message = bus.newCall(call, name, Mpris.OBJECT_PATH, iface, member) ?: return null
        symbols.handle("dbus_message_set_auto_start").invokeExact(message, 0) as Unit
        return message
    }

    /** One round trip, counted. */
    private fun ask(message: MemorySegment): MemorySegment? {
        roundTrips.incrementAndGet()
        return bus.call(message)
    }

    private fun listNames(): List<String> = Arena.ofConfined().use { call ->
        val message = bus.newCall(call, DBUS_SERVICE, DBUS_PATH, DBUS_SERVICE, "ListNames")
            ?: return emptyList()
        val reply = ask(message) ?: return emptyList()
        try {
            val iter = call.allocate(DBusAbi.MESSAGE_ITER_LAYOUT)
            if ((symbols.handle("dbus_message_iter_init").invokeExact(reply, iter) as Int) == 0) {
                return emptyList()
            }
            symbols.readStringArray(call, iter)
        } finally {
            ignoringFailure { symbols.handle("dbus_message_unref").invokeExact(reply) as Unit }
        }
    }

    private fun nameOwner(name: String): String? =
        askAll(listOf(Question(nameOwnerMessage(name), ::stringOf))).single() as String?

    /** Both interfaces of one player, asked together, or null when it went away mid-read. */
    private fun read(name: String): ForeignPlayer? {
        val (player, root) = askAll(
            listOf(
                Question(getAllMessage(name, Mpris.PLAYER_INTERFACE), ::replyOf),
                Question(getAllMessage(name, Mpris.ROOT_INTERFACE), ::replyOf),
            ),
        )
        return rowOf(name, (player as Reply? ?: return null).values, (root as Reply?)?.values.orEmpty())
    }

    /** A whole row out of what the two interfaces answered. */
    private fun rowOf(name: String, player: Map<String, Any?>, root: Map<String, Any?>): ForeignPlayer =
        withPlayer(
            ForeignPlayer(
                id = name,
                // Falls back to the bus suffix: a player without an Identity is
                // still a player, and an unnamed row is worse than an ugly one.
                identity = (root[Mpris.PROP_IDENTITY] as? String)?.takeIf { it.isNotBlank() }
                    ?: name.removePrefix(Mpris.BUS_NAME_PREFIX),
                playback = PlaybackState.STOPPED,
                metadata = TrackMetadata.EMPTY,
                positionMicros = player[Mpris.PROP_POSITION] as? Long ?: 0L,
                canControl = false,
                canGoNext = false,
                canGoPrevious = false,
                loop = null,
                shuffle = null,
                fullscreen = root[Mpris.PROP_FULLSCREEN] as? Boolean,
                canRaise = root[Mpris.PROP_CAN_RAISE] as? Boolean ?: false,
                canQuit = root[Mpris.PROP_CAN_QUIT] as? Boolean ?: false,
                canSetFullscreen = root[Mpris.PROP_CAN_SET_FULLSCREEN] as? Boolean ?: false,
            ),
            player,
        )

    /**
     * [row] with everything the player interface answered laid over it, the
     * position aside, which [players] places itself because a seek can be
     * newer than the answer.
     */
    private fun withPlayer(row: ForeignPlayer, player: Map<String, Any?>): ForeignPlayer = row.copy(
        playback = Mpris.stateOf(player[Mpris.PROP_PLAYBACK_STATUS] as? String),
        metadata = metadataOf(player[Mpris.PROP_METADATA]),
        canControl = player[Mpris.PROP_CAN_CONTROL] as? Boolean ?: false,
        canGoNext = player[Mpris.PROP_CAN_GO_NEXT] as? Boolean ?: false,
        canGoPrevious = player[Mpris.PROP_CAN_GO_PREVIOUS] as? Boolean ?: false,
        // Null rather than a default, because these are optional in the
        // specification: a widget reading a missing property as false would
        // draw a shuffle button for a player that never offered one.
        loop = Mpris.modeOf(player[Mpris.PROP_LOOP_STATUS] as? String),
        shuffle = player[Mpris.PROP_SHUFFLE] as? Boolean,
    )

    /** One message to send, and how to read what comes back. */
    private class Question(val message: MemorySegment?, val read: (MemorySegment) -> Any?)

    /** A `GetAll` answer, with the unique name of whoever sent it. */
    private class Reply(val sender: String?, val values: Map<String, Any?>)

    /**
     * Every question on the wire before any answer is waited for, and each
     * answer read and released, in the order asked. Null for a question that
     * could not be built and for one nobody answered.
     */
    private fun askAll(questions: List<Question>): List<Any?> {
        val sent = questions.mapNotNull { it.message }
        if (sent.isEmpty()) return questions.map { null }
        roundTrips.addAndGet(sent.size.toLong())
        val replies = bus.callAll(sent).iterator()
        return questions.map { question ->
            if (question.message == null) return@map null
            val reply = replies.next() ?: return@map null
            try {
                runCatching { question.read(reply) }.getOrNull()
            } finally {
                ignoringFailure { symbols.handle("dbus_message_unref").invokeExact(reply) as Unit }
            }
        }
    }

    /**
     * `GetAll` on one interface of one player. libdbus copies every string into
     * the message as it is appended, so the arena can go before it is sent.
     */
    private fun getAllMessage(name: String, iface: String): MemorySegment? = Arena.ofConfined().use { call ->
        val message = playerCall(call, name, Mpris.PROPERTIES_INTERFACE, "GetAll") ?: return null
        val iter = call.allocate(DBusAbi.MESSAGE_ITER_LAYOUT)
        symbols.handle("dbus_message_iter_init_append").invokeExact(message, iter) as Unit
        symbols.appendString(call, iter, DBusAbi.TYPE_STRING, iface)
        message
    }

    private fun nameOwnerMessage(name: String): MemorySegment? = Arena.ofConfined().use { call ->
        val message = bus.newCall(call, DBUS_SERVICE, DBUS_PATH, DBUS_SERVICE, "GetNameOwner") ?: return null
        val iter = call.allocate(DBusAbi.MESSAGE_ITER_LAYOUT)
        symbols.handle("dbus_message_iter_init_append").invokeExact(message, iter) as Unit
        symbols.appendString(call, iter, DBusAbi.TYPE_STRING, name)
        message
    }

    /**
     * A `GetAll` reply, stamped by the bus with the unique name of its sender,
     * which is what tells an answer from the owner asked about apart from one
     * sent by whoever holds the name now.
     */
    private fun replyOf(reply: MemorySegment): Reply? = Arena.ofConfined().use { call ->
        val iter = call.allocate(DBusAbi.MESSAGE_ITER_LAYOUT)
        if ((symbols.handle("dbus_message_iter_init").invokeExact(reply, iter) as Int) == 0) return null
        Reply(readMessageString("dbus_message_get_sender", reply), readVariantDict(call, iter))
    }

    private fun stringOf(reply: MemorySegment): String? = Arena.ofConfined().use { call ->
        val iter = call.allocate(DBusAbi.MESSAGE_ITER_LAYOUT)
        if ((symbols.handle("dbus_message_iter_init").invokeExact(reply, iter) as Int) == 0) return null
        symbols.readString(call, iter)
    }

    /**
     * An `a{sv}` into a map, with each variant read by whatever it turned out
     * to hold.
     *
     * Players disagree about types for the same key -- `mpris:length` shows up
     * as both int64 and uint64 in the wild -- so the reader follows the wire
     * rather than the specification, and a key whose type it does not recognise
     * is dropped instead of guessed at.
     */
    private fun readVariantDict(call: Arena, iter: MemorySegment): Map<String, Any?> {
        if (symbols.argType(iter) != DBusAbi.TYPE_ARRAY) return emptyMap()
        val array = symbols.recurseOrNull(call, iter) ?: return emptyMap()
        val values = mutableMapOf<String, Any?>()
        while (symbols.argType(array) != DBusAbi.TYPE_INVALID) {
            // Every recursion here is into something a peer wrote. An `as`
            // where an `a{sv}` was expected leaves the cursor on a string, and
            // recursing into one aborts the process from inside libdbus, so a
            // shape that is not the one this reads stops the walk instead.
            val entry = symbols.recurseOrNull(call, array) ?: break
            val key = symbols.readString(call, entry)
            symbols.next(entry)
            val variant = symbols.recurseOrNull(call, entry) ?: break
            if (key != null) {
                when (symbols.argType(variant)) {
                    DBusAbi.TYPE_STRING, DBusAbi.TYPE_OBJECT_PATH ->
                        values[key] = symbols.readString(call, variant)
                    DBusAbi.TYPE_INT64, DBusAbi.TYPE_UINT64 ->
                        values[key] = symbols.readInt64(call, variant)
                    DBusAbi.TYPE_DOUBLE -> values[key] = symbols.readDouble(call, variant)
                    DBusAbi.TYPE_BOOLEAN -> values[key] = symbols.readBoolean(call, variant)
                    DBusAbi.TYPE_INT32, DBusAbi.TYPE_UINT32 -> values[key] = symbols.readInt32(call, variant)
                    // An array is either `as` or `a{sv}` -- artists or the
                    // metadata map -- and the variant's own type does not say
                    // which. Reading both as string arrays turned every track's
                    // metadata into an empty list, silently, because an `a{sv}`
                    // read that way yields nothing rather than failing.
                    DBusAbi.TYPE_ARRAY -> {
                        val element = symbols.recurse(call, variant)
                        values[key] = if (symbols.argType(element) == DBusAbi.TYPE_DICT_ENTRY) {
                            readVariantDict(call, variant)
                        } else {
                            symbols.readStringArray(call, variant)
                        }
                    }
                    DBusAbi.TYPE_VARIANT -> values[key] = null
                    else -> Unit
                }
            }
            symbols.next(array)
        }
        return values
    }

    @Suppress("UNCHECKED_CAST")
    private fun metadataOf(raw: Any?): TrackMetadata {
        val map = raw as? Map<String, Any?> ?: return TrackMetadata.EMPTY
        return TrackMetadata(
            title = map[Mpris.KEY_TITLE] as? String,
            artists = (map[Mpris.KEY_ARTIST] as? List<String>).orEmpty(),
            album = map[Mpris.KEY_ALBUM] as? String,
            albumArtists = (map[Mpris.KEY_ALBUM_ARTIST] as? List<String>).orEmpty(),
            durationMicros = map[Mpris.KEY_LENGTH] as? Long,
            trackNumber = map[Mpris.KEY_TRACK_NUMBER] as? Int,
            artUrl = map[Mpris.KEY_ART_URL] as? String,
            trackId = map[Mpris.KEY_TRACK_ID] as? String,
        )
    }

    private fun merge(
        previous: ForeignPlayer,
        iface: String?,
        changed: Map<String, Any?>,
        invalidated: List<String>,
    ): ForeignPlayer = when (iface) {
        Mpris.ROOT_INTERFACE -> previous.copy(
            // A player without an Identity keeps the name it was listed under,
            // the same fallback the first read makes, because a row that went
            // blank is worse than one that never changed.
            identity = (changed[Mpris.PROP_IDENTITY] as? String)?.takeIf { it.isNotBlank() }
                ?: previous.identity,
            fullscreen = optional(previous.fullscreen, Mpris.PROP_FULLSCREEN, changed, invalidated),
            // The three flags say what the player will accept, and a player is
            // free to change its mind while it runs. Invalidated means the
            // property is gone, and a capability nobody advertises is one a
            // widget must not draw.
            canRaise = flag(previous.canRaise, Mpris.PROP_CAN_RAISE, changed, invalidated),
            canQuit = flag(previous.canQuit, Mpris.PROP_CAN_QUIT, changed, invalidated),
            canSetFullscreen = flag(
                previous.canSetFullscreen, Mpris.PROP_CAN_SET_FULLSCREEN, changed, invalidated,
            ),
        )
        else -> previous.copy(
            playback = changed[Mpris.PROP_PLAYBACK_STATUS]?.let { Mpris.stateOf(it as? String) }
                ?: previous.playback,
            metadata = if (Mpris.PROP_METADATA in changed) {
                metadataOf(changed[Mpris.PROP_METADATA])
            } else {
                previous.metadata
            },
            canControl = changed[Mpris.PROP_CAN_CONTROL] as? Boolean ?: previous.canControl,
            canGoNext = changed[Mpris.PROP_CAN_GO_NEXT] as? Boolean ?: previous.canGoNext,
            canGoPrevious = changed[Mpris.PROP_CAN_GO_PREVIOUS] as? Boolean ?: previous.canGoPrevious,
            // Mentioned in the signal means the answer comes from the signal,
            // including when it is a mode this library does not model: reading
            // that as "unchanged" leaves players() and this disagreeing about
            // the same player, and a widget's repeat button appearing or
            // vanishing depending on which of the two last spoke.
            loop = when {
                Mpris.PROP_LOOP_STATUS in invalidated -> null
                Mpris.PROP_LOOP_STATUS in changed ->
                    Mpris.modeOf(changed[Mpris.PROP_LOOP_STATUS] as? String)
                else -> previous.loop
            },
            shuffle = optional(previous.shuffle, Mpris.PROP_SHUFFLE, changed, invalidated),
        )
    }

    /**
     * What an optional boolean is now: unchanged where the signal did not
     * mention it, and gone where the player said it no longer carries it.
     */
    private fun optional(
        previous: Boolean?,
        key: String,
        changed: Map<String, Any?>,
        invalidated: List<String>,
    ): Boolean? = when {
        key in invalidated -> null
        key in changed -> changed[key] as? Boolean
        else -> previous
    }

    /**
     * The same, for a flag that says what the player will accept.
     *
     * Absent reads as false rather than as null: these are answers about
     * whether a control may be drawn, and the specification's own default for
     * one a player does not publish is that it may not.
     */
    private fun flag(
        previous: Boolean,
        key: String,
        changed: Map<String, Any?>,
        invalidated: List<String>,
    ): Boolean = when {
        key in invalidated -> false
        key in changed -> changed[key] as? Boolean ?: false
        else -> previous
    }

    /**
     * Set one property on somebody else's player, on the interface that carries
     * it: Volume, LoopStatus and Shuffle belong to the player and Fullscreen to
     * the root.
     *
     * False covers both a player that is gone and one that refused, because
     * both come back as no reply. A refusal is the ordinary answer for an
     * optional property the target does not carry, which is what
     * [ForeignPlayer.loop] and its neighbours are read for beforehand.
     */
    private fun setProperty(
        call: Arena,
        playerId: String,
        iface: String,
        property: String,
        value: (MemorySegment) -> Unit,
    ): Boolean {
        val message = playerCall(call, playerId, Mpris.PROPERTIES_INTERFACE, "Set") ?: return false
        val iter = call.allocate(DBusAbi.MESSAGE_ITER_LAYOUT)
        symbols.handle("dbus_message_iter_init_append").invokeExact(message, iter) as Unit
        symbols.appendString(call, iter, DBusAbi.TYPE_STRING, iface)
        symbols.appendString(call, iter, DBusAbi.TYPE_STRING, property)
        value(iter)
        val reply = ask(message) ?: return false
        ignoringFailure { symbols.handle("dbus_message_unref").invokeExact(reply) as Unit }
        return true
    }

    private fun readMessageString(accessor: String, message: MemorySegment): String? =
        (symbols.handle(accessor).invokeExact(message) as MemorySegment).readCString()

    private fun emit(event: PlayerEvent) {
        onDispatch { deliver(event) }
    }

    /** Already on the dispatch thread, which is the only thread that calls this. */
    private fun deliver(event: PlayerEvent) {
        listeners.toList().forEach { listener ->
            runCatching { listener(event) }
                .onFailure { log.warn("player listener threw: {}", it.message) }
        }
    }

    internal companion object {
        private val log = LoggerFactory.getLogger("libsound.Mpris")

        private const val DBUS_SERVICE = "org.freedesktop.DBus"
        private const val DBUS_PATH = "/org/freedesktop/DBus"

        /** Open a reader, or null when there is no session bus. */
        fun openOrNull(): SessionReader? {
            val bus = DBusConnection.openOrNull("mpris-read") ?: return null
            val reader = MprisReader(bus)
            bus.onMessage(reader::handle)
            bus.start()
            // Everything a player says about itself, plus the bus telling us
            // when one arrives or leaves.
            // Narrowed by path, which is what keeps this connection from being
            // woken by every property change on the bus. The specification
            // fixes one object path for every player, so nothing is lost, and
            // what is saved is a wakeup and an arena for each of logind,
            // NetworkManager, UPower and whatever else is talking. The
            // interface is deliberately not matched on: a signal names the
            // interface whose properties moved in its first argument, and this
            // reader wants two of them.
            bus.addMatch(
                "type='signal',interface='${Mpris.PROPERTIES_INTERFACE}'," +
                    "member='PropertiesChanged',path='${Mpris.OBJECT_PATH}'",
            )
            bus.addMatch("type='signal',interface='${Mpris.PLAYER_INTERFACE}',member='Seeked'")
            bus.addMatch(
                "type='signal',sender='$DBUS_SERVICE',interface='$DBUS_SERVICE',member='NameOwnerChanged'",
            )
            return reader
        }
    }
}
