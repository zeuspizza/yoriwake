package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Which Java agents a test JVM starts with besides yoriwake's and JaCoCo's, wherever they are attached. */
class JavaAgentsTest {

    @TempDir
    lateinit var dir: File

    private fun named(vararg arguments: String, environment: Map<String, String?> = emptyMap()) =
        JavaAgents.foreign(StartOptions.of(arguments.toList(), environment, dir)).map { it.toString() }

    @Test
    fun `yoriwake's and JaCoCo's agents do not count, in any version, with options or without`() {
        assertEquals(
            emptyList(),
            named(
                "-Xmx1g", "-javaagent:/p/.gradle/yoriwake-agent/yoriwake-agent.jar",
                "-javaagent:/p/build/tmp/expandedArchives/org.jacoco.agent-0.8.12.jar_1a/jacocoagent.jar=destfile=build/test.exec,append=true",
                "-javaagent:/m2/org/jacoco/org.jacoco.agent/0.8.13/org.jacoco.agent-0.8.13-runtime.jar=destfile=target/jacoco.exec",
                "-agentlib:jdwp=transport=dt_socket", "-Dx=-javaagent:/not/one.jar",
            ),
        )
    }

    @Test
    fun `any other agent counts, by its jar's name, a jar that only shares yoriwake's name too`() {
        assertEquals(
            listOf("mockito-core-5.14.2.jar", "my agent.jar", "yoriwake-agent.jar"),
            named(
                "-javaagent:/m2/mockito-core-5.14.2.jar", "-javaagent:/with space/my agent.jar=a=b,c=/x/y.jar",
                "-javaagent:/build/libs/yoriwake-agent.jar",
            ),
        )
    }

    @Test
    fun `argument files and the variables a JVM reads options from are read`() {
        File(dir, "test.args").writeText("-Xmx1g\n\"-javaagent:/a b/in-file.jar\"\n")
        val environment = mapOf(
            "JAVA_TOOL_OPTIONS" to "-Dx=1 \"-javaagent:/opt/a b/tool.jar\"", "JDK_JAVA_OPTIONS" to "@test.args -javaagent:launcher.jar",
            "_JAVA_OPTIONS" to "-javaagent:/last.jar", "OPENJ9_JAVA_OPTIONS" to "-javaagent:/j9.jar", "OTHER" to "-javaagent:/none.jar",
        )

        assertEquals(
            listOf(
                "tool.jar (from JAVA_TOOL_OPTIONS)", "j9.jar (from OPENJ9_JAVA_OPTIONS)", "in-file.jar (from JDK_JAVA_OPTIONS)", "launcher.jar (from JDK_JAVA_OPTIONS)",
                "in-file.jar", "last.jar (from _JAVA_OPTIONS)",
            ),
            named("@test.args", environment = environment),
        )
        assertEquals(emptyList(), named(environment = mapOf("JAVA_TOOL_OPTIONS" to null)))
    }

    @Test
    fun `only the setting makes an agent refuse, and the refusal names it and where it comes from`() {
        val agents = JavaAgents.foreign(
            StartOptions.of(listOf("-javaagent:/x/apm.jar"), mapOf("JAVA_TOOL_OPTIONS" to "-javaagent:/y/other.jar"), dir),
        )

        assertNull(StrictStart().refusal(agents))
        assertNull(StrictStart(javaAgent = true).refusal(emptyList()))
        val (kind, reason) = assertNotNull(StrictStart(javaAgent = true).refusal(agents))
        assertEquals(RefusalKind.JAVA_AGENT, kind)
        assertContains(reason, "the Java agents other.jar (from JAVA_TOOL_OPTIONS), apm.jar")
        assertNull(StrictStart(javaAgent = true, nestedLauncher = true).refusal(emptyList(), wrapped = true))
        assertEquals(RefusalKind.WRAPPED_TASK_ACTIONS, StrictStart(wrappedActions = true).refusal(agents, wrapped = true)?.first)
        assertNull(StrictStart(wrappedActions = true).refusal(agents, wrapped = false))
        assertEquals(
            RefusalKind.JAVA_AGENT, StrictStart(javaAgent = true, wrappedActions = true).refusal(agents, wrapped = true)?.first,
            "one reason is named where both hold",
        )
        assertEquals(emptyMap(), StrictStart().components(agents, wrapped = true))
        assertEquals(mapOf("strict.javaAgentStrict" to "apm.jar, other.jar"), StrictStart(javaAgent = true).components(agents))
        assertEquals(mapOf("strict.javaAgentStrict" to "none"), StrictStart(javaAgent = true).components(emptyList()))
    }
}
