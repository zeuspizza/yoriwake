package io.github.zeuspizza.yoriwake.gradle.report

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import kotlin.test.assertEquals

class TestNamesTest {

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        textBlock = """
        [engine:junit-jupiter]/[class:a.FooTest]/[method:one()] | a.FooTest | one() | a.FooTest.one()
        [engine:junit-jupiter]/[class:a.FooTest]/[nested-class:Inner]/[method:one()] | a.FooTest${'$'}Inner | one() | a.FooTest${'$'}Inner.one()
        [engine:junit-jupiter]/[class:a.FooTest]/[fq-nested-class:a.Base${'$'}Inner]/[method:one()] | a.FooTest${'$'}Inner | one() | a.FooTest${'$'}Inner.one()
        [engine:junit-jupiter]/[class:a.FooTest]/[test-template:trim(int)]/[test-template-invocation:#4] | a.FooTest | trim(int) | a.FooTest.trim(int) [#4]
        [engine:junit-jupiter]/[class:a.FooTest]/[test-factory:made()]/[dynamic-container:#1]/[dynamic-test:#2] | a.FooTest | made() | a.FooTest.made() [#1, #2]
        [engine:junit-jupiter]/[class-template:a.FooTest]/[class-template-invocation:#2]/[method:one()] | a.FooTest | one() | a.FooTest.one() [#2]
        [engine:junit-vintage]/[runner:a.FooTest]/[test:one(a.FooTest)] | a.FooTest | one | a.FooTest.one
        [engine:junit-vintage]/[runner:a.FooTest]/[test:%5BUtf8%5D]/[test:one%5BUtf8%5D(a.FooTest)] | a.FooTest | one | a.FooTest.one[Utf8]
        [engine:junit-vintage]/[runner:a.AllTests]/[test:a.FooTest]/[test:one(a.FooTest)] | a.FooTest | one | a.FooTest.one
        [engine:junit4]/[class:a.FooTest]/[method:one] | a.FooTest | one | a.FooTest.one
        [engine:junit4]/[class:a.FooTest]/[method:one[0]] | a.FooTest | one | a.FooTest.one[0]
        [engine:junit-jupiter]/[class:a.FooTest]/[method:b.Base#one()] | a.FooTest | one() | a.FooTest.one()
        [engine:testng]/[class:a.FooTest]/[method:one(int)]/[invoc:3] | a.FooTest | one(int) | a.FooTest.one(int) [3]
        [engine:spock]/[spec:a.FooSpec]/[feature:${'$'}spock_feature_0_0]/[iteration:1] | a.FooSpec | ${'$'}spock_feature_0_0 | a.FooSpec.${'$'}spock_feature_0_0 [1]
        [engine:kotest]/[spec:a.FooSpec]/[test:outer]/[test:inner] | a.FooSpec | outer > inner | a.FooSpec.outer > inner
        [engine:cucumber]/[feature:x.feature]/[scenario:3] | | x.feature > 3 | x.feature > 3
        [engine:junit-platform-suite]/[suite:a.All]/[engine:junit-jupiter]/[class:a.FooTest]/[method:one()] | a.FooTest | one() | a.FooTest.one()
        not an id | | not an id | not an id""",
    )
    fun `a test is named by its class and method, whatever engine ran it`(id: String, type: String?, method: String, label: String) {
        assertEquals(TestNames.Method(type, method), TestNames.of(id))
        assertEquals(label, TestNames.labelOf(id))
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        textBlock = """
        [engine:junit-jupiter]/[class:a.FooTest] | a.FooTest
        [engine:junit-jupiter]/[class:a.FooTest]/[nested-class:B] | a.FooTest${'$'}B
        [engine:junit-jupiter]/[class-template:a.FooTest]/[class-template-invocation:#1] | a.FooTest [#1]
        [engine:junit-vintage]/[runner:a.FooTest] | a.FooTest
        [engine:testng]/[class:a.FooTest] | a.FooTest
        [engine:junit-jupiter] | junit-jupiter""",
    )
    fun `a class that failed as a whole is named once`(id: String, label: String) {
        assertEquals(label, TestNames.labelOf(id))
    }

    @Test
    fun `the outermost class is the one a change names`() {
        assertEquals("a.Foo", TestNames.outermost("a.Foo\$Bar\$1"))
        assertEquals("a.\$Foo", TestNames.outermost("a.\$Foo\$Bar"))
        assertEquals("Foo", TestNames.outermost("Foo"))
        assertEquals("a.Foo", TestNames.outermost("a.Foo"))
    }

    @Test
    fun `a class-scoped record names every class it was written for`() {
        assertEquals(
            setOf("a.FooTest", "a.BarTest"),
            TestNames.ownersOf("[yoriwake:class][engine:junit-jupiter]/[class:a.FooTest]|[engine:junit-jupiter]/[class:a.BarTest]"),
        )
        assertEquals(emptySet(), TestNames.ownersOf("[yoriwake:unattributed]"))
    }
}
