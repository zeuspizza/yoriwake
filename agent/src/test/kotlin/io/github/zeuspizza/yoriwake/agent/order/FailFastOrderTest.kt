package io.github.zeuspizza.yoriwake.agent.order

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** What several test plans of one JVM say together: a host may run each class in a plan of its own. */
class FailFastOrderTest {

    private fun after(vararg plans: String): String? =
        plans.fold(null as String?) { earlier, now -> FailFastOrder.settle(earlier, now) }

    @Test
    fun `one plan in fail-fast order says so for the JVM, and one without Jupiter tests says nothing`() {
        val ordered = AgentContract.ORDER_FAIL_FAST
        val none = AgentContract.ORDER_OFF_NO_JUPITER
        val build = AgentContract.ORDER_OFF_BUILD_ORDER

        assertEquals(ordered, after(ordered, none))
        assertEquals(ordered, after(none, ordered, build))
        assertEquals(ordered, after(build, ordered))
        assertEquals(build, after(none, build, none))
        assertEquals(none, after(none, none))
    }
}
