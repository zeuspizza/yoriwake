package io.github.zeuspizza.yoriwake.gradle.wiring

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Makes [bytes] all that [target] holds, in one step: whoever opens it meanwhile finds the old file or
 * the new one. [move] puts the written file in [target]'s place.
 */
internal fun replaceWhole(target: File, bytes: ByteArray, move: (Path, Path) -> Unit = ::moveAtomically) {
    target.parentFile.mkdirs()
    // Not a temporary file of Java's, which only its owner may read: a test JVM may run as another user.
    val partial = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.part").toPath()
    try {
        Files.write(partial, bytes)
        move(partial, target.toPath())
    } catch (e: IOException) {
        // On Windows either file may be held a moment longer; what failed first is what to report.
        runCatching { Files.deleteIfExists(partial) }.onFailure(e::addSuppressed)
        try {
            // Another build of the checkout put it there first, and on Windows a JVM of that build may hold it open.
            if (target.isFile && target.readBytes().contentEquals(bytes)) return
        } catch (unread: IOException) {
            e.addSuppressed(unread)
        }
        throw IOException("could not replace $target (on Windows, a process still running from it holds it): ${e.message}", e)
    }
}

private fun moveAtomically(from: Path, to: Path) {
    Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
}

/**
 * Runs [step], which looks at [target] and may replace it, by one thread of this JVM at a time, and again
 * for up to [patienceMillis] after it first failed to read or write: Windows refuses to open a file that is being
 * replaced, and to replace one that is open, and another build of the checkout may be doing either.
 *
 * The lock is an interned string, which every copy of the plugin in this JVM shares, each having classes of
 * its own. It is not held between two tries, so threads that all fail wait side by side.
 */
internal fun <T> oneAtATime(target: File, patienceMillis: Long = 2_000, step: () -> T): T {
    val lock = "yoriwake puts in place: ${target.absoluteFile.normalize().path}".intern()
    var firstFailure: Long? = null
    var pause = 5L
    while (true) {
        val failure = try {
            return synchronized(lock) { step() }
        } catch (e: IOException) {
            e
        }
        val now = System.nanoTime()
        val since = firstFailure ?: now.also { firstFailure = it }
        if (now - since >= patienceMillis * 1_000_000) throw failure
        try {
            Thread.sleep(pause)
        } catch (_: InterruptedException) {
            // The build was cancelled.
            Thread.currentThread().interrupt()
            throw failure
        }
        pause = minOf(pause * 2, 100)
    }
}
