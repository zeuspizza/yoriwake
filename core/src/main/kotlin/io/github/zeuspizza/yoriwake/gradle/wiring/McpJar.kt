package io.github.zeuspizza.yoriwake.gradle.wiring

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Extracts the bundled entry jar, which a command forks as its own Java process so that a long run
 * holds no Gradle daemon or Maven session.
 *
 * Bundled in both plugins rather than published on its own, so its version is always the plugin's.
 * Extracted to a fixed path under a directory `clean` leaves alone: the project cache directory on
 * Gradle, `.yoriwake` at the reactor root on Maven.
 */
internal object McpJar {

    const val RESOURCE = "yoriwake-mcp.jar"

    const val DIRECTORY = "yoriwake-mcp"

    /** Whether this plugin build carries the jar at all, asked without touching the file system. */
    fun isBundled(): Boolean = javaClass.classLoader.getResource(RESOURCE) != null

    /**
     * The plugin's own version, as the bundled jar's manifest carries it, which is what the jar's
     * server compares an answer against; "unknown" when the jar is not bundled.
     */
    fun bundledVersion(): String = runCatching {
        javaClass.classLoader.getResourceAsStream(RESOURCE)?.use { stream ->
            java.util.jar.JarInputStream(stream).use { it.manifest?.mainAttributes?.getValue("Implementation-Version") }
        }
    }.getOrNull() ?: "unknown"

    /** Where the jar will be under [dir], without touching the file system. */
    fun locationUnder(dir: File): File = File(File(dir, DIRECTORY), RESOURCE)

    /** Writes the bundled jar under [dir] and returns it, or null when it is not bundled. */
    fun extractTo(dir: File): File? =
        javaClass.classLoader.getResourceAsStream(RESOURCE)?.use { extractTo(dir, it.readBytes()) }

    /**
     * Writes [bytes] as the jar under [dir], only when the file holds other bytes, and replaces it
     * whole: two builds of one checkout may extract at once, and a process may be running the old one.
     */
    internal fun extractTo(dir: File, bytes: ByteArray): File {
        val target = locationUnder(dir)
        if (target.isFile && target.length() == bytes.size.toLong() && Files.readAllBytes(target.toPath()).contentEquals(bytes)) return target
        target.parentFile.mkdirs()
        val partial = Files.createTempFile(target.parentFile.toPath(), target.name, ".part")
        try {
            Files.write(partial, bytes)
            Files.move(partial, target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            Files.deleteIfExists(partial)
            // On Windows a running process holds its jar open, and the file cannot be replaced.
            throw IOException("could not replace $target (on Windows, a yoriwake process still running from it holds it): ${e.message}", e)
        }
        return target
    }

    /** The command that runs [jar] with [args] on this JVM's own Java, which both plugins require to be 11 or later. */
    fun command(jar: File, args: List<String>): List<String> =
        listOf(File(System.getProperty("java.home"), "bin/java").path, "-jar", jar.absolutePath) + args
}
