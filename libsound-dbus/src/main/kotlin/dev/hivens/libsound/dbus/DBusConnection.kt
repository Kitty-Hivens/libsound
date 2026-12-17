package dev.hivens.libsound.dbus

import org.slf4j.LoggerFactory
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A private bus connection and the single thread that owns it.
 *
 * ## One thread, not two
 *
 * The obvious design puts the blocking poll on one thread and outgoing sends on
 * another, so a caller never waits on a flush. libtray shipped exactly that and
 * measured what it costs: libdbus serialises all socket work behind a
 * per-connection io-path lock, and `dbus_connection_read_write` holds that lock
 * for the whole of its blocking poll. Every send from the other thread waited
 * the poll out, so a property query took about a second to answer and opening a
 * menu took two.
 *
 * So polling and sending share this thread, and the queues are drained around
 * the wait.
 *
 * ## The wait is on the bus, not on a clock
 *
 * `dbus_connection_read_write` blocks for the whole interval it is given and
 * nothing can break it early, so for as long as the loop waited that way, the
 * interval was the latency of everything a caller queued: measured at 3 to 99 ms
 * for a published signal, and at one interval per round trip for a read of
 * another player, which is a second for three of them.
 *
 * [LoopWakeup] is what removes that. The loop waits on the connection's own
 * descriptor beside one of ours, [submit] writes to ours, and the interval that
 * remains is a heartbeat. Where the wait cannot be built -- a transport with no
 * descriptor, a libc without `eventfd` -- the timed `read_write` stays, slower
 * and correct.
 *
 * ## Every message crosses the socket on this thread
 *
 * Including round trips. The first cut let [call] run
 * `dbus_connection_send_with_reply_and_block` on the caller's thread while the
 * loop kept polling, and the integration test caught it as a one-in-three flake:
 * `dbus_connection_pop_message` takes messages straight off the incoming queue,
 * replies to pending calls included, so the loop was stealing the answer the
 * caller was blocked waiting for. That is the same message theft the family met
 * on a shared connection, except both thieves are ours.
 *
 * So [call] hands the round trip to this thread and waits on a future, which is
 * the shape libnotify already uses for the same reason.
 *
 * ## The loop never waits on a peer
 *
 * It used to make that round trip with `send_with_reply_and_block`, which meant
 * the loop stalled for as long as the peer took. A peer that took the request
 * and never answered held the whole connection for the full timeout: no signal
 * was read, and every other caller's round trip queued behind it. For a reader
 * of other players that is one wedged application freezing every widget that
 * follows the rest.
 *
 * So the loop sends the call, notes its serial, and goes back to the bus. Every
 * message it pops is checked for a reply serial first, and one that names a
 * waiting round trip completes it instead of reaching a handler. That is the
 * same match `dbus_connection_dispatch` makes, which a loop built on
 * `pop_message` never calls, and it is why the theft above cannot happen here:
 * the loop is the one taking replies, and it hands each to the caller it
 * belongs to. Deadlines are the loop's to keep for the same reason. libdbus
 * keeps none for a call it was only asked to send.
 *
 * [send] is fire-and-forget from any thread. A message handler runs on this
 * thread, so a [call] made from one is the exception and still blocks: queueing
 * it would have the thread waiting for itself.
 */
@InternalDBusApi
class DBusConnection private constructor(
    val symbols: DBusSymbols,
    val connection: MemorySegment,
    private val threadLabel: String,
) : AutoCloseable {

    private val log = LoggerFactory.getLogger("libsound.DBus")

    private val open = AtomicBoolean(true)

    /** Outgoing messages, drained by [ioThread] between polls. */
    private val outgoing = LinkedBlockingQueue<MemorySegment>()

    /** Round trips, run by [ioThread] so nothing races it for the reply. */
    private val tasks = LinkedBlockingQueue<Runnable>()

    private val handlers = mutableListOf<(MemorySegment) -> Boolean>()

    /**
     * Round trips that are on the wire and unanswered, by the serial libdbus
     * gave the call. Touched only by [ioThread], which sends them, matches their
     * replies and expires them.
     */
    private val pending = HashMap<Int, PendingReply>()

    /** One round trip in flight, waiting for the reply that names its serial. */
    private class PendingReply(
        val future: CompletableFuture<MemorySegment?>,
        val deadlineNanos: Long,
        val timeoutMillis: Int,
        val onError: ((String) -> Unit)?,
    )

    /**
     * A round trip queued for [ioThread] to send.
     *
     * A class rather than a lambda so that [close] can tell it from the other
     * tasks: run after the loop has stopped, it would put a call on the wire that
     * nothing is left to match a reply to, and its caller would wait out the
     * whole timeout. Abandoned, the caller hears at once.
     */
    private inner class RoundTrip(
        private val message: MemorySegment,
        private val timeoutMillis: Int,
        private val onError: ((String) -> Unit)?,
        val future: CompletableFuture<MemorySegment?>,
    ) : Runnable {
        override fun run() = sendForReply(message, timeoutMillis, onError, future)

        fun abandon() {
            release(message)
            future.complete(null)
        }
    }

    /**
     * Held across every submission and across the flag flip and the drain in
     * [close], so nothing is queued onto a thread that has stopped.
     *
     * Checking the flag and then queueing is two steps, and [close] can run
     * whole between them: the message then sits in a queue nobody polls, it is
     * never unreffed, and its caller waits out the full reply timeout for an
     * answer no thread is going to produce.
     */
    private val submission = Any()

    private val ioThread = Thread(::run, "libsound-dbus-$threadLabel").apply { isDaemon = true }

    /**
     * What ends the loop's wait, or null where one could not be built.
     *
     * Null is the old behaviour rather than a failure: the loop falls back to a
     * timed `read_write` and everything still works, at the latency that cost.
     */
    private val wakeup: LoopWakeup? = LoopWakeup.openOrNull(symbols, connection)

    val isOpen: Boolean get() = open.get()

    /**
     * Queue [into], or answer false because the connection is closing.
     *
     * The wake is inside the monitor rather than after it, which is what makes
     * [close] able to reason about it: close flips the flag under the same
     * monitor, so no wake can be in flight once it has, and the descriptor is
     * safe to give back when the thread has stopped.
     */
    private fun <T> submit(into: LinkedBlockingQueue<T>, item: T): Boolean = synchronized(submission) {
        if (!open.get()) return false
        // offer rather than put: the queue is unbounded, so the two agree on
        // everything except that put takes its lock interruptibly, and a caller
        // that arrives already interrupted would throw out of here holding a
        // message nobody then releases.
        into.offer(item)
        wakeup?.wake()
        true
    }

    /** Everything a queue is still holding. Called under [submission] by [close]. */
    private fun <T> drain(from: LinkedBlockingQueue<T>): List<T> =
        generateSequence { from.poll() }.toList()

    /**
     * Register a message handler. Returns true from the handler when it consumed
     * the message. Called on the I/O thread with nothing held, and a handler that
     * blocks blocks the connection, so it must not.
     */
    fun onMessage(handler: (MemorySegment) -> Boolean) {
        synchronized(handlers) { handlers.add(handler) }
    }

    fun start() {
        ioThread.start()
    }

    /**
     * Queue a message to go out. Takes ownership: the I/O thread unrefs it, and
     * a closed connection unrefs it here rather than leaking.
     */
    fun send(message: MemorySegment) {
        if (message.address() == 0L) return
        if (!submit(outgoing, message)) release(message)
    }

    /**
     * Send and wait for the reply, on the calling thread. Returns null when the
     * peer did not answer -- absent, or past [timeoutMillis].
     *
     * The reply is the caller's to unref.
     *
     * Safe from a message handler, which runs on the I/O thread: the round trip
     * is then made inline rather than queued, because queueing it would have
     * that thread waiting for itself. The first version only documented the
     * hazard and an integration test walked straight into it -- a handler
     * resolving a signal's sender back to a well-known name is an obvious thing
     * to do, and it hung for the whole timeout every time.
     */
    fun call(
        message: MemorySegment,
        timeoutMillis: Int = DEFAULT_REPLY_TIMEOUT_MS,
        onError: ((String) -> Unit)? = null,
    ): MemorySegment? {
        if (!open.get()) {
            release(message)
            return null
        }
        if (Thread.currentThread() === ioThread) return blockingCall(message, timeoutMillis, onError)
        val future = enqueue(message, timeoutMillis, onError) ?: return null
        return awaitReply(future, backstopDeadline(timeoutMillis))
    }

    /**
     * Send every message and wait for all the replies, which answer in the
     * order the messages were given. Null where a peer did not answer, exactly
     * as [call] would have said.
     *
     * Every call is on the wire before any reply is waited for, so the wait is
     * the slowest peer's rather than the sum of them all. A reader asking ten
     * players for their state, two of which never answer, waits one reply
     * timeout and not two, and the eight that answered cost one round trip of
     * latency between them rather than eight.
     *
     * The replies are the caller's to unref. From a message handler, which
     * runs on the I/O thread, the calls are made one after another for the
     * reason [call] gives.
     */
    fun callAll(messages: List<MemorySegment>, timeoutMillis: Int = DEFAULT_REPLY_TIMEOUT_MS): List<MemorySegment?> {
        if (Thread.currentThread() === ioThread) return messages.map { blockingCall(it, timeoutMillis) }
        val futures = messages.map { message ->
            if (open.get()) enqueue(message, timeoutMillis, null) else null.also { release(message) }
        }
        // One deadline for the lot, because they went out together.
        val deadline = backstopDeadline(timeoutMillis)
        return futures.map { future -> future?.let { awaitReply(it, deadline) } }
    }

    /**
     * Queue one round trip for the I/O thread, or give the message back and
     * answer null because the connection closed between the caller's check and
     * the queue. The caller then hears now rather than after the full timeout on
     * a thread that has already stopped.
     */
    private fun enqueue(
        message: MemorySegment,
        timeoutMillis: Int,
        onError: ((String) -> Unit)?,
    ): CompletableFuture<MemorySegment?>? {
        val future = CompletableFuture<MemorySegment?>()
        if (submit(tasks, RoundTrip(message, timeoutMillis, onError, future))) return future
        release(message)
        return null
    }

    /**
     * When a caller stops waiting on the loop. The loop expires a call at its
     * own deadline, so this is the backstop for a loop that is itself stuck,
     * not the timeout: a caller that waits forever is a caller the I/O thread
     * can hang.
     */
    private fun backstopDeadline(timeoutMillis: Int): Long =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(effectiveTimeout(timeoutMillis) + TASK_PICKUP_SLACK_MS)

    private fun awaitReply(future: CompletableFuture<MemorySegment?>, deadlineNanos: Long): MemorySegment? =
        runCatching {
            future.get(maxOf(0L, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS)
        }.getOrElse {
            if (it is InterruptedException) {
                Thread.currentThread().interrupt()
                log.debug("round trip abandoned, the caller was interrupted")
            } else {
                log.warn("round trip did not complete in time: {}", it.message)
            }
            // Claim the answer so a late one is released. Losing the race here
            // means it landed while the wait was running out, and then it is
            // sitting in a future nobody will read.
            if (!future.complete(null)) {
                runCatching { future.getNow(null) }.getOrNull()?.let { release(it) }
            }
            null
        }

    private fun release(message: MemorySegment) {
        ignoringFailure { symbols.handle("dbus_message_unref").invokeExact(message) as Unit }
    }

    /**
     * Put a round trip on the wire and leave the reply to the loop. On the I/O
     * thread only, like every send.
     *
     * The message is released here whatever happens: `dbus_connection_send`
     * keeps a reference of its own for as long as the message is queued.
     */
    private fun sendForReply(
        message: MemorySegment,
        timeoutMillis: Int,
        onError: ((String) -> Unit)?,
        future: CompletableFuture<MemorySegment?>,
    ) {
        try {
            // Given up on before the loop got to it, which only a stuck loop
            // makes possible. Sending it now would be a call nobody waits for.
            if (future.isDone) return
            val serial = Arena.ofConfined().use { call ->
                val out = call.allocate(ValueLayout.JAVA_INT)
                val sent = runCatching {
                    symbols.handle("dbus_connection_send").invokeExact(connection, message, out) as Int
                }.getOrDefault(0)
                if (sent == 0) null else out.get(ValueLayout.JAVA_INT, 0)
            }
            if (serial == null) {
                log.debug("round trip could not be queued, out of memory or disconnected")
                future.complete(null)
                return
            }
            val timeout = effectiveTimeout(timeoutMillis)
            pending[serial] = PendingReply(
                future = future,
                deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout.toLong()),
                timeoutMillis = timeout,
                onError = onError,
            )
            ignoringFailure { symbols.handle("dbus_connection_flush").invokeExact(connection) as Unit }
        } finally {
            release(message)
        }
    }

    /**
     * Hand a popped reply to the round trip waiting for it. True when it was
     * one, in which case the message now belongs to that caller or has been
     * released, and no handler sees it.
     *
     * The caller's error callback runs before the future completes, so whatever
     * it records is visible to the caller once [call] returns.
     */
    private fun completePending(message: MemorySegment): Boolean {
        if (pending.isEmpty()) return false
        val type = symbols.handle("dbus_message_get_type").invokeExact(message) as Int
        if (type != DBusAbi.MESSAGE_TYPE_METHOD_RETURN && type != DBusAbi.MESSAGE_TYPE_ERROR) return false
        val serial = symbols.handle("dbus_message_get_reply_serial").invokeExact(message) as Int
        val waiting = pending.remove(serial) ?: return false
        if (type == DBusAbi.MESSAGE_TYPE_ERROR) {
            // Already out of the table, so nothing else will ever complete this
            // future: a refusal that cannot be read is still a refusal.
            val refusal = runCatching { errorOf(message) }.getOrDefault("an error reply that could not be read")
            log.debug("round trip answered with an error: {}", refusal)
            waiting.onError?.let { report -> ignoringFailure { report(refusal) } }
            waiting.future.complete(null)
            release(message)
        } else if (!waiting.future.complete(message)) {
            // The caller stopped waiting. A reply nobody takes is a reply nobody
            // unrefs, and a peer that has wedged hands one out per call for as
            // long as it stays wedged.
            release(message)
        }
        return true
    }

    /** The name and text of an error reply, the way a blocking call reports them. */
    private fun errorOf(message: MemorySegment): String = Arena.ofConfined().use { call ->
        val error = call.allocate(DBusAbi.ERROR_LAYOUT)
        symbols.handle("dbus_error_init").invokeExact(error) as Unit
        ignoringFailure { symbols.handle("dbus_set_error_from_message").invokeExact(error, message) as Int }
        takeError(symbols, error) ?: "an error reply with no name"
    }

    /**
     * Fail every round trip whose deadline has passed, the way libdbus fails a
     * blocking call that ran out, and answer how long until the next one is due.
     */
    private fun expireOverdue(now: Long): Long {
        if (pending.isEmpty()) return Long.MAX_VALUE
        var nextDue = Long.MAX_VALUE
        val overdue = pending.entries.iterator()
        while (overdue.hasNext()) {
            val (_, waiting) = overdue.next()
            val left = waiting.deadlineNanos - now
            if (left > 0) {
                nextDue = minOf(nextDue, left)
                continue
            }
            overdue.remove()
            fail(waiting, "$NO_REPLY: no reply within ${waiting.timeoutMillis} ms")
        }
        return nextDue
    }

    /** Fail everything still waiting, because no reply is going to come. */
    private fun failAllPending(why: String) {
        val all = pending.values.toList()
        pending.clear()
        all.forEach { fail(it, why) }
    }

    private fun fail(waiting: PendingReply, why: String) {
        waiting.onError?.let { report -> ignoringFailure { report(why) } }
        waiting.future.complete(null)
    }

    /**
     * The blocking round trip, for the one caller that cannot wait on the loop:
     * a message handler, which runs on the loop.
     *
     * [onError] gets the peer's own words for a refusal. A caller that has to
     * explain the failure to a user needs them: "org.freedesktop.DBus.Error
     * .AccessDenied" is an answer, and a null reply on its own is not.
     */
    private fun blockingCall(
        message: MemorySegment,
        timeoutMillis: Int,
        onError: ((String) -> Unit)? = null,
    ): MemorySegment? =
        Arena.ofConfined().use { call ->
            val error = call.allocate(DBusAbi.ERROR_LAYOUT)
            symbols.handle("dbus_error_init").invokeExact(error) as Unit
            try {
                val reply = symbols.handle("dbus_connection_send_with_reply_and_block")
                    .invokeExact(connection, message, timeoutMillis, error) as MemorySegment
                takeError(symbols, error)?.let {
                    log.debug("round trip answered with an error: {}", it)
                    onError?.invoke(it)
                }
                if (reply.address() == 0L) null else reply
            } finally {
                ignoringFailure { symbols.handle("dbus_message_unref").invokeExact(message) as Unit }
            }
        }

    /**
     * Claim a well-known name. Returns the libdbus reply code; MPRIS needs
     * [DBusAbi.REQUEST_NAME_REPLY_PRIMARY_OWNER] and nothing else will do --
     * being queued behind another owner means the desktop talks to them.
     */
    fun requestName(name: String, flags: Int = DBusAbi.NAME_FLAG_DO_NOT_QUEUE): Int =
        onIoThread { requestNameHere(name, flags) } ?: -1

    private fun requestNameHere(name: String, flags: Int): Int =
        Arena.ofConfined().use { call ->
            val error = call.allocate(DBusAbi.ERROR_LAYOUT)
            symbols.handle("dbus_error_init").invokeExact(error) as Unit
            val result = symbols.handle("dbus_bus_request_name")
                .invokeExact(connection, call.allocateUtf8(name), flags, error) as Int
            takeError(symbols, error)?.let { log.warn("RequestName [{}] failed: {}", name, it) }
            result
        }

    /** Give a well-known name back. Safe to call for a name we never held. */
    fun releaseName(name: String): Int =
        onIoThread { releaseNameHere(name) } ?: -1

    private fun releaseNameHere(name: String): Int =
        Arena.ofConfined().use { call ->
            val error = call.allocate(DBusAbi.ERROR_LAYOUT)
            symbols.handle("dbus_error_init").invokeExact(error) as Unit
            val result = symbols.handle("dbus_bus_release_name")
                .invokeExact(connection, call.allocateUtf8(name), error) as Int
            takeError(symbols, error)?.let { log.debug("ReleaseName [{}]: {}", name, it) }
            result
        }

    /** The `:1.42` style name the bus assigned this connection. */
    fun uniqueName(): String? =
        (symbols.handle("dbus_bus_get_unique_name").invokeExact(connection) as MemorySegment).readCString()

    /** Build a method call. The caller hands it to [send] or [call], which own it. */
    fun newCall(arena: Arena, destination: String, path: String, iface: String, member: String): MemorySegment? {
        val message = symbols.handle("dbus_message_new_method_call").invokeExact(
            arena.allocateUtf8(destination),
            arena.allocateUtf8(path),
            arena.allocateUtf8(iface),
            arena.allocateUtf8(member),
        ) as MemorySegment
        return if (message.address() == 0L) null else message
    }

    /**
     * Run [body] on the I/O thread and wait for it.
     *
     * Anything that talks to the bus and expects an answer goes through here,
     * for the reason in the class KDoc: a reply the loop can pop is a reply the
     * caller may never see. Returns null if the loop never got to it.
     */
    private fun <T> onIoThread(body: () -> T): T? {
        if (!open.get()) return null
        if (Thread.currentThread() === ioThread) return body()
        val future = CompletableFuture<T?>()
        if (!submit(tasks, Runnable { future.complete(runCatching(body).getOrNull()) })) return null
        return runCatching {
            future.get(DEFAULT_REPLY_TIMEOUT_MS.toLong() + TASK_PICKUP_SLACK_MS, TimeUnit.MILLISECONDS)
        }.getOrElse {
            log.warn("bus task did not complete in time: {}", it.message)
            null
        }
    }

    /**
     * Subscribe to a class of signals. Failure is logged, not fatal.
     *
     * On the I/O thread like every other call that expects an answer, and this
     * one does: `dbus_bus_add_match` given a non-null error blocks for the
     * daemon's reply, and the loop pops replies straight off the incoming queue.
     * Called from the caller's thread -- which is where the reader used to call
     * it, just after starting the loop -- the reply was the loop's to steal, and
     * the caller then waited out libdbus's own timeout for an answer already
     * thrown away.
     */
    fun addMatch(rule: String) {
        onIoThread { addMatchHere(rule) }
    }

    private fun addMatchHere(rule: String) {
        Arena.ofConfined().use { call ->
            val error = call.allocate(DBusAbi.ERROR_LAYOUT)
            symbols.handle("dbus_error_init").invokeExact(error) as Unit
            runCatching {
                symbols.handle("dbus_bus_add_match")
                    .invokeExact(connection, call.allocateUtf8(rule), error) as Unit
            }.onFailure { log.warn("AddMatch failed for [{}]: {}", rule, it.message) }
            freeErrorIfSet(symbols, error)
        }
    }

    override fun close() {
        // Under the submission monitor, so a caller that is between its own
        // check and its queue either gets in ahead of the drain below or is
        // refused. Outside it, a message could land after the drain and stay
        // there, unsent and unreffed, with its caller waiting out the timeout.
        if (!synchronized(submission) { open.compareAndSet(true, false) }) return
        // The flag alone is read between waits, so without this the thread sits
        // out whatever is left of the heartbeat before it notices.
        wakeup?.wake()
        ioThread.join(JOIN_TIMEOUT_MS)

        // Anything the loop enqueued after its last drain, unreffed rather than
        // leaked to libdbus.
        val leftovers = synchronized(submission) { drain(outgoing) }
        leftovers.forEach { release(it) }

        // And the tasks nobody will run now. Left alone, each one's caller
        // waits out its whole timeout for a thread that has stopped -- seven
        // seconds of nothing, on a path taken during shutdown. A round trip is
        // abandoned rather than run: sent now, it would wait for a reply no loop
        // is left to match.
        val orphans = synchronized(submission) { drain(tasks) }
        orphans.forEach { orphan ->
            runCatching { if (orphan is RoundTrip) orphan.abandon() else orphan.run() }
                .onFailure { log.debug("queued bus task failed during shutdown: {}", it.message) }
        }

        // Everything below frees memory the I/O thread may still be reading. A
        // handler that blocks, or a flush against a socket nobody drains, can
        // hold it past the budget -- and unreffing a connection a live dbus_*
        // call is using is a segfault inside libdbus that takes the host with
        // it. Leaking one connection at shutdown is the cheaper failure. Both
        // siblings learned this the same way.
        if (ioThread.isAlive) {
            log.warn(
                "{} did not stop within {} ms; leaving the connection open rather than freeing " +
                    "memory it is still using",
                ioThread.name, JOIN_TIMEOUT_MS,
            )
            return
        }
        runCatching { symbols.handle("dbus_connection_close").invokeExact(connection) as Unit }
            .onFailure { log.warn("dbus_connection_close threw on shutdown: {}", it.message) }
        runCatching { symbols.handle("dbus_connection_unref").invokeExact(connection) as Unit }
            .onFailure { log.warn("dbus_connection_unref threw on shutdown: {}", it.message) }
        // After the thread is known to have stopped, like everything else below
        // the guard above: the descriptor is what that thread waits on.
        wakeup?.close()
        symbols.close()
    }

    // -- the one thread ------------------------------------------------------

    private fun run() {
        val waiting = wakeup
        val readWrite = symbols.handle("dbus_connection_read_write")
        val popMessage = symbols.handle("dbus_connection_pop_message")
        val sendMessage = symbols.handle("dbus_connection_send")
        val flush = symbols.handle("dbus_connection_flush")
        val unref = symbols.handle("dbus_message_unref")

        while (open.get()) {
            try {
                // Tasks first: a caller is blocked on each of them, so the poll
                // interval must not be added to their latency.
                var task = tasks.poll()
                while (task != null) {
                    runCatching { task.run() }.onFailure { log.warn("bus task threw: {}", it.message) }
                    task = tasks.poll()
                }
                // Then the fire-and-forget queue, so something a caller pushed
                // goes out within one poll rather than waiting on the next.
                drainOutgoing(sendMessage, flush, unref)

                // Where the wait belongs to us the iteration is non-blocking:
                // it parses whatever has arrived and writes whatever is queued,
                // and the waiting happens below, where queueing can end it.
                // Without one this is the wait, and the interval is the price.
                val live = readWrite.invokeExact(
                    connection,
                    if (waiting == null) POLL_INTERVAL_MS else 0,
                ) as Int
                if (live == 0) {
                    // FALSE means the connection disconnected. With
                    // exit_on_disconnect off it no longer _exit()s us, but
                    // read_write returns immediately from here on -- sleep so a
                    // dead bus does not pin a core. Nothing in flight can be
                    // answered now, so its callers hear that rather than waiting
                    // out their deadlines.
                    failAllPending("$DISCONNECTED: the bus connection was lost")
                    Thread.sleep(DEAD_BUS_SLEEP_MS)
                    continue
                }
                while (open.get()) {
                    val message = popMessage.invokeExact(connection) as MemorySegment
                    if (message.address() == 0L) break
                    // A reply goes to the round trip that is waiting for it, and
                    // then it is that caller's to unref rather than ours.
                    val claimed = runCatching { completePending(message) }
                        .onFailure { log.warn("matching a reply threw: {}", it.message) }
                        .getOrDefault(false)
                    if (claimed) continue
                    try {
                        dispatch(message)
                    } catch (t: Throwable) {
                        log.warn("handler threw, dropping message: {}", t.message)
                    } finally {
                        ignoringFailure { unref.invokeExact(message) as Unit }
                    }
                }
                val nextDueNanos = expireOverdue(System.nanoTime())
                // Nothing left on this pass, so wait for the bus or for somebody
                // to queue something. The check is not what closes the race: a
                // caller that queued between the drain above and here has
                // already written to the descriptor, so the wait returns at
                // once. It saves the syscall in the ordinary case. A deadline
                // due sooner than the heartbeat shortens the wait, so a call that
                // runs out is failed on time rather than up to a second late.
                if (waiting != null && open.get() && tasks.isEmpty() && outgoing.isEmpty()) {
                    waiting.await(waitMillis(nextDueNanos))
                }
            } catch (t: Throwable) {
                log.warn("D-Bus loop iteration threw: {}", t.message)
                Thread.sleep(ERROR_BACKOFF_MS)
            }
        }
        // Final drain, so nothing queued during shutdown is leaked to libdbus.
        while (true) {
            val leftover = outgoing.poll() ?: break
            ignoringFailure { unref.invokeExact(leftover) as Unit }
        }
        // And every round trip still on the wire, here rather than in close,
        // because the table belongs to this thread.
        failAllPending("$DISCONNECTED: the connection was closed")
    }

    /** The loop's wait, never longer than the heartbeat and never past the next deadline. */
    private fun waitMillis(nextDueNanos: Long): Int {
        if (nextDueNanos == Long.MAX_VALUE) return HEARTBEAT_MS
        // Rounded up, so a wait that ends a fraction early does not spin round
        // the loop once more for the remainder.
        val millis = (nextDueNanos + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI
        return millis.coerceIn(1L, HEARTBEAT_MS.toLong()).toInt()
    }

    private fun effectiveTimeout(timeoutMillis: Int): Int =
        if (timeoutMillis > 0) timeoutMillis else DEFAULT_REPLY_TIMEOUT_MS

    private fun drainOutgoing(
        sendMessage: java.lang.invoke.MethodHandle,
        flush: java.lang.invoke.MethodHandle,
        unref: java.lang.invoke.MethodHandle,
    ) {
        var sentAny = false
        while (true) {
            val message = outgoing.poll() ?: break
            try {
                Arena.ofConfined().use { call ->
                    val serial = call.allocate(ValueLayout.JAVA_INT)
                    sendMessage.invokeExact(connection, message, serial) as Int
                }
                sentAny = true
            } catch (t: Throwable) {
                log.warn("send failed, dropping message: {}", t.message)
            } finally {
                ignoringFailure { unref.invokeExact(message) as Unit }
            }
        }
        // One flush for the whole batch rather than one per message: the flush
        // is the expensive half, and a burst of property changes is the normal
        // case for a media session.
        if (sentAny) ignoringFailure { flush.invokeExact(connection) as Unit }
    }

    private fun dispatch(message: MemorySegment) {
        val snapshot = synchronized(handlers) { handlers.toList() }
        for (handler in snapshot) {
            if (handler(message)) return
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger("libsound.DBus")

        /**
         * The fallback wait, for a connection [LoopWakeup] could not be built
         * for. There it is still the worst-case latency of anything a caller
         * queues, which is what 100 ms was chosen against.
         */
        private const val POLL_INTERVAL_MS = 100

        /**
         * How long the loop sleeps when it has a descriptor to wake it.
         *
         * A heartbeat rather than a latency: the bus wakes it, a queued message
         * wakes it, and [close] wakes it, so nothing normally waits this out. It
         * is long because every reason to come round sooner already has one.
         */
        private const val HEARTBEAT_MS = 1_000

        private const val DEAD_BUS_SLEEP_MS = 1_000L
        private const val ERROR_BACKOFF_MS = 200L

        /**
         * Shorter than [DEFAULT_REPLY_TIMEOUT_MS] on purpose: a host shutting
         * down should not hang on a wedged daemon. The cost is that the guard in
         * close() can trip and leak a connection, which is the cheaper failure.
         */
        private const val JOIN_TIMEOUT_MS = 2_000L

        const val DEFAULT_REPLY_TIMEOUT_MS = 5_000

        /** Slack over the peer's timeout, for the loop to pick the task up. */
        private const val TASK_PICKUP_SLACK_MS = 2_000L

        private const val NANOS_PER_MILLI = 1_000_000L

        /** The names libdbus itself gives these two failures, so a caller reads one vocabulary. */
        private const val NO_REPLY = "org.freedesktop.DBus.Error.NoReply"
        private const val DISCONNECTED = "org.freedesktop.DBus.Error.Disconnected"

        /**
         * Read a set DBusError, then free it.
         *
         * libdbus reports failure through the error struct and a sentinel
         * return, and a caller that frees without reading throws away the only
         * explanation there is. Field offsets are the oracle's: name at 0,
         * message at 8.
         */
        fun takeError(symbols: DBusSymbols, error: MemorySegment): String? {
            if ((symbols.handle("dbus_error_is_set").invokeExact(error) as Int) == 0) return null
            val name = error.get(ValueLayout.ADDRESS, 0).readCString()
            val message = error.get(ValueLayout.ADDRESS, 8).readCString()
            ignoringFailure { symbols.handle("dbus_error_free").invokeExact(error) as Unit }
            return listOfNotNull(name, message).joinToString(": ").ifEmpty { null }
        }

        fun freeErrorIfSet(symbols: DBusSymbols, error: MemorySegment) {
            if ((symbols.handle("dbus_error_is_set").invokeExact(error) as Int) != 0) {
                // libdbus heap-allocates the name and message, and a confined arena
                // does not own them.
                ignoringFailure { symbols.handle("dbus_error_free").invokeExact(error) as Unit }
            }
        }

        /**
         * Open a private connection to [bus], or return null when there is none
         * -- the ordinary answer on a headless box, and not an error.
         *
         * [DBusAbi.BUS_SESSION] is where the desktop lives and where MPRIS is
         * published. [DBusAbi.BUS_SYSTEM] carries the services a machine runs
         * rather than a login, RealtimeKit among them, and it exists on a box
         * that has no session bus at all.
         */
        fun openOrNull(threadLabel: String, bus: Int = DBusAbi.BUS_SESSION): DBusConnection? {
            val symbols = DBusSymbols.loadOrNull() ?: run {
                log.debug("libdbus not loadable")
                return null
            }
            val busName = if (bus == DBusAbi.BUS_SYSTEM) "system bus" else "session bus"
            var connection = MemorySegment.NULL
            return runCatching {
                Arena.ofConfined().use { setup ->
                    val error = setup.allocate(DBusAbi.ERROR_LAYOUT)
                    symbols.handle("dbus_error_init").invokeExact(error) as Unit
                    connection = symbols.handle("dbus_bus_get_private")
                        .invokeExact(bus, error) as MemorySegment
                    freeErrorIfSet(symbols, error)
                    check(connection.address() != 0L) { "no $busName" }
                    symbols.handle("dbus_connection_set_exit_on_disconnect")
                        .invokeExact(connection, 0) as Unit
                }
                DBusConnection(symbols, connection, threadLabel)
            }.getOrElse {
                log.debug("{} unavailable: {}", busName, it.message)
                if (connection.address() != 0L) {
                    ignoringFailure { symbols.handle("dbus_connection_close").invokeExact(connection) as Unit }
                    ignoringFailure { symbols.handle("dbus_connection_unref").invokeExact(connection) as Unit }
                }
                symbols.close()
                null
            }
        }
    }
}
