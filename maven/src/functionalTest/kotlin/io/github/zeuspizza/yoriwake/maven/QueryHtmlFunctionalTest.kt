package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `yoriwake:query -Dyoriwake.query.html`: a page per module, with a section per test execution. */
class QueryHtmlFunctionalTest {

    private val maven = FunctionalMaven.MATRIX[1]

    private fun git(project: File, vararg arguments: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false") + arguments)
            .directory(project).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "git ${arguments.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    private fun recorded(dir: File): File = FunctionalMaven.copy(FunctionalMaven.demo, dir).also { project ->
        File(project, ".gitignore").writeText("target/\n")
        git(project, "init", "-q")
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "demo")
        FunctionalMaven.run(maven, project, "verify").succeeded()
    }

    private fun query(project: File, vararg options: String) =
        FunctionalMaven.run(maven, project, "package", "-Dmaven.test.skip.exec=true", "yoriwake:query", *options).succeeded().output

    private fun page(project: File, module: String) = File(project, "$module/target/reports/yoriwake/query/index.html")

    @Test
    fun `each module's page tells its narrowed run, and the answer beside the map names the map's commit`(@TempDir dir: File) {
        val project = recorded(dir)
        val greeter = File(project, "lib/src/main/java/dev/demo/lib/Greeter.java")
        greeter.writeText(greeter.readText().replaceFirst("{", "{\n    static int added() { return 1; }\n"))
        query(project)
        assertFalse(page(project, "lib").exists(), "a page nobody asked for")

        val output = query(project, "-Dyoriwake.query.html")

        val html = page(project, "lib").readText()
        val head = git(project, "rev-parse", "HEAD")
        assertContains(output, "[yoriwake] dev.demo:lib: the answers as a page: file:")
        assertContains(html, Regex("""Narrowed: \d+ of \d+ known tests"""))
        assertContains(html, "<code>dev.demo.lib.Greeter</code><br><small>lib/src/main/java/dev/demo/lib/Greeter.java</small></td><td><code>reached</code>")
        assertContains(html, "GreeterTest")
        assertFalse("CounterTest" in html, html)
        assertContains(html, "<dt>Map recorded at</dt><dd><code>$head</code>")
        assertTrue(page(project, "app").isFile)
        val map = File(project, ".yoriwake/yoriwake").listFiles().orEmpty().single { it.name.startsWith("dev.demo-lib-") }
        assertContains(File(map, "query.json").readText(), "\"mapCommit\": \"$head\"")
    }

    /** `query.json` leaves that commit out, as no `mvn verify` moves the map past it. */
    @Test
    fun `a declined execution's page still names the commit of the map it left`(@TempDir dir: File) {
        val project = recorded(dir)
        val head = git(project, "rev-parse", "HEAD")

        query(project, "-Dyoriwake.query.html", "-DforkCount=0")

        val html = page(project, "lib").readText()
        assertContains(html, "Declined: every test runs")
        assertContains(html, "<dt>Map recorded at</dt><dd><code>$head</code>")
    }

    @Test
    fun `a page in a directory of the caller's is named for its module, and a full run lists no test`(@TempDir dir: File) {
        val project = recorded(dir)
        File(project, "lib/pom.xml").apply { writeText(readText().replace("</project>", "<!-- edited -->\n</project>")) }
        val out = File(dir, "query-out")

        query(project, "-Dyoriwake.query.html", "-Dyoriwake.query.outputDir=${out.absolutePath}")

        val html = out.listFiles().orEmpty().single { it.name.startsWith("project-dev.demo-lib") && it.name.endsWith(".html") }.readText()
        assertContains(html, "Full run: every test runs")
        assertContains(html, "lib/pom.xml")
        assertContains(html, "<dt>Map recorded at</dt><dd><code>${git(project, "rev-parse", "HEAD")}</code>")
        assertFalse("Selected tests" in html, html)
        assertEquals(false, page(project, "lib").exists())
    }
}
