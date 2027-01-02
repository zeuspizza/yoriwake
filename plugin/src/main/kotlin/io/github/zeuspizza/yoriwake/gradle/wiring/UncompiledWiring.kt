package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.change.SOURCE_SUFFIXES
import io.github.zeuspizza.yoriwake.gradle.change.UncompiledSources
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.facts.SourceSetFacts
import io.github.zeuspizza.yoriwake.gradle.facts.projectFacts
import io.github.zeuspizza.yoriwake.gradle.report.LastRun
import java.io.File
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test

/**
 * Has a selecting run of [test] name each changed class source whose classes are still those of an earlier
 * version ([UncompiledSources]). [changed] is the run's change set, empty where it has none: what an earlier
 * run noted is asked all the same.
 *
 * A condition, as an action of the task does not run where Gradle finds it up to date, which is what it finds
 * when a run over an edit it missed is started again; and not one on the outputs, which Gradle stops asking at the first that says no.
 * It is asked once the tasks before the tests have compiled, from a reused configuration cache entry too.
 */
internal fun nameUncompiledSources(
    project: Project, test: Test, mapDir: File, memo: BuildMemo?, changed: List<String> = emptyList(), stamp: String? = null,
) {
    val rootDir = project.rootDir
    val facts = projectFacts(project, memo)
    val buildDirs = facts.buildDirs.values.map(::File)
    val holders = holdersOf(changed.filter { path -> SOURCE_SUFFIXES.any(path::endsWith) }, facts.sourceSets.values.flatten())
    // Absent, never thrown: the configuration cache resolves it as it stores its entry.
    val classDirs = project.provider {
        runCatching { holders.mapValues { (_, sets) -> sets.flatMap { it.classes.files } } }.getOrNull()
    }
    val once = AdvisedOnce.of(project).also(test::usesService)
    test.onlyIf("yoriwake looked for changed sources that were not compiled") { each ->
        val task = each as Test
        runCatching {
            val outputs = classDirs.orNull.orEmpty()
            val before = UncompiledSources.named(mapDir)
            val named = UncompiledSources.check(
                UncompiledSources.Asked(
                    mapDir, rootDir, changed, stamp,
                    classDirs = { path -> directoriesAbove(path).flatMap { outputs[it].orEmpty() }.distinct().toList() },
                    UncompiledSources.Loaded(task.classpath.files, task.testClassesDirs.files, buildDirs),
                ),
            )
            // Where the task does not run again, the last run's answer would still call a source uncompiled that is
            // compiled by now and left the classes as they were, or pass over one. A run writes its own.
            if (named != before) LastRun.fileIn(mapDir).delete()
            if (named.isNotEmpty()) {
                named.filter { once.get().firstToName(it) }.takeIf { it.isNotEmpty() }?.let { task.logger.warn(UncompiledSources.line(task.path, it)) }
            }
        }.onFailure { task.logger.info("[yoriwake] ${task.path}: could not look for changed sources that were not compiled ($it)") }
        true
    }
}

/** The source directories of [sets] one of [sources] lies in, each with the source sets it belongs to. */
private fun holdersOf(sources: Collection<String>, sets: Collection<SourceSetFacts>): Map<String, List<SourceSetFacts>> {
    val above = sources.flatMapTo(HashSet(), ::directoriesAbove)
    return sets.flatMap { set -> set.sourceDirs.filter(above::contains).map { it to set } }.groupBy({ it.first }, { it.second })
}

private fun directoriesAbove(path: String): Sequence<String> =
    generateSequence(path.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "") }.takeWhile(String::isNotEmpty)
