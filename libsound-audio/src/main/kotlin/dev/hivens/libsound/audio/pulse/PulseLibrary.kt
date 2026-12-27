package dev.hivens.libsound.audio.pulse

import dev.hivens.libsound.audio.ignoringFailure
import dev.hivens.solibfinder.SoLibFinder
import dev.hivens.solibfinder.SystemLibrary
import org.slf4j.LoggerFactory
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle

/**
 * Panama bindings to `libpulse` -- only the symbols this task needs, in the
 * family's style: no general libpulse binding, no generator, small enough to
 * read in one sitting.
 *
 * The async API rather than the simple one, because the simple API offers
 * neither per-stream volume nor device selection, which are two of the three
 * reasons this backend exists.
 *
 * The library is asked for by exact soname first. The unversioned `libpulse.so`
 * symlink belongs to the `-dev` package and is absent on most machines that can
 * play audio perfectly well, and loading it by the name a developer sees would
 * make the backend unavailable exactly where it should work. Where no name
 * reaches it, as on NixOS, [SoLibFinder] looks further and logs what it tried.
 */
internal class PulseLibrary private constructor(
    val arena: Arena,
    private val handles: Map<String, MethodHandle>,
) {
    /**
     * A previously-resolved handle. Throws when the symbol was not in the load
     * set -- a programmer error, not a runtime condition to degrade on.
     */
    fun handle(name: String): MethodHandle =
        handles[name] ?: error("libpulse handle not loaded: $name. Add it to LOAD_SET.")

    fun close() {
        ignoringFailure { arena.close() }
    }

    companion object {
        /** Longer than any libpulse error string. A ceiling, not an expectation. */
        private const val STRERROR_MAX_BYTES = 4096L

        private val ADDR = ValueLayout.ADDRESS
        private val I32 = ValueLayout.JAVA_INT
        private val I64 = ValueLayout.JAVA_LONG
        private val F64 = ValueLayout.JAVA_DOUBLE

        /**
         * name -> (return layout or null for void, argument layouts).
         *
         * Roughly thirty symbols, and deliberately few. Expand deliberately:
         * every addition here is a new piece of ABI surface to keep correct.
         */
        internal val LOAD_SET: List<Triple<String, MemoryLayout?, List<MemoryLayout>>> = listOf(
            // Threaded mainloop -- the library owns its own loop thread.
            Triple("pa_threaded_mainloop_new", ADDR, emptyList()),
            Triple("pa_threaded_mainloop_free", null, listOf(ADDR)),
            Triple("pa_threaded_mainloop_start", I32, listOf(ADDR)),
            Triple("pa_threaded_mainloop_stop", null, listOf(ADDR)),
            Triple("pa_threaded_mainloop_lock", null, listOf(ADDR)),
            Triple("pa_threaded_mainloop_unlock", null, listOf(ADDR)),
            Triple("pa_threaded_mainloop_wait", null, listOf(ADDR)),
            Triple("pa_threaded_mainloop_signal", null, listOf(ADDR, I32)),
            Triple("pa_threaded_mainloop_get_api", ADDR, listOf(ADDR)),

            // Context lifecycle.
            Triple("pa_context_new", ADDR, listOf(ADDR, ADDR)),
            Triple("pa_context_set_state_callback", null, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_context_connect", I32, listOf(ADDR, ADDR, I32, ADDR)),
            Triple("pa_context_disconnect", null, listOf(ADDR)),
            Triple("pa_context_unref", null, listOf(ADDR)),
            Triple("pa_context_get_state", I32, listOf(ADDR)),
            Triple("pa_context_errno", I32, listOf(ADDR)),

            // Server introspection and events.
            Triple("pa_context_get_sink_info_list", ADDR, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_context_get_server_info", ADDR, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_context_get_module_info_list", ADDR, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_context_subscribe", ADDR, listOf(ADDR, I32, ADDR, ADDR)),
            Triple("pa_context_set_subscribe_callback", null, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_context_set_sink_input_volume", ADDR, listOf(ADDR, I32, ADDR, ADDR, ADDR)),

            // The mixer half: everyone else's streams, on the same context the
            // sink already opened and through the same introspection shape.
            Triple("pa_context_get_sink_input_info_list", ADDR, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_context_get_sink_input_info", ADDR, listOf(ADDR, I32, ADDR, ADDR)),
            Triple("pa_context_set_sink_input_mute", ADDR, listOf(ADDR, I32, I32, ADDR, ADDR)),
            Triple("pa_context_move_sink_input_by_name", ADDR, listOf(ADDR, I32, ADDR, ADDR, ADDR)),
            Triple("pa_context_get_sink_info_by_index", ADDR, listOf(ADDR, I32, ADDR, ADDR)),
            Triple("pa_proplist_gets", ADDR, listOf(ADDR, ADDR)),
            Triple("pa_sw_volume_to_linear", F64, listOf(I32)),
            Triple("pa_cvolume_max", I32, listOf(ADDR)),

            // The capture half: the same introspection shape as the sinks, one
            // facility along. pa_stream_connect_record is already bound below,
            // for the meter, which is what makes the record path the smaller
            // half of this work.
            Triple("pa_context_get_source_info_list", ADDR, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_context_get_source_info_by_index", ADDR, listOf(ADDR, I32, ADDR, ADDR)),
            Triple("pa_context_get_source_output_info_list", ADDR, listOf(ADDR, ADDR, ADDR)),
            // One stream by index, for the mixer's events: a change to one
            // stream is answered by reading that stream rather than the list.
            Triple("pa_context_get_source_output_info", ADDR, listOf(ADDR, I32, ADDR, ADDR)),
            Triple("pa_context_set_source_output_volume", ADDR, listOf(ADDR, I32, ADDR, ADDR, ADDR)),
            Triple("pa_context_set_source_output_mute", ADDR, listOf(ADDR, I32, I32, ADDR, ADDR)),
            Triple("pa_context_move_source_output_by_name", ADDR, listOf(ADDR, I32, ADDR, ADDR, ADDR)),

            // The devices themselves rather than the streams on them: the other
            // half of a mixer, and the half a shell needs to draw the panel a
            // user expects.
            Triple("pa_context_set_sink_volume_by_name", ADDR, listOf(ADDR, ADDR, ADDR, ADDR, ADDR)),
            Triple("pa_context_set_sink_mute_by_name", ADDR, listOf(ADDR, ADDR, I32, ADDR, ADDR)),
            Triple("pa_context_set_source_volume_by_name", ADDR, listOf(ADDR, ADDR, ADDR, ADDR, ADDR)),
            Triple("pa_context_set_source_mute_by_name", ADDR, listOf(ADDR, ADDR, I32, ADDR, ADDR)),
            // One device by name, for the value a setter is about to replace.
            Triple("pa_context_get_sink_info_by_name", ADDR, listOf(ADDR, ADDR, ADDR, ADDR)),
            Triple("pa_context_get_source_info_by_name", ADDR, listOf(ADDR, ADDR, ADDR, ADDR)),
            Triple("pa_context_set_default_sink", ADDR, listOf(ADDR, ADDR, ADDR, ADDR)),
            Triple("pa_context_set_default_source", ADDR, listOf(ADDR, ADDR, ADDR, ADDR)),

            // Cards, their profiles and the ports underneath: choosing
            // headphones over speakers, and the bluetooth switch between good
            // playback and a working microphone.
            Triple("pa_context_get_card_info_list", ADDR, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_context_set_card_profile_by_name", ADDR, listOf(ADDR, ADDR, ADDR, ADDR, ADDR)),
            Triple("pa_context_set_sink_port_by_name", ADDR, listOf(ADDR, ADDR, ADDR, ADDR, ADDR)),
            Triple("pa_context_set_source_port_by_name", ADDR, listOf(ADDR, ADDR, ADDR, ADDR, ADDR)),

            // Devices that do not exist in hardware. A soundboard, a separate
            // voice bus, game audio split from music: this plus the stream
            // routing that already works.
            Triple("pa_context_load_module", ADDR, listOf(ADDR, ADDR, ADDR, ADDR, ADDR)),
            Triple("pa_context_unload_module", ADDR, listOf(ADDR, I32, ADDR, ADDR)),

            // The sample cache: a short sound uploaded once and triggered by
            // name afterwards, with no stream to set up and no buffer to fill.
            Triple("pa_stream_connect_upload", I32, listOf(ADDR, I64)),
            Triple("pa_stream_finish_upload", I32, listOf(ADDR)),
            Triple("pa_context_play_sample", ADDR, listOf(ADDR, ADDR, ADDR, I32, ADDR, ADDR)),
            Triple("pa_context_remove_sample", ADDR, listOf(ADDR, ADDR, ADDR, ADDR)),
            Triple("pa_context_get_sample_info_by_name", ADDR, listOf(ADDR, ADDR, ADDR, ADDR)),

            // Peak metering: a recording stream on a sink's monitor source,
            // aimed at one sink input rather than at everything the sink plays.
            Triple("pa_stream_connect_record", I32, listOf(ADDR, ADDR, ADDR, I32)),
            Triple("pa_stream_set_monitor_stream", I32, listOf(ADDR, I32)),
            Triple("pa_stream_set_read_callback", null, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_stream_peek", I32, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_stream_drop", I32, listOf(ADDR)),

            // Stream lifecycle.
            Triple("pa_stream_new_with_proplist", ADDR, listOf(ADDR, ADDR, ADDR, ADDR, ADDR)),
            Triple("pa_stream_set_state_callback", null, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_stream_set_write_callback", null, listOf(ADDR, ADDR, ADDR)),
            // What the device did rather than what was asked for: a latency
            // target nobody can validate is a setting, not a guarantee.
            Triple("pa_stream_set_underflow_callback", null, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_stream_set_overflow_callback", null, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_stream_connect_playback", I32, listOf(ADDR, ADDR, ADDR, I32, ADDR, ADDR)),
            Triple("pa_stream_disconnect", I32, listOf(ADDR)),
            Triple("pa_stream_unref", null, listOf(ADDR)),
            Triple("pa_stream_get_state", I32, listOf(ADDR)),
            Triple("pa_stream_get_index", I32, listOf(ADDR)),
            Triple("pa_stream_get_buffer_attr", ADDR, listOf(ADDR)),

            // Stream data path and playhead.
            Triple("pa_stream_write", I32, listOf(ADDR, ADDR, I64, ADDR, I64, I32)),
            Triple("pa_stream_writable_size", I64, listOf(ADDR)),
            Triple("pa_stream_cork", ADDR, listOf(ADDR, I32, ADDR, ADDR)),
            Triple("pa_stream_flush", ADDR, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_stream_get_time", I32, listOf(ADDR, ADDR)),
            Triple("pa_stream_get_latency", I32, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_stream_update_timing_info", ADDR, listOf(ADDR, ADDR, ADDR)),

            // Proplist -- the stream's identity.
            Triple("pa_proplist_new", ADDR, emptyList()),
            Triple("pa_proplist_sets", I32, listOf(ADDR, ADDR, ADDR)),
            Triple("pa_proplist_free", null, listOf(ADDR)),

            // Volume helpers. Filling pa_cvolume by hand is possible with the
            // oracle's offsets, but the library's own setter cannot disagree
            // with the library's own layout.
            Triple("pa_cvolume_set", ADDR, listOf(ADDR, I32, I32)),
            Triple("pa_sw_volume_from_linear", I32, listOf(F64)),

            // Operations and diagnostics.
            Triple("pa_operation_unref", null, listOf(ADDR)),
            Triple("pa_strerror", ADDR, listOf(I32)),
        )

        /**
         * The shape of each symbol above, read by the module's declared surface
         * so the shipped metadata carries these calls whatever machine rendered
         * it.
         */
        val DOWNCALL_DESCRIPTORS: List<FunctionDescriptor> =
            LOAD_SET.map { (_, ret, args) -> descriptorOf(ret, args) }

        private fun descriptorOf(ret: MemoryLayout?, args: List<MemoryLayout>): FunctionDescriptor =
            if (ret == null) {
                FunctionDescriptor.ofVoid(*args.toTypedArray())
            } else {
                FunctionDescriptor.of(ret, *args.toTypedArray())
            }

        /**
         * Load libpulse and bind every symbol in the load set.
         *
         * Returns null when the library is absent or any symbol is missing --
         * either way the selection above falls back, which is a supported state
         * rather than a failure. A partially-bound library is never returned:
         * discovering a missing symbol at the call site is how a backend
         * half-works.
         */
        fun loadOrNull(): PulseLibrary? {
            val arena = Arena.ofShared()
            val lookup = SoLibFinder.open(SystemLibrary.PULSE, arena) ?: run {
                arena.close()
                return null
            }
            val linker = Linker.nativeLinker()
            val handles = HashMap<String, MethodHandle>(LOAD_SET.size * 2)
            for ((name, ret, args) in LOAD_SET) {
                val symbol = lookup.find(name).orElse(null) ?: run {
                    // The library opened, so solibfinder has nothing to say,
                    // and without this line the backend is passed over silently.
                    LoggerFactory.getLogger("libsound.Pulse").info("libpulse has no {}, so it is too old for this backend", name)
                    arena.close()
                    return null
                }
                val descriptor = descriptorOf(ret, args)
                handles[name] = linker.downcallHandle(symbol, descriptor)
            }
            return PulseLibrary(arena, handles)
        }
    }

    /** `pa_strerror`, for the one log line that explains a refusal. */
    fun strerror(code: Int): String {
        val p = handle("pa_strerror").invokeExact(code) as MemorySegment
        if (p.address() == 0L) return "errno $code"
        // Bounded, like every other C string read in this library: an error
        // message is short, and an unbounded reinterpret on a bad pointer scans
        // the address space instead of failing.
        return runCatching { p.reinterpret(STRERROR_MAX_BYTES).getString(0) }.getOrElse { "errno $code" }
    }
}

/** Allocate a NUL-terminated UTF-8 string, because libpulse takes `const char *` throughout. */
internal fun Arena.allocateUtf8(value: String): MemorySegment = allocateFrom(value)
