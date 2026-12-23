package io.github.zeuspizza.yoriwake.agent.platform

import io.github.zeuspizza.yoriwake.agent.engines.PlatformEvents
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.platform.commons.util.ClassNamePatternFilterUtils
import java.io.File
import java.net.URLClassLoader
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Whether the build switches yoriwake's listener off, read as the JUnit Platform reads it. */
class ListenerSwitchTest {

    @AfterEach
    fun clear() {
        System.clearProperty(ListenerSwitch.PARAMETER)
    }

    @Test
    fun `patterns match the listener as the Platform matches them`() {
        assertEquals(PlatformEvents::class.java.name, ListenerSwitch.LISTENER)
        val patterns = listOf(
            "*", " * ", "io.github.*", "org.acme.*", "org.acme.*, io.github.zeuspizza.yoriwake.*", "*.PlatformEvents", "*PlatformEvents",
            "PlatformEvents", ListenerSwitch.LISTENER, "io.github.zeuspizza.yoriwake.agent.engines\$PlatformEvents", "", "  ", ",", "*,org.acme.X",
            "io.github.zeuspizza.yoriwake.agent.engines.PlatformEvents*", "io*Events", "io.github.zeuspizza",
            "*Platform(Events|Other)", "*PlatformEvents?", "*Platform[A-Z]vents", "*\\w",
        )
        patterns.forEach { pattern ->
            val kept = ClassNamePatternFilterUtils.excludeMatchingClassNames(pattern).test(ListenerSwitch.LISTENER)
            assertEquals(!kept, ListenerSwitch.matches(pattern), "'$pattern'")
        }
        assertEquals(false, ListenerSwitch.matches(null))
        assertEquals(true, ListenerSwitch.matches("(unclosed"), "one no launcher can start with")
    }

    @Test
    fun `a system property is read before the configuration file, and either is named`(@TempDir dir: File) {
        File(dir, ListenerSwitch.CONFIG_FILE).writeText("${ListenerSwitch.PARAMETER}=*\n")
        val thread = Thread.currentThread()
        val before = thread.contextClassLoader
        URLClassLoader(arrayOf(dir.toURI().toURL()), null).use { loader ->
            thread.contextClassLoader = loader
            try {
                assertContains(assertNotNull(ListenerSwitch.here()), "=* in junit-platform.properties")
                System.setProperty(ListenerSwitch.PARAMETER, "org.acme.*")
                assertNull(ListenerSwitch.here(), "the property stands over the file")
                System.setProperty(ListenerSwitch.PARAMETER, "io.github.*")
                assertContains(assertNotNull(ListenerSwitch.here()), "the system property ${ListenerSwitch.PARAMETER}=io.github.*")
            } finally {
                thread.contextClassLoader = before
            }
        }
    }
}
