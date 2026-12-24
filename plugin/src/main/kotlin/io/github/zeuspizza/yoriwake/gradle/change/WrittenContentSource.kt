package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.wiring.extraTaskInputs
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File

/**
 * Under `testWrittenPathsUnread`, the content of those changed paths the run would not leave out: a
 * log the tests write and never read may grow without the task running again, while one a test read
 * or a class names forces, so each edit of it counts. Asked when Gradle fingerprints the task, as
 * [ChangedContentSource] is: the map may be restored, and the classes are compiled, after configuring.
 */
internal abstract class WrittenContentSource : ValueSource<String, WrittenContentSource.Parameters> {

    interface Parameters : ValueSourceParameters {
        val rootDir: Property<String>

        /** See [ChangedContentSource.Parameters.repositoryDir]. */
        val repositoryDir: Property<String>
        val paths: ListProperty<String>

        /** The whole change set, and every commit it was taken against. */
        val changed: ListProperty<String>
        val bases: ListProperty<String>
        val mapDir: Property<String>
        val classpath: ConfigurableFileCollection
        val testOutputs: ConfigurableFileCollection
        val buildDirs: ListProperty<String>

        /** The test task's input files: one of the project's beyond [classpath] and [testOutputs] keeps every path. */
        val taskInputs: ConfigurableFileCollection
    }

    override fun obtain(): String {
        val rootDir = File(parameters.rootDir.get())
        val paths = parameters.paths.get()
        val classpath = parameters.classpath.files
        val testOutputs = parameters.testOutputs.files
        val unread = unread(
            rootDir, File(parameters.mapDir.get()), parameters.bases.get(), parameters.changed.get(), paths,
            { extraTaskInputs(rootDir, parameters.taskInputs.files, classpath + testOutputs) },
        ) { candidates ->
            TaskArtifacts(classpath, parameters.buildDirs.get(), testOutputs)
                .pathsNamedInClasses(candidates, TaskArtifacts.Naming.FILE_NAME, ignoringCase = LetterCase.of(rootDir).ignored())
        }
        return ChangedContentSource.digest(rootDir, parameters.repositoryDir.orNull?.let(::File), paths - unread)
    }

    companion object {
        /** Those of [paths] a selecting run leaves out as [PathIgnore.UNTRACKED_UNREAD] ([PathIgnore.gated]); none when that cannot be told. */
        fun unread(
            rootDir: File,
            mapDir: File,
            bases: List<String>,
            changed: Collection<String>,
            paths: Collection<String>,
            taskInputs: () -> List<String>,
            namedInClasses: (Collection<String>) -> Set<String>,
        ): Set<String> = runCatching {
            val judged = UntrackedUnread.judge(rootDir, mapDir, bases, changed, paths)
            val unread = judged?.let { it.seen - it.read }.orEmpty()
            if (unread.isEmpty() || !PathIgnore.recordsEveryJvm(mapDir) || taskInputs().isNotEmpty()) emptySet()
            else unread - namedInClasses(unread)
        }.getOrDefault(emptySet())
    }
}
