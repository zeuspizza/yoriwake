package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import org.apache.maven.artifact.versioning.ComparableVersion
import org.apache.maven.execution.MavenSession
import org.apache.maven.model.Plugin
import org.apache.maven.model.PluginExecution
import org.apache.maven.plugin.MojoExecution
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

    /** The execution that adds JaCoCo's agent to a module whose POM gives it none; see [AddedAgent]. */
    private const val ADDED_EXECUTION = "yoriwake-prepare-agent"

    /**
     * JaCoCo's version where the POM manages none: the one yoriwake attaches on Gradle in place of an
     * older default, whose data it is known to read. A row of jacoco-java-support.tsv must name it.
     */
    const val ADDED_VERSION = "0.8.15"

    /** The first JaCoCo whose agent starts in a JVM of any newer Java; an older one ends the JVM before its first test. */
    val OLDEST_ADDED = ComparableVersion("0.8.3")

    /** JaCoCo's default `exclclassloader`, which naming any loader replaces. */
    private const val DEFAULT_EXCLUDED_LOADER = "sun.reflect.DelegatingClassLoader"
    private val REFLECTION_ACCESSOR_CLASSLOADERS = listOf(DEFAULT_EXCLUDED_LOADER, "jdk.internal.reflect.DelegatingClassLoader")

    /**
     * The executions of [goal] in [project], with their configuration as the POM merged it; one
     * bound to phase `none` never runs.
     */
    fun executions(project: MavenProject, goal: String): List<PluginExecution> =
        project.getPlugin(JACOCO)?.executions.orEmpty().filter { goal in it.goals && it.phase != "none" }

    /** Whether yoriwake added [project]'s agent, which its POM does not ask for. */
    fun isAdded(project: MavenProject): Boolean = executions(project, PREPARE_AGENT).any { it.id == ADDED_EXECUTION }

    /** Whether [execution] is the one that hands the added agent over. */
    fun isAdded(execution: MojoExecution): Boolean =
        execution.executionId == ADDED_EXECUTION && "${execution.groupId}:${execution.artifactId}" == JACOCO

    /** The version an added agent has: the one the POM manages, which is how a build picks another. */
    fun addedVersion(project: MavenProject): String = managed(project)?.version ?: ADDED_VERSION

    /** What the POM manages of the plugin's configuration, as Maven gives it to a module that declares the plugin. */
    fun managedConfiguration(project: MavenProject): Xpp3Dom? = managed(project)?.configuration as? Xpp3Dom

    private fun managed(project: MavenProject): Plugin? = project.build?.pluginManagement?.plugins.orEmpty().firstOrNull { it.key == JACOCO }

    /**
     * Adds a `prepare-agent` execution to [project]. Its agent writes no file: yoriwake reads the
     * coverage in the test JVM.
     */
    fun addAgent(project: MavenProject, session: MavenSession, added: String = addedVersion(project)) {
        val build = project.build ?: return
        val existing = build.plugins.firstOrNull { it.key == JACOCO }
        val plugin = existing ?: Plugin().apply {
            groupId = JACOCO.substringBefore(':')
            artifactId = JACOCO.substringAfter(':')
            version = added
        }
        plugin.addExecution(
            PluginExecution().apply {
                id = ADDED_EXECUTION
                phase = "initialize"
                addGoal(PREPARE_AGENT)
                configuration = (managedConfiguration(project)?.takeIf { existing == null }?.let(::Xpp3Dom) ?: Xpp3Dom("configuration")).also { configuration ->
                    set(configuration, "output", "none")
                    // As an element, which [scope] adds to: it replaces what the property alone names.
                    if (configuration.getChild("exclClassLoaders") == null) {
                        Declines.property(project, session, "jacoco.exclClassLoaders")?.let { set(configuration, "exclClassLoaders", it) }
                    }
                }
            },
        )
        if (existing == null) build.addPlugin(plugin)
        build.flushPluginMap()
        plugin.flushExecutionMap()
    }

    /**
     * Whether [project]'s agent for [goal] can reach a test JVM at all, as a decline; null when it
     * can. Asked before anything is changed.
     */
    fun decline(project: MavenProject, goal: String, session: MavenSession): ScopeOutcome.NotApplied? {
        AddedAgent.declineOf(project, session)?.let { return it }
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
