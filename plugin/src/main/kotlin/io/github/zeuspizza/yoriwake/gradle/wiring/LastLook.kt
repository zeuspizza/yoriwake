package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord
import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.change.ReadByPath
import io.github.zeuspizza.yoriwake.gradle.change.KeptSources
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import io.github.zeuspizza.yoriwake.gradle.change.TrackedText
import io.github.zeuspizza.yoriwake.gradle.facts.HandedPlaces
import io.github.zeuspizza.yoriwake.gradle.facts.RealPaths
import io.github.zeuspizza.yoriwake.gradle.facts.handedAtStart
import io.github.zeuspizza.yoriwake.gradle.facts.modulesHolding
import org.gradle.api.Action
import org.gradle.api.Describable
import org.gradle.api.Task
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult
import java.io.File

/**
 * The classpath files a run that leaves tests out compared, and the task's configuration, looked at
 * again right before the test JVM starts.
 *
 * The plugin wires a `Test` task once every build script has run, and `doFirst` prepends, so its
 * comparisons run before every `doFirst` the build itself adds: a build-info file the build stamps
 * from git there is written after them. This action runs after those: registered when the plugin is
 * applied, and moved next to the task's own action once every build script has run (see [moveLast]).
 * When the run still narrows, or still leaves out what a selecting run ran, and a file moved since
 * it was compared, the whole suite runs; so it does when those actions hand the test JVM a path to a
 * module whose changed files the run left out. A selecting run's record also carries the configuration its
 * test JVM starts with, and leaves no record when fail-fast is on by now or once its tests start; a
 * complement whose configuration differs from that one runs every test. A run in which the build
 * placed an action of its own between this one and the task's own runs every test too: nothing the
 * plugin reads here is final then ([afterLastLook]). So does one under a setting of [strict] that
 * finds its gap, and a recording's environment says what it found. [agentArgument] is the plugin's
 * own `-javaagent` argument, which the configuration leaves out, and [secretNames] the build's, whose
 * values it holds as [SelectionRecord.configurationDigest] says.
 *
 * On every run it also leaves the decode the scope JaCoCo's agent starts with ([StartScope]), or none
 * when an action of the build's follows.
 *
 * With [environment] set, under `doFirstEnvironmentStrict`, it looks at the test JVM's environment
 * again too: a recording notes what those `doFirst` changed of it, and a selecting run compares it
 * with what the map's recording noted. A task whose own type runs the tests ([OwnTestType]) then runs
 * every test of a selecting or complement run: what it sets comes after this look.
 */
internal class LastLook(
    private val mapDir: File,
    private val agentArgument: String?,
    private val strict: Provider<StrictStart>,
    private val secretNames: Provider<List<String>>,
    /** The map this task's records go to: another task's, for the companion of a budgeted recording. */
    private val recordsInto: File = mapDir,
) : Action<Task> {

    /** Set by the wiring, once every build script has run; null leaves the environment to the look before the actions. */
    var environment: EnvironmentLook? = null

    override fun execute(task: Task) {
        val test = task as Test
        if (declinedUnderDevelocity(test)) return
        var late = runCatching { afterLastLook(actionNames(test)) }.getOrDefault(emptyList())
        StartScope.complete(mapDir, if (late.isEmpty()) JacocoSwap.agentScope(test) else null)
        // What such a type sets as it runs the tests, no look before them sees.
        val own = if (environment == null) null else OwnTestType.action(test)
        late = late + listOfNotNull(own)
        val strict = strict.get()
        val unseen = if (strict.names.isEmpty()) null else {
            val agents = foreignAgents(test)
            val wrapped = isWrapped(actionNames(test))
            runCatching { EnvironmentFingerprint.amendPending(recordsInto, strict.components(agents, wrapped)) }
                // Nothing recorded: the next selecting run runs everything.
                .onFailure { File(recordsInto, EnvironmentFingerprint.PENDING_FILE).delete() }
            strict.refusal(agents, wrapped)
        }
        environment?.record(test, mapDir, strict)
        val selecting = test.systemProperties[AgentContract.SELECT_PROPERTY]?.toString() == "true"
        val complementing = test.systemProperties[AgentContract.COMPLEMENT_RECORD_PROPERTY] != null
        if (!selecting && !complementing) {
            // A map recorded under another start refused first: what this start hides stands over it.
            if (unseen != null && test.systemProperties[AgentContract.REFUSED_KIND_PROPERTY]?.toString() in ENVIRONMENT_REFUSALS) {
                test.logger.lifecycle("[yoriwake] ${test.path}: ${unseen.second}. The whole suite runs.")
                refuse(test, unseen.first, unseen.second)
            }
            return
        }
        if (selecting) {
            // A run that runs everything leaves no record.
            if (late.isEmpty() && unseen == null) finishStart(test, strict) else runCatching { File(mapDir, SelectionRecord.START_FILE).delete() }
        }
        val handed = handOver(mapDir)
        val wasHanded = HANDED.remove(handed)
        val configured = if (complementing && late.isEmpty() && unseen == null) {
            val copy = runCatching { File(test.systemProperties[AgentContract.COMPLEMENT_RECORD_PROPERTY].toString()).readText() }
                .getOrNull()
            configurationMoved(copy) { configurationOf(test, agentArgument, secretNames.getOrElse(emptyList()), strict) }
        } else {
            null
        }
        val differs = if (selecting && late.isEmpty() && unseen == null) environment?.differs(test, mapDir, strict) else null
        if (configured != null || differs != null || late.isNotEmpty() || unseen != null) runCatching { handed.delete() }
        var pathHanded = false
        val moved = configured ?: unseen?.second ?: differs?.second ?: run {
            if (late.isNotEmpty()) return@run lateActions(late)
            // None where nothing was compared, as in a run that already runs every test. One that is
            // gone, as a build on another machine can delete it, reads as null and forces.
            if (!wasHanded && !handed.isFile) return
            val compared = runCatching { read(handed.readText()) }.getOrNull()
            runCatching { handed.delete() }
            whatMoved(compared, test.classpath.files) { again(test.classpath.files, it) }
                ?: handedLate(compared, test.classpath.files) { handedAtStart(test, HandedPlaces(it.rootDir, it.leftOutUnder.keys)) }?.also { pathHanded = true }
        } ?: return
        // Seen here alone, a source behind such a path is one the next edit must run the task for.
        if (pathHanded) KeptSources.keepAll(mapDir)
        // Left out by its record no more: the run is a full run that captures nothing.
        if (complementing) test.setSystemProperties(test.systemProperties - AgentContract.COMPLEMENT_RECORD_PROPERTY)
        val (kind, reason) = unseen ?: when {
            own != null && late.size == 1 -> RefusalKind.LATE_TASK_ACTION to "the test task's type has code of its own ($own), so " +
                "yoriwake cannot tell all it hands the tests, which doFirstEnvironmentStrict asks for. Set that on the task or in a " +
                "jvmArgumentProviders entry, with a type that overrides nothing, and selection leaves tests out again"
            late.isNotEmpty() -> RefusalKind.LATE_TASK_ACTION to "$moved. Add such an action with doFirst instead, which runs before that look"
            differs != null -> differs.first to "$moved, once the build's own doFirst actions of the task have run. " +
                // A run that runs everything for another reason, or observes, captures, and its record holds what they set.
                if (fullRunMarker(CoverageDecoder.recordsDir(recordsInto)).isFile) "This run records the map again"
                else "This run does not record the map again; one without -P${Settings.SELECT} does (with --rerun where Gradle finds the task up to date)"
            complementing -> RefusalKind.COMPLEMENT_RECORD_MISMATCH to "$moved. The selecting run's record cannot vouch for it"
            pathHanded -> RefusalKind.PATH_HANDED_LATE to moved
            else -> RefusalKind.CLASSPATH_FILES_CHANGED to "$moved. No map records what such an action writes; " +
                "generate the file in a task the test task depends on instead"
        }
        test.logger.lifecycle("[yoriwake] ${test.path}: $reason. The whole suite runs.")
        refuse(test, kind, reason)
        // Never read under a refusal; deleted so it is not mistaken for this run's.
        runCatching { ChangeSetFile.of(mapDir).delete() }
    }

    /** The second look at the test JVM's environment, by [rules]; [handOver] is where the reads of its variables wait for the decode. */
    internal class EnvironmentLook(
        private val rules: EnvironmentFingerprint.Rules,
        private val secretFiles: Provider<List<String>>,
        private val handOver: Provider<TestEnvironment>?,
    ) {
        /** Adds to a recording's pending record what the build's actions changed; a run that records nothing left none. */
        fun record(test: Test, mapDir: File, strict: StrictStart) {
            runCatching {
                val view = environmentView(test, strict = strict)
                val protection = rules.protection(files = secretFiles.get())
                // A recording turns the engines' parallel switches off, where a selecting run keeps the build's.
                val own = if (test.systemProperties[AgentContract.PARALLELISM_OVERRIDE_PROPERTY] == null) emptyList() else ParallelismDetector.SWITCHES
                if (!EnvironmentFingerprint.writeAfterActions(mapDir, view, rules, protection, own)) return
                ValueDigests.addNoted(mapDir, protection)
                handOver?.get()?.afterActions(mapDir, view)
            }.onFailure {
                test.logger.info("[yoriwake] ${test.path}: the environment its doFirst actions leave was not recorded ($it)")
            }
        }

        /** Why the environment the build's actions leave is not the one the map was recorded in, or null when it is. */
        fun differs(test: Test, mapDir: File, strict: StrictStart): Pair<RefusalKind, String>? =
            environmentRefusal(checkEnvironment(mapDir, environmentView(test, strict = strict), rules, afterActions = true).verdict)
    }

    /**
     * A selecting run's start, given the configuration its test JVM starts with; none when the
     * task's own `doFirst` actions turned fail-fast on, as at the start, or an action after this one
     * did (see [FailFastOnceStarted]).
     */
    private fun finishStart(test: Test, strict: StrictStart) {
        if (!File(mapDir, SelectionRecord.START_FILE).isFile) return
        if (test.failFast) {
            runCatching { File(mapDir, SelectionRecord.START_FILE).delete() }
            test.logger.info("[yoriwake] ${test.path}: --fail-fast drops the results of tests that finish after the first failure, so this run leaves no selection record")
            return
        }
        val failure = addLateConfiguration(mapDir) { configurationOf(test, agentArgument, secretNames.getOrElse(emptyList()), strict) }
        if (failure != null) {
            test.logger.info("[yoriwake] ${test.path}: the selection record's start could not be completed ($failure), so this run leaves no selection record")
            return
        }
        test.addTestListener(FailFastOnceStarted(test, mapDir))
    }

    /**
     * Drops a selecting run's start when its tests begin with fail-fast on: an action the build
     * placed between this one and the task's own can still turn it on, and none can once the tests
     * have started.
     */
    private class FailFastOnceStarted(private val test: Test, private val mapDir: File) : TestListener {
        override fun beforeSuite(suite: TestDescriptor) {
            if (suite.parent != null || !test.failFast) return
            if (runCatching { File(mapDir, SelectionRecord.START_FILE).delete() }.getOrDefault(false)) {
                test.logger.info("[yoriwake] ${test.path}: --fail-fast drops the results of tests that finish after the first failure, so this run leaves no selection record")
            }
        }

        override fun afterSuite(suite: TestDescriptor, result: TestResult) {}

        override fun beforeTest(testDescriptor: TestDescriptor) {}

        override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {}
    }

    internal class Compared(
        val rootDir: File,
        val buildDirs: List<String>,
        val classes: Boolean,
        val digests: Map<String, String>,
        /** [ClasspathFiles.table]'s homes. */
        val homes: Map<String, File> = emptyMap(),
        /** The build's `stampedFiles`, which the comparing action left out of what moved. */
        val stamped: List<String> = emptyList(),
        /** The build's runtime classpath normalization, which the comparing action applied. */
        val normalization: RuntimeNormalization? = null,
        /** Whether the comparing action digested under `lineEndingsStrict`. */
        val lineEndingsStrict: Boolean = false,
        /** Directories the change set left a path out under, as the task handed the test JVM none there, to that path. */
        val leftOutUnder: Map<String, String> = emptyMap(),
    ) {
        /** Which copies of tracked text files the comparing action digested with their line endings aside. */
        fun text() = TrackedText(rootDir, byBytes = lineEndingsStrict)
    }

    companion object {
        /** The name it runs under, which [moveLast] finds it by. */
        const val NAME = "yoriwake last look"

        /** The refusals a map recorded under another environment, or none, makes before this action. */
        private val ENVIRONMENT_REFUSALS =
            setOf(RefusalKind.ENVIRONMENT_CHANGED, RefusalKind.ENVIRONMENT_UNRECORDED).map { it.token }

        /** The name the task's own action runs under. */
        private const val OWN = "Execute executeTests"

        /**
         * The actions between this one and the task's own, given the display name of each of the
         * task's actions in order (null for one that has none): the build placed them there after
         * [moveLast] ran, and whatever they set or write, the looks before them did not see. Every
         * action after this one when the task's own is not among them, as when the build wrapped
         * it; empty when this one cannot be found, as under a build that wraps every action.
         */
        internal fun afterLastLook(names: List<String?>): List<String> {
            val look = names.indexOf("Execute $NAME")
            val own = names.indexOf(OWN)
            if (look < 0 || own in 0 until look) return emptyList()
            return names.subList(look + 1, if (own < 0) names.size else own).map { it ?: "an action without a name" }
        }

        /** The display name of each of [test]'s actions in order, null for one that has none. */
        fun actionNames(test: Test): List<String?> = test.actions.map { (it as? Describable)?.displayName }

        /**
         * Whether the build wrapped this action, given the task's [names]: it was added to every test
         * task, and none has its name. A wrapper that takes the name of the action it wraps is not told
         * from it.
         */
        fun isWrapped(names: List<String?>): Boolean = "Execute $NAME" !in names

        /** Why a run with [late] between this action and the task's own may not leave tests out. */
        private fun lateActions(late: List<String>) =
            "${late.size} of the test task's actions (${late.distinct().joinToString()}) run after yoriwake last looked at " +
                "the task's configuration and its classpath files, and may change either unseen"

        /** What this process's comparing actions wrote and no last look has read: the file alone cannot say it was there. */
        private val HANDED: MutableSet<File> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        /** Before a comparing action: what an earlier run of this daemon's handed over, and no last look read. */
        fun forget(mapDir: File) {
            val file = handOver(mapDir)
            HANDED -= file
            runCatching { file.delete() }
        }

        /** Where a comparing action leaves what it compared, for this action to look at again: this build's own file. */
        fun handOver(mapDir: File) = ChangeSetFile.compared(mapDir)

        /**
         * [classpath] digested as the comparing action did, its dependencies included, and for a
         * complement the build's class files, with the files under `buildOutputStrict` it carries. Every
         * file is read again, never through the build's digests: this look exists to see what changed since.
         */
        internal fun again(classpath: Collection<File>, compared: Compared): ClasspathFiles.Walk {
            val text = compared.text()
            val walk = ClasspathFiles.table(classpath, compared.buildDirs, compared.rootDir, compared.homes, text = text, classes = compared.classes)
            return walk.plus(ReadByPath.again(compared.digests, compared.rootDir, text))
        }

        /**
         * Why the run may no longer leave tests out, given what a comparing action handed over
         * ([compared], null when it could not be read) and [walk] of the classpath now; null when
         * nothing moved. Anything that cannot be established forces.
         */
        internal fun whatMoved(
            compared: Compared?,
            /** The classpath [walk] digests, whose directories the normalization's paths are taken within. */
            classpath: Collection<File> = emptyList(),
            walk: (Compared) -> ClasspathFiles.Walk,
        ): String? {
            if (compared == null) {
                return "the classpath files it compared could not be read back before the test JVM started"
            }
            val then = ReadByPath.plain(compared.digests)
            return when (val walked = runCatching { walk(compared) }.getOrElse { ClasspathFiles.Walk.Refused(it.toString()) }) {
                is ClasspathFiles.Walk.Refused ->
                    "this task's classpath files could not be digested again before the test JVM started (${walked.reason})"
                is ClasspathFiles.Walk.Found -> ReadByPath.plain(walked.digests).let { now -> ClasspathFiles.Moved(ClasspathFiles.compare(then, now).files, ReadByPath.paths(compared.digests)) to now }
                    .let { (moved, now) ->
                        ClasspathFiles.Moved(moved.files - ClasspathFiles.stamped(moved, compared.stamped, compared.rootDir), moved.byPath) to now
                    }
                    .let { (moved, now) ->
                        val filters = compared.normalization?.filters()
                        val files = moved.files - ClasspathFiles.normalized(moved, then, now, filters, classpath, compared.rootDir)
                        ClasspathFiles.Moved(files, moved.byPath)
                    }
                    .takeUnless { it.isEmpty }
                    ?.let {
                        "${it.subject} changed after it was compared, while the task's " +
                            "own doFirst actions ran: ${it.named()}"
                    }
            }
        }

        /**
         * Why the run may not leave out what [compared] says it did, given the paths the task hands
         * its test JVM [now], after its own `doFirst` actions; null when none lies in or above such a
         * directory. A path handed over before them counted when the change set was made. One on the
         * [classpath] hands over nothing by itself. Unknown forces.
         */
        internal fun handedLate(compared: Compared?, classpath: Collection<File> = emptyList(), now: (Compared) -> Collection<File>): String? {
            val leftOut = compared?.leftOutUnder.orEmpty()
            if (compared == null || leftOut.isEmpty()) return null
            val entries = classpath.mapTo(mutableSetOf()) { it.absoluteFile.normalize() }
            val reached = runCatching {
                modulesHolding(now(compared).filter { it.absoluteFile.normalize() !in entries }, compared.rootDir, leftOut.keys.associateWith { it }, RealPaths(compared.rootDir.toPath()))
            }.getOrElse { return "what the task hands its test JVM could not be read again before the test JVM started ($it)" }
            val dir = reached.minOrNull() ?: return null
            return "the task's own doFirst actions hand the test JVM a path in or above $dir, and this run had left out " +
                "changed files there (${leftOut.getValue(dir)}) as ones no path handed to the tests leads to"
        }

        /**
         * Adds [late], the configuration the test JVM starts with, to the selection record's start in
         * [mapDir]; a start that cannot be read, decoded or written again is deleted, so the run leaves
         * no record. Returns why it was deleted, or null.
         */
        internal fun addLateConfiguration(mapDir: File, late: () -> String): String? {
            val file = File(mapDir, SelectionRecord.START_FILE)
            val failure = runCatching {
                val start = requireNotNull(SelectionRecord.Start.decode(file.readText())) { "it could not be decoded" }
                SelectionRecord.writeStart(mapDir, SelectionRecord.Start(start.token, start.stamp, late()))
            }.exceptionOrNull() ?: return null
            runCatching { file.delete() }
            return failure.toString()
        }

        /**
         * Why a complement run whose test JVM starts with the configuration [now] may no longer leave
         * out what its record ([record], the copy's text; null when it could not be read) lists; null
         * when the record's own test JVM started with the same one. Anything that cannot be
         * established forces.
         */
        internal fun configurationMoved(record: String?, now: () -> String): String? {
            val recorded = record?.let(SelectionRecord::read)?.takeIf { it.failure() == null }
                ?.let(SelectionRecord::lateConfigurationOf)
                ?: return "the selection record names no configuration its test JVM started with"
            val digest = runCatching(now).getOrElse {
                return "the task's configuration could not be read again before the test JVM started ($it)"
            }
            return if (digest == recorded) {
                null
            } else {
                "the task's configuration (its system properties, JVM arguments or test filters) as its test JVM " +
                    "starts differs from the selecting run's, set by the task's own doFirst actions"
            }
        }

        /**
         * Moves this action next to the task's own action, after every `doFirst` that exists by now,
         * such as one a root `subprojects {}` block or a plugin applied earlier added. Left where it
         * is when either cannot be found.
         */
        fun moveLast(test: Test) {
            runCatching {
                val actions = test.actions
                val own = actions.indexOfFirst { (it as? Describable)?.displayName == OWN }
                val look = actions.indexOfFirst { (it as? Describable)?.displayName == "Execute $NAME" }
                if (own < 0 || look < 0 || look == own - 1) return
                val moved = actions.removeAt(look)
                actions.add(if (look < own) own - 1 else own, moved)
            }
        }

        /**
         * Written by a comparing action, with the table's [rootDir], [buildDirs], [classes] and
         * [homes], the build's [stamped] files and [normalization], whether [lineEndingsStrict] was
         * on, and what the change set [leftOutUnder] as no path handed to the tests reaches it.
         */
        fun write(
            mapDir: File,
            rootDir: File,
            buildDirs: Collection<String>,
            classes: Boolean,
            digests: Map<String, String>,
            homes: Map<String, File> = emptyMap(),
            stamped: List<String> = emptyList(),
            normalization: RuntimeNormalization? = null,
            lineEndingsStrict: Boolean = false,
            leftOutUnder: Map<String, String> = emptyMap(),
        ) {
            val lines = listOf("root\t${Tsv.escape(rootDir.absolutePath)}", "classes\t$classes") +
                buildDirs.map { "build\t${Tsv.escape(it)}" } +
                homes.map { (name, home) -> "home\t${Tsv.escape(name)}\t${Tsv.escape(home.absolutePath)}" } +
                stamped.map { "stamped\t${Tsv.escape(it)}" } +
                normalization?.resources.orEmpty().map { "normalized-resource\t${Tsv.escape(it)}" } +
                normalization?.attributes.orEmpty().map { "normalized-attribute\t${Tsv.escape(it)}" } +
                listOfNotNull("line-endings-strict\ttrue".takeIf { lineEndingsStrict }) +
                leftOutUnder.map { (dir, path) -> "left-out-under\t${Tsv.escape(dir)}\t${Tsv.escape(path)}" } +
                digests.map { (path, digest) -> "file\t${Tsv.escape(path)}\t$digest" }
            val file = handOver(mapDir)
            writeAtomically(file, lines.joinToString("\n", postfix = "\n$END\n"))
            HANDED += file
        }

        /** What [write] wrote, or null for anything else, which forces. */
        internal fun read(text: String): Compared? {
            val lines = text.removeSuffix("\n").split('\n')
            if (lines.lastOrNull() != END) return null
            var root: File? = null
            var classes: Boolean? = null
            val buildDirs = mutableListOf<String>()
            val digests = mutableMapOf<String, String>()
            val homes = mutableMapOf<String, File>()
            val stamped = mutableListOf<String>()
            val resources = mutableListOf<String>()
            val attributes = mutableListOf<String>()
            var lineEndingsStrict = false
            val leftOutUnder = mutableMapOf<String, String>()
            for (line in lines.dropLast(1)) {
                val parts = line.split('\t')
                when {
                    parts.size == 2 && parts[0] == "root" -> root = File(Tsv.unescape(parts[1]))
                    parts.size == 2 && parts[0] == "classes" -> classes = parts[1].toBooleanStrictOrNull() ?: return null
                    parts.size == 2 && parts[0] == "build" -> buildDirs += Tsv.unescape(parts[1])
                    parts.size == 3 && parts[0] == "file" -> digests[Tsv.unescape(parts[1])] = parts[2]
                    parts.size == 3 && parts[0] == "home" -> homes[Tsv.unescape(parts[1])] = File(Tsv.unescape(parts[2]))
                    parts.size == 2 && parts[0] == "stamped" -> stamped += Tsv.unescape(parts[1])
                    parts.size == 2 && parts[0] == "normalized-resource" -> resources += Tsv.unescape(parts[1])
                    parts.size == 2 && parts[0] == "normalized-attribute" -> attributes += Tsv.unescape(parts[1])
                    parts.size == 3 && parts[0] == "left-out-under" -> leftOutUnder[Tsv.unescape(parts[1])] = Tsv.unescape(parts[2])
                    line == "line-endings-strict\ttrue" -> lineEndingsStrict = true
                    else -> return null
                }
            }
            val normalization = if (resources.isEmpty() && attributes.isEmpty()) null else RuntimeNormalization(resources, attributes)
            return Compared(
                root ?: return null, buildDirs, classes ?: return null, digests, homes, stamped,
                normalization, lineEndingsStrict, leftOutUnder,
            )
        }

        private const val END = "end"
    }
}
