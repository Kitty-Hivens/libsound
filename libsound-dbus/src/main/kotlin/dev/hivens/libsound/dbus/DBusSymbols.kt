package dev.hivens.libsound.dbus

import dev.hivens.solibfinder.SoLibFinder
import dev.hivens.solibfinder.SystemLibrary
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle

/**
 * The libdbus symbols this repository loads.
 *
 * The local half of the split described in [DBusAbi]: the marshalling layouts
 * are identical across the family and copied verbatim, while the symbol set is
 * whatever each consumer's protocol actually needs and stays here.
 *
 * libsound needs both shapes at once, which is why the split earns its keep
 * here first. MPRIS publishes -- own a bus name, answer method calls, emit
 * signals, like libtray's tray item -- and reads, sending plain method calls to
 * other players, like libnotify's client. Neither sibling needs both.
 *
 * No upcall stubs. Incoming messages are pulled off the connection with
 * `dbus_connection_read_write` and `dbus_connection_pop_message` on a thread we
 * own, which is what both siblings settled on: registering an object path
 * through `dbus_connection_register_object_path` would mean handing libdbus a
 * callable function pointer, and the arena lifetime that comes with it, for no
 * behaviour we cannot get by polling.
 */
@InternalDBusApi
class DBusSymbols private constructor(
    val arena: Arena,
    private val handles: Map<String, MethodHandle>,
) {
    /**
     * A resolved handle. Throws when the symbol was not in the load set --
     * programmer error, not a runtime condition to degrade on.
     */
    fun handle(name: String): MethodHandle =
        handles[name] ?: error("libdbus handle not loaded: $name. Add it to LOAD_SET.")

    fun close() {
        ignoringFailure { arena.close() }
    }

    companion object {
        private val ADDR = ValueLayout.ADDRESS
        private val I32 = ValueLayout.JAVA_INT

        /**
         * Every symbol this module binds, with the shape it is bound at.
         *
         * Declared rather than discovered, and that is what lets the native
         * image metadata be rendered from the code on any machine:
         * `NativeImageMetadataTest` reads [DOWNCALL_DESCRIPTORS] below without
         * loading libdbus, so a shape added here reaches the shipped file
         * whatever the test ran on.
         */
        internal val LOAD_SET: List<Triple<String, MemoryLayout?, List<MemoryLayout>>> = listOf(
            // Connection lifecycle. Private, never the process-shared one: this
            // backend drains the bus with its own pop_message loop, and a shared
            // connection's single incoming queue would let another libdbus user
            // in the process -- a sibling tray or notification library, which is
            // exactly the situation in the downstream launcher -- pop and drop
            // messages meant for us. The family has already shipped that bug
            // three times.
            Triple("dbus_bus_get_private", ADDR, listOf(I32, ADDR)),
            Triple("dbus_connection_close", null, listOf(ADDR)),
            Triple("dbus_connection_unref", null, listOf(ADDR)),
            // libdbus defaults exit_on_disconnect ON, which _exit()s the whole
            // process when the session bus drops.
            Triple("dbus_connection_set_exit_on_disconnect", null, listOf(ADDR, I32)),
            Triple("dbus_connection_read_write", I32, listOf(ADDR, I32)),
            // The descriptor underneath, so the loop can wait on the bus itself
            // rather than on a clock. See LoopWakeup for what that is worth.
            Triple("dbus_connection_get_unix_fd", I32, listOf(ADDR, ADDR)),
            Triple("dbus_connection_pop_message", ADDR, listOf(ADDR)),
            Triple("dbus_connection_send", I32, listOf(ADDR, ADDR, ADDR)),
            Triple("dbus_connection_send_with_reply_and_block", ADDR, listOf(ADDR, ADDR, I32, ADDR)),
            Triple("dbus_connection_flush", null, listOf(ADDR)),

            // Owning a name -- the publishing half.
            Triple("dbus_bus_request_name", I32, listOf(ADDR, ADDR, I32, ADDR)),
            Triple("dbus_bus_release_name", I32, listOf(ADDR, ADDR, ADDR)),
            Triple("dbus_bus_add_match", null, listOf(ADDR, ADDR, ADDR)),
            Triple("dbus_bus_get_unique_name", ADDR, listOf(ADDR)),

            // Messages.
            Triple("dbus_message_new_method_call", ADDR, listOf(ADDR, ADDR, ADDR, ADDR)),
            Triple("dbus_message_new_method_return", ADDR, listOf(ADDR)),
            Triple("dbus_message_new_error", ADDR, listOf(ADDR, ADDR, ADDR)),
            Triple("dbus_message_new_signal", ADDR, listOf(ADDR, ADDR, ADDR)),
            Triple("dbus_message_unref", null, listOf(ADDR)),
            Triple("dbus_message_get_type", I32, listOf(ADDR)),
            Triple("dbus_message_get_member", ADDR, listOf(ADDR)),
            Triple("dbus_message_get_interface", ADDR, listOf(ADDR)),
            Triple("dbus_message_get_path", ADDR, listOf(ADDR)),
            Triple("dbus_message_get_sender", ADDR, listOf(ADDR)),
            Triple("dbus_message_get_no_reply", I32, listOf(ADDR)),
            // For a call that must not launch whoever it is addressed to, which
            // the bus otherwise does for any name with a service file.
            Triple("dbus_message_set_auto_start", null, listOf(ADDR, I32)),
            // What lets the loop match a reply to the round trip that is waiting
            // for it, so no thread has to block inside libdbus to get one.
            Triple("dbus_message_get_reply_serial", I32, listOf(ADDR)),

            // Iterators -- the whole of the marshalling surface.
            Triple("dbus_message_iter_init", I32, listOf(ADDR, ADDR)),
            Triple("dbus_message_iter_init_append", null, listOf(ADDR, ADDR)),
            Triple("dbus_message_iter_append_basic", I32, listOf(ADDR, I32, ADDR)),
            Triple("dbus_message_iter_open_container", I32, listOf(ADDR, I32, ADDR, ADDR)),
            Triple("dbus_message_iter_close_container", I32, listOf(ADDR, ADDR)),
            // Closing a container the writer gave up on leaves a dictionary
            // entry holding a key and no value, and libdbus answers that with
            // an assertion rather than a rejected message. libdbus has carried
            // this since 1.10, which is old enough that requiring it costs
            // nothing a JDK 22 floor has not already cost.
            Triple("dbus_message_iter_abandon_container_if_open", null, listOf(ADDR, ADDR)),
            Triple("dbus_message_iter_recurse", null, listOf(ADDR, ADDR)),
            Triple("dbus_message_iter_next", I32, listOf(ADDR)),
            Triple("dbus_message_iter_get_arg_type", I32, listOf(ADDR)),
            Triple("dbus_message_iter_get_basic", null, listOf(ADDR, ADDR)),

            // Errors.
            Triple("dbus_error_init", null, listOf(ADDR)),
            Triple("dbus_error_is_set", I32, listOf(ADDR)),
            Triple("dbus_error_free", null, listOf(ADDR)),
            // An error reply read into the same struct a blocking call fills, so
            // a refusal reads the same whichever way the reply arrived.
            Triple("dbus_set_error_from_message", I32, listOf(ADDR, ADDR)),
        )

        /** The shape of each symbol above, which is what a native image registers. */
        internal val DOWNCALL_DESCRIPTORS: List<FunctionDescriptor> =
            LOAD_SET.map { (_, ret, args) -> descriptorOf(ret, args) }

        private fun descriptorOf(ret: MemoryLayout?, args: List<MemoryLayout>): FunctionDescriptor =
            if (ret == null) {
                FunctionDescriptor.ofVoid(*args.toTypedArray())
            } else {
                FunctionDescriptor.of(ret, *args.toTypedArray())
            }

        /**
         * Load libdbus and bind every symbol.
         *
         * Opened through [SoLibFinder], which asks the dynamic linker by name
         * first and, where that finds nothing, as on NixOS, looks for the
         * library in the places it lists, and logs why when it finds none.
         *
         * Returns null when the library is absent or any symbol is missing.
         * Never a partially-bound set: discovering a gap at the call site is how
         * a backend half-works, and half a media session is worse than none.
         *
         * Not cached. The caller owns the arena and closes it on its own failure
         * paths -- memoizing this would make one such close poison every later
         * user, which is a mistake libnotify's KDoc claimed and its code did not
         * make.
         */
        fun loadOrNull(): DBusSymbols? {
            val arena = Arena.ofShared()
            val lookup = SoLibFinder.open(SystemLibrary.DBUS, arena) ?: run {
                arena.close()
                return null
            }
            val linker = Linker.nativeLinker()
            val handles = HashMap<String, MethodHandle>(LOAD_SET.size * 2)
            for ((name, ret, args) in LOAD_SET) {
                val symbol = lookup.find(name).orElse(null) ?: run {
                    arena.close()
                    return null
                }
                handles[name] = linker.downcallHandle(symbol, descriptorOf(ret, args))
            }
            return DBusSymbols(arena, handles)
        }
    }
}

/** Allocate a NUL-terminated UTF-8 string, because libdbus takes `const char *` throughout. */
@InternalDBusApi
fun Arena.allocateUtf8(value: String): MemorySegment = allocateFrom(value)

/**
 * Read a `const char *` a libdbus accessor returned, or null from NULL.
 *
 * Bounded for the reason the WASAPI reader gives: a size is needed before the
 * first read, and reinterpreting to `Long.MAX_VALUE` turns a stray pointer into
 * a scan of the whole address space. Bus names, paths and metadata strings all
 * sit far below the ceiling.
 */
@InternalDBusApi
fun MemorySegment.readCString(): String? {
    if (address() == 0L) return null
    return runCatching { reinterpret(MAX_C_STRING_BYTES).getString(0) }.getOrNull()
}

private const val MAX_C_STRING_BYTES = 64L * 1024
