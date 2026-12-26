package io.github.zeuspizza.yoriwake.gradle.change

/**
 * Why the daemon refused to let a run narrow, as one of a closed set: the token the test JVM gets
 * in `yoriwake.refused.kind`, `decisions.tsv` records as `refusal-kind` and `explain.json` reports
 * as `refusalKind`. Each value has a different remedy, so a reader can tell whether recapturing
 * would help.
 *
 * [requested] marks the kinds a user asked for, so a reader never counts them as the tool refusing.
 */
internal enum class RefusalKind(val token: String, val requested: Boolean = false) {
    /** The map's capture stamp cannot be related to the base, so its age is unknown. */
    STAMP_UNRELATABLE("stamp-unrelatable"),

    /** A map exists and carries no usable capture stamp, so its age is unknown. */
    STAMP_ABSENT("stamp-absent"),

    /** A map exists without a readable working-tree snapshot. See [WorkingTree]. */
    SNAPSHOT_ABSENT("snapshot-absent"),

    /** A map that claims a scope it kept only some records of, as releases up to 0.10.0 left. */
    MAP_RECORDS_INCOMPLETE("map-records-incomplete"),

    /** git could not report a change set at all -- distinct from reporting an empty one. */
    NO_CHANGE_SET("no-change-set"),

    /**
     * Maven: the execution's classpath holds a module of this reactor that this invocation did not
     * build, so its bytes came from a repository and are not the checkout's. Built with `-am`, it runs.
     */
    REACTOR_MODULE_FROM_REPOSITORY("reactor-module-from-repository"),

    /** A refusal that named no kind. Recorded rather than dropped, so the gate still sees it. */
    UNNAMED("unnamed"),

    /** In-JVM parallelism: the one refusal that also suppresses capture. */
    IN_JVM_PARALLELISM("in-jvm-parallelism"),

    /**
     * The map holds no digest for a changed constant holder, and the compiled classes could not be
     * compared with the map's digests to name the ones compiled with its value.
     */
    CONSTANT_UNRECORDED("constant-unrecorded"),

    /**
     * A constant's value differs from the captured one, and the compiled classes could not be
     * compared with the map's digests to name the ones compiled with the new value.
     */
    CONSTANT_CHANGED("constant-changed"),

    /**
     * The map holds no annotation table, or a changed source compiles to a class the map never saw
     * that carries an annotation someone wrote. A capture fixes this.
     */
    ANNOTATIONS_UNRECORDED("annotations-unrecorded"),

    /**
     * No longer produced: a changed annotation on a class the map holds selects the tests that
     * loaded the class or read its class file. The token stays so an older record still reads.
     */
    ANNOTATIONS_CHANGED("annotations-changed"),

    /**
     * The map holds no digest of the compiled classes, so bytes that changed with no source
     * change cannot be ruled out. A capture fixes this.
     */
    BYTES_UNRECORDED("bytes-unrecorded"),

    /**
     * The map holds no digests of the build-produced files on this task's classpath, or they could
     * not be taken now. A capture fixes the first.
     */
    CLASSPATH_FILES_UNRECORDED("classpath-files-unrecorded"),

    /**
     * A build-produced file on this task's classpath differs from the captured one, with no tracked
     * change behind it. Recapturing will not change that.
     */
    CLASSPATH_FILES_CHANGED("classpath-files-changed"),

    /**
     * A jar or directory this task's classpath takes from outside the build differs from the
     * captured one, or is new, gone or reordered: a dependency resolves to another jar, whatever
     * moved it. Recapturing will not change that.
     */
    DEPENDENCIES_CHANGED("dependencies-changed"),

    /** The inline scan or the bytes walk ran out of budget, or could not read something it walked. */
    SCAN_EXHAUSTED("scan-exhausted"),

    /** The scan threw. A defect, unlike [SCAN_EXHAUSTED], which is a size problem. */
    SCAN_THREW("scan-threw"),

    /** The scan declined to start: there was nothing to walk, or no artifacts to walk it with. */
    SCAN_REFUSED("scan-refused"),

    /** The walk finished and no SMAP exists anywhere, with Kotlin in the output. */
    SMAP_ABSENT("smap-absent"),

    /** The change set could not be handed to the test JVM through its file. */
    CHANGE_SET_UNREADABLE(io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CHANGE_SET_UNREADABLE_KIND),

    /**
     * The working tree or the map changed between configuration and the task's execution, or the tree
     * could not be listed again then: the change set no longer describes what the tests see. A test
     * JVM that finds another map than the change set was computed for refuses with it too.
     */
    CHANGE_SET_STALE(io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CHANGE_SET_STALE_KIND),

    /**
     * A run given a trusted-map list found the map not named there: no trusted run vouched for it.
     * The next recording on the default branch, listed by the caller, fixes this.
     */
    MAP_UNVERIFIED("map-unverified"),

    /**
     * The trusted-map list names the map with another digest: its content is not what a trusted
     * run recorded. The next recording on the default branch replaces it.
     */
    MAP_UNTRUSTED("map-untrusted"),

    /**
     * The test JVM's JDK, OS, system properties or listed environment variables differ from those
     * the map was recorded under. The capture this run makes records the new environment.
     */
    ENVIRONMENT_CHANGED("environment-changed"),

    /**
     * The map holds no readable environment fingerprint for a JVM that ran a test, as a map recorded
     * before fingerprints were does. A capture fixes this.
     */
    ENVIRONMENT_UNRECORDED("environment-unrecorded"),

    /**
     * Develocity Test Distribution runs this task's tests, possibly on other machines: yoriwake
     * declines, so it neither selects nor records. Turning it off for the task lifts this.
     */
    DEVELOCITY_TEST_DISTRIBUTION("develocity-test-distribution"),

    /** Develocity Predictive Test Selection chooses this task's tests: yoriwake declines as above. */
    DEVELOCITY_TEST_SELECTION("develocity-test-selection"),

    /** The task carries a Develocity test extension whose switches could not be read: declines. */
    DEVELOCITY_UNDETERMINED("develocity-undetermined"),

    /**
     * Tests were named with `--tests`: every test that filter matches runs, as asked. Dropping
     * `--tests` lifts this.
     */
    TESTS_NAMED("tests-named", requested = true),

    /**
     * Whether a decline holds could not be read: tests named with `--tests`, the checked-out branch
     * while `fullRunBranches` is set, or a commit asking for a full run. Everything runs.
     */
    DECLINE_UNDETERMINED("decline-undetermined"),

    /** `yoriwake.fullRun` asked a selecting run to run everything; it records the map instead. */
    FULL_RUN_REQUESTED("full-run-requested", requested = true),

    /** The checked-out branch is one `fullRunBranches` lists; as above. */
    FULL_RUN_BRANCH("full-run-branch", requested = true),

    /** A commit since the base asks for a full run with a `yoriwake: full` line; as above. */
    FULL_RUN_COMMIT("full-run-commit", requested = true),

    /**
     * `fullRunEveryBuilds` or `fullRunEveryDays` was reached since the last full run; as above. The
     * full run resets the count.
     */
    FULL_RUN_SCHEDULED("full-run-scheduled", requested = true),

    /**
     * A complement run found no selection record for its task: no selecting run that narrowed at a
     * clean tree left one there. Everything runs and the map is recorded.
     */
    COMPLEMENT_NO_RECORD("complement-no-record"),

    /**
     * A complement run's selection record was stamped with another commit, tree, task, build,
     * classpath, configuration or test JVM, or could not be read. Everything runs.
     */
    COMPLEMENT_RECORD_MISMATCH(io.github.zeuspizza.yoriwake.agent.contract.AgentContract.COMPLEMENT_RECORD_MISMATCH_KIND),

    /**
     * The build placed an action of the test task after the plugin's last one, right before the
     * tests run, where it can change the task's configuration or its classpath files unseen. A
     * selecting or complement run runs everything; adding the action with `doFirst` lifts this.
     */
    LATE_TASK_ACTION("late-task-action"),

    /**
     * A `doFirst` action of the test task hands the test JVM a path in or above a module, another
     * build or a Node project, some changed file of which the run had left out as nothing hands the
     * tests a path there. A selecting run runs everything.
     */
    PATH_HANDED_LATE("path-handed-late"),

    /**
     * Under `javaAgentStrict`, the test JVM starts with a Java agent besides yoriwake's, JaCoCo's and
     * the reviewed ones, whose rewrites of JDK methods no hook sees. A selecting or complement run runs everything;
     * detaching the agent from the test task lifts this.
     */
    JAVA_AGENT("java-agent"),

    /**
     * Under `nestedLauncherStrict`, `junit.platform.execution.listeners.deactivate` switches yoriwake's
     * JUnit Platform listener off, so a launcher a test starts would be filtered as the task's own. A
     * selecting or complement run runs everything; a pattern that spares the listener lifts this.
     */
    LISTENERS_DEACTIVATED(io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LISTENERS_DEACTIVATED_KIND),

    /**
     * Under `wrappedActionsStrict`, the build wraps the test task's actions, the plugin's own among
     * them, so it cannot tell what runs after its last look at the task. A selecting or complement run
     * runs everything; leaving the actions as they are lifts this.
     */
    WRAPPED_TASK_ACTIONS("wrapped-task-actions"),

    /**
     * A class of the task's own output is compiled for a newer Java than the plugin's ASM reads, or
     * than the JaCoCo that recorded the map or captures this run officially instruments, so its
     * digest or its coverage cannot be trusted. A newer yoriwake, or a newer JaCoCo
     * (`jacoco.toolVersion` on Gradle, the jacoco-maven-plugin version on Maven) and, for a map an
     * older one recorded, a recording run, lifts this.
     */
    CLASS_FILE_UNSUPPORTED("class-file-unsupported"),

    /**
     * The test JVM runs a newer Java than the agent's ASM reads, so the read hooks cannot go into
     * its JDK's classes and what its tests read cannot all be seen. A newer yoriwake, or an older
     * toolchain for the tests, lifts this.
     */
    TEST_JVM_UNSUPPORTED(io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TEST_JVM_UNSUPPORTED_KIND),

    /** A changed path matches the build's `dependsOn` for this task: the build declared every test depends on it. */
    DECLARED_PATH_CHANGED("declared-path-changed"),

    /** More paths changed than `largeChangeThreshold`; raising it lifts this. */
    LARGE_CHANGE("large-change"),

    /**
     * With `narrowDependencies`, a dependency version bump put a module on the classpath that the map
     * never saw: nothing observed bounds what a new service provider or auto-configuration does.
     */
    DEPENDENCY_ADDED("dependency-added"),

    /** As [DEPENDENCY_ADDED], but the classpath's order changed, so another jar answers first. */
    CLASSPATH_REORDERED("classpath-reordered"),

    /**
     * As [DEPENDENCY_ADDED], but a bumped module now holds a class a later classpath entry also
     * holds: a test that found it there left no lookup to match.
     */
    DEPENDENCY_SHADOWS("dependency-shadows"),

    /**
     * As [DEPENDENCY_ADDED], but a bumped coordinate is on none of this task's classpaths, or is
     * declared in a configuration they do not extend: it changes the test JVM some other way, such
     * as an agent or a generator.
     */
    DEPENDENCY_UNLOCATED("dependency-unlocated"),

    /**
     * As [DEPENDENCY_ADDED], but a bumped module's jar is named in the test JVM's arguments or
     * system properties, as a `-javaagent` is: it acts before anything is recorded.
     */
    DEPENDENCY_IN_JVM_ARGUMENTS("dependency-in-jvm-arguments"),

    /**
     * As [DEPENDENCY_ADDED], but the map records no resolved classpath to compare against, as a map
     * recorded before it did. A capture fixes this.
     */
    CLASSPATH_UNRECORDED("classpath-unrecorded"),

    /**
     * A build file changed, and what the test task runs its tests with (its settings, JVM arguments,
     * environment or the files it takes in) differs from the map's record: the edit reaches the tests
     * another way than the classpath and the class bytes.
     */
    BUILD_EDIT_INPUTS_CHANGED("build-edit-inputs-changed"),

    /**
     * A build file changed, and the map records nothing of what the test task ran its tests with, or
     * some test JVM's file reads, as a map recorded before they were. A capture fixes this.
     */
    BUILD_EDIT_INPUTS_UNRECORDED("build-edit-inputs-unrecorded"),

    /**
     * A build file changed, and the test task runs an action of the build's or of a plugin's, whose
     * code no record shows.
     */
    BUILD_EDIT_TASK_ACTIONS("build-edit-task-actions"),

    /**
     * A build file changed, and what a task the test task depends on wrote off its classpath
     * differs from the map's record.
     */
    BUILD_EDIT_DEPENDENCY_OUTPUTS("build-edit-dependency-outputs"),
    ;

    companion object {
        /** The kind a token names, or null for one this build does not know. */
        fun fromToken(token: String): RefusalKind? = entries.firstOrNull { it.token == token }
    }
}
