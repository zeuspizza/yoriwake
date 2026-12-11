package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.DependsOn
import io.github.zeuspizza.yoriwake.agent.select.PathGlob
import java.io.File

/**
 * The `dependsOn` entries and `yoriwake-depends-on:` tags whose glob matches no file the repository
 * tracks or holds untracked and not ignored. Such a declaration protects nothing: a change to the
 * file it meant never reaches it, so the test it was written for is skipped. Report only: a
 * declaration for a file not yet added is legitimate, so nothing here fails a build.
 */
internal object UnmatchedDeclarations {

    /** A tag the last test run saw: its glob as written, root-relative, and the test classes carrying it. */
    data class Tag(val glob: String, val resolved: String, val classes: Set<String>)

    /**
     * Those of [resolved] (root-relative globs) that match no file of the listing [git] answers from
     * the root; empty when git could not answer, since a missing warning costs no more than today.
     */
    fun unmatched(resolved: Collection<String>, git: (List<String>) -> String?): Set<String> {
        val checked = resolved.filter { PathGlob.problem(it) == null }.toSet()
        if (checked.isEmpty()) return emptySet()
        // Narrowed to each glob's literal directory, so the listing follows the declarations, not the repository.
        val pathspecs = checked.map(::literalDirectory).distinct().map { if (it.isEmpty()) "." else ":(literal)$it" }
        val listed = git(listOf("ls-files", "-z", "--cached", "--others", "--exclude-standard", "--") + pathspecs)
            ?: return emptySet()
        val files = listed.split('\u0000').filter(String::isNotEmpty)
        return checked.filterTo(sortedSetOf()) { glob -> files.none { PathGlob.matches(glob, it) } }
    }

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

    fun entryLine(taskPath: String, glob: String): String =
        "[yoriwake] $taskPath: dependsOn entry '$glob' matches no file in the repository, so it protects nothing; " +
            "check its spelling."

    /** [lastRun] marks a tag explain read from the last test run's record rather than from this run. */
    fun tagLine(taskPath: String, tag: Tag, lastRun: Boolean = false): String =
        "[yoriwake] $taskPath: tag '${DependsOn.TAG_PREFIX}${tag.glob}' on ${tag.classes.first()}" +
            (if (tag.classes.size > 1) " (${tag.classes.size} test classes)" else "") +
            (if (lastRun) ", as of the last test run," else "") +
            " matches no file in the repository, so it protects nothing; check its spelling."
}
