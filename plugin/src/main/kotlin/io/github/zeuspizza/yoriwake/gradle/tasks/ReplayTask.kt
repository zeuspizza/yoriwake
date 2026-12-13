package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.YoriwakeExtension
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import java.io.File
import java.util.concurrent.TimeUnit
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import org.gradle.api.tasks.options.Option
import org.gradle.api.tasks.testing.Test

/**
 * `yoriwakeReplay`: what selection would have done on this repository's last commits, each judged
 * against a full run of its suite. The walk runs for hours in a worktree outside the checkout, so it
 * is the bundled entry jar's work, forked as its own process; this task only starts it and waits.
 */
@UntrackedTask(because = "it replays history, which Gradle cannot fingerprint")
internal abstract class ReplayTask : DefaultTask() {

    @get:Input
    @get:Optional
    @get:Option(option = "commits", description = "How many of the last first-parent commits to replay (default 10)")
    abstract val commits: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "all", description = "Replays the whole first-parent history")
    abstract val all: Property<Boolean>

    @get:Input
    @get:Optional
    @get:Option(option = "resume", description = "Continues a replay that stopped, under the same conditions")
    abstract val resume: Property<Boolean>

    @get:Input
    @get:Optional
    @get:Option(option = "keep", description = "Keeps the replay's worktree when it ends")
    abstract val keep: Property<Boolean>

    @get:Input
    @get:Optional
    @get:Option(option = "yes", description = "Goes on past step 0 even when the estimate is over two hours")
    abstract val yes: Property<Boolean>

    @get:Input
    @get:Optional
    @get:Option(option = "output", description = "Writes the rows and the report here instead of build/yoriwake-replay")
    abstract val output: Property<String>

    @get:Input
    @get:Optional
    @get:Option(
        option = "build-timeout",
        description = "Minutes each replayed build may run before it is stopped as hung (default: 5 times step 0's, at least 30; 0 for no limit)",
    )
    abstract val buildTimeout: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "per-setting", description = "Also decides each commit under every opt-in setting, into one table")
    abstract val perSetting: Property<Boolean>

    @get:Input
    @get:Optional
    @get:Option(
        option = "settings",
        description = "With --per-setting, only these settings, comma-separated (isolatedCaptureBudget=<n>x for a budget)",
    )
    abstract val settings: Property<String>

    /** Every setting the replay names, with whether this build lets it change selection, as [catalogLines] writes them. */
    @get:Internal("read from the build's projects when the task runs; the task is untracked")
    abstract val catalog: org.gradle.api.provider.ListProperty<String>

    /** `-Pyoriwake.isolatedCaptureForks`, passed on to each recording a setting makes. */
    @get:Internal("passed on as it is")
    abstract val isolatedCaptureForks: Property<String>

    @get:Internal("where the jar is extracted")
    lateinit var cacheDir: File

    @get:Internal("the build's root, which the replay walks the history of")
    lateinit var rootDir: File

    @get:Internal("the default output directory")
    lateinit var defaultOutput: File

    @get:Internal("the init scripts this build was started with, which every replayed build applies too")
    var initScripts: List<String> = emptyList()

    @TaskAction
    fun replay() {
        if (settings.isPresent && !perSetting.getOrElse(false)) {
            throw GradleException("[yoriwake] --settings picks settings for --per-setting; add --per-setting")
        }
        val exit = launch(
            Launch(
                cacheDir = cacheDir, rootDir = rootDir,
                output = output.orNull?.let { File(it).absoluteFile } ?: defaultOutput,
                commits = commits.orNull, all = all.getOrElse(false), resume = resume.getOrElse(false),
                keep = keep.getOrElse(false), yes = yes.getOrElse(false), buildTimeout = buildTimeout.orNull,
                initScripts = initScripts,
                catalog = if (perSetting.getOrElse(false)) catalog.get() else null,
                settings = settings.orNull, isolatedCaptureForks = isolatedCaptureForks.orNull,
            ),
        ) { logger.lifecycle(it) }
        if (exit != 0) throw GradleException("[yoriwake] the replay did not complete (exit $exit); its reason is printed above")
    }

    /** What one replay is asked: [catalog] the per-setting catalog lines, null for a replay without `--per-setting`. */
    internal class Launch(
        val cacheDir: File,
        val rootDir: File,
        val output: File,
        val commits: String?,
        val all: Boolean = false,
        val resume: Boolean = false,
        val keep: Boolean = false,
        val yes: Boolean = false,
        val buildTimeout: String? = null,
        val initScripts: List<String> = emptyList(),
        val catalog: List<String>?,
        val settings: String? = null,
        val isolatedCaptureForks: String? = null,
    )

    internal companion object {
        const val NAME = "yoriwakeReplay"

        /** The entry jar's arguments for [launch], [catalogFile] holding its catalog lines. */
        fun arguments(launch: Launch, catalogFile: File?): List<String> = buildList {
            addAll(listOf("replay", "--project", launch.rootDir.absolutePath, "--output", launch.output.absolutePath))
            addAll(listOf("--plugin-version", McpJar.bundledVersion()))
            launch.commits?.let { addAll(listOf("--commits", it)) }
            if (launch.all) add("--all")
            if (launch.resume) add("--resume")
            if (launch.keep) add("--keep")
            if (launch.yes) add("--yes")
            launch.buildTimeout?.let { addAll(listOf("--build-timeout", it)) }
            launch.initScripts.forEach { addAll(listOf("--init-script", it)) }
            if (catalogFile != null) {
                addAll(listOf("--per-setting", "--catalog", catalogFile.absolutePath))
                launch.settings?.let { addAll(listOf("--settings", it)) }
                launch.isolatedCaptureForks?.let { addAll(listOf("--isolated-capture-forks", it)) }
            }
        }

        /**
         * Runs the replay as the bundled jar's own process, each line it prints passed to [print],
         * and returns its exit code. `yoriwakeDoctor --replay` starts it the same way.
         */
        fun launch(launch: Launch, print: (String) -> Unit): Int {
            val jar = McpJar.extractTo(launch.cacheDir)
                ?: throw GradleException("[yoriwake] this plugin build does not bundle the replay's jar")
            val catalogFile = launch.catalog?.let { lines ->
                // A file, not arguments: the catalog's reasons are sentences.
                File(launch.cacheDir, "replay-settings.tsv").also {
                    it.parentFile.mkdirs()
                    it.writeText(lines.joinToString("") { line -> "$line\n" })
                }
            }
            val java = File(File(System.getProperty("java.home"), "bin"), if (File.separatorChar == '\\') "java.exe" else "java")
            val command = listOf(java.absolutePath, "-jar", jar.absolutePath) + arguments(launch, catalogFile)
            val process = ProcessBuilder(command).directory(launch.rootDir).redirectErrorStream(true).start()
            // A cancelled build stops the replay first, so it stops its own build and writes the step as
            // unresolved; whatever is still running after that is killed, so nothing keeps writing.
            val stop = Thread {
                val descendants = process.descendants().toList()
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
                throw GradleException("[yoriwake] the replay was cancelled", e)
            } finally {
                runCatching { Runtime.getRuntime().removeShutdownHook(stop) }
            }
        }

        /** On the root project, by the init script: every replayed build applies the plugin through it. */
        fun register(root: Project, cacheDir: File) {
            root.tasks.register(NAME, ReplayTask::class.java) { task ->
                task.group = "verification"
                task.description = "Replays the last commits: what selection would have run on each, and what it would have missed"
                task.cacheDir = cacheDir
                task.rootDir = root.rootDir
                task.defaultOutput = root.layout.buildDirectory.dir("yoriwake-replay").get().asFile
                task.initScripts = root.gradle.startParameter.initScripts.map { it.absolutePath }
                task.catalog.set(root.provider { catalogLines(root) })
                task.isolatedCaptureForks.set(Settings.raw(root, SettingNames.ISOLATED_CAPTURE_FORKS))
            }
        }

        /**
         * The replay's settings for this build, one `name \t selection|recording|listed \t judged \t reason`
         * line each, from [SettingsCatalog.replaySettings]: what the build's test tasks and its own
         * settings let each change.
         */
        fun catalogLines(root: Project): List<String> {
            val settings = Settings.replayed(root)
            val projects = root.allprojects.filter { it.tasks.withType(Test::class.java).isNotEmpty() }
            val build = Build(settings, projects.map { it.extensions.findByType(YoriwakeExtension::class.java) })
            val alreadyOn = SettingsCatalog.ENTRIES.filter { it.judged && it.property != null && it !in NOT_READ_ALREADY_ON }
                .filter { entry -> (ALREADY_ON[entry] ?: error("[yoriwake] no already-on reader for ${entry.name}"))(build) }
                .mapNotNull { it.property }.toSet()
            val facts = SettingsCatalog.BuildFacts(
                plainJUnit4 = projects.any { project ->
                    project.tasks.withType(Test::class.java).any { it.options is org.gradle.api.tasks.testing.junit.JUnitOptions }
                },
                isolated = settings.isolatedCapture,
                alreadyOn = alreadyOn,
            )
            return SettingsCatalog.replaySettings(facts).map { setting ->
                listOf(
                    setting.name, setting.replay.name.lowercase(), setting.judged.toString(),
                    setting.reason.orEmpty().replace('\t', ' ').replace('\n', ' '),
                ).joinToString("\t")
            }
        }

        /** The flags of the builds the replay runs, and the extension of each project with tests. */
        internal class Build(val settings: Settings, val extensions: List<YoriwakeExtension?>) {
            // On only when every project with tests turns it on: otherwise a run with it changes some.
            fun everywhere(flag: Boolean?, extension: (YoriwakeExtension) -> Boolean): Boolean =
                flag ?: (extensions.isNotEmpty() && extensions.all { it != null && extension(it) })
        }

        /** How a build turns on each judged setting the replay can find already on, read as its runs read it. */
        internal val ALREADY_ON: Map<SettingsCatalog.Entry<*>, (Build) -> Boolean> = mapOf(
            SettingsCatalog.isolatedCapture to { build: Build -> build.settings.isolatedCapture },
            SettingsCatalog.isolatedCaptureBudget to { build: Build -> build.settings.isolatedCaptureBudget != null },
            SettingsCatalog.narrowPlainRunners to { build: Build ->
                build.everywhere(build.settings.narrowPlainRunners) { it.narrowPlainRunners.getOrElse(false) }
            },
            SettingsCatalog.narrowDependencies to { build: Build ->
                build.everywhere(build.settings.narrowDependencies) { it.narrowDependencies.getOrElse(false) }
            },
            SettingsCatalog.narrowLineOnlyChanges to { build: Build ->
                build.everywhere(build.settings.narrowLineOnlyChanges) { it.narrowLineOnlyChanges.getOrElse(false) }
            },
        )

        /** The judged settings never reported already on: the mode is a choice of each invocation. */
        internal val NOT_READ_ALREADY_ON: Set<SettingsCatalog.Entry<*>> = setOf(SettingsCatalog.mode)
    }
}
