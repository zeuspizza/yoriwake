package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import org.apache.maven.execution.ExecutionEvent
import org.apache.maven.model.Build
import org.apache.maven.model.Model
import org.apache.maven.model.Plugin
import org.apache.maven.model.PluginExecution
import org.apache.maven.plugin.MojoExecution
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** What JaCoCo's goals are given as each starts, over a POM whose executions share them. */
class AgentScopeTest {

    private val derived = listOf("dev.app.*", "dev.lib.*")

    private fun dom(name: String, value: String? = null, vararg children: Xpp3Dom) =
        Xpp3Dom(name).also { it.value = value; children.forEach(it::addChild) }

    private fun includes(vararg patterns: String) = dom("includes", null, *patterns.map { dom("include", it) }.toTypedArray())

    private fun execution(id: String, vararg goals: String, configuration: Xpp3Dom? = null, phase: String? = null) = PluginExecution().also {
        it.id = id
        it.phase = phase
        goals.forEach(it::addGoal)
        it.configuration = configuration
    }

    private fun project(vararg executions: PluginExecution) = MavenProject(Model().apply {
        groupId = "dev"
        artifactId = "lib"
        version = "1"
        build = Build().apply {
            addPlugin(Plugin().apply {
                groupId = "org.jacoco"
                artifactId = "jacoco-maven-plugin"
                executions.forEach(::addExecution)
            })
        }
    })

    /** The configuration [goal] of execution [id] runs with, after [scope] heard it start. */
    private fun started(scope: AgentScope, project: MavenProject, goal: String, id: String): Xpp3Dom {
        val plugin = project.getPlugin("org.jacoco:jacoco-maven-plugin")
        val mojo = MojoExecution(plugin, goal, id).apply {
            // As Maven hands it over: a copy, beside the expressions of the parameters nobody set.
            configuration = (plugin.executionsAsMap[id]?.configuration as? Xpp3Dom)?.let(::Xpp3Dom) ?: Xpp3Dom("configuration")
            if (goal.startsWith("prepare-agent") && configuration.getChild("exclClassLoaders") == null) {
                configuration.addChild(dom("exclClassLoaders", "\${jacoco.exclClassLoaders}"))
            }
        }
        val event = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ExecutionEvent::class.java)) { _, method, _ ->
            when (method.name) {
                "getMojoExecution" -> mojo
                "getProject" -> project
                else -> null
            }
        } as ExecutionEvent
        scope.started(event)
        return mojo.configuration
    }

    private fun includesOf(configuration: Xpp3Dom) = configuration.getChild("includes")?.children?.map { it.value }

    private fun scoped(project: MavenProject, goal: String = "prepare-agent", scope: List<String>? = derived) =
        AgentScope().also { it.add(project, goal, scope) }

    @Test
    fun `only the agent's goal of a shared execution is scoped`() {
        val project = project(execution("coverage", "prepare-agent", "report", "check"))
        val scope = scoped(project)

        val agent = started(scope, project, "prepare-agent", "coverage")

        assertEquals(derived, includesOf(agent))
        assertEquals("true", agent.getChild("inclNoLocationClasses").value)
        assertEquals("sun.reflect.DelegatingClassLoader:jdk.internal.reflect.DelegatingClassLoader", agent.getChild("exclClassLoaders").value)
        for (goal in listOf("report", "check")) assertEquals(0, started(scope, project, goal, "coverage").childCount, goal)
        // What a later goal, or a goal typed with this id, is configured from.
        assertEquals(null, project.getPlugin("org.jacoco:jacoco-maven-plugin").executions.single().configuration)
    }

    @Test
    fun `the includes and excluded loaders an execution names itself are kept`() {
        val own = dom("configuration", null, includes("dev.lib.*"), dom("exclClassLoaders", "com.acme.Loader"))
        val project = project(execution("own", "prepare-agent", "report", configuration = own), execution("other", "prepare-agent"))
        val scope = scoped(project)

        val agent = started(scope, project, "prepare-agent", "own")

        assertEquals(listOf("dev.lib.*"), includesOf(agent))
        assertEquals("true", agent.getChild("inclNoLocationClasses").value)
        assertEquals(
            "com.acme.Loader:sun.reflect.DelegatingClassLoader:jdk.internal.reflect.DelegatingClassLoader", agent.getChild("exclClassLoaders").value,
        )
        assertEquals(derived, includesOf(started(scope, project, "prepare-agent", "other")))
        assertEquals("host(dev.lib.*)", JacocoAdoption.outcome(project, "prepare-agent", derived).toString())
    }

    @Test
    fun `an includes element without a pattern names none`() {
        val project = project(execution("agent", "prepare-agent", configuration = dom("configuration", null, includes(" "))))

        assertEquals("derived(dev.app.*, dev.lib.*)", JacocoAdoption.outcome(project, "prepare-agent", derived).toString())
        assertEquals(derived, includesOf(started(scoped(project), project, "prepare-agent", "agent")))
        assertIs<ScopeOutcome.NotApplied>(JacocoAdoption.outcome(project, "prepare-agent", null))
    }

    @Test
    fun `an agent of an execution not to be scoped is left as configured`() {
        val project = project(
            execution("agent", "prepare-agent"), execution("integration", "prepare-agent-integration"),
            execution("off", "prepare-agent", phase = "none"),
        )
        val scope = scoped(project)

        for ((goal, id) in listOf("prepare-agent-integration" to "integration", "prepare-agent" to "off", "prepare-agent" to "default-cli")) {
            val given = started(scope, project, goal, id).children.map { it.name to it.value }
            assertEquals(listOf("exclClassLoaders" to "\${jacoco.exclClassLoaders}"), given, "$goal@$id")
        }
    }

    @Test
    fun `both agents of one execution are scoped, since either may reach the tests`() {
        val project = project(execution("agents", "prepare-agent", "prepare-agent-integration"))

        assertEquals(derived, includesOf(started(scoped(project), project, "prepare-agent-integration", "agents")))
    }

    @Test
    fun `the other agent of one execution is left as configured where it comes too late or too early for the recorded tests`() {
        val project = project(execution("agents", "prepare-agent", "prepare-agent-integration"), execution("together", "prepare-agent", "prepare-agent-integration", phase = "initialize"))
        for ((goal, other) in listOf("prepare-agent" to "prepare-agent-integration", "prepare-agent-integration" to "prepare-agent")) {
            val scope = AgentScope().also { it.add(project, goal, derived, inOrder = true) }

            assertEquals(derived, includesOf(started(scope, project, goal, "agents")), goal)
            assertEquals(null, includesOf(started(scope, project, other, "agents")), "$other beside $goal")
            assertEquals(derived, includesOf(started(scope, project, other, "together")), "$other in one phase with $goal")

            scope.add(project, other, derived, inOrder = true)
            for (each in listOf(goal, other)) assertEquals(derived, includesOf(started(scope, project, each, "agents")), "$each once both are recorded")
        }
    }

    @Test
    fun `a test execution runs in its goal's own phase unless the POM binds it to another`() {
        fun inOwnPhase(plugin: String, phase: String?): Boolean {
            val named = Plugin().apply { groupId = "org.apache.maven.plugins"; artifactId = plugin }
            return TestExecutions.Found(project(), named, execution("tests", phase = phase), "prepare-agent").inOwnPhase
        }
        for ((plugin, own) in listOf("maven-surefire-plugin" to "test", "maven-failsafe-plugin" to "integration-test")) {
            assertEquals(listOf(true, true, false), listOf(null, own, "verify").map { inOwnPhase(plugin, it) }, plugin)
        }
        assertEquals(false, inOwnPhase("maven-surefire-plugin", "integration-test"))
    }

    @Test
    fun `a version set once the build runs leaves the agent scoped`() {
        val project = project(execution("agent", "prepare-agent"))
        val scope = scoped(project)
        project.version = "2"

        assertEquals(derived, includesOf(started(scope, project, "prepare-agent", "agent")))
    }
}
