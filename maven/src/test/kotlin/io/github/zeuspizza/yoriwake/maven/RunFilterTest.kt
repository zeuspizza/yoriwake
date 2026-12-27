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
