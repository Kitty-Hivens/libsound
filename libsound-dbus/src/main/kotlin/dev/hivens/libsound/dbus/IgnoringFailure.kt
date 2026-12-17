package dev.hivens.libsound.dbus

/**
 * Run [body] and swallow whatever it throws.
 *
 * What the cleanup paths in this module mean when they write it: free this,
 * unref that, close the other, and carry on either way. They said it with
 * `runCatching` and threw the `Result` away, which reads as the same thing and
 * is not: a `Result` nobody looks at is also what a forgotten answer looks like,
 * and from Kotlin 2.5 the compiler says so. This says it in one word instead,
 * and leaves the warning free to catch a result that really was forgotten.
 *
 * Deliberately silent. A failure here is a second failure during shutdown, and
 * the first one is what a caller wants in its log rather than the noise of
 * unreffing a handle that was already gone. A path that wants to know uses
 * `runCatching` and reads what it got.
 *
 * Duplicated in each module rather than shared, for the reason
 * [InternalDBusApi] exists: a Kotlin `internal` cannot cross a module boundary,
 * and this module depends on nothing so that a consumer who wants a bus and no
 * sound server pays for neither.
 */
internal inline fun ignoringFailure(body: () -> Unit) {
    try {
        body()
    } catch (_: Throwable) {
        // The point of the function.
    }
}
