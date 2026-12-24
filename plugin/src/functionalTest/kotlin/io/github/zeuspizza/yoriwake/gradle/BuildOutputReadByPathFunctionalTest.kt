package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A file under `build/`, off the test classpath, that a test opens by its path: under
 * `buildOutputStrict` a changed one runs the tests that read it, and without it nothing does.
 */
class BuildOutputReadByPathFunctionalTest : FunctionalTestSupport() {

    private val strict = "-Pyoriwake.buildOutputStrict"

    /** Writes `build/fixture/stamp.txt` from the `stamp` property, and nothing when it is `none`. */
    private val fixtureBuild = """
        val genFixture by tasks.registering {
            val stamp = providers.gradleProperty("stamp").orElse("a")
            val out = layout.buildDirectory.file("fixture/stamp.txt")
            inputs.property("stamp", stamp)
            outputs.file(out).optional()
            doLast {
                val file = out.get().asFile
                file.delete()
                if (stamp.get() != "none") file.apply { parentFile.mkdirs() }.writeText(stamp.get() + "\n")
                // Past a coarse clock's tick: a file as new as the test task's start counts as written while its tests ran.
                Thread.sleep(50)
            }
        }
        val late = providers.gradleProperty("late")
        tasks.test {
            dependsOn(genFixture)
            // A JVM per class, so that the window one read opens holds no other class.
            setForkEvery(1)
            if (late.isPresent) {
                val stamp = layout.buildDirectory.file("fixture/stamp.txt").get().asFile
                val text = late.get()
                doFirst { stamp.writeText(text + "\n") }
            }
        }
    """.trimIndent()

    private val stampTest = "src/test/java/dev/sample/StampTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import java.io.File;
        import java.util.Scanner;
        class StampTest {
            @Test void reads() throws Exception {
                File stamp = new File("build/fixture/stamp.txt");
                if (stamp.exists()) try (Scanner in = new Scanner(stamp)) { in.nextLine(); }
            }
        }
    """.trimIndent()

    private val reader = "dev.sample.StampTest"
    private val everyTest = setOf("dev.sample.AlphaTest", "dev.sample.BetaTest", reader)

    private fun sample(dir: File, vararg files: Pair<String, String>, settings: String = "") {
        build(
            dir, "build.gradle.kts" to "$minimalBuild\n$fixtureBuild\n$settings\n",
            oneClass, oneTest, secondClass, secondTest, stampTest, classOrderByName, *files,
        )
        committed(dir)
    }

    private fun select(dir: File, vararg flags: String) = runner(dir, "test", SELECT, BASE, *flags).build().output

    @Test
    fun `under buildOutputStrict a changed file a test reads by path runs that test, and without it does not`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test", strict).build()
        changeBeta(dir)

        val same = select(dir, strict)
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), same)

        val changed = select(dir, strict, "-Pstamp=b")
        assertEquals(setOf("dev.sample.BetaTest", reader), ranTests(dir), changed)
        assertContains(changed, "build output this task's tests read changed since the map was captured: build/fixture/stamp.txt (changed)")
        // The file on disk holds b now, which explain compares as the run did.
        assertContains(runner(dir, "yoriwakeExplainTest", BASE, strict).build().output, "build/fixture/stamp.txt (changed)")
        assertEquals("SHARES_JVM_WITH_CHANGE", decisionReasons(dir).entries.single { reader in it.key }.value, changed)

        val off = select(dir, "-Pstamp=c")
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), off)
        assertFalse("stamp.txt" in off, off)
    }

    @Test
    fun `under buildOutputStrict a file read by path that is gone runs every test`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test", strict).build()
        changeBeta(dir)

        val gone = select(dir, strict, "-Pstamp=none")

        assertEquals(everyTest, ranTests(dir), gone)
        assertEquals("classpath-files-changed", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], gone)
        assertContains(gone, "build/fixture/stamp.txt (gone)")
    }

    @Test
    fun `a map recorded without buildOutputStrict runs every test once under it`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test").build()
        changeBeta(dir)

        val first = select(dir, strict)
        assertEquals(everyTest, ranTests(dir), first)
        assertEquals("classpath-files-unrecorded", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], first)
        assertContains(first, "the map was recorded without buildOutputStrict")

        commit(dir, "beta")
        File(dir, secondClass.first).writeText("package dev.sample;\npublic class Beta { public int thrice(int n) { return 3 * n; } }\n")
        val second = select(dir, strict, "-Pstamp=a")
        assertFalse("dev.sample.AlphaTest" in ranTests(dir), second)
        assertNull(decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], second)
    }

    @Test
    fun `under buildOutputStrict the test that reads what it wrote under the build directory always runs, named`(@TempDir dir: File) {
        val writer = "src/test/java/dev/sample/YieldTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import java.io.*;
            class YieldTest {
                @Test void writesAndReads() throws Exception {
                    File report = new File("build/out/report.txt");
                    report.getParentFile().mkdirs();
                    try (FileWriter out = new FileWriter(report)) { out.write("r"); }
                    try (FileReader in = new FileReader(report)) { in.read(); }
                    File scratch = new File("build/out/scratch.txt");
                    try (FileWriter out = new FileWriter(scratch)) { out.write("s"); }
                    try (FileReader in = new FileReader(scratch)) { in.read(); }
                    scratch.delete();
                }
            }
        """.trimIndent()
        sample(dir, writer)
        runner(dir, "test", strict).build()
        changeBeta(dir)

        val output = select(dir, strict)
        assertEquals(setOf("dev.sample.BetaTest", "dev.sample.YieldTest"), ranTests(dir), output)
        assertContains(output, "1 file(s) under a build directory were written while the map's tests ran")
        assertContains(output, "build/out/report.txt")

        val off = select(dir)
        assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir), off)
    }

    @Test
    fun `under buildOutputStrict a file read by path a doFirst rewrites after the comparison runs every test`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test", strict).build()
        changeBeta(dir)

        val output = select(dir, strict, "-Plate=z")

        assertEquals(everyTest, ranTests(dir), output)
        assertContains(output, "build output this task's tests read changed after it was compared")
    }

    @Test
    fun `under buildOutputStrict a test task whose tests read a changed file by path is not up to date`(@TempDir dir: File) {
        sample(dir)
        fun outcome(vararg flags: String) = runner(dir, "test", *flags).build().task(":test")!!.outcome
        outcome(strict)
        assertEquals(TaskOutcome.UP_TO_DATE, outcome(strict), "nothing changed")
        assertEquals(TaskOutcome.SUCCESS, outcome(strict, "-Pstamp=b"))
        assertEquals(TaskOutcome.UP_TO_DATE, outcome(strict, "-Pstamp=b"), "recorded again")
    }

    @Test
    fun `under buildOutputStrict a selecting run is up to date though its tests rewrote a file stampedFiles lists`(@TempDir dir: File) {
        fun writer(name: String) = "src/test/java/dev/sample/YieldTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import java.io.*;
            class YieldTest {
                @Test void $name() throws Exception {
                    File report = new File("build/out/report.txt");
                    report.getParentFile().mkdirs();
                    try (FileWriter out = new FileWriter(report)) { out.write("" + System.nanoTime()); }
                    try (FileReader in = new FileReader(report)) { in.read(); }
                }
            }
        """.trimIndent()
        sample(dir, writer("writes"), settings = "yoriwake { stampedFiles.add(\"build/out/*\") }")
        runner(dir, "test", strict).build()
        writer("writesAgain").let { (path, text) -> File(dir, path).writeText(text) }

        val changed = runner(dir, "test", SELECT, BASE, strict).build()
        assertEquals(TaskOutcome.SUCCESS, changed.task(":test")!!.outcome)
        assertEquals(setOf("dev.sample.YieldTest"), ranTests(dir), changed.output)
        assertEquals(TaskOutcome.UP_TO_DATE, runner(dir, "test", SELECT, BASE, strict).build().task(":test")!!.outcome)
    }

    @Test
    fun `under buildOutputStrict a selecting run whose tests read a secret file always runs, whatever it holds`(@TempDir dir: File) {
        sample(dir, settings = "yoriwake { secretNames.add(\"build/fixture/stamp.txt\") }")
        runner(dir, "test", strict).build()
        changeBeta(dir)

        for (stamp in listOf("a", "a", "b")) {
            val selecting = runner(dir, "test", SELECT, BASE, strict, "-Pstamp=$stamp").build()
            assertEquals(TaskOutcome.SUCCESS, selecting.task(":test")!!.outcome)
            assertEquals(setOf("dev.sample.BetaTest", reader), ranTests(dir), selecting.output)
        }
    }

    @Test
    fun `under buildOutputStrict the build cache holds no result of a task whose tests read a file by path`(@TempDir dir: File) {
        sample(dir)
        File(dir, "settings.gradle.kts").appendText("\nbuildCache { local { directory = file(\"build-cache\") } }\n")
        File(dir, ".gitignore").appendText("\nbuild-cache/\n")
        commit(dir, "cache")
        fun outcome(vararg flags: String) = runner(dir, "clean", "test", "--build-cache", strict, *flags).build().task(":test")!!.outcome
        outcome()
        assertEquals(TaskOutcome.SUCCESS, outcome("-Pstamp=b"))
        assertEquals(TaskOutcome.SUCCESS, outcome("-Pstamp=b"), "the map now records b, and no input says so")
    }

    @Test
    fun `under buildOutputStrict a complement leaves a test out only while the file it read holds what it did`(@TempDir dir: File) {
        sample(dir)
        runner(dir, "test", strict).build()
        changeBeta(dir)
        commit(dir, "beta")
        runner(dir, "test", SELECT, "-Pyoriwake.base=HEAD~1", strict, "-Pstamp=b").build()
        assertEquals(setOf("dev.sample.BetaTest", reader), ranTests(dir))

        // As a later CI job has it: the record alone, and no map.
        val saved = File(dir.parentFile, "${dir.name}-saved")
        File(dir, ".gradle/yoriwake").copyRecursively(saved)
        saved.walkBottomUp().filter { it.isFile && it.name != AgentContract.SELECTION_FILE }.forEach { it.delete() }
        val maps = File(dir, ".gradle/yoriwake").also { it.renameTo(File(dir.parentFile, "${dir.name}-maps")) }
        val alone = runner(dir, "test", "$COMPLEMENT=${saved.absolutePath}", strict, "-Pstamp=b").build().output
        assertEquals(setOf("dev.sample.AlphaTest"), ranTests(dir), alone)
        maps.deleteRecursively()
        File(dir.parentFile, "${dir.name}-maps").renameTo(maps)

        val same = runner(dir, "test", COMPLEMENT, strict, "-Pstamp=b").build().output
        assertEquals(setOf("dev.sample.AlphaTest"), ranTests(dir), same)

        val moved = runner(dir, "test", COMPLEMENT, strict, "-Pstamp=c").build().output
        assertEquals(everyTest, ranTests(dir), moved)
        assertEquals("complement-record-mismatch", decisionNotes(dir)[AgentContract.REFUSAL_KIND_NOTE], moved)
    }

    @Test
    fun `under buildOutputStrict the selection record holds no digest of a file named as secret since the recording`(@TempDir dir: File) {
        sample(dir, settings = "if (providers.gradleProperty(\"listed\").isPresent) yoriwake { secretNames.add(\"build/fixture/stamp.txt\") }")
        runner(dir, "test", strict).build()
        changeBeta(dir)
        commit(dir, "beta")
        fun recordHides(vararg flags: String): Boolean {
            runner(dir, "test", SELECT, "-Pyoriwake.base=HEAD~1", strict, *flags).build()
            assertEquals(setOf("dev.sample.BetaTest"), ranTests(dir))
            val record = File(dir, ".gradle/yoriwake").walkTopDown().single { it.name == AgentContract.SELECTION_FILE }.readText()
            assertContains(record, "build/fixture/stamp.txt\\t")
            return "build/fixture/stamp.txt\\thidden" in record
        }
        assertFalse(recordHides())
        // No input of the task tells that the file was listed, which is no change to the checkout here.
        assertTrue(recordHides("-Plisted"))

        val complement = runner(dir, "test", COMPLEMENT, strict, "-Plisted").build().output

        assertEquals(everyTest, ranTests(dir), complement)
        assertContains(complement, "build/fixture/stamp.txt, named as secret, so the record holds no digest of it")
    }

    @Test
    fun `the doctor offers buildOutputStrict once a map records such a read`(@TempDir dir: File) {
        sample(dir)
        val before = runner(dir, "yoriwakeDoctorTest").build().output
        assertFalse("buildOutputStrict closes a gap" in before, before)
        runner(dir, "test").build()

        val offered = runner(dir, "yoriwakeDoctorTest").build().output
        assertContains(offered, "buildOutputStrict closes a gap")
        assertContains(offered, "build/fixture/stamp.txt")
        val set = runner(dir, "yoriwakeDoctorTest", strict).build().output
        assertFalse("buildOutputStrict closes a gap" in set, set)
    }
    private companion object {
        const val SELECT = "-Pyoriwake.select"
        const val COMPLEMENT = "-Pyoriwake.complement"
        const val BASE = "-Pyoriwake.base=HEAD"
    }
}
