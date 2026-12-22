package io.github.zeuspizza.yoriwake.maven

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CompiledScopeTest {

    private val derived = listOf("com.acme.*", "com.other.*")
    private val wider = derived + "org.gen.*"

    private fun agent(options: String) = "-javaagent:/repo/org.jacoco.agent-0.8.12-runtime.jar=$options"

    @Test
    fun `the includes yoriwake gave the agent are replaced, wherever they stand`() {
        val given = "includes=com.acme.*:com.other.*"
        val replaced = "$given:org.gen.*"
        for (around in listOf("destfile=/t/jacoco.exec,%s,inclnolocationclasses=true", "%s,destfile=/t/a", "destfile=/t/a,%s")) {
            assertEquals(
                "-Xmx1g ${agent(around.format(replaced))} -ea", replaceIncludes("-Xmx1g ${agent(around.format(given))} -ea", derived, wider),
            )
        }
        assertEquals("\"${agent("destfile=/a b,$replaced")}\" -ea", replaceIncludes("\"${agent("destfile=/a b,$given")}\" -ea", derived, wider))
    }

    @Test
    fun `other includes, the excludes and an agent without any are left alone`() {
        for (options in listOf(
            "includes=com.acme.*", "includes=com.acme.*:com.other.*:com.third.*", "includes=com.first.*:com.acme.*:com.other.*",
            "excludes=com.acme.*:com.other.*", "destfile=/t/a",
        )) {
            assertNull(replaceIncludes(agent(options), derived, wider), options)
        }
    }

    @Test
    fun `another agent's options are left alone`() {
        assertNull(replaceIncludes("-javaagent:/repo/other.jar=includes=com.acme.*:com.other.*", derived, wider))
    }
}
