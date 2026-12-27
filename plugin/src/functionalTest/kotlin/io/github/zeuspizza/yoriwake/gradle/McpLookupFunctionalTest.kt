package io.github.zeuspizza.yoriwake.gradle

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The bundled jar's `lookup` and its `yoriwake_tests_for` on a map a build really recorded. The
 * wrapper beside it fails, so an answer that starts a build is no answer.
 */
class McpLookupFunctionalTest : FunctionalTestSupport() {

    private fun java(dir: File, vararg args: String, input: String = ""): Pair<Int, String> {
        val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-jar", ".gradle/yoriwake-mcp/yoriwake-mcp.jar", *args)
            .directory(dir).redirectErrorStream(true).redirectOutput(File(dir.parentFile, "lookup.txt")).start()
        process.outputStream.use { it.write(input.toByteArray()) }
        val ended = process.waitFor(60, TimeUnit.SECONDS)
        if (!ended) process.destroyForcibly()
        val output = File(dir.parentFile, "lookup.txt").readText()
        assertTrue(ended, "the jar did not end: $output")
        return process.exitValue() to output
    }

    private fun head(dir: File) =
        ProcessBuilder("git", "rev-parse", "HEAD").directory(dir).start().inputStream.bufferedReader().readText().trim()

    private fun lookup(dir: File, vararg args: String): String = java(dir, "lookup", *args).let { (exit, output) ->
        assertEquals(0, exit, output)
        output
    }

    @Test
    fun `the recorded map says which tests ran a class, what a test ran, and why no test did`(@TempDir root: File) {
        val dir = File(root, "project").apply { mkdirs() }
        build(
            dir, "build.gradle.kts" to minimalBuild, oneClass, oneTest, secondClass, secondTest, classOrderByName,
            "src/main/java/dev/sample/Delta.java" to "package dev.sample;\npublic class Delta { public int one() { return 1; } }\n",
            "src/test/java/dev/sample/DeltaTest.java" to """
                package dev.sample;
                import org.junit.jupiter.api.Test;
                import static org.junit.jupiter.api.Assertions.assertEquals;
                class DeltaTest {
                    @Test void declaresOne() throws Exception { assertEquals(int.class, Delta.class.getMethod("one").getReturnType()); }
                }
            """.trimIndent(),
        )
        committed(dir)
        runner(dir, "yoriwakeMcpSetup").build()
        listOf("gradlew", "gradlew.bat").forEach { File(dir, it).writeText("exit 1\n") }

        val (without, none) = java(dir, "lookup", "--class", "Alpha")
        assertEquals(1, without, none)
        assertContains(none, "no map in ")
        assertContains(none, "./gradlew test")

        runner(dir, "test").build()

        val alpha = lookup(dir, "--class", "Alpha", "--json")
        assertContains(alpha, "\"tests\":1,\"ofRecordedTests\":3,\"inTestClasses\":1,\"ofTestClasses\":3")
        assertContains(alpha, "\"testClass\":\"dev.sample.AlphaTest\"")
        assertContains(alpha, "\"recordedAt\":\"${head(dir)}\"")
        assertContains(lookup(dir, "--file", "src/main/java/dev/sample/Beta.java"), "closest dev.sample.BetaTest.passes()")
        assertContains(lookup(dir, "--test", "AlphaTest"), "    dev.sample.Alpha\n")
        assertContains(lookup(dir, "--class", "dev.sample.Delta"), "no recorded test executed it, but a test JVM loaded it")
        assertContains(lookup(dir, "--class", "dev.sample.Detla"), "the map has never seen it")

        val (_, served) = java(
            dir, "serve",
            input = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"yoriwake_tests_for","arguments":{"classes":["Alpha"]}}}""" + "\n",
        )
        assertContains(served, "dev.sample.AlphaTest")
        assertContains(served, "\"isError\":false")

        File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory).resolve("schema-version").writeText("99\n")
        val (other, refused) = java(dir, "lookup", "--class", "Alpha")
        assertEquals(1, other, refused)
        assertContains(refused, "this map is of format '99'")
        assertFalse("AlphaTest" in refused, refused)
    }
}
