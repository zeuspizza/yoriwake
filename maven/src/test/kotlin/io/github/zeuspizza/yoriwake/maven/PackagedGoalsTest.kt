package io.github.zeuspizza.yoriwake.maven

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PackagedGoalsTest {

    private val coordinates = "io.github.zeuspizza:yoriwake-maven-plugin"

    @Test
    fun `a goal in a reactor before package names the command that packages`() {
        for (goals in listOf(
            listOf("yoriwake:explain"), listOf("test-compile", "yoriwake:explain"), listOf("clean", "yoriwake:explain"),
            listOf("$coordinates:0.12.0:explain"), listOf("$coordinates:explain"), listOf("yoriwake:explain@mine"),
        )) {
            assertContains(assertNotNull(packageWarning(goals, 2), "$goals"), "run mvn package -DskipTests yoriwake:explain")
        }
    }

    @Test
    fun `a goal after package, or another goal, needs none`() {
        for (goals in listOf(
            listOf("package", "yoriwake:explain"), listOf("clean", "verify", "yoriwake:doctor"), listOf("install", "yoriwake:query"),
            listOf("verify"), listOf("yoriwake:audit"), listOf("test"), listOf("com.acme:other-maven-plugin:explain"),
        )) {
            assertNull(packageWarning(goals, 2), "$goals")
        }
    }

    @Test
    fun `a goal Maven looks up in the project is told from every other`() {
        for (goal in listOf("yoriwake:doctor", "yoriwake:audit", "yoriwake:explain@mine", "yoriwake:0.12.0:doctor", "$coordinates:replay")) {
            assertTrue(asksLookedUpGoal(listOf("package", goal)), goal)
        }
        for (goal in listOf("verify", "$coordinates:0.12.0:doctor", "help:effective-pom", "com.acme:yoriwake-maven-plugin:doctor")) {
            assertFalse(asksLookedUpGoal(listOf("package", goal)), goal)
        }
    }

    @Test
    fun `one module alone needs a phase that compiles it, not its jar`() {
        assertNull(packageWarning(listOf("test-compile", "yoriwake:explain"), 1))
        assertNotNull(packageWarning(listOf("yoriwake:explain"), 1))
        assertNotNull(packageWarning(listOf("clean", "yoriwake:explain"), 1))
    }

    @Test
    fun `only the doctor without a phase says it leaves the argLine out`() {
        assertContains(assertNotNull(packageWarning(listOf("yoriwake:doctor"), 1)), "does not check JaCoCo's agent")
        assertFalse("JaCoCo" in assertNotNull(packageWarning(listOf("test-compile", "yoriwake:doctor"), 2)))
        assertFalse("JaCoCo" in assertNotNull(packageWarning(listOf("yoriwake:explain"), 2)))
    }

    @Test
    fun `the integration tests' agent can be missing only once the phase that prepares it has run`() {
        for ((phase, unit, integration) in listOf(
            Triple("test-compile", true, false), Triple("package", true, false), Triple("pre-integration-test", true, true),
            Triple("verify", true, true), Triple("clean", false, false),
        )) {
            assertEquals(unit, agentPrepared(listOf(phase, "yoriwake:explain"), "prepare-agent"), phase)
            assertEquals(integration, agentPrepared(listOf(phase, "yoriwake:explain"), "prepare-agent-integration"), phase)
        }
    }

    @Test
    fun `a build reaches the tests from their phase on, or by a test plugin's goal`() {
        for (goal in listOf("test", "package", "verify", "deploy", "surefire:test", "org.apache.maven.plugins:maven-failsafe-plugin:integration-test")) {
            assertTrue(reachesTests(listOf("clean", goal)), goal)
        }
        assertFalse(reachesTests(listOf("clean", "compile", "test-compile", "dependency:tree", "yoriwake:doctor")))
        assertTrue(asksYoriwake(listOf("clean", "yoriwake:audit")))
        assertTrue(asksYoriwake(listOf("io.github.zeuspizza:yoriwake-maven-plugin:0.14.0:doctor")))
        assertFalse(asksYoriwake(listOf("verify", "jacoco:report")))
    }

    @Test
    fun `an answering goal asked to run no test runs none, by either switch`() {
        fun asked(goals: List<String>, vararg properties: Pair<String, String>) = answersWithoutTests(goals, mapOf(*properties)::get)
        val query = listOf("package", "yoriwake:query")
        assertTrue(asked(query, "skipTests" to "true"))
        assertTrue(asked(query, "maven.test.skip.exec" to ""))
        assertTrue(asked(listOf("package", "yoriwake:related"), "maven.test.skip.exec" to "true"))
        assertFalse(asked(query, "skipTests" to "false"))
        assertFalse(asked(query, "skipITs" to "true"))
        assertFalse(asked(listOf("verify", "yoriwake:doctor")))
        assertFalse(asked(listOf("install"), "skipTests" to "true"))
        // What the replay leaves out of the builds it starts: the switch when it is on, nothing else.
        assertTrue(skipsAnswerTests("skipTests", "true"))
        assertFalse(skipsAnswerTests("skipTests", "false"))
        assertFalse(skipsAnswerTests("skipITs", "true"))
    }

    @Test
    fun `the command runs no test`() = assertEquals("mvn package -DskipTests yoriwake:query", packaged("query"))
}
