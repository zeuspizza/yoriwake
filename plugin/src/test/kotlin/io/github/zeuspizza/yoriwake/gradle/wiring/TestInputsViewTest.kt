package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.symbolicLink
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.jvm.toolchain.JavaInstallationMetadata
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class TestInputsViewTest {

    private fun view(root: File, configure: TestTask.() -> Unit): Map<String, String> {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        project.pluginManager.apply("java")
        val test = project.tasks.getByName("test") as TestTask
        test.configure()
        return testInputsView(test, root, emptySet()).components
    }

    @Test
    fun `a build's own jar outside the root named like the plugin's agent is a recorded input`(@TempDir root: File, @TempDir elsewhere: File) {
        val jar = File(elsewhere, "tools/${AgentJar.RESOURCE}").apply { parentFile.mkdirs(); writeText("tool") }

        val components = view(root) { inputs.file(jar) }

        assertContains(components.getValue("files-outside-root"), jar.path)
    }

    @Test
    fun `a build's own -javaagent named like the plugin's agent is a recorded argument`(@TempDir root: File, @TempDir elsewhere: File) {
        val agent = File(elsewhere, "agents/${AgentJar.RESOURCE}")

        val components = view(root) { jvmArgs("-javaagent:${agent.path}=trace") }

        assertContains(components.getValue("jvm-args"), "-javaagent:${agent.path}=trace")
    }

    @Test
    fun `the plugin's own agent jar and JaCoCo's are left out of the record, as input and as argument`(@TempDir root: File, @TempDir cache: File) {
        val agent = AgentJar.locationUnder(cache).apply { parentFile.mkdirs(); writeText("agent") }
        val jacoco = File(cache, "jacoco/jacocoagent.jar").apply { parentFile.mkdirs(); writeText("jacoco") }
        val swapped = File(cache, "yoriwake-jacoco/org.jacoco.agent-0.8.13.jar").apply { parentFile.mkdirs(); writeText("jacoco") }

        val components = view(root) {
            inputs.files(agent, jacoco, swapped)
            jvmArgs(AgentJar.argument(agent), "-javaagent:${jacoco.path}=destfile=x.exec", "-javaagent:${swapped.path}")
        }

        assertEquals("[]", components.getValue("files-outside-root"))
        assertFalse("-javaagent" in components.getValue("jvm-args"), components.toString())
    }

    /** A launcher of the JDK at [home] that prints as Gradle's own does, by its path. */
    private class Launcher(private val home: Directory) : JavaLauncher {
        override fun getMetadata(): JavaInstallationMetadata = Metadata(home)
        override fun getExecutablePath(): RegularFile = home.file("bin/java")
    }

    private class Metadata(private val home: Directory) : JavaInstallationMetadata {
        override fun getLanguageVersion(): JavaLanguageVersion = JavaLanguageVersion.of(21)
        override fun getJavaRuntimeVersion() = "21.0.13+1"
        override fun getJvmVersion() = "21.0.13+1"
        override fun getVendor() = "Vendor"
        override fun getInstallationPath() = home
        override fun isCurrentJvm() = false
        override fun toString() = "JavaToolchain(javaHome=$home)"
    }

    /** What the record holds of the JDK at [home]. */
    private fun jdk(root: File, home: File): String = view(root) {
        javaLauncher.set(Launcher(project.layout.projectDirectory.dir(home.absolutePath)))
    }.getValue("property:javaLauncher.metadata")

    private fun install(home: File, vararg edits: Pair<String, String>): File {
        val files = mapOf(
            "release" to "JAVA_VERSION=21", "bin/java" to "launcher", "conf/security/java.security" to "policy=1", "lib/modules" to "classes 1",
        ) + edits
        files.forEach { (path, text) -> File(home, path).apply { parentFile.mkdirs(); writeText(text) } }
        return home
    }

    @Test
    fun `the same JDK installed under two paths is recorded alike`(@TempDir root: File, @TempDir jdks: File) {
        val first = jdk(root, install(File(jdks, "21.0.13-2/x64")))

        assertEquals(first, jdk(root, install(File(jdks, "21.0.13-100000002/x64"))))
        assertFalse(jdks.path in first, first)
    }

    @Test
    fun `a JDK with one other file is recorded as another, at equal size too`(@TempDir root: File, @TempDir jdks: File) {
        val recorded = jdk(root, install(File(jdks, "recorded")))

        listOf("release" to "JAVA_VERSION=22", "conf/security/java.security" to "policy=2", "lib/modules" to "classes 2", "lib/added.jar" to "")
            .forEachIndexed { index, edit -> assertNotEquals(recorded, jdk(root, install(File(jdks, "other$index"), edit)), edit.first) }
    }

    @Test
    fun `a JDK changed in place is read again`(@TempDir root: File, @TempDir jdks: File) {
        val home = install(File(jdks, "jdk"))
        val recorded = jdk(root, home)
        assertEquals(recorded, jdk(root, home))
        File(home, "lib/modules").apply { writeText("classes 2"); setLastModified(lastModified() + 5_000) }

        assertNotEquals(recorded, jdk(root, home))
    }

    @Test
    fun `a JDK reached through links is recorded by the files they lead to`(@TempDir root: File, @TempDir jdks: File) {
        val home = install(File(jdks, "jdk"))
        val recorded = jdk(root, home)
        val linked = File(jdks, "current").also { symbolicLink(it, home) }
        assertEquals(recorded, jdk(root, linked))

        val packaged = install(File(jdks, "packaged"))
        File(packaged, "conf").renameTo(File(jdks, "etc"))
        symbolicLink(File(packaged, "conf"), File(jdks, "etc"))
        assertEquals(recorded, jdk(root, packaged))
        File(jdks, "etc/security/java.security").apply { writeText("policy=2"); setLastModified(lastModified() + 5_000) }
        assertNotEquals(recorded, jdk(root, packaged))
    }

    @Test
    fun `a link to nothing leaves the JDK readable, a loop does not`(@TempDir root: File, @TempDir jdks: File) {
        val homes = listOf("one", "two").map { install(File(jdks, it)) }
        homes.forEach { symbolicLink(File(it, "src.zip"), File("../missing/src.zip")) }
        assertEquals(jdk(root, homes[0]), jdk(root, homes[1]))

        homes.forEach { symbolicLink(File(it, "lib/loop"), it) }
        homes.forEach { assertContains(jdk(root, it), it.path) }
    }

    @Test
    fun `a JDK whose files cannot be told is recorded by its path`(@TempDir root: File, @TempDir jdks: File) {
        listOf("one", "two").map { install(File(jdks, it)) }.forEach { home ->
            File(home, "release").delete()
            assertContains(jdk(root, home), home.path)
        }
    }

    @Test
    fun `what Gradle, Java's preferences and a class-data dump write into an installed JDK leaves it the same`(@TempDir root: File, @TempDir jdks: File) {
        val archive = "lib/server/classes.jsa"
        val recorded = jdk(root, install(File(jdks, "recorded"), archive to "dump 1"))

        val used = install(
            File(jdks, "used"), "provisioned.ok" to "", ".ready" to "", ".systemPrefs/.systemRootModFile" to "", archive to "another dump",
        )
        assertEquals(recorded, jdk(root, used))
        listOf("provisioned.ok" to "text", "conf/.ready" to "", "lib/classes.jsa" to "dump").forEachIndexed { index, edit ->
            assertNotEquals(recorded, jdk(root, install(File(jdks, "other$index"), archive to "dump 1", edit)), edit.first)
        }
    }

    @Test
    fun `a JDK without its class-data archive is recorded as another`(@TempDir root: File, @TempDir jdks: File) {
        val full = install(File(jdks, "full"), "lib/server/classes.jsa" to "dump")

        assertNotEquals(jdk(root, full), jdk(root, install(File(jdks, "slim"))))
    }

    @Test
    fun `a JDK whose copy lost a file's executable bit is recorded as another`(@TempDir root: File, @TempDir jdks: File) {
        val (recorded, lost) = listOf("one", "two").map { install(File(jdks, it), "lib/jspawnhelper" to "helper") }
        File(recorded, "lib/jspawnhelper").setExecutable(true)
        File(lost, "lib/jspawnhelper").setExecutable(false)
        assumeTrue(!Files.isExecutable(File(lost, "lib/jspawnhelper").toPath()), "this file system keeps no executable bit")

        assertNotEquals(jdk(root, recorded), jdk(root, lost))
    }

    /** Writes [home]'s trust store as `keytool -importcert` would, with a certificate of the running JDK's own as [alias]. */
    private fun importCertificate(home: File, alias: String = "company", password: String = "changeit"): ByteArray {
        val own = KeyStore.getInstance(File(System.getProperty("java.home"), "lib/security/cacerts"), null as CharArray?)
        val store = KeyStore.getInstance("JKS").apply {
            load(null, null)
            setCertificateEntry(alias, own.getCertificate(own.aliases().toList().min()))
        }
        val file = File(home, "lib/security/cacerts").apply { parentFile.mkdirs() }
        file.outputStream().use { store.store(it, password.toCharArray()) }
        return file.readBytes()
    }

    @Test
    fun `a trust store is recorded by its certificates, not by when they were imported`(@TempDir root: File, @TempDir jdks: File) {
        val (first, second) = listOf("one", "two").map { install(File(jdks, it)) }
        val imported = importCertificate(first)
        // The store keeps the time of the import in milliseconds.
        Thread.sleep(20)
        assertFalse(imported.contentEquals(importCertificate(second)))
        val recorded = jdk(root, first)
        assertEquals(recorded, jdk(root, second))

        val renamed = install(File(jdks, "renamed")).also { importCertificate(it, alias = "other") }
        assertNotEquals(recorded, jdk(root, renamed))
        val locked = install(File(jdks, "locked")).also { importCertificate(it, password = "another") }
        assertNotEquals(recorded, jdk(root, locked))
    }

    @Test
    fun `the options compared are the build's, without yoriwake's agent and JaCoCo's`(@TempDir root: File, @TempDir cache: File) {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        project.pluginManager.apply("java")
        val test = project.tasks.getByName("test") as TestTask
        test.maxHeapSize = "300m"
        test.jvmArgs(AgentJar.argument(AgentJar.locationUnder(cache)), "-javaagent:$cache/jacocoagent.jar=destfile=x.exec", "-javaagent:/opt/probe.jar")

        val arguments = environmentView(test).arguments

        assertEquals(listOf("-javaagent:/opt/probe.jar"), arguments.filter { it.startsWith("-javaagent") })
        assertContains(arguments, "-Xmx300m")
    }

    @Test
    fun `neither view holds the key's variable, and the parts of each joined text are named`(@TempDir root: File) {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        project.pluginManager.apply("java")
        val test = project.tasks.getByName("test") as TestTask
        test.environment("YORIWAKE_FINGERPRINT_KEY", "0123456789abcdef0123456789abcdef")
        test.systemProperty("db.password", "x")
        test.inputs.property("settings", "token=y;mode=1")
        test.jvmArgs("-javaagent:/opt/probe.jar=secret=z")

        val inputs = testInputsView(test, root, emptySet())

        assertFalse("YORIWAKE_FINGERPRINT_KEY" in inputs.toString(), inputs.toString())
        assertFalse("YORIWAKE_FINGERPRINT_KEY" in environmentView(test).toString())
        val key = "0123456789abcdef0123456789abcdef"
        assertFalse(key in inputs.toString() || key in environmentView(test).toString(), "the key's value is in a view")
        val handed = io.github.zeuspizza.yoriwake.gradle.facts.handedPaths(test, root, emptyMap(), ":")
        assertFalse(handed.any { key in it.path }, "the key is taken for a path, which the configuration cache stores")
        fun named(component: String, name: String) = inputs.named.getValue(component).single { name in it.names }
            .let { inputs.components.getValue(component).substring(it.start, it.end) }
        assertEquals("x", named("system-properties", "db.password"))
        assertEquals("y", named("property:settings", "token"))
        assertEquals("z", named("jvm-args", "secret"))
    }
}
