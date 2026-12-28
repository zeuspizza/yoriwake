package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A test task ordered before or after a task of another module, or that needs one, by its path: the module it
 * names reaches the tests only by what they read of it.
 */
class TaskOrderFunctionalTest : FunctionalTestSupport() {

    private val alpha = "app/src/main/java/dev/sample/Alpha.java"
    private val other = "other/src/main/java/dev/other/Other.java"

    /** What Gradle 9 does with a path into another project, on every version: it names no task once the graph is ready. */
    private val askedEarly = """
        val ready = BooleanArray(1)
        gradle.taskGraph.whenReady { ready[0] = true }
        fun early(path: String) = Callable { check(!ready[0]) { "asked too late" }; path }
    """.trimIndent()

    /** `app`, whose script ends with [lines], `other`, which it never reads, and `tools`, whose tasks read nothing. */
    private fun sample(dir: File, lines: String) {
        build(
            dir, "settings.gradle.kts" to "rootProject.name = \"sample\"\ninclude(\"app\", \"other\", \"tools\")\n", "build.gradle.kts" to "",
            "app/build.gradle.kts" to "import java.util.concurrent.Callable\n$minimalBuild\n$askedEarly\n$lines\n",
            alpha to oneClass.second,
            "app/${oneTest.first}" to oneTest.second,
            "other/build.gradle.kts" to "$minimalBuild\nval note by tasks.registering { doLast { } }\ntasks.test { dependsOn(note) }\n",
            other to "package dev.other;\npublic class Other { public int one() { return 1; } }\n",
            "other/src/test/java/dev/other/OtherTest.java" to
                "package dev.other;\nclass OtherTest { @org.junit.jupiter.api.Test void passes() { new Other().one(); } }\n",
            "tools/build.gradle.kts" to """
                tasks.register("stop") { doLast { } }
                tasks.register("start") {
                    val made = layout.buildDirectory.file("started.txt").get().asFile
                    outputs.file(made)
                    doLast { made.writeText("started") }
                }
            """.trimIndent(),
        )
        committed(dir)
        assertContains(runner(dir, "test").build().output, "BUILD SUCCESSFUL")
        File(dir, other).writeText("package dev.other;\npublic class Other { public int one() { int two = 2; return two - 1; } }\n")
    }

    private fun select(dir: File): Pair<Set<String>, String> {
        listOf("app", "other").forEach { File(dir, "$it/build/test-results").deleteRecursively() }
        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output
        return listOf("app", "other").flatMapTo(mutableSetOf()) { ranTests(File(dir, it)) } to output
    }

    @Test
    fun `an unrelated module's edit runs no test of a task that runs after that module's tests or is finalized elsewhere`(@TempDir root: File) {
        val orders = listOf(
            "mustRunAfter(\":other:test\")", "shouldRunAfter(\":other:test\")", "finalizedBy(\":tools:stop\")", "mustRunAfter(\":other:note\")",
            "mustRunAfter(early(\":other:test\"))", "finalizedBy(early(\":tools:stop\"))",
        )
        val ranToo = orders.filterIndexed { i, order ->
            val dir = File(root, "order$i").apply { mkdirs() }
            sample(dir, "tasks.test { $order }")
            val (ran, output) = select(dir)
            assertContains(ran, "dev.other.OtherTest", output)
            ran.size > 1
        }

        assertEquals(emptyList(), ranToo)
    }

    @Test
    fun `a query leaves out the tests of a task that needs another module's by its path, as the run does`(@TempDir dir: File) {
        sample(dir, "tasks.test { dependsOn(\":tools:start\", early(\":tools:stop\")) }")

        val out = File(dir.parentFile, "query-${dir.name}")
        runner(dir, ":app:yoriwakeQuery", "--output-dir=${out.absolutePath}", "-Pyoriwake.base=HEAD").build()
        val answer = File(out, out.list()!!.single { it.startsWith("app-test-") && it.endsWith(".json") }).readText()
        assertContains(answer, "\"fullRun\": false")
        assertEquals(emptySet(), listedClasses(answer), answer)

        val (ran, output) = select(dir)
        assertEquals(setOf("dev.other.OtherTest"), ran, output)
    }
}
