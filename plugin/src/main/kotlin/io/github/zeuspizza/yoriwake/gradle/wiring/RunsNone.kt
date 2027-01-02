package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.AlwaysRun
import io.github.zeuspizza.yoriwake.agent.select.DependsOn
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.HandOver
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.bytecode.QueryScan
import io.github.zeuspizza.yoriwake.gradle.bytecode.RecordedTests
import io.github.zeuspizza.yoriwake.gradle.bytecode.TestHolders
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathScope
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.SOURCE_SUFFIXES
import io.github.zeuspizza.yoriwake.gradle.change.SelectingStep
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathFacts
import org.gradle.api.Describable
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.WeakHashMap

/**
 * Whether a selecting run of a test task over [paths] would run no test, asked before Gradle reads the
 * task's inputs: only then may the change stay out of them, and a result found for another change stand in.
 *
 * A wrong "may run" costs a test JVM, a wrong "runs none" a test. So it answers "runs none" for one shape
 * alone, each part of it shown: a task that is as yoriwake wired it and has nothing of the build's own beside
 * it, on the JUnit Platform with Jupiter's tests alone, each with its row in the map; a change of which the
 * run's own step leaves nothing; and a run no action refuses. Anything else, known or not, may run a test.
 */
internal class RunsNone(
    private val mapDir: File,
    private val facts: ClasspathFacts,
    private val paths: List<String>,
    /** The globs of the build's `dependsOn` entries scoped to tests, resolved. */
    private val scoped: List<String>,
    private val jacocoOn: Boolean,
    /** What an action of the run would refuse it for, in the order the run asks, each as that action tells it. */
    private val refusals: List<(Test) -> String?>,
    /** Asks whether the tree is still the one the change was taken from; what it gives waits for why it is not, or null. */
    private val tree: () -> () -> String?,
    /** The run's step for a task, telling a host and writing beneath a directory of its own. */
    private val step: (Test, SelectingStep.Host, File) -> SelectingStep.Worked,
    /** What `systemPropertyIgnore` leaves out of the run's comparison, as the run itself will tell its test JVMs. */
    private val leftOutOfTheEnvironment: (Test) -> List<String>,
) {

    /** yoriwake's own properties of the task as the wiring left them; null, with which no run is told to run none, until then. */
    private var wired: Map<String, String>? = null

    /** To be told once all of yoriwake's wiring of [test] is done. */
    fun wiredAs(test: Test) {
        wired = ownProperties(test)
    }

    /** [whyItMayRun] is null where a run would run no test, and [handed] is then what its test JVMs will be handed. */
    class Answer(val whyItMayRun: String?, val handed: String?)

    fun look(test: Test): Answer = runCatching {
        val why = ofTheCheckout(test) ?: ofTheTask(test) ?: ofThePaths(test) ?: refusals.firstNotNullOfOrNull { it(test) }
        if (why != null) return Answer(why, null)
        TestHolders((test.testClassesDirs.files + test.classpath.files).filterNot(::isAgentJar), emptySet()).use { holders ->
            // What no change moves is asked before what takes longer: the run asks git and takes its step again.
            holders.isNoKnownJUnit()?.let { return Answer(it, null) }
            if (scoped.isNotEmpty()) return Answer("a dependsOn entry may name a changed path for some tests", null)
            // Under way beside the step, as git takes as long as all the rest.
            val moved = tree()
            val decided = ofTheDecision(test, holders)
            decided.whyItMayRun?.let { return decided }
            moved()?.let { Answer(it, null) } ?: decided
        }
    }.getOrElse { Answer("what it would run could not be told ($it)", null) }

    /**
     * Whether this checkout holds results of the task: what Gradle itself keeps of its tests, whoever put it there. Gradle can
     * then find it up to date at once, and a look before every build would only slow those down. Another output of the task
     * may be one git tracks or modules share. To be wrong here costs time alone: no look leaves the change in the key, and
     * a look is as sure in any checkout.
     */
    private fun ofTheCheckout(test: Test): String? =
        "this checkout holds results of an earlier run".takeIf { test.binaryResultsDirectory.get().asFile.exists() }

    /** Whether the task is as [wired], with nothing of the build's own that acts before or beside its tests. */
    private fun ofTheTask(test: Test): String? {
        val names = LastLook.actionNames(test)
        val own = untrustedAction(test, jacocoOn) ?: unnamedOfTheBuild(test) ?: OwnTestType.action(test) ?: TestListeners.of(test)
        return when {
            test.options !is JUnitPlatformOptions -> "it does not run on the JUnit Platform"
            MapReader.noMap(mapDir) -> "there is no map"
            LastLook.isWrapped(names) || LastLook.afterLastLook(names).isNotEmpty() -> "its actions may set what no look sees"
            own != null -> "it has code of the build's own ($own)"
            wired == null || ownProperties(test) != wired -> "one of yoriwake's own properties is not as yoriwake set it"
            setsOwnProperty(test) -> "an option of its test JVM sets one of yoriwake's own properties"
            holdsMoreThan(MOST_ROWS) -> "the map holds more than $MOST_ROWS rows, too many to go through before a run"
            RefusedStore.isRefused(mapDir) -> "the last run told to run none could not show it"
            test.classpath.files.none(::isAgentJar) -> "yoriwake's agent is not on its classpath"
            else -> JvmStart.unknown(test.allJvmArgs, test.environment)?.let { "its test JVM is started with $it, which may run code of its own" }
        }
    }

    private fun holdsMoreThan(rows: Int) = File(mapDir, AgentContract.COVERAGE_FILE).useLines { it.drop(rows).any() }

    /** [untrustedAction] takes one unnamed action for JaCoCo's by count alone. */
    private fun unnamedOfTheBuild(test: Test): String? = test.actions
        .firstOrNull { (it as? Describable)?.displayName == UNNAMED_DO_FIRST && !ActionOrigin.isJacocoAction(it) && !isTrustedPluginAction(it) }?.let { UNNAMED_DO_FIRST }

    /** An option stands over what the task's own properties tell yoriwake's filter. */
    private fun setsOwnProperty(test: Test): Boolean {
        val options = test.jvmArgs.orEmpty() + test.jvmArgumentProviders.flatMap { it.asArguments() } + test.environment.values.map { it.toString() }
        // What a file of arguments holds is not read here.
        return options.any { "-Dyoriwake" in it || it.startsWith("@") }
    }

    /**
     * A change that may move the task's own classes, which Gradle runs the task for without yoriwake as well, or another
     * file of its class path: where the build has Gradle ignore that one there, no input of the task shows it.
     */
    private fun ofThePaths(test: Test): String? {
        val entries = test.classpath.files.map { it.absoluteFile.normalize().path }
        return paths.firstOrNull { path ->
            val (dir, module) = ClasspathScope.ownerOf(path, facts.moduleDirs) ?: return@firstOrNull facts.ownPath == ":"
            if (module == facts.ownPath) return@firstOrNull true
            val built = facts.buildDirs[module]?.let { File(it).absoluteFile.normalize().path + File.separator }
                ?: return@firstOrNull true
            path.startsWith(if (SOURCE_SUFFIXES.any(path::endsWith)) "$dir/src/main/" else "$dir/src/") && entries.any { it.startsWith(built) }
        }?.let { "$it may reach its class path" }
    }

    private fun ofTheDecision(test: Test, holders: TestHolders): Answer {
        val java = facts.testJvm() ?: return Answer("the Java version of its test JVM is not known", null)
        val scratch = Files.createTempDirectory("yoriwake-look").toFile()
        try {
            val told = hashMapOf(AgentContract.CHANGE_SET_FILE_PROPERTY to ChangeSetFile.of(scratch).absolutePath)
            val worked = step(test, Host(test.path, told), scratch)
            left(worked)?.let { return Answer(it, null) }
            val alwaysRun = AlwaysRun.from(test.systemProperties[AgentContract.ALWAYS_RUN_PROPERTY]?.toString())
            if (alwaysRun.hasAnnotations()) return Answer("alwaysRun names an annotation", null)
            // As the test JVM reads them: what the step tells it stands over what the task holds.
            val handed = { name: String -> told[name] ?: test.systemProperties[name]?.toString() }
            val inputs = FilterRule.resolveInputs { handed(it) }
            val ids = MapReader.read(mapDir, inputs.apply(AgentContract.UNION_FILTER_PROPERTY)).entries().map { it.testId() }
            QueryAnswer.runsOne(inputs, FilterRule.decisionFrom(inputs, mapDir, java.toString()), ids)?.let { return Answer(it, null) }
            ofTheClasses(test, holders, ids)?.let { return Answer(it, null) }
            // Set by the run's own actions, after this.
            told[AgentContract.CHANGE_SET_MAP_PROPERTY] = FilterRule.mapIdentity(mapDir)
            leftOutOfTheEnvironment(test).takeIf { it.isNotEmpty() }
                ?.let { told[AgentContract.FINGERPRINT_IGNORED_PROPERTY] = it.joinToString(",") }
            return Answer(null, HandOver.digest { inputs.apply(it) })
        } finally {
            scratch.deleteRecursively()
        }
    }

    /** What of the change the step left for the tests: a class, a file or a byte may reach one no row tells of. */
    private fun left(worked: SelectingStep.Worked): String? {
        val change = worked.scoped.change
        val widening = worked.widening
        val reaching = change.classPrefixes + change.unmappablePaths + worked.established.testClasses +
            // A directory a class or its source came to or went from, and its file's name there, reach only tests that listed
            // it. Those are selected for it, and the change's list of them is in what the test JVMs are handed.
            widening.prefixes + widening.changedBytes + widening.movedFiles.filterNot { it.endsWith("/") || it.startsWith("/") }
        return if (widening.forces) widening.refusal ?: "every test runs" else reaching.firstOrNull()?.let { "$it changed for its tests" }
    }

    /** What the test JVM alone finds: a tag, a listener, and a test the map has no row of. */
    private fun ofTheClasses(test: Test, holders: TestHolders, ids: List<String>): String? {
        val tags = QueryScan.declared(holders.files) ?: return "the tags in its classes could not be read"
        return when {
            tags.alwaysRun -> "a class on its classpath holds the ${AlwaysRun.TAG} tag"
            tags.globs.isNotEmpty() -> "a ${DependsOn.TAG_PREFIX} tag may name a changed path"
            tags.unstarted != null -> "JUnit calls ${tags.unstarted} though no test starts"
            else -> holders.runsUnstarted(tags.junits)
                ?: RecordedTests.unrecorded(test.testClassesDirs.files, holders, ids)
                    ?.let { "$it may hold a test the map lacks, or code that runs as it is read" }
        }
    }

    /** Keeps what the step tells the test JVM, and says none of it: the run itself does. */
    private class Host(override val name: String, private val told: MutableMap<String, String>) : SelectingStep.Host {
        override fun lifecycle(line: String) = Unit
        override fun warn(line: String) = Unit

        override fun refuse(kind: RefusalKind, reason: String) {
            told[AgentContract.REFUSED_PROPERTY] = reason
            told[AgentContract.REFUSED_KIND_PROPERTY] = kind.token
        }

        override fun property(name: String, value: String) {
            told[name] = value
        }

        // The last look has nothing to find: [ofTheTask] lets no task with an action of the build's come here.
        override fun handOver(compared: Map<String, String>, leftOutUnder: Map<String, String>) = true
        override fun captureNothing() = Unit
        override fun captureNothingButKeep(everyTest: Boolean) = false
        override fun flag(name: String) = "-P$name"
        override val explain: String get() = name
        override val fetchMaps: String get() = name
    }

    companion object {
        /**
         * What a look costs grows with the map's rows, and is paid in the daemon before every run. Three times the
         * largest map of a real project seen, and under a second. A number, not a clock, so that a build is always
         * answered alike.
         */
        internal const val MOST_ROWS = 50_000

        /**
         * The settings a run may have at another value: what each does is asked by the step, by a refusal or
         * above. Any other, a later one included, keeps the change in the task's inputs.
         */
        private val ASKED = listOf(
            SettingsCatalog.select, SettingsCatalog.base, SettingsCatalog.enabled, SettingsCatalog.alwaysRun, SettingsCatalog.trustedMaps,
            SettingsCatalog.fullRunBranches, SettingsCatalog.fullRunEveryDays, SettingsCatalog.largeChangeThreshold, SettingsCatalog.pathIgnore,
            SettingsCatalog.notReadByTests, SettingsCatalog.dependsOn, SettingsCatalog.environmentInclude, SettingsCatalog.systemPropertyIgnore,
            SettingsCatalog.secretNames, SettingsCatalog.secondEditStrict,
        )

        /** The first of [entries] that [values] has at another value than its default, but for [ASKED]; null for none. */
        fun setting(values: SettingValues, entries: List<SettingsCatalog.Entry<*>> = ProjectSettings.ENTRIES): String? =
            entries.firstOrNull { it !in ASKED && values[it] != it.default }?.name

        /** yoriwake's properties of [test], but for what its conditions note as the task is about to run. */
        fun ownProperties(test: Test): Map<String, String> = test.systemProperties
            .filterKeys { it.startsWith("yoriwake") && it != COMPARED_STATE_PROPERTY && it != CHANGE_STATE_PROPERTY }
            .mapValues { it.value.toString() }

        /** What each task handed its test JVM when it was looked at, of the tasks told to run none. */
        private val lookedAt: MutableMap<Test, List<Any?>> = Collections.synchronizedMap(WeakHashMap())

        /** Notes what [test] hands its test JVM now, for [stands]. */
        fun note(test: Test) {
            lookedAt[test] = handed(test)
        }

        /** Whether [test] still hands its test JVM what it did: a condition of the build's may set more after the look. */
        fun stands(test: Test): Boolean = runCatching { lookedAt[test] == handed(test) }.getOrDefault(false)

        private fun handed(test: Test): List<Any?> =
            listOf(
                test.allJvmArgs, test.environment.mapValues { it.value?.toString() }, test.workingDir.path, LastLook.actionNames(test),
                test.classpath.files.map(File::getPath), test.testClassesDirs.files.map(File::getPath),
            )
    }
}
