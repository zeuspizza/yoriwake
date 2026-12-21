package io.github.zeuspizza.yoriwake.agent.select

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.function.UnaryOperator
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

/** The map a test JVM read, compared with the one its change set was computed for. */
class AnotherMapTest {

    private fun map(dir: File, digest: String = "a", commit: String = "c1"): File = dir.apply {
        File(this, AgentContract.CAPTURE_COMMIT_FILE).writeText(commit + "\n")
        File(this, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("7\n")
        File(this, AgentContract.MAP_DIGEST_FILE).writeText("sha256 $digest\n")
    }

    private fun inputs(vararg properties: Pair<String, String>): UnaryOperator<String?> {
        val values = mapOf(*properties)
        return UnaryOperator { values[it] }
    }

    @Test
    fun `the map the change set was computed for refuses nothing`(@TempDir dir: File) {
        val given = inputs(AgentContract.CHANGE_SET_MAP_PROPERTY to FilterRule.mapIdentity(map(dir)))

        assertSame(given, FilterRule.refuseAnotherMap(given, dir))
    }

    @Test
    fun `another commit, another digest, a missing part or no map refuses`(@TempDir dir: File) {
        val given = inputs(
            AgentContract.CHANGE_SET_MAP_PROPERTY to FilterRule.mapIdentity(map(dir)),
            AgentContract.SELECT_PROPERTY to "true",
        )
        val changes = listOf<(File) -> Unit>(
            { map(it, commit = "c2") },
            { map(it, digest = "b") },
            { File(it, AgentContract.MAP_DIGEST_FILE).delete() },
            { it.listFiles()!!.forEach(File::delete) },
        )
        for (change in changes) {
            change(map(dir))
            val checked = FilterRule.refuseAnotherMap(given, dir)

            assertEquals(AgentContract.CHANGE_SET_STALE_KIND, checked.apply(AgentContract.REFUSED_KIND_PROPERTY))
            assertEquals(Verdict.DAEMON_REFUSED, FilterRule.verdictFor(checked, null, "[engine:junit-jupiter]", true))
            assertEquals("true", checked.apply(AgentContract.SELECT_PROPERTY))
        }
    }

    @Test
    fun `a map that appears where there was none refuses`(@TempDir dir: File) {
        val none = FilterRule.mapIdentity(dir)
        val given = inputs(AgentContract.CHANGE_SET_MAP_PROPERTY to none)
        assertSame(given, FilterRule.refuseAnotherMap(given, dir))

        assertNotEquals(none, FilterRule.mapIdentity(map(dir)))
        assertEquals(AgentContract.CHANGE_SET_STALE_KIND, FilterRule.refuseAnotherMap(given, dir).apply(AgentContract.REFUSED_KIND_PROPERTY))
    }

    @Test
    fun `a refusal the build made keeps its own reason, and a run given no map compares none`(@TempDir dir: File) {
        val refused = inputs(
            AgentContract.CHANGE_SET_MAP_PROPERTY to "other",
            AgentContract.REFUSED_PROPERTY to "a constant changed",
        )
        assertSame(refused, FilterRule.refuseAnotherMap(refused, dir))
        val unset = inputs(AgentContract.SELECT_PROPERTY to "true")
        assertSame(unset, FilterRule.refuseAnotherMap(unset, dir))
    }
}
