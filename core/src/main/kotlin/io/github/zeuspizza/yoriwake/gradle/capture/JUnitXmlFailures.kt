package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.gradle.report.DeselectedXml
import java.io.File
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamReader

/**
 * The failures the host's own JUnit XML report holds (Gradle's, or Surefire's or Failsafe's),
 * which the build's JVM writes from the events it was sent: a test JVM stopped before it wrote its
 * records cannot lose them. Read by class only, the top-level class of each test, since the
 * report's names are not the agent's test ids.
 */
internal object JUnitXmlFailures {

    /**
     * The top-level class of every test reported failed or in error under [dir]. Empty when there
     * is no report. A report that cannot be read is passed to [unreadable] and adds nothing, which
     * leaves the agent's own records as the account of it.
     *
     * A report last written before [since] is an earlier run's, which Surefire leaves in place for a
     * class this run did not run, and is not read.
     *
     * Streamed, not parsed whole: a report inlines everything its tests printed, and this runs in
     * the build's own JVM.
     */
    fun classes(dir: File?, since: Long = 0, unreadable: (File, Throwable) -> Unit = { _, _ -> }): Set<String> =
        failed(dir, since, unreadable).keys

    /** As [classes], each with how many tests of different names failed in it and passed in no other round. */
    fun counts(dir: File?, since: Long): Map<String, Int> = failed(dir, since) { _, _ -> }.mapValues { (_, tests) -> tests.count { !it.value } }

    /** The failed tests by their top-level class, each with whether one of its name also passed. */
    private fun failed(dir: File?, since: Long, unreadable: (File, Throwable) -> Unit): Map<String, Map<Test, Boolean>> {
        val ended = reports(dir, since).flatMap { report ->
            runCatching { testsIn(report) }.onFailure { unreadable(report, it) }.getOrDefault(emptyList())
        }
        val passed = ended.filter { it.second == PASSED }.mapTo(HashSet()) { it.first }
        return ended.filter { it.second == FAILED }.groupBy({ it.first.type.substringBefore('$') }, { it.first })
            .mapValues { (_, tests) -> tests.associateWith { it in passed } }
    }

    /** A test as a report names it, by a display name where it has one. */
    data class Test(val type: String, val name: String)

    private const val PASSED = "passed"
    private const val FAILED = "failed"
    private const val SKIPPED = "skipped"

    /** Whether a report under [dir] written [since] holds a test that was not skipped; null without a report, or with one that cannot be read. */
    fun anyRan(dir: File?, since: Long): Boolean? {
        val reports = reports(dir, since).ifEmpty { return null }
        return runCatching { reports.any { report -> testsIn(report).any { it.second != SKIPPED } } }.getOrNull()
    }

    /** The tests the reports under [dir] written [since] list as skipped and no other round ran; null without a report, or with one that cannot be read. */
    fun skipped(dir: File?, since: Long): Set<Test>? {
        val reports = reports(dir, since).ifEmpty { return null }
        val ended = runCatching { reports.flatMap(::testsIn) }.getOrElse { return null }.groupBy({ it.first }, { it.second })
        return ended.filterValues { rounds -> rounds.all { it == SKIPPED } }.keys
    }

    /** Whether a test class's report under [dir] was written [since], and each such can be read. */
    fun complete(dir: File?, since: Long): Boolean {
        // Failsafe writes its summary beside them, whether or not it writes them.
        val reports = reports(dir, since).filter { it.name.startsWith("TEST-") }.ifEmpty { return false }
        return runCatching { reports.forEach(::testsIn) }.isSuccess
    }

    // One yoriwake wrote, for a class that ran nothing, is no account of a run.
    private fun reports(dir: File?, since: Long): List<File> =
        dir?.listFiles { file -> file.isFile && file.name.endsWith(".xml") && file.lastModified() >= since && !DeselectedXml.isOurs(file) }.orEmpty().sortedBy(File::getName)

    /** Each test of [report] that names its class, and how it ended. */
    private fun testsIn(report: File): List<Pair<Test, String>> {
        val tests = mutableListOf<Pair<Test, String>>()
        read(report) { reader ->
            when (reader.localName) {
                "testcase" -> tests += Test(reader.getAttributeValue(null, "classname").orEmpty(), reader.getAttributeValue(null, "name").orEmpty()) to PASSED
                "failure", "error" -> tests.end(FAILED)
                "skipped" -> tests.end(SKIPPED)
            }
        }
        return tests.filter { it.first.type.substringBefore('$').isNotEmpty() }
    }

    private fun MutableList<Pair<Test, String>>.end(how: String) {
        if (isNotEmpty()) this[lastIndex] = last().copy(second = how)
    }

    /** Hands [element] the reader at each start of an element. */
    private fun read(report: File, element: (XMLStreamReader) -> Unit) {
        val factory = XMLInputFactory.newInstance().apply {
            // The host's own output, but read without a DTD or entities all the same.
            setProperty(XMLInputFactory.SUPPORT_DTD, false)
            setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
        }
        report.inputStream().buffered().use { input ->
            val reader = factory.createXMLStreamReader(input)
            try {
                while (reader.hasNext()) {
                    if (reader.next() == XMLStreamConstants.START_ELEMENT) element(reader)
                }
            } finally {
                reader.close()
            }
        }
    }
}
