package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.JUnitXmlFailures
import io.github.zeuspizza.yoriwake.gradle.wiring.ReportDeselectedWiring
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DeselectedXmlTest {

    @TempDir
    lateinit var dir: File

    private val reports get() = File(dir, "xml")
    private val created get() = File(dir, "created.txt")

    private val gradles = """
        <?xml version="1.0" encoding="UTF-8"?>
        <testsuite name="dev.ATest" tests="2" skipped="0" failures="1" errors="0" timestamp="2027-01-01T00:00:00.000Z" hostname="é &amp; co" time="0.1">
          <properties/>
          <testcase name="a &lt;b> c()" classname="dev.ATest" time="0.0"/>
          <testcase name='fails()' classname="dev.ATest" time="0.1">
            <failure message="x" type="E">E
        </failure>
            <system-out><![CDATA[inner]]></system-out>
          </testcase>
          <!-- <system-out> -->
          <system-out><![CDATA[out ]]]]><![CDATA[> <testcase name="left()" classname="dev.ATest"/></testsuite>
        ]]></system-out>
          <system-err><![CDATA[]]></system-err>
        </testsuite>

    """.trimIndent()

    private fun id(type: String, method: String) = "[engine:junit-jupiter]/[class:$type]/[method:$method]"

    /** A part as a test JVM leaves it: each row with the fields of its name line. */
    private fun part(vararg rows: Triple<String, String, List<String>?>, jvm: String = "1-1") {
        val text = buildString {
            append("# test\tverdict\treason\n#!rows\t${rows.size}\n")
            rows.forEach { append(Tsv.join(it.first)).append('\t').append(it.second).append('\n') }
            rows.forEach { row -> row.third?.let { append(AgentContract.LEFT_OUT_NAME_LINE_PREFIX).append(Tsv.join(row.first, *it.toTypedArray())).append('\n') } }
        }
        File(dir, "${AgentContract.DECISIONS_FILE}.$jvm-1${AgentContract.DECISIONS_PART_SUFFIX}").writeText(text)
    }

    private fun left(type: String, name: String, display: String = name, classDisplay: String = type.substringAfterLast('.').substringAfterLast('$')) =
        Triple(id(type, name), "excluded\tSKIPPED", listOf(AgentContract.LEFT_OUT_NAMED, type, classDisplay, type, display, name))

    private fun write(since: Long = 0, naming: (DeselectedXml.Names) -> DeselectedXml.Case? = ReportDeselectedWiring::caseOf) =
        DeselectedXml.write(DeselectedXml.Run(dir, null, reports, since, naming, created))

    private fun report(name: String, text: String? = null) = File(reports, "TEST-$name.xml").also { file ->
        text?.let { file.parentFile.mkdirs(); file.writeText(it) }
    }

    private fun parsed(file: File) = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement

    @Test
    fun `adding to a report changes its two counts and nothing else`() {
        val file = report("dev.ATest", gradles)
        part(left("dev.ATest", "left()"), left("dev.ATest", "b()", "b \"<&>\" é\tx"))

        val outcome = checkNotNull(write())

        assertEquals(2, outcome.written)
        val added = file.readText()
        val cases = Regex("""  <testcase name="(left\(\)|b [^"]*)" classname="dev.ATest" time="0.0">\n    <skipped message="not selected: SKIPPED">[^<]*</skipped>\n  </testcase>\n""")
        assertEquals(listOf("left()", "b &quot;&lt;&amp;&gt;&quot; é&#9;x"), cases.findAll(added).map { it.groupValues[1] }.toList())
        assertEquals(gradles.replace("tests=\"2\" skipped=\"0\"", "tests=\"4\" skipped=\"2\""), cases.replace(added, ""))
        assertEquals(4, parsed(file).getElementsByTagName("testcase").length)
        assertFalse(created.exists(), "only whole files of ours are listed")
        assertEquals(listOf("TEST-dev.ATest.xml"), reports.list()?.toList())
    }

    @Test
    fun `a report without output of its own, and one that is a single tag`() {
        val surefire = report("dev.ATest", "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<testsuite name=\"dev.ATest\" time=\"0\" tests=\"1\" errors=\"0\" skipped=\"0\">\n" +
            "  <testcase name=\"ran\" classname=\"dev.ATest\">\n    <system-out/>\n  </testcase>\n</testsuite>")
        val empty = report("dev.BTest", "<testsuite name=\"dev.BTest\" tests=\"0\" skipped=\"0\" />")
        part(left("dev.ATest", "left()"), left("dev.BTest", "left()"))

        assertEquals(2, checkNotNull(write()).written)

        assertEquals("2", parsed(surefire).getAttribute("tests"))
        assertEquals("1", parsed(empty).getAttribute("skipped"))
        assertEquals(1, parsed(empty).getElementsByTagName("testcase").length)
    }

    @Test
    fun `a class that ran nothing gets a report of its own, which no reader of ours takes for a run`() {
        part(left("dev.C\$DTest", "one()"), left("dev.C\$DTest", "two()"), left("dev.ShownTest", "x()", classDisplay = "A shown class"))

        assertEquals(3, checkNotNull(write()).written)

        val suite = parsed(report("dev.C\$DTest"))
        assertEquals(listOf("dev.C\$DTest", "2", "2"), listOf("name", "tests", "skipped").map(suite::getAttribute))
        assertEquals("A shown class", parsed(report("dev.ShownTest")).getAttribute("name"))
        assertNull(JUnitXmlFailures.anyRan(reports, 0))
        assertEquals(2, created.readLines().size)

        // One the build wrote since is no longer ours to remove.
        report("dev.ShownTest", gradles)
        DeselectedXml.clear(created)
        assertEquals(listOf("TEST-dev.ShownTest.xml"), reports.list()?.toList())
        assertFalse(created.exists())
    }

    @Test
    fun `a test that ran, in another test JVM or under the same name, is not added`() {
        report("dev.ATest", gradles)
        val retried = left("dev.ATest", "again()")
        part(retried, left("dev.ATest", "fails()"), left("dev.ATest", "x()"))
        part(Triple(retried.first, "included\tNOT_KNOWN_TO_PASS", null), Triple(id("dev.ATest", "more()"), "included\tNOT_IN_MAP", null), jvm = "2-1")

        val outcome = checkNotNull(write())

        assertEquals(listOf(1, 1), listOf(outcome.written, outcome.present))
        assertTrue(outcome.partial)
        assertContains(outcome.lines(":test").last(), "the decision record is incomplete")
    }

    @Test
    fun `what cannot be named is counted`() {
        fun row(method: String, reason: String, vararg fields: String) = Triple(id("dev.ATest", method), "excluded\t$reason", fields.toList().ifEmpty { null })
        part(
            left("dev.ATest", "left()"),
            row("template()", "SKIPPED", AgentContract.LEFT_OUT_TEMPLATE),
            row("nowhere()", "SKIPPED", AgentContract.LEFT_OUT_UNNAMED),
            row("untold()", "SKIPPED"),
            row("loosened()", "LOOSENED", AgentContract.LEFT_OUT_NAMED, "dev.ATest", "ATest", "dev.ATest", "l()", "l()"),
            row("filtered()", "SKIPPED", AgentContract.LEFT_OUT_NOT_REPORTED),
            left("dev.ATest", "left()").copy(first = "[engine:other]/[class:dev.ATest]/[method:left()]"),
        )

        assertEquals(
            listOf(
                "[yoriwake] :test: added 1 left-out test to the JUnit XML report as skipped; not added: 1 named only as it runs, such as a " +
                    "parameterized test, 3 whose name in the report is not known, 1 left out by optimistic mode alone",
            ),
            checkNotNull(write()).lines(":test"),
        )
    }

    @Test
    fun `a run that left nothing out writes nothing and says nothing`() {
        assertNull(write(), "no test JVM left a record")
        part(Triple(id("dev.ATest", "a()"), "included\tREACHES_CHANGE", null))
        assertEquals(emptyList(), checkNotNull(write()).lines(":test"))
        assertFalse(reports.exists())
    }

    @Test
    fun `an earlier run's report is replaced, and one that cannot be read is left alone`() {
        val stale = report("dev.ATest", gradles)
        assertTrue(stale.setLastModified(1_000_000))
        val broken = report("dev.BTest", "<testsuite name=\"dev.BTest\" tests=\"1\"><testcase")
        val now = broken.lastModified()
        part(left("dev.ATest", "fails()"), left("dev.BTest", "b()"))

        assertEquals(2, checkNotNull(write(since = now)).written)

        assertEquals("1", parsed(stale).getAttribute("tests"))
        assertEquals("<testsuite name=\"dev.BTest\" tests=\"1\"><testcase", broken.readText())
        assertTrue(report("dev.BTest-1").isFile)
    }

    @Test
    fun `a class name no file can be named after is cut`() {
        val long = "dev." + "VeryLongName".repeat(20) + "Test"
        part(left(long, "a()"), left(long + "B", "b()"))

        assertEquals(2, checkNotNull(write()).written)

        val files = reports.listFiles().orEmpty()
        assertEquals(setOf(long, long + "B"), files.map { parsed(it).getAttribute("name") }.toSet())
        assertTrue(files.all { it.name.length < 255 }, files.joinToString())
    }

    @Test
    fun `five thousand tests in a report with a large output take seconds at most`() {
        report("dev.ATest", gradles.replace("inner", "x".repeat(20_000_000)))
        part(*Array(5_000) { left("dev.ATest", "test$it()") })

        val from = System.nanoTime()
        assertEquals(5_000, checkNotNull(write()).written)

        assertTrue(System.nanoTime() - from < 20_000_000_000, "${(System.nanoTime() - from) / 1_000_000} ms")
    }
}
