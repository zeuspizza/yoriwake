package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.gradle.wiring.AgentJar
import java.io.File

/**
 * The Java agents a test JVM starts with besides yoriwake's and JaCoCo's: every `-javaagent` of its
 * arguments and of the environment variables the `java` launcher and the JVM read options from. An
 * agent a test attaches to its own JVM later is not one of them, nor is a native agent (`-agentpath`,
 * `-agentlib`).
 */
internal object JavaAgents {

    /** An agent's jar, by its file name, and the environment variable that attaches it; null for an argument. */
    data class Found(val jar: String, val variable: String?) {
        override fun toString() = if (variable == null) jar else "$jar (from $variable)"
    }

    /** The agents besides yoriwake's and JaCoCo's among [options], what the test JVM starts with ([StartOptions]). */
    fun foreign(options: List<StartOptions.Option>): List<Found> = options.filter { it.text.startsWith(OPTION) }
        // The agent's own options follow the first `=`.
        .map { File(it.text.removePrefix(OPTION).substringBefore('=')) to it.variable }
        .filterNot { (jar, _) -> trusted(jar) }.map { (jar, variable) -> Found(jar.name, variable) }.distinct()

    /**
     * The jar of yoriwake's agent, told by its path, as a build's own jar may share its name; or of
     * JaCoCo's, told by its file name, as yoriwake swaps it wherever it is.
     */
    fun trusted(jar: File): Boolean = yoriwake(jar) || jar.name.let { name ->
        name == "jacocoagent.jar" || (name.startsWith("org.jacoco.agent") && name.endsWith(".jar"))
    }

    fun yoriwake(jar: File): Boolean = jar.name == AgentJar.RESOURCE && jar.parentFile?.name == AgentJar.DIRECTORY

    private const val OPTION = "-javaagent:"
}
