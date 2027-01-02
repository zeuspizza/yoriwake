package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.agent.select.PathGlob
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ChangedContentSource
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathScope
import io.github.zeuspizza.yoriwake.gradle.change.Declarations
import io.github.zeuspizza.yoriwake.gradle.change.KeptSources
import io.github.zeuspizza.yoriwake.gradle.change.KeptSourcesSource
import io.github.zeuspizza.yoriwake.gradle.change.NotRead
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.TaggedContentSource
import io.github.zeuspizza.yoriwake.gradle.change.WrittenContentSource
import io.github.zeuspizza.yoriwake.gradle.change.cachedRunner
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.DirectorySpelling
import io.github.zeuspizza.yoriwake.gradle.facts.normalizeSeparators
import io.github.zeuspizza.yoriwake.gradle.facts.projectFacts
import java.io.File
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.testing.Test

// What the selecting half of the Test-task wiring adds to the task's inputs beside the change set's names.

internal const val JUDGED_BY_CLASSPATH = "yoriwakeContentJudgedByClasspath"

/** The one whose value lists the task's classpath. */
internal const val TAGGED_CONTENT = "yoriwake.changedTagged"

/**
 * Whether [test] has an input here whose value lists its classpath. `inputs.properties` asks each input for
 * its value, so another task must not read it: it may run before the tasks that make that classpath.
 */
internal fun hasContentJudgedByClasspath(test: Test): Boolean = test.extensions.extraProperties.has(JUDGED_BY_CLASSPATH)

/**
 * Makes the content of the changed paths an input of [test], for each whose second edit nothing else of
 * the task's inputs holds: a run over it would be up to date with the first edit's result, and run no
 * test. Each input only when it has a path to count, so a build without one keeps its key:
 *
 * - `yoriwake.changedContent`, the paths that can run the task or a test whatever the tests declare:
 *   one coverage cannot see; a class source of this project, or of none this build configures
 *   (`buildSrc`, an included build); one a `dependsOn` entry matches; and with [everyPath] each one.
 * - `yoriwake.changedTagged`, those only a `yoriwake-depends-on:` tag can make count: another module's
 *   class source, which would run every unrelated module's task again on each edit, and an IDE's
 *   state and a [notReadByTests] entry's paths. Under
 *   [ideStateStrict] a tracked IDE file is among the first.
 * - `yoriwake.changedWritten`, under `testWrittenPathsUnread` alone: those of the first that a file the
 *   tests write and never read may be, which only the map tells ([WrittenContentSource]). Each is among
 *   the second too: a tag selects its test by a path the run left out.
 * - `yoriwake.changedSources`, another module's class sources: those the last run over the same changes
 *   counted, for whatever reason, which only a run tells ([KeptSources]).
 *
 * Each goes to [input]. Returned is whether `yoriwake.changedSources` tells what every source holds, null
 * where there is none ([KeptSources.tellsAll]).
 *
 * What [ignore] leaves out is in the change set's own input by content ([ignoredContentDigest]).
 */
internal fun changedContentInputs(
    project: Project,
    test: Test,
    paths: List<String>,
    unmappable: Collection<String>,
    ignore: PathIgnore.Declaration?,
    declarations: List<Declarations.Declaration>,
    notReadByTests: List<String>,
    everyPath: Boolean,
    projectDir: String,
    ideStateStrict: Boolean,
    mapDir: File,
    bases: List<String>,
    facts: ClasspathFacts,
    buildMemo: BuildMemo?,
    input: (name: String, value: Provider<String>) -> Unit,
): (() -> Boolean)? {
    // Kept whatever an entry says, and not found by that input: a path outside the root, and one git quotes.
    val read = paths.filterNot { ignore != null && ignore.matches(it) && !ignore.liesOutside(it) && !it.startsWith('"') }
    if (read.isEmpty()) return null
    val rootDir = project.rootDir
    val git = ChangeDetection.cachedRunner(project.providers, rootDir, buildMemo)
    val unseen = unmappable.toSet()
    val declaredUnread = NotRead.declared(notReadByTests)
    val spelled by lazy { DirectorySpelling(read, LetterCase.IGNORED).of(facts.moduleDirs) }
    val isIdeState = NotRead.ideStateFilter(ideStateStrict) { ChangeDetection.untrackedSince(git, rootDir, bases, projectFacts(project, buildMemo).buildOutput) }
    val (forcing, asked) = read.partition { path ->
        val noChange = { isIdeState(path) || declaredUnread(path) }
        // A path in no module by the build's own spelling counts too: elsewhere than on macOS and Windows the other name is another directory.
        val owner = {
            val written = ClasspathScope.ownerOf(path, facts.moduleDirs)?.second
            if (written == null || written == facts.ownPath) written else ClasspathScope.ownerOf(path, spelled)?.second
        }
        everyPath || declarations.any { PathGlob.matches(it.resolved, path) } ||
            !noChange() && (path.normalizeSeparators() in unseen || owner().let { it == null || it == facts.ownPath })
    }
    val (written, counted) = forcing.partition { path ->
        ignore?.untrackedUnread == true && declarations.none { PathGlob.matches(it.resolved, path) } &&
            PathIgnore.protection(path, ignore, entry = PathIgnore.UNTRACKED_UNREAD) == null
    }
    val repositoryDir = git.run(listOf("rev-parse", "--show-toplevel"))?.firstOrNull()?.let(::File)
        ?.takeIf { top -> runCatching { top.canonicalFile != rootDir.canonicalFile }.getOrDefault(true) }?.path
    if (counted.isNotEmpty()) {
        // One provider per task: Gradle keeps a provider's value for the build, and a task between two
        // test tasks can rewrite a file both count.
        input(
            "yoriwake.changedContent",
            project.providers.of(ChangedContentSource::class.java) {
                it.parameters.rootDir.set(rootDir.path)
                it.parameters.repositoryDir.set(repositoryDir)
                it.parameters.paths.set(counted)
            },
        )
    }
    if (written.isNotEmpty()) {
        input(
            "yoriwake.changedWritten",
            project.providers.of(WrittenContentSource::class.java) {
                it.parameters.rootDir.set(rootDir.path)
                it.parameters.repositoryDir.set(repositoryDir)
                it.parameters.paths.set(written)
                it.parameters.changed.set(paths)
                it.parameters.bases.set(bases)
                it.parameters.mapDir.set(mapDir.path)
                it.parameters.classpath.from(facts.classpath)
                it.parameters.testOutputs.from(facts.testOutputs)
                it.parameters.buildDirs.set(facts.buildDirs.values.toList())
                it.parameters.taskInputs.from(test.inputs.files)
            },
        )
    }
    val tagged = asked + written
    val sources = KeptSources.among(paths, facts.moduleDirs, facts.ownPath)
    if (sources.any(asked::contains)) {
        input(
            "yoriwake.changedSources",
            project.providers.of(KeptSourcesSource::class.java) {
                it.parameters.rootDir.set(rootDir.path)
                it.parameters.mapDir.set(mapDir.path)
                it.parameters.changed.set(paths)
                it.parameters.sources.set(sources)
            },
        )
    }
    if (tagged.isNotEmpty()) {
        input(
            TAGGED_CONTENT,
            project.providers.of(TaggedContentSource::class.java) {
                it.parameters.rootDir.set(rootDir.path)
                it.parameters.repositoryDir.set(repositoryDir)
                it.parameters.paths.set(tagged)
                it.parameters.projectDir.set(projectDir)
                it.parameters.classes.from(facts.classpath, facts.testOutputs)
                it.parameters.gradleUserHome.set(project.gradle.gradleUserHomeDir.path)
            },
        )
    }
    return if (sources.none(asked::contains)) null else { -> KeptSources.tellsAll(mapDir, rootDir, paths, sources) }
}
