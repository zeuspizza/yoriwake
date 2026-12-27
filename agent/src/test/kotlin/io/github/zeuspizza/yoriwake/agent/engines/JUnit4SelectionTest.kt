package io.github.zeuspizza.yoriwake.agent.engines

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import junit.framework.TestCase
import io.github.zeuspizza.yoriwake.agent.select.writeSoloOrder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.runner.Request
import org.junit.runner.RunWith
import org.junit.runners.BlockJUnit4ClassRunner
import org.junit.runners.Parameterized
import org.junit.runners.Suite
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TwoTests {
    @org.junit.Test fun a() {}
    @org.junit.Test fun b() {}
}

@RunWith(Parameterized::class)
class Generated(@Suppress("unused") private val n: Int) {
    companion object {
        @JvmStatic @Parameterized.Parameters fun data() = listOf(arrayOf<Any>(1), arrayOf<Any>(2))
    }
    @org.junit.Test fun p() {}
}

open class Inherited {
    @org.junit.Test open fun inherited() {}
    @org.junit.Test open fun ignoredBelow() {}
    @org.junit.Test open fun overridden() {}
    @org.junit.Test open fun ignoredWithoutTest() {}
    @org.junit.Test @org.junit.Ignore fun ignored() {}
    fun helper() {}
}

class Inheriting : Inherited() {
    @org.junit.Test fun own() {}
    @org.junit.Test fun retried() {}
    @org.junit.Test @org.junit.Ignore override fun ignoredBelow() {}
    override fun overridden() {}
    @org.junit.Ignore override fun ignoredWithoutTest() {}
}

class LegacyPair : TestCase() {
    fun testOne() {}
    fun testTwo() {}
    fun test(n: Int) = n
}

class LegacyRenamed : TestCase() {
    fun testOne() {}
    override fun getName() = super.getName() + "[eu]"
}

class OwnRunner(type: Class<*>) : BlockJUnit4ClassRunner(type)

@RunWith(OwnRunner::class)
class RunByOwnRunner {
    @org.junit.Test fun a() {}
}

@RunWith(Suite::class)
@Suite.SuiteClasses(TwoTests::class)
class SuiteOfOthers

class Legacy : TestCase() {
    fun testOne() {}
}

class LegacySuite {
    companion object {
        @JvmStatic fun suite(): junit.framework.Test = junit.framework.TestSuite(Legacy::class.java)
    }
}

/**
 * Which runners a selecting run may leave out whole. A runner let through wrongly leaves out tests
 * it generates or borrows from another class, so only the exact runners that run a class's own
 * methods pass, and only while every test they describe is one of that class's methods.
 */
class JUnit4SelectionTest {

    private fun keepReason(type: Class<*>): String? {
        val runner = Request.aClass(type).runner
        val leaves = mutableListOf<Any>()
        JUnit4Selection.leavesOf(runner.description, leaves)
        return JUnit4Selection.keepReason(runner, runner.description.className, leaves)
    }

    @Test
    fun `JUnit 4's own runner over the class's own methods is judged`() {
        assertNull(keepReason(TwoTests::class.java))
    }

    @Test
    fun `JUnit 3's runner over a TestCase's own methods is judged`() {
        assertNull(keepReason(Legacy::class.java))
    }

    @Test
    fun `a runner that generates tests, or any runner not on the list, keeps its class`() {
        for (type in listOf(Generated::class.java, RunByOwnRunner::class.java, SuiteOfOthers::class.java)) {
            assertEquals(AgentContract.CLASS_RUNS_WHOLE_JUNIT4_RUNNER, keepReason(type), type.name)
        }
    }

    @Test
    fun `a class with a JUnit 3 suite method keeps its class`() {
        // JUnit runs it through a subclass of JUnit 3's runner, which is not that runner.
        assertEquals(AgentContract.CLASS_RUNS_WHOLE_JUNIT4_RUNNER, keepReason(LegacySuite::class.java))
    }

    @Test
    fun `JUnit 3's runner over another class's tests keeps its class`() {
        val runner = org.junit.internal.runners.JUnit38ClassRunner(junit.framework.TestSuite(Legacy::class.java, "Other"))
        val leaves = mutableListOf<Any>()
        JUnit4Selection.leavesOf(runner.description, leaves)

        assertEquals(AgentContract.CLASS_RUNS_WHOLE_JUNIT4_SHAPE,
            JUnit4Selection.keepReason(runner, "Other", leaves))
    }

    /** What a retry's filter leaves of [type]: [kept] alone. */
    private fun heldBack(type: Class<*>, kept: String, junit3: Boolean = false): Set<String> {
        val runner = Request.aClass(type).filterWith(org.junit.runner.Description.createTestDescription(type, kept)).runner
        val leaves = mutableListOf<Any>()
        JUnit4Selection.leavesOf(runner.description, leaves)
        assertEquals(1, leaves.size, "the filter kept more than $kept")
        return JUnit4Selection.heldBack(runner.description, leaves, junit3)
    }

    @Test
    fun `the tests a filter took out of the runner are the class's others, inherited ones included and ignored ones not`() {
        // JUnit runs an inherited test whose override carries no `@Test` of its own.
        assertEquals(setOf("own", "inherited", "overridden", "ignoredWithoutTest"), heldBack(Inheriting::class.java, "retried"))
        assertEquals(setOf("testTwo"), heldBack(LegacyPair::class.java, "testOne", junit3 = true))
    }

    @Test
    fun `nothing is held back from a runner no filter touched`() {
        // A TestCase that names its tests otherwise than its methods is no filtered one.
        for ((type, junit3) in listOf(Inheriting::class.java to false, LegacyPair::class.java to true, LegacyRenamed::class.java to true)) {
            val runner = Request.aClass(type).runner
            val leaves = mutableListOf<Any>()
            JUnit4Selection.leavesOf(runner.description, leaves)

            assertEquals(emptySet(), JUnit4Selection.heldBack(runner.description, leaves, junit3), type.name)
        }
    }

    /**
     * Whether a selecting run whose change reaches `com.acme.A` leaves [runner]'s class out, by a map of
     * [covered], each test's class. [failed] are the ids that failed in an earlier test JVM of the run.
     */
    private fun leavesOut(dir: File, runner: org.junit.runner.Runner, covered: Map<String, String>, vararg failed: String): Boolean {
        dir.resolve("raw/outcomes").mkdirs()
        dir.resolve("coverage.tsv").writeText(
            (covered + ("[engine:junit4]/[class:Alpha]/[method:a]" to "com.acme.A"))
                .map { (id, type) -> "SUCCESSFUL\t1000000\t$type\t$id\n" }.joinToString(""),
        )
        writeSoloOrder(dir)
        dir.resolve("schema-version").writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        dir.resolve("raw/outcomes/1-2.failures").run { if (failed.isNotEmpty()) writeText(failed.joinToString("") { "\t$it\n" }) }
        val set = mapOf(
            AgentContract.MAP_DIR_PROPERTY to dir.absolutePath, AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.A",
            AgentContract.SELECT_PROPERTY to "true",
        )
        val active = JUnit4Selection::class.java.getDeclaredField("active").apply { isAccessible = true }
        val before = active.get(null)
        set.forEach(System::setProperty)
        try {
            active.set(null, null)
            JUnit4Selection.activate()
            return JUnit4Selection.leaveOut(runner)
        } finally {
            set.keys.forEach(System::clearProperty)
            active.set(null, before)
        }
    }

    private fun idOf(type: Class<*>, method: String) = "[engine:junit4]/[class:${type.name}]/[method:$method]"

    @Test
    fun `a class is left out unless a test that failed earlier in the run is in it, one JUnit 3 names itself included`(@TempDir dir: File) {
        val renamed = idOf(LegacyRenamed::class.java, "testOne[eu]")
        val runner = Request.aClass(LegacyRenamed::class.java).runner

        assertTrue(leavesOut(File(dir, "passed"), runner, mapOf(renamed to "com.acme.B")))
        assertFalse(leavesOut(File(dir, "failed"), runner, mapOf(renamed to "com.acme.B"), renamed))
    }

    @Test
    fun `a class a filter left one test of is judged by the others too`(@TempDir dir: File) {
        val type = LegacyPair::class.java
        val filtered = Request.aClass(type).filterWith(org.junit.runner.Description.createTestDescription(type, "testOne")).runner
        val one = idOf(type, "testOne") to "com.acme.B"

        assertTrue(leavesOut(File(dir, "neither"), filtered, mapOf(one, idOf(type, "testTwo") to "com.acme.B")))
        assertFalse(leavesOut(File(dir, "other"), filtered, mapOf(one, idOf(type, "testTwo") to "com.acme.A")))
    }
}
