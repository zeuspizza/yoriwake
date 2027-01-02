package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.facts.AskedTogether
import io.github.zeuspizza.yoriwake.gradle.facts.RealPaths
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * The other names a changed path has through the symbolic links git tracks. A link in one module that
 * leads to a file or a directory of another gives that module's tests the file as one of their own: they
 * list it, or put its name together, by a path that names the other module nowhere. An untracked link is
 * a change itself. Where git checks a link out as a text file, as on Windows without the right to make
 * one, it leads nowhere and adds nothing. A change on a link's way, as a link further on that leads
 * elsewhere now or a submodule at another commit, is one of the link itself.
 *
 * A link to the project's root, or to a directory above it, adds nothing either, as the root handed to
 * the tests reaches no module.
 */
internal object LinkedPaths {

    /** The mode `git ls-files --stage` gives a link. */
    private const val LINK = "120000 "

    /** What the index of a checkout held when it was last read. */
    private class Listed(val index: Any, val links: List<String>)

    private val known = mutableMapOf<File, Listed>()

    private val TOGETHER = AskedTogether<Triple<Path, List<String>, LetterCase>, Map<String, List<String>>>()

    /**
     * Each further path of one of [changed], root-relative as those are, to the one it stands for. A
     * chain of links is followed, each link once for a changed path, so that a loop ends.
     */
    fun of(
        rootDir: File, changed: Collection<String>, letterCase: LetterCase,
        git: (List<String>) -> String? = { ChangeDetection.rawGit(rootDir, it) },
    ): Map<String, String> {
        if (changed.isEmpty()) return emptyMap()
        val links = links(rootDir, git)
        if (links.isEmpty()) return emptyMap()
        val root = rootDir.absoluteFile.toPath().normalize()
        // A task between two test tasks can put a link on another's way, so none keeps what an earlier one was told.
        val leading = TOGETHER.ask(Triple(root, links, letterCase)) { leading(root, links, letterCase) }
        if (leading.isEmpty()) return emptyMap()
        val through = mutableMapOf<String, MutableSet<String>>()
        leading.forEach { (target, to) -> UntrackedUnread.upwards(target).drop(1).forEach { through.getOrPut(it, ::linkedSetOf) += to } }
        val names = linkedMapOf<String, String>()
        for (path in changed) {
            val followed = mutableSetOf<String>()
            // git ends a directory it lists as one path with a slash.
            val pending = ArrayDeque(listOf(path.removeSuffix("/")))
            while (pending.isNotEmpty()) {
                val name = pending.removeFirst()
                fun named(other: String) {
                    names.putIfAbsent(other, path)
                    pending += other
                }
                for (above in UntrackedUnread.upwards(name)) leading[letterCase.fold(above)].orEmpty().filter(followed::add)
                    .forEach { link -> named(link + name.substring(above.length)) }
                through[letterCase.fold(name)].orEmpty().filter(followed::add).forEach(::named)
            }
        }
        return names - changed.toSet()
    }

    /** Each file or directory below [root] that some of [links] lead to, by its folded path, to those links. */
    private fun leading(root: Path, links: List<String>, letterCase: LetterCase): Map<String, List<String>> {
        val real = RealPaths(root)
        val found = mutableMapOf<String, MutableSet<String>>()
        for (link in links) {
            val at = root.resolve(link).normalize()
            val next = runCatching { at.resolveSibling(Files.readSymbolicLink(at)).normalize() }.getOrNull() ?: continue
            // Where it says, whose way may hold another link, and where it ends.
            for (target in setOfNotNull(next, real.of(next))) {
                if (!target.startsWith(root) || target == root) continue
                val path = root.relativize(target).toString().replace(File.separatorChar, '/')
                found.getOrPut(letterCase.fold(path), ::linkedSetOf) += link
            }
        }
        return found.mapValues { it.value.toList() }
    }

    /** The links git tracks below [rootDir], listed again only once the index has changed. */
    private fun links(rootDir: File, git: (List<String>) -> String?): List<String> {
        val root = rootDir.absoluteFile.normalize()
        val index = index(root)
        synchronized(known) { known[root] }?.takeIf { index != null && it.index == index }?.let { return it.links }
        // Where git cannot tell, the changed paths themselves are judged by no index either.
        val listed = git(listOf("ls-files", "-z", "--stage")) ?: return emptyList()
        val links = listed.splitToSequence('\u0000').filter { it.startsWith(LINK) }.map { it.substringAfter('\t') }.distinct().toList()
        if (index != null) synchronized(known) { known[root] = Listed(index, links) }
        return links
    }

    /** What tells one state of the checkout's index from another: git writes a new file and renames it. Null when it is not found. */
    private fun index(root: File): Any? = runCatching {
        if (System.getenv("GIT_INDEX_FILE") != null || System.getenv("GIT_DIR") != null) return null
        val git = generateSequence(root, File::getParentFile).map { File(it, ".git") }.first(File::exists)
        // A worktree's and a submodule's is a file that names the directory.
        val directory = if (git.isDirectory) git else git.parentFile.resolve(git.readText().trim().removePrefix("gitdir: "))
        val index = File(directory, "index")
        val attributes = Files.readAttributes(index.toPath(), BasicFileAttributes::class.java)
        listOf(index.path, attributes.lastModifiedTime(), attributes.size(), attributes.fileKey())
    }.getOrNull()
}
