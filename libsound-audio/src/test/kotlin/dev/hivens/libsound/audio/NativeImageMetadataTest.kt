package dev.hivens.libsound.audio

import dev.hivens.libsound.testing.NativeImageMetadata
import dev.hivens.libsound.testing.UpcallTarget as RenderTarget
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * Keeps this module's shipped native-image metadata in step with its code.
 *
 * Nothing in this module can be inferred by a native image's analysis: a
 * library symbol is bound from a descriptor built at runtime, a proxy or a
 * vtable method is an address read at the moment of the call, and an upcall
 * target is found by name. So a shape or a method the shipped file is missing
 * is a call that aborts in a consumer's binary while working on every JVM,
 * which is the one kind of defect no suite here can meet.
 *
 * This renders the file from [ForeignSurface], which is what the code binds
 * from, plus the JDK entries the JavaSound fallback needs, which only a
 * tracing agent can know and which are checked in beside this test. It fails
 * when the committed file differs.
 *
 * To regenerate: `LIBSOUND_WRITE_NATIVE_METADATA=1 ./gradlew :libsound-audio:test
 * --tests '*NativeImageMetadataTest'`.
 *
 * It renders on any machine, with no sound server and no libraries loaded,
 * which is what the recording it replaced could not do: this module has four
 * backends and no machine reaches more than three.
 */
class NativeImageMetadataTest {

    @Test
    fun `the shipped metadata matches the code`() {
        val (reflection, resources) = javaSoundEntries()
        val expected = NativeImageMetadata.render(
            downcalls = ForeignSurface.DOWNCALLS,
            upcalls = ForeignSurface.UPCALLS.map { RenderTarget(it.owner, it.method, it.descriptor) },
            variadicDowncalls = ForeignSurface.VARIADIC_DOWNCALLS,
            reflection = reflection,
            resources = resources,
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
            .filter { it.extension == "kt" && it.name != "UpcallTarget.kt" && ".upcallStub(" in it.readText() }
            .map { it.name }
            .toList()
        offenders shouldBe emptyList()
    }

    @Test
    fun `nothing links a downcall outside the loaders and the shaped handles`() {
        // Downcalls is the one place a handle is linked for a shape rather than
        // for an address, and the four loaders are where a symbol is bound.
        // Everything else calls through one of them, with a declared shape.
        val binders = File("src/main/kotlin").walkTopDown()
            .filter { it.extension == "kt" && ".downcallHandle(" in it.readText() }
            .map { it.name }
            .toSortedSet()
        binders shouldBe sortedSetOf(
            "CoreAudioLibrary.kt", "Downcalls.kt", "PipeWireLibrary.kt", "PulseLibrary.kt",
            "RealtimeThreads.kt", "WasapiCom.kt",
            // The mixer reaches two kernel32 calls of its own, for the name
            // behind a session, with shapes WasapiShapes declares.
            "WasapiMixer.kt",
        )
    }

    /** The two sections of the checked-in JDK list, one entry per line. */
    private fun javaSoundEntries(): Pair<List<String>, List<String>> {
        val text = javaClass.getResource("/native-image/javasound-entries.txt")?.readText()
            ?: error("javasound-entries.txt is missing from the test resources")
        val sections = mutableMapOf<String, MutableList<String>>()
        var current: MutableList<String>? = null
        for (line in text.lines()) {
            when {
                line.isBlank() || line.startsWith("#") -> Unit
                line == "REFLECTION" || line == "RESOURCES" -> current = sections.getOrPut(line) { mutableListOf() }
                else -> current?.add(line) ?: error("an entry before any section: $line")
            }
        }
        return sections["REFLECTION"].orEmpty() to sections["RESOURCES"].orEmpty()
    }

    private companion object {
        const val METADATA_PATH =
            "src/main/resources/META-INF/native-image/dev.hivens/libsound-audio/reachability-metadata.json"
    }
}
