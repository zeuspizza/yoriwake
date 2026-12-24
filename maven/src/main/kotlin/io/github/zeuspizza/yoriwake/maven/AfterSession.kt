package io.github.zeuspizza.yoriwake.maven

import org.apache.maven.execution.MavenSession
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.function.Consumer

/**
 * What the goals of an invocation leave for its end, when every module's have run. Kept in the
 * session as classes of the JDK, since the session may hold several copies of the plugin.
 */
internal object AfterSession {

    private const val KEY = "io.github.zeuspizza.yoriwake.afterSession"

    /** Set once the end of the invocation printed the table of settings of its first recording. */
    private const val PRINTED = "io.github.zeuspizza.yoriwake.settingsTablePrinted"

    /** Runs [action] as the invocation ends, telling it whether that already printed a table of settings. */
    fun add(session: MavenSession, action: (tablePrinted: Boolean) -> Unit) {
        val data = session.repositorySession.data
        data.set(KEY, null, ConcurrentLinkedQueue<Consumer<Boolean>>())
        @Suppress("UNCHECKED_CAST")
        (data.get(KEY) as Queue<Consumer<Boolean>>).add(Consumer { action(it) })
    }

    /** Prints [table], then runs what was added, each once however many copies of the plugin ask. */
    fun run(session: MavenSession, table: List<String>, print: (String) -> Unit) {
        val data = session.repositorySession.data
        if (table.isNotEmpty() && data.set(PRINTED, null, true)) table.forEach(print)
        @Suppress("UNCHECKED_CAST")
        val actions = data.get(KEY) as? Queue<Consumer<Boolean>> ?: return
        while (true) (actions.poll() ?: return).accept(data.get(PRINTED) == true)
    }
}
