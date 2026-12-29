package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import java.io.File

/**
 * What a change added, line by line: the new side of `git diff` from [base] to the working tree, and
 * every line of an untracked file. Paths are relative to the build's root; what lies outside is left out.
 */
internal class ChangedLines(
    val base: String,
    /** Each changed file that is there: its added or edited lines, null for all of them. */
    val lines: Map<String, Set<Int>?>,
    /** The files that were not there at [base]. */
    val added: Set<String>,
    val deleted: Set<String>,
) {

    companion object {

        /**
         * The change since the merge base of `HEAD` and [ref], as a pull request shows it. Null when git
         * cannot tell, as in a clone too shallow to hold the merge base.
         */
        fun since(rootDir: File, ref: String, buildOutput: Collection<String>): ChangedLines? {
            require(!ref.startsWith("-")) { "[yoriwake] ${io.github.zeuspizza.yoriwake.gradle.SettingNames.BASE} must be a git revision, but starts with a dash: $ref" }
            fun git(vararg arguments: String) = ChangeDetection.rawGit(rootDir, listOf("-c", "core.quotePath=false") + arguments)
            val base = git("merge-base", "--end-of-options", "HEAD", ref)?.lineSequence()?.firstOrNull()?.takeIf(String::isNotBlank) ?: return null
            val names = git("diff", "--name-status", "--no-renames", "--relative", "--ignore-submodules=none", "-z", "--end-of-options", base) ?: return null
            val patch = git(
                "diff", "-U0", "--inter-hunk-context=0", "--no-color", "--no-ext-diff", "--no-textconv", "--find-renames", "--relative",
                "--src-prefix=a/", "--dst-prefix=b/", "--end-of-options", base,
            ) ?: return null
            val untracked = git("ls-files", "--others", "--exclude-standard", "-z")?.split('\u0000')?.filter(String::isNotEmpty) ?: return null
            val new = untracked.filterNot { path -> buildOutput.any { path == it || path.startsWith("$it/") } }
            val status = names.split('\u0000').filter(String::isNotEmpty).chunked(2).filter { it.size == 2 }.associate { (kind, path) -> path to kind }
            val hunks = parse(patch)
            val deleted = status.filterValues { it == "D" }.keys - new.toSet()
            return ChangedLines(
                base,
                // A moved file counts by what was edited in it, and one that only moved not at all.
                // One git calls binary has no hunks, and one whose mode alone moved has none either: only the first changed.
                (status.keys - deleted).filter { it in hunks }.associateWith { hunks[it] } + new.associateWith { null },
                status.filterValues { it == "A" }.keys + new,
                deleted,
            )
        }

        private val HUNK = Regex("""^@@ -\d+(?:,(\d+))? \+(\d+)(?:,(\d+))? @@""")

        /** The new side of a patch without context: each file's changed lines, null for one git shows as binary. */
        fun parse(patch: String): Map<String, Set<Int>?> {
            val files = LinkedHashMap<String, MutableSet<Int>?>()
            var file: String? = null
            // Lines of the hunk still to come, whose text may look like a header.
            var body = 0
            for (line in patch.split('\n')) {
                if (body > 0) {
                    if (!line.startsWith("\\")) body--
                    continue
                }
                if (line.startsWith("+++ ")) {
                    file = pathOf(line.removePrefix("+++ "))
                    file?.let { files[it] = sortedSetOf() }
                } else if (line.startsWith("Binary files ") && line.endsWith(" differ")) {
                    pathOf(line.removeSuffix(" differ").substringAfterLast(" and "))?.let { files[it] = null }
                } else {
                    val (removed, start, count) = HUNK.find(line)?.destructured ?: continue
                    val added = if (count.isEmpty()) 1 else count.toInt()
                    body = added + if (removed.isEmpty()) 1 else removed.toInt()
                    file?.let { files[it]?.addAll(start.toInt() until start.toInt() + added) }
                }
            }
            return files
        }

        /** The path of a header, or null for `/dev/null`. git ends one that holds a space with a tab, and quotes one with a quote or a control character. */
        private fun pathOf(header: String): String? {
            val plain = header.removeSuffix("\t")
            val name = if (plain.startsWith("\"") && plain.endsWith("\"")) unquoted(plain.substring(1, plain.length - 1)) else plain
            return if (name.startsWith("b/")) name.removePrefix("b/") else null
        }

        private val ESCAPE = Regex("""\\([0-7]{3}|.)""")

        private fun unquoted(text: String): String = ESCAPE.replace(text) { found ->
            when (val code = found.groupValues[1]) {
                "t" -> "\t"
                "n" -> "\n"
                "r" -> "\r"
                "a" -> "\u0007"
                "b" -> "\b"
                "f" -> "\u000c"
                "v" -> "\u000b"
                else -> if (code.length == 3) code.toInt(8).toChar().toString() else code
            }
        }
    }
}
