package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.gradle.ON_DEMAND_PROPERTY
import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.report.LeftOutTests
import org.gradle.api.Project
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.File
import java.util.Properties

/** The command a person or an agent is told to run so that yoriwake chooses the tests. */
internal object SelectingCommand {
    /** Has Gradle configure the whole build, as yoriwake declines one configured on demand. The server passes it to each build it starts. */
    const val WHOLE_BUILD = "-D$ON_DEMAND_PROPERTY=false"

    fun of(task: String, onDemand: Boolean, base: String? = null): String = of(listOf(task), onDemand, base)

    fun of(tasks: Collection<String>, onDemand: Boolean, base: String?): String =
        "./gradlew ${tasks.joinToString(" ") { task -> LeftOutTests.quoted(task) }} -P${Settings.SELECT}" + (base?.let { " -P${Settings.BASE}=${LeftOutTests.quoted(it)}" } ?: "") + (if (onDemand) " $WHOLE_BUILD" else "")

    /** The command that reports the changed lines no recorded test executes, for the build at [buildPath] of the build tree. */
    fun coverage(buildPath: String, onDemand: Boolean, base: String): String =
        "./gradlew ${LeftOutTests.quoted(if (buildPath.isEmpty()) ChangedCoverageTask.NAME else "$buildPath:${ChangedCoverageTask.NAME}")} " +
            "-P${Settings.BASE}=${LeftOutTests.quoted(base)}" + (if (!onDemand) "" else " $WHOLE_BUILD")

    /**
     * Whether a build that says nothing of it is configured on demand here. This one is not, or yoriwake had
     * declined it: a `-D` or flag of its own may say so, which the next command does not have.
     */
    fun onDemandByDefault(project: Project): Provider<Boolean> = project.providers.of(OnDemandByDefault::class.java) {
        // An included build is configured as the build that includes it says.
        val outermost = generateSequence(project.gradle) { it.parent }.last()
        it.parameters.userHome.set(outermost.gradleUserHomeDir)
        it.parameters.rootDir.set(project.provider { outermost.rootProject.projectDir })
        it.parameters.installation.set(outermost.gradleHomeDir)
    }

    /** By the first that names it: the later of the [options] given to Gradle's client, then the [files]. */
    fun onDemandBy(options: List<String?>, files: List<File?>): Boolean {
        val given = Regex("""(?:^|[\s"'])-D${Regex.escape(ON_DEMAND_PROPERTY)}=(\w+)""")
        val said = options.asReversed().firstNotNullOfOrNull { given.findAll(it.orEmpty()).lastOrNull()?.groupValues?.get(1) }
            ?: files.firstNotNullOfOrNull { file ->
                runCatching { file?.reader()?.use { Properties().apply { load(it) } } }.getOrNull()?.getProperty(ON_DEMAND_PROPERTY)
            }
        return said?.trim().toBoolean()
    }
}

/** Read as a value of its own, so that a stored configuration is not discarded over the rest of what it reads. */
internal abstract class OnDemandByDefault : ValueSource<Boolean, OnDemandByDefault.Parameters> {
    interface Parameters : ValueSourceParameters {
        val userHome: Property<File>
        val rootDir: Property<File>
        val installation: Property<File>
    }

    override fun obtain(): Boolean = SelectingCommand.onDemandBy(
        listOf(System.getenv("JAVA_OPTS"), System.getenv("GRADLE_OPTS")),
        listOf(parameters.userHome, parameters.rootDir, parameters.installation).map { File(it.orNull ?: return@map null, "gradle.properties") },
    )
}
