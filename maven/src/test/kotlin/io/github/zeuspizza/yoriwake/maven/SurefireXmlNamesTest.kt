package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.report.DeselectedXml
import org.codehaus.plexus.util.xml.Xpp3Dom
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The names Surefire's own report gives a test, as read from what each version wrote. */
class SurefireXmlNamesTest {

    private val deep = names("[engine:junit-jupiter]/[class:dev.ATest]/[nested-class:Deep]/[method:deeper()]", "dev.ATest\$Deep", "deep one", "deeper()")

    private fun names(id: String, type: String, title: String, legacy: String) = DeselectedXml.Names(id, type, title, title, "shown", legacy)

    private fun caseOf(test: DeselectedXml.Names, version: String = "3.6.1", suffix: String? = null) =
        assertNotNull(SurefireXmlNames(version, suffix).caseOf(test))

    @ParameterizedTest
    @CsvSource(
        "3.0.0, dev.ATest\$Deep, true", "3.5.3, dev.ATest\$Deep, true", "3.5.4, deep one, false", "3.5.6, deep one, false",
        "3.6.0, dev.ATest\$Deep, true", "3.6.1, dev.ATest\$Deep, true",
    )
    fun `some versions name a class by its title, which can be another class's too`(version: String, className: String, isClass: Boolean) {
        val case = caseOf(deep, version)
        assertEquals(listOf(className, "deeper", "dev.ATest"), listOf(case.className, case.name, case.suite))
        assertEquals(isClass, case.classNameIsClass)
    }

    @Test
    fun `a suffix goes on the suite, the file and the class, but not on a title`() {
        val case = caseOf(deep, suffix = "extra")
        assertEquals(listOf("dev.ATest(extra)", "dev.ATest-extra", "dev.ATest\$Deep(extra)"), listOf(case.suite, case.file, case.className))
        assertEquals("deep one", caseOf(deep, "3.5.6", "extra").className)
    }

    @Test
    fun `only Jupiter's empty parentheses are dropped, and an engine not known has no name`() {
        val types = "takes(TestInfo)"
        assertEquals(types, caseOf(names("[engine:junit-jupiter]/[class:dev.ATest]/[method:$types]", "dev.ATest", "dev.ATest", types)).name)
        assertEquals("calls x()", caseOf(names("[engine:spock]/[spec:dev.ASpec]/[feature:f]", "dev.ASpec", "ASpec", "calls x()")).name)
        assertNull(SurefireXmlNames("3.6.1", null).caseOf(names("[engine:archunit]/[class:dev.ATest]/[field:rule]", "dev.ATest", "ATest", "rule")))
    }

    @Test
    fun `a report that names tests otherwise, or is not there, is none to add to`() {
        fun reporter(value: String) = Xpp3Dom("configuration").apply {
            addChild(Xpp3Dom("statelessTestsetReporter").apply { addChild(Xpp3Dom("usePhrasedTestCaseMethodName").apply { this.value = value }) })
        }
        fun unfit(configuration: Xpp3Dom, known: Boolean = true, written: Boolean = true) = SurefireXmlNames.unfit(configuration, known, written) { it }
        assertNull(unfit(Xpp3Dom("configuration")))
        assertNull(unfit(reporter("false")))
        assertContains(assertNotNull(unfit(reporter("true"))), "display names")
        assertContains(assertNotNull(unfit(reporter("false"), written = false)), "switched off")
        assertContains(assertNotNull(unfit(reporter("false"), known = false)), "cannot be told")
    }
}
