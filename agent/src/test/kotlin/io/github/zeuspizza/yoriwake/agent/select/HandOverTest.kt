package io.github.zeuspizza.yoriwake.agent.select

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class HandOverTest {

    private fun digest(vararg handed: Pair<String, String>) = handed.toMap().let { map -> HandOver.digest { map[it] } }

    /**
     * One added later is in none of the lists until someone says what it may change: left out of the digest by
     * mistake, two runs that differ in it would pass for one, and a test be lost.
     */
    @Test
    fun `every property a test JVM can be handed is in the digest or on one of the lists beside it`() {
        val contract = AgentContract::class.java.declaredFields.filter { it.name.endsWith("_PROPERTY") }.map { it.get(null).toString() }
        val listed = HandOver.DIGESTED + HandOver.WHO_RUNS + HandOver.ASKED_FOR
        assertEquals(listed.size, listed.toSet().size)
        assertEquals(contract.toSet(), listed.toSet())
    }

    @Test
    fun `two runs handed something else have two digests, whichever property it is`() {
        val none = digest()
        val digests = HandOver.DIGESTED.flatMap { listOf(digest(it to ""), digest(it to "a"), digest(it to "b")) } + none
        assertEquals(digests.size, digests.toSet().size)
        assertNotEquals(digest("yoriwake.change.classes" to "a\u0000", "yoriwake.change.bytes" to "b"), digest("yoriwake.change.classes" to "a", "yoriwake.change.bytes" to "\u0000b"))
    }

    @Test
    fun `who runs it and the names of the changed files are in no digest`() =
        (HandOver.WHO_RUNS + HandOver.ASKED_FOR).forEach { assertEquals(digest(), digest(it to "a"), it) }
}
