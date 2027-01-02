package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.gradle.SettingSnapshot
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathFacts
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.api.tasks.testing.TestListener
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** What keeps a run from being told, before its test JVM starts, that it runs no test. */
class RunsNoneTest {

    @TempDir
    lateinit var dir: File

    private val project by lazy { ProjectBuilder.builder().withProjectDir(dir).build() }

    private val junit = listOf(
        "org.junit.jupiter.api.Test", "org.junit.jupiter.engine.JupiterTestEngine", "org.junit.platform.commons.annotation.Testable",
        "org.junit.platform.engine.TestEngine", "org.junit.platform.launcher.TestExecutionListener",
    ).map { File(Class.forName(it).protectionDomain.codeSource.location.toURI()) }

    private fun task(type: Class<out TestTask> = TestTask::class.java): TestTask = project.tasks.register("lookedAt", type).get().apply {
        useJUnitPlatform()
        classpath = project.files(AgentJar.locationUnder(dir), junit)
        testClassesDirs = project.files()
        binaryResultsDirectory.set(File(dir, "results/binary"))
        systemProperty(AgentContract.MAP_DIR_PROPERTY, "map")
        systemProperty(AgentContract.SELECT_PROPERTY, "true")
        doFirst(LastLook.NAME) {}
    }

    /** Whether a run of [test] may run a test, once [after] has changed it; the run's step throws, so that only it is left. */
    private fun mayRun(
        test: TestTask = task(), paths: List<String> = listOf("other/src/main/java/A.java"),
        refusals: List<(TestTask) -> String?> = emptyList(), map: Boolean = true, rows: Int = 1, ownPath: String = ":own", java: Int? = 21, after: TestTask.() -> Unit = {},
    ): String {
        val mapDir = File(dir, "cache/yoriwake/map").apply { mkdirs() }
        File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}")
        File(mapDir, "coverage.tsv").writeText(if (map) "[engine:junit-jupiter]/[class:A]/[method:a()]\tA\n".repeat(rows) else "")
        val facts = ClasspathFacts(
            rootDir = dir, moduleDirs = mapOf("own" to ":own", "other" to ":other", "odd" to ":odd"), buildDirs = mapOf(":other" to File(dir, "other/build").path),
            declared = project.provider { emptySet() }, compileTime = project.files(), ownPath = ownPath, testOutputs = project.files(),
            classpath = project.files(), testJvm = project.provider { java },
        )
        val look = RunsNone(
            mapDir, facts, paths, emptyList(), jacocoOn = false, refusals, tree = { { null } }, step = { _, _, _ -> error("the step") },
            leftOutOfTheEnvironment = { emptyList() },
        )
        look.wiredAs(test)
        test.after()
        return assertNotNull(look.look(test).whyItMayRun)
    }

    @Test
    fun `what cannot be told may run a test`() {
        assertContains(mayRun(), "the step")
        assertContains(mayRun(project.tasks.named("lookedAt", TestTask::class.java).get(), refusals = listOf({ null }, { error("the look") })), "the look")
    }

    /** It may check or write anything as the run ends, a run of no test included. */
    @Test
    fun `a listener of the build's may run a test`() {
        val test = task()
        assertContains(mayRun(test), "the step")
        // As a script's own, whose class is none of yoriwake's.
        val listener = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TestListener::class.java)) { _, method, _ -> if (method.returnType == Int::class.java) 0 else null }
        assertContains(mayRun(test) { addTestListener(listener as TestListener) }, "addTestListener {}")
    }

    /** What it sets as it runs the tests comes after every look. */
    abstract class OwnTask : TestTask() {
        override fun executeTests() = super.executeTests()
    }

    @Test
    fun `a task type with code of its own may run a test`() {
        assertContains(mayRun(task(OwnTask::class.java)), "code of the build's own")
    }

    @Test
    fun `a task that is not as yoriwake wired it may run a test`() {
        val test = task()
        val own = "one of yoriwake's own properties"
        assertContains(mayRun(test) { systemProperty(AgentContract.MAP_DIR_PROPERTY, "elsewhere") }, own)
        assertContains(mayRun(test) { systemProperty(AgentContract.SELECT_PROPERTY, "false") }, own)
        test.systemProperty(AgentContract.SELECT_PROPERTY, "true")
        assertContains(mayRun(test) { systemProperty(AgentContract.MODE_PROPERTY, "optimistic") }, own)
        assertContains(mayRun(test) { environment("JAVA_TOOL_OPTIONS", "-Dyoriwake.select=false") }, own)
        test.environment.remove("JAVA_TOOL_OPTIONS")
        assertContains(mayRun(test) { jvmArgs("@options") }, own)
        test.jvmArgs = emptyList()
        assertContains(mayRun(test) { classpath = project.files() }, "agent is not on its classpath")
    }

    @Test
    fun `an action of the build's, its place and another runner may run a test`() {
        val test = task()
        assertContains(mayRun(test, map = false), "no map")
        assertContains(mayRun(test) { useJUnit() }, "JUnit Platform")
        test.useJUnitPlatform()
        assertContains(mayRun(test) { doFirst("stamp") {} }, "stamp")
        test.actions.removeIf { "stamp" in (it as org.gradle.api.Describable).displayName }
        assertContains(mayRun(test) { actions.removeIf { LastLook.NAME in (it as org.gradle.api.Describable).displayName } }, "no look sees")
    }

    @Test
    fun `a task whose test JVM is started with what may run code may run a test`() {
        val test = task()
        assertContains(mayRun(test) { jvmArgs("-javaagent:own.jar") }, "-javaagent:own.jar")
        test.jvmArgs = emptyList()
        assertContains(mayRun(test) { environment("JAVA_TOOL_OPTIONS", "-ea") }, "JAVA_TOOL_OPTIONS")
    }

    @Test
    fun `a change of what may be on the task's class path may run a test, and one elsewhere is asked further`() {
        val test = task()
        fun of(path: String, ownPath: String = ":own", after: TestTask.() -> Unit = {}) = mayRun(test, paths = listOf(path), ownPath = ownPath, after = after)
        assertContains(of("other/src/main/java/A.java"), "the step")
        assertContains(of("other/src/main/resources/a.txt"), "the step")
        val reached: TestTask.() -> Unit = { classpath = project.files(AgentJar.locationUnder(dir), junit, File(dir, "other/build/libs/other.jar")) }
        assertContains(of("other/src/main/java/A.java", after = reached), "may reach its class path")
        // Gradle takes no such file for an input where the build's normalization ignores it.
        assertContains(of("other/src/main/resources/a.txt", after = reached), "may reach its class path")
        assertContains(of("other/src/test/java/A.java", after = reached), "the step")
        assertContains(of("odd/src/main/java/A.java"), "may reach its class path", message = "a module whose build directory is not known")
        assertContains(of("notes.txt"), "the step")
        assertContains(of("notes.txt", ownPath = ":"), "may reach its class path", message = "the root's own")
    }

    /** The run asks git and takes its step again, so a task that can never gain is told from one that may before either. */
    @Test
    fun `a JUnit that is not known ends the look before the run's step is taken`() {
        val test = task()
        fun of(vararg jars: File) = mayRun(test) { classpath = project.files(AgentJar.locationUnder(dir), jars) }
        assertContains(of(*junit.toTypedArray()), "the step")
        assertContains(of(*junit.filterNot { "launcher" in it.name }.toTypedArray()), "no junit-platform-launcher")
        val engine = File(dir, "META-INF/services/org.junit.platform.engine.TestEngine").apply { parentFile.mkdirs(); writeText("dev.OwnEngine\n") }
        assertContains(of(*junit.toTypedArray(), dir), "dev.OwnEngine finds tests by its own rules")
        engine.delete()
    }

    @Test
    fun `a test JVM whose Java is not known may run a test`() = assertContains(mayRun(java = null), "Java version")

    /** Whoever put them there: a run, a copy of the directory, or a cache that restored it. */
    @Test
    fun `a task that has results in this checkout is not looked at, and one that has another output is`() {
        val test = task()
        val tracked = File(dir, "openapi.json").apply { writeText("") }
        test.outputs.file(tracked)
        assertContains(mayRun(test), "the step")
        File(dir, "results/binary").mkdirs()
        assertContains(mayRun(test), "holds results of an earlier run")
    }

    /** A look over some hundred thousand tests once kept a build waiting for an hour. */
    @Test
    fun `a map of more rows than a look goes through may run a test, and is not read for one`() {
        assertContains(mayRun(rows = RunsNone.MOST_ROWS), "the step")
        assertContains(mayRun(project.tasks.named("lookedAt", TestTask::class.java).get(), rows = RunsNone.MOST_ROWS + 1), "holds more than")
    }

    @Test
    fun `a task whose last run could not show that none ran may run a test`() {
        val test = task()
        val mapDir = File(dir, "cache/yoriwake/map")
        assertContains(mayRun(test), "the step")
        RefusedStore(File(dir, "said"), mapDir).refuse(test)
        assertContains(mayRun(test), "could not show it")
        // A job that restores the map again leaves what Gradle remembers of the last run.
        mapDir.deleteRecursively()
        assertContains(mayRun(test), "could not show it")
        File(mapDir, AgentContract.CAPTURE_COMMIT_FILE).writeText("another map's")
        assertContains(mayRun(test), "the step")
    }

    @Test
    fun `a refusal and a source of the task's own classes end the look before the run's step is taken`() {
        val test = task()
        assertContains(mayRun(test, refusals = listOf({ "refused" })), "refused")
        assertContains(mayRun(test, paths = listOf("other/notes.txt", "own/src/main/java/B.java")), "own/src/main/java/B.java may reach")
        assertContains(mayRun(test, paths = listOf("own/notes.txt")), "own/notes.txt may reach")
    }

    @Test
    fun `what a task hands its test JVM is told from what it did when it was looked at`() {
        val test = task()
        assertFalse(RunsNone.stands(test), "never looked at")
        RunsNone.note(test)
        assertTrue(RunsNone.stands(test))
        test.systemProperty("sources", "beta/src")
        assertFalse(RunsNone.stands(test))
        RunsNone.note(test)
        test.environment("SOURCES", "beta/src")
        assertFalse(RunsNone.stands(test))
        RunsNone.note(test)
        test.classpath = project.files(File(dir, "beta/src"))
        assertFalse(RunsNone.stands(test))
    }

    /** One added later is another until someone says what of it the look asks. */
    @Test
    fun `any setting not at its default may run a test, but for those the look asks`() {
        fun setting(vararg values: Pair<SettingsCatalog.Entry<*>, Any?>) =
            RunsNone.setting(SettingSnapshot(values.associate { (entry, value) -> entry.name to value }), SettingsCatalog.ENTRIES)
        assertNull(setting())
        assertNull(setting(SettingsCatalog.pathIgnore to listOf("docs/**"), SettingsCatalog.alwaysRun to listOf("*.A"), SettingsCatalog.select to true))
        assertNull(setting(SettingsCatalog.secondEditStrict to true), "it asks for more only where a test starts")
        val flags = SettingsCatalog.ENTRIES.filter { it.type == SettingsCatalog.Type.Flag && it !in listOf(SettingsCatalog.select, SettingsCatalog.enabled, SettingsCatalog.secondEditStrict) }
        flags.forEach { assertEquals(it.name, setting(it to (it.default != true))) }
        assertTrue(SettingsCatalog.doFirstEnvironmentStrict in flags)
        assertEquals("fullRunEveryBuilds", setting(SettingsCatalog.fullRunEveryBuilds to 5))
    }

    /**
     * Each way a run runs a test it could leave out, with what of the look tells it. A refusal or a verdict
     * added later fails this until the look has an answer for it: without one a test may be lost.
     */
    @Test
    fun `every refusal and every verdict of a selecting run has its place in the look`() {
        val beforeSelecting = "the run is no selecting one then: the task has no look" to listOf(
            RefusalKind.STAMP_UNRELATABLE, RefusalKind.STAMP_ABSENT, RefusalKind.SNAPSHOT_ABSENT, RefusalKind.MAP_RECORDS_INCOMPLETE,
            RefusalKind.NO_CHANGE_SET, RefusalKind.LARGE_CHANGE, RefusalKind.FULL_RUN_REQUESTED, RefusalKind.FULL_RUN_BRANCH,
            RefusalKind.FULL_RUN_COMMIT, RefusalKind.FULL_RUN_SCHEDULED, RefusalKind.COMPLEMENT_NO_RECORD, RefusalKind.COMPLEMENT_RECORD_MISMATCH,
            RefusalKind.REACTOR_MODULE_FROM_REPOSITORY,
        )
        val asked = "an action of the run's own, whose question the look asks" to listOf(
            RefusalKind.IN_JVM_PARALLELISM, RefusalKind.MAP_UNVERIFIED, RefusalKind.MAP_UNTRUSTED, RefusalKind.ENVIRONMENT_CHANGED,
            RefusalKind.ENVIRONMENT_UNRECORDED, RefusalKind.DEVELOCITY_TEST_DISTRIBUTION, RefusalKind.DEVELOCITY_TEST_SELECTION,
            RefusalKind.DEVELOCITY_UNDETERMINED, RefusalKind.TESTS_NAMED, RefusalKind.DECLINE_UNDETERMINED, RefusalKind.CHANGE_SET_STALE,
        )
        val lastLook = "the last look's, which finds nothing in a task without actions of the build's, or a setting's" to listOf(
            RefusalKind.LATE_TASK_ACTION, RefusalKind.PATH_HANDED_LATE, RefusalKind.JAVA_AGENT, RefusalKind.WRAPPED_TASK_ACTIONS,
            RefusalKind.LISTENERS_DEACTIVATED,
        )
        val places = listOf(beforeSelecting, asked, lastLook).flatMap { it.second }
        assertEquals(places.size, places.toSet().size)
        // Every other one is the step's, which the look takes itself, or the test JVM's reading of what it was handed.
        val ofTheStep = RefusalKind.entries.filterNot { it in places }.map { it.name }
        assertEquals(STEP.trimIndent().split(Regex("\\s+")).toSet(), ofTheStep.toSet())
        assertEquals(VERDICTS.trimIndent().split(Regex("\\s+")).toSet(), Verdict.entries.map { it.name }.toSet())
    }

    private companion object {
        const val STEP = """
            UNNAMED CONSTANT_UNRECORDED CONSTANT_CHANGED ANNOTATIONS_UNRECORDED ANNOTATIONS_CHANGED
            BYTES_UNRECORDED CLASSPATH_FILES_UNRECORDED CLASSPATH_FILES_CHANGED DEPENDENCIES_CHANGED
            SCAN_EXHAUSTED SCAN_THREW SCAN_REFUSED SMAP_ABSENT CHANGE_SET_UNREADABLE CLASS_FILE_UNSUPPORTED
            TEST_JVM_UNSUPPORTED DECLARED_PATH_CHANGED DEPENDENCY_ADDED CLASSPATH_REORDERED DEPENDENCY_SHADOWS
            DEPENDENCY_UNLOCATED DEPENDENCY_IN_JVM_ARGUMENTS CLASSPATH_UNRECORDED BUILD_EDIT_INPUTS_CHANGED
            BUILD_EDIT_INPUTS_UNRECORDED BUILD_EDIT_TASK_ACTIONS BUILD_EDIT_DEPENDENCY_OUTPUTS
        """

        /**
         * `QueryAnswer` decides all but these, each asked beside it: `ALWAYS_RUN` by tag or annotation, `DECLARES_CHANGED_PATH`,
         * `CLASS_RUNS_WHOLE` and `DEPENDED_ON` (no test of another engine than Jupiter's), `CLASS_GRANULARITY` (a run with it has no look).
         */
        const val VERDICTS = """
            DAEMON_REFUSED SELECTION_NOT_REQUESTED OBSERVING ALREADY_RAN NOT_ALREADY_RAN SELECTION_FAILED
            ALWAYS_RUN DECLARES_CHANGED_PATH ENGINE_RUNS_EVERYTHING CLASS_GRANULARITY CLASS_RUNS_WHOLE
            DEPENDED_ON FULL_RUN REACHES_CHANGE SHARES_JVM_WITH_CHANGE NOT_KNOWN_TO_PASS NOT_IN_MAP SKIPPED
            LOOSENED
        """
    }
}
