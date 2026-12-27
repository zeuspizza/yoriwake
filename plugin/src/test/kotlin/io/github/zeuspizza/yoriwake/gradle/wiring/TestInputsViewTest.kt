package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.symbolicLink
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.jvm.toolchain.JavaInstallationMetadata
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaLauncher
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.time.Duration
import java.util.Optional
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TestInputsViewTest {

    private fun view(root: File, configure: TestTask.() -> Unit): Map<String, String> {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        project.pluginManager.apply("java")
        val test = project.tasks.getByName("test") as TestTask
        test.configure()
        return testInputsView(test, root, emptySet(), listeners = false).components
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

    @Test
    fun `many files of the tasks before the tests are one row for each directory, a secret one told apart`(@TempDir root: File) {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        project.pluginManager.apply("java")
        val test = project.tasks.getByName("test") as TestTask
        val many = File(root, "build/many").apply { mkdirs() }
        val single = File(root, "build/single.txt").apply { writeText("s") }
        fun fill(count: Int) = (1..count).forEach { File(many, "f$it.txt").writeText("$it") }
        fun view() = testInputsView(test, root, setOf(many, single), listeners = false)
        fun rows() = view().components.filterKeys { it.startsWith("out:") }

        fill(200)
        assertEquals(201, rows().size)
        fill(201)
        val before = rows()
        assertEquals(setOf("out:build/many/**", "out:build/single.txt"), before.keys)
        File(many, "f7.txt").writeText("other")
        assertNotEquals(before, rows())
        fill(201)
        assertEquals(before, rows())
        File(many, "f7.txt").renameTo(File(many, "g7.txt"))
        assertNotEquals(before, rows())
        File(many, "db.password").writeText("x")
        assertTrue(view().named.getValue("out:build/many/**").any { "build/many/db.password" in it.names })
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

        val inputs = testInputsView(test, root, emptySet(), listeners = false)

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

    /** A new object of [make] whose identity hash prints with four digits or fewer, as about one in 32,768 does. */
    private fun <T : Any> withShortHash(make: () -> T): T =
        generateSequence(make).take(5_000_000).first { System.identityHashCode(it) in 1..0xffff }

    @Test
    fun `an object printed by its identity is no input, however short its hash is`(@TempDir root: File) {
        val plain = withShortHash { Any() }

        val components = view(root) {
            // The framework's own options, an input of every test task: made anew with each framework.
            val shortHashed = withShortHash {
                useJUnit()
                useJUnitPlatform()
                options
            }
            // Gradle hands over a nested input in a wrapper, which prints its class name before it.
            assertContains(inputs.properties["options"].toString(), "@${Integer.toHexString(System.identityHashCode(shortHashed))}")
            inputs.property("provided", project.provider { plain })
            inputs.property("listed", listOf("a", plain))
            inputs.property("mapped", mapOf("a" to "b", "c" to plain, plain to "d"))
        }

        assertFalse("property:options" in components, components["property:options"])
        assertFalse("property:provided" in components, components["property:provided"])
        // What is held beside it stays compared.
        assertEquals("[a]", components["property:listed"])
        assertEquals("[a=b]", components["property:mapped"])
    }

    @Test
    fun `a text that only looks like an object's identity stays compared`(@TempDir root: File) {
        val components = view(root) {
            inputs.property("short", "user@1a")
            inputs.property("long", "user@1a2b3c")
            inputs.property("many", listOf("mail@abc", "mail@abcdef"))
        }

        assertEquals("user@1a", components["property:short"])
        assertEquals("user@1a2b3c", components["property:long"])
        assertEquals("[mail@abc, mail@abcdef]", components["property:many"])
    }

    @Test
    fun `an array is compared by its elements`(@TempDir root: File) {
        val components = view(root) {
            inputs.property("modes", arrayOf("a", "b"))
            inputs.property("sizes", intArrayOf(1, 2))
            inputs.property("held", listOf(arrayOf("a", Any())))
        }

        assertEquals("[a, b]", components["property:modes"])
        assertEquals("[1, 2]", components["property:sizes"])
        assertEquals("[[a]]", components["property:held"])
    }

    /** Prints as the JVM would print an object with the identity hash [hash]. */
    private class Hashed(val hash: Int) {
        override fun toString() = "${javaClass.name}@${Integer.toHexString(hash)}"
    }

    private fun contentWithHashes(value: Any?) = contentOf(value) { (it as? Hashed)?.hash ?: System.identityHashCode(it) }

    @Test
    fun `an identity hash of any length is told from the object that has it`() {
        (1..8).map { digits -> Hashed("1a2b3c4d".take(digits).toInt(16)) }.forEach { value ->
            assertSame(NO_CONTENT, contentWithHashes(value), "$value")
            assertEquals(emptyList<Any>(), contentWithHashes(listOf(value)), "[$value]")
        }
    }

    @Test
    fun `an identity hash inside another text is told by the class name before it`() {
        listOf(
            "made by dev.sample.Options@1a2b3c", Optional.of("Options@1a2b3c"), "[Ljava.lang.String;@1a2b3c", "[I@1a2b3c",
            "Build_gradle$1@1a2b3c", "dev.sample.Main$\$Lambda/0x000001@1a2b3c", "org.gradle.Options_Decorated@1a",
            Optional.of(Hashed(0x1a2b3c)),
        ).forEach { assertSame(NO_CONTENT, contentOf(it), "$it") }
        listOf(
            // A hash this short may be anything without the object.
            "dev.sample.Options@1a", "app@1a2b3c", "image@sha256:1a2b3c", "git@github.com:Some/thing.git", "actions/Checkout@1a2b3c4d",
            "Some.Name@abcdef.example.com", "Admin@12345", "[Admin@12345]", File("lib/dev.Some@1a2b3c"), Path.of("lib/a\$b@1a2b3c"), URI("ssh://git@abcdef.example.com/r"), Optional.of("user@1a2b3c"),
        ).forEach { assertSame(it, contentOf(it), "$it") }
        assertNull(contentOf(null))
    }

    @Test
    fun `a text that is long or computed is read once`() {
        var computed = 0
        val lazy = object : CharSequence by "abc" {
            override fun toString() = "abc".also { computed++ }
        }

        assertEquals("abc", contentOf(lazy))
        assertEquals(1, computed)
        val long = "a.b".repeat(300_000)
        assertTimeoutPreemptively(Duration.ofSeconds(20)) { assertSame(long, contentOf(long)) }
    }

    @Test
    fun `a collection that prints by its identity is compared by its elements, and one that holds itself by its text`() {
        class Bare(private val held: List<String>) : Collection<String> by held
        assertEquals(listOf("a"), contentOf(Bare(listOf("a"))))

        val own = mutableListOf<Any>("a")
        own.add(own)
        assertSame(own, contentOf(own))
    }

    @Test
    fun `a set whose order comes from identity hashes is recorded in one order`() {
        repeat(20) {
            val set = setOf("c", "a", "b").mapTo(HashSet<Any>()) { arrayOf(it) }
            assertEquals("[[a], [b], [c]]", contentOf(set).toString())
        }
    }

    @Test
    fun `a container of Gradle's creates nothing the build declared lazily`(@TempDir root: File) {
        val project = ProjectBuilder.builder().withProjectDir(root).build()
        project.configurations.register("lazy") { error("created") }

        contentOf(project.configurations)
    }
}
