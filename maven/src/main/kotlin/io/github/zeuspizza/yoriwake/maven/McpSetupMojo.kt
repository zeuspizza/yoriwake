package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import org.apache.maven.execution.MavenSession
import org.apache.maven.plugin.AbstractMojo
import org.apache.maven.plugin.MojoExecutionException
import org.apache.maven.plugins.annotations.Mojo
import org.apache.maven.plugins.annotations.Parameter
import java.io.File

/**
 * `mvn yoriwake:mcp-setup`: extracts the MCP server bundled in the plugin to `.yoriwake/yoriwake-mcp/`
 * at the reactor root and prints the client configuration that starts it. The server answers which
 * tests a change needs by running `yoriwake:query` in this build.
 */
@Mojo(name = "mcp-setup", aggregator = true, requiresProject = true, threadSafe = true)
class McpSetupMojo : AbstractMojo() {

    @Parameter(defaultValue = "\${session}", readonly = true, required = true)
    private lateinit var session: MavenSession

    override fun execute() {
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val jar = McpJar.extractTo(File(root, Recording.MAPS_HOME))
            ?: throw MojoExecutionException("[yoriwake] this plugin build does not bundle the MCP server jar")
        val path = jar.relativeToOrNull(root)?.invariantSeparatorsPath ?: jar.absolutePath
        log.info(
            "[yoriwake] MCP server extracted to $path. Add it to the project's .mcp.json (Claude Code) or your " +
                "client's configuration, from the reactor root:\n" +
                """{"mcpServers": {"yoriwake": {"command": "java", "args": ["-jar", "$path", "serve"]}}}"""
        )
    }
}
