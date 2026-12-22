package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import org.apache.maven.execution.ExecutionEvent
import org.apache.maven.execution.MavenSession
import org.apache.maven.model.Plugin
import org.apache.maven.model.PluginExecution
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom
import org.w3c.dom.Element
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.xml.parsers.DocumentBuilderFactory

/**
 * How a build the replay starts at an older commit differs from the user's own: the replay loads
 * this plugin through `.mvn/extensions.xml`, so a commit from before the POM declared it is
 * recorded too, under HEAD's configuration, with JaCoCo's agent added where the POM has none. It
 * reports each test execution and each test's result, which a Maven build leaves nowhere else in
 * one place, to the replay's own directory. Nothing here acts in a build the user starts.
 */
internal object ReplayWiring {

    /** Set by the replay on every build it starts, to the plugin version running the replay. */
    const val WIRING = "yoriwake.internal.replayWiring"

    /** HEAD's plugin configuration, per module, which every replayed commit is judged under. */
    const val SETTINGS = "yoriwake.internal.replaySettings"

    /** Where each build reports its test executions and their tests' results. */
    const val TRIAL = "yoriwake.internal.replayTrial"

    /** A filtered re-run: reports its tests' results and records nothing. */
    const val RERUN = "yoriwake.internal.replayRerun"

    /** Set on the repository session by the copy of the plugin that wires a replayed build, so a second copy does not. */
    const val CLAIMED = "io.github.zeuspizza.yoriwake.replayClaimed"

    /** The executions file under [TRIAL]: `key \t decline kind \t detail` per test execution. */
    const val EXECUTIONS_FILE = "executions.tsv"

    /** Beside it, per execution that ran: `result \t class \t name` per test, as the Gradle trial writes them. */
    const val TESTS_SUFFIX = ".tests"

    /** JaCoCo's version where a replayed commit's POM declares none: the one this plugin decodes with. */
    const val JACOCO_VERSION = "0.8.12"

    private const val INJECTED_EXECUTION = "yoriwake-replay-prepare-agent"

    fun active(session: MavenSession): Boolean = property(session, WIRING) != null

    /** Whether this copy of the plugin is the replay's own, which alone wires a replayed build. */
    fun ours(session: MavenSession): Boolean = property(session, WIRING) == McpJar.bundledVersion()

    /**
     * Whether [path], untracked and as git names it, is the `.mvn/extensions.xml` the replay wrote at
     * [root] to load this plugin: no commit's change, and it would run everything at each of them.
     * One a commit tracks is hidden by the replay itself (`MavenBuild.checkedOut`).
     */
    fun wroteExtensions(session: MavenSession, root: File, path: String): Boolean =
        active(session) && ReplayTrial.isExtensionsFile(root, path)

    fun rerun(session: MavenSession): Boolean = property(session, RERUN) == "true"

    fun property(session: MavenSession, name: String): String? =
        session.userProperties.getProperty(name) ?: session.systemProperties.getProperty(name)

    /** The directory [TRIAL] names, or null outside a replay. */
    fun trialDir(session: MavenSession): File? = if (active(session)) property(session, TRIAL)?.let(::File) else null

    private val parsed = ConcurrentHashMap<String, Map<String, Xpp3Dom>>()

    /**
     * [project]'s plugin `<configuration>` as HEAD's POM gave it, while a replay builds an older
     * commit: an empty one for a module HEAD declares the plugin in without configuring it, null for
     * a module HEAD does not declare it in.
     */
    fun configuration(session: MavenSession, project: MavenProject): Xpp3Dom? {
        val path = property(session, SETTINGS) ?: return null
        val modules = parsed.computeIfAbsent(path) { read(File(it)) }
        return modules["${project.groupId}:${project.artifactId}"]?.let(::Xpp3Dom)
    }

    /** Writes each of [projects]' plugin configuration to [file], as [configuration] reads it back. */
    fun writeSettings(file: File, projects: List<MavenProject>) {
        val root = Xpp3Dom("replaySettings")
        for (project in projects) {
            val plugin = project.getPlugin(Settings.PLUGIN_KEY) ?: continue
            root.addChild(
                Xpp3Dom("module").apply {
                    setAttribute("id", "${project.groupId}:${project.artifactId}")
                    addChild((plugin.configuration as? Xpp3Dom)?.let(::Xpp3Dom) ?: Xpp3Dom("configuration"))
                },
            )
        }
        file.parentFile.mkdirs()
        writeAtomically(file, root.toString() + "\n")
    }

    private fun read(file: File): Map<String, Xpp3Dom> {
        val factory = DocumentBuilderFactory.newInstance().apply { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        val root = factory.newDocumentBuilder().parse(file).documentElement
        return elements(root).filter { it.tagName == "module" }.associate { module ->
            module.getAttribute("id") to (elements(module).firstOrNull { it.tagName == "configuration" }?.let(::dom) ?: Xpp3Dom("configuration"))
        }
    }

    private fun elements(parent: Element): List<Element> =
        (0 until parent.childNodes.length).map { parent.childNodes.item(it) }.filterIsInstance<Element>()

    /** [element] as Maven holds a POM's configuration; plexus-utils' own reader is not visible to a plugin's mojos. */
    private fun dom(element: Element): Xpp3Dom = Xpp3Dom(element.tagName).apply {
        val attributes = element.attributes
        (0 until attributes.length).map { attributes.item(it) }.forEach { setAttribute(it.nodeName, it.nodeValue) }
        val children = elements(element)
        if (children.isEmpty()) value = element.textContent.takeIf(String::isNotEmpty) else children.forEach { addChild(dom(it)) }
    }

    /**
     * Adds JaCoCo's `prepare-agent` to [project] when the POM gives its tests no agent, at the
     * version this plugin decodes with, so a commit from before the build adopted yoriwake still
     * records. Failsafe takes the same agent when the build has no integration goal.
     */
    fun addJacoco(project: MavenProject) {
        if (JacocoAdoption.executions(project, JacocoAdoption.PREPARE_AGENT).isNotEmpty() ||
            JacocoAdoption.executions(project, JacocoAdoption.PREPARE_AGENT_INTEGRATION).isNotEmpty()
        ) return
        val build = project.build ?: return
        val existing = build.plugins.firstOrNull { it.key == JacocoAdoption.JACOCO }
        val plugin = existing ?: Plugin().apply {
            groupId = "org.jacoco"
            artifactId = "jacoco-maven-plugin"
            version = JACOCO_VERSION
        }
        plugin.addExecution(
            PluginExecution().apply {
                id = INJECTED_EXECUTION
                phase = "initialize"
                addGoal(JacocoAdoption.PREPARE_AGENT)
            },
        )
        if (existing == null) build.addPlugin(plugin)
        build.flushPluginMap()
        plugin.flushExecutionMap()
    }

    /** Writes every test execution of the reactor, each with why it is declined, for the replay to read. */
    fun writeExecutions(session: MavenSession, wired: Map<String, ScopeOutcome>) {
        val dir = trialDir(session) ?: return
        val lines = TestExecutions.of(session).joinToString("") { found ->
            val outcome = wired[found.key] as? ScopeOutcome.NotApplied
            "${found.key}\t${outcome?.kind?.token.orEmpty()}\t${outcome?.detail.orEmpty().replace('\t', ' ').replace('\n', ' ')}\n"
        }
        dir.mkdirs()
        writeAtomically(File(dir, EXECUTIONS_FILE), lines)
    }
}

/**
 * During a replayed build, each test execution's results as its reports give them, written for the
 * replay to read: a filtered re-run leaves them nowhere else, and the map keeps a failure it saw before.
 */
internal class ReplayTrial(private val dir: File) : ChainedListener.Hooks {

    private val started = ConcurrentHashMap<String, Long>()

    override fun started(event: ExecutionEvent) {
        val execution = event.mojoExecution ?: return
        if (!isTest(execution.artifactId, execution.goal)) return
        val key = Recording.keyOf(event.project, execution)
        started[key] = System.currentTimeMillis()
        File(dir, MapLocation.sanitize(key) + ReplayWiring.TESTS_SUFFIX).delete()
    }

    override fun ended(event: ExecutionEvent, succeeded: Boolean) {
        val execution = event.mojoExecution ?: return
        val key = Recording.keyOf(event.project, execution)
        val since = started.remove(key) ?: return
        val asked = (execution.configuration as? Xpp3Dom)?.getChild("reportsDirectory")?.value
        val project = event.project
        val configured = asked?.let { reportsDirectory(it, File(project.build.directory), project.basedir) { name -> project.properties.getProperty(name) } }
        // A reports directory it cannot resolve leaves no results: an empty list would read as no test run.
        if (asked != null && configured == null) return
        val reports = configured ?: File(
            event.project.build.directory,
            if (execution.artifactId == Recording.FAILSAFE) "failsafe-reports" else "surefire-reports",
        )
        runCatching {
            dir.mkdirs()
            writeAtomically(File(dir, MapLocation.sanitize(key) + ReplayWiring.TESTS_SUFFIX), testLines(reports, since).joinToString("") { "$it\n" })
        }
    }

    companion object {
        /**
         * A configured directory (`reportsDirectory`, `testClassesDirectory`) with the project's own
         * expressions resolved, relative to its base directory; null when it names another
         * expression, whose value cannot be told here.
         */
        fun reportsDirectory(value: String, buildDirectory: File, basedir: File, property: (String) -> String?): File? {
            var unknown = false
            val resolved = resolveExpressions(value) { name ->
                when (name) {
                    "project.build.directory" -> buildDirectory.path
                    "basedir", "project.basedir" -> basedir.path
                    else -> property(name).also { if (it == null) unknown = true }
                }
            } ?: return null
            if (unknown) return null
            return File(resolved).let { if (it.isAbsolute) it else File(basedir, resolved) }
        }

        private const val EXTENSIONS = ".mvn/extensions.xml"

        /** Whether [path], relative to [root] or to a repository it lies below, is [root]'s extensions file. */
        fun isExtensionsFile(root: File, path: String): Boolean =
            path.endsWith(EXTENSIONS) && File(root, EXTENSIONS).invariantSeparatorsPath.endsWith("/$path")

        fun isTest(artifactId: String, goal: String) =
            (artifactId == Recording.SUREFIRE && goal == "test") || (artifactId == Recording.FAILSAFE && goal == "integration-test")

        /**
         * `SUCCESS|FAILURE|SKIPPED \t class \t name` for each test case of the JUnit XML reports in
         * [reports] written since [since], so a deleted test's old report is never read.
         */
        fun testLines(reports: File, since: Long): List<String> {
            // File times may be kept to the second: a report from the same second counts.
            val from = since / 1000 * 1000
            val files = reports.listFiles { f -> f.name.startsWith("TEST-") && f.name.endsWith(".xml") && f.lastModified() >= from }
                ?.sortedBy { it.name }.orEmpty()
            val factory = DocumentBuilderFactory.newInstance().apply {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                isNamespaceAware = false
            }
            return files.flatMap { file ->
                runCatching {
                    val cases = factory.newDocumentBuilder().parse(file).getElementsByTagName("testcase")
                    (0 until cases.length).map { i ->
                        val case = cases.item(i) as Element
                        fun has(tag: String) = case.getElementsByTagName(tag).length > 0
                        val result = when {
                            has("failure") || has("error") -> "FAILURE"
                            has("skipped") -> "SKIPPED"
                            else -> "SUCCESS"
                        }
                        val name = case.getAttribute("name").replace('\t', ' ').replace('\n', ' ')
                        "$result\t${case.getAttribute("classname")}\t$name"
                    }
                }.getOrDefault(emptyList())
            }
        }
    }
}
