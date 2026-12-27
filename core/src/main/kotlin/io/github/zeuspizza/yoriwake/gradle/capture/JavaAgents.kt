package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.gradle.wiring.AgentJar
import java.io.File
import java.util.jar.JarFile
import java.util.zip.ZipFile

/**
 * The Java agents a test JVM starts with besides yoriwake's, JaCoCo's and the [reviewed] ones: every
 * `-javaagent` of its arguments and of the environment variables the `java` launcher and the JVM
 * read options from. An agent a test attaches to its own JVM later is not one of them, nor is a
 * native agent (`-agentpath`, `-agentlib`).
 */
internal object JavaAgents {

    /**
     * An agent's jar, by its file name, and the environment variable that attaches it; null for an argument.
     * Where [unread], [jar] is instead the path of an argument file nobody could read, which may name an agent.
     */
    data class Found(val jar: String, val variable: String?, val unread: Boolean = false) {
        override fun toString() = if (variable == null) jar else "$jar (from $variable)"
    }

    /** What [read] found: the agents that count, with the files that may name one, and the jar names of the reviewed ones that do not. */
    class Attached(val foreign: List<Found>, val reviewed: List<String>) {
        /** The agents that count, without the files that only may name one. */
        val agents: List<Found> get() = foreign.filterNot(Found::unread)
    }

    /**
     * A released agent whose start, in every version listed, leaves the JDK methods yoriwake hooks as
     * they are and makes no JDK class call anything but the agent's own code. [unless] names a system
     * property that makes it rewrite more than was reviewed. [boot] where its manifest puts its own
     * jar on the boot class path, so that no copy on the test classpath is started in its place.
     */
    private class Reviewed(
        val artifact: String, val premainClass: String, val versions: Set<String>, val unless: String? = null, val boot: Boolean = false,
    ) {
        /** Whether [jar] has the name one of the [versions] was published under. */
        fun names(jar: File) =
            jar.name.endsWith(".jar") && jar.name.startsWith("$artifact-") && jar.name.removePrefix("$artifact-").removeSuffix(".jar") in versions
    }

    /** `docs/reference.md` lists these with what each does; a version is added once it was reviewed. */
    private val REVIEWED = listOf(
        // Keeps the JVM's instrumentation for the inline mock maker, which attaches itself without it.
        Reviewed(
            "mockito-core", "org.mockito.internal.PremainAttach",
            versions("5.14.0 5.14.1 5.14.2 5.15.2 5.16.0 5.16.1 5.17.0 5.18.0 5.19.0 5.20.0 5.21.0 5.22.0 5.23.0 5.24.0 5.25.0"),
            unless = "mockito.suppress.clinit",
        ),
        // Keeps the JVM's instrumentation for whoever asks Byte Buddy for it.
        Reviewed(
            "byte-buddy-agent", "net.bytebuddy.agent.Installer",
            versions(
                "1.14.0 1.14.1 1.14.2 1.14.3 1.14.4 1.14.5 1.14.6 1.14.7 1.14.8 1.14.9 1.14.10 1.14.11 1.14.12 1.14.13 " +
                    "1.14.14 1.14.15 1.14.16 1.14.17 1.14.18 1.14.19 1.15.0 1.15.1 1.15.2 1.15.3 1.15.4 1.15.5 1.15.7 " +
                    "1.15.8 1.15.9 1.15.10 1.15.11 1.16.0 1.16.1 1.17.0 1.17.1 1.17.2 1.17.3 1.17.4 1.17.5 1.17.6 1.17.7 " +
                    "1.17.8 1.18.0 1.18.1 1.18.2 1.18.3 1.18.4 1.18.5 1.18.7 1.18.8 1.18.9 1.18.10 1.18.11 1.18.12 " +
                    "1.18.13 1.18.14 1.18.15 1.18.16 1.18.17",
            ),
        ),
        // Adds coverage counters, which call only its own code, to every class it covers: libraries and
        // the JDK's outside `java`, `sun`, `com.sun` and `jdk` too, unless the build filters them.
        Reviewed(
            "kover-jvm-agent", "kotlinx.kover.jvmagent.KoverJvmAgentPremain",
            versions("0.9.0 0.9.1 0.9.2 0.9.3 0.9.4 0.9.5 0.9.6 0.9.7 0.9.8 0.9.9 0.9.10 0.9.11"), boot = true,
        ),
    )

    private fun versions(text: String) = text.split(' ').toSet()

    /**
     * The agents besides yoriwake's and JaCoCo's among [options], what the test JVM starts with
     * ([StartOptions]), and the argument files among them that could not be read. [classpath] is that JVM's, listed only where a reviewed agent is attached.
     */
    fun read(options: List<StartOptions.Option>, classpath: () -> Collection<File>): Attached {
        // The agent's own options follow the first `=`.
        val (reviewed, foreign) = options.filter { it.text.startsWith(OPTION) }
            .map { File(it.text.removePrefix(OPTION).substringBefore('=')) to it.variable }
            .filterNot { (jar, _) -> trusted(jar) }.partition { (jar, _) -> reviewed(jar, options, classpath) }
        return Attached(
            foreign.map { (jar, variable) -> Found(jar.name.ifEmpty { UNNAMED }, variable) }.distinct() +
                options.mapNotNull { option -> JvmArgFiles.unread(option.text)?.let { Found(it, option.variable, unread = true) } }.distinct(),
            reviewed.map { (jar, _) -> jar.name }.distinct().sorted(),
        )
    }

    /**
     * Whether [jar] is a reviewed release, by the name it was published under and the class its
     * manifest starts: a renamed or shaded copy, or one that cannot be read, is not.
     */
    private fun reviewed(jar: File, options: List<StartOptions.Option>, classpath: () -> Collection<File>): Boolean {
        val agent = REVIEWED.firstOrNull { it.names(jar) } ?: return false
        if (agent.unless != null && options.any { it.text.substringBefore('=') == "-D${agent.unless}" }) return false
        // A relative path is the test JVM's to resolve.
        if (!jar.isAbsolute) return false
        val premainClass = runCatching { JarFile(jar).use { it.manifest?.mainAttributes?.getValue("Premain-Class") } }.getOrNull()
        if (premainClass != agent.premainClass) return false
        // The JVM looks the class up on the test classpath before the agent's jar, which it appends.
        return agent.boot || runCatching { classpath().firstOrNull { holds(it, premainClass) }?.let(agent::names) ?: true }.getOrDefault(false)
    }

    private fun holds(entry: File, className: String): Boolean {
        val path = className.replace('.', '/') + ".class"
        return when {
            entry.isDirectory -> File(entry, path).isFile
            entry.isFile -> runCatching { ZipFile(entry).use { it.getEntry(path) != null } }.getOrDefault(false)
            else -> false
        }
    }

    /**
     * The jar of yoriwake's agent, told by its path, as a build's own jar may share its name; or of
     * JaCoCo's, told by its file name, as yoriwake swaps it wherever it is.
     */
    fun trusted(jar: File): Boolean = yoriwake(jar) || jar.name.let { name ->
        name == "jacocoagent.jar" || (name.startsWith("org.jacoco.agent") && name.endsWith(".jar"))
    }

    fun yoriwake(jar: File): Boolean = jar.name == AgentJar.RESOURCE && jar.parentFile?.name == AgentJar.DIRECTORY

    private const val OPTION = "-javaagent:"

    /** Stands for the jar of a `-javaagent:` that names none, as where a Maven property is not set yet. */
    const val UNNAMED = "(no jar named)"
}
