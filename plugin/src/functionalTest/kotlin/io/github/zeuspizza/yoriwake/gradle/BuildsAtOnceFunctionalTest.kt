package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CompletableFuture
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Two builds that run one test task in one checkout at the same time, each held where the other must
 * overtake it: what one of them leaves for its own later steps is never taken from the other.
 */
class BuildsAtOnceFunctionalTest : FunctionalTestSupport() {

    @TempDir
    lateinit var dir: File

    @TempDir
    lateinit var signals: File

    /**
     * [extra], whose test task waits before its last look and its test JVM under `-Pheld=<name>`, and
     * once its test JVMs ended, before its decode, under `-Pended=<name>`. A build given [beside]
     * writes Gradle's own test results elsewhere: Gradle 9 reads them back, and fails over those
     * another build is writing.
     */
    private fun holding(extra: String) = minimalBuild.replace("testRuntimeOnly(\"org.junit.platform", "testImplementation(\"org.junit.platform") + "\n" + """
        class Hold(private val signals: File, private val held: String?, private val ended: String?) : Action<Task> {
            private fun pause(name: String) {
                File(signals, name + "-reached").writeText("")
                val until = System.nanoTime() + 300_000_000_000
                while (!File(signals, name + "-go").exists()) { check(System.nanoTime() < until) { "never released" }; Thread.sleep(50) }
            }
            override fun execute(task: Task) {
                if (ended != null) (task as Test).addTestListener(object : TestListener {
                    override fun beforeSuite(suite: TestDescriptor) {}
                    override fun afterSuite(suite: TestDescriptor, result: TestResult) { if (suite.parent == null) pause(ended) }
                    override fun beforeTest(test: TestDescriptor) {}
                    override fun afterTest(test: TestDescriptor, result: TestResult) {}
                })
                held?.let(::pause)
            }
        }
        val held = providers.gradleProperty("held").orNull
        val ended = providers.gradleProperty("ended").orNull
        tasks.test { setForkEvery(1) }
        if (providers.gradleProperty("beside").isPresent) tasks.withType<Test>().configureEach {
            binaryResultsDirectory.set(layout.buildDirectory.dir("beside/" + name + "/binary"))
            reports.junitXml.outputLocation.set(layout.buildDirectory.dir("beside/" + name + "/xml"))
            reports.html.outputLocation.set(layout.buildDirectory.dir("beside/" + name + "/html"))
        }
    """.trimIndent() + "\n" + extra + "\n" +
        // Yoriwake's own first actions are registered later, so they run before this one.
        "tasks.test { doFirst(Hold(File(\"${signals.invariantSeparatorsPath}\"), held, ended)) }\n"

    private fun java(name: String, body: String, test: Boolean = false) =
        "src/${if (test) "test" else "main"}/java/dev/sample/$name.java" to "package dev.sample;\npublic class $name { $body }\n"

    private fun test(name: String, body: String) = java(name, "@org.junit.jupiter.api.Test void runs() { $body }", test = true)

    /** For the build that starts while the one a test is about is held: its results are not those [ranTests] reads. */
    private val beside = "-Pbeside"

    private val three = arrayOf(
        oneClass, oneTest, secondClass, secondTest,
        java("Gamma", "public int zero() { return 0; }"), test("GammaTest", "new Gamma().zero();"),
    )

    private fun started(vararg args: String): CompletableFuture<String> =
        CompletableFuture.supplyAsync { runner(dir, *args).build().output }

    private fun CompletableFuture<String>.reaches(signal: String) = apply {
        while (!File(signals, signal).exists()) {
            check(!isDone) { "the build ended before $signal: ${get()}" }
            Thread.sleep(50)
        }
    }

    private fun go(name: String) = File(signals, "$name-go").writeText("")

    /** Every held build goes on, and ends, before the directories go, also where [block] failed. */
    private fun overlapping(vararg names: String, block: (MutableList<CompletableFuture<String>>) -> Unit) {
        val builds = mutableListOf<CompletableFuture<String>>()
        try {
            block(builds)
        } finally {
            File(signals, "pause").delete()
            names.forEach(::go)
            builds.forEach { build -> build.handle { _, _ -> }.join() }
        }
    }

    private fun forgetResults() = File(dir, "build/test-results").deleteRecursively()

    private fun edit(file: Pair<String, String>, from: String, to: String) =
        File(dir, file.first).writeText(file.second.also { check(from in it) }.replace(from, to))

    private fun ran(vararg names: String) = names.map { "dev.sample.${it}Test" }.toSet()

    private fun mapDir() = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    /** The first records under one database, and by its end the second, under the other, has begun. */
    @Test
    fun `a recording that ends while another runs is not taken for the other's environment`() {
        val pg = java("Pg", "public int one() { return 1; }")
        build(
            dir, "build.gradle.kts" to holding("tasks.test { environment(\"DB\", providers.gradleProperty(\"db\").getOrElse(\"pg\")) }"),
            oneClass, oneTest, pg, java("H2", "public int one() { return 1; }"), test("PgTest", "new Pg().one();"),
            test("DatabaseTest", "if (\"pg\".equals(System.getenv(\"DB\"))) new Pg().one(); else new H2().one();"),
        )
        committed(dir)
        runner(dir, "test").build()

        overlapping("one", "two") { builds ->
            val one = started("test", "--rerun", "-Pdb=h2", "-Pheld=one").also(builds::add).reaches("one-reached")
            val two = started("test", "--rerun", "-Pheld=two", beside).also(builds::add).reaches("two-reached")
            go("one")
            assertContains(one.get(), "another build ran this test task")
            go("two")
            assertContains(two.get(), "another build ran this test task")
        }
        edit(pg, "return 1", "return 2 - 1")
        forgetResults()

        val output = runner(dir, "test", *selecting).build().output

        assertEquals(ran("Pg", "Database"), ranTests(dir), output)
    }

    @Test
    fun `the table of settings waits for a first recording no other build ran beside`() {
        build(dir, "build.gradle.kts" to holding(""), *three)
        committed(dir)
        // The fixture's tests take less time than the table is printed for.
        val anyLength = "-Dyoriwake.internal.leastTestSeconds=0"
        fun tables(output: String) = output.lines().count { "First recording done" in it }

        overlapping("one", "two") { builds ->
            val one = started("test", anyLength, "-Pheld=one").also(builds::add).reaches("one-reached")
            val two = started("test", anyLength, "-Pheld=two", beside).also(builds::add).reaches("two-reached")
            for ((name, held) in listOf("one" to one, "two" to two)) {
                go(name)
                val output = held.get()
                assertContains(output, "another build ran this test task")
                assertEquals(0, tables(output), output)
            }
        }

        val alone = runner(dir, "test", "--rerun", anyLength).build().output

        assertContains(alone, "map updated")
        assertEquals(1, tables(alone), alone)
    }

    /** Its decode ran as well, over what the other had begun. */
    @Test
    fun `a build whose test task is up to date leaves the recording of another alone`() {
        build(dir, "build.gradle.kts" to holding(""), *three)
        committed(dir)
        runner(dir, "test").build()

        overlapping("two") { builds ->
            val two = started("test", "--rerun", "-Pheld=two", beside).also(builds::add).reaches("two-reached")
            val one = runner(dir, "test").build().output
            assertContains(one, "> Task :test UP-TO-DATE")
            assertTrue(File(mapDir(), "start-scope.pending").isFile, "the held build's start is gone")
            go("two")
            assertContains(two.get(), "map updated")
        }
    }

    /** Each is handed its own selecting run's record, and the second's lists one test more. */
    @Test
    fun `a complement run leaves out what its own record lists though another complement runs beside it`(@TempDir records: File) {
        committedTwice(holding(""))
        runner(dir, "test").build()
        val narrow = recorded(File(records, "narrow"), "HEAD~1", setOf("Alpha"))
        val wide = recorded(File(records, "wide"), "HEAD~2", setOf("Alpha", "Beta"))
        forgetResults()

        overlapping("one", "two") { builds ->
            val one = started("test", "-Pyoriwake.complement=$narrow", "-Pheld=one").also(builds::add).reaches("one-reached")
            started("test", "-Pyoriwake.complement=$wide", "-Pheld=two", beside).also(builds::add).reaches("two-reached")
            go("one")
            val output = one.get()

            assertEquals(ran("Beta", "Gamma"), ranTests(dir), output)
        }
    }

    /**
     * The second narrows less, under another value the task's own action sets, and the first's last
     * look comes after the second's: the record left must not say the second's tests ran as the first's.
     */
    @Test
    fun `a selection record never names the configuration of another build's test JVM`(@TempDir records: File) {
        val path = signals.invariantSeparatorsPath
        val listener = "src/test/java/dev/sample/Pause.java" to """
            package dev.sample;
            import java.io.File;
            public class Pause implements org.junit.platform.launcher.LauncherSessionListener {
                @Override public void launcherSessionOpened(org.junit.platform.launcher.LauncherSession session) {
                    try {
                        if (!new File("$path/pause").exists()) return;
                        new File("$path/paused").createNewFile();
                        while (new File("$path/pause").exists()) Thread.sleep(50);
                    } catch (Exception e) { throw new IllegalStateException(e); }
                }
            }
        """.trimIndent()
        val service = "src/test/resources/META-INF/services/org.junit.platform.launcher.LauncherSessionListener" to "dev.sample.Pause\n"
        val flag = """
            tasks.test {
                val flag = providers.gradleProperty("flag").orElse("none")
                doFirst { (this as Test).systemProperty("flag", flag.get()) }
            }
        """.trimIndent()
        committedTwice(holding(flag), listener, service)
        runner(dir, "test").build()
        val left = File(records, mapDir().name)

        overlapping("one", "two") { builds ->
            val one = started("test", *selecting("HEAD~1"), "-Pflag=one", "-Pheld=one").also(builds::add).reaches("one-reached")
            val two = started("test", *selecting("HEAD~2"), "-Pflag=two", "-Pended=two", beside).also(builds::add).reaches("two-reached")
            File(signals, "pause").writeText("")
            go("one")
            one.reaches("paused")
            go("two")
            two.get()
            left.mkdirs()
            File(mapDir(), AgentContract.SELECTION_FILE).takeIf(File::isFile)?.copyTo(File(left, AgentContract.SELECTION_FILE))
        }
        forgetResults()

        val output = runner(dir, "test", "-Pyoriwake.complement=${records.invariantSeparatorsPath}", "-Pflag=one").build().output

        assertContains(ranTests(dir), "dev.sample.BetaTest", output)
    }

    /** The task beside the test task runs what the pick beside the map names, by then a later build's as well. */
    @Test
    fun `a budgeted recording runs every class it picked though another build picks beside it`() = pickingBeside(secondTask)

    @Test
    fun `a test task that runs its pick itself runs every class though another build picks beside it`() = pickingBeside()

    /** The first picks two classes, the second, which picks after it, one of them. */
    private fun pickingBeside(vararg how: String) {
        val script = holding("").replace("tasks.test { setForkEvery(1) }", "") +
            "tasks.test { systemProperty(\"junit.jupiter.testclass.order.default\", \"org.junit.jupiter.api.ClassOrderer\\\$ClassName\") }\n"
        fun slow(name: String, body: String) = java(
            name, "@org.junit.jupiter.api.Test void runs() throws Exception { Thread.sleep(500); $body }\n" +
                "@org.junit.jupiter.api.Test void again() { $body }", test = true,
        )
        build(
            dir, "build.gradle.kts" to script, oneClass, secondClass, java("Setup", "public int one() { return 1; }"),
            slow("E0Test", "new Beta().thrice(1); new Setup().one();"), slow("E1Test", "new Alpha().twice(1);"), slow("E2Test", "new Beta().thrice(1);"),
        )
        committed(dir)
        runner(dir, "test").build()
        val results = File(dir, "build/test-results")
        results.deleteRecursively()

        overlapping("one", "two") { builds ->
            val one = started("test", "-Pyoriwake.isolatedCaptureBudget=100x", "-Pheld=one", *how).also(builds::add).reaches("one-reached")
            started("test", "-Pyoriwake.isolatedCaptureBudget=2.2x", "-Pyoriwake.isolatedCaptureForks=1", "-Pheld=two", beside, *how).also(builds::add).reaches("two-reached")
            go("one")
            val output = one.get()

            assertContains(output, "recording 2 test classes in their own JVM")
            val ran = results.walkTopDown().filter { it.extension == "xml" }.map { it.name }.toSet()
            assertEquals(setOf("E0Test", "E1Test", "E2Test").map { "TEST-dev.sample.$it.xml" }.toSet(), ran, output)
        }
    }

    /** As a build on another machine leaves it, which cannot tell that this one still runs. */
    @Test
    fun `a classpath file the test task writes runs every test though what it was compared with is gone`() {
        val stamping = """
            tasks.test {
                val stamp = providers.gradleProperty("stamp").orElse("a")
                val info = layout.buildDirectory.file("resources/test/info.txt")
                // Added before the one that waits, so it runs after it.
                doFirst { info.get().asFile.writeText(stamp.get()) }
            }
        """.trimIndent()
        build(
            dir, "build.gradle.kts" to holding(stamping), oneClass, oneTest, "src/test/resources/info.txt" to "a",
            test("InfoTest", "org.junit.jupiter.api.Assertions.assertNotNull(getClass().getResource(\"/info.txt\"));"),
        )
        committed(dir)
        runner(dir, "test").build()
        edit(oneClass, "n * 2", "n + n")
        forgetResults()

        overlapping("one") { builds ->
            val one = started("test", *selecting, "-Pstamp=b", "-Pheld=one").also(builds::add).reaches("one-reached")
            val compared = mapDir().listFiles { file -> file.name.startsWith("classpath-files.compared") }.orEmpty()
            assertEquals(1, compared.count(File::delete))
            go("one")
            val output = one.get()

            assertEquals(ran("Alpha", "Info"), ranTests(dir), output)
            assertEquals("classpath-files-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        }
    }

    /** Three commits: the second edits Beta, the third Alpha. */
    private fun committedTwice(script: String, vararg more: Pair<String, String>) {
        build(dir, "build.gradle.kts" to script, *three, *more)
        committed(dir)
        edit(secondClass, "n * 3", "n + n + n")
        commit(dir, "beta")
        edit(oneClass, "n * 2", "n + n")
        commit(dir, "alpha")
    }

    /** Where the record of a run selecting from [base], which ran [expected], was copied. */
    private fun recorded(to: File, base: String, expected: Set<String>): String {
        forgetResults()
        val output = runner(dir, "test", *selecting(base)).build().output
        assertEquals(ran(*expected.toTypedArray()), ranTests(dir), output)
        File(mapDir(), AgentContract.SELECTION_FILE).copyTo(File(to, "${mapDir().name}/${AgentContract.SELECTION_FILE}"))
        return to.invariantSeparatorsPath
    }

    private fun selecting(base: String) = arrayOf("-Pyoriwake.select", "-Pyoriwake.base=$base")

    private val selecting = selecting("HEAD")
}
