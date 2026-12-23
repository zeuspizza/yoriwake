package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.gradle.change.LooseSources
import io.github.zeuspizza.yoriwake.gradle.wiring.includedBuildDirs
import org.gradle.api.Project

/**
 * What `looseSourcesUnread` is judged by in this build, as plain values; null, so that no file is
 * loose, when a project's source directories cannot be told. [notReadByTests] is the project's own.
 */
internal fun looseSources(project: Project, notReadByTests: List<String>, memo: BuildMemo?): LooseSources? {
    val facts = projectFacts(project, memo)
    val declared = project.rootProject.allprojects.map { sourceDirectories(it) ?: return null }.flatten()
    return LooseSources(
        sourceDirs = (facts.allSourceDirs + declared).distinct(),
        projects = facts.moduleDirs,
        buildFiles = facts.buildFiles,
        unreported = facts.unreported,
        includedBuildDirs = includedBuildDirs(project),
        notReadByTests = notReadByTests,
    )
}
