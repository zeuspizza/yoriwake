package io.github.zeuspizza.yoriwake.gradle.wiring

import java.io.File

/**
 * Extracts the bundled agent jar so it can be put on a test runtime classpath.
 *
 * Bundled rather than resolved: agent and plugin share a record format, and shipping them together
 * keeps a host from pinning a mismatched agent version.
 */
internal object AgentJar {

    const val RESOURCE = "yoriwake-agent.jar"

    /** Kept out of the map root so a listing there contains maps and nothing else. */
    const val DIRECTORY = "yoriwake-agent"

    /** Whether this plugin build carries an agent at all, asked without touching the file system. */
    fun isBundled(): Boolean = javaClass.classLoader.getResource(RESOURCE) != null

    /**
     * Where the agent will be, without touching the file system: reading or creating this path at
     * configuration makes the configuration cache record the jar as absent and discard the entry.
     */
    fun locationIn(cacheDir: File): File = File(cacheDir, RESOURCE)

    /** [locationIn] the plugin's own directory of a build's project cache directory. */
    fun locationUnder(projectCacheDir: File): File = locationIn(File(projectCacheDir, DIRECTORY))

    /**
     * The `-javaagent` argument that attaches [agent]: what the plugin adds, and what the
     * configuration digest leaves out wherever it is read.
     */
    fun argument(agent: File): String = "-javaagent:" + agent.absolutePath

    /** The bundled agent, unpacked once: every test task of every build compares the file in place with it. */
    private val bundled: ByteArray? by lazy {
        javaClass.classLoader.getResourceAsStream(RESOURCE)?.use { it.readBytes() }
    }

    /** Writes the bundled agent to [cacheDir] and returns it, or null when it is not bundled. */
    fun extractTo(cacheDir: File): File? = bundled?.let { extractTo(cacheDir, it) }

    /**
     * Writes [bytes] as the jar in [cacheDir], only when the file holds other bytes, so the test task's
     * classpath input stays up to date. Replaced whole: the test tasks of every module share the file,
     * and one may be starting its test JVM on it.
     */
    internal fun extractTo(cacheDir: File, bytes: ByteArray): File {
        val target = locationIn(cacheDir)
        oneAtATime(target) { putInPlace(target, bytes) }
        return target
    }

    private fun putInPlace(target: File, bytes: ByteArray) {
        if (!target.isFile || target.length() != bytes.size.toLong() || !target.readBytes().contentEquals(bytes)) {
            replaceWhole(target, bytes)
        }
    }
}

/** The plugin's own agent jar, which holds the tags' strings as constants and so is no evidence of one. */
internal fun isAgentJar(file: File): Boolean = file.name == AgentJar.RESOURCE && file.parentFile?.name == AgentJar.DIRECTORY
