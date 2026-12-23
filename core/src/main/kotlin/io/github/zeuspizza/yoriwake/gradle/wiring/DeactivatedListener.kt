package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.agent.platform.ListenerSwitch
import io.github.zeuspizza.yoriwake.gradle.capture.StartOptions
import java.io.File
import java.util.Properties
import java.util.zip.ZipFile

/**
 * Whether the build switches yoriwake's JUnit Platform listener off with
 * `junit.platform.execution.listeners.deactivate`, told before the test JVM starts, as that JVM tells
 * it: a system property first, then the first `junit-platform.properties` on the classpath.
 */
internal object DeactivatedListener {

    /**
     * Where the build switches it off, or null when it does not: in [systemProperties], which the
     * host sets once the test JVM runs, in [options], what the test JVM starts with, or in a file of
     * [testRuntimeFiles].
     */
    fun source(systemProperties: Map<String, String?>, options: List<StartOptions.Option>, testRuntimeFiles: Collection<File>): String? {
        val prefix = "-D${ListenerSwitch.PARAMETER}="
        val option = options.lastOrNull { it.text.startsWith(prefix) }
        val property = systemProperties[ListenerSwitch.PARAMETER] ?: option?.text?.removePrefix(prefix)
        if (property != null) {
            val from = option?.variable?.takeIf { ListenerSwitch.PARAMETER !in systemProperties }?.let { " from $it" }.orEmpty()
            return "the system property ${ListenerSwitch.PARAMETER}=$property$from".takeIf { ListenerSwitch.matches(property) }
        }
        val (file, value) = testRuntimeFiles.firstNotNullOfOrNull(::configured) ?: return null
        return "${ListenerSwitch.PARAMETER}=$value in $file".takeIf { ListenerSwitch.matches(value) }
    }

    /** Why a selecting run under `nestedLauncherStrict` runs every test, given [source]. */
    fun reason(source: String) = "yoriwake's JUnit Platform listener is switched off ($source), so a launcher a test starts cannot be told " +
        "from the one that runs the task's tests"

    /** The configuration file of a classpath [entry] and the parameter's value there, or null when it holds no such file. */
    private fun configured(entry: File): Pair<String, String?>? = runCatching {
        when {
            entry.isDirectory -> File(entry, ListenerSwitch.CONFIG_FILE).takeIf(File::isFile)?.let { it.path to it.inputStream().use(::value) }
            entry.isFile && entry.extension == "jar" -> ZipFile(entry).use { zip ->
                zip.getEntry(ListenerSwitch.CONFIG_FILE)?.let { found ->
                    "${ListenerSwitch.CONFIG_FILE} of ${entry.name}" to zip.getInputStream(found).use(::value)
                }
            }
            else -> null
        }
    }.getOrNull()

    private fun value(stream: java.io.InputStream): String? =
        Properties().apply { load(stream) }.getProperty(ListenerSwitch.PARAMETER)
}
