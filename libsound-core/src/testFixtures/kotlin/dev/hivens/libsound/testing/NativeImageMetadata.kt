package dev.hivens.libsound.testing

import java.lang.foreign.AddressLayout
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemoryLayout
import java.lang.foreign.ValueLayout

/**
 * One native call a module hands the platform a pointer to.
 *
 * A native image resolves an upcall target reflectively, so the shipped file
 * has to name the method as well as the shape. Declaring the target rather than
 * writing `upcallStub` inline is what lets a module list its upcalls without
 * running the platform code that installs them.
 */
public data class UpcallTarget(
    /** The class that declares the method, which the metadata registers for reflection. */
    public val owner: Class<*>,
    /** Its name, looked up through `MethodHandles.lookup().findVirtual`. */
    public val method: String,
    /** The shape the stub is linked at. */
    public val descriptor: FunctionDescriptor,
)

/**
 * Renders a module's `reachability-metadata.json` from what its code declares.
 *
 * Here rather than in each module's own tests because all three need the same
 * bytes out: a file one module formats differently is a file whose diff nobody
 * can read beside the other two.
 *
 * It is for this repository's metadata tests rather than for a consumer, and it
 * ships in the test fixtures only because those are the one source set every
 * module can see.
 *
 * The output is one entry per line. `json` with an indent spreads a downcall
 * shape over eight lines, and a file of fifty shapes becomes five hundred lines
 * of punctuation in which an added shape is a block rather than a line.
 */
public object NativeImageMetadata {

    /**
     * The file a module should ship.
     *
     * [downcalls] is every shape the module links a handle at, [upcalls] every
     * target it hands out. [reflection] and [resources] are entries the code
     * cannot describe, which in practice means what the JDK's own audio stack
     * needs: they are read from a checked-in list and passed through verbatim.
     */
    public fun render(
        downcalls: List<FunctionDescriptor>,
        upcalls: List<UpcallTarget>,
        variadicDowncalls: List<Pair<FunctionDescriptor, Int>> = emptyList(),
        reflection: List<String> = emptyList(),
        resources: List<String> = emptyList(),
    ): String {
        val reflectionEntries = upcallReflection(upcalls) + reflection
        val sections = buildList {
            if (reflectionEntries.isNotEmpty()) add("reflection" to reflectionEntries)
            if (resources.isNotEmpty()) add("resources" to resources.sorted())
        }
        val variadic = variadicDowncalls.map { (descriptor, from) ->
            // The option is part of how the call is linked, so an image needs
            // it beside the shape rather than instead of it.
            signature(descriptor, """"options": {"firstVariadicArg": $from}""")
        }
        val downcallEntries = (downcalls.map { signature(it) } + variadic).distinct().sorted()
        val upcallEntries = upcalls.map { signature(it.descriptor) }.distinct().sorted()

        return buildString {
            append("{\n")
            sections.forEach { (name, entries) ->
                append("  \"$name\": [\n")
                append(entries.joinToString(",\n") { "    $it" })
                append("\n  ],\n")
            }
            append("  \"foreign\": {\n")
            append("    \"downcalls\": [\n")
            append(downcallEntries.joinToString(",\n") { "      $it" })
            append("\n    ]")
            if (upcallEntries.isNotEmpty()) {
                append(",\n    \"upcalls\": [\n")
                append(upcallEntries.joinToString(",\n") { "      $it" })
                append("\n    ]")
            }
            append("\n  }\n")
            append("}\n")
        }
    }

    /**
     * One reflection entry per class, with every method of that class the
     * module hands out, because the lookup that builds a stub is a reflective
     * one and an image resolves it only for a registered method.
     */
    private fun upcallReflection(upcalls: List<UpcallTarget>): List<String> =
        upcalls.groupBy { it.owner }
            .entries
            .sortedBy { it.key.name }
            .map { (owner, targets) ->
                val methods = targets
                    .map { target ->
                        val types = target.descriptor.toMethodType().parameterList()
                            .joinToString(", ") { "\"${it.name}\"" }
                        """{"name": "${target.method}", "parameterTypes": [$types]}"""
                    }
                    .distinct()
                    .sorted()
                """{"type": "${owner.name}", "methods": [${methods.joinToString(", ")}]}"""
            }

    private fun signature(descriptor: FunctionDescriptor, options: String? = null): String {
        val returnType = descriptor.returnLayout().map(::typeName).orElse("void")
        val parameters = descriptor.argumentLayouts().joinToString(", ") { "\"${typeName(it)}\"" }
        val extra = if (options == null) "" else ", $options"
        return """{"returnType": "$returnType", "parameterTypes": [$parameters]$extra}"""
    }

    /** The names the metadata schema uses for what crosses the boundary. */
    private fun typeName(layout: MemoryLayout): String = when {
        layout is AddressLayout -> "void*"
        layout is ValueLayout -> when (layout.carrier()) {
            Int::class.javaPrimitiveType -> "jint"
            Long::class.javaPrimitiveType -> "jlong"
            Double::class.javaPrimitiveType -> "jdouble"
            Float::class.javaPrimitiveType -> "jfloat"
            Boolean::class.javaPrimitiveType -> "jboolean"
            Byte::class.javaPrimitiveType -> "jbyte"
            Short::class.javaPrimitiveType -> "jshort"
            Char::class.javaPrimitiveType -> "jchar"
            else -> error("no native-image name for $layout")
        }
        // A struct crossing by value needs an entry of its own, and nothing
        // here passes one: every call takes a pointer.
        else -> error("a struct or sequence layout in a call needs its own metadata entry: $layout")
    }
}
