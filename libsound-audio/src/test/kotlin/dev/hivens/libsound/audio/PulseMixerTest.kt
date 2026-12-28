package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.Capability
import dev.hivens.libsound.MediaRole
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.SourceConfig
import dev.hivens.libsound.StreamDirection
import dev.hivens.libsound.StreamEvent
import dev.hivens.libsound.StreamId
import dev.hivens.libsound.VolumeMixer
import dev.hivens.libsound.audio.pulse.PulseBackend
import dev.hivens.libsound.audio.pulse.PulseMixer
import io.kotest.assertions.withClue
import io.kotest.matchers.floats.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * The mixer against a live server, and only ever against our own stream.
 *
 * Somebody else's audio is exactly what this can reach, which is the point of
 * it and also the reason the tests do not touch any: a suite that lowered the
 * volume of whatever the developer had playing would be correct and
 * unforgivable.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PulseMixerTest {

    private val appName = "libsound mixer test ${ProcessHandle.current().pid()}"

    /** The second line of the row, which has to differ from the first to prove anything. */
    private val trackName = "libsound track ${ProcessHandle.current().pid()}"

    private val format = AudioFormat(48_000, 2)

    private var backend: dev.hivens.libsound.AudioBackend? = null
    private var sink: AudioSink? = null
    private var mixer: VolumeMixer? = null

    @BeforeEach
    fun open() {
        backend = PulseBackend.connectOrNull(appName)
        AudioTestGate.require("pulse", backend != null, "no PulseAudio or PipeWire server")
        sink = play()
        mixer = VolumeMixers.open("libsound mixer test")
        AudioTestGate.require("pulse", mixer != null, "no mixer available")
    }

    private fun play(): AudioSink = backend!!.createSink(
        SinkConfig(applicationName = appName, mediaName = trackName, mediaRole = MediaRole.MUSIC),
    ).also {
        it.open(format)
        // A stream only exists on the server once something has been written.
        val silence = ByteArray(format.sampleRate / 4 * format.bytesPerFrame)
        it.write(silence, 0, silence.size)
    }

    @AfterEach
    fun close() {
        mixer?.let { runCatching { it.close() } }
        try {
            // After the mixer, which puts back what it changed and nothing else.
            if (sink != null) PulseRow.leaveAtFull(appName)
        } finally {
            sink?.let { runCatching { it.close() } }
            backend?.let { runCatching { it.close() } }
            mixer = null; sink = null; backend = null
        }
    }

    private fun ours() = mixer!!.streams().firstOrNull { it.applicationName == appName }

    @Test
    fun `the mixer sees a stream with the identity its owner gave it`() {
        val stream = checkNotNull(ours()) { "our own stream should be listed" }
        stream.mediaRole shouldBe MediaRole.MUSIC
        // The second line of the row, which used to be the first one again:
        // libpulse fills media.name from the stream name when the proplist
        // carries none, so a row said the application twice.
        withClue("the row's second line should be what the stream is playing") {
            stream.mediaName shouldBe trackName
        }
        stream.applicationName shouldBe appName
        stream.volume shouldBeGreaterThan 0f
        stream.active shouldBe true
        // The device it is playing to, resolved from the sink index to a name a
        // consumer could store and select again later.
        (stream.device != null) shouldBe true
    }

    @Test
    fun `a stream this process opened is marked as ours`() {
        // From the pid libpulse stamps on every stream, so it holds for streams
        // this process opened by other means too -- and needs no bookkeeping
        // between the sink and the mixer, which do not know each other.
        checkNotNull(ours()).isOurs shouldBe true
        // And is not simply true for everything: the mixer's own connection
        // publishes no stream, so anything else on the machine is somebody's.
        mixer!!.streams().count { it.isOurs } shouldBe
            mixer!!.streams().count { it.applicationName?.startsWith(appName) == true }
    }

    @Test
    fun `the first enumeration already knows the device names`() {
        // Priming is waited on rather than fired and forgotten. Fired, the first
        // call reports a null device for every row, which a consumer cannot tell
        // apart from a backend that does not know how to answer.
        val fresh = checkNotNull(VolumeMixers.open("libsound mixer prime test"))
        try {
            fresh.streams().none { it.device == null } shouldBe true
        } finally {
            fresh.close()
        }
    }

    @Test
    fun `volume set on a mono stream is what the server then reports`() {
        // A cvolume carries its own channel count and the server matches it
        // against the stream's. Half the streams on a desktop are mono, and a
        // fixed two is a request a server is entitled to reject.
        val monoName = "$appName mono"
        val mono = backend!!.createSink(SinkConfig(applicationName = monoName))
            .also { it.open(AudioFormat(48_000, 1)) }
        try {
            val silence = ByteArray(48_000 / 4)
            mono.write(silence, 0, silence.size)
            Thread.sleep(200)
            val stream = checkNotNull(mixer!!.streams().firstOrNull { it.applicationName == monoName })
            mixer!!.setVolume(stream.id, 0.4f) shouldBe true
            Thread.sleep(200)
            val after = checkNotNull(mixer!!.streams().firstOrNull { it.applicationName == monoName })
            (abs(after.volume - 0.4f) < 0.05f) shouldBe true
        } finally {
            try {
                PulseRow.leaveAtFull(monoName)
            } finally {
                runCatching { mono.close() }
            }
        }
    }

    @Test
    fun `setting a stream that is not there answers false`() {
        // What the server said, not that the request was sent: libpulse hands
        // back a live operation for a stream that has already gone and reports
        // the refusal a moment later.
        mixer!!.setVolume(StreamId("999999"), 0.5f) shouldBe false
        mixer!!.setMuted(StreamId("999999"), true) shouldBe false
    }

    @Test
    fun `a mute this process set is put back`() {
        // The same obligation as volume, and separately recorded: restoring a
        // volume must not undo a mute the user set in the meantime.
        checkNotNull(ours()).muted shouldBe false
        mixer!!.setMuted(checkNotNull(ours()).id, true) shouldBe true
        Thread.sleep(200)
        checkNotNull(ours()).muted shouldBe true

        mixer!!.restoreAll()
        Thread.sleep(300)
        checkNotNull(ours()).muted shouldBe false
    }

    @Test
    fun `volume set on a stream is what the server then reports`() {
        val before = checkNotNull(ours())
        mixer!!.setVolume(before.id, 0.4f) shouldBe true
        Thread.sleep(200)
        val after = checkNotNull(ours())
        (abs(after.volume - 0.4f) < 0.05f) shouldBe true
    }

    @Test
    fun `mute is set and reported`() {
        val stream = checkNotNull(ours())
        mixer!!.setMuted(stream.id, true) shouldBe true
        Thread.sleep(200)
        checkNotNull(ours()).muted shouldBe true
        mixer!!.setMuted(stream.id, false) shouldBe true
        Thread.sleep(200)
        checkNotNull(ours()).muted shouldBe false
    }

    @Test
    fun `what the mixer changed it puts back`() {
        // The obligation that comes with writing state a sound server remembers:
        // a process that lowers something and walks away leaves a user with
        // quiet audio and nothing to point at.
        val original = checkNotNull(ours()).volume
        mixer!!.setVolume(checkNotNull(ours()).id, 0.2f) shouldBe true
        Thread.sleep(200)
        (abs(checkNotNull(ours()).volume - original) > 0.1f) shouldBe true

        mixer!!.restoreAll()
        Thread.sleep(300)
        (abs(checkNotNull(ours()).volume - original) < 0.05f) shouldBe true
    }

    @Test
    fun `a stream goes back with its balance, and as loud as it was above full`() {
        // A row in a desktop's mixer goes past 100 percent and has a slider for
        // each channel. The one number a stream is listed with here has
        // neither, so a restore made from it would flatten both.
        val row = PulseRow.playing(appName)
        row.moveChannelsTo(85196, 32768)

        mixer!!.setVolume(checkNotNull(ours()).id, 0.5f) shouldBe true
        // Half of full on the linear scale, on the server's cubic one.
        row.channelsShouldSettleAt(52016, 52016)

        mixer!!.restoreAll()
        row.channelsShouldSettleAt(85196, 32768)
    }

    @Test
    fun `a stream somebody has at zero goes back to zero`() {
        // Which looks like one whose volume the server does not know yet, and
        // left out for that it would stay as loud as the mixer made it.
        val row = PulseRow.playing(appName)
        row.moveChannelsTo(0, 0)
        mixer!!.setVolume(checkNotNull(ours()).id, 0.5f) shouldBe true
        row.channelsShouldSettleAt(52016, 52016)

        mixer!!.restoreAll()
        row.channelsShouldSettleAt(0, 0)
    }

    @Test
    fun `a stream that has ended is not asked about at every restore`() {
        // It would be refused for ever, since its number is not given out again.
        // What it is owed is for the next stream of its application.
        val counted = checkNotNull(PulseMixer.openOrNull("libsound mixer ended test") as? PulseMixer)
        try {
            val id = checkNotNull(counted.streams().firstOrNull { it.applicationName == appName }).id
            counted.setVolume(id, 0.4f) shouldBe true
            DesktopTools.awaitNoted()
            checkNotNull(sink).close()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (counted.streams().any { it.id == id } && System.nanoTime() < deadline) Thread.sleep(20)

            counted.restoreAll()
            // The news that the stream has ended costs a question of its own.
            var before: Long
            do {
                before = counted.roundTripsSoFar()
                Thread.sleep(200)
            } while (counted.roundTripsSoFar() != before && System.nanoTime() < deadline)
            counted.restoreAll()
            counted.roundTripsSoFar() shouldBe before

            sink = play()
            PulseRow.playing(appName).shouldBeAt(1f)
        } finally {
            counted.close()
        }
    }

    @Test
    fun `a new stream reaches a subscriber`() {
        val appeared = CountDownLatch(1)
        mixer!!.onStreamsChanged { if (it is StreamEvent.Appeared || it is StreamEvent.Changed) appeared.countDown() }
        val second = backend!!.createSink(SinkConfig(applicationName = "$appName second")).also { it.open(format) }
        try {
            val silence = ByteArray(format.sampleRate / 4 * format.bytesPerFrame)
            second.write(silence, 0, silence.size)
            appeared.await(10, TimeUnit.SECONDS) shouldBe true
        } finally {
            runCatching { second.close() }
        }
    }

    @Test
    fun `an event costs at most one round trip, and the last change is told`() {
        // Another client changing our stream, which is what pactl stands in for:
        // twenty volume changes, each its own subscription event. Answered one
        // by one, every event listed both facilities to find one stream, two
        // round trips each before a device name. Read for that stream, an event
        // costs one at most, and a batch of them costs one per stream it names.
        //
        // Set against the events the mixer actually took rather than against
        // the changes made: a server is free to fold changes that arrive close
        // together into one event, and pipewire-pulse does, so a bound on the
        // changes would let the old cost through whenever it folded enough.
        val counted = checkNotNull(PulseMixer.openOrNull("libsound mixer burst test") as? PulseMixer)
        try {
            val stream = checkNotNull(counted.streams().firstOrNull { it.applicationName == appName })
            val index = stream.id.value.substringAfter(':')
            val volumes = CopyOnWriteArrayList<Float>()
            counted.onStreamsChanged { event ->
                if (event is StreamEvent.Changed && event.stream.id == stream.id) volumes += event.stream.volume
            }
            val before = counted.roundTripsSoFar()
            val eventsBefore = counted.eventsSoFar()
            // Five to a hundred percent. pactl speaks the server's cubic scale and
            // the mixer reports linear, so only the top of the run is a value both
            // agree on exactly, and the one before it is far enough away not to
            // be mistaken for it.
            for (percent in (1..BURST).map { it * 5 }) {
                ProcessBuilder("pactl", "set-sink-input-volume", index, "$percent%")
                    .redirectErrorStream(true).start().waitFor(5, TimeUnit.SECONDS)
            }
            val last = 1f
            val deadline = System.nanoTime() + 10_000_000_000L
            while (volumes.none { abs(it - last) < 0.02f } && System.nanoTime() < deadline) Thread.sleep(20)

            withClue("the last change of the burst should reach the subscriber, saw $volumes") {
                volumes.any { abs(it - last) < 0.02f } shouldBe true
            }
            val spent = counted.roundTripsSoFar() - before
            val events = counted.eventsSoFar() - eventsBefore
            (events > 0) shouldBe true
            withClue("$spent round trips for $events events") { (spent <= events) shouldBe true }
        } finally {
            counted.close()
        }
    }

    @Test
    fun `concurrent enumeration does not shred the answer`() {
        // The mixer contends with itself by construction: its own subscription
        // dispatcher enumerates on every stream event, so a consumer listing
        // streams is racing a thread the library started. Duplicate ids are the
        // signature -- two collections landing in one buffer -- and unlike a
        // changed stream set they cannot happen for an honest reason.
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        try {
            val futures = (1..4).map {
                pool.submit<List<List<String>>> {
                    start.await()
                    (1..15).map { mixer!!.streams().map { stream -> stream.id.value } }
                }
            }
            start.countDown()
            val results = futures.flatMap { it.get(60, TimeUnit.SECONDS) }
            results.none { it.size != it.distinct().size } shouldBe true
            // Ours is alive for the whole run, so every single listing must have
            // it -- a truncated collection is what its absence would mean.
            results.all { ids -> ids.contains(checkNotNull(ours()).id.value) } shouldBe true
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a meter follows a stream that is actually playing`() {
        // Silence would prove nothing: a meter that always answers zero passes
        // any assertion about a stopped stream. So this writes a tone and asks
        // for a peak above zero, which only real audio produces.
        val toneName = "$appName tone"
        val tone = backend!!.createSink(SinkConfig(applicationName = toneName))
            .also { it.open(format) }
        try {
            val seen = CopyOnWriteArrayList<Float>()
            val loud = CountDownLatch(1)
            val samples = ByteArray(format.sampleRate * format.bytesPerFrame)
            for (frame in 0 until format.sampleRate) {
                val value = (sin(2.0 * PI * 440.0 * frame / format.sampleRate) * 0.5 * Short.MAX_VALUE).toInt()
                val at = frame * format.bytesPerFrame
                repeat(format.channels) { channel ->
                    samples[at + channel * 2] = (value and 0xFF).toByte()
                    samples[at + channel * 2 + 1] = ((value shr 8) and 0xFF).toByte()
                }
            }
            tone.write(samples, 0, samples.size)
            Thread.sleep(200)
            val stream = checkNotNull(mixer!!.streams().firstOrNull { it.applicationName == toneName })

            val cancel = mixer!!.meter(stream.id) { peak ->
                seen += peak
                if (peak > 0.01f) loud.countDown()
            }
            try {
                tone.write(samples, 0, samples.size)
                loud.await(10, TimeUnit.SECONDS) shouldBe true
                seen.all { it in 0f..1f } shouldBe true
            } finally {
                cancel()
            }
        } finally {
            runCatching { tone.close() }
        }
    }

    @Test
    fun `cancelling a meter stops it`() {
        val stream = checkNotNull(ours())
        val after = CopyOnWriteArrayList<Float>()
        val cancel = mixer!!.meter(stream.id) { after += it }
        cancel()
        // Cancelling twice is a consumer mistake that must not be a crash: the
        // second call has nothing to tear down and has to notice that itself.
        cancel()
        val settled = after.size
        Thread.sleep(500)
        after.size shouldBe settled
    }

    @Test
    fun `the mixer claims what it can do`() {
        mixer!!.capabilities.allOf(
            Capability.STREAM_ENUMERATION,
            Capability.STREAM_CONTROL,
            Capability.STREAM_ROUTING,
            Capability.STREAM_METERING,
            Capability.CAPTURE_ENUMERATION,
            Capability.CAPTURE_CONTROL,
            Capability.CAPTURE_ROUTING,
        ) shouldBe true
        // Deliberately absent: a real source offers no way to narrow a level to
        // one of the applications reading it, and a row moving because somebody
        // else is talking is worse than a row with no meter.
        (Capability.CAPTURE_METERING in mixer!!.capabilities) shouldBe false
    }

    @Test
    fun `a capture stream is listed as one, with its own volume`() {
        // The other half of the picture a person has of their machine: what is
        // listening, beside what is playing. Recorded from a monitor rather than
        // a microphone, because a suite should not open the room it runs in.
        val backend = checkNotNull(backend)
        val monitor = backend.captureDevices().firstOrNull { it.isMonitor }?.id
        val captureName = "$appName capture"
        val source = backend.createSource(
            SourceConfig(applicationName = captureName, device = monitor),
        )
        source.use {
            source.open(format)
            val chunk = ByteArray(format.sampleRate / 20 * format.bytesPerFrame)
            source.read(chunk, 0, chunk.size)

            val row = checkNotNull(mixer!!.streams().firstOrNull { it.applicationName == captureName }) {
                "our own capture stream should be listed"
            }
            row.direction shouldBe StreamDirection.CAPTURE
            row.isOurs shouldBe true
            // The source it is reading, resolved to a name a consumer could
            // store and select again later.
            (row.device != null) shouldBe true

            try {
                mixer!!.setVolume(row.id, 0.4f) shouldBe true
                Thread.sleep(200)
                val after = checkNotNull(mixer!!.streams().firstOrNull { it.applicationName == captureName })
                (abs(after.volume - 0.4f) < 0.05f) shouldBe true
            } finally {
                PulseRow.leaveAtFull(captureName)
            }
        }
    }

    @Test
    fun `an id names the facility it came from`() {
        // A sink input and a source output can carry the same index at the same
        // time, so an index alone would have two rows answering to one id, and
        // a volume set on one would land on the other.
        val playback = checkNotNull(ours())
        playback.id.value.startsWith("sink-input:") shouldBe true
        mixer!!.streams()
            .filter { it.direction == StreamDirection.CAPTURE }
            .all { it.id.value.startsWith("source-output:") } shouldBe true
    }

    @Test
    fun `every row says which way its audio flows`() {
        mixer!!.streams().all {
            it.direction == StreamDirection.PLAYBACK || it.direction == StreamDirection.CAPTURE
        } shouldBe true
    }

    private companion object {
        const val BURST = 20
    }
}
