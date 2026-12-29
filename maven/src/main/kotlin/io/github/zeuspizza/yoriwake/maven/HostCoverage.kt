package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.completeRecords
import org.apache.maven.execution.MavenSession
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom
import org.jacoco.core.data.ExecutionDataReader
import org.jacoco.core.data.ExecutionDataStore
import org.jacoco.core.data.ExecutionDataWriter
import org.jacoco.core.data.SessionInfo
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * Gives the build's own JaCoCo file, [file], back what a run executed. The agent takes and resets
 * JaCoCo's data around every test, so what JaCoCo writes at JVM exit holds almost nothing, and the
 * build's `check` and `report` goals would read that.
 */
internal class HostCoverage(
    /** From [executionFile]: null when the agent writes no file as its JVM exits, or none that can be told. */
    private val file: File?,
    /** Whether this build declares a goal that reads coverage, so that a narrowed run's file needs a word. */
    private val read: Boolean,
    /** Record directories of an earlier run that could not be cleared: their tests are not this run's. */
    private val stale: Set<String> = emptySet(),
    /** Whether yoriwake added the agent itself: the build has no JaCoCo file, and reads none. */
    private val added: Boolean = false,
    /** Whether the agent adds to a file it finds, as by default. */
    private val appends: Boolean = true,
) {

    /** Called once the execution [name] has ended, its tests passed or not; [mapDir] holds its run's records. */
    fun restore(name: String, mapDir: File, info: (String) -> Unit, warn: (String) -> Unit) {
        if (added) return
        val records = runCatching {
            completeRecords(CoverageDecoder.recordsDir(mapDir)).filter { it.parentFile.name !in stale }
        }
        if (file == null) {
            if (records.getOrDefault(emptyList()).isNotEmpty()) {
                warn(
                    "[yoriwake] $name: JaCoCo's agent writes no file as its JVM exits, or its destfile could not be " +
                        "read, so a JaCoCo report or check of this run lacks its tests' coverage."
                )
            }
            return
        }
        val target = forkFile(file)
        records.mapCatching { appendCoverage(target, it) }.onFailure {
            warn(
                "[yoriwake] $name: could not add this run's coverage to $target ($it), so a JaCoCo report " +
                    "or check of this run reads only what JaCoCo wrote itself."
            )
        }
        if (read && runCatching { leftTestsOut(mapDir) }.getOrDefault(false)) {
            info(
                "[yoriwake] $name: this run adds the coverage of only the tests it ran to $target, so a JaCoCo " +
                    "report or check of it does not speak for the whole suite."
            )
        }
    }

    val path: String get() = file?.path.orEmpty()

    /** Whether the file was there before [start], of what an earlier build wrote. */
    fun olderThan(start: Long): Boolean = appends && file?.let(::forkFile)?.let { it.isFile && it.lastModified() < start } == true

    /** The file the run's agent wrote, or null when it wrote none [since] the run began, or the build has no JaCoCo of its own. */
    fun written(since: Long): File? = file?.takeUnless { added }?.let(::forkFile)?.takeIf { it.isFile && it.lastModified() >= since }

    companion object {
        /** The JaCoCo goals that read an execution file. */
        private val READING_GOALS = listOf("check", "report", "report-integration", "report-aggregate", "merge")

        /**
         * For an execution wired with [argLine], from the agent argument its test JVMs get: a
         * `destFile` may come from anywhere in the POM. Called before they write a record under [mapDir].
         */
        fun of(session: MavenSession, project: MavenProject, configuration: Xpp3Dom, argLine: String, mapDir: File): HostCoverage {
            fun text(value: String?) = forkText(project, session, value)
            val arguments = listOf(argLine, toolOptionsOf(configuration), launcherOptionsOf(configuration))
                .flatMap { splitArguments(text(it)) }
            val options = EffectiveScope.agentOptions(arguments)
            val file = options?.let { executionFile(it, workingDirectory(project, session, configuration)) }
            val read = goalsOf(session).any { it.contains("jacoco") } ||
                session.projects.any { module -> READING_GOALS.any { JacocoAdoption.executions(module, it).isNotEmpty() } }
            return HostCoverage(file, read, CoverageDecoder.recordsDir(mapDir).list().orEmpty().toSet(), JacocoAdoption.isAdded(project), options?.get("append") != "false")
        }
    }
}

private fun under(directory: File, path: String) = File(path).let { if (it.isAbsolute) it else File(directory, path) }

/** Where a test JVM of [configuration] starts: Maven takes a relative directory from the module's, wherever it was started itself. */
internal fun workingDirectory(project: MavenProject, session: MavenSession, configuration: Xpp3Dom): File =
    workingDirectory(project.basedir, forkText(project, session, configuration.getChild("workingDirectory")?.value))

/**
 * [text], a working directory as [forkText] gives it, below [basedir] when it is relative. Of one that
 * is a single expression nobody set Maven hands on nothing, and the test JVM starts in the module's;
 * one that Maven itself resolves stays marked.
 */
internal fun workingDirectory(basedir: File, text: String): File =
    text.trim().let { if (it.isEmpty() || it == UNKNOWN) basedir else under(basedir, it) }

/** Whether [directory], as [workingDirectory] gives it, holds no expression only Maven could resolve. */
internal fun isKnown(directory: File) = UNKNOWN !in directory.path

/** Whether [file] can be read here: not one below a directory of a fork's own, or one only Maven could resolve. */
internal fun isReadable(file: File) = isKnown(file) && FORK_NUMBER !in file.path

private fun forkText(project: MavenProject, session: MavenSession, value: String?): String = forkText(value) { name ->
    if (name == "basedir" || name == "project.basedir") project.basedir.path
    else Declines.property(project, session, name) ?: ofMaven(name)
}

/** Stands for the number Surefire gives each test JVM, which it fills in as it starts one. */
private const val FORK_NUMBER = "\u0001"

/** Stands for an expression nothing here can resolve. */
private const val UNKNOWN = "\u0002"

/** Stands for one that has a value, which only Maven knows; more than [UNKNOWN], so it is never taken for one nobody set. */
private const val OF_MAVEN = UNKNOWN + UNKNOWN

/** What stands for an expression of [name] that Maven gives a value though no property has the name; null for any other. */
internal fun ofMaven(name: String): String? = OF_MAVEN.takeIf { MAVEN_NAMES.containsMatchIn(name) }

/** What Maven's evaluator of a plugin's parameters resolves beside properties. */
private val MAVEN_NAMES = Regex("^(session|settings|project|pom|mojo|plugin)(\\.|$)|^basedir/|^(localRepository|reactorProjects|mojoExecution|executedProject)$")

private val FORK_NUMBER_NAMES = listOf("surefire.forkNumber", "surefire.threadNumber")

/**
 * [value] as a test JVM is handed it, each expression replaced by what [lookup] knows of its name.
 * One it does not know stays marked: dropped, it would leave the path of another file.
 */
internal fun forkText(value: String?, lookup: (String) -> String?): String {
    var text = value.orEmpty()
    // A property's value may hold expressions of its own, as the one `prepare-agent` sets does.
    repeat(NESTED_PROPERTIES) {
        text = resolveExpressions(text) { name ->
            if (name in FORK_NUMBER_NAMES) FORK_NUMBER else lookup(name) ?: UNKNOWN
        }.orEmpty()
    }
    return text
}

/** How deep one property may name another; bounded, since two may name each other. */
private const val NESTED_PROPERTIES = 8

/**
 * The execution file a JaCoCo agent given [options] writes as its JVM exits, started in
 * [workingDirectory]; [forkFile] fills in a fork number. Null when it writes none, because it hands
 * its data to a socket or to nobody, or when its path holds an expression [forkText] left marked.
 */
internal fun executionFile(options: Map<String, String>, workingDirectory: File): File? {
    if (options["output"].let { it != null && it != "file" } || options["dumponexit"] == "false") return null
    return under(workingDirectory, options["destfile"] ?: "jacoco.exec").takeIf { UNKNOWN !in it.path }
}

/**
 * [file], or for a build with a file per fork the one written last. Surefire numbers forks across
 * the whole build, so an execution's only test JVM need not be number 1, and coverage put in a file
 * no JVM of this run wrote would outlive the run under `append=false`.
 */
internal fun forkFile(file: File): File {
    if (FORK_NUMBER !in file.path) return file
    fun numbered(fork: Int) = File(file.path.replace(FORK_NUMBER, fork.toString()))
    return (1..MAX_FORKS).map(::numbered).filter(File::isFile).maxByOrNull(File::lastModified) ?: numbered(1)
}

/** More test JVMs than a build runs at a time. */
private const val MAX_FORKS = 512

/**
 * Appends the union of [records] to [file] as one session: a record for each test would grow the
 * file by the whole run's records on every build that does not clean. Does nothing without records.
 * [write] is a parameter so that a test can make it fail.
 */
internal fun appendCoverage(file: File, records: List<File>, write: (OutputStream, ByteArray) -> Unit = OutputStream::write) {
    // Before the lock, which holds up another test JVM's exit.
    val bytes = union(records) ?: return
    file.absoluteFile.parentFile.mkdirs()
    // Modules built side by side may share one file, and a second lock from one JVM is an error.
    synchronized(APPENDING) {
        // A stream as JaCoCo's own: an interrupt closes a channel in the middle of a write, not a stream.
        FileOutputStream(file, true).use { out ->
            // The lock JaCoCo's agent holds while it writes.
            out.channel.lock().use {
                val end = out.channel.size()
                try {
                    write(out, bytes)
                } catch (failure: Exception) {
                    // Half a block makes the whole file unreadable, what JaCoCo wrote included.
                    runCatching { out.channel.truncate(end) }.onFailure(failure::addSuppressed)
                    throw failure
                }
            }
        }
    }
}

private val APPENDING = Any()

/** The union of [records] as one session of an execution file, or null when none holds anything. */
private fun union(records: List<File>): ByteArray? {
    val store = ExecutionDataStore()
    var session: SessionInfo? = null
    records.filter { it.length() > 0 }.forEach { record ->
        record.inputStream().buffered().use { input ->
            ExecutionDataReader(input).apply {
                setExecutionDataVisitor(store::put)
                setSessionInfoVisitor { next ->
                    session = session?.let {
                        SessionInfo(it.id, minOf(it.startTimeStamp, next.startTimeStamp), maxOf(it.dumpTimeStamp, next.dumpTimeStamp))
                    } ?: next
                }
                read()
            }
        }
    }
    return session?.let { found ->
        ByteArrayOutputStream().also { out ->
            ExecutionDataWriter(out).apply {
                visitSessionInfo(found)
                store.accept(this)
                flush()
            }
        }.toByteArray()
    }
}

/** Whether a test JVM of the run whose decisions [mapDir] holds left a test out. */
internal fun leftTestsOut(mapDir: File): Boolean = mapDir.listFiles { file ->
    file.name.startsWith("${AgentContract.DECISIONS_FILE}.") && file.name.endsWith(AgentContract.DECISIONS_PART_SUFFIX)
}.orEmpty().any { part ->
    part.useLines { lines -> lines.any { !it.startsWith("#") && Tsv.split(it).getOrNull(1) == "excluded" } }
}
