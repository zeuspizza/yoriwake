package io.github.zeuspizza.yoriwake.gradle.wiring

import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class TestInputsViewTest {

    private fun view(root: File, configure: TestTask.() -> Unit): Map<String, String> {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        project.pluginManager.apply("java")
        val test = project.tasks.getByName("test") as TestTask
        test.configure()
        return testInputsView(test, root, emptySet()).components
    }

    @Test
    fun `a build's own jar outside the root named like the plugin's agent is a recorded input`(@TempDir root: File, @TempDir elsewhere: File) {
        val jar = File(elsewhere, "tools/${AgentJar.RESOURCE}").apply { parentFile.mkdirs(); writeText("tool") }

        val components = view(root) { inputs.file(jar) }

        assertContains(components.getValue("files-outside-root"), jar.path)
    }

    @Test
    fun `a build's own -javaagent named like the plugin's agent is a recorded argument`(@TempDir root: File, @TempDir elsewhere: File) {
        val agent = File(elsewhere, "agents/${AgentJar.RESOURCE}")

        val components = view(root) { jvmArgs("-javaagent:${agent.path}=trace") }

        assertContains(components.getValue("jvm-args"), "-javaagent:${agent.path}=trace")
    }

    @Test
    fun `the plugin's own agent jar and JaCoCo's are left out of the record, as input and as argument`(@TempDir root: File, @TempDir cache: File) {
        val agent = AgentJar.locationUnder(cache).apply { parentFile.mkdirs(); writeText("agent") }
        val jacoco = File(cache, "jacoco/jacocoagent.jar").apply { parentFile.mkdirs(); writeText("jacoco") }
        val swapped = File(cache, "yoriwake-jacoco/org.jacoco.agent-0.8.13.jar").apply { parentFile.mkdirs(); writeText("jacoco") }

        val components = view(root) {
            inputs.files(agent, jacoco, swapped)
            jvmArgs(AgentJar.argument(agent), "-javaagent:${jacoco.path}=destfile=x.exec", "-javaagent:${swapped.path}")
        }

        assertEquals("[]", components.getValue("files-outside-root"))
        assertFalse("-javaagent" in components.getValue("jvm-args"), components.toString())
    }
}
