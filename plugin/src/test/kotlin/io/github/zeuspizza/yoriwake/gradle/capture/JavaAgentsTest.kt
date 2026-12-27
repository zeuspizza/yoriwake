package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Which Java agents a test JVM starts with besides yoriwake's, JaCoCo's and the reviewed ones, wherever they are attached. */
class JavaAgentsTest {

    @TempDir
    lateinit var dir: File

    private fun named(vararg arguments: String, environment: Map<String, String?> = emptyMap(), classpath: List<File> = emptyList()) =
        JavaAgents.read(StartOptions.of(arguments.toList(), environment, dir)) { classpath }.foreign.map { it.toString() }

    @Test
    fun `yoriwake's and JaCoCo's agents do not count, in any version, with options or without`() {
        assertEquals(
            emptyList(),
            named(
                "-Xmx1g", "-javaagent:/p/.gradle/yoriwake-agent/yoriwake-agent.jar",
                "-javaagent:/p/build/tmp/expandedArchives/org.jacoco.agent-0.8.12.jar_1a/jacocoagent.jar=destfile=build/test.exec,append=true",
                "-javaagent:/m2/org/jacoco/org.jacoco.agent/0.8.13/org.jacoco.agent-0.8.13-runtime.jar=destfile=target/jacoco.exec",
                "-agentlib:jdwp=transport=dt_socket", "-Dx=-javaagent:/not/one.jar",
            ),
        )
    }

    @Test
    fun `any other agent counts, by its jar's name, a jar that only shares yoriwake's name too`() {
        assertEquals(
            listOf("mockito-core-5.14.2.jar", "my agent.jar", "yoriwake-agent.jar"),
            named(
                "-javaagent:/m2/mockito-core-5.14.2.jar", "-javaagent:/with space/my agent.jar=a=b,c=/x/y.jar",
                "-javaagent:/build/libs/yoriwake-agent.jar",
            ),
        )
    }

    /** A jar named [name] whose manifest starts [premainClass], or says nothing of an agent where that is null. */
    private fun agentJar(name: String, premainClass: String?, at: File = dir): String {
        val manifest = Manifest()
        manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        premainClass?.let { manifest.mainAttributes.putValue("Premain-Class", it) }
        return File(at, name).also { JarOutputStream(it.outputStream(), manifest).close() }.path
    }

    private val mockito = "org.mockito.internal.PremainAttach"

    @Test
    fun `a reviewed release of a well-known agent does not count, wherever it is attached and with options or without`() {
        val jars = listOf(
            agentJar("mockito-core-5.14.0.jar", mockito), agentJar("mockito-core-5.25.0.jar", mockito),
            agentJar("byte-buddy-agent-1.14.0.jar", "net.bytebuddy.agent.Installer"),
            agentJar("byte-buddy-agent-1.18.17.jar", "net.bytebuddy.agent.Installer"),
            agentJar("kover-jvm-agent-0.9.0.jar", "kotlinx.kover.jvmagent.KoverJvmAgentPremain") + "=file:/x/kover.args",
            agentJar("kover-jvm-agent-0.9.11.jar", "kotlinx.kover.jvmagent.KoverJvmAgentPremain"),
        ).map { "-javaagent:$it" }

        assertEquals(emptyList(), named(*jars.toTypedArray(), environment = mapOf("JAVA_TOOL_OPTIONS" to jars.first())))
        assertEquals(
            listOf("probe.jar"), named(jars.first(), "-javaagent:/x/probe.jar", *jars.drop(1).toTypedArray()),
            "one beside them still counts",
        )
    }

    @Test
    fun `an agent only its name or only its manifest tells is unknown, as is a release nobody reviewed`() {
        val counted = listOf(
            agentJar("mockito-core-5.25.0.jar", "shaded.org.mockito.internal.PremainAttach"),
            agentJar("kover-jvm-agent-0.9.11.jar", null),
            agentJar("byte-buddy-agent-1.18.17.jar", mockito),
            agentJar("mockito.jar", mockito), agentJar("mockito-core.jar", mockito), agentJar("test-mockito-core-5.25.0.jar", mockito),
            agentJar("mockito-core-5.25.0", mockito), agentJar("mockito-core-5.25.0-all.jar", mockito),
            agentJar("mockito-core-5.13.0.jar", mockito), agentJar("mockito-core-99.0.0.jar", mockito),
            File(dir, "mockito-core-5.20.0.jar").apply { writeText("no jar") }.path,
            File(dir, "mockito-core-5.21.0.jar").path,
        )
        for (jar in counted) assertEquals(listOf(File(jar).name), named("-javaagent:$jar"), jar)

        val directory = File(dir, "mockito-core-5.22.0.jar").apply { mkdirs() }
        assertEquals(listOf(directory.name), named("-javaagent:$directory"), "a directory")
    }

    @Test
    fun `a reviewed agent given by a relative path counts, as the test JVM resolves it from its own directory`() {
        val here = File("").absoluteFile
        val jar = File(agentJar("mockito-core-5.23.0.jar", mockito, Files.createTempDirectory(here.toPath(), "agent").toFile()))
        try {
            assertEquals(emptyList(), named("-javaagent:$jar"))
            assertEquals(listOf(jar.name), named("-javaagent:${jar.relativeTo(here)}"))
        } finally {
            jar.parentFile.deleteRecursively()
        }
    }

    @Test
    fun `a reviewed agent counts where the test classpath holds another copy of the class it starts`() {
        val agent = "-javaagent:" + agentJar("mockito-core-5.20.0.jar", mockito)
        fun holding(name: String) = File(dir, "classpath/$name").apply {
            parentFile.mkdirs()
            JarOutputStream(outputStream()).use { it.putNextEntry(ZipEntry("org/mockito/internal/PremainAttach.class")) }
        }
        val other = File(dir, "classpath/other.jar").apply { parentFile.mkdirs(); JarOutputStream(outputStream()).use { it.putNextEntry(ZipEntry("a/B.class")) } }
        val reviewed = holding("mockito-core-5.25.0.jar")
        val classes = File(dir, "classes").apply { File(this, "org/mockito/internal").mkdirs(); File(this, "org/mockito/internal/PremainAttach.class").writeText("") }

        assertEquals(emptyList(), named(agent, classpath = listOf(other, File(dir, "missing"), reviewed, holding("mockito-core-99.0.0.jar"))))
        assertEquals(listOf("mockito-core-5.20.0.jar"), named(agent, classpath = listOf(holding("mockito-core-99.0.0.jar"), reviewed)))
        assertEquals(listOf("mockito-core-5.20.0.jar"), named(agent, classpath = listOf(classes, reviewed)))

        val kover = "-javaagent:" + agentJar("kover-jvm-agent-0.9.9.jar", "kotlinx.kover.jvmagent.KoverJvmAgentPremain")
        val copy = File(dir, "classpath/kover.jar").apply {
            JarOutputStream(outputStream()).use { it.putNextEntry(ZipEntry("kotlinx/kover/jvmagent/KoverJvmAgentPremain.class")) }
        }
        assertEquals(emptyList(), named(kover, classpath = listOf(copy)), "its manifest puts its own jar on the boot class path")
    }

    @Test
    fun `a recording says which reviewed agents it started with, and an agent without a jar is named so`() {
        val jars = listOf(agentJar("mockito-core-5.20.0.jar", mockito), agentJar("byte-buddy-agent-1.17.0.jar", "net.bytebuddy.agent.Installer"))
        val read = JavaAgents.read(StartOptions.of(jars.map { "-javaagent:$it" } + "-javaagent:", emptyMap(), dir)) { emptyList() }

        assertEquals(listOf("byte-buddy-agent-1.17.0.jar", "mockito-core-5.20.0.jar"), read.reviewed)
        assertEquals(listOf("(no jar named)"), read.foreign.map { it.toString() })
        assertEquals(
            mapOf("strict.javaAgentStrict" to "none", "strict.reviewedAgents" to "byte-buddy-agent-1.17.0.jar, mockito-core-5.20.0.jar"),
            StrictStart(javaAgent = true).components(emptyList(), reviewed = read.reviewed),
        )
        assertEquals(emptyMap(), StrictStart().components(emptyList(), reviewed = read.reviewed))
    }

    @Test
    fun `Mockito's agent counts where a property has it rewrite static initializers`() {
        val agent = "-javaagent:" + agentJar("mockito-core-5.25.0.jar", mockito)

        assertEquals(listOf("mockito-core-5.25.0.jar"), named(agent, "-Dmockito.suppress.clinit=dev.sample.*"))
        assertEquals(listOf("mockito-core-5.25.0.jar"), named(agent, environment = mapOf("_JAVA_OPTIONS" to "-Dmockito.suppress.clinit=a.B")))
        assertEquals(listOf("mockito-core-5.25.0.jar"), named(agent, "-Dmockito.suppress.clinit"))
        assertEquals(emptyList(), named(agent, "-Dmockito.other=1"))
    }

    @Test
    fun `argument files and the variables a JVM reads options from are read`() {
        File(dir, "test.args").writeText("-Xmx1g\n\"-javaagent:/a b/in-file.jar\"\n")
        val environment = mapOf(
            "JAVA_TOOL_OPTIONS" to "-Dx=1 \"-javaagent:/opt/a b/tool.jar\"", "JDK_JAVA_OPTIONS" to "@test.args -javaagent:launcher.jar",
            "_JAVA_OPTIONS" to "-javaagent:/last.jar", "OPENJ9_JAVA_OPTIONS" to "-javaagent:/j9.jar", "OTHER" to "-javaagent:/none.jar",
        )

        assertEquals(
            listOf(
                "tool.jar (from JAVA_TOOL_OPTIONS)", "j9.jar (from OPENJ9_JAVA_OPTIONS)", "in-file.jar (from JDK_JAVA_OPTIONS)", "launcher.jar (from JDK_JAVA_OPTIONS)",
                "in-file.jar", "last.jar (from _JAVA_OPTIONS)",
            ),
            named("@test.args", environment = environment),
        )
        assertEquals(emptyList(), named(environment = mapOf("JAVA_TOOL_OPTIONS" to null)))
    }

    @Test
    fun `an argument file that cannot be read counts as an agent, as it may name one, and a readable one without an agent does not`() {
        File(dir, "there.args").writeText("-Dx=1\n")
        fun read(vararg arguments: String, environment: Map<String, String?> = emptyMap()) =
            JavaAgents.read(StartOptions.of(arguments.toList(), environment, dir)) { emptyList() }
        val strict = StrictStart(javaAgent = true)

        assertNull(strict.refusal(read("@there.args", "-XX:VMOptionsFile=there.args", "-D@mine=1", "-Dy=2").foreign))
        for (argument in listOf("@run1/jvm.args", "-XX:VMOptionsFile=run1/jvm.args")) {
            val found = read(argument)
            val (kind, reason) = assertNotNull(strict.refusal(found.foreign), argument)
            assertEquals(RefusalKind.JAVA_AGENT, kind)
            assertContains(reason, "an argument file that could not be read: run1/jvm.args;")
            assertNull(StrictStart().refusal(found.foreign))
            assertEquals(
                mapOf("strict.javaAgentStrict" to "an argument file it could not read (jvm.args)"), strict.components(found.foreign), argument,
            )
            assertEquals(emptyList(), found.agents, "no agent is known there")
        }
        val fromVariable = read("-javaagent:/x/apm.jar", environment = mapOf("JDK_JAVA_OPTIONS" to "@a=b.args @c.args"))
        assertEquals(listOf("apm.jar", "a=b.args (from JDK_JAVA_OPTIONS)", "c.args (from JDK_JAVA_OPTIONS)"), fromVariable.foreign.map { it.toString() })
        assertContains(assertNotNull(strict.refusal(fromVariable.foreign)).second, "starts with the Java agent apm.jar, whose")
        assertContains(
            assertNotNull(strict.refusal(fromVariable.foreign.filter { it.unread })).second, "argument files that could not be read: a=b.args (from",
        )
    }

    @Test
    fun `only the setting makes an agent refuse, and the refusal names it and where it comes from`() {
        val agents = JavaAgents.read(
            StartOptions.of(listOf("-javaagent:/x/apm.jar"), mapOf("JAVA_TOOL_OPTIONS" to "-javaagent:/y/other.jar"), dir),
        ) { emptyList() }.foreign

        assertNull(StrictStart().refusal(agents))
        assertNull(StrictStart(javaAgent = true).refusal(emptyList()))
        val (kind, reason) = assertNotNull(StrictStart(javaAgent = true).refusal(agents))
        assertEquals(RefusalKind.JAVA_AGENT, kind)
        assertContains(reason, "the Java agents other.jar (from JAVA_TOOL_OPTIONS), apm.jar")
        assertNull(StrictStart(javaAgent = true, nestedLauncher = true).refusal(emptyList(), wrapped = true))
        assertEquals(RefusalKind.WRAPPED_TASK_ACTIONS, StrictStart(wrappedActions = true).refusal(agents, wrapped = true)?.first)
        assertNull(StrictStart(wrappedActions = true).refusal(agents, wrapped = false))
        assertEquals(
            RefusalKind.JAVA_AGENT, StrictStart(javaAgent = true, wrappedActions = true).refusal(agents, wrapped = true)?.first,
            "one reason is named where both hold",
        )
        assertEquals(emptyMap(), StrictStart().components(agents, wrapped = true))
        assertEquals(mapOf("strict.javaAgentStrict" to "apm.jar, other.jar"), StrictStart(javaAgent = true).components(agents))
        assertEquals(mapOf("strict.javaAgentStrict" to "none"), StrictStart(javaAgent = true).components(emptyList()))
    }
}
