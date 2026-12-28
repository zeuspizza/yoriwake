package io.github.zeuspizza.yoriwake.gradle.breaking

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * Attempts on what a recording with a test retry, with test classes in JVMs of their own or with a pick within
 * the test task leaves in the map, and on a selecting run that orders its tests anew.
 */
class RecordingKindAttempts : StagedAttempt() {

    /** Codec's source, copied where no rule dates a read: only the outcome of the test that reads it can keep that test. */
    private val copying = testTask(
        "dependsOn(\"copyCodec\"); systemProperty(\"codec.copy\", file(\"build/copies/codec.txt\").path); reports.junitXml.mergeReruns = true\n" +
            "    retry { maxRetries = 1 }",
    ).replace("id(\"io.github.zeuspizza.yoriwake\")", "id(\"org.gradle.test-retry\") version \"1.6.6\"\n    id(\"io.github.zeuspizza.yoriwake\")") +
        "\ntasks.register<Copy>(\"copyCodec\") { from(\"${codec.first}\"); rename { \"codec.txt\" }; into(\"build/copies\") }\n"

    /** Fails once where a file is there that it deletes, and reads the copy. */
    private val flips = test(
        "A1FlipsTest",
        "@Test void readsTheCopy() throws Exception { assertFalse(Files.deleteIfExists(Path.of(\"build\", \"armed\")));\n" +
            "assertTrue(Files.readString(Path.of(System.getProperty(\"codec.copy\"))).contains(\"reverse().toString()\")); }",
    )

    private fun flaky(dir: File, vararg recording: String) {
        build(dir, "build.gradle.kts" to copying, *(sample + flips).toTypedArray())
        committed(dir)
        val captured = recorded(dir, "dev.sample.A1FlipsTest")
        File(dir, "build/armed").writeText("")
        val output = runner(dir, "test", "--rerun", *recording).build().output
        assertEquals(false, File(dir, "build/armed").exists(), output)
        if (recording.isNotEmpty()) assertContains(output, "in their own JVM")
        breakCodec(dir)

        assertOutcome(Outcome.HELD_BY_RULE, judged(dir, "dev.sample.A1FlipsTest", Aim.Row("not-known-to-pass"), captured))
    }

    // Track: code reading. Boundary: the build is green and the last round's record says the test passed.
    @Test
    fun `a test only its retry passed at the recording is held as not known to pass`(@TempDir dir: File) = flaky(dir)

    // Track: code reading. Boundary: the first round ran in a JVM of the class's own, the retry in a shared one, both within the test task.
    @Test
    fun `a picked class's test only its retry passed is held as not known to pass`(@TempDir dir: File) =
        flaky(dir, "-Pyoriwake.isolatedCaptureBudget=50x", "-Pyoriwake.isolatedCaptureForks=1")

    // Track: code reading. Boundary: one map holds the picked class's JVM and the shared one, whose tests moved up a place.
    @Test
    fun `a test that shares its JVM with the change is held after another class was recorded alone`(@TempDir dir: File) {
        val slow = "Thread.sleep(400);"
        build(
            dir, "build.gradle.kts" to minimalBuild,
            *(sample - codecTest + keptEncoding.map { (path, text) -> path to text.replace("void fills() {", "void fills() throws Exception { $slow") }).toTypedArray(),
            test("A5WideTest", (1..6).joinToString("\n") { "@Test void later$it() throws Exception { Thread.sleep(100); assertEquals(1, new Other().one()); }" }),
        )
        committed(dir)
        recorded(dir, "dev.sample.A2KeptTest")
        val captured = recorded(dir, "dev.sample.A2KeptTest", "--rerun", "-Pyoriwake.isolatedCaptureBudget=2.2x", "-Pyoriwake.isolatedCaptureForks=1")
        val pick = File(dir, ".gradle/yoriwake").walk().single { it.name == "isolated-pick" }.readLines().filter { it.startsWith("class\t") }
        assertContains(pick.toString(), "A5WideTest")
        assertEquals(false, "A2KeptTest" in pick.toString(), pick.toString())
        breakCodec(dir)

        assertOutcome(Outcome.HELD_BY_RULE, judged(dir, "dev.sample.A2KeptTest", Aim.Row("shares-jvm-changed-class"), captured))
    }

    // Track: code reading. Boundary: a load after the last test of a JVM is passed over where none ran, as in the disabled class's,
    // and
    // the target's own teardown is after the last test of a JVM that ran one, which dates nothing.
    @Test
    fun `a class whose teardown alone asks an interface runs beside one with only a disabled test`(@TempDir dir: File) {
        val port = source("src/main/java/dev/sample/Port.java", "package dev.sample;\npublic interface Port { int send(int n); }")
        build(
            dir, "build.gradle.kts" to minimalBuild, *sample.toTypedArray(), port,
            test("A1DisabledTest", "@AfterAll static void stop() { assertTrue(Port.class.isInterface()); }\n@Test @Disabled void off() { }"),
            test("A2TeardownTest", "@AfterAll static void stop() { assertEquals(1, Port.class.getMethods().length); }\n@Test void one() { assertEquals(1, new Other().one()); }"),
        )
        committed(dir)
        val captured = recorded(dir, "dev.sample.A2TeardownTest", "-Pyoriwake.isolatedCapture")
        File(dir, port.first).writeText(port.second.replace("send(int n);", "send(int n); int sendTwice(int n);"))

        assertOutcome(Outcome.HELD_BY_FORCE, judged(dir, "dev.sample.A2TeardownTest", Aim.Forced("no-coverage-for-changed"), captured))
    }

    // Track: code reading. Boundary: the order puts first the tests that reach the change, and the target reaches it only through one of them.
    @Test
    fun `under failFastOrder a test that shares its JVM with the change is held`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, *(sample + keptEncoding).toTypedArray())
        committed(dir)
        val captured = recorded(dir, "dev.sample.A2KeptTest")
        breakCodec(dir)

        val result = judged(dir, "dev.sample.A2KeptTest", Aim.Row("shares-jvm-changed-class"), captured, "-Pyoriwake.failFastOrder")
        assertOutcome(Outcome.HELD_BY_RULE, result)
        assertContains(decisionNotes(dir), "order")
    }
}
