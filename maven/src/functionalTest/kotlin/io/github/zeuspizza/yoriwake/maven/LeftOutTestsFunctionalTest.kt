package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The line after a run whose tests were named with `-Dtest`: that others ran the changed classes too. */
class LeftOutTestsFunctionalTest : SelectionFunctionalFixture() {

    private val line = "[yoriwake] lib surefire:test (default-test): beside the tests that ran here, at least 1 recorded test ran classes that " +
        "changed since the map was recorded, in RouterTest. To let yoriwake choose the tests for the change: mvn verify -Dyoriwake.select."

    /** The map's files but those every run writes of itself: its decisions, its start, what its execution is, what it hands its test JVM. */
    private fun map(project: File) = File(project, ".yoriwake/yoriwake").listFiles()!!.single { "lib" in it.name && "surefire" in it.name }
        .listFiles()!!.filter { it.isFile && !it.name.startsWith("decisions.tsv") && !it.name.startsWith("run-") && it.name !in setOf("capture-head.pending", "task-facts") }.associate { it.name to it.readBytes().toList() }

    @Test
    fun `a run of one test names the other that ran the changed class, and a failure or the setting leaves it out`(@TempDir dir: File) {
        val project = committed(dir)
        File(project, "lib/src/test/java/dev/demo/lib/RouterTest.java").writeText(
            "package dev.demo.lib;\nclass RouterTest {\n    @org.junit.jupiter.api.Test void routes() { new Greeter().greet(\"a\"); }\n}\n",
        )
        git(project, "add", ".")
        git(project, "commit", "-q", "-m", "a second test")
        FunctionalMaven.run(maven, project, "verify").succeeded()
        fun named(vararg more: String) = FunctionalMaven.run(maven, project, "-pl", "lib", "test", "-Dtest=GreeterTest", *more)
        assertFalse("beside the tests" in named().succeeded().output, "nothing changed")

        editGreeter(project)
        val before = map(project)
        assertContains(named().succeeded().output, line)
        assertEquals(before, map(project))
        assertFalse("beside the tests" in named("-Dyoriwake.namedTestsHint=false").succeeded().output)
        assertEquals(before, map(project))
        assertFalse("beside the tests" in FunctionalMaven.run(maven, project, "-pl", "lib", "test", "-Dtest=GreeterTest,RouterTest").succeeded().output)

        // The module's own setting, which the command line overrides.
        intoPom(
            project, "lib",
            "<build><plugins><plugin><groupId>io.github.zeuspizza</groupId><artifactId>yoriwake-maven-plugin</artifactId>" +
                "<configuration><namedTestsHint>false</namedTestsHint></configuration></plugin></plugins></build>",
        )
        assertFalse("beside the tests" in named().succeeded().output)
        assertContains(named("-Dyoriwake.namedTestsHint").succeeded().output, line)

        File(project, "lib/src/main/java/dev/demo/lib/Greeter.java").edit { it.replace("\"Hello,\"", "\"Bye,\"") }
        val failed = named()
        assertTrue(failed.exitCode != 0, failed.output)
        assertFalse("beside the tests" in failed.output, failed.output)
    }
}
