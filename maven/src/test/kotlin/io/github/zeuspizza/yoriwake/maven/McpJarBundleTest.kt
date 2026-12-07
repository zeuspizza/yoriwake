package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class McpJarBundleTest {

    @TempDir
    lateinit var dir: Path

    @Test
    fun `the Maven plugin bundles a jar that runs and names this build's version`() {
        assertTrue(McpJar.isBundled())
        val jar = assertNotNull(McpJar.extractTo(dir.toFile()))
        val process = ProcessBuilder(McpJar.command(jar, listOf("version"))).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS)) { "the jar did not end" }
        assertEquals(0, process.exitValue(), output)
        assertEquals(System.getProperty("yoriwake.pluginVersion"), output.trim())
    }
}
