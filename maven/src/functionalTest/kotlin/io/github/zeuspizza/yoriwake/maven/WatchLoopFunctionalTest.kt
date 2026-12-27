package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

/**
 * Maven has no continuous build: the loop there is a file watcher that starts a new `mvn test` for
 * every save, uncommitted. Each one selects by every edit since the recording.
 */
class WatchLoopFunctionalTest : SelectionFunctionalFixture() {

    private val greeter = "dev.demo.lib.GreeterTest"
    private val counter = "dev.demo.lib.CounterTest"

    /** The test classes the save's own `mvn test` ran in `lib`. */
    private fun save(project: File, edit: () -> Unit): Set<String> {
        val lib = File(project, "lib")
        File(lib, "target/surefire-reports").deleteRecursively()
        edit()
        FunctionalMaven.run(maven, project, "test", "-pl", "lib", "-Dyoriwake.select", "-Dyoriwake.base=HEAD").succeeded()
        return FunctionalMaven.printedByTests(lib).keys
    }

    @Test
    fun `each save runs what the edits since the recording reach`(@TempDir dir: File) {
        val project = committed(dir)
        val greeting = File(project, "lib/src/main/java/dev/demo/lib/Greeter.java")
        val counting = File(project, "lib/src/main/java/dev/demo/lib/Counter.java")

        assertEquals(setOf(greeter, counter), save(project) {}, "the first run records")
        assertEquals(setOf(greeter), save(project) { greeting.edit { it.replace("\"Hello, \" + name", "\"Hello, \".concat(name)") } })
        assertEquals(setOf(greeter, counter), save(project) { counting.edit { it.replace("n * 2", "n + n") } })
        // Back as it was recorded: only the first edit is left.
        assertEquals(setOf(greeter), save(project) { counting.edit { it.replace("n + n", "n * 2") } })
        // A resource runs everything, and so does taking it back; nothing of either is left after that.
        val added = File(project, "lib/src/test/resources/added.txt")
        assertEquals(setOf(greeter, counter), save(project) { added.apply { parentFile.mkdirs() }.writeText("added\n") })
        assertEquals(setOf(greeter, counter), save(project) { added.parentFile.deleteRecursively() })
        assertEquals(setOf(greeter), save(project) { greeting.edit { it.replace(".concat(name)", ".concat(\"\" + name)") } })
    }
}
