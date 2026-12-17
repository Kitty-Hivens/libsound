package dev.hivens.libsound.session

/**
 * Run [body] and swallow whatever it throws.
 *
 * What the cleanup paths in this module mean when they write it: close this
 * session, give that name back, release the arena a block was living in, and
 * carry on either way. They said it with `runCatching` and threw the `Result`
 * away, which reads as the same thing and is not: a `Result` nobody looks at is
 * also what a forgotten answer looks like, and from Kotlin 2.5 the compiler says
 * so. This says it in one word instead, and leaves that warning free to catch a
 * result that really was forgotten.
 *
 * Deliberately silent. A failure here is a second failure during shutdown, and
 * the first one is what belongs in a log rather than the noise of releasing a
 * name the bus has already taken back. A path that wants to know uses
 * `runCatching` and reads what it got.
 *
 * Duplicated in each module rather than shared, for the reason the bus module
 * exists at all: a Kotlin `internal` cannot cross a module boundary, and the one
 * module every other could take this from is the one that deliberately depends
 * on nothing.
 */
internal inline fun ignoringFailure(body: () -> Unit) {
    try {
        body()
    } catch (_: Throwable) {
        // The point of the function.
    }
}
