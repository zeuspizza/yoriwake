package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.report.Audit
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/** What an execution's facts say of the framework it runs on. */
class RunDeclinesTest {

    private fun reported(framework: String, junit4Provider: String? = null, named: String? = null, parallelism: String? = null) =
        RunDeclines.Facts(framework, parallelism, agentMissing = false, fromRepository = emptyList(), junit4Provider, named).reported

    @Test
    fun `plain JUnit 4 is reported on the Platform where Surefire runs it there, unless it runs in parallel`() {
        assertEquals(Audit.TaskFacts.PLATFORM, reported(Audit.TaskFacts.JUNIT4))
        assertEquals(Audit.TaskFacts.JUNIT4, reported(Audit.TaskFacts.JUNIT4, junit4Provider = "surefire-junit4"))
        // Surefire runs the provider the POM names, from 3.6 too.
        assertEquals(Audit.TaskFacts.JUNIT4, reported(Audit.TaskFacts.JUNIT4, named = "surefire-junit4"))
        // recordSequentially, which a Platform label would offer, does not cover it.
        assertEquals(Audit.TaskFacts.JUNIT4, reported(Audit.TaskFacts.JUNIT4, parallelism = "Surefire's parallel=methods"))
        assertEquals(Audit.TaskFacts.PLATFORM, reported(Audit.TaskFacts.PLATFORM, parallelism = "junit.jupiter.execution.parallel.enabled"))
        assertEquals("TestNG", reported("TestNG"))
    }
}
