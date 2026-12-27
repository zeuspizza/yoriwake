package io.github.zeuspizza.yoriwake.gradle.wiring

import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.gradle.api.Project
import org.gradle.api.internal.tasks.testing.DefaultTestSuiteDescriptor
import org.gradle.api.internal.tasks.testing.JvmTestExecutionSpec
import org.gradle.api.internal.tasks.testing.TestCompleteEvent
import org.gradle.api.internal.tasks.testing.TestDescriptorInternal
import org.gradle.api.internal.tasks.testing.TestExecuter
import org.gradle.api.internal.tasks.testing.TestResultProcessor
import org.gradle.api.internal.tasks.testing.TestStartEvent
import org.gradle.api.logging.Logging
import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.api.tasks.testing.TestResult.ResultType
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test

/** What Gradle sees of a test task that ran in two rounds, and what each round was handed. */
class TwoRoundsTest {

    // In a directory of Gradle's own: it keeps a file open there, which Windows does not let a @TempDir delete.
    private val project: Project = ProjectBuilder.builder().build().also { it.pluginManager.apply("java") }

    private val test = (project.tasks.getByName("test") as TestTask).apply {
        useJUnitPlatform()
        val classes = File(project.projectDir, "classes")
        listOf("p/ATest", "p/BTest", "p/Helper", "p/sub/Helper").forEach { File(classes, "$it.class").apply { parentFile.mkdirs() }.writeText(it) }
        testClassesDirs = project.files(classes)
        maxParallelForks = 4
        setForkEvery(1L)
    }

    private val spec: JvmTestExecutionSpec = TestTask::class.java.getDeclaredMethod("createTestExecutionSpec")
        .apply { isAccessible = true }.invoke(test) as JvmTestExecutionSpec

    private class Round(val classes: Set<String>, val forkEvery: Long, val forks: Int, val framework: Any)

    /** Stands in for Gradle's executer: one root suite a call, its events, and what the test plants in a round. */
    private class Gradles(private val during: Gradles.(round: Int, to: TestResultProcessor) -> Unit = { _, _ -> }) : TestExecuter<JvmTestExecutionSpec> {
        val rounds = ArrayList<Round>()
        var stops = 0
        var end: ResultType? = null

        override fun execute(spec: JvmTestExecutionSpec, processor: TestResultProcessor) {
            val classes = HashSet<String>()
            spec.candidateClassFiles.visit { if (!it.isDirectory) classes += it.relativePath.pathString }
            rounds += Round(classes, spec.forkEvery, spec.maxParallelForks, spec.testFramework)
            processor.started(DefaultTestSuiteDescriptor(spec.path, "root"), TestStartEvent(1L))
            try {
                during(rounds.size, processor)
            } finally {
                processor.completed(spec.path, TestCompleteEvent(rounds.size.toLong(), end))
            }
        }

        override fun stopNow() {
            stops++
        }
    }

    private class Seen : TestResultProcessor {
        val events = ArrayList<String>()
        override fun started(test: TestDescriptorInternal, event: TestStartEvent) { events += "start ${test.id}" }
        override fun completed(testId: Any, event: TestCompleteEvent) { events += "end $testId ${event.resultType} ${event.endTime}" }
        override fun output(testId: Any, event: org.gradle.api.tasks.testing.TestOutputEvent) { events += "output $testId" }
        override fun failure(testId: Any, result: org.gradle.api.tasks.testing.TestFailure) { events += "failure $testId" }
    }

    private val tests = setOf("p/ATest.class", "p/BTest.class")
    private val helpers = setOf("p/Helper.class", "p/sub/Helper.class")

    private fun rounds(
        gradles: Gradles, cancelled: () -> Boolean = { false }, ownJvm: (JvmTestExecutionSpec) -> Set<String> = { tests },
    ) = TwoRounds(
        gradles, ownJvm, rest = Jvms(0, 2), alone = null, definitionsAlone = true, cancelled, Logging.getLogger(TwoRoundsTest::class.java),
    )

    @Test
    fun `every class file is in one round, the helpers with the build's own forks`() {
        val gradles = Gradles()

        rounds(gradles).execute(spec, Seen())

        assertEquals(listOf(helpers, tests), gradles.rounds.map { it.classes })
        assertEquals(listOf(0L to 2, 1L to 4), gradles.rounds.map { it.forkEvery to it.forks })
    }

    @Test
    fun `a class file the split does not name is in the first round`() {
        val gradles = Gradles()

        rounds(gradles, ownJvm = { setOf("p/ATest.class", "p/Deleted.class") }).execute(spec, Seen())

        assertEquals(listOf(helpers + "p/BTest.class", setOf("p/ATest.class")), gradles.rounds.map { it.classes })
    }

    @Test
    fun `Gradle sees one root suite, with the last round's end`() {
        val seen = Seen()

        rounds(Gradles { round, to ->
            to.started(DefaultTestSuiteDescriptor("jvm $round", "jvm"), TestStartEvent(1L, ":test"))
            to.completed("jvm $round", TestCompleteEvent(5L))
        }).execute(spec, seen)

        assertEquals(
            listOf("start :test", "start jvm 1", "end jvm 1 null 5", "start jvm 2", "end jvm 2 null 5", "end :test null 2"), seen.events,
        )
    }

    @Test
    fun `a root suite that failed in either round ends failed`() {
        for (failing in 1..2) {
            val seen = Seen()

            rounds(Gradles { round, _ -> end = if (round == failing) ResultType.FAILURE else null }).execute(spec, seen)

            assertEquals("end :test FAILURE 2", seen.events.last(), "round $failing")
        }
    }

    @Test
    fun `crashes in both rounds are both reported`() {
        val failure = assertFailsWith<IllegalStateException> { rounds(Gradles { round, _ -> error("crash $round") }).execute(spec, Seen()) }

        assertEquals("crash 1", failure.message)
        assertEquals(listOf("crash 2"), failure.suppressed.map { it.message })
    }

    @Test
    fun `a stop in the first round starts no other, and the root suite still ends`() {
        val seen = Seen()
        lateinit var rounds: TwoRounds
        val gradles = Gradles { _, _ -> rounds.stopNow() }
        rounds = rounds(gradles)

        rounds.execute(spec, seen)

        assertEquals(1, gradles.rounds.size)
        assertEquals(listOf("start :test", "end :test null 1"), seen.events)
    }

    @Test
    fun `a stop that comes before a round has begun is repeated once it has`() {
        lateinit var rounds: TwoRounds
        val gradles = Gradles()
        rounds = rounds(gradles, cancelled = { rounds.stopNow(); false })

        rounds.execute(spec, Seen())

        assertEquals(2, gradles.rounds.size)
        assertEquals(2, gradles.stops)
    }

    @Test
    fun `a cancelled build starts no other round`() {
        val gradles = Gradles()

        rounds(gradles, cancelled = { true }).execute(spec, Seen())

        assertEquals(1, gradles.rounds.size)
    }

    @Test
    fun `a test JVM that crashes in the first round fails the task after the other tests ran`() {
        val gradles = Gradles { round, _ -> if (round == 1) error("crashed") }
        val seen = Seen()

        val failure = assertFailsWith<IllegalStateException> { rounds(gradles).execute(spec, seen) }

        assertEquals("crashed", failure.message)
        assertEquals(2, gradles.rounds.size)
        assertEquals("end :test null 2", seen.events.last())
    }

    @Test
    fun `a retry's call keeps its class files and its framework, in JVMs as the build set them, and a stop before it is forgotten`() {
        val gradles = Gradles()
        val rounds = rounds(gradles)
        rounds.execute(spec, Seen())
        rounds.stopNow()
        // What a retry puts beside the class files, to say which tests to repeat.
        test.useJUnit()
        val framework = specNow().testFramework

        rounds.execute(spec.copyWithTestFramework(framework), Seen())

        assertEquals(listOf(helpers, tests, helpers + tests), gradles.rounds.map { it.classes })
        assertEquals(0L to 2, gradles.rounds.last().run { forkEvery to forks })
        assertSame<Any>(framework, gradles.rounds.last().framework)
        assertNotSame<Any>(framework, gradles.rounds.first().framework)
        assertEquals(1, gradles.stops)
    }

    @Test
    fun `a retry's call that cannot be copied goes to Gradle as it is`() {
        val gradles = Gradles()
        val rounds = rounds(gradles)
        rounds.execute(spec, Seen())

        rounds.execute(Unreadable(spec), Seen())

        assertEquals(helpers + tests, gradles.rounds.last().classes)
        assertEquals(1L to 4, gradles.rounds.last().run { forkEvery to forks })
    }

    private class Unreadable(of: JvmTestExecutionSpec) : JvmTestExecutionSpec(
        of.testFramework, of.classpath, of.modulePath, of.candidateClassFiles, of.isScanForTestClasses, of.testClassesDirs, of.path,
        of.identityPath, of.forkEvery, of.javaForkOptions, of.maxParallelForks, of.previousFailedTestClasses, false,
    ) {
        override fun getPreviousFailedTestClasses(): Set<String> = error("not on this version")
    }

    @Test
    fun `a retry of a budgeted recording keeps the JVMs the build set, which are the task's`() {
        val gradles = Gradles()
        val rounds = picked(gradles)
        rounds.execute(specNow(), Seen())

        rounds.execute(specNow(), Seen())

        assertEquals(helpers + tests, gradles.rounds.last().classes)
        assertEquals(7L to 4, gradles.rounds.last().run { forkEvery to forks })
    }

    @Test
    fun `where the classes cannot be told apart every class file gets its own JVM`() {
        val gradles = Gradles()
        val seen = Seen()

        rounds(gradles, ownJvm = { error("no such jar") }).execute(spec, seen)

        assertEquals(helpers + tests, gradles.rounds.single().classes)
        assertEquals(1L, gradles.rounds.single().forkEvery)
        assertEquals(listOf("start :test", "end :test null 1"), seen.events)
    }

    private fun executer(): Any? = TestTask::class.java.getDeclaredField("testExecuter").apply { isAccessible = true }.get(test)

    private fun install(gradleVersion: String = "8.14", restForkEvery: Long = 0) =
        TwoRounds.install(test, restForkEvery, 1, project.projectDir, gradleVersion)

    @Test
    fun `the two rounds are set on a tested version, around Gradle's own executer`() {
        assertNull(install())

        assertTrue(executer() is TwoRounds)
    }

    @Test
    fun `a version not tested keeps a JVM per class file`() {
        for (version in listOf("9.10.0", "9.10.0-milestone-3", "9.11.0", "10.0", "9.9.0-rc-1", "8.14.4-20260101000000+0000", "8.140")) {
            assertContains(assertNotNull(install(version), version), "Gradle $version")
        }
        assertNull(executer())
        for (version in listOf("8.14", "8.14.5", "9.0.0", "9.1.0", "9.2.1", "9.6.1", "9.9.4")) assertTrue(TwoRounds.tested(version), version)
    }

    @Test
    fun `an executer already set is left in place`() {
        val other = Gradles()
        TestTask::class.java.getDeclaredMethod("setTestExecuter", TestExecuter::class.java).apply { isAccessible = true }.invoke(test, other)

        assertContains(assertNotNull(install()), "Gradles runs its tests")
        assertSame<Any?>(other, executer())
    }

    @Test
    fun `a task that waits for a debugger is left as it is`() {
        test.debug = true

        assertContains(assertNotNull(install()), "--debug-jvm")
        assertNull(executer())
    }

    @Test
    fun `a build's own JVM per class, and a framework that is handed tests alone, need no second round`() {
        assertNotNull(install(restForkEvery = 1))
        test.useJUnit()
        assertNotNull(install())
        assertNull(executer())
    }

    private fun installPicked(gradleVersion: String = "8.14") =
        TwoRounds.installPicked(test, setOf("p/ATest.class"), 3, gradleVersion) {}

    /** The rounds of a budgeted recording that picked ATest, on a task set to a new JVM every 7 classes, 4 at once. */
    private fun picked(gradles: Gradles, ownJvm: () -> Set<String> = { setOf("p/ATest.class") }, took: (Double?) -> Unit = {}): TwoRounds {
        test.setForkEvery(7L)
        return TwoRounds(
            gradles, { ownJvm() }, rest = null, alone = Jvms(1, 3), definitionsAlone = false, { false },
            Logging.getLogger(TwoRoundsTest::class.java), tookAlone = took,
        )
    }

    private fun specNow() = TestTask::class.java.getDeclaredMethod("createTestExecutionSpec")
        .apply { isAccessible = true }.invoke(test) as JvmTestExecutionSpec

    @Test
    fun `the picked classes run after the others, which keep the JVMs the build set`() {
        val gradles = Gradles()

        picked(gradles).execute(specNow(), Seen())

        assertEquals(listOf(helpers + "p/BTest.class", setOf("p/ATest.class")), gradles.rounds.map { it.classes })
        assertEquals(listOf(7L to 4, 1L to 3), gradles.rounds.map { it.forkEvery to it.forks })
    }

    @Test
    fun `the time of the picked classes alone is told, once, though one failed`() {
        val took = ArrayList<Double?>()
        val gradles = Gradles { round, _ -> if (round == 2) error("crashed") }

        assertFailsWith<IllegalStateException> { picked(gradles, took = took::add).execute(specNow(), Seen()) }

        assertNotNull(took.single())
    }

    @Test
    fun `a pick that cannot be set apart runs with the rest, and is told to have`() {
        val took = ArrayList<Double?>()
        val gradles = Gradles()

        picked(gradles, ownJvm = { error("no such directory") }, took = took::add).execute(specNow(), Seen())

        assertEquals(helpers + tests, gradles.rounds.single().classes)
        assertEquals(7L, gradles.rounds.single().forkEvery)
        assertEquals(listOf<Double?>(null), took)
    }

    @Test
    fun `a pick is set on a task of any test framework, unless it cannot run in the task itself`() {
        assertContains(assertNotNull(installPicked("9.10.0")), "Gradle 9.10.0")
        test.jvmArgs("-agentlib:jdwp=transport=dt_socket,server=y,address=5005")
        assertContains(assertNotNull(installPicked()), "a debugger")
        test.jvmArgs = emptyList<String>()
        test.timeout.set(java.time.Duration.ofMinutes(5))
        assertContains(assertNotNull(installPicked()), "limits how long")
        test.timeout.set(null as java.time.Duration?)
        test.failFast = true
        assertContains(assertNotNull(installPicked()), "first failure")
        test.failFast = false
        assertNull(executer())
        test.useJUnit()

        assertNull(installPicked())

        assertTrue(executer() is TwoRounds)
    }
}
