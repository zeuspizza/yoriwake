package io.github.zeuspizza.yoriwake.gradle.change

import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Where a file lies once every link on the way to it is followed, whether or not it is there. Not
 * [File.getCanonicalFile], which on Windows follows no link before JDK 24.
 */
internal object RealPlace {

    /** More links than this one after another is a loop. */
    private const val MAX_LINKS = 40

    fun of(file: File): File = runCatching { follow(file.absoluteFile.toPath(), MAX_LINKS).toFile() }.getOrElse { file.absoluteFile }

    private tailrec fun follow(path: Path, links: Int): Path {
        // The part that is there names itself; what is missing below it is taken as written.
        val there = generateSequence(path) { it.parent }.first { it.parent == null || isThere(it) || Files.isSymbolicLink(it) }
        val rest = there.relativize(path)
        // Windows can keep a short (8.3) name in a real path, which the canonical one spells out.
        if (isThere(there)) return there.toRealPath().toFile().canonicalFile.toPath().resolve(rest).normalize()
        if (links == 0 || !Files.isSymbolicLink(there)) return path.normalize()
        return follow(there.resolveSibling(Files.readSymbolicLink(there)).resolve(rest), links - 1)
    }

    private fun isThere(path: Path) = runCatching { path.toRealPath() }.isSuccess
}
