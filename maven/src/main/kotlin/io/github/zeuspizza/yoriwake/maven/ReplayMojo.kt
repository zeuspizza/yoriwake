package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import org.apache.maven.execution.MavenSession
import org.apache.maven.project.MavenProject
import org.apache.maven.plugin.AbstractMojo
import org.apache.maven.plugin.MojoExecutionException
import org.apache.maven.plugin.MojoFailureException
import org.apache.maven.plugins.annotations.Mojo
import org.apache.maven.plugins.annotations.Parameter
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * `mvn yoriwake:replay`: what selection would have done on this repository's last commits, each
 * judged against a full run of its suite, as Gradle's `yoriwakeReplay` does. The walk runs for hours
 * in a worktree outside the checkout, so it is the bundled entry jar's work, forked as its own
 * process; this goal only starts it and waits. Each commit is built by the Maven running this goal,
 * with this plugin and JaCoCo added and this checkout's yoriwake configuration.
 */
@Mojo(name = "replay", aggregator = true, requiresProject = true, threadSafe = true)
class ReplayMojo : AbstractMojo() {

    @Parameter(defaultValue = "\${session}", readonly = true, required = true)
    private lateinit var session: MavenSession

    override fun execute() {
        val asked = Asked.of(session)
        asked.refusal()?.let { throw MojoFailureException("[yoriwake] $it") }
        val exit = launch(session, asked) { log.info(it) }
        if (exit != 0) throw MojoFailureException("[yoriwake] the replay did not complete (exit $exit); its reason is printed above")
    }

    /** What one replay is asked, from the `yoriwake.replay.*` user properties. */
    internal class Asked(
        val commits: String?,
        val all: Boolean,
        val resume: Boolean,
        val keep: Boolean,
        val yes: Boolean,
        val output: String?,
        val perSetting: Boolean,
        val settings: String?,
        val buildTimeout: String?,
    ) {
        /** Why the replay does not start, before any build; null when it may. */
        fun refusal(): String? = when {
            all && commits != null -> "-D$ALL and -D$COMMITS ask for two different chains; give one of them"
            commits != null && (commits.toIntOrNull() ?: 0) < 1 -> "-D$COMMITS takes a whole number of 1 or more, not $commits"
            settings != null && !perSetting -> "-D$SETTINGS picks settings for -D$PER_SETTING; add -D$PER_SETTING"
            else -> null
        }

        companion object {
            fun of(session: MavenSession): Asked {
                fun value(name: String) = session.userProperties.getProperty(name)?.trim()
                fun flag(name: String) = value(name)?.let { it.isEmpty() || Settings.parseFlag("-D$name", it) } ?: false
                return Asked(
                    value(COMMITS), flag(ALL), flag(RESUME), flag(KEEP), flag(YES), value(OUTPUT)?.ifEmpty { null },
                    flag(PER_SETTING), value(SETTINGS)?.ifEmpty { null }, value(BUILD_TIMEOUT),
                )
            }
        }
    }

    internal companion object {
        const val COMMITS = "yoriwake.replay.commits"
        const val ALL = "yoriwake.replay.all"
        const val RESUME = "yoriwake.replay.resume"
        const val KEEP = "yoriwake.replay.keep"
        const val YES = "yoriwake.replay.yes"
        const val OUTPUT = "yoriwake.replay.output"
        const val PER_SETTING = "yoriwake.replay.perSetting"
        const val SETTINGS = "yoriwake.replay.settings"
        const val BUILD_TIMEOUT = "yoriwake.replay.buildTimeout"

        /** The replay's default output, under the reactor root's `target`, which `mvn clean` deletes. */
        fun defaultOutput(root: File) = File(root, "target/yoriwake-replay")

        /** The replay's output directory: the one asked for, relative to [root], else [defaultOutput]. */
        fun output(root: File, asked: Asked) = asked.output?.let { File(it).let { f -> if (f.isAbsolute) f else File(root, it) } } ?: defaultOutput(root)

        fun root(session: MavenSession): File =
            (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile

        /**
         * Every setting the replay names, with whether this reactor lets it change selection, one
         * `name \t selection|recording|listed \t judged \t reason` line each, as on Gradle; the
         * settings Maven does not have are listed with why.
         */
        fun catalogLines(session: MavenSession): List<String> {
            val projects = TestExecutions.of(session, session.allProjects).map { it.project }.distinct()
            // On only when every module with test executions turns it on: otherwise a run with it changes some.
            val alreadyOn = SettingsCatalog.ENTRIES.filter { it.judged && it.onMaven && it !in NOT_READ_ALREADY_ON }
                .filter { entry ->
                    val read = ALREADY_ON[entry] ?: error("[yoriwake] no already-on reader for ${entry.name} on Maven")
                    projects.isNotEmpty() && projects.all { read(it, session) }
                }
                .mapNotNull { it.property }.toSet()
            val facts = SettingsCatalog.BuildFacts(
                plainJUnit4 = false, isolated = SettingNames.ISOLATED_CAPTURE in alreadyOn, alreadyOn = alreadyOn,
            )
            return SettingsCatalog.replaySettings(facts).map { setting ->
                val notOnMaven = SettingsCatalog.ENTRIES.first { it.replay != null && it.replayName == setting.name }.mavenReplayNote
                listOf(
                    setting.name, setting.replay.name.lowercase(), (setting.judged && notOnMaven == null).toString(),
                    (notOnMaven ?: setting.reason.orEmpty()).replace('\t', ' ').replace('\n', ' '),
                ).joinToString("\t")
            }
        }

        /** How a module turns on each judged setting the replay can find already on, read as its runs read it. */
        internal val ALREADY_ON: Map<SettingsCatalog.Entry<*>, (MavenProject, MavenSession) -> Boolean> = mapOf(
            SettingsCatalog.narrowDependencies to { project: MavenProject, session: MavenSession -> Settings.narrowDependenciesOf(project, session) },
            SettingsCatalog.narrowLineOnlyChanges to { project: MavenProject, session: MavenSession -> Settings.narrowLineOnlyChangesOf(project, session) },
            // Read as the recording reads it: from the POM too, and `=false` is off.
            SettingsCatalog.isolatedCapture to { project: MavenProject, session: MavenSession ->
                Declines.property(project, session, SettingNames.ISOLATED_CAPTURE)
                    ?.let { it.isEmpty() || it.equals("true", ignoreCase = true) } == true
            },
        )

        /** The settings [ALREADY_ON] reads, for a test whose classpath has no Maven types. */
        internal val READ_ALREADY_ON: Set<SettingsCatalog.Entry<*>> get() = ALREADY_ON.keys

        /**
         * The judged settings Maven reads that are never reported already on: the mode is a choice
         * of each invocation, and a budget records shared on Maven.
         */
        internal val NOT_READ_ALREADY_ON: Set<SettingsCatalog.Entry<*>> = setOf(SettingsCatalog.mode, SettingsCatalog.isolatedCaptureBudget)

        /**
         * Runs the replay as the bundled jar's own process, each line it prints passed to [print],
         * and returns its exit code. `yoriwake:doctor -Dyoriwake.replay` starts it the same way.
         */
        fun launch(session: MavenSession, asked: Asked, print: (String) -> Unit): Int {
            val root = root(session)
            val home = File(root, Recording.MAPS_HOME)
            val jar = McpJar.extractTo(home) ?: throw MojoExecutionException("[yoriwake] this plugin build does not bundle the replay's jar")
            val settingsFile = File(home, "replay-settings.xml")
            ReplayWiring.writeSettings(settingsFile, session.allProjects)
            val output = output(root, asked)
            val args = buildList {
                addAll(listOf("replay", "--project", root.path, "--output", output.absolutePath, "--plugin-version", McpJar.bundledVersion()))
                asked.commits?.let { addAll(listOf("--commits", it)) }
                if (asked.all) add("--all")
                if (asked.resume) add("--resume")
                if (asked.keep) add("--keep")
                if (asked.yes) add("--yes")
                asked.buildTimeout?.let { addAll(listOf("--build-timeout", it)) }
                if (asked.perSetting) {
                    // A file, not arguments: the catalog's reasons are sentences.
                    val catalog = File(home, "replay-settings.tsv").apply { writeText(catalogLines(session).joinToString("") { "$it\n" }) }
                    addAll(listOf("--per-setting", "--catalog", catalog.path))
                    asked.settings?.let { addAll(listOf("--settings", it)) }
                    session.userProperties.getProperty(SettingNames.ISOLATED_CAPTURE_FORKS)?.let { addAll(listOf("--isolated-capture-forks", it)) }
                }
                addAll(listOf("--maven", mvn().path, "--maven-version", session.systemProperties.getProperty("maven.version") ?: "unknown"))
                addAll(listOf("--maven-settings", settingsFile.path))
                mavenArgs(session).forEach { addAll(listOf("--maven-arg", it)) }
            }
            val process = ProcessBuilder(McpJar.command(jar, args)).directory(root).redirectErrorStream(true).start()
            // A cancelled build stops the replay first, so it stops its own build and writes the step as
            // unresolved; whatever is still running after that is killed, so nothing keeps writing.
            val stop = Thread {
                val descendants = process.descendants().iterator().asSequence().toList()
                // Asked on its input, not by destroy(): on Windows that kills it before it writes the step it was in.
                runCatching { process.outputStream.apply { write("stop\n".toByteArray()); flush() } }
                if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroyForcibly()
                descendants.forEach { it.destroyForcibly() }
            }
            Runtime.getRuntime().addShutdownHook(stop)
            try {
                process.inputStream.bufferedReader().useLines { lines -> lines.forEach(print) }
                return process.waitFor()
            } catch (e: InterruptedException) {
                stop.run()
                Thread.currentThread().interrupt()
                throw MojoExecutionException("[yoriwake] the replay was cancelled", e)
            } finally {
                runCatching { Runtime.getRuntime().removeShutdownHook(stop) }
            }
        }

        /** The `mvn` of the Maven running this goal: every replayed commit builds with it. */
        private fun mvn(): File {
            val windows = File.separatorChar == '\\'
            return File(File(System.getProperty("maven.home"), "bin"), if (windows) "mvn.cmd" else "mvn")
        }

        /** What this invocation's own builds read beside the POM: its settings, local repositories, offline mode and properties. */
        private fun mavenArgs(session: MavenSession): List<String> = buildList {
            val request = session.request
            request.userSettingsFile?.takeIf(File::isFile)?.let { addAll(listOf("-s", it.path)) }
            request.globalSettingsFile?.takeIf(File::isFile)?.let { addAll(listOf("-gs", it.path)) }
            request.localRepositoryPath?.let { add("-Dmaven.repo.local=${it.path}") }
            if (request.isOffline) add("-o")
            for (name in listOf("maven.repo.local.tail", YoriwakeLifecycle.PRE_RELEASE_PROPERTY)) {
                (session.userProperties.getProperty(name) ?: session.systemProperties.getProperty(name))?.let { add("-D$name=$it") }
            }
            // The invocation's own properties (a CI-friendly revision, a setting) build every commit, as
            // they build this one; the replay's own, and the switches it sets itself, are not passed on.
            val user = session.userProperties
            user.stringPropertyNames().filter { name ->
                !name.startsWith(SettingNames.REPLAY) && !name.startsWith("yoriwake.internal.") &&
                    !name.startsWith("maven.repo.local") && name != Settings.ENABLED
            }.sorted().forEach { add("-D$it=${user.getProperty(it)}") }
        }
    }
}
