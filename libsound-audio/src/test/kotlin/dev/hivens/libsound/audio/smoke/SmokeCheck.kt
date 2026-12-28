package dev.hivens.libsound.audio.smoke

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.AudioStream
import dev.hivens.libsound.Capability
import dev.hivens.libsound.Fade
import dev.hivens.libsound.MediaRole
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.VolumeGroup
import dev.hivens.libsound.VolumeMixer
import dev.hivens.libsound.audio.AudioBackends
import dev.hivens.libsound.audio.OwnStreams
import dev.hivens.libsound.audio.VolumeMixers
import dev.hivens.libsound.audio.closeWhileOpening
import dev.hivens.libsound.audio.wasapi.WasapiSink
import javax.sound.sampled.AudioSystem
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.system.exitProcess

/**
 * The hand check, for the platforms no runner can verify.
 *
 * Windows runners have no output device, so the contract suite cannot run there
 * and the backend would reach a release having never executed. This is what a
 * person runs instead: it exercises the same rules the contract asserts, prints
 * a pass or a failure for each, and stops at the questions no assertion can
 * answer -- whether a tone was audible, whether the desktop's mixer shows the
 * stream under our name, whether the slider follows our volume or stays where
 * it belongs, whether stopping actually silences the device, and whether the
 * applications we list are the ones the system mixer shows.
 *
 *     ./gradlew smoke
 *
 * Nothing here is a test in the JUnit sense and none of it ships: it lives in
 * the test source set so it stays out of the published jar.
 */
private const val APP = "libsound smoke check"

private const val TONE_HZ = 440.0
private const val TONE_SECONDS = 3
private const val QUIET_VOLUME = 0.25f

private val results = mutableListOf<Pair<String, Boolean>>()

fun main() {
    banner("libsound smoke check")
    println("os.name       ${System.getProperty("os.name")} ${System.getProperty("os.version")}")
    println("os.arch       ${System.getProperty("os.arch")}")
    println("java          ${System.getProperty("java.version")} (${System.getProperty("java.vendor")})")
    println()

    val backend = AudioBackends.open(APP)
    if (backend == null) {
        println("FAIL  no backend at all. Nothing below can run.")
        exitProcess(1)
    }
    println("backend       ${backend.name}")
    println("capabilities  ${backend.capabilities}")
    println()

    try {
        devices(backend)
        playback(backend)
        mixer(backend)
    } finally {
        runCatching { backend.close() }
    }

    banner("automatic checks")
    results.forEach { (label, ok) -> println("${if (ok) "pass" else "FAIL"}  $label") }
    val failed = results.count { !it.second }
    println()
    println("${results.size - failed} passed, $failed failed")
    println()
    println("Then report the answers to the numbered questions above. A run with no")
    println("failures and a yes to each is what this platform needs to ship.")
    exitProcess(if (failed == 0) 0 else 1)
}

private fun devices(backend: AudioBackend) {
    banner("devices")
    if (Capability.DEVICE_ENUMERATION !in backend.capabilities) {
        println("(backend does not enumerate; skipping)")
        return
    }
    val devices = backend.devices()
    devices.forEach { device ->
        println("  ${if (device.isDefault) "*" else " "} ${device.name}")
        println("      id: ${device.id.value}")
    }
    check("devices() returns at least one device", devices.isNotEmpty())
    check("every device has a non-blank name", devices.all { it.name.isNotBlank() })
    check("exactly one device is the default", devices.count { it.isDefault } == 1)
    check("the default device is listed first", devices.firstOrNull()?.isDefault == true)
    check("defaultDevice() agrees with the list", backend.defaultDevice()?.isDefault == true)
}

private fun playback(backend: AudioBackend) {
    banner("playback")
    val format = AudioFormat(48_000, 2)
    val sink = backend.createSink(
        SinkConfig(
            applicationName = APP,
            applicationId = "dev.hivens.libsound.smoke",
            iconName = "audio-x-generic",
            mediaRole = MediaRole.MUSIC,
        ),
    )
    try {
        sink.open(format)
        check("open() leaves the sink open", sink.isOpen)
        check("open() reports the format it was given", sink.format == format)
        check("open() starts the frame position at zero", sink.framePosition() == 0L)

        pause(
            "Open the system volume mixer before the tone starts, so you can watch",
            "the row appear:  Windows -> Win+R, sndvol      macOS -> no per-app mixer",
        )
        ask(
            "A steady 440 Hz tone now plays for about $TONE_SECONDS seconds.",
            "1. Do you HEAR it?",
            "2. Does a row named \"$APP\" appear in the mixer?",
        )

        val second = tone(format, seconds = 1)
        sink.write(second, 0, second.size)
        val afterOne = sink.framePosition()
        val expected = format.sampleRate.toLong()
        // A device is not a stopwatch and a buffer holds some of what was
        // written, so this is a sanity band rather than an equality.
        check(
            "playhead is plausible after one second (got $afterOne, want ${expected / 2}..$expected)",
            afterOne in (expected / 2)..expected,
        )
        check("playhead never runs past what was written", afterOne <= expected)

        val latency = sink.latencyNanos()
        println("  latency       ${latency / 1_000_000} ms")
        check("latency is reported and under a second", latency in 0..1_000_000_000L)

        sink.write(second, 0, second.size)
        println()
        println("  -> setting volume to ${(QUIET_VOLUME * 100).roundToInt()}%")
        sink.setVolume(QUIET_VOLUME)
        ask(
            if (backend.name == "wasapi" || backend.name == "pipewire") {
                "3. Did the tone get QUIETER, and did the mixer's slider STAY where it was?"
            } else {
                "3. Did the tone get QUIETER, and did the mixer's slider MOVE with it?"
            },
        )
        sink.write(second, 0, second.size)
        check("volume() reports what was set", sink.volume() in (QUIET_VOLUME - 0.01f)..(QUIET_VOLUME + 0.01f))
        sink.setVolume(1f)

        println()
        println("  -> stopping for two seconds")
        val beforeStop = sink.framePosition()
        sink.stop()
        Thread.sleep(2_000)
        val afterStop = sink.framePosition()
        ask("4. Was it SILENT for those two seconds?")
        // The rule a clock depends on: a stopped device consumes nothing, so a
        // position that keeps climbing is a clock that runs away while paused.
        check(
            "stop() freezes the playhead (before=$beforeStop after=$afterStop)",
            afterStop - beforeStop <= format.sampleRate / 10,
        )

        sink.start()
        sink.write(second, 0, second.size)
        check("start() resumes and the playhead moves again", sink.framePosition() > afterStop)

        sink.stop()
        sink.flush()
        check("flush() is valid while stopped and does not throw", true)

        sink.open(format)
        check("re-open() resets the frame position to zero", sink.framePosition() == 0L)
    } catch (e: Throwable) {
        check("playback ran without throwing (${e::class.simpleName}: ${e.message})", false)
    } finally {
        runCatching { sink.close() }
        checkCloseIsIdempotent(sink)
    }
}

private fun checkCloseIsIdempotent(sink: AudioSink) {
    val ok = runCatching { sink.close() }.isSuccess
    check("close() twice does not throw", ok)
    check("a closed sink reports itself closed", !sink.isOpen)
}

private fun mixer(backend: AudioBackend) {
    banner("mixer")
    val mixer: VolumeMixer? = VolumeMixers.open(APP)
    if (mixer == null) {
        println("(no mixer here. Expected on macOS, which has no per-application")
        println(" volume in any public API; anywhere else it is a finding.)")
        return
    }
    // Before anything of ours is open, since on Windows a stream left behind
    // would hide in the row of one that is.
    closeWhileOpening { backend.createSink(SinkConfig(applicationName = APP)) }
    Thread.sleep(300)
    check("a sink closed while it opens leaves no row behind", mixer.streams().none { it.isOurs })
    // Also before, since Windows has one row for what the JDK plays and for our
    // sinks in no group, and a hush leaves that row to the sinks.
    aHushOnWhatTheJdkPlays(mixer)
    // A stream of our own, alive for this section. The list is otherwise empty
    // on a machine where nothing else happens to be playing, which is every
    // clean test runner -- and an empty list would read as a broken mixer
    // rather than as an idle machine.
    val ours = backend.createSink(SinkConfig(applicationName = APP, mediaRole = MediaRole.MUSIC))
    try {
        val format = AudioFormat(48_000, 2)
        ours.open(format)
        val silence = ByteArray(format.sampleRate / 4 * format.bytesPerFrame)
        ours.write(silence, 0, silence.size)
        Thread.sleep(300)
    } catch (e: Throwable) {
        println("  (could not open a stream of our own: ${e.message})")
    }
    try {
        println("capabilities  ${mixer.capabilities}")
        val streams = mixer.streams()
        streams.forEach { stream ->
            println("  ${if (stream.isOurs) ">" else " "} ${stream.applicationName ?: "(unnamed)"}")
            println("      volume ${(stream.volume * 100).roundToInt()}%  muted=${stream.muted}  active=${stream.active}")
        }
        check("the mixer lists at least one stream", streams.isNotEmpty())
        check("the mixer sees the stream this process just opened", streams.any { it.isOurs })
        check("no stream is listed twice", streams.map { it.id.value }.let { it.size == it.distinct().size })
        streams.firstOrNull { it.isOurs }
            ?.takeIf { Capability.STREAM_CONTROL in mixer.capabilities }
            ?.let { mine -> writeOurOwnRow(mixer, mine) }
        if (backend.name == "wasapi") oneRowForTheApplication(backend, mixer, ours) else aRowPerStream(backend, mixer, ours)
        aSliderPerGroup(backend, mixer)
        aHushOnOurOwnSink(backend, mixer)
        // Everybody else's rows are read and never written: a diagnostic that
        // quietly changed the volume of whatever the tester had playing would
        // be an unpleasant surprise on a machine that is not ours.
        ask(
            "5. Compare this list with what the system mixer shows.",
            "   Are the same applications there, under names you recognise?",
            "   A row named \"javaw\" or blank where the mixer shows a real name",
            "   is a defect worth reporting even though the list is not empty.",
        )
        println("  (read-only: this check never changes anybody else's volume)")
    } finally {
        runCatching { mixer.close() }
        runCatching { ours.close() }
    }
}

/**
 * The write half of the mixer, on the one row this process owns: set, read
 * back, and put back by restoreAll, which is the path a consumer's slider and
 * its shutdown take.
 */
private fun writeOurOwnRow(mixer: VolumeMixer, mine: AudioStream) {
    fun now() = mixer.streams().firstOrNull { it.id == mine.id }
    check("the mixer takes a volume for our own row", mixer.setVolume(mine.id, QUIET_VOLUME))
    check(
        "our own row reads back the volume it was given",
        now()?.volume?.let { abs(it - QUIET_VOLUME) < 0.01f } == true,
    )
    check("the mixer takes a mute for our own row", mixer.setMuted(mine.id, !mine.muted))
    check("our own row reads back the mute it was given", now()?.muted == !mine.muted)
    mixer.restoreAll()
    val back = now()
    check(
        "restoreAll puts our own row back where it was",
        back != null && abs(back.volume - mine.volume) < 0.01f && back.muted == mine.muted,
    )
}

/**
 * Two streams of one process, each at its own volume.
 *
 * Read off the mixer rather than asked of the sinks, because a sink answers
 * with what it was told and not with what the system plays it at.
 */
private fun aRowPerStream(backend: AudioBackend, mixer: VolumeMixer, first: AudioSink) {
    fun ourRows() = mixer.streams().filter { it.isOurs }.associate { it.id to it.volume }
    first.setVolume(QUIET_VOLUME)
    Thread.sleep(300)
    val before = ourRows()
    val second = backend.createSink(SinkConfig(applicationName = APP, mediaRole = MediaRole.EVENT))
    try {
        val format = AudioFormat(48_000, 2)
        second.open(format)
        second.setVolume(1f)
        val silence = ByteArray(format.sampleRate / 4 * format.bytesPerFrame)
        second.write(silence, 0, silence.size)
        Thread.sleep(300)
        val both = ourRows()
        check("a second stream has a row of its own", both.size == before.size + 1)
        check(
            "a second stream leaves the first one's volume alone",
            before.isNotEmpty() && before.all { (id, volume) -> both[id]?.let { abs(it - volume) < 0.01f } == true },
        )
    } catch (e: Throwable) {
        check("a second stream opens beside the first (${e.message})", false)
    } finally {
        runCatching { second.close() }
    }
    Thread.sleep(300)
    check("a stream that was closed leaves the mixer's list", ourRows().keys == before.keys)
    first.setVolume(1f)
}

/**
 * The one row Windows has for everything of the application in no volume group.
 *
 * The row is the person's, so it is moved and muted from the mixer only. What a
 * sink sets for itself reaches its own stream, which no mixer shows, so that
 * half is read off the stream.
 */
private fun oneRowForTheApplication(backend: AudioBackend, mixer: VolumeMixer, first: AudioSink) {
    val format = AudioFormat(48_000, 2)
    val opened = mutableListOf<AudioSink>()
    fun open(): AudioSink {
        val sink = backend.createSink(SinkConfig(applicationName = APP, mediaRole = MediaRole.EVENT)).also(opened::add)
        sink.open(format)
        return sink
    }
    fun ourRows() = mixer.streams().filter { it.isOurs }
    fun rowsAreAt(volume: Float) = ourRows().let { rows -> rows.isNotEmpty() && rows.all { abs(it.volume - volume) < 0.01f } }
    fun rowsAreMuted(wanted: Boolean) = ourRows().let { rows -> rows.isNotEmpty() && rows.all { it.muted == wanted } }
    fun AudioSink.playsAt(volume: Float) =
        (this as WasapiSink).channelVolumes().let { it != null && it.size == format.channels && it.all { level -> abs(level - volume) < 0.01f } }
    val row = ourRows().firstOrNull()
    check("the application has a row under its name", row?.applicationName == APP)
    if (row == null) return
    try {
        mixer.setVolume(row.id, 0.5f)
        val second = open()
        check("two sinks in no group share one row", ourRows().map { it.id } == listOf(row.id))
        check("a sink that opens leaves the row where a person has put it", rowsAreAt(0.5f))
        first.open(format)
        check("so does one that opens again", rowsAreAt(0.5f))
        second.setVolume(QUIET_VOLUME)
        check("a volume set on one sink does not move the row", rowsAreAt(0.5f))
        mixer.setMuted(row.id, true)
        val third = open()
        check("a row muted in the mixer covers a sink that opens later", rowsAreMuted(true))
        third.setMuted(false)
        third.setVolume(1f)
        check("no sink takes a person's mute off the row", rowsAreMuted(true))
        mixer.setMuted(row.id, false)
        second.setMuted(true)
        check("a mute set on one sink does not mute the row", rowsAreMuted(false))
        check("a muted sink is silent", second.playsAt(0f))
        check("and the one beside it is as it was", first.playsAt(1f) && first.volume() == 1f && !first.isMuted())
        second.open(format)
        check("a mute holds over a reopen", second.isMuted() && second.playsAt(0f))
        second.setMuted(false)
        check("a sink let be heard again is at the volume it had", second.volume() == QUIET_VOLUME && second.playsAt(QUIET_VOLUME))
        second.open(format)
        check("a volume holds over a reopen", second.volume() == QUIET_VOLUME && second.playsAt(QUIET_VOLUME))
        check("none of it has moved the row", rowsAreAt(0.5f) && rowsAreMuted(false))
    } catch (e: Throwable) {
        check("the sinks of one row open and answer (${e.message})", false)
    } finally {
        opened.asReversed().forEach { runCatching { it.close() } }
        mixer.restoreAll()
    }
}

/**
 * One slider for each volume group, moved and muted from the mixer the way a
 * person does it and heard by the sinks under it.
 */
private fun aSliderPerGroup(backend: AudioBackend, mixer: VolumeMixer) {
    if (Capability.VOLUME_GROUPS !in backend.capabilities) return
    val music = VolumeGroup("music", "Smoke music")
    val sounds = VolumeGroup("sounds", "Smoke sounds")
    val opened = mutableListOf<AudioSink>()
    fun open(group: VolumeGroup): AudioSink {
        val sink = backend.createSink(SinkConfig(applicationName = APP, volumeGroup = group)).also(opened::add)
        val format = AudioFormat(48_000, 2)
        sink.open(format)
        val silence = ByteArray(format.sampleRate / 4 * format.bytesPerFrame)
        sink.write(silence, 0, silence.size)
        Thread.sleep(300)
        return sink
    }
    fun rowsOf(group: VolumeGroup) = mixer.streams().filter {
        it.isOurs && (it.mediaName == group.name || it.applicationName?.endsWith(group.name) == true)
    }
    fun AudioSink.isAt(wanted: Float) = abs(volume() - wanted) < 0.01f
    fun rowsAreMuted(group: VolumeGroup, wanted: Boolean) =
        rowsOf(group).let { rows -> rows.isNotEmpty() && rows.all { it.muted == wanted } }
    try {
        val first = open(music)
        val row = rowsOf(music).singleOrNull()
        check("a volume group has a row that says its name", row != null)
        if (row == null || Capability.STREAM_CONTROL !in mixer.capabilities) return
        mixer.setVolume(row.id, QUIET_VOLUME)
        Thread.sleep(300)
        check("a slider moved in the mixer is where the sink says it is", first.isAt(QUIET_VOLUME))
        val second = open(music)
        check("the next sink of the group starts where the slider was left", second.isAt(QUIET_VOLUME))
        check("a sink that opens in a group leaves its slider alone", first.isAt(QUIET_VOLUME))
        val other = open(sounds)
        check("another group has a slider of its own", other.isAt(1f) && first.isAt(QUIET_VOLUME))
        second.setVolume(0.5f)
        Thread.sleep(300)
        check("a volume set on one sink of a group is the volume of all", first.isAt(0.5f) && other.isAt(1f))
        check("and the mixer shows it", rowsOf(music).let { rows -> rows.isNotEmpty() && rows.all { abs(it.volume - 0.5f) < 0.01f } })
        first.setMuted(false)
        mixer.setMuted(rowsOf(music).first().id, true)
        Thread.sleep(300)
        check("a slider muted in the mixer is muted where the sinks say it is", first.isMuted() && second.isMuted())
        check("a mute leaves the volume where it was", first.isAt(0.5f) && second.isAt(0.5f))
        check("another group is not muted with it", !other.isMuted())
        second.setMuted(false)
        Thread.sleep(300)
        check("a mute taken off one sink of a group is off for all", !first.isMuted() && rowsAreMuted(music, false))
        first.setMuted(true)
        Thread.sleep(300)
        check("a mute set on one sink of a group is the mute of all", second.isMuted() && rowsAreMuted(music, true))
        first.close()
        second.close()
        val next = open(music)
        check("a group comes back at its volume and as muted as it was", next.isAt(0.5f) && next.isMuted() && rowsAreMuted(music, true))
    } catch (e: Throwable) {
        check("the sinks of a group open (${e.message})", false)
    } finally {
        // The mixer on Linux remembers both for the next run of this check.
        opened.filter { it.isOpen }.forEach {
            it.setMuted(false)
            it.setVolume(1f)
        }
        Thread.sleep(300)
        opened.asReversed().forEach { runCatching { it.close() } }
    }
}

/** A stream of ours goes down in its samples, so its row is not to move and its sink is not to hear of anything. */
private fun aHushOnOurOwnSink(backend: AudioBackend, mixer: VolumeMixer) {
    if (Capability.STREAM_CONTROL !in mixer.capabilities) return
    val before = mixer.streams().mapTo(HashSet()) { it.id }
    val heard = mutableListOf<Any>()
    val group = VolumeGroup("hushed", "Smoke hush")
    backend.createSink(SinkConfig(applicationName = APP, volumeGroup = group)).use { sink ->
        sink.onVolumeChanged(heard::add)
        sink.onMutedChanged(heard::add)
        val format = AudioFormat(48_000, 2)
        sink.open(format)
        val silence = ByteArray(format.sampleRate / 4 * format.bytesPerFrame)
        sink.write(silence, 0, silence.size)
        Thread.sleep(500)
        val row = mixer.streams().firstOrNull { it.id !in before }
        check("a sink that is to be hushed has a row", row != null)
        if (row == null) return
        if (backend.name == "wasapi") check("a session knows the sink that plays in it", OwnStreams.isPlayed(row.id.value))
        mixer.hush { it.id == row.id }.use {
            Thread.sleep(300)
            val now = mixer.streams().firstOrNull { it.id == row.id }
            check("a hush leaves the row of our own sink alone", now?.muted == false && now.volume == row.volume)
            check("and its sink hears of nothing", heard.isEmpty())
        }
    }
}

/**
 * What the JDK plays is a stream of this process that no sink of the library
 * knows, so it goes down in the mixer the way another application's does, and
 * is nobody else's to be disturbed.
 */
private fun aHushOnWhatTheJdkPlays(mixer: VolumeMixer) {
    if (Capability.STREAM_CONTROL !in mixer.capabilities) return
    val before = mixer.streams().mapTo(HashSet()) { it.id }
    fun play() = runCatching {
        AudioSystem.getSourceDataLine(javax.sound.sampled.AudioFormat(48_000f, 16, 2, true, false)).apply {
            open()
            start()
            write(ByteArray(48_000), 0, 48_000)
        }
    }.getOrNull().also { Thread.sleep(700) }
    fun isTheJdks(stream: AudioStream) = stream.isOurs && stream.id !in before
    fun row() = mixer.streams().firstOrNull(::isTheJdks)
    fun isAt(volume: Float, muted: Boolean) = row()?.let { abs(it.volume - volume) < 0.01f && it.muted == muted } ?: false

    var line = play()
    val person = VolumeMixers.open("$APP, somebody else")
    val found = row()
    if (line == null || person == null || found == null) {
        println("  (the JDK plays nothing here that a mixer lists, so there is nobody to hush)")
        line?.close()
        person?.close()
        return
    }
    try {
        // A mixer takes a moment to learn that no sink of ours plays this one.
        repeat(20) { if (!person.setVolume(found.id, 0.6f)) Thread.sleep(50) }
        check("somebody else's mixer moves it", isAt(0.6f, muted = false))
        Thread.sleep(1_200)
        val faded = mixer.hush(fade = Fade(600), which = ::isTheJdks)
        check("a hush with a fade returns before the stream is down", row()?.muted == false)
        Thread.sleep(1_000)
        check("a fade ends in a mute", row()?.muted == true)
        faded.close()
        Thread.sleep(1_000)
        check("a hush gives back what it found", isAt(0.6f, muted = false))

        val hush = mixer.hush(which = ::isTheJdks)
        check("a hush without a fade has the stream down when it returns", row()?.muted == true)
        person.setVolume(found.id, 0.3f)
        Thread.sleep(300)
        // Not a check, because wine tells no mixer of what another one did.
        println("  somebody who moved the slider was heard at once: ${isAt(0.3f, muted = false)}, which Windows and Linux owe")
        hush.close()
        check("somebody who moves the slider during a hush keeps it", isAt(0.3f, muted = false))
        person.setVolume(found.id, 1f)
        Thread.sleep(300)

        val over = mixer.hush(which = ::isTheJdks)
        line.close()
        Thread.sleep(500)
        line = play()
        check("the next stream of a hushed application is hushed", row()?.muted == true)
        over.close()
        Thread.sleep(300)
        check("and is loud again afterwards", isAt(1f, muted = false))
    } catch (e: Throwable) {
        check("a hush ran without throwing (${e.message})", false)
    } finally {
        // For the next one that plays through the JDK, where the system remembers.
        row()?.let {
            person.setVolume(it.id, 1f)
            person.setMuted(it.id, false)
        }
        person.close()
        line?.close()
    }
}

/** A fade at each end, so the check reports on the backend and not on a click. */
private fun tone(format: AudioFormat, seconds: Int): ByteArray {
    val frames = format.sampleRate * seconds
    val fade = format.sampleRate / 100
    val out = ByteArray(frames * format.bytesPerFrame)
    var at = 0
    for (frame in 0 until frames) {
        val envelope = when {
            frame < fade -> frame.toDouble() / fade
            frame > frames - fade -> (frames - frame).toDouble() / fade
            else -> 1.0
        }
        val value = sin(2.0 * PI * TONE_HZ * frame / format.sampleRate) * envelope * 0.3
        val sample = (value * Short.MAX_VALUE).toInt().toShort()
        repeat(format.channels) {
            out[at++] = (sample.toInt() and 0xFF).toByte()
            out[at++] = ((sample.toInt() shr 8) and 0xFF).toByte()
        }
    }
    return out
}

private fun check(label: String, ok: Boolean) {
    results += label to ok
    println("  ${if (ok) "pass" else "FAIL"}  $label")
}

private fun ask(vararg lines: String) {
    println()
    lines.forEach { println("  ?  $it") }
    println()
}

/**
 * Wait for the tester, but never for a pipe.
 *
 * Read from a redirected or closed stdin this returns immediately, so the same
 * program is still usable non-interactively -- a check that blocks forever in
 * CI is a check nobody runs twice.
 */
private fun pause(vararg lines: String) {
    println()
    lines.forEach { println("  >  $it") }
    print("  >  Press Enter when ready. ")
    System.out.flush()
    runCatching { readlnOrNull() }
    println()
}

private fun banner(title: String) {
    println()
    println("== $title ${"=".repeat((70 - title.length).coerceAtLeast(3))}")
    println()
}
