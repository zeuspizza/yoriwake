package io.github.zeuspizza.yoriwake.agent.engines

import io.github.zeuspizza.yoriwake.agent.capture.AgentLookup
import io.github.zeuspizza.yoriwake.agent.capture.CaptureAccess
import io.github.zeuspizza.yoriwake.agent.capture.JacocoAgent
import io.github.zeuspizza.yoriwake.agent.capture.ProbeReporter
import io.github.zeuspizza.yoriwake.agent.capture.ProbeResult
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.ServiceLoader
import java.util.function.Supplier
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformEventsTest {

    private class RecordingReporter : ProbeReporter {
        val results = mutableListOf<ProbeResult>()
        override fun report(result: ProbeResult) {
            results += result
        }
    }

    private class FakeAgent(
        private val version: String = "0.8.12",
        private val data: ByteArray = ByteArray(64),
        private val failure: Throwable? = null,
    ) : JacocoAgent {
        override fun version(): String = failure?.let { throw it } ?: version
        override fun takeExecutionData(): ByteArray = data
    }

    private fun runProbe(lookup: Supplier<AgentLookup.Result>): RecordingReporter {
        val reporter = RecordingReporter()
        PlatformEvents(lookup, reporter).probeAndReport()
        return reporter
    }

    @Test
    fun `reports the agent version when the agent is reachable`() {
        val reporter = runProbe { AgentLookup.Result.found(FakeAgent(version = "0.8.12")) }

        val result = reporter.results.single()
        assertTrue(result.isReachable)
        assertEquals("0.8.12", result.version())
        // Taking execution data would reset away classes initialised before the probe, so the
        // startup window would begin at the probe instead of at JVM start.
        assertEquals(0, result.executionDataBytes())
    }

    @Test
    fun `degrades to a diagnostic when the agent classes are absent`() {
        val reason = CaptureAccess.notOnClasspath(
            ClassNotFoundException("org.jacoco.agent.rt.RT")
        )
        val reporter = runProbe { AgentLookup.Result.missing(reason) }

        val result = reporter.results.single()
        assertFalse(result.isReachable)
        assertContains(result.diagnostic(), "not visible to this classloader")
    }

    @Test
    fun `degrades to a diagnostic when the classes load but no agent is running`() {
        val reason = CaptureAccess.notAttached(IllegalStateException("agent not started"))
        val reporter = runProbe { AgentLookup.Result.missing(reason) }

        assertContains(reporter.results.single().diagnostic(), "no agent is running")
    }

    @Test
    fun `never propagates a lookup failure into the build under measurement`() {
        val reporter = RecordingReporter()

        // Must be swallowed: the listener must never break the suite it runs in.
        PlatformEvents(
            { throw NoClassDefFoundError("org/jacoco/agent/rt/RT") },
            reporter,
        ).probeAndReport()

        assertContains(reporter.results.single().diagnostic(), "NoClassDefFoundError")
    }

    @Test
    fun `never propagates a failure from the agent itself`() {
        val reporter = runProbe {
            AgentLookup.Result.found(FakeAgent(failure = UnsupportedOperationException("boom")))
        }

        assertContains(reporter.results.single().diagnostic(), "Agent found but unusable")
    }

    /** Whether the listener takes a plan that starts now, told by its probe. */
    private fun takesAPlan(): Boolean {
        val reporter = RecordingReporter()
        val events = PlatformEvents({ AgentLookup.Result.found(FakeAgent()) }, reporter)
        events.testPlanExecutionStarted(null)
        events.testPlanExecutionFinished(null)
        return reporter.results.isNotEmpty()
    }

    @Test
    fun `under nestedLauncherStrict a plan started while a launcher discovers is nested, and nothing is taken of it`() {
        val discovery = DiscoveryEvents()
        try {
            discovery.launcherDiscoveryStarted(null)
            assertFalse(PlatformEvents.nestedInDiscovery(), "without the setting")
            assertTrue(takesAPlan(), "without the setting")

            System.setProperty(AgentContract.NESTED_LAUNCHER_STRICT_PROPERTY, "true")
            assertTrue(PlatformEvents.nestedInDiscovery())
            assertFalse(takesAPlan())
        } finally {
            discovery.launcherDiscoveryFinished(null)
            assertFalse(PlatformEvents.nestedInDiscovery(), "once the discovery is done")
            assertTrue(takesAPlan(), "once the discovery is done")
            System.clearProperty(AgentContract.NESTED_LAUNCHER_STRICT_PROPERTY)
        }
    }

    @Test
    fun `the discovery listener is discoverable through the JUnit Platform service loader`() {
        val listeners = ServiceLoader.load(
            org.junit.platform.launcher.LauncherDiscoveryListener::class.java, PlatformEventsTest::class.java.classLoader,
        ).toList()

        assertTrue(listeners.any { it is DiscoveryEvents }, "found ${listeners.map { it::class.java.name }}")
    }

    @Test
    fun `is discoverable through the JUnit Platform service loader`() {
        val listeners = ServiceLoader.load(
            org.junit.platform.launcher.TestExecutionListener::class.java,
            PlatformEventsTest::class.java.classLoader,
        ).toList()

        assertTrue(
            listeners.any { it is PlatformEvents },
            "not registered via META-INF/services; found ${listeners.map { it::class.java.name }}",
        )
    }

    @Test
    fun `exposes a public no-arg constructor for ServiceLoader`() {
        // Kotlin defaulted constructor parameters make ServiceLoader fail on a host classpath
        // without kotlin-stdlib.
        val ctor = PlatformEvents::class.java.getConstructor()
        assertTrue(java.lang.reflect.Modifier.isPublic(ctor.modifiers))
    }

    @Test
    fun `no-arg construction does not require any dependency beyond the JUnit Platform`() {
        // Constructing through reflection the way ServiceLoader does, with no Kotlin types involved.
        val instance = PlatformEvents::class.java.getConstructor().newInstance()
        assertTrue(instance is org.junit.platform.launcher.TestExecutionListener)
    }
}

class ProbeReporterTest {

    @Test
    fun `appends a readable line per result`() {
        val target = File.createTempFile("yoriwake-probe", ".txt").also { it.delete() }
        try {
            ProbeReporter.ToFile(target, true).report(ProbeResult.reachable("0.8.12", 128))
            ProbeReporter.ToFile(target, true).report(ProbeResult.failed("nope"))

            val lines = target.readLines()
            assertEquals(2, lines.size)
            assertContains(lines[0], "REACHABLE jacoco=0.8.12 executionDataBytes=128")
            assertContains(lines[1], "FAILED nope")
        } finally {
            target.delete()
        }
    }

    /** The lines yoriwake prints while [action] runs. */
    private fun printed(action: () -> Unit): List<String> {
        val stdout = System.out
        val printed = ByteArrayOutputStream()
        System.setOut(PrintStream(printed, true))
        try {
            action()
        } finally {
            System.setOut(stdout)
        }
        return printed.toString().lines().filter { it.startsWith("[yoriwake]") }
    }

    @Test
    fun `prints what went wrong and nothing else, and the probe file holds both`() {
        val target = File.createTempFile("yoriwake-probe", ".txt").also { it.delete() }
        try {
            val lines = printed {
                val reporter = ProbeReporter.ToFile(target, true)
                reporter.report(ProbeResult.reachable("0.8.12", 128))
                reporter.report(ProbeResult.captured(3, "records", 0))
                reporter.report(ProbeResult.failed("nope"))
                reporter.report(ProbeResult.captured(3, "records", 2))
            }

            assertEquals(listOf("[yoriwake] FAILED nope", "[yoriwake] CAPTURED records=3 failures=2 dir=records"), lines)
            assertEquals(listOf("REACHABLE", "CAPTURED", "FAILED", "CAPTURED"), target.readLines().map { it.substringBefore(' ') })
        } finally {
            target.delete()
        }
    }

    @Test
    fun `an agent that is not there is printed only where the build asked for a capture`() {
        val property = AgentContract.RECORDS_DIR_PROPERTY
        val before = System.getProperty(property)
        try {
            // What a Gradle run that leaves tests out hands the test JVM.
            System.setProperty(property, "")
            assertEquals(emptyList(), printed { ProbeReporter.ToFile().report(ProbeResult.failed("nope")) })
            System.setProperty(property, "records")
            assertEquals(listOf("[yoriwake] FAILED nope"), printed { ProbeReporter.ToFile().report(ProbeResult.failed("nope")) })
        } finally {
            if (before == null) System.clearProperty(property) else System.setProperty(property, before)
        }
    }

    @Test
    fun `no probe file is written unless the property names one, capture off or on`() {
        // The listener runs in every test JVM of a host build, so it must not write here.
        val formerDefault = File("build/yoriwake-agent-probe.txt").also { it.delete() }
        assertEquals(null, System.getProperty(CaptureAccess.PROBE_FILE_PROPERTY))
        val records = File.createTempFile("yoriwake-records", "").let { it.delete(); it.mkdirs(); it }
        try {
            val found = Supplier { AgentLookup.Result.found(object : JacocoAgent {
                override fun version() = "0.8.12"
                override fun takeExecutionData() = ByteArray(0)
            }) }
            PlatformEvents(found, ProbeReporter.ToFile(), null).probeAndReport()
            PlatformEvents(found, ProbeReporter.ToFile(), records).probeAndReport()

            assertFalse(formerDefault.exists(), "a probe file was written with no property set")
        } finally {
            records.deleteRecursively()
        }
    }

    @Test
    fun `an unwritable target does not surface to the caller`() {
        val dir = File.createTempFile("yoriwake-probe-dir", "").let { it.delete(); it.mkdirs(); it }
        try {
            ProbeReporter.ToFile(dir, true).report(ProbeResult.failed("x"))
        } finally {
            dir.delete()
        }
    }
}
