package dev.hivens.libsound.session

import dev.hivens.libsound.testing.NativeImageMetadata
import dev.hivens.libsound.testing.UpcallTarget as RenderTarget
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * Keeps this module's shipped native-image metadata in step with its code.
 *
 * A native image resolves only the foreign calls and the reflective lookups
 * registered at build time. Every call here is linked from a descriptor built
 * at runtime and every upcall target is found by name, so a shape or a method
 * added without a regenerated file fails in a consumer's image and nowhere
 * here. This renders the file from [ForeignSurface], which is what the code
 * binds from, and fails when the committed file differs.
 *
 * To regenerate: `LIBSOUND_WRITE_NATIVE_METADATA=1 ./gradlew :libsound-session:test
 * --tests '*session.NativeImageMetadataTest'`.
 *
 * It renders on any machine, which is the half a tracing agent cannot do: this
 * module's calls are Windows and macOS ones, and a recording holds only what
 * the machine that ran it reached. The Linux half of the session is the bus
 * module's, and is in that jar's file rather than repeated here.
 */
class NativeImageMetadataTest {

    @Test
    fun `the shipped metadata matches the code`() {
        val expected = NativeImageMetadata.render(
            downcalls = ForeignSurface.DOWNCALLS,
            upcalls = ForeignSurface.UPCALLS.map { RenderTarget(it.owner, it.method, it.descriptor) },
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
    fun `every upcall target is a public method matching its descriptor`() {
        // The lookup that builds a stub asks for exactly this signature, and an
        // image refuses a method the metadata does not name. A Kotlin internal
        // would also be mangled out of reach, which is why the backends say in
        // a comment that these are public on purpose.
        for (target in ForeignSurface.UPCALLS) {
            val type = target.descriptor.toMethodType()
            val method = target.owner.getDeclaredMethod(target.method, *type.parameterArray())
            Modifier.isPublic(method.modifiers) shouldBe true
            method.returnType shouldBe type.returnType()
        }
    }

    @Test
    fun `nothing builds an upcall stub outside UpcallTarget`() {
        // A stub built anywhere else carries a method and a shape the rendered
        // file does not know about.
        val offenders = File("src/main/kotlin").walkTopDown()
            .filter { it.extension == "kt" && it.name != "ForeignSurface.kt" && ".upcallStub(" in it.readText() }
            .map { it.name }
            .toList()
        offenders shouldBe emptyList()
    }

    @Test
    fun `nothing links a downcall outside the declared sets`() {
        // The file is rendered from those sets, and WinRt.method is where every
        // vtable call goes, with a shape SmtcAbi names.
        val binders = File("src/main/kotlin").walkTopDown()
            .filter { it.extension == "kt" && ".downcallHandle(" in it.readText() }
            .map { it.name }
            .toSortedSet()
        binders shouldBe sortedSetOf("Objc.kt", "WinRt.kt")
    }

    private companion object {
        const val METADATA_PATH =
            "src/main/resources/META-INF/native-image/dev.hivens/libsound-session/reachability-metadata.json"
    }
}
