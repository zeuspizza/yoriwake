package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.JavaAgents
import io.github.zeuspizza.yoriwake.gradle.capture.StartOptions
import io.github.zeuspizza.yoriwake.gradle.capture.withoutKey
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import io.github.zeuspizza.yoriwake.gradle.facts.HandedPlaces
import io.github.zeuspizza.yoriwake.gradle.facts.handedPathTokens
import java.io.File
import java.io.Serializable
import java.security.MessageDigest
import java.util.UUID
import org.gradle.api.Project
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.testing.Test
import org.gradle.internal.jvm.Jvm
import org.gradle.process.internal.DefaultProcessForkOptions
import org.gradle.process.internal.JavaForkOptionsFactory

/**
 * The environment a test task starts its JVM with, in a form another task may keep: what the build made
 * of it for that task, and no value of a variable the task inherits, which the configuration cache would
 * otherwise store. [now] adds those as the machine has them when it is asked.
 */
internal class TestVariables private constructor(
    private val set: Map<String, String>,
    /** Variables that have the value of an inherited one, their own or another, to that one's name. */
    private val copied: Map<String, String>,
    private val removed: Set<String>,
) : Serializable {

    /** The environment the test JVM starts with, but for the fingerprint key. */
    fun now(): Map<String, String> = now(System.getenv())

    internal fun now(machine: Map<String, String>): Map<String, String> {
        val inherited = inheritable(machine)
        return inherited.filterKeys { it !in removed } + copied.mapValues { (_, name) -> inherited[name].orEmpty() } + set
    }

    companion object {
        private const val serialVersionUID = 1L

        fun of(project: Project, test: Test): TestVariables {
            if (unset(test)) return TestVariables(emptyMap(), emptyMap(), emptySet())
            // The build's script may have made anything of any variable, and Gradle does not see it read them there:
            // the entry is stored again once one changes.
            project.providers.of(InheritedVariables::class.java) { it.parameters.salt.set(UUID.randomUUID().toString()) }.get()
            // Gradle's own reading of them: one made here would be an input of the configuration cache, value and all.
            val inherited = (project as ProjectInternal).services.get(JavaForkOptionsFactory::class.java).newJavaForkOptions().environment
            return of(test.environment, inherited)
        }

        /** [own] is the environment of a task the build touched, which Gradle filled with the [inherited] one before. */
        internal fun of(own: Map<String, Any?>, inherited: Map<String, Any?>): TestVariables {
            val before = inherited.withoutKey().mapValues { it.value?.toString().orEmpty() }
            val now = own.withoutKey().mapValues { it.value?.toString().orEmpty() }
            val names = before.entries.filter { it.value.isNotEmpty() }.associate { (name, value) -> value to name }
            val copied = now.mapNotNull { (name, value) -> names[value]?.let { name to it } }.toMap()
            return TestVariables(now - copied.keys, copied, before.keys - own.keys)
        }

        /**
         * What [read] answers, leaving [test] without an environment of its own where it had none. Reading it
         * gives it one, and a test task of the same build would store that and start later tests with it.
         */
        fun <T> untouched(test: Test, read: () -> T): T {
            val restore = unset(test)
            try {
                return read()
            } finally {
                if (restore) runCatching { environmentField.set(forkOptionsField.get(test), null) }
            }
        }

        /** Whether [test] holds no environment of its own yet. False where a Gradle keeps it another way: it is then read as set. */
        internal fun unset(test: Test): Boolean = runCatching { environmentField.get(forkOptionsField.get(test)) == null }.getOrDefault(false)

        private val forkOptionsField by lazy { Test::class.java.getDeclaredField("forkOptions").apply { isAccessible = true } }
        private val environmentField by lazy {
            DefaultProcessForkOptions::class.java.getDeclaredField("environment").apply { isAccessible = true }
        }

        private fun inheritable(machine: Map<String, String>): Map<String, String> =
            Jvm.getInheritableEnvironmentVariables(machine).withoutKey().mapValues { it.value.toString() }

        /** One digest of every variable a test task inherits on [machine], under [salt]. */
        internal fun digest(machine: Map<String, String>, salt: String): String =
            EnvironmentFingerprint.hex(MessageDigest.getInstance("SHA-256").apply {
                update(salt.toByteArray())
                inheritable(machine).toSortedMap().forEach { (name, value) -> update("\u0000$name\u0000$value".toByteArray()) }
            }.digest())
    }
}

/** [TestVariables.digest] as an input of the configuration cache: an entry that read it is not reused once a variable changes. */
internal abstract class InheritedVariables : ValueSource<String, InheritedVariables.Parameters> {

    interface Parameters : ValueSourceParameters {
        val salt: Property<String>
    }

    override fun obtain(): String = TestVariables.digest(System.getenv(), parameters.salt.get())
}

/**
 * How a test task starts its JVM, in a form another task may keep and ask as it runs; no value of a
 * variable the task inherits is in it. [settings] are [environmentSettings], [arguments] the JVM's as
 * the build gives them, and [wrapped] says whether the build wrapped the task's actions.
 */
internal class StoredStart(
    val settings: EnvironmentFingerprint.View,
    private val arguments: List<String>,
    private val workingDir: File,
    private val wrapped: Boolean,
    private val variables: TestVariables,
) : Serializable {

    fun environment(): Map<String, String> = variables.now()

    /** What the test JVM starts with, as [startOptions] has it at the test task's start. */
    fun options(): List<StartOptions.Option> = StartOptions.of(arguments, environment(), workingDir)

    /** The [environmentView] of the test task's start; [classpath] is the test JVM's. */
    fun view(strict: StrictStart, classpath: () -> Collection<File>): EnvironmentFingerprint.View =
        settings.startedWith(environment(), strict, wrapped) { JavaAgents.read(options(), classpath) }

    /** [asksModulePath] of such a start, where the test task has an [untrusted] action or not. */
    fun asksModulePath(untrusted: Boolean): Boolean = asksModulePath(arguments, environment(), untrusted)

    /** Why [strict] refuses such a start, or null. */
    fun refusal(strict: StrictStart, classpath: () -> Collection<File>): Pair<RefusalKind, String>? =
        if (strict.names.isEmpty()) null else strict.refusal(JavaAgents.read(options(), classpath).foreign, wrapped)

    companion object {
        private const val serialVersionUID = 1L

        fun of(project: Project, test: Test, allJvmArgs: List<String>) = StoredStart(
            environmentSettings(test, allJvmArgs), allJvmArgs, test.workingDir,
            LastLook.isWrapped(LastLook.actionNames(test)), TestVariables.of(project, test),
        )
    }
}

/** What a test task hands its test JVM by path: [files], and what its [variables] name from [workingDir] when asked, cut as [places] cuts them. */
internal class HandedPaths(
    private val files: Set<File>,
    private val variables: TestVariables? = null,
    private val workingDir: File = File(""),
    private val places: HandedPlaces? = null,
) : Serializable {

    init {
        require(variables == null || places != null) { "nothing to cut the variables by" }
    }

    // Asked once per module, and never stored.
    @Transient
    private var known: Set<File>? = null

    fun now(): Set<File> =
        known ?: (files + variables?.let { handedPathTokens(it.now().values, workingDir, places!!) }.orEmpty()).also { known = it }

    private companion object {
        private const val serialVersionUID = 1L
    }
}
