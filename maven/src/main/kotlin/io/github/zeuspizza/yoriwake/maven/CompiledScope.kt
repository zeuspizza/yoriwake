package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.bytecode.InstrumentationScope
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import org.apache.maven.execution.MavenSession
import org.apache.maven.project.MavenProject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Widens the JaCoCo agent yoriwake scoped to the packages only generated sources declare. The scope
 * is derived before the build generates any, and `prepare-agent` runs before it compiles, so without
 * this their classes read as uncovered in a build that covers them.
 */
internal class CompiledScope(private val session: MavenSession) {

    /** Each module's includes as an earlier execution of it widened them: the next may share its agent. */
    private val given = ConcurrentHashMap<String, List<String>>()

    /**
     * The includes JaCoCo's agent has in the JVMs of an execution of [project] wired with [outcome],
     * whose arguments the fork's [options] name. Those yoriwake derived are widened first, to the
     * packages of [compiled]; those the build set never are. A scope that cannot be widened stays as
     * it was, and the build goes on.
     */
    fun of(
        project: MavenProject,
        outcome: ScopeOutcome,
        compiled: InstrumentationScope.Compiled,
        options: List<String?>,
        warn: (String) -> Unit,
    ): List<String> = when (outcome) {
        is ScopeOutcome.Applied -> runCatching { widen(project, outcome.patterns, compiled, options, warn) }.getOrElse {
            warn("[yoriwake] ${project.artifactId}: could not add the compiled packages to JaCoCo's scope ($it)")
            outcome.patterns
        }
        is ScopeOutcome.AdoptedFromHost -> outcome.patterns
        is ScopeOutcome.NotApplied -> emptyList()
    }

    private fun widen(
        project: MavenProject,
        derived: List<String>,
        compiled: InstrumentationScope.Compiled,
        options: List<String?>,
        warn: (String) -> Unit,
    ): List<String> {
        val widened = InstrumentationScope.widened(derived, compiled)
        val fits = widened == null || widened.sumOf { it.length + 1 } <= MAX_INCLUDES
        if (!fits) {
            warn(
                "[yoriwake] ${project.artifactId}: its compiled classes are in more packages than a command line may hold, so " +
                    "JaCoCo covers those the sources declare; name the others in <includes> on prepare-agent"
            )
        }
        // Back to the derived scope when nothing is left to add but an earlier execution widened the agent.
        val wider = widened?.takeIf { fits } ?: derived
        val known = setOfNotNull(derived, given[project.id], wider)
        if (known.size == 1) return derived
        // Only the properties the options name: another may hold an agent whose includes the build set itself.
        val rewritten = options.flatMapTo(mutableSetOf()) { namedProperties(it, project.properties::getProperty) }.mapNotNull { name ->
            val value = project.properties.getProperty(name) ?: return@mapNotNull null
            known.firstNotNullOfOrNull { replaceIncludes(value, it, wider) }?.let { name to it }
        }
        if (rewritten.isEmpty()) return derived
        rewritten.forEach { (name, value) -> project.properties.setProperty(name, value) }
        given[project.id] = wider
        return wider
    }

    /** The main classes compiled in [project] and in the reactor modules it depends on; none, with a warning, where that cannot be told. */
    fun compiled(project: MavenProject, warn: (String) -> Unit): InstrumentationScope.Compiled =
        runCatching { InstrumentationScope.compiled(outputs(project)) }.getOrElse {
            warn("[yoriwake] ${project.artifactId}: could not list its compiled packages ($it), so only those the sources declare count")
            InstrumentationScope.Compiled(emptyMap())
        }

    /** Where [project]'s own main classes are compiled, and those of the reactor modules it depends on. */
    private fun outputs(project: MavenProject): List<File> {
        val used = project.artifacts.orEmpty().mapTo(mutableSetOf()) { "${it.groupId}:${it.artifactId}:${it.baseVersion}" }
        return session.allProjects
            .filter { it.id == project.id || "${it.groupId}:${it.artifactId}:${it.version}" in used }
            .mapNotNull { it.build?.outputDirectory }.map(::File)
    }

    private companion object {
        /** Windows takes 8,191 characters for the test JVM's whole command line, and refuses to start it above. */
        const val MAX_INCLUDES = 4000
    }
}

/** JaCoCo's agent jar in a JVM argument, by its file name as `prepare-agent` resolves it. */
internal val JACOCO_AGENT_ARGUMENT = Regex("""-javaagent:.*(?:jacocoagent|org\.jacoco\.agent)[^/\\=]*\.jar=""")

/**
 * [arguments] with the `includes` of its JaCoCo agent changed from [from] to [to]; null when it
 * loads no such agent, or one with other includes.
 */
internal fun replaceIncludes(arguments: String, from: List<String>, to: List<String>): String? {
    if (!JACOCO_AGENT_ARGUMENT.containsMatchIn(arguments)) return null
    val option = Regex("""(?<=[=,]includes=)${Regex.escape(from.joinToString(":"))}(?=[,"'\s]|$)""")
    return if (option.containsMatchIn(arguments)) option.replace(arguments, Regex.escapeReplacement(to.joinToString(":"))) else null
}
