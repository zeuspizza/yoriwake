package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.bytecode.ClassFileSupport
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import org.apache.maven.artifact.versioning.ComparableVersion
import org.apache.maven.execution.ExecutionEvent
import org.apache.maven.execution.MavenSession
import org.apache.maven.model.Plugin
import org.apache.maven.plugin.BuildPluginManager
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom
import java.util.concurrent.ConcurrentHashMap

/**
 * Gives JaCoCo's agent to the modules that bring no JaCoCo of their own, so that a POM adopts
 * yoriwake with its one entry. A module with a JaCoCo in any form is left as it is.
 *
 * [goals] are the invocation's; [scoped] says whether the reactor's sources gave a scope to record under.
 */
internal class AddedAgent(
    private val session: MavenSession,
    private val plugins: BuildPluginManager,
    private val goals: List<String>,
    private val scoped: Boolean,
) {
    /** The modules given an agent, by its version. */
    private val added = linkedMapOf<String, MutableList<String>>()

    /** Why each version cannot be resolved, or null when it can, by the repositories asked. */
    private val resolved = mutableMapOf<Pair<String, List<String>>, String?>()

    /**
     * Adds the agent to [project], whose test executions are [runs], each with why it is declined
     * already. Where it adds none for a reason of its own, [declineOf] gives that reason. False when
     * this build runs no test of the module: it gets no agent then, and nothing is said of it.
     */
    fun addTo(project: MavenProject, runs: List<Pair<TestExecutions.Found, ScopeOutcome.NotApplied?>>): Boolean {
        if (runs.isEmpty() || bringsJacoco(project, runs.map { it.first })) return true
        // A yoriwake goal answers for the build that does run them, and so does the answer PIT is handed.
        if (!PitestAnswer.isNamed(goals, project)) {
            if (!asksYoriwake(goals) && (!hasPhase(goals) || !reachesTests(goals) || runs.all { (found, _) -> skips(found) })) return false
        }
        val refusal = refusal(project, runs)
        if (refusal != null) {
            session.repositorySession.data.set(keyOf(project), listOf(refusal.kind.name, refusal.detail, refusal.remedy.orEmpty()).joinToString(SEPARATOR))
            return true
        }
        JacocoAdoption.addAgent(project, session)
        added.getOrPut(JacocoAdoption.addedVersion(project)) { mutableListOf() } += project.artifactId
        return true
    }

    private fun refusal(project: MavenProject, runs: List<Pair<TestExecutions.Found, ScopeOutcome.NotApplied?>>): ScopeOutcome.NotApplied? {
        val managed = JacocoAdoption.managedConfiguration(project)
        val skip = managed?.getChild("skip")?.value?.let { resolveExpressions(it) { name -> Declines.property(project, session, name) } }
            ?: Declines.property(project, session, "jacoco.skip")
        if (skip?.trim().equals("true", ignoreCase = true)) {
            return ScopeOutcome.NotApplied(
                "JaCoCo is skipped (jacoco.skip, or <skip> in <pluginManagement>), so yoriwake adds no JaCoCo agent to ${project.artifactId}",
                ScopeOutcome.NotApplied.Kind.JACOCO_DISABLED,
                "Un-skip it for the runs you want selected",
            )
        }
        // One argLine property hands the agent to every execution of the module; an in-process one reads none.
        runs.firstOrNull { (_, decline) -> decline != null && decline.kind != ScopeOutcome.NotApplied.Kind.SUREFIRE_IN_PROCESS }?.let { (found, decline) ->
            return ScopeOutcome.NotApplied(
                "the JaCoCo agent yoriwake would add also reaches ${found.name}, which is declined", requireNotNull(decline).kind,
            )
        }
        // Where every execution is declined too: each keeps its own reason, and none gets an agent.
        if (runs.none { (found, decline) -> decline == null && reaches(found) }) {
            return ScopeOutcome.NotApplied(
                "the <argLine> of ${project.artifactId} leaves out the JaCoCo agent yoriwake would add",
                ScopeOutcome.NotApplied.Kind.NO_JACOCO_PLUGIN,
                RunDeclines.keepAddedAgent(propertyOf(project, session)),
            )
        }
        if (!scoped) return JacocoAdoption.outcome(project, JacocoAdoption.PREPARE_AGENT, null) as ScopeOutcome.NotApplied
        val version = JacocoAdoption.addedVersion(project)
        if (ComparableVersion(version) < JacocoAdoption.OLDEST_ADDED) {
            return ScopeOutcome.NotApplied(
                "JaCoCo $version, which the POM of ${project.artifactId} manages, does not start in the JVM of a newer Java",
                ScopeOutcome.NotApplied.Kind.NO_JACOCO_PLUGIN,
                "A jacoco-maven-plugin <version> of ${JacocoAdoption.OLDEST_ADDED} or newer in <pluginManagement> lifts this",
            )
        }
        val newest = compiledFor(project)
        val ceiling = ClassFileSupport.jacocoJava(version)
        if (newest != null && newest > ceiling) {
            return ScopeOutcome.NotApplied(
                "${project.artifactId} is compiled for Java $newest, and JaCoCo $version, which yoriwake would add, officially instruments up to Java $ceiling",
                ScopeOutcome.NotApplied.Kind.NO_JACOCO_PLUGIN,
                "A jacoco-maven-plugin <version> in <pluginManagement> that officially supports Java $newest lifts this",
            )
        }
        return unresolved(project, version)?.let { cause ->
            ScopeOutcome.NotApplied(
                "${project.artifactId} has no JaCoCo, and yoriwake could not add ${JacocoAdoption.JACOCO}:$version: $cause",
                ScopeOutcome.NotApplied.Kind.NO_JACOCO_PLUGIN,
                "Make that plugin resolvable from the build's plugin repositories (offline: after one build online), or manage a version that is " +
                    "in <pluginManagement>",
            )
        }
    }

    /**
     * Whether [project] brings a JaCoCo of its own, which a second agent would break or blend with: the
     * plugin in its build, a JaCoCo goal typed on the command line, a dependency that instruments
     * offline, or an agent among what the test JVMs start with.
     */
    private fun bringsJacoco(project: MavenProject, runs: List<TestExecutions.Found>): Boolean =
        project.getPlugin(JacocoAdoption.JACOCO) != null ||
            goals.any(::namesJacoco) ||
            project.dependencies.orEmpty().any { namesJacoco(it.groupId) || namesJacoco(it.artifactId) } ||
            runs.any { found ->
                val configuration = found.configuration
                val lookup = { name: String -> Declines.property(project, session, name) }
                listOf(argLineOf(found), toolOptionsOf(configuration), launcherOptionsOf(configuration)).any { text ->
                    namesJacoco(text) || namedProperties(text, lookup).any { namesJacoco(lookup(it)) }
                }
            }

    private fun namesJacoco(text: String?) = text != null && "jacoco" in text.lowercase()

    /** What [found] starts its JVMs with: its `<argLine>`, or the property Surefire takes without one. */
    private fun argLineOf(found: TestExecutions.Found): String =
        found.configuration.getChild("argLine")?.value?.takeIf(String::isNotBlank) ?: "\${argLine}"

    /** Whether the arguments of [found] take the property the agent comes in. */
    private fun reaches(found: TestExecutions.Found): Boolean {
        return propertyOf(found.project, session) in namedProperties(argLineOf(found)) { Declines.property(found.project, session, it) }
    }

    private fun skips(found: TestExecutions.Found): Boolean = Recording.skipsTests(
        found.project, session, found.failsafe, found.configuration,
        // The goal's own default, which names the property before 3.6.0, is not in the model yet.
        readsSkipTests = !found.failsafe || found.configuration.getChild("skipTests") != null ||
            found.plugin.version?.let { ComparableVersion(it) < RunDeclines.SUREFIRE_3_6 } != false,
    )

    /** The newest Java the module's compiler is told to compile for, main or tests; null when it names none. */
    private fun compiledFor(project: MavenProject): Int? {
        val compiler = project.getPlugin("org.apache.maven.plugins:maven-compiler-plugin")
        val configurations = (listOf(compiler?.configuration) + compiler?.executions.orEmpty().map { it.configuration }).filterIsInstance<Xpp3Dom>()
        return listOf("release", "testRelease", "target", "testTarget").flatMap { name ->
            configurations.mapNotNull { it.getChild(name)?.value } + listOfNotNull(Declines.property(project, session, "maven.compiler.$name"))
        }.mapNotNull { value -> resolveExpressions(value) { Declines.property(project, session, it) }?.trim()?.removePrefix("1.")?.toIntOrNull() }.maxOrNull()
    }

    /**
     * Why the plugin, with what it runs on, cannot be had, or null: a build that never asked for
     * JaCoCo must not fail for want of it, as Maven would once the execution comes.
     */
    private fun unresolved(project: MavenProject, version: String): String? =
        resolved.getOrPut(version to project.remotePluginRepositories.orEmpty().map { "${it.id} ${it.url}" }) {
            val plugin = Plugin().apply {
                groupId = JacocoAdoption.JACOCO.substringBefore(':')
                artifactId = JacocoAdoption.JACOCO.substringAfter(':')
                this.version = version
            }
            // The realm is resolved from the current project's repositories.
            val current = session.currentProject
            session.currentProject = project
            try {
                plugins.getPluginRealm(session, plugins.loadPlugin(plugin, project.remotePluginRepositories, session.repositorySession))
                null
            } catch (failure: Exception) {
                (failure.message ?: failure.toString()).lineSequence().first().trim()
            } finally {
                session.currentProject = current
            }
        }

    /** What the build is told of the agents it was given; null when it was given none. */
    fun describe(): String? = added.takeIf { it.isNotEmpty() }?.entries?.joinToString("; ") { (version, modules) ->
        val named = modules.take(NAMED).joinToString() + if (modules.size > NAMED) " and ${modules.size - NAMED} more" else ""
        "no JaCoCo in $named: yoriwake adds JaCoCo $version's agent to the test JVMs it records (jacoco.skip=true leaves a module out)"
    }

    /**
     * Hands an added agent to the test JVMs yoriwake records, and to nothing else: a build that never
     * asked for JaCoCo pays for it only where it buys a map, and another plugin that starts a JVM with
     * the same property gets it as the POM has it. The executions of a module run one at a time, `-T`
     * runs modules on several threads.
     *
     * With [always], in a build that runs no test but answers for one that does, it stays in place.
     */
    class Argument(private val session: MavenSession, private val always: Boolean) : ChainedListener.Hooks {

        /** Per module, the property's text before `prepare-agent`, which quotes its arguments anew and may break them. */
        private val written = ConcurrentHashMap<String, String>()

        /** Per module, the agent's argument while it is out of the property. */
        private val withheld = ConcurrentHashMap<String, String>()

        override fun started(event: ExecutionEvent) {
            if (event.mojoExecution?.let(JacocoAdoption::isAdded) != true) return
            val text = event.project.properties.getProperty(propertyOf(event.project, session)).orEmpty()
            written[event.project.id] = splitJacocoAgent(text)?.second ?: text
        }

        override fun ended(event: ExecutionEvent, succeeded: Boolean) {
            if (event.mojoExecution?.let(JacocoAdoption::isAdded) != true) return
            val project = event.project
            val text = written.remove(project.id) ?: return
            val property = propertyOf(project, session)
            val agent = splitJacocoAgent(project.properties.getProperty(property).orEmpty())?.first ?: return
            withheld[project.id] = agent
            project.properties.setProperty(property, text)
            if (always) give(project)
        }

        /** Puts the agent in front of what the property holds. */
        fun give(project: MavenProject) {
            val agent = withheld.remove(project.id) ?: return
            val property = propertyOf(project, session)
            project.properties.setProperty(property, "$agent ${project.properties.getProperty(property).orEmpty()}".trim())
        }

        fun withhold(project: MavenProject) {
            if (!JacocoAdoption.isAdded(project)) return
            val property = propertyOf(project, session)
            val (agent, rest) = splitJacocoAgent(project.properties.getProperty(property) ?: return) ?: return
            withheld[project.id] = agent
            // Empty rather than unset: an `@{argLine}` nobody defines reaches the JVM as it is written, and fails it.
            project.properties.setProperty(property, rest)
        }
    }

    companion object {
        /** How many modules [describe] names. */
        private const val NAMED = 5

        /** The property an added `prepare-agent` sets. */
        private fun propertyOf(project: MavenProject, session: MavenSession): String =
            JacocoAdoption.managedConfiguration(project)?.getChild("propertyName")?.value ?: Declines.property(project, session, "jacoco.propertyName") ?: "argLine"

        private const val SEPARATOR = "\u0000"

        private fun keyOf(project: MavenProject) = "io.github.zeuspizza.yoriwake.noAddedAgent:${project.groupId}:${project.artifactId}"

        /**
         * Why this build gave [project] no agent, or null. Kept on the repository session as text: a
         * goal may run in another copy of the plugin than the one that wired the build.
         */
        fun declineOf(project: MavenProject, session: MavenSession): ScopeOutcome.NotApplied? {
            val (kind, detail, remedy) = (session.repositorySession.data.get(keyOf(project)) as? String ?: return null).split(SEPARATOR)
            return ScopeOutcome.NotApplied(detail, ScopeOutcome.NotApplied.Kind.valueOf(kind), remedy.ifEmpty { null })
        }
    }
}
