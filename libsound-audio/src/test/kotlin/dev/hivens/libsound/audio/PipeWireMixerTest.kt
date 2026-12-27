package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.AudioDevice
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.Capability
import dev.hivens.libsound.DeviceId
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.SourceConfig
import dev.hivens.libsound.StreamDirection
import dev.hivens.libsound.StreamEvent
import dev.hivens.libsound.StreamId
import dev.hivens.libsound.VolumeMixer
import dev.hivens.libsound.audio.pipewire.PipeWireBackend
import dev.hivens.libsound.audio.pipewire.PipeWireMixer
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * The mixer read off the graph, against the same graph the shim reads.
 *
 * Every case here plays a stream of its own and asks the mixer about it, which
 * is the only honest way to test a mixer: what is on somebody's machine is not
 * something a suite gets to assume, and a row this suite made is one it can name
 * and put back.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PipeWireMixerTest {

    private val appName = "libsound pipewire mixer ${ProcessHandle.current().pid()}"

    /** The second line of the row, which has to differ from the first to prove anything. */
    private val trackName = "libsound pipewire track ${ProcessHandle.current().pid()}"

    private var mixer: VolumeMixer? = null
    private var backend: AudioBackend? = null
    private var player: Player? = null

    @BeforeEach
    fun open() {
        mixer = PipeWireMixer.openOrNull(appName)
        AudioTestGate.require("pipewire", mixer != null, "no PipeWire graph reachable")
        backend = PipeWireBackend.connectOrNull("$appName player")
        AudioTestGate.require("pipewire", backend != null, "no PipeWire graph reachable")
    }

    @AfterEach
    fun close() {
        // The mixer before the player, which is the order the comment here
        // always claimed and the code never had. Stopping the player first
        // closes the stream out from under the restore, so every volume and
        // mute this suite set stayed set as far as the graph was concerned,
        // and the cases that ran afterwards measured a graph this one had
        // changed and stopped accounting for.
        mixer?.let { runCatching { it.close() } }
        try {
            // The mixer puts back what it changed, and nothing of what a case
            // moved with the graph's own tools.
            if (player != null) GraphNode.leaveAtFull(appName)
        } finally {
            player?.stop()
            player = null
            backend?.let { runCatching { it.close() } }
            mixer = null
            backend = null
        }
    }

    @Test
    fun `the mixer says what it covers and what it leaves to the other one`() {
        val mixer = checkNotNull(mixer)
        mixer.capabilities.allOf(
            Capability.STREAM_ENUMERATION,
            Capability.STREAM_CONTROL,
            Capability.STREAM_ROUTING,
            Capability.CAPTURE_ENUMERATION,
            Capability.DEVICE_VOLUME,
        ) shouldBe true
        // Absent rather than present and answering false, so a settings screen
        // asks before it draws a control. Cards and profiles are a Device
        // global with its own parameters, one interface along from what this
        // binds, so the graph does not withhold them. What is missing is
        // anywhere to try them: this graph has no card in it by construction,
        // and the suite does not run against a machine that has one.
        (Capability.DEVICE_PROFILES in mixer.capabilities) shouldBe false
        mixer.cards() shouldBe emptyList()
        // Watching what a row plays is here and watching what one records is
        // not. They are separate capabilities because aiming at a recording row
        // would tap the device it records from rather than that row.
        (Capability.STREAM_METERING in mixer.capabilities) shouldBe true
        (Capability.CAPTURE_METERING in mixer.capabilities) shouldBe false
    }

    @Test
    fun `a stream this process is playing appears as its own row`() {
        val mixer = checkNotNull(mixer)
        play()
        val row = eventually("our own row") { mixer.streams().firstOrNull { it.applicationName == appName } }
        row.isOurs shouldBe true
        row.direction shouldBe StreamDirection.PLAYBACK
        // The two lines of the row, which have to be two things. Nothing wrote
        // media.name before this, so the second one was the first again.
        withClue("the row's second line should be what the stream is playing") {
            row.mediaName shouldBe trackName
        }
        row.applicationName shouldBe appName
        withClue("a row nobody can name is a row whose slider does nothing") {
            row.id.value.isNotBlank() shouldBe true
        }
        // Waited for separately, and the wait is the point rather than a
        // convenience. A node exists from the moment it is created and is
        // linked a moment later by the session manager, so a row's device is
        // null in between: that is a state a mixer will see and draw, not a gap
        // in what this reports.
        val placed = eventually("the stream to be linked to something") {
            mixer.streams().firstOrNull { it.id == row.id && it.device != null }
        }
        // And it is a device the graph actually has, rather than a name
        // followed out of a link and never checked against anything.
        withClue("the row names a device that is on the graph") {
            checkNotNull(backend).devices().any { it.id == placed.device } shouldBe true
        }
    }

    @Test
    fun `a stream this process is recording appears as a capture row`() {
        // The other direction, which the capability set claims separately
        // because a backend can list what is playing without listing what is
        // listening, and because that second list is the one a person reads to
        // find out what has their microphone open.
        //
        // The recording is of the graph's default input, so it runs only where
        // a run named pipewire-capture, the rule the native source contract
        // keeps: on a developer's machine that input is a microphone.
        Assumptions.assumeTrue(
            AudioTestGate.isRequired("pipewire-capture"),
            "records the graph's default input; name pipewire-capture to run it",
        )
        val mixer = checkNotNull(mixer)
        val source = checkNotNull(backend).createSource(SourceConfig(applicationName = "$appName recorder"))
        source.use {
            it.open(AudioFormat(48_000, 1))
            val row = eventually("our own capture row") {
                mixer.streams().firstOrNull {
                    row -> row.applicationName == "$appName recorder" && row.direction == StreamDirection.CAPTURE
                }
            }
            withClue("a capture row nobody can name is a row whose slider does nothing") {
                row.id.value.isNotBlank() shouldBe true
            }
            // Waited for rather than read at once. The process id a row is
            // recognised by arrives on the node's own info event, which follows
            // the global the row itself was built from.
            eventually("the capture row to be recognised as this process's") {
                mixer.streams().firstOrNull { it.id == row.id && it.isOurs }
            }
        }
    }

    @Test
    fun `the default device moves, and restore leaves it where the caller put it`() {
        val mixer = checkNotNull(mixer)
        val was = checkNotNull(checkNotNull(backend).defaultDevice()) { "this graph has no default" }
        // Made by a second mixer on purpose. A device this mixer created would
        // be removed by the very restore under test, and the session manager
        // would then pick a fallback of its own, which from outside looks
        // exactly like this mixer having put the old default back.
        val owner = checkNotNull(PipeWireMixer.openOrNull("$appName owner"))
        owner.use { other ->
            val name = "libsound_pw_default_${ProcessHandle.current().pid()}"
            val made = checkNotNull(other.createVirtualSink(name))
            try {
                mixer.setDefaultDevice(made) shouldBe true
                eventually("the default to move") {
                    checkNotNull(backend).defaultDevice()?.takeIf { it.id == made }
                }
                // The one thing this interface changes and does not put back. A
                // default somebody picked through a settings screen is a
                // decision, not a change made on their behalf.
                mixer.restoreAll()
                Thread.sleep(SETTLE_MILLIS)
                withClue("restore moved a default the caller had chosen") {
                    checkNotNull(backend).defaultDevice()?.id shouldBe made
                }
            } finally {
                // Put back by hand, because the mixer is right not to.
                mixer.setDefaultDevice(was.id)
                other.removeVirtualSink(made)
            }
        }
    }

    @Test
    fun `a device with a quote in its name can be made the default`() {
        val mixer = checkNotNull(mixer)
        val was = checkNotNull(checkNotNull(backend).defaultDevice()) { "this graph has no default" }
        val name = "libsound_pw \"quoted\" \\ ${ProcessHandle.current().pid()}"
        val made = checkNotNull(mixer.createVirtualSink(name)) { "the graph refused the name" }
        try {
            mixer.setDefaultDevice(made) shouldBe true
            eventually("the default to move") { pactl("get-default-sink").takeIf { it == name } }
        } finally {
            mixer.setDefaultDevice(was.id)
            mixer.removeVirtualSink(made)
        }
    }

    @Test
    fun `a volume set on a row is readable the moment the setter answers`() {
        val mixer = checkNotNull(mixer)
        play()
        val row = eventually("our own row") { mixer.streams().firstOrNull { it.applicationName == appName } }
        // Retried rather than asserted once. This binding asks a node about its
        // parameters when the node's global arrives, so there is a moment after
        // a row appears in which the channel count a volume is written with has
        // not come back yet. That is this code's own sequencing rather than
        // anything the graph does, and it ends on its own.
        eventually("the row to become settable") { mixer.setVolume(row.id, 0.25f).takeIf { it } }
        // Read at once, and that is the assertion. The interface asks a setter
        // for the server's answer rather than for the fact that a request went
        // out, and the parameter carrying the new value back is queued ahead of
        // that answer, so a true that is not yet readable is a setter reporting
        // the socket.
        val quiet = checkNotNull(mixer.streams().firstOrNull { it.id == row.id }) { "the row went away" }
        withClue("the setter answered before the graph did") {
            (abs(quiet.volume - 0.25f) < TOLERANCE) shouldBe true
        }

        eventually("the mute to be taken") { mixer.setMuted(row.id, true).takeIf { it } }
        val muted = checkNotNull(mixer.streams().firstOrNull { it.id == row.id }) { "the row went away" }
        withClue("the mute answered before the graph did") { muted.muted shouldBe true }
    }

    @Test
    fun `what this process changed is put back`() {
        val mixer = checkNotNull(mixer)
        play()
        val row = eventually("our own row") { mixer.streams().firstOrNull { it.applicationName == appName } }
        val before = row.volume
        eventually("the row to become settable") { mixer.setVolume(row.id, 0.1f).takeIf { it } }
        eventually("the change to land") {
            mixer.streams().firstOrNull { it.id == row.id }?.takeIf { abs(it.volume - 0.1f) < TOLERANCE }
        }
        // The obligation this interface exists under: a process that lowered
        // something and went away leaves a user with quiet audio and nothing to
        // point at.
        mixer.restoreAll()
        val after = eventually("the restore to land") {
            mixer.streams().firstOrNull { it.id == row.id }?.takeIf { abs(it.volume - before) < TOLERANCE }
        }
        (abs(after.volume - before) < TOLERANCE) shouldBe true
    }

    @Test
    fun `a stream's balance and a volume past full come back as they were`() {
        val mixer = checkNotNull(mixer)
        play()
        // Linked is past the moment the session manager writes the volume it
        // remembers for the application, which would land on top of this one.
        val row = eventually("the stream to be linked to something") {
            mixer.streams().firstOrNull { it.applicationName == appName && it.device != null }
        }
        val stream = GraphNode.ofApplication(appName)
        try {
            // Muted along with it, so that the row says when the mixer has
            // heard: a volume past full reads as full there.
            stream.setTo(muted = true, 1.5f, 0.4f)
            eventually("the mixer to hear of the balance") {
                mixer.streams().firstOrNull { it.id == row.id && it.muted }
            }

            mixer.setVolume(row.id, 0.1f) shouldBe true
            stream.shouldBeAt(0.1f, 0.1f)
            mixer.restoreAll()
            stream.shouldBeAt(1.5f, 0.4f)
        } finally {
            // What the application is left at is what the session manager
            // hands the next stream of its name, which is the next case's.
            stream.setTo(muted = false, 1f, 1f)
        }
    }

    @Test
    fun `a device's balance and a volume past full come back as they were`() {
        val mixer = checkNotNull(mixer)
        val id = checkNotNull(checkNotNull(backend).defaultDevice()) { "this graph has no default" }.id
        val device = GraphNode.ofDevice(id.value)
        val before = device.channelVolumes()
        Assumptions.assumeTrue(before.size == 2, "a balance is a pair, and this device has ${before.size} channel(s)")
        try {
            device.setTo(muted = false, 1.5f, 0.4f)
            // Answered on the connection the news of that balance came over,
            // and after it.
            mixer.setDeviceMuted(id, false) shouldBe true

            mixer.setDeviceVolume(id, 0.1f) shouldBe true
            device.shouldBeAt(0.1f, 0.1f)
            mixer.restoreAll()
            device.shouldBeAt(1.5f, 0.4f)
        } finally {
            device.setTo(muted = false, *before.toFloatArray())
        }
    }

    @Test
    fun `a fade still running at a restore, or at the close, does not become what is put back`() {
        val mixer = checkNotNull(mixer)
        play()
        val row = eventually("the stream to be linked to something") {
            mixer.streams().firstOrNull { it.applicationName == appName && it.device != null }
        }
        val stream = GraphNode.ofApplication(appName)
        stream.setTo(muted = false, 0.8f, 0.8f)
        eventually("the mixer to hear of the volume") {
            mixer.streams().firstOrNull { it.id == row.id && abs(it.volume - 0.8f) < TOLERANCE }
        }

        val fading = AtomicBoolean(true)
        val fade = Thread(
            {
                var step = 0
                while (fading.get()) {
                    mixer.setVolume(row.id, if (step++ % 2 == 0) 0.1f else 0.2f)
                    Thread.sleep(1)
                }
            },
            "libsound-mixer-fade",
        )
        fade.isDaemon = true
        fade.start()
        try {
            // Each round is one chance to lose the 0.8, and once it is lost no
            // later round finds it again.
            repeat(20) {
                mixer.restoreAll()
                Thread.sleep(5)
            }
            mixer.close()
        } finally {
            fading.set(false)
            fade.join(JOIN_MILLIS)
        }
        try {
            stream.shouldBeAt(0.8f, 0.8f)
        } finally {
            // For the next stream of this name, which is handed what this one
            // was left at.
            stream.setTo(muted = false, 1f, 1f)
        }
    }

    @Test
    fun `a row appearing, changing and going is reported as three kinds of event`() {
        val mixer = checkNotNull(mixer)
        val seen = CopyOnWriteArrayList<StreamEvent>()
        val cancel = mixer.onStreamsChanged { seen.add(it) }
        try {
            play()
            eventually("an appearance") {
                seen.filterIsInstance<StreamEvent.Appeared>()
                    .firstOrNull { it.stream.applicationName == appName }
            }
            val id = checkNotNull(
                seen.filterIsInstance<StreamEvent.Appeared>()
                    .first { it.stream.applicationName == appName }.stream.id,
            )
            // The middle kind, which is the whole reason the difference is
            // worked out here rather than passed on as one coarse signal: a
            // list redrawn wholesale loses the scroll position and the drag in
            // progress, and a row whose volume moved is the common case.
            eventually("the row to become settable") { mixer.setVolume(id, 0.4f).takeIf { it } }
            eventually("a change") {
                seen.filterIsInstance<StreamEvent.Changed>()
                    .firstOrNull { it.stream.id == id && abs(it.stream.volume - 0.4f) < TOLERANCE }
            }
            // While there is still a stream to put back. The next one of this
            // name is handed what this one was left at.
            mixer.restoreAll()
            DesktopTools.awaitNoted()
            player?.stop()
            player = null
            eventually("a departure") {
                seen.filterIsInstance<StreamEvent.Gone>().firstOrNull { it.id == id }
            }
        } finally {
            cancel()
        }
    }

    @Test
    fun `a mixer whose server has gone lists nothing, and reports its rows as gone`() {
        play()
        // Linked, so that every connection the player makes is there before
        // the one to be dropped is told apart from the rest.
        eventually("the stream to be linked to something") {
            checkNotNull(mixer).streams().firstOrNull { it.applicationName == appName && it.device != null }
        }
        val pid = ProcessHandle.current().pid()
        val others = GraphClients.ofProcess(pid)
        checkNotNull(PipeWireMixer.openOrNull("$appName dropped")).use { dropped ->
            val connection = (GraphClients.ofProcess(pid) - others).single()
            val row = eventually("our own row") { dropped.streams().firstOrNull { it.applicationName == appName } }
            val gone = CopyOnWriteArrayList<StreamId>()
            dropped.onStreamsChanged { if (it is StreamEvent.Gone) gone.add(it.id) }

            GraphClients.drop(connection)
            eventually("the list to empty") { dropped.streams().isEmpty().takeIf { it } }
            eventually("the row to be reported gone") { gone.firstOrNull { it == row.id } }
            dropped.setVolume(row.id, 0.5f) shouldBe false
        }
    }

    @Test
    fun `a call the server will not answer any more comes back as soon as the server has gone`() {
        play()
        // Linked, so that the player has made its own connection before the
        // relay takes every one this process makes.
        eventually("the stream to be linked to something") {
            checkNotNull(mixer).streams().firstOrNull { it.applicationName == appName && it.device != null }
        }
        val name = "libsound_pw_unanswered_${ProcessHandle.current().pid()}"
        listOf<Pair<String, (VolumeMixer, StreamId) -> Any?>>(
            "a volume" to { mixer, row -> mixer.setVolume(row, 0.5f).takeIf { it } },
            "a new device" to { mixer, _ -> mixer.createVirtualSink(name) },
        ).forEach { (what, call) ->
            GraphRelay.toTheServer().use { relay ->
                checkNotNull(relay.through { PipeWireMixer.openOrNull("$appName relayed") }).use { mixer ->
                    val row = eventually("our own row") {
                        mixer.streams().firstOrNull { it.applicationName == appName && it.device != null }
                    }.id
                    relay.hold()
                    val underWay = CompletableFuture.supplyAsync { call(mixer, row) }
                    eventually("$what to be asked for") { true.takeIf { relay.hasHeldSomething() } }
                    relay.drop()
                    // Two seconds for the one and five for the other is what
                    // each gives a server that is there and says nothing.
                    withClue("$what, asked for before the server went") {
                        underWay.completeOnTimeout("nothing within a second", 1, TimeUnit.SECONDS).get() shouldBe null
                    }
                    val afterwards = CompletableFuture.supplyAsync { call(mixer, row) }
                    withClue("$what, asked for after the server went") {
                        afterwards.completeOnTimeout("nothing within a second", 1, TimeUnit.SECONDS).get() shouldBe null
                    }
                }
            }
        }
    }

    @Test
    fun `a meter on a row reports the level of what is playing`() {
        // Loud audio through a stream of this suite's own, metered by id. What
        // is asserted is that the level moves, because a meter that never moves
        // is exactly what a consumer would see if the capability were claimed
        // and the mechanism were not there.
        //
        // Not that it followed the row rather than the device, which this could
        // not tell apart: one stream into a null sink means a capture of either
        // carries the same tone. That aim is the capture stream's, and
        // PipeWirePerStreamCaptureTest is where it is discriminated, by playing
        // a loud stream and a silent one into one sink and aiming at each.
        val mixer = checkNotNull(mixer)
        play(amplitude = LOUD)
        val row = eventually("our own row") { mixer.streams().firstOrNull { it.applicationName == appName } }
        val peaks = CopyOnWriteArrayList<Float>()
        val cancel = mixer.meter(row.id) { peaks.add(it) }
        try {
            val loud = eventually("a level to arrive") { peaks.firstOrNull { it > SILENCE } }
            (loud > SILENCE) shouldBe true
            withClue("a peak outside nought to one is not a linear level") {
                peaks.all { it in 0f..1f } shouldBe true
            }
        } finally {
            cancel()
        }
    }

    @Test
    fun `a cancelled meter releases the thread that was reading it`() {
        val mixer = checkNotNull(mixer)
        play(amplitude = LOUD)
        val row = eventually("our own row") { mixer.streams().firstOrNull { it.applicationName == appName } }
        val idle = meterThreads()
        val peaks = AtomicInteger()
        val cancel = mixer.meter(row.id) { peaks.incrementAndGet() }
        eventually("a level to arrive") { peaks.get().takeIf { seen -> seen > 0 } }
        cancel()
        // Cancelled twice, because a consumer that lost track of whether it
        // already had is not a reason to tear the same stream down twice.
        cancel()
        // The reader is the thing to assert on. A handler that stops being
        // called says nothing either way: a reader parked forever on a stream
        // nobody closed stops calling it too, which is the leak rather than the
        // absence of one.
        eventually("the reader to finish") { meterThreads().takeIf { live -> live == idle } }
    }

    @Test
    fun `closing the mixer takes down a meter nobody cancelled`() {
        // The case a consumer reaches by closing without cancelling first. Each
        // meter is a capture stream and a thread reading it, and the only
        // reference to either is the cancel handed to whoever asked, so a mixer
        // that does not keep its own list leaves both behind for the life of
        // the process.
        val mixer = checkNotNull(mixer)
        play(amplitude = LOUD)
        val row = eventually("our own row") { mixer.streams().firstOrNull { it.applicationName == appName } }
        val idle = meterThreads()
        val peaks = AtomicInteger()
        mixer.meter(row.id) { peaks.incrementAndGet() }
        eventually("a level to arrive") { peaks.get().takeIf { seen -> seen > 0 } }
        // A second connection, so the row is read out of the graph's own
        // account of what is on it rather than out of this mixer's memory.
        val watcher = checkNotNull(PipeWireMixer.openOrNull("$appName watcher"))
        watcher.use { watching ->
            eventually("the meter's own row to appear") {
                watching.streams().firstOrNull { it.applicationName == "$appName meter" }
            }
            mixer.close()
            eventually("the meter's row to go with the mixer") {
                watching.streams().none { it.applicationName == "$appName meter" }.takeIf { gone -> gone }
            }
        }
        eventually("the reader to finish") { meterThreads().takeIf { live -> live == idle } }
    }

    @Test
    fun `metering an id that names nothing hands back a cancel that is safe to call`() {
        // The contract asks for a cancel in every case, including the ones
        // where the handler will never run, so a consumer's teardown is the
        // same code either way.
        val mixer = checkNotNull(mixer)
        val cancel = mixer.meter(StreamId("sink-input:999999999")) { error("never") }
        cancel()
        cancel()
    }

    @Test
    fun `a device this process made appears, takes a stream, and goes when it is removed`() {
        val mixer = checkNotNull(mixer)
        (Capability.VIRTUAL_DEVICES in mixer.capabilities) shouldBe true
        val name = "libsound_pw_virtual_${ProcessHandle.current().pid()}"
        val made = checkNotNull(mixer.createVirtualSink(name)) { "the graph refused a device of its own" }
        made.value shouldBe name
        // On the graph, in the backend's own list, which is a second connection
        // reading it rather than this one remembering what it asked for.
        withClue("the device the mixer made is not on the graph") {
            checkNotNull(backend).devices().any { it.id == made } shouldBe true
        }

        // And a stream can be pointed at it, which is what a separate bus is
        // for and the only thing that makes one worth having.
        play()
        val row = eventually("our own row") { mixer.streams().firstOrNull { it.applicationName == appName } }
        eventually("the move to be taken") { mixer.moveTo(row.id, made).takeIf { it } }
        eventually("the stream to land on it") {
            mixer.streams().firstOrNull { it.id == row.id && it.device == made }
        }

        mixer.removeVirtualSink(made) shouldBe true
        eventually("the device to go") {
            checkNotNull(backend).devices().none { it.id == made }.takeIf { it }
        }
        // Removing one twice is a caller that lost track, not a reason to throw.
        mixer.removeVirtualSink(made) shouldBe false
    }

    @Test
    fun `a move to a device that is not there, or that only records, is refused and asks for nothing`() {
        val mixer = checkNotNull(mixer)
        play()
        val row = eventually("our own row") { mixer.streams().firstOrNull { it.applicationName == appName } }
        val stream = GraphNode.ofApplication(appName)
        val before = stream.target()
        mixer.moveTo(row.id, DeviceId("libsound_pw_absent_${ProcessHandle.current().pid()}")) shouldBe false

        val microphone = "libsound_pw_microphone_${ProcessHandle.current().pid()}"
        val module = pactl("load-module", "module-null-sink", "media.class=Audio/Source/Virtual", "sink_name=$microphone")
        try {
            eventually("the microphone to be on the graph") {
                checkNotNull(backend).captureDevices().firstOrNull { it.id.value == microphone }
            }
            mixer.moveTo(row.id, DeviceId(microphone)) shouldBe false
        } finally {
            pactl("unload-module", module)
        }
        withClue("the stream was given a target all the same") { stream.target() shouldBe before }
    }

    @Test
    fun `a stream that asks to stay where it is, is not moved and is given no target`() {
        val mixer = checkNotNull(mixer)
        val pid = ProcessHandle.current().pid()
        val elsewhere = checkNotNull(mixer.createVirtualSink("libsound_pw_elsewhere_$pid"))
        listOf("node.dont-reconnect", "node.dont-move").forEach { property ->
            val name = "$appName $property"
            val player = ProcessBuilder("pacat", "--client-name=$name", "--property=$property=true", "/dev/zero")
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
            try {
                // Asked without a pause, for the moment in which the row is
                // there and what the stream says about itself has yet to come.
                val deadline = System.nanoTime() + APPEAR_TIMEOUT_NANOS
                var row = mixer.streams().firstOrNull { it.applicationName == name }
                while (row == null) {
                    check(System.nanoTime() < deadline) { "never appeared: the row of $name" }
                    row = mixer.streams().firstOrNull { it.applicationName == name }
                }
                val stream = GraphNode.ofApplication(name)
                withClue(property) {
                    mixer.moveTo(row.id, elsewhere) shouldBe false
                    eventually("the stream to be linked to something") {
                        mixer.streams().firstOrNull { it.id == row.id && it.device != null }
                    }
                    mixer.moveTo(row.id, elsewhere) shouldBe false
                    stream.target() shouldBe null
                }
            } finally {
                player.destroyForcibly().waitFor()
            }
        }
    }

    @Test
    fun `a device that plays and records takes a player and is refused for a recording`() {
        Assumptions.assumeTrue(
            AudioTestGate.isRequired("pipewire-capture"),
            "records the graph's default input, which only a run that names pipewire-capture does",
        )
        val mixer = checkNotNull(mixer)
        val both = DeviceId("libsound_pw_both_ways_${ProcessHandle.current().pid()}")
        val module = pactl("load-module", "module-null-sink", "media.class=Audio/Duplex", "sink_name=${both.value}")
        val name = "$appName recorder"
        val recorder = ProcessBuilder("parec", "--client-name=$name")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        try {
            eventually("the device to be on both lists") {
                val backend = checkNotNull(backend)
                true.takeIf { (backend.devices() + backend.captureDevices()).count { it.id == both } == 2 }
            }
            val recording = eventually("the recording's row") {
                mixer.streams().firstOrNull { it.applicationName == name && it.device != null }
            }
            // The session manager looks for a recording's target among the
            // devices that only record, and gives it the default for this one.
            mixer.moveTo(recording.id, both) shouldBe false
            GraphNode.ofApplication(name).target() shouldBe null

            play()
            val row = eventually("our own row") { mixer.streams().firstOrNull { it.applicationName == appName } }
            eventually("the move to be taken") { mixer.moveTo(row.id, both).takeIf { it } }
            eventually("the stream to land on it") {
                mixer.streams().firstOrNull { it.id == row.id && it.device == both }
            }
        } finally {
            recorder.destroyForcibly().waitFor()
            pactl("unload-module", module)
        }
    }

    @Test
    fun `a recording of what one device plays can be moved to another device that plays`() {
        Assumptions.assumeTrue(
            AudioTestGate.isRequired("pipewire-capture"),
            "records a device this case makes; name pipewire-capture to run it",
        )
        val mixer = checkNotNull(mixer)
        val pid = ProcessHandle.current().pid()
        val first = checkNotNull(mixer.createVirtualSink("libsound_pw_heard_a_$pid"))
        val second = checkNotNull(mixer.createVirtualSink("libsound_pw_heard_b_$pid"))
        val name = "$appName recorder"
        val recorder = ProcessBuilder("parec", "--client-name=$name", "--device=${first.value}.monitor")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        try {
            val row = eventually("the recording's row") {
                mixer.streams().firstOrNull { it.applicationName == name && it.device == first }
            }
            mixer.moveTo(row.id, second) shouldBe true
            eventually("the recording to follow") {
                mixer.streams().firstOrNull { it.id == row.id && it.device == second }
            }
        } finally {
            recorder.destroyForcibly().waitFor()
        }
    }

    @Test
    fun `a name another program's device has is refused, and one given back is free at once`() {
        val mixer = checkNotNull(mixer)
        val pid = ProcessHandle.current().pid()
        val leg = checkNotNull(mixer.createVirtualSink("libsound_pw_leg_$pid"))
        val taken = "libsound_pw_taken_$pid"
        val module = pactl("load-module", "module-null-sink", "sink_name=$taken")
        try {
            eventually("the mixer to know the other program's device") {
                mixer.setDeviceVolume(DeviceId(taken), 1f).takeIf { it }
            }
            mixer.createVirtualSink(taken) shouldBe null
            mixer.combineSinks(taken, listOf(leg)) shouldBe null
            pactl("list", "sinks", "short").lines().count { taken in it } shouldBe 1
        } finally {
            pactl("unload-module", module)
        }

        val own = "libsound_pw_again_$pid"
        val made = checkNotNull(mixer.createVirtualSink(own))
        mixer.removeVirtualSink(made) shouldBe true
        mixer.createVirtualSink(own) shouldBe made

        val both = checkNotNull(mixer.combineSinks("libsound_pw_both_again_$pid", listOf(leg)))
        mixer.removeVirtualSink(both) shouldBe true
        mixer.combineSinks(both.value, listOf(leg)) shouldBe both
    }

    @Test
    fun `a virtual device's volume and mute reach whoever listens to it`() {
        Assumptions.assumeTrue(
            AudioTestGate.isRequired("pipewire-capture"),
            "records a device this case makes; name pipewire-capture to run it",
        )
        val mixer = checkNotNull(mixer)
        // A name of its own every time. The session manager gives a new device
        // the volume and the mute the last one of that name was left at.
        val name = "libsound_pw_bus_${ProcessHandle.current().pid()}_${System.nanoTime()}"
        val made = checkNotNull(mixer.createVirtualSink(name))
        play(amplitude = LOUD)
        val row = eventually("our own row") { mixer.streams().firstOrNull { it.applicationName == appName } }
        eventually("the move to be taken") { mixer.moveTo(row.id, made).takeIf { it } }
        eventually("the stream to land on it") {
            mixer.streams().firstOrNull { it.id == row.id && it.device == made }
        }
        // The levels below are the device's alone. The session manager hands
        // the stream the volume an earlier case left this application at.
        GraphNode.ofApplication(appName).setTo(muted = false, 1f, 1f)

        Ear(made, "$appName ear").use { ear ->
            ear.shouldHear(LOUD)
            mixer.setDeviceVolume(made, 0.25f) shouldBe true
            ear.shouldHear(LOUD * 0.25)
            mixer.setDeviceMuted(made, true) shouldBe true
            ear.shouldHear(0.0)
        }
    }

    @Test
    fun `a device is laid out with the channels it was asked for`() {
        val mixer = checkNotNull(mixer)
        val name = "libsound_pw_six_${ProcessHandle.current().pid()}"
        // Honoured or refused, never narrowed. Null here would be the graph
        // declining, and an id is a promise that six channels are there.
        val made = checkNotNull(mixer.createVirtualSink(name, channels = 6)) {
            "the graph refused a six channel device"
        }
        try {
            // A volume is written one entry per channel, off the count the
            // device itself reports, so this passing on a device that came back
            // as stereo would mean six entries went to a two channel node.
            eventually("the six channel device to become settable") {
                mixer.setDeviceVolume(made, 0.5f).takeIf { it }
            }
        } finally {
            mixer.removeVirtualSink(made)
        }
    }

    @Test
    fun `a device's own volume and mute go through, and restore puts them back`() {
        // The other half of a mixer, on a device rather than a row. Done on
        // whatever this graph calls the default, so the case names no device of
        // the test server's own.
        val mixer = checkNotNull(mixer)
        val device = checkNotNull(checkNotNull(backend).defaultDevice()) {
            "the graph reported no default playback device"
        }
        val before = checkNotNull(device.volume) { "the graph did not report the device's volume" }
        eventually("the device to become settable") { mixer.setDeviceVolume(device.id, 0.2f).takeIf { it } }
        // Read through the backend, which is a second connection with a
        // dispatch of its own, so this waits rather than asserting at once.
        // What a setter's answer covers is that the graph took the write and
        // told this mixer, not that every other client has heard.
        eventually("the device volume to come back") {
            checkNotNull(backend).devices().firstOrNull {
                it.id == device.id && it.volume != null && abs(it.volume!! - 0.2f) < TOLERANCE
            }
        }
        // The opposite of what the device was found at, so the read below says
        // the write landed whichever way round this graph starts.
        val flipped = !(device.muted ?: false)
        mixer.setDeviceMuted(device.id, flipped) shouldBe true
        // Read back for the same reason the volume is: a setter answering true
        // covers the graph having taken the write, and the half of this case's
        // name that says the mute goes through is that value coming back.
        eventually("the device mute to come back") {
            checkNotNull(backend).devices().firstOrNull { it.id == device.id && it.muted == flipped }
        }

        // The obligation is stronger here than on a row: a device volume left
        // low is the one a person is most likely to blame on their hardware.
        mixer.restoreAll()
        // Both in the one wait, and through the backend, which is a second
        // connection told separately. Volume goes back before mute does, so a
        // read that waited only for the volume can catch the mute in flight.
        val after = eventually("the device volume and mute to come back") {
            checkNotNull(backend).devices().firstOrNull {
                it.id == device.id && it.volume != null &&
                    abs(it.volume!! - before) < TOLERANCE && it.muted == device.muted
            }
        }
        withClue("the device was not put back where it was found") {
            (abs(checkNotNull(after.volume) - before) < TOLERANCE) shouldBe true
            after.muted shouldBe device.muted
        }
    }

    @Test
    fun `a level set on a device made here goes with the device`() {
        val name = "libsound_pw_left_low_${ProcessHandle.current().pid()}"
        listOf<Pair<String, (VolumeMixer, DeviceId) -> Unit>>(
            "removing it" to { owner, made -> owner.removeVirtualSink(made) shouldBe true },
            "a restore" to { owner, _ -> owner.restoreAll() },
            "the close" to { owner, _ -> owner.close() },
        ).forEach { (what, letGo) ->
            checkNotNull(PipeWireMixer.openOrNull("$appName owner")).use { owner ->
                val made = checkNotNull(owner.createVirtualSink(name)) { "no device of its own before $what" }
                // Past the moment the session manager gives a new device what
                // it remembers, and then past the one it takes these in.
                Thread.sleep(SETTLE_MILLIS)
                owner.setDeviceVolume(made, 0.2f) shouldBe true
                owner.setDeviceMuted(made, true) shouldBe true
                Thread.sleep(SETTLE_MILLIS)
                letGo(owner, made)
                awaitGone(made)
            }

            // Another program's, so what it comes up at is the session
            // manager's memory of the name and nothing else.
            val module = pactl("load-module", "module-null-sink", "sink_name=$name")
            try {
                eventually("the next device of the name") { deviceNamed(name) }
                Thread.sleep(SETTLE_MILLIS)
                withClue("after $what the next device of the name") {
                    GraphNode.ofDevice(name).shouldBeAt(1f, 1f)
                    deviceNamed(name)?.muted shouldBe false
                }
            } finally {
                pactl("unload-module", module)
                awaitGone(DeviceId(name))
            }
        }
    }

    @Test
    fun `a restore leaves another program's device alone where one made here had its name`() {
        val mixer = checkNotNull(mixer)
        val name = "libsound_pw_handed_on_${ProcessHandle.current().pid()}"
        val made = checkNotNull(mixer.createVirtualSink(name))
        eventually("the device to become settable") { mixer.setDeviceVolume(made, 0.2f).takeIf { it } }
        mixer.setDeviceMuted(made, true) shouldBe true
        mixer.removeVirtualSink(made) shouldBe true
        awaitGone(made)

        val module = pactl("load-module", "module-null-sink", "sink_name=$name")
        try {
            eventually("the other program's device") { deviceNamed(name) }
            Thread.sleep(SETTLE_MILLIS)
            val theirs = GraphNode.ofDevice(name)
            theirs.setTo(muted = true, 0.3f, 0.3f)
            mixer.restoreAll()
            theirs.shouldBeAt(0.3f, 0.3f)
            eventually("the device to be muted, as its owner left it") { deviceNamed(name)?.takeIf { it.muted == true } }
        } finally {
            pactl("unload-module", module)
        }
    }

    @Test
    fun `a device that was away during a restore is put back by the next one`() {
        val mixer = checkNotNull(mixer)
        val id = DeviceId("libsound_pw_away_${ProcessHandle.current().pid()}")
        fun plugIn() = pactl("load-module", "module-null-sink", "sink_name=${id.value}")

        var module = plugIn()
        try {
            eventually("the device to become settable") { mixer.setDeviceMuted(id, false).takeIf { it } }
            Thread.sleep(SETTLE_MILLIS)
            mixer.setDeviceVolume(id, 0.2f) shouldBe true
            mixer.setDeviceMuted(id, true) shouldBe true
            Thread.sleep(SETTLE_MILLIS)

            pactl("unload-module", module)
            awaitGone(id)
            eventually("the mixer to hear of it") { true.takeIf { !mixer.setDeviceMuted(id, true) } }
            mixer.restoreAll()

            module = plugIn()
            eventually("the device to come back as it was left") {
                deviceNamed(id.value)?.takeIf { it.muted == true && abs((it.volume ?: 1f) - 0.2f) < TOLERANCE }
            }
            eventually("the restore to land") {
                mixer.restoreAll()
                deviceNamed(id.value)?.takeIf { it.muted == false && abs((it.volume ?: 0f) - 1f) < TOLERANCE }
            }
        } finally {
            pactl("unload-module", module)
        }
    }

    @Test
    fun `two devices are played to as one`() {
        val mixer = checkNotNull(mixer)
        val pid = ProcessHandle.current().pid()
        // Two of this process's own, so nothing on the machine takes part but
        // what this case made.
        val first = checkNotNull(mixer.createVirtualSink("libsound_pw_leg_a_$pid"))
        val second = checkNotNull(mixer.createVirtualSink("libsound_pw_leg_b_$pid"))
        val name = "libsound_pw_both_$pid"
        try {
            val both = checkNotNull(mixer.combineSinks(name, listOf(first, second))) {
                "the graph refused a combined device"
            }
            both.value shouldBe name
            // A second connection reading the graph rather than this one
            // remembering what it asked for.
            eventually("the combined device to reach another connection") {
                checkNotNull(backend).devices().any { it.id == both }.takeIf { there -> there }
            }

            play(amplitude = LOUD)
            val row = eventually("our own row") { mixer.streams().firstOrNull { it.applicationName == appName } }
            eventually("the move to be taken") { mixer.moveTo(row.id, both).takeIf { it } }
            eventually("the stream to land on the combined device") {
                mixer.streams().firstOrNull { it.id == row.id && it.device == both }
            }

            // What makes it one device rather than two: the combined sink plays
            // into each leg through a stream of its own. Looked up here rather
            // than when the device was made, because a row read before the
            // audio is flowing is one the module may have replaced by the time
            // it is metered, and a meter aimed at a row that has gone hands
            // back a cancel and never calls its handler.
            val legs = eventually("a row on each leg") {
                val rows = mixer.streams()
                val a = rows.firstOrNull { it.device == first }
                val b = rows.firstOrNull { it.device == second }
                if (a != null && b != null) a to b else null
            }

            // And the audio reaches both, which is the claim the name makes and
            // the one routing alone does not support: a leg linked but never
            // written to looks identical from the graph's shape.
            //
            // Both meters are opened before either is waited on. Taking them in
            // turn would let a row that went away between the two reads look
            // exactly like a leg carrying nothing.
            val onFirst = CopyOnWriteArrayList<Float>()
            val onSecond = CopyOnWriteArrayList<Float>()
            val cancelFirst = mixer.meter(legs.first.id) { onFirst.add(it) }
            val cancelSecond = mixer.meter(legs.second.id) { onSecond.add(it) }
            try {
                withClue("the graph stopped listing a leg's row before it could be metered") {
                    mixer.streams().count { it.id == legs.first.id || it.id == legs.second.id } shouldBe 2
                }
                withClue("the first leg of the combined device carried no audio") {
                    eventually("a level on $first") { onFirst.firstOrNull { it > SILENCE } }
                }
                withClue("the second leg of the combined device carried no audio") {
                    eventually("a level on $second") { onSecond.firstOrNull { it > SILENCE } }
                }
            } finally {
                cancelFirst()
                cancelSecond()
            }

            // Taken back through the same call a factory device is, because a
            // caller holding an id has no reason to know which kind it has.
            mixer.removeVirtualSink(both) shouldBe true
            eventually("the combined device to go") {
                checkNotNull(backend).devices().none { it.id == both }.takeIf { gone -> gone }
            }
        } finally {
            mixer.removeVirtualSink(first)
            mixer.removeVirtualSink(second)
        }
    }

    @Test
    fun `a combined device is refused where one of the devices it names is not there`() {
        val mixer = checkNotNull(mixer)
        val pid = ProcessHandle.current().pid()
        val there = checkNotNull(mixer.createVirtualSink("libsound_pw_half_a_$pid"))
        val name = "libsound_pw_half_$pid"
        mixer.combineSinks(name, listOf(there, DeviceId("libsound_pw_absent_$pid"))) shouldBe null
        withClue("the graph has a device that was refused") {
            (name in pactl("list", "sinks", "short")) shouldBe false
        }
    }

    @Test
    fun `a name that would change the rule it travels in is refused`() {
        // The device names go inside a rule that selects them, so one carrying
        // a quote would be read as more rule than was meant. Refused rather
        // than escaped: the set of names a device may have is not this
        // library's to widen.
        val mixer = checkNotNull(mixer)
        val fine = DeviceId("libsound_pw_target")
        mixer.combineSinks("has a quote\"", listOf(fine)) shouldBe null
        mixer.combineSinks("libsound_pw_ok", listOf(DeviceId("} ] evil"))) shouldBe null
        // And an empty set of devices, which is a combined sink of nothing.
        mixer.combineSinks("libsound_pw_ok", emptyList()) shouldBe null
    }

    @Test
    fun `a device this process made goes when the mixer closes`() {
        // The other half of the obligation the interface states. restoreAll is
        // the half a consumer calls and is tested below. This is the half that
        // runs when a consumer calls nothing at all.
        val mixer = checkNotNull(mixer)
        val name = "libsound_pw_closing_${ProcessHandle.current().pid()}"
        checkNotNull(mixer.createVirtualSink(name))
        eventually("the device to appear") {
            checkNotNull(backend).devices().any { it.id.value == name }.takeIf { there -> there }
        }
        mixer.close()
        eventually("the device to go with the mixer") {
            checkNotNull(backend).devices().none { it.id.value == name }.takeIf { gone -> gone }
        }
    }

    @Test
    fun `a device this process made and forgot is taken back by restore`() {
        val mixer = checkNotNull(mixer)
        val name = "libsound_pw_orphan_${ProcessHandle.current().pid()}"
        checkNotNull(mixer.createVirtualSink(name))
        // The obligation this call is documented under. A device left behind is
        // one somebody finds in their settings and cannot account for.
        mixer.restoreAll()
        eventually("the forgotten device to be taken back") {
            checkNotNull(backend).devices().none { it.id.value == name }.takeIf { it }
        }
    }

    @Test
    fun `an id naming nothing is refused rather than answered for`() {
        val mixer = checkNotNull(mixer)
        // An id this mixer can parse that no node answers to, and one it
        // cannot parse at all. Both are refused before anything goes out, which
        // is a different mechanism from a write the graph turns down: there is
        // nothing here to ask about.
        mixer.setVolume(StreamId("sink-input:999999999"), 0.5f) shouldBe false
        mixer.setMuted(StreamId("sink-input:999999999"), true) shouldBe false
        // And one that is not this mixer's shape at all.
        mixer.setVolume(StreamId("not-a-handle"), 0.5f) shouldBe false
    }

    // -- the machinery --------------------------------------------------------

    /** Read off the backend's connection, which has no part in what the mixer remembers. */
    private fun deviceNamed(name: String): AudioDevice? =
        checkNotNull(backend).devices().firstOrNull { it.id.value == name }

    private fun awaitGone(device: DeviceId) {
        eventually("$device to go") { true.takeIf { deviceNamed(device.value) == null } }
    }

    private fun play(amplitude: Double = 0.0) {
        val sink = checkNotNull(backend)
            .createSink(SinkConfig(applicationName = appName, mediaName = trackName))
        val running = AtomicBoolean(true)
        val thread = Thread(
            {
                runCatching {
                    sink.open(AudioFormat(48_000, 2))
                    val pcm = tone(checkNotNull(sink.format), amplitude)
                    while (running.get()) sink.write(pcm, 0, pcm.size)
                }
            },
            "libsound-mixer-suite",
        )
        thread.isDaemon = true
        thread.start()
        player = Player(running, thread) { runCatching { sink.close() } }
    }

    private class Player(
        private val running: AtomicBoolean,
        private val thread: Thread,
        private val shut: () -> Unit,
    ) {
        fun stop() {
            running.set(false)
            shut()
            thread.join(JOIN_MILLIS)
            // Waited out rather than assumed. A writer still in its loop when
            // the next case starts is a stream this suite has stopped
            // accounting for, playing into the graph that case is measuring.
            check(!thread.isAlive) { "a player thread outlived the case that started it" }
        }
    }

    /** A tenth of a second of tone, or of silence where the case does not need one. */
    private fun tone(format: AudioFormat, amplitude: Double): ByteArray {
        val frames = format.sampleRate / 10
        val pcm = ByteArray(frames * format.bytesPerFrame)
        if (amplitude <= 0.0) return pcm
        for (frame in 0 until frames) {
            val value = (sin(2.0 * PI * 440.0 * frame / format.sampleRate) * amplitude * Short.MAX_VALUE).toInt()
            val at = frame * format.bytesPerFrame
            repeat(format.channels) { channel ->
                pcm[at + channel * 2] = (value and 0xFF).toByte()
                pcm[at + channel * 2 + 1] = ((value shr 8) and 0xFF).toByte()
            }
        }
        return pcm
    }

    /**
     * How many meter readers are running.
     *
     * The observable half of a meter that was not taken down. Its stream goes
     * when the loop it was created on is destroyed, whether or not anything
     * closed it, so the graph cannot tell a released meter from an abandoned
     * one. The thread can: it is parked in a read that nothing will answer.
     */
    private fun meterThreads(): Int =
        Thread.getAllStackTraces().keys.count { it.name == "libsound-pipewire-meter" && it.isAlive }

    /**
     * What a device plays, taken off its monitor by `parec`, which is not this
     * library.
     */
    private class Ear(private val device: DeviceId, name: String) : AutoCloseable {

        /** The loudest of the last tenth of a second, linear, or null until there has been one. */
        @Volatile
        private var level: Double? = null

        private val recorder = ProcessBuilder(
            "parec", "--client-name=$name", "--device=${device.value}.monitor",
            "--format=s16le", "--rate=48000", "--channels=2", "--latency-msec=20",
        ).redirectError(ProcessBuilder.Redirect.DISCARD).start()

        private val listening = Thread({ runCatching { listen() } }, "libsound-mixer-ear").apply {
            isDaemon = true
            start()
        }

        fun shouldHear(expected: Double) {
            val deadline = System.nanoTime() + APPEAR_TIMEOUT_NANOS
            while (System.nanoTime() < deadline) {
                if (level?.let { abs(it - expected) < 0.03 } == true) return
                Thread.sleep(50)
            }
            // The server starts a recording once it is linked, so nothing at
            // all is a different failure from a wrong level.
            val heard = level ?: throw AssertionError("nothing links the recorder to $device, it was handed no audio")
            throw AssertionError("$device is heard at $heard and not at $expected")
        }

        private fun listen() {
            while (true) {
                val tenth = recorder.inputStream.readNBytes(TENTH_BYTES)
                if (tenth.size < TENTH_BYTES) return
                level = (tenth.indices step 2).maxOf { at ->
                    abs(((tenth[at + 1].toInt() shl 8) or (tenth[at].toInt() and 0xFF)).toShort().toInt())
                } / 32_768.0
            }
        }

        override fun close() {
            recorder.destroyForcibly().waitFor()
            listening.join(JOIN_MILLIS)
        }
    }

    /** The desktop's own client, for a device or an answer that is not this library's. */
    private fun pactl(vararg words: String): String {
        val process = ProcessBuilder(listOf("pactl") + words).redirectErrorStream(true).start()
        return process.inputStream.bufferedReader().use { it.readText() }.trim()
            .also { process.waitFor(5, TimeUnit.SECONDS) }
    }

    private fun <T : Any> eventually(what: String, produce: () -> T?): T {
        val deadline = System.nanoTime() + APPEAR_TIMEOUT_NANOS
        while (System.nanoTime() < deadline) {
            produce()?.let { return it }
            Thread.sleep(50)
        }
        throw AssertionError("never appeared: $what")
    }

    private companion object {
        /** Well inside a step of either scale, and well outside the rounding on one. */
        const val TOLERANCE = 0.01f

        const val APPEAR_TIMEOUT_NANOS = 15_000_000_000L

        /** Loud enough that a level reaching the meter cannot be mistaken for noise. */
        const val LOUD = 0.5

        /** Above anything a null sink's own path carries, which is nothing. */
        const val SILENCE = 0.05f

        /** Long enough for a restore to have reached a second connection if it were coming. */
        const val SETTLE_MILLIS = 500L

        /** Long enough for a blocking write to come back once its sink is closed. */
        const val JOIN_MILLIS = 5_000L

        /** A tenth of a second of 16-bit stereo at 48 kHz. */
        const val TENTH_BYTES = 19_200
    }
}
