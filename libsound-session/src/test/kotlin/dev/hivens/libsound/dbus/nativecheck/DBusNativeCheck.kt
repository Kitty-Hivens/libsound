package dev.hivens.libsound.dbus.nativecheck

import dev.hivens.libsound.dbus.DBusAbi
import dev.hivens.libsound.dbus.DBusConnection
import dev.hivens.libsound.dbus.readStringArray
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import kotlin.system.exitProcess

/**
 * The bus plumbing on its own, as a GraalVM native image.
 *
 * This module is not an API and it is still the module every Linux call in the
 * library goes through, so its reachability metadata is the one that breaks
 * both of the others when it is short. Recorded here rather than through a
 * session or a mixer, so that what lands in this jar is this jar's own calls
 * and a reader can tell which module owes which shape.
 *
 *     dbus-run-session -- ./gradlew :libsound-session:dbusNativeCheck
 *
 * A bus of its own for the reason the session check gives: this claims a name
 * and subscribes to signals, and it has no business doing either on the bus a
 * person is using.
 *
 * It lives in the session module's test source set and records metadata for the
 * bus module's jar, which is the one seam in this arrangement. The bus module
 * has no test source set on purpose, for the reason its build file gives, and
 * that is worth more than having this file under the jar it describes.
 */
private const val LABEL = "native-check"

/** The name this claims, which is ours and under no desktop's namespace. */
private const val NAME = "dev.hivens.libsound.NativeCheck"

private val results = mutableListOf<Pair<String, Boolean>>()

fun main() {
    println("libsound dbus native check")
    println("os.name       ${System.getProperty("os.name")} ${System.getProperty("os.version")}")
    println("java          ${System.getProperty("java.version")} (${System.getProperty("java.vendor")})")
    println("image         ${if (inImage()) "native" else "jvm"}")
    println()

    sessionBus()
    systemBus()

    println()
    println("== results ==")
    results.forEach { (label, ok) -> println("  ${if (ok) "pass" else "FAIL"}  $label") }
    val failed = results.count { !it.second }
    println()
    println("${results.size - failed} passed, $failed failed")
    exitProcess(if (failed == 0) 0 else 1)
}

/** Which of the two runs a transcript came from, as the other checks print it. */
private fun inImage(): Boolean = System.getProperty("org.graalvm.nativeimage.imagecode") != null

private val required: Set<String> =
    (System.getenv("LIBSOUND_REQUIRE") ?: "")
        .split(',')
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .toSet()

/**
 * The session bus, through everything a session or a reader does to it: a name
 * claimed and given back, a round trip whose reply is read, and a match rule.
 */
private fun sessionBus() {
    println("== session bus ==")
    val connection = DBusConnection.openOrNull(LABEL)
    if (connection == null) {
        if ("dbus" in required) {
            check("the session bus answers, as LIBSOUND_REQUIRE says it must", false)
        } else {
            println("  no session bus here")
        }
        println()
        return
    }
    check("the session bus answers", true)
    try {
        connection.start()
        val unique = connection.uniqueName()
        println("  unique name   $unique")
        check("the bus assigned a unique name", !unique.isNullOrBlank())

        val claimed = connection.requestName(NAME)
        check(
            "a well known name is claimed as its primary owner",
            claimed == DBusAbi.REQUEST_NAME_REPLY_PRIMARY_OWNER,
        )

        connection.addMatch("type='signal',interface='org.freedesktop.DBus'")
        check("a match rule is accepted", true)

        check("a round trip answers and its reply is readable", names(connection).isNotEmpty())

        connection.releaseName(NAME)
        check("the name is given back", true)
    } catch (e: Throwable) {
        check("the session bus ran without throwing (${e::class.simpleName}: ${e.message})", false)
    } finally {
        runCatching { connection.close() }
        check("the connection closes twice without throwing", runCatching { connection.close() }.isSuccess)
    }
    println()
}

/**
 * Every name on the bus, which is a method call and a reply parsed through the
 * marshalling this module owns.
 *
 * ListNames rather than something of ours, because what is being proved is the
 * round trip and the array reader, and the daemon answers that call on every
 * bus there is.
 */
private fun names(connection: DBusConnection): List<String> = Arena.ofConfined().use { call ->
    val message = connection.newCall(
        call,
        "org.freedesktop.DBus",
        "/org/freedesktop/DBus",
        "org.freedesktop.DBus",
        "ListNames",
    ) ?: return emptyList()
    val reply = connection.call(message) ?: return emptyList()
    try {
        val iter = call.allocate(DBusAbi.MESSAGE_ITER_LAYOUT)
        if ((connection.symbols.handle("dbus_message_iter_init").invokeExact(reply, iter) as Int) == 0) {
            return emptyList()
        }
        connection.symbols.readStringArray(call, iter)
    } finally {
        runCatching { connection.symbols.handle("dbus_message_unref").invokeExact(reply) as Unit }
    }
}

/**
 * The system bus, which is a second connection and the one RealtimeKit is on.
 *
 * Opened and closed and nothing more. What a caller does there is a single
 * method call, which the session half above has already exercised, and a check
 * that asked a system service for a real-time promotion would be asking for a
 * change to this machine to prove a shape.
 */
private fun systemBus() {
    println("== system bus ==")
    val connection = DBusConnection.openOrNull(LABEL, DBusAbi.BUS_SYSTEM)
    if (connection == null) {
        println("  no system bus here")
        println()
        return
    }
    try {
        connection.start()
        check("the system bus answers and names this connection", !connection.uniqueName().isNullOrBlank())
    } finally {
        runCatching { connection.close() }
    }
    println()
}

private fun check(label: String, ok: Boolean) {
    results += label to ok
    println("  ${if (ok) "pass" else "FAIL"}  $label")
}
