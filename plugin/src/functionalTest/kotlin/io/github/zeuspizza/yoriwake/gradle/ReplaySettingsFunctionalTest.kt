package io.github.zeuspizza.yoriwake.gradle

import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * What a replay measures per setting, and the doctor's recommendations from it. The walk itself is
 * [ReplayFunctionalTest]'s; apart, so a CI run can place the two in different shards.
 */
class ReplaySettingsFunctionalTest : ReplayFunctionalTestSupport() {

    /**
     * A context built once: B1 builds it from AppConfig, B2 reads what it built. A change to AppConfig
     * reaches B1 by coverage and B2 only through the window a shared JVM opens, which optimistic mode
     * leaves out.
     */
    private val contextSources = arrayOf(
        "src/main/java/dev/sample/Other.java" to "package dev.sample;\npublic class Other { public int one() { return 1; } }\n",
        "src/main/java/dev/sample/Greeter.java" to """
            package dev.sample;
            public class Greeter {
                private final String word;
                public Greeter(String word) { this.word = word; }
                public String greet(String name) { return word + " " + name; }
            }
        """.trimIndent(),
        "src/main/java/dev/sample/AppConfig.java" to
            "package dev.sample;\npublic class AppConfig { public Greeter greeter() { return new Greeter(\"hello\"); } }\n",
        "src/main/java/dev/sample/AppContext.java" to """
            package dev.sample;
            public final class AppContext {
                private static AppContext cached;
                private final Greeter greeter;
                private AppContext(AppConfig config) { this.greeter = config.greeter(); }
                public static synchronized AppContext get() {
                    if (cached == null) cached = new AppContext(new AppConfig());
                    return cached;
                }
                public Greeter greeter() { return greeter; }
            }
        """.trimIndent(),
        "src/test/java/dev/sample/B0UnrelatedTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class B0UnrelatedTest { @Test void runsFirst() { assertEquals(1, new Other().one()); } }
        """.trimIndent(),
        "src/test/java/dev/sample/B1ContextFirstTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class B1ContextFirstTest { @Test void loads() { assertNotNull(AppContext.get().greeter()); } }
        """.trimIndent(),
        "src/test/java/dev/sample/B2ContextLaterTest.java" to """
            package dev.sample;
            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.*;
            class B2ContextLaterTest { @Test void greets() { assertEquals("hello ann", AppContext.get().greeter().greet("ann")); } }
        """.trimIndent(),
        classOrderByName,
    )

    @Test
    fun `a replay per setting names the test optimistic mode would have missed, records the recording settings once, and lists the rest`(@TempDir dir: File) {
        val repo = repository(dir, *contextSources)
        val config = "src/main/java/dev/sample/AppConfig.java"
        edit(repo, config, File(repo, config).readText().replace("\"hello\"", "\"hi\""), "greeting changed")
        edit(repo, "src/main/java/dev/sample/Other.java", "package dev.sample;\n// one\npublic class Other { public int one() { return 1; } }\n", "other commented")

        val result = replayRunner(repo, *replayArgs(dir, "--commits", "2", "--per-setting")).build()

        val out = File(repo, "build/yoriwake-replay")
        val table = File(out, "settings.md").readText()
        assertContains(table, "| default | 0 of 1 |")
        assertContains(table, "| optimistic | 1 of 1 |")
        assertContains(table, "| narrowLineOnlyChanges | 0 of 1 | 0 | ")
        assertContains(table, "| no recording of its own |")
        assertContains(table, "| isolatedCapture | 0 of 1 |")
        assertContains(table, "| isolatedCaptureBudget=2x | 0 of 1 |")
        assertContains(table, "map recorded once at c0; misses a lower bound")
        assertContains(table, "| default rules, map recorded once at c0 | 0 of 1 |")
        assertContains(table, "- narrowPlainRunners: no test task runs plain JUnit 4, so it cannot change which tests run")
        assertContains(table, "- recordSequentially: not a row")
        assertContains(File(out, "replay.json").readText(), "\"settings\":{\"rows\":[")
        val rows = File(out, "replay.jsonl").readLines()
        assertContains(rows[1], "{\"setting\":\"isolatedCapture\",")
        assertContains(rows[1], "\"setting\":\"isolatedCaptureBudget=2x\",")
        assertFalse("\"state\":\"failed\"" in rows[1], rows[1])
        assertContains(result.output, "3 full runs plus 2 recordings for the settings that record")

        val other = replayRunner(repo, *replayArgs(dir, "--commits", "2", "--per-setting", "--settings", "narrowDependencies", "--resume")).buildAndFail()
        assertContains(other.output, "settings was [")
        val older = replayRunner(repo, *replayArgs(dir, "--commits", "2", "--per-setting", "--settings", "isolatedCaptureBudget=1x")).buildAndFail()
        assertContains(older.output, "is not a budget above 1x")
    }

    @Test
    fun `the doctor's replay writes the per-setting table and recommends from it, as a later doctor does`(@TempDir dir: File) {
        val repo = repository(dir, *contextSources)
        val config = "src/main/java/dev/sample/AppConfig.java"
        edit(repo, config, File(repo, config).readText().replace("\"hello\"", "\"hi\""), "greeting changed")
        edit(repo, "src/main/java/dev/sample/Other.java", "package dev.sample;\n// one\npublic class Other { public int one() { return 1; } }\n", "other commented")
        val init = arrayOf("-I", publishedInitScript(dir).absolutePath, "-Dyoriwake.initScriptVersion=$version")

        val replayed = replayRunner(repo, *init, "yoriwakeDoctor", "--replay", "--commits", "2", "--yes").build().output
        val later = replayRunner(repo, *init, "yoriwakeDoctor").build().output

        assertContains(File(repo, "build/yoriwake-replay/replay.json").readText(), "\"settings\":{\"rows\":[")
        fun section(output: String) = output.lines().filter { it.startsWith("[yoriwake]") }
            .dropWhile { "From a replay of this build's history" !in it }
            .takeWhile { it.startsWith("[yoriwake]  ") || "From a replay" in it }
        val fromReplay = section(replayed)
        assertTrue(fromReplay.isNotEmpty(), replayed)
        assertContains(fromReplay.joinToString("\n"), "missed 0 of 1 failures")
        assertContains(fromReplay.joinToString("\n"), "if you accept that: yoriwake { narrowLineOnlyChanges = true }")
        assertEquals(fromReplay, section(later))
    }

    @Test
    fun `the doctor's replay and gap history in one invocation give the cost from that replay`(@TempDir dir: File) {
        // A test that names a Node id, so the doctor offers pathIgnoreNodeStrict for web-ui/.
        val nodeTest = "src/test/java/dev/sample/NodeTest.java" to
            "package dev.sample;\nimport org.junit.jupiter.api.Test;\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n" +
            "class NodeTest {\n    static final String nodeId = \"n-1\";\n    @Test void named() { assertEquals(\"n-1\", nodeId); }\n}\n"
        val repo = repository(dir, *contextSources, nodeTest, "web-ui/package.json" to "{}\n", "web-ui/index.js" to "x\n")
        edit(repo, "web-ui/index.js", "y\n", "script changed")
        edit(repo, "src/main/java/dev/sample/Other.java", "package dev.sample;\n// one\npublic class Other { public int one() { return 1; } }\n", "other commented")
        val init = arrayOf("-I", publishedInitScript(dir).absolutePath, "-Dyoriwake.initScriptVersion=$version")

        val output = replayRunner(repo, *init, "yoriwakeDoctor", "--replay", "--commits", "2", "--yes", "--gap-history").build().output

        val node = output.substringAfter("pathIgnoreNodeStrict (node-script-reads)", "")
        assertTrue(node.isNotEmpty(), output)
        assertContains(node, "came up in 1 of 2 commits (replay window)")
        assertContains(node, "judged commits")
        assertFalse("cost not measured" in node.substringBefore("advice:"), node)
        assertContains(File(repo, "build/yoriwake-replay/replay.jsonl").readText(), "\"walk/pathIgnoreNodeStrict\"")
    }
}
