package dev.hivens.libsound.dbus

import java.lang.foreign.FunctionDescriptor

/**
 * Every native call this module makes, as the code declares them.
 *
 * The jar ships reachability metadata because a native image resolves only the
 * foreign calls registered at build time, and every downcall here is linked
 * from a descriptor rather than from a compile-time constant the image's
 * analysis could follow. What keeps that file honest is this list: the shapes
 * are declared once, bound from the same declaration, and rendered into the
 * file by `NativeImageMetadataTest`, which fails when the two disagree.
 *
 * Declared rather than recorded while running, which is the difference that
 * matters for a library whose calls are not all reachable from one machine. A
 * recording can only hold what that machine loaded.
 *
 * No upcalls. This module hands libdbus no callable pointer at all: messages
 * are pulled off the connection by a thread of ours, which [DBusSymbols]
 * explains.
 *
 * Public behind the marker for the reason everything else here is: the test
 * that renders the file lives in the session module, because this one has no
 * test source set of its own, and a Kotlin `internal` cannot cross a module
 * boundary.
 */
@InternalDBusApi
object ForeignSurface {

    /** Every downcall shape, libdbus and the libc calls the wait needs alike. */
    val DOWNCALLS: List<FunctionDescriptor> =
        DBusSymbols.DOWNCALL_DESCRIPTORS + Libc.DESCRIPTORS.values
}
