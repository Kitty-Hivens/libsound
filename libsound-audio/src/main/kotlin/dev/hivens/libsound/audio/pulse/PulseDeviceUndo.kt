package dev.hivens.libsound.audio.pulse

import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** A card and one of its profiles, both by name. */
internal data class PulseCardProfile(val card: String, val profile: String)

/** What the server says about one device at one moment. */
internal class PulseDeviceReading(
    val device: String,
    /** The server's own number for the device, which neither server gives out twice. */
    val index: Int,
    /** The connector in use, or null for a device that has none. */
    val port: String?,
    /** The server's number for the card behind the device, or null where there is no card. */
    val card: Int?,
    val volume: ByteArray?,
    val muted: Boolean?,
)

/** What [PulseDeviceUndo] asks of a server, apart from it so that its decisions can be tested without one. */
internal interface PulseDeviceServer {
    /** The device as it is now, or null for one that is not listed. */
    fun read(device: String): PulseDeviceReading?

    /** The profile every card is on, by the server's number for the card. */
    fun activeProfiles(): Map<Int, PulseCardProfile>

    fun setVolume(device: String, volume: ByteArray): Boolean
    fun setMuted(device: String, muted: Boolean): Boolean
    fun setPort(device: String, port: String): Boolean
    fun setProfile(card: String, profile: String): Boolean

    /** Why the last of those four was refused. */
    fun refusal(): String

    /** Runs [body] with every other change this mixer makes kept out. */
    fun <T> exclusively(body: () -> T): T

    fun nanoTime(): Long
    fun pause(nanos: Long)
}

/**
 * What this process has changed on devices and cards, and how it goes back.
 *
 * ## What a volume belongs to
 *
 * A device has a volume and a mute for each of its ports, and both servers keep
 * them by the name of the device and the name of the port. A value is recorded
 * against that pair and goes back only while the device is on that port. On any
 * other it would replace what somebody has there. The profile of the card is
 * not part of the pair, because speakers are the same speakers whether or not
 * the profile has the microphone in it, and a profile with a volume of its own,
 * which bluetooth has, comes with a port of its own.
 *
 * The profile decides when a value goes back. What was found under the profile
 * a card is about to leave goes back before it leaves, and what was found under
 * the one it returns to goes back after, when the devices of that profile are
 * there again.
 *
 * ## What stays behind
 *
 * A value found on a port that is neither the one a device is on nor the one it
 * returns to keeps its record, for a [putBack] that finds the device there. A
 * server sets only the port in use, so reaching it now would send whatever is
 * playing out of a connector nobody chose.
 *
 * ## Why it waits
 *
 * PipeWire has one volume for a device, and it is the session manager that
 * remembers one for each port. It does so after the server has answered. For a
 * moment a device on a new port still has the volume of the port before, and a
 * value written just before a move is not remembered for the port it was
 * written on. So a device is read only once it has stood on its port for
 * [SETTLE_NANOS], and nothing moves until that long after a write. PulseAudio
 * does all of it before it answers and loses only the time.
 */
internal class PulseDeviceUndo(private val server: PulseDeviceServer) {

    private val log = LoggerFactory.getLogger("libsound.Mixer")

    private data class Outlet(val device: String, val port: String?) {
        override fun toString(): String = if (port == null) device else "$device on $port"
    }

    /** A value as it was found, and the profile the card was on then. */
    private class Found<T : Any>(val value: T, val under: PulseCardProfile?)

    private class FoundPort(
        val device: String,
        val port: String,
        val index: Int,
        val under: PulseCardProfile?,
    ) {
        /**
         * Whether the device is still where this process moved it from here.
         *
         * PipeWire chooses a port again for every profile and makes the device
         * anew, so under another profile the port in use is not our doing.
         * PulseAudio carries a device both profiles have across as it is, and
         * the same number says so.
         */
        fun appliesTo(now: PulseDeviceReading, underNow: PulseCardProfile?): Boolean =
            under == underNow || index == now.index
    }

    /** Where a device was last seen, and since when it stands there. */
    private class Standing(val index: Int, val port: String?, val since: Long)

    private val volumes = ConcurrentHashMap<Outlet, Found<ByteArray>>()
    private val mutes = ConcurrentHashMap<Outlet, Found<Boolean>>()
    private val ports = CopyOnWriteArrayList<FoundPort>()

    /** The profile of each changed card as it was found, both by name. */
    private val profiles = ConcurrentHashMap<String, String>()

    private val standings = ConcurrentHashMap<String, Standing>()

    /** How many values have not gone back yet. */
    val outstanding: Int get() = volumes.size + mutes.size + ports.size + profiles.size

    /** Takes a device that was there before this mixer as settled, so the first change to it does not wait. */
    fun knownFromBefore(reading: PulseDeviceReading) {
        standings[reading.device] = Standing(reading.index, reading.port, server.nanoTime() - SETTLE_NANOS)
    }

    // The four below run under the lock [PulseDeviceServer.exclusively] takes.

    /** Records the volume [device] has on its port, unless that one is recorded already. */
    fun beforeVolume(device: String) {
        val now = settled(device) ?: return
        val outlet = Outlet(device, now.port)
        if (volumes.containsKey(outlet)) return
        volumes[outlet] = Found(now.volume ?: return, profileOf(now))
    }

    /** The same for the mute. */
    fun beforeMute(device: String) {
        val now = settled(device) ?: return
        val outlet = Outlet(device, now.port)
        if (mutes.containsKey(outlet)) return
        mutes[outlet] = Found(now.muted ?: return, profileOf(now))
    }

    fun changePort(device: String, port: String): Boolean {
        val now = settled(device)
        if (now?.port != null) {
            val under = profileOf(now)
            if (ports.none { it.device == device && it.appliesTo(now, under) }) {
                ports += FoundPort(device, now.port, now.index, under)
            }
        }
        return movePort(device, port)
    }

    fun changeProfile(card: String, profile: String): Boolean {
        if (!profiles.containsKey(card)) {
            server.activeProfiles().values.firstOrNull { it.card == card }?.let { profiles[card] = it.profile }
        }
        return moveProfile(card, profile)
    }

    /** Puts back everything that can be reached, and keeps the rest for the next time. */
    fun putBack() {
        if (profiles.isNotEmpty()) putBackProfiles()
        changedDevices().forEach { device -> putBack(device) { _, _ -> true } }
        val left = volumes.keys.map { "the volume of $it" } + mutes.keys.map { "the mute of $it" } +
            ports.map { "the port of ${it.device}" } + profiles.keys.map { "the profile of $it" }
        if (left.isNotEmpty()) log.info("not back to what it was: {}", left.joinToString())
    }

    private fun putBackProfiles() {
        val wrote = changedDevices().map { device ->
            putBack(device) { found, now -> found == now && now?.card in profiles.keys }
        }
        if (wrote.any { it }) server.pause(SETTLE_NANOS)
        val returned = profiles.keys.toList().mapNotNull { card ->
            server.exclusively {
                val profile = profiles[card] ?: return@exclusively null
                if (!took("the profile of $card") { moveProfile(card, profile) }) return@exclusively null
                profiles.remove(card)
                PulseCardProfile(card, profile)
            }
        }
        awaitDevicesFoundUnder(returned)
    }

    /**
     * Waits for the devices a profile brings back, for as long as one can be
     * expected to take. pipewire-pulse answers a change of profile before the
     * devices exist.
     */
    private fun awaitDevicesFoundUnder(returned: List<PulseCardProfile>) {
        val start = server.nanoTime()
        changedDevices { it in returned }.forEach { device ->
            while (server.exclusively { settled(device) } == null) {
                if (server.nanoTime() - start >= RETURN_NANOS) return
                server.pause(POLL_NANOS)
            }
        }
    }

    /**
     * Puts back what is [due] on one device: the values of the port it is on,
     * then the port, then the values of the port it is on after that. True
     * where anything changed.
     */
    private fun putBack(
        device: String,
        due: (found: PulseCardProfile?, now: PulseCardProfile?) -> Boolean,
    ): Boolean = server.exclusively {
        val now = settled(device) ?: return@exclusively false
        val under = profileOf(now)
        val wrote = putValuesBack(now) { due(it, under) }
        val candidates = ports.filter { it.device == device && it.appliesTo(now, under) && due(it.under, under) }
        val found = candidates.firstOrNull { it.under == under } ?: candidates.firstOrNull()
            ?: return@exclusively wrote
        if (found.port == now.port) {
            ports.remove(found)
            return@exclusively wrote
        }
        if (wrote) server.pause(SETTLE_NANOS)
        if (!took("the port of $device") { movePort(device, found.port) }) return@exclusively wrote
        ports.remove(found)
        settled(device)?.let { moved -> putValuesBack(moved) { due(it, under) } }
        true
    }

    private fun putValuesBack(now: PulseDeviceReading, due: (PulseCardProfile?) -> Boolean): Boolean {
        val outlet = Outlet(now.device, now.port)
        val volume = volumes[outlet]?.takeIf { due(it.under) }
        val volumeTaken = volume != null && took("the volume of $outlet") { server.setVolume(now.device, volume.value) }
        if (volumeTaken) volumes.remove(outlet)
        val mute = mutes[outlet]?.takeIf { due(it.under) }
        val muteTaken = mute != null && took("the mute of $outlet") { server.setMuted(now.device, mute.value) }
        if (muteTaken) mutes.remove(outlet)
        return volumeTaken || muteTaken
    }

    private fun took(what: String, change: () -> Boolean): Boolean {
        val taken = runCatching(change)
            .onFailure { log.warn("could not put back {}: {}", what, it.message) }
            .getOrNull() ?: return false
        if (!taken) log.info("the server did not put back {}: {}", what, server.refusal())
        return taken
    }

    private fun movePort(device: String, port: String): Boolean =
        server.setPort(device, port).also { standings.remove(device) }

    /** Every device is new again after it, because which ones the card has is not known here. */
    private fun moveProfile(card: String, profile: String): Boolean =
        server.setProfile(card, profile).also { standings.clear() }

    private fun changedDevices(found: (PulseCardProfile?) -> Boolean = { true }): Set<String> = buildSet {
        volumes.forEach { (outlet, value) -> if (found(value.under)) add(outlet.device) }
        mutes.forEach { (outlet, value) -> if (found(value.under)) add(outlet.device) }
        ports.forEach { if (found(it.under)) add(it.device) }
    }

    private fun profileOf(now: PulseDeviceReading): PulseCardProfile? =
        now.card?.let { server.activeProfiles()[it] }

    /** The device once it has stood where it is for [SETTLE_NANOS], or null for one that is not there. */
    private fun settled(device: String): PulseDeviceReading? {
        var now = server.read(device) ?: return null
        repeat(MOST_MOVES) {
            val left = SETTLE_NANOS - (server.nanoTime() - standingOf(now).since)
            if (left <= 0) return now
            server.pause(left)
            now = server.read(device) ?: return null
        }
        return now
    }

    private fun standingOf(now: PulseDeviceReading): Standing {
        val last = standings[now.device]
        if (last != null && last.index == now.index && last.port == now.port) return last
        return Standing(now.index, now.port, server.nanoTime()).also { standings[now.device] = it }
    }

    internal companion object {
        /** Many times what the session manager takes to hear of a change and act on it. */
        const val SETTLE_NANOS = 250_000_000L

        /** How long the devices of a profile may take to come back. */
        const val RETURN_NANOS = 3_000_000_000L

        private const val POLL_NANOS = 20_000_000L

        /** How often a device may be found somewhere else while it is waited for. */
        private const val MOST_MOVES = 4
    }
}
