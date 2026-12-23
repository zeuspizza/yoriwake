package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * `-Pyoriwake.complement`: the tests a selecting run of the same commit left out, and only those. A
 * test is left out only when the selecting run's record shows it ran to an outcome under the same
 * commit, tree, task, build, classpath, configuration and test JVM; anything else runs.
 */
class ComplementFunctionalTest : FunctionalTestSupport() {

    private val early = listOf("Charlie", "Delta", "Echo", "Foxtrot").map { "dev.sample.${it}Test" }.toSet()
    private val late = setOf("dev.sample.XrayTest", "dev.sample.ZuluTest")
    private val everyTest = early + late

    @Test
    fun `a selecting run and its complement at one commit run every test exactly once`(@TempDir dir: File) {
        selected(dir)
        val selected = ranTests(dir)
        val before = mapFiles(dir)

        val result = complement(dir)

        assertEquals(late, selected, result.output)
        assertEquals(early, ranTests(dir), result.output)
        assertEquals(everyTest, selected + ranTests(dir))
        assertContains(result.output, "2 tests left out as already run, 4 run")
        assertEquals(setOf("ALREADY_RAN"), reasonsOf(dir, late), result.output)
        assertEquals(AgentContract.RUN_COMPLEMENTED, decisionNotes(dir)[AgentContract.OUTCOME_NOTE], result.output)
        assertFalse("recorded no coverage" in result.output, result.output)
        assertEquals(before, mapFiles(dir), "the complement run changed the map or the selection record")
    }

    @Test
    fun `a complement with nothing left to run passes where the build fails on a warning`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest)
        committed(dir)
        runner(dir, "test").build()
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()

        val output = runner(dir, "test", COMPLEMENT, "--warning-mode=fail").build().output

        assertEquals(setOf("ALREADY_RAN"), decisionReasons(dir).values.toSet(), output)
        assertFalse("No test executed" in output, output)
    }

    @Test
    fun `a complement in a fresh clone of the same commit leaves out what the selecting run ran`(@TempDir root: File) {
        // Another CI job: its own checkout, compiled from nothing, with the selecting run's record.
        val dir = File(root, "select")
        val other = File(root, "complement")
        selected(dir)
        // Checked out byte for byte as the fixture wrote it; the next test takes the autocrlf case.
        git(root, "clone", "-q", "-c", "core.autocrlf=false", dir.absolutePath, other.absolutePath)
        val saved = File(root, "saved").apply { File(dir, ".gradle/yoriwake").copyRecursively(this) }

        val output = runner(other, "test", "-Pyoriwake.complement=${saved.absolutePath}").build().output

        assertEquals(early, ranTests(other), output)
        assertContains(output, "2 tests left out as already run, 4 run")
    }

    @Test
    fun `a complement in an autocrlf clone of the same commit leaves out what the selecting run ran`(@TempDir root: File) {
        val dir = File(root, "select")
        val other = File(root, "complement")
        selected(dir)
        // Its tracked text resources are checked out with '\r\n', which compares as the same content.
        git(root, "clone", "-q", "-c", "core.autocrlf=true", dir.absolutePath, other.absolutePath)
        val saved = File(root, "saved").apply { File(dir, ".gradle/yoriwake").copyRecursively(this) }

        val output = runner(other, "test", "-Pyoriwake.complement=${saved.absolutePath}").build().output

        assertEquals(early, ranTests(other), output)
        assertContains(output, "2 tests left out as already run, 4 run")
    }

    @Test
    fun `under lineEndingsStrict a record from a checkout with other line endings leaves nothing out, one's own does`(@TempDir root: File) {
        val dir = File(root, "select")
        val other = File(root, "complement")
        val strict = "-Pyoriwake.lineEndingsStrict"
        selected(dir, strict)
        git(root, "clone", "-q", "-c", "core.autocrlf=true", dir.absolutePath, other.absolutePath)
        val saved = File(root, "saved").apply { File(dir, ".gradle/yoriwake").copyRecursively(this) }

        val elsewhere = runner(other, "test", "-Pyoriwake.complement=${saved.absolutePath}", strict).build().output
        assertEquals(everyTest, ranTests(other), elsewhere)
        assertEquals("complement-record-mismatch", decisionNotes(other)[AgentContract.REFUSAL_KIND_NOTE], elsewhere)

        val here = runner(dir, "test", COMPLEMENT, strict).build().output
        assertEquals(early, ranTests(dir), here)
    }

    @Test
    fun `under lineEndingsStrict a record from a checkout that converts a file off the classpath leaves nothing out`(@TempDir root: File) {
        val dir = File(root, "select")
        val other = File(root, "complement")
        val strict = "-Pyoriwake.lineEndingsStrict"
        writeSample(dir)
        // Every file but one is written alike by both checkouts, the test resources included.
        File(dir, ".gitattributes").writeText("* eol=lf\ndocs/expected.txt !eol\n")
        File(dir, "docs").mkdirs()
        File(dir, "docs/expected.txt").writeText("one\ntwo\n")
        committed(dir)
        runner(dir, "test", strict).build()
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE, strict).build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn))
        git(root, "clone", "-q", "-c", "core.autocrlf=true", dir.absolutePath, other.absolutePath)
        val saved = File(root, "saved").apply { File(dir, ".gradle/yoriwake").copyRecursively(this) }

        val output = runner(other, "test", "-Pyoriwake.complement=${saved.absolutePath}", strict).build().output

        assertEquals(everyTest, ranTests(other), output)
        assertContains(output, "the test runtime classpath")
    }

    @Test
    fun `under complementStampStrict a file read by path, a variable or a working directory that differs leaves nothing out`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        writeSample(
            dir,
            extraBuild = "\ntasks.test { systemProperty(\"root\", rootDir.path); providers.gradleProperty(\"dir\").orNull?.let { workingDir = file(it) } }\n",
        )
        File(dir, "src/test/java/dev/sample/YankeeTest.java").writeText(
            """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            class YankeeTest {
                @Test void reads() throws Exception {
                    new Alpha().twice(1);
                    System.getenv("DB_MODE");
                    System.getenv("SAMPLE_TOKEN");
                    java.nio.file.Files.readString(java.nio.file.Path.of(System.getProperty("root"), "local.txt"));
                }
            }
            """.trimIndent(),
        )
        committed(dir)
        File(dir, ".git/info/exclude").appendText("\nlocal.txt\nelsewhere/\n")
        val fixture = File(dir, "local.txt").apply { writeText("planted-content") }
        File(dir, "elsewhere").mkdirs()
        val environment = System.getenv() + mapOf("DB_MODE" to "planted-mode", "SAMPLE_TOKEN" to "planted-token")
        val strict = "-Pyoriwake.complementStampStrict"
        runner(dir, "test").withEnvironment(environment).build()
        changeAlpha(dir)
        commit(dir, "change alpha")

        /** The complement of the record in [saved], with [flags] and [environment]. */
        fun complemented(saved: File, vararg flags: String, environment: Map<String, String>, keepResults: Boolean = false): String {
            if (!keepResults) File(dir, "build/test-results").deleteRecursively()
            return runner(dir, "test", "-Pyoriwake.complement=${saved.absolutePath}", *flags).withEnvironment(environment).build().output
        }
        val maps = File(dir, ".gradle/yoriwake")
        val recorded = File(root, "recorded").also { maps.copyRecursively(it) }
        fun selected(name: String, vararg flags: String): Pair<File, String> {
            maps.deleteRecursively()
            recorded.copyRecursively(maps)
            File(dir, "build/test-results").deleteRecursively()
            val output = runner(dir, "test", SELECT, BASE, *flags).withEnvironment(environment).build().output
            assertEquals(setOf("XrayTest", "YankeeTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), output)
            return File(root, name).also { maps.copyRecursively(it) } to output
        }

        val (without, _) = selected("without")
        val (saved, selecting) = selected("strict", strict)
        assertContains(selecting, "holds only whether these are set, as their names look secret: SAMPLE_TOKEN")
        assertFalse("planted-" in selectionRecord(dir).orEmpty())
        assertFalse("extended" in File(without, "${mapDir(dir).name}/${AgentContract.SELECTION_FILE}").readText())
        val every = everyTest + "dev.sample.YankeeTest"

        val same = complemented(saved, strict, environment = environment)
        assertEquals(early, ranTests(dir), same)
        // Straight after, so an earlier result could stand for either: one that differs, and one without the setting.
        val again = complemented(saved, strict, environment = environment + ("DB_MODE" to "other"), keepResults = true)
        assertEquals(every, ranTests(dir), again)
        complemented(saved, strict, environment = environment)
        val dropped = complemented(saved, environment = environment, keepResults = true)
        assertEquals(every, ranTests(dir), dropped)
        // Withheld without a key: another value of a secret is not seen.
        val token = complemented(saved, strict, environment = environment + ("SAMPLE_TOKEN" to "planted-other"))
        assertEquals(early, ranTests(dir), token)
        val mode = complemented(saved, strict, environment = environment + ("DB_MODE" to "other"))
        assertEquals(every, ranTests(dir), mode)
        assertContains(mode, "differs from this run in the environment variable `DB_MODE`, which a test reads")
        val unset = complemented(saved, strict, environment = environment - "SAMPLE_TOKEN")
        assertEquals(every, ranTests(dir), unset)
        assertContains(unset, "the environment variable `SAMPLE_TOKEN`")
        val directory = complemented(saved, strict, "-Pdir=elsewhere", environment = environment)
        assertEquals(every, ranTests(dir), directory)
        assertContains(directory, "differs from this run in the test JVM's working directory")
        val flag = complemented(without, strict, environment = environment)
        assertEquals(every, ranTests(dir), flag)
        assertContains(flag, "complementStampStrict, which is on in one of the two runs only")
        fixture.writeText("other")
        val file = complemented(saved, strict, environment = environment)
        assertEquals(every, ranTests(dir), file)
        assertContains(file, "differs from this run in `local.txt`, which a test reads by its path")
        // Off on both runs, as before the setting: nothing of these is compared.
        val off = complemented(without, environment = environment + ("DB_MODE" to "other"))
        assertEquals(early, ranTests(dir), off)
    }

    @Test
    fun `a fail-fast selecting run leaves no record, so a test whose result it dropped runs in the complement`(@TempDir dir: File) {
        captured(dir)
        File(dir, "src/main/java/dev/sample/Alpha.java").writeText(
            "package dev.sample;\npublic class Alpha { public int twice(int n) { return n * 3; } }\n"
        )
        commit(dir, "break alpha")
        // After XrayTest fails the test JVM may run ZuluTest too, and Gradle may drop its result.
        val selecting = runner(dir, "test", SELECT, BASE, "--fail-fast").buildAndFail()
        assertTrue("dev.sample.XrayTest" in ranTests(dir), selecting.output)
        assertEquals(null, selectionRecord(dir), "a fail-fast run left a record")

        val output = runner(dir, "test", COMPLEMENT).buildAndFail().output

        assertEquals(everyTest, ranTests(dir), output)
        assertEquals("complement-no-record", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    @Test
    fun `a selecting run that runs everything removes an earlier run's record`(@TempDir dir: File) {
        selected(dir)

        runner(dir, "test", SELECT, BASE, "-Pyoriwake.fullRun").build()
        assertEquals(null, selectionRecord(dir), "a run that ran everything left the earlier record")
        val output = complement(dir).output

        assertRecordedInFull(dir, output, "complement-no-record")
    }

    @Test
    fun `a commit since the selecting run runs every test and records, naming the commit`(@TempDir dir: File) {
        selected(dir)
        git(dir, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "--allow-empty", "-m", "later")

        val output = complement(dir).output

        assertRecordedInFull(dir, output, AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND)
        assertContains(output, "the commit")
    }

    @Test
    fun `no selecting run runs every test and records, as having no record`(@TempDir dir: File) {
        captured(dir)
        changeAlpha(dir)
        commit(dir, "change alpha")

        val output = complement(dir).output

        assertRecordedInFull(dir, output, "complement-no-record")
    }

    @Test
    fun `an untracked file since the selecting run runs every test, the tree no longer clean`(@TempDir dir: File) {
        selected(dir)
        File(dir, "notes.txt").writeText("written between the two runs\n")

        val output = complement(dir).output

        assertRecordedInFull(dir, output, AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND)
        assertContains(output, "working tree")
    }

    @Test
    fun `a test JVM that died in the selecting run leaves its tests to the complement`(@TempDir dir: File) {
        captured(dir, forkEvery = true)
        changeAlpha(dir)
        commit(dir, "change alpha")
        // ZuluTest halts its JVM while this file exists; build/ is ignored, so the tree stays clean.
        File(dir, "build/halt.flag").apply { parentFile.mkdirs() }.writeText("halt\n")
        runner(dir, "test", SELECT, BASE).buildAndFail()
        File(dir, "build/halt.flag").delete()
        assertEquals(setOf("XrayTest"), selectionRecord(dir)?.let(::ranIn), "the record of the surviving JVM")

        val output = complement(dir).output

        assertEquals(early + "dev.sample.ZuluTest", ranTests(dir), output)
    }

    @Test
    fun `a test an assumption aborted in the selecting run runs in the complement`(@TempDir dir: File) {
        captured(dir)
        changeAlpha(dir)
        commit(dir, "change alpha")
        // ZuluTest's assumption fails while this file exists, unless ZULU_RUNS is set; build/ is ignored.
        File(dir, "build/zulu-assumes").writeText("abort\n")
        runner(dir, "test", SELECT, BASE).build()
        assertEquals(setOf("XrayTest"), selectionRecord(dir)?.let(::ranIn))

        val output = runner(dir, "test", COMPLEMENT).withEnvironment(System.getenv() + ("ZULU_RUNS" to "yes")).build().output

        assertEquals(early + "dev.sample.ZuluTest", ranTests(dir), output)
        assertFalse(
            "<skipped" in File(dir, "build/test-results/test/TEST-dev.sample.ZuluTest.xml").readText(),
            "ZuluTest was aborted again rather than run",
        )
    }

    @Test
    fun `a parameterised test the selecting run finished runs again in the complement`(@TempDir dir: File) {
        captured(dir, parameterised = true)
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()
        assertTrue("dev.sample.YankeeTest" in ranTests(dir))

        val output = complement(dir).output

        assertTrue("dev.sample.YankeeTest" in ranTests(dir), output)
        assertEquals(
            "NOT_ALREADY_RAN",
            decisionReasons(dir).entries.single { "YankeeTest" in it.key }.value,
            output,
        )
    }

    @Test
    fun `a saved copy of the map directory is read by task`(@TempDir dir: File) {
        selected(dir)
        val saved = File(dir.parentFile, "${dir.name}-saved").apply { deleteRecursively() }
        File(dir, ".gradle/yoriwake").copyRecursively(saved)
        File(mapDir(dir), AgentContract.SELECTION_FILE).delete()

        val output = runner(dir, "test", "-Pyoriwake.complement=${saved.absolutePath}").build().output

        assertEquals(early, ranTests(dir), output)
    }

    @Test
    fun `with a trusted-map list, this build's own record runs every test and only a saved copy is read`(@TempDir dir: File) {
        selected(dir)
        val saved = File(dir.parentFile, "${dir.name}-saved").apply { deleteRecursively() }
        File(dir, ".gradle/yoriwake").copyRecursively(saved)
        // Outside the checkout, so the tree stays clean; an empty list is valid.
        val list = File(dir.parentFile, "${dir.name}-trusted.tsv").apply { writeText("") }
        val trusted = "-Pyoriwake.trustedMaps=${list.absolutePath}"

        val own = runner(dir, "test", COMPLEMENT, trusted).build().output

        assertRecordedInFull(dir, own, "complement-record-mismatch")
        assertContains(own, "is not one the trusted-map list vouches for")

        val copied = runner(dir, "test", "-Pyoriwake.complement=${saved.absolutePath}", trusted).build().output

        assertEquals(early, ranTests(dir), copied)
    }

    @Test
    fun `a saved directory holding no record for this task runs every test`(@TempDir dir: File) {
        selected(dir)
        val saved = File(dir.parentFile, "${dir.name}-empty").apply { deleteRecursively(); mkdirs() }

        val output = runner(dir, "test", "-Pyoriwake.complement=${saved.absolutePath}").build().output

        assertRecordedInFull(dir, output, "complement-no-record")
    }

    @Test
    fun `a record path that is a directory runs every test, as having no record`(@TempDir dir: File) {
        captured(dir)
        File(dir, "saved/${mapDir(dir).name}/${AgentContract.SELECTION_FILE}").mkdirs()

        val output = runner(dir, "test", "-Pyoriwake.complement=saved").build().output

        assertRecordedInFull(dir, output, "complement-no-record")
        assertContains(output, "cannot be read as a file")
    }

    @Test
    fun `a record that cannot be read runs every test, as having no record`(@TempDir dir: File) {
        captured(dir)
        val record = File(dir, "saved/${mapDir(dir).name}/${AgentContract.SELECTION_FILE}").apply { parentFile.mkdirs(); writeText("x") }
        assumeTrue(makeUnreadable(record), "this user can read a file denied to it (root?)")
        try {
            val output = runner(dir, "test", "-Pyoriwake.complement=saved").build().output

            assertRecordedInFull(dir, output, "complement-no-record")
            assertContains(output, "cannot be read as a file")
        } finally {
            makeReadable(record)
        }
    }

    @Test
    fun `a disabled plugin leaves no test out of a complement run`(@TempDir dir: File) {
        selected(dir)

        val output = runner(dir, "test", COMPLEMENT, "-Pyoriwake.disabled").build().output

        assertEquals(everyTest, ranTests(dir), output)
    }

    @Test
    fun `a record another build of the same repository wrote runs every test, naming the build`(@TempDir root: File) {
        // The same sample twice: the repository's top level and a separate build beneath it.
        val other = File(root, "other")
        writeSample(root)
        writeSample(other)
        committed(root)
        runner(other, "test").build()
        changeAlpha(root)
        changeAlpha(other)
        commit(root, "change alpha")
        runner(other, "test", SELECT, BASE).build()
        assertTrue(File(mapDir(other), AgentContract.SELECTION_FILE).isFile, "the other build left no record")

        val output = runner(root, "test", "-Pyoriwake.complement=${File(other, ".gradle/yoriwake").absolutePath}").build().output

        assertEquals(AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND, decisionNotes(root)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertContains(output, "the build")
        assertEquals(everyTest, ranTests(root), output)
    }

    @Test
    fun `a classpath resolved differently runs every test, naming the classpath`(@TempDir dir: File) {
        captured(dir, extraBuild = "\ndependencies { testRuntimeOnly(\"org.slf4j:slf4j-api:\" + providers.gradleProperty(\"slf4j\").getOrElse(\"2.0.13\")) }\n")
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()

        val output = runner(dir, "test", COMPLEMENT, "-Pslf4j=2.0.12").build().output

        assertRecordedInFull(dir, output, AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND)
        assertContains(output, "classpath")
    }

    /** A jar of `dev.vendor:ro:1.0` holding [flavor], laid out as Gradle's module cache lays it out under [modules]. */
    private fun moduleCacheJar(modules: File, flavor: String): File {
        val bytes = ByteArrayOutputStream().also { out ->
            JarOutputStream(out, Manifest().apply { mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0" }).use {
                it.putNextEntry(JarEntry("vendor.properties"))
                it.write("flavor=$flavor\n".toByteArray())
                it.closeEntry()
            }
        }.toByteArray()
        val sha1 = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
        return File(modules, "files-2.1/dev.vendor/ro/1.0/$sha1/ro-1.0.jar").apply { parentFile.mkdirs(); writeBytes(bytes) }
    }

    /** A run whose test classpath takes [jar], with `GRADLE_RO_DEP_CACHE` naming [readOnly], or nothing. */
    private fun withVendorJar(dir: File, jar: File, readOnly: File?, vararg args: String): BuildResult =
        runner(dir, "test", *args, "-PvendorJar=${jar.absolutePath}").withEnvironment(
            System.getenv().filterKeys { it != "GRADLE_RO_DEP_CACHE" } +
                listOfNotNull(readOnly?.let { "GRADLE_RO_DEP_CACHE" to it.absolutePath }),
        ).build()

    /** [selected], over a jar from the read-only dependency cache [readOnly] holds. */
    private fun selectedOverReadOnlyCache(dir: File, jar: File, readOnly: File) {
        writeSample(dir, extraBuild = "\ndependencies { testRuntimeOnly(files(providers.gradleProperty(\"vendorJar\").get())) }\n")
        committed(dir)
        withVendorJar(dir, jar, readOnly)
        changeAlpha(dir)
        commit(dir, "change alpha")
        withVendorJar(dir, jar, readOnly, SELECT, BASE)
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")
    }

    @Test
    fun `a read-only dependency cache moved, or swapped for the Gradle home's cache, leaves out what the selecting run ran`(
        @TempDir root: File,
    ) {
        val dir = File(root, "build")
        val first = File(root, "ro-first")
        val jar = moduleCacheJar(File(first, "modules-2"), "a")
        val relative = jar.relativeTo(File(first, "modules-2")).invariantSeparatorsPath
        selectedOverReadOnlyCache(dir, jar, first)
        val second = File(root, "ro-second").also { first.copyRecursively(it) }

        val moved = withVendorJar(dir, File(second, "modules-2/$relative"), second, COMPLEMENT).output

        assertEquals(early, ranTests(dir), moved)
        assertContains(moved, "2 tests left out as already run, 4 run")

        val inHome = jar.copyTo(File(FunctionalGradle.testKitDir(), "caches/modules-2/$relative"), overwrite = true)
        // Gradle compares a classpath by content, so the test task would otherwise be up to date.
        File(dir, "build/test-results").deleteRecursively()
        val swapped = withVendorJar(dir, inHome, null, COMPLEMENT).output

        assertEquals(early, ranTests(dir), swapped)
        assertContains(swapped, "2 tests left out as already run, 4 run")
    }

    @Test
    fun `a jar the read-only dependency cache holds with other content runs every test, naming the classpath`(@TempDir root: File) {
        val dir = File(root, "build")
        val first = File(root, "ro-first")
        selectedOverReadOnlyCache(dir, moduleCacheJar(File(first, "modules-2"), "a"), first)
        val second = File(root, "ro-second")

        val output = withVendorJar(dir, moduleCacheJar(File(second, "modules-2"), "b"), second, COMPLEMENT).output

        assertRecordedInFull(dir, output, AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND)
        assertContains(output, "classpath")
    }

    @Test
    fun `a file the build generates from a property differently runs every test, naming the classpath`(@TempDir dir: File) {
        captured(
            dir,
            extraBuild = "\nval buildInfo = tasks.register(\"buildInfo\") {\n" +
                "    val flavor = providers.gradleProperty(\"flavor\").getOrElse(\"a\")\n" +
                "    val out = layout.buildDirectory.dir(\"generated/res\")\n" +
                "    inputs.property(\"flavor\", flavor)\n    outputs.dir(out)\n" +
                "    doLast { out.get().file(\"build-info.properties\").asFile.writeText(\"flavor=\$flavor\\n\") }\n}\n" +
                "dependencies { testRuntimeOnly(files(buildInfo)) }\n",
        )
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE, "-Pflavor=a").build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")

        val output = runner(dir, "test", COMPLEMENT, "-Pflavor=b").build().output

        assertEquals("flavor=b\n", File(dir, "build/generated/res/build-info.properties").readText())
        assertRecordedInFull(dir, output, AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND)
        assertContains(output, "classpath")
    }

    @Test
    fun `a jar the build keeps under its project cache directory, replaced between the two runs, runs every test`(@TempDir dir: File) {
        val tool = File(dir, ".gradle/tools/tool.jar").apply { parentFile.mkdirs() }
        val write = { flavor: String ->
            JarOutputStream(tool.outputStream()).use { out ->
                out.putNextEntry(JarEntry("tool.properties"))
                out.write("flavor=$flavor\n".toByteArray())
                out.closeEntry()
            }
        }
        write("a")
        captured(dir, extraBuild = "\ndependencies { testRuntimeOnly(files(\".gradle/tools/tool.jar\")) }\n")
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")
        write("b")

        val output = complement(dir).output

        assertRecordedInFull(dir, output, AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND)
        assertContains(output, "classpath")
    }

    @Test
    fun `a jar only another jar's manifest names, built from a property differently, runs every test`(@TempDir dir: File) {
        captured(
            dir,
            extraBuild = "\n" + """
                val buildInfo = tasks.register("buildInfo") {
                    val flavor = providers.gradleProperty("flavor").getOrElse("a")
                    val out = layout.buildDirectory.dir("generated/res")
                    inputs.property("flavor", flavor)
                    outputs.dir(out)
                    doLast { out.get().file("build-info.properties").asFile.writeText("flavor=" + flavor + "\n") }
                }
                val flavorJar = tasks.register<Jar>("flavorJar") {
                    archiveFileName.set("flavor.jar")
                    destinationDirectory.set(layout.buildDirectory.dir("extra"))
                    from(buildInfo)
                }
                val pathJar = tasks.register<Jar>("pathJar") {
                    dependsOn(flavorJar)
                    archiveFileName.set("path.jar")
                    destinationDirectory.set(layout.buildDirectory.dir("extra"))
                    manifest { attributes("Class-Path" to "flavor.jar") }
                }
                dependencies { testRuntimeOnly(files(pathJar)) }
            """.trimIndent(),
        )
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE, "-Pflavor=a").build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")

        val output = runner(dir, "test", COMPLEMENT, "-Pflavor=b").build().output

        assertRecordedInFull(dir, output, AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND)
        assertContains(output, "classpath")
    }

    @Test
    fun `a jar only a dependency's manifest names, replaced in place, runs every test`(@TempDir dir: File, @TempDir vendor: File) {
        // Outside the build, so neither the commit nor a clean tree fixes it.
        val named = File(vendor, "lib/a.jar")
        val jar = { target: File, classPath: String?, flavor: String ->
            target.parentFile.mkdirs()
            val manifest = Manifest().apply {
                mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                if (classPath != null) mainAttributes[Attributes.Name.CLASS_PATH] = classPath
            }
            JarOutputStream(target.outputStream(), manifest).use { out ->
                out.putNextEntry(JarEntry("vendor.properties"))
                out.write("flavor=$flavor\n".toByteArray())
                out.closeEntry()
            }
        }
        jar(File(vendor, "vendor.jar"), "lib/a.jar", "")
        jar(named, null, "a")
        captured(dir, extraBuild = "\ndependencies { testRuntimeOnly(files(\"${File(vendor, "vendor.jar").invariantSeparatorsPath}\")) }\n")
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")
        jar(named, null, "b")

        val output = runner(dir, "test", COMPLEMENT).build().output

        assertRecordedInFull(dir, output, AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND)
        assertContains(output, "classpath")
    }

    @Test
    fun `a classpath file the test task's doFirst writes from a property differently runs every test`(@TempDir dir: File) {
        captured(
            dir,
            extraBuild = "\n" + """
                tasks.test {
                    val flavor = providers.gradleProperty("flavor").orElse("a")
                    val info = layout.buildDirectory.file("resources/test/build-info.properties")
                    doFirst { info.get().asFile.apply { parentFile.mkdirs() }.writeText("flavor=" + flavor.get() + "\n") }
                }
            """.trimIndent(),
        )
        // The capture digested the classpath before the doFirst first wrote the file: this run sees
        // it appear, runs everything and records it.
        runner(dir, "test", SELECT, BASE).build()
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")

        val output = runner(dir, "test", COMPLEMENT, "-Pflavor=b").build().output

        assertEquals(everyTest, ranTests(dir), output)
        assertEquals(AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertContains(output, "build/resources/test/build-info.properties")
    }

    @Test
    fun `a jar outside the build the test task's doFirst writes from a property differently runs every test`(@TempDir dir: File, @TempDir vendor: File) {
        val jar = File(vendor, "vendor.jar")
        for (flavor in listOf("a", "b")) java.util.zip.ZipOutputStream(File(vendor, "$flavor.jar").outputStream()).use {
            it.putNextEntry(java.util.zip.ZipEntry("flavor.txt")); it.write(flavor.toByteArray()); it.closeEntry()
        }
        File(vendor, "a.jar").copyTo(jar)
        captured(
            dir,
            extraBuild = "\n" + """
                dependencies { "testImplementation"(files("${jar.invariantSeparatorsPath}")) }
                tasks.test {
                    val flavor = providers.gradleProperty("flavor").orElse("a")
                    val vendor = file("${vendor.invariantSeparatorsPath}")
                    doFirst { vendor.resolve(flavor.get() + ".jar").copyTo(vendor.resolve("vendor.jar"), overwrite = true) }
                }
            """.trimIndent(),
        )
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")

        val output = runner(dir, "test", COMPLEMENT, "-Pflavor=b").build().output

        assertEquals(everyTest, ranTests(dir), output)
        assertEquals(AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    @Test
    fun `a jar outside the build the test task's doFirst writes alike in both runs keeps the complement`(@TempDir dir: File, @TempDir vendor: File) {
        val jar = File(vendor, "vendor.jar")
        for (flavor in listOf("a", "b")) java.util.zip.ZipOutputStream(File(vendor, "$flavor.jar").outputStream()).use {
            it.putNextEntry(java.util.zip.ZipEntry("flavor.txt")); it.write(flavor.toByteArray()); it.closeEntry()
        }
        File(vendor, "a.jar").copyTo(jar)
        captured(
            dir,
            extraBuild = "\n" + """
                dependencies { "testImplementation"(files("${jar.invariantSeparatorsPath}")) }
                tasks.test {
                    val flavor = providers.gradleProperty("flavor").orElse("a")
                    val vendor = file("${vendor.invariantSeparatorsPath}")
                    doFirst { vendor.resolve(flavor.get() + ".jar").copyTo(vendor.resolve("vendor.jar"), overwrite = true) }
                }
            """.trimIndent(),
        )
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")

        val output = runner(dir, "test", COMPLEMENT).build().output

        assertEquals(early, ranTests(dir), output)
    }

    @Test
    fun `a task configured differently runs every test, naming its configuration`(@TempDir dir: File) {
        captured(dir, extraBuild = "\ntasks.test { systemProperty(\"sample.mode\", providers.gradleProperty(\"mode\").getOrElse(\"a\")) }\n")
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()

        val output = runner(dir, "test", COMPLEMENT, "-Pmode=b").build().output

        assertRecordedInFull(dir, output, AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND)
        assertContains(output, "configuration")
    }

    @Test
    fun `a JVM argument an argument provider sets differently runs every test, naming the configuration`(@TempDir dir: File) {
        captured(
            dir,
            extraBuild = "\ntasks.test {\n    val mode = providers.gradleProperty(\"mode\").getOrElse(\"a\")\n" +
                "    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf(\"-Dsample.mode=\$mode\") })\n}\n",
        )
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()

        val output = runner(dir, "test", COMPLEMENT, "-Pmode=b").build().output

        assertRecordedInFull(dir, output, AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND)
        assertContains(output, "configuration")
    }

    @Test
    fun `a system property the test task's doFirst sets from a property differently runs every test, naming the configuration`(@TempDir dir: File) {
        captured(
            dir,
            extraBuild = "\n" + """
                tasks.test {
                    val flavor = providers.gradleProperty("flavor").getOrElse("a")
                    doFirst { (this as Test).systemProperty("flavor", flavor) }
                }
            """.trimIndent(),
        )
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE, "-Pflavor=a").build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")

        val output = runner(dir, "test", COMPLEMENT, "-Pflavor=b").build().output

        assertRanEverythingOverConfiguration(dir, output)
    }

    @Test
    fun `a system property only the selecting run's doFirst sets runs every test in the complement`(@TempDir dir: File) {
        captured(
            dir,
            extraBuild = "\n" + """
                tasks.test {
                    val flavor = providers.gradleProperty("flavor")
                    if (flavor.isPresent) {
                        val value = flavor.get()
                        doFirst { (this as Test).systemProperty("flavor", value) }
                    }
                }
            """.trimIndent(),
        )
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE, "-Pflavor=a").build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")

        val output = complement(dir).output

        assertRanEverythingOverConfiguration(dir, output)
    }

    @Test
    fun `a JVM argument only the complement's doFirst adds runs every test, naming the configuration`(@TempDir dir: File) {
        captured(
            dir,
            extraBuild = "\n" + """
                tasks.test {
                    if (providers.gradleProperty("mode").isPresent) {
                        doFirst { (this as Test).jvmArgs("-Dsample.mode=b") }
                    }
                }
            """.trimIndent(),
        )
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")

        val output = runner(dir, "test", COMPLEMENT, "-Pmode").build().output

        assertRanEverythingOverConfiguration(dir, output)
    }

    @Test
    fun `a system property the test task's doFirst sets alike in both runs keeps the complement`(@TempDir dir: File) {
        captured(dir, extraBuild = "\ntasks.test { doFirst { (this as Test).systemProperty(\"flavor\", \"a\") } }\n")
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")

        val output = complement(dir).output

        assertEquals(early, ranTests(dir), output)
        assertContains(output, "2 tests left out as already run, 4 run")
    }

    @Test
    fun `a selecting run whose test task's doFirst turns on fail-fast leaves no record`(@TempDir dir: File) {
        captured(
            dir,
            extraBuild = "\n" + """
                tasks.test {
                    val failFirst = providers.gradleProperty("failFirst").isPresent
                    doFirst { (this as Test).failFast = failFirst }
                }
            """.trimIndent(),
        )
        File(dir, "src/main/java/dev/sample/Alpha.java").writeText(
            "package dev.sample;\npublic class Alpha { public int twice(int n) { return n * 3; } }\n"
        )
        commit(dir, "break alpha")
        val selecting = runner(dir, "test", SELECT, BASE, "-PfailFirst").buildAndFail()
        assertTrue("dev.sample.XrayTest" in ranTests(dir), selecting.output)
        assertEquals(null, selectionRecord(dir), "a run its doFirst made fail-fast left a record")

        val output = runner(dir, "test", COMPLEMENT).buildAndFail().output

        assertEquals(everyTest, ranTests(dir), output)
        assertEquals("complement-no-record", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    @Test
    fun `a selecting run whose test task turns on fail-fast in an action after the last look leaves no record`(@TempDir dir: File) {
        // Every action wrapped, so none is found by its name and the last look cannot tell that one
        // follows it; fail-fast is turned on around the task's own action.
        captured(
            dir,
            extraBuild = "\n" + """
                tasks.test {
                    val failFirst = providers.gradleProperty("failFirst").isPresent
                    gradle.taskGraph.whenReady {
                        actions = actions.map { action ->
                            val own = (action as? Describable)?.displayName == "Execute executeTests"
                            Action<Task> {
                                if (own) (this as Test).failFast = failFirst
                                action.execute(this)
                            }
                        }
                    }
                }
            """.trimIndent(),
        )
        File(dir, "src/main/java/dev/sample/Alpha.java").writeText(
            "package dev.sample;\npublic class Alpha { public int twice(int n) { return n * 3; } }\n"
        )
        commit(dir, "break alpha")
        val selecting = runner(dir, "test", SELECT, BASE, "-PfailFirst").buildAndFail()
        assertTrue("dev.sample.XrayTest" in ranTests(dir), selecting.output)
        assertEquals(null, selectionRecord(dir), "a run an action after the last look made fail-fast left a record")

        val output = runner(dir, "test", COMPLEMENT).buildAndFail().output

        assertEquals(everyTest, ranTests(dir), output)
        assertEquals("complement-no-record", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    /** A build that, given `-Pflavor`, places an action setting it as a system property right before the task's own. */
    private val lateFlavor = "\n" + """
        tasks.test {
            val flavor = providers.gradleProperty("flavor")
            if (flavor.isPresent) {
                val value = flavor.get()
                gradle.taskGraph.whenReady {
                    val own = actions.indexOfFirst { (it as? Describable)?.displayName == "Execute executeTests" }
                    actions.add(own, Action<Task> { (this as Test).systemProperty("flavor", value) })
                }
            }
        }
    """.trimIndent()

    @Test
    fun `a complement whose configuration an action after the last look sets differently runs every test`(@TempDir dir: File) {
        captured(dir, extraBuild = lateFlavor)
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")

        val output = runner(dir, "test", COMPLEMENT, "-Pflavor=b").build().output

        assertEquals(everyTest, ranTests(dir), output)
        assertEquals("late-task-action", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertContains(output, "every test ran")
    }

    @Test
    fun `a complement whose task's own action the build wrapped runs every test`(@TempDir dir: File) {
        captured(
            dir,
            extraBuild = "\n" + """
                tasks.test {
                    val flavor = providers.gradleProperty("flavor")
                    if (flavor.isPresent) {
                        val value = flavor.get()
                        gradle.taskGraph.whenReady {
                            val own = actions.indexOfFirst { (it as? Describable)?.displayName == "Execute executeTests" }
                            val wrapped = actions[own]
                            actions = actions.toMutableList().also {
                                it[own] = Action<Task> {
                                    (this as Test).systemProperty("flavor", value)
                                    wrapped.execute(this)
                                }
                            }
                        }
                    }
                }
            """.trimIndent(),
        )
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")

        val output = runner(dir, "test", COMPLEMENT, "-Pflavor=b").build().output

        assertEquals(everyTest, ranTests(dir), output)
        assertEquals("late-task-action", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    @Test
    fun `a selecting run with an action after the last look runs every test and leaves no record`(@TempDir dir: File) {
        captured(dir, extraBuild = lateFlavor)
        changeAlpha(dir)
        commit(dir, "change alpha")

        val output = runner(dir, "test", SELECT, BASE, "-Pflavor=b").build().output

        assertEquals(everyTest, ranTests(dir), output)
        assertEquals("late-task-action", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertEquals(null, selectionRecord(dir), "a run that ran every test left a record")
    }

    @Test
    fun `a doFirst added once the task graph is ready keeps the complement`(@TempDir dir: File) {
        captured(
            dir,
            extraBuild = "\n" + """
                tasks.test {
                    gradle.taskGraph.whenReady { doFirst { (this as Test).systemProperty("flavor", "a") } }
                }
            """.trimIndent(),
        )
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE).build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")

        val output = complement(dir).output

        assertEquals(early, ranTests(dir), output)
        assertEquals(null, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
    }

    @Test
    fun `a record from another Java runtime runs every test uncaptured, noting the mismatch`(@TempDir dir: File) {
        selected(dir)
        val record = File(mapDir(dir), AgentContract.SELECTION_FILE)
        record.writeText(
            record.readLines().joinToString("\n", postfix = "\n") {
                if (it.startsWith("#!${AgentContract.JVM_NOTE_PREFIX}java.vendor\t")) "#!${AgentContract.JVM_NOTE_PREFIX}java.vendor\tAnother Vendor" else it
            }
        )
        val before = mapFiles(dir)

        val output = complement(dir).output

        assertEquals(everyTest, ranTests(dir), output)
        val notes = decisionNotes(dir)
        assertEquals(AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND, notes[AgentContract.REFUSAL_KIND_NOTE], output)
        assertContains(notes[AgentContract.FULL_RUN_REASON_NOTE].orEmpty(), "java.vendor")
        assertEquals(before, mapFiles(dir), "an uncaptured run changed the map")
    }

    @Test
    fun `tests named on a complement run all run, declined as tests-named`(@TempDir dir: File) {
        selected(dir)
        val before = mapFiles(dir)

        val output = runner(dir, "test", COMPLEMENT, "--tests", "dev.sample.XrayTest").build().output

        assertEquals(setOf("dev.sample.XrayTest"), ranTests(dir), output)
        assertEquals("tests-named", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertFalse("recorded no coverage" in output, output)
        assertEquals(before, mapFiles(dir), "a run of named tests changed the map")
    }

    @Test
    fun `a complement run whose record was replaced since the last one is not up to date`(@TempDir dir: File) {
        selected(dir)
        val first = File(mapDir(dir), AgentContract.SELECTION_FILE).readText()
        runner(dir, "test", SELECT, BASE, "-Pyoriwake.alwaysRun=dev.sample.CharlieTest").build()
        assertEquals(late + "dev.sample.CharlieTest", ranTests(dir))
        val second = File(mapDir(dir), AgentContract.SELECTION_FILE).readText()
        // A saved record at a fixed path, as a later selecting run hands over a new one: between the
        // two complement runs only the record changes, not the commit, the classpath or the options.
        val saved = File(dir.parentFile, "${dir.name}-saved").apply { deleteRecursively() }
        File(dir, ".gradle/yoriwake").copyRecursively(saved)
        val savedRecord = File(saved, "${mapDir(dir).name}/${AgentContract.SELECTION_FILE}")
        savedRecord.writeText(first)
        runner(dir, "test", "-Pyoriwake.complement=${saved.absolutePath}").build()
        assertEquals(early, ranTests(dir))
        savedRecord.writeText(second)

        val result = runner(dir, "test", "-Pyoriwake.complement=${saved.absolutePath}").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome, result.output)
        assertEquals(early - "dev.sample.CharlieTest", ranTests(dir), result.output)
    }

    @Test
    fun `complementing beside selecting fails, naming both`(@TempDir dir: File) {
        captured(dir)

        val output = runner(dir, "test", COMPLEMENT, SELECT).buildAndFail().output

        assertContains(output, "-Pyoriwake.select")
        assertContains(output, "-Pyoriwake.complement")
    }

    @Test
    fun `every Kotest spec runs in the complement, though the selecting run ran it`(@TempDir dir: File) {
        File(dir, "settings.gradle.kts").writeText("""rootProject.name = "engine"""")
        File(dir, "build.gradle.kts").writeText(
            """
            plugins {
                kotlin("jvm") version "2.1.20"
                jacoco
                id("io.github.zeuspizza.yoriwake")
            }
            repositories { mavenCentral() }
            dependencies {
                testImplementation("io.kotest:kotest-runner-junit5:5.9.1")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher")
            }
            kotlin { jvmToolchain(21) }
            tasks.test {
                useJUnitPlatform()
                systemProperty("kotest.framework.classpath.scanning.config.disable", "true")
                systemProperty("kotest.framework.classpath.scanning.autoscan.disable", "true")
            }
            """.trimIndent()
        )
        File(dir, "src/main/kotlin/dev/engine/Same.kt").apply { parentFile.mkdirs() }
            .writeText("package dev.engine\n\ninline fun same(n: Int) = n\n")
        for (name in listOf("Alpha", "Beta")) {
            File(dir, "src/main/kotlin/dev/engine/$name.kt")
                .writeText("package dev.engine\n\nclass $name {\n    fun twice(n: Int) = same(n * 2)\n}\n")
            File(dir, "src/test/kotlin/dev/engine/${name}Spec.kt").apply { parentFile.mkdirs() }.writeText(
                "package dev.engine\n\nimport io.kotest.core.spec.style.StringSpec\nimport io.kotest.matchers.shouldBe\n\n" +
                    "class ${name}Spec : StringSpec({\n    \"doubles\" { $name().twice(1) shouldBe 2 }\n})\n"
            )
        }
        File(dir, ".gitignore").writeText("build/\n.gradle/\n.kotlin/\n")
        git(dir, "init")
        commit(dir, "base")
        runner(dir, "test").build()
        File(dir, "src/main/kotlin/dev/engine/Beta.kt")
            .writeText("package dev.engine\n\nclass Beta {\n    fun twice(n: Int) = same(n + n)\n}\n")
        commit(dir, "change beta")
        runner(dir, "test", SELECT, BASE).build()
        val specs = setOf("dev.engine.AlphaSpec", "dev.engine.BetaSpec")
        assertEquals(specs, ranTests(dir))
        assertTrue(selectionRecord(dir) != null, "the selecting run left no record")

        val output = complement(dir).output

        assertEquals(specs, ranTests(dir), output)
        assertEquals(setOf("ENGINE_RUNS_EVERYTHING"), decisionReasons(dir).values.toSet(), output)
    }

    /** Checks a complement run that could not use its record ran and recorded as a run without the flag. */
    private fun assertRecordedInFull(dir: File, output: String, refusal: String) {
        assertEquals(everyTest, ranTests(dir), output)
        assertEquals(refusal, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertEquals(head(dir), stamp(dir), "the run did not record the map\n$output")
    }

    /** Checks a complement run whose configuration moved after its first comparison ran every test, naming it. */
    private fun assertRanEverythingOverConfiguration(dir: File, output: String) {
        assertEquals(everyTest, ranTests(dir), output)
        assertEquals(AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND, decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], output)
        assertContains(output, "configuration")
    }

    private fun writeSample(dir: File, forkEvery: Boolean = false, parameterised: Boolean = false, extraBuild: String = "") {
        dir.mkdirs()
        val beta = "@Test void passes() { assertEquals(3, new Beta().thrice(1)); }"
        val alpha = "@Test void passes() { assertEquals(2, new Alpha().twice(1)); }"
        val imports = "package dev.sample;\nimport org.junit.jupiter.api.*;\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n"
        val tests = early.map { it.removePrefix("dev.sample.") }.map { name ->
            "src/test/java/dev/sample/$name.java" to "${imports}class $name { $beta }\n"
        } + listOf(
            "src/test/java/dev/sample/XrayTest.java" to "${imports}class XrayTest { $alpha }\n",
            "src/test/java/dev/sample/ZuluTest.java" to "${imports}class ZuluTest {\n" +
                "  @Test void passes() throws Exception {\n" +
                "    if (new java.io.File(\"build/halt.flag\").exists()) Runtime.getRuntime().halt(1);\n" +
                "    Assumptions.assumeTrue(System.getenv(\"ZULU_RUNS\") != null || !new java.io.File(\"build/zulu-assumes\").exists());\n" +
                "    assertEquals(2, new Alpha().twice(1));\n  }\n}\n",
        ) + if (parameterised) listOf(
            "src/test/java/dev/sample/YankeeTest.java" to "${imports}import org.junit.jupiter.params.ParameterizedTest;\n" +
                "import org.junit.jupiter.params.provider.ValueSource;\n" +
                "class YankeeTest { @ParameterizedTest @ValueSource(ints = {1, 2}) void each(int n) { assertEquals(2 * n, new Alpha().twice(n)); } }\n",
        ) else emptyList()
        build(
            dir,
            "build.gradle.kts" to minimalBuild + (if (forkEvery) "\ntasks.test { forkEvery = 1 }\n" else "") + extraBuild,
            oneClass, secondClass, classOrderByName, *tests.toTypedArray(),
        )
    }

    @Test
    fun `a record made under a key complements a run with that key, and one without it runs every test`(@TempDir root: File) {
        val key = System.getenv() + ("YORIWAKE_FINGERPRINT_KEY" to "0123456789abcdef0123456789abcdef")
        val keyless = System.getenv() - "YORIWAKE_FINGERPRINT_KEY"
        for ((name, environment) in listOf("same" to key, "other" to keyless)) {
            val dir = File(root, name).apply { mkdirs() }
            writeSample(dir, extraBuild = "\ntasks.test { systemProperty(\"db.password\", \"hunter2\") }\n")
            committed(dir)
            runner(dir, "test").withEnvironment(key).build()
            changeAlpha(dir)
            commit(dir, "change alpha")
            runner(dir, "test", SELECT, BASE).withEnvironment(key).build()

            val output = runner(dir, "test", COMPLEMENT).withEnvironment(environment).build().output

            assertEquals(if (name == "same") early else everyTest, ranTests(dir), output)
            if (name == "other") assertContains(output, "the task's configuration")
        }
    }

    /** A committed sample whose map was recorded at HEAD. */
    private fun captured(dir: File, forkEvery: Boolean = false, parameterised: Boolean = false, extraBuild: String = "", vararg flags: String) {
        writeSample(dir, forkEvery, parameterised, extraBuild)
        committed(dir)
        runner(dir, "test", *flags).build()
    }

    /** [captured], then a committed change to Alpha and a selecting run that ran XrayTest and ZuluTest. */
    private fun selected(dir: File, vararg flags: String) {
        captured(dir, flags = flags)
        changeAlpha(dir)
        commit(dir, "change alpha")
        runner(dir, "test", SELECT, BASE, *flags).build()
        assertEquals(setOf("XrayTest", "ZuluTest"), selectionRecord(dir)?.let(::ranIn), "the selecting run left no record")
    }

    private fun changeAlpha(dir: File) {
        File(dir, "src/main/java/dev/sample/Alpha.java").writeText(
            "package dev.sample;\npublic class Alpha { public int twice(int n) { return n + n; } }\n"
        )
    }

    private fun complement(dir: File): BuildResult = runner(dir, "test", COMPLEMENT).build()

    private fun mapDir(dir: File) = File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory)

    private fun selectionRecord(dir: File): String? =
        File(mapDir(dir), AgentContract.SELECTION_FILE).takeIf(File::isFile)?.readText()

    /** The simple names of the test classes a selection record lists. */
    private fun ranIn(record: String): Set<String> = record.lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { it.substringBefore('\t').substringAfter("[class:dev.sample.").substringBefore(']') }
        .toSet()

    private fun reasonsOf(dir: File, classes: Set<String>) =
        decisionReasons(dir).filterKeys { id -> classes.any { "[class:$it]" in id } }.values.toSet()

    private fun stamp(dir: File) = File(mapDir(dir), CoverageDecoder.CAPTURE_COMMIT_FILE).readText().trim()

    private fun head(dir: File): String =
        ProcessBuilder("git", "rev-parse", "HEAD").directory(dir).start().inputStream.bufferedReader().readText().trim()

    /** The map files a run reads to select, and the selection record, as bytes. */
    private fun mapFiles(dir: File): Map<String, String> = mapDir(dir).listFiles().orEmpty()
        .filter { it.isFile && it.name in COMPARED }
        .associate { it.name to it.readText() }
        .also { assertNotEquals(emptyMap(), it) }

    private companion object {
        const val SELECT = "-Pyoriwake.select"
        const val COMPLEMENT = "-Pyoriwake.complement"
        const val BASE = "-Pyoriwake.base=HEAD"
        val COMPARED = setOf(
            AgentContract.COVERAGE_FILE, AgentContract.POSITIONS_FILE, AgentContract.FIRST_TOUCH_FILE,
            AgentContract.MAP_SCHEMA_VERSION_FILE, AgentContract.MAP_DIGEST_FILE, CoverageDecoder.CAPTURE_COMMIT_FILE,
            AgentContract.SELECTION_FILE,
        )
    }
}
