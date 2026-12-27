package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.CardId
import dev.hivens.libsound.DeviceId
import dev.hivens.libsound.VolumeMixer
import dev.hivens.libsound.audio.pulse.PulseBackend
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * The devices themselves, and never anybody else's.
 *
 * Every write in this file lands on a device this process created and removes,
 * for the reason the mixer suite gives about streams: a suite that turned the
 * developer's speakers down would be correct and unforgivable. The read-only
 * assertions are made against whatever the machine has.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PulseDeviceControlTest {

    /**
     * A name no earlier test has used, and the reason is the desktop rather
     * than tidiness.
     *
     * WirePlumber remembers a device's volume and mute against its node name
     * and applies them again when a node with that name appears. A suite that
     * reused one would be racing that restore: the volume set here would land,
     * and a moment later the session manager would put its own remembered value
     * back. Measured, in `~/.local/state/wireplumber/stream-properties`, after
     * this failed once in a full run and never once on its own.
     *
     * JUnit builds one instance per test, so this is per test as well as per
     * process.
     */
    private val name = "libsound_test_sink_${ProcessHandle.current().pid()}_${System.nanoTime()}"

    private var backend: AudioBackend? = null
    private var mixer: VolumeMixer? = null

    @BeforeEach
    fun open() {
        backend = PulseBackend.connectOrNull("libsound device test")
        AudioTestGate.require("pulse", backend != null, "no PulseAudio or PipeWire server")
        mixer = VolumeMixers.open("libsound device test")
        AudioTestGate.require("pulse", mixer != null, "no mixer available")
    }

    @AfterEach
    fun close() {
        // The mixer's close removes what it created, which is also the
        // obligation under test: nothing this suite makes may outlive it.
        mixer?.let { runCatching { it.close() } }
        backend?.let { runCatching { it.close() } }
        mixer = null; backend = null
    }

    private fun devices() = checkNotNull(backend).devices()

    /**
     * Poll until [condition] holds, or give up.
     *
     * The control calls wait for the server's own answer, so a change is
     * applied by the time they return. What is not immediate is the change
     * reaching another connection: this reads the device list through the
     * backend while the change was made through the mixer, and on a graph
     * server the node's own state settles a moment later. Polling is what makes
     * that a wait rather than a flake on a loaded machine.
     */
    private fun eventually(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + SETTLE_TIMEOUT_NANOS
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(SETTLE_POLL_MILLIS)
        }
        // What the devices actually looked like when the wait ran out. A bare
        // "it never happened" sends whoever reads the failure back to the
        // machine to ask the question again, and on a graph server the answer
        // may not be there any more by then.
        val seen = (devices() + checkNotNull(backend).captureDevices()).joinToString("\n") {
            "  ${it.id} volume=${it.volume} muted=${it.muted} suspended=${it.isSuspended}"
        }
        val pactl = runCatching {
            ProcessBuilder("pactl", "list", "sinks").redirectErrorStream(true).start()
                .inputStream.readAllBytes().decodeToString()
                .split("Sink #").firstOrNull { it.contains(name) } ?: "(not listed)"
        }.getOrDefault("(pactl absent)")
        throw AssertionError("the server never reported: $what\nwhat it did report:\n$seen\npactl:\n$pactl")
    }

    /** The device called [name] as `pactl` describes it, which asks the server and not this library. */
    private fun listed(): String? = PulseRow.pactl("list", "sinks").split("Sink #")
        .firstOrNull { "Name: $name\n" in it }

    /** Every channel of it, in the server's own numbers. */
    private fun levelsAre(vararg expected: Int): Boolean = PulseRow.isAt(listed().orEmpty(), *expected)

    private companion object {
        /** Generous: this is a wait for another connection to catch up, not a timeout. */
        const val SETTLE_TIMEOUT_NANOS = 5_000_000_000L
        const val SETTLE_POLL_MILLIS = 50L

        /** Long enough for the session manager to have had its say about a device that just appeared. */
        const val ADOPTION_MILLIS = 1_000L

        /** Long enough for a thread to have asked and be waiting. */
        const val TURN_MILLIS = 200L
    }

    @Test
    fun `a device reports its own volume, mute and ports`() {
        val all = devices() + checkNotNull(backend).captureDevices()
        all.isNotEmpty() shouldBe true
        // Read at oracle-derived offsets past everything this backend used to
        // read, so a wrong one shows up here as a volume outside its range or a
        // port list of nonsense rather than as a plausible label.
        all.all { it.volume != null && it.volume!! in 0f..1f } shouldBe true
        all.all { it.muted != null } shouldBe true
        all.all { device ->
            device.ports.all { it.name.isNotBlank() && it.description.isNotBlank() }
        } shouldBe true
        // The active port is one of the listed ones, or there is none at all.
        all.all { device -> device.activePort == null || device.ports.any { it.name == device.activePort } } shouldBe true
    }

    @Test
    fun `a card lists profiles, and the active one is among them`() {
        // A machine with no card at all is an ordinary answer here: a container
        // whose only device is a null sink has none, and an empty list is what
        // that looks like.
        checkNotNull(mixer).cards().forEach { card ->
            card.id.value.isNotBlank() shouldBe true
            card.profiles.all { it.name.isNotBlank() && it.description.isNotBlank() } shouldBe true
            if (card.activeProfile != null) {
                card.profiles.any { it.name == card.activeProfile } shouldBe true
            }
        }
    }

    @Test
    fun `a card profile this process changed is put back`() {
        // The obligation that was missing, and the one with the worst failure
        // when it is: a card left on a profile nobody chose is a machine whose
        // speakers have stopped working with nothing on screen to explain it,
        // and a profile is not something a person can put back from a volume
        // slider the way they can put back a volume.
        //
        // No CI row can satisfy this. Every Linux row's only device is a null
        // sink, which belongs to no card, so a runner reports an empty card
        // list. docs/TESTING.md carries it as a check for somebody with
        // hardware, which is the same place the Windows gaps live.
        val mixer = checkNotNull(mixer)
        val card = mixer.cards().firstOrNull { card ->
            card.activeProfile != null && card.profiles.count { it.available } > 1
        }
        Assumptions.assumeTrue(card != null, "no card here with a second profile to switch to")
        checkNotNull(card)

        val original = checkNotNull(card.activeProfile)
        val other = checkNotNull(card.profiles.firstOrNull { it.available && it.name != original })
        mixer.setCardProfile(card.id, other.name) shouldBe true
        eventually("card ${card.id} on ${other.name}") {
            mixer.cards().firstOrNull { it.id == card.id }?.activeProfile == other.name
        }

        mixer.restoreAll()
        eventually("card ${card.id} back on $original") {
            mixer.cards().firstOrNull { it.id == card.id }?.activeProfile == original
        }
    }

    @Test
    fun `a virtual sink appears, takes a volume, and goes away again`() {
        val mixer = checkNotNull(mixer)
        val id = mixer.createVirtualSink(name)
        checkNotNull(id) { "the server refused a null sink, which is the one module this needs" }

        val created = checkNotNull(devices().firstOrNull { it.id == id }) {
            "a device that was created should be in the device list"
        }
        // A fresh null sink starts at full volume, which is what makes the
        // change below observable rather than a coincidence.
        checkNotNull(created.volume) shouldBe 1f

        // Asked once for the server's own answer, then asked again until it
        // sticks, and the difference between the two is the point. A device
        // that has just been created is adopted by the session manager a moment
        // after it appears, and an adoption that lands after this call puts the
        // volume back to the value it decided on. Measured: both channels at
        // 100 percent on a set the server had already reported as successful.
        // What the library promises is what the server said about the request,
        // not that nobody else touches the device afterwards.
        mixer.setDeviceVolume(id, 0.4f) shouldBe true
        eventually("the device volume at 0.4") {
            mixer.setDeviceVolume(id, 0.4f)
            val volume = devices().firstOrNull { it.id == id }?.volume ?: return@eventually false
            abs(volume - 0.4f) < 0.05f
        }

        mixer.setDeviceMuted(id, true) shouldBe true
        eventually("the device muted") {
            mixer.setDeviceMuted(id, true)
            devices().firstOrNull { it.id == id }?.muted == true
        }

        // The same obligation the stream half carries, and for a stronger
        // reason: a device left quiet is the one a user blames on their
        // hardware.
        mixer.restoreAll()
        // restoreAll removes what this process created before it restores
        // anything, so the device is gone rather than merely restored.
        eventually("the device gone") { devices().none { it.id == id } }
    }

    @Test
    fun `a device goes back to what it was when it was set, not to what it was when the mixer opened`() {
        // Made by one mixer and set by another: a restore removes the devices
        // of its own first, and there would be nothing left to read.
        val id = checkNotNull(checkNotNull(mixer).createVirtualSink(name))
        Thread.sleep(ADOPTION_MILLIS)
        checkNotNull(VolumeMixers.open("libsound device test late")).use { late ->
            // What a person does in the desktop's mixer meanwhile.
            PulseRow.pactl("set-sink-volume", name, "26214")
            PulseRow.pactl("set-sink-mute", name, "1")
            eventually("the device where the person put it") { levelsAre(26214, 26214) && "Mute: yes" in listed().orEmpty() }

            late.setDeviceVolume(id, 0.9f) shouldBe true
            late.setDeviceMuted(id, false) shouldBe true
            eventually("the device where the mixer put it") { !levelsAre(26214, 26214) && "Mute: no" in listed().orEmpty() }

            late.restoreAll()
            eventually("the device back where the person put it") {
                levelsAre(26214, 26214) && "Mute: yes" in listed().orEmpty()
            }
        }
    }

    @Test
    fun `a device goes back with its balance, and as loud as it was above full`() {
        // The setters take one level up to 1.0, and what they replace need not
        // have been one: a person can have a speaker at 130 percent on the left
        // and half on the right.
        val id = checkNotNull(checkNotNull(mixer).createVirtualSink(name))
        Thread.sleep(ADOPTION_MILLIS)
        checkNotNull(VolumeMixers.open("libsound device test late")).use { late ->
            PulseRow.pactl("set-sink-volume", name, "85196", "32768")
            eventually("the device out of balance") { levelsAre(85196, 32768) }

            late.setDeviceVolume(id, 0.2f) shouldBe true
            eventually("the device quieted") { listed()?.let { !PulseRow.isAt(it, 85196, 32768) } == true }

            late.restoreAll()
            eventually("the device out of balance again") { levelsAre(85196, 32768) }
        }
    }

    @Test
    fun `a device that is away for one restore is put back by the next`() {
        // A headset that is off when a video ends. The device is loaded with
        // pactl and belongs to no mixer, so that it can go and come back.
        val mixer = checkNotNull(mixer)
        val id = DeviceId(name)
        var module = loadNullSink()
        try {
            PulseRow.pactl("set-sink-volume", name, "39322")
            PulseRow.pactl("set-sink-mute", name, "1")
            eventually("the device as a person had it") { levelsAre(39322, 39322) && "Mute: yes" in listed().orEmpty() }

            mixer.setDeviceVolume(id, 0.9f) shouldBe true
            mixer.setDeviceMuted(id, false) shouldBe true
            eventually("the device as the mixer set it") { levelsAre(63274, 63274) && "Mute: no" in listed().orEmpty() }

            PulseRow.pactl("unload-module", module)
            eventually("the device away") { listed() == null }
            mixer.restoreAll()

            // Back at whatever the server remembers of it, which is either what
            // the mixer set or full, and not what the person had.
            module = loadNullSink()
            mixer.restoreAll()
            eventually("the device as the person had it") { levelsAre(39322, 39322) && "Mute: yes" in listed().orEmpty() }
        } finally {
            PulseRow.pactl("unload-module", module)
        }
    }

    /** A null sink called [name] that no mixer owns, settled, as the index of its module. */
    private fun loadNullSink(): String {
        val module = PulseRow.pactl("load-module", "module-null-sink", "sink_name=$name").trim()
        eventually("the device pactl loaded") { listed() != null }
        Thread.sleep(ADOPTION_MILLIS)
        return module
    }

    @Test
    fun `a virtual sink is removed when the mixer closes`() {
        val id = checkNotNull(checkNotNull(mixer).createVirtualSink(name))
        devices().any { it.id == id } shouldBe true

        checkNotNull(mixer).close()
        // A device in a user's settings that nothing owns and nothing will
        // remove is the failure this obligation exists to prevent.
        eventually("the device gone") { devices().none { it.id == id } }
    }

    @Test
    fun `a name whose device somebody took away can be used again`() {
        val mixer = checkNotNull(mixer)
        val id = checkNotNull(mixer.createVirtualSink(name))
        takeAway(name)

        mixer.createVirtualSink(name) shouldBe id
        namesOnServer() shouldBe listOf(name)
    }

    @Test
    fun `a module that got the number of one of ours stays`() {
        // pipewire-pulse gives the number of a module that is gone to the next
        // one anybody loads. Under a name of its own and then under ours, which
        // is what a second program using the same name leaves here.
        val ways = mapOf<String, (VolumeMixer, DeviceId) -> Unit>(
            "removeVirtualSink" to { mixer, id -> mixer.removeVirtualSink(id) shouldBe false },
            "restoreAll" to { mixer, _ -> mixer.restoreAll() },
            "close" to { mixer, _ -> mixer.close() },
        )
        for (theirs in listOf("${name}_theirs", name)) for ((what, way) in ways) withClue("$what, $theirs") {
            checkNotNull(VolumeMixers.open("libsound device test reused")).use { late ->
                val id = checkNotNull(late.createVirtualSink(name))
                takeAway(name)
                val module = PulseRow.pactl("load-module", "module-null-sink", "sink_name=$theirs").trim()
                eventually("their device") { namesOnServer() == listOf(theirs) }
                try {
                    way(late, id)
                    // Nothing says that a device is not about to go.
                    Thread.sleep(ADOPTION_MILLIS)
                    namesOnServer() shouldBe listOf(theirs)
                } finally {
                    PulseRow.pactl("unload-module", module)
                    eventually("their device gone") { namesOnServer().isEmpty() }
                }
            }
        }
    }

    /** Unload the module of a device from outside, as `pactl` or a desktop would. */
    private fun takeAway(device: String) {
        val module = PulseRow.pactl("list", "modules", "short").lines().single { "sink_name=$device " in it }
        PulseRow.pactl("unload-module", module.substringBefore('\t'))
        eventually("$device gone") { device !in namesOnServer() }
    }

    @Test
    fun `a device asked for as the mixer closes is not made`() {
        val mixer = checkNotNull(mixer)
        // pipewire-pulse looks two seconds for a device that is not there, and
        // what is asked after it waits its turn that long.
        val held = thread { mixer.combineSinks("${name}_held", listOf(DeviceId("${name}_absent"))) }
        Thread.sleep(TURN_MILLIS)
        val late = AtomicReference<DeviceId?>()
        val asking = thread { late.set(mixer.createVirtualSink("${name}_late")) }
        Thread.sleep(TURN_MILLIS)
        mixer.close()
        held.join()
        asking.join()

        late.get() shouldBe null
        eventually("no device of this test") { namesOnServer().isEmpty() }
    }

    @Test
    fun `two devices can be played to as one`() {
        // The combined sink is a device like any other once it exists, which is
        // what makes it useful: the routing this library already has can move an
        // application into it without touching that application's settings.
        val mixer = checkNotNull(mixer)
        val first = checkNotNull(mixer.createVirtualSink("${name}_a"))
        val second = checkNotNull(mixer.createVirtualSink("${name}_b"))

        val both = checkNotNull(mixer.combineSinks("${name}_both", listOf(first, second))) {
            "the server refused module-combine-sink"
        }
        devices().any { it.id == both } shouldBe true
        mixer.removeVirtualSink(both) shouldBe true
        eventually("the combined device gone") { devices().none { it.id == both } }
    }

    @Test
    fun `a device this process did not create is not ours to remove`() {
        val existing = devices().firstOrNull() ?: return
        checkNotNull(mixer).removeVirtualSink(existing.id) shouldBe false
        // And it is still there, which is the half that would matter if the
        // check above were ever inverted.
        devices().any { it.id == existing.id } shouldBe true
    }

    @Test
    fun `a channel count is honoured or refused, never narrowed`() {
        val mixer = checkNotNull(mixer)
        // Six channels used to clamp to a table of two and hand back a stereo
        // device with a true return, so a caller found out by hearing four of
        // its channels vanish.
        val surround = checkNotNull(mixer.createVirtualSink("${name}_51", channels = 6)) {
            "a six-channel null sink is something this server can make"
        }
        eventually("a six-channel device") {
            checkNotNull(backend).devices().any { it.id == surround }
        }
        val listing = ProcessBuilder("pactl", "list", "sinks").redirectErrorStream(true).start()
            .inputStream.readAllBytes().decodeToString()
        Assumptions.assumeTrue(listing.contains(surround.value), "pactl did not list the device")
        listing.split("Sink #").first { it.contains(surround.value) }
            .contains("front-left,front-right,front-center,lfe,rear-left,rear-right") shouldBe true

        // And a count the server has no layout for is null rather than
        // something narrower wearing the name that was asked for.
        mixer.createVirtualSink("${name}_wide", channels = 9) shouldBe null
    }

    @Test
    fun `a name that would be read as more arguments is refused`() {
        val mixer = checkNotNull(mixer)
        // A module argument is a flat string of key=value pairs, so a space or a
        // quote in the name would become another argument. Refused rather than
        // escaped.
        mixer.createVirtualSink("two words") shouldBe null
        mixer.createVirtualSink("quote\"inside") shouldBe null
        mixer.createVirtualSink("") shouldBe null
    }

    @Test
    fun `a name that is taken makes no second device`() {
        // An id is a name, so two devices of one name share an id. One server
        // makes the second all the same and the other calls it something else,
        // and a caller holding the id it asked for has the wrong device on both.
        val mixer = checkNotNull(mixer)
        val id = checkNotNull(mixer.createVirtualSink(name))
        mixer.createVirtualSink(name) shouldBe null
        mixer.createVirtualSink("$name.monitor") shouldBe null
        // From a mixer that did not make it, which has only the server to ask.
        checkNotNull(VolumeMixers.open("libsound device test other")).use { other ->
            other.createVirtualSink(name) shouldBe null
        }
        namesOnServer() shouldBe listOf(name)
        // And it is free again as soon as the first is gone.
        mixer.removeVirtualSink(id) shouldBe true
        mixer.createVirtualSink(name) shouldBe id
        namesOnServer() shouldBe listOf(name)
    }

    @Test
    fun `an id is the name the device has, or there is no device`() {
        // PulseAudio takes ASCII only and would replace every other letter,
        // while pipewire-pulse keeps them. Either answer is honest, and an id
        // for a device that is called something else is not.
        val id = checkNotNull(mixer).createVirtualSink("${name}_\u0437\u0432\u0443\u043a")
        namesOnServer() shouldBe listOfNotNull(id?.value)
    }

    /** Every sink whose name begins with [name], as `pactl` lists them. */
    private fun namesOnServer(): List<String> = PulseRow.pactl("list", "sinks", "short").lines()
        .mapNotNull { it.split('\t').getOrNull(1) }.filter { it.startsWith(name) }

    @Test
    fun `control of something that is gone answers false rather than pretending`() {
        val mixer = checkNotNull(mixer)
        val absent = DeviceId("libsound_no_such_device")
        mixer.setDeviceVolume(absent, 0.5f) shouldBe false
        mixer.setDeviceMuted(absent, true) shouldBe false
        mixer.setDefaultDevice(absent) shouldBe false
        mixer.setDevicePort(absent, "any") shouldBe false
        mixer.setCardProfile(CardId("libsound_no_such_card"), "any") shouldBe false
    }
}
