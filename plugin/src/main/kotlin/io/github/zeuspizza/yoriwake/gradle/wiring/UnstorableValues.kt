package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.facts.LateFiles
import io.github.zeuspizza.yoriwake.gradle.facts.earlyFiles
import io.github.zeuspizza.yoriwake.gradle.facts.foreignInputOf
import io.github.zeuspizza.yoriwake.gradle.facts.foreignValueIn
import io.github.zeuspizza.yoriwake.gradle.facts.keepsNoEntry
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.testing.Test

/**
 * How a task other than [test] reads what the build gives [test]: its arguments, inputs and properties. It
 * may not hold the test task, so it asks before the configuration cache stores its entry, and where one of
 * them comes of a value source with a build service ([foreignValueIn]) Gradle would then fail the build.
 * There the command runs without an entry, and every value is read as the task runs. Gradle before 9.0
 * cannot be asked for that, so nothing is read and the task says so ([refusal]).
 */
internal class UnstorableValues private constructor(private val project: Project, private val test: Test) {

    /** Whether Gradle runs the command without an entry where there is a [source]. */
    private var degrades = false

    /** The type of the first such value source, looked for once the build is configured. */
    private val source: String? by lazy { find() }

    private val reads: Boolean by lazy { degrades || keepsNoEntry(project) || source == null }

    /** Why a task reads nothing, in the words it prints; absent where it reads. */
    val refusal: Provider<String> = project.provider {
        if (reads) null else "the test JVM's arguments or the test task's inputs come of the value source $source, which this " +
            "Gradle's configuration cache cannot store once it was read. Run the command again with --no-configuration-cache"
    }

    /** What [read] gives of [test], absent with a [refusal]. */
    fun <T : Any> reading(read: () -> T?): Provider<T> = project.provider { if (reads) read() else null }

    private fun find(): String? {
        fun among(value: () -> Any?) = runCatching { foreignValueIn(value()).source }.getOrNull()
        test.jvmArgumentProviders.firstNotNullOfOrNull { among { it } }?.let { return it }
        among { test.systemProperties }?.let { return it }
        foreignInputOf(test)?.let { return it }
        val late = mutableListOf<LateFiles>()
        earlyFiles(test.inputs.files, late = late)
        return late.firstOrNull()?.source
    }

    companion object {
        /** For [task], which reads [test] through what this returns. */
        fun of(project: Project, test: Test, task: DefaultTask): UnstorableValues = UnstorableValues(project, test).apply {
            degrades = askForNoEntry(task, project.provider { source?.let { "the test task's arguments or inputs come of the value source $it" } })
        }

        /** Has Gradle run the command without an entry where [reason] has a value; false where it cannot be asked. In Gradle since 9.0, and not public. */
        private fun askForNoEntry(task: DefaultTask, reason: Provider<String>): Boolean = runCatching {
            Class.forName("org.gradle.api.internal.ConfigurationCacheDegradation", false, DefaultTask::class.java.classLoader).methods
                .single { it.name == "requireDegradation" && it.parameterTypes.last() == Provider::class.java }.invoke(null, task, reason)
        }.isSuccess
    }
}
