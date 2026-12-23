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
        Files.deleteIfExists(partial)
        // Another build of the checkout put it there first, and on Windows a JVM of that build may hold it open.
        if (target.isFile && target.readBytes().contentEquals(bytes)) return
        throw IOException("could not replace $target (on Windows, a process still running from it holds it): ${e.message}", e)
    }
}

private fun moveAtomically(from: Path, to: Path) {
    Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
}
