package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.Companion.DERIVE_SCOPE_COUNTER
import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.Companion.SCOPE_KEY
import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.Companion.SOURCE_FILES_OPENED_COUNTER
import io.github.zeuspizza.yoriwake.gradle.bytecode.InstrumentationScope
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.facts.projectFacts
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Scopes a `Test` task's JaCoCo to the build's own packages and makes Robolectric's location-less
 * classes recordable, without taking the host's own scoping away.
 */
internal object JacocoScoping {

    /**
     * Every package declared anywhere in the build: the filter on the loaded-class union at decode,
     * which the host's JaCoCo includes cannot override. A default-package source widens JaCoCo to
     * `*` but not this: the union still speaks for the declared packages.
     */
    internal fun allProjectPackages(project: Project): List<String> =
        InstrumentationScope.ownedPackages(derivePackageRoots(project, BuildMemo.of(project)))

    /** The JaCoCo includes for the packages this build's sources declare; null when they declare none. */
    internal fun deriveScope(project: Project, buildMemo: BuildMemo?): List<String>? =
        InstrumentationScope.toIncludePatterns(derivePackageRoots(project, buildMemo))

    /** The package roots this build's sources declare, derived once per build and keyed by root. */
    private fun derivePackageRoots(project: Project, buildMemo: BuildMemo?): Set<String> {
        // Resolved before the memo below, never inside it: both are `computeIfAbsent` on the same
        // map, and a reentrant mapping function throws `Recursive update`.
        val facts = projectFacts(project, buildMemo)
        val sourceDirs = facts.sourceDirs.map(File::getPath)
        val derive = {
            val roots = project.providers.of(PackageRootsSource::class.java) {
                it.parameters.sourceDirs.set(sourceDirs)
                it.parameters.compiled.set(facts.compiledSourceDirs.map(File::getPath))
                it.parameters.buildDirs.set(facts.buildDirs.values)
            }.get()
            buildMemo?.count(SOURCE_FILES_OPENED_COUNTER, PackageRootsSource.takeOpened(sourceDirs).toLong())
            PackageRootsSource.decode(roots)
        }
        val compute = { buildMemo?.time(DERIVE_SCOPE_COUNTER, derive) ?: derive() }
        return if (buildMemo == null) compute() else buildMemo.value(SCOPE_KEY + project.rootDir.path, compute)
    }

    /**
     * The package roots declared in [sourceDirs], leaving out those of [compiled] inside one of
     * [buildDirs]: what lies there is what an earlier build generated, so with it the first build of a
     * checkout and the second had different includes, and Gradle ran the tests again. [CompiledScope]
     * adds their packages as the test task starts. Kept when no other directory declares a package,
     * since a task without a scope is declined.
     */
    internal fun deriveRoots(
        sourceDirs: List<File>,
        compiled: Set<File>,
        buildDirs: List<File>,
        onFilesOpened: (Int) -> Unit = {},
    ): Set<String> {
        val written = sourceDirs.filterNot { dir -> dir in compiled && buildDirs.any { dir.startsWith(it) } }
        val roots = InstrumentationScope.derive(written, onFilesOpened)
        return if (roots.isNotEmpty() || written.size == sourceDirs.size) roots else InstrumentationScope.derive(sourceDirs, onFilesOpened)
    }

    /**
     * Scopes JaCoCo to the build's own packages, without taking the host's own scoping away.
     * Each outcome is distinct so the diagnostic never reports success for nothing attempted.
     */
    internal fun applyJacocoIncludes(project: Project, test: Test, patterns: List<String>?): ScopeOutcome {
        if (!project.plugins.hasPlugin("jacoco")) {
            return ScopeOutcome.NotApplied(
                "the jacoco plugin is not applied, so no coverage is recorded at all",
                ScopeOutcome.NotApplied.Kind.NO_JACOCO_PLUGIN,
            )
        }
        val jacoco = test.extensions.findByName("jacoco") as? JacocoTaskExtension
            ?: return ScopeOutcome.NotApplied(
                "${test.path} has no jacoco extension",
                ScopeOutcome.NotApplied.Kind.NO_JACOCO_EXTENSION,
            )

        // A disabled extension adds no JaCoCo agent, so it is asked here.
        if (!jacoco.isEnabled) {
            return ScopeOutcome.NotApplied(
                "${test.path} has a jacoco extension and it is DISABLED, so no coverage agent " +
                    "reaches the test JVM and nothing can be recorded",
                ScopeOutcome.NotApplied.Kind.JACOCO_DISABLED,
            )
        }

        // Before either early return below, or builds with their own includes keep empty
        // Robolectric records and force forever.
        applyNoLocationInstrumentation(test, jacoco)

        val existing: List<String>? = jacoco.includes

        // The host scoped its own coverage; overwriting it would change what their tooling
        // measures. Adopt it: it states what this build considers its own code.
        if (!existing.isNullOrEmpty()) {
            return ScopeOutcome.AdoptedFromHost(existing)
        }
        if (patterns == null) {
            return ScopeOutcome.NotApplied(
                "no packages were found in this build's sources, so no scope could be derived",
                ScopeOutcome.NotApplied.Kind.NO_PACKAGES_DERIVED,
            )
        }

        // A copy: the build may edit the list in place, and every test task is given these patterns.
        runCatching { jacoco.includes = patterns.toMutableList() }.onFailure {
            return ScopeOutcome.NotApplied(
                "setting jacoco includes failed: ${it.message}",
                ScopeOutcome.NotApplied.Kind.INCLUDES_REJECTED,
            )
        }

        return ScopeOutcome.Applied(patterns)
    }

    /**
     * Instruments classes with no code-source location, which Robolectric's sandbox classes are.
     * Set unconditionally: `isIncludeNoLocationClasses()` cannot tell a host's `false` from the
     * default. The host's `jacocoTestReport` then includes generated and proxy classes.
     */
    internal fun applyIncludeNoLocationClasses(test: Test, jacoco: JacocoTaskExtension) {
        runCatching { jacoco.isIncludeNoLocationClasses = true }.onFailure {
            // Not fatal; non-Robolectric builds are unaffected, but the symptom points at nothing.
            test.logger.warn(
                "[yoriwake] ${test.path}: could not set jacoco includeNoLocationClasses " +
                    "(${it.message}). Coverage is still scoped, but classes with no code-source " +
                    "location -- everything Robolectric defines inside its sandbox -- will not be " +
                    "instrumented, so those tests stay unattributable and run on every build."
            )
        }
    }

    /** Turns [test]'s JaCoCo agent off for this run, and has the execution file an earlier run left removed. */
    internal fun switchOff(test: Test, jacoco: JacocoTaskExtension?) {
        if (jacoco?.isEnabled != true) return
        jacoco.isEnabled = false
        test.addTestListener(DeleteLeftExecutionFile(test, jacoco))
    }

    /**
     * Instruments classes with no location, but only if the JDK's generated ones can be kept out:
     * without that exclusion a deserializing suite produces no test results at all. The fallback,
     * a full Robolectric run every time, is costly but correct.
     */
    internal fun applyNoLocationInstrumentation(test: Test, jacoco: JacocoTaskExtension) {
        if (excludeReflectionAccessorClassLoaders(test, jacoco)) {
            applyIncludeNoLocationClasses(test, jacoco)
        }
    }

    /**
     * The loaders the JDK defines its runtime-generated reflection accessors in. Both spellings,
     * because JaCoCo's default `exclclassloader` names only the pre-JDK 9 one.
     */
    private val REFLECTION_ACCESSOR_CLASSLOADERS = listOf(
        "sun.reflect.DelegatingClassLoader",
        "jdk.internal.reflect.DelegatingClassLoader",
    )

    /**
     * Keeps `includeNoLocationClasses` away from the JDK's generated serialization accessors,
     * defined in a location-less `DelegatingClassLoader` that cannot see JaCoCo. Instrumenting
     * them breaks every deserialization, Gradle's worker startup included. Scoped by loader, not
     * package, since a scope of `*` covers `jdk.internal.*`. The host's own entries are kept.
     */
    internal fun excludeReflectionAccessorClassLoaders(test: Test, jacoco: JacocoTaskExtension): Boolean =
        runCatching {
            val existing: List<String>? = jacoco.excludeClassLoaders
            jacoco.excludeClassLoaders = (existing.orEmpty() + REFLECTION_ACCESSOR_CLASSLOADERS).distinct()
        }.onFailure {
            // Not fatal: without the containment the caller does not set the setting either, so
            // the build keeps full runs rather than producing nothing.
            test.logger.warn(
                "[yoriwake] ${test.path}: could not exclude the JDK's reflection classloaders " +
                    "(${it.message}), so includeNoLocationClasses was left alone as well. " +
                    "Coverage is still scoped and captured, but classes with no code-source " +
                    "location -- everything Robolectric defines inside its sandbox -- stay " +
                    "uninstrumented, so those tests are unattributable and run on every build."
            )
        }.isSuccess
}

/**
 * Removes the execution file an earlier run left as the tests of a run nothing instruments begin, so
 * no report reads it as this run's. Gradle's own action removes it only while JaCoCo is on, and
 * without the configuration cache it finds the agent already off.
 *
 * As the tests begin, not where the agent is turned off: the build's own `doFirst` actions run in
 * between, and may still copy the file or move it, as they may before Gradle's action.
 */
internal class DeleteLeftExecutionFile(
    private val test: Test,
    private val jacoco: JacocoTaskExtension,
    /** Where the agent writes instead for this run; null where it is off. The build's own place is set again once the tests ended. */
    private val meanwhile: File? = null,
) : TestListener {

    private var own: File? = null


    override fun beforeSuite(suite: TestDescriptor) {
        // An agent that writes no file has none of its own to replace.
        if (suite.parent != null || jacoco.output != JacocoTaskExtension.Output.FILE) return
        setOfNotNull(own, jacoco.destinationFile).filter(File::isFile).forEach(::delete)
    }

    private fun delete(left: File) {
        runCatching { Files.deleteIfExists(left.toPath()) }.onFailure {
            test.logger.warn(
                "[yoriwake] ${test.path}: could not delete $left ($it). An earlier run wrote it and this run " +
                    "measures no coverage, so a JaCoCo report made now shows the earlier run's."
            )
        }
    }

    override fun afterSuite(suite: TestDescriptor, result: TestResult) {
        val back = own?.takeIf { suite.parent == null } ?: return
        val now = jacoco.destinationFile
        if (now == meanwhile) return jacoco.setDestinationFile(back)
        // An action of the build's set another since: the file of part of the suite is there.
        if (now?.isFile == true) runCatching { Files.move(now.toPath(), checkNotNull(meanwhile).toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }

    /** Has the agent write [meanwhile], so that a file of part of the suite is never at the build's own place. */
    fun redirect() {
        own = jacoco.destinationFile
        jacoco.setDestinationFile(checkNotNull(meanwhile))
        test.addTestListener(this)
    }

    override fun beforeTest(testDescriptor: TestDescriptor) {}

    override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {}
}
