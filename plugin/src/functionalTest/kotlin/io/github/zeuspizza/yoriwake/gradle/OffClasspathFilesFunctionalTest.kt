package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A sibling module's file that reaches the tested project's tests although the sibling is not on
 * its classpath: handed to the test JVM by path, built by a task the test task depends on,
 * configuring the tested project, or named by a script the tested project reads. Each keeps its
 * edits, and the change in each breaks the test that reads it, so a skip is a passing build and a
 * run is a failing one.
 */
class OffClasspathFilesFunctionalTest : FunctionalTestSupport() {

    /**
     * The root project, with [rootScript], beside a sibling `beta` and [files]; committed and
     * captured. [edit] then changes the working tree, and the selecting run that follows must fail.
     */
    private fun selectingFails(
        dir: File,
        rootScript: String,
        vararg files: Pair<String, String>,
        edit: (File) -> Unit,
    ): String {
        build(
            dir,
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n",
            "build.gradle.kts" to rootScript,
            "beta/build.gradle.kts" to "plugins { java }\n",
            oneClass, oneTest, *files,
        )
        committed(dir)
        runner(dir, "test").build()
        edit(dir)
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").buildAndFail().output
    }

    /** [minimalBuild] with [extra] inside the test task's block. */
    private fun rootBuild(extra: String = "") =
        minimalBuild.replace("tasks.test { useJUnitPlatform() }", "tasks.test {\n    useJUnitPlatform()\n    $extra\n}")

    /** A test reading the first file under a directory it walks whose name ends in `.fixture`, as `3`. */
    private fun walkingTest(root: String) = "src/test/java/dev/sample/FixtureTest.java" to """
        package dev.sample;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import java.nio.file.Paths;
        import java.util.stream.Stream;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class FixtureTest {
            @Test void maxIsThree() throws Exception {
                try (Stream<Path> files = Files.walk(Paths.get($root))) {
                    Path found = files.filter(p -> p.toString().endsWith(".fixture")).findFirst().get();
                    assertEquals("3", Files.readString(found).trim());
                }
            }
        }
    """.trimIndent()

    // Under no resource directory, so no build step copies it and a walk finds this one alone.
    private val maxFixture = "beta/src/fixtures/limits/max.fixture" to "3"

    private fun changeMax(dir: File) = File(dir, maxFixture.first).writeText("4")

    private fun assertForcedAndFailed(output: String, dir: File, failed: String) {
        assertContains(output, "$failed FAILED")
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
    }

    /** A sibling's script edit is judged by its effect on the test task, which names what differs. */
    private fun assertChangedInputsAndFailed(output: String, dir: File, failed: String) {
        assertContains(output, "$failed FAILED")
        assertEquals("build-edit-inputs-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    /**
     * The sibling's script hands the test its directory in an environment variable, and the test
     * walks it: no class names the file, and the tested project's scripts name no sibling.
     */
    @Test
    fun `a sibling's resource a test walks to from the directory its environment hands it forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir, rootBuild(),
            "beta/build.gradle.kts" to "plugins { java }\n" +
                "rootProject.tasks.withType<Test>().configureEach { environment(\"FIXTURE_HOME\", projectDir.absolutePath) }\n",
            maxFixture, walkingTest("System.getenv(\"FIXTURE_HOME\")"),
        ) { changeMax(it) }

        assertForcedAndFailed(output, dir, "FixtureTest > maxIsThree()")
    }

    @Test
    fun `explain counts a sibling's file by the directory a variable names now, not the one it named when its entry was stored`(@TempDir dir: File) {
        build(
            dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n", "build.gradle.kts" to rootBuild(),
            "beta/build.gradle.kts" to "plugins { java }\n", oneClass, oneTest, maxFixture,
        )
        committed(dir)
        runner(dir, "test").build()
        changeMax(dir)
        fun explained(home: File) = runner(dir, "yoriwakeExplainTest", "--configuration-cache", "-Pyoriwake.base=HEAD")
            .withEnvironment(System.getenv() + ("FIXTURE_HOME" to home.canonicalPath)).build().output

        val elsewhere = explained(File(dir.parentFile, "elsewhere"))
        assertFalse("would run everything" in elsewhere, elsewhere)
        val there = explained(File(dir, "beta"))
        assertContains(there, "Configuration cache entry reused")
        assertContains(there, "would run everything")
    }

    @Test
    fun `a sibling's resource a test walks to from the directory a system property hands it forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir, rootBuild(),
            "beta/build.gradle.kts" to "plugins { java }\n" +
                "rootProject.tasks.withType<Test>().configureEach { systemProperty(\"fixtures\", file(\"src/fixtures\").absolutePath) }\n",
            maxFixture, walkingTest("System.getProperty(\"fixtures\")"),
        ) { changeMax(it) }

        assertForcedAndFailed(output, dir, "FixtureTest > maxIsThree()")
    }

    /**
     * The change set is made before the build's own `doFirst` runs, and no script of the tested project
     * names `beta`: only the look right before the test JVM starts sees the path.
     */
    @Test
    fun `a path to a sibling that only a doFirst of the test task hands over forces the run`(@TempDir root: File) {
        class Shape(
            val name: String, val beta: String = "", val own: String = "", val test: String = "System.getProperty(\"fixtures\")",
            val changed: String = maxFixture.first,
        )
        fun late(set: String) = "plugins { java }\nrootProject.tasks.withType<Test>().configureEach { val at = file(\"src/fixtures\").path; doFirst { this as Test; $set } }\n"
        val property = "systemProperty(\"fixtures\", at)"
        val missed = listOf(
            Shape("system property", late(property)),
            Shape("environment", late("environment(\"FIXTURE_HOME\", at)"), test = "System.getenv(\"FIXTURE_HOME\")"),
            Shape("argument", late("jvmArgs(\"-Dfixtures=\" + at)")),
            Shape("one file", late(property).replace("src/fixtures", maxFixture.first.removePrefix("beta/"))),
            Shape("a source", late(property).replace("src/fixtures", "src/main"), changed = "beta/src/main/java/dev/beta/Max.java"),
            // The tested project's script names the module here, which keeps its other files but no class source.
            Shape("a source, its module named", own = "val at = project(\":beta\").file(\"src/main\").path; doFirst { this as Test; $property }", changed = "beta/src/main/java/dev/beta/Max.java"),
            Shape("a loop", own = "val at = rootProject.subprojects.map { it.file(\"src/fixtures\").path }.first(); doFirst { this as Test; $property }"),
        ).mapNotNull { shape ->
            val dir = File(root, shape.name).apply { mkdirs() }
            build(
                dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n", "build.gradle.kts" to rootBuild(shape.own),
                "beta/build.gradle.kts" to shape.beta.ifEmpty { "plugins { java }\n" }, shape.changed to "3", oneClass, oneTest,
                walkingTest(shape.test).let { (path, text) -> path to text.replace("p.toString().endsWith(\".fixture\")", "Files.isRegularFile(p)") },
            )
            committed(dir)
            runner(dir, ":test").build()
            File(dir, shape.changed).writeText("4")
            listOf("first", "second").mapNotNull { step ->
                File(dir, "build/test-results").deleteRecursively()
                val output = runner(dir, ":test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output
                val said = "hand the test JVM a path in or above beta, and this run had left out changed files there (${shape.changed})" in output
                if ("FixtureTest > maxIsThree() FAILED" in output && said && decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE] == "path-handed-late") null
                else "${shape.name}, $step run:\n$output"
            }.firstOrNull()
        }
        assertEquals(emptyList(), missed)
    }

    /** Each hands over a path in the tested project itself, where a link into `beta` lies. */
    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "a link needs a right there")
    fun `a link into a sibling the test task hands over forces the run`(@TempDir root: File) {
        class Shape(val name: String, val own: String = "", val beta: String = "", val committed: String? = null, val changed: String = maxFixture.first)
        fun making(link: String, target: String) =
            "Files.createDirectories($link.parentFile.toPath()); if (!$link.exists()) Files.createSymbolicLink($link.toPath(), $target.toPath())"
        val source = "beta/src/main/java/dev/beta/Max.java"
        val missed = listOf(
            Shape("committed", own = "systemProperty(\"fixtures\", file(\"shared\").path)", committed = "beta/src/fixtures"),
            Shape("committed, a source", own = "systemProperty(\"fixtures\", file(\"shared/java\").path)", committed = "beta/src/main", changed = source),
            Shape(
                "made by an earlier task",
                beta = "val link = tasks.register(\"link\") { val at = file(\"src/fixtures\"); val linked = rootProject.file(\"build/linked\"); doLast { ${making("linked", "at")} } }\n" +
                    "rootProject.tasks.withType<Test>().configureEach { mustRunAfter(link); systemProperty(\"fixtures\", rootProject.file(\"build/linked\").path) }\n",
            ),
            Shape(
                "made by a doFirst",
                beta = "rootProject.tasks.withType<Test>().configureEach { val at = file(\"src/fixtures\"); val late = rootProject.file(\"build/late\")\n" +
                    "doFirst { this as Test; ${making("late", "at")}; systemProperty(\"fixtures\", late.path) } }\n",
            ),
        ).mapNotNull { shape ->
            val dir = File(root, shape.name).apply { mkdirs() }
            shape.committed?.let { Files.createSymbolicLink(File(dir, "shared").toPath(), Path.of(it)) }
            build(
                dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n", "build.gradle.kts" to rootBuild(shape.own),
                "beta/build.gradle.kts" to "import java.nio.file.Files\nplugins { java }\n${shape.beta}", shape.changed to "3", oneClass, oneTest,
                walkingTest("System.getProperty(\"fixtures\")").let { (path, text) ->
                    path to text.replace("p.toString().endsWith(\".fixture\")", "Files.isRegularFile(p)")
                        .replace("Paths.get(System.getProperty(\"fixtures\"))", "Paths.get(System.getProperty(\"fixtures\")).toRealPath()")
                },
            )
            committed(dir)
            val tasks = if ("register(\"link\")" in shape.beta) arrayOf(":beta:link", ":test") else arrayOf(":test")
            runner(dir, *tasks).build()
            File(dir, shape.changed).writeText("4")
            File(dir, "build/test-results").deleteRecursively()
            val output = runner(dir, *tasks, "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output
            // One made as the test starts is seen by the last look alone, each other by the change set.
            val seen = decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE] == if (shape.name == "made by a doFirst") "path-handed-late" else null
            if ("FixtureTest > maxIsThree() FAILED" in output && seen) null else "${shape.name}:\n$output"
        }
        assertEquals(emptyList(), missed)
    }

    /**
     * What keeps such a source is no input of the task: the first edit runs the test and passes, and Gradle must not take
     * that result for the second's. An edit the run left out, and no edit at all, leave the task up to date.
     */
    @Test
    fun `a second edit of a sibling's class source the tests read as text runs them again`(@TempDir root: File) {
        val source = "beta/src/main/java/dev/beta/Max.java"
        fun text(n: Int, comment: String = "") = "package dev.beta;\nclass Max { int n = $n; }$comment\n"
        val property = "System.getProperty(\"sources\")"
        class Shape(val name: String, val beta: String = "", val own: String = "", val read: String = property, val changed: String = source, val runs: Boolean = true, val beside: String? = null)
        val handed = "systemProperty(\"sources\", at)"
        val joined = "String.join(\"/\", \"beta\", \"src\", \"main\")"
        fun byBeta(action: String) = "rootProject.tasks.withType<Test>().configureEach { val at = file(\"src\").path; $action }\n"
        val wrong = listOf(
            Shape("handed over", byBeta(handed)),
            Shape("handed over by a doFirst", byBeta("doFirst { this as Test; $handed }")),
            // Every test runs for the other file, and nobody asks what reads the source.
            Shape("put together, beside a change that runs every test", read = joined, beside = "notes.dat"),
            Shape("put together, beside one every test is declared to depend on", own = "\nyoriwake { dependsOn(\"test\", \"docs/**\") }\n", read = joined, beside = "docs/notes.md"),
            Shape("handed over by a doFirst, beside a change that runs every test", byBeta("doFirst { this as Test; $handed }"), beside = "notes.dat"),
            Shape("named by the class", read = "\"beta/src/main/java/dev/beta/Max.java\""),
            Shape("a test source of a dependency", byBeta(handed), "\ndependencies { testImplementation(project(\":beta\")) }\n", changed = "beta/src/test/java/dev/beta/Max.java"),
            Shape("a dependency's, its text handed over", byBeta(handed), "\ndependencies { testImplementation(project(\":beta\")) }\n"),
            Shape("read by nothing", byBeta("systemProperty(\"sources\", rootProject.file(\"src/main\").path)"), runs = false),
            Shape("in a directory of beta's with a src of its own", byBeta(handed.replace("at)", "file(\"tools\").path)")), changed = "beta/tools/src/main/java/dev/beta/Max.java"),
        ).mapNotNull { shape ->
            val dir = File(root, shape.name).apply { mkdirs() }
            build(
                dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n", "build.gradle.kts" to rootBuild() + shape.own,
                "beta/build.gradle.kts" to "plugins { java }\n${shape.beta}", oneClass, oneTest, shape.changed to text(3),
                "src/test/java/dev/sample/TextTest.java" to """
                    package dev.sample;
                    import java.nio.file.*;
                    class TextTest {
                        @org.junit.jupiter.api.Test void isThree() throws Exception {
                            try (var files = Files.walk(Path.of(${shape.read}))) {
                                for (Path file : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator)
                                    org.junit.jupiter.api.Assertions.assertFalse(Files.readString(file).contains("n = 4"));
                            }
                        }
                    }
                """.trimIndent(),
            )
            shape.beside?.let { write(dir, it to "1") }
            committed(dir)
            runner(dir, ":test").build()
            shape.beside?.let { File(dir, it).writeText("2") }
            fun outcome(content: String): Pair<TaskOutcome?, String> {
                File(dir, shape.changed).writeText(content)
                return runner(dir, ":test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().let { it.task(":test")?.outcome to it.output }
            }
            val steps = listOf(
                outcome(text(3, " // one")) to setOf(TaskOutcome.SUCCESS),
                outcome(text(3, " // one")) to setOf(TaskOutcome.UP_TO_DATE),
                outcome(text(3, " // two")) to setOf(if (shape.runs) TaskOutcome.SUCCESS else TaskOutcome.UP_TO_DATE),
                outcome(text(3, " // one")) to setOf(if (shape.runs) TaskOutcome.SUCCESS else TaskOutcome.UP_TO_DATE),
            ) + if (!shape.runs) emptyList() else listOf(outcome(text(4)) to setOf(TaskOutcome.FAILED))
            steps.withIndex().firstOrNull { (_, step) -> step.first.first !in step.second }
                ?.let { (at, step) -> "${shape.name}, step ${at + 1}: ${step.first.first}\n${step.first.second}" }
        }
        assertEquals(emptyList(), wrong)
    }

    /**
     * Nothing links these tests to the source, its path put together as they run: each runs for another reason, but for
     * the one of `idle`, which does not run. Without the setting every task is up to date after the second edit, and
     * turning it on runs them.
     */
    @Test
    fun `under secondEditStrict a second edit of a source a test reads runs the test again, whatever the test ran for`(@TempDir root: File) {
        val source = "beta/src/main/java/dev/beta/Max.java"
        fun text(n: Int) = "package dev.beta;\nclass Max { int n = $n; }\n"
        fun reader(annotations: String = "", covers: Boolean = true, refused: String = "4") = """
            package ${if (covers) "dev.sample" else "elsewhere"};
            import java.nio.file.*;
            class TextTest {
                $annotations @org.junit.jupiter.api.Test void reads() throws Exception {
                    ${if (covers) "new Alpha().twice(1);" else ""}
                    String held = Files.readString(Path.of(String.join("/", "..", "beta", "src", "main", "java", "dev", "beta", "Max.java")));
                    if (held.matches("(?s).*n = [$refused];.*")) throw new AssertionError(held);
                }
            }
        """.trimIndent()
        val test = "src/test/java/dev/sample/TextTest.java"
        // A test alone, in a package of no module's classes: its row in the map covers no class.
        val bare = "uncovered"
        val modules = mapOf(
            bare to reader(covers = false), "pinned" to reader(), "tagged" to reader("@org.junit.jupiter.api.Tag(\"yoriwake-always-run\")"),
            "failed" to reader(refused = "45"), "added" to null, "selected" to reader(), "idle" to reader(),
        )
        val strict = "-Pyoriwake.secondEditStrict"
        val wrong = listOf(emptyList(), listOf(strict), listOf(strict, "--build-cache")).flatMap { flags ->
            val dir = File(root, "build${flags.size}").apply { mkdirs() }
            build(
                dir, source to text(5), "beta/build.gradle.kts" to "plugins { java }\n",
                *modules.flatMap { (name, reads) ->
                    listOfNotNull(
                        "$name/build.gradle.kts" to minimalBuild + if (name == "pinned") "\nyoriwake { alwaysRun.add(\"*TextTest*\") }\n" else "",
                        reads?.let { "$name/${if (name == bare) test.replace("dev/sample", "elsewhere") else test}" to it },
                    ) + if (name == bare) emptyList() else listOf("$name/${oneClass.first}" to oneClass.second, "$name/${oneTest.first}" to oneTest.second)
                }.toTypedArray(),
            )
            File(dir, "settings.gradle.kts").writeText(
                "rootProject.name = \"sample\"\ninclude(\"beta\", ${modules.keys.joinToString { "\"$it\"" }})\n" +
                    "buildCache { local { directory = rootDir.resolveSibling(rootDir.name + \"-cache\") } }\n",
            )
            committed(dir)
            val tasks = modules.keys.map { ":$it:test" }.toTypedArray()
            fun outcomes(vararg options: String) = runner(dir, *tasks, "--continue", *flags.toTypedArray(), *options).run()
                .let { run -> modules.keys.associateWith { run.task(":$it:test")?.outcome } }
            assertEquals(modules.keys.associateWith { if (it == "failed") TaskOutcome.FAILED else TaskOutcome.SUCCESS }, outcomes())
            if (flags.isEmpty()) {
                runner(dir, *modules.keys.map { ":$it:yoriwakeDoctorTest" }.toTypedArray()).build()
                val maps = File(dir, ".gradle/yoriwake").listFiles().orEmpty()
                listOf(
                    "uncovered" to "1 recorded test(s) run whatever changed", "failed" to "1 recorded test(s) run whatever changed",
                    "pinned" to "[method:reads()] runs whatever changed", "tagged" to "holds the yoriwake-always-run tag",
                    "idle" to "read $source", "added" to null,
                ).forEach { (module, why) ->
                    val said = File(maps.single { it.name.startsWith("$module-test-") }, "doctor.json").readText()
                    assertEquals(why != null, "secondEditStrict closes a gap" in said, "$module\n$said")
                    if (why != null) assertContains(said, why)
                }
            }
            File(dir, "added/$test").writeText(reader())
            File(dir, "selected/${oneClass.first}").writeText(oneClass.second.replace("n * 2", "n + n"))
            listOf(
                3 to modules.keys.associateWith { TaskOutcome.SUCCESS }, 3 to modules.keys.associateWith { TaskOutcome.UP_TO_DATE },
                4 to modules.keys.associateWith { if (it == "idle" || flags.isEmpty()) TaskOutcome.UP_TO_DATE else TaskOutcome.FAILED },
                4 to modules.keys.associateWith { if (it != "idle") TaskOutcome.FAILED else if (flags.isEmpty()) TaskOutcome.SUCCESS else TaskOutcome.UP_TO_DATE },
            ).flatMapIndexed { at, (n, expected) ->
                File(dir, source).writeText(text(n))
                outcomes("-Pyoriwake.select", "-Pyoriwake.base=HEAD", *listOfNotNull(strict.takeIf { at == 3 && it !in flags }).toTypedArray()).filter { (name, outcome) -> outcome != expected[name] }
                    .map { (name, outcome) -> "$flags, step ${at + 1}, $name: $outcome" }
            }
        }
        assertEquals(emptyList(), wrong)
    }

    /** An action of the build's stops the run between the two edits, and Gradle keeps the result of the one before it. */
    @Test
    fun `under secondEditStrict a second edit of a source a test reads runs it again after a run that stopped before its tests`(@TempDir dir: File) {
        val source = "beta/src/main/java/dev/beta/Max.java"
        fun text(n: Int) = "package dev.beta;\nclass Max { int n = $n; }\n"
        build(
            dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n", "beta/build.gradle.kts" to "plugins { java }\n",
            "build.gradle.kts" to rootBuild("val stop = layout.buildDirectory.file(\"stop\")\n    doFirst { check(!stop.get().asFile.exists()) }"),
            oneClass, oneTest, source to text(3),
            "src/test/java/dev/sample/TextTest.java" to """
                package dev.sample;
                import java.nio.file.*;
                class TextTest {
                    @org.junit.jupiter.api.Test void reads() throws Exception {
                        new Alpha().twice(1);
                        if (Files.readString(Path.of(String.join("/", "beta", "src", "main", "java", "dev", "beta", "Max.java"))).contains("n = 4")) throw new AssertionError();
                    }
                }
            """.trimIndent(),
        )
        committed(dir)
        runner(dir, ":test").build()
        // The test runs for its own module's class, which it covers.
        fun outcome(n: Int, twice: String): TaskOutcome? {
            File(dir, source).writeText(text(n))
            File(dir, oneClass.first).writeText(oneClass.second.replace("n * 2", twice))
            return runner(dir, ":test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.secondEditStrict").run().task(":test")?.outcome
        }
        val stop = File(dir, "build/stop")

        assertEquals(TaskOutcome.SUCCESS, outcome(2, "n + n"))
        stop.writeText("")
        assertEquals(TaskOutcome.FAILED, outcome(2, "2 * n"))
        stop.delete()
        assertEquals(TaskOutcome.FAILED, outcome(4, "n + n"))
    }

    /**
     * The root project, whose test fails over `n = 4` of beta's source and reads it only with `-Phand`, which hands it
     * over and has the run refused: it then counts every source, and without it leaves the source out. In optimistic mode
     * such a run records no map, which would be another reason to run again. A file `build/stop` stops a run before its tests.
     */
    private fun handedOnDemand(dir: File): (n: Int, options: List<String>) -> TaskOutcome? {
        val source = "beta/src/main/java/dev/beta/Max.java"
        fun text(n: Int) = "package dev.beta;\nclass Max { int n = $n; }\n"
        val (path, test) = walkingTest("System.getProperty(\"sources\", \"src/main\")")
        build(
            dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\nbuildCache { local { directory = rootDir.resolveSibling(rootDir.name + \"-cache\") } }\n",
            "build.gradle.kts" to rootBuild("val stop = layout.buildDirectory.file(\"stop\")\n    doFirst { check(!stop.get().asFile.exists()) }"),
            "beta/build.gradle.kts" to "plugins { java }\nif (hasProperty(\"hand\")) rootProject.tasks.withType<Test>().configureEach { systemProperty(\"sources\", file(\"src/main\").path) }\n",
            oneClass, oneTest, source to text(3),
            path to test.replace("p.toString().endsWith(\".fixture\")", "Files.isRegularFile(p)").replace("try (Stream", "new Alpha().twice(1); try (Stream")
                .replace("assertEquals(\"3\", Files.readString(found).trim())", "assertEquals(false, Files.readString(found).contains(\"n = 4\"))"),
        )
        committed(dir)
        runner(dir, ":test").build()
        return { n, options ->
            File(dir, source).writeText(text(n))
            runner(dir, ":test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.mode=optimistic", *options.toTypedArray()).run().task(":test")?.outcome
        }
    }

    @Test
    fun `a run that stopped before its tests leaves what the run before it counted`(@TempDir root: File) {
        val dir = File(root, "build").apply { mkdirs() }
        val outcome = handedOnDemand(dir)
        val stop = File(dir, "build/stop")

        assertEquals(TaskOutcome.SUCCESS, outcome(2, listOf("-Phand")))
        stop.writeText("")
        assertEquals(TaskOutcome.FAILED, outcome(2, emptyList()))
        stop.delete()
        assertEquals(TaskOutcome.FAILED, outcome(4, listOf("-Phand")))
    }

    /** The second run leaves the source out, and its note would stand beside the first one's result, which counted it. */
    @Test
    fun `a result from the build cache stands beside no note of another run`(@TempDir root: File) {
        val outcome = handedOnDemand(File(root, "build").apply { mkdirs() })
        val handed = listOf("--build-cache", "-Phand")

        assertEquals(
            listOf(TaskOutcome.SUCCESS, TaskOutcome.SUCCESS, TaskOutcome.SUCCESS, TaskOutcome.FAILED),
            listOf(outcome(2, handed), outcome(2, listOf("--build-cache")), outcome(2, handed), outcome(4, handed)),
        )
    }

    @Test
    fun `a task whose results are gone comes from the build cache though its last run left a source out`(@TempDir root: File) {
        val dir = File(root, "build").apply { mkdirs() }
        val outcome = handedOnDemand(dir)
        val cached = listOf("--build-cache")

        assertEquals(TaskOutcome.SUCCESS, outcome(2, cached))
        File(dir, "build").deleteRecursively()
        assertEquals(TaskOutcome.FROM_CACHE, outcome(2, cached))
    }

    /**
     * A clean checkout with the build cache on, where yoriwake looks before the run whether a test starts: a listener of
     * the build's and a JUnit it does not know keep it from telling, a property of an argument provider does not.
     */
    @Test
    fun `under secondEditStrict a second edit counts whatever keeps yoriwake from telling that no test runs`(@TempDir root: File) {
        val source = "beta/src/main/java/dev/beta/Max.java"
        fun text(n: Int) = "package dev.beta;\nclass Max { int n = $n; }\n"
        val reads = """
            package dev.sample;
            import java.nio.file.*;
            class TextTest {
                @org.junit.jupiter.api.Test void reads() throws Exception {
                    new Alpha().twice(1);
                    if (Files.readString(Path.of(String.join("/", "..", "beta", "src", "main", "java", "dev", "beta", "Max.java"))).contains("n = 4")) throw new AssertionError();
                }
            }
        """.trimIndent()
        val kinds = mapOf(
            "listening" to minimalBuild + "\nclass Silent : TestListener {\n    override fun beforeSuite(suite: TestDescriptor) = Unit\n    override fun afterSuite(suite: TestDescriptor, result: TestResult) = Unit\n" +
                "    override fun beforeTest(testDescriptor: TestDescriptor) = Unit\n    override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) = Unit\n}\ntasks.test { addTestListener(Silent()) }\n",
            "foreign" to minimalBuild.replace("junit-bom:5.11.4", "junit-bom:5.10.2"),
            "provided" to minimalBuild + "\nclass Given : CommandLineArgumentProvider { override fun asArguments() = listOf(\"-Dgiven=1\") }\ntasks.test { jvmArgumentProviders.add(Given()) }\n",
        )
        val modules = kinds.flatMap { (kind, script) -> listOf("$kind-pinned" to "$script\nyoriwake { alwaysRun.add(\"*TextTest*\") }\n", "$kind-idle" to script) }.toMap()
        val wrong = listOf(emptyList(), listOf("-Pyoriwake.secondEditStrict")).flatMap { flags ->
            val dir = File(root, "build${flags.size}").apply { mkdirs() }
            build(
                dir, source to text(5), "beta/build.gradle.kts" to "plugins { java }\n",
                *modules.flatMap { (name, script) ->
                    listOf("$name/build.gradle.kts" to script, "$name/${oneClass.first}" to oneClass.second, "$name/${oneTest.first}" to oneTest.second, "$name/src/test/java/dev/sample/TextTest.java" to reads)
                }.toTypedArray(),
            )
            File(dir, "settings.gradle.kts").writeText(
                "rootProject.name = \"sample\"\ninclude(\"beta\", ${modules.keys.joinToString { "\"$it\"" }})\n" +
                    "buildCache { local { directory = rootDir.resolveSibling(rootDir.name + \"-cache\") } }\n",
            )
            committed(dir)
            val tasks = modules.keys.map { ":$it:test" }.toTypedArray()
            fun outcomes(vararg options: String) = runner(dir, *tasks, "--continue", "--build-cache", *options).run()
                .let { run -> modules.keys.associateWith { run.task(":$it:test")?.outcome } }
            assertEquals(modules.keys.associateWith { TaskOutcome.SUCCESS }, outcomes())
            fun cleaned() = modules.keys.forEach { File(dir, "$it/build").deleteRecursively() }
            fun selecting(n: Int): Map<String, TaskOutcome?> {
                File(dir, source).writeText(text(n))
                return outcomes("-Pyoriwake.select", "-Pyoriwake.base=HEAD", *flags.toTypedArray())
            }
            cleaned()
            selecting(3)
            // A task told to run no test executes once more, now that the checkout holds its result.
            selecting(3)
            val second = selecting(4)
            cleaned()
            val clean = selecting(4)
            modules.keys.flatMap { name ->
                val pinned = name.endsWith("-pinned")
                listOfNotNull(
                    second[name].takeIf { it != if (pinned && flags.isNotEmpty()) TaskOutcome.FAILED else TaskOutcome.UP_TO_DATE }?.let { "$flags, second edit, $name: $it" },
                    clean[name].takeIf { (it == TaskOutcome.FAILED) != pinned }?.let { "$flags, clean checkout, $name: $it" },
                )
            }
        }
        assertEquals(emptyList(), wrong)
    }

    /** A result from the build cache leaves no note: the last one is of a run that started nothing, and tells nothing of it. */
    @Test
    fun `under secondEditStrict a second edit of a source a test reads runs it again after a result from the build cache`(@TempDir root: File) {
        val dir = File(root, "build").apply { mkdirs() }
        val source = "beta/src/main/java/dev/beta/Max.java"
        fun text(n: Int) = "package dev.beta;\nclass Max { int n = $n; }\n"
        build(
            dir, "build.gradle.kts" to minimalBuild, "beta/build.gradle.kts" to "plugins { java }\n", oneClass, oneTest, source to text(3),
            "src/test/java/dev/sample/TextTest.java" to """
                package dev.sample;
                import java.nio.file.*;
                class TextTest {
                    @org.junit.jupiter.api.Test void reads() throws Exception {
                        new Alpha().twice(1);
                        if (Files.readString(Path.of(String.join("/", "beta", "src", "main", "java", "dev", "beta", "Max.java"))).contains("n = 4")) throw new AssertionError();
                    }
                }
            """.trimIndent(),
        )
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\ninclude(\"beta\")\nbuildCache { local { directory = rootDir.resolveSibling(\"cache\") } }\n")
        committed(dir)
        runner(dir, ":test").build()
        fun outcome(n: Int, vararg options: String): TaskOutcome? {
            File(dir, source).writeText(text(n))
            return runner(dir, ":test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.secondEditStrict", "--build-cache", *options).run().task(":test")?.outcome
        }
        val pinned = "-Pyoriwake.alwaysRun=*TextTest*"

        assertEquals(
            listOf(TaskOutcome.SUCCESS, TaskOutcome.SUCCESS, TaskOutcome.SUCCESS, TaskOutcome.FAILED),
            listOf(outcome(2, pinned), outcome(2), outcome(2, pinned), outcome(4, pinned)),
        )
    }

    /** The first edit selects nothing; the file going does, as the test listed its directory. */
    @Test
    fun `a source deleted after an edit runs the test that listed its directory`(@TempDir dir: File) {
        val source = "beta/src/main/java/dev/beta/Max.java"
        build(
            dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n", "build.gradle.kts" to minimalBuild,
            "beta/build.gradle.kts" to "plugins { java }\n", oneClass, oneTest, source to "package dev.beta;\nclass Max { int n = 3; }\n",
            // Keeps the package there, whose going would run the task by itself.
            "beta/src/main/java/dev/beta/Spare.java" to "package dev.beta;\nclass Spare {}\n",
            "src/test/java/dev/sample/ListTest.java" to """
                package dev.sample;
                import java.io.File;
                class ListTest {
                    @org.junit.jupiter.api.Test void finds() {
                        new Alpha().twice(1);
                        org.junit.jupiter.api.Assertions.assertEquals(2, new File(String.join("/", "beta", "src", "main", "java", "dev", "beta")).list().length);
                    }
                }
            """.trimIndent(),
        )
        committed(dir)
        runner(dir, ":test").build()
        fun outcome() = runner(dir, ":test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().task(":test")?.outcome

        File(dir, source).writeText("package dev.beta;\nclass Max { int n = 4; }\n")
        assertEquals(TaskOutcome.SUCCESS, outcome())
        assertEquals(emptySet(), ranTests(dir))
        File(dir, source).delete()
        assertEquals(TaskOutcome.FAILED, outcome())
    }

    /**
     * The run between the two edits is refused, as its tests start with another property, and so judges no source. In
     * optimistic mode it records no map either, which would be another reason to run again.
     */
    @Test
    fun `a second edit of a sibling's class source counts after a run that was refused for another reason`(@TempDir dir: File) {
        val source = "beta/src/main/java/dev/beta/Max.java"
        fun text(n: Int) = "package dev.beta;\nclass Max { int n = $n; }\n"
        val (path, test) = walkingTest("System.getProperty(\"sources\", \"src/main\")")
        build(
            dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n", "build.gradle.kts" to rootBuild(),
            "beta/build.gradle.kts" to "plugins { java }\nif (hasProperty(\"hand\")) rootProject.tasks.withType<Test>().configureEach { systemProperty(\"sources\", file(\"src/main\").path) }\n",
            oneClass, oneTest, source to text(3),
            path to test.replace("p.toString().endsWith(\".fixture\")", "Files.isRegularFile(p)")
                .replace("assertEquals(\"3\", Files.readString(found).trim())", "assertEquals(false, Files.readString(found).contains(\"n = 5\"))"),
        )
        committed(dir)
        runner(dir, ":test").build()
        fun outcome(n: Int, vararg options: String): TaskOutcome? {
            File(dir, source).writeText(text(n))
            return runner(dir, ":test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.mode=optimistic", *options).run().task(":test")?.outcome
        }

        assertEquals(TaskOutcome.SUCCESS, outcome(4))
        assertEquals(TaskOutcome.SUCCESS, outcome(4, "-Phand"))
        assertEquals(TaskOutcome.FAILED, outcome(5, "-Phand"))
    }

    /** The first edit runs the test and passes; Gradle must not take the second for no change of the task's. */
    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "a link needs a right there")
    fun `a second edit of a sibling's class source a tracked link gives the tested project runs its test again`(@TempDir root: File) {
        linkedSourceRunsTwice(File(root, "own"), "app/src/test/data", "../../../beta/src/main/java", "\"src/test/data\"")
        // In a third module, whose directory is what the build hands over.
        linkedSourceRunsTwice(
            File(root, "third"), "gamma/data/ext", "../../beta/src/main/java", "System.getProperty(\"data\")",
            "\ntasks.test { systemProperty(\"data\", file(\"../gamma/data/ext\").path) }\n",
        )
    }

    private fun linkedSourceRunsTwice(dir: File, link: String, target: String, read: String, script: String = "") {
        File(dir, link).parentFile.mkdirs()
        Files.createSymbolicLink(File(dir, link).toPath(), Path.of(target))
        fun source(n: Int, comment: String = "") = "package dev.beta;\nclass Max { int n = $n; }$comment\n"
        build(
            dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"app\", \"beta\", \"gamma\")\n", "build.gradle.kts" to "",
            "app/build.gradle.kts" to minimalBuild + script, "gamma/build.gradle.kts" to "", "beta/build.gradle.kts" to "plugins { java }\n",
            "app/src/main/java/dev/sample/Alpha.java" to oneClass.second, "beta/src/main/java/dev/beta/Max.java" to source(3),
            walkingTest(read).let { (path, text) ->
                "app/$path" to text.replace("p.toString().endsWith(\".fixture\")", "Files.isRegularFile(p)").replace("Paths.get($read)", "Paths.get($read).toRealPath()")
                    .replace("assertEquals(\"3\", Files.readString(found).trim())", "assertEquals(true, Files.readString(found).contains(\"n = 3\"))")
            },
        )
        committed(dir)
        runner(dir, ":app:test").build()
        fun selecting() = runner(dir, ":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output
        File(dir, "beta/src/main/java/dev/beta/Max.java").writeText(source(3, " // the same"))
        val first = selecting()
        assertFalse("FAILED" in first, first)

        File(dir, "beta/src/main/java/dev/beta/Max.java").writeText(source(4))

        assertContains(selecting(), "FixtureTest > maxIsThree() FAILED")
    }

    /**
     * Nothing is handed over: `app`'s tests find beta's files in a directory of their own, a link git tracks. No class
     * holds a file's name, and no script names `beta`.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "a link needs a right there")
    fun `a sibling's file a tracked link gives the tested project forces the run, and another one of the sibling does not`(@TempDir root: File) {
        val walk = "try (Stream<Path> files = Files.walk(Path.of(\"src/test/data\").toRealPath())) { files.filter(Files::isRegularFile).forEach(p -> { try { found.append(Files.readString(p).trim()); } catch (Exception e) { throw new RuntimeException(e); } }); }"
        val joined = "found.append(Files.readString(Path.of(\"src/test/data\", String.join(\".\", \"max\", \"txt\"))).trim());"
        class Shape(val name: String, val read: String, val changed: String, val runs: Boolean = true)
        val wrong = listOf(
            Shape("walked", walk, "beta/src/fixtures/max.txt"),
            Shape("walked, a new file", walk, "beta/src/fixtures/more.txt"),
            Shape("name put together", joined, "beta/src/fixtures/max.txt"),
            Shape("another file", walk, "beta/src/other/max.txt", runs = false),
        ).mapNotNull { shape ->
            val dir = File(root, shape.name).apply { mkdirs() }
            File(dir, "app/src/test").mkdirs()
            Files.createSymbolicLink(File(dir, "app/src/test/data").toPath(), Path.of("../../../beta/src/fixtures"))
            build(
                dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"app\", \"beta\")\n", "build.gradle.kts" to "",
                "app/build.gradle.kts" to minimalBuild, "beta/build.gradle.kts" to "plugins { java }\n",
                "beta/src/fixtures/max.txt" to "3", "beta/src/other/max.txt" to "3",
                "app/src/main/java/dev/sample/Alpha.java" to oneClass.second,
                "app/src/test/java/dev/sample/LinkedTest.java" to """
                    package dev.sample;
                    import java.nio.file.*;
                    import java.util.stream.Stream;
                    class LinkedTest {
                        @org.junit.jupiter.api.Test void isThree() throws Exception {
                            StringBuilder found = new StringBuilder();
                            ${shape.read}
                            org.junit.jupiter.api.Assertions.assertEquals("3", found.toString());
                        }
                    }
                """.trimIndent(),
            )
            committed(dir)
            runner(dir, ":app:test").build()
            File(dir, shape.changed).writeText("4")
            File(dir, "app/build/test-results").deleteRecursively()
            val output = runner(dir, ":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").run().output
            val narrowed = decisionNotes(File(dir, "app").takeIf { File(it, ".gradle").exists() } ?: dir)["outcome"] == "narrowed"
            if ("LinkedTest > isThree() FAILED" in output == shape.runs && narrowed != shape.runs) null else "${shape.name}:\n$output"
        }
        assertEquals(emptyList(), wrong)
    }

    /** The plugin's own source names the sibling, which no rule reads: only a script of the build's projects counts there. */
    @Test
    fun `a path to a sibling a convention plugin hands over in a doFirst forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir, minimalBuild + "\napply(plugin = \"local.convention\")\n",
            "buildSrc/build.gradle" to "plugins { id 'groovy-gradle-plugin' }\n",
            "buildSrc/src/main/groovy/local.convention.gradle" to
                "def at = new File(rootDir, 'beta/src/fixtures').path\ntasks.withType(Test).configureEach { doFirst { systemProperty 'fixtures', at } }\n",
            maxFixture, walkingTest("System.getProperty(\"fixtures\")"),
        ) { changeMax(it) }

        assertContains(output, "FixtureTest > maxIsThree() FAILED")
        assertContains(output, "hand the test JVM a path in or above beta, and this run had left out changed files there (${maxFixture.first})")
        assertEquals("path-handed-late", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    @Test
    fun `a path a doFirst hands over elsewhere leaves a sibling's file no change`(@TempDir dir: File) {
        build(
            dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\", \"gamma\")\n",
            "build.gradle.kts" to rootBuild("val own = file(\"src/test\").path; val all = rootDir.path; doFirst { this as Test; systemProperty(\"own\", own); systemProperty(\"all\", all) }"),
            "gamma/build.gradle.kts" to "plugins { java }\nrootProject.tasks.withType<Test>().configureEach { val at = projectDir.path; doFirst { (this as Test).systemProperty(\"at\", at) } }\n",
            "beta/build.gradle.kts" to "plugins { java }\n", oneClass, oneTest, maxFixture,
        )
        committed(dir)
        runner(dir, "test").build()
        changeMax(dir)
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertEquals(emptySet(), ranTests(dir), output)
    }

    /** What separates two paths stands around the one handed over, or in the name of the directory the build lies in. */
    @Test
    fun `a sibling's file in a directory a list hands over, or in a checkout whose name holds a separator, forces the run`(@TempDir top: File) {
        for ((checkout, value, taken) in listOf(
            Triple("plain", "listOf(file(\"src/fixtures\"))", "v.substring(1, v.length() - 1)"),
            Triple("First Last", "rootDir.path + \"/src/test|\" + file(\"src/fixtures\").path", "v.substring(v.indexOf('|') + 1)"),
            Triple("a, b", "file(\"src/fixtures\").path", "v"),
        )) {
            val dir = File(top, checkout).apply { mkdirs() }
            val (path, test) = walkingTest("taken()")
            val output = selectingFails(
                dir, rootBuild(),
                "beta/build.gradle.kts" to "plugins { java }\nrootProject.tasks.withType<Test>().configureEach { systemProperty(\"fixtures\", $value) }\n",
                maxFixture,
                path to test.replace("class FixtureTest {", "class FixtureTest {\n    static String taken() { String v = System.getProperty(\"fixtures\"); return $taken; }"),
            ) { changeMax(it) }

            assertForcedAndFailed(output, dir, "FixtureTest > maxIsThree()")
        }
    }

    /** The jar is on the test classpath too: handed over, it is that artifact, which holds no test of beta's. */
    @Test
    fun `a sibling's test source is no change where only the sibling's jar is handed over, whatever stands beside it`(@TempDir top: File) {
        for (checkout in listOf("plain", "a, b")) {
            val dir = File(top, checkout).apply { mkdirs() }
            val jar = "\${rootDir.path}/beta/build/libs/beta.jar"
            val output = selecting(
                dir,
                rootBuild(
                    "jvmArgs(\"-Dagent=$jar=verbose\"); systemProperty(\"cp\", \"$jar\" + File.pathSeparator + \"$jar\"); " +
                        "systemProperty(\"jars\", listOf(File(\"$jar\"), File(\"$jar\"))); environment(\"CP\", \"$jar\" + File.pathSeparator + \"$jar\")",
                ) + "\ndependencies { testImplementation(project(\":beta\")) }\n",
                "beta/src/main/java/dev/beta/Area.java" to "package dev.beta;\npublic class Area {}\n",
                // With a test of its own: Gradle 9 fails a test task whose sources hold none.
                "beta/build.gradle.kts" to minimalBuild.replace("    id(\"io.github.zeuspizza.yoriwake\")\n", "").replace("    jacoco\n", ""),
                "beta/src/test/java/dev/beta/AreaTest.java" to "package dev.beta;\nclass AreaTest { @org.junit.jupiter.api.Test void passes() {} }\n",
                changed = "beta/src/test/java/dev/beta/AreaTest.java" to
                    "package dev.beta;\nclass AreaTest { int n; @org.junit.jupiter.api.Test void passes() {} }\n",
            )

            assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        }
    }

    /** The test walks the whole checkout, which alone is the documented limit; the declared input is not. */
    @Test
    fun `a sibling's resource under a directory the test task declares as an input forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir, rootBuild(),
            "beta/build.gradle.kts" to "plugins { java }\n" +
                "rootProject.tasks.withType<Test>().configureEach { inputs.dir(file(\"src/fixtures\")) }\n",
            maxFixture, walkingTest("\"\""),
        ) { changeMax(it) }

        assertForcedAndFailed(output, dir, "FixtureTest > maxIsThree()")
    }

    /**
     * The sibling's jar is copied below the root's build directory, outside the sibling's own, by a
     * task the test task depends on; the test reads the one text entry it holds, by no name of it.
     */
    @Test
    fun `a sibling's resource in a jar a task the test depends on copies outside the sibling forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir, rootBuild(),
            "beta/build.gradle.kts" to """
                plugins { java }
                val fixtureJar = tasks.register<Copy>("fixtureJar") {
                    from(tasks.jar)
                    into(rootProject.layout.buildDirectory.dir("fixtures"))
                    rename { "beta.jar" }
                }
                rootProject.tasks.withType<Test>().configureEach {
                    dependsOn(fixtureJar)
                    systemProperty("fixture.jar", rootProject.layout.buildDirectory.file("fixtures/beta.jar").get().asFile.absolutePath)
                }
            """.trimIndent(),
            "beta/src/main/resources/value.txt" to "v1",
            "src/test/java/dev/sample/JarTest.java" to """
                package dev.sample;
                import java.util.jar.JarEntry;
                import java.util.jar.JarFile;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class JarTest {
                    @Test void firstVersion() throws Exception {
                        try (JarFile jar = new JarFile(System.getProperty("fixture.jar"))) {
                            JarEntry entry = jar.stream().filter(e -> e.getName().endsWith(".txt")).findFirst().get();
                            assertEquals("v1", new String(jar.getInputStream(entry).readAllBytes()).trim());
                        }
                    }
                }
            """.trimIndent(),
        ) { File(it, "beta/src/main/resources/value.txt").writeText("v2") }

        assertForcedAndFailed(output, dir, "JarTest > firstVersion()")
    }

    /**
     * A task of another module, gamma, copies a file of beta's `src` into gamma's build directory;
     * the test task depends on it and hands the test that directory. No script of the tested project
     * names beta, and no path the test is handed lies in it.
     */
    @Test
    fun `a sibling's file a task the test depends on copies elsewhere forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir,
            rootBuild(
                "dependsOn(\":gamma:shared\")\n" +
                    "    systemProperty(\"shared\", file(\"gamma/build/shared\").absolutePath)",
            ),
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\", \"gamma\")\n",
            "gamma/build.gradle.kts" to "tasks.register<Copy>(\"shared\") {\n" +
                "    from(rootDir.resolve(\"beta/src/shared\"))\n    into(layout.buildDirectory.dir(\"shared\"))\n}\n",
            "beta/src/shared/limits/max.fixture" to "3",
            walkingTest("System.getProperty(\"shared\")"),
        ) { File(it, "beta/src/shared/limits/max.fixture").writeText("4") }

        assertForcedAndFailed(output, dir, "FixtureTest > maxIsThree()")
    }

    /** Nothing is there when the task graph is ready, and Gradle asks for no more than an order between the two. */
    @Test
    fun `a sibling's file that a task of the same build makes before a copy takes it runs the tests that read the copy`(@TempDir root: File) {
        val froms = mapOf(
            "a tree" to "from(fileTree(\"..\") { include(\"*/build/gen/**\") })",
            "a copy's names" to "from(\"..\") { include(\"*/build/gen/**\") }",
        )
        val orders = mapOf(
            "must run after" to ("mustRunAfter(\":beta:gen\")" to "outputs.file(made)"),
            "finalizes" to ("" to "outputs.file(made); finalizedBy(\":app:copied\")"),
            // Gradle refuses this order for an output it knows of.
            "should run after" to ("shouldRunAfter(\":beta:gen\")" to ""),
        )
        val leftOut = froms.flatMap { (form, from) -> orders.map { (order, lines) -> Triple("$form, $order", from, lines) } }.filter { (shape, from, lines) ->
            val dir = File(root, shape).apply { mkdirs() }
            val source = "beta/src/main/java/dev/beta/Beta.java"
            fun beta(body: String) = "package dev.beta;\npublic class Beta { int one() { $body } }\n"
            build(
                dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"app\", \"beta\")\n", "build.gradle.kts" to "",
                "beta/build.gradle.kts" to minimalBuild + """

                    tasks.register("gen") {
                        val source = file("src/main/java/dev/beta/Beta.java")
                        val made = layout.buildDirectory.file("gen/note.txt").get().asFile
                        inputs.file(source)
                        doLast { made.parentFile.mkdirs(); made.writeText(source.readText()) }
                        ${lines.second}
                    }
                """.trimIndent(),
                source to beta("return 1;"),
                "app/build.gradle.kts" to minimalBuild + """

                    val copied by tasks.registering(Copy::class) {
                        $from
                        into(layout.buildDirectory.dir("copied"))
                        eachFile { path = name }
                        ${lines.first}
                    }
                    tasks.test { dependsOn(copied) }
                """.trimIndent(),
                "app/${oneClass.first}" to oneClass.second,
                "app/src/test/java/dev/sample/NoteTest.java" to """
                    package dev.sample;
                    import java.nio.file.Files;
                    import java.nio.file.Paths;
                    class NoteTest { @org.junit.jupiter.api.Test void passes() throws Exception {
                        new Alpha().twice(1);
                        org.junit.jupiter.api.Assertions.assertFalse(Files.readString(Paths.get("build/copied/note.txt")).contains("broken"));
                    } }
                """.trimIndent(),
            )
            committed(dir)
            // Gradle holds to such an order only where nothing runs in parallel, and the configuration cache lets two projects' tasks do so.
            val alone = if ("shouldRunAfter" in lines.first) arrayOf("--max-workers=1") else emptyArray()
            fun run(vararg more: String): String {
                listOf("app", "beta").forEach { File(dir, "$it/build").deleteRecursively() }
                return runner(dir, ":beta:gen", ":app:test", *alone, *more).run().output
            }
            assertContains(run(), "BUILD SUCCESSFUL")
            File(dir, source).writeText(beta("int broken = 1; return broken;"))

            "NoteTest > passes() FAILED" !in run("-Pyoriwake.select", "-Pyoriwake.base=HEAD")
        }
        assertEquals(emptyList(), leftOut.map { it.first })
    }

    /** The input lies in `beta`, but what `gen` makes there comes of `core`, which nothing else brings. `gen` may not say that it makes it. */
    @Test
    fun `a file the test task only runs after another module's task to read keeps what that task reads`(@TempDir root: File) {
        val leftOut = listOf("outputs.file(made)", "").filterIndexed { index, says -> staleNote(File(root, "$index").apply { mkdirs() }, says) }

        assertEquals(emptyList(), leftOut)
    }

    /** `gen` runs before the tests both ways, and only as a task they depend on does it count here. */
    @Test
    fun `a task the tests depend on and run after counts for what it reads, though it does not say what it writes`(@TempDir root: File) {
        val leftOut = listOf("outputs.file(made)", "").filterIndexed { index, says ->
            staleNote(File(root, "$index").apply { mkdirs() }, says, "dependsOn(\":beta:gen\"); ")
        }

        assertEquals(emptyList(), leftOut)
    }

    /** Nothing tells that `gen` lies behind `mid`, which the build leaves out, nor what `gen` writes: said, Gradle refuses the build. */
    @Test
    fun `a file the tests only run after a task to read counts where a task between the two is excluded`(@TempDir dir: File) {
        assertEquals(false, staleNote(dir, "", first = arrayOf(":beta:gen", "-x", ":beta:mid")))
    }

    /**
     * Whether a selecting run leaves out the test that reads what a task [says] or does not say it makes, with
     * what the test task [needs] beside its order after that task. Each build is asked for [first] before the rest.
     */
    private fun staleNote(dir: File, says: String, needs: String = "", vararg first: String): Boolean {
        val source = "core/src/main/java/dev/core/Core.java"
        fun core(body: String) = "package dev.core;\npublic class Core { int one() { $body } }\n"
        build(
            dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"app\", \"beta\", \"core\")\n", "build.gradle.kts" to "",
            "core/build.gradle.kts" to minimalBuild,
            source to core("return 1;"),
            "beta/build.gradle.kts" to minimalBuild + """

                tasks.register("gen") {
                    val source = file("../core/src/main/java/dev/core/Core.java")
                    val made = layout.buildDirectory.file("gen/note.txt").get().asFile
                    inputs.file(source)
                    $says
                    doLast { made.parentFile.mkdirs(); made.writeText(source.readText()) }
                }
                tasks.register("mid") { dependsOn("gen") }
                tasks.register("all") { dependsOn("mid") }
            """.trimIndent(),
            "app/build.gradle.kts" to minimalBuild + "\ntasks.test { ${needs}mustRunAfter(\":beta:all\"); inputs.files(fileTree(\"../beta/build/gen\")) }\n",
            "app/${oneClass.first}" to oneClass.second,
            "app/src/test/java/dev/sample/NoteTest.java" to """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Paths;
                class NoteTest { @org.junit.jupiter.api.Test void passes() throws Exception {
                    new Alpha().twice(1);
                    org.junit.jupiter.api.Assertions.assertFalse(Files.readString(Paths.get("../beta/build/gen/note.txt")).contains("broken"));
                } }
            """.trimIndent(),
        )
        committed(dir)
        fun run(vararg more: String): String {
            listOf("app", "beta").forEach { File(dir, "$it/build").deleteRecursively() }
            return runner(dir, *first, ":beta:all", ":app:test", *more).run().output
        }
        assertContains(run(), "BUILD SUCCESSFUL")
        File(dir, source).writeText(core("int broken = 1; return broken;"))

        return "NoteTest > passes() FAILED" !in run("-Pyoriwake.select", "-Pyoriwake.base=HEAD")
    }

    @Test
    fun `a jar that takes the license from the repository's root reaches no sibling by it`(@TempDir dir: File) {
        fun source(module: String, body: String) = "package dev.$module;\npublic class Kit { public static int one() { $body } }\n"
        val (core, other) = listOf("core", "other").map { "$it/src/main/java/dev/$it/Kit.java" }
        build(
            dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"app\", \"core\", \"other\")\n", "build.gradle.kts" to "",
            "LICENSE.txt" to "free\n",
            "app/build.gradle.kts" to minimalBuild + "\ndependencies { implementation(project(\":core\")) }\n",
            "core/build.gradle.kts" to minimalBuild + "\ntasks.jar { from(\"../\") { include(\"LICENSE.txt\") } }\n",
            "other/build.gradle.kts" to minimalBuild,
            core to source("core", "return 1;"),
            other to source("other", "return 1;"),
            "app/src/test/java/dev/sample/KitTest.java" to """
                package dev.sample;
                class KitTest { @org.junit.jupiter.api.Test void one() { org.junit.jupiter.api.Assertions.assertEquals(1, dev.core.Kit.one()); } }
            """.trimIndent(),
        )
        committed(dir)
        runner(dir, ":app:test").build()
        val select = arrayOf(":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
        fun ranOver(edited: String, module: String): Set<String> {
            File(dir, edited).writeText(source(module, "return 2 - 1;"))
            File(dir, "app/build/test-results").deleteRecursively()
            assertContains(runner(dir, *select).build().output, "selecting against")
            return ranTests(File(dir, "app"))
        }

        assertEquals(emptySet(), ranOver(other, "other"))
        assertEquals(setOf("dev.sample.KitTest"), ranOver(core, "core"))
    }

    @Test
    fun `a sibling's file a copy before the tests gets late forces the run under otherModulesStrict`(@TempDir dir: File) {
        // A copy the configuration cache stored takes no source from an action.
        fun cacheless(run: org.gradle.testkit.runner.GradleRunner) =
            run.withArguments(run.arguments.map { if (it == "--configuration-cache") "--no-configuration-cache" else it })
        for ((name, copy) in mapOf(
            "action" to "from(\"../LICENSE\")\ndoFirst { (this as Copy).from(\"../beta/src/main/java\") }",
            "listener" to "from(\"..\")\ninclude(\"LICENSE\")\ngradle.taskGraph.whenReady { include(\"beta/src/**\") }",
        )) {
            val sample = File(dir, name).apply { mkdirs() }
            build(
                sample, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"app\", \"beta\")\n",
                "LICENSE" to "free\n",
                "beta/build.gradle.kts" to "plugins { java }\n",
                "beta/src/main/java/dev/beta/Kit.java" to "package dev.beta;\nclass Kit { }\n",
                "app/build.gradle.kts" to minimalBuild + "\nval copied = tasks.register<Copy>(\"copied\") {\n" +
                    "into(layout.buildDirectory.dir(\"copied\"))\n$copy\n}\ntasks.test { dependsOn(copied) }\n",
                "app/${oneClass.first}" to oneClass.second,
                "app/src/test/java/dev/sample/NoteTest.java" to """
                    package dev.sample;
                    import java.nio.file.Files;
                    import java.nio.file.Path;
                    import java.nio.file.Paths;
                    class NoteTest { @org.junit.jupiter.api.Test void passes() throws Exception {
                        new Alpha().twice(1);
                        try (java.util.stream.Stream<Path> copied = Files.walk(Paths.get("build/copied"))) {
                            Path kit = copied.filter(path -> path.endsWith("Kit.java")).findFirst().get();
                            org.junit.jupiter.api.Assertions.assertFalse(Files.readString(kit).contains("broken"));
                        }
                    } }
                """.trimIndent(),
            )
            committed(sample)
            cacheless(runner(sample, ":app:test")).build()
            File(sample, "beta/src/main/java/dev/beta/Kit.java").writeText("package dev.beta;\nclass Kit { int broken; }\n")
            fun select(vararg more: String): String {
                // As a checkout has it: up to date, the copy would not run again.
                File(sample, "app/build").deleteRecursively()
                return cacheless(runner(sample, ":app:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *more)).run().output
            }

            // The gap the setting closes.
            assertContains(select(), "BUILD SUCCESSFUL", message = name)
            assertContains(select("-Pyoriwake.otherModulesStrict"), "NoteTest > passes() FAILED", message = name)
        }
    }

    /**
     * A resource of the tested project lists the sibling's file, and the test reads the file from
     * that list: no class holds the path, the test is handed no path into the sibling, and no task it
     * depends on reads the file.
     */
    @Test
    fun `a sibling's file an own resource lists forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir, rootBuild(),
            maxFixture,
            "src/test/resources/fixtures.list" to "beta/src/fixtures/limits/max.fixture\n",
            "src/test/java/dev/sample/ListedTest.java" to """
                package dev.sample;
                import java.io.InputStream;
                import java.nio.charset.StandardCharsets;
                import java.nio.file.Files;
                import java.nio.file.Paths;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class ListedTest {
                    @Test void maxIsThree() throws Exception {
                        try (InputStream list = getClass().getResourceAsStream("/fixtures.list")) {
                            String path = new String(list.readAllBytes(), StandardCharsets.UTF_8).trim();
                            assertEquals("3", Files.readString(Paths.get(path)).trim());
                        }
                    }
                }
            """.trimIndent(),
        ) { changeMax(it) }

        assertForcedAndFailed(output, dir, "ListedTest > maxIsThree()")
    }

    /** The test reads the list's source, not the copy on its classpath: the copy no test read still names the file. */
    @Test
    fun `a sibling's file an own resource lists forces the run when a test reads the list's source`(@TempDir dir: File) {
        val output = selectingFails(
            dir, rootBuild(),
            maxFixture,
            "src/test/resources/fixtures.list" to "beta/src/fixtures/limits/max.fixture\n",
            "src/test/java/dev/sample/ListedTest.java" to """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Paths;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class ListedTest {
                    @Test void maxIsThree() throws Exception {
                        String path = Files.readString(Paths.get("src/test/resources/fixtures.list")).trim();
                        assertEquals("3", Files.readString(Paths.get(path)).trim());
                    }
                }
            """.trimIndent(),
        ) { changeMax(it) }

        assertForcedAndFailed(output, dir, "ListedTest > maxIsThree()")
    }

    /** The same list, read by no test: the map recorded every test JVM's reads, so it hands no path over. */
    @Test
    fun `a sibling's file only an own resource no test read lists is no change`(@TempDir dir: File) {
        build(
            dir,
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n",
            "build.gradle.kts" to rootBuild(),
            "beta/build.gradle.kts" to "plugins { java }\n",
            oneClass, oneTest, maxFixture,
            "src/test/resources/fixtures.list" to "beta/src/fixtures/limits/max.fixture\n",
        )
        committed(dir)
        runner(dir, "test").build()
        changeMax(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertContains(output, "are no change: beta/src/fixtures/limits/max.fixture")
    }

    /**
     * A source set of the tested project the tests never build compiles the sibling's sources, so the
     * sibling counts as on the classpath though no task the test depends on reads them and no path
     * into it reaches the test JVM. The test walks the checkout to the source, which alone is the
     * documented limit.
     */
    @Test
    fun `a sibling's sources a source set the tests do not build compiles in keep their edits`(@TempDir dir: File) {
        val output = selectingFails(
            dir,
            rootBuild() + "\nsourceSets.create(\"docs\") { java.srcDir(\"beta/src/main/java\") }\n",
            betaThing,
            "src/test/java/dev/sample/SourceTest.java" to """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Path;
                import java.nio.file.Paths;
                import java.util.stream.Stream;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertTrue;
                class SourceTest {
                    @Test void firstVersion() throws Exception {
                        try (Stream<Path> files = Files.walk(Paths.get(""))) {
                            Path found = files.filter(p -> p.endsWith("Thing.java")).findFirst().get();
                            assertTrue(Files.readString(found).contains("v1"));
                        }
                    }
                }
            """.trimIndent(),
        ) { changeThing(it) }

        assertContains(output, "SourceTest > firstVersion() FAILED")
    }

    /** A test asserting that its JVM's `FROM_BETA` variable is [expected], or unset for null. */
    private fun environmentTest(expected: String?) = "src/test/java/dev/sample/EnvironmentTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class EnvironmentTest {
            @Test void variable() { assertEquals(${if (expected == null) "null" else "\"$expected\""}, System.getenv("FROM_BETA")); }
        }
    """.trimIndent()

    private fun appendToBeta(dir: File, text: String) = File(dir, "beta/build.gradle.kts").appendText("$text\n")

    private fun assertExplainedByFromBeta(dir: File) {
        val explained = runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD").build().output
        assertTrue(explained.lines().any { "FROM_BETA" in it }, explained)
        val answer = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory).resolve("explain.json").readText()
        assertContains(answer, "build-edit-inputs-changed")
    }

    /** A `project(":")` block in the sibling's script sets a variable on the tested project's test task. */
    @Test
    fun `a sibling's build script that starts configuring the tested project forces the run`(@TempDir dir: File) {
        val output = selectingFails(dir, rootBuild(), environmentTest(null)) {
            appendToBeta(it, "project(\":\") { tasks.withType<Test>().configureEach { environment(\"FROM_BETA\", \"2\") } }")
        }

        assertChangedInputsAndFailed(output, dir, "EnvironmentTest > variable()")
        assertExplainedByFromBeta(dir)
    }

    /** The base revision reaches across, the working tree no longer does. */
    @Test
    fun `a sibling's build script that stops configuring the tested project forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir, rootBuild(),
            "beta/build.gradle.kts" to "plugins { java }\n" +
                "project(\":\") { tasks.withType<Test>().configureEach { environment(\"FROM_BETA\", \"1\") } }\n",
            environmentTest("1"),
        ) { File(it, "beta/build.gradle.kts").writeText("plugins { java }\n") }

        assertChangedInputsAndFailed(output, dir, "EnvironmentTest > variable()")
        assertExplainedByFromBeta(dir)
    }

    @Test
    fun `a sibling's build script that configures the root project's test task forces the run`(@TempDir dir: File) {
        val output = selectingFails(dir, rootBuild(), environmentTest(null)) {
            appendToBeta(it, "rootProject.tasks.withType<Test>().configureEach { environment(\"FROM_BETA\", \"2\") }")
        }

        assertChangedInputsAndFailed(output, dir, "EnvironmentTest > variable()")
    }

    /** The sibling newly applies a convention plugin of the build's own, whose code configures every test task. */
    @Test
    fun `a sibling's build script that newly applies a plugin which configures every test task forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir, rootBuild(),
            "buildSrc/build.gradle" to "plugins { id 'groovy-gradle-plugin' }\n",
            "buildSrc/src/main/groovy/local.convention.gradle" to
                "rootProject.tasks.withType(Test).configureEach { environment 'FROM_BETA', '2' }\n",
            environmentTest(null),
        ) { File(it, "beta/build.gradle.kts").writeText("plugins { java; id(\"local.convention\") }\n") }

        assertChangedInputsAndFailed(output, dir, "EnvironmentTest > variable()")
    }

    /**
     * The tested project's script hands the test the sibling's version in a variable no
     * fingerprint lists, so only its naming the sibling keeps the bump forcing.
     */
    @Test
    fun `a sibling's version the tested project's script hands its test forces the run when it changes`(@TempDir dir: File) {
        val output = selectingFails(
            dir,
            // Evaluated first, so the version is set by the time the test task is configured.
            rootBuild("environment(\"FROM_BETA\", project(\":beta\").version.toString())") + "\nevaluationDependsOn(\":beta\")\n",
            "beta/build.gradle.kts" to "plugins { java }\nversion = \"1\"\n",
            environmentTest("1"),
        ) { File(it, "beta/build.gradle.kts").writeText("plugins { java }\nversion = \"2\"\n") }

        assertChangedInputsAndFailed(output, dir, "EnvironmentTest > variable()")
    }

    /** A test reading the first `.sql` file under a directory its class loader serves, as `v1`. */
    private val schemaTest = "src/test/java/dev/sample/SchemaTest.java" to """
        package dev.sample;
        import java.net.URL;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import java.nio.file.Paths;
        import java.util.Collections;
        import java.util.stream.Stream;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class SchemaTest {
            @Test void firstVersion() throws Exception {
                for (URL root : Collections.list(getClass().getClassLoader().getResources(""))) {
                    if (!"file".equals(root.getProtocol())) continue;
                    try (Stream<Path> files = Files.walk(Paths.get(root.toURI()))) {
                        Path found = files.filter(p -> p.toString().endsWith(".sql")).findFirst().orElse(null);
                        if (found != null) { assertEquals("v1", Files.readString(found).trim()); return; }
                    }
                }
                throw new AssertionError("no schema");
            }
        }
    """.trimIndent()

    private val schema = "beta/src/main/resources/db/schema.sql" to "v1"

    private fun changeSchema(dir: File) = File(dir, schema.first).writeText("v2")

    /** The tested project's script copies the sibling's file into its test resources; the test finds it by extension. */
    @Test
    fun `a sibling's file the tested project's test resources copy in forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir,
            rootBuild() + "\ntasks.processTestResources { from(project(\":beta\").file(\"src/main/resources/db\")) }\n",
            schema, schemaTest,
        ) { changeSchema(it) }

        assertForcedAndFailed(output, dir, "SchemaTest > firstVersion()")
    }

    /** A module holding a resource directory of the tested project is on its classpath; none of its files drops. */
    @Test
    fun `a sibling's resource directory the tested project adds to its own forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir,
            rootBuild() + "\nsourceSets.test { resources.srcDir(\"beta/src/main/resources\") }\n",
            schema, schemaTest,
        ) { changeSchema(it) }

        assertForcedAndFailed(output, dir, "SchemaTest > firstVersion()")
    }
    private val betaThing = "beta/src/main/java/dev/beta/Thing.java" to
        "package dev.beta;\npublic class Thing { public String v() { return \"v1\"; } }\n"

    private fun changeThing(dir: File) =
        File(dir, betaThing.first).writeText(betaThing.second.replace("v1", "v2"))

    /** A test loading the sibling's class from the jar at [jar], a Java expression, and asserting its first version. */
    private fun jarLoadingTest(jar: String) = "src/test/java/dev/sample/BetaJarTest.java" to """
        package dev.sample;
        import java.net.URL;
        import java.net.URLClassLoader;
        import java.nio.file.Paths;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class BetaJarTest {
            @Test void firstVersion() throws Exception {
                URL url = Paths.get($jar).toUri().toURL();
                try (URLClassLoader loader = new URLClassLoader(new URL[] { url }, null)) {
                    Object thing = loader.loadClass("dev.beta.Thing").getDeclaredConstructor().newInstance();
                    assertEquals("v1", thing.getClass().getMethod("v").invoke(thing));
                }
            }
        }
    """.trimIndent()

    /**
     * The test task builds the sibling's jar and hands its path in a system property; the test
     * loads the sibling's class from it. Neither its classpath nor any class of it names the sibling.
     */
    @Test
    fun `a sibling's jar the test task builds and hands as a system property keeps its source edits`(@TempDir dir: File) {
        val output = selectingFails(
            dir,
            rootBuild("dependsOn(\":beta:jar\")\n    systemProperty(\"beta.jar\", file(\"beta/build/libs/beta.jar\").absolutePath)"),
            betaThing, jarLoadingTest("System.getProperty(\"beta.jar\")"),
        ) { changeThing(it) }

        assertContains(output, "BetaJarTest > firstVersion() FAILED")
        // By the change set alone, before the look right before the test JVM starts, which would run everything.
        assertEquals(null, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    /**
     * The test task only depends on the jar's task and hands over no path, so the look right before the
     * tests start sees none either; the test joins the jar's path from single names, which no rule reads.
     */
    @Test
    fun `a sibling's jar the test task builds and the test finds by itself keeps its source edits`(@TempDir dir: File) {
        val output = selectingFails(
            dir, rootBuild("dependsOn(\":beta:jar\")"),
            betaThing, jarLoadingTest("\"beta\", \"build\", \"libs\", \"beta.jar\""),
        ) { changeThing(it) }

        assertContains(output, "BetaJarTest > firstVersion() FAILED")
    }

    @Test
    fun `a sibling's jar the test task builds and hands as an environment value keeps its source edits`(@TempDir dir: File) {
        val output = selectingFails(
            dir,
            rootBuild("dependsOn(\":beta:jar\")\n    environment(\"BETA_JAR\", file(\"beta/build/libs/beta.jar\").absolutePath)"),
            betaThing, jarLoadingTest("System.getenv(\"BETA_JAR\")"),
        ) { changeThing(it) }

        assertContains(output, "BetaJarTest > firstVersion() FAILED")
        // By the change set alone, before the look right before the test JVM starts, which would run everything.
        assertEquals(null, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    /** The sibling's jar is an agent the test JVM starts with; its `premain` sets what the test asserts. */
    @Test
    fun `a sibling's agent jar the test task hands with -javaagent keeps its source edits`(@TempDir dir: File) {
        val output = selectingFails(
            dir,
            rootBuild("dependsOn(\":beta:jar\")\n    jvmArgs(\"-javaagent:\" + file(\"beta/build/libs/beta.jar\").absolutePath)"),
            "beta/build.gradle.kts" to "plugins { java }\ntasks.jar { manifest { attributes(\"Premain-Class\" to \"dev.beta.Agent\") } }\n",
            "beta/src/main/java/dev/beta/Agent.java" to
                "package dev.beta;\npublic class Agent { public static void premain(String args) { System.setProperty(\"agent.value\", \"v1\"); } }\n",
            "src/test/java/dev/sample/AgentTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class AgentTest { @Test void premainRan() { assertEquals("v1", System.getProperty("agent.value")); } }
            """.trimIndent(),
        ) {
            val agent = File(it, "beta/src/main/java/dev/beta/Agent.java")
            agent.writeText(agent.readText().replace("\"v1\"", "\"v2\""))
        }

        assertContains(output, "AgentTest > premainRan() FAILED")
    }

    /**
     * A task of the sibling, which the test task depends on, copies its jar below the root's build
     * directory, outside the sibling's own; the path the test is handed holds no part of the sibling's.
     */
    @Test
    fun `a sibling's jar a task the test depends on copies outside the sibling keeps its source edits`(@TempDir dir: File) {
        val output = selectingFails(
            dir,
            rootBuild(
                "dependsOn(\":beta:fixtureJar\")\n" +
                    "    systemProperty(\"beta.jar\", layout.buildDirectory.file(\"fixtures/beta.jar\").get().asFile.absolutePath)",
            ),
            "beta/build.gradle.kts" to """
                plugins { java }
                tasks.register<Copy>("fixtureJar") {
                    from(tasks.jar)
                    into(rootProject.layout.buildDirectory.dir("fixtures"))
                }
            """.trimIndent(),
            betaThing, jarLoadingTest("System.getProperty(\"beta.jar\")"),
        ) { changeThing(it) }

        assertContains(output, "BetaJarTest > firstVersion() FAILED")
    }

    /**
     * The root project, with [rootScript], beside a sibling `beta` and [files], captured, then
     * [changed] written: the result of the selecting run. A Groovy settings script among [files]
     * replaces the Kotlin one.
     */
    private fun selecting(dir: File, rootScript: String, vararg files: Pair<String, String>, changed: Pair<String, String>, flag: String? = null): String {
        captured(dir, rootScript, *files)
        write(dir, changed)
        return select(dir, flag).build().output
    }

    private fun captured(dir: File, rootScript: String, vararg files: Pair<String, String>) {
        build(
            dir,
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\")\n",
            "build.gradle.kts" to rootScript,
            "beta/build.gradle.kts" to "plugins { java }\n",
            oneClass, oneTest, *files,
        )
        if (files.any { it.first == "settings.gradle" }) File(dir, "settings.gradle.kts").delete()
        committed(dir)
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
    }

    private fun write(dir: File, file: Pair<String, String>) =
        File(dir, file.first).apply { parentFile.mkdirs() }.writeText(file.second)

    private fun select(dir: File, flag: String? = null) =
        runner(dir, *listOfNotNull("test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", flag).toTypedArray())

    private fun assertNoChange(output: String, path: String) {
        assertContains(output, "are no change: $path")
        assertContains(output, "[yoriwake] :test of 1 tests discovered: skipped=1")
    }

    private val strict = "-Pyoriwake.otherModulesStrict"

    /** The sibling's directory carries another name than its path; a file of it lies outside its `src`. */
    @Test
    fun `a sibling's file outside its src that nothing reads is no change, and counts under otherModulesStrict`(@TempDir dir: File) {
        val proto = "beta/third_party/x.proto"
        val output = selecting(
            dir, rootBuild(),
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\":sample-beta\")\nproject(\":sample-beta\").projectDir = file(\"beta\")\n",
            proto to "message A {}\n",
            changed = proto to "message B {}\n",
        )
        assertNoChange(output, proto)

        val strictly = select(dir, strict).build().output
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], strictly)
    }

    /** A Groovy settings script declaring the sibling through a helper of its own. */
    private val helperSettings = "settings.gradle" to """
        rootProject.name = 'sample'
        def includeWithFlags(String path, String... flags) { include path }
        includeWithFlags ':beta', 'node'
    """.trimIndent()

    @Test
    fun `a sibling a settings helper declares is not named by it, for a file in and outside its src`(@TempDir dir: File) {
        val lock = "beta/package-lock.json"
        val content = "beta/src/content/a.txt"
        captured(dir, rootBuild(), helperSettings, lock to "{}\n", content to "one\n")

        write(dir, lock to "{ }\n")
        assertNoChange(select(dir).build().output, lock)

        write(dir, lock to "{}\n")
        write(dir, content to "two\n")
        assertNoChange(select(dir).build().output, content)

        val strictly = select(dir, strict).build().output
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], strictly)
    }

    /**
     * The settings helper reads a file of each project it declares, by joined names, and the root
     * hands the value on: no script names the file. The documented gap, which the flag closes.
     */
    @Test
    fun `a value a settings helper reads from a sibling's file by joined names is caught by otherModulesStrict alone`(@TempDir dir: File) {
        val version = "beta/version.txt"
        val output = selecting(
            dir, rootBuild("environment(\"FROM_BETA\", (gradle as ExtensionAware).extra[\"read\"].toString())"),
            "settings.gradle" to """
                rootProject.name = 'sample'
                def includeWithFlags(String path) {
                    include path
                    gradle.ext.read = new File(new File(rootDir, path.substring(1)), ['version', 'txt'].join('.')).text.trim()
                }
                includeWithFlags ':beta'
            """.trimIndent(),
            version to "1\n", environmentTest("1"),
            changed = version to "2\n",
        )
        assertContains(output, "are no change: $version")
        assertContains(output, "[yoriwake] :test of 2 tests discovered: skipped=2")

        assertForcedAndFailed(select(dir, strict).buildAndFail().output, dir, "EnvironmentTest > variable()")
    }

    /**
     * A module on the tested one's classpath packs what a task of the sibling builds from its loose
     * files. The test task depends on that task, so the sibling is reached and no file of it is judged.
     */
    @Test
    fun `a sibling's file outside its src that a dependency's output takes in forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir, rootBuild() + "\ndependencies { implementation(project(\":core\")) }\n",
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"beta\", \"core\")\n",
            "beta/build.gradle.kts" to "tasks.register<Copy>(\"web\") { from(\"assets\"); into(layout.buildDirectory.dir(\"web\")) }\n",
            "core/build.gradle.kts" to "plugins { java }\n" +
                "sourceSets.main { output.dir(mapOf(\"builtBy\" to \":beta:web\"), rootDir.resolve(\"beta/build/web\")) }\n",
            "beta/assets/db/schema.sql" to "v1",
            "src/test/java/dev/sample/PackedTest.java" to """
                package dev.sample;
                import java.io.File;
                import java.util.jar.JarEntry;
                import java.util.jar.JarFile;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class PackedTest {
                    @Test void firstVersion() throws Exception {
                        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
                            if (!entry.endsWith("core.jar")) continue;
                            try (JarFile jar = new JarFile(entry)) {
                                JarEntry found = jar.stream().filter(e -> e.getName().endsWith(".sql")).findFirst().get();
                                assertEquals("v1", new String(jar.getInputStream(found).readAllBytes()).trim());
                                return;
                            }
                        }
                        throw new AssertionError("no core.jar");
                    }
                }
            """.trimIndent(),
        ) { write(it, "beta/assets/db/schema.sql" to "v2") }

        assertForcedAndFailed(output, dir, "PackedTest > firstVersion()")
    }

    /** `libs/alpha`, tested, beside `libs/beta`: its script and [files], [changed] written after the capture; the run must fail. */
    private fun nestedFails(dir: File, alphaScript: String, vararg files: Pair<String, String>, changed: Pair<String, String>): String =
        selectingFails(
            dir, "",
            "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\":libs:alpha\", \":libs:beta\")\n",
            "libs/alpha/build.gradle.kts" to alphaScript,
            "libs/beta/build.gradle.kts" to "",
            *files,
        ) { write(it, changed) }

    private fun nested(file: Pair<String, String>) = "libs/alpha/${file.first}" to file.second

    @Test
    fun `a sibling's file the tested project's script reads when it configures forces the run`(@TempDir dir: File) {
        val output = nestedFails(
            dir, rootBuild("environment(\"FROM_BETA\", file(\"../beta/version.txt\").readText().trim())"),
            nested(environmentTest("1")), "libs/beta/version.txt" to "1\n",
            changed = "libs/beta/version.txt" to "2\n",
        )

        assertForcedAndFailed(output, dir, "EnvironmentTest > variable()")
    }

    @Test
    fun `a sibling's file a script the tested project applies reads forces the run`(@TempDir dir: File) {
        val output = nestedFails(
            dir, rootBuild() + "\napply(from = \"\$rootDir/scripts/versions.gradle\")\n",
            "scripts/versions.gradle" to "def data = file('../beta/data')\n" +
                "tasks.withType(Test).configureEach { environment 'FROM_BETA', data.listFiles()[0].text.trim() }\n",
            nested(environmentTest("1")), "libs/beta/data/version.txt" to "1\n",
            changed = "libs/beta/data/version.txt" to "2\n",
        )

        assertForcedAndFailed(output, dir, "EnvironmentTest > variable()")
    }

    /** The sibling's script reads its file, without naming it, and sets the value on the root project, where the tested one's script takes it. */
    @Test
    fun `a sibling's file its own script hands on as a value forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir, rootBuild("environment(\"FROM_BETA\", project.extra[\"shared\"].toString())")
                .replace("tasks.test {", "evaluationDependsOnChildren()\ntasks.test {"),
            "beta/build.gradle.kts" to "rootProject.extra[\"shared\"] = file(\"data\").listFiles()!!.single().readText().trim()\n",
            "beta/data/version.txt" to "1\n", environmentTest("1"),
        ) { write(it, "beta/data/version.txt" to "2\n") }

        assertForcedAndFailed(output, dir, "EnvironmentTest > variable()")
    }

    /** The test holds `../beta/data`: neither the whole path from the root nor the file's name. */
    @Test
    fun `a sibling's file a test finds in a directory it names from the sibling's name on forces the run`(@TempDir dir: File) {
        val output = nestedFails(
            dir, rootBuild(),
            nested(
                "src/test/java/dev/sample/CountTest.java" to """
                    package dev.sample;
                    import java.io.File;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.assertEquals;
                    class CountTest { @Test void size() { assertEquals(2, new File("../beta/data").listFiles()[0].length()); } }
                """.trimIndent()
            ),
            "libs/beta/data/x.json" to "{}",
            changed = "libs/beta/data/x.json" to "{ }",
        )

        assertForcedAndFailed(output, dir, "CountTest > size()")
    }

    /** A listing opens no file, so the map holds no read of it: only the directory the test names shows it. */
    @Test
    fun `a file added to a sibling's directory a test lists forces the run`(@TempDir dir: File) {
        val output = nestedFails(
            dir, rootBuild(),
            nested(
                "src/test/java/dev/sample/ListingTest.java" to """
                    package dev.sample;
                    import java.io.File;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.assertEquals;
                    class ListingTest {
                        @Test void oneFile() { assertEquals(1, new File("../beta").listFiles(f -> f.getName().endsWith(".txt")).length); }
                    }
                """.trimIndent()
            ),
            "libs/beta/a.txt" to "a\n",
            changed = "libs/beta/b.txt" to "b\n",
        )

        assertForcedAndFailed(output, dir, "ListingTest > oneFile()")
    }

    /** No class holds a path or the file's name: the map's record of the read alone keeps it. */
    @Test
    fun `a sibling's file outside its src a test read by joined names forces the run`(@TempDir dir: File) {
        val output = selectingFails(
            dir, rootBuild(),
            "beta/version.txt" to "1\n",
            "src/test/java/dev/sample/JoinedTest.java" to """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Paths;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class JoinedTest {
                    @Test void one() throws Exception {
                        assertEquals("1", Files.readString(Paths.get("beta", String.join(".", "version", "txt"))).trim());
                    }
                }
            """.trimIndent(),
        ) { write(it, "beta/version.txt" to "2\n") }

        assertForcedAndFailed(output, dir, "JoinedTest > one()")
    }

    /** What a build task derives from the file may reach the test through the input it declares. */
    @Test
    fun `a sibling's documentation a task input keeps a change stays one`(@TempDir dir: File) {
        val output = selecting(
            dir, rootBuild("inputs.file(\"notes.txt\")"),
            "notes.txt" to "notes\n", "beta/README.md" to "one\n",
            changed = "beta/README.md" to "two\n",
        )

        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
    }
}
