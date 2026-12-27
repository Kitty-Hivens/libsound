package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.AudioException
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.Capability
import dev.hivens.libsound.ChannelLayout
import dev.hivens.libsound.LatencyProfile
import dev.hivens.libsound.MediaRole
import dev.hivens.libsound.PcmEncoding
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.audio.pulse.PulseBackend
import dev.hivens.libsound.audio.pulse.PulseMixer
import dev.hivens.libsound.testing.AudioSinkContract
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val APP_NAME = "libsound contract suite"

private const val CONCURRENT_READERS = 8

/** Generous: a wait for the server to act on a new default, not a timeout. */
private const val DEFAULT_TIMEOUT_NANOS = 5_000_000_000L

/** What an open may take to return once it has looked for a close for the last time. */
private const val RETURN_NANOS = 1_000_000L

private object PulseFixture {
    var backend: AudioBackend? = null

    fun connect() {
        backend = PulseBackend.connectOrNull(APP_NAME)
    }

    fun disconnect() {
        backend?.let { runCatching { it.close() } }
        backend = null
    }

    fun gate() {
        AudioTestGate.require("pulse", backend != null, "no PulseAudio or PipeWire server reachable")
    }

    fun config(latency: LatencyProfile = LatencyProfile.BALANCED): SinkConfig = SinkConfig(
        applicationName = APP_NAME,
        applicationId = "dev.hivens.libsound.test",
        iconName = "audio-x-generic",
        mediaRole = MediaRole.MUSIC,
        latency = latency,
    )
}

/**
 * The contract, against a real sound server.
 *
 * Runs only where one is reachable. On CI that is Linux with a null sink. The
 * gate turns a missing server into a loud failure when the row was supposed to
 * have one, and into a skip on a developer machine that has not started it.
 */
class PulseSinkContractTest : AudioSinkContract() {

    companion object {
        @JvmStatic
        @BeforeAll
        fun connect() = PulseFixture.connect()

        @JvmStatic
        @AfterAll
        fun disconnect() = PulseFixture.disconnect()
    }

    @BeforeEach
    fun gate() = PulseFixture.gate()

    override fun newSink(): AudioSink = checkNotNull(PulseFixture.backend).createSink(PulseFixture.config())
}

class PulseBackendTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun connect() = PulseFixture.connect()

        @JvmStatic
        @AfterAll
        fun disconnect() = PulseFixture.disconnect()
    }

    private val format = AudioFormat(48_000, 2)

    @BeforeEach
    fun gate() = PulseFixture.gate()

    @Test
    fun `the encodings the server has a name for are the encodings it accepts`() {
        PulseFixture.gate()
        // The point of the wider set, and the reason it is asked of the ABI
        // table rather than listed at the call site: a pair written here went
        // stale the moment the encodings grew and refused formats libpulse
        // takes. S32LE is the one that matters, because FFmpeg has no 24-bit
        // sample format and every 24-bit source arrives in it.
        listOf(PcmEncoding.U8, PcmEncoding.S16LE, PcmEncoding.S32LE, PcmEncoding.F32LE).forEach { encoding ->
            val sink = PulseFixture.backend!!.createSink(PulseFixture.config())
            sink.use {
                it.open(AudioFormat(48_000, 2, encoding))
                it.isOpen shouldBe true
                it.format?.encoding shouldBe encoding
                val frame = ByteArray(480 * AudioFormat(48_000, 2, encoding).bytesPerFrame)
                it.write(frame, 0, frame.size)
            }
        }
    }

    @Test
    fun `a shape the server cannot name is refused, and refused the way the contract promises`() {
        PulseFixture.gate()
        // pa_sample_format_t has no 64-bit float at all. A backend that took it
        // and played something narrower would be indistinguishable from one
        // that worked, and a consumer walking a ladder down from what the media
        // is catches AudioException rather than whatever an argument check
        // happens to throw.
        val sink = PulseFixture.backend!!.createSink(PulseFixture.config())
        sink.use {
            shouldThrow<AudioException> { it.open(AudioFormat(48_000, 2, PcmEncoding.F64LE)) }
            it.isOpen shouldBe false
        }
    }

    @Test
    fun `a surround stream opens with the layout it was given`() {
        PulseFixture.gate()
        // The case the channel map exists for. Before it, this opened with a
        // null map and the server applied its own default, which the oracle
        // prints as front-left front-left-of-center front-center front-right
        // front-right-of-center rear-center for six channels: the right channel
        // came out of a near-front speaker and the LFE out of the front right,
        // at full level, with nothing anywhere reporting it.
        listOf("5.1", "5.1(side)", "7.1", "quad").forEach { name ->
            val layout = ChannelLayout.STANDARD.getValue(name)
            val shape = AudioFormat(48_000, layout.channels, PcmEncoding.S16LE, layout)
            val sink = PulseFixture.backend!!.createSink(PulseFixture.config())
            sink.use {
                withClue(name) { it.accepts(shape) shouldBe true }
                it.open(shape)
                it.format?.layout shouldBe layout
                val frame = ByteArray(480 * shape.bytesPerFrame)
                it.write(frame, 0, frame.size)
            }
        }
    }

    @Test
    fun `the server reports back the channel map that was sent`() {
        // Asked of pactl rather than of our own binding, for the reason the
        // MPRIS suite asks gdbus: a round trip through the code under test
        // proves the code agrees with itself. This is the server saying what it
        // received.
        val layout = ChannelLayout.SURROUND_5_1
        val shape = AudioFormat(48_000, layout.channels, PcmEncoding.S16LE, layout)
        val backend = checkNotNull(PulseFixture.backend)
        backend.createSink(PulseFixture.config()).use { sink ->
            sink.open(shape)
            val frame = ByteArray(480 * shape.bytesPerFrame)
            sink.write(frame, 0, frame.size)

            val listing = pactlSinkInputs()
            Assumptions.assumeTrue(listing.contains(APP_NAME), "pactl did not list this stream")
            // libpulse prints a map as its own position names. This is 5.1 in
            // FFmpeg's interleaving order, which is what was handed over. The
            // default a null map would have produced has no LFE in it at all.
            listing.contains("front-left,front-right,front-center,lfe,rear-left,rear-right") shouldBe true
        }
    }

    @Test
    fun `a layout this server cannot place is refused rather than played somewhere else`() {
        PulseFixture.gate()
        // 22.2 names a second LFE and a bottom row, and pa_channel_position_t
        // has neither. Sending it with those channels dropped from the map
        // would leave the server interleaving by a shape nobody agreed on, so
        // the answer is no, and the message says what to send instead.
        val layout = ChannelLayout.STANDARD.getValue("22.2")
        val shape = AudioFormat(48_000, layout.channels, PcmEncoding.S16LE, layout)
        val sink = PulseFixture.backend!!.createSink(PulseFixture.config())
        sink.use {
            it.accepts(shape) shouldBe false
            shouldThrow<AudioException> { it.open(shape) }
            // And the escape hatch it names actually works: the same count with
            // nothing claimed about the channels takes the server's ordering,
            // which is what a stream that declared no layout gets anyway.
            val bare = AudioFormat(48_000, layout.channels, PcmEncoding.S16LE, ChannelLayout.unspecified(layout.channels))
            it.accepts(bare) shouldBe true
        }
    }

    @Test
    fun `the server lists devices with names worth showing`() {
        val backend = checkNotNull(PulseFixture.backend)
        val devices = backend.devices()
        // Also the cheapest possible check on the ABI table: the names and
        // descriptions are read at oracle-derived offsets, and a wrong offset
        // yields a null pointer or mojibake rather than a plausible label.
        devices.isNotEmpty() shouldBe true
        devices.all { it.id.value.isNotBlank() } shouldBe true
        devices.all { it.name.isNotBlank() } shouldBe true
    }

    @Test
    fun `the default device is one of the listed ones`() {
        val backend = checkNotNull(PulseFixture.backend)
        val default = backend.defaultDevice()
        checkNotNull(default) { "a running server always has a default sink" }
        // One round trip, and no comparison of a value with itself -- the first
        // cut asserted `devices().map { it.id } shouldBe devices().map { it.id }`,
        // which no implementation can fail.
        val devices = backend.devices()
        (default.id in devices.map { it.id }) shouldBe true
        devices.single { it.id == default.id }.isDefault shouldBe true
        devices.count { it.isDefault } shouldBe 1
    }

    @Test
    fun `the default device is listed first, and the rest keep the server's order`() {
        // Made the default after the machine's own devices were there, so in the
        // server's own order neither of the two comes first.
        val backend = checkNotNull(PulseFixture.backend)
        val name = "libsound_order_${ProcessHandle.current().pid()}_${System.nanoTime()}"
        val sinkBefore = defaultOf("Sink")
        val sourceBefore = defaultOf("Source")
        val modules = mutableListOf<String>()
        try {
            modules += PulseRow.pactl("load-module", "module-null-sink", "sink_name=${name}_a").trim()
            modules += PulseRow.pactl("load-module", "module-null-sink", "sink_name=${name}_b").trim()
            // A source of its own and not a monitor, which pipewire-pulse does
            // not report as the default input.
            modules += PulseRow.pactl(
                "load-module", "module-remap-source", "source_name=${name}_in", "master=${name}_a.monitor",
            ).trim()
            makeDefault("Sink", "${name}_b")
            makeDefault("Source", "${name}_in")

            shouldSettleAs({ defaultFirst("sinks", "${name}_b") }) { backend.devices().map { it.id.value } }
            shouldSettleAs({ defaultFirst("sources", "${name}_in") }) { backend.captureDevices().map { it.id.value } }
        } finally {
            sinkBefore?.let { PulseRow.pactl("set-default-sink", it) }
            sourceBefore?.let { PulseRow.pactl("set-default-source", it) }
            modules.asReversed().forEach { PulseRow.pactl("unload-module", it) }
        }
    }

    private fun defaultOf(kind: String): String? =
        Regex("Default $kind: (\\S+)").find(PulseRow.pactl("info"))?.groupValues?.get(1)

    /** Asked again until it holds, because a device can be loaded a moment before it can be chosen. */
    private fun makeDefault(kind: String, name: String) {
        val deadline = System.nanoTime() + DEFAULT_TIMEOUT_NANOS
        while (defaultOf(kind) != name && System.nanoTime() < deadline) {
            PulseRow.pactl("set-default-${kind.lowercase()}", name)
            Thread.sleep(100)
        }
        defaultOf(kind) shouldBe name
    }

    /** What the server lists, in its order, with [default] taken to the front. */
    private fun defaultFirst(list: String, default: String): List<String> {
        val names = PulseRow.pactl("list", list, "short").lines().mapNotNull { it.split('\t').getOrNull(1) }
        return listOf(default) + (names - default)
    }

    private fun shouldSettleAs(expected: () -> List<String>, seen: () -> List<String>) {
        val deadline = System.nanoTime() + DEFAULT_TIMEOUT_NANOS
        while (seen() != expected() && System.nanoTime() < deadline) Thread.sleep(50)
        seen() shouldBe expected()
    }

    @Test
    fun `concurrent enumeration does not shred the answer`() {
        // Holding the mainloop lock is not enough on its own, because the wait
        // releases it: two threads asking at once each cleared the other's
        // collection and then read a list holding both replies. A settings
        // screen refreshing while a device event lands is exactly that, and it
        // shows up as a doubled or truncated list rather than an exception.
        val backend = checkNotNull(PulseFixture.backend)
        val expected = backend.devices().map { it.id.value }.sorted()
        expected.isNotEmpty() shouldBe true

        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(CONCURRENT_READERS)
        try {
            val futures = (1..CONCURRENT_READERS).map {
                pool.submit<List<List<String>>> {
                    start.await()
                    (1..15).map { backend.devices().map { device -> device.id.value }.sorted() }
                }
            }
            start.countDown()
            val results = futures.flatMap { it.get(60, TimeUnit.SECONDS) }
            results.none { it.size != it.distinct().size } shouldBe true
            results.all { it == expected } shouldBe true
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `whether a media role ducks anything is answered from the server, not assumed`() {
        // Cross-checked against pactl rather than pinned to a value, because the
        // right answer differs per machine: it is a fact about how the desktop
        // is configured. What must hold everywhere is that the two agree.
        //
        // A capability that answered a constant would pass any assertion about
        // itself, so the check that matters is this one -- our answer tracks the
        // module list, and the module list is read from the server.
        val listed = runCatching {
            ProcessBuilder("pactl", "list", "modules", "short")
                .redirectErrorStream(true).start()
                .inputStream.bufferedReader().readText()
        }.getOrNull()
        Assumptions.assumeTrue(listed != null, "pactl is not installed, nothing to cross-check against")

        val serverActsOnRoles = listOf("module-role-ducking", "module-role-cork")
            .any { it in checkNotNull(listed) }
        val backend = checkNotNull(PulseFixture.backend)
        (Capability.DUCKS_OTHERS in backend.capabilities) shouldBe serverActsOnRoles
    }

    @Test
    fun `a write is paced by the device rather than buffered and returned`() {
        // The interface's central rule, and the one the shared contract cannot
        // check: a fake with a buffer large enough for the suite would return
        // instantly and be right to. Only a real device paces.
        val backend = checkNotNull(PulseFixture.backend)
        backend.createSink(PulseFixture.config()).use { sink ->
            sink.open(format)
            val oneSecond = ByteArray(format.sampleRate * format.bytesPerFrame)
            val startedAt = System.nanoTime()
            sink.write(oneSecond, 0, oneSecond.size)
            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000
            // The buffer is 200 ms, so a second of audio cannot be accepted in
            // much less than 800 ms. A sink that queued it all and returned
            // would turn a consumer's decode loop into a busy loop.
            (elapsedMillis > 500) shouldBe true
        }
    }

    @Test
    fun `the backend claims what it can actually do`() {
        val backend = checkNotNull(PulseFixture.backend)
        backend.capabilities.allOf(
            Capability.STREAM_VOLUME,
            Capability.STREAM_IDENTITY,
            Capability.DEVICE_ENUMERATION,
            Capability.DEVICE_SELECTION,
            Capability.DEVICE_EVENTS,
            Capability.DEVICE_POSITION,
            Capability.LOW_LATENCY,
            Capability.UNDERRUN_COUNT,
        ) shouldBe true
    }

    @Test
    fun `the stream reaches the server under the name and role we chose`() {
        // The whole point of the library, asserted end to end: an addressable
        // stream rather than an anonymous client row. If this passes, an
        // EasyEffects rule can match it.
        val backend = checkNotNull(PulseFixture.backend)
        backend.createSink(PulseFixture.config()).use { sink ->
            sink.open(format)
            val half = ByteArray(format.sampleRate / 2 * format.bytesPerFrame)
            sink.write(half, 0, half.size)

            val listing = pactlSinkInputs()
            listing.contains(APP_NAME) shouldBe true
            listing.contains("media.role = \"music\"") shouldBe true
        }
    }

    @Test
    fun `a volume nobody set leaves the slider in the mixer where it was`() {
        PulseRow.assumeRemembered()
        val name = "$APP_NAME untouched ${ProcessHandle.current().pid()}"
        val row = PulseRow.playing(name)
        checkNotNull(PulseFixture.backend).createSink(SinkConfig(applicationName = name)).use { sink ->
            val tenth = ByteArray(format.sampleRate / 10 * format.bytesPerFrame)
            try {
                sink.open(format)
                sink.write(tenth, 0, tenth.size)
                row.moveTo(0.3f)
                sink.write(tenth, 0, tenth.size)

                sink.open(format)
                sink.write(tenth, 0, tenth.size)
                row.shouldBeAt(0.3f)
            } finally {
                PulseRow.leaveAtFull(name)
            }
        }
    }

    @Test
    fun `a volume set before the open is where the slider in the mixer is`() {
        val name = "$APP_NAME volume ${ProcessHandle.current().pid()}"
        checkNotNull(PulseFixture.backend).createSink(SinkConfig(applicationName = name)).use { sink ->
            val tenth = ByteArray(format.sampleRate / 10 * format.bytesPerFrame)
            sink.setVolume(0.2f)
            try {
                sink.open(format)
                sink.write(tenth, 0, tenth.size)
                PulseRow.playing(name).shouldBeAt(0.2f)
            } finally {
                PulseRow.leaveAtFull(name)
            }
        }
    }

    @Test
    fun `a sink closed while it opens leaves no stream behind`() {
        val name = "$APP_NAME raced ${System.nanoTime()}"
        val raced = mutableListOf<RacedSink>()
        closeWhileOpening {
            RacedSink(checkNotNull(PulseFixture.backend).createSink(SinkConfig(applicationName = name))).also { raced += it }
        }
        raced.count { it.isOpen || it.format != null } shouldBe 0
        withClue("opens that returned on a sink that was closed") { raced.count { it.openedClosed } shouldBe 0 }
        checkNotNull(PulseMixer.openOrNull(APP_NAME)).use { mixer ->
            val deadline = System.nanoTime() + 5_000_000_000L
            while (mixer.streams().any { it.applicationName == name }) {
                check(System.nanoTime() < deadline) { "a stream nobody owns is still on the server" }
                Thread.sleep(50)
            }
        }
    }

    /** Notes an open that returned although a close had been and gone. */
    private class RacedSink(private val sink: AudioSink) : AudioSink by sink {
        @Volatile
        private var closedAt: Long? = null

        var openedClosed = false
            private set

        override fun open(format: AudioFormat) {
            sink.open(format)
            openedClosed = closedAt?.let { System.nanoTime() - it > RETURN_NANOS } ?: false
        }

        override fun close() {
            sink.close()
            closedAt = System.nanoTime()
        }
    }

    @Test
    fun `the playhead answers immediately after open`() {
        // Without the timing flags and the explicit first update, pa_stream_get_time
        // answers NODATA for the life of the stream and this reads as a device
        // that never starts.
        val backend = checkNotNull(PulseFixture.backend)
        backend.createSink(PulseFixture.config()).use { sink ->
            sink.open(format)
            sink.framePosition() shouldBe 0L
            val half = ByteArray(format.sampleRate / 2 * format.bytesPerFrame)
            sink.write(half, 0, half.size)
            sink.framePosition() shouldBeGreaterThan 0L
        }
    }

    @Test
    fun `a shorter profile is actually a shorter path`() {
        // The whole of section 4.3, measured rather than argued: without
        // ADJUST_LATENCY the server treats tlength as a buffer size and keeps
        // its own path as long as it likes, so the two profiles below would
        // report the same latency and this test would fail.
        val backend = checkNotNull(PulseFixture.backend)
        fun latencyOf(profile: LatencyProfile): Long =
            backend.createSink(PulseFixture.config(profile)).use { sink ->
                sink.open(format)
                val half = ByteArray(format.sampleRate / 2 * format.bytesPerFrame)
                sink.write(half, 0, half.size)
                sink.latencyNanos()
            }

        val relaxed = latencyOf(LatencyProfile.RELAXED)
        val low = latencyOf(LatencyProfile.LOW)
        relaxed shouldBeGreaterThan 0L
        low shouldBeGreaterThan 0L
        // A ceiling rather than an equality: what LOW is granted is the graph's
        // quantum where that is longer than the request, which is a property of
        // the machine. What must hold everywhere is that asking for less gets
        // less.
        (low < relaxed) shouldBe true
        // And nothing absolute beyond that. What this reads is how much is
        // queued at one instant, which is a fill level rather than the buffer
        // that was granted: on a device with a long path of its own it sits
        // near the target, and against a null sink it sits well under. An
        // assertion on the number would be an assertion about the device. The
        // granted size is in the line the sink logs at open, and reading it
        // back is what grantedTlengthBytes does.
    }

    @Test
    fun `the underrun count is available and starts at zero`() {
        // A latency target nobody can validate is a setting rather than a
        // guarantee. The count coming from the server's own underflow callback
        // is what a consumer watches before it backs a profile off.
        val backend = checkNotNull(PulseFixture.backend)
        (Capability.UNDERRUN_COUNT in backend.capabilities) shouldBe true
        backend.createSink(PulseFixture.config(LatencyProfile.RELAXED)).use { sink ->
            sink.open(format)
            sink.underrunCount() shouldBe 0L
            val half = ByteArray(format.sampleRate / 2 * format.bytesPerFrame)
            sink.write(half, 0, half.size)
            // Fed continuously and never starved, so the server has no reason
            // to have run dry. A count climbing here would mean the buffer the
            // profile asked for is not one this machine can keep filled.
            sink.underrunCount() shouldBe 0L
        }
    }

    @Test
    fun `latency is reported and plausible`() {
        val backend = checkNotNull(PulseFixture.backend)
        backend.createSink(PulseFixture.config()).use { sink ->
            sink.open(format)
            val half = ByteArray(format.sampleRate / 2 * format.bytesPerFrame)
            sink.write(half, 0, half.size)
            val latency = sink.latencyNanos()
            // A zero would mean the timing info never arrived, and anything past a
            // second would mean the buffer request was ignored.
            latency shouldBeGreaterThan 0L
            (latency < 1_000_000_000L) shouldBe true
        }
    }
}

private fun pactlSinkInputs(): String = runCatching {
    val process = ProcessBuilder("pactl", "list", "sink-inputs")
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.readAllBytes().decodeToString()
    process.waitFor(5, TimeUnit.SECONDS)
    output
}.getOrDefault("")
