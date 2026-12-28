package io.github.zeuspizza.yoriwake.gradle.bytecode

import java.io.File
import java.net.URLClassLoader
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import org.jacoco.core.analysis.Analyzer
import org.jacoco.core.analysis.IClassCoverage
import org.jacoco.core.data.ExecutionDataStore
import org.jacoco.core.data.SessionInfoStore
import org.jacoco.core.instr.Instrumenter
import org.jacoco.core.runtime.LoggerRuntime
import org.jacoco.core.runtime.RuntimeData
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Asks JaCoCo itself what it sees of each case: which lines it reports as run, and which of the others may have run. */
class LeftByExceptionTest {

    @TempDir
    lateinit var dir: File

    /**
     * Compiles `Subject` with [members], calls each of [calls] on a new one, whatever they throw, and
     * answers the numbers of the marks (`// a`) on the lines that ran and on those that may have.
     */
    private fun marks(members: String, vararg calls: String): Pair<Set<String>, Set<String>> {
        val source = "public class Subject {\n$members\nint fail() { throw new IllegalStateException(\"x\"); }\nint one() { return 1; }\n}\n"
        val file = File(dir, "Subject.java").apply { writeText(source) }
        check(ToolProvider.getSystemJavaCompiler().run(null, null, null, "-g", "-d", dir.path, file.path) == 0)
        val bytes = File(dir, "Subject.class").readBytes()
        val runtime = LoggerRuntime()
        val data = RuntimeData()
        runtime.startup(data)
        val instrumented = Instrumenter(runtime).instrument(bytes, "Subject")
        val loader = object : ClassLoader(URLClassLoader(emptyArray(), null)) {
            override fun findClass(name: String): Class<*> = defineClass(name, instrumented, 0, instrumented.size)
        }
        val type = loader.loadClass("Subject")
        val subject = type.getDeclaredConstructor().newInstance()
        calls.forEach { call -> runCatching { type.getDeclaredMethod(call).apply { isAccessible = true }.invoke(subject) } }
        val store = ExecutionDataStore()
        data.collect(store, SessionInfoStore(), false)
        runtime.shutdown()
        lateinit var seen: IClassCoverage
        Analyzer(store) { seen = it }.analyzeClass(bytes, "Subject")
        val ran = (seen.firstLine..seen.lastLine).filterTo(HashSet()) { seen.getLine(it).instructionCounter.coveredCount > 0 }
        val left = LeftByException.lines(bytes, ran).values.flatten().toSet()
        val marked = source.lines().withIndex().filter { "// " in it.value }.associate { it.index + 1 to it.value.substringAfter("// ").trim() }
        return ran.mapNotNullTo(sortedSetOf(), marked::get) to left.mapNotNullTo(sortedSetOf(), marked::get)
    }

    @Test
    fun `a method whose only call throws may have run, and what follows the call has not`() {
        val (ran, left) = marks("int m() {\n fail(); // a\n int b = 2; // b\n return b; // c\n}", "m")
        assertEquals(emptySet(), ran)
        assertEquals(setOf("a"), left)
    }

    @Test
    fun `the lines before a call that throws have run too where nothing noted them`() {
        // The call's own line starts with a note, so the assignment before it is seen to run.
        val (ran, left) = marks("int m() {\n int a = 1; // a\n fail(); // b\n return a; // c\n}", "m")
        assertEquals(setOf("a"), ran)
        assertEquals(setOf("b"), left)
        // A division is no call: nothing is noted between the two lines.
        val (divided, may) = marks("int zero = 0;\nint d() {\n int a = 1; // a\n return a / zero; // b\n}", "d")
        assertEquals(emptySet(), divided)
        assertEquals(setOf("a", "b"), may)
    }

    @Test
    fun `a branch nothing took says so where its first line cannot throw`() {
        val branch = "int m() {\n if (one() == 2) { // a\n return 7; // b\n }\n return 1; // c\n}"
        val (ran, left) = marks(branch, "m")
        assertEquals(setOf("a", "c"), ran)
        assertEquals(emptySet(), left)
    }

    @Test
    fun `a branch that throws an exception of its own is unexecuted, one that starts with a call is not known`() {
        val (_, thrown) = marks("int m() {\n if (one() == 2) { // a\n throw new IllegalArgumentException(\"n \" + one2); // b\n }\n return 1; // c\n}\nint one2 = 2;", "m")
        assertEquals(emptySet(), thrown)
        val (_, called) = marks("int m() {\n if (one() == 2) { // a\n fail(); // b\n one(); // c\n }\n return 1; // d\n}", "m")
        assertEquals(setOf("b"), called)
    }

    @Test
    fun `a call that threw in one test is not known where another test took the other branch`() {
        val (ran, left) = marks("boolean on;\nint m() {\n if (on) // a\n return fail(); // b\n on = true; // c\n return 1; // d\n}", "m", "m")
        assertEquals(setOf("a", "c", "d"), ran)
        assertEquals(setOf("b"), left)
    }

    @Test
    fun `a throw caught in the method leaves the line, and the handler is seen to run`() {
        val (ran, left) = marks("int m() {\n try {\n fail(); // a\n one(); // b\n } catch (IllegalStateException e) {\n return 2; // c\n }\n return 1; // d\n}", "m")
        assertEquals(setOf("c"), ran)
        assertEquals(setOf("a"), left)
    }

    @Test
    fun `a field of this read by a getter cannot throw`() {
        val (ran, left) = marks("int f = 3;\nint get() {\n return f; // a\n}", "one")
        assertEquals(emptySet(), ran)
        assertEquals(emptySet(), left)
    }
}
