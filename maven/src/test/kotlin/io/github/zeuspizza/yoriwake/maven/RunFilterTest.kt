package io.github.zeuspizza.yoriwake.maven

import org.codehaus.plexus.util.xml.Xpp3Dom
import org.codehaus.plexus.util.xml.Xpp3DomBuilder
import org.junit.jupiter.api.Test
import java.io.StringReader
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What narrows one run beside the POM, which then does not verify the change. */
class RunFilterTest {

    private fun of(
        given: Map<String, String> = emptyMap(), written: String = "", failsafe: Boolean = false, named: String? = null, lastFailed: Boolean = false,
    ) = RunFilter.of(
        if (failsafe) Recording.FAILSAFE else Recording.SUREFIRE, named, lastFailed, given::get, given::get,
        listOf<Xpp3Dom>(Xpp3DomBuilder.build(StringReader("<configuration>$written</configuration>"))),
    )

    @Test
    fun `every filter given for the run, by its plugin's own property`() {
        assertEquals("-Dtest=A", of(named = "-Dtest=A"))
        for (name in listOf("groups", "excludedGroups")) for (failsafe in listOf(false, true)) assertEquals("-D$name=slow", of(mapOf(name to "slow"), failsafe = failsafe))
        for (name in listOf("includes", "excludes", "includesFile", "excludesFile", "includeJUnit5Engines", "excludeJUnit5Engines", "suiteXmlFiles")) {
            assertEquals("-Dsurefire.$name=x", of(mapOf("surefire.$name" to "x")))
            assertEquals("-Dfailsafe.$name=x", of(mapOf("failsafe.$name" to "x"), failsafe = true))
            assertNull(of(mapOf("failsafe.$name" to "x")), "the other plugin's")
        }
        assertEquals("a dry run, which executes no test", of(mapOf("junit.platform.execution.dryRun.enabled" to "true")))
        assertEquals("runLastFailed, which may run only the tests that failed last time", of(lastFailed = true))
    }

    @Test
    fun `an execution switched off by a property of the run is told from one the POM switches off`() {
        fun off(given: Map<String, String>, written: String = "") =
            RunFilter.switchedOff(given::get, given::get, listOf<Xpp3Dom>(Xpp3DomBuilder.build(StringReader("<configuration>$written</configuration>"))))
        for (name in listOf("skipTests", "skipITs", "maven.test.skip", "maven.test.skip.exec")) {
            assertEquals("-D$name", off(mapOf(name to "true")))
            assertEquals("-D$name", off(mapOf(name to "")), "as Maven reads `-D$name`")
            assertNull(off(mapOf(name to "false")), name)
        }
        assertEquals("-Dquick", off(mapOf("quick" to "true"), "<skipTests>\${quick}</skipTests>"))
        assertNull(off(emptyMap(), "<skipTests>\${quick}</skipTests>"))
        assertNull(off(emptyMap(), "<skipITs>true</skipITs>"))
    }

    @Test
    fun `a profile of the settings filters only what the POM leaves open`() {
        val set = mapOf("groups" to "fast", "skipITs" to "true")
        fun configuration(written: String) = listOf<Xpp3Dom>(Xpp3DomBuilder.build(StringReader("<configuration>$written</configuration>")))
        fun of(written: String) = RunFilter.of(Recording.SUREFIRE, null, false, { null }, { null }, configuration(written), set::get)
        fun off(written: String) = RunFilter.switchedOff({ null }, { null }, configuration(written), set::get)

        assertEquals("groups=fast in a profile of settings.xml", of(""))
        assertEquals("groups=fast in a profile of settings.xml", of("<includes><include>\${groups}</include></includes>"))
        assertNull(of("<groups>slow</groups>"))
        assertEquals("skipITs in a profile of settings.xml", off(""))
        assertNull(off("<skipITs>false</skipITs>"))
    }

    @Test
    fun `a filter the POM spells with a property is the run's where the run gives that property`() {
        for (written in listOf(
            "<excludedGroups>\${tags}</excludedGroups>", "<includes><include>**/\${tags}*.java</include></includes>",
            "<properties><excludeTags>\${tags}</excludeTags></properties>",
        )) {
            assertEquals("-Dtags=slow", of(mapOf("tags" to "slow"), written), written)
            assertNull(of(emptyMap(), written), "the POM's own value: $written")
        }
        assertNull(of(mapOf("memory" to "1g", "groups" to " "), "<groups>fast</groups><argLine>-Xmx\${memory}</argLine>"))
    }
}
