package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import java.io.File
import java.nio.file.Path

// macOS and Windows find the directory `lib` as `Lib` too, so a build script may name a module's directory,
// or a file in it, in another letter case than git does.

/**
 * [path] in the one form all its spellings share. Where a match only keeps more of a change, names are
 * compared so on every file system: asking one lists a directory, which a build that configures would
 * make an input of the configuration cache.
 */
internal fun anyCase(path: String): String = LetterCase.IGNORED.fold(path)

/** As [anyCase] of a path's text. */
internal fun anyCase(path: Path): Path = Path.of(anyCase(path.toString()))

/**
 * Spells a build's directories as [changed] does, the root-relative paths of a change set, where
 * [letterCase] ignores case: every rule that asks which module a changed path lies in, or what its
 * directory is to the build, then finds it. A directory has every name [changed] gives it or one above
 * it, and the build's own.
 */
internal class DirectorySpelling(changed: Collection<String>, private val letterCase: LetterCase) {

    private val spellings: Map<String, Set<String>> = if (!letterCase.ignored()) emptyMap() else
        mutableMapOf<String, MutableSet<String>>().apply {
            changed.forEach { path -> upwards(path.removeSuffix("/")).forEach { getOrPut(letterCase.fold(it), ::linkedSetOf) += it } }
        }

    /** The spellings of [path], the one known furthest down first, and [path] itself last, or first where a changed path has it too. */
    fun of(path: String): List<String> = if (spellings.isEmpty()) listOf(path) else
        upwards(path).flatMap { above -> spellings[letterCase.fold(above)].orEmpty().map { it + path.substring(above.length) } }.toList()
            .let { known -> if (path in known) listOf(path) + known else known + path }.distinct()

    fun of(paths: List<String>): List<String> = if (spellings.isEmpty()) paths else paths.flatMap(::of).distinct()

    /** [byDirectory] with each of its directories under every spelling. */
    fun <T> of(byDirectory: Map<String, T>): Map<String, T> =
        if (spellings.isEmpty()) byDirectory else byDirectory.flatMap { (dir, value) -> of(dir).map { it to value } }.toMap()

    /** [view] with every root-relative path in it, and each build directory below the root, spelled so. */
    fun of(view: ClasspathView): ClasspathView = if (spellings.isEmpty()) view else object : ClasspathView by view {
        override val moduleDirs = of(view.moduleDirs)
        override val buildFiles = view.buildFiles.mapValues { of(it.value).first() }
        override val buildDirs = view.buildDirs.mapValues { (_, dir) ->
            // As written but for its letters: a `..` in it stays, as it does in the classpath's entries.
            val root = view.rootDir.path + File.separator
            if (!dir.startsWith(root)) dir else root + of(dir.removePrefix(root).replace(File.separatorChar, '/')).first().replace('/', File.separatorChar)
        }

        override fun compileRoots() = of(view.compileRoots())
        override fun sourceSets() = of(view.sourceSets()).mapValues { (_, sets) -> sets.map { it.copy(sourceDirs = of(it.sourceDirs)) } }
    }

    private fun upwards(path: String) = generateSequence(path) { it.substringBeforeLast('/', "") }.takeWhile(String::isNotEmpty)
}
