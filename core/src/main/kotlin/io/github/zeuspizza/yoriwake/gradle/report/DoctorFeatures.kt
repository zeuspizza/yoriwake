package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathScope
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.report.Doctor.Finding
import java.io.File

/**
 * What the repository's recent commits say about how much selection will skip, before a first run:
 * the features that tracked it across projects, each with the share of the [CommitWindow] it
 * touches, judged by the run's own path rules. A build tool, a module count, a framework or a test
 * engine predicts nothing here.
 */
internal object DoctorFeatures {

    /** At most this many trees are named under [Doctor.Token.OUTSIDE_BUILD_PATHS]. */
    const val GROUPS = 5

    /**
     * The build's findings from [window]: the trees outside every source set and build file that no
     * `pathIgnore` default leaves out, by [declaration]. [unread] says why git could not list the
     * commits, which then gives one `not-checked` finding. On Maven, by [host], every such file
     * counts for every module.
     */
    fun build(window: CommitWindow.Window?, unread: String?, declaration: PathIgnore.Declaration?, host: Doctor.Host = Doctor.Host.GRADLE): List<Finding> {
        unread?.let { return listOf(Doctor.notChecked("The recent commits' changed files", it)) }
        if (window == null || window.size < 2) return emptyList()
        if (declaration == null) {
            return listOf(Doctor.notChecked("The recent commits' changed files outside the build", "the first test task's pathIgnore could not be read"))
        }
        val byGroup = LinkedHashMap<String, MutableSet<String>>()
        val shasTouching = mutableSetOf<String>()
        window.commits.forEach { commit ->
            commit.paths.filter { outside(it, declaration) }.forEach { path ->
                byGroup.getOrPut(group(path, declaration)) { mutableSetOf() } += commit.sha
                shasTouching += commit.sha
            }
        }
        if (byGroup.isEmpty()) return emptyList()
        val ranked = byGroup.entries.sortedWith(compareByDescending<Map.Entry<String, Set<String>>> { it.value.size }.thenBy { it.key })
        val details = ranked.take(GROUPS).map { (group, shas) ->
            val pathsInGroup = window.commits.flatMap { it.paths }.filter { group(it, declaration) == group }
            "${describe(group, pathsInGroup, declaration.rootDir)}: changed in ${window.share(shas.size)}"
        } + listOfNotNull(
            (ranked.size - GROUPS).takeIf { it > 0 }?.let { "and $it more ${if (it == 1) "tree" else "trees"}" },
        )
        return listOf(
            Finding(
                Doctor.Token.OUTSIDE_BUILD_PATHS.token, Doctor.Severity.WIDENS,
                "${window.share(shasTouching.size)} changed files outside every source set and build file that no " +
                    "pathIgnore default leaves out: a change there runs every test" +
                    if (host == Doctor.Host.GRADLE && byGroup.keys.any { inAProject(it, declaration) }) {
                        ", and one in a project's own directory those of each test task that can reach the project or the file"
                    } else "",
                remedy = "list a tree no test reads in pathIgnore; see ${Doctor.REFERENCE}#what-recent-commits-tell",
                details = details,
            ),
        )
    }

    /** The task's findings from [Doctor.TaskFacts.window]: commits outside its classpath, and an action no rule trusts. */
    fun task(facts: Doctor.TaskFacts): List<Finding> {
        val window = facts.window ?: return emptyList()
        if (facts.declined || window.size < 2) return emptyList()
        return listOfNotNull(outsideClasspath(facts, window), untrustedAction(facts, window))
    }

    /**
     * The commits whose every path a selecting run keeps is owned by a module not on the task's
     * classpath. Module ownership only: a compiled class naming such a path, or a build script
     * reaching across, keeps it in the run, which the doctor cannot know before a build.
     */
    private fun outsideClasspath(facts: Doctor.TaskFacts, window: CommitWindow.Window): Finding? {
        // With the setting on, another module's changed file counts for this task whatever its classpath.
        if (facts.settings[SettingsCatalog.otherModulesStrict]) return null
        val present = facts.presentModules
        if (present.isEmpty() || facts.moduleDirs.isEmpty()) return null
        val count = window.commits.count { commit ->
            val kept = commit.paths.filter { path -> facts.pathIgnore?.let { keeps(path, it) } ?: true }
            kept.isNotEmpty() && kept.all { path -> ClasspathScope.ownerOf(path, facts.moduleDirs)?.let { it.second !in present } == true }
        }
        if (count == 0) return null
        return Finding(
            Doctor.Token.COMMITS_OUTSIDE_CLASSPATH.token, Doctor.Severity.INFO,
            "up to ${window.share(count)} change only modules ${facts.taskPath} does not run with; selection can skip the task on those",
        )
    }

    /** A test-task action no rule trusts, with the commits that changed a build file, each of which it may refuse. */
    private fun untrustedAction(facts: Doctor.TaskFacts, window: CommitWindow.Window): Finding? {
        val action = facts.untrustedAction ?: return null
        val declaration = facts.pathIgnore ?: return null
        val count = window.commits.count { commit ->
            commit.paths.any { PathIgnore.protection(it, declaration) == PathIgnore.Protection.BUILD_FILE }
        }
        return Finding(
            Doctor.Token.UNTRUSTED_TEST_ACTION.token, Doctor.Severity.WIDENS,
            "${facts.taskPath} has an action no rule trusts (`$action`), so a commit that changes a build file may run " +
                "every test of the task: up to ${window.share(count)} changed one",
            remedy = "move the action's work into a task of its own, or into a jvmArgumentProviders entry or system " +
                "property the run reads as an input; in a test task type of your own, " +
                "do the same instead of overriding a method of Test; for Develocity's test retry, see ${Doctor.REFERENCE}#build-file-edits",
        )
    }

    /** Whether a selecting run keeps [path] under [declaration]: no entry or default matches it, or something protects it. */
    private fun keeps(path: String, declaration: PathIgnore.Declaration): Boolean =
        !declaration.matches(path) || PathIgnore.protection(path, declaration) != null

    /** Kept, and kept by nothing the build declares: neither a source set nor a build file. */
    private fun outside(path: String, declaration: PathIgnore.Declaration): Boolean =
        !declaration.matches(path) && PathIgnore.protection(path, declaration) == null

    /**
     * The tree [path] is counted under: the deepest module directory owning it and the next
     * directory below (`system-tests/`, `module-a/scripts/`), or that module's own files, keyed by
     * the module's directory and a star (a lone star at the root).
     */
    fun group(path: String, declaration: PathIgnore.Declaration): String {
        val owner = declaration.moduleDirs.filter { it.isNotEmpty() && path.startsWith("$it/") }.maxByOrNull { it.length }.orEmpty()
        val prefix = if (owner.isEmpty()) "" else "$owner/"
        val rest = path.removePrefix(prefix)
        return if ('/' in rest) "$prefix${rest.substringBefore('/')}/" else "$prefix*"
    }

    /** Whether [group] lies in a project other than the root's. */
    private fun inAProject(group: String, declaration: PathIgnore.Declaration): Boolean =
        declaration.moduleDirs.any { it.isNotEmpty() && group.startsWith("$it/") }

    /** "`system-tests/` (a Python project)", or the files at a module's root. */
    private fun describe(group: String, paths: List<String>, rootDir: File): String {
        if (group == "*") return "files at the root"
        if (group.endsWith("/*")) return "files at the root of `${group.removeSuffix("*")}`"
        val dir = File(rootDir, group)
        val kind = when {
            listOf("pyproject.toml", "setup.py").any { File(dir, it).isFile } ||
                dir.listFiles()?.any { it.name.startsWith("requirements") && it.name.endsWith(".txt") } == true -> "a Python project"
            File(dir, "package.json").isFile -> "a Node project"
            listOf("mkdocs.yml", "antora-playbook.yml").any { File(dir, it).isFile } || paths.any { it.endsWith(".mdx") } -> "a docs site"
            else -> "files"
        }
        return "`$group` ($kind)"
    }
}
