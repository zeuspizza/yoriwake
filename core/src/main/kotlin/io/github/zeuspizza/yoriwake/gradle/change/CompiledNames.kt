package io.github.zeuspizza.yoriwake.gradle.change

import java.io.File

/**
 * Names each changed source file by the classes the build compiled from it, once that output
 * exists. [ChangeDetection.split] reads names from the text, where a nested or local type comes
 * out flattened, a typealias or a word in a comment as a class that does not exist, and a renamed
 * or multifile facade not at all; the map has no coverage under a name no class carries, so each
 * such name would run every test.
 */
internal object CompiledNames {

    /** What [resolve] changed, for the step's log. */
    data class Resolved(val change: ChangeDetection.Change, val replaced: Int, val dropped: Int, val routed: Int)

    /**
     * [change] with each listed path's names replaced by its compiled classes' ([namesFor]). [listed]
     * answers a path's classes, or null when they cannot be listed, which keeps the path as
     * [ChangeDetection.split] left it: its names, or unmappable for a code-less or Scala file. A path name
     * no class carries stays when [readAsSource] answers that a test JVM read the file by that name:
     * such a read is a touch the selector matches by the path name alone.
     *
     * [movedFrom] pairs a moved Kotlin file's path with the path it moved from. When both are in
     * [change], only the new file's file class carries its path name, and [pairable] answers that no
     * class anywhere carries it and the map never held that file class, the name goes to
     * [ChangeDetection.Change.movedNames]: the move created it, and the tests of the old file's
     * classes are the ones that ran this code.
     */
    fun resolve(
        change: ChangeDetection.Change,
        projectDir: File,
        listed: (path: String, packageName: String, fileName: String) -> List<String>?,
        readAsSource: (pathNames: Collection<String>) -> Set<String>,
        movedFrom: Map<String, String> = emptyMap(),
        pairable: (pathName: String) -> Boolean = { false },
        /** The further compile roots [change] was split with, so a path is named as [ChangeDetection.split] named it. */
        compileRoots: Collection<String> = emptyList(),
        /** Whether a test JVM opened the source at this path, or may have: asked where no name of its path can say. */
        opened: (path: String) -> Boolean = { false },
    ): Resolved {
        fun pathNameOf(path: String) = ChangeDetection.pathName(path, compileRoots)
        fun classesOf(path: String) = classesOf(projectDir, path, listed)
        var replaced = 0
        var dropped = 0
        val inlineSources = change.inlineSources.toMutableSet()
        val droppedPathNames = linkedMapOf<String, String>()
        val scalaReadNames = linkedMapOf<String, Set<String>>()
        val movedNames = linkedMapOf<String, String>()
        fun keepTrack(path: String, resolved: Set<String>) {
            val pathName = pathNameOf(path)?.takeIf { it !in resolved } ?: return
            if (path.endsWith(ChangeDetection.SCALA)) {
                // A read is recorded under every such name at once, so one a class carries stands for all.
                val names = ChangeDetection.readNames(path, compileRoots)
                if (names.none(resolved::contains)) scalaReadNames[path] = names
                return
            }
            droppedPathNames[path] = pathName
            if (path.endsWith(".kt")) inlineSources += pathName
        }
        val byPath = change.prefixesByPath.mapValuesTo(linkedMapOf()) { (path, names) ->
            val classes = classesOf(path) ?: return@mapValuesTo names
            val resolved = namesFor(path, names, classes, compileRoots)
            val pathName = pathNameOf(path)
            val old = movedFrom[path]?.takeIf { it in change.prefixesByPath }?.let(::pathNameOf)
            if (old != null && pathName != null && pathName in resolved && pathName !in classes && pairable(pathName)) movedNames[pathName] = old
            if (resolved != names) replaced++
            dropped += (names - resolved).size
            keepTrack(path, resolved)
            resolved
        }
        val unmappable = change.unmappablePaths.toMutableList()
        var inlinable = change.inlinableSourceChanged
        var routed = 0
        for ((path, names) in change.codeLess) {
            val classes = classesOf(path) ?: continue
            val resolved = namesFor(path, names, classes, compileRoots)
            unmappable.remove(path)
            byPath[path] = resolved
            inlinable = inlinable || ChangeDetection.inlinable(path)
            keepTrack(path, resolved)
            routed++
        }
        if (droppedPathNames.isNotEmpty() || scalaReadNames.isNotEmpty()) {
            val read = readAsSource(droppedPathNames.values + scalaReadNames.values.flatten())
            for ((path, pathName) in droppedPathNames) {
                if (pathName in read) byPath[path] = byPath.getValue(path) + pathName
            }
            for ((path, names) in scalaReadNames) {
                val readAs = names.filter(read::contains)
                byPath[path] = byPath.getValue(path) + readAs
                // Scala's directories may leave out the package's first segments, and a read is recorded
                // by class name only where that name is in the instrumentation scope, which no suffix of
                // such a path is. Nothing then names the read, so the path keeps forcing.
                if (readAs.isEmpty() && opened(path)) {
                    byPath.remove(path)
                    unmappable += path
                    routed--
                }
            }
        }
        // An inline-only file stays one only under a name a class carries; otherwise its class is judged.
        val prefixes = byPath.values.flatten().toSet()
        return Resolved(
            change.copy(
                classPrefixes = prefixes,
                unmappablePaths = unmappable,
                inlinableSourceChanged = inlinable,
                inlineOnly = change.inlineOnly.intersect(prefixes),
                prefixesByPath = byPath,
                codeLess = change.codeLess.filterKeys { it in unmappable },
                inlineSources = inlineSources,
                movedNames = movedNames,
            ),
            replaced, dropped, routed,
        )
    }

    /**
     * The classes the source at [path] compiled to, as [listed] answers them for a package and the
     * file's name; null or empty when they cannot be listed. A Scala file is asked for each package
     * it declares something in, and each must hold a class of it: one that holds none was not
     * compiled as the file now reads. A file with a top-level type named with an operator is not
     * listed either: `+` compiles to `$plus`, which reads as the outer class of `++`'s `$plus$plus`.
     */
    fun classesOf(
        projectDir: File,
        path: String,
        listed: (path: String, packageName: String, fileName: String) -> List<String>?,
    ): List<String>? {
        if (!path.endsWith(ChangeDetection.SCALA)) {
            val packageName = ChangeDetection.packageOf(projectDir, path) ?: return null
            return listed(path, packageName, path.substringAfterLast('/'))?.takeIf { it.isNotEmpty() }
        }
        val packages = ChangeDetection.scalaPackagesOf(projectDir, path) ?: return null
        return packages.flatMap { listed(path, it, path.substringAfterLast('/'))?.takeIf(List<String>::isNotEmpty) ?: return null }
            .takeIf { classes -> classes.isNotEmpty() && classes.none { OPERATOR_TYPE.containsMatchIn(it.substringAfterLast('.')) } }
    }

    /** scalac's encoding of an operator in a top-level type's own name, not in a type nested in it (`Foo$$plus`). */
    private val OPERATOR_TYPE = Regex(
        """^[^$]*\$(?:tilde|eq|less|greater|bang|hash|percent|up|amp|bar|times|div|plus|minus|colon|qmark|bslash|at)(?![a-z0-9])"""
    )

    /**
     * The names of one file whose compiled [classes] are known: every class carrying a name it
     * declares (`pkg.Name`, or a nested or local class whose own name is it), its path name when its
     * class or file class was compiled, and the outermost name of any class none of these covers (a
     * `@file:JvmName` facade, a multifile part, the capitalised file class of a lowercase file, a
     * Scala object). A name that starts with `$` is kept whole.
     */
    fun namesFor(path: String, names: Set<String>, classes: List<String>, compileRoots: Collection<String> = emptyList()): Set<String> {
        val pathName = ChangeDetection.pathName(path, compileRoots)
        val result = sortedSetOf<String>()
        for (name in names) {
            if (name == pathName) {
                if (name in classes || name + "Kt" in classes) result += name
                continue
            }
            val simple = name.substringAfterLast('.')
            result += classes.filter { carries(it, simple) }
        }
        for (cls in classes) {
            if (result.none { covers(cls, it) }) {
                result += cls.substringBeforeLast('.', "").let { if (it.isEmpty()) "" else "$it." } +
                    cls.substringAfterLast('.').let { own -> own.substringBefore('$').ifEmpty { own } }
            }
        }
        return result
    }

    /** `pkg.Name`, `pkg.Outer$Name` or the local `pkg.Outer$1Name`. */
    private fun carries(binary: String, simple: String): Boolean {
        val own = binary.substringAfterLast('.')
        if (own == simple) return true
        if ('$' !in own) return false
        return own.substringAfterLast('$').trimStart { it.isDigit() } == simple
    }

    /** As the selector's `matchesSourceFile`: the class itself, its file class, or one nested in either. */
    private fun covers(binary: String, prefix: String): Boolean =
        binary == prefix || binary == prefix + "Kt" || binary.startsWith("$prefix$") || binary.startsWith("${prefix}Kt$")
}
