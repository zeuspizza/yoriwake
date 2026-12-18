package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.module.ModuleFinder
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Where the Maven extension extracts its agent, which a modular test suite loads as a module. */
class AgentJarLocationTest {

    @Test
    fun `the agent derives an automatic module even when its digest starts with a digit`(@TempDir home: File) {
        val jar = AgentJarLocation.of(home, "0793f9927bbe357d")
        jar.parentFile.mkdirs()
        JarOutputStream(jar.outputStream(), Manifest().apply { mainAttributes.putValue("Manifest-Version", "1.0") }).close()

        assertEquals(listOf("yoriwake.agent"), ModuleFinder.of(jar.toPath()).findAll().map { it.descriptor().name() })
    }

    @Test
    fun `two plugin versions never share an agent jar`(@TempDir home: File) {
        assertNotEquals(AgentJarLocation.of(home, "0793f9927bbe357d"), AgentJarLocation.of(home, "a793f9927bbe357d"))
    }

    @Test
    fun `the agent of this or an earlier version is no Surefire classpath entry of the user's`(@TempDir home: File) {
        assertTrue(AgentJarLocation.isOwnAgent(home, AgentJarLocation.of(home, "0793f9927bbe357d").path))
        assertTrue(AgentJarLocation.isOwnAgent(home, File(home, "agent/yoriwake-agent-0793f9927bbe357d.jar").path))
        assertFalse(AgentJarLocation.isOwnAgent(home, File(home.parentFile, "lib/extra.jar").path))
        assertFalse(AgentJarLocation.isOwnAgent(home, File(home, "agents/extra.jar").path))
    }
}
