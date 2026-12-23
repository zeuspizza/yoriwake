package io.github.zeuspizza.yoriwake.maven

import org.apache.maven.execution.ExecutionEvent
import org.codehaus.plexus.util.xml.Xpp3Dom

/** Turns every Surefire and Failsafe execution off, whatever its POM says; see [answersWithoutTests]. */
internal object SkippedTests : ChainedListener.Hooks {

    override fun started(event: ExecutionEvent) {
        val execution = event.mojoExecution ?: return
        // Failsafe's `verify` too: it would fail on the summary an earlier run left.
        val verifies = execution.artifactId == Recording.FAILSAFE && execution.goal == "verify"
        if (!verifies && !ReplayTrial.isTest(execution.artifactId, execution.goal)) return
        val configuration = execution.configuration ?: Xpp3Dom("configuration")
        (configuration.getChild("skipTests") ?: Xpp3Dom("skipTests").also(configuration::addChild)).value = "true"
        execution.configuration = configuration
    }

    override fun ended(event: ExecutionEvent, succeeded: Boolean) = Unit
}
