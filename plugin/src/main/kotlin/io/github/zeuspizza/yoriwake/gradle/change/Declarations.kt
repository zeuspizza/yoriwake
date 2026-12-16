package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.select.AlwaysRun
import io.github.zeuspizza.yoriwake.agent.select.PathGlob
import org.gradle.api.InvalidUserDataException

/**
 * The build's `dependsOn` entries: a `Test` task of this project and a glob of paths its tests
 * depend on in ways coverage cannot see. A changed path one matches runs that task in full, or,
 * for an entry scoped to test patterns, the tests they name. Read at configuration, so a wrong
 * entry fails the build rather than protecting nothing.
 */
internal object Declarations {

    /**
     * One entry: the task it names, its glob as written, the glob over root-relative paths, and the
     * test patterns it is scoped to, null for one that runs the whole task.
     */
    data class Declaration(
        val task: String,
        val glob: String,
        val resolved: String,
        val tests: List<String>? = null,
    ) : java.io.Serializable

    /**
     * [entries] as `task=glob` or `task=glob{pattern,...}`, with globs resolved against [projectDir]
     * (relative to the root, `""` for the root project), or a failure naming [owner] and the entry.
     * [testTasks] are this project's `Test` task names: an entry naming none of them would declare
     * for nothing.
     */
    fun parse(entries: List<String>, projectDir: String, owner: String, testTasks: Set<String>): List<Declaration> =
        entries.map { entry ->
            val task = entry.substringBefore('=', "")
            val rest = entry.substringAfter('=', "")
            // A glob holds no brace (PathGlob refuses one), so a trailing `{...}` is the test patterns.
            val scoped = rest.endsWith("}") && '{' in rest
            val glob = if (scoped) rest.substringBeforeLast('{') else rest
            fun refuse(why: String): Nothing = throw InvalidUserDataException(
                "[yoriwake] $owner: dependsOn holds '$entry', which $why. An entry is a `Test` task's name, `=`, " +
                    "and an Ant-style glob relative to this project, or to the root project with a leading `/`: " +
                    "`*` and `?` within a directory, `**` as a whole segment for any number of directories; " +
                    "optionally followed by `{pattern,...}`, the tests a matching change runs, as `alwaysRun` names them."
            )
            if (task.isEmpty() || '=' !in entry) refuse("is not `task=glob`")
            if (task !in testTasks) {
                refuse("names no `Test` task of this project (it has ${testTasks.sorted().joinToString().ifEmpty { "none" }})")
            }
            PathGlob.problem(glob)?.let { refuse("has a glob that $it") }
            val tests = if (!scoped) null else rest.substringAfterLast('{').dropLast(1).split(',').map(String::trim).also { patterns ->
                if (patterns.any(String::isEmpty)) refuse("has an empty test pattern")
                patterns.forEach { pattern ->
                    if (pattern.startsWith("@")) refuse("names an annotation, '$pattern', which a scoped entry does not take")
                    if ('{' in pattern || '}' in pattern || ';' in pattern || '=' in pattern) refuse("has a test pattern, '$pattern', that is not a name")
                    runCatching { AlwaysRun.from(pattern) }.onFailure {
                        refuse("has a test pattern, '$pattern', that would run every test of the task: use `task=glob` for that")
                    }
                }
            }
            Declaration(task, glob, PathGlob.resolve(glob, projectDir), tests)
        }
}
