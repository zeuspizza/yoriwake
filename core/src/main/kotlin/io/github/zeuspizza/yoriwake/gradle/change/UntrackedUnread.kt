package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.capture.ZipContent
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import java.io.File
import java.nio.file.Files

/**
 * What `testWrittenPathsUnread` may leave out: an untracked file the task's own capture saw and none
 * of its test JVMs read, such as a log the tests write into the source tree. Judged by the map's
 * working-tree snapshot, which its digest covers, and by the reads it recorded.
 */
internal object UntrackedUnread {

    /** The paths the capture saw and git does not track ([seen]), and those of them a test JVM read ([read]). */
    class Judged(val seen: Set<String>, val read: Set<String>)

    /**
     * Which of [candidates] the map at [mapDir] can judge; [changed] is the whole change set they are
     * from, [bases] every commit it was taken against. Null when there is no base or no snapshot, or
     * git cannot say what it tracks, so that every path stays. Left out of [Judged.seen] is a file
     * whose reads the map holds by class name rather than by path (a source, a class file, an
     * archive), one outside the root, of which it holds none, one that shares its outermost untracked directory with sources, a link, and a
     * directory git lists as one path.
     */
    fun judge(
        rootDir: File,
        mapDir: File,
        bases: List<String>,
        changed: Collection<String>,
        candidates: Collection<String>,
        git: (List<String>) -> String? = { ChangeDetection.rawGit(rootDir, it) },
        letterCase: LetterCase = LetterCase.of(rootDir),
    ): Judged? {
        if (bases.isEmpty()) return null
        val snapshot = File(mapDir, WorkingTree.SNAPSHOT_FILE).takeIf(File::isFile)?.readText()?.let(WorkingTree::parse) ?: return null
        val captured = candidates.filter { it in snapshot.entries && !it.startsWith("../") && readByPath(rootDir, it) }
        if (captured.isEmpty()) return null
        val tree = ForcingPaths.TrackedTree.list(bases, git) ?: return null
        val name = { path: String -> ForcingPaths.name(path, tree::holds) }
        val besideSources = changed.filter { ForcingPaths.isSource(it) && !tree.tracks(it) }.mapTo(HashSet(), name)
        val holdsSources = HashMap<String, Boolean>()
        val seen = captured.filterTo(LinkedHashSet()) { path ->
            !tree.tracks(path) && !holdsSources.getOrPut(name(path)) {
                val named = name(path)
                named in besideSources || (named.endsWith("/**") && ForcingPaths.holdsSourceRoot(File(rootDir, named.removeSuffix("/**"))))
            }
        }
        // Without every JVM's reads, `no-read-evidence` keeps them all.
        return Judged(seen, read(PathIgnore.recordedReads(mapDir).orEmpty(), seen, letterCase))
    }

    /** Those of [paths] one of [reads] is, lies above or lies below, as through a link to a directory or in an archive. */
    private fun read(reads: List<String>, paths: Set<String>, letterCase: LetterCase): Set<String> {
        if (AgentContract.FIRST_TOUCH_ANY in reads) return paths
        val rows = reads.mapTo(HashSet(), letterCase::fold)
        val above = reads.flatMapTo(HashSet()) { upwards(letterCase.fold(it.substringBefore("!/"))) }
        return paths.filterTo(LinkedHashSet()) { letterCase.fold(it).let { path -> path in above || upwards(path).any(rows::contains) } }
    }

    /** [path] and every directory above it. */
    fun upwards(path: String): List<String> =
        generateSequence(path) { it.substringBeforeLast('/', "").ifEmpty { null } }.toList()

    private fun readByPath(rootDir: File, path: String): Boolean {
        if (path.endsWith("/") || ForcingPaths.isSource(path) || BY_CLASS_NAME.any(path::endsWith)) return false
        val file = File(rootDir, path)
        // A read through a link is recorded by the name opened and the file reached, not by a link between.
        return !file.isDirectory && !Files.isSymbolicLink(file.toPath()) && !ZipContent.holdsAZip(file)
    }

    private val BY_CLASS_NAME = listOf(".class", ".jar", ".war", ".ear", ".aar", ".zip", ".jmod")
}
