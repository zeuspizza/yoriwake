package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Refusals: a selecting run that cannot trust its inputs runs everything and says why. */
class RefusalFunctionalTest : FunctionalTestSupport() {

    @Test
    fun `a project git cannot describe runs everything rather than selecting`(@TempDir dir: File) {
        // No repository, so there is no change set. Degrading to a full run is the only safe
        // reading: an empty change set would mean "nothing changed" and skip almost everything.
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest)

        val output = runner(dir, "test", "-Pyoriwake.select").build().output

        assertContains(output, "git could not report changes")
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
    }

    @Test
    fun `yoriwakeExplain in a directory git cannot describe still reports a full run`(@TempDir dir: File) {
        // The base and change set are resolved when this task runs, so an ordinary build never pays
        // for git. The failure must still surface as the actionable sentence, not a stack trace or
        // silence.
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest)

        val output = runner(dir, "yoriwakeExplainTest").build().output

        assertContains(output, "git could not report changes")
    }

    @Test
    fun `a run the daemon refused is a refusal in the record, not a run nobody asked about`(
        @TempDir dir: File,
    ) {
        // Refused, never asked, and asked-but-unable must not share one encoding.
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
        runner(dir, "test", "-Pyoriwake.internal.loaded").build()

        // A stamp git cannot relate to the base makes the map's age unknowable, which refuses.
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        File(mapDir, CoverageDecoder.CAPTURE_COMMIT_FILE).writeText("f".repeat(40))

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        val notes = decisionNotes(dir)
        assertEquals("full-run", notes["outcome"], "a refused run is not a run nobody asked about")
        assertEquals("daemon-refused", notes["full-run-kind"], "which side refused")
        assertEquals("stamp-unrelatable", notes["refusal-kind"], "which refusal it was")
        assertContains(assertNotNull(notes["full-run-reason"]), "cannot relate")
        // Every per-test row names the state too; `SELECTION_NOT_REQUESTED` here would be the same
        // collapse one level down.
        val mapDirNow = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        val verdicts = File(mapDirNow, "decisions.tsv").readLines()
            .filter { !it.startsWith("#") && it.isNotBlank() }
            .map { it.substringAfterLast("\t") }
            .toSet()
        assertEquals(setOf("DAEMON_REFUSED"), verdicts, "a refused run's rows named another state")
        // And it forced: the whole point of refusing.
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), output)
    }

    @Test
    fun `a map with no capture stamp refuses, and the refused run dates it`(@TempDir dir: File) {
        // An unknown age refuses, as an unrelatable stamp does. The refused run runs everything and
        // re-stamps the map, or a build that always passes -Pyoriwake.select would refuse for ever.
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
        runner(dir, "test").build()
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        val stamp = File(mapDir, CoverageDecoder.CAPTURE_COMMIT_FILE)
        assertTrue(stamp.delete(), "the capture wrote no stamp to delete")

        runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD").build()
        assertContains(File(mapDir, YoriwakePlugin.EXPLANATION_FILE).readText(), "\"stamp-absent\"")

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
        assertEquals("stamp-absent", decisionNotes(dir)["refusal-kind"], output)
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), output)
        assertTrue(stamp.isFile, "the refused run executed everything and did not date the map")
    }

    /** A captured map under [buildScript] whose stamp is then deleted; returns the stamp file. */
    private fun capturedThenUnstamped(dir: File, buildScript: String): File {
        build(dir, "build.gradle.kts" to buildScript, oneClass, oneTest, secondClass, secondTest)
        committed(dir)
        runner(dir, "test").build()
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        val stamp = File(mapDir, CoverageDecoder.CAPTURE_COMMIT_FILE)
        assertTrue(stamp.delete(), "the capture wrote no stamp to delete")
        return stamp
    }

    private fun refusalLine(output: String) = output.lines().single { "carries no capture stamp" in it }

    @Test
    fun `a refusal on a fail-fast run names it and promises no fix`(@TempDir dir: File) {
        val stamp = capturedThenUnstamped(dir, minimalBuild)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "--fail-fast").build().output

        assertContains(refusalLine(output), "--fail-fast")
        assertFalse("this run's capture clears it" in refusalLine(output), output)
        assertFalse(stamp.isFile, "a fail-fast run dated the map")
    }

    @Test
    fun `a refusal under a build-script filter is cleared by its own capture`(@TempDir dir: File) {
        val stamp = capturedThenUnstamped(
            dir,
            minimalBuild.replace(
                "tasks.test { useJUnitPlatform() }",
                "tasks.test { useJUnitPlatform(); filter { excludeTestsMatching(\"*AlphaTest\") } }",
            ),
        )

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertContains(refusalLine(output), "this run's capture clears it")
        assertTrue(stamp.isFile, "the refused run under a build-script filter did not date the map")
    }

    @Test
    fun `a map with no working-tree snapshot refuses once, then narrows`(@TempDir dir: File) {
        // A map with no snapshot has seen an unknown tree. The refused run runs everything and
        // writes one, or a build that always selects would refuse for ever.
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest, classOrderByName)
        ignoreBuildOutputs(dir)
        File(dir, ".gitignore").appendText(System.lineSeparator() + ".idea/")
        git(dir, "init")
        commit(dir, "base")
        runner(dir, "test").build()
        val mapDir = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)
        val snapshot = File(mapDir, WorkingTree.SNAPSHOT_FILE)
        assertTrue(snapshot.delete(), "the capture wrote no snapshot to delete")
        // Beta, whose test runs last, so the narrowed run below still leaves AlphaTest out.
        File(dir, secondClass.first).writeText(secondClass.second.replace("n * 3", "n + n + n"))

        runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD").build()
        assertContains(File(mapDir, YoriwakePlugin.EXPLANATION_FILE).readText(), "\"snapshot-absent\"")

        File(dir, "build/test-results").deleteRecursively()
        val refused = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
        assertEquals("snapshot-absent", decisionNotes(dir)["refusal-kind"], refused)
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir), refused)
        assertTrue(snapshot.isFile, "the refused run executed everything and wrote no snapshot")

        // An IDE's state, ignored or not, is no change: an IDE rewrites it as you work, and it
        // would otherwise force every selecting run.
        File(dir, ".idea/workspace.xml").also { it.parentFile.mkdirs() }.writeText("<project/>")
        File(dir, "sample.iml").writeText("<module/>")
        File(dir, "build/test-results").deleteRecursively()
        val narrowed = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), narrowed)
        assertContains(narrowed, "1 an IDE's state")
    }

    private val styleTest = "src/test/java/dev/sample/ZzStyleTest.java" to """
        package dev.sample;
        import java.nio.file.Files;
        import java.nio.file.Path;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertTrue;
        class ZzStyleTest {
            @Test void reads() throws Exception {
                assertTrue(Files.readString(Path.of(".idea/codeStyles/Project.xml")).contains("style"));
            }
        }
    """.trimIndent()

    @Test
    fun `a committed IDE file a test reads is no change, and one like any other under ideStateStrict`(@TempDir dir: File) {
        val style = ".idea/codeStyles/Project.xml"
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, styleTest, classOrderByName, style to "<style/>")
        committed(dir)
        runner(dir, "test").build()
        File(dir, style).writeText("<style indent=\"2\"/>")
        commit(dir, "style")
        // Untracked and unignored: an IDE's own, with the setting on too.
        File(dir, ".idea/workspace.xml").writeText("<project/>")
        fun selecting(vararg extra: String): String {
            File(dir, "build/test-results").deleteRecursively()
            return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD~1", *extra).build().output
        }

        val default = selecting()
        assertEquals(emptySet(), ranTests(dir), default)
        assertContains(default, "2 an IDE's state")

        // Explained before the run below, whose capture may date the map.
        val explained = runner(dir, "yoriwakeExplainTest", "-Pyoriwake.base=HEAD~1", "-Pyoriwake.ideStateStrict").build().output
        assertContains(explained, "1 an IDE's state")
        val strict = selecting("-Pyoriwake.ideStateStrict")
        assertContains(ranTests(dir), "dev.sample.ZzStyleTest", strict)
        assertContains(strict, "1 an IDE's state")
    }

    @Test
    fun `under ideStateStrict the test task runs again for the setting, a second edit and a file git starts to track`(@TempDir dir: File) {
        val style = ".idea/codeStyles/Project.xml"
        // Under otherModulesStrict the content of every changed path is an input, an IDE's state or not,
        // so only the setting's own key tells the runs apart.
        listOf(emptyArray(), arrayOf("-Pyoriwake.otherModulesStrict")).forEachIndexed { index, flags ->
            val root = File(dir, "case$index").apply { mkdirs() }
            build(root, "build.gradle.kts" to minimalBuild, oneClass, oneTest, styleTest, classOrderByName, style to "<style/>")
            committed(root)
            runner(root, "test").build()
            File(root, style).writeText("<style indent=\"2\"/>")
            File(root, ".idea/workspace.xml").writeText("<project/>")
            // The results stay in place: only the task's inputs may decide whether it runs.
            fun outcome(vararg extra: String) =
                runner(root, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *flags, *extra).build().task(":test")!!.outcome

            outcome()
            assertEquals(TaskOutcome.SUCCESS, outcome("-Pyoriwake.ideStateStrict"), "the setting turned on, case $index")
            File(root, style).writeText("<style indent=\"4\"/>")
            assertEquals(TaskOutcome.SUCCESS, outcome("-Pyoriwake.ideStateStrict"), "a second edit, case $index")
            git(root, "add", ".idea/workspace.xml")
            assertEquals(TaskOutcome.SUCCESS, outcome("-Pyoriwake.ideStateStrict"), "a file git starts to track, case $index")
        }
    }

    /**
     * A committed sample with a captured map, an uncommitted change to Beta, and a task that runs
     * [edit] once the build is configured, by default rewriting the [fixture] AaFixtureTest reads.
     * AaFixtureTest runs first by name, before Beta is loaded, so a selection from the configured
     * change set skips it. [forceTracked] names ignored paths committed anyway.
     */
    private fun capturedWithAFixtureEditedLater(
        dir: File,
        fixture: String = "src/test/resources/fixture.txt",
        edit: String = """File(root, "$fixture").writeText("two")""",
        forceTracked: List<String> = emptyList(),
        ignoredFixture: Boolean = false,
        vararg extra: Pair<String, String>,
    ) {
        val editsLater = minimalBuild + """

            val editFixture by tasks.registering {
                val root = layout.projectDirectory.asFile
                doLast { $edit }
            }
            tasks.processTestResources { mustRunAfter(editFixture) }
            tasks.test { mustRunAfter(editFixture) }
        """.trimIndent()
        build(
            dir, "build.gradle.kts" to editsLater, oneClass, oneTest, secondClass, secondTest,
            classOrderByName,
            fixture to "one",
            "src/test/java/dev/sample/AaFixtureTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertTrue;
                class AaFixtureTest {
                    @Test void reads() { assertTrue(new java.io.File("$fixture").isFile()); }
                }
            """.trimIndent(),
            *extra,
        )
        committed(dir)
        if (ignoredFixture) {
            // Ignored and untracked: only the listing and the snapshot see it, never `git diff`.
            File(dir, ".git/info/exclude").appendText("$fixture\n")
            git(dir, "rm", "-q", "--cached", fixture)
            git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "ignored")
        }
        if (forceTracked.isNotEmpty()) {
            git(dir, "add", "-f", *forceTracked.toTypedArray())
            git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-m", "forced")
        }
        runner(dir, "test").build()
        changeBeta(dir)
        File(dir, "build/test-results").deleteRecursively()
    }

    @Test
    fun `a file edited after configuration runs the whole suite rather than selecting on the old change set`(
        @TempDir dir: File,
    ) {
        // What a continuous build that is not reconfigured, or a task that writes into the tree,
        // looks like: the change set fixed at configuration no longer describes the tree the tests
        // see.
        capturedWithAFixtureEditedLater(dir)

        val output = runner(dir, "editFixture", "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
            .build().output

        assertContains(ranTests(dir), "dev.sample.AaFixtureTest", output)
        assertEquals("change-set-stale", decisionNotes(dir)["refusal-kind"], output)
        assertContains(output, "the working tree changed after this build was configured")
    }

    @Test
    fun `a committed IDE file edited after configuration is a stale change set only under ideStateStrict`(@TempDir dir: File) {
        capturedWithAFixtureEditedLater(dir, fixture = ".idea/codeStyles/Project.xml")

        val default = runner(dir, "editFixture", "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
        assertFalse("the working tree changed after this build was configured" in default, default)

        git(dir, "checkout", "--", ".idea")
        val strict = runner(dir, "editFixture", "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.ideStateStrict")
            .build().output
        assertEquals("change-set-stale", decisionNotes(dir)["refusal-kind"], strict)
        assertContains(ranTests(dir), "dev.sample.AaFixtureTest", strict)
    }

    @Test
    fun `a file edited after configuration runs the whole suite without the configuration cache too`(
        @TempDir dir: File,
    ) {
        capturedWithAFixtureEditedLater(dir)

        val output = GradleRunner.create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withGradleVersion(FunctionalGradle.version)
            .withTestKitDir(FunctionalGradle.testKitDir())
            .withArguments(
                "editFixture", "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD",
                "--no-configuration-cache", "--stacktrace", "--no-watch-fs",
            )
            .forwardOutput()
            .build().output

        assertContains(ranTests(dir), "dev.sample.AaFixtureTest", output)
        assertEquals("change-set-stale", decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `an ignored fixture rewritten after configuration runs the whole suite`(@TempDir dir: File) {
        // A tracked edit is caught by the fresh `git diff` whatever the listing does. An ignored
        // fixture is seen only by the fresh listing and the snapshot it is compared against, so
        // this is what fails if the staleness check stops listing the tree again.
        capturedWithAFixtureEditedLater(dir, fixture = "fixtures/fixture.local", ignoredFixture = true)

        val output = runner(dir, "editFixture", "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
            .build().output

        assertContains(ranTests(dir), "dev.sample.AaFixtureTest", output)
        assertEquals("change-set-stale", decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `an ignored fixture rewritten after configuration runs the whole suite without the configuration cache too`(
        @TempDir dir: File,
    ) {
        capturedWithAFixtureEditedLater(dir, fixture = "fixtures/fixture.local", ignoredFixture = true)

        val output = GradleRunner.create()
            .withProjectDir(dir)
            .withPluginClasspath()
            .withGradleVersion(FunctionalGradle.version)
            .withTestKitDir(FunctionalGradle.testKitDir())
            .withArguments(
                "editFixture", "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD",
                "--no-configuration-cache", "--stacktrace", "--no-watch-fs",
            )
            .forwardOutput()
            .build().output

        assertContains(ranTests(dir), "dev.sample.AaFixtureTest", output)
        assertEquals("change-set-stale", decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `a task between two test tasks that adds an ignored file makes the later one run everything`(
        @TempDir dir: File,
    ) {
        // The listing is shared by every task while configuring, never at execution: a task that
        // writes into the tree between two `Test` tasks is seen by the later one's own listing.
        fun module(extraBuild: String, vararg extra: Pair<String, String>) =
            arrayOf("build.gradle.kts" to minimalBuild + extraBuild, oneClass, oneTest, secondClass,
                secondTest, classOrderByName, *extra)
        build(dir, "build.gradle.kts" to "")
        File(dir, "settings.gradle.kts").writeText("rootProject.name = \"sample\"\ninclude(\"a\", \"b\")\n")
        build(File(dir, "a").also { it.mkdirs() }, *module(""))
        build(
            File(dir, "b").also { it.mkdirs() },
            *module(
                """

                val addFixture by tasks.registering {
                    val root = layout.projectDirectory.asFile
                    mustRunAfter(":a:test")
                    doLast { File(root, "data/new.local").apply { parentFile.mkdirs() }.writeText("new") }
                }
                tasks.test { mustRunAfter(addFixture) }
                """.trimIndent(),
                ".gitignore" to "data/\n",
                "src/test/java/dev/sample/AaReadsTest.java" to """
                    package dev.sample;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.assertTrue;
                    class AaReadsTest {
                        @Test void reads() { assertTrue(new java.io.File("data").isDirectory()); }
                    }
                """.trimIndent(),
            ),
        )
        // build() rewrote each module's settings file; the root's is the one that counts.
        File(dir, "a/settings.gradle.kts").delete()
        File(dir, "b/settings.gradle.kts").delete()
        File(dir, "b/data/seed.local").also { it.parentFile.mkdirs() }.writeText("seed")
        committed(dir)
        runner(dir, "test").build()
        listOf("a", "b").forEach { name ->
            changeBeta(File(dir, name))
            File(dir, "$name/build/test-results").deleteRecursively()
        }

        val output = runner(dir, ":a:test", ":b:addFixture", ":b:test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
            .build().output

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(File(dir, "a")), output)
        assertEquals(null, refusalKind(dir, ":a:test"), output)
        assertContains(ranTests(File(dir, "b")), "dev.sample.AaReadsTest", output)
        assertEquals("change-set-stale", refusalKind(dir, ":b:test"), output)
    }

    /** The run-wide refusal note in a task's decision record, null when it did not refuse. */
    private fun refusalKind(dir: File, taskPath: String): String? =
        File(MapLocation.forTask(File(dir, ".gradle"), taskPath), "decisions.tsv").readLines()
            .firstOrNull { it.startsWith("#!refusal-kind\t") }?.substringAfter('\t')

    @Test
    fun `a tracked file under a build directory edited after configuration runs the whole suite`(
        @TempDir dir: File,
    ) {
        // A TestKit fixture's committed `build/` looks like build output by its place, but a tracked
        // file is never the build's own noise: an edit to it is a change like any other.
        val fixture = "src/test/fixtures/sample/build/expected.txt"
        capturedWithAFixtureEditedLater(
            dir, fixture = fixture, forceTracked = listOf(fixture),
            extra = arrayOf("src/test/fixtures/sample/build.gradle.kts" to ""),
        )

        val output = runner(dir, "editFixture", "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
            .build().output

        assertContains(ranTests(dir), "dev.sample.AaFixtureTest", output)
        assertEquals("change-set-stale", decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `a change set git cannot compute again when the task runs runs the whole suite`(
        @TempDir dir: File,
    ) {
        // The objects are gone once the build is configured, so `git diff` fails at execution: no
        // second answer is no proof that the tree is still the configured one. Git writes objects
        // read-only, and on Windows JDK 25 no longer deletes a read-only file, so each is made
        // writable first, and an object directory left behind fails the fixture, not the selection.
        capturedWithAFixtureEditedLater(
            dir,
            edit = """val objects = File(root, ".git/objects"); """ +
                """objects.listFiles()!!.filter { it.name.length == 2 }.forEach { directory -> """ +
                """directory.walkBottomUp().forEach { it.setWritable(true); it.delete() } }; """ +
                """val left = objects.listFiles()!!.filter { it.name.length == 2 }.map { it.name }; """ +
                """check(left.isEmpty()) { "the fixture could not delete the git object directories " + left }""",
        )

        val output = runner(dir, "editFixture", "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
            .build().output

        assertContains(ranTests(dir), "dev.sample.AaFixtureTest", output)
        assertEquals("change-set-stale", decisionNotes(dir)["refusal-kind"], output)
        assertContains(output, "the change set could not be computed again when the task ran")
    }

    @Test
    fun `build state written after configuration still narrows`(@TempDir dir: File) {
        // A Kotlin session marker in an unignored `.kotlin/` and build output are what the build
        // writes itself on every run; refusing on them would turn every selecting run into a full one.
        capturedWithAFixtureEditedLater(
            dir,
            edit = """listOf(".kotlin/sessions/a.salive", "build/stray.txt").forEach { """ +
                """File(root, it).apply { parentFile.mkdirs() }.writeText("x") }""",
        )

        val output = runner(dir, "editFixture", "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD")
            .build().output

        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), output)
        assertEquals(null, decisionNotes(dir)["refusal-kind"], output)
    }

    @Test
    fun `a refusal arriving with a selection request still runs everything`(@TempDir dir: File) {
        // The fail-safe direction: a daemon saying both "select" and "I refused" has contradicted
        // itself, and the safe reading of a contradiction runs everything.
        // The change set is real and would narrow. With an empty one the fixture forces anyway, and
        // the test would pass whether or not the refusal is honoured.
        val contradicting = minimalBuild + """

            tasks.test {
                systemProperty("yoriwake.refused", "a refusal that arrived beside a selection request")
                systemProperty("yoriwake.select", "true")
                systemProperty("yoriwake.change.classes", "dev.sample.Alpha")
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to contradicting, oneClass, oneTest, secondClass, secondTest)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        git(dir, "add", ".")
        git(dir, "-c", "user.email=t@e.com", "-c", "user.name=t", "commit", "-m", "base")
        runner(dir, "test", "-Pyoriwake.internal.loaded").build()

        // Nothing changed since, so Gradle would leave the task alone.
        val result = runner(dir, "test", "--rerun").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome, result.output)
        assertEquals(
            setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir),
            "a refusal was overtaken by a selection request, and BetaTest was skipped",
        )
        assertEquals("full-run", decisionNotes(dir)["outcome"])
    }

    @Test
    fun `a test task whose agent was taken off its classpath runs everything instead of failing`(
        @TempDir dir: File,
    ) {
        // Nothing can be captured without the agent, and a host build is never failed for it.
        val dropsTheAgent = minimalBuild + """

            gradle.taskGraph.whenReady {
                if (project.hasProperty("dropAgent")) {
                    tasks.withType<Test>().forEach { t ->
                        t.classpath = t.classpath.filter { it.name != "yoriwake-agent.jar" }
                    }
                }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to dropsTheAgent, oneClass, oneTest, secondClass, secondTest, classOrderByName)
        committed(dir)
        runner(dir, "test").build()
        changeBeta(dir)
        commit(dir, "a change only BetaTest reaches")
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Pyoriwake.select", "-PdropAgent").build().output

        assertContains(output, "the agent is not on the test runtime classpath")
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
    }

    @Test
    fun `a test task whose map directory was overwritten runs everything instead of failing`(
        @TempDir dir: File,
    ) {
        // The agent would read and write a map the plugin never decoded, and a host build is never
        // failed for it.
        val movesTheMap = minimalBuild + """

            gradle.taskGraph.whenReady {
                if (project.hasProperty("moveMap")) {
                    tasks.withType<Test>().forEach { t -> t.systemProperty("yoriwake.map.dir", "elsewhere") }
                }
            }
        """.trimIndent()
        build(dir, "build.gradle.kts" to movesTheMap, oneClass, oneTest, secondClass, secondTest, classOrderByName)
        committed(dir)
        runner(dir, "test").build()
        changeBeta(dir)
        commit(dir, "a change only BetaTest reaches")
        File(dir, "build/test-results").deleteRecursively()

        val output = runner(dir, "test", "-Pyoriwake.select", "-PmoveMap").build().output

        assertContains(output, "the map directory was overwritten after configuration")
        assertContains(output, "Nothing is selected or captured, so every test runs.")
        assertEquals(setOf("dev.sample.AlphaTest", "dev.sample.BetaTest"), ranTests(dir))
    }
}
