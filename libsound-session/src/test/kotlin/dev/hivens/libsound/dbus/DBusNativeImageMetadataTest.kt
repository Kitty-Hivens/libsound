package dev.hivens.libsound.dbus

import dev.hivens.libsound.testing.NativeImageMetadata
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Keeps the bus module's shipped native-image metadata in step with its code.
 *
 * A native image resolves only the foreign calls registered at build time, and
 * every downcall here is linked from a descriptor built at runtime, so a shape
 * added to the load set without updating the file fails in a consumer's image
 * and nowhere else. This renders the file from [ForeignSurface], which is the
 * same declaration the code binds from, and fails when the committed file
 * differs.
 *
 * To regenerate: `LIBSOUND_WRITE_NATIVE_METADATA=1 ./gradlew :libsound-session:test
 * --tests '*DBusNativeImageMetadataTest'`.
 *
 * It renders without loading libdbus, so it says the same thing on every
 * machine. That is the half the tracing agent cannot do: a recording holds what
 * the machine that ran it reached.
 *
 * In this module because the bus module has no test source set, for the reason
 * its build file gives.
 */
class DBusNativeImageMetadataTest {

    @Test
    fun `the shipped metadata matches the code`() {
        val expected = NativeImageMetadata.render(
            downcalls = ForeignSurface.DOWNCALLS,
            upcalls = emptyList(),
        )
        val file = File(METADATA_PATH)
        if (System.getenv("LIBSOUND_WRITE_NATIVE_METADATA") == "1") {
            file.parentFile.mkdirs()
            file.writeText(expected)
        }
        check(file.exists()) { "$METADATA_PATH is missing, regenerate it (see the class KDoc)" }
        // A checkout on Windows may have turned the line endings into CRLF.
        file.readText().replace("\r\n", "\n") shouldBe expected
    }

    @Test
    fun `nothing in the module binds a downcall outside the declared sets`() {
        // The file is rendered from those sets. A handle bound anywhere else
        // would carry a shape nothing registers.
        val binders = File("../libsound-dbus/src/main/kotlin").walkTopDown()
            .filter { it.extension == "kt" && ".downcallHandle(" in it.readText() }
            .map { it.name }
            .toSortedSet()
        binders shouldBe sortedSetOf("DBusSymbols.kt", "LoopWakeup.kt")
    }

    @Test
    fun `the module installs no upcall at all`() {
        // Said in the KDoc of DBusSymbols and worth a test: an upcall stub here
        // would be a callable pointer handed to libdbus, with the arena
        // lifetime that comes with it, and it would be missing from the file.
        val offenders = File("../libsound-dbus/src/main/kotlin").walkTopDown()
            .filter { it.extension == "kt" && ".upcallStub(" in it.readText() }
            .map { it.name }
            .toList()
        offenders shouldBe emptyList()
    }

    private companion object {
        const val METADATA_PATH =
            "../libsound-dbus/src/main/resources/META-INF/native-image/dev.hivens/libsound-dbus/reachability-metadata.json"
    }
}
