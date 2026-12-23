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

    /** What the POM declares for an execution, and the packages to scope it to when it names none itself. */
    private class Scope(val declared: PluginExecution, val derived: List<String>?)

    /** Each execution to scope, by [keyOf]. */
    private val scopes = mutableMapOf<String, Scope>()

    /** Scopes every execution of [project]'s agent for [goal] to [derived], or to the includes it names itself. */
    fun add(project: MavenProject, goal: String, derived: List<String>?) {
        JacocoAdoption.executions(project, goal).forEach { scopes[keyOf(project, it.id)] = Scope(it, derived) }
    }

    override fun started(event: ExecutionEvent) {
        val execution = event.mojoExecution ?: return
        if ("${execution.groupId}:${execution.artifactId}" != JacocoAdoption.JACOCO || execution.goal !in AGENT_GOALS) return
        val scope = scopes[keyOf(event.project, execution.executionId)] ?: return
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
