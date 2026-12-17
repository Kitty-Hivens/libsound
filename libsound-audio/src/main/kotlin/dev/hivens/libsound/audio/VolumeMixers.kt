package dev.hivens.libsound.audio

import dev.hivens.libsound.Capability
import dev.hivens.libsound.VolumeMixer
import dev.hivens.libsound.audio.pipewire.PipeWireMixer
import dev.hivens.libsound.audio.pulse.PulseMixer
import dev.hivens.libsound.audio.wasapi.WasapiMixer
import org.slf4j.LoggerFactory

/**
 * Opens the mixer: every playback stream on the machine, and the means to
 * change them.
 *
 * Separate from [AudioBackends] because they answer different questions. A
 * player asks for a channel to write into, and a shell asks what everyone else is
 * doing. Most consumers want one or the other, and the two open their own
 * connections so that neither's traffic sits on the other's path.
 *
 * Returns null where the platform has no mixer to offer -- no sound server on
 * Linux, and macOS at all, which has no per-application volume in any public
 * API. That is a real answer rather than a failure, and
 * [dev.hivens.libsound.Capability.STREAM_ENUMERATION] is how a consumer decides
 * whether to draw the screen at all.
 *
 * ## Two rungs on Linux, and the wider one is not the native one
 *
 * The native rung's capabilities are a subset of the libpulse rung's, short by
 * [Capability.DEVICE_PROFILES], which covers cards, profiles and ports.
 * Everything else the libpulse mixer does, including virtual devices, the
 * native one does too. One of them conditionally: moving a stream is a line
 * written into the session manager's metadata object, so
 * [Capability.STREAM_ROUTING] and [Capability.CAPTURE_ROUTING] are claimed only
 * on a graph that carries one to write into.
 *
 * That subset is why the widest goes first here, which is the opposite of the
 * order [AudioBackends] uses. There the native rung offered something the one
 * below it did not, so going direct cost nothing. Here going direct would cost
 * a consumer its card panel on every machine that has the shim installed,
 * without that consumer having asked for anything.
 *
 * It also means [open] with a set of needs cannot move the choice on a machine
 * where the libpulse rung opens, since that rung satisfies everything the
 * native one could. What it does there is refuse: a machine without
 * `pipewire-pulse` reaches the native rung, and a caller that named
 * [Capability.DEVICE_PROFILES] is told null rather than handed a mixer whose
 * card list is empty.
 *
 * What the native rung is for is the machine that has no other. PipeWire without
 * `pipewire-pulse` had a backend that played and no mixer at all, which is also
 * where reading a device's volume without being able to set it stopped being an
 * honest capability. That machine now gets one.
 *
 * ## Naming one
 *
 * `-Dlibsound.mixer=pulse`, `pipewire` or `wasapi` opens that mixer and no
 * other, the way `-Dlibsound.backend` pins a backend. It is the only way to
 * reach the native rung on a desktop that carries `pipewire-pulse`. A pinned
 * mixer that is not available answers null rather than falling back, a pin
 * wins over a set of needs with the disagreement logged, and a name that is
 * not one of the three throws.
 */
public object VolumeMixers {

    private val log = LoggerFactory.getLogger("libsound.Mixer")

    /**
     * Open the mixer this platform has, or null where it has none.
     *
     * Null on macOS for good: the platform exposes no per-application volume
     * in any public API, so a consumer asks here and hides the feature rather
     * than drawing a panel that can never fill.
     *
     * [applicationName] names this process's own connection to the server, so
     * a user looking at what is attached sees something they recognise.
     *
     * @throws IllegalArgumentException where `libsound.mixer` names no mixer.
     */
    public fun open(applicationName: String): VolumeMixer? = open(applicationName, emptySet())

    /**
     * The same, refusing a mixer that cannot do what the caller needs.
     *
     * The same question [VolumeMixer.capabilities] answers, asked one step
     * earlier, and for the consumer that cannot adapt rather than the one that
     * can. On Linux the two rungs differ by [Capability.DEVICE_PROFILES], and by
     * the two routing entries on a graph with no session manager, and the rung
     * that has them is already first, so what naming one buys is the refusal: a
     * panel whose whole feature is a card's profile is told null on
     * a machine that offers no such rung, instead of opening one and finding
     * the card list empty.
     *
     * A rung that opens and turns out to be short is closed again before the
     * next is tried, because an open mixer is a connection the server is
     * holding. Naming something no mixer on this platform offers answers null
     * rather than handing back one that was already told it would not do,
     * unless `libsound.mixer` pins one: then that mixer is returned whatever it
     * lacks, and the log says what.
     *
     * @throws IllegalArgumentException where `libsound.mixer` names no mixer.
     */
    public fun open(applicationName: String, needs: Set<Capability>): VolumeMixer? {
        val osName = System.getProperty("os.name", "").lowercase()
        forced()?.let { return open(it, applicationName, needs) }
        val mixer = chain(osName, applicationName).firstNotNullOfOrNull { rung ->
            val candidate = rung() ?: return@firstNotNullOfOrNull null
            val missing = needs.filterNot { it in candidate.capabilities }
            if (missing.isEmpty()) return@firstNotNullOfOrNull candidate
            log.info(
                "a mixer was passed over: it does not offer {}",
                missing.joinToString(", ") { it.name },
            )
            ignoringFailure { candidate.close() }
            null
        }
        when {
            mixer != null -> log.info("mixer: {}", mixer.capabilities)
            needs.isEmpty() -> log.info("no mixer available for os.name={}", osName)
            else -> log.info("no mixer on this machine offers {}", needs.joinToString(", ") { it.name })
        }
        return mixer
    }

    /**
     * Which mixer a run named, or null for the ordinary selection above.
     *
     * `-Dlibsound.mixer=pipewire` and its siblings, and the reason is the one
     * [AudioBackends] gives for its own pin plus one this side has that the
     * other does not. The native rung's capabilities are a subset of the
     * libpulse rung's, and the libpulse rung opens on every machine carrying
     * `pipewire-pulse`, so the selection above can never reach the native mixer
     * on an ordinary desktop. Without a way to say so, that mixer cannot be
     * compared against the one beside it, cannot be exercised outside its own
     * suite, and cannot be chosen by a consumer who knows the trade and wants
     * it anyway.
     */
    private fun forced(): String? =
        System.getProperty(MIXER_PROPERTY)?.lowercase()?.takeIf { it.isNotBlank() }

    /**
     * The named rung, and nothing else.
     *
     * No fallback, for the reason the backend's pin gives: a run that named a
     * mixer and quietly got another one measured something else and did not say
     * so. The pin also wins over [needs], with the disagreement logged, because
     * losing to a capability request is the one thing a pin exists to prevent.
     *
     * @throws IllegalArgumentException where the property names no mixer, which
     *   is a mistake worth failing on rather than ignoring.
     */
    private fun open(named: String, applicationName: String, needs: Set<Capability>): VolumeMixer? {
        val mixer = when (named) {
            "pulse" -> PulseMixer.openOrNull(applicationName)
            "pipewire" -> PipeWireMixer.openOrNull(applicationName)
            "wasapi" -> WasapiMixer.openOrNull()
            else -> throw IllegalArgumentException(
                "$MIXER_PROPERTY=$named names no mixer. One of: pulse, pipewire, wasapi.",
            )
        }
        if (mixer == null) {
            log.warn("{}={} was asked for and is not available here", MIXER_PROPERTY, named)
            return null
        }
        val missing = needs.filterNot { it in mixer.capabilities }
        if (missing.isNotEmpty()) {
            log.warn(
                "{}={} was asked for and does not offer {}; the pin wins",
                MIXER_PROPERTY, named, missing.joinToString(", ") { it.name },
            )
        }
        log.info("mixer: {} (asked for by {})", mixer.capabilities, MIXER_PROPERTY)
        return mixer
    }

    /** What a run names to pin one mixer, for the reasons in [forced]. */
    private const val MIXER_PROPERTY = "libsound.mixer"

    /**
     * What this platform offers, widest first.
     *
     * Each rung is a function rather than a mixer, because opening one is a
     * connection to a server: the rung below is never opened on a machine where
     * the one above answers.
     */
    private fun chain(osName: String, applicationName: String): List<() -> VolumeMixer?> = when {
        osName.contains("linux") || osName.contains("bsd") -> listOf(
            { PulseMixer.openOrNull(applicationName) },
            { PipeWireMixer.openOrNull(applicationName) },
        )
        osName.contains("windows") -> listOf({ WasapiMixer.openOrNull() })
        // macOS has no per-application volume to enumerate in any public API,
        // so its absence here is the platform's answer rather than a gap in
        // this library.
        else -> emptyList()
    }
}
