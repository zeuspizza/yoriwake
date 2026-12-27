package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CompletableFuture
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Selection: which tests a change runs, end to end through a real test JVM. */
class SelectionFunctionalTest : FunctionalTestSupport() {

    @Test
    fun `a change selects only the tests that reach it`(@TempDir dir: File) {
        // The end-to-end claim of selection, and the one that cannot be unit tested: the filter is
        // found by ServiceLoader inside a foreign test JVM, reads properties the plugin set, and
        // actually removes tests from the run.
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest, classOrderByName)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")

        runner(dir, "test").build()
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))

        File(dir, "build/test-results").deleteRecursively()
        // Beta, not Alpha: AlphaTest runs first, so it ran before Beta was ever loaded and is
        // the test the change provably cannot reach. A change to Alpha would select both.
        changeBeta(dir)

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        // The base is the merge base with the parent branch, not HEAD, so an already committed
        // change is still visible.
        assertContains(output, "merge base with")
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir))
    }

    /** A recorded task whose only test cannot reach Beta, which is changed. */
    private fun recordedBesideAnUnreachedClass(dir: File, script: String) {
        build(dir, "build.gradle.kts" to script, oneClass, oneTest, secondClass)
        committed(dir)
        runner(dir, "test").build()
        changeBeta(dir)
    }

    @Test
    fun `a selecting run that leaves out every test of a task passes where the build fails on a warning`(@TempDir dir: File) {
        // Registered once the task graph is ready, so it follows yoriwake's own last action, which takes
        // out what answered Gradle.
        recordedBesideAnUnreachedClass(
            dir,
            minimalBuild + "\ngradle.taskGraph.whenReady { tasks.test.get().doLast { " +
                "println(\"excluded afterwards: \" + (this as Test).filter.excludePatterns) } }\n",
        )

        val output = runner(dir, "test", "-Pyoriwake.select", "--warning-mode=fail").build().output

        assertEquals(setOf("SKIPPED"), decisionReasons(dir).values.toSet(), output)
        assertFalse("No test executed" in output, output)
        assertContains(output, "excluded afterwards: []")
    }

    private val gammaTest = "src/test/java/dev/sample/GammaTest.java" to oneTest.second.replace("AlphaTest", "GammaTest")

    @Test
    fun `a selecting run that leaves out every test the build script's filter matches passes`(@TempDir dir: File) {
        val filters = listOf(
            "includeTestsMatching(\"*AlphaTest\")",
            "excludeTestsMatching(\"*GammaTest\")",
            "includeTestsMatching(\"*Test\"); excludeTestsMatching(\"*GammaTest\")",
        )
        for ((index, filter) in filters.withIndex()) {
            val sample = File(dir, "$index").apply { mkdirs() }
            build(sample, gammaTest)
            recordedBesideAnUnreachedClass(sample, minimalBuild + "\ntasks.test { filter { $filter } }\n")
            File(sample, "build/test-results").deleteRecursively()

            val output = runner(sample, "test", "-Pyoriwake.select", "--warning-mode=fail").build().output

            val alpha = decisionReasons(sample).filterKeys { "AlphaTest" in it }.values.toSet()
            assertEquals(setOf("SKIPPED"), alpha, "$filter\n$output")
            assertEquals(emptySet(), ranTests(sample), "$filter\n$output")
        }
    }

    @Test
    fun `a selecting run fails on a mistyped filter, in the build script or on the command line`(@TempDir dir: File) {
        // Gradle still hands AlphaTest to the test JVM: only its method is mistyped.
        recordedBesideAnUnreachedClass(
            dir,
            minimalBuild + "\nproviders.gradleProperty(\"only\").orNull?.let { only -> " +
                "tasks.test { filter { includeTestsMatching(only) } } }\n",
        )
        val script = arrayOf("-Ponly=*AlphaTest.mistyped")
        val commandLine = arrayOf("--tests", "*AlphaTest.mistyped")

        for (named in listOf(script, commandLine, arrayOf("-Ponly=*AlphaTest", *commandLine))) {
            val output = runner(dir, "test", *named, "-Pyoriwake.select").buildAndFail().output

            assertContains(output, "No tests found for given includes", message = named.joinToString(" "))
        }
    }

    /**
     * A JUnit filter a library registers, that keeps a test where the Java expression [keeps] holds. It keeps
     * every test until the file `build/told` is there, which is then `told()`.
     */
    private fun libraryFilter(keeps: String, state: String = "") = arrayOf(
        "src/test/java/dev/library/Library.java" to """
            package dev.library;
            import java.io.File;
            import java.nio.file.Files;
            import org.junit.platform.engine.FilterResult;
            import org.junit.platform.engine.TestDescriptor;
            import org.junit.platform.launcher.PostDiscoveryFilter;
            public class Library implements PostDiscoveryFilter {
                $state
                static String told() {
                    try {
                        File file = new File("build/told");
                        return file.exists() ? new String(Files.readAllBytes(file.toPath())).trim() : "";
                    } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                }
                @Override public FilterResult apply(TestDescriptor test) {
                    return FilterResult.includedIf(!test.isTest() || told().isEmpty() || ($keeps));
                }
            }
        """.trimIndent(),
        "src/test/resources/META-INF/services/org.junit.platform.launcher.PostDiscoveryFilter" to "dev.library.Library\n",
    )

    private fun buildWithLauncher(vararg dependencies: String) = minimalBuild.replace(
        "testRuntimeOnly(\"org.junit.platform",
        dependencies.joinToString("") { "$it\n" } + "testImplementation(\"org.junit.platform",
    )

    @Test
    fun `a library's filter that shares tests out over shards by a count loses none to a JUnit 3 suite left out`(@TempDir dir: File) {
        build(
            dir,
            "build.gradle.kts" to buildWithLauncher(
                "testImplementation(\"junit:junit:4.13.2\")",
                "testRuntimeOnly(\"org.junit.vintage:junit-vintage-engine\")",
            ) + "\ntasks.test { exclude(\"**/*Case.class\") }\n",
            *libraryFilter("asked++ % 2 == Integer.parseInt(told())", state = "private static int asked;"),
            "src/test/java/dev/sample/AlphaCase.java" to """
                package dev.sample;
                public class AlphaCase extends junit.framework.TestCase {
                    public void testOne() { assertNotNull(new Alpha()); }
                    public void testTwo() { assertNotNull(new Alpha()); }
                }
            """.trimIndent(),
            "src/test/java/dev/sample/AlphaTest.java" to """
                package dev.sample;
                public class AlphaTest {
                    public static junit.framework.Test suite() { return new junit.framework.TestSuite(AlphaCase.class); }
                }
            """.trimIndent(),
            // On vintage too, whose tests are asked about in the order of the classes.
            "src/test/java/dev/sample/BetaTest.java" to """
                package dev.sample;
                public class BetaTest extends junit.framework.TestCase {
                    public void testBeta() { assertEquals(3, new Beta().thrice(1)); }
                }
            """.trimIndent(),
            oneClass, secondClass,
        )
        committed(dir)
        runner(dir, "test").build()
        changeBeta(dir)

        val shards = listOf(0, 1).map { shard ->
            File(dir, "build/told").writeText("$shard")
            File(dir, "build/test-results").deleteRecursively()
            val output = runner(dir, "test", "-Pyoriwake.select", "--rerun-tasks").build().output
            val alpha = decisionReasons(dir).filterKeys { "AlphaCase" in it }.values.toSet()
            assertEquals(setOf("SKIPPED"), alpha, output)
            ranTests(dir)
        }

        assertEquals(1, shards.count { "dev.sample.BetaTest" in it }, "$shards")
    }

    @Test
    fun `a Platform Suite whose other test a library's filter leaves out does not run, and the build passes`(@TempDir dir: File) {
        fun member(name: String) = "src/test/java/dev/sample/$name.java" to oneTest.second.replace("AlphaTest", name)
        val suite = "src/test/java/dev/sample/AllSuite.java" to """
            package dev.sample;
            import org.junit.platform.suite.api.*;
            @Suite @SelectClasses({FirstTest.class, SecondTest.class})
            public class AllSuite { }
        """.trimIndent()
        val script = buildWithLauncher("testImplementation(\"org.junit.platform:junit-platform-suite\")") +
            "\ntasks.test { forkEvery = 1; include(\"**/AllSuite.class\", \"**/BetaTest.class\") }\n"
        // JUnit asks about the two in one order, and only the one asked about last leaves the suite empty.
        for (hidden in listOf("FirstTest", "SecondTest")) {
            val sample = File(dir, hidden).apply { mkdirs() }
            build(
                sample, "build.gradle.kts" to script, *libraryFilter("!test.getUniqueId().toString().contains(told())"),
                suite, member("FirstTest"), member("SecondTest"), oneClass, secondClass, secondTest,
            )
            committed(sample)
            runner(sample, "test").build()
            changeBeta(sample)
            File(sample, "build/told").writeText(hidden)

            val output = runner(sample, "test", "-Pyoriwake.select", "--rerun-tasks").build().output

            val left = if (hidden == "FirstTest") "SecondTest" else "FirstTest"
            assertEquals(setOf("SKIPPED"), decisionReasons(sample).filterKeys { left in it }.values.toSet(), output)
        }
    }

    @Test
    fun `a selecting run keeps Gradle's notice on a task whose classes hold no test`(@TempDir dir: File) {
        assumeFalse(FunctionalGradle.atLeast(9, 0), "Gradle 9 has a setting in place of the notice")
        recordedBesideAnUnreachedClass(dir, minimalBuild)
        File(dir, oneTest.first).writeText("package dev.sample;\nclass AlphaTest { }\n")

        val output = runner(dir, "test", "-Pyoriwake.select", "--warning-mode=fail").buildAndFail().output

        assertContains(output, "No test executed")
        assertFalse("SKIPPED" in decisionReasons(dir).values, output)
    }

    @Test
    fun `a plain JUnit 4 build runs every test under selection`(@TempDir dir: File) {
        // The JUnit 4 capture path mis-attributes coverage for tests that run other tests, so the
        // safe default runs everything.
        build(dir, "build.gradle.kts" to junit4Build, oneClass, betaClass, *junit4Tests)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")

        runner(dir, "test").build()

        File(dir, "build/test-results").deleteRecursively()
        File(dir, "src/main/java/dev/sample/Alpha.java").writeText(
            """
            package dev.sample;
            public class Alpha { public int twice(int n) { return n + n; } }
            """.trimIndent()
        )

        runner(dir, "test", "-Pyoriwake.select").build()

        assertEquals(
            setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"),
            ranTests(dir),
            "a build off the JUnit Platform must run everything",
        )
    }

    @Test
    fun `selection is off unless the invocation asks for it`(@TempDir dir: File) {
        // A build with the plugin applied must keep running its whole suite by default. A tool that
        // can skip tests should skip nothing until told to.
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest)

        runner(dir, "test").build()

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
    }

    @Test
    fun `a dirty edit captured and then reverted still selects the tests that saw it`(
        @TempDir dir: File,
    ) {
        // The stamp is HEAD even on a dirty tree. Revert the edit and `git diff` from the stamp no
        // longer shows Alpha, while AlphaTest's records describe the edited Alpha. Beta's edit keeps
        // the change set non-empty, because an empty one runs everything and would hide the skip.
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "base")
        val alpha = File(dir, oneClass.first)
        alpha.writeText(oneClass.second.replace("n * 2", "n + n"))
        runner(dir, "test").build()
        alpha.writeText(oneClass.second)
        File(dir, secondClass.first).writeText(secondClass.second.replace("n * 3", "n + n + n"))
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), output)
    }

    @Test
    fun `an edited gitignored fixture runs the test that reads it, from a build below the repo root`(
        @TempDir dir: File,
    ) {
        // `--exclude-standard` hides the file from the untracked listing, so it has to enter the
        // change set another way. The build sits in `backend/` so the added path must arrive in the
        // diff's coordinates.
        val backend = File(dir, "backend").also { it.mkdirs() }
        build(
            backend, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest,
            "src/test/java/dev/sample/FixtureTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertNotNull;
                class FixtureTest {
                    @Test void reads() { assertNotNull(FixtureTest.class.getResource("/fixture.local")); }
                }
            """.trimIndent(),
        )
        File(backend, ".gitignore").writeText("build/\n.gradle/\n*.local\n")
        val fixture = File(backend, "src/test/resources/fixture.local")
        fixture.parentFile.mkdirs()
        fixture.writeText("one")
        git(dir, "init")
        commit(dir, "base")
        runner(backend, "test").build()
        fixture.writeText("two")
        File(backend, secondClass.first).writeText(secondClass.second.replace("n * 3", "n + n + n"))
        File(backend, "build/test-results").deleteRecursively()

        val output = runner(backend, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertContains(ranTests(backend), "dev.sample.FixtureTest", output)
    }

    /**
     * Captures [sources] with the two-class sample, applies [edit], and selects. A changed file
     * that no source root maps must force: a test or the build can read a file without naming it.
     * Each [edit] keeps the reading test passing, so the forced run succeeds.
     */
    private fun selectsAfterAnUnnamedFileChanged(
        dir: File,
        buildScript: String,
        vararg sources: Pair<String, String>,
        edit: () -> Unit,
    ): String {
        build(dir, "build.gradle.kts" to buildScript, oneClass, oneTest, secondClass, secondTest, *sources)
        committed(dir)
        runner(dir, "test").build()
        edit()
        File(dir, "build/test-results").deleteRecursively()
        return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
    }

    @Test
    fun `a file the build script finds by its extension and hands to the tests forces the run`(@TempDir dir: File) {
        val output = selectsAfterAnUnnamedFileChanged(
            dir,
            minimalBuild.replace(
                "tasks.test { useJUnitPlatform() }",
                """
                val knob = rootDir.listFiles { f -> f.name.endsWith(".knob") }!!.single().readText().trim()
                tasks.test { useJUnitPlatform(); systemProperty("factor", knob) }
                """.trimIndent(),
            ),
            "level.knob" to "2\n",
            "src/test/java/dev/sample/FactorTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class FactorTest { @Test void factor() { assertEquals(Integer.getInteger("factor").intValue(), new Alpha().twice(1)); } }
            """.trimIndent(),
        ) { File(dir, "level.knob").writeText("2\n\n") }

        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
        assertContains(ranTests(dir), "dev.sample.FactorTest", output)
    }

    @Test
    fun `a file only a list file names forces the run`(@TempDir dir: File) {
        val output = selectsAfterAnUnnamedFileChanged(
            dir,
            minimalBuild,
            "cases.txt" to "expected/one.out\n",
            "expected/one.out" to "2\n",
            "src/test/java/dev/sample/CasesTest.java" to """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Paths;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class CasesTest {
                    @Test void cases() throws Exception {
                        for (String listed : Files.readAllLines(Paths.get("cases.txt"))) {
                            assertEquals(new Alpha().twice(1), Integer.parseInt(Files.readString(Paths.get(listed)).trim()));
                        }
                    }
                }
            """.trimIndent(),
        ) { File(dir, "expected/one.out").writeText("2\n\n") }

        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
        assertContains(ranTests(dir), "dev.sample.CasesTest", output)
    }

    @Test
    fun `a Markdown file a test finds by walking the project forces the run`(@TempDir dir: File) {
        // Without the defaults, which leave a Markdown file out and run the walking test by its read.
        val output = selectsAfterAnUnnamedFileChanged(
            dir,
            minimalBuild + "\nyoriwake { pathIgnoreDefaults.set(false) }\n",
            "notes.md" to "# Notes\n\nAll done.\n",
            "src/test/java/dev/sample/DocsTest.java" to """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Path;
                import java.nio.file.Paths;
                import java.util.List;
                import java.util.stream.Collectors;
                import java.util.stream.Stream;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertFalse;
                class DocsTest {
                    @Test void noOpenItems() throws Exception {
                        List<Path> docs;
                        try (Stream<Path> all = Files.walk(Paths.get(""))) {
                            docs = all.filter(p -> p.toString().endsWith(".md")).collect(Collectors.toList());
                        }
                        for (Path doc : docs) assertFalse(Files.readString(doc).contains("TODO"), doc.toString());
                    }
                }
            """.trimIndent(),
        ) { File(dir, "notes.md").writeText("# Notes\n\nAll done, again.\n") }

        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
        assertContains(ranTests(dir), "dev.sample.DocsTest", output)
    }

    @Test
    fun `a changed file notReadByTests lists is no change`(@TempDir dir: File) {
        val output = selectsAfterAnUnnamedFileChanged(
            dir,
            // Without the defaults, which would leave both files out before notReadByTests sees them.
            minimalBuild + "\nyoriwake { pathIgnoreDefaults.set(false); notReadByTests.addAll(\"docs/*\", \"*.md\") }\n",
            "notes.md" to "# Notes\n",
            "docs/guide.txt" to "Guide\n",
            classOrderByName,
        ) {
            File(dir, "notes.md").writeText("# Notes, again\n")
            File(dir, "docs/guide.txt").writeText("Guide, again\n")
            changeBeta(dir)
        }

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
        assertContains(output, "2 notReadByTests lists")
    }

    @Test
    fun `a resource of a module off the classpath the build script hands a test by path forces the run`(
        @TempDir dir: File,
    ) {
        val output = selectsAfterAnUnnamedFileChanged(
            dir,
            minimalBuild.replace(
                "tasks.test { useJUnitPlatform() }",
                """
                tasks.test {
                    useJUnitPlatform()
                    systemProperty("sibling.path", file("golden/src/main/resources/answer.txt").absolutePath)
                }
                """.trimIndent(),
            ),
            "settings.gradle.kts" to "include(\"golden\")",
            "golden/build.gradle.kts" to "",
            "golden/src/main/resources/answer.txt" to "2",
            "src/test/java/dev/sample/SiblingTest.java" to """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Paths;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class SiblingTest {
                    @Test void answer() throws Exception {
                        assertEquals(new Alpha().twice(1), Integer.parseInt(Files.readString(Paths.get(System.getProperty("sibling.path"))).trim()));
                    }
                }
            """.trimIndent(),
        ) { File(dir, "golden/src/main/resources/answer.txt").writeText("2\n") }

        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"], output)
        assertContains(ranTests(dir), "dev.sample.SiblingTest", output)
    }

    @Test
    fun `build output of another Gradle build below the root is not a change`(@TempDir dir: File) {
        // buildSrc, an included build, a TestKit project a test wrote: this build knows none of
        // their build directories, and a suite that runs builds leaves thousands of files there.
        // Paths with `src/` in them, so that on their own they would force a full run.
        build(
            dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest,
            // The second is a build nothing here includes, told only by its build script.
            classOrderByName, "buildSrc/build.gradle.kts" to "", "testkit/sample/build.gradle.kts" to "",
        )
        committed(dir)
        runner(dir, "test").build()
        for (build in listOf("buildSrc", "testkit/sample")) repeat(20) { i ->
            val project = File(dir, "$build/build/tmp/test/work/project$i")
            File(project, "src/main/java/Generated$i.java").also { it.parentFile.mkdirs() }.writeText("class Generated$i {}")
            File(project, "settings.gradle").writeText("")
        }
        File(dir, "build/test-results").deleteRecursively()
        changeBeta(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
    }

    @Test
    fun `a root build and an included build each select on their own working tree`(@TempDir dir: File) {
        // Siblings in one repository, so neither build's listing holds the other's files. Only the
        // listing sees a new ignored file, and a new path coverage cannot see runs everything. So
        // the root build, with one, runs everything, and the included build, without, narrows;
        // handed the other's listing, either one would do the opposite.
        val main = File(dir, "main").also { it.mkdirs() }
        val inc = File(dir, "inc").also { it.mkdirs() }
        listOf(main to "main", inc to "inc").forEach { (root, name) ->
            build(
                root, "build.gradle.kts" to minimalBuild, oneClass, classOrderByName,
                "src/test/java/dev/sample/OtherTest.java" to """
                    package dev.sample;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.assertEquals;
                    class OtherTest {
                        @Test void passes() { assertEquals(2, 1 + 1); }
                    }
                """.trimIndent(),
                "src/test/java/dev/sample/ReadingTest.java" to """
                    package dev.sample;
                    import java.io.File;
                    import java.nio.file.Files;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.assertEquals;
                    class ReadingTest {
                        @Test void readsItsData() throws Exception {
                            for (File f : new File("data").listFiles()) Files.readAllBytes(f.toPath());
                            assertEquals(2, new Alpha().twice(1));
                        }
                    }
                """.trimIndent(),
            )
            File(root, "settings.gradle.kts").writeText("rootProject.name = \"$name\"\n")
            File(root, ".gitignore").writeText("build/\n.gradle/\ndata/\n")
            File(root, "data/seed.local").also { it.parentFile.mkdirs() }.writeText("seed")
        }
        File(main, "settings.gradle.kts").appendText("includeBuild(\"../inc\")\n")
        git(dir, "init")
        commit(dir, "base")
        runner(main, "test", ":inc:test").build()

        File(main, "data/new.local").writeText("new")
        listOf(main, inc).forEach { root ->
            File(root, oneClass.first).writeText(oneClass.second.replace("n * 2", "n + n"))
            File(root, "build/test-results").deleteRecursively()
        }

        val output = runner(main, "test", ":inc:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
            .build().output

        assertEquals(setOf("dev.sample.OtherTest", "dev.sample.ReadingTest"), ranTests(main), output)
        assertEquals(setOf("dev.sample.ReadingTest"), ranTests(inc), output)
    }

    @Test
    fun `a change set longer than a command line still starts the test JVM, and runs everything`(
        @TempDir dir: File,
    ) {
        // Past both limits a JVM's command line meets: 128 KiB for one argument on Linux, 1 MiB for
        // the whole of it on macOS. Resources, so every path forces a full run.
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest)
        committed(dir)
        // The paths below pass Windows' 260 characters, which Git for Windows lists only with long
        // paths on; without it git fails and the run refuses as git-unanswered instead.
        git(dir, "config", "core.longpaths", "true")
        runner(dir, "test").build()
        val bulk = File(dir, "src/test/resources/bulk/" + List(3) { "d".repeat(80) + it }.joinToString("/"))
        bulk.mkdirs()
        repeat(5_000) { File(bulk, "f$it.txt").writeText("x") }
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), output)
        val notes = decisionNotes(dir)
        assertEquals("full-run", notes["outcome"], notes.toString().take(2_000))
        assertEquals("unmappable-paths", notes["full-run-kind"])
    }

    @Test
    fun `a selecting run writes its daemon's own change set and clears an ended build's`(@TempDir dir: File) {
        // A name taken while configuring would be stored, and another daemon would reuse it.
        // One JVM per class, so BetaTest is not selected for sharing one with the change.
        val script = minimalBuild + "\ntasks.test { setForkEvery(1) }\n" +
            """gradle.taskGraph.whenReady { println("configured=" + tasks.test.get().systemProperties["yoriwake.change.file"]) }"""
        build(dir, "build.gradle.kts" to script, oneClass, oneTest, secondClass, secondTest)
        committed(dir)
        runner(dir, "test").build()
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        // As a yoriwake that kept one file per task left it, naming another change.
        val shared = File(mapDir, AgentContract.CHANGE_SET_FILE).apply { writeText("yoriwake.change.classes=dev.sample.Beta\n#end\n") }
        File(dir, oneClass.first).writeText(oneClass.second.replace("n * 2", "n + n"))
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertEquals(setOf("dev.sample.AlphaTest"), ranTests(dir), output)
        assertContains(output, "configured=null")
        assertFalse(shared.exists(), "the shared change set is still there")
        assertContains(changeSetFile(mapDir).readText(), "yoriwake.change.classes=dev.sample.Alpha")
    }

    /** [script], whose test task waits, under `-Pheld`, before its test JVM starts: it leaves `reached` in [signals] and goes on at `go`. */
    private fun holding(signals: File, script: String) = minimalBuild + "\n" + """
        class Hold(private val signals: File, private val held: Boolean) : Action<Task> {
            override fun execute(task: Task) {
                if (!held) return
                File(signals, "reached").writeText("")
                val until = System.nanoTime() + 300_000_000_000
                while (!File(signals, "go").exists()) { check(System.nanoTime() < until) { "never released" }; Thread.sleep(50) }
            }
        }
        val held = providers.gradleProperty("held").isPresent
        tasks.test { setForkEvery(1) }
    """.trimIndent() + "\n" + script + "\n" +
        // Yoriwake's own first actions are registered later, so they run before this one.
        "tasks.test { doFirst(Hold(File(\"${signals.invariantSeparatorsPath}\"), held)) }\n"

    /** The output of a selecting build held while [meanwhile] ran. */
    private fun heldWhile(dir: File, signals: File, vararg args: String, meanwhile: () -> Unit): String {
        val first = CompletableFuture.supplyAsync { runner(dir, *selecting, "-Pheld", *args).build().output }
        try {
            while (!File(signals, "reached").exists()) {
                check(!first.isDone) { "the build ended before it was held: ${first.get()}" }
                Thread.sleep(50)
            }
            meanwhile()
        } finally {
            File(signals, "go").writeText("")
            // Ended before the directories go, also where the block failed.
            first.handle { _, _ -> }.join()
        }
        return first.get()
    }

    private val selecting = arrayOf("test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")

    /** The second build begins after another edit of the file a tag names, so its change set is narrower. */
    @Test
    fun `an edit between two builds running at once leaves the first the test whose tag names its own edit`(
        @TempDir dir: File,
        @TempDir signals: File,
    ) {
        val tagged = secondTest.first to
            secondTest.second.replace("class BetaTest", "@org.junit.jupiter.api.Tag(\"yoriwake-depends-on:/notes/**\") class BetaTest")
        val notes = File(dir, "notes/plan.txt")
        build(
            dir, "build.gradle.kts" to holding(signals, "yoriwake { notReadByTests.add(\"notes/*\") }"),
            oneClass, oneTest, secondClass, tagged, "notes/plan.txt" to "one\n",
        )
        committed(dir)
        runner(dir, "test").build()
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        File(dir, oneClass.first).writeText(oneClass.second.replace("n * 2", "n + n"))
        notes.writeText("two\n")
        File(dir, "build/test-results").deleteRecursively()

        val output = heldWhile(dir, signals) {
            assertContains(changeSetFile(mapDir).readText(), "notes/plan.txt")
            notes.writeText("one\n")
            val second = runner(dir, *selecting).build().output
            assertEquals(setOf("dev.sample.AlphaTest"), ranTests(dir), second)
            assertFalse("notes/plan.txt" in changeSetFile(mapDir).readText(), second)
        }

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), output)
    }

    /** What the first build compared its classpath files with is still there when its own action has written one. */
    @Test
    fun `a classpath file the test task writes runs every test though another build of the task ended meanwhile`(
        @TempDir dir: File,
        @TempDir signals: File,
    ) {
        val stamping = """
            tasks.test {
                val stamp = providers.gradleProperty("stamp").orElse("a")
                val info = layout.buildDirectory.file("resources/test/info.txt")
                // Added before the one that waits, so it runs after it.
                doFirst { info.get().asFile.writeText(stamp.get()) }
            }
        """.trimIndent()
        val reads = "src/test/java/dev/sample/BetaTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertNotNull;
            class BetaTest { @Test void reads() { assertNotNull(getClass().getResource("/info.txt")); } }
        """.trimIndent()
        build(dir, "build.gradle.kts" to holding(signals, stamping), oneClass, oneTest, reads, "src/test/resources/info.txt" to "a")
        committed(dir)
        runner(dir, "test").build()
        File(dir, oneClass.first).writeText(oneClass.second.replace("n * 2", "n + n"))
        File(dir, "build/test-results").deleteRecursively()

        val output = heldWhile(dir, signals, "-Pstamp=b") {
            val second = runner(dir, *selecting).build().output
            assertEquals(setOf("dev.sample.AlphaTest"), ranTests(dir), second)
        }

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), output)
        assertEquals("classpath-files-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    @Test
    fun `a JUnit 3 suite class added after the capture runs whole and is not counted as skipped`(@TempDir dir: File) {
        fun case(name: String, type: String) = "src/test/java/dev/sample/$name.java" to """
            package dev.sample;
            public class $name extends junit.framework.TestCase {
                public void test$type() throws Exception {
                    assertNotNull(new $type());
                    try (java.io.FileWriter ran = new java.io.FileWriter("build/ran.txt", true)) { ran.write("$type\n"); }
                }
            }
        """.trimIndent()
        build(
            dir, oneClass, secondClass, case("AlphaCase", "Alpha"), case("BetaCase", "Beta"),
            "build.gradle.kts" to minimalBuild.replace(
                "testRuntimeOnly(\"org.junit.platform",
                "testImplementation(\"junit:junit:4.13.2\")\ntestRuntimeOnly(\"org.junit.vintage:junit-vintage-engine\")\n" +
                    "testRuntimeOnly(\"org.junit.platform",
            ) + "\ntasks.test { setForkEvery(1) }\n",
        )
        committed(dir)
        runner(dir, "test").build()
        val ran = File(dir, "build/ran.txt")
        assertTrue(ran.delete())
        File(dir, "src/test/java/dev/sample/NewSuite.java").writeText(
            """
            package dev.sample;
            public class NewSuite {
                public static junit.framework.Test suite() {
                    junit.framework.TestSuite suite = new junit.framework.TestSuite(AlphaCase.class);
                    suite.addTestSuite(BetaCase.class);
                    return suite;
                }
            }
            """.trimIndent(),
        )
        File(dir, oneClass.first).writeText(oneClass.second.replace("n * 2", "n + n"))

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        // Each case once in the suite; of the two on their own, only the one the change reaches.
        assertEquals(listOf("Alpha", "Alpha", "Beta"), ran.readLines().sorted(), output)
        val skipped = decisionReasons(dir).filterValues { it == "SKIPPED" }.keys
        assertTrue(skipped.size == 1 && "BetaCase" in skipped.single() && "NewSuite" !in skipped.single(), "$skipped")
        assertContains(output, "skipped=1")
    }

    private val orphanClass = "src/main/java/dev/sample/Orphan.java" to """
        package dev.sample;
        public class Orphan { public int once() { return 1; } }
    """.trimIndent()

    /**
     * A class no test executes, nothing loads, and no resource names.
     *
     * The narrowing needs every condition at once, and the second half of this test removes one: a
     * resource naming the class as a string, as a plugin registry resolving a type from YAML does,
     * with no bytecode edge and no coverage record anywhere.
     */
    @Test
    fun `a class nothing executes, loads or names stops forcing a full run`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, orphanClass)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")

        // No property: a whole capture records the loaded-class union itself, and the rule refuses
        // without one. Coverage proves only that nothing executed the class, and a test can load
        // one and assert on its fields and annotations without executing a line of it.
        runner(dir, "test").build()

        File(dir, "src/main/java/dev/sample/Orphan.java").writeText(
            """
            package dev.sample;
            public class Orphan { public int once() { return 2; } }
            """.trimIndent()
        )

        val narrowed = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(narrowed, "of 1 tests discovered: skipped=1")

        // Now name it in a resource the task reads, and commit that so it is not itself the change.
        File(dir, "src/main/resources/flows/example.yaml").apply { parentFile.mkdirs() }
            .writeText("tasks:" + System.lineSeparator() + "  - type: dev.sample.Orphan")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "flow")
        runner(dir, "test").build()
        File(dir, "src/main/java/dev/sample/Orphan.java").writeText(
            """
            package dev.sample;
            public class Orphan { public int once() { return 3; } }
            """.trimIndent()
        )

        val forced = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(forced, "of 1 tests discovered: full-run=1")
    }

    private fun changeOrphan(dir: File, value: Int) = File(dir, "src/main/java/dev/sample/Orphan.java").writeText(
        """
        package dev.sample;
        public class Orphan { public int once() { return $value; } }
        """.trimIndent()
    )

    /**
     * A tag the build script excludes on every run defines the task: the capture keeps its union
     * keyed to that filter, so a run under the same one narrows, and a run under another forces.
     */
    @Test
    fun `a class nothing loads narrows under the build's own tag filter, and forces under another`(@TempDir dir: File) {
        val tagged = minimalBuild.replace(
            "tasks.test { useJUnitPlatform() }",
            "tasks.test { useJUnitPlatform { excludeTags(providers.gradleProperty(\"skipTag\").getOrElse(\"slow\")) } }",
        )
        build(dir, "build.gradle.kts" to tagged, oneClass, oneTest, orphanClass)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "sample")

        val captured = runner(dir, "test").build().output

        assertContains(captured, "unfiltered=no: excludeTags=[slow]")
        assertFalse(captured.contains("keeps no loaded-class union"), captured)
        changeOrphan(dir, 2)

        val narrowed = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(narrowed, "of 1 tests discovered: skipped=1")
        // The daemon reads the map as the test JVM did, under the same filter.
        val explained = runner(dir, "classes", "yoriwakeExplainTest", "-Pyoriwake.base=HEAD").build().output
        assertFalse(explained.contains("would run everything"), explained)

        val forced = runner(dir, "test", "-Pyoriwake.select", "-PskipTag=other").build().output

        assertContains(forced, "of 1 tests discovered: full-run=1")
        assertEquals("no-coverage-for-changed", decisionNotes(dir)["full-run-kind"], forced)
    }

    /** A default-package source widens JaCoCo to `*`; the union still speaks for the declared packages. */
    @Test
    fun `a class nothing loads narrows when a default-package source widens the scope`(@TempDir dir: File) {
        val loose = "src/main/java/Loose.java" to "public class Loose { public int one() { return 1; } }"
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, orphanClass, loose)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "sample")

        val captured = runner(dir, "test").build().output

        assertContains(captured, "scope=derived(*)")
        assertFalse(captured.contains("keeps no loaded-class union"), captured)
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        assertEquals(listOf("dev.sample"), File(mapDir, "loaded-scope").readLines().filter(String::isNotBlank))
        changeOrphan(dir, 2)

        val narrowed = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(narrowed, "of 1 tests discovered: skipped=1")
    }

    /**
     * A class nothing in the test JVMs loads, as one only a server the tests call would: by default
     * its change runs no test; `loadedClassesStrict` keeps no union, so the same change runs them all.
     */
    @Test
    fun `a class no test JVM loads runs no test, and every test under loadedClassesStrict`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, orphanClass)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "sample")
        runner(dir, "test").build()
        changeOrphan(dir, 2)

        assertContains(runner(dir, "test", "-Pyoriwake.select").build().output, "of 1 tests discovered: skipped=1")
        // Set on a selecting run, the map's union recorded without it is not trusted either.
        val selecting = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.loadedClassesStrict").build().output
        assertContains(selecting, "of 1 tests discovered: full-run=1")

        changeOrphan(dir, 1)
        File(dir, "build.gradle.kts").appendText("\nyoriwake { loadedClassesStrict = true }\n")
        commit(dir, "strict")
        val captured = runner(dir, "test").build().output
        assertContains(captured, "keeps no loaded-class union: it ran with loadedClassesStrict.")
        changeOrphan(dir, 2)

        assertContains(runner(dir, "test", "-Pyoriwake.select").build().output, "of 1 tests discovered: full-run=1")
    }

    /** The switch that turns the lists off: with no union, the same edit is back to forcing. */
    @Test
    fun `a capture with the loaded-class lists switched off keeps a class nothing executes forcing`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, orphanClass)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "sample")

        runner(dir, "test", "-Pyoriwake.internal.loaded=false").build()

        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        assertFalse(File(mapDir, "loaded.txt").exists(), "a capture with the lists off wrote a union")
        File(dir, "src/main/java/dev/sample/Orphan.java").writeText(
            """
            package dev.sample;
            public class Orphan { public int once() { return 2; } }
            """.trimIndent()
        )

        val forced = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(forced, "of 1 tests discovered: full-run=1")
        assertEquals("no-coverage-for-changed", decisionNotes(dir)["full-run-kind"], forced)
        assertEquals("dev.sample.Orphan=loaded-classes-unrecorded", decisionNotes(dir)["uncovered"], forced)
        assertContains(forced, "no coverage for dev.sample.Orphan (the map holds no list of loaded classes this run can trust)")
    }

    /** The build's own checks come before those of the test JVM, which names them as the build handed them over. */
    @Test
    fun `a full run for want of coverage names each class's check, in the record, on the console and in the explanation`(@TempDir dir: File) {
        fun limits(value: Int) = "package dev.sample;\npublic class Limits { static final int MOST = $value; int most() { return MOST; } }\n"
        fun port(method: String) = "package dev.sample;\npublic interface Port { void $method(); }\n"
        build(
            dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest,
            "src/main/java/dev/sample/Limits.java" to limits(1), "src/main/java/dev/sample/Port.java" to port("one"),
        )
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "sample")
        runner(dir, "test").build()
        // The constant's value stays, so nothing but its class's body changed.
        File(dir, "src/main/java/dev/sample/Limits.java").writeText(limits(1).replace("return MOST", "return MOST + 1"))
        File(dir, "src/main/java/dev/sample/Port.java").writeText(port("two"))

        val explained = runner(dir, "classes", "yoriwakeExplainTest", "-Pyoriwake.base=HEAD").build().output
        val explanation = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory).resolve("explain.json").readText()
        val forced = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        val named = "dev.sample.Limits (it declares a compile-time constant), dev.sample.Port (it has no code that could be covered)"
        assertContains(explained, named)
        assertContains(
            explanation,
            """"uncovered": [{ "class": "dev.sample.Limits", "check": "constant" }, { "class": "dev.sample.Port", "check": "no-probe" }]""",
        )
        assertContains(forced, named)
        assertEquals("no-coverage-for-changed", decisionNotes(dir)["full-run-kind"], forced)
        assertEquals("dev.sample.Limits=constant,dev.sample.Port=no-probe", decisionNotes(dir)["uncovered"], forced)
    }

    @Test
    fun `a capture that keeps no union says why`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "sample")

        val output = runner(dir, "test", "-Pyoriwake.internal.loaded=false").build().output

        assertContains(output, "keeps no loaded-class union: it ran with -Pyoriwake.internal.loaded=false.")
    }

    /**
     * The same never-executed, never-loaded class, once plain and once under a class-level
     * annotation. The annotation is all a framework needs to wire it (a Dagger module whose
     * `@Binds` are abstract, a scanned bean), so its absence from the union proves nothing.
     */
    @Test
    fun `a class-level annotation keeps a class nothing executes or loads forcing`(@TempDir dir: File) {
        val wiring = "src/main/java/dev/sample/Wiring.java" to """
            package dev.sample;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            public @interface Wiring { }
        """.trimIndent()
        fun wired(value: Int) = """
            package dev.sample;
            @Wiring
            public class Wired { public int once() { return $value; } }
        """.trimIndent()
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, orphanClass, wiring,
            "src/main/java/dev/sample/Wired.java" to wired(1))
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")
        runner(dir, "test", "-Pyoriwake.internal.loaded").build()

        val orphan = File(dir, "src/main/java/dev/sample/Orphan.java")
        val captured = orphan.readText()
        orphan.writeText(captured.replace("return 1;", "return 2;"))

        assertContains(
            runner(dir, "test", "-Pyoriwake.select").build().output,
            "of 1 tests discovered: skipped=1",
        )

        orphan.writeText(captured)
        File(dir, "src/main/java/dev/sample/Wired.java").writeText(wired(2))

        val forced = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(forced, "of 1 tests discovered: full-run=1")
    }

    private val marker = "src/main/java/dev/sample/Marker.java" to """
        package dev.sample;
        import java.lang.annotation.*;
        @Retention(RetentionPolicy.CLASS)
        public @interface Marker { }
    """.trimIndent()

    private fun marked(value: Int, annotations: String = "@Marker") =
        "package dev.sample;\n$annotations public class Marked { public int once() { return $value; } }\n"

    private fun edit(dir: File, value: Int, annotations: String = "@Marker") =
        File(dir, "src/main/java/dev/sample/Marked.java").writeText(marked(value, annotations))

    /** Reflection never returns such an annotation, and a program that opens the class file leaves a read. */
    @Test
    fun `an edited class annotated in its class file only, that nothing loads, runs no test`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, marker,
            "src/main/java/dev/sample/Marked.java" to marked(1),
            "src/main/java/dev/sample/Orphan.java" to marked(1, "").replace("Marked", "Orphan"))
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "sample")
        runner(dir, "test").build()

        edit(dir, 2)
        assertContains(runner(dir, "test", "-Pyoriwake.select").build().output, "of 1 tests discovered: skipped=1")

        // The annotation is new with the edit: a tool of the build may write now what it did not at the capture.
        edit(dir, 1)
        File(dir, "src/main/java/dev/sample/Orphan.java").writeText(marked(2).replace("Marked", "Orphan"))
        val added = runner(dir, "test", "-Pyoriwake.select").build().output
        assertContains(added, "of 1 tests discovered: full-run=1")
        assertEquals("dev.sample.Orphan=annotated", decisionNotes(dir)["uncovered"], added)

        edit(dir, 2)
        assertContains(
            runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.loadedClassesStrict").build().output,
            "of 1 tests discovered: full-run=1",
        )
    }

    /** The build reads the annotation and a test reads what it wrote, off the class path. */
    @Test
    fun `an edited class the build lists by an annotation in its class file runs the tests that read the list`(@TempDir dir: File) {
        val listing = """
            tasks.test {
                val classes = layout.buildDirectory.dir("classes/java/main/dev/sample").get().asFile
                val list = layout.buildDirectory.file("contracts.txt").get().asFile
                doFirst {
                    list.writeText(classes.listFiles()!!.filter { "Ldev/sample/Marker;" in it.readText(Charsets.ISO_8859_1) }
                        .sorted().joinToString("\n") { it.name + " " + it.readBytes().contentHashCode() })
                }
            }
        """.trimIndent()
        val reader = "src/test/java/dev/sample/ContractsTest.java" to """
            package dev.sample;
            import java.nio.file.*;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class ContractsTest {
                @Test void listsTheContracts() throws Exception {
                    assertTrue(new String(Files.readAllBytes(Paths.get("build/contracts.txt"))).startsWith("Marked.class "));
                }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to minimalBuild + "\n" + listing, oneClass, marker, reader,
            "src/main/java/dev/sample/Marked.java" to marked(1))
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "sample")
        runner(dir, "test").build()

        edit(dir, 2)
        File(dir, "build/contracts.txt").delete()
        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(output, "of 1 tests discovered: full-run=1")
        assertEquals("dev.sample.Marked=annotated", decisionNotes(dir)["uncovered"], output)
    }

    /** A test that opens the class file reads the annotation, and only what ran before it in its JVM is skipped. */
    @Test
    fun `a test that reads an annotation from the class file runs, and an earlier one is skipped`(@TempDir dir: File) {
        val reader = "src/test/java/dev/sample/MarkTest.java" to """
            package dev.sample;
            import java.io.InputStream;
            import org.junit.jupiter.api.*;
            import static org.junit.jupiter.api.Assertions.*;
            @TestMethodOrder(MethodOrderer.MethodName.class)
            class MarkTest {
                @Test void a() { }
                @Test void b() throws Exception {
                    try (InputStream file = getClass().getResourceAsStream("Marked.class")) {
                        byte[] bytes = new byte[4096];
                        int read = file.read(bytes);
                        assertTrue(new String(bytes, 0, read, "ISO-8859-1").contains("Ldev/sample/Marker;"));
                    }
                }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, marker, reader,
            "src/main/java/dev/sample/Marked.java" to marked(1))
        ignoreBuildOutputs(dir)
        git(dir, "init")
        commit(dir, "sample")
        runner(dir, "test").build()

        edit(dir, 2)
        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(output, "of 2 tests discovered: ")
        assertContains(output, "skipped=1")
        val ran = File(dir, "build/test-results/test/TEST-dev.sample.MarkTest.xml").readText()
        assertContains(ran, "name=\"b()\"")
        assertFalse("name=\"a()\"" in ran, ran)
    }

    /**
     * The bytes comparison names a consumer whose source did not change.
     *
     * `Reader` reads a `static final int` from `Limits`, so javac copies the value into `Reader`'s
     * own bytecode and `Reader` stops mentioning `Limits` at all. Change the constant and git
     * reports one file while the compiler recompiles two.
     *
     * The comparison ran, so the moved constant does not refuse: the consumer it names is what the
     * selector is handed.
     */
    @Test
    fun `the digest rule names a recompiled consumer the change set never mentioned`(@TempDir dir: File) {
        val limits = "src/main/java/dev/sample/Limits.java" to """
            package dev.sample;
            public class Limits { public static final int LIMIT = 10; }
        """.trimIndent()
        val reader = "src/main/java/dev/sample/Reader.java" to """
            package dev.sample;
            public class Reader { public int limit() { return Limits.LIMIT; } }
        """.trimIndent()
        val readerTest = "src/test/java/dev/sample/ReaderTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class ReaderTest {
                @Test void readsTheLimit() { assertEquals(10, new Reader().limit()); }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, limits, reader, readerTest)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")

        runner(dir, "test", "-Pyoriwake.internal.loaded").build()
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        assertTrue(
            File(mapDir, CoverageDecoder.CLASS_DIGESTS_FILE).isFile,
            "the capture recorded no digest table, so the rule has nothing to compare against",
        )

        // One file changes: `Reader.java` is untouched and `Reader.class` is not.
        File(dir, "src/main/java/dev/sample/Limits.java").writeText(
            """
            package dev.sample;
            public class Limits { public static final int LIMIT = 11; }
            """.trimIndent()
        )

        runner(dir, "testClasses").build()

        runner(dir, "yoriwakeExplainTest").build()
        val explained = File(mapDir, "explain.json").readText()

        assertContains(explained, """"digestOn": true""")
        assertContains(explained, "dev.sample.Reader")
        assertFalse("constant-changed" in explained, explained)

        // And the entry stores and reuses, which is where a configuration-cache defect surfaces.
        val again = runner(dir, "yoriwakeExplainTest").build().output
        assertContains(again, "Configuration cache entry reused")
    }

    /**
     * `yoriwakeExplain` compiles what the test task compiles before it reads a class file. Asked
     * before anything recompiled a changed constant holder, it would digest the old bytes, miss
     * the class that copied the constant, and predict a run without the test the real one selects.
     */
    @Test
    fun `yoriwakeExplain before a compile answers what the selecting run then does`(@TempDir dir: File) {
        val limits = "src/main/java/dev/sample/Limits.java" to """
            package dev.sample;
            public class Limits {
                public static final int LIMIT = 10;
                public static int twice() { return 2 * LIMIT; }
            }
        """.trimIndent()
        val reader = "src/main/java/dev/sample/Reader.java" to """
            package dev.sample;
            public class Reader { public int limit() { return Limits.LIMIT; } }
        """.trimIndent()
        val readerTest = "src/test/java/dev/sample/ReaderTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class ReaderTest {
                @Test void readsTheLimit() { assertEquals(10, new Reader().limit()); }
            }
        """.trimIndent()
        // Executes Limits, so the map knows it and a change to it can narrow.
        val limitsTest = "src/test/java/dev/sample/LimitsTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            class LimitsTest {
                @Test void doubles() { assertTrue(Limits.twice() > 0); }
            }
        """.trimIndent()
        build(
            dir, "build.gradle.kts" to minimalBuild,
            oneClass, oneTest, limits, reader, readerTest, limitsTest, classOrderByName,
        )
        committed(dir)
        runner(dir, "test", "-Pyoriwake.internal.loaded").build()
        File(dir, "src/main/java/dev/sample/Limits.java").writeText(
            """
            package dev.sample;
            public class Limits {
                public static final int LIMIT = 11;
                public static int twice() { return 2 * LIMIT; }
            }
            """.trimIndent()
        )

        // No compile step first: the edit is still only in the source.
        val explained = runner(dir, "yoriwakeExplainTest").build().output
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        val record = File(mapDir, "explain.json").readText()
        File(dir, "build/test-results").deleteRecursively()
        val selected = runner(dir, "test", "-Pyoriwake.select").buildAndFail().output

        // Reader was recompiled with the new value and LimitsTest executes Limits. AlphaTest does
        // neither and, by name, ran before either class was first loaded.
        assertEquals("narrowed", decisionNotes(dir)["outcome"], selected)
        assertEquals(setOf("dev.sample.ReaderTest", "dev.sample.LimitsTest"), ranTests(dir), selected)
        assertFalse(":test would run everything" in explained, explained)
        assertContains(record, "dev.sample.Reader")
        assertFalse("constant-changed" in record, record)
    }

    /** BetaTest, pinned in its own source with a tag that needs nothing on the classpath. */
    private val taggedSecondTest = "src/test/java/dev/sample/BetaTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Tag;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        @Tag("yoriwake-always-run")
        class BetaTest {
            @Test void passes() { assertEquals(3, new Beta().thrice(1)); }
        }
    """.trimIndent()

    /**
     * Sets up the checkout, captures a map, then changes Alpha. BetaTest cannot reach that change.
     *
     * The sibling test `a change selects only the tests that reach it` runs this exact scenario
     * without a pin and asserts BetaTest is excluded. The two differ only by the pin, so a pin that
     * did nothing would make them agree.
     */
    private fun changeAlphaAfterCapture(dir: File) {
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        File(dir, "src/main/java/dev/sample/Alpha.java").writeText(
            """
            package dev.sample;
            public class Alpha { public int twice(int n) { return n + n; } }
            """.trimIndent()
        )
    }

    /**
     * A tag in the test's own source pins it, and nothing was added to the compile classpath.
     *
     * `@Tag` is standard JUnit Platform, so pinning needs no dependency and no edit beyond the tag.
     */
    @Test
    fun `a tagged test is run even though the change cannot reach it`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, taggedSecondTest)
        changeAlphaAfterCapture(dir)

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
        assertContains(output, "always-run by configuration")

        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        val rows = File(mapDir, AgentContract.DECISIONS_FILE).readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
        val beta = rows.single { it.contains("BetaTest") }.split("\t")
        assertEquals("included", beta[1], beta.toString())
        assertEquals("ALWAYS_RUN", beta[2], "the pin must be distinguishable from a selection hit")
        // The changed class behind the coverage hit is named; the pin names none.
        val reachedBy = File(mapDir, AgentContract.DECISIONS_FILE).readLines()
            .filter { it.startsWith(AgentContract.REACHED_BY_LINE_PREFIX) }
        assertTrue(reachedBy.isNotEmpty() && reachedBy.all { it.contains("AlphaTest") && it.endsWith("\tdev.sample.Alpha") }, reachedBy.toString())
    }

    /**
     * A build-script pattern pins it, with no edit to any test source at all.
     */
    @Test
    fun `a pattern in the build script pins a test the change cannot reach`(@TempDir dir: File) {
        build(
            dir,
            "build.gradle.kts" to (
                minimalBuild + System.lineSeparator() +
                    """yoriwake { alwaysRun.add("dev.sample.BetaTest") }"""
                ),
            oneClass, oneTest, secondClass, secondTest,
        )
        changeAlphaAfterCapture(dir)

        runner(dir, "test", "-Pyoriwake.select").build()

        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
    }

    /**
     * A pattern naming a class pins every test the class contains, its nested classes' included.
     *
     * The pattern also matches the class's own methods, so a pin that missed the nested tests would
     * raise no "matched NO test" warning: the user would believe the whole class protected.
     */
    @Test
    fun `a pin on a class keeps the tests of its nested class`(@TempDir dir: File) {
        val pinned = "src/test/java/dev/sample/A0PinnedTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Nested;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A0PinnedTest {
                @Test void outer() { assertEquals(1, 1); }
                @Nested class Inner {
                    @Test void passes() { assertEquals(3, new Beta().thrice(1)); }
                }
            }
        """.trimIndent()
        build(
            dir,
            "build.gradle.kts" to (
                minimalBuild + System.lineSeparator() +
                    """yoriwake { alwaysRun.add("dev.sample.A0PinnedTest") }"""
                ),
            oneClass, oneTest, secondClass, pinned, classOrderByName,
        )
        changeAlphaAfterCapture(dir)

        runner(dir, "test", "-Pyoriwake.select").build()

        // By name the pinned class runs before AlphaTest, so nothing but the pin keeps Inner.
        assertEquals(
            setOf("dev.sample.A0PinnedTest", "dev.sample.A0PinnedTest\$Inner", "dev.sample.AlphaTest"),
            ranTests(dir),
        )
    }

    /** A project annotation and a test of the change's own, for the annotation pins below. */
    private val annotationSources = arrayOf(
        "src/test/java/dev/sample/Container.java" to """
            package dev.sample;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
            public @interface Container {}
        """.trimIndent(),
        "src/test/java/dev/sample/ContainerTest.java" to """
            package dev.sample;
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
            @Container
            public @interface ContainerTest {}
        """.trimIndent(),
        // Run before AlphaTest by name, so nothing but the pin keeps them once Alpha changes.
        "src/test/java/dev/sample/A0MetaTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            @ContainerTest
            class A0MetaTest {
                @Test void passes() { assertEquals(3, new Beta().thrice(1)); }
            }
        """.trimIndent(),
        "src/test/java/dev/sample/A1Base.java" to """
            package dev.sample;
            @Container
            abstract class A1Base {}
        """.trimIndent(),
        "src/test/java/dev/sample/A1InheritedTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class A1InheritedTest extends A1Base {
                @Test void passes() { assertEquals(3, new Beta().thrice(1)); }
            }
        """.trimIndent(),
    )

    /**
     * An annotation entry pins every class carrying it, through a meta-annotation or a superclass,
     * with no edit to the tests and no pattern naming them.
     */
    @Test
    fun `an annotation in the build script pins every test class carrying it`(@TempDir dir: File) {
        build(
            dir,
            "build.gradle.kts" to (
                minimalBuild + System.lineSeparator() +
                    """yoriwake { alwaysRun.add("@dev.sample.Container") }"""
                ),
            oneClass, oneTest, secondClass, classOrderByName, *annotationSources,
        )
        changeAlphaAfterCapture(dir)

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertEquals(setOf("dev.sample.A0MetaTest", "dev.sample.A1InheritedTest", "dev.sample.AlphaTest"), ranTests(dir))
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        val rows = File(mapDir, AgentContract.DECISIONS_FILE).readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
        for (pinned in listOf("A0MetaTest", "A1InheritedTest")) {
            assertEquals("ALWAYS_RUN", rows.single { pinned in it }.split("\t")[2], rows.joinToString("\n"))
        }
        assertFalse("matched NO test" in output, output)
    }

    @Test
    fun `an annotation entry that pins nothing says so`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest, classOrderByName)
        changeAlphaAfterCapture(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.alwaysRun=@dev.sample.Missing").build().output

        assertContains(output, "matched NO test")
        assertContains(output, "@dev.sample.Missing")
    }

    @Test
    fun `an annotation entry with a star fails the build and names itself`(@TempDir dir: File) {
        build(
            dir,
            "build.gradle.kts" to (minimalBuild + System.lineSeparator() + """yoriwake { alwaysRun.add("@dev.sample.*") }"""),
            oneClass, oneTest,
        )
        ignoreBuildOutputs(dir)

        val failure = runner(dir, "test").buildAndFail().output

        assertContains(failure, "'@dev.sample.*' as an always-run annotation")
    }

    /**
     * A pattern that matches nothing is called out, because it is otherwise invisible.
     *
     * The build is green, the suite narrows exactly as it would have, and the user believes a flaky
     * test is being protected. That is indistinguishable from a suite where nothing needed pinning,
     * which is why the agent reports unmatched patterns rather than only counting hits.
     */
    @Test
    fun `a pattern that pins nothing says so`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest, classOrderByName)
        changeAlphaAfterCapture(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.alwaysRun=dev.sample.Typoo*")
            .build().output

        assertContains(output, "matched NO test")
        assertContains(output, "dev.sample.Typoo*")
        // And it changed nothing: the selection is exactly what it would have been. BetaTest runs
        // because it ran after Alpha was first loaded, and the run still narrowed.
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
        assertEquals("narrowed", decisionNotes(dir)["outcome"])
    }

    /**
     * A pattern that would pin the whole suite is refused at configuration time, not honoured.
     *
     * `*` is selection switched off wearing a configuration's clothes, and it would go on reporting
     * that it narrowed on every run.
     */
    @Test
    fun `a pattern that would pin everything fails the build and names itself`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest)
        ignoreBuildOutputs(dir)

        val failure = runner(dir, "test", "-Pyoriwake.alwaysRun=*").buildAndFail().output

        assertContains(failure, "pin every test")
        assertContains(failure, "yoriwake.disabled")
    }

    @Test
    fun `a branch with no upstream selects against main and does not claim a full run`(
        @TempDir dir: File,
    ) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, secondClass, oneTest, secondTest, classOrderByName)
        ignoreBuildOutputs(dir)
        git(dir, "-c", "init.defaultBranch=main", "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")
        runner(dir, "test").build()
        File(dir, "src/main/java/dev/sample/Alpha.java").writeText(
            """
            package dev.sample;
            public class Alpha { public int twice(int n) { return n + n; } }
            """.trimIndent()
        )

        File(dir, "build/test-results").deleteRecursively()
        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        // BetaTest ran after Alpha was first loaded in their JVM.
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
        assertEquals("narrowed", decisionNotes(dir)["outcome"])
        assertFalse(output.contains("runs in full"), "a narrowed run claimed to run in full")
        assertContains(output, Regex("""selecting against [0-9a-f]{40} \(merge base with main"""))
    }

    @Test
    fun `a coverage edge created after the capture is still caught`(@TempDir dir: File) {
        // The map records BetaTest -> Beta. BetaTest is then edited to call Alpha, an edge the map
        // never saw, and Alpha breaks. Selecting on "what changed since the last commit" would skip
        // BetaTest.
        // The edit that created the edge is itself a change since the capture, so widening the base
        // to the map's age puts BetaTest's file in the change set. Capturing only on full runs
        // rests on this.
        // The run must still narrow: an empty change set forces a full run, which would also run
        // BetaTest and let this pass whether the widening works or not.
        val thirdClass = "src/main/java/dev/sample/Gamma.java" to """
            package dev.sample;
            public class Gamma { public int quad(int n) { return n * 4; } }
        """.trimIndent()
        val thirdTest = "src/test/java/dev/sample/GammaTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class GammaTest {
                @Test void passes() { assertEquals(4, new Gamma().quad(1)); }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest,
            thirdClass, thirdTest)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")

        runner(dir, "test").build()
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        val capturedAt = File(mapDir, CoverageDecoder.CAPTURE_COMMIT_FILE)
        val a = capturedAt.readText().trim()

        // BetaTest gains a call to Alpha. The map, captured before this, records no such edge.
        File(dir, "src/test/java/dev/sample/BetaTest.java").writeText(
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class BetaTest {
                @Test void passes() { assertEquals(3, new Beta().thrice(1)); }
                @Test void alsoUsesAlpha() { assertEquals(2, new Alpha().twice(1)); }
            }
            """.trimIndent()
        )
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "new edge")

        // Now Alpha changes, in a way that breaks the caller the map does not know about.
        File(dir, "src/main/java/dev/sample/Alpha.java").writeText(
            """
            package dev.sample;
            public class Alpha { public int twice(int n) { return n * 3; } }
            """.trimIndent()
        )
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "break alpha")

        // The map is what a cache hands back: built before either commit.
        capturedAt.writeText(a + "\n")
        File(dir, "build/test-results").deleteRecursively()

        // And `yoriwakeExplain` predicts the run it stands in for: it diffs from the same widened
        // base, not the raw one.
        runner(dir, "yoriwakeExplainTest").build()
        assertContains(File(mapDir, YoriwakePlugin.EXPLANATION_FILE).readText(), "\"base\": \"$a\"")

        runner(dir, "test", "-Pyoriwake.select").buildAndFail()
        val ran = ranTests(dir)

        assertTrue(
            "dev.sample.BetaTest" in ran,
            "BetaTest gained a call to Alpha after the capture and Alpha then broke, so it must " +
                "run. Selecting only what the stale map knows skips it and the failure is lost. " +
                "Ran: $ran",
        )
        // BetaTest's edit changed a test class every test's JVM loaded at discovery, so every
        // test runs; what proves the widening is the change set it was decided on.
        val notes = decisionNotes(dir)
        assertEquals("narrowed", notes["outcome"], "a full run would let BetaTest pass unwidened")
        assertTrue(
            "dev.sample.BetaTest" in notes["input.${AgentContract.CHANGED_CLASSES_PROPERTY}"].orEmpty().split(","),
            "the widened base must put BetaTest's edit in the change set: $notes",
        )
    }

    @Test
    fun `a map older than the base widens the base to cover its age`(@TempDir dir: File) {
        // A map that outlives the run that built it, as caching one in CI does. Captured at A and
        // selected against B, anything in between is invisible, including a commit that made a test
        // reach a class for the first time.
        // Widening to the common ancestor puts everything since A back in the change set. The stamp
        // is rewritten by hand because a local run always recaptures and cannot produce a stale
        // map.
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest, classOrderByName)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")

        runner(dir, "test").build()
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        val capturedAt = File(mapDir, CoverageDecoder.CAPTURE_COMMIT_FILE)
        assertTrue(capturedAt.isFile, "the map was not stamped with the commit it was captured at")
        val a = capturedAt.readText().trim()

        File(dir, "src/main/java/dev/sample/Alpha.java")
            .writeText(
                """
                package dev.sample;
                public class Alpha { public int twice(int n) { return n + n; } }
                """.trimIndent()
            )
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "move on")
        // The map is now what a CI cache would hand back: built at A, restored onto B.
        capturedAt.writeText(a + "\n")
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(output, "widened to cover a map captured at")
        // Alpha changed in the commit the base was widened past, so its test is selected, and
        // BetaTest, which ran after Alpha was first loaded. Without the widening the change set
        // is empty and the run does not narrow.
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
        assertEquals("narrowed", decisionNotes(dir)["outcome"])
    }

    /** Reads a resource and touches no class; sorts before BetaTest, so it shares no JVM with Beta. */
    private val assetTest = "src/test/java/dev/sample/AssetTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class AssetTest {
            @Test void reads() throws Exception {
                try (var in = AssetTest.class.getResourceAsStream("/asset.txt")) {
                    assertEquals("good", new String(in.readAllBytes()).trim());
                }
            }
        }
    """.trimIndent()

    @Test
    fun `a map captured on another branch counts what differs from its capture commit as changed`(
        @TempDir dir: File,
    ) {
        // Captured on a branch whose commit fixed a resource; the user then works on a branch forked
        // before that commit. The widened base is the fork point, whose resource matches the tree, so
        // `git diff` from it misses the resource the map's records were made with.
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest,
            assetTest, classOrderByName, "src/test/resources/asset.txt" to "bad")
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")
        git(dir, "checkout", "-b", "x")
        File(dir, "src/test/resources/asset.txt").writeText("good")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-am", "fix asset")
        runner(dir, "test").build()

        git(dir, "checkout", "-b", "y", "HEAD~1")
        changeBeta(dir)
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-am", "beta")
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Pyoriwake.select").run().output

        assertTrue(
            "dev.sample.AssetTest" in ranTests(dir),
            "asset.txt differs from the tree the map was captured on, so AssetTest must run and " +
                "fail. Ran: ${ranTests(dir)}",
        )
        assertContains(output, "1 paths coverage cannot see")
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"])
    }

    @Test
    fun `a map captured on this branch's history narrows as before`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest,
            assetTest, classOrderByName, "src/test/resources/asset.txt" to "good")
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")
        git(dir, "checkout", "-b", "x")
        runner(dir, "test").build()

        changeBeta(dir)
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-am", "beta")
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(output, "1 changed classes, 0 paths coverage cannot see")
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir))
        assertEquals("narrowed", decisionNotes(dir)["outcome"])
    }

    /**
     * A Kotlin build whose test inlines the code under test, as a whole build rather than a fixture.
     *
     * `aboveZero` is inline, so its body is compiled into InlinedTest's own bytecode and coverage
     * records no edge to Inlined.kt at all. Select on that change without reading the
     * SourceDebugExtension and the one test that would fail is the one that does not run.
     */
    @Test
    fun `a change to an inline function selects the test that inlined it`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to kotlinBuild, kotlinInlined, kotlinInlinedTest,
            kotlinBelowTenTest, kotlinAlpha, kotlinAlphaTest)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")

        runner(dir, "test").build()
        assertEquals(
            setOf("dev.demokt.InlinedTest", "dev.demokt.BelowTenTest", "dev.demokt.AlphaTest"),
            ranTests(dir),
        )

        File(dir, "build/test-results").deleteRecursively()
        File(dir, "src/main/kotlin/dev/demokt/Inlined.kt").writeText(
            """
            package dev.demokt
            inline fun aboveZero(n: Int): Boolean = n >= 1
            fun belowTen(n: Int): Boolean = n < 10
            """.trimIndent()
        )

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(output, "inlined the changed sources")
        assertTrue(
            "dev.demokt.InlinedTest" in ranTests(dir),
            "the inline body lives in InlinedTest's bytecode, so a change to Inlined.kt must " +
                "select it; ran ${ranTests(dir)}",
        )
    }

    /**
     * A scan that could not finish switches selection off, rather than narrowing on silence.
     *
     * `classesInlining` answering null must reach the test JVM as `yoriwake.select=false` and run
     * everything, or the refusal is computed correctly and thrown away.
     *
     * The scan is made to fail the way a real one does: a file in the build's own output that ends
     * in `.class` and is not a class file. It sits in the main output rather than the test output,
     * so the thing under test is the plugin's reaction to an unreadable class and not JUnit's.
     */
    @Test
    fun `a scan that cannot finish switches selection off and runs everything`(@TempDir dir: File) {
        build(
            dir,
            "build.gradle.kts" to minimalBuild + """

                // An extra output directory on the test runtime classpath, inside the build dir, so
                // the inline scan treats it as this build's own output and reads what is in it.
                sourceSets["test"].runtimeClasspath += files(layout.buildDirectory.dir("extra"))
            """.trimIndent(),
            oneClass, oneTest, secondClass, secondTest,
        )
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "sample")

        File(dir, "build/extra/dev/sample").mkdirs()
        // Ends in `.class` and is not a class file, which is what a half-written or foreign entry
        // in an output directory looks like. The scan must not read past it and call itself done.
        File(dir, "build/extra/dev/sample/Broken.class").writeBytes(byteArrayOf(1, 2, 3))

        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        File(dir, "src/main/java/dev/sample/Alpha.java").writeText(
            """
            package dev.sample;
            public class Alpha { public int twice(int n) { return n + n; } }
            """.trimIndent()
        )

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(output, "could not be read, so the whole suite runs")
        // The refusal is worth nothing unless it reaches the JVM. Without the wiring, Alpha's
        // change selects AlphaTest alone and BetaTest is skipped on an answer nothing established.
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
    }

    // `belowTen` is deliberately not inline: it gives the map real coverage records for InlinedKt,
    // from BelowTenTest, so a change to Inlined.kt can narrow. Without it the map has never seen
    // InlinedKt, the selector forces a full run, and this test would pass for the wrong reason.
    private val kotlinInlined = "src/main/kotlin/dev/demokt/Inlined.kt" to """
        package dev.demokt
        inline fun aboveZero(n: Int): Boolean = n > 0
        fun belowTen(n: Int): Boolean = n < 10
    """.trimIndent()

    private val kotlinInlinedTest = "src/test/kotlin/dev/demokt/InlinedTest.kt" to """
        package dev.demokt
        import org.junit.jupiter.api.Test
        import kotlin.test.assertTrue
        class InlinedTest {
            @Test fun positive() { assertTrue(aboveZero(1)) }
        }
    """.trimIndent()

    private val kotlinBelowTenTest = "src/test/kotlin/dev/demokt/BelowTenTest.kt" to """
        package dev.demokt
        import org.junit.jupiter.api.Test
        import kotlin.test.assertTrue
        class BelowTenTest {
            @Test fun below() { assertTrue(belowTen(9)) }
        }
    """.trimIndent()

    private val kotlinAlpha = "src/main/kotlin/dev/demokt/Alpha.kt" to """
        package dev.demokt
        class Alpha { fun twice(n: Int): Int = n * 2 }
    """.trimIndent()

    private val kotlinAlphaTest = "src/test/kotlin/dev/demokt/AlphaTest.kt" to """
        package dev.demokt
        import org.junit.jupiter.api.Test
        import kotlin.test.assertEquals
        class AlphaTest {
            @Test fun twice() { assertEquals(2, Alpha().twice(1)) }
        }
    """.trimIndent()

    @Test
    fun `a changed constant runs the whole suite when the map holds no digests to compare the classes with`(
        @TempDir dir: File,
    ) {
        // javac copies a `static final` literal into every consumer, so a test that baked in the
        // old value names the holder nowhere in its bytecode and coverage records no edge to it.
        // BetaTest is that consumer. AlphaTest reaches Limits at runtime, so the map does record an
        // edge, which is what makes the narrowing possible and the miss observable. Only a
        // comparison of the compiled classes names BetaTest, and this map cannot make one.
        val limits = "src/main/java/dev/sample/Limits.java" to """
            package dev.sample;
            public class Limits {
                public static final int MAX = 10;
                public int max() { return MAX; }
            }
        """.trimIndent()
        val readsAtRuntime = "src/test/java/dev/sample/AlphaTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class AlphaTest {
                @Test void passes() { assertEquals(10, new Limits().max()); }
            }
        """.trimIndent()
        val bakedIn = "src/test/java/dev/sample/BetaTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class BetaTest {
                @Test void passes() { assertEquals(10, Limits.MAX); }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to minimalBuild, limits, readsAtRuntime, bakedIn)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit",
            "--allow-empty", "-m", "base")
        commit(dir, "sample")

        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        assertTrue(File(mapDir, CoverageDecoder.CLASS_DIGESTS_FILE).delete(), "the capture recorded no digest table")

        File(dir, "src/main/java/dev/sample/Limits.java").writeText(
            """
            package dev.sample;
            public class Limits {
                public static final int MAX = 11;
                public int max() { return MAX; }
            }
            """.trimIndent()
        )
        commit(dir, "the constant moves")

        val output = runner(dir, "test", "-Pyoriwake.select").buildAndFail().output

        assertContains(output, "declares a compile-time constant")
        assertEquals("constant-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertEquals(
            setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"),
            ranTests(dir),
            "BetaTest baked the old value into its own bytecode and names Limits nowhere, so no " +
                "coverage edge exists to select it by. It must run anyway.",
        )
    }

    @Test
    fun `a changed constant selects the test that copied it and leaves an unrelated test out`(
        @TempDir dir: File,
    ) {
        // BetaTest copied Limits.MAX and never executes Limits; its own class file is what the
        // new value changed. LimitsTest executes Limits. AlphaTest touches neither, and runs in a
        // JVM of its own: in a shared one, discovery loads every test class before the first test.
        val limits = "src/main/java/dev/sample/Limits.java" to """
            package dev.sample;
            public class Limits {
                public static final int MAX = 10;
                public int max() { return MAX; }
            }
        """.trimIndent()
        val readsAtRuntime = "src/test/java/dev/sample/LimitsTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class LimitsTest {
                @Test void passes() { assertEquals(10, new Limits().max()); }
            }
        """.trimIndent()
        val bakedIn = "src/test/java/dev/sample/BetaTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class BetaTest {
                @Test void passes() { assertEquals(10, Limits.MAX); }
            }
        """.trimIndent()
        build(
            dir, "build.gradle.kts" to minimalBuild.replace(
                "tasks.test { useJUnitPlatform() }", "tasks.test { useJUnitPlatform(); forkEvery = 1 }",
            ),
            limits, oneClass, oneTest, readsAtRuntime, bakedIn, classOrderByName,
        )
        committed(dir)
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        File(dir, "src/main/java/dev/sample/Limits.java").writeText(
            limits.second.replace("MAX = 10", "MAX = 11")
        )
        commit(dir, "the constant moves")

        val output = runner(dir, "test", "-Pyoriwake.select").buildAndFail().output

        assertEquals("narrowed", decisionNotes(dir)["outcome"], output)
        assertFalse("declares a compile-time constant" in output, output)
        assertEquals(setOf("dev.sample.BetaTest", "dev.sample.LimitsTest"), ranTests(dir), output)
        // Each JVM writes the record over the last one's, so BetaTest's rule line is not read here;
        // the rule that runs it (own-class-changed) is the selector's unit tests' to pin.
    }

    @Test
    fun `a constant another production class copied selects the tests that executed that class`(
        @TempDir dir: File,
    ) {
        // Gate copies Limits.MAX into a switch label and an annotation value, and GateTest never
        // executes Limits. Gate is recompiled with the new value, so its bytes change too.
        val limits = "src/main/java/dev/sample/Limits.java" to """
            package dev.sample;
            public class Limits {
                public static final int MAX = 10;
                public int max() { return MAX; }
            }
        """.trimIndent()
        val limit = "src/main/java/dev/sample/Limit.java" to """
            package dev.sample;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME) public @interface Limit { int value(); }
        """.trimIndent()
        val gate = "src/main/java/dev/sample/Gate.java" to """
            package dev.sample;
            public class Gate {
                @Limit(Limits.MAX)
                public String classify(int n) {
                    switch (n) {
                        case Limits.MAX: return "max";
                        default: return "other";
                    }
                }
            }
        """.trimIndent()
        val limitsTest = "src/test/java/dev/sample/LimitsTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class LimitsTest {
                @Test void max() { assertEquals(10, new Limits().max()); }
            }
        """.trimIndent()
        val gateTest = "src/test/java/dev/sample/GateTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;
            class GateTest {
                @Test void atTheLimit() throws Exception {
                    assertEquals("max", new Gate().classify(10));
                    assertEquals(10, Gate.class.getMethod("classify", int.class).getAnnotation(Limit.class).value());
                }
            }
        """.trimIndent()
        build(
            dir, "build.gradle.kts" to minimalBuild,
            oneClass, oneTest, limits, limit, gate, limitsTest, gateTest, classOrderByName,
        )
        committed(dir)

        runner(dir, "test").build()
        val gateClass = File(dir, "build/classes/java/main/dev/sample/Gate.class")
        val before = gateClass.readBytes()
        File(dir, "build/test-results").deleteRecursively()
        File(dir, "src/main/java/dev/sample/Limits.java").writeText(
            limits.second.replace("MAX = 10", "MAX = 11")
        )
        commit(dir, "the constant moves")

        val output = runner(dir, "test", "-Pyoriwake.select").buildAndFail().output

        assertFalse(before.contentEquals(gateClass.readBytes()), "Gate was not recompiled with the new value")
        assertFalse("declares a compile-time constant" in output, output)
        assertTrue("dev.sample.GateTest" in ranTests(dir), "GateTest executes the copy; ran ${ranTests(dir)}")
    }

    @Test
    fun `an inline function another production class inlined selects the tests that executed that class`(
        @TempDir dir: File,
    ) {
        val caller = "src/main/kotlin/dev/demokt/Caller.kt" to """
            package dev.demokt
            class Caller { fun check(n: Int): Boolean = aboveZero(n) }
        """.trimIndent()
        val callerTest = "src/test/kotlin/dev/demokt/CallerTest.kt" to """
            package dev.demokt
            import org.junit.jupiter.api.Test
            import kotlin.test.assertTrue
            class CallerTest {
                @Test fun positive() { assertTrue(Caller().check(1)) }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to kotlinBuild, kotlinInlined, caller, callerTest, kotlinBelowTenTest,
            kotlinAlpha, kotlinAlphaTest)
        committed(dir)

        runner(dir, "test").build()
        val callerClass = File(dir, "build/classes/kotlin/main/dev/demokt/Caller.class")
        val before = callerClass.readBytes()
        File(dir, "build/test-results").deleteRecursively()
        File(dir, "src/main/kotlin/dev/demokt/Inlined.kt").writeText(
            kotlinInlined.second.replace("n > 0", "n >= 1")
        )
        commit(dir, "the inline body moves")

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertFalse(before.contentEquals(callerClass.readBytes()), "Caller was not recompiled with the new body")
        assertContains(output, "inlined the changed sources")
        assertTrue("dev.demokt.CallerTest" in ranTests(dir), "CallerTest executes the inlined body; ran ${ranTests(dir)}")
    }

    // A capture under a method-level framework filter dates the map without the method it left out.
    // The next unfiltered selection must still run that method, though the map holds every other
    // test of its class. One JVM per class, so no shared-JVM rule selects BetaTest on its own.

    private fun filteredBuild(dependencies: String, framework: String) = """
        plugins {
            java
            jacoco
            id("io.github.zeuspizza.yoriwake")
        }
        repositories { mavenCentral() }
        dependencies {
            $dependencies
        }
        tasks.test { $framework; forkEvery = 1 }
    """.trimIndent()

    /** `class#method` of every test the last build ran. */
    private fun ranMethods(dir: File): Set<String> =
        File(dir, "build/test-results/test").listFiles { f: File -> f.name.endsWith(".xml") }.orEmpty()
            .flatMap { file ->
                Regex("""<testcase name="([^"(]+)(?:\(\))?" classname="([^"]+)"""")
                    .findAll(file.readText()).map { "${it.groupValues[2]}#${it.groupValues[1]}" }
            }
            .toSet()

    private fun mapTestIds(dir: File): List<String> {
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        return File(mapDir, "coverage.tsv").readLines().map { it.split("\t").last() }
    }

    /**
     * Captures whole, then under `-Pquick`, which leaves `BetaTest.slow` out; then changes Alpha
     * and selects with [selectArgs]. Returns what the selection ran.
     */
    private fun methodLeftOutBySelection(
        dir: File,
        buildScript: String,
        vararg sources: Pair<String, String>,
        selectArgs: List<String>,
    ): Set<String> {
        build(dir, "build.gradle.kts" to buildScript, oneClass, betaClass, *sources)
        committed(dir)
        runner(dir, "test").build()
        assertTrue("dev.sample.BetaTest#slow" in ranMethods(dir), "the whole capture ran ${ranMethods(dir)}")

        changeBeta(dir)
        commit(dir, "a change")
        File(dir, "build/test-results").deleteRecursively()
        runner(dir, "test", "-Pquick").build()
        assertEquals(setOf("dev.sample.AlphaTest#passes", "dev.sample.BetaTest#fast"), ranMethods(dir))
        assertTrue(mapTestIds(dir).none { "slow" in it }, "the filtered capture kept BetaTest.slow in the map")
        assertTrue(mapTestIds(dir).any { "fast" in it }, "the filtered capture lost BetaTest.fast")

        File(dir, "src/main/java/dev/sample/Alpha.java").writeText(
            """
            package dev.sample;
            public class Alpha { public int twice(int n) { return n + n; } }
            """.trimIndent()
        )
        File(dir, "build/test-results").deleteRecursively()
        runner(dir, "test", "-Pyoriwake.select", *selectArgs.toTypedArray()).build()
        return ranMethods(dir)
    }

    private val alphaJUnit4 = "src/test/java/dev/sample/AlphaTest.java" to """
        package dev.sample;
        import org.junit.Test;
        import static org.junit.Assert.assertEquals;
        public class AlphaTest {
            @Test public void passes() { assertEquals(2, new Alpha().twice(1)); }
        }
    """.trimIndent()

    @Test
    fun `a method a category filter left out of the capture runs on the next selection`(@TempDir dir: File) {
        val ran = methodLeftOutBySelection(
            dir,
            filteredBuild(
                """testImplementation("junit:junit:4.13.2")""",
                "useJUnit { if (project.hasProperty(\"quick\")) excludeCategories(\"dev.sample.Slow\") }",
            ),
            alphaJUnit4,
            "src/test/java/dev/sample/Slow.java" to "package dev.sample;\npublic interface Slow {}",
            "src/test/java/dev/sample/BetaTest.java" to """
                package dev.sample;
                import org.junit.Test;
                import org.junit.experimental.categories.Category;
                import static org.junit.Assert.assertEquals;
                public class BetaTest {
                    @Test public void fast() { assertEquals(3, new Beta().thrice(1)); }
                    @Category(Slow.class) @Test public void slow() { assertEquals(6, new Beta().thrice(2)); }
                }
            """.trimIndent(),
            selectArgs = listOf("-Pyoriwake.internal.classSelection"),
        )

        assertTrue("dev.sample.BetaTest#slow" in ran, "ran $ran")
    }

    @Test
    fun `a method a group filter left out of the capture runs on the next selection`(@TempDir dir: File) {
        val ran = methodLeftOutBySelection(
            dir,
            filteredBuild(
                """testImplementation("org.testng:testng:7.10.2")""",
                "useTestNG { if (project.hasProperty(\"quick\")) excludeGroups(\"slow\") }",
            ),
            "src/test/java/dev/sample/AlphaTest.java" to """
                package dev.sample;
                import org.testng.annotations.Test;
                import static org.testng.Assert.assertEquals;
                public class AlphaTest {
                    @Test public void passes() { assertEquals(new Alpha().twice(1), 2); }
                }
            """.trimIndent(),
            "src/test/java/dev/sample/BetaTest.java" to """
                package dev.sample;
                import org.testng.annotations.Test;
                import static org.testng.Assert.assertEquals;
                public class BetaTest {
                    @Test public void fast() { assertEquals(new Beta().thrice(1), 3); }
                    @Test(groups = "slow") public void slow() { assertEquals(new Beta().thrice(2), 6); }
                }
            """.trimIndent(),
            selectArgs = listOf("-Pyoriwake.internal.classSelection"),
        )

        assertTrue("dev.sample.BetaTest#slow" in ran, "ran $ran")
    }

    @Test
    fun `a method a tag filter left out of the capture runs on the next selection`(@TempDir dir: File) {
        val ran = methodLeftOutBySelection(
            dir,
            filteredBuild(
                """testImplementation(platform("org.junit:junit-bom:5.11.4"))
            testImplementation("org.junit.jupiter:junit-jupiter")
            testRuntimeOnly("org.junit.platform:junit-platform-launcher")""",
                "useJUnitPlatform { if (project.hasProperty(\"quick\")) excludeTags(\"slow\") }",
            ),
            "src/test/java/dev/sample/AlphaTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class AlphaTest {
                    @Test void passes() { assertEquals(2, new Alpha().twice(1)); }
                }
            """.trimIndent(),
            "src/test/java/dev/sample/BetaTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.*;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class BetaTest {
                    @Test void fast() { assertEquals(3, new Beta().thrice(1)); }
                    @Tag("slow") @Test void slow() { assertEquals(6, new Beta().thrice(2)); }
                }
            """.trimIndent(),
            selectArgs = listOf("-Pyoriwake.internal.classSelection"),
        )

        assertTrue("dev.sample.BetaTest#slow" in ran, "ran $ran")
        assertEquals("not-in-map", decisionReasons(dir).filterKeys { "slow" in it }.values.single().lowercase().replace('_', '-'))
    }

    @Test
    fun `a data file edited inside a submodule that ignores dirty trees runs the test that reads it`(
        @TempDir dir: File,
    ) {
        val ran = submoduleDataChanged(dir, ignore = "dirty") { lib -> File(lib, "data/mode.txt").writeText("lenient") }

        assertContains(ran, "dev.sample.ASubmoduleDataTest")
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"])
    }

    @Test
    fun `a data file committed inside a submodule that ignores all changes runs the test that reads it`(
        @TempDir dir: File,
    ) {
        // The new submodule commit is committed in the project too, so only the diff from the base
        // can see it: the working tree matches HEAD.
        val ran = submoduleDataChanged(dir, ignore = "all", base = "HEAD~1") { lib ->
            File(lib, "data/mode.txt").writeText("lenient")
            commit(lib, "lenient")
            // Newer git leaves an `ignore = all` submodule out of `git add .` unless forced.
            git(dir, "add", "-f", "lib")
            commit(dir, "bump")
        }

        assertContains(ran, "dev.sample.ASubmoduleDataTest")
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"])
    }

    @Test
    fun `a submodule edit a capture saw and then reverted runs the test that reads it`(@TempDir dir: File) {
        // Clean again, the submodule is in no diff: only the snapshot of the capture that saw the
        // edit can say the test saw content that is gone.
        val ran = submoduleDataChanged(
            dir, ignore = "dirty",
            beforeCapture = { lib -> File(lib, "data/mode.txt").writeText("lenient") },
        ) { lib -> git(lib, "checkout", "--", ".") }

        assertContains(ran, "dev.sample.ASubmoduleDataTest")
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"])
    }

    @Test
    fun `a data file edited inside a submodule nested in one whose gitmodules ignores it runs the test that reads it`(
        @TempDir dir: File,
    ) {
        val ran = submoduleDataChanged(dir, ignore = "none", nestedIgnoring = true) { lib ->
            File(lib, "data/mode.txt").writeText("lenient")
        }

        assertContains(ran, "dev.sample.ASubmoduleDataTest")
        assertEquals("unmappable-paths", decisionNotes(dir)["full-run-kind"])
    }

    /**
     * A captured build whose test reads `lib/data/mode.txt` from a submodule `lib` that the
     * committed `.gitmodules` tells git to [ignore]. [beforeCapture] and [afterCapture] change the
     * submodule, Beta changes beside it, and the tests a selecting run against [base] ran come back.
     * With [nestedIgnoring], `lib/data` is a submodule of `lib` that `lib`'s own `.gitmodules` ignores.
     * The data test sorts before BetaTest, so the Beta change alone never selects it.
     */
    private fun submoduleDataChanged(
        dir: File,
        ignore: String,
        base: String = "HEAD",
        nestedIgnoring: Boolean = false,
        beforeCapture: (File) -> Unit = {},
        afterCapture: (File) -> Unit,
    ): Set<String> {
        build(
            dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest,
            classOrderByName,
            ".gitmodules" to "[submodule \"lib\"]\n\tpath = lib\n\turl = ./lib\n\tignore = $ignore\n",
            "src/test/java/dev/sample/ASubmoduleDataTest.java" to """
                package dev.sample;
                import java.nio.file.Files;
                import java.nio.file.Paths;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertFalse;
                class ASubmoduleDataTest {
                    @Test void reads() throws Exception { assertFalse(Files.readString(Paths.get("lib/data/mode.txt")).isEmpty()); }
                }
            """.trimIndent(),
        )
        val lib = File(dir, "lib")
        File(lib, "data/mode.txt").apply { parentFile.mkdirs() }.writeText("strict")
        if (nestedIgnoring) {
            git(File(lib, "data"), "init")
            commit(File(lib, "data"), "data")
            File(lib, ".gitmodules").writeText("[submodule \"data\"]\n\tpath = data\n\turl = ./data\n\tignore = all\n")
        }
        git(lib, "init")
        commit(lib, "data")
        committed(dir)
        beforeCapture(lib)
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()

        changeBeta(dir)
        afterCapture(lib)
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=$base").build().output

        return ranTests(dir).also { assertTrue(it.isNotEmpty(), output) }
    }
}
