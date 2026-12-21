package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection

/**
 * The recent commits the doctor judges a repository by, each with the paths it changed against its
 * first parent: the commits of the newest usable replay, else the last [FALLBACK] first-parent
 * commits up to HEAD. Read with one `git log`; no build and no test runs.
 */
internal object CommitWindow {

    /** How many first-parent commits the window holds when no usable replay names one. */
    const val FALLBACK = 50

    /** One commit and the paths it changed, root-relative; a rename is its old and its new path. */
    data class Commit(val sha: String, val paths: List<String>)

    /**
     * The commits read, newest first. [replay] when they are a replay's; else [asked] is how many
     * were asked for, more than were read when the history is shorter.
     */
    class Window(
        val commits: List<Commit>,
        val replay: Boolean,
        val asked: Int,
        /** How many first-parent commits the history holds up to the window's newest, when read. */
        val history: Int? = null,
    ) {
        val size: Int get() = commits.size

        /** How the window is named beside a count: "replay window", "last 50 commits". */
        val label: String
            get() = when {
                replay -> "replay window"
                size < asked -> "last $size commits; fewer than $asked in history"
                else -> "last $size commits"
            }

        /** "3 of 50 commits (last 50 commits)". */
        fun share(count: Int): String = "$count of $size commits ($label)"
    }

    /**
     * The window over the replay's [replayLast] and the [replayCommits] first-parent commits up to it
     * when a usable replay names them, else the last [FALLBACK] up to HEAD; null when git could not
     * list them. A merge's paths are those against its first parent.
     */
    fun read(git: ChangeDetection.Runner, replayLast: String? = null, replayCommits: Int? = null): Window? {
        val replay = replayLast != null && replayCommits != null && replayCommits > 0
        val count = if (replay) replayCommits!! else FALLBACK
        val lines = git.run(
            // Unquoted, so a path with non-ASCII characters matches a root or a group as written; and
            // without the lines `log.showSignature` adds, which would read as paths.
            listOf(
                "-c", "core.quotePath=false", "log", "--no-show-signature", "--first-parent", "--diff-merges=first-parent", "--no-renames", "--relative", "--name-only",
                "--format=$MARK%H", "-n", count.toString(), if (replay) replayLast!! else "HEAD", "--",
            ),
        ) ?: return null
        val history = if (replay) git.run(listOf("rev-list", "--first-parent", "--count", replayLast!!))?.firstOrNull()?.trim()?.toIntOrNull() else null
        return Window(parse(lines), replay, count, history)
    }

    /** The commits in `git log --format=<MARK>%H --name-only` output, in its order. */
    fun parse(lines: List<String>): List<Commit> {
        val commits = mutableListOf<Commit>()
        var sha: String? = null
        val paths = mutableListOf<String>()
        fun flush() {
            sha?.let { commits += Commit(it, paths.distinct()) }
            paths.clear()
        }
        lines.filter(String::isNotBlank).forEach { line ->
            if (line.startsWith(MARK)) {
                flush()
                sha = line.removePrefix(MARK).trim()
            } else if (sha != null) {
                paths += line
            }
        }
        flush()
        return commits
    }

    private const val MARK = "yoriwake-commit "
}
