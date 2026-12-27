package dev.hivens.libsound.session

import dev.hivens.libsound.MediaSession
import dev.hivens.libsound.PlaybackState
import dev.hivens.libsound.SessionConfig
import dev.hivens.libsound.SessionState
import dev.hivens.libsound.dbus.DBusAbi
import dev.hivens.libsound.dbus.DBusConnection
import dev.hivens.libsound.dbus.appendString
import dev.hivens.libsound.dbus.argType
import dev.hivens.libsound.dbus.next
import dev.hivens.libsound.dbus.readDouble
import dev.hivens.libsound.dbus.readString
import dev.hivens.libsound.dbus.recurse
import dev.hivens.libsound.session.mpris.Mpris
import dev.hivens.libsound.session.mpris.MprisSession
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * What a reader is left believing, which the order of the messages decides.
 *
 * A shell asks for everything once and lays each signal over the answer, so an
 * answer that is older than a signal already delivered is a change undone. No
 * single message shows it. This reads the player on a connection of its own and
 * keeps the answers and the signals in the order the bus delivered them.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MprisAnswerOrderTest {

    private var session: MediaSession? = null
    private var reader: DBusConnection? = null

    private val name = "libsoundOrder${ProcessHandle.current().pid()}"
    private val busName = "${Mpris.BUS_NAME_PREFIX}$name"

    /** One message that stated the volume, and whether it answered a question or announced a change. */
    private class Stated(val volume: Double, val answer: Boolean)

    private val stated = CopyOnWriteArrayList<Stated>()

    @BeforeEach
    fun open() {
        session = MprisSession.openOrNull(SessionConfig(applicationName = name))
        SessionTestGate.require("dbus", session != null, "no session bus reachable")
        reader = DBusConnection.openOrNull("test-order")
        SessionTestGate.require("dbus", reader != null, "a second connection could not open")
        reader!!.onMessage(::keep)
        reader!!.start()
        reader!!.addMatch(
            "type='signal',sender='$busName',path='${Mpris.OBJECT_PATH}'," +
                "interface='${Mpris.PROPERTIES_INTERFACE}',member='PropertiesChanged'",
        )
    }

    @AfterEach
    fun close() {
        reader?.let { runCatching { it.close() } }
        session?.let { runCatching { it.close() } }
        reader = null
        session = null
    }

    @Test
    fun `an answer never takes a reader back to before a change it was told of`() {
        // The volume only ever grows, so any message that states a smaller one
        // than the message before it was built from an older state and queued
        // after a newer one. It starts at nothing because the default is full.
        session!!.publish(SessionState(playback = PlaybackState.PLAYING, volume = 0.0))
        for (step in 1..STEPS) {
            ask(all = step % 2 == 0)
            session!!.publish(
                SessionState(playback = PlaybackState.PLAYING, volume = step.toDouble() / STEPS),
            )
        }
        val deadline = System.nanoTime() + 30_000_000_000L
        while (System.nanoTime() < deadline && (stated.count { it.answer } < STEPS || stated.none { it.volume == 1.0 })) {
            Thread.sleep(50)
        }
        val seen = stated.toList()
        withClue("answers that came back") { seen.count { it.answer } shouldBe STEPS }

        var latest = 0.0
        var undone = 0
        seen.forEach {
            if (it.volume < latest) undone += 1
            latest = maxOf(latest, it.volume)
        }
        withClue("answers older than a change already delivered, out of $STEPS") { undone shouldBe 0 }
        withClue("what the reader is left with") { seen.last().volume shouldBe 1.0 }
    }

    /**
     * Ask for everything the player interface has, or for the volume alone,
     * without waiting.
     *
     * Sent rather than called: a call hands its reply to the thread that made
     * it, and the place of that reply among the signals is lost on the way.
     */
    private fun ask(all: Boolean) {
        val bus = checkNotNull(reader)
        Arena.ofConfined().use { call ->
            val message = checkNotNull(
                bus.newCall(call, busName, Mpris.OBJECT_PATH, Mpris.PROPERTIES_INTERFACE, if (all) "GetAll" else "Get"),
            )
            val iter = call.allocate(DBusAbi.MESSAGE_ITER_LAYOUT)
            bus.symbols.handle("dbus_message_iter_init_append").invokeExact(message, iter) as Unit
            bus.symbols.appendString(call, iter, DBusAbi.TYPE_STRING, Mpris.PLAYER_INTERFACE)
            if (!all) bus.symbols.appendString(call, iter, DBusAbi.TYPE_STRING, Mpris.PROP_VOLUME)
            bus.send(message)
        }
    }

    /** On the reader's own thread, one message at a time, in the order they came. */
    private fun keep(message: MemorySegment): Boolean {
        val symbols = checkNotNull(reader).symbols
        val type = symbols.handle("dbus_message_get_type").invokeExact(message) as Int
        if (type != DBusAbi.MESSAGE_TYPE_METHOD_RETURN && type != DBusAbi.MESSAGE_TYPE_SIGNAL) return false
        Arena.ofConfined().use { call ->
            val iter = call.allocate(DBusAbi.MESSAGE_ITER_LAYOUT)
            if ((symbols.handle("dbus_message_iter_init").invokeExact(message, iter) as Int) == 0) return false
            // The answer to a question about one property is its value and nothing else.
            if (type == DBusAbi.MESSAGE_TYPE_METHOD_RETURN && symbols.argType(iter) == DBusAbi.TYPE_VARIANT) {
                val volume = symbols.readDouble(call, symbols.recurse(call, iter)) ?: return false
                stated.add(Stated(volume, answer = true))
                return true
            }
            // A signal names the interface first, and an answer is the dictionary alone.
            if (type == DBusAbi.MESSAGE_TYPE_SIGNAL) symbols.next(iter)
            if (symbols.argType(iter) != DBusAbi.TYPE_ARRAY) return false
            val entries = symbols.recurse(call, iter)
            while (symbols.argType(entries) == DBusAbi.TYPE_DICT_ENTRY) {
                val entry = symbols.recurse(call, entries)
                val key = symbols.readString(call, entry)
                symbols.next(entry)
                if (key == Mpris.PROP_VOLUME) {
                    val volume = checkNotNull(symbols.readDouble(call, symbols.recurse(call, entry)))
                    stated.add(Stated(volume, answer = type == DBusAbi.MESSAGE_TYPE_METHOD_RETURN))
                    return true
                }
                symbols.next(entries)
            }
        }
        return false
    }

    private companion object {
        /** Enough for the two threads to meet many times over, and a second or so of work. */
        const val STEPS = 2_000
    }
}
