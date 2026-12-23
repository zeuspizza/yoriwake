package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The scope record exists to be compared, so every test here is about two runs agreeing or not.
 */
class EffectiveScopeTest {

    @Test
    fun `records includes and excludes, both of them`() {
        val serialized = EffectiveScope(listOf("com.acme.*"), listOf("com.acme.generated.*")).serialize()

        assertEquals(
            listOf(
                EffectiveScope.HEADER,
                "include\tcom.acme.*",
                "exclude\tcom.acme.generated.*",
            ).joinToString("\n", postfix = "\n"),
            serialized,
        )
    }

    @Test
    fun `a reordering by some other plugin is not a change of scope`() {
        // JaCoCo's pattern lists are sets in all but type; comparing them as written would force a
        // full run whenever another plugin appends in a different order.
        assertEquals(
            EffectiveScope(listOf("a.*", "b.*"), listOf("x.*", "y.*")).serialize(),
            EffectiveScope(listOf("b.*", "a.*"), listOf("y.*", "x.*")).serialize(),
        )
    }

    @Test
    fun `an exclude added since capture makes the scope compare unequal`() {
        // A host that excludes a package must not produce a map indistinguishable from one where
        // nothing tested it.
        val before = EffectiveScope(listOf("com.acme.*"), emptyList()).serialize()
        val after = EffectiveScope(listOf("com.acme.*"), listOf("com.acme.legacy.*")).serialize()

        assert(before != after)
    }

    @Test
    fun `instrumenting everything is a scope, not the absence of one`() {
        // Empty includes means "the whole classpath", which is a real answer and must not serialize
        // to nothing -- a reader treats an empty record as "we do not know" and refuses.
        val serialized = EffectiveScope(emptyList(), emptyList()).serialize()

        assertEquals(EffectiveScope.HEADER + "\n", serialized)
    }

    private val agent = "-javaagent:/x/org.jacoco.agent-0.8.12-runtime.jar"

    @Test
    fun `reads includes and excludes off the JaCoCo agent a command line hands the JVM`() {
        val scope = EffectiveScope.fromAgentArguments(
            listOf("-Xmx1g", "$agent=destfile=/t/jacoco.exec,includes=dev.demo.*:dev.demo.lib.*,excludes=dev.demo.gen.*"),
        )

        assertEquals(EffectiveScope(listOf("dev.demo.*", "dev.demo.lib.*"), listOf("dev.demo.gen.*")), scope)
    }

    @Test
    fun `an agent without includes instruments everything`() {
        assertEquals(EffectiveScope(emptyList(), emptyList()), EffectiveScope.fromAgentArguments(listOf("$agent=destfile=/t/jacoco.exec")))
        assertEquals(EffectiveScope(emptyList(), emptyList()), EffectiveScope.fromAgentArguments(listOf(agent)))
    }

    @Test
    fun `an agent whose path holds a space reads the same`() {
        // Surefire hands the fork a quoted argument whole, its quotes removed.
        val scope = EffectiveScope.fromAgentArguments(
            listOf("-javaagent:/my repo/org.jacoco.agent-0.8.12-runtime.jar=destfile=/t/jacoco.exec,includes=dev.demo.*"),
        )

        assertEquals(EffectiveScope(listOf("dev.demo.*"), emptyList()), scope)
    }

    @Test
    fun `a comma inside an option's value splits nothing`() {
        // As JaCoCo's agent reads its options.
        val arguments = listOf("$agent=destfile=/a,b/jacoco.exec,includes=dev.demo.*")

        assertEquals(EffectiveScope(listOf("dev.demo.*"), emptyList()), EffectiveScope.fromAgentArguments(arguments))
        assertEquals("/a,b/jacoco.exec", EffectiveScope.agentOptions(arguments)?.get("destfile"))
    }

    @Test
    fun `no agent, two agents or an option that does not read is no scope`() {
        assertNull(EffectiveScope.fromAgentArguments(listOf("-Xmx1g", "-javaagent:/x/other-agent.jar=includes=a.*")))
        assertNull(EffectiveScope.fromAgentArguments(listOf("$agent=includes=a.*", "$agent=includes=b.*")))
        assertNull(EffectiveScope.fromAgentArguments(listOf("$agent=dumponexit,destfile=/t/jacoco.exec")))
    }

    @Test
    fun `prefixes keep a scope only when every include is one of them`() {
        fun kept(prefixes: List<String>, vararg includes: String) = EffectiveScope(includes.toList(), emptyList()).keptBy(prefixes)
        val prefixes = listOf("com.acme.app", "com.acme.One")

        assertTrue(kept(prefixes, "com.acme.app.*", "com.acme.One"))
        assertTrue(kept(prefixes, "com.acme.app.inner.*", "com.acme.app*"))
        assertFalse(kept(prefixes, "com.acme.app.*", "com.acme.*"))
        assertFalse(kept(prefixes, "com.acme.app.*", "*"))
        assertFalse(kept(prefixes, "com.acme.app.*.api.*"))
        assertFalse(kept(prefixes, "com.acme.app.?"))
        // One entry, two patterns: JaCoCo splits it.
        assertFalse(kept(prefixes + "com.acme.One:org.gen", "com.acme.One:org.gen.*"))
        // As the prefix was cut from it, which no class name starts with.
        assertFalse(kept(prefixes + "*.core", "com.acme.app.*", "*.core.*"))
        // No includes is every class, and so is no prefix.
        assertFalse(kept(prefixes))
        assertTrue(kept(emptyList(), "*.core.*"))
    }

    @Test
    fun `a pattern with slashes is the same prefix as one with dots`() {
        for (include in listOf("org.a.*", "org.a.**", "org/a/*", "org/a/**", "org/a.*", "org.a/**")) {
            assertEquals("org.a", EffectiveScope.prefixOf(include), include)
            assertTrue(EffectiveScope(listOf(include), emptyList()).keptBy(listOf("org.a")), include)
            assertFalse(EffectiveScope(listOf(include), emptyList()).keptBy(listOf("org.ab")), include)
        }
        assertEquals("org.a.Outer\$Inner", EffectiveScope.prefixOf("org/a/Outer\$Inner*"))
        assertEquals("org.a.One", EffectiveScope.prefixOf("org/a/One"))
        assertEquals("", EffectiveScope.prefixOf("**"))
        // No class name begins with what is left of these.
        assertEquals("*.core", EffectiveScope.prefixOf("*.core.*"))
        assertEquals("**.core", EffectiveScope.prefixOf("**/core/**"))
        assertFalse(EffectiveScope(listOf("org/a/**", "**/core/**"), emptyList()).keptBy(listOf("org.a", "**.core")))
        // Records kept by a prefix with slashes hold no class: names have dots.
        assertFalse(EffectiveScope(listOf("org/a/*"), emptyList()).keptBy(listOf("org/a/")))
    }

    @Test
    fun `a pattern with slashes is recorded as the agent had it`() {
        val scope = EffectiveScope.fromAgentArguments(listOf("$agent=includes=org/a/**:org.b.*,excludes=**/Gen*"))

        assertEquals(EffectiveScope(listOf("org/a/**", "org.b.*"), listOf("**/Gen*")), scope)
        assertEquals("${EffectiveScope.HEADER}\ninclude\torg.b.*\ninclude\torg/a/**\nexclude\t**/Gen*\n", scope!!.serialize())
    }
}
