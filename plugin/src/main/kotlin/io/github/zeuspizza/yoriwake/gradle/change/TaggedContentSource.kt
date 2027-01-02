package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.select.PathGlob
import io.github.zeuspizza.yoriwake.gradle.bytecode.QueryScan
import io.github.zeuspizza.yoriwake.gradle.wiring.isAgentJar
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File

/**
 * The content of those changed paths only a `yoriwake-depends-on:` tag can make count, such as an
 * unrelated module's class source: of each path a tag in the test task's compiled classes names, or
 * of every one when the tags cannot be told. Asked when Gradle fingerprints the task, as
 * [ChangedContentSource] is, once those classes are compiled.
 */
internal abstract class TaggedContentSource : ValueSource<String, TaggedContentSource.Parameters> {

    interface Parameters : ValueSourceParameters {
        val rootDir: Property<String>

        /** See [ChangedContentSource.Parameters.repositoryDir]. */
        val repositoryDir: Property<String>
        val paths: ListProperty<String>

        /** The test task's project directory relative to the root, which a tag's glob is relative to. */
        val projectDir: Property<String>

        /** The test runtime classpath and the test classes. */
        val classes: ConfigurableFileCollection
        val gradleUserHome: Property<String>
    }

    override fun obtain(): String {
        val home = File(parameters.gradleUserHome.get())
        return ChangedContentSource.digest(
            File(parameters.rootDir.get()), parameters.repositoryDir.orNull?.let(::File),
            named(parameters.paths.get(), parameters.classes.files.filterNot { isLibrary(it, home) }, parameters.projectDir.get()),
        )
    }

    companion object {
        /** Those of [paths] a tag in [classes] names for a test of [projectDir]; all of them when the tags cannot be told. */
        fun named(paths: List<String>, classes: Collection<File>, projectDir: String, budget: Long = QueryScan.TAG_BUDGET_BYTES): List<String> {
            return named(paths, QueryScan.dependsOnGlobs(classes, budget) ?: return paths, projectDir)
        }

        /** Those of [paths] one of [globs] names, as tags write them, for a test of [projectDir]; all of them when one is no glob. */
        fun named(paths: List<String>, globs: Set<String>, projectDir: String): List<String> {
            if (globs.any { PathGlob.problem(it) != null || it.any(Char::isISOControl) }) return paths
            val resolved = globs.map { PathGlob.resolve(it, projectDir) }
            return paths.filter { path -> resolved.any { PathGlob.matches(it, path) } }
        }

        /** Whether [file] is a dependency Gradle downloaded, or the agent, whose own constants are no tag. */
        fun isLibrary(file: File, gradleUserHome: File): Boolean =
            isAgentJar(file) || file.absoluteFile.startsWith(File(gradleUserHome, "caches").absoluteFile) && !isTransformed(file, gradleUserHome)
    }
}
