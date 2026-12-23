package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.select.Glob

/**
 * Changed paths that are no change to selection: an IDE's own state (under `ideStateStrict`, the
 * untracked part of it), the Kotlin Gradle plugin's untracked state, and what the build declares in
 * `notReadByTests` that neither its tests nor the build read. Every other changed file a
 * coverage map cannot see forces a full run.
 */
internal object NotRead {

    /** Rewritten by an IDE as you work, at any depth. A test that reads a tracked one needs `ideStateStrict`. */
    private val IDE_STATE_DIRECTORIES = setOf(".idea", ".vscode", ".fleet")

    /** Whether [path] is under an IDE state directory, or an IntelliJ module file. */
    fun isIdeState(path: String): Boolean =
        path.substringAfterLast('/').endsWith(".iml") ||
            path.split('/').dropLast(1).any { it in IDE_STATE_DIRECTORIES }

    /**
     * Which changed paths are an IDE's state and no change: all of them, or with [strict] only
     * those among [untracked], which an IDE rewrites as you work and no other checkout has. None is
     * when git could not list them, so each counts.
     */
    fun ideStateFilter(strict: Boolean, untracked: () -> Set<String>?): (String) -> Boolean {
        if (!strict) return ::isIdeState
        val local by lazy { untracked().orEmpty() }
        return { path -> isIdeState(path) && path in local }
    }

    /**
     * Whether [path] is under a `.kotlin` directory: the Kotlin Gradle plugin's own state, such as
     * the marker its compiler daemon keeps in `.kotlin/sessions/` while any build runs. Untracked,
     * it is no change; a tracked file there is one like any other.
     */
    fun isKotlinState(path: String): Boolean = ".kotlin" in path.split('/').dropLast(1)

    /**
     * Whether a root-relative path matches one of [globs] whole, `*` matching any characters,
     * slashes included.
     */
    fun declared(globs: List<String>): (String) -> Boolean {
        val patterns = globs.map(String::trim).filter(String::isNotEmpty).map { Regex(Glob.regex(it)) }
        return { path -> patterns.any { it.matches(path) } }
    }
}
