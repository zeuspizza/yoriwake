package io.github.zeuspizza.yoriwake.gradle.wiring

import org.gradle.api.tasks.testing.Test

/** What starts a test JVM: whether an option or a variable of it may run code before, or beside, its tests. */
internal object JvmStart {

    private val OPTIONS = listOf(
        "--(?:add-opens|add-exports|add-reads|enable-native-access|sun-misc-unsafe-memory-access)=.*",
        "--enable-preview", "-e[as](?::.*)?", "-enable(?:system)?assertions(?::.*)?", "-d[as](?::.*)?", "-disable(?:system)?assertions(?::.*)?",
        "-X(?:m[snx]|ss)\\d+[kKmMgGtT]?", "-Xshare:\\w+", "-Xverify:\\w+", "-XX:TieredStopAtLevel=\\d",
        "-XX:[+-](?:EnableDynamicAgentLoading|HeapDumpOnOutOfMemoryError|Use\\w+GC|UseContainerSupport|IgnoreUnrecognizedVMOptions|TieredCompilation|UseStringDeduplication|UseGCOverheadLimit|AllowRedefinitionToAddDeleteMethods)",
        "-XX:(?:Max|Min|Initial|Reserved)?(?:MetaspaceSize|RAMPercentage|RAMFraction|CodeCacheSize|DirectMemorySize|HeapSize|PermSize)=[\\d.]+[kKmMgG]?",
        "-XX:HeapDumpPath=.*",
        // JaCoCo's agent, which yoriwake turns off or keeps beside its own.
        "-javaagent:(?:[^=]*[/\\\\])?(?:jacocoagent|org\\.jacoco\\.agent-[\\w.-]+)\\.jar(?:=.*)?",
    ).map(::Regex)

    private val SPLIT = setOf("--add-opens", "--add-exports", "--add-reads", "--enable-native-access")

    /** The JDK's own properties that name no class and no file it loads one from. */
    private val JDK = setOf(
        "java.awt.headless", "java.io.tmpdir", "java.net.preferIPv4Stack", "java.net.preferIPv6Addresses", "java.security.egd",
    )
    private val NAMES_CODE = listOf("java.", "javax.", "jdk.", "sun.", "com.sun.")

    /** The variables a JVM takes options from. */
    private val VARIABLES = listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "OPENJ9_JAVA_OPTIONS", "IBM_JAVA_OPTIONS")

    /**
     * A digest of how the test JVMs of [test] are started, as far as Gradle takes it for no input of the task: how the
     * classes are dealt out to them, where they start, and what the build's argument providers give, such as a heap size. A
     * `-D` of theirs is compared with the map's own environment instead, and may be one each run has another value of.
     */
    fun digestOf(test: Test): String {
        val directory = test.workingDir
        val parts = listOf("${test.maxParallelForks}", "${test.forkEvery}", directory.path, "${directory.isDirectory}") +
            // JaCoCo's agent lies where each build unpacks it, and is told by its name and options.
            test.jvmArgumentProviders.flatMap { it.asArguments() }.filterNot { it.startsWith("-D") }.map { AGENT_PLACE.replace(it, "-javaagent:") }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        parts.forEach { digest.update("${it.length}:$it".toByteArray()) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private val AGENT_PLACE = Regex("^-javaagent:(?:[^=]*[/\\\\])?")

    /** The first of [options], or of the variables of [environment], that is not known to run nothing; null for none. */
    fun unknown(options: List<String>, environment: Map<String, *>): String? {
        VARIABLES.firstOrNull { environment.keys.any { name -> name.equals(it, ignoreCase = true) } }?.let { return it }
        var value = false
        return options.firstOrNull { option ->
            if (value) { value = false; return@firstOrNull false }
            value = option in SPLIT
            !value && if (option.startsWith("-D")) namesCode(option.substring(2).substringBefore('=')) else OPTIONS.none { it.matches(option) }
        }
    }

    private fun namesCode(property: String) = property !in JDK && NAMES_CODE.any(property::startsWith)
}
