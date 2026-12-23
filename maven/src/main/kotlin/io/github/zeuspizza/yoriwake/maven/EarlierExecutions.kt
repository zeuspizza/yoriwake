package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.capture.NamedText
import org.apache.maven.execution.MavenSession
import org.apache.maven.plugin.MojoExecution
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom
import java.util.Collections
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * Per module, the plugin executions of the default lifecycle started so far, each by name with its
 * record: the plugin's version, its plugin dependencies and its configuration. A test execution's
 * record holds those started before it, so a POM edit to a plugin that runs before the tests
 * changes the record. Built before any mojo runs; `-T` starts modules on several threads, each
 * module's executions one at a time.
 */
internal class EarlierExecutions(private val session: MavenSession, private val pomTexts: PomTexts) {

    /** Each module's properties before any mojo ran: one a mojo sets at run time stays as written. */
    private val propertiesBefore = session.projects.associate { it.id to Properties().apply { putAll(it.properties) } }

    private val noted = ConcurrentHashMap<String, MutableList<Pair<String, NamedText?>>>()

    /**
     * [execution]'s name and record, or null when it is not of the default lifecycle: a mojo typed on
     * the command line, or the clean or site lifecycle, which a selecting run may add or leave out.
     * Taken before the execution runs or yoriwake wires it. JaCoCo's configuration is left out:
     * yoriwake shapes it. A record that cannot be read is null.
     */
    fun noteOf(project: MavenProject, execution: MojoExecution): Pair<String, NamedText?>? {
        val phase = execution.lifecyclePhase?.substringAfter(':') ?: return null
        if (phase in OTHER_LIFECYCLES) return null
        val name = "$PREFIX${execution.groupId}:${execution.artifactId}:${execution.goal}@${execution.executionId}"
        val properties = propertiesBefore[project.id] ?: Properties()
        return name to runCatching {
            val configuration = if (execution.groupId == JACOCO_GROUP) null else (execution.configuration as? Xpp3Dom)?.let { node ->
                // Only a test plugin's: another plugin's parameter of the same name may change what it writes.
                val asWritten = if (execution.artifactId in setOf(Recording.SUREFIRE, Recording.FAILSAFE)) BUILD_CONTROL.keys else emptySet()
                val lookup = { property: String ->
                    session.userProperties.getProperty(property) ?: session.systemProperties.getProperty(property)
                        ?: properties.getProperty(property)
                }
                Recording.ForkEnvironment.canonical(node, PomOrigins(pomTexts.of(project), lookup, properties::getProperty), asWritten) { value ->
                    // Unlike the test execution's own configuration, a name nobody set stays as written.
                    PROPERTY_EXPRESSION.replace(value) { m -> lookup(m.groupValues[1]) ?: m.value }
                }
            }
            NamedText.Builder().append(execution.version.orEmpty() + "\u0000" + dependenciesOf(execution) + "\u0000")
                .append(configuration ?: NamedText("")).build()
        }.getOrNull()
    }

    fun add(project: MavenProject, note: Pair<String, NamedText?>) {
        noted.computeIfAbsent(project.id) { Collections.synchronizedList(mutableListOf()) } += note
    }

    /** What [add] noted for [project] so far, in order. */
    fun of(project: MavenProject): List<Pair<String, NamedText?>> = noted[project.id]?.let { synchronized(it) { it.toList() } }.orEmpty()

    companion object {
        /** The name a component of an execution that ran before the test execution starts with. */
        private const val PREFIX = "mojo:"

        private const val JACOCO_GROUP = "org.jacoco"

        /** Phases of the clean and site lifecycles; Maven 4's `before:`/`after:` prefixes are dropped first. */
        private val OTHER_LIFECYCLES = setOf("pre-clean", "clean", "post-clean", "pre-site", "site", "post-site", "site-deploy")

        private val PROPERTY_EXPRESSION = Regex("""\$\{([^}]+)}""")

        /** [execution]'s plugin dependencies, sorted: coordinates, version, scope, optional and exclusions. */
        fun dependenciesOf(execution: MojoExecution): String =
            execution.plugin?.dependencies.orEmpty().map { dependency ->
                val exclusions = dependency.exclusions.orEmpty().map { "${it.groupId}:${it.artifactId}" }.sorted().joinToString("+")
                "${dependency.groupId}:${dependency.artifactId}:${dependency.type}:${dependency.classifier.orEmpty()}:" +
                    "${dependency.version}:${dependency.scope.orEmpty()}:${dependency.optional.orEmpty()}:$exclusions"
            }.sorted().joinToString(",")
    }
}
