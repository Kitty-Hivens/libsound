package dev.hivens.libsound.session

import dev.hivens.libsound.SessionCommand
import dev.hivens.libsound.dbus.DBusSymbols
import dev.hivens.libsound.session.mpris.Mpris
import dev.hivens.libsound.session.mpris.MprisReader
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * A player that is not running stays that way, whatever the reader asks of it.
 *
 * The bus starts the owner of a name that has a service file, so this needs a
 * bus that knows such a file. It runs one of its own, whose only service is a
 * script that leaves a mark, and the mark is what is asserted on. libdbus reads
 * the address once per process, so the reader runs in a second JVM.
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ReaderActivationTest {

    @TempDir
    lateinit var dir: File

    private var daemon: Process? = null
    private lateinit var address: String
    private lateinit var mark: File

    @BeforeEach
    fun startBus() {
        val libdbus = DBusSymbols.loadOrNull()
        libdbus?.close()
        SessionTestGate.require("dbus", libdbus != null, "libdbus not loadable")
        SessionTestGate.require("dbus", runs("dbus-daemon", "--version"), "dbus-daemon not installed")
        SessionTestGate.require("dbus", runs("gdbus", "--version"), "gdbus not installed")

        mark = File(dir, "started")
        val services = File(dir, "services").apply { mkdirs() }
        // It fails after leaving the mark, so whoever asked hears at once
        // instead of waiting for a name nobody is going to claim.
        File(services, "$PLAYER.service").writeText(
            """
            [D-BUS Service]
            Name=$PLAYER
            Exec=/bin/sh -c "echo started > '${mark.path}'; exit 1"
            """.trimIndent() + "\n",
        )
        val config = File(dir, "bus.conf")
        config.writeText(
            """
            <!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN"
             "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
            <busconfig>
              <type>session</type>
              <listen>unix:tmpdir=/tmp</listen>
              <servicedir>${services.path}</servicedir>
              <policy context="default">
                <allow send_destination="*"/>
                <allow receive_sender="*"/>
                <allow own="*"/>
              </policy>
            </busconfig>
            """.trimIndent(),
        )
        val started = ProcessBuilder("dbus-daemon", "--config-file=${config.path}", "--nofork", "--print-address=1")
            .redirectError(File(dir, "bus.log"))
            .start()
        daemon = started
        address = checkNotNull(started.inputStream.bufferedReader().readLine()) {
            "the bus did not come up: ${File(dir, "bus.log").readText()}"
        }
    }

    @AfterEach
    fun stopBus() {
        daemon?.destroy()
        daemon?.waitFor(5, TimeUnit.SECONDS)
        daemon = null
    }

    @Test
    fun `a command to a player that is not running does not start it`() {
        val out = onThatBus(
            File(System.getProperty("java.home"), "bin/java").path,
            "--enable-native-access=ALL-UNNAMED",
            "-cp", System.getProperty("java.class.path"),
            "dev.hivens.libsound.session.ReaderActivationTestKt", PLAYER,
        )
        withClue(out) { ("play=false volume=false" in out) shouldBe true }
        withClue("the player was started: $out") { mark.exists() shouldBe false }

        // And this bus does start it for a caller that says nothing about it,
        // without which the assertion above would hold on any bus at all.
        onThatBus(
            "gdbus", "call", "--session", "--dest", PLAYER, "--object-path", Mpris.OBJECT_PATH,
            "--method", "${Mpris.PLAYER_INTERFACE}.Play",
        )
        mark.exists() shouldBe true
    }

    private fun onThatBus(vararg command: String): String {
        val builder = ProcessBuilder(*command).redirectErrorStream(true)
        builder.environment()["DBUS_SESSION_BUS_ADDRESS"] = address
        val process = builder.start()
        val out = process.inputStream.readAllBytes().decodeToString()
        process.waitFor(10, TimeUnit.SECONDS)
        return out
    }

    private fun runs(vararg command: String): Boolean = runCatching {
        ProcessBuilder(*command).redirectErrorStream(true).start().waitFor(5, TimeUnit.SECONDS)
    }.getOrDefault(false)

    private companion object {
        const val PLAYER = "${Mpris.BUS_NAME_PREFIX}libsoundAsleep"
    }
}

/** The reader, asked for a method and for a property of a player nobody is running. */
fun main(args: Array<String>) {
    val reader = MprisReader.openOrNull()
    if (reader == null) {
        println("no session bus reachable")
        exitProcess(1)
    }
    reader.use {
        val play = it.control(args[0], SessionCommand.Play)
        val volume = it.control(args[0], SessionCommand.SetVolume(0.5))
        println("play=$play volume=$volume")
    }
}
