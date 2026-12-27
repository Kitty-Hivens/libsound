package dev.hivens.libsound.audio

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * One node of the graph, read with `pw-dump` and moved with `pw-cli`.
 *
 * Asked of the graph and not of the mixer, which answers out of the same memory
 * a case about it has to check.
 */
internal class GraphNode private constructor(private val key: String, private val value: String) {

    /** Linear, one for each channel, in the order the node has them. */
    fun channelVolumes(): List<Float> {
        val volumes = checkNotNull(Regex("\"channelVolumes\": \\[([^\\]]*)\\]").find(dumped())) { "a node with no volumes" }
        return volumes.groupValues[1].split(',').map { it.trim().toFloat() }
    }

    fun shouldBeAt(vararg expected: Float) {
        val volumes = channelVolumes()
        withClue("the graph has $value at $volumes and not at ${expected.toList()}") {
            volumes.size shouldBe expected.size
            volumes.zip(expected.toList()).all { (found, wanted) -> abs(found - wanted) < TOLERANCE } shouldBe true
        }
    }

    /** What a person does with the balance and the mute in a mixer that has both. */
    fun setTo(muted: Boolean, vararg volumes: Float) {
        val props = "{ mute: $muted, channelVolumes: [ ${volumes.joinToString(", ")} ] }"
        run("pw-cli", "set-param", id(), "Props", props)
        shouldBeAt(*volumes)
    }

    /** Everything the graph multiplies the samples by, and whether it lets them be heard. */
    fun volumesAndMute(): List<String> =
        Regex("\"(volume|mute|channelVolumes)\": (\\[[^\\]]*]|[^,\\n]+)").findAll(dumped()).map { it.value }.toList()

    /** Where somebody asked for this stream to be, as the session manager reads it, or null where nobody did. */
    fun target(): String? = Regex("\"subject\": ${id()}, \"key\": \"target.object\"[^}]*").find(run("pw-dump"))?.value

    private fun id(): String =
        checkNotNull(Regex("\"id\": (\\d+)").find(dumped())) { "a node with no id" }.groupValues[1]

    private fun dumped(): String = run("pw-dump").split(Regex("\n  \\{\n")).single {
        "\"type\": \"PipeWire:Interface:Node\"" in it && "\"$key\": \"$value\"" in it
    }

    companion object {
        private const val TOLERANCE = 0.01f

        fun ofApplication(name: String): GraphNode = GraphNode("application.name", name)

        fun ofDevice(name: String): GraphNode = GraphNode("node.name", name)

        /**
         * Puts every stream that says [mark] anywhere about itself at full and
         * unmuted, for a test to do before it closes one it has moved.
         *
         * WirePlumber up to 0.5.14 remembers what a stream was at for every
         * application of the same role, and so for the tests that follow.
         */
        fun leaveAtFull(mark: String) {
            val streams = run("pw-dump").split(Regex("\n  \\{\n")).filter {
                "\"PipeWire:Interface:Node\"" in it && "\"media.class\": \"Stream/" in it && mark in it
            }
            streams.forEach { stream ->
                val id = checkNotNull(Regex("\"id\": (\\d+)").find(stream)) { "a node with no id" }.groupValues[1]
                val channels = Regex("\"channelVolumes\": \\[([^\\]]*)]").find(stream)
                    ?.groupValues?.get(1)?.split(',')?.count { it.isNotBlank() } ?: 0
                val sliders = if (channels == 0) "" else ", channelVolumes: [ ${List(channels) { "1.0" }.joinToString()} ]"
                run("pw-cli", "set-param", id, "Props", "{ mute: false, volume: 1.0$sliders }")
            }
            if (streams.isNotEmpty()) DesktopTools.awaitNoted()
        }
    }
}

/** The connections the server has, by the process at the other end of them. */
internal object GraphClients {

    fun ofProcess(pid: Long): Set<String> = run("pw-dump").split(Regex("\n  \\{\n"))
        .filter { "\"type\": \"PipeWire:Interface:Client\"" in it && Regex("\"pipewire.sec.pid\": \"?$pid\\b") in it }
        .map { checkNotNull(Regex("\"id\": (\\d+)").find(it)) { "a client with no id" }.groupValues[1] }
        .toSet()

    /** Has the server close one, which from the other end is the server going away. */
    fun drop(client: String) {
        run("pw-cli", "destroy", client)
    }
}

private fun run(vararg words: String): String {
    val process = ProcessBuilder(*words).redirectErrorStream(true).start()
    return process.inputStream.bufferedReader().use { it.readText() }
        .also { process.waitFor(5, TimeUnit.SECONDS) }
}
