package io.github.zeuspizza.yoriwake.gradle.wiring

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class AgentJarTest {

    @TempDir
    lateinit var dir: Path

    private val cache: File get() = File(dir.toFile(), AgentJar.DIRECTORY)

    @Test
    fun `the same bytes leave the agent untouched`() {
        val jar = AgentJar.extractTo(cache, byteArrayOf(1, 2, 3))
        jar.setLastModified(1_000_000_000_000)

        AgentJar.extractTo(cache, byteArrayOf(1, 2, 3))

        assertEquals(1_000_000_000_000, jar.lastModified())
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows may refuse to replace an open file")
    fun `another version's agent is replaced whole, so a test JVM that opened it keeps what it opened`() {
        val jar = AgentJar.extractTo(cache, byteArrayOf(1, 2, 3))
        Files.newInputStream(jar.toPath()).use { opened ->
            AgentJar.extractTo(cache, byteArrayOf(4, 5, 6))

            assertContentEquals(byteArrayOf(1, 2, 3), opened.readBytes())
        }
        assertContentEquals(byteArrayOf(4, 5, 6), jar.readBytes())
        assertEquals(listOf(AgentJar.RESOURCE), jar.parentFile.list()!!.toList())
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows has no POSIX permissions")
    fun `the agent is as readable as any file the build writes`() {
        val jar = AgentJar.extractTo(cache, byteArrayOf(1, 2, 3))
        val other = File(cache, "other").apply { writeText("x") }

        assertEquals(Files.getPosixFilePermissions(other.toPath()), Files.getPosixFilePermissions(jar.toPath()))
    }

    @Test
    fun `a file that cannot be replaced is taken when it holds the bytes by then, and named when it does not`() {
        val target = File(cache, "held.jar").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1)) }
        // Another build puts [content] there first, and holds it open.
        fun replace(content: ByteArray) = replaceWhole(target, byteArrayOf(4, 5, 6)) { _, to ->
            Files.write(to, content)
            throw IOException("in use")
        }

        replace(byteArrayOf(4, 5, 6))
        assertContains(assertFailsWith<IOException> { replace(byteArrayOf(7)) }.message.orEmpty(), target.path)

        assertEquals(listOf("held.jar"), cache.list()!!.toList())
    }

    @Test
    fun `threads of two copies of the plugin look at one jar and replace it one at a time`() {
        val copies = List(2) { copyOfThePlugin() }
        assertNotSame(copies[0], copies[1])
        val inside = AtomicInteger()
        val most = AtomicInteger()
        val target = File(cache, AgentJar.RESOURCE)

        sideBySide(8) { n ->
            // Two spellings of the path, as two projects may give it.
            val spelled = if (n % 4 < 2) target else File(cache, "../${AgentJar.DIRECTORY}/${AgentJar.RESOURCE}")
            oneAtATimeOf(copies[n % 2])(spelled) {
                most.accumulateAndGet(inside.incrementAndGet(), ::maxOf)
                Thread.sleep(20)
                inside.decrementAndGet()
            }
        }

        assertEquals(1, most.get())
    }

    @Test
    fun `every thread of two copies of the plugin finds the agent in place`() {
        val copies = List(2) { copyOfThePlugin() }
        val bytes = ByteArray(1_000_000) { it.toByte() }
        repeat(10) { round ->
            val fresh = File(cache, "$round")
            sideBySide(8) { n ->
                val jar = copies[n % 2].loadClass(AgentJar::class.java.name)
                // The public ones only: a lambda in it compiles to a private method of the same parameters.
                val extract = jar.methods.single {
                    it.name.startsWith("extractTo") && it.parameterTypes.toList() == listOf(File::class.java, ByteArray::class.java)
                }
                val extracted = extract.unwrapped(jar.getField("INSTANCE").get(null), fresh, bytes) as File
                assertContentEquals(bytes, extracted.readBytes())
            }
            assertEquals(listOf(AgentJar.RESOURCE), fresh.list()!!.toList())
        }
    }

    @Test
    fun `an agent that cannot be put in place yet is tried again`() {
        val blocked = File(cache, "${AgentJar.RESOURCE}/held").apply { mkdirs() }
        val freed = thread {
            Thread.sleep(100)
            // On Windows a try that looks at the directory may refuse the delete.
            while (blocked.exists() && !blocked.delete()) Thread.sleep(1)
            while (blocked.parentFile.isDirectory && !blocked.parentFile.delete()) Thread.sleep(1)
        }

        val jar = AgentJar.extractTo(cache, byteArrayOf(1, 2, 3))

        freed.join()
        assertContentEquals(byteArrayOf(1, 2, 3), jar.readBytes())
        assertEquals(listOf(AgentJar.RESOURCE), cache.list()!!.toList())
    }

    @Test
    fun `a read or a move that fails is tried again until the time is up, and then fails as the last one did`() {
        val target = File(cache, "held.jar")
        val tries = AtomicInteger()
        val move = { from: Path, to: Path ->
            if (tries.incrementAndGet() < 3) throw IOException("in use")
            Files.move(from, to)
            Unit
        }
        oneAtATime(target) { replaceWhole(target, byteArrayOf(1), move) }
        assertEquals(3, tries.get())
        assertContentEquals(byteArrayOf(1), target.readBytes())

        tries.set(0)
        val read = oneAtATime(target) {
            if (tries.incrementAndGet() < 3) throw FileNotFoundException("$target (used by another process)")
            target.readBytes()
        }
        assertContentEquals(byteArrayOf(1), read)

        tries.set(0)
        val failure = assertFailsWith<IOException> {
            oneAtATime(target, patienceMillis = 1_000) {
                tries.incrementAndGet()
                replaceWhole(target, byteArrayOf(2)) { _, _ -> throw IOException("in use") }
            }
        }
        assertContains(failure.message.orEmpty(), "could not replace $target")
        assertTrue(tries.get() > 1, "tried ${tries.get()} times")
        assertEquals(listOf("held.jar"), cache.list()!!.toList())
    }

    @Test
    fun `a thread that waits to try again keeps no other from the jar`() {
        val target = File(cache, "held.jar")
        val failed = CountDownLatch(1)
        val other = AtomicBoolean()
        val passing = thread {
            failed.await()
            oneAtATime(target) { other.set(true) }
        }

        oneAtATime(target, patienceMillis = 5_000) {
            failed.countDown()
            if (!other.get()) throw IOException("in use")
        }

        passing.join()
    }

    @Test
    fun `a file that cannot be read back either is named with what kept it from being replaced`() {
        val target = File(cache, "held.jar").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1)) }
        Assumptions.assumeTrue(target.setReadable(false) && !target.canRead(), "this user reads any file")

        val failure = assertFailsWith<IOException> { replaceWhole(target, byteArrayOf(2)) { _, _ -> throw IOException("in use") } }

        assertContains(failure.message.orEmpty(), "could not replace $target")
        assertContains(failure.message.orEmpty(), "in use")
        assertEquals(listOf("held.jar"), cache.list()!!.toList())
    }

    @Test
    fun `a thread that is interrupted while it waits to try again stops at once`() {
        val tries = AtomicInteger()
        try {
            assertFailsWith<IOException> {
                oneAtATime(File(cache, "held.jar"), patienceMillis = 60_000) {
                    tries.incrementAndGet()
                    Thread.currentThread().interrupt()
                    throw IOException("in use")
                }
            }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertEquals(1, tries.get())
    }

    /** A loader with its own classes of this package, as a project with its own build script class path has. */
    private fun copyOfThePlugin(): ClassLoader = object : ClassLoader(javaClass.classLoader) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(getClassLoadingLock(name)) {
            if (!name.startsWith(AgentJar::class.java.packageName + ".")) return super.loadClass(name, resolve)
            findLoadedClass(name) ?: parent.getResourceAsStream(name.replace('.', '/') + ".class")!!.use {
                val bytes = it.readBytes()
                defineClass(name, bytes, 0, bytes.size)
            }
        }
    }

    private fun oneAtATimeOf(copy: ClassLoader): (File, () -> Any?) -> Unit {
        val function = copy.loadClass(AgentJar::class.java.packageName + ".ReplaceWholeKt").getMethod(
            "oneAtATime", File::class.java, Long::class.java, Function0::class.java,
        )
        return { target, step -> function.unwrapped(null, target, 2_000L, step) }
    }

    private fun java.lang.reflect.Method.unwrapped(on: Any?, vararg arguments: Any?): Any? = try {
        invoke(on, *arguments)
    } catch (e: InvocationTargetException) {
        throw e.targetException
    }

    /** Runs [step] on [threads] threads that start together, and fails as the first that fails. */
    private fun sideBySide(threads: Int, step: (Int) -> Unit) {
        val start = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            pool.invokeAll(List(threads) { n -> Callable { start.await(); step(n) } }).forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }
}
