package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A file in the source tree that the build or its own tests write keeps forcing every selecting
 * run, whether a test, a task or a hand wrote it, and wherever it lies.
 */
class TestWrittenFilesFunctionalTest : FunctionalTestSupport() {

    private fun app(dir: File) = File(dir, "app")

    /**
     * Alpha and Beta with their tests in an `app` module, committed. The settings file names `app`,
     * so every path under it is one a build script names and none is discharged as unreadable.
     */
    private fun fixture(
        dir: File,
        appBuild: String = "",
        vararg extra: Pair<String, String>,
    ) {
        build(
            dir,
            "build.gradle.kts" to "",
            "app/build.gradle.kts" to minimalBuild + "\n" + appBuild.trimIndent(),
            *arrayOf(oneClass, oneTest, secondClass, secondTest, classOrderByName, *extra)
                .map { (path, content) -> "app/$path" to content }.toTypedArray(),
        )
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\ninclude(\"app\")\n")
        ignoreBuildOutputs(dir)
        File(dir, ".gitignore").appendText("\n*.log\nstate.txt\ngenerated.txt\ngen/\n")
        git(dir, "init")
        commit(dir, "base")
    }

    private fun capture(dir: File, vararg args: String) {
        runner(dir, ":app:test", *args).build()
    }

    private fun select(dir: File, vararg args: String): String {
        File(app(dir), "build/test-results").deleteRecursively()
        return runner(dir, ":app:test", "-Pyoriwake.select", *args).build().output
    }

    /** What `yoriwakeExplain` would say now, run before the selecting build so the tree is the same. */
    private fun explain(dir: File, vararg args: String): String =
        runner(dir, ":app:yoriwakeExplainTest", *args).build().output

    /** explain.json's forcing paths, each with its origin token, or null for one listed without. */
    private fun explainedOrigins(dir: File): Map<String, String?> {
        val json = File(mapDir(dir), "explain.json").readText()
        val list = assertNotNull(Regex(""""forcingPathOrigins": \[(.*?)]""", RegexOption.DOT_MATCHES_ALL).find(json), json)
        return Regex("""\{ "path": "([^"]*)", "origin": (?:null|"([^"]*)") }""").findAll(list.groupValues[1])
            .associate { it.groupValues[1] to it.groupValues[2].ifEmpty { null } }
    }

    /** The console lines of `:app:test` that name [path]. */
    private fun linesNaming(output: String, path: String) =
        output.lines().filter { it.startsWith("[yoriwake] :app:test: ") && path in it }

    /** The one identifier the build-directory remedy names, whatever its sentence says. */
    private val buildDirectoryRemedy = "derby.stream.error.file"

    private fun assertNamedWithRemedy(output: String, path: String) {
        val lines = linesNaming(output, path)
        assertTrue(lines.isNotEmpty() && lines.all { buildDirectoryRemedy in it }, output)
    }

    private fun assertNamedWithoutRemedy(output: String, path: String) {
        val lines = linesNaming(output, path)
        assertTrue(lines.isNotEmpty() && lines.none { buildDirectoryRemedy in it }, output)
    }

    private val logWriterTest = "src/test/java/dev/sample/AaWritesLogTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import java.nio.file.Files;
        import java.nio.file.Path;
        class AaWritesLogTest {
            @Test void logs() throws Exception {
                Files.writeString(Path.of(System.getProperty("log.file", "run.log")), "ran at " + System.currentTimeMillis());
            }
        }
    """.trimIndent()

    private val withLogWriter = setOf("dev.sample.AaWritesLogTest", "dev.sample.AlphaTest", "dev.sample.BetaTest")

    @Test
    fun `a file a test writes during the capture forces the next selecting run`(@TempDir dir: File) {
        fixture(dir, extra = arrayOf(logWriterTest))
        capture(dir)
        changeBeta(app(dir))

        explain(dir)
        val output = select(dir)

        assertEquals(withLogWriter, ranTests(app(dir)), output)
        assertEquals("unmappable-paths", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], output)
        assertEquals("written-during-capture", explainedOrigins(dir)["app/run.log"])
        assertNamedWithRemedy(output, "app/run.log")
    }

    @Test
    fun `a file one test writes and a later test reads runs the reader after a hand edit`(@TempDir dir: File) {
        fixture(
            dir,
            extra = arrayOf(
                "src/main/java/dev/sample/Legacy.java" to """
                    package dev.sample;
                    public class Legacy { public int value() { return 1; } }
                """.trimIndent(),
                "src/test/java/dev/sample/AaStateWriterTest.java" to """
                    package dev.sample;
                    import org.junit.jupiter.api.Test;
                    import java.nio.file.Files;
                    import java.nio.file.Path;
                    class AaStateWriterTest {
                        @Test void writes() throws Exception { Files.writeString(Path.of("state.txt"), "y"); }
                    }
                """.trimIndent(),
                "src/test/java/dev/sample/AbStateReaderTest.java" to """
                    package dev.sample;
                    import org.junit.jupiter.api.Test;
                    import java.nio.file.Files;
                    import java.nio.file.Path;
                    import static org.junit.jupiter.api.Assertions.assertEquals;
                    class AbStateReaderTest {
                        @Test void reads() throws Exception {
                            if (Files.readString(Path.of("state.txt")).equals("x")) assertEquals(1, new Legacy().value());
                        }
                    }
                """.trimIndent(),
            ),
        )
        capture(dir)
        File(app(dir), "state.txt").writeText("x")
        File(app(dir), "src/main/java/dev/sample/Legacy.java").writeText(
            """
            package dev.sample;
            public class Legacy { public int value() { return 2 - 1; } }
            """.trimIndent()
        )

        explain(dir)
        val output = select(dir)

        assertEquals(
            setOf("dev.sample.AaStateWriterTest", "dev.sample.AbStateReaderTest", "dev.sample.AlphaTest", "dev.sample.BetaTest"),
            ranTests(app(dir)),
            output,
        )
        assertEquals("unmappable-paths", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], output)
        assertEquals("written-during-capture", explainedOrigins(dir)["app/state.txt"])
        assertNamedWithRemedy(output, "app/state.txt")
    }

    @Test
    fun `a file a test created during the capture forces once deleted, as in a fresh checkout`(@TempDir dir: File) {
        fixture(dir, extra = arrayOf(logWriterTest))
        capture(dir)
        File(app(dir), "run.log").delete()
        changeBeta(app(dir))

        explain(dir)
        val output = select(dir)

        assertEquals(withLogWriter, ranTests(app(dir)), output)
        assertEquals("unmappable-paths", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], output)
        assertEquals("written-during-capture", explainedOrigins(dir)["app/run.log"])
        assertNamedWithRemedy(output, "app/run.log")
    }

    /** Writes an ignored resource into a main resource directory from the `info` property. */
    private val infoGenerator = """
        val generateInfo by tasks.registering {
            val info = providers.gradleProperty("info").orElse("a")
            val out = layout.projectDirectory.file("gen/main/resources/info.properties")
            inputs.property("info", info)
            outputs.file(out)
            doLast { out.asFile.apply { parentFile.mkdirs() }.writeText("info=" + info.get() + "\n") }
        }
        sourceSets.main { resources.srcDir("gen/main/resources") }
        tasks.processResources { dependsOn(generateInfo) }
    """

    @Test
    fun `a resource the selecting build regenerates into a source directory refuses the run as stale`(
        @TempDir dir: File,
    ) {
        // The build before the capture leaves the resource present and its generator up to date,
        // so the capture starts and ends with the same file.
        fixture(dir, infoGenerator)
        runner(dir, ":app:processResources", "-Pinfo=a").build()
        capture(dir, "-Pinfo=a")
        changeBeta(app(dir))

        val output = select(dir, "-Pinfo=b")

        assertEquals(both, ranTests(app(dir)), output)
        assertEquals("change-set-stale", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        // Not explained: the explain build would regenerate the resource first.
        assertNamedWithoutRemedy(output, "app/gen/**")
    }

    @Test
    fun `a resource an earlier build regenerated into a source directory forces the selecting run`(
        @TempDir dir: File,
    ) {
        fixture(dir, infoGenerator)
        runner(dir, ":app:processResources", "-Pinfo=a").build()
        capture(dir, "-Pinfo=a")
        runner(dir, ":app:processResources", "-Pinfo=b").build()
        changeBeta(app(dir))

        explain(dir, "-Pinfo=b")
        val output = select(dir, "-Pinfo=b")

        assertEquals(both, ranTests(app(dir)), output)
        assertEquals("unmappable-paths", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], output)
        assertEquals("generated-in-sources", explainedOrigins(dir)["app/gen/main/resources/info.properties"])
        assertNamedWithoutRemedy(output, "app/gen/**")
    }

    @Test
    fun `a file a build task writes outside the source directories before the tests forces the selecting run`(
        @TempDir dir: File,
    ) {
        fixture(
            dir,
            """
            val writeGenerated by tasks.registering {
                val out = layout.projectDirectory.file("generated.txt")
                doLast { out.asFile.writeText("generated") }
            }
            tasks.test { dependsOn(writeGenerated) }
            """,
        )
        capture(dir)
        changeBeta(app(dir))

        explain(dir)
        val output = select(dir)

        assertEquals(both, ranTests(app(dir)), output)
        assertEquals("unmappable-paths", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], output)
        assertEquals("written-during-capture", explainedOrigins(dir)["app/generated.txt"])
        assertNamedWithRemedy(output, "app/generated.txt")
    }

    @Test
    fun `an untracked fixture added after the capture forces the selecting run`(@TempDir dir: File) {
        fixture(dir)
        capture(dir)
        File(app(dir), "fixtures/data.json").apply { parentFile.mkdirs() }.writeText("{}")
        changeBeta(app(dir))

        explain(dir)
        val output = select(dir)

        assertEquals(both, ranTests(app(dir)), output)
        assertEquals("unmappable-paths", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], output)
        assertEquals("untracked", explainedOrigins(dir)["app/fixtures/data.json"])
        assertNamedWithoutRemedy(output, "app/fixtures/**")
    }

    @Test
    fun `a tracked golden file a test rewrites, then edited and committed, forces the selecting run`(
        @TempDir dir: File,
    ) {
        fixture(
            dir,
            extra = arrayOf(
                "golden.txt" to "expected",
                "src/test/java/dev/sample/AaGoldenTest.java" to """
                    package dev.sample;
                    import org.junit.jupiter.api.Test;
                    import java.nio.file.Files;
                    import java.nio.file.Path;
                    class AaGoldenTest {
                        @Test void rewrites() throws Exception { Files.writeString(Path.of("golden.txt"), "expected"); }
                    }
                """.trimIndent(),
            ),
        )
        capture(dir)
        File(app(dir), "golden.txt").writeText("expected again")
        commit(dir, "golden")
        changeBeta(app(dir))

        explain(dir)
        val output = select(dir)

        assertEquals(
            setOf("dev.sample.AaGoldenTest", "dev.sample.AlphaTest", "dev.sample.BetaTest"),
            ranTests(app(dir)),
            output,
        )
        assertEquals("unmappable-paths", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], output)
        val explained = explainedOrigins(dir)
        assertTrue("app/golden.txt" in explained, explained.toString())
        assertNull(explained["app/golden.txt"])
        assertEquals(
            listOf(
                "[yoriwake] :app:test: 1 changed tracked path coverage cannot see forces this run: app/golden.txt. " +
                    "List \"app/golden.txt\" in pathIgnore if no test or build step reads it.",
            ),
            linesNaming(output, "app/golden.txt"), output,
        )
    }

    @Test
    fun `a tracked resource deleted and committed since the base gets no origin`(@TempDir dir: File) {
        fixture(dir, extra = arrayOf("src/main/resources/data.txt" to "data"))
        capture(dir)
        git(dir, "checkout", "-b", "feature")
        git(dir, "rm", "-q", "app/src/main/resources/data.txt")
        commit(dir, "drop data")
        changeBeta(app(dir))

        explain(dir)
        val output = select(dir)

        assertEquals(both, ranTests(app(dir)), output)
        val explained = explainedOrigins(dir)
        assertTrue("app/src/main/resources/data.txt" in explained, explained.toString())
        assertNull(explained["app/src/main/resources/data.txt"])
        assertEquals(
            listOf("[yoriwake] :app:test: 1 changed tracked path coverage cannot see forces this run: app/src/main/resources/data.txt."),
            linesNaming(output, "app/src/main/resources/data.txt"), output,
        )
    }

    @Test
    fun `a test that writes its file under the build directory leaves the selecting run narrowed`(
        @TempDir dir: File,
    ) {
        fixture(
            dir,
            """
            tasks.test { systemProperty("log.file", layout.buildDirectory.file("run.log").get().asFile.absolutePath) }
            """,
            logWriterTest,
        )
        capture(dir)
        changeBeta(app(dir))

        val output = select(dir)

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(app(dir)), output)
        assertNull(decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], output)
        assertNull(decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertEquals(emptyList(), linesNaming(output, "run.log"), output)
    }

    @Test
    fun `a file a test writes is named untracked when the map has no record of the capture`(@TempDir dir: File) {
        fixture(dir, extra = arrayOf(logWriterTest))
        capture(dir)
        // As a map written before the record existed.
        assertTrue(movedFile(dir).delete())
        changeBeta(app(dir))

        explain(dir)
        val output = select(dir)

        assertEquals(withLogWriter, ranTests(app(dir)), output)
        assertEquals("unmappable-paths", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], output)
        assertEquals("untracked", explainedOrigins(dir)["app/run.log"])
        assertNamedWithoutRemedy(output, "app/run.log")
    }

    @Test
    fun `a file another module's task writes into its main resources is named as in the sources`(
        @TempDir dir: File,
    ) {
        fixture(
            dir,
            """
            dependencies { implementation(project(":lib")) }
            tasks.test { dependsOn(":lib:writeStamp") }
            """,
        )
        File(dir, "lib/build.gradle.kts").apply { parentFile.mkdirs() }.writeText(
            """
            plugins { java }
            // Only in the capture build, so the selecting build leaves the file as the capture did.
            val writeStamp by tasks.registering {
                val on = providers.gradleProperty("stamp")
                val out = layout.projectDirectory.file("src/main/resources/stamp.txt")
                onlyIf { on.isPresent }
                doLast { out.asFile.apply { parentFile.mkdirs() }.writeText("at " + System.nanoTime()) }
            }
            """.trimIndent()
        )
        File(dir, "settings.gradle.kts").appendText("include(\"lib\")\n")
        File(dir, ".gitignore").appendText("stamp.txt\n")
        commit(dir, "lib")
        capture(dir, "-Pstamp")
        changeBeta(app(dir))

        explain(dir)
        val output = select(dir)

        assertEquals(both, ranTests(app(dir)), output)
        assertEquals("generated-in-sources", explainedOrigins(dir)["lib/src/main/resources/stamp.txt"])
        assertNamedWithoutRemedy(output, "lib/src/**")
    }

    @Test
    fun `a file a task writes into the test resources during the capture is named as in the sources`(
        @TempDir dir: File,
    ) {
        fixture(
            dir,
            """
            val writeFixture by tasks.registering {
                val on = providers.gradleProperty("fixture")
                val out = layout.projectDirectory.file("src/test/resources/fixture.txt")
                onlyIf { on.isPresent }
                doLast { out.asFile.writeText("at " + System.nanoTime()) }
            }
            tasks.test { dependsOn(writeFixture) }
            """,
        )
        File(dir, ".gitignore").appendText("fixture.txt\n")
        commit(dir, "ignore")
        capture(dir, "-Pfixture")
        changeBeta(app(dir))

        explain(dir)
        val output = select(dir)

        assertEquals(both, ranTests(app(dir)), output)
        assertEquals("generated-in-sources", explainedOrigins(dir)["app/src/test/resources/fixture.txt"])
        assertNamedWithoutRemedy(output, "app/src/test/resources/fixture.txt")
    }

    @Test
    fun `an edited build script beside a test-written file gets no line of its own`(@TempDir dir: File) {
        fixture(dir, extra = arrayOf(logWriterTest))
        capture(dir)
        File(app(dir), "build.gradle.kts").appendText("\n// touched\n")
        changeBeta(app(dir))

        explain(dir)
        val output = select(dir)

        assertEquals(withLogWriter, ranTests(app(dir)), output)
        val explained = explainedOrigins(dir)
        assertEquals("written-during-capture", explained["app/run.log"])
        // Judged by what it does to the test task, which it leaves as recorded: no forcing path at all.
        assertNull(explained["app/build.gradle.kts"])
        assertNamedWithRemedy(output, "app/run.log")
        assertEquals(
            emptyList(),
            linesNaming(output, "app/build.gradle.kts").filterNot { "leave what the test task runs its tests with" in it },
            output,
        )
    }

    @Test
    fun `seven test-written files are named five at a time`(@TempDir dir: File) {
        fixture(
            dir,
            extra = arrayOf(
                "src/test/java/dev/sample/AaWritesSevenTest.java" to """
                    package dev.sample;
                    import org.junit.jupiter.api.Test;
                    import java.nio.file.Files;
                    import java.nio.file.Path;
                    class AaWritesSevenTest {
                        @Test void writes() throws Exception {
                            for (int i = 1; i <= 7; i++) Files.writeString(Path.of("f" + i + ".log"), "" + System.nanoTime());
                        }
                    }
                """.trimIndent(),
            ),
        )
        capture(dir)
        changeBeta(app(dir))

        val output = select(dir)

        val named = linesNaming(output, "app/f1.log")
        assertEquals(1, named.size, output)
        (2..5).forEach { assertContains(named.single(), "app/f$it.log") }
        assertContains(named.single(), "and 2 more")
        assertEquals(emptyList(), linesNaming(output, "app/f6.log"), output)
        assertEquals(emptyList(), linesNaming(output, "app/f7.log"), output)
    }

    @Test
    fun `explain gives each kind of forcing path its own token and names a tracked one without`(@TempDir dir: File) {
        fixture(dir, infoGenerator, logWriterTest, "../gradle/wrapper/gradle-wrapper.properties" to "distributionUrl=x\n")
        runner(dir, ":app:processResources", "-Pinfo=a").build()
        capture(dir, "-Pinfo=a")
        runner(dir, ":app:processResources", "-Pinfo=b").build()
        File(app(dir), "fixtures/data.json").apply { parentFile.mkdirs() }.writeText("{}")
        File(dir, "gradle/wrapper/gradle-wrapper.properties").appendText("# touched\n")

        val output = explain(dir, "-Pinfo=b")

        val explained = explainedOrigins(dir)
        assertEquals("written-during-capture", explained["app/run.log"], explained.toString())
        assertEquals("generated-in-sources", explained["app/gen/main/resources/info.properties"], explained.toString())
        assertEquals("untracked", explained["app/fixtures/data.json"], explained.toString())
        assertTrue("gradle/wrapper/gradle-wrapper.properties" in explained, explained.toString())
        assertNull(explained["gradle/wrapper/gradle-wrapper.properties"])
        assertNamedWithRemedy(output, "app/run.log")
        assertNamedWithoutRemedy(output, "app/gen/**")
        assertNamedWithoutRemedy(output, "app/fixtures/**")
        assertEquals(
            listOf("[yoriwake] :app:test: 1 changed tracked path coverage cannot see forces this run: gradle/wrapper/gradle-wrapper.properties."),
            linesNaming(output, "gradle/wrapper/gradle-wrapper.properties"), output,
        )
    }

    /**
     * A build that, like many, regenerates ignored files on every run: a versions resource from
     * the `stamp` property into its own resource directory, and a package manager's tree beside a
     * tracked package file.
     */
    private val regeneratingBuild = """
        val generateVersions by tasks.registering {
            val stamp = providers.gradleProperty("stamp").orElse(System.currentTimeMillis().toString())
            val out = layout.projectDirectory.file("gen-src/main/resources/META-INF/app.versions.properties")
            inputs.property("stamp", stamp)
            outputs.file(out)
            doLast { out.asFile.apply { parentFile.mkdirs() }.writeText("stamp=" + stamp.get() + "\n") }
        }
        sourceSets.main { resources.srcDir("gen-src/main/resources") }
        tasks.processResources { dependsOn(generateVersions) }
        val installPackages by tasks.registering {
            val modules = layout.projectDirectory.dir("web/node_modules")
            outputs.dir(modules)
            doLast { (1..300).forEach { modules.file("m" + it + "/index.js").asFile.apply { parentFile.mkdirs() }.writeText("// " + it) } }
        }
        tasks.test { dependsOn(installPackages) }
    """

    private fun regeneratingFixture(dir: File, appBuild: String = "", vararg extra: Pair<String, String>) {
        fixture(dir, regeneratingBuild + appBuild, "web/package.json" to "{}", *extra)
        File(dir, ".gitignore").appendText("gen-src/\nnode_modules/\n")
        commit(dir, "ignore generated")
    }

    @Test
    fun `a run forced by regenerated ignored directories names them and how to list them`(@TempDir dir: File) {
        regeneratingFixture(dir)
        capture(dir, "-Pstamp=a")
        runner(dir, ":app:processResources", "-Pstamp=b").build()
        changeBeta(app(dir))

        val output = select(dir, "-Pstamp=b")

        assertEquals(both, ranTests(app(dir)), output)
        assertEquals("unmappable-paths", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], output)
        // A resource directory of the build's: pathIgnore keeps it, so no glob is offered for it.
        val generated = linesNaming(output, "app/gen-src/**")
        assertEquals(1, generated.size, output)
        assertContains(generated.single(), "app/gen-src/** is under a source directory, which pathIgnore never leaves out")
        val modules = linesNaming(output, "app/web/node_modules/** (300 files)")
        assertEquals(1, modules.size, output)
        assertContains(modules.single(), "pathIgnore: \"app/web/node_modules/**\"")
        assertEquals(emptyList(), linesNaming(output, "app/web/node_modules/m1/"), output)
    }

    /** Reads the regenerated versions resource the way a test can: through the classpath. */
    private val versionsReaderTest = "src/test/java/dev/sample/VersionsTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import java.io.InputStream;
        import static org.junit.jupiter.api.Assertions.assertNotNull;
        class VersionsTest {
            @Test void reads() throws Exception {
                try (InputStream in = getClass().getResourceAsStream("/META-INF/app.versions.properties")) {
                    assertNotNull(in);
                    in.readAllBytes();
                }
            }
        }
    """.trimIndent()

    /**
     * The two directories left out with notReadByTests, which, unlike pathIgnore, also leaves out
     * files under a source directory: while it exists, doing so must stay safe.
     */
    private val listedAsNamed = """
        yoriwake { notReadByTests.addAll("app/gen-src/*", "app/web/node_modules/*") }
    """

    @Test
    fun `with the named directories listed, a regenerated resource still runs the test that reads it`(
        @TempDir dir: File,
    ) {
        regeneratingFixture(dir, listedAsNamed, versionsReaderTest)
        capture(dir, "-Pstamp=a")
        runner(dir, ":app:processResources", "-Pstamp=b").build()

        val output = select(dir, "-Pstamp=b")

        assertEquals(setOf("dev.sample.VersionsTest"), ranTests(app(dir)), output)
    }

    @Test
    fun `with the named directories listed and the resource as captured, the selecting run narrows`(
        @TempDir dir: File,
    ) {
        regeneratingFixture(dir, listedAsNamed, versionsReaderTest)
        capture(dir, "-Pstamp=a")
        changeBeta(app(dir))

        val output = select(dir, "-Pstamp=a")

        val ran = ranTests(app(dir))
        assertTrue("dev.sample.BetaTest" in ran && ran.size < 3, "$ran\n$output")
        assertNull(decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], output)
    }

    // What a dating capture records of the files that moved while it ran.

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    private fun movedFile(dir: File) = File(mapDir(dir), WorkingTree.MOVED_FILE)

    /** The record as a selecting run would read it, beside the map's current snapshot. */
    private fun capturedMoves(dir: File): Map<String, WorkingTree.Move>? {
        val snapshot = assertNotNull(WorkingTree.parse(File(mapDir(dir), WorkingTree.SNAPSHOT_FILE).readText()))
        return WorkingTree.capturedMoves(mapDir(dir), snapshot.takenMillis)
    }

    /** Creates `run.log`, rewrites `state.txt` and deletes `old.log`, all ignored. */
    private val moverTest = "src/test/java/dev/sample/AaMovesFilesTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import java.nio.file.Files;
        import java.nio.file.Path;
        class AaMovesFilesTest {
            @Test void moves() throws Exception {
                Files.writeString(Path.of("run.log"), "ran");
                Files.writeString(Path.of("state.txt"), "after");
                Files.deleteIfExists(Path.of("old.log"));
            }
        }
    """.trimIndent()

    private fun moverFixture(dir: File) {
        fixture(dir, extra = arrayOf(moverTest))
        File(app(dir), "state.txt").writeText("before")
        File(app(dir), "old.log").writeText("old")
    }

    @Test
    fun `a capture records the files its tests created, rewrote and deleted`(@TempDir dir: File) {
        moverFixture(dir)

        capture(dir)

        assertEquals(
            mapOf(
                "app/run.log" to WorkingTree.Move.CREATED,
                "app/state.txt" to WorkingTree.Move.CHANGED,
                "app/old.log" to WorkingTree.Move.DELETED,
            ),
            capturedMoves(dir),
            movedFile(dir).readText(),
        )
    }

    @Test
    fun `a capture where nothing moved records no path`(@TempDir dir: File) {
        fixture(dir)

        capture(dir)

        assertEquals(emptyMap(), capturedMoves(dir), movedFile(dir).readText())
    }

    @Test
    fun `a filtered capture after a dating one leaves the record as it was`(@TempDir dir: File) {
        moverFixture(dir)
        capture(dir)
        val dated = movedFile(dir).readBytes().toList()

        capture(dir, "--tests", "dev.sample.AlphaTest")

        assertEquals(dated, movedFile(dir).readBytes().toList())
    }

    private val both = setOf("dev.sample.AlphaTest", "dev.sample.BetaTest")

    private val unread = "-Pyoriwake.testWrittenPathsUnread"

    /** Its name from a resource, since a literal in a test class keeps the file (`named-in-classes`). */
    private val logName = "src/test/resources/log.properties" to "file=logs/app.log\n"

    /** A test class [name] that runs [body] on `file`, the log [logName] names. */
    private fun onLog(name: String, body: String) = "src/test/java/dev/sample/$name.java" to """
        package dev.sample;
        import java.io.File;
        import java.io.FileInputStream;
        import java.io.FileOutputStream;
        import java.io.InputStream;
        import java.nio.file.Files;
        import java.util.Properties;
        import org.junit.jupiter.api.Test;
        class $name {
            @Test void runs() throws Exception {
                Properties names = new Properties();
                try (InputStream in = getClass().getResourceAsStream("/log.properties")) { names.load(in); }
                File file = new File(names.getProperty("file"));
                file.getParentFile().mkdirs();
                $body
            }
        }
    """.trimIndent()

    private val appends = "try (FileOutputStream out = new FileOutputStream(file, true)) { out.write('x'); }"

    private val leftOut = "pathIgnore left out 1 changed paths (1 by 'default:untracked-unread'): app/logs/app.log"

    @Test
    fun `with testWrittenPathsUnread a log the tests append to and never read runs only the changed class's tests`(@TempDir dir: File) {
        fixture(dir, extra = arrayOf(logName, onLog("AaWritesLogTest", appends)))
        capture(dir)
        capture(dir, "--rerun")
        changeBeta(app(dir))

        val doctor = runner(dir, ":app:yoriwakeDoctorTest", "-Pyoriwake.base=HEAD").build().output
        assertContains(doctor, "testWrittenPathsUnread narrows: ")
        assertContains(doctor, "app/logs/app.log")
        explain(dir, unread)
        assertContains(
            File(mapDir(dir), "explain.json").readText(),
            """{ "path": "app/logs/app.log", "entry": "untracked-unread", "evidence": "not-read", "default": true }""",
        )
        val output = select(dir, unread)
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(app(dir)), output)
        assertContains(output, leftOut)

        // Once git tracks the log it stays, though the change set's names are the same.
        git(dir, "add", "-f", "app/logs/app.log")
        val tracked = runner(dir, ":app:test", "-Pyoriwake.select", unread).build().output
        assertEquals(withLogWriter, ranTests(app(dir)), tracked)
    }

    /** The entry makes the log's content an input whether git tracks it or not, so only the list of what git tracks tells the two runs apart. */
    @Test
    fun `with testWrittenPathsUnread a log a test declares runs every test once git tracks it`(@TempDir dir: File) {
        fixture(dir, "yoriwake { dependsOn(\"test\", \"logs/**\", \"dev.sample.BetaTest\") }", logName, onLog("AaWritesLogTest", appends))
        capture(dir)
        capture(dir, "--rerun")
        changeBeta(app(dir))
        val output = select(dir, unread)
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(app(dir)), output)
        assertContains(output, leftOut)

        git(dir, "add", "-f", "app/logs/app.log")
        val tracked = runner(dir, ":app:test", "-Pyoriwake.select", unread).build().output
        assertEquals(withLogWriter, ranTests(app(dir)), tracked)
    }

    @Test
    fun `testWrittenPathsUnread off after a narrowed run on the same tree runs every test`(@TempDir dir: File) {
        fixture(dir, extra = arrayOf(logName, onLog("AaWritesLogTest", appends)))
        capture(dir)
        changeBeta(app(dir))
        val query = File(dir.parentFile, "query-${dir.name}")
        runner(dir, ":app:yoriwakeQuery", "--output-dir=${query.absolutePath}", "--variants=default,testWrittenPathsUnread").build()
        // Beside the task's answer lies the project's list of them.
        val answer = query.listFiles()!!.single { it.extension == "json" && !it.name.startsWith("project-") }.readText()
        assertEquals(setOf("dev.sample.BetaTest"), listedClasses(answer, "testWrittenPathsUnread"), answer)
        assertContains(answer.substringAfter("\"variants\"").substringAfter("\"default\": "), "\"fullRun\": true")
        val output = select(dir, unread)
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(app(dir)), output)

        // The same tree without the setting: the task is not up to date with the narrowed result.
        val without = runner(dir, ":app:test", "-Pyoriwake.select").build().output
        assertEquals(withLogWriter, ranTests(app(dir)), without)
        assertEquals("unmappable-paths", decisionNotes(dir)[AgentContract.FULL_RUN_KIND_NOTE], without)
    }

    @Test
    fun `under testWrittenPathsUnread a log that only grew leaves the task up to date`(@TempDir dir: File) {
        fixture(dir, extra = arrayOf(logName, onLog("AaWritesLogTest", appends)))
        capture(dir)
        changeBeta(app(dir))
        // The results stay in place: only the task's inputs may decide whether it runs.
        fun selecting() = runner(dir, ":app:test", "-Pyoriwake.select", unread).build()
        selecting()
        File(app(dir), "logs/app.log").appendText("more")

        val grown = selecting()

        assertEquals(TaskOutcome.UP_TO_DATE, grown.task(":app:test")?.outcome, grown.output)
    }

    @Test
    fun `under testWrittenPathsUnread a second edit of a written file runs the test whose tag names it`(@TempDir dir: File) {
        val tagged = onLog("AbTaggedTest", "").let { (path, source) ->
            path to source.replace("class AbTaggedTest", "@org.junit.jupiter.api.Tag(\"yoriwake-depends-on:logs/**\")\nclass AbTaggedTest")
        }
        fixture(dir, extra = arrayOf(logName, onLog("AaWritesLogTest", appends), tagged))
        capture(dir)
        changeBeta(app(dir))
        fun selecting() = runner(dir, ":app:test", "-Pyoriwake.select", unread).build()
        assertContains(selecting().output, leftOut)
        File(app(dir), "logs/app.log").appendText("more")

        val second = selecting()

        assertEquals(TaskOutcome.SUCCESS, second.task(":app:test")?.outcome, second.output)
        assertContains(ranTests(app(dir)), "dev.sample.AbTaggedTest", second.output)
    }

    @Test
    fun `with testWrittenPathsUnread a log the capture created is left out once deleted, as in a fresh checkout`(@TempDir dir: File) {
        fixture(dir, "yoriwake { testWrittenPathsUnread = true }", logName, onLog("AaWritesLogTest", appends))
        capture(dir)
        File(app(dir), "logs").deleteRecursively()
        changeBeta(app(dir))

        val output = select(dir)

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(app(dir)), output)
        assertContains(output, leftOut)
    }

    @Test
    fun `testWrittenPathsUnread keeps a log a test read, one a class names and one written through java nio`(@TempDir dir: File) {
        val reads = onLog("AbReadsLogTest", "try (FileInputStream in = new FileInputStream(file)) { in.read(); }")
        val names = onLog("AbNamesLogTest", "new File(\"logs/app.log\").exists();")
        val nio = onLog("AbWritesLogTest", "Files.writeString(file.toPath(), \"y\");")
        listOf(reads to "read-at-capture", names to "named-in-classes", nio to "read-at-capture").forEachIndexed { i, (second, protection) ->
            val project = File(dir, "case$i").apply { mkdirs() }
            fixture(project, extra = arrayOf(logName, onLog("AaWritesLogTest", appends), second))
            capture(project)
            changeBeta(app(project))

            val output = select(project, unread)

            assertEquals(withLogWriter + second.first.substringAfterLast('/').removeSuffix(".java").let { "dev.sample.$it" }, ranTests(app(project)), output)
            assertContains(output, "pathIgnore entry 'default:untracked-unread' matches app/logs/app.log, which stays in the change set ($protection)")
        }
    }
}
