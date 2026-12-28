package io.github.zeuspizza.yoriwake.gradle.tasks

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** The command a query and the line after a run of named tests give, and where it turns configure on demand off. */
class SelectingCommandTest {

    private val on = "-Dorg.gradle.configureondemand=true"
    private val off = "-Dorg.gradle.configureondemand=false"

    @Test
    fun `the command turns configure on demand off only where the build has it on`() {
        assertEquals("./gradlew :test -Pyoriwake.select", SelectingCommand.of(":test", onDemand = false))
        assertEquals("./gradlew :test -Pyoriwake.select -Pyoriwake.base=HEAD", SelectingCommand.of(":test", onDemand = false, base = "HEAD"))
        assertEquals("./gradlew :test -Pyoriwake.select -Pyoriwake.base=HEAD $off", SelectingCommand.of(":test", onDemand = true, base = "HEAD"))
        assertEquals("./gradlew ':my app:test' -Pyoriwake.select", SelectingCommand.of(":my app:test", onDemand = false), "one argument for a shell")
    }

    @Test
    fun `the first of Gradle's places that names it decides`(@TempDir dir: File) {
        fun file(name: String, value: String) = File(dir, name).apply { writeText("org.gradle.configureondemand=$value\n") }
        val yes = file("yes", "true ")
        val no = file("no", "false")
        val other = File(dir, "other").apply { writeText("org.gradle.parallel=true\n") }

        assertEquals(false, SelectingCommand.onDemandBy(listOf(null, null), listOf(null, File(dir, "none"), other)))
        assertEquals(true, SelectingCommand.onDemandBy(listOf(null, ""), listOf(other, yes, null)))
        assertEquals(false, SelectingCommand.onDemandBy(listOf(null, null), listOf(no, yes)), "the user's home wins over the project")
        assertEquals(false, SelectingCommand.onDemandBy(listOf(null, "-Xmx1g $off"), listOf(yes)))
        assertEquals(true, SelectingCommand.onDemandBy(listOf(off, "\"$on\" -Xmx1g"), listOf(no)), "the later option wins")
        assertEquals(false, SelectingCommand.onDemandBy(listOf(null, "-Dmy$on"), emptyList()))
    }

    @Test
    fun `the server passes the option the commands name`() {
        val source = File("../mcp/src/main/java/io/github/zeuspizza/yoriwake/mcp/BuildQuery.java").readText()

        assertContains(source, "WHOLE_BUILD = \"${SelectingCommand.WHOLE_BUILD}\"")
    }
}
