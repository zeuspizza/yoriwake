package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.DependsOn
import io.github.zeuspizza.yoriwake.agent.select.PathGlob
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import java.io.File

/**
 * The `dependsOn` entries and `yoriwake-depends-on:` tags whose glob matches no file the repository
 * tracks or holds untracked, not ignored and outside build output. Such a declaration protects nothing: a change to the
 * file it meant never reaches it, so the test it was written for is skipped. Report only: a
 * declaration for a file not yet added is legitimate, so nothing here fails a build.
 */
internal object UnmatchedDeclarations {

    /** A tag the last test run saw: its glob as written, root-relative, and the test classes carrying it. */
    data class Tag(val glob: String, val resolved: String, val classes: Set<String>)

    /** A `dependsOn` glob, as written, that matches no file, and the submodule it lies below, null for none. */
    data class Entry(val glob: String, val submodule: String?)

    /**
     * Those of [resolved] (root-relative globs) that match no file of the listing [git] answers from
     * the root, each with the submodule it lies below, null for none; empty when git could not
     * answer, since a missing warning costs no more than today. An untracked file below
     * [buildOutput], from [WorkingTree.buildOutput], is no change, so it matches nothing.
     */
    fun unmatched(
        resolved: Collection<String>,
        buildOutput: Collection<String> = emptyList(),
        git: (List<String>) -> String?,
    ): Map<String, String?> {
        val checked = resolved.filter { PathGlob.problem(it) == null }.toSet()
        if (checked.isEmpty()) return emptyMap()
        // Narrowed to each glob's literal directory, so the listing follows the declarations, not the repository.
        val pathspecs = checked.map(::literalDirectory).distinct().map { if (it.isEmpty()) "." else ":(literal)$it" }
        fun listed(kinds: List<String>, pathspecs: List<String>) =
            git(listOf("ls-files", "-z") + kinds + "--" + pathspecs)?.split('\u0000')?.filter(String::isNotEmpty)
        val tracked = listOf("--cached")
        val untracked = listOf("--others", "--exclude-standard")
        val files = if (buildOutput.isEmpty()) {
            listed(tracked + untracked, pathspecs) ?: return emptyMap()
        } else {
            // Two questions, as in one the exclusion would leave out the tracked files there too.
            (listed(tracked, pathspecs) ?: return emptyMap()) +
                (listed(untracked, pathspecs + WorkingTree.leavingOut(buildOutput)) ?: return emptyMap())
        }
        val unmatched = checked.filterTo(sortedSetOf()) { glob -> files.none { PathGlob.matches(glob, it) } }
        val submodules = submodulesAbove(unmatched, git)
        return unmatched.associateWith { glob -> submodules.firstOrNull { "${literalDirectory(glob)}/".startsWith("$it/") } }
    }

    /**
     * The submodules among the literal directories of [globs] and those above them. git lists a
     * submodule as one path and answers nothing for a path inside it, so they are asked for from the
     * topmost directory down, in the index alone.
     */
    private fun submodulesAbove(globs: Collection<String>, git: (List<String>) -> String?): List<String> {
        val tops = globs.map { literalDirectory(it).substringBefore('/') }.filter(String::isNotEmpty).distinct()
        if (tops.isEmpty()) return emptyList()
        val staged = git(listOf("ls-files", "-z", "--stage", "--") + tops.map { ":(literal)$it" }) ?: return emptyList()
        return staged.split('\u0000').filter { it.startsWith(SUBMODULE_MODE) }.map { it.substringAfter('\t') }
    }

    /** What `ls-files --stage` starts a submodule's line with. */
    private const val SUBMODULE_MODE = "160000 "

    /** The directories before a glob's first wildcard segment, `""` for one that starts with a wildcard. */
    internal fun literalDirectory(glob: String): String {
        val segments = glob.split('/')
        val literal = segments.dropLast(1).takeWhile { '*' !in it && '?' !in it }
        return literal.joinToString("/")
    }

    /**
     * Every tag the last test run's record parts note, merged across them. A note without a resolved
     * glob (a run not handed its project's directory) is resolved against [projectDir]; null leaves
     * it out. Null when there are no parts: no run has seen the tags yet.
     */
    fun tags(mapDir: File, projectDir: String?): List<Tag>? {
        val parts = mapDir.listFiles { file ->
            file.name.startsWith("${AgentContract.DECISIONS_FILE}.") && file.name.endsWith(AgentContract.DECISIONS_PART_SUFFIX)
        }?.takeIf { it.isNotEmpty() } ?: return null
        val classes = sortedMapOf<Pair<String, String>, MutableSet<String>>(compareBy({ it.first }, { it.second }))
        for (part in parts) {
            val lines = runCatching { part.readLines() }.getOrDefault(emptyList())
            for (line in lines) {
                if (!line.startsWith(AgentContract.NOTE_PREFIX)) continue
                val fields = Tsv.split(line.removePrefix(AgentContract.NOTE_PREFIX))
                if (fields[0] != AgentContract.DEPENDS_ON_TAG_NOTE || fields.size < 3) continue
                val glob = fields[1]
                if (PathGlob.problem(glob) != null) continue
                val resolved = fields.getOrNull(3)?.takeIf(String::isNotEmpty)
                    ?: projectDir?.let { PathGlob.resolve(glob, it) } ?: continue
                classes.getOrPut(glob to resolved) { sortedSetOf() } += fields[2]
            }
        }
        return classes.map { (key, carriers) -> Tag(key.first, key.second, carriers) }
    }

    /**
     * The test patterns of `dependsOn` entries scoped to tests (`resolved glob to pattern`) that no
     * test JVM of the last run, whose record parts are in [mapDir], matched: with `maxParallelForks`
     * each fork sees some classes only, so a pattern is unmatched only when every part says so.
     */
    fun scopedPatterns(mapDir: File): List<Pair<String, String>> {
        val parts = mapDir.listFiles { file ->
            file.name.startsWith("${AgentContract.DECISIONS_FILE}.") &&
                file.name.endsWith(AgentContract.DECISIONS_PART_SUFFIX)
        }.orEmpty()
        val matched = mutableMapOf<Pair<String, String>, Boolean>()
        for (part in parts) {
            for (line in runCatching { part.readLines() }.getOrDefault(emptyList())) {
                if (!line.startsWith(AgentContract.NOTE_PREFIX)) continue
                val fields = Tsv.split(line.removePrefix(AgentContract.NOTE_PREFIX))
                if (fields[0] != AgentContract.DEPENDS_ON_TESTS_NOTE || fields.size < 4) continue
                val key = fields[1] to fields[2]
                matched[key] = matched[key] == true || fields[3] == "1"
            }
        }
        return matched.filterValues { !it }.keys.sortedWith(compareBy({ it.first }, { it.second }))
    }

    /** [glob] is root-relative, as the test JVM matched it, not as the entry wrote it. */
    fun scopedPatternLine(taskPath: String, glob: String, pattern: String): String =
        "[yoriwake] $taskPath: dependsOn test pattern '$pattern' (for the root-relative glob '$glob') matched " +
            "NO test, so it protects nothing; check its spelling."

    /** Those of [declared] (`resolved to glob`) that match no file. */
    fun entries(
        declared: List<Pair<String, String>>,
        buildOutput: Collection<String> = emptyList(),
        git: (List<String>) -> String?,
    ): List<Entry> = entriesOf(declared, unmatched(declared.map { it.first }, buildOutput, git))

    private fun entriesOf(declared: List<Pair<String, String>>, unmatched: Map<String, String?>): List<Entry> =
        declared.filter { it.first in unmatched }.map { Entry(it.second, unmatched[it.first]) }

    /** What explain reports: the unmatched `dependsOn` globs as written, and the last test run's unmatched tags. */
    data class Explained(val entries: List<String>, val tags: List<Tag>)

    /**
     * Checks [declared] (`resolved to glob`) and the tags the last test run noted in [mapDir] with one
     * listing, and prints each that matches no file through [warn]. With no record of a test run, says
     * through [info] that tags are checked when the tests run.
     */
    fun explain(
        taskPath: String,
        declared: List<Pair<String, String>>,
        mapDir: File,
        projectDir: String,
        git: (List<String>) -> String?,
        warn: (String) -> Unit,
        info: (String) -> Unit,
        buildOutput: Collection<String> = emptyList(),
    ): Explained {
        val tags = tags(mapDir, projectDir)
        val unmatched = unmatched(declared.map { it.first } + tags.orEmpty().map { it.resolved }, buildOutput, git)
        val entries = entriesOf(declared, unmatched)
        val explained = Explained(entries.map { it.glob }, tags.orEmpty().filter { it.resolved in unmatched })
        entries.forEach { warn(entryLine(taskPath, it)) }
        explained.tags.forEach { warn(tagLine(taskPath, it, unmatched[it.resolved], lastRun = true)) }
        if (tags == null) info("[yoriwake] $taskPath: yoriwake-depends-on tags are checked when the tests run; no run has recorded them yet.")
        return explained
    }

    fun entryLine(taskPath: String, entry: Entry): String =
        "[yoriwake] $taskPath: dependsOn entry '${entry.glob}' matches no file in the repository, so it protects nothing; " +
            remedy(entry.submodule)

    /** A bump changes the submodule's own path, so that is what a declaration can name; a leading `/` anchors it at the root. */
    private fun remedy(submodule: String?): String =
        if (submodule == null) "check its spelling."
        else "git lists the submodule '$submodule' as one path, so name that path: '/$submodule'."

    /**
     * [submodule] is the one the tag's glob lies below, null for none. [lastRun] marks a tag explain
     * read from the last test run's record rather than from this run.
     */
    fun tagLine(taskPath: String, tag: Tag, submodule: String?, lastRun: Boolean = false): String =
        "[yoriwake] $taskPath: tag '${DependsOn.TAG_PREFIX}${tag.glob}' on ${tag.classes.first()}" +
            (if (tag.classes.size > 1) " (${tag.classes.size} test classes)" else "") +
            (if (lastRun) ", as of the last test run," else "") +
            " matches no file in the repository, so it protects nothing; " + remedy(submodule)
}
