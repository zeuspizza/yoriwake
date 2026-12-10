package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.report.TrialReport
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File

/**
 * Whether a trial can leave the working tree as it found it, checked at configuration time: Gradle
 * and the compilers write before any task of ours could look. Answers the refusal, or the baseline
 * the trial's report compares the tree with at the end, and when the trial started.
 *
 * The start time makes every answer new, so the configuration cache never reuses an entry and the
 * checks run again on every trial.
 */
internal abstract class TrialPreconditions : ValueSource<String, TrialPreconditions.Parameters> {

    interface Parameters : ValueSourceParameters {
        val rootDir: Property<String>
        /** Unset when no `--project-cache-dir` was passed. */
        val projectCacheDir: Property<String>
        val buildDirs: ListProperty<String>
        /** The command the user ran, to print back with the missing argument added. */
        val command: Property<String>
    }

    override fun obtain(): String {
        val started = System.currentTimeMillis()
        val root = File(parameters.rootDir.get())
        val git = ChangeDetection.directRunner(root)
        val top = git.run(listOf("rev-parse", "--show-toplevel"))?.firstOrNull()?.let(::File)?.canonicalFile
            ?: return refused("$root is not in a git work tree, so the trial could not tell what it changed.")
        val cacheDir = parameters.projectCacheDir.orNull?.let { File(it).canonicalFile }
        if (cacheDir == null || cacheDir.startsWith(top)) {
            return refused(
                "Gradle keeps its project cache inside the work tree unless told otherwise, and the trial " +
                    "must not leave files there. Run it with the project cache outside the tree:\n" +
                    "  ${parameters.command.get()} --project-cache-dir <a directory outside $top>"
            )
        }
        val inside = parameters.buildDirs.get().map { File(it).canonicalFile }.filter { it.startsWith(top) }.distinct()
        if (inside.isNotEmpty()) {
            val relative = inside.map { it.relativeTo(top).invariantSeparatorsPath + "/" }
            // Prints each path git ignores; it exits non-zero when none is, which the runner answers as null.
            val ignored = git.run(listOf("check-ignore", "--") + relative).orEmpty().map { it.trimEnd('/') }.toSet()
            val notIgnored = relative.map { it.trimEnd('/') }.filter { it !in ignored }
            if (notIgnored.isNotEmpty()) {
                return refused(
                    "these build directories are neither ignored by git nor outside the work tree, so the " +
                        "trial would leave files there: ${notIgnored.joinToString(", ")}. Ignore them in " +
                        ".gitignore (the trial edits no file of yours) and run it again."
                )
            }
        }
        val snapshot = TrialReport.snapshot(git, top)
            ?: return refused("git could not list the working tree's status, so the trial could not tell what it changed.")
        return buildString {
            append(OK).append('\t').append(started).append('\t').append(top.path).append('\n')
            snapshot.forEach { (line, hash) -> append(hash).append('\t').append(line).append('\n') }
        }
    }

    private fun refused(reason: String) = "$REFUSED\t$reason"

    /** What [obtain] answered, read back. */
    sealed class Answer {
        class Refused(val reason: String) : Answer()
        class Baseline(val started: Long, val top: File, val status: Map<String, String>) : Answer()
    }

    companion object {
        private const val OK = "ok"
        private const val REFUSED = "refused"

        fun parse(value: String): Answer {
            if (value.startsWith("$REFUSED\t")) return Answer.Refused(value.removePrefix("$REFUSED\t"))
            val lines = value.lines()
            val (_, started, top) = lines.first().split('\t', limit = 3)
            val status = lines.drop(1).filter(String::isNotEmpty).associate { line ->
                val (hash, status) = line.split('\t', limit = 2)
                status to hash
            }
            return Answer.Baseline(started.toLong(), File(top), status)
        }
    }
}
