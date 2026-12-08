package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask

/**
 * `yoriwakeMcpSetup`: extracts the MCP server bundled in the plugin under the project cache
 * directory, which `clean` leaves alone, and prints the client configuration that starts it. The
 * server answers which tests a change needs by running `yoriwakeQuery` in this build.
 */
@UntrackedTask(because = "it writes the jar only when its bytes changed, which it checks itself")
internal abstract class McpSetupTask : DefaultTask() {

    @get:Internal("where the jar goes; the task checks the bytes itself")
    lateinit var cacheDir: File

    @get:Internal("the build's root, which the printed path is relative to")
    lateinit var rootDir: File

    @TaskAction
    fun setUp() {
        val jar = McpJar.extractTo(cacheDir)
            ?: throw GradleException("[yoriwake] this plugin build does not bundle the MCP server jar")
        val path = jar.relativeToOrNull(rootDir)?.invariantSeparatorsPath?.takeUnless { it.startsWith("..") } ?: jar.absolutePath
        logger.lifecycle(
            "[yoriwake] MCP server extracted to $path. Add it to the project's .mcp.json (Claude Code) or " +
                "your client's configuration, from the build's root:\n" + snippet(path)
        )
    }

    internal companion object {
        const val NAME = "yoriwakeMcpSetup"

        /** The client configuration that starts the server at [jar] in the directory the client starts it in. */
        fun snippet(jar: String) =
            """{"mcpServers": {"yoriwake": {"command": "java", "args": ["-jar", "$jar", "serve"]}}}"""

        /** On the root project only: one server answers for the whole build. */
        fun register(project: Project, cacheDir: File) {
            if (project.path != ":") return
            project.tasks.register(NAME, McpSetupTask::class.java) { task ->
                task.group = "help"
                task.description = "Extracts the bundled MCP server and prints its client configuration"
                task.cacheDir = cacheDir
                task.rootDir = project.rootDir
            }
        }
    }
}
