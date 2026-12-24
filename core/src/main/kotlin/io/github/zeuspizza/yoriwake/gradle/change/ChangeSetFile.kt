package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The files a build hands its test JVMs beside the map, one per build process: two builds running the
 * same task at once share the map directory, and a test JVM that read the other build's change set
 * would skip a test its own change reaches. So would a build whose last look finds no comparison to
 * repeat, another build having read and deleted it.
 *
 * Ask for a name when the task runs, never while configuring: a reused configuration-cache entry
 * would carry the name of the process that stored it.
 */
internal object ChangeSetFile {

    /** What tells this build's process from any other sharing the map directory. */
    val process: String by lazy { idOf(ProcessHandle.current().pid()) }

    /** The change set of [process]'s selecting run; see [AgentContract.CHANGE_SET_FILE]. */
    fun of(mapDir: File, process: String = this.process) = File(mapDir, "${AgentContract.CHANGE_SET_FILE}-$process")

    /** Maven's contract properties for [process]'s test JVMs; see [AgentContract.RUN_FILE]. */
    fun runFile(mapDir: File, process: String = this.process) = File(mapDir, "$RUN-$process.properties")

    /** What [process]'s Gradle test task compared of its classpath, for its last look before the tests start. */
    fun compared(mapDir: File, process: String = this.process) = File(mapDir, "$COMPARED-$process")

    internal fun idOf(pid: Long, machine: String = this.machine) = "$machine-$pid"

    /**
     * Deletes the files of builds that ended, and those of a yoriwake that kept one per task. Nothing
     * deletes a build's own at its end: a failed test task runs no later action. Whether another
     * machine's process still runs cannot be told, so its files go once no build would still read them.
     */
    fun sweep(mapDir: File) {
        val files = mapDir.listFiles() ?: return
        for (file in files) {
            val named = NAMED.matchEntire(file.name)
            val over = when {
                named == null -> file.name in SHARED
                named.groupValues[1] == machine -> named.groupValues[2].toLongOrNull()?.let { ProcessHandle.of(it).isEmpty } ?: true
                else -> file.lastModified() < System.currentTimeMillis() - TimeUnit.DAYS.toMillis(OTHERS_KEPT_DAYS)
            }
            if (over) runCatching { file.delete() }
        }
    }

    private const val OTHERS_KEPT_DAYS = 2L

    private val RUN = AgentContract.RUN_FILE.removeSuffix(".properties")

    private const val COMPARED = "classpath-files.compared"

    /** The names of a yoriwake that kept one per task. */
    private val SHARED = setOf(AgentContract.CHANGE_SET_FILE, AgentContract.RUN_FILE, COMPARED)

    /** A file of any kind, or the temporary one it is written through. */
    private val NAMED = Regex("""(?:${AgentContract.CHANGE_SET_FILE}|$RUN|${Regex.escape(COMPARED)})-(.+)-(\d+)(?:\.properties)?(?:\.tmp)?""")

    /**
     * Where a process id is unique: containers sharing a checkout number their processes alike, and can
     * share a host name too. Never looked up over the network, which can take seconds.
     */
    private val machine: String by lazy {
        val host = runCatching { File("/proc/sys/kernel/hostname").readText().trim() }.getOrNull()?.takeIf(String::isNotEmpty)
            ?: System.getenv("COMPUTERNAME")
            ?: System.getProperty("os.name")
        val pids = runCatching { Files.readSymbolicLink(Path.of("/proc/self/ns/pid")).toString() }.getOrNull().orEmpty()
        (host + pids.filter(Char::isDigit).let { if (it.isEmpty()) "" else ".$it" }).replace(Regex("[^A-Za-z0-9.]+"), "_")
    }
}
