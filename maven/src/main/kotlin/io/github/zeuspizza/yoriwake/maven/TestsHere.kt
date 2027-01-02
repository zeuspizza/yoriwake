package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.report.Audit
import org.apache.maven.execution.MavenSession
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom
import java.io.File

/**
 * Whether an execution has any test, so that one without (a packaging module, an integration-test
 * execution bound for every module) is not reported as one whose recording failed. Never answers
 * that it has none where that cannot be told.
 *
 * [value] is the text of a parameter of the execution's configuration, [lists] whether it holds
 * elements, [property] a property as Maven resolves a parameter's default.
 */
internal class TestsHere(
    private val testOutput: File,
    private val buildDirectory: File,
    private val basedir: File,
    private val value: (String) -> String?,
    private val lists: (String) -> Boolean,
    private val property: (String) -> String?,
) {
    /** Where the execution takes its test classes from; null where it cannot be told, or is not only there. */
    private val classes: File? = run {
        // Tests taken from a dependency's jar, or named by a TestNG suite file.
        if (ELSEWHERE.any { (name, user) -> sets(name) || !property(user).isNullOrBlank() }) return@run null
        val configured = value("testClassesDirectory")?.trim()?.takeUnless { it.isEmpty() || it == DEFAULT_CLASSES }
        if (configured == null) testOutput else ReplayTrial.reportsDirectory(configured, buildDirectory, basedir, property)
    }

    /** Whether the execution has no compiled test class: none in its test classes directory, and none named elsewhere. */
    fun noneCompiled(): Boolean = classes?.let { Audit.TaskFacts.noTestClasses(listOf(it)) } == true

    /** Whether a class was compiled after [since] was written, so that what it says of the tests may be out of date. */
    fun compiledAfter(since: File): Boolean =
        classes?.walkTopDown()?.any { it.isFile && it.lastModified() > since.lastModified() } == true

    /**
     * As [noneCompiled] before anything was compiled: there is no test source either, in [roots], nor
     * in `src/test`, where another language's plugin finds its own.
     */
    fun noneWritten(roots: List<File>): Boolean = noneCompiled() &&
        (roots + File("src/test")).map { if (it.isAbsolute) it else File(basedir, it.path) }.none { root -> root.walkTopDown().any(File::isFile) }

    /** The test reports in [reports] now, to tell later whether a run wrote any; null where the configuration turns them off. */
    fun reportsNow(reports: File?, reporterOff: Boolean = false): Map<String, Pair<Long, Long>>? {
        val off = reporterOff || listOf(value("disableXmlReport"), property("disableXmlReport")).any { it?.trim().toBoolean() }
        if (reports == null || off) return null
        // A test JVM that crashed before its first test leaves a dump and no report: that is no run without tests.
        return reports.listFiles { file -> file.name.startsWith("TEST-") && file.name.endsWith(".xml") || ".dump" in file.name }.orEmpty()
            .associate { it.name to (it.lastModified() to it.length()) }
    }

    private fun sets(name: String): Boolean =
        lists(name) || value(name)?.trim().orEmpty().let { it.isNotEmpty() && !it.startsWith("\${") }

    private companion object {
        const val DEFAULT_CLASSES = "\${project.build.testOutputDirectory}"
        val ELSEWHERE = listOf("dependenciesToScan" to "dependenciesToScan", "suiteXmlFiles" to "surefire.suiteXmlFiles")
    }
}

/** [TestsHere] for an execution of [project] with [configuration]. */
internal fun testsHere(project: MavenProject, session: MavenSession, configuration: Xpp3Dom?) = TestsHere(
    File(project.build.testOutputDirectory), File(project.build.directory), project.basedir,
    { configuration?.getChild(it)?.value }, { (configuration?.getChild(it)?.childCount ?: 0) > 0 }, { Declines.property(project, session, it) },
)

/** Whether the module has no test, compiled or not, asked before a build compiled any. */
internal fun noTestsWritten(project: MavenProject, session: MavenSession, configuration: Xpp3Dom): Boolean {
    // The Kotlin, Groovy and Scala plugins compile tests from directories their own configuration names.
    val otherLanguage = project.buildPlugins.orEmpty().any { plugin ->
        (listOf(plugin.configuration) + plugin.executions.map { it.configuration }).filterIsInstance<Xpp3Dom>()
            .any { config -> listOf("sourceDirs", "testSources", "testSourceDir").any { config.getChild(it) != null } }
    }
    return !otherLanguage && testsHere(project, session, configuration)
        .noneWritten(project.testCompileSourceRoots.orEmpty().map(::File) + configuredCompileRoots(project, session))
}

/**
 * As [noTestsWritten], of a build that compiled its tests: a directory another language's plugin names
 * for them holds no file either. False where one cannot be told.
 */
internal fun noTestSources(project: MavenProject, session: MavenSession, configuration: Xpp3Dom): Boolean {
    val named = project.buildPlugins.orEmpty().flatMap { plugin -> listOf(plugin.configuration) + plugin.executions.map { it.configuration } }
        .filterIsInstance<Xpp3Dom>().flatMap { config -> listOf("sourceDirs", "testSources", "testSourceDir").mapNotNull(config::getChild) }
    // A set of files with patterns (`testSources`) says where by an element of its own.
    if (named.any { it.name == "testSources" }) return false
    val main = project.compileSourceRoots.orEmpty().map { File(it).absoluteFile.normalize() } + File(project.basedir, "src/main").absoluteFile.normalize()
    val directories = named.flatMap { if (it.childCount == 0) listOf(it.value) else it.children.map(Xpp3Dom::getValue) }
        .map { value -> value?.trim()?.takeUnless { it.isEmpty() || "\${" in it }?.let(::File) ?: return false }
        .map { (if (it.isAbsolute) it else File(project.basedir, it.path)).normalize() }
        .filterNot { dir -> main.any { dir == it || dir.startsWith(it) } }
    return testsHere(project, session, configuration).noneWritten(project.testCompileSourceRoots.orEmpty().map(::File) + configuredCompileRoots(project, session) + directories)
}

/** [TestsHere.reportsNow], where the configuration's own reporter does not turn the XML reports off. */
internal fun reportsNow(project: MavenProject, session: MavenSession, configuration: Xpp3Dom?, reports: File?) =
    testsHere(project, session, configuration)
        .reportsNow(reports, configuration?.getChild("statelessTestsetReporter")?.getChild("disable")?.value?.trim().toBoolean())
