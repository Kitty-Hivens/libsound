package dev.hivens.libsound.session.nativecheck

import dev.hivens.libsound.Capability
import dev.hivens.libsound.LoopMode
import dev.hivens.libsound.MediaSession
import dev.hivens.libsound.PlaybackState
import dev.hivens.libsound.SessionCommand
import dev.hivens.libsound.SessionConfig
import dev.hivens.libsound.SessionReader
import dev.hivens.libsound.SessionState
import dev.hivens.libsound.TrackMetadata
import dev.hivens.libsound.session.MediaSessions
import dev.hivens.libsound.session.SessionReaders
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/**
 * The published session and the reader beside it, as a GraalVM native image.
 *
 * The session module reaches the desktop through a descriptor built at runtime
 * on every platform it has a backend for, which is the one thing a native
 * image's static analysis cannot follow. So a shape missing from this module's
 * reachability metadata is a player that publishes nothing in a consumer's
 * binary and publishes correctly on the JVM, which is the worst shape a defect
 * can take. This program is what finds it first.
 *
 *     dbus-run-session -- ./gradlew :libsound-session:nativeCheck
 *
 * A bus of its own, because what this publishes is a player: run against the
 * desktop's own bus it appears in the media widget for as long as the check
 * takes, and the reader half would be reading whatever the person is listening
 * to. The same wrapper is what the suites and the CI row use.
 *
 * Read-only on everybody else's players. The reader's control half is a method
 * call on another process, and a check that paused somebody's music to prove it
 * can would be exactly the surprise this library tells consumers not to be.
 *
 * It lives in the test source set, so none of it reaches the published jar.
 */
private const val APP = "libsound native check"

/** Long enough for a command subscription to be live, short enough to cost nothing. */
private const val WATCH_MILLIS = 500L

private val results = mutableListOf<Pair<String, Boolean>>()

fun main() {
    println("libsound session native check")
    println("os.name       ${System.getProperty("os.name")} ${System.getProperty("os.version")}")
    println("java          ${System.getProperty("java.version")} (${System.getProperty("java.vendor")})")
    println("image         ${if (inImage()) "native" else "jvm"}")
    println()

    session()
    reader()

    println()
    println("== results ==")
    results.forEach { (label, ok) -> println("  ${if (ok) "pass" else "FAIL"}  $label") }
    val failed = results.count { !it.second }
    println()
    println("${results.size - failed} passed, $failed failed")
    exitProcess(if (failed == 0) 0 else 1)
}

/** Which of the two runs a transcript came from, for the reason the audio check prints it. */
private fun inImage(): Boolean = System.getProperty("org.graalvm.nativeimage.imagecode") != null

/**
 * What this run was told to exercise, where an absent backend fails instead of
 * printing that it was not here.
 *
 * `LIBSOUND_REQUIRE` is the suites' gate and this reads the same variable:
 * `session` for publishing and `session-read` for the reader.
 */
private val required: Set<String> =
    (System.getenv("LIBSOUND_REQUIRE") ?: "")
        .split(',')
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .toSet()

private fun session() {
    println("== session ==")
    val session = runCatching {
        MediaSessions.open(
            SessionConfig(
                applicationName = APP,
                identity = APP,
                desktopEntry = "libsound",
                canRaise = true,
                canQuit = true,
                canSetFullscreen = true,
            ),
        )
    }.onFailure { println("  threw: ${it::class.simpleName}: ${it.message}") }.getOrNull()
    if (session == null) {
        if ("session" in required) {
            check("a session publishes, as LIBSOUND_REQUIRE says it must", false)
        } else {
            println("  nothing to publish to here")
        }
        println()
        return
    }
    check("a session publishes", true)
    try {
        println("  capabilities  ${session.capabilities}")
        publish(session)
    } catch (e: Throwable) {
        check("the session ran without throwing (${e::class.simpleName}: ${e.message})", false)
    } finally {
        runCatching { session.close() }
        check("the session closes twice without throwing", runCatching { session.close() }.isSuccess)
    }
    println()
}

/**
 * Everything a player sends: the state, a track change, a seek, and the
 * subscription the desktop's keys arrive on.
 *
 * Two states rather than one, because a backend that publishes the first from
 * one path and every later one from another would otherwise leave half of
 * itself unrecorded.
 */
private fun publish(session: MediaSession) {
    val commands = AtomicInteger()
    val unsubscribe = session.onCommand { _: SessionCommand -> commands.incrementAndGet() }
    session.publish(state(track = 1, positionMicros = 0))
    check("the session takes a state", session.isOpen)
    session.publish(state(track = 2, positionMicros = 3_000_000))
    session.seeked(3_000_000)
    check("the session takes a track change and a seek", true)
    if (Capability.SESSION_LOOP_SHUFFLE in session.capabilities) {
        session.publish(state(track = 2, positionMicros = 4_000_000, loop = LoopMode.TRACK, shuffle = true))
        check("the session takes repeat and shuffle", true)
    }
    Thread.sleep(WATCH_MILLIS)
    unsubscribe()
    unsubscribe()
    check("the session takes a command subscription and gives it back twice", true)
}

private fun state(
    track: Int,
    positionMicros: Long,
    loop: LoopMode = LoopMode.PLAYLIST,
    shuffle: Boolean = false,
): SessionState = SessionState(
    playback = PlaybackState.PLAYING,
    metadata = TrackMetadata(
        title = "Native check track $track",
        artists = listOf("libsound"),
        album = "Built as an image",
        durationMicros = 12_000_000L,
        trackNumber = track,
        trackId = "native-check-$track",
    ),
    positionMicros = positionMicros,
    canPlay = true,
    canPause = true,
    canGoNext = true,
    canGoPrevious = true,
    canSeek = true,
    loop = loop,
    shuffle = shuffle,
)

/**
 * The reader, which is the other direction through the same bus.
 *
 * Its own set of calls rather than the publishing half's: a player list walks
 * every name on the bus and reads a property set off each, so a run that only
 * published would leave all of it unrecorded. Nothing here drives another
 * player.
 */
private fun reader() {
    println("== reader ==")
    val reader: SessionReader? = runCatching { SessionReaders.open() }
        .onFailure { println("  threw: ${it::class.simpleName}: ${it.message}") }
        .getOrNull()
    if (reader == null) {
        if ("session-read" in required) {
            check("the reader opens, as LIBSOUND_REQUIRE says it must", false)
        } else {
            println("  nothing to read here")
        }
        println()
        return
    }
    check("the reader opens", true)
    try {
        println("  capabilities  ${reader.capabilities}")
        val events = AtomicInteger()
        val unsubscribe = reader.onChange { events.incrementAndGet() }
        val players = reader.players()
        println("  players       ${players.size}")
        check("the reader answers for the players on the bus", true)
        check("every player it lists has an identity", players.all { it.identity.isNotBlank() })
        Thread.sleep(WATCH_MILLIS)
        unsubscribe()
        unsubscribe()
        check("the reader takes a subscription and gives it back twice", true)
    } catch (e: Throwable) {
        check("the reader ran without throwing (${e::class.simpleName}: ${e.message})", false)
    } finally {
        runCatching { reader.close() }
    }
    println()
}

private fun check(label: String, ok: Boolean) {
    results += label to ok
    println("  ${if (ok) "pass" else "FAIL"}  $label")
}
