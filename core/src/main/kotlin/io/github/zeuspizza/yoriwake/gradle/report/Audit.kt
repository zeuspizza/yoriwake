package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import java.io.File

/**
 * Answers "will selection help me?" from the map alone: inverting it gives, per class, how many
 * tests execute that class, and that distribution is the selectability of the suite.
 *
 * Reachability, not savings: it counts tests, not seconds, and says the toll is unknown without two
 * timed runs. Most terminal states are refusals, because shares over a map that does not describe
 * the suite read healthier than the suite is.
 */
internal object Audit {

    const val AUDIT_FILE = "audit.json"

    /** Bumped when the payload's shape changes, so a consumer can tell which one it is reading. */
    const val PAYLOAD_VERSION = 1

    /** How many most-reached classes to list. */
    const val HUB_TOP = 10

    /** Share of the recorded tests a native library must keep running before the headline names it. */
    const val NATIVE_HEADLINE_SHARE = 0.10

    /**
     * Largest share of tests with no classes before the shares stop describing the suite: such
     * tests drop out of the inversion yet always run.
     */
    const val DEFAULT_UNATTRIBUTABLE_CEILING = 0.25

    /** Relative gap two timings need before the difference is evidence rather than noise. */
    const val DEFAULT_NOISE_FLOOR = 0.18

    enum class State(val token: String) {
        NO_CONCLUSION("NO CONCLUSION"),

        /** The task has no test classes, so there is nothing to record, select or judge. */
        NO_TESTS("NO TESTS"),
        NARROWING_ONLY("NARROWING ONLY"),
        WORTH_IT("WORTH IT"),
        DO_NOT_ENABLE("DO NOT ENABLE"),
    }

    /** A class and how much of the suite reaches it. */
    data class Hub(val className: String, val tests: Int, val share: Double)

    /** How many classes that widen selection most to list. */
    const val WIDENING_TOP = 10

    /**
     * A class of the build whose first touch in a test JVM selects every test of that JVM from
     * there on, whenever the class changes: the distinct recorded tests at or after its touch over
     * every JVM, how many JVMs touched it, and in how many of them the touch came during discovery.
     */
    data class Widener(val className: String, val tests: Int, val jvms: Int, val discoveryJvms: Int)

    /**
     * Touches of every class at once, by one cause: what a change to any class selects in those
     * JVMs, or to any test class when [testClassesOnly]. The cause is null when the map did not keep it.
     */
    data class Unobserved(val cause: String?, val tests: Int, val jvms: Int, val testClassesOnly: Boolean = false)

    /**
     * A native library whose load counts as a touch of every class: the distinct recorded tests at or
     * after its load over every JVM. [file] has the part an extraction renames shown as `*`; [loader]
     * is the class that loaded it, or null when the map does not say.
     */
    data class NativeLibrary(val file: String, val loader: String?, val tests: Int)

    /** What widens selection on this map, or why it cannot be said. */
    data class Widening(
        /** Null when the list was computed; otherwise why it was not. */
        val unavailable: Unavailable?,
        /** The distinct recorded tests the windows are counted over. */
        val tests: Int,
        /** Widest first, at most [WIDENING_TOP]. */
        val classes: List<Widener>,
        /** Further classes that widen to as many tests as the last one listed. */
        val tiedBeyond: Int,
        val unobserved: List<Unobserved>,
        /** The native libraries among [unobserved]'s causes, one row per library, widest first. */
        val nativeLibraries: List<NativeLibrary> = emptyList(),
    ) {
        enum class Unavailable(val token: String) {
            /** The map holds no record of where its tests ran. */
            NO_POSITIONS("no-positions"),

            /** Every JVM ran one test class, which confines each window to that class. */
            ALL_ISOLATED("all-isolated"),
        }
    }

    /**
     * Something that stops this task narrowing, and its remedy or null. Reported beside the
     * terminal state, never instead of it: clearing blockers does not imply payback.
     */
    data class Blocker(val token: String, val detail: String, val remedy: String?) {
        constructor(kind: BlockerKind, detail: String, remedy: String?) : this(kind.token, detail, remedy)

        /** One line each: both are printed as one indented line under the token. */
        init {
            require(!detail.contains('\n') && remedy?.contains('\n') != true) {
                "a blocker's text is one line: $token"
            }
        }
    }

    /**
     * Every kind of [Blocker], as the token `audit.json` and the console print. [declined] marks the
     * ones meaning the plugin never configured the task, so capturing again cannot produce a map.
     */
    enum class BlockerKind(val token: String, val declined: Boolean = false) {
        GIT_UNAVAILABLE("git-unavailable"),
        SCOPE_NOT_APPLIED("scope-not-applied", declined = true),
        NO_HOST_PLUGIN(ScopeOutcome.NotApplied.Kind.NO_HOST_PLUGIN.token, declined = true),
        ISOLATED_PROJECTS(ScopeOutcome.NotApplied.Kind.ISOLATED_PROJECTS.token, declined = true),
        CONFIGURE_ON_DEMAND(ScopeOutcome.NotApplied.Kind.CONFIGURE_ON_DEMAND.token, declined = true),
        GRADLE_TOO_OLD(ScopeOutcome.NotApplied.Kind.GRADLE_TOO_OLD.token, declined = true),
        JACOCO_DISABLED(ScopeOutcome.NotApplied.Kind.JACOCO_DISABLED.token, declined = true),
        KOTLIN_MULTIPLATFORM(ScopeOutcome.NotApplied.Kind.KOTLIN_MULTIPLATFORM.token, declined = true),
        FRAMEWORK_UNKNOWN("framework-unknown"),
        NOT_ON_JUNIT_PLATFORM("not-on-junit-platform"),
        RECORDED_NO_COVERAGE("recorded-no-coverage"),
        DECODE_REFUSED("decode-refused"),
        IN_JVM_PARALLELISM(RefusalKind.IN_JVM_PARALLELISM.token),
        SMAP_ABSENT(RefusalKind.SMAP_ABSENT.token),
        CLASS_FILE_UNSUPPORTED(RefusalKind.CLASS_FILE_UNSUPPORTED.token),
        TEST_JVM_UNSUPPORTED(RefusalKind.TEST_JVM_UNSUPPORTED.token),
        CLASSPATH_UNRESOLVED_HERE("classpath-unresolved-here"),
        INLINE_SCAN_INCOMPLETE("inline-scan-incomplete"),
        CLASSES_ABSENT_FROM_MAP("classes-absent-from-map"),
        // Declined by the last run rather than at configuration, but as final: no capture happens.
        DEVELOCITY_TEST_DISTRIBUTION(RefusalKind.DEVELOCITY_TEST_DISTRIBUTION.token, declined = true),
        DEVELOCITY_TEST_SELECTION(RefusalKind.DEVELOCITY_TEST_SELECTION.token, declined = true),
        DEVELOCITY_UNDETERMINED(RefusalKind.DEVELOCITY_UNDETERMINED.token, declined = true),
    }

    /**
     * What the last run of the task recorded about itself. Read from a file beside the map because
     * Gradle often settles the test framework after this plugin is applied.
     */
    data class TaskFacts(
        val framework: String?,
        val parallelism: String?,
        /**
         * Whether the last capture run recorded any coverage, or null when none has run. A task
         * the listener never reaches captures nothing on every run, so "capture one" cannot help.
         */
        val recordedCoverage: Boolean? = null,
        /** Worker JVMs the last capture decoded; the map's durations are summed across them. */
        val workers: Int? = null,
        /**
         * Why the last decode refused to merge a run's records, or null. The map then keeps
         * answering from older records; distinct from "recorded no coverage".
         */
        val decodeRefused: String? = null,
        /** The token of the last run's decline under Develocity, or null when it did not decline. */
        val develocity: String? = null,
        /**
         * Whether the last selecting run's test JVMs left out plain JUnit 4 classes through Gradle's
         * executor, each saying `plain-filter hooked`; null when no selecting run has been decoded.
         */
        val plainNarrowed: Boolean? = null,
        /** How the last run treated in-JVM parallelism under `recordSequentially`, or null. */
        val parallelismOverride: String? = null,
        /** Why the last run's test JVM found its tests may run concurrently and captured nothing, or null. */
        val parallelismUnconfirmed: String? = null,
        /** Whether the last Maven run declined because the JaCoCo agent missed the test JVM's argLine, or null. */
        val agentNotOnArgLine: Boolean? = null,
        /** Whether the last build found no compiled test class for the task, or null when it found some or did not look. */
        val noTests: Boolean? = null,
        /** Whether the last Gradle run was one that leaves a map unless something went wrong; null when it was asked not to record. */
        val recorded: Boolean? = null,
    ) {
        companion object {
            /**
             * Whether [testClasses], a task's test class directories, hold no class file. False for none
             * given: where the tests come from is then not known.
             */
            fun noTestClasses(testClasses: Collection<File>): Boolean =
                testClasses.isNotEmpty() && testClasses.none { dir -> dir.walkTopDown().any { it.isFile && it.extension == "class" } }

            const val FILE = "task-facts"

            /** What [decodeRefused] says while a decode runs, and so after one that was killed. */
            const val DECODE_STOPPED = "it was stopped before it ended"

            /** What [decodeRefused] starts with where a map that was whole was put out of use. */
            const val GIVEN_UP = "given up: "

            /** Names the JUnit Platform, which is the only framework this tool can deselect within. */
            const val PLATFORM = "junit-platform"

            /** Names plain JUnit 4, whose whole classes `narrowPlainRunners` can leave out. */
            const val JUNIT4 = "JUnit 4, off the Platform"

            /** Names plain TestNG. */
            const val TESTNG = "TestNG"

            fun read(mapDir: File): TaskFacts {
                val file = File(mapDir, FILE)
                if (!file.isFile) return TaskFacts(null, null)
                val fields = runCatching {
                    file.readLines()
                        .mapNotNull { line ->
                            line.split("=", limit = 2).takeIf { it.size == 2 }
                                ?.let { it[0].trim() to it[1].trim() }
                        }
                        .toMap()
                }.getOrElse { return TaskFacts(null, null) }
                return TaskFacts(
                    framework = fields["framework"]?.takeIf { it.isNotEmpty() },
                    // Written as the empty string when there is none.
                    parallelism = fields["parallelism"]?.takeIf { it.isNotEmpty() },
                    recordedCoverage = fields["recordedCoverage"]?.toBooleanStrictOrNull(),
                    workers = fields["workers"]?.toIntOrNull()?.takeIf { it > 0 },
                    decodeRefused = fields["decodeRefused"]?.takeIf { it.isNotEmpty() },
                    develocity = fields["develocity"]?.takeIf { it.isNotEmpty() },
                    plainNarrowed = fields["plainNarrowed"]?.toBooleanStrictOrNull(),
                    parallelismOverride = fields["parallelismOverride"]?.takeIf { it.isNotEmpty() },
                    parallelismUnconfirmed = fields["parallelismUnconfirmed"]?.takeIf { it.isNotEmpty() },
                    agentNotOnArgLine = fields["agentNotOnArgLine"]?.toBooleanStrictOrNull(),
                    noTests = fields["noTests"]?.toBooleanStrictOrNull(),
                    recorded = fields["recorded"]?.toBooleanStrictOrNull(),
                )
            }

            fun write(
                mapDir: File,
                framework: String,
                parallelism: String?,
                develocity: String? = null,
                agentNotOnArgLine: Boolean? = null,
                recorded: Boolean? = null,
            ) {
                update(mapDir) { previous ->
                    // Carried forward: written in `doFirst`, before this run records anything.
                    previous.copy(
                        framework = framework, parallelism = parallelism, develocity = develocity,
                        agentNotOnArgLine = agentNotOnArgLine, recorded = recorded,
                        // This run's own, set by the parallelism action and the decode after this.
                        parallelismOverride = null, parallelismUnconfirmed = null, noTests = null,
                    )
                }
            }

            /**
             * Recorded by the decode of a selecting run, from the `plain-filter` notes its test JVMs
             * wrote: true only when there is one and every one says the executor took the hook.
             */
            fun recordPlainNarrowed(mapDir: File) {
                val notes = runCatching {
                    mapDir.listFiles { file -> file.name.startsWith(AgentContract.DECISIONS_FILE) }.orEmpty()
                        .flatMap { it.readLines() }
                        .filter { it.startsWith(AgentContract.NOTE_PREFIX + AgentContract.PLAIN_FILTER_NOTE + "\t") }
                        .map { it.substringAfter('\t') }
                }.getOrDefault(emptyList())
                update(mapDir) {
                    it.copy(plainNarrowed = notes.isNotEmpty() && notes.all { note -> note == AgentContract.PLAIN_FILTER_HOOKED })
                }
            }

            /** Recorded by the parallelism action, which runs after [write]. */
            fun recordParallelismOverride(mapDir: File, value: String) {
                update(mapDir) { it.copy(parallelismOverride = value) }
            }

            /** Recorded by the decode, which finds the test JVMs' markers. */
            fun recordParallelismUnconfirmed(mapDir: File, reason: String) {
                update(mapDir) { it.copy(parallelismUnconfirmed = reason.lines().firstOrNull()?.trim()) }
            }

            /** Recorded by the capture path once it knows, which is after the run. */
            fun recordCoverage(mapDir: File, recorded: Boolean) {
                update(mapDir) { it.copy(recordedCoverage = recorded) }
            }

            /** Recorded by a build in which the task had no compiled test class; cleared by one in which it had. */
            fun recordNoTests(mapDir: File, none: Boolean) {
                val known = read(mapDir).noTests
                if (none && known != true || !none && known != null) update(mapDir) { it.copy(noTests = if (none) true else null) }
            }

            /** Recorded by the decode finalizer, which is the only place that counts the workers. */
            fun recordWorkers(mapDir: File, workers: Int) {
                update(mapDir) { it.copy(workers = workers) }
            }

            /**
             * Records why a decode refused to merge, or clears the fact when one succeeds. A run
             * that decodes nothing does not clear it, since it is no evidence the merge works.
             */
            fun recordDecodeRefusal(mapDir: File, reason: String?) {
                update(mapDir) { it.copy(decodeRefused = reason?.lines()?.firstOrNull()?.trim()) }
            }

            /** Read, change one fact, write the whole file back, so no writer drops another's. */
            private fun update(mapDir: File, change: (TaskFacts) -> TaskFacts) {
                runCatching {
                    val next = change(read(mapDir))
                    mapDir.mkdirs()
                    // Atomic: several writers rewrite this file during one run, and a torn write
                    // loses facts silently.
                    writeAtomically(
                        File(mapDir, FILE),
                        "framework=${next.framework.orEmpty()}\n" +
                            "parallelism=${next.parallelism.orEmpty()}\n" +
                            "recordedCoverage=${next.recordedCoverage?.toString().orEmpty()}\n" +
                            "workers=${next.workers?.toString().orEmpty()}\n" +
                            // One line: the file is `key=value` per line.
                            "decodeRefused=${next.decodeRefused.orEmpty().replace('\n', ' ')}\n" +
                            "develocity=${next.develocity.orEmpty()}\n" +
                            "plainNarrowed=${next.plainNarrowed?.toString().orEmpty()}\n" +
                            "parallelismOverride=${next.parallelismOverride.orEmpty()}\n" +
                            "parallelismUnconfirmed=${next.parallelismUnconfirmed.orEmpty().replace('\n', ' ')}\n" +
                            // Only Maven writes it, so a Gradle task's file stays as it was.
                            next.agentNotOnArgLine?.let { "agentNotOnArgLine=$it\n" }.orEmpty() +
                            next.noTests?.let { "noTests=$it\n" }.orEmpty() +
                            next.recorded?.let { "recorded=$it\n" }.orEmpty(),
                    )
                }
            }
        }
    }

    /** What was read, on every terminal state, so a refusal shows how much it looked at. */
    data class Counts(
        val lines: Int,
        val malformed: Int,
        val testRecords: Int,
        val nonTestRecords: Int,
    )

    data class Distribution(
        val tests: Int,
        val classes: Int,
        val unattributableTests: Int,
        val unattributableShare: Double,
        val meanShare: Double,
        val medianTestsPerClass: Int,
        val medianShare: Double,
        val p90Share: Double,
        val p99Share: Double,
        val maxShare: Double,
        val hubClassesOverHalf: Int,
        val startupClasses: Int,
        val hubs: List<Hub>,
    )

    /**
     * Where this map came from. `capture-commit` is the host project's commit; the map records no
     * plugin version, so a map from an older plugin cannot be told apart from a current one.
     */
    data class Provenance(val captureCommit: String?, val ageDays: Long?)

    /** Two timed full runs, or why there are not two. Never persisted: a toll is per machine. */
    class Toll private constructor(
        val instrumented: Double?,
        val uninstrumented: Double?,
        val floor: Double,
        val failedRun: String?,
        val failureDetail: String?,
    ) {
        /** The overhead as a share of an uninstrumented run, or null when there is no pair. */
        val share: Double? =
            if (instrumented != null && uninstrumented != null && uninstrumented > 0.0) {
                (instrumented - uninstrumented) / uninstrumented
            } else {
                null
            }

        companion object {
            fun measured(
                instrumented: Double,
                uninstrumented: Double,
                floor: Double = DEFAULT_NOISE_FLOOR,
            ) = Toll(instrumented, uninstrumented, floor, null, null)

            /** A failed run is never a time. */
            fun failed(run: String, detail: String) =
                Toll(null, null, DEFAULT_NOISE_FLOOR, run, detail)

            /**
             * The two timings the payback verdict needs, as a host's properties hand them over, or
             * null when [measure] is not set. The audit cannot run them itself; [flag] is how the host
             * spells a property on its command line (`-P`, `-D`), so the failure names what to pass.
             */
            fun from(measure: Boolean, instrumented: String?, uninstrumented: String?, floor: Double, flag: String): Toll? {
                if (!measure) return null
                if (instrumented == null || uninstrumented == null) {
                    return failed(
                        if (instrumented == null) "instrumented" else "uninstrumented",
                        "no timing was supplied for it. ${tollSteps(null, maven = flag == "-D")} " +
                            "The audit cannot run them itself: " +
                            if (flag == "-P") {
                                "a nested build on this project would wait for file locks this build is holding."
                            } else {
                                "it reads the map and runs no test."
                            },
                    )
                }
                val instrumentedSeconds = instrumented.toDoubleOrNull()
                val uninstrumentedSeconds = uninstrumented.toDoubleOrNull()
                if (instrumentedSeconds == null || uninstrumentedSeconds == null) {
                    return failed(
                        if (instrumentedSeconds == null) "instrumented" else "uninstrumented",
                        "its timing was not a number: " +
                            "'${if (instrumentedSeconds == null) instrumented else uninstrumented}'.",
                    )
                }
                return measured(instrumentedSeconds, uninstrumentedSeconds, floor)
            }
        }
    }

    data class Result(
        val state: State,
        val headline: String,
        val lines: List<String>,
        val counts: Counts,
        val distribution: Distribution?,
        val provenance: Provenance,
        /** What stops this task narrowing. Reported on every terminal state, refusals included. */
        val blockers: List<Blocker> = emptyList(),
        /** See [Payback.RecordedTime]. Null when the map holds no usable duration. */
        val recordedTime: Payback.RecordedTime? = null,
        /** What widens selection; null on a refusal. */
        val widening: Widening? = null,
    )

    /**
     * How little of a module's compiled classes the map may cover before that is a finding. The
     * selector cannot tell "nothing covers this" from "never recorded", so such changes force.
     * Loose on purpose: interfaces carry no probes and loaded-but-unexecuted classes are invisible
     * to JaCoCo.
     */
    const val MAP_COVERAGE_FLOOR = 0.5
}
