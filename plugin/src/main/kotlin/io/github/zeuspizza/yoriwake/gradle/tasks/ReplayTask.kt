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
        val jar = McpJar.extractTo(cacheDir)
            ?: throw GradleException("[yoriwake] this plugin build does not bundle the replay's jar")
        val java = File(File(System.getProperty("java.home"), "bin"), if (File.separatorChar == '\\') "java.exe" else "java")
        val command = mutableListOf(
            java.absolutePath, "-jar", jar.absolutePath, "replay",
            "--project", rootDir.absolutePath,
            "--output", output.orNull?.let { File(it).absoluteFile.path } ?: defaultOutput.absolutePath,
            "--plugin-version", McpJar.bundledVersion(),
        )
        commits.orNull?.let { command += listOf("--commits", it) }
        if (all.getOrElse(false)) command += "--all"
        if (resume.getOrElse(false)) command += "--resume"
        if (keep.getOrElse(false)) command += "--keep"
        if (yes.getOrElse(false)) command += "--yes"
        initScripts.forEach { command += listOf("--init-script", it) }
        if (perSetting.getOrElse(false)) {
            // A file, not arguments: the catalog's reasons are sentences.
            val file = File(cacheDir, "replay-settings.tsv")
            file.parentFile.mkdirs()
            file.writeText(catalog.get().joinToString("") { "$it\n" })
            command += listOf("--per-setting", "--catalog", file.absolutePath)
            settings.orNull?.let { command += listOf("--settings", it) }
            isolatedCaptureForks.orNull?.let { command += listOf("--isolated-capture-forks", it) }
        } else if (settings.isPresent) {
            throw GradleException("[yoriwake] --settings picks settings for --per-setting; add --per-setting")
        }
        val process = ProcessBuilder(command).directory(rootDir).redirectErrorStream(true).start()
        // A cancelled build stops the replay first, so it stops its own build and writes the step as
        // unresolved; whatever is still running after that is killed, so nothing keeps writing.
        val stop = Thread {
            val descendants = process.descendants().toList()
            process.destroy()
            if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroyForcibly()
            descendants.forEach { it.destroyForcibly() }
        }
        Runtime.getRuntime().addShutdownHook(stop)
        try {
            process.outputStream.close()
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { logger.lifecycle(it) } }
            val exit = process.waitFor()
            if (exit != 0) throw GradleException("[yoriwake] the replay did not complete (exit $exit); its reason is printed above")
        } catch (e: InterruptedException) {
            stop.run()
            Thread.currentThread().interrupt()
            throw GradleException("[yoriwake] the replay was cancelled", e)
        } finally {
            runCatching { Runtime.getRuntime().removeShutdownHook(stop) }
        }
    }

    internal companion object {
        const val NAME = "yoriwakeReplay"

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
                task.isolatedCaptureForks.set(root.providers.gradleProperty(SettingNames.ISOLATED_CAPTURE_FORKS))
            }
        }

        /**
         * The replay's settings for this build, one `name \t selection|recording|listed \t judged \t reason`
         * line each, from [SettingsCatalog.replaySettings]: what the build's test tasks and its own
         * settings let each change.
         */
        fun catalogLines(root: Project): List<String> {
            // As the replayed builds see the build, which never get this command's own -P flags: a flag
            // passed there reads as its gradle.properties value, if any.
            val passed = root.gradle.startParameter.projectProperties
            val file = java.util.Properties().apply {
                root.file("gradle.properties").takeIf { it.isFile }?.reader()?.use { load(it) }
            }
            val settings = Settings({ key -> if (key in passed) file.getProperty(key) else root.providers.gradleProperty(key).orNull }) { null }
            val projects = root.allprojects.filter { it.tasks.withType(Test::class.java).isNotEmpty() }
            val extensions = projects.map { it.extensions.findByType(YoriwakeExtension::class.java) }
            // On only when every project with tests turns it on: otherwise a run with it changes some.
            fun everywhere(flag: Boolean?, extension: (YoriwakeExtension) -> Boolean): Boolean =
                flag ?: (extensions.isNotEmpty() && extensions.all { it != null && extension(it) })
            val alreadyOn = buildSet {
                if (everywhere(settings.narrowPlainRunners) { it.narrowPlainRunners.getOrElse(false) }) add(SettingsCatalog.NARROW_PLAIN_RUNNERS)
                if (everywhere(settings.narrowDependencies) { it.narrowDependencies.getOrElse(false) }) add(SettingNames.NARROW_DEPENDENCIES)
                if (everywhere(settings.narrowLineOnlyChanges) { it.narrowLineOnlyChanges.getOrElse(false) }) {
                    add(SettingNames.NARROW_LINE_ONLY_CHANGES)
                }
                if (settings.isolatedCapture) add(SettingNames.ISOLATED_CAPTURE)
                if (settings.isolatedCaptureBudget != null) add(SettingNames.ISOLATED_CAPTURE_BUDGET)
            }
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
    }
}
