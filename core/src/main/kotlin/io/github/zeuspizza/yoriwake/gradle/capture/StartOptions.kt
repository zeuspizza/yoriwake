package io.github.zeuspizza.yoriwake.gradle.capture

import java.io.File

/**
 * Every option a test JVM starts with, in the order the JVM applies them, so a later one of two that
 * set the same thing wins: those of the environment variables the `java` launcher and the JVM read
 * them from as well as its arguments, every argument file expanded.
 */
internal object StartOptions {

    /** One option, and the environment variable that gives it; null for an argument. */
    data class Option(val text: String, val variable: String?) : java.io.Serializable {
        private companion object {
            private const val serialVersionUID = 1L
        }
    }

    fun of(arguments: List<String>, environment: Map<String, String?>, workingDir: File?): List<Option> {
        fun read(options: List<String>, variable: String?) = JvmArgFiles.expand(options, workingDir).map { Option(it, variable) }
        // The launcher and the JVM split a variable as the JVM splits an options file.
        fun variable(name: String) = read(JvmArgFiles.vmOptions(environment[name].orEmpty()), name)
        return variable("JAVA_TOOL_OPTIONS") +
            // OpenJ9's own; a HotSpot JVM ignores them, and reading them there only ever runs more.
            variable("IBM_JAVA_OPTIONS") + variable("OPENJ9_JAVA_OPTIONS") + variable("JDK_JAVA_OPTIONS") + read(arguments, null) + variable("_JAVA_OPTIONS")
    }
}
