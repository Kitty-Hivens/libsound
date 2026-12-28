package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.MediaRole
import dev.hivens.libsound.VolumeGroup
import dev.hivens.libsound.VolumeMixer
import dev.hivens.libsound.audio.pipewire.PipeWireBackend
import dev.hivens.libsound.audio.pulse.PulseBackend
import dev.hivens.libsound.audio.pulse.PulseMixer
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test

class PulseHushTest : MixerHushContract() {

    override val gate = "pulse"

    override fun openMixer(applicationName: String): VolumeMixer? = PulseMixer.openOrNull(applicationName)

    override fun openBackend(applicationName: String): AudioBackend? = PulseBackend.connectOrNull(applicationName)

    @Test
    fun `music played on the graph itself is turned down by the mixer over libpulse, which is what a desktop has`() {
        Assumptions.assumeTrue(
            AudioTestGate.isRequired("pipewire-capture"),
            "records a device this case makes; name pipewire-capture to run it",
        )
        val backend = checkNotNull(PipeWireBackend.connectOrNull(run)) { "this server is not PipeWire" }
        val bus = checkNotNull(mixer.createVirtualSink("libsound_hush_graph_${System.nanoTime()}"))
        Playing(backend, bus, VolumeGroup("music", "Music $run")).use {
            Ear(bus, "$run ear").use { ear ->
                ear.shouldHear(LOUD)
                val hush = mixer.hush(MediaRole.MUSIC)
                ear.shouldHear(0.0)
                PulseRow.playing(run).channelsShouldSettleAt(FULL, FULL)
                hush.close()
                ear.shouldHear(LOUD)
            }
        }
        backend.close()
    }
}
