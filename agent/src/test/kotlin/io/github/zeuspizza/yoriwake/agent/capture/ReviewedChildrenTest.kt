package io.github.zeuspizza.yoriwake.agent.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.util.function.Consumer
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReviewedChildrenTest {

    private val java = System.getProperty("java.home") + File.separatorChar + "bin" + File.separatorChar +
        (if (System.getProperty("os.name").lowercase().contains("windows")) "java.exe" else "java")
    private val pid = ProcessHandle.current().pid().toString()
    private val temp = System.getProperty("java.io.tmpdir")

    /**
     * A directory standing in for Byte Buddy's agent jar at [version] (no version file when null):
     * `ByteBuddyAgent`, whose `run` hands an object to a consumer, so the consumer's call comes from
     * it, and a class of another name with the same method.
     */
    private class ByteBuddyJar(val dir: File, version: String?) {
        val loader: URLClassLoader

        init {
            write("net/bytebuddy/agent/ByteBuddyAgent")
            write("net/bytebuddy/agent/ByteBuddyAgent\$Installer")
            write("com/acme/Starter")
            version?.let {
                File(dir, "META-INF/maven/net.bytebuddy/byte-buddy-agent/pom.properties")
                    .apply { parentFile.mkdirs() }.writeText("version=$it\n")
            }
            loader = URLClassLoader(arrayOf(dir.toURI().toURL()), ReviewedChildrenTest::class.java.classLoader)
        }

        val agent: Class<*> get() = loader.loadClass("net.bytebuddy.agent.ByteBuddyAgent")
        val other: Class<*> get() = loader.loadClass("com.acme.Starter")
        val nested: Class<*> get() = loader.loadClass("net.bytebuddy.agent.ByteBuddyAgent\$Installer")

        /** Calls [sink] with [command] from [from]'s frame. */
        fun startFrom(from: Class<*>, sink: Consumer<Any?>, command: Any?) {
            from.getMethod("run", Consumer::class.java, Any::class.java).invoke(null, sink, command)
        }

        private fun write(name: String) {
            val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
            writer.visit(Opcodes.V11, Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER, name, null, "java/lang/Object", null)
            writer.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "run",
                "(Ljava/util/function/Consumer;Ljava/lang/Object;)V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitVarInsn(Opcodes.ALOAD, 1)
                visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/function/Consumer", "accept",
                    "(Ljava/lang/Object;)V", true)
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
            writer.visitEnd()
            File(dir, "$name.class").apply { parentFile.mkdirs() }.writeBytes(writer.toByteArray())
        }
    }

    /**
     * Defines Byte Buddy's classes from bytes it reads out of [classes] itself, with no code source,
     * as Robolectric's sandbox does, each definition seen by the agent's load observer. [alter]
     * stands for a loader that changes the bytes it defines; [resolves] false for one that resolves
     * no class file.
     */
    private class Sandbox(
        private val classes: ClassLoader,
        private val alter: (ByteArray) -> ByteArray = { it },
        private val resolves: Boolean = true,
    ) : ClassLoader(ReviewedChildrenTest::class.java.classLoader) {
        private val observer = TouchRecorder.LoadObserver(TouchRecorder())

        val agent: Class<*> get() = loadClass("net.bytebuddy.agent.ByteBuddyAgent")

        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(getClassLoadingLock(name)) {
            findLoadedClass(name) ?: if (!name.startsWith("net.bytebuddy.")) {
                super.loadClass(name, resolve)
            } else {
                val internal = name.replace('.', '/')
                // Closed, or Windows cannot delete the temporary directory it was read from.
                val bytes = alter(classes.getResourceAsStream("$internal.class")!!.use { it.readBytes() })
                defineClass(name, bytes, 0, bytes.size)
                    .also { observer.transform(this, internal, null, it.protectionDomain, bytes) }
            }
        }

        override fun getResource(name: String): URL? = if (resolves) classes.getResource(name) else null
    }

    /** [bytes], a class, with a field added: another class of the same name. */
    private fun withField(bytes: ByteArray): ByteArray {
        val writer = ClassWriter(0)
        ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitEnd() {
                visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "instrumented", "Z", null, null)
                super.visitEnd()
            }
        }, 0)
        return writer.toByteArray()
    }

    /** The command `ByteBuddyAgent.install` has the child run when it cannot find its own jar. */
    private fun temporaryAttacher(jar: ByteBuddyJar) = attacher(jar).also {
        it[3] = File(temp, "byteBuddyAttacher123.jar").path
        it[7] = File(temp, "byteBuddyAgent456.jar").path
    }

    /** The command `ByteBuddyAgent.install` has the child run, from [jar]. */
    private fun attacher(jar: ByteBuddyJar) = arrayOf(
        java, "-Dnet.bytebuddy.agent.attacher.dump=", "-cp", jar.dir.path, "net.bytebuddy.agent.Attacher",
        "com.sun.tools.attach.VirtualMachine", pid, jar.dir.path, "false", "",
    )

    private fun drained(recorder: TouchRecorder) = recorder.drain().map { it[0] to it[1] }

    @Test
    fun `Byte Buddy's attacher started by ByteBuddyAgent at a reviewed version touches nothing`(@TempDir dir: File) {
        val jar = ByteBuddyJar(dir, "1.15.4")
        val recorder = TouchRecorder()

        jar.startFrom(jar.agent, recorder::childProcess, attacher(jar))

        assertEquals(emptyList(), drained(recorder))
        assertTrue(ReviewedChildren.reviewed(jar.agent, attacher(jar), false))
        assertTrue(ReviewedChildren.reviewed(jar.nested, attacher(jar), false), "a class nested in it")
    }

    @Test
    fun `the attacher started by another class touches every class`(@TempDir dir: File) {
        val jar = ByteBuddyJar(dir, "1.15.4")
        val recorder = TouchRecorder()

        jar.startFrom(jar.other, recorder::childProcess, attacher(jar))

        assertEquals(listOf(AgentContract.TOUCH_ALL to "a child process was started"), drained(recorder))
        assertFalse(ReviewedChildren.reviewed(jar.other, attacher(jar), false))
        assertFalse(ReviewedChildren.reviewed(null, attacher(jar), false))
    }

    @Test
    fun `a child started while the agent is already recording touches every class without a review`(
        @TempDir dir: File,
    ) {
        val jar = ByteBuddyJar(dir, "1.15.4")
        val recorder = TouchRecorder()
        recorder.inside.set(true)
        try {
            jar.startFrom(jar.agent, recorder::childProcess, attacher(jar))
        } finally {
            recorder.inside.remove()
        }

        assertEquals(listOf(AgentContract.TOUCH_ALL to "a child process was started"), drained(recorder))
    }

    @Test
    fun `the attacher of a Byte Buddy version not reviewed, or of none read, is not reviewed`(@TempDir dir: File) {
        for (version in listOf("1.13.0", "1.18.18", null)) {
            val jar = ByteBuddyJar(File(dir, version ?: "none"), version)
            assertFalse(ReviewedChildren.reviewed(jar.agent, attacher(jar), false), "$version")
        }
    }

    @Test
    fun `the version of a multi-release jar is read from its root, not beside the versioned class`(
        @TempDir dir: File,
    ) {
        val classes = ByteBuddyJar(File(dir, "classes"), "1.17.7")
        val jar = File(dir, "byte-buddy-agent-1.17.7.jar")
        JarOutputStream(jar.outputStream(), Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.MULTI_RELEASE] = "true"
        }).use { out ->
            val agent = File(classes.dir, "net/bytebuddy/agent/ByteBuddyAgent.class").readBytes()
            for ((name, bytes) in listOf(
                "net/bytebuddy/agent/ByteBuddyAgent.class" to agent,
                "META-INF/versions/9/net/bytebuddy/agent/ByteBuddyAgent.class" to agent,
                "META-INF/maven/net.bytebuddy/byte-buddy-agent/pom.properties" to "version=1.17.7\n".toByteArray(),
            )) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
        URLClassLoader(arrayOf(jar.toURI().toURL()), null).use { loader ->
            val agent = loader.loadClass("net.bytebuddy.agent.ByteBuddyAgent")
            val command = attacher(classes)
            command[3] = jar.path
            command[7] = jar.path
            assertTrue(loader.getResource("net/bytebuddy/agent/ByteBuddyAgent.class").toString()
                .contains("META-INF/versions/9/"), "the JDK reads the versioned copy")
            assertTrue(ReviewedChildren.reviewed(agent, command, false))
        }
    }

    @Test
    fun `the attacher is not reviewed while the environment sets launcher options`(@TempDir dir: File) {
        val jar = ByteBuddyJar(dir, "1.15.4")
        assertFalse(ReviewedChildren.reviewed(jar.agent, attacher(jar), true))
    }

    @Test
    fun `Byte Buddy's temporary copies of the attacher and the agent are reviewed`(@TempDir dir: File) {
        val jar = ByteBuddyJar(dir, "1.15.4")
        val command = attacher(jar)
        command[3] = File(temp, "byteBuddyAttacher123.jar").path
        command[7] = File(temp, "byteBuddyAgent456.jar").path
        command[9] = "=an argument"
        assertTrue(ReviewedChildren.reviewed(jar.agent, command, false))
    }

    @Test
    fun `any other command from ByteBuddyAgent is not reviewed`(@TempDir dir: File) {
        val jar = ByteBuddyJar(dir, "1.15.4")
        val elsewhere = File(dir, "elsewhere.jar").path
        val changes = mapOf<String, (Array<String>) -> Unit>(
            "a native agent" to { it[8] = "true" },
            "another JVM" to { it[6] = "1" },
            "another launcher" to { it[0] = "/usr/bin/java" },
            "a second class path entry" to { it[3] = it[3] + File.pathSeparator + elsewhere },
            "another class path entry" to { it[3] = elsewhere },
            "another agent jar" to { it[7] = elsewhere },
            "a temporary jar of another name" to { it[3] = File(temp, "acme.jar").path },
            "another main class" to { it[4] = "com.acme.Main" },
            "another attach type" to { it[5] = "com.acme.VirtualMachine" },
            "another option" to { it[1] = "-javaagent:" + elsewhere },
        )
        for ((change, apply) in changes) {
            assertFalse(ReviewedChildren.reviewed(jar.agent, attacher(jar).also(apply), false), change)
        }
        assertFalse(ReviewedChildren.reviewed(jar.agent, attacher(jar).copyOf(9), false), "a shorter command")
        assertFalse(ReviewedChildren.reviewed(jar.agent, arrayOf(*attacher(jar), "more"), false), "a longer one")
        assertFalse(ReviewedChildren.reviewed(jar.agent, null, false), "no command")
        assertFalse(ReviewedChildren.reviewed(jar.agent, "a string", false), "a command of another type")
    }

    @Test
    fun `the attacher of a ByteBuddyAgent a sandbox defined from its jar's bytes, with no code source, is reviewed`(
        @TempDir dir: File,
    ) {
        val jar = ByteBuddyJar(File(dir, "classes"), "1.15.4")
        val agent = Sandbox(jar.loader).agent
        assertEquals(null, agent.protectionDomain.codeSource?.location, "no code source, as in Robolectric's sandbox")
        val recorder = TouchRecorder()

        jar.startFrom(agent, recorder::childProcess, temporaryAttacher(jar))

        assertEquals(emptyList(), drained(recorder))
        assertTrue(ReviewedChildren.reviewed(agent, temporaryAttacher(jar), false))

        // A multi-release jar, whose class file the loader resolves to the versioned copy, which
        // differs from the one at the root.
        val packed = File(dir, "byte-buddy-agent-1.17.7.jar")
        JarOutputStream(packed.outputStream(), Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.MULTI_RELEASE] = "true"
        }).use { out ->
            val bytes = File(jar.dir, "net/bytebuddy/agent/ByteBuddyAgent.class").readBytes()
            for ((name, content) in listOf(
                "net/bytebuddy/agent/ByteBuddyAgent.class" to withField(bytes),
                "META-INF/versions/9/net/bytebuddy/agent/ByteBuddyAgent.class" to bytes,
                "META-INF/maven/net.bytebuddy/byte-buddy-agent/pom.properties" to "version=1.17.7\n".toByteArray(),
            )) {
                out.putNextEntry(ZipEntry(name))
                out.write(content)
                out.closeEntry()
            }
        }
        URLClassLoader(arrayOf(packed.toURI().toURL()), null).use { classes ->
            assertTrue(ReviewedChildren.reviewed(Sandbox(classes).agent, temporaryAttacher(jar), false), "from a jar")
        }
    }

    @Test
    fun `the attacher of a ByteBuddyAgent defined with no code source from bytes no reviewed jar holds is not reviewed`(
        @TempDir dir: File,
    ) {
        val jar = ByteBuddyJar(dir, "1.15.4")
        // The loader defines bytes of its own making, as an instrumenting loader would.
        val instrumented = Sandbox(jar.loader, alter = ::withField)
        val recorder = TouchRecorder()
        jar.startFrom(instrumented.agent, recorder::childProcess, temporaryAttacher(jar))

        assertEquals(listOf(AgentContract.TOUCH_ALL to "a child process was started"), drained(recorder))
        assertFalse(ReviewedChildren.reviewed(Sandbox(jar.loader, resolves = false).agent, temporaryAttacher(jar), false),
            "a loader that resolves no class file")
        // The same class with no code source, whose definition the agent did not see.
        val unseen = object : ClassLoader(ReviewedChildrenTest::class.java.classLoader) {
            val agent: Class<*> = File(dir, "net/bytebuddy/agent/ByteBuddyAgent.class").readBytes()
                .let { defineClass("net.bytebuddy.agent.ByteBuddyAgent", it, 0, it.size) }

            override fun getResource(name: String): URL? = jar.loader.getResource(name)
        }
        assertFalse(ReviewedChildren.reviewed(unseen.agent, temporaryAttacher(jar), false), "a definition not seen")
    }
}
