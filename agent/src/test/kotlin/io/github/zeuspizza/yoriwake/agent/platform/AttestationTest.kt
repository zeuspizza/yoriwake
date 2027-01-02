package io.github.zeuspizza.yoriwake.agent.platform

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.engines.PlatformEvents
import io.github.zeuspizza.yoriwake.agent.engines.TestIdentifiers
import io.github.zeuspizza.yoriwake.agent.host.HostBuild
import io.github.zeuspizza.yoriwake.agent.select.DependsOn
import io.github.zeuspizza.yoriwake.agent.select.HandOver
import io.github.zeuspizza.yoriwake.agent.select.SelectionRun
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.platform.engine.TestDescriptor
import org.junit.platform.engine.TestTag
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor
import org.junit.platform.launcher.TestIdentifier
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a test JVM says of a run the build expects to run no test. */
class AttestationTest {

    private val names = listOf(
        AgentContract.ATTESTATION_DIR_PROPERTY, AgentContract.SELECT_PROPERTY, AgentContract.PROJECT_DIR_PROPERTY,
        AgentContract.CHANGED_PATHS_PROPERTY, AgentContract.DEPENDS_ON_TESTS_PROPERTY,
    )
    private val before = names.associateWith { System.getProperty(it) }
    private val own = Attestation.current

    @TempDir
    lateinit var dir: File

    @BeforeEach
    fun fresh() {
        Attestation.current = Attestation()
        names.forEach(System::clearProperty)
        System.setProperty(AgentContract.ATTESTATION_DIR_PROPERTY, dir.path)
    }

    @AfterEach
    fun restore() {
        Attestation.current = own
        before.forEach { (name, value) -> if (value == null) System.clearProperty(name) else System.setProperty(name, value) }
    }

    private fun listener() = PlatformEvents()

    private fun engine() = TestIdentifiers.emptyPlan().roots.single()

    private fun said(): String? = File(dir, HostBuild.current().workerId()).takeIf(File::isFile)?.readText()

    private fun handed() = HandOver.digest { System.getProperty(it) }

    @Test
    fun `a run of engines alone says that nothing started, and what it was handed`() {
        System.setProperty(AgentContract.SELECT_PROPERTY, "true")
        Attestation.servedBy(SelectionRun())
        listener().executionStarted(engine())
        Attestation.planFinished()
        assertEquals(Attestation.text(handed(), false, false), said())
    }

    private fun after(event: PlatformEvents.(TestIdentifier) -> Unit, of: TestIdentifier): String? {
        fresh()
        listener().event(of)
        Attestation.planFinished()
        return said()
    }

    /** A class whose factory gives no test still runs its `@BeforeAll`, and a skipped one its conditions. */
    @Test
    fun `a container counts as a test does, started, skipped or added while it runs`() {
        val below = TestIdentifiers.plan("A", "a").let { (_, container, tests) -> tests + container }
        val events = listOf<PlatformEvents.(TestIdentifier) -> Unit>({ executionStarted(it) }, { executionSkipped(it, "") }, { dynamicTestRegistered(it) })
        events.forEach { event ->
            below.forEach { assertEquals(Attestation.text("", true, false), after(event, it)) }
            assertEquals(Attestation.text("", false, false), after(event, engine()))
        }
    }

    /** Any plan a test starts is one: this JVM's own listener is told of the one this test runs in. */
    @Test
    fun `a plan a running test starts says nothing for the JVM`() {
        assertTrue(PlatformEvents.planExecuting(), "this test runs in no plan yoriwake's listener was told of")
        listener().run {
            testPlanExecutionStarted(TestIdentifiers.emptyPlan())
            testPlanExecutionFinished(TestIdentifiers.emptyPlan())
        }
        assertEquals(null, said())
    }

    private class Tagged(private vararg val tags: String) :
        AbstractTestDescriptor(UniqueId.forEngine("junit-jupiter").append("class", "A").append("method", "a()"), "a") {
        override fun getType() = TestDescriptor.Type.TEST
        override fun getTags() = tags.map(TestTag::create).toSet()
    }

    /** The next change's names may match where these do not. */
    @Test
    fun `a tag or an entry that is compared with the changed paths is told, whether one matches or not`() {
        fun asked(vararg tags: String, entry: String? = null): Boolean {
            fresh()
            System.setProperty(AgentContract.SELECT_PROPERTY, "true")
            System.setProperty(AgentContract.PROJECT_DIR_PROPERTY, "app")
            System.setProperty(AgentContract.CHANGED_PATHS_PROPERTY, "docs/a.md")
            entry?.let { System.setProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY, it) }
            SelectionFilter(false).apply(Tagged(*tags))
            Attestation.planFinished()
            return "asked-for-a-path true" in said().orEmpty()
        }
        assertEquals(false, asked("slow"))
        assertEquals(true, asked("${DependsOn.TAG_PREFIX}/docs/a.md"))
        assertEquals(true, asked("${DependsOn.TAG_PREFIX}/docs/b.md"))
        assertEquals(true, asked(entry = DependsOn.Declared.encode("docs/b.md", listOf("*A"))))
    }
}
