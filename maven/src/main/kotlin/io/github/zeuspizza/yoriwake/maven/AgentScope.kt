package io.github.zeuspizza.yoriwake.maven

import org.apache.maven.execution.ExecutionEvent
import org.apache.maven.model.PluginExecution
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom

/**
 * Gives JaCoCo's agent its scope as its goal starts, on that goal's configuration alone: `report`
 * and `check` may share its `<execution>`, and they read `includes` as file patterns, which a
 * package's matches no class file of.
 */
internal class AgentScope : ChainedListener.Hooks {

    /** What the POM declares for an execution, the packages to scope it to when it names none itself, and which of its goals. */
    private class Scope(val declared: PluginExecution, val derived: List<String>?, val goals: Set<String>)

    /** Each execution to scope, by [keyOf]. */
    private val scopes = mutableMapOf<String, Scope>()

    /**
     * Scopes every execution of [project]'s agent for [goal] to [derived], or to the includes it names itself,
     * and the other agent of an execution that holds both, since either may reach the tests. With [inOrder]
     * the recorded tests run in their plugin's own phase, which the other agent's does not come between: that
     * one is left as configured, unless the execution binds both to one phase.
     */
    fun add(project: MavenProject, goal: String, derived: List<String>?, inOrder: Boolean = false) {
        for (execution in JacocoAdoption.executions(project, goal)) {
            val goals = if (inOrder && execution.phase == null) setOf(goal) else execution.goals.filterTo(mutableSetOf()) { it in AGENT_GOALS }
            val key = keyOf(project, execution.id)
            scopes[key] = Scope(execution, derived, goals + scopes[key]?.goals.orEmpty())
        }
    }

    override fun started(event: ExecutionEvent) {
        val execution = event.mojoExecution ?: return
        if ("${execution.groupId}:${execution.artifactId}" != JacocoAdoption.JACOCO || execution.goal !in AGENT_GOALS) return
        val scope = scopes[keyOf(event.project, execution.executionId)] ?: return
        if (execution.goal !in scope.goals) return
        val configuration = execution.configuration ?: Xpp3Dom("configuration")
        JacocoAdoption.scope(configuration, scope.declared.configuration as? Xpp3Dom, scope.derived)
        // Set back after the edit: Maven 4 may hand out a copy.
        execution.configuration = configuration
    }

    /** Its module without the version, which another plugin may change once the build runs, and its id. */
    private fun keyOf(project: MavenProject, id: String) = "${project.groupId}:${project.artifactId}:$id"

    override fun ended(event: ExecutionEvent, succeeded: Boolean) = Unit

    private companion object {
        val AGENT_GOALS = setOf(JacocoAdoption.PREPARE_AGENT, JacocoAdoption.PREPARE_AGENT_INTEGRATION)
    }
}
