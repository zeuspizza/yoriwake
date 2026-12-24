package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.select.Rule
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.SharedJvmAdvice
import io.github.zeuspizza.yoriwake.gradle.report.SharedJvmAdvice.Counts
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** When the line on tests that share a JVM is printed, and what it says on each build tool. */
class SharedJvmAdviceTest {

    @TempDir
    lateinit var mapDir: File

    private fun position(jvm: String, sequence: Int, testClass: String) =
        "$jvm\t$sequence\t[engine:junit-jupiter]/[class:$testClass]/[method:runs()]"

    /** A map whose test JVMs ran the classes [jvms] names, those in [alone] recorded in isolation. */
    private fun map(vararg jvms: Pair<String, List<String>>, alone: Set<String> = emptySet(), budget: String? = null): File {
        mapDir.listFiles().orEmpty().forEach(File::delete)
        File(mapDir, "positions.tsv").writeText(
            jvms.flatMap { (jvm, classes) -> classes.mapIndexed { index, name -> position(jvm, index + 1, name) } }.joinToString("\n", postfix = "\n"),
        )
        File(mapDir, "jvm-mode.tsv").writeText(
            jvms.joinToString("\n", postfix = "\n") { (jvm, _) -> "$jvm\t" + if (jvm in alone) "isolated" else "shared" },
        )
        budget?.let { File(mapDir, "isolated-pick").writeText("budget\t$it\nstart-seconds\t1.0\npicked-seconds\t0.0\n") }
        return mapDir
    }

    private fun shared() = map("1" to listOf("dev.A", "dev.B"))

    private fun line(counts: Counts, map: File = shared(), host: Doctor.Host = Doctor.Host.GRADLE, wouldRun: Boolean = false) =
        SharedJvmAdvice.line(":test", counts, map, host, wouldRun)

    private val most = Counts(shared = 136, ran = 150, discovered = 150)

    @Test
    fun `on Gradle the line names the budget, on Maven the setting that works there`() {
        val why = "[yoriwake] :test: 136 of the 150 tests that ran were not seen to use the code you changed. They share a Java " +
            "process (a test JVM) with it, so it may still affect them. You may be able to skip more of them: add "
        val explained = " Why, and what it costs: https://github.com/zeuspizza/yoriwake/blob/main/docs/reference.md" +
            "#recording-each-test-class-in-its-own-jvm"

        assertEquals(
            why + "-Pyoriwake.isolatedCaptureBudget=2x to the test run that records, the one without -Pyoriwake.select. " +
                "That run then takes longer." + explained,
            line(most),
        )
        assertEquals(
            why + "-Dyoriwake.isolatedCapture to the test run that records, the one without -Dyoriwake.select. " +
                "That run then takes several times longer." + explained,
            line(most, host = Doctor.Host.MAVEN),
        )
    }

    @Test
    fun `an explanation says that the tests would run`() {
        val said = assertNotNull(line(most, wouldRun = true))

        assertTrue("136 of the 150 tests that would run were not seen to use the code you changed." in said, said)
    }

    @Test
    fun `more than half of what ran, a quarter of the suite and fifty tests`() {
        assertNull(line(Counts(75, 150, 150)))
        assertNotNull(line(Counts(76, 150, 150)))
        assertNull(line(Counts(249, 260, 1000)))
        assertNotNull(line(Counts(250, 260, 1000)))
        assertNull(line(Counts(49, 60, 60)))
        assertNotNull(line(Counts(50, 60, 60)))
    }

    @Test
    fun `a map recorded with a class alone has the setting on`() {
        assertNull(line(most, map("1" to listOf("dev.A"), "2" to listOf("dev.B"), alone = setOf("1", "2"))))
        assertNull(line(most, map("1" to listOf("dev.A", "dev.B"), "2" to listOf("dev.C"), alone = setOf("2"))))
    }

    @Test
    fun `a budget that picked no class is on, and one of 1x is off`() {
        assertNull(line(most, map("1" to listOf("dev.A", "dev.B"), budget = "2.0")))
        assertNotNull(line(most, map("1" to listOf("dev.A", "dev.B"), budget = "1.0")))
    }

    @Test
    fun `test JVMs that each ran one class have nothing to separate`() {
        assertNull(line(most, map("1" to listOf("dev.A", "dev.A"), "2" to listOf("dev.B"))))
        assertNull(line(most, map("1" to listOf("dev.A", "dev.A\$Nested"))))
        File(shared(), "positions.tsv").delete()
        assertNull(line(most, mapDir))
    }

    @Test
    fun `a map that cannot be read says nothing and throws nothing`() {
        val positions = File(shared(), "positions.tsv")
        assumeTrue(positions.setReadable(false) && !positions.canRead(), "this user reads every file")

        assertNull(line(most, mapDir))
        assertNull(SharedJvmAdvice.line(":test", null, shared(), Doctor.Host.GRADLE))
    }

    @Test
    fun `a test whose JVM could not be watched did not meet the change`() {
        assertFalse(SharedJvmAdvice.metTheChange("shares-jvm-unobserved"))
        assertFalse(SharedJvmAdvice.metTheChange("shares-jvm-unobserved,shares-jvm-unpositioned"))
        assertTrue(SharedJvmAdvice.metTheChange("shares-jvm-changed-class,shares-jvm-unobserved"))
        val unwatched = setOf(Rule.SHARES_JVM_UNOBSERVED, Rule.SHARES_JVM_UNPOSITIONED)
        for (rule in Rule.values()) {
            assertEquals(rule.name.startsWith("SHARES_JVM_") && rule !in unwatched, SharedJvmAdvice.metTheChange(rule.token()), rule.name)
        }
    }
}
