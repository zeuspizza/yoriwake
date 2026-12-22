package io.github.zeuspizza.yoriwake.gradle

import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

/**
 * What executes the test task again over a change set whose names did not move. Each build's own
 * results are left in place: deleting them would run the task again by itself.
 */
class TestTaskKeyFunctionalTest : FunctionalTestSupport() {

    private val both = setOf("dev.sample.AlphaTest", "dev.sample.BetaTest")

    /** `config/app.json`, which no class names, so that a change to it forces a full run. */
    private val config = "config/app.json" to "{\"rows\": 1}\n"

    /** [name]'s entries from the Gradle property [property], which is no changed file. */
    private fun listFrom(property: String, name: String) =
        "\nval ${property}Entries = providers.gradleProperty(\"$property\").orNull?.split(\",\").orEmpty()\n" +
            "yoriwake { ${property}Entries.forEach { $name } }\n"

    /** Records a single-project build's map. */
    private fun recorded(dir: File, buildScript: String, vararg sources: Pair<String, String>) {
        build(dir, "build.gradle.kts" to buildScript, config, oneClass, oneTest, secondClass, secondTest, classOrderByName, *sources)
        committed(dir)
        runner(dir, "test").build()
    }

    private fun select(dir: File, vararg args: String) =
        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", *args).build()

    @Test
    fun `a notReadByTests entry removed again runs the tests it had left out`(@TempDir dir: File) {
        recorded(dir, minimalBuild + listFrom("unread", "notReadByTests.add(it)"))
        File(dir, config.first).writeText("{\"rows\": 2}\n")
        val narrowed = select(dir, "-Punread=config/*")
        assertEquals(emptySet(), ranTests(dir), narrowed.output)

        val full = select(dir)

        assertEquals(TaskOutcome.SUCCESS, full.task(":test")?.outcome, full.output)
        assertEquals(both, ranTests(dir), full.output)
    }

    @Test
    fun `a new dependsOn entry runs the task in full over a change whose content already counted`(@TempDir dir: File) {
        // Beside an entry that stays: a first one also gives the task another action, which runs it again by itself.
        recorded(dir, minimalBuild + "\nyoriwake { pathIgnore.add(\"config/**\"); dependsOn(\"test\", \"/src/**/*.sql\") }\n" + listFrom("needs", "dependsOn(\"test\", it)"))
        File(dir, config.first).writeText("{\"rows\": 2}\n")
        val narrowed = select(dir)
        assertEquals(emptySet(), ranTests(dir), narrowed.output)

        val full = select(dir, "-Pneeds=/config/**")

        assertEquals(TaskOutcome.SUCCESS, full.task(":test")?.outcome, full.output)
        assertEquals(both, ranTests(dir), full.output)
    }
}
