package io.github.zeuspizza.yoriwake.maven

import org.apache.maven.execution.MavenSession

/**
 * Lets one execution or goal of an invocation print the advice on tests that share a JVM. Kept in the
 * session, which the modules of a `-T` build and the goals that run no test share.
 */
internal object AdvisedOnce {

    /** A name, as the session may hold several copies of the plugin. */
    private const val KEY = "io.github.zeuspizza.yoriwake.advisedOnce"

    /** True for the first to ask in [session]'s invocation. */
    fun first(session: MavenSession): Boolean = session.repositorySession.data.set(KEY, null, true)
}
