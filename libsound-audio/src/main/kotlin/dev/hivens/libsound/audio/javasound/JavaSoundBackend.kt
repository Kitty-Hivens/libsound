package dev.hivens.libsound.audio.javasound

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.AudioDevice
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.AudioSource
import dev.hivens.libsound.BufferLimits
import dev.hivens.libsound.Capabilities
import dev.hivens.libsound.DeviceId
import dev.hivens.libsound.SampleId
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.SourceConfig
import dev.hivens.libsound.audio.BufferRequests
import dev.hivens.libsound.audio.GroupVolume
import dev.hivens.libsound.audio.GroupVolumes
import dev.hivens.libsound.audio.OpenChannels
import org.slf4j.LoggerFactory
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.AudioFormat as JavaAudioFormat

/**
 * The backend of last resort: no natives of our own, present on every JVM.
 *
 * It reports almost nothing in [capabilities], and that is the point. Every
 * facet it cannot provide is a facet a consumer must be able to hide rather
 * than discover by watching a control do nothing -- a device selector that
 * lists entries which would seize the hardware, or a volume slider the system
 * mixer never follows.
 *
 * From a memory-safety standpoint this is also the safest backend in the
 * library: it owns no native code, so there is no arena, no upcall stub and no
 * struct layout to get wrong.
 */
internal class JavaSoundBackend private constructor(
    private val bufferNanos: Long?,
) : AudioBackend {

    override val name: String = "javasound"

    /**
     * What its sinks report, plus what only the backend can do.
     *
     * A consumer reads the *backend* to decide what to offer -- that is the
     * line the selection logs and the line a settings screen keys off. A
     * backend claiming nothing while its sinks provide a device-derived
     * playhead would have consumers disabling A/V sync on a backend that
     * supports it.
     *
     * Capture is the one entry a sink cannot carry, because a sink is not the
     * thing that captures.
     */
    override val capabilities: Capabilities = Capabilities(
        JavaSoundSink.CAPABILITIES.supported + JavaSoundSource.CAPABILITIES.supported,
    )

    private val channels = OpenChannels()

    private val volumes = GroupVolumes()

    /** The backend's own depth, held to the same rule a config's is. */
    private val ownBufferNanos: Long? = bufferNanos?.let(BufferLimits::hold)
        .also { BufferRequests.note(bufferNanos, it) }

    override fun createSink(config: SinkConfig): AudioSink {
        // config carries an application name, an icon and a role. None of them
        // can be attached to a JavaSound line, so they are dropped here rather
        // than approximated, and STREAM_IDENTITY says so.
        //
        // config.latency goes the same way. 200 ms is this backend's measured
        // floor rather than a preference, and honouring a shorter profile here
        // would buy an underrun, which freezes a clock exactly like the stall
        // it was meant to avoid. Capability.LOW_LATENCY is absent to say so.
        // An explicit bufferNanos is still taken as given once BufferLimits
        // has held it to its range: a caller naming a number has said it knows
        // what it is asking for.
        BufferRequests.note(config)
        return channels.register(
            JavaSoundSink(
                bufferNanos = config.effectiveBufferNanos ?: ownBufferNanos ?: JavaSoundSink.DEFAULT_BUFFER_NANOS,
                slider = volumes.of(config) ?: GroupVolume(),
            ),
        )
    }

    override fun devices(): List<AudioDevice> = emptyList()

    override fun defaultDevice(): AudioDevice? = null

    /**
     * A `TargetDataLine` against whatever the JVM calls the default input.
     *
     * config carries an application name, an icon, a role and a device, and
     * none of the four can be attached to a JavaSound line. They are dropped
     * rather than approximated, exactly as on the output side, and the
     * capability set says so. The buffer follows the same rule as the sink's:
     * an explicit bufferNanos is taken as given within [dev.hivens.libsound.BufferLimits], and a profile is not honoured
     * because the floor here is measured rather than chosen.
     */
    override fun createSource(config: SourceConfig): AudioSource {
        BufferRequests.note(config)
        return channels.register(
            JavaSoundSource(
                bufferNanos = config.effectiveBufferNanos ?: ownBufferNanos ?: JavaSoundSource.DEFAULT_BUFFER_NANOS,
            ),
        )
    }

    override fun captureDevices(): List<AudioDevice> = emptyList()

    override fun defaultCaptureDevice(): AudioDevice? = null

    /** Nothing on a JVM holds a sound for a server to trigger by name. */
    override fun cacheSample(name: String, format: AudioFormat, pcm: ByteArray): SampleId? = null

    override fun playSample(id: SampleId, device: DeviceId?, volume: Float): Boolean = false

    override fun onDevicesChanged(handler: () -> Unit): () -> Unit = {}

    override fun close() {
        if (!channels.claim()) return
        channels.closeAll()
        volumes.close()
    }

    internal companion object {
        private val log = LoggerFactory.getLogger("libsound.JavaSound")

        /**
         * Build the fallback, or null when the JVM cannot play at all.
         *
         * Null is not "degrade further" -- there is nothing below this. It means
         * a headless or device-less machine, which the selection above reports
         * once and the consumer treats as silence.
         */
        fun createOrNull(bufferNanos: Long? = null): AudioBackend? {
            ensureJavaHome()
            val probe = JavaAudioFormat(48_000f, 16, 2, true, false)
            val supported = runCatching {
                AudioSystem.isLineSupported(DataLine.Info(SourceDataLine::class.java, probe))
            }.getOrDefault(false)
            if (!supported) {
                log.info("no JavaSound output line available -- this JVM cannot play audio")
                return null
            }
            return JavaSoundBackend(bufferNanos)
        }

        /**
         * Give the JDK's audio code a `java.home`, because without one it
         * raises an Error rather than opening a line.
         *
         * It reads `conf/sound.properties` from there to find out which mixer
         * provider is the default, and the lookup starts with
         * `System.getProperty("java.home")` and throws when that is null. On
         * any JVM it is never null. In a GraalVM native image there is no JDK
         * to point at and the property is unset, so the fallback failed at the
         * first open with a message about java.home, on the one backend that
         * exists to be the thing that always works. Measured in an image of the
         * native check: every other call on the fallback succeeded and `open`
         * threw.
         *
         * Set only when nobody else has, so a consumer or a launcher that names
         * a real JDK keeps it, and set to empty rather than to an invented path:
         * what the JDK does with it is look for a file that is not there and
         * carry on with its defaults, which is the behaviour wanted, and a
         * plausible-looking path would be a lie to anything else that reads the
         * property.
         */
        private fun ensureJavaHome() {
            if (System.getProperty("java.home") != null) return
            System.setProperty("java.home", "")
            log.info("java.home was unset, which is a native image: set to empty so JavaSound can open a line")
        }
    }
}
