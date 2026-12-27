package dev.hivens.libsound

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class VolumeGroupTest {

    @Test
    fun `a group has something to be filed under and something to be called`() {
        shouldThrow<IllegalArgumentException> { VolumeGroup(id = " ", name = "Music") }
        shouldThrow<IllegalArgumentException> { VolumeGroup(id = "music", name = "") }
    }

    @Test
    fun `a sink is in no group unless it says so`() {
        SinkConfig(applicationName = "Example").volumeGroup shouldBe null
    }
}
