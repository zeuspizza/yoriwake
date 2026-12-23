package io.github.zeuspizza.yoriwake.gradle.change

import java.io.File
import java.util.jar.JarFile

/**
 * Whether a test JVM may run on the module path, told from the build: there a library's module
 * descriptor and packages decide what the tests find before any jar is asked, so nothing is recorded.
 */
internal object ModulePath {

    /** Which libraries a test JVM may take from the module path. */
    enum class Libraries {
        NONE,

        /** Those that name their module themselves, as when Gradle infers the path: any other stays on the class path. */
        NAMED,

        /** Any: an automatic module's name may come from its file name alone. */
        ANY,
    }

    /** What a JVM reads more arguments from. */
    val OPTION_VARIABLES = listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")

    /**
     * Whether one of [classes], the directories or jars a build tool looks in, makes it start the
     * tests on the module path: a directory holding a `module-info.class`, or a jar holding one, its
     * versioned form included. With [automatic], as Gradle does, a jar whose manifest names a module
     * counts too. A jar that cannot be read counts.
     */
    fun declares(classes: Collection<File>, automatic: Boolean = false): Boolean = classes.any { entry ->
        when {
            entry.isDirectory -> File(entry, DESCRIPTOR).isFile
            entry.isFile -> runCatching {
                JarFile(entry, false).use { jar ->
                    jar.getEntry(DESCRIPTOR) != null ||
                        jar.entries().asSequence().any { VERSIONED_DESCRIPTOR.matches(it.name) } ||
                        automatic && jar.manifest?.mainAttributes?.getValue("Automatic-Module-Name") != null
                }
            }.getOrDefault(true)
            else -> false
        }
    }

    /**
     * Whether [arguments], or an [OPTION_VARIABLES] of [environment], hand the JVM a module path, or
     * a file of further arguments, which may. `--add-modules` alone adds the JDK's own modules only.
     */
    fun asked(arguments: Collection<String>, environment: (String) -> String?): Boolean =
        arguments.any(::asks) || OPTION_VARIABLES.any { name -> environment(name).orEmpty().split(BLANK_OR_QUOTE).any(::asks) }

    private fun asks(argument: String): Boolean =
        argument == "-p" || argument.startsWith("@") || argument.startsWith("-XX:VMOptionsFile=") ||
            argument.substringBefore('=') in OPTIONS

    private val OPTIONS = setOf("--module-path", "--upgrade-module-path")
    private const val DESCRIPTOR = "module-info.class"
    private val VERSIONED_DESCRIPTOR = Regex("META-INF/versions/[0-9]+/module-info\\.class")
    private val BLANK_OR_QUOTE = Regex("[\\s\"']+")
}
