package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `-Pyoriwake.isolatedCaptureBudget` records the test classes the previous map ranks widest each in
 * a JVM of its own, as many as the budget allows, and the rest shared, into one map.
 *
 * One shared JVM runs, by class name: E0UnrelatedTest, which loads Other and Setup; E1AdderTest,
 * which loads Adder; E2LaterTest, whose three tests use only Other. E2LaterTest ranks first: its
 * tests ran after every class was loaded and cover one. Each class takes about half a second, so a
 * budget of 2.2x on one isolated JVM at a time fits one class, costed at a JVM start and twice its
 * tests, not two.
 */
class IsolatedCaptureBudgetFunctionalTest : FunctionalTestSupport() {

    private val orderedBuild = minimalBuild.replace(
        "tasks.test { useJUnitPlatform() }",
        """
        tasks.test {
            useJUnitPlatform()
            systemProperty("junit.jupiter.testclass.order.default", "org.junit.jupiter.api.ClassOrderer\${'$'}ClassName")
        }
        """.trimIndent(),
    )

    private fun main(name: String, body: String) = "src/main/java/dev/sample/$name.java" to "package dev.sample;\n$body"

    private fun test(name: String, body: String) = "src/test/java/dev/sample/$name.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.*;
        class $name {
            $body
        }
    """.trimIndent()

    /** The test task runs its pick itself, wherever the Gradle under test lets it. */
    private val within = listOf("-Pyoriwake.isolatedCaptureBudget=2.2x", "-Pyoriwake.isolatedCaptureForks=1")

    /** The pick runs in the task beside it, as on a Gradle version that way was not tested on. */
    private val budget = within + secondTask

    private fun sample(dir: File) {
        build(
            dir, "build.gradle.kts" to orderedBuild,
            main("Other", "public class Other { public int one() { return 1; } }"),
            main("Setup", "public class Setup { public static final int READY = 1; }"),
            main("Adder", "public class Adder { public int add(int a, int b) { return a + b; } }"),
            test(
                "E0UnrelatedTest",
                "@Test void first() throws Exception { Thread.sleep(500); assertEquals(Setup.READY, new Other().one()); }",
            ),
            test("E1AdderTest", "@Test void adds() throws Exception { Thread.sleep(500); assertEquals(3, new Adder().add(1, 2)); }"),
            test(
                "E2LaterTest",
                (1..3).joinToString("\n") {
                    "@Test void later$it() throws Exception { Thread.sleep(170); assertEquals(1, new Other().one()); }"
                },
            ),
        )
        committed(dir)
    }

    /** A shared recording, then a budgeted one picking from its map; returns the second's output. */
    private fun recordedWithinBudget(dir: File, vararg extra: String): String {
        sample(dir)
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", *budget.toTypedArray(), *extra).build().output
    }

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    private fun rows(dir: File, name: String) =
        File(mapDir(dir), name).readLines().filter(String::isNotBlank).map { it.split("\t") }

    /** The test classes each JVM of the map ran, by its mode. */
    private fun classesByMode(dir: File): Map<String, Set<Set<String>>> {
        val modes = rows(dir, AgentContract.JVM_MODE_FILE).associate { it[0] to it[1] }
        return rows(dir, AgentContract.POSITIONS_FILE)
            .groupBy({ it[0] }, { Regex("""\[class:dev\.sample\.([^\]]+)]""").find(it[2])!!.groupValues[1] })
            .entries.groupBy({ modes[it.key] ?: "shared" }, { it.value.toSet() })
            .mapValues { it.value.toSet() }
    }

    private fun picked(dir: File) =
        File(mapDir(dir), "isolated-pick").readLines().filter { it.startsWith("class\t") }.map { it.split('\t')[2] }

    private fun selecting(dir: File): Set<String> {
        File(dir, "build/test-results").deleteRecursively()
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        return ranTests(dir)
    }

    private fun names(vararg simple: String) = simple.map { "dev.sample.$it" }.toSet()

    @Test
    fun `a budgeted recording runs the picked class in its own JVM`(@TempDir dir: File) {
        val output = recordedWithinBudget(dir)

        assertContains(output, "recording 1 test classes in their own JVM")
        assertTrue(File(dir, "build/test-results/testYoriwakeIsolated/TEST-dev.sample.E2LaterTest.xml").isFile, output)
        assertEquals(names("E0UnrelatedTest", "E1AdderTest"), ranTests(dir))
        // Each JVM's own time, its start included, which the next pick costs classes by.
        assertEquals(2, rows(dir, "jvm-seconds.tsv").count { it[1].toDouble() > 0.0 })
        val explained = runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD").build().output
        assertContains(explained, "1 test classes recorded in their own JVM, picked under budget 2.2x")
    }

    @Test
    fun `a class the budget ran alone and that failed there is named with the budget, one that failed in the shared JVM is not`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test").build()
        val armed = File(dir, "build/armed").apply { parentFile.mkdirs(); writeText("on") }.invariantSeparatorsPath
        for (name in listOf("E1AdderTest", "E2LaterTest")) {
            File(dir, "src/test/java/dev/sample/$name.java").apply {
                writeText(readText().replaceFirst("@Test", "@Test void broken() { assertFalse(java.nio.file.Files.exists(java.nio.file.Path.of(\"$armed\"))); }\n@Test"))
            }
        }

        val red = runner(dir, "test", *budget.toTypedArray(), "--continue").buildAndFail().output

        val line = red.lines().single { "in a Java process (a test JVM) of its own" in it }
        assertContains(line, ":test: dev.sample.E2LaterTest failed in a Java process (a test JVM) of its own, as the setting yoriwake.isolatedCaptureBudget asks for.")
        assertContains(line, "./gradlew :test --rerun -Pyoriwake.isolatedCaptureBudget=1x -Pyoriwake.select=false. If")
    }

    @Test
    fun `a picked class's JVM that dies before the agent starts leaves the run's list of failures incomplete`(@TempDir dir: File) {
        sample(dir)
        val options = File(dir, "build/vm.options").apply { parentFile.mkdirs(); writeText("-Dfine=1\n") }
        val path = options.invariantSeparatorsPath
        File(dir, "build.gradle.kts").appendText("\ntasks.test { jvmArgs(\"-XX:VMOptionsFile=$path\") }\n")
        val (file, body) = test(
            "E0UnrelatedTest",
            """
            @Test void first() throws Exception {
                Thread.sleep(500);
                assertEquals(Setup.READY, new Other().one());
                if (java.nio.file.Files.deleteIfExists(java.nio.file.Path.of("$path.armed"))) {
                    java.nio.file.Files.writeString(java.nio.file.Path.of("$path"), "-XX:NoSuchOption=1\\n");
                    fail("a failure of its own");
                }
            }
            """.trimIndent(),
        )
        File(dir, file).writeText(body)
        commit(dir, "a test that spoils the next JVM")
        runner(dir, "test").build()
        File("$path.armed").writeText("")

        val output = runner(dir, "test", *budget.toTypedArray()).buildAndFail().output

        assertContains(output, "recording 1 test classes in their own JVM")
        val run = File(mapDir(dir), "raw/last-run.json").readText()
        assertContains(run, "\"complete\": false")
        assertContains(run, "task-failed")
        assertEquals(1, Regex("\"outcome\": \"FAILED\"").findAll(run).count(), run)
    }

    @Test
    fun `a budgeted recording labels the picked class's JVM isolated and the rest shared`(@TempDir dir: File) {
        recordedWithinBudget(dir)

        assertEquals(
            mapOf("shared" to setOf(setOf("E0UnrelatedTest", "E1AdderTest")), "isolated" to setOf(setOf("E2LaterTest"))),
            classesByMode(dir),
        )
    }

    @Test
    fun `a budgeted recording keeps the picked class's tests in the map`(@TempDir dir: File) {
        recordedWithinBudget(dir)

        val e2 = rows(dir, AgentContract.COVERAGE_FILE).filter { "[class:dev.sample.E2LaterTest]" in it[3] && "[method:" in it[3] }
        assertEquals(setOf("SUCCESSFUL"), e2.map { it[0] }.toSet())
        assertEquals(3, e2.map { it[3] }.distinct().size)
    }

    @Test
    fun `a change the shared JVM loaded before the picked class no longer selects it`(@TempDir dir: File) {
        recordedWithinBudget(dir)
        File(dir, "src/main/java/dev/sample/Adder.java").writeText(
            "package dev.sample;\npublic class Adder { public int add(int a, int b) { return b + a; } }",
        )

        assertEquals(names("E1AdderTest"), selecting(dir))
    }

    @Test
    fun `a change the picked class covers still selects it`(@TempDir dir: File) {
        recordedWithinBudget(dir)
        File(dir, "src/main/java/dev/sample/Other.java").writeText(
            "package dev.sample;\npublic class Other { public int one() { return 2 - 1; } }",
        )

        assertContains(selecting(dir), "dev.sample.E2LaterTest")
    }

    @Test
    fun `a picked class whose task did not run is left out of the map and runs on the next selecting build`(
        @TempDir dir: File,
    ) {
        recordedWithinBudget(dir, "-x", "testYoriwakeIsolated")
        assertContains(File(mapDir(dir), "raw/last-run.json").readText(), "\"kind\": \"filtered\"")
        assertTrue(rows(dir, AgentContract.COVERAGE_FILE).none { "[class:dev.sample.E2LaterTest]" in it[3] })
        File(dir, "src/main/java/dev/sample/Adder.java").writeText(
            "package dev.sample;\npublic class Adder { public int add(int a, int b) { return b + a; } }",
        )

        assertEquals(names("E1AdderTest", "E2LaterTest"), selecting(dir))
    }

    @Test
    fun `a picked class the build script now excludes is not run alone`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test").build()
        File(dir, "build.gradle.kts").appendText("\ntasks.test { exclude(\"dev/sample/E2LaterTest*\") }\n")
        File(dir, "build/test-results").deleteRecursively()

        runner(dir, "test", *budget.toTypedArray()).build()

        assertFalse(File(dir, "build/test-results/testYoriwakeIsolated/TEST-dev.sample.E2LaterTest.xml").exists())
        assertFalse("dev.sample.E2LaterTest" in ranTests(dir))
    }

    @Test
    fun `a build that reads its test tasks' launcher as it configures them still records within budget`(
        @TempDir dir: File,
    ) {
        sample(dir)
        // Reading a test task's launcher fixes its value, the companion's included.
        File(dir, "build.gradle.kts").appendText("\ntasks.withType<Test>().configureEach { javaLauncher.get() }\n")
        commit(dir, "reads the launcher")
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", *budget.toTypedArray()).build().output

        assertTrue(File(dir, "build/test-results/testYoriwakeIsolated/TEST-dev.sample.E2LaterTest.xml").isFile, output)
    }

    @Test
    fun `a build that fixes the isolated task's timeout to one its test task does not have fails naming both`(
        @TempDir dir: File,
    ) {
        sample(dir)
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        val script = File(dir, "build.gradle.kts")
        script.writeText(
            "import java.time.Duration\n" + script.readText() +
                "\ntasks.withType<Test>().configureEach {\n" +
                "    if (name == \"testYoriwakeIsolated\") { timeout.set(Duration.ofMinutes(5)); timeout.finalizeValue() }\n" +
                "}\n",
        )
        commit(dir, "fixes the timeout")

        val output = runner(dir, "test", *budget.toTypedArray()).buildAndFail().output

        assertContains(output, ":testYoriwakeIsolated: the build fixed its timeout to PT5M before yoriwake could give it the test task's, none")
    }

    /**
     * [sample] with E2LaterTest holding an anonymous class, a nested class with a lambda and no
     * tests, a non-static `@Nested` class and a static nested test class.
     */
    private fun nestedSample(dir: File) {
        sample(dir)
        File(dir, "src/test/java/dev/sample/E2LaterTest.java").writeText(
            """
            package dev.sample;
            import java.util.function.IntSupplier;
            import org.junit.jupiter.api.Nested;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class E2LaterTest {
                ${(1..3).joinToString("\n") { "@Test void later$it() throws Exception { Thread.sleep(170); assertEquals(1, new Other().one()); }" }}
                @Test void anonymous() { Runnable r = new Runnable() { public void run() {} }; r.run(); }
                static class Helper { final IntSupplier one = () -> new Other().one(); }
                @Nested class Inner { @Test void inner() { assertEquals(1, new Helper().one.getAsInt()); } }
                static class Static { @Test void alone() { assertEquals(1, new Other().one()); } }
            }
            """.trimIndent(),
        )
        commit(dir, "nested classes")
    }

    private fun recordedTests(dir: File) = rows(dir, AgentContract.POSITIONS_FILE).map { it[2] }.sorted()

    @Test
    fun `a picked class's nested classes start a JVM only when they hold tests of their own`(@TempDir dir: File) {
        nestedSample(dir)
        runner(dir, "test").build()
        val shared = recordedTests(dir)
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", *budget.toTypedArray()).build().output

        assertEquals(listOf("dev.sample.E2LaterTest"), picked(dir), output)
        // One JVM for the class, its @Nested class's tests included, and one for its static nested test class.
        assertEquals(setOf(setOf("E2LaterTest"), setOf("E2LaterTest\$Static")), classesByMode(dir)["isolated"], output)
        assertEquals(2, rows(dir, AgentContract.JVM_MODE_FILE).count { it[1] == AgentContract.MODE_ISOLATED }, output)
        // Every test the shared recording recorded, each once.
        assertEquals(shared, recordedTests(dir))
    }

    @Test
    fun `a build that includes classes on every test task runs only the picked class alone`(@TempDir dir: File) {
        sample(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.withType<Test>().configureEach { include(\"**/*Test.class\") }\n")
        commit(dir, "includes on every test task")
        runner(dir, "test").build()
        val shared = recordedTests(dir)
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", *budget.toTypedArray()).build().output

        assertEquals(
            setOf("TEST-dev.sample.E2LaterTest.xml"),
            File(dir, "build/test-results/testYoriwakeIsolated").list { _, name -> name.endsWith(".xml") }.orEmpty().toSet(),
            output,
        )
        assertEquals(names("E0UnrelatedTest", "E1AdderTest"), ranTests(dir))
        assertEquals(shared, recordedTests(dir))
    }

    /**
     * Each class's test looks for the token through the project's files while its JVM runs: the
     * shared one while the arguments wait for the isolated one, the isolated one after. What Gradle
     * itself keeps of a task's inputs is left out: its encrypted configuration cache and its execution
     * history, which holds every test task's system properties as they are.
     */
    @Test
    fun `a budgeted recording writes no JVM argument to a file of the project`(@TempDir dir: File) {
        sample(dir)
        File(dir, "build.gradle.kts").appendText(
            "\ntasks.test { systemProperty(\"token\", providers.gradleProperty(\"token\").get()) }\n",
        )
        val (path, content) = test(
            "Search",
            """
            static void run() throws Exception {
                String token = System.getProperty("token");
                java.util.List<String> read = new java.util.ArrayList<>(), holding = new java.util.ArrayList<>();
                // Gradle writes, locks and deletes its own files meanwhile, so one that cannot be read is passed over.
                Files.walkFileTree(Path.of(""), new SimpleFileVisitor<Path>() {
                    @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                        return dir.endsWith("configuration-cache") || dir.endsWith("executionHistory") ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                        try {
                            String text = Files.readString(file, java.nio.charset.StandardCharsets.ISO_8859_1);
                            read.add(file.getFileName().toString());
                            if (text.contains(token)) holding.add(file.toString());
                        } catch (IOException unreadable) { }
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFileFailed(Path file, IOException gone) { return FileVisitResult.CONTINUE; }
                    @Override public FileVisitResult postVisitDirectory(Path dir, IOException gone) { return FileVisitResult.CONTINUE; }
                });
                assertTrue(read.stream().anyMatch(name -> name.startsWith("isolated-pick.pending-")), "no pick under way: " + read);
                assertEquals(java.util.List.of(), holding);
            }
            """.trimIndent(),
        )
        File(dir, path).writeText(
            content.replaceFirst(
                "import ",
                "import java.io.IOException;\nimport java.nio.file.*;\nimport java.nio.file.attribute.BasicFileAttributes;\nimport ",
            ),
        )
        listOf("E0UnrelatedTest", "E2LaterTest").forEach { name ->
            File(dir, "src/test/java/dev/sample/$name.java").run {
                writeText(readText().replaceFirst("Thread.sleep", "if (Boolean.getBoolean(\"search\")) Search.run(); Thread.sleep"))
            }
        }
        File(dir, "build.gradle.kts").appendText(
            "tasks.test { systemProperty(\"search\", providers.gradleProperty(\"search\").getOrElse(\"false\")) }\n" +
                // The files a failing search names.
                "tasks.withType<Test>().configureEach { testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }\n",
        )
        commit(dir, "searches")
        runner(dir, "test", "-Ptoken=planted-4711").build()
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", *budget.toTypedArray(), "-Ptoken=planted-4711", "-Psearch=true").build().output

        assertTrue(File(dir, "build/test-results/testYoriwakeIsolated/TEST-dev.sample.E2LaterTest.xml").isFile, output)
    }

    @Test
    fun `a budgeted recording from a reused configuration still runs the picked class alone`(@TempDir dir: File) {
        recordedWithinBudget(dir)
        val command = arrayOf("test", *budget.toTypedArray())
        runner(dir, *command).build()
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, *command).build().output

        assertContains(output, "Reusing configuration cache")
        assertTrue(File(dir, "build/test-results/testYoriwakeIsolated/TEST-dev.sample.E2LaterTest.xml").isFile, output)
    }

    @Test
    fun `the build after one stopped before the picked classes ran runs them`(@TempDir dir: File) {
        // Left out, the two tasks are as in a build stopped once the test task had finished.
        recordedWithinBudget(dir, "-x", "testYoriwakeIsolated", "-x", "yoriwakeDecodeTest")
        assertFalse("dev.sample.E2LaterTest" in ranTests(dir))

        val output = runner(dir, "test", *budget.toTypedArray()).build().output

        assertTrue(File(dir, "build/test-results/testYoriwakeIsolated/TEST-dev.sample.E2LaterTest.xml").isFile, output)
    }

    private fun plantLeftArguments(dir: File): List<File> =
        listOf("isolated-pick.jvm-args", "isolated-pick.jvm-args.tmp").map { File(mapDir(dir), it).apply { writeText("-Dtoken=planted\n") } }

    @Test
    fun `the next run deletes the JVM arguments an earlier release left beside the map`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test").build()
        val left = plantLeftArguments(dir)

        // Without the decode, as a build killed again before it.
        runner(dir, "test", "--rerun", "-x", "yoriwakeDecodeTest").build()

        assertEquals(emptyList(), left.filter(File::exists))
    }

    @Test
    fun `an up-to-date run deletes the JVM arguments an earlier release left beside the map`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test").build()
        val left = plantLeftArguments(dir)

        val output = runner(dir, "test").build().output

        assertContains(output, "Task :test UP-TO-DATE")
        assertEquals(emptyList(), left.filter(File::exists))
    }

    @Test
    fun `a declined run deletes the JVM arguments an earlier release left beside the map`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test").build()
        val left = plantLeftArguments(dir)
        File(dir, "build.gradle.kts").appendText(
            "\ntasks.test { extensions.configure<JacocoTaskExtension> { isEnabled = false } }\n",
        )

        val output = runner(dir, "test").build().output

        assertContains(output, ":test declined, jacoco-disabled")
        assertEquals(emptyList(), left.filter(File::exists))
    }

    @Test
    fun `a budgeted recording whose picked class's JVM died runs again on the next build`(@TempDir dir: File) {
        sample(dir)
        File(dir, "src/test/java/dev/sample/E2LaterTest.java").run {
            writeText(
                readText().replaceFirst(
                    "Thread.sleep", "if (new java.io.File(\"break\").exists()) Runtime.getRuntime().halt(1); Thread.sleep",
                ),
            )
        }
        commit(dir, "a test that ends its JVM")
        runner(dir, "test").build()
        File(dir, "break").writeText("")
        val died = runner(dir, "test", *budget.toTypedArray()).buildAndFail()
        assertEquals(TaskOutcome.FAILED, died.task(":testYoriwakeIsolated")?.outcome, died.output)

        // Nothing changed, so the test task's inputs and outputs are what they were.
        val next = runner(dir, "test", *budget.toTypedArray()).run()

        assertEquals(TaskOutcome.SUCCESS, next.task(":test")?.outcome, next.output)
        assertEquals(TaskOutcome.FAILED, next.task(":testYoriwakeIsolated")?.outcome, next.output)
    }

    @Test
    fun `a build that switches off every test task but its own still runs the picked class`(@TempDir dir: File) {
        sample(dir)
        File(dir, "build.gradle.kts").appendText(
            "\ntasks.withType<Test>().configureEach { enabled = name == \"test\"; onlyIf { name == \"test\" } }\n",
        )
        commit(dir, "switches the others off")
        runner(dir, "test").build()

        val output = runner(dir, "test", *budget.toTypedArray(), "--rerun").build().output

        assertTrue(File(dir, "build/test-results/testYoriwakeIsolated/TEST-dev.sample.E2LaterTest.xml").isFile, output)
    }

    @Test
    fun `a build that ends up not running the isolated task fails and says so`(@TempDir dir: File) {
        sample(dir)
        File(dir, "build.gradle.kts").appendText(
            "\ngradle.taskGraph.whenReady { allTasks.filter { it.name == \"testYoriwakeIsolated\" }.forEach { it.enabled = false } }\n",
        )
        commit(dir, "switches it off late")
        runner(dir, "test").build()

        val output = runner(dir, "test", *budget.toTypedArray(), "--rerun").buildAndFail().output

        assertContains(output, "left test classes to :testYoriwakeIsolated, which did not run")
        // The list of failures is not complete either: the class it was to run may hold one.
        val run = File(mapDir(dir), "raw/last-run.json").readText()
        assertContains(run, "\"complete\": false")
        assertContains(run, ":testYoriwakeIsolated did not run")
    }

    @Test
    fun `a build that runs no test does not fail over classes an earlier one left out`(@TempDir dir: File) {
        recordedWithinBudget(dir, "-x", "testYoriwakeIsolated", "-x", "yoriwakeDecodeTest")

        val decoded = runner(dir, "yoriwakeDecodeTest", "-x", "test", *budget.toTypedArray()).build()

        assertFalse("left test classes to" in decoded.output, decoded.output)
    }

    @Test
    fun `configuring a test task makes no directory for it`(@TempDir dir: File) {
        sample(dir)

        runner(dir, "test", "--dry-run", *budget.toTypedArray()).build()

        assertFalse(File(dir, "build/tmp/test").exists())
    }

    @Test
    fun `classes left out stay owed until a recording ran every class`(@TempDir dir: File) {
        recordedWithinBudget(dir, "-x", "testYoriwakeIsolated")
        val owed = File(dir, "build/tmp/test/yoriwake-left-to-run")
        assertTrue(owed.isFile)
        // Killed as its first test starts: the classes of the build before are still owed.
        File(dir, "src/test/java/dev/sample/E0UnrelatedTest.java").run {
            writeText(readText().replace("Thread.sleep(500);", "if (new java.io.File(\"stop\").exists()) Runtime.getRuntime().halt(1); Thread.sleep(500);"))
        }
        commit(dir, "stops on demand")
        File(dir, "stop").writeText("")
        runner(dir, "test").buildAndFail()
        assertTrue(owed.isFile, "forgotten by a run that did not pass")

        File(dir, "stop").delete()
        runner(dir, "test").build()

        assertFalse(owed.exists())
    }

    @Test
    fun `a budgeted recording after clean isolates its pick`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test").build()

        val output = runner(dir, "clean", "test", *budget.toTypedArray()).build().output

        assertContains(output, "recording 1 test classes in their own JVM")
        assertTrue(File(dir, "build/test-results/testYoriwakeIsolated/TEST-dev.sample.E2LaterTest.xml").isFile, output)
    }

    @Test
    fun `a picked class that listed the test classes runs again for a new one`(@TempDir dir: File) {
        sample(dir)
        val later = File(dir, "src/test/java/dev/sample/E2LaterTest.java")
        later.writeText(
            later.readText().replace(
                "@Test void later1() throws Exception {",
                "@Test void later1() throws Exception { assertTrue(new java.io.File(\"build/classes/java/test/dev/sample\").list().length < 4, \"a class too many\");",
            ),
        )
        commit(dir, "counts the test classes")
        runner(dir, "test").build()
        runner(dir, "test", *budget.toTypedArray(), "--rerun").build()
        assertEquals(listOf("dev.sample.E2LaterTest"), picked(dir))
        build(dir, test("E4NewTest", "@Test void fresh() { assertEquals(1, new Other().one()); }"))
        git(dir, "add", ".")

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").buildAndFail().output

        assertContains(output, "E2LaterTest > later1() FAILED")
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "-Pyoriwake.strict"])
    fun `a selecting run over a budgeted map narrows, and is up to date until the environment differs`(strict: String, @TempDir dir: File) {
        val flags = listOf(strict).filter(String::isNotEmpty).toTypedArray()
        sample(dir)
        runner(dir, "test", *flags).build()
        runner(dir, "test", *budget.toTypedArray(), *flags, "--rerun").build()
        assertEquals(listOf("dev.sample.E2LaterTest"), picked(dir))
        File(dir, "src/main/java/dev/sample/Adder.java").writeText(
            "package dev.sample;\npublic class Adder { public int add(int a, int b) { return b + a; } }",
        )
        val select = arrayOf("test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *flags)
        val first = runner(dir, *select).build()
        assertEquals("narrowed", decisionNotes(dir)["outcome"], first.output)

        val again = runner(dir, *select).build()
        assertEquals(TaskOutcome.UP_TO_DATE, again.task(":test")?.outcome, again.output)

        val elsewhere = runner(dir, *select).withEnvironment(System.getenv() + ("TZ" to "Pacific/Chatham")).build()
        assertEquals(TaskOutcome.SUCCESS, elsewhere.task(":test")?.outcome, elsewhere.output)
    }

    @Test
    fun `another budget records again`(@TempDir dir: File) {
        recordedWithinBudget(dir)
        assertEquals(TaskOutcome.UP_TO_DATE, runner(dir, "test", *budget.toTypedArray()).build().task(":test")?.outcome)

        val wider = runner(dir, "test", "-Pyoriwake.isolatedCaptureBudget=100x", "-Pyoriwake.isolatedCaptureForks=1", secondTask).build()

        assertEquals(TaskOutcome.SUCCESS, wider.task(":test")?.outcome, wider.output)
    }

    @Test
    fun `a selecting run with a budget, and a recording without one, can be up to date`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test").build()
        assertEquals(TaskOutcome.UP_TO_DATE, runner(dir, "test").build().task(":test")?.outcome)
        val select = arrayOf("test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *budget.toTypedArray())
        repeat(2) { runner(dir, *select).build() }

        val again = runner(dir, *select).build()

        assertEquals(TaskOutcome.UP_TO_DATE, again.task(":test")?.outcome, again.output)
    }

    @Test
    fun `a budgeted recording with no map records shared`(@TempDir dir: File) {
        sample(dir)

        val output = runner(dir, "test", *budget.toTypedArray()).build().output

        assertContains(output, "has no map to rank test classes from yet")
        assertEquals(setOf("shared"), classesByMode(dir).keys)
        assertFalse(File(dir, "build/test-results/testYoriwakeIsolated").exists())
    }

    @Test
    fun `two budgeted recordings in a row keep the pick`(@TempDir dir: File) {
        // A budget every class but the one the test task keeps fits, so the second pick has no
        // shared JVM left to rank them in.
        sample(dir)
        runner(dir, "test").build()
        runner(dir, "test", "-Pyoriwake.isolatedCaptureBudget=100x", secondTask).build()
        val first = picked(dir)

        // Without the cache the decode sees the test task as its actions left it, the picked classes excluded.
        val output = runner(dir)
            .withArguments("test", "-Pyoriwake.isolatedCaptureBudget=100x", "--rerun", secondTask, "--no-configuration-cache", "--stacktrace", "--no-watch-fs")
            .build().output

        assertContains(first, "dev.sample.E2LaterTest")
        assertEquals(first, picked(dir))
        assertContains(output, "map updated")
        // Recorded again, each in its own JVM, not left out of the map.
        val alone = classesByMode(dir).getValue("isolated")
        first.forEach { assertContains(alone, setOf(it.removePrefix("dev.sample.")), "$it was not recorded alone") }
        val lines = File(mapDir(dir), "line-coverage.tsv").readText()
        assertFalse("#!partial" in lines, "the companion ran what the test task left to it:\n$lines")
    }

    /**
     * The sample and a fourth class, in a build that retries a failed test on every test task. The
     * class ranked first fails one test while `fail-once` is there, and deletes it.
     */
    private fun retryingSample(dir: File) {
        sample(dir)
        File(dir, "build.gradle.kts").writeText(
            orderedBuild.replace(
                "id(\"io.github.zeuspizza.yoriwake\")",
                "id(\"org.gradle.test-retry\") version \"1.6.6\"\n    id(\"io.github.zeuspizza.yoriwake\")",
            ) + "\n" + """
            tasks.withType<Test>().configureEach {
                systemProperty("fail.once", layout.projectDirectory.file("fail-once").asFile.absolutePath)
                retry { maxRetries.set(1) }
            }
            """.trimIndent(),
        )
        build(
            dir,
            test("E3LastTest", "@Test void last() { assertEquals(1, new Other().one()); }"),
            test(
                "E2LaterTest",
                "@Test void later() { assertFalse(new java.io.File(System.getProperty(\"fail.once\")).delete(), \"fails once\"); }",
            ),
        )
        File(dir, ".gitignore").appendText("\nfail-once\n")
        commit(dir, "retries")
    }

    @Test
    fun `a retry's round over the picked classes does not empty the next pick`(@TempDir dir: File) {
        retryingSample(dir)
        runner(dir, "test").build()
        File(dir, "fail-once").writeText("")
        val output = runner(dir, "test", "-Pyoriwake.isolatedCaptureBudget=100x", "-Pyoriwake.isolatedCaptureForks=1", secondTask).build().output
        assertEquals(3, picked(dir).size, output)
        assertFalse(File(dir, "fail-once").exists(), "no test failed: $output")

        // The round handed all three class files over again, a JVM each, for the one test it ran.
        val ran = rows(dir, AgentContract.POSITIONS_FILE).map { it[0] }.toSet()
        val alone = rows(dir, AgentContract.JVM_MODE_FILE).filter { it[1] == AgentContract.MODE_ISOLATED }.map { it[0] }.toSet()
        val idle = alone - ran
        assertEquals(2, idle.size, "isolated JVMs $alone, with tests $ran")

        // The same recording, at times this machine does not decide: 23 s under a budget of 2 x 10 s,
        // 10 of them the two JVMs that ran no test. Were those to come back whatever is kept, one class
        // would take more than 18 s, what a drop aims at.
        val classes = rows(dir, AgentContract.POSITIONS_FILE).groupBy({ it[0] }, { it[2].substringBefore("/[method:") })
        val jvmsOf = alone.filter { it in ran }.groupBy { classes.getValue(it).toSet() }
        rewrite(dir, "jvm-seconds.tsv") { (jvm, seconds) ->
            val own = jvmsOf.values.singleOrNull { jvm in it }?.let { 2.0 / it.size }
            listOf(jvm, if (jvm in idle) "5.0" else own?.toString() ?: seconds)
        }
        val fixed = mapOf(
            "budget" to "2.0", "shared-seconds" to "10.0", "overhead-seconds" to "0.0", "isolated-wall-seconds" to "17.0",
            "shared-wall-seconds" to "10.0", "budgeted-wall-seconds" to "23.0",
        )
        assertEquals(fixed.keys, listOf("isolated-pick", "recording-wall").flatMap { rows(dir, it) }.map { it[0] }.toSet() intersect fixed.keys)
        listOf("isolated-pick", "recording-wall").forEach { file ->
            rewrite(dir, file) { row -> fixed[row[0]]?.let { listOf(row[0], it) } ?: row }
        }
        val next = runner(dir, "test", "-Pyoriwake.isolatedCaptureBudget=2x", "--rerun", "-Pyoriwake.isolatedCaptureForks=1", secondTask).build().output

        assertContains(next, "recording 1 test classes in their own JVM")
    }

    /** Rewrites each row of the map's file [name] with [change]. */
    private fun rewrite(dir: File, name: String, change: (List<String>) -> List<String>) {
        val rows = rows(dir, name).map(change)
        File(mapDir(dir), name).writeText(rows.joinToString("") { it.joinToString("\t") + "\n" })
    }

    @Test
    fun `a reused configuration cache entry starts both tasks' tests with the variables of now, not of the build that stored it`(@TempDir dir: File) {
        sample(dir)
        listOf("E0UnrelatedTest" to "first()", "E1AdderTest" to "adds()", "E2LaterTest" to "later1()").forEach { (name, method) ->
            File(dir, "src/test/java/dev/sample/$name.java").apply {
                writeText(readText().replace("void $method throws Exception {", "void $method throws Exception { System.out.println(\"PIN=\" + System.getenv(\"PIN\") + System.getenv(\"YORIWAKE_FINGERPRINT_KEY\"));"))
            }
        }
        commit(dir, "print a variable")
        runner(dir, "test").build()
        // Without `--rerun`: a budgeted recording is never up to date, as what it left out may not have run.
        fun recorded(pin: String, key: String): String = runner(dir, "test", *budget.toTypedArray())
            .withEnvironment(System.getenv() + mapOf("PIN" to pin, "YORIWAKE_FINGERPRINT_KEY" to key)).build().output
        // Which classes run alone can differ between the recordings; each prints.
        fun printed(task: String) = File(dir, "build/test-results/$task").listFiles().orEmpty().filter { it.extension == "xml" }
            .flatMap { Regex("PIN=\\w+").findAll(it.readText()).map { found -> found.value } }

        recorded("old", "0123456789abcdef0123456789abcdef")
        File(dir, "build/test-results").deleteRecursively()
        val output = recorded("new", "fedcba9876543210fedcba9876543210")

        assertContains(output, "Reusing configuration cache")
        listOf("test", "testYoriwakeIsolated").forEach {
            assertEquals(setOf("PIN=newfedcba9876543210fedcba9876543210"), printed(it).toSet(), "$it\n$output")
        }
    }

    private fun recordedWithinTheTask(dir: File, vararg extra: String): BuildResult {
        sample(dir)
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", *within.toTypedArray(), *extra).build()
    }

    private val everyClass = names("E0UnrelatedTest", "E1AdderTest", "E2LaterTest")

    private fun wall(dir: File) = rows(dir, "recording-wall").associate { it[0] to it[1].toDouble() }

    @Test
    fun `the test task runs the picked class itself, in a JVM of its own, and no other task does`(@TempDir dir: File) {
        val recorded = recordedWithinTheTask(dir)

        assertContains(recorded.output, "recording 1 test classes in their own JVM")
        assertEquals(TaskOutcome.SKIPPED, recorded.task(":testYoriwakeIsolated")?.outcome, recorded.output)
        assertEquals(everyClass, ranTests(dir), recorded.output)
        assertEquals(
            mapOf("shared" to setOf(setOf("E0UnrelatedTest", "E1AdderTest")), "isolated" to setOf(setOf("E2LaterTest"))),
            classesByMode(dir),
        )
        // The test task's time holds the picked class's, and the stamp says so.
        val wall = wall(dir)
        val isolated = wall.getValue("isolated-wall-seconds")
        assertTrue(isolated > 0.5, "$wall")
        // Two classes of half a second each beside it.
        assertTrue(wall.getValue("budgeted-wall-seconds") >= isolated + 1.0, "$wall")
        assertTrue(rows(dir, "isolated-pick").any { it[0] == "in-test-task" })
        assertEquals(
            TaskOutcome.UP_TO_DATE, runner(dir, "test", *within.toTypedArray()).build().task(":test")?.outcome,
            "the classes are owed to a task that has nothing to run",
        )
    }

    @Test
    fun `a change that only the picked class's former JVM had met no longer selects it when the test task ran it`(@TempDir dir: File) {
        recordedWithinTheTask(dir)
        File(dir, "src/main/java/dev/sample/Adder.java").writeText(
            "package dev.sample;\npublic class Adder { public int add(int a, int b) { return b + a; } }",
        )

        assertEquals(names("E1AdderTest"), selecting(dir))
    }

    @Test
    fun `a coverage report made in a later build holds the picked class's coverage`(@TempDir dir: File) {
        sample(dir)
        // Only E2LaterTest runs this method.
        File(dir, "build.gradle.kts").appendText("\ntasks.jacocoTestReport { reports { xml.required = true } }\n")
        File(dir, "src/main/java/dev/sample/Late.java").writeText("package dev.sample;\npublic class Late { public int only() { return 7; } }")
        File(dir, "src/test/java/dev/sample/E2LaterTest.java").run {
            writeText(readText().replaceFirst("assertEquals(1, new Other().one());", "assertEquals(1, new Other().one()); assertEquals(7, new Late().only());"))
        }
        commit(dir, "a method one class covers")
        runner(dir, "test").build()
        val recorded = runner(dir, "test", *within.toTypedArray()).build()
        assertContains(recorded.output, "recording 1 test classes in their own JVM")
        assertEquals(listOf("dev.sample.E2LaterTest"), picked(dir))

        runner(dir, "jacocoTestReport", "-x", "test").build()

        val xml = File(dir, "build/reports/jacoco/test/jacocoTestReport.xml").readText()
        val only = xml.substringAfter("<method name=\"only\"").substringBefore("</method>")
        assertContains(only, "type=\"METHOD\" missed=\"0\" covered=\"1\"")
    }

    @Test
    fun `a picked class that fails, or whose JVM dies, fails the test task, which runs again on the next build`(@TempDir dir: File) {
        sample(dir)
        File(dir, "src/test/java/dev/sample/E2LaterTest.java").run {
            writeText(
                readText().replaceFirst(
                    "Thread.sleep",
                    "if (new java.io.File(\"break\").exists()) Runtime.getRuntime().halt(1); " +
                        "assertFalse(new java.io.File(\"fail\").exists(), \"told to\"); Thread.sleep",
                ),
            )
        }
        commit(dir, "a test that fails on demand")
        runner(dir, "test").build()
        for (how in listOf("fail", "break")) {
            File(dir, how).writeText("")

            repeat(2) {
                val red = runner(dir, "test", *within.toTypedArray()).buildAndFail()
                assertEquals(TaskOutcome.FAILED, red.task(":test")?.outcome, red.output)
                assertContains(red.output, if (how == "fail") "E2LaterTest > later1() FAILED" else "non-zero exit value 1")
            }
            assertTrue(File(dir, how).delete())
        }
        val green = runner(dir, "test", *within.toTypedArray()).build()

        assertEquals(TaskOutcome.SUCCESS, green.task(":test")?.outcome, green.output)
        assertEquals(everyClass, ranTests(dir), green.output)
    }

    @Test
    fun `a build that passes after a stop at its first failure has run the picked classes`(@TempDir dir: File) {
        sample(dir)
        File(dir, "build.gradle.kts").appendText("\ntasks.test { failFast = providers.gradleProperty(\"fast\").isPresent; ignoreFailures = true }\n")
        File(dir, "src/test/java/dev/sample/E0UnrelatedTest.java").run {
            writeText(readText().replaceFirst("Thread.sleep(500);", "assertFalse(new java.io.File(\"fail\").exists()); Thread.sleep(500);"))
        }
        commit(dir, "fails on demand")
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        File(dir, "fail").writeText("")

        val recorded = runner(dir, "test", *within.toTypedArray(), "-Pfast").build()

        assertContains(recorded.output, "in testYoriwakeIsolated (it stops at its first failure), the rest in shared JVMs")
        assertTrue(File(dir, "build/test-results/testYoriwakeIsolated/TEST-dev.sample.E2LaterTest.xml").isFile, recorded.output)
    }

    @Test
    fun `a test task with a time limit leaves its pick to a second task, and says why`(@TempDir dir: File) {
        sample(dir)
        File(dir, "build.gradle.kts").run {
            writeText("import java.time.Duration\n" + readText() + "\ntasks.test { timeout = Duration.ofMinutes(5) }\n")
        }
        commit(dir, "limits the time")
        runner(dir, "test").build()

        val recorded = runner(dir, "test", *within.toTypedArray()).build()

        assertContains(recorded.output, "in testYoriwakeIsolated (the build limits how long it may take), the rest in shared JVMs")
        assertEquals(TaskOutcome.SUCCESS, recorded.task(":testYoriwakeIsolated")?.outcome, recorded.output)
    }

    @Test
    fun `a debugger the build adds as the test task runs keeps every class in shared JVMs`(@TempDir dir: File) {
        sample(dir)
        File(dir, "build.gradle.kts").appendText(
            """

            tasks.test {
                val debugged = providers.gradleProperty("debugged")
                doFirst { if (debugged.isPresent) (this as Test).jvmArgs("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=0") }
            }
            """.trimIndent(),
        )
        commit(dir, "a debugger on demand")
        runner(dir, "test").build()

        val output = runner(dir, "test", *within.toTypedArray(), "-Pdebugged", "--info").build().output

        assertContains(output, "every class in shared JVMs, as the picked ones could not be set apart")
        assertEquals(setOf("shared"), classesByMode(dir).keys, output)
        assertEquals(emptyList(), picked(dir))
        // The next one picks from scratch, as if this had been a recording without a budget.
        assertContains(runner(dir, "test", *within.toTypedArray(), "--rerun").build().output, "recording 1 test classes in their own JVM")
    }

    @Test
    fun `a TestNG task that runs suite files isolates no class`(@TempDir dir: File) {
        fun source(name: String) = "src/test/java/dev/sample/$name.java" to
            "package dev.sample;\npublic class $name { @org.testng.annotations.Test public void runs() { new Other().one(); } }"
        build(
            dir,
            "build.gradle.kts" to """
                plugins { java; jacoco; id("io.github.zeuspizza.yoriwake") }
                repositories { mavenCentral() }
                dependencies { testImplementation("org.testng:testng:7.10.2") }
                tasks.test { useTestNG { suites("suite.xml") } }
            """.trimIndent(),
            "suite.xml" to "<suite name=\"all\"><test name=\"one\"><classes><class name=\"dev.sample.ATest\"/><class name=\"dev.sample.BTest\"/></classes></test></suite>",
            main("Other", "public class Other { public int one() { return 1; } }"), source("ATest"), source("BTest"),
        )
        committed(dir)
        runner(dir, "test").build()

        val output = runner(dir, "test", "-Pyoriwake.isolatedCaptureBudget=100x").build().output

        assertContains(output, "isolates no class, as TestNG suites name the tests that run here")
    }

    @Test
    fun `a retry repeats a picked class's failed test, and one that keeps failing fails the build`(@TempDir dir: File) {
        retryingSample(dir)
        runner(dir, "test").build()
        val all = listOf("-Pyoriwake.isolatedCaptureBudget=100x", "-Pyoriwake.isolatedCaptureForks=1", "--rerun")
        File(dir, "fail-once").writeText("")

        val passed = runner(dir, "test", *all.toTypedArray()).build().output

        assertFalse(File(dir, "fail-once").exists(), "no test failed: $passed")
        assertContains(passed, "recording 3 test classes in their own JVM")
        // One JVM for each of the four classes, the one not picked included, and one for the test repeated.
        assertEquals(5, rows(dir, AgentContract.JVM_MODE_FILE).size, passed)
        File(dir, "src/test/java/dev/sample/E2LaterTest.java").run { writeText(readText().replace("@Test void later() {", "@Test void later() { fail(\"always\");")) }

        val red = runner(dir, "test", *all.toTypedArray()).buildAndFail().output

        assertContains(red, "E2LaterTest > later() FAILED")
        assertContains(red, "There were failing tests")
    }

    @Test
    fun `a picked class's nested classes run once each within the test task`(@TempDir dir: File) {
        nestedSample(dir)
        runner(dir, "test").build()
        val shared = recordedTests(dir)

        val output = runner(dir, "test", *within.toTypedArray()).build().output

        assertEquals(setOf(setOf("E2LaterTest"), setOf("E2LaterTest\$Static")), classesByMode(dir)["isolated"], output)
        assertEquals(shared, recordedTests(dir))
    }

    @Test
    fun `a JUnit 4 test task runs its pick itself`(@TempDir dir: File) {
        val classes = listOf("A" to 1, "B" to 1, "C" to 3).map { (name, tests) ->
            "src/test/java/dev/sample/${name}Test.java" to "package dev.sample;\npublic class ${name}Test {\n" +
                (1..tests).joinToString("\n") { "@org.junit.Test public void t$it() throws Exception { Thread.sleep(200); new $name().one(); }" } + "\n}"
        }
        val mains = listOf("A", "B", "C").map { main(it, "public class $it { public int one() { return 1; } }") }
        build(
            dir,
            "build.gradle.kts" to """
                plugins { java; jacoco; id("io.github.zeuspizza.yoriwake") }
                repositories { mavenCentral() }
                dependencies { testImplementation("junit:junit:4.13.2") }
                tasks.test { useJUnit() }
            """.trimIndent(),
            *(classes + mains).toTypedArray(),
        )
        committed(dir)
        runner(dir, "test").build()
        val shared = recordedTests(dir)

        val recorded = runner(dir, "test", "-Pyoriwake.isolatedCaptureBudget=100x").build()

        assertEquals(TaskOutcome.SKIPPED, recorded.task(":testYoriwakeIsolated")?.outcome, recorded.output)
        assertEquals(names("ATest", "BTest", "CTest"), ranTests(dir))
        // The third class is left to the shared JVM, where it runs alone.
        assertContains(recorded.output, "recording 2 test classes in their own JVM")
        assertEquals(3, rows(dir, AgentContract.JVM_MODE_FILE).size, recorded.output)
        assertEquals(shared, recordedTests(dir))
    }

    @Test
    fun `classes an earlier build left to the second task are owed no more once the test task ran them`(@TempDir dir: File) {
        recordedWithinBudget(dir, "-x", "testYoriwakeIsolated")
        val owed = File(dir, "build/tmp/test/yoriwake-left-to-run")
        assertTrue(owed.isFile)

        val output = runner(dir, "test", *within.toTypedArray()).build().output

        assertContains(output, "recording 1 test classes in their own JVM")
        assertFalse(owed.exists(), output)
    }

    @Test
    fun `a reused configuration cache entry runs the pick within the test task again`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test").build()
        // Every class but the one the task keeps fits, so no recording moves the pick.
        val all = arrayOf("test", "-Pyoriwake.isolatedCaptureBudget=100x", "-Pyoriwake.isolatedCaptureForks=1", "--rerun")

        repeat(2) {
            val output = runner(dir, *all).build().output

            if (it == 1) assertContains(output, "Reusing configuration cache")
            assertContains(output, "recording 2 test classes in their own JVM")
            assertEquals(3, rows(dir, AgentContract.JVM_MODE_FILE).size, output)
        }
    }
}
