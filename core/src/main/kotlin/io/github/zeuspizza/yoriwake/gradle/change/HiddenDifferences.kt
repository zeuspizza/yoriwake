package io.github.zeuspizza.yoriwake.gradle.change

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime

/**
 * What git keeps from telling about two worktrees of one clone: a file whose edits it was told to
 * overlook, a submodule's own files, a file it wrote otherwise than it keeps it, as a filter such as Git LFS
 * does, and line endings converted in one tree alone. A change set is git's answer, so a map recorded in one tree is used in the
 * other only where git hides nothing in either.
 */
internal object HiddenDifferences {

    sealed interface Answer {
        object None : Answer

        /** [what] differs, or may, and no change set would name it. */
        class Hidden(val what: String) : Answer

        /** git did not answer. */
        object Unknown : Answer
    }

    /**
     * Between the worktree at [source], whose map was captured at commit [stamp] by the time [takenMillis], and
     * the one at [here]. What a file of [source] held then is known only while it holds the captured content
     * and was not written since; one it moved on from, or that was checked out again, counts as different
     * where git may write it in more than one way. [mayBeRead] says of a tracked file whether a test may have
     * read its bytes, there or in a copy. [git] runs in the directory it is given.
     */
    fun between(
        source: File,
        here: File,
        stamp: String,
        takenMillis: Long,
        mayBeRead: (String) -> Boolean = { true },
        windows: Boolean = File.separatorChar == '\\',
        git: (File, List<String>) -> String? = { tree, arguments -> ChangeDetection.rawGitIn(tree, arguments) },
    ): Answer {
        val trees = listOf(source, here).map { tree ->
            overlooked(tree, windows, git)?.let { return it }
            treeOf(tree, git) ?: return Answer.Unknown
        }
        for (tree in trees) {
            tree.submodules.firstOrNull { File(tree.root, "$it/.git").exists() }?.let {
                return Answer.Hidden("the submodule $it is checked out in ${tree.root}, and git does not tell which of its ignored files a worktree holds")
            }
        }
        // `<mode> <type> <blob>\t<path>`
        val captured = records(git(here, listOf("ls-tree", "-r", "-z", stamp)) ?: return Answer.Unknown)
            .associate { it.substringAfter('\t') to it.substringBefore('\t').split(' ')[2] }
        val edited = trees.map { records(git(it.root, listOf("diff", "--name-only", "--no-renames", "--ignore-submodules=none", "-z", "HEAD")) ?: return Answer.Unknown).toSet() }
        // One of other content here than at the capture is in the change set.
        val unreported = trees[1].blobs.filter { (path, blob) -> captured[path] == blob && path !in edited[1] }.keys
        fun asCaptured(path: String) = trees[0].blobs[path] == captured[path] && path !in edited[0] && !writtenAfter(File(source, path), takenMillis)
        return rewritten(trees[0], trees[1], unreported, ::asCaptured, git)
            ?: converted(trees[0], trees[1], unreported.filter(mayBeRead), ::asCaptured, git) ?: Answer.None
    }

    /** A path git was told not to look at in [tree], or modes it does not compare there. */
    private fun overlooked(tree: File, windows: Boolean, git: (File, List<String>) -> String?): Answer? {
        val flagged = records(git(tree, listOf("ls-files", "-v", "-z")) ?: return Answer.Unknown)
            .firstOrNull { it[0] == 'S' || it[0].isLowerCase() }
        if (flagged != null) return Answer.Hidden(
            "${flagged.drop(2)} is marked skip-worktree or assume-unchanged in $tree (a sparse checkout marks what it leaves out), " +
                "so git reports no change of it"
        )
        if (windows) return null
        val modes = git(tree, listOf("config", "--type=bool", "--default", "true", "--get", "core.fileMode")) ?: return Answer.Unknown
        return if (modes.trim() == "true") null
        else Answer.Hidden("core.fileMode is off in $tree, so git does not tell which files can be executed")
    }

    /** What git's index of the worktree at [root] holds: each file's blob, and the submodules. */
    private class Tree(val root: File, val blobs: Map<String, String>, val submodules: List<String>)

    private fun treeOf(root: File, git: (File, List<String>) -> String?): Tree? {
        // `<mode> <blob> <stage>\t<path>`
        val entries = records(git(root, listOf("ls-files", "-s", "-z")) ?: return null).map { it.substringBefore('\t').split(' ') to it.substringAfter('\t') }
        val (submodules, files) = entries.partition { it.first[0] == SUBMODULE }
        return Tree(root, files.associate { (fields, path) -> path to fields[1] }, submodules.map { it.second })
    }

    /** A file git writes otherwise than it keeps it, by an attribute in either tree, and other bytes here than the map's tests saw, as far as known. */
    private fun rewritten(source: Tree, here: Tree, unreported: Set<String>, asCaptured: (String) -> Boolean, git: (File, List<String>) -> String?): Answer? {
        val paths = listOf(source, here).flatMap { tree -> REWRITING.map { tree to it } }.flatMapTo(sortedSetOf()) { (tree, attribute) ->
            records(git(tree.root, listOf("ls-files", "-z", "--", ".", ":(exclude,attr:!$attribute)")) ?: return Answer.Unknown)
        }
        return paths.firstOrNull { it in unreported && !(asCaptured(it) && sameBytes(File(source.root, it), File(here.root, it))) }
            ?.let { Answer.Hidden("$it goes through a git filter or an attribute like one, and its bytes here are not known to be those the map's tests saw") }
    }

    /**
     * Line endings of one tree that the other does not have, in one of [paths], which a test may have read. Another
     * file's reach a test through what is compiled from it alone, which is compared as it is: with converted text
     * files a file written here keeps the endings it was written with, so nearly every checkout has one.
     */
    private fun converted(source: Tree, here: Tree, paths: List<String>, asCaptured: (String) -> Boolean, git: (File, List<String>) -> String?): Answer? {
        val settings = listOf("core.autocrlf", "core.eol", "core.symlinks").associateWith { name ->
            listOf(source, here).map { git(it.root, listOf("config", "--default", "", "--get", name))?.trim() ?: return Answer.Unknown }
        }
        settings.entries.firstOrNull { (_, values) -> values[0] != values[1] }?.let { (name, values) ->
            return Answer.Hidden("$name is '${values[0]}' in ${source.root} and '${values[1]}' here, so git writes files otherwise")
        }
        if (paths.isEmpty()) return null
        // `i/<ending> w/<ending> attr/<attributes>\t<path>`
        val (there, now) = listOf(source, here).map { tree ->
            records(git(tree.root, listOf("ls-files", "--eol", "-z")) ?: return Answer.Unknown)
                .associate { it.substringAfter('\t') to it.substringBefore('\t').split(' ').filter(String::isNotEmpty) }
        }
        fun ending(tree: Map<String, List<String>>, path: String) = tree[path]?.firstOrNull { it.startsWith("w/") }?.drop(2)
        val converts = settings.getValue("core.autocrlf")[1].let { it.isNotEmpty() && it != "false" }
        return paths.firstOrNull { path ->
            if (asCaptured(path)) ending(there, path) != ending(now, path)
            // Its ending then is not known: the same as here only where git converts nothing.
            else converts || now[path].orEmpty().let { fields -> fields.none { it == "attr/" } || fields[0].drop(2) != ending(now, path) }
        }?.let { Answer.Hidden("the line endings $it has here are not known to be those the map's tests saw, which git does not report") }
    }

    private fun writtenAfter(file: File, millis: Long): Boolean {
        val path = file.toPath()
        val modified = runCatching { Files.getLastModifiedTime(path).toMillis() }.getOrNull() ?: return true
        // A copy that keeps the original's time still changes this one, where the file system has it.
        val changed = runCatching { (Files.getAttribute(path, "unix:ctime") as FileTime).toMillis() }.getOrDefault(modified)
        return maxOf(modified, changed) > millis
    }

    /** Whether the two files hold the same bytes, or neither is there; false for one that cannot be read. */
    fun sameBytes(a: File, b: File): Boolean = runCatching {
        if (!a.exists() && !b.exists()) true
        else a.isFile && b.isFile && a.length() == b.length() && a.inputStream().use { one ->
            b.inputStream().use { other ->
                generateSequence { one.readNBytes(BUFFER) to other.readNBytes(BUFFER) }
                    .takeWhile { (x, y) -> x.isNotEmpty() || y.isNotEmpty() }.all { (x, y) -> x.contentEquals(y) }
            }
        }
    }.getOrDefault(false)

    private fun records(said: String): List<String> = said.split('\u0000').filter(String::isNotEmpty)

    /** The attributes by which git writes a file into a worktree with other bytes than it keeps, line endings aside. */
    private val REWRITING = listOf("filter", "ident", "working-tree-encoding")

    private const val SUBMODULE = "160000"
    private const val BUFFER = 64 * 1024
}
