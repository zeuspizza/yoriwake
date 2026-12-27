package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.io.TempDir

/**
 * The bundled jar reads maps with no class of the agent, so it repeats the contract's names: one
 * that drifts makes every lookup refuse the map, or read a file that is not there.
 */
class McpMapFormatTest {

    @Test
    fun `the bundled jar reads the map this plugin writes`(@TempDir dir: Path) {
        val jar = dir.resolve("mcp.jar")
        McpMapFormatTest::class.java.getResourceAsStream("/yoriwake-mcp.jar")!!.use { Files.copy(it, jar) }

        URLClassLoader(arrayOf(jar.toUri().toURL()), null).use { loader ->
            val read = loader.loadClass("io.github.zeuspizza.yoriwake.mcp.MapFiles").fields
                .filter { it.name != "TRIAL_TESTS_FILE" }
                .associate { it.name to it.get(null) }

            assertEquals(AgentContract.MAP_SCHEMA_VERSION, read["SCHEMA_VERSION"])
            assertEquals(AgentContract.MAP_SCHEMA_VERSION_FILE, read["SCHEMA_VERSION_FILE"])
            val sameName = read - setOf("SCHEMA_VERSION", "SCHEMA_VERSION_FILE")
            assertEquals(sameName.keys.associateWith { AgentContract::class.java.getField(it).get(null) }, sameName)
        }
    }
}
