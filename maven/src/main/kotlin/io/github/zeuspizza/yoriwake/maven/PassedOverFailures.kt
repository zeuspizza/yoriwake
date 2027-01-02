package io.github.zeuspizza.yoriwake.maven

import org.apache.maven.execution.MavenExecutionRequest
import org.apache.maven.execution.MavenSession
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom

/**
 * Whether the build may pass though a test of [found] failed. Failsafe's tests fail it only at the
 * `verify` goal, which may be another execution's, reading the same summary.
 */
internal fun passesOver(session: MavenSession, project: MavenProject, found: TestExecutions.Found, fork: Recording.ForkEnvironment): Boolean {
    fun written(of: Any?, name: String) = (of as? Xpp3Dom)?.getChild(name)?.value?.let { fork.resolved(project, it) ?: it }
    val ignored = (listOf(found.plugin.configuration) + found.plugin.executions.map { it.configuration }).map { written(it, "testFailureIgnore") }
    if (session.request.reactorFailureBehavior == MavenExecutionRequest.REACTOR_FAIL_NEVER) return true
    if ((ignored + Declines.property(project, session, "maven.test.failure.ignore")).any(ForkFailures::ignores)) return true
    return found.failsafe && found.plugin.executions.none { "verify" in it.goals && TestExecutions.inVerify(it) && written(it.configuration, "summaryFile") == written(found.execution.configuration, "summaryFile") }
}
