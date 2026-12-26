package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.gradle.change.RealPlace
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * Where paths lie once the links on the way are followed. A path below the root's own real place is
 * given below the root as the build names it, so that a link the checkout itself is reached through
 * changes nothing.
 *
 * Kept for one look, as each directory is asked once: a value may name a whole class path.
 */
internal class RealPaths(rootDir: Path) {

    private val root = rootDir.toAbsolutePath().normalize()
    private val known = mutableMapOf<Path, Path>()
    private val realRoot = follow(root)

    /** Where the absolute, normalised [path] lies, or null where it lies as written. */
    fun of(path: Path): Path? {
        val real = follow(path)
        val named = if (real.startsWith(realRoot)) root.resolve(realRoot.relativize(real)).normalize() else real
        return named.takeIf { it != path }
    }

    /** Those of [files] that lie elsewhere than written, there. */
    fun of(files: Collection<File>): List<File> = files.mapNotNull { file -> pathOf(file)?.let(::of)?.toFile() }

    private fun follow(path: Path): Path = known[path] ?: run {
        val parent = path.parent ?: return path
        val here = follow(parent).resolve(path.fileName)
        // A path that is not there, or cannot be asked, is taken as written.
        val attributes = runCatching { Files.readAttributes(here, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()
        // Windows' junctions are links of another kind.
        if (attributes != null && (attributes.isSymbolicLink || attributes.isOther)) RealPlace.of(here.toFile()).toPath() else here
    }.also { known[path] = it }
}
