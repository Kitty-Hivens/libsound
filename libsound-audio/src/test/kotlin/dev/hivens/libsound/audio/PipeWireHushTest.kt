package dev.hivens.libsound.audio

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.VolumeMixer
import dev.hivens.libsound.audio.pipewire.PipeWireBackend
import dev.hivens.libsound.audio.pipewire.PipeWireMixer

class PipeWireHushTest : MixerHushContract() {

    override val gate = "pipewire"

    override fun openMixer(applicationName: String): VolumeMixer? = PipeWireMixer.openOrNull(applicationName)

    override fun openBackend(applicationName: String): AudioBackend? = PipeWireBackend.connectOrNull(applicationName)
}
