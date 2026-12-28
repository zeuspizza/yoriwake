package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.wiring.DeactivatedListener
import io.github.zeuspizza.yoriwake.gradle.wiring.ParallelismDetector
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import java.io.File
import java.util.Properties
import org.apache.maven.artifact.versioning.ComparableVersion
import org.apache.maven.execution.MavenSession
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom

/**
 * The declines a Maven run makes for one execution from its configuration and classpath, before it
 * selects. The run, explain and the query all ask here, so an answer never names fewer tests than
 * the run runs.
 */
internal class RunDeclines(private val session: MavenSession, private val fork: Recording.ForkEnvironment) {

    /**
     * What the declines are judged on, which the run's audit records too. [junit4Provider] is the
     * Surefire provider that runs a plain JUnit 4 execution, null on any other framework;
     * [namedJUnit4Provider] the JUnit 4 provider the POM names, whatever the framework.
     */
    data class Facts(
        val framework: String,
        val parallelism: String?,
        val agentMissing: Boolean,
        val fromRepository: List<MavenProject>,
        val junit4Provider: String? = null,
        val namedJUnit4Provider: String? = null,
        /** Whether the POM's own `<argLine>` leaves out the property JaCoCo's `prepare-agent` sets. */
        val ownArgLine: Boolean = false,
        /** Whether the agent is one yoriwake added, to a build that did not ask for JaCoCo. */
        val agentAdded: Boolean = false,
        /** The Java its test JVM runs; null when it cannot be told, which counts in the run alone: a goal chooses a toolchain there. */
        val testJava: Int? = TestJvm.OLDEST,
    ) {
        /**
         * Whether the JUnit Platform runs the tests: from Surefire 3.6.0, or with an engine added to
         * it, plain JUnit 4's too, unless the POM names a JUnit 4 provider, which Surefire then takes.
         */
        val onPlatform get() = framework == Audit.TaskFacts.PLATFORM ||
            framework == Audit.TaskFacts.JUNIT4 && junit4Provider == null && namedJUnit4Provider == null

        /**
         * The framework the audit and the doctor name: the Platform wherever it runs the tests, plain
         * JUnit 4's included. Beside in-JVM parallelism the classpath's own stays, since
         * `recordSequentially`, which they would offer on the Platform, does not cover plain JUnit 4.
         */
        val reported get() = if (onPlatform && parallelism == null) Audit.TaskFacts.PLATFORM else framework

        /** Whether `narrowPlainRunners` can leave out classes here: Surefire's JUnit 4.7 provider filters descriptions, not runners. */
        val judgesPlainRunners get() = junit4Provider == "surefire-junit4"
    }

    /**
     * [failsafe] and [version] say which plugin runs the execution, whose [configuration] the POM
     * gives, and [providers] the plugin's own dependencies as `groupId:artifactId`, where a POM
     * names a provider or an engine. [running] says that the execution is about to start.
     */
    fun facts(
        project: MavenProject,
        failsafe: Boolean,
        version: String?,
        configuration: Xpp3Dom,
        classpath: List<File>,
        providers: List<String> = emptyList(),
        running: Boolean = false,
    ): Facts {
        // A module of this reactor that this invocation did not build comes from a repository, as
        // whatever was installed last: its bytes are not the checkout's.
        val reactor = session.allProjects.associateBy { "${it.groupId}:${it.artifactId}" }
        val built = session.projects.map { it.id }.toSet()
        val framework = frameworkOf(project)
        val named = providers.map { it.substringAfter(':') }.firstOrNull { it in Declines.JUNIT4_PROVIDERS }
        // An engine or the Platform provider among the plugin's dependencies makes Surefire pick the
        // Platform, whose listener captures; the JUnit 4 hook beside it would race it.
        val platformInPlugin = providers.any { dependency ->
            PLATFORM_GROUPS.any { dependency.startsWith("$it:") } || dependency.endsWith(":surefire-junit-platform")
        }
        return Facts(
            framework,
            parallelism(project, failsafe, version, configuration, classpath)
                ?: junit4Parallel(project, configuration).takeIf { framework == Audit.TaskFacts.JUNIT4 },
            !reachesJacoco(project, configuration),
            project.artifacts.mapNotNull { reactor["${it.groupId}:${it.artifactId}"] }.filter { it.id !in built },
            // From 3.6.0 Surefire runs plain JUnit 4 on the Vintage engine, which the Platform listener captures.
            junit4Provider = if (framework == Audit.TaskFacts.JUNIT4 && !platformInPlugin &&
                (version == null || ComparableVersion(version) < SUREFIRE_3_6)
            ) {
                named ?: junit4ProviderOf(project, configuration)
            } else null,
            namedJUnit4Provider = named,
            ownArgLine = configuration.getChild("argLine")?.value?.takeIf(String::isNotBlank)?.let { "{argLine}" !in it } == true,
            agentAdded = JacocoAdoption.isAdded(project),
            testJava = TestJvm.java(
                project, session, configuration, fork.resolved(project, configuration.getChild("jvm")?.value) ?: Declines.property(project, session, "jvm"),
            ) ?: if (running) null else TestJvm.OLDEST,
        )
    }

    companion object {
        /** What to do about an `<argLine>` that leaves out the agent yoriwake adds, which comes in [property]. */
        fun keepAddedAgent(property: String) = "Start this module's <argLine> with @{$property}, which keeps the agent yoriwake adds, and give the POM " +
            "an empty <$property></$property> property, for a build without yoriwake"

        /**
         * Surefire and Failsafe 3.6.0, below every pre-release of it: the first without JUnit 4
         * providers, and the first Failsafe whose `skipTests` reads no property.
         */
        val SUREFIRE_3_6 = ComparableVersion("3.6.0-alpha")

        /** The groups whose artifacts put the JUnit Platform on Surefire's provider path. */
        private val PLATFORM_GROUPS = listOf("org.junit.platform", "org.junit.vintage", "org.junit.jupiter")
    }

    /**
     * The provider Surefire picks for plain JUnit 4 when the POM names none: `surefire-junit47` when
     * `junit:junit` is 4.7 or later and `parallel`, `groups` or `excludedGroups` is set, as its
     * `JUnitCoreProviderInfo` decides, else `surefire-junit4`.
     */
    private fun junit4ProviderOf(project: MavenProject, configuration: Xpp3Dom): String {
        val junit = project.artifacts.firstOrNull { it.groupId == "junit" && it.artifactId == "junit" }?.version
        val core = junit != null && ComparableVersion(junit) >= ComparableVersion("4.7") &&
            listOf("parallel", "groups", "excludedGroups").any { surefireParameter(project, configuration, it) != null }
        return if (core) "surefire-junit47" else "surefire-junit4"
    }

    /**
     * Surefire's `parallel` on a plain JUnit 4 execution, which its JUnit 4.7 provider runs as
     * concurrency inside one JVM; null when it is not set.
     */
    private fun junit4Parallel(project: MavenProject, configuration: Xpp3Dom): String? =
        surefireParameter(project, configuration, "parallel")?.let { "Surefire's parallel=$it" }

    /** A Surefire parameter as the execution resolves it: its POM value, else the property of its name. */
    private fun surefireParameter(project: MavenProject, configuration: Xpp3Dom, name: String): String? =
        (configuration.getChild(name)?.value?.trim()?.takeUnless { it.isEmpty() }?.let { fork.resolved(project, it) }
            ?: Declines.property(project, session, name))?.trim()?.takeUnless { it.isEmpty() || it.contains("\${") }

    /**
     * The decline that holds for [facts], as its token and the console's sentence from the token on;
     * null when none does. [recordSequentially] is the module's setting, which covers in-JVM
     * parallelism on the JUnit Platform only.
     */
    fun decline(project: MavenProject, facts: Facts, recordSequentially: Boolean): Pair<String, String>? {
        // Surefire runs the provider the POM names; under a JUnit 4 one the Platform's listener never loads.
        if (facts.namedJUnit4Provider != null && facts.framework == Audit.TaskFacts.PLATFORM) {
            val token = ScopeOutcome.NotApplied.Kind.SUREFIRE_LEGACY_PROVIDER.token
            return token to "$token: the POM names the ${facts.namedJUnit4Provider} provider, which runs no JUnit Platform " +
                "discovery, beside the JUnit Platform on the test classpath; every test runs and nothing is captured"
        }
        if (facts.fromRepository.isNotEmpty()) {
            val token = RefusalKind.REACTOR_MODULE_FROM_REPOSITORY.token
            return token to "$token: ${facts.fromRepository.joinToString { it.artifactId }} come(s) from a repository, " +
                "not this build (add -am); every test runs, nothing is captured and the map is left as it was"
        }
        // An agent it cannot load ends the JVM before its first test.
        if (facts.testJava == null && facts.agentAdded || facts.testJava != null && facts.testJava < TestJvm.OLDEST) {
            val token = RefusalKind.TEST_JVM_UNSUPPORTED.token
            val runs = facts.testJava?.let { "its test JVM runs Java $it" } ?: "which Java its test JVM runs cannot be told"
            return token to "$token: $runs, and yoriwake's agent starts on Java ${TestJvm.OLDEST} or newer; every test runs and nothing is captured"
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
        // Nothing records these tests, so the agent yoriwake added would only slow them down.
        if (facts.agentAdded && facts.framework == Audit.TaskFacts.TESTNG) {
            val token = ScopeOutcome.NotApplied.Kind.SUREFIRE_LEGACY_PROVIDER.token
            return token to "$token: Surefire runs its TestNG tests outside the JUnit Platform, where yoriwake records none; every test runs " +
                "and nothing is captured"
        }
        // What reaches the JVM is the authority: an argLine that drops the JaCoCo agent's property
        // records no coverage, whatever the agent's configuration says.
        if (facts.agentMissing) {
            val token = ScopeOutcome.NotApplied.Kind.NO_JACOCO_PLUGIN.token
            return token to "$token: the JaCoCo agent does not reach the test JVM's argLine; every test runs and nothing is captured" +
                when {
                    !facts.ownArgLine -> ""
                    facts.agentAdded -> ". ${keepAddedAgent("argLine")}"
                    else -> ". Start this module's <argLine> with @{argLine}, which keeps the agent jacoco-maven-plugin puts there"
                }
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
        parameters += systemProperties(project, failsafe, version, configuration)
        // The launcher's configuration parameters outrank the JVM's system properties.
        launcher.forEach(::read)
        return ParallelismDetector.detect(parameters, Recording.arguments(resolvedArgLine(project, configuration)), classpath)
    }

    /**
     * The fork's system properties in the order Surefire applies them, a later one winning: its
     * configuration, then the command line's -D user properties when it promotes them.
     */
    private fun systemProperties(project: MavenProject, failsafe: Boolean, version: String?, configuration: Xpp3Dom): Map<String, String?> {
        val parameters = mutableMapOf<String, String?>()
        forkSystemProperties(project, session, configuration, failsafe).forEach { parameters[it.name] = fork.valueOf(project, it) }
        if (promotesUserProperties(project, version, configuration)) {
            session.userProperties.forEach { (k, v) -> parameters[k.toString()] = v?.toString() }
        }
        return parameters
    }

    /**
     * Where the build switches yoriwake's JUnit Platform listener off ([DeactivatedListener]), or null.
     * Surefire's `configurationParameters` are not read: the Platform takes them for the discovery
     * request, never for its listeners.
     */
    fun deactivatedListener(project: MavenProject, failsafe: Boolean, version: String?, configuration: Xpp3Dom, classpath: List<File>): String? =
        DeactivatedListener.source(
            systemProperties(project, failsafe, version, configuration),
            fork.startOptions(project, configuration, Recording.arguments(resolvedArgLine(project, configuration))), classpath,
        )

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
            "org.testng:testng" in artifacts -> Audit.TaskFacts.TESTNG
            "junit:junit" in artifacts -> Audit.TaskFacts.JUNIT4
            else -> "JUnit 3 or plain test classes"
        }
    }

}
