package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.report.RunStatus
import org.apache.maven.execution.MavenSession
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom

/**
 * What narrows one run beside what the POM says of the execution: tests named for it, or a filter given
 * on the command line, in `MAVEN_ARGS` or in `.mvn/maven.config`. A filter the POM sets by itself, in a
 * profile too, is the execution as the build defines it.
 */
internal object RunFilter {

    /** The parameters of Surefire and Failsafe that leave tests out, each also a property after the plugin's prefix. */
    private val PARAMETERS = listOf(
        "includes", "excludes", "includesFile", "excludesFile", "includeJUnit5Engines", "excludeJUnit5Engines", "suiteXmlFiles",
    )

    /** Those that are a property by their own name. */
    private val TAGS = listOf("groups", "excludedGroups")

    /** Where the JUnit Platform's provider reads tag filters too. */
    private const val PROPERTIES = "properties"

    private val REFERENCE = Regex("""\$\{([^}]+)}""")

    private const val DRY_RUN_PROPERTY = "junit.platform.execution.dryRun.enabled"

    /**
     * The tests named for this run, which the POM sets nowhere; [pinned] is the execution's `<test>`,
     * resolved.
     */
    fun namedTests(session: MavenSession, project: MavenProject, artifactId: String, pinned: String?): String? {
        val name = if (artifactId == Recording.FAILSAFE) "it.test" else "test"
        given(session, name)?.let { return "-D$name=$it" }
        val value = pinned?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val spelledOut = generateSequence(project) { it.parent }.mapNotNull { it.originalModel }.any { it.properties.getProperty(name)?.trim() == value } ||
            configurationsIn(project, artifactId, profiles = false).any { it.getChild("test")?.value?.trim() == value }
        return if (spelledOut) null else "<test>$value</test>, which a profile or a property sets"
    }

    /** The switches of Surefire and Failsafe that keep every test from running, each with its property. */
    private val SWITCHES = mapOf("skip" to "maven.test.skip", "skipTests" to "skipTests", "skipExec" to "maven.test.skip.exec", "skipITs" to "skipITs")

    /**
     * What switched every test of an execution off for this run, a property it was given: the switch's
     * own, or one the POM puts into it. Null when the POM alone does.
     */
    fun switchedOff(session: MavenSession, project: MavenProject, artifactId: String): String? =
        switchedOff({ given(session, it) }, session.userProperties::getProperty, configurationsIn(project, artifactId, profiles = true))

    internal fun switchedOff(given: (String) -> String?, user: (String) -> String?, written: List<Xpp3Dom>): String? {
        fun on(value: String?) = value != null && (value.isBlank() || value.trim().toBoolean())
        return (SWITCHES.values.firstOrNull { on(given(it)) } ?:
            written.flatMap { configuration -> SWITCHES.keys.flatMap { configuration.getChildren(it).asList() } }
                .flatMap(::texts).flatMap { text -> REFERENCE.findAll(text).map { it.groupValues[1].trim() } }.firstOrNull { on(user(it)) })
            ?.let { "-D$it" }
    }

    /** Null when nothing narrows it; [named] is [namedTests]', [lastFailed] whether it may run only what failed last time. */
    fun of(session: MavenSession, project: MavenProject, artifactId: String, named: String?, lastFailed: Boolean): String? =
        of(
            artifactId, named, lastFailed, { given(session, it) }, session.userProperties::getProperty,
            configurationsIn(project, artifactId, profiles = true),
        )

    internal fun of(
        artifactId: String, named: String?, lastFailed: Boolean,
        given: (String) -> String?, user: (String) -> String?,
        /** The plugin's configurations as the POMs spell them, before a property is put in. */
        written: List<Xpp3Dom>,
    ): String? {
        val prefix = if (artifactId == Recording.FAILSAFE) "failsafe" else "surefire"
        fun said(name: String, value: String?) = value?.trim()?.takeIf(String::isNotEmpty)?.let { "-D$name=$it" }
        return named
            ?: (TAGS + PARAMETERS.map { "$prefix.$it" }).firstNotNullOfOrNull { said(it, given(it)) }
            ?: written.flatMap { configuration -> (TAGS + PARAMETERS + PROPERTIES).flatMap { configuration.getChildren(it).asList() } }
                .flatMap(::texts).flatMap { text -> REFERENCE.findAll(text).map { it.groupValues[1].trim() } }
                .firstNotNullOfOrNull { said(it, user(it)) }
            ?: RunStatus.DRY_RUN.takeIf { given(DRY_RUN_PROPERTY).toBoolean() }
            ?: "runLastFailed, which may run only the tests that failed last time".takeIf { lastFailed }
    }

    private fun given(session: MavenSession, name: String) =
        session.userProperties.getProperty(name) ?: session.systemProperties.getProperty(name)

    private fun texts(node: Xpp3Dom): List<String> = listOfNotNull(node.value) + node.children.flatMap(::texts)

    /** Every configuration of the plugin in the POM and its parents, and of [profiles], active or not. */
    private fun configurationsIn(project: MavenProject, artifactId: String, profiles: Boolean): List<Xpp3Dom> =
        generateSequence(project) { it.parent }.mapNotNull { it.originalModel }.flatMap { pom ->
            listOfNotNull(pom.build) + if (profiles) pom.profiles.mapNotNull { it.build } else emptyList()
        }.flatMap { it.plugins + it.pluginManagement?.plugins.orEmpty() }.filter { it.artifactId == artifactId }
            .flatMap { plugin -> listOf(plugin.configuration) + plugin.executions.map { it.configuration } }
            .mapNotNull { it as? Xpp3Dom }.toList()
}
