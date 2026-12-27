package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.AudioException
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.AudioSource
import dev.hivens.libsound.Capability
import dev.hivens.libsound.ChannelLayout
import dev.hivens.libsound.ChannelPosition
import dev.hivens.libsound.MediaRole
import dev.hivens.libsound.PcmEncoding
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.SourceConfig
import dev.hivens.libsound.StreamDirection
import dev.hivens.libsound.audio.pipewire.PipeWireBackend
import dev.hivens.libsound.audio.pipewire.PipeWireRegistry
import dev.hivens.libsound.audio.pipewire.PipeWireSink
import dev.hivens.libsound.audio.pipewire.SpaAbi
import dev.hivens.libsound.audio.pulse.PulseAbi
import dev.hivens.libsound.audio.pulse.PulseBackend
import dev.hivens.libsound.testing.AudioSinkContract
import dev.hivens.libsound.testing.AudioSourceContract
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.abs

private const val APP_NAME = "libsound pipewire suite"

/** One step of the pulse protocol's own volume scale is far finer than this. */
private const val VOLUME_TOLERANCE = 0.01f

/** How long a parked write has to come back once something has ended it. */
private const val PARKED_SECONDS = 10L

private object PipeWireFixture {
    var backend: AudioBackend? = null

    fun connect() {
        backend = PipeWireBackend.connectOrNull(APP_NAME)
    }

    fun disconnect() {
        backend?.let { runCatching { it.close() } }
        backend = null
    }

    fun gate() {
        AudioTestGate.require("pipewire", backend != null, "no PipeWire graph reachable")
    }

    fun config(): SinkConfig = SinkConfig(
        applicationName = APP_NAME,
        applicationId = "dev.hivens.libsound.test",
        iconName = "audio-x-generic",
        mediaRole = MediaRole.MUSIC,
    )
}

/**
 * The contract, against the graph rather than against the shim in front of it.
 *
 * The same suite every other backend passes, which is the point of having one:
 * a second path to the same speakers either obeys the rules a consumer's clock
 * rides on or it is not a second path, it is a second set of bugs.
 *
 * Runs where libpipewire is loadable and a graph answers. A machine on real
 * PulseAudio skips it, which is a legitimate answer rather than a gap, and
 * `LIBSOUND_REQUIRE=pipewire` turns the skip into a failure on a row that was
 * meant to have one.
 */
class PipeWireSinkContractTest : AudioSinkContract() {

    companion object {
        @JvmStatic
        @BeforeAll
        fun connect() = PipeWireFixture.connect()

        @JvmStatic
        @AfterAll
        fun disconnect() = PipeWireFixture.disconnect()
    }

    @BeforeEach
    fun gate() = PipeWireFixture.gate()

    override fun newSink(): AudioSink = checkNotNull(PipeWireFixture.backend).createSink(PipeWireFixture.config())
}

/**
 * The capture contract, against the graph.
 *
 * Named separately in `LIBSOUND_REQUIRE` for the reason the JavaSound capture
 * suite is: it records whatever the graph calls the default input, which on a
 * developer's machine is a microphone in a room. On the isolated server and on
 * CI that is a null sink's monitor and there is nothing to overhear.
 */
class PipeWireSourceContractTest : AudioSourceContract() {

    companion object {
        @JvmStatic
        @BeforeAll
        fun connect() = PipeWireFixture.connect()

        @JvmStatic
        @AfterAll
        fun disconnect() = PipeWireFixture.disconnect()
    }

    @BeforeEach
    fun gate() {
        PipeWireFixture.gate()
        // Named rather than run by default. The gate's own mechanism, so the
        // parsing of LIBSOUND_REQUIRE lives in one place.
        Assumptions.assumeTrue(
            AudioTestGate.isRequired("pipewire-capture"),
            "capture records the graph's default input; name pipewire-capture to run it",
        )
    }

    override fun newSource(): AudioSource = checkNotNull(PipeWireFixture.backend).createSource(
        SourceConfig(
            applicationName = APP_NAME,
            applicationId = "dev.hivens.libsound.test",
            mediaRole = MediaRole.MUSIC,
        ),
    )

    @Test
    fun `a volume set before the open is the one the stream records at, on a reopen as well`() {
        val name = "$APP_NAME capture volume ${ProcessHandle.current().pid()}"
        val shape = AudioFormat(48_000, 2)
        val taken = ByteArray(4_800 * shape.bytesPerFrame)
        checkNotNull(PipeWireFixture.backend).createSource(SourceConfig(applicationName = name)).use { source ->
            source.setVolume(0.2f)
            try {
                source.open(shape)
                repeat(3) { source.read(taken, 0, taken.size) }
                GraphVolume.shouldBe(name, 0.2f)

                GraphVolume.set(name, 0.6f)
                source.open(shape)
                repeat(3) { source.read(taken, 0, taken.size) }
                GraphVolume.shouldBe(name, 0.2f)
            } finally {
                GraphNode.leaveAtFull(name)
            }
        }
    }

    @Test
    fun `what was recorded before the server ended the stream is read out first`() {
        val name = "$APP_NAME capture ended ${ProcessHandle.current().pid()}"
        val shape = AudioFormat(48_000, 2)
        checkNotNull(PipeWireFixture.backend).createSource(SourceConfig(applicationName = name)).use { source ->
            source.open(shape)
            // Nobody reads until the end, so what is buffered then is a full
            // ring, and frames that no longer fit are what says so.
            until("the ring to fill") { source.overrunFrames() > 0L }
            GraphVolume.endStream(name)
            until("the stream to stand still") {
                val before = source.framePosition()
                Thread.sleep(200)
                source.framePosition() == before
            }

            val kept = source.framePosition() - source.overrunFrames()
            val frame = ByteArray(shape.bytesPerFrame)
            var read = 0L
            val failure = runCatching {
                while (true) {
                    source.read(frame, 0, frame.size)
                    read++
                }
            }.exceptionOrNull()
            withClue("$read of the $kept frames that were kept came out, and then $failure") {
                read shouldBe kept
                (failure is AudioException) shouldBe true
                ("the server ended the stream" in failure?.message.orEmpty()) shouldBe true
            }
        }
    }

    @Test
    fun `a source closed while it opens says so and leaves no stream behind, on a reopen as well`() {
        val name = "$APP_NAME capture raced ${System.nanoTime()}"
        val shape = AudioFormat(48_000, 2)
        val raced = mutableListOf<AudioSource>()
        fun source() = checkNotNull(PipeWireFixture.backend).createSource(SourceConfig(applicationName = name))
            .also { raced.add(it) }

        val first = closeWhileOpening(::source) { it.open(shape) }
        val again = closeWhileOpening({ source().also { it.open(shape) } }) { it.open(shape) }
        shouldAllSay("source is closed", first + again)
        withClue("a closed source still says it is open") { raced.count { it.isOpen || it.format != null } shouldBe 0 }
        until("every stream to be off the graph") { !GraphVolume.knows(name) }
    }

    private fun until(what: String, reached: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!reached()) {
            check(System.nanoTime() < deadline) { "never happened: $what" }
            Thread.sleep(50)
        }
    }
}

/** Every one of the raced opens that did not get through, by the one thing it may have thrown. */
private fun shouldAllSay(expected: String, outcomes: List<Throwable?>) {
    val others = outcomes.filterNotNull().filterNot { it is AudioException && it.message == expected }
    withClue("${others.size} of ${outcomes.size} opens came back with something else, the first with ${others.firstOrNull()}") {
        others.size shouldBe 0
    }
}

/**
 * What the native path can say that the compatibility layer cannot.
 *
 * Every case here is a refusal the libpulse backend makes and this one does
 * not, which is the whole argument of section 13 stated as assertions rather
 * than as a table in a document.
 */
class PipeWireBackendTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun connect() = PipeWireFixture.connect()

        @JvmStatic
        @AfterAll
        fun disconnect() = PipeWireFixture.disconnect()
    }

    @BeforeEach
    fun gate() = PipeWireFixture.gate()

    @Test
    fun `the graph's own account of a cycle reaches this library`() {
        // The second half of what a sink reports as underruns. The first is
        // counted inside the process callback and misses a callback that never
        // ran, which is the gap a short profile actually produces. Only the
        // graph sees that one, and it publishes it through the profiler object
        // the daemon loads in its shipped configuration.
        //
        // What this proves is the path: the profiler global found and bound,
        // the object it sends decoded, the block for this suite's own node
        // picked out of the several in it. What it does not prove is that the
        // number ever rises, which needs a graph under load rather than a
        // suite. Which fields of the block carry the id and the count is
        // asserted against the builder's own bytes in SpaPodTest.
        val watcher = checkNotNull(PipeWireRegistry.openOrNull("$APP_NAME watcher", wantsCycles = true)) {
            "no PipeWire graph reachable"
        }
        watcher.use { graph ->
            withClue("this graph's daemon does not load the profiler module") {
                graph.hasProfiler() shouldBe true
            }
            checkNotNull(PipeWireFixture.backend).createSink(PipeWireFixture.config()).use { sink ->
                sink.open(AudioFormat(48_000, 2))
                val frame = ByteArray(4_800 * 4)
                repeat(5) { sink.write(frame, 0, frame.size) }
                // The wait is the assertion. Null is what a wrong node id, an
                // unbound profiler or a misread block would leave here for
                // good, so an answer arriving at all is the path working. Zero
                // is the graph saying it counted nothing, which is the healthy
                // answer and the one to expect on an idle suite.
                val counted = eventually("the graph to speak for this suite's own node") {
                    graph.missedCycles(APP_NAME)
                }
                // And a name no node carries stays null, which is what tells a
                // block that was found apart from a lookup answering for
                // anything it is handed.
                withClue("a node this graph does not have was counted anyway") {
                    graph.missedCycles("$APP_NAME absent") shouldBe null
                }
                // And the sink's own number includes it, which is the half a
                // consumer actually reads.
                (sink.underrunCount() >= counted) shouldBe true
            }
        }
    }

    private fun <T : Any> eventually(what: String, produce: () -> T?): T {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            produce()?.let { return it }
            Thread.sleep(50)
        }
        throw AssertionError("never appeared: $what")
    }

    @Test
    fun `a 64-bit float opens, which the pulse protocol has no name for`() {
        // pa_sample_format_t has no 64-bit float at all, so the libpulse
        // backend refuses this and reports the refusal as the server's. The
        // graph has SPA_AUDIO_FORMAT_F64_LE and always did.
        val shape = AudioFormat(48_000, 2, PcmEncoding.F64LE)
        checkNotNull(PipeWireFixture.backend).createSink(PipeWireFixture.config()).use { sink ->
            sink.accepts(shape) shouldBe true
            sink.open(shape)
            val frame = ByteArray(480 * shape.bytesPerFrame)
            sink.write(frame, 0, frame.size)
        }
    }

    @Test
    fun `every encoding opens here`() {
        PcmEncoding.entries.forEach { encoding ->
            val shape = AudioFormat(48_000, 2, encoding)
            checkNotNull(PipeWireFixture.backend).createSink(PipeWireFixture.config()).use { sink ->
                withClue(encoding.name) { sink.accepts(shape) shouldBe true }
                sink.open(shape)
                val frame = ByteArray(480 * shape.bytesPerFrame)
                sink.write(frame, 0, frame.size)
            }
        }
    }

    @Test
    fun `every standard layout opens here, including the four the shim refuses`() {
        // The eight positions the compatibility layer costs are the wide pair,
        // the second low frequency channel, the top side pair and the bottom
        // row, and four standard layouts need one of them: 9.1.6, 7.2.3,
        // hexadecagonal and 22.2. The libpulse backend refuses all four and
        // says the server has no position for the channel, which a consumer
        // reads as the machine being unable to play the file.
        //
        // Every one of the forty opens here, which is the difference stated as
        // an assertion rather than as a table in a document.
        val refusedByTheShim = listOf("9.1.6", "7.2.3", "hexadecagonal", "22.2")
        ChannelLayout.STANDARD.forEach { (name, layout) ->
            val shape = AudioFormat(48_000, layout.channels, PcmEncoding.S16LE, layout)
            checkNotNull(PipeWireFixture.backend).createSink(PipeWireFixture.config()).use { sink ->
                withClue(name) { sink.accepts(shape) shouldBe true }
                sink.open(shape)
                val frame = ByteArray(240 * shape.bytesPerFrame)
                sink.write(frame, 0, frame.size)
            }
        }
        // And the four named above are genuinely the ones that need the eight,
        // rather than four names that happen to be in the list.
        refusedByTheShim.forEach { name ->
            val layout = ChannelLayout.STANDARD.getValue(name)
            withClue(name) { (PulseAbi.unplaceable(layout) != null) shouldBe true }
        }
    }

    @Test
    fun `wider is not unlimited, and the refusal is still there`() {
        // Ten of the thirty-six positions have no equivalent anywhere: the
        // downmix pair, surround direct, side surround, top surround and
        // binaural. A layout naming one of them at more than two channels is
        // refused rather than placed as a neighbour.
        //
        // No standard layout reaches that today. The two that name an
        // unplaceable position, binaural and downmix, are pairs, and below
        // three channels every platform agrees so there is nothing to place.
        // The guard is asserted at the table because that is where it can be:
        // ChannelLayout hands out the standard set and bare counts, so there is
        // no public way to build the case that would reach open.
        listOf(
            ChannelPosition.BIL,
            ChannelPosition.DL,
            ChannelPosition.SDL,
            ChannelPosition.SSL,
            ChannelPosition.TTL,
        ).forEach { position ->
            withClue(position.name) { SpaAbi.channelOf(position) shouldBe null }
        }
        // A pair of them still opens, because a pair needs no placing.
        val binaural = ChannelLayout.STANDARD.getValue("binaural")
        val shape = AudioFormat(48_000, 2, PcmEncoding.S16LE, binaural)
        checkNotNull(PipeWireFixture.backend).createSink(PipeWireFixture.config()).use { sink ->
            sink.accepts(shape) shouldBe true
        }
    }

    @Test
    fun `the backend says what it is and what it is not`() {
        val backend = checkNotNull(PipeWireFixture.backend)
        backend.name shouldBe "pipewire"
        // What it has over the shim, plus what the registry brought.
        backend.capabilities.allOf(
            Capability.CHANNEL_PLACEMENT,
            Capability.TOTAL_LATENCY,
            Capability.LOW_LATENCY,
            Capability.CAPTURE,
            Capability.STREAM_VOLUME,
            Capability.DEVICE_ENUMERATION,
            Capability.DEVICE_SELECTION,
            Capability.DEVICE_EVENTS,
        ) shouldBe true
    }

    @Test
    fun `the device list arrives without anybody asking for it`() {
        // The shape that differs from every other backend here. A registry
        // global carries the object's whole property dict, so the list is what
        // has been heard rather than a round trip: by the time a consumer asks,
        // the answer is already in hand.
        //
        // Any graph that can play at all has a sink on it, which is what makes
        // this assertable rather than a count that depends on the machine.
        val backend = checkNotNull(PipeWireFixture.backend)
        val sinks = backend.devices()
        withClue("the graph reported no audio sink at all") { sinks.isNotEmpty() shouldBe true }
        sinks.all { it.id.value.isNotBlank() && it.name.isNotBlank() } shouldBe true
        sinks.all { it.direction == StreamDirection.PLAYBACK } shouldBe true
        backend.captureDevices().all { it.direction == StreamDirection.CAPTURE } shouldBe true
    }

    @Test
    fun `a device row carries the device's own volume, on the same scale as the shim`() {
        // The one thing on a device row that is not on the global's property
        // dict. It is a parameter of the node, so it costs a bind and a
        // subscription, and it is the last of the device fields the libpulse
        // backend reported and this one could not.
        //
        // The scale is asserted rather than assumed, and against the other
        // backend rather than against a constant. Both report linear amplitude:
        // half through the pulse protocol is a quarter of the way up a slider
        // and reads here as an eighth, because the protocol's own scale is the
        // cube root. A backend that reported the slider position instead would
        // pass every test that only checked the range.
        val backend = checkNotNull(PipeWireFixture.backend)
        (Capability.DEVICE_VOLUME in backend.capabilities) shouldBe true
        val devices = backend.devices()
        withClue("no device row carried a volume") {
            devices.any { it.volume != null } shouldBe true
        }
        devices.forEach { device ->
            withClue(device.name) {
                device.volume?.let { (it in 0f..1f) shouldBe true }
                device.muted shouldNotBe null
            }
        }
    }

    @Test
    fun `the two backends report the same device at the same volume`() {
        // The scale, checked against the other path to the same graph rather
        // than against a number written down here.
        //
        // Neither reports what a slider shows. The pulse protocol's own scale
        // is the cube root of amplitude, and pa_sw_volume_to_linear undoes it,
        // so a sink at half on a slider is 0.125 on both sides. A backend that
        // passed the graph's float through where the other cubed it, or the
        // reverse, would still be inside nought to one and would still look
        // right in a settings screen, and this is the only place the two can
        // disagree loudly.
        val native = checkNotNull(PipeWireFixture.backend)
        val shim = PulseBackend.connectOrNull("$APP_NAME shim") ?: return
        try {
            val theirs = shim.devices().associate { it.id to it.volume }
            val shared = native.devices().filter { it.id in theirs && it.volume != null }
            withClue("the two backends named no device in common") { shared.isNotEmpty() shouldBe true }
            shared.forEach { device ->
                val other = theirs.getValue(device.id)
                withClue("${device.id}: native ${device.volume} against shim $other") {
                    (abs(checkNotNull(device.volume) - checkNotNull(other)) < VOLUME_TOLERANCE) shouldBe true
                }
            }
        } finally {
            shim.close()
        }
    }

    @Test
    fun `a connection that has just returned already knows the graph`() {
        // The connect-time contract, on a backend of its own: every other case
        // here runs long after the fixture connected, so it would hold whether
        // anything waited for the graph or not.
        //
        // A registry global is an event rather than a reply, so no call's
        // returning means the list is complete. What connect waits out instead
        // is two syncs, which the graph answers after everything it had already
        // queued: one for the globals and one for what binding the metadata
        // object among them asked for.
        //
        // A guard rather than a proof, and worth saying so. On a machine where
        // the graph answers faster than the harness gets to the assertion this
        // passes with no waiting at all, which was measured, so what it catches
        // is a connection that enumerates nothing rather than one that
        // enumerates late.
        val fresh = checkNotNull(PipeWireBackend.connectOrNull("$APP_NAME fresh"))
        try {
            withClue("connect returned before the graph had been enumerated") {
                fresh.devices().isNotEmpty() shouldBe true
            }
            withClue("connect returned before the default was known") {
                fresh.defaultDevice() shouldNotBe null
            }
        } finally {
            fresh.close()
        }
    }

    @Test
    fun `a device names something a stream can actually be pointed at`() {
        // The list is only worth having if its ids work, and here an id is a
        // node.name that goes across as target.object. A device menu whose rows
        // cannot be selected is a menu with dead rows.
        val backend = checkNotNull(PipeWireFixture.backend)
        val device = backend.devices().firstOrNull() ?: return
        backend.createSink(PipeWireFixture.config().copy(device = device.id)).use { sink ->
            sink.open(AudioFormat(48_000, 2))
            sink.isOpen shouldBe true
            val frame = ByteArray(480 * sink.format!!.bytesPerFrame)
            sink.write(frame, 0, frame.size)
        }
    }

    @Test
    fun `which device is default is read rather than guessed`() {
        // Not a property of the graph. The session manager writes it into a
        // metadata object, so the answer comes from binding that object and
        // listening to it, which is the one proxy this backend holds.
        //
        // Asserted against the list rather than against a name, because the
        // name is the machine's: what has to be true is that the default is one
        // of the devices offered, that it is marked as the default there, and
        // that exactly one row is.
        val backend = checkNotNull(PipeWireFixture.backend)
        val default = backend.defaultDevice()
        withClue("the graph named no default sink") { default shouldNotBe null }
        val devices = backend.devices()
        devices.count { it.isDefault } shouldBe 1
        devices.first().isDefault shouldBe true
        devices.map { it.id } shouldContain checkNotNull(default).id
        // The capture side goes through the same object and is allowed to be
        // unknown: a graph whose only input is a sink's monitor has a default
        // naming a node that is not in the capture list, because a monitor is
        // not a node of its own here.
        backend.defaultCaptureDevice()?.let { input ->
            backend.captureDevices().map { it.id } shouldContain input.id
            input.isDefault shouldBe true
        }
    }

    @Test
    fun `a volume set on the stream is the stream's, at the system level`() {
        // A control on the node rather than arithmetic on the samples, which is
        // the whole of what STREAM_VOLUME distinguishes: the desktop's mixer
        // shows this one and follows it.
        checkNotNull(PipeWireFixture.backend).createSink(PipeWireFixture.config()).use { sink ->
            try {
                sink.open(AudioFormat(48_000, 2))
                (Capability.STREAM_VOLUME in sink.capabilities) shouldBe true
                sink.setVolume(0.4f)
                sink.volume() shouldBe 0.4f
                // Clamped rather than refused, which the contract suite asserts
                // for every backend and is restated here because this one applies
                // it natively rather than remembering it.
                sink.setVolume(4f)
                sink.volume() shouldBe 1f
            } finally {
                GraphNode.leaveAtFull(APP_NAME)
            }
        }
    }

    @Test
    fun `a volume set before the open is the one the stream plays at, on a reopen as well`() {
        val name = "$APP_NAME volume ${ProcessHandle.current().pid()}"
        val shape = AudioFormat(48_000, 2)
        val silence = ByteArray(4_800 * shape.bytesPerFrame)
        checkNotNull(PipeWireFixture.backend).createSink(SinkConfig(applicationName = name)).use { sink ->
            sink.setVolume(0.2f)
            try {
                sink.open(shape)
                repeat(5) { sink.write(silence, 0, silence.size) }
                GraphVolume.shouldBe(name, 0.2f)

                // What the session manager remembers for the application from
                // here on, and hands to the next stream that carries its name.
                GraphVolume.set(name, 0.6f)
                sink.open(shape)
                repeat(5) { sink.write(silence, 0, silence.size) }
                GraphVolume.shouldBe(name, 0.2f)
            } finally {
                GraphNode.leaveAtFull(name)
            }
        }
    }

    @Test
    fun `a volume set from outside stays, over a pause as well`() {
        val name = "$APP_NAME outside ${ProcessHandle.current().pid()}"
        val shape = AudioFormat(48_000, 2)
        val silence = ByteArray(4_800 * shape.bytesPerFrame)
        checkNotNull(PipeWireFixture.backend).createSink(SinkConfig(applicationName = name)).use { sink ->
            sink.setVolume(0.2f)
            try {
                sink.open(shape)
                repeat(5) { sink.write(silence, 0, silence.size) }
                GraphVolume.set(name, 0.6f)
                sink.stop()
                sink.start()
                repeat(5) { sink.write(silence, 0, silence.size) }
                GraphVolume.shouldBe(name, 0.6f)
            } finally {
                GraphNode.leaveAtFull(name)
            }
        }
    }

    @Test
    fun `a write on a stream the server has ended fails, and a reopen plays again`() {
        val name = "$APP_NAME ended ${ProcessHandle.current().pid()}"
        val shape = AudioFormat(48_000, 2)
        val silence = ByteArray(4_800 * shape.bytesPerFrame)
        checkNotNull(PipeWireFixture.backend).createSink(SinkConfig(applicationName = name)).use { sink ->
            sink.open(shape)
            sink.write(silence, 0, silence.size)
            sink.stop()
            val parked = parkedWrite(sink, shape)
            GraphVolume.endStream(name)
            val ended = parked.get(PARKED_SECONDS, TimeUnit.SECONDS)
            withClue("a write parked when the server ended the stream came back with $ended") {
                (ended is AudioException) shouldBe true
            }
            withClue("a write after the server ended the stream was taken") {
                val later = runCatching { sink.write(silence, 0, silence.size) }.exceptionOrNull()
                (later is AudioException) shouldBe true
            }

            // Neither the reopen's own disconnect nor the close is the server's
            // doing, so the new stream plays and the close says it was a close.
            sink.open(shape)
            sink.write(silence, 0, silence.size)
            eventually("the reopened stream to play") { true.takeIf { sink.framePosition() > 0L } }
            sink.stop()
            val again = parkedWrite(sink, shape)
            sink.close()
            again.get(PARKED_SECONDS, TimeUnit.SECONDS)?.message shouldNotBe ended?.message
        }
    }

    @Test
    fun `a consumer that asks for room before it writes hears that the server has ended the stream`() {
        val name = "$APP_NAME polled ${ProcessHandle.current().pid()}"
        val shape = AudioFormat(48_000, 2)
        val block = ByteArray(480 * shape.bytesPerFrame)
        checkNotNull(PipeWireFixture.backend).createSink(SinkConfig(applicationName = name)).use { sink ->
            // Never more than there is room for, and only once there is room
            // for the whole block, so no write of this one ever waits.
            fun feed() {
                if (sink.writableFrames() * shape.bytesPerFrame >= block.size) sink.write(block, 0, block.size)
            }
            sink.open(shape)
            sink.stop()
            while (sink.writableFrames() >= 480) feed()

            GraphVolume.endStream(name)
            val failure = eventually("a write that says the stream has ended") {
                runCatching { feed() }.exceptionOrNull()
            }
            withClue("the write came back with $failure") { (failure is AudioException) shouldBe true }
            sink.close()
            sink.writableFrames() shouldBe 0L
        }
    }

    @Test
    fun `a stream the server has ended counts for no node`() {
        val name = "$APP_NAME recycled ${ProcessHandle.current().pid()}"
        val sink = checkNotNull(PipeWireFixture.backend).createSink(SinkConfig(applicationName = name)) as PipeWireSink
        sink.use {
            sink.open(AudioFormat(48_000, 2))
            eventually("the stream to have a node") { sink.nodeId.takeIf { it != SpaAbi.ID_ANY } }
            GraphVolume.endStream(name)
            // The graph hands the id to the next node, whose missed cycles
            // would be reported as this stream's.
            eventually("the node to be forgotten") { true.takeIf { sink.nodeId == SpaAbi.ID_ANY } }
        }
    }

    @Test
    fun `an open whose stream the server ends fails with the server's reason, in both directions`() {
        val backend = checkNotNull(PipeWireFixture.backend)
        val shape = AudioFormat(48_000, 2)
        GraphRelay.hangingUp().use { relay ->
            val playing = relay.through {
                backend.createSink(SinkConfig(applicationName = APP_NAME)).use { sink ->
                    runCatching { sink.open(shape) }.exceptionOrNull()
                }
            }
            // Records nothing: the connection never reaches a server.
            val recording = relay.through {
                backend.createSource(SourceConfig(applicationName = APP_NAME)).use { source ->
                    runCatching { source.open(shape) }.exceptionOrNull()
                }
            }
            listOf(playing, recording).forEach { failure ->
                withClue("the open came back with $failure") {
                    (failure is AudioException) shouldBe true
                    ("the server ended the stream" in failure?.message.orEmpty()) shouldBe true
                }
            }
        }
    }

    @Test
    fun `a sink closed while it opens says so and leaves no stream behind, on a reopen as well`() {
        val name = "$APP_NAME raced ${System.nanoTime()}"
        val shape = AudioFormat(48_000, 2)
        val raced = mutableListOf<AudioSink>()
        fun sink() = checkNotNull(PipeWireFixture.backend).createSink(SinkConfig(applicationName = name))
            .also { raced.add(it) }

        val first = closeWhileOpening(::sink) { it.open(shape) }
        // A reopen has its callbacks already, so on a sink that has been closed
        // meanwhile it gets further than a first open does.
        val again = closeWhileOpening({ sink().also { it.open(shape) } }) { it.open(shape) }
        shouldAllSay("sink is closed", first + again)
        withClue("a closed sink still says it is open") { raced.count { it.isOpen || it.format != null } shouldBe 0 }
        eventually("every stream to be off the graph") { true.takeIf { !GraphVolume.knows(name) } }
    }

    /** A write that parks, since nothing drains a stopped sink, and what it comes back with. */
    private fun parkedWrite(sink: AudioSink, shape: AudioFormat): CompletableFuture<Throwable?> {
        val second = ByteArray(shape.sampleRate * shape.bytesPerFrame)
        val outcome = CompletableFuture<Throwable?>()
        thread(name = "libsound-parked-write", isDaemon = true) {
            outcome.complete(runCatching { sink.write(second, 0, second.size) }.exceptionOrNull())
        }
        eventually("a write that filled the ring") { true.takeIf { sink.writableFrames() == 0L } }
        return outcome
    }
}

/**
 * The volume the graph has for a stream, by the application's name.
 *
 * Read with the graph's own tools and not off the sink or the source, which
 * answer with what they were told whatever the stream plays at.
 */
private object GraphVolume {

    /** Takes the stream off the graph from outside, which is what a server ending one looks like. */
    fun endStream(application: String) {
        command("pw-cli", "destroy", idOf(application))
    }

    /** Whether anything on the graph is the application's, a stream or only the connection of one. */
    fun knows(application: String): Boolean = "\"application.name\": \"$application\"" in command("pw-dump")

    fun shouldBe(application: String, expected: Float) {
        val volume = checkNotNull(Regex("\"volume\": ([0-9.]+)").find(nodeOf(application))) { "a node with no volume" }
            .groupValues[1].toFloat()
        withClue("$application is at $volume and was asked for $expected") {
            (abs(volume - expected) < VOLUME_TOLERANCE) shouldBe true
        }
    }

    fun set(application: String, volume: Float) {
        command("pw-cli", "set-param", idOf(application), "Props", "{ volume: $volume }")
        shouldBe(application, volume)
    }

    private fun idOf(application: String): String =
        checkNotNull(Regex("\"id\": (\\d+)").find(nodeOf(application))) { "a node with no id" }.groupValues[1]

    private fun nodeOf(application: String): String = command("pw-dump").split(Regex("\n  \\{\n")).single {
        "\"PipeWire:Interface:Node\"" in it && "\"application.name\": \"$application\"" in it
    }

    private fun command(vararg words: String): String {
        val process = ProcessBuilder(*words).redirectErrorStream(true).start()
        return process.inputStream.bufferedReader().use { it.readText() }.also { process.waitFor() }
    }
}

/**
 * A socket this process connects to in place of the server's, which decides what
 * becomes of the connection.
 *
 * What a server does to one in the middle of a call cannot be had from a server
 * that works, which answers a call before anything else can happen to it.
 */
internal class GraphRelay private constructor(private val server: Path?) : AutoCloseable {

    private val directory = Files.createTempDirectory("ls-relay")
    private val address = directory.resolve("socket")
    private val listening = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(address))
    private val channels = CopyOnWriteArrayList<SocketChannel>()

    @Volatile
    private var holding = false

    /** What has been kept from the server since [hold]. */
    private val held = AtomicLong()

    init {
        thread(name = "libsound-relay", isDaemon = true) {
            runCatching { while (true) serve(listening.accept()) }
        }
    }

    /**
     * Runs [connect] with every connection it makes going here.
     *
     * The client library takes the server's address from the environment, where
     * the JVM has no way to put one. That is the whole process's, so nothing
     * else may be connecting meanwhile. A stream that plays or records cannot
     * go through here either, because its buffers travel as open files and this
     * passes on bytes.
     */
    fun <T> through(connect: () -> T): T {
        Arena.ofConfined().use { call ->
            val variable = call.allocateFrom(REMOTE)
            SETENV.invokeExact(variable, call.allocateFrom(address.toString()), 1) as Int
            try {
                return connect()
            } finally {
                // As it was found. A run kept off the desktop's own server by
                // this variable would go there for the rest of its cases.
                val found = System.getenv(REMOTE)
                if (found == null) {
                    UNSETENV.invokeExact(variable) as Int
                } else {
                    SETENV.invokeExact(variable, call.allocateFrom(found), 1) as Int
                }
            }
        }
    }

    /** Passes nothing on from here, so that whatever is asked stays without an answer. */
    fun hold() {
        holding = true
    }

    fun hasHeldSomething(): Boolean = held.get() > 0L

    /** Hangs up on everyone, which from the other end is the server going away. */
    fun drop() {
        channels.forEach { runCatching { it.close() } }
        channels.clear()
    }

    private fun serve(client: SocketChannel) {
        if (server == null) {
            hangUpOn(client)
            return
        }
        val real = SocketChannel.open(UnixDomainSocketAddress.of(server))
        channels.addAll(listOf(client, real))
        pass(client, real) { held.addAndGet(it.toLong()) }
        pass(real, client) { }
    }

    /**
     * Once everything sent has been read. A socket closed with something still
     * in it is a reset at the other end, which is another error than the one a
     * connection ends with.
     */
    private fun hangUpOn(client: SocketChannel) {
        client.configureBlocking(false)
        val greeting = ByteBuffer.allocate(PIECE)
        var quiet = 0
        while (quiet < QUIET_ROUNDS) {
            greeting.clear()
            if (client.read(greeting) > 0) quiet = 0 else quiet++
            Thread.sleep(5)
        }
        client.close()
    }

    private fun pass(from: SocketChannel, to: SocketChannel, keep: (Int) -> Unit) {
        thread(name = "libsound-relay-pass", isDaemon = true) {
            runCatching {
                val piece = ByteBuffer.allocate(PIECE)
                while (from.read(piece.clear()) >= 0) {
                    piece.flip()
                    if (holding) keep(piece.remaining()) else while (piece.hasRemaining()) to.write(piece)
                }
            }
        }
    }

    override fun close() {
        drop()
        listening.close()
        Files.deleteIfExists(address)
        Files.deleteIfExists(directory)
    }

    companion object {
        /** One that passes everything on, until it is told not to. */
        fun toTheServer(): GraphRelay {
            val runtime = checkNotNull(System.getenv("PIPEWIRE_RUNTIME_DIR") ?: System.getenv("XDG_RUNTIME_DIR"))
            return GraphRelay(Path.of(runtime).resolve(System.getenv(REMOTE) ?: "pipewire-0"))
        }

        /** One that hears every caller out and hangs up. */
        fun hangingUp(): GraphRelay = GraphRelay(server = null)

        private const val REMOTE = "PIPEWIRE_REMOTE"
        private const val PIECE = 65_536
        private const val QUIET_ROUNDS = 10

        private val C = Linker.nativeLinker()
        private val A = ValueLayout.ADDRESS
        private val I = ValueLayout.JAVA_INT
        private val SETENV = C.downcallHandle(
            C.defaultLookup().find("setenv").orElseThrow(), FunctionDescriptor.of(I, A, A, I),
        )
        private val UNSETENV = C.downcallHandle(
            C.defaultLookup().find("unsetenv").orElseThrow(), FunctionDescriptor.of(I, A),
        )
    }
}
