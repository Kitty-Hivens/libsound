package dev.hivens.libsound.audio.nativecheck

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.Capability
import dev.hivens.libsound.MediaRole
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.VolumeMixer
import dev.hivens.libsound.audio.AudioBackends
import dev.hivens.libsound.audio.VolumeMixers
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.system.exitProcess

/**
 * What a consumer's GraalVM native image sees, run as one.
 *
 * Every downcall here is linked from a descriptor built at runtime, so nothing
 * in this library can be inferred by a native image's static analysis: a shape
 * missing from the reachability metadata is a call that aborts at the moment it
 * is made, in a consumer's binary, on a path that works perfectly on the JVM.
 * This program is the one thing that finds such a shape before a consumer does.
 * Built against the module jars and their metadata and nothing else, so the
 * image it produces is the image a consumer gets.
 *
 *     ./gradlew :libsound-audio:nativeCheck
 *
 * It is also what the tracing agent records, through `nativeAgentRun`. What the
 * agent sees is what ends up in the jar, so a path this program does not walk
 * is a path a consumer's image has no metadata for.
 *
 * Nothing audible and nothing recorded. Playback is silence, because a check
 * that plays a tone is a check nobody runs twice on a working machine, and the
 * capture side is left to the suites that are gated on naming a device: this
 * program must be safe to run on a desktop whose microphone is in a room with
 * somebody in it. The mixer is written on this process's own row and read
 * everywhere else, which is the same rule the hand check follows.
 *
 * It lives in the test source set, so none of it reaches the published jar.
 */
private const val APP = "libsound native check"

/** A quarter of a second at the format below, which is enough to make the device run. */
private const val WRITE_SECONDS = 0.25

private const val QUIET_VOLUME = 0.25f

/** How long a meter and an event subscription are given to deliver something. */
private const val WATCH_MILLIS = 500L

private val results = mutableListOf<Pair<String, Boolean>>()

fun main() {
    println("libsound native check")
    println("os.name       ${System.getProperty("os.name")} ${System.getProperty("os.version")}")
    println("os.arch       ${System.getProperty("os.arch")}")
    println("java          ${System.getProperty("java.version")} (${System.getProperty("java.vendor")})")
    println("image         ${if (inImage()) "native" else "jvm"}")
    println()

    val backends = backendsFor(System.getProperty("os.name", "").lowercase())
    backends.forEach { name -> backend(name) }
    mixers(mixersFor(System.getProperty("os.name", "").lowercase()))

    println()
    println("== results ==")
    results.forEach { (label, ok) -> println("  ${if (ok) "pass" else "FAIL"}  $label") }
    val failed = results.count { !it.second }
    println()
    println("${results.size - failed} passed, $failed failed")
    exitProcess(if (failed == 0) 0 else 1)
}

/**
 * Whether this is the image or the JVM run of the same program.
 *
 * Printed rather than acted on. The two runs exercise the same paths and the
 * line is what says which one a transcript came from, since a metadata gap
 * shows up in one and never in the other.
 */
private fun inImage(): Boolean = System.getProperty("org.graalvm.nativeimage.imagecode") != null

/**
 * Which backends to walk on this platform, each pinned in turn.
 *
 * Pinned rather than selected, because selection returns one backend and the
 * jar carries metadata for all of them: on Linux a run that took the graph
 * natively would leave every libpulse shape unrecorded, and a consumer on real
 * PulseAudio would be the one to find out.
 */
private fun backendsFor(osName: String): List<String> = when {
    osName.contains("linux") || osName.contains("bsd") -> listOf("pipewire", "pulse", "javasound")
    osName.contains("windows") -> listOf("wasapi", "javasound")
    osName.contains("mac") -> listOf("coreaudio", "javasound")
    else -> listOf("javasound")
}

/** The mixers this platform has, by the same argument as [backendsFor]. */
private fun mixersFor(osName: String): List<String> = when {
    osName.contains("linux") || osName.contains("bsd") -> listOf("pulse", "pipewire")
    osName.contains("windows") -> listOf("wasapi")
    else -> emptyList()
}

/**
 * Backends this run was told to exercise, where an absent one is a failure
 * rather than a line saying it was not here.
 *
 * `LIBSOUND_REQUIRE` is the suites' own gate and this reads the same variable,
 * for the same reason: a check that reports "pipewire: absent" on the row whose
 * whole purpose is PipeWire is as green as one that ran.
 */
private val required: Set<String> =
    (System.getenv("LIBSOUND_REQUIRE") ?: "")
        .split(',')
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .toSet()

private fun backend(name: String) {
    println("== backend $name ==")
    System.setProperty("libsound.backend", name)
    val backend = runCatching { AudioBackends.open(APP) }
        .onFailure { println("  threw: ${it::class.simpleName}: ${it.message}") }
        .getOrNull()
    if (backend == null) {
        if (name in required) {
            check("$name opens, as LIBSOUND_REQUIRE says it must", false)
        } else {
            println("  not available here")
        }
        println()
        return
    }
    check("$name opens", true)
    try {
        println("  capabilities  ${backend.capabilities}")
        devices(name, backend)
        deviceEvents(name, backend)
        playback(name, backend)
        samples(name, backend)
    } catch (e: Throwable) {
        check("$name ran without throwing (${e::class.simpleName}: ${e.message})", false)
    } finally {
        runCatching { backend.close() }
    }
    println()
}

/**
 * The read side of the backend, in both directions.
 *
 * A device list is a separate set of calls from a stream on every backend here:
 * the graph reads it off the registry, libpulse asks through an operation with
 * a callback per device, and WASAPI walks an enumerator. So a run that only
 * played would leave all of that unrecorded.
 */
private fun devices(name: String, backend: AudioBackend) {
    if (Capability.DEVICE_ENUMERATION !in backend.capabilities) {
        println("  (does not enumerate devices)")
        return
    }
    val outputs = backend.devices()
    val inputs = backend.captureDevices()
    println("  devices       ${outputs.size} out, ${inputs.size} in")
    check("$name lists at least one output device", outputs.isNotEmpty())
    check("$name names every device it lists", (outputs + inputs).all { it.name.isNotBlank() })
    backend.defaultDevice()
    backend.defaultCaptureDevice()
    check("$name answers for the default device in both directions", true)
}

/** Subscribe and unsubscribe, which is a stub and a listener on most backends. */
private fun deviceEvents(name: String, backend: AudioBackend) {
    val seen = AtomicInteger()
    val cancel = backend.onDevicesChanged { seen.incrementAndGet() }
    Thread.sleep(WATCH_MILLIS)
    cancel()
    cancel()
    check("$name takes a device subscription and gives it back twice", true)
}

/**
 * The sink, through every call a consumer's clock makes on it.
 *
 * Silence rather than a tone, and for longer than one buffer, so the device
 * runs and the playhead moves without anybody having to be in the room.
 */
private fun playback(name: String, backend: AudioBackend) {
    val format = AudioFormat(48_000, 2)
    val sink = backend.createSink(
        SinkConfig(
            applicationName = APP,
            applicationId = "dev.hivens.libsound.nativecheck",
            iconName = "audio-x-generic",
            mediaName = "silence",
            mediaRole = MediaRole.MUSIC,
        ),
    )
    try {
        check("$name accepts 48 kHz stereo", sink.accepts(format))
        sink.open(format)
        check("$name opens a sink and reports itself open", sink.isOpen)
        check("$name starts the playhead at zero", sink.framePosition() == 0L)

        val silence = ByteArray((format.sampleRate * WRITE_SECONDS).toInt() * format.bytesPerFrame)
        sink.write(silence, 0, silence.size)
        check("$name moves the playhead when written to", sink.framePosition() > 0L)
        check("$name reports a latency under a second", sink.latencyNanos() in 0..1_000_000_000L)
        sink.writableFrames()
        sink.underrunCount()
        check("$name answers for its room and its underruns", true)

        sink.setVolume(QUIET_VOLUME)
        check(
            "$name reads back the volume it was given",
            abs(sink.volume() - QUIET_VOLUME) < 0.01f,
        )
        sink.setVolume(1f)

        sink.stop()
        sink.flush()
        sink.start()
        sink.write(silence, 0, silence.size)
        check("$name survives stop, flush and start", sink.isOpen)

        sink.open(format)
        check("$name reopens and starts the playhead again at zero", sink.framePosition() == 0L)
    } finally {
        runCatching { sink.close() }
        check("$name closes a sink twice without throwing", runCatching { sink.close() }.isSuccess)
    }
}

/**
 * The sample cache, which is a path of its own and only on libpulse.
 *
 * Uploaded, played and removed inside this run, because what it leaves on the
 * server outlives the process that put it there.
 */
private fun samples(name: String, backend: AudioBackend) {
    if (Capability.SAMPLE_CACHE !in backend.capabilities) return
    val format = AudioFormat(48_000, 1)
    val id = backend.cacheSample(
        "libsound-native-check",
        format,
        ByteArray(format.sampleRate / 10 * format.bytesPerFrame),
    )
    check("$name uploads a sample", id != null)
    if (id != null) check("$name plays an uploaded sample", backend.playSample(id))
}

/**
 * The mixer, pinned rung by rung for the reason the backends are.
 *
 * Everybody else's rows are read and never written. The only row this writes is
 * the one this process opened, which is also the only way to prove the setters
 * reach the server at all: a mixer on an idle machine has nothing else in it.
 */
private fun mixers(names: List<String>) {
    if (names.isEmpty()) {
        println("== mixer ==")
        println("  no mixer on this platform, which is the platform's answer")
        println()
        return
    }
    names.forEach { name ->
        println("== mixer $name ==")
        System.setProperty("libsound.mixer", name)
        val mixer = runCatching { VolumeMixers.open(APP) }
            .onFailure { println("  threw: ${it::class.simpleName}: ${it.message}") }
            .getOrNull()
        if (mixer == null) {
            if (name in required) {
                check("the $name mixer opens, as LIBSOUND_REQUIRE says it must", false)
            } else {
                println("  not available here")
            }
            println()
            return@forEach
        }
        check("the $name mixer opens", true)
        try {
            println("  capabilities  ${mixer.capabilities}")
            mixerRows(name, mixer)
            mixerCards(name, mixer)
        } catch (e: Throwable) {
            check("the $name mixer ran without throwing (${e::class.simpleName}: ${e.message})", false)
        } finally {
            runCatching { mixer.close() }
        }
        println()
    }
}

/**
 * The stream list, this process's own row written and put back, and the two
 * subscriptions a panel holds open.
 *
 * A stream of our own, because an idle machine's mixer is empty and an empty
 * list exercises none of the per-stream calls.
 */
private fun mixerRows(name: String, mixer: VolumeMixer) {
    System.setProperty("libsound.backend", if (name == "wasapi") "wasapi" else name)
    val backend = AudioBackends.open(APP)
    val sink = backend?.createSink(SinkConfig(applicationName = APP, mediaRole = MediaRole.MUSIC))
    try {
        if (sink != null) {
            val format = AudioFormat(48_000, 2)
            sink.open(format)
            sink.write(ByteArray(format.sampleRate / 4 * format.bytesPerFrame), 0, format.sampleRate / 4 * format.bytesPerFrame)
        }
        val events = AtomicInteger()
        val unsubscribe = mixer.onStreamsChanged { events.incrementAndGet() }
        val streams = mixer.streams()
        println("  streams       ${streams.size}")
        check("the $name mixer lists streams", streams.isNotEmpty())
        val ours = streams.firstOrNull { it.isOurs }
        check("the $name mixer sees the stream this process opened", ours != null)
        if (ours != null && Capability.STREAM_CONTROL in mixer.capabilities) {
            check("the $name mixer takes a volume for our own row", mixer.setVolume(ours.id, QUIET_VOLUME))
            check("the $name mixer takes a mute for our own row", mixer.setMuted(ours.id, !ours.muted))
            val stopMeter = mixer.meter(ours.id) { }
            Thread.sleep(WATCH_MILLIS)
            stopMeter()
            check("the $name mixer meters our own row and stops", true)
            mixer.restoreAll()
            val back = mixer.streams().firstOrNull { it.id == ours.id }
            check(
                "the $name mixer puts our own row back",
                back != null && abs(back.volume - ours.volume) < 0.01f && back.muted == ours.muted,
            )
        }
        Thread.sleep(WATCH_MILLIS)
        unsubscribe()
        unsubscribe()
        check("the $name mixer takes a stream subscription and gives it back twice", true)
    } finally {
        runCatching { sink?.close() }
        runCatching { backend?.close() }
    }
}

/**
 * Cards, profiles and ports, read and never written.
 *
 * A profile is the one setting in this library that can leave a machine with no
 * sound and nothing on screen to explain it, so this program reads the list and
 * stops there. What writes it is a suite that runs against a server of its own.
 */
private fun mixerCards(name: String, mixer: VolumeMixer) {
    if (Capability.DEVICE_PROFILES !in mixer.capabilities) return
    val cards = mixer.cards()
    println("  cards         ${cards.size}")
    check("the $name mixer answers for cards", true)
}

private fun check(label: String, ok: Boolean) {
    results += label to ok
    println("  ${if (ok) "pass" else "FAIL"}  $label")
}
