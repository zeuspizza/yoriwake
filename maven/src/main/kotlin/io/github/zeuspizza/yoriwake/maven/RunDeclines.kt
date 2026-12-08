package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.wiring.ParallelismDetector
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import java.io.File
import java.util.Properties
import org.apache.maven.execution.MavenSession
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom

/**
 * The declines a Maven run makes for one execution from its configuration and classpath, before it
 * selects. The run, explain and the query all ask here, so an answer never names fewer tests than
 * the run runs.
 */
internal class RunDeclines(private val session: MavenSession, private val fork: Recording.ForkEnvironment) {

    /** What the declines are judged on, which the run's audit records too. */
    class Facts(val framework: String, val parallelism: String?, val agentMissing: Boolean, val fromRepository: List<MavenProject>)

    /** [failsafe] and [version] say which plugin runs the execution, whose [configuration] the POM gives. */
    fun facts(project: MavenProject, failsafe: Boolean, version: String?, configuration: Xpp3Dom, classpath: List<File>): Facts {
        // A module of this reactor that this invocation did not build comes from a repository, as
        // whatever was installed last: its bytes are not the checkout's.
        val reactor = session.allProjects.associateBy { "${it.groupId}:${it.artifactId}" }
        val built = session.projects.map { it.id }.toSet()
        return Facts(
            frameworkOf(project),
            parallelism(project, failsafe, version, configuration, classpath),
            !reachesJacoco(project, configuration),
            project.artifacts.mapNotNull { reactor["${it.groupId}:${it.artifactId}"] }.filter { it.id !in built },
        )
    }

    /**
     * The decline that holds for [facts], as its token and the console's sentence from the token on;
     * null when none does. [recordSequentially] is the module's setting, which covers in-JVM
     * parallelism on the JUnit Platform only.
     */
    fun decline(project: MavenProject, facts: Facts, recordSequentially: Boolean): Pair<String, String>? {
        if (facts.fromRepository.isNotEmpty()) {
            val token = RefusalKind.REACTOR_MODULE_FROM_REPOSITORY.token
            return token to "$token: ${facts.fromRepository.joinToString { it.artifactId }} come(s) from a repository, " +
                "not this build (add -am); every test runs, nothing is captured and the map is left as it was"
        }
        // Tests interleaved in one JVM share its one JaCoCo agent, and their coverage would blend.
        val covered = recordSequentially && facts.framework == Audit.TaskFacts.PLATFORM
        if (facts.parallelism != null && !covered) {
            val token = RefusalKind.IN_JVM_PARALLELISM.token
            return token to "$token: its tests may run concurrently in one JVM (${facts.parallelism}); every test runs " +
                "and nothing is captured" +
                if (recordSequentially) {
                    ". -D${SettingNames.RECORD_SEQUENTIALLY} covers JUnit Jupiter and Vintage on the JUnit Platform only"
                } else ""
        }
        // What reaches the JVM is the authority: an argLine that drops the JaCoCo agent's property
        // records no coverage, whatever the agent's configuration says.
        if (facts.agentMissing) {
            val token = ScopeOutcome.NotApplied.Kind.NO_JACOCO_PLUGIN.token
            return token to "$token: the JaCoCo agent does not reach the test JVM's argLine; every test runs and nothing is captured"
        }
        return null
    }

    /**
     * Where the JUnit Platform was told to run tests in parallel inside one JVM, or null: Surefire's
     * `configurationParameters` and its other `properties`, the system properties it hands the fork
     * (its `systemProperties`, the file `systemPropertiesFile` names, `systemPropertyVariables`, then
     * the command line's), the `argLine`, and a `junit-platform.properties` on the test classpath.
     */
    private fun parallelism(project: MavenProject, failsafe: Boolean, version: String?, configuration: Xpp3Dom, classpath: List<File>): String? {
        val parameters = mutableMapOf<String, String?>()
        fun read(text: String?) = text?.let { runCatching { Properties().apply { load(java.io.StringReader(it)) } }.getOrNull() }
            ?.forEach { (k, v) -> parameters[k.toString()] = v.toString() }
        val launcher = mutableListOf(configuration.getChild("configurationParameters")?.value)
        configuration.getChild("properties")?.children?.forEach { child ->
            // The `<property><name/><value/></property>` form, when the POM used it.
            val named = child.takeIf { it.name == "property" }?.getChild("name")
            val name = if (named != null) named.value?.trim() else child.name
            val value = if (named != null) child.getChild("value")?.value else child.value
            if (name == "configurationParameters") launcher += value else if (name != null) parameters[name] = value
        }
        // The fork's system properties in the order Surefire applies them, a later one winning: its
        // configuration, then the command line's -D user properties when it promotes them.
        forkSystemProperties(project, session, configuration, failsafe).forEach { parameters[it.name] = fork.valueOf(project, it) }
        if (promotesUserProperties(project, version, configuration)) {
            session.userProperties.forEach { (k, v) -> parameters[k.toString()] = v?.toString() }
        }
        // The launcher's configuration parameters outrank the JVM's system properties.
        launcher.forEach(::read)
        return ParallelismDetector.detect(parameters, Recording.arguments(resolvedArgLine(project, configuration)), classpath)
    }

    /**
     * Whether Surefire or Failsafe hands the fork the invocation's user properties: always before
     * 3.4.0, and from then unless `promoteUserPropertiesToSystemProperties` is false.
     */
    private fun promotesUserProperties(project: MavenProject, version: String?, configuration: Xpp3Dom): Boolean =
        promotesUserProperties(fork.resolved(project, configuration.getChild("promoteUserPropertiesToSystemProperties")?.value), version)

    /**
     * Whether JaCoCo's agent reaches the fork: in the argLine it will get, in the `JAVA_TOOL_OPTIONS`
     * every JVM reads, or in the `JDK_JAVA_OPTIONS` its `java` launcher reads, the expressions of
     * each resolved. JaCoCo quotes an agent path holding a space.
     */
    private fun reachesJacoco(project: MavenProject, configuration: Xpp3Dom): Boolean {
        val agent = Regex("""-javaagent:("[^"]*|\S*)(jacocoagent|org\.jacoco\.agent)""")
        val environment = listOf(toolOptionsOf(configuration), launcherOptionsOf(configuration)).mapNotNull { fork.resolved(project, it) }
        return (environment + resolvedArgLine(project, configuration)).any(agent::containsMatchIn)
    }

    /** The argLine the fork will get, its `${x}` and `@{x}` resolved as Maven and Surefire resolve them. */
    private fun resolvedArgLine(project: MavenProject, configuration: Xpp3Dom): String =
        fork.resolved(project, configuration.getChild("argLine")?.value ?: "\${argLine}").orEmpty()

    /**
     * The framework Surefire runs [project]'s tests on, as it picks a provider from the resolved test
     * classpath: the JUnit Platform when any of it is there, else TestNG, else JUnit 4.
     */
    fun frameworkOf(project: MavenProject): String {
        val artifacts = project.artifacts.map { "${it.groupId}:${it.artifactId}" }
        return when {
            artifacts.any { it.startsWith("org.junit.platform:") } -> Audit.TaskFacts.PLATFORM
            "org.testng:testng" in artifacts -> "TestNG"
            "junit:junit" in artifacts -> Audit.TaskFacts.JUNIT4
            else -> "JUnit 3 or plain test classes"
        }
    }

}
