package io.github.zeuspizza.yoriwake.gradle.tasks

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
            }
        }
    }
}
