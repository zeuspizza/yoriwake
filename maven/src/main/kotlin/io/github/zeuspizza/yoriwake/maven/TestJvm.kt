package io.github.zeuspizza.yoriwake.maven

import org.apache.maven.execution.MavenSession
import org.apache.maven.project.MavenProject
import org.apache.maven.toolchain.Toolchain
import org.apache.maven.toolchain.ToolchainManager
import org.codehaus.plexus.util.xml.Xpp3Dom
import java.io.File
import java.util.Properties

/** Which Java starts the test JVMs of an execution. */
internal object TestJvm {

    /** The oldest Java yoriwake's agent starts on, which its build compiles it for. */
    const val OLDEST = 11

    /**
     * The feature version of the Java Surefire or Failsafe forks, looked up in the order they do: the
     * [jvm] the POM or the command line names, the execution's `<jdkToolchain>`, the toolchain a goal
     * chose for [project] by now, Maven's own. Null when it cannot be told.
     */
    fun java(project: MavenProject, session: MavenSession, configuration: Xpp3Dom, jvm: String?): Int? {
        if (!jvm.isNullOrBlank()) return versionOf(File(jvm))
        val asked = configuration.getChild("jdkToolchain")?.children.orEmpty().associate { it.name to it.value.orEmpty() }
        val chosen = runCatching { toolchain(project, session, asked) }.getOrElse {
            // Maven 4 hands out no toolchains this way. A build that names none runs its tests as it runs itself.
            if (asked.isNotEmpty() || project.getPlugin("org.apache.maven.plugins:maven-toolchains-plugin") != null) return null
            null
        }
        if (chosen == null) return Runtime.version().feature()
        return chosen.findTool("java")?.let { versionOf(File(it)) }
    }

    private fun toolchain(project: MavenProject, session: MavenSession, asked: Map<String, String>): Toolchain? {
        @Suppress("DEPRECATION") // The one way to it that the goals and the lifecycle share.
        val manager = session.container.lookup(ToolchainManager::class.java)
        if (asked.isNotEmpty()) manager.getToolchains(session, "jdk", asked)?.firstOrNull()?.let { return it }
        // Kept by the session's current project, which in a parallel build is another thread's.
        return manager.getToolchainFromBuildContext("jdk", session.clone().apply { currentProject = project })
    }

    /**
     * By the `release` file of the JDK [java] is the launcher of, also where it is the `jre` inside one. Some JDKs 8
     * have none, but the `rt.jar` that no later one has.
     */
    internal fun versionOf(java: File): Int? = runCatching {
        val homes = generateSequence(java.canonicalFile.parentFile?.parentFile) { it.parentFile }.take(2).toList()
        homes.map { File(it, "release") }.firstOrNull(File::isFile)
            ?.let { file -> Properties().apply { file.inputStream().use(::load) }.getProperty("JAVA_VERSION") }
            ?.trim('"')?.removePrefix("1.")?.takeWhile(Char::isDigit)?.toIntOrNull()
            ?: 8.takeIf { homes.any { home -> listOf("lib/rt.jar", "jre/lib/rt.jar").any { File(home, it).isFile } } }
    }.getOrNull()
}
