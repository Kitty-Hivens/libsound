package dev.hivens.libsound.audio

import dev.hivens.libsound.audio.pulse.PulseCardProfile
import dev.hivens.libsound.audio.pulse.PulseDeviceReading
import dev.hivens.libsound.audio.pulse.PulseDeviceServer
import dev.hivens.libsound.audio.pulse.PulseDeviceUndo
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * What goes back on a device, on which port and in which order.
 *
 * Against a model of a server, because a null sink has neither ports nor
 * profiles and that is all a test run has. The model is of both servers. What
 * PulseAudio does before it answers, PipeWire's session manager does a moment
 * after, and most of what can go wrong here goes wrong in that moment. So the
 * application below never waits between two calls.
 */
class PulseDeviceUndoTest {

    @Test
    fun `every value goes back on its own port, whatever was changed first`() {
        val orders = mapOf<String, Scene.() -> Unit>(
            "port, volume" to { port(HEADPHONES); volume(5) },
            "volume, port" to { volume(5); port(HEADPHONES) },
            "volume, port, volume" to { volume(5); port(HEADPHONES); volume(6) },
            "port, mute" to { port(HEADPHONES); mute(true) },
            "mute, port, volume" to { mute(true); port(LINE_OUT); volume(5) },
        )
        for ((order, change) in orders) for (atOnce in listOf(true, false)) onBoth("$order, at once: $atOnce") {
            change()
            if (!atOnce) server.settle()
            undo.putBack()
            everythingShouldBeAsFound()
        }
    }

    @Test
    fun `a port that was left again keeps its record until the device is on it again`() = onBoth {
        port(HEADPHONES)
        volume(5)
        port(SPEAKER)
        volume(6)

        undo.putBack()
        server.settle()
        server.remembered(SINK, SPEAKER) shouldBe server.found(SINK, SPEAKER)
        undo.outstanding shouldBe 1

        person { setPort(SINK, HEADPHONES) }
        undo.putBack()
        person { setPort(SINK, SPEAKER) }
        everythingShouldBeAsFound()
    }

    @Test
    fun `a port that was only passed through keeps its record until the device is on it again`() = onBoth {
        port(HEADPHONES)
        volume(5)
        server.settle()
        port(LINE_OUT)
        volume(6)

        undo.putBack()
        server.settle()
        server.portOf(SINK) shouldBe SPEAKER
        server.remembered(SINK, LINE_OUT) shouldBe server.found(SINK, LINE_OUT)
        // Nothing was sent through the headphones to get at them.
        server.remembered(SINK, HEADPHONES)?.volume shouldBe 5
        undo.outstanding shouldBe 1

        person { setPort(SINK, HEADPHONES) }
        undo.putBack()
        person { setPort(SINK, SPEAKER) }
        everythingShouldBeAsFound()
    }

    @Test
    fun `a port a person has moved to is left alone, and the value waits for its own`() = onBoth {
        volume(5)
        person { setPort(SINK, HEADPHONES) }

        undo.putBack()
        server.settle()
        server.portOf(SINK) shouldBe HEADPHONES
        server.volumeOf(SINK) shouldBe server.found(SINK, HEADPHONES).volume

        person { setPort(SINK, SPEAKER) }
        undo.putBack()
        everythingShouldBeAsFound()
    }

    @Test
    fun `a person's port after one of ours keeps the volume it has`() = onBoth {
        port(HEADPHONES)
        volume(5)
        person { setPort(SINK, LINE_OUT) }

        undo.putBack()
        server.settle()
        server.portOf(SINK) shouldBe SPEAKER
        server.remembered(SINK, LINE_OUT) shouldBe server.found(SINK, LINE_OUT)
        server.volumeOf(SINK) shouldBe server.found(SINK, SPEAKER).volume
        undo.outstanding shouldBe 1
    }

    @Test
    fun `what was set under each profile goes back under it, and the devices that return are waited for`() = onBoth {
        volume(5)
        port(HEADPHONES)
        volume(7)
        server.settle()
        profile(HDMI)
        server.settle()
        volume(6, HDMI_SINK)

        undo.putBack()
        server.profileOf(CARD) shouldBe STEREO
        everythingShouldBeAsFound()
    }

    @Test
    fun `a port changed under another profile goes back before that profile is left`() = onBoth {
        profile(DUPLEX)
        server.settle()
        port(HEADPHONES)
        volume(5)

        undo.putBack()
        everythingShouldBeAsFound()
        // Which PipeWire remembers for every profile on its own.
        person { setProfile(CARD, DUPLEX) }
        server.portOf(SINK) shouldBe SPEAKER
    }

    @Test
    fun `the two sides of a bluetooth headset keep their own volumes`() = onBoth {
        val playback = server.headset(A2DP)
        val call = server.headset(HFP)
        volume(5, playback)
        profile(HFP, HEADSET)
        server.settle()
        volume(6, call)

        undo.putBack()
        server.profileOf(HEADSET) shouldBe A2DP
        everythingShouldBeAsFound()
    }

    @Test
    fun `a volume goes back under a profile somebody else chose, and ours is never taken for the one found`() = onBoth {
        volume(5)
        person { setProfile(CARD, DUPLEX) }
        volume(6)

        undo.putBack()
        server.profileOf(CARD) shouldBe DUPLEX
        everythingShouldBeAsFound()
    }

    @Test
    fun `a port the server chose for another profile is not ours to change`() {
        onServer(Kind.PIPEWIRE) {
            port(HEADPHONES)
            person { setProfile(CARD, DUPLEX); pause(SECOND); setPort(SINK, LINE_OUT) }
            undo.putBack()
            server.settle()
            server.portOf(SINK) shouldBe LINE_OUT

            // And the one we did change goes back once its profile is there.
            person { setProfile(CARD, STEREO) }
            undo.putBack()
            server.settle()
            server.portOf(SINK) shouldBe SPEAKER
        }
        onServer(Kind.PULSEAUDIO) {
            // The same device, carried over with the port we put it on.
            port(HEADPHONES)
            person { setProfile(CARD, DUPLEX) }
            undo.putBack()
            everythingShouldBeAsFound()
        }
    }

    @Test
    fun `a device that is away keeps its record until it is back`() = onBoth {
        volume(5)
        mute(true)
        server.unplug(SINK)
        undo.putBack()
        undo.outstanding shouldBe 2

        server.plugIn(SINK)
        undo.putBack()
        undo.outstanding shouldBe 0
        everythingShouldBeAsFound()
    }

    @Test
    fun `a refusal keeps the record`() = onBoth {
        port(HEADPHONES)
        volume(5)
        server.refuses = true
        undo.putBack()
        undo.outstanding shouldBe 2

        server.refuses = false
        undo.putBack()
        everythingShouldBeAsFound()
    }

    @Test
    fun `a device that never returns with its profile is given up on`() = onBoth {
        volume(5)
        profile(HDMI)
        server.settle()
        server.unplug(SINK)
        val before = server.nanoTime()
        undo.putBack()
        val seconds = (server.nanoTime() - before) / 1e9
        withClue("a restore took $seconds seconds") { (seconds < 5) shouldBe true }
        server.profileOf(CARD) shouldBe STEREO
        undo.outstanding shouldBe 1
    }

    @Test
    fun `only a device that has just moved is waited for`() = onBoth {
        fun tookNanos(change: () -> Unit): Long {
            val before = server.nanoTime()
            change()
            return server.nanoTime() - before
        }
        (tookNanos { volume(5) } < PulseDeviceUndo.SETTLE_NANOS) shouldBe true
        port(HEADPHONES)
        (tookNanos { volume(6) } >= PulseDeviceUndo.SETTLE_NANOS) shouldBe true
        (tookNanos { volume(7) } < PulseDeviceUndo.SETTLE_NANOS) shouldBe true
    }

    private fun onBoth(what: String = "", test: Scene.() -> Unit) = Kind.entries.forEach { onServer(it, what, test) }

    private fun onServer(kind: Kind, what: String = "", test: Scene.() -> Unit) =
        withClue("$kind $what") { Scene(kind).test() }

    /** An application making changes through the class under test, and a person making them beside it. */
    private class Scene(kind: Kind) {
        val server = ModelServer(kind)
        val undo = PulseDeviceUndo(server).apply { server.readings().forEach(::knownFromBefore) }

        fun volume(level: Int, device: String = SINK) {
            undo.beforeVolume(device)
            server.setVolume(device, byteArrayOf(level.toByte())) shouldBe true
        }

        fun mute(muted: Boolean, device: String = SINK) {
            undo.beforeMute(device)
            server.setMuted(device, muted) shouldBe true
        }

        fun port(port: String, device: String = SINK) = undo.changePort(device, port) shouldBe true

        fun profile(profile: String, card: String = CARD) = undo.changeProfile(card, profile) shouldBe true

        fun person(change: ModelServer.() -> Unit) {
            server.settle()
            server.change()
            server.settle()
        }

        fun everythingShouldBeAsFound() {
            server.settle()
            undo.outstanding shouldBe 0
            server.everythingRemembered() shouldBe server.everythingFound()
            server.readings().forEach { now ->
                withClue("${now.device} on ${now.port}") {
                    now.volume?.single()?.toInt() shouldBe server.found(now.device, now.port).volume
                    now.muted shouldBe server.found(now.device, now.port).muted
                }
            }
            server.portOf(SINK) shouldBe SPEAKER
        }
    }

    private enum class Kind { PULSEAUDIO, PIPEWIRE }

    private data class Setting(val volume: Int, val muted: Boolean)

    /** A device as one profile offers it. */
    private class Offer(val device: String, val ports: List<String>)

    private class Card(val index: Int, val profiles: Map<String, List<Offer>>, var active: String)

    private class Device(val name: String, val index: Int, val card: Card, var port: String, var setting: Setting) {
        /** False while the session manager has yet to choose a port, and what is written then is lost. */
        var routed = true
    }

    /**
     * Two cards, and the ways the two servers keep a volume for each port.
     *
     * PulseAudio has done it all when it answers: a write is remembered for
     * the port, and a new port has the volume remembered for it. A device two
     * profiles share is carried from one to the other. On PipeWire the device
     * has one volume, which it takes along to the new port. The session
     * manager notes what a port is at, and gives a new port its own volume,
     * only [NOTICE] later. A change of profile takes the devices away and
     * brings new ones, with the port it remembers for that profile.
     */
    private class ModelServer(private val kind: Kind) : PulseDeviceServer {
        private val stereo = listOf(Offer(SINK, listOf(SPEAKER, HEADPHONES, LINE_OUT)))
        private val cards = mapOf(
            CARD to Card(
                7, mapOf(STEREO to stereo, DUPLEX to stereo, HDMI to listOf(Offer(HDMI_SINK, listOf("hdmi")))), STEREO,
            ),
            HEADSET to Card(
                8,
                mapOf(
                    A2DP to listOf(Offer(headset(A2DP), listOf("headset-output"))),
                    HFP to listOf(Offer(headset(HFP), listOf("headset-hf-output"))),
                ),
                A2DP,
            ),
        )

        private val original: Map<Pair<String, String>, Setting> = mapOf(
            (SINK to SPEAKER) to Setting(40, false),
            (SINK to HEADPHONES) to Setting(100, false),
            (SINK to LINE_OUT) to Setting(70, true),
            (HDMI_SINK to "hdmi") to Setting(80, false),
            (headset(A2DP) to "headset-output") to Setting(60, false),
            (headset(HFP) to "headset-hf-output") to Setting(90, false),
        )
        private val memory = original.toMutableMap()
        private val chosenPorts = mutableMapOf<String, String>()
        private val live = mutableMapOf<String, Device>()
        private val unplugged = mutableSetOf<String>()

        private var clock = 0L
        private val later = mutableListOf<Pair<Long, () -> Unit>>()
        private var lastIndex = 100

        var refuses = false

        init {
            cards.values.forEach { card -> card.profiles.getValue(card.active).forEach { create(it, card) } }
        }

        /** PulseAudio names the device after the profile, and PipeWire has one name and two ports. */
        fun headset(profile: String): String = if (kind == Kind.PULSEAUDIO) "headset.$profile" else "headset"

        fun settle() = pause(SECOND)
        fun readings(): List<PulseDeviceReading> = live.values.map(::reading)
        fun portOf(device: String): String = live.getValue(device).port
        fun volumeOf(device: String): Int = live.getValue(device).setting.volume
        fun profileOf(card: String): String = cards.getValue(card).active
        fun found(device: String, port: String?): Setting = original.getValue(device to port.orEmpty())
        fun remembered(device: String, port: String): Setting? = memory[device to port]
        fun everythingFound(): Map<Pair<String, String>, Setting> = original
        fun everythingRemembered(): Map<Pair<String, String>, Setting> = memory.toMap()

        fun unplug(device: String) {
            settle()
            unplugged += device
            live.remove(device)
        }

        fun plugIn(device: String) {
            unplugged -= device
            val card = cards.values.first { card -> card.profiles.getValue(card.active).any { it.device == device } }
            create(card.profiles.getValue(card.active).first { it.device == device }, card)
        }

        override fun read(device: String): PulseDeviceReading? {
            pause(ROUND_TRIP)
            return live[device]?.let(::reading)
        }

        override fun activeProfiles(): Map<Int, PulseCardProfile> {
            pause(ROUND_TRIP)
            return cards.entries.associate { (name, card) -> card.index to PulseCardProfile(name, card.active) }
        }

        override fun setVolume(device: String, volume: ByteArray): Boolean =
            write(device) { it.copy(volume = volume.single().toInt()) }

        override fun setMuted(device: String, muted: Boolean): Boolean = write(device) { it.copy(muted = muted) }

        private fun write(device: String, change: (Setting) -> Setting): Boolean {
            pause(ROUND_TRIP)
            val target = live[device] ?: return false
            if (refuses) return false
            if (!target.routed) return true
            target.setting = change(target.setting)
            val port = target.port
            whenNoticed(target) { if (target.port == port) memory[device to port] = target.setting }
            return true
        }

        override fun setPort(device: String, port: String): Boolean {
            pause(ROUND_TRIP)
            val target = live[device] ?: return false
            if (refuses || target.port == port) return !refuses
            target.port = port
            whenNoticed(target) {
                if (target.port != port) return@whenNoticed
                chosenPorts[choiceKey(target)] = port
                memory[device to port]?.let { target.setting = it }
            }
            return true
        }

        override fun setProfile(card: String, profile: String): Boolean {
            pause(ROUND_TRIP)
            val changed = cards.getValue(card)
            if (refuses || changed.active == profile) return !refuses
            val before = live.values.filter { it.card === changed }
            changed.active = profile
            val offers = changed.profiles.getValue(profile)
            if (kind == Kind.PULSEAUDIO) {
                before.filter { old -> offers.none { it.device == old.name } }.forEach { live.remove(it.name) }
                offers.filter { it.device !in live }.forEach { create(it, changed) }
                return true
            }
            before.forEach { it.routed = false }
            after(LINGER) { before.forEach { old -> if (live[old.name] === old) live.remove(old.name) } }
            after(RETURN) {
                if (changed.active != profile) return@after
                offers.forEach { offer ->
                    val fresh = create(offer, changed) ?: return@forEach
                    // Listed with the first port and no volume of its own yet.
                    val setting = fresh.setting
                    val port = fresh.port
                    fresh.routed = false
                    fresh.port = offer.ports.first()
                    fresh.setting = Setting(1, false)
                    after(NOTICE) {
                        fresh.routed = true
                        fresh.port = port
                        fresh.setting = setting
                    }
                }
            }
            return true
        }

        private fun create(offer: Offer, card: Card): Device? {
            if (offer.device in unplugged) return null
            val device = Device(offer.device, ++lastIndex, card, offer.ports.first(), Setting(1, false))
            device.port = chosenPorts[choiceKey(device)] ?: offer.ports.first()
            device.setting = memory.getValue(device.name to device.port)
            live[offer.device] = device
            return device
        }

        /** PipeWire remembers a port for each profile, and PulseAudio one for the device. */
        private fun choiceKey(device: Device): String =
            if (kind == Kind.PULSEAUDIO) device.name else "${device.name} under ${device.card.active}"

        private fun reading(device: Device) = PulseDeviceReading(
            device.name, device.index, device.port, device.card.index,
            byteArrayOf(device.setting.volume.toByte()), device.setting.muted,
        )

        override fun refusal(): String = "refused by the test"

        override fun <T> exclusively(body: () -> T): T = body()

        override fun nanoTime(): Long = clock

        override fun pause(nanos: Long) {
            val until = clock + nanos
            while (true) {
                val next = later.filter { it.first <= until }.minByOrNull { it.first } ?: break
                later.remove(next)
                clock = maxOf(clock, next.first)
                next.second()
            }
            clock = until
        }

        private fun after(nanos: Long, action: () -> Unit) {
            later += (clock + nanos) to action
        }

        /** Before the answer on PulseAudio, and some time after it on PipeWire. */
        private fun whenNoticed(device: Device, action: () -> Unit) {
            if (kind == Kind.PULSEAUDIO) action() else after(NOTICE) { if (live[device.name] === device) action() }
        }
    }

    private companion object {
        const val CARD = "card"
        const val STEREO = "stereo"
        const val DUPLEX = "stereo and microphone"
        const val HDMI = "hdmi"
        const val SINK = "sink"
        const val HDMI_SINK = "hdmi sink"
        const val SPEAKER = "speaker"
        const val HEADPHONES = "headphones"
        const val LINE_OUT = "line out"
        const val HEADSET = "headset card"
        const val A2DP = "a2dp"
        const val HFP = "hfp"

        const val SECOND = 1_000_000_000L
        const val ROUND_TRIP = 1_000_000L

        /** What the session manager takes to act on a change. */
        const val NOTICE = 60_000_000L

        /** How long the devices of the old profile are still listed. */
        const val LINGER = 20_000_000L

        /** When the devices of the new one are. */
        const val RETURN = 700_000_000L
    }
}
