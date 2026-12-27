package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import org.apache.maven.execution.MavenSession
import org.apache.maven.model.PluginExecution
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom

/**
 * Scopes the host's own `jacoco-maven-plugin` agent to the reactor's packages, as the Gradle plugin
 * scopes the `jacoco` extension: the host's `includes` are adopted, never replaced, and classes with
 * no location are instrumented with the JDK's reflection loaders kept out.
 */
internal object JacocoAdoption {

    const val JACOCO = "org.jacoco:jacoco-maven-plugin"

    /** The goal whose agent reaches Surefire's JVMs, or Failsafe's. */
    const val PREPARE_AGENT = "prepare-agent"
    const val PREPARE_AGENT_INTEGRATION = "prepare-agent-integration"

    /** JaCoCo's default `exclclassloader`, which naming any loader replaces. */
    private const val DEFAULT_EXCLUDED_LOADER = "sun.reflect.DelegatingClassLoader"
    private val REFLECTION_ACCESSOR_CLASSLOADERS = listOf(DEFAULT_EXCLUDED_LOADER, "jdk.internal.reflect.DelegatingClassLoader")

    /**
     * The executions of [goal] in [project], with their configuration as the POM merged it; one
     * bound to phase `none` never runs.
     */
    fun executions(project: MavenProject, goal: String): List<PluginExecution> =
        project.getPlugin(JACOCO)?.executions.orEmpty().filter { goal in it.goals && it.phase != "none" }

    /**
     * Whether [project]'s agent for [goal] can reach a test JVM at all, as a decline; null when it
     * can. Asked before anything is changed.
     */
    fun decline(project: MavenProject, goal: String, session: MavenSession): ScopeOutcome.NotApplied? {
        val executions = executions(project, goal)
        if (executions.isEmpty()) {
            return ScopeOutcome.NotApplied(
                "${project.artifactId} has no jacoco-maven-plugin $goal execution, so no coverage is recorded at all",
                ScopeOutcome.NotApplied.Kind.NO_JACOCO_PLUGIN,
            )
        }
        val skipped = executions.any { execution ->
            val configured = (execution.configuration as? Xpp3Dom)?.getChild("skip")?.value?.trim()
            val skip = configured?.takeUnless { it.startsWith("\${") } ?: Declines.property(project, session, "jacoco.skip")
            skip.equals("true", ignoreCase = true)
        }
        if (skipped) {
            return ScopeOutcome.NotApplied(
                "${project.artifactId}'s jacoco-maven-plugin $goal is skipped, so no coverage agent reaches the test JVM",
                ScopeOutcome.NotApplied.Kind.JACOCO_DISABLED,
            )
        }
        return null
    }

    /**
     * The scope of [project]'s agent for [goal]; [decline] has said it reaches a test JVM. The
     * host's includes when any execution names its own. [AgentScope] applies it.
     */
    fun outcome(project: MavenProject, goal: String, derived: List<String>?): ScopeOutcome {
        val own = executions(project, goal).firstNotNullOfOrNull { ownIncludes(it.configuration as? Xpp3Dom) }
        return when {
            own != null -> ScopeOutcome.AdoptedFromHost(own)
            derived != null -> ScopeOutcome.Applied(derived)
            else -> ScopeOutcome.NotApplied(
                "no packages were found in this reactor's sources, so no scope could be derived",
                ScopeOutcome.NotApplied.Kind.NO_PACKAGES_DERIVED,
            )
        }
    }

    /** Scopes the agent of [goal], the configuration of one goal of the execution the POM gives [declared]. */
    fun scope(goal: Xpp3Dom, declared: Xpp3Dom?, derived: List<String>?) {
        // Beside the host's own includes too, as on Gradle: a build with its own would otherwise keep
        // classes with no location out of every record. From the POM: the goal's holds an expression when unset.
        val excluded = declared?.getChild("exclClassLoaders")?.value?.split(':')?.filter(String::isNotBlank)
            ?: listOf(DEFAULT_EXCLUDED_LOADER)
        set(goal, "exclClassLoaders", (excluded + REFLECTION_ACCESSOR_CLASSLOADERS).distinct().joinToString(":"))
        set(goal, "inclNoLocationClasses", "true")

        if (derived == null || ownIncludes(declared) != null) return
        goal.getChild("includes")?.let { goal.removeChild(goal.children.indexOf(it)) }
        goal.addChild(Xpp3Dom("includes").apply { derived.forEach { addChild(Xpp3Dom("include").apply { value = it }) } })
    }

    /**
     * What a build that names class loaders to leave out in `jacoco.exclClassLoaders` is told: [scope] sets the
     * parameter, so the property reaches no agent of [goal]. Null where it names none, or only ones left out
     * anyway, or where every execution has the element, which is kept.
     */
    fun ignoredLoaders(project: MavenProject, goal: String, session: MavenSession): String? {
        val executions = executions(project, goal).filter { (it.configuration as? Xpp3Dom)?.getChild("exclClassLoaders") == null }
        val loaders = Declines.property(project, session, "jacoco.exclClassLoaders").orEmpty().split(':').map(String::trim)
            .filter { it.isNotEmpty() && it !in REFLECTION_ACCESSOR_CLASSLOADERS }
        if (executions.isEmpty() || loaders.isEmpty()) return null
        return "jacoco.exclClassLoaders (${loaders.joinToString(":")}) has no effect as a property, since yoriwake sets that parameter of " +
            "jacoco-maven-plugin's $goal: JaCoCo records the classes of these loaders. To leave them out, set <exclClassLoaders> in the " +
            "<configuration> of its execution ${executions.joinToString { it.id }}"
    }

    private fun ownIncludes(declared: Xpp3Dom?): List<String>? =
        declared?.getChild("includes")?.children?.mapNotNull { it.value?.trim() }?.filter(String::isNotEmpty)?.takeIf { it.isNotEmpty() }

    private fun set(configuration: Xpp3Dom, name: String, value: String) {
        val child = configuration.getChild(name) ?: Xpp3Dom(name).also(configuration::addChild)
        child.value = value
    }
}
