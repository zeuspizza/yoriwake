package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `yoriwakeSavings<Task>`: what real runs left out, and what later ones found in it. */
class SavingsFunctionalTest : FunctionalTestSupport() {

    /** Runs before what touches Alpha, reaches Beta alone, takes long, and fails while a file git ignores says so: nothing selection could see. */
    private val slowTest = "src/test/java/dev/sample/AardvarkTest.java" to """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertFalse;
        class AardvarkTest {
            @Test void sleeps() throws Exception {
                Thread.sleep(300);
                new Beta().thrice(1);
                assertFalse(new java.io.File("build/break").exists());
            }
        }
    """.trimIndent()

    /** Recorded, then a change to Alpha committed and selected for, which leaves AardvarkTest out; [autocrlf] as Git for Windows sets it. */
    private fun selected(dir: File, autocrlf: Boolean = false): String {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, slowTest)
        ignoreBuildOutputs(dir)
        git(dir, "init")
        if (autocrlf) git(dir, "config", "core.autocrlf", "true")
        commit(dir, "base")
        runner(dir, "test").build()
        edit(dir)
        commit(dir, "alpha")
        return runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD~1").build().output
    }

    private fun edit(dir: File) = File(dir, "src/main/java/dev/sample/Alpha.java").run { writeText(readText().replace("n * 2", "n + n")) }

    private fun report(dir: File, vararg args: String): String {
        val output = runner(dir, "yoriwakeSavingsTest", *args).build().output
        assertContains(output, "[yoriwake] :test: ")
        return File(dir, "build/reports/yoriwake/savings/test.md").readText()
    }

    private fun kept(dir: File) = File(dir, ".gradle/yoriwake-runs").walkTopDown().filter(File::isFile).toList()

    private fun section(text: String, title: String) = text.substringAfter("## $title\n", "").substringBefore("\n## ").also { assertTrue(it.isNotEmpty(), "no \"$title\" in $text") }

    @Test
    fun `a failure only the complement run sees is listed first, and the report runs no test and changes no file`(@TempDir dir: File) {
        val output = selected(dir)
        assertTrue(Regex("""\[yoriwake] :test: the test left out would take about \d[\d.]* m?s of test time: an estimate .* The last 30 days: \./gradlew :yoriwakeSavingsTest""").containsMatchIn(output), output)
        val before = report(dir)
        assertContains(section(before, "Failures in tests selection had left out"), "Not known. Of 1 selecting run that left tests out, 0 ")
        assertTrue(Regex("""those tests take about \*\*(3|4|5|6|7|8|9)\d0 ms\*\*""").containsMatchIn(before), before)

        File(dir, "build/break").writeText("")
        runner(dir, "test", "-Pyoriwake.complement").buildAndFail()
        assertEquals(3, kept(dir).size)
        val state = File(dir, ".gradle/yoriwake").walkTopDown().filter(File::isFile).associate { it.path to it.readBytes().toList() }
        assertTrue(File(dir, "build/test-results").deleteRecursively())

        val after = report(dir)

        assertFalse(File(dir, "build/test-results").exists(), "the report ran the tests")
        assertEquals(state, File(dir, ".gradle/yoriwake").walkTopDown().filter(File::isFile).associate { it.path to it.readBytes().toList() })
        assertEquals(3, kept(dir).size)
        val found = section(after, "Failures in tests selection had left out")
        assertContains(found, "1 found.")
        assertContains(found, "| `dev.sample.AardvarkTest.sleeps()` |")
        assertContains(found, "completing that run")
        assertContains(after, "- Not in it: ")
        val json = File(dir, "build/reports/yoriwake/savings/test.json").readText()
        assertContains(json, "\"sameStateBy\": \"complement\"")
    }

    @Test
    fun `a failure at a later commit is one whose cause is not known`(@TempDir dir: File) {
        selected(dir)
        File(dir, "README.md").writeText("more\n")
        commit(dir, "later")
        File(dir, "build/break").writeText("")
        runner(dir, "test", "-Pyoriwake.fullRun").buildAndFail()

        val text = report(dir)

        assertContains(section(text, "Failures in tests selection had left out"), "Not known.")
        assertContains(section(text, "Failures whose cause is not known"), "| `dev.sample.AardvarkTest.sleeps()` |")
    }

    @Test
    fun `a full run at the same commit, in another checkout with an ignored file, checks what was left out, under autocrlf too`(@TempDir root: File) {
        val dir = File(root, "one").apply { mkdirs() }
        selected(dir, autocrlf = true)
        val other = File(root, "other")
        git(root, "clone", "-q", "-c", "core.autocrlf=true", dir.absolutePath, other.absolutePath)
        File(other, ".git/info/exclude").apply { parentFile.mkdirs() }.appendText("local.properties\n")
        File(other, "local.properties").writeText("sdk=here\n")
        runner(other, "test").build()

        val text = report(dir, "--runs=${File(other, ".gradle/yoriwake-runs").invariantSeparatorsPath}")

        assertContains(section(text, "Failures in tests selection had left out"), "None found. Of 1 selecting run that left tests out, 1 had some of them run at the same state, by a run none of whose failures can be missing: 1 of 1.")
        assertContains(text, "1 of them from other checkouts")
    }

    @Test
    fun `without a run it says so, a wrong number of days is refused, and the configuration cache is reused`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest)
        committed(dir)
        assertContains(report(dir), "No run of this task is kept from the last 30 days")
        runner(dir, "test").build()
        val again = runner(dir, "yoriwakeSavingsTest").build().output
        assertContains(again, "Configuration cache entry reused")
        assertContains(File(dir, "build/reports/yoriwake/savings/test.md").readText(), "| Every other run of every test | 1 |")
        assertContains(runner(dir, "yoriwakeSavingsTest", "--days=soon").buildAndFail().output, "--days=soon is not a number of days")
    }
}
