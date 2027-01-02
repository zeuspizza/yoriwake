package io.github.zeuspizza.yoriwake.agent.contract;

/**
 * Every name the plugin and the agent share, defined once. Specified in {@code docs/contract.md}.
 *
 * <p>The two sides meet only through properties, files and record text, where a drifted name
 * fails silently; compiling both against this class turns drift into a compile error.
 *
 * <p>Only compile-time constants belong here, so the daemon never needs this class at runtime.
 */
public final class AgentContract {

    private AgentContract() {}


    /** The map directory the agent reads. */
    public static final String MAP_DIR_PROPERTY = "yoriwake.map.dir";

    /** Where the agent writes per-test records. Capture is off unless it is set. */
    public static final String RECORDS_DIR_PROPERTY = "yoriwake.internal.capture.outputDir";

    /**
     * The root project's directory. A capturing JVM records the non-class files it reads beneath it,
     * and only those: the build-produced files a selecting run compares lie there.
     */
    public static final String CAPTURE_ROOT_PROPERTY = "yoriwake.internal.capture.root";

    /** Where the loaded-class recorder writes its per-worker lists. Set only when it is attached. */
    public static final String LOADED_DIR_PROPERTY = "yoriwake.loaded.out";

    /**
     * Set only on a test task that does not run on the JUnit Platform. On the Platform the listener
     * already captures, and a second path would take coverage out of its records.
     */
    public static final String JUNIT4_HOOK_PROPERTY = "yoriwake.junit4.hook";

    /** {@code true} when this run should narrow; anything else runs everything. */
    public static final String SELECT_PROPERTY = "yoriwake.select";

    /**
     * {@code optimistic} on a selecting run that drops the shared-JVM windows the change opens; set
     * only then. Absent or anything else is the safe rule.
     */
    public static final String MODE_PROPERTY = "yoriwake.mode";

    /**
     * {@code true} on a selecting run with {@code failFastOrder}: a test JVM that narrows and records
     * nothing puts its JUnit Jupiter tests in fail-fast order. It changes no verdict, so it is no input
     * of the decision.
     */
    public static final String FAIL_FAST_ORDER_PROPERTY = "yoriwake.failFastOrder";

    /**
     * {@code true} when this run executes every test and records, beside each row, the verdict a
     * selecting run of the same inputs would have given. Set beside {@link #SELECT_PROPERTY}, which
     * still decides what that verdict is.
     */
    public static final String OBSERVE_PROPERTY = "yoriwake.observe";

    /**
     * Rounds a selection up to whole classes, for order-dependent tests sharing static state. Off by
     * default. It only ever includes more.
     */
    public static final String CLASS_GRANULARITY_PROPERTY = "yoriwake.select.classGranularity";

    /**
     * Names the framework outside the JUnit Platform whose test classes a selecting run may leave out
     * whole: {@link #NARROW_PLAIN_JUNIT4}. Unset, such a framework's tests all run.
     */
    public static final String NARROW_PLAIN_RUNNERS_PROPERTY = "yoriwake.plainRunners.narrow";

    /**
     * {@code true} when the build makes a GraalVM native test image from the ids JUnit lists of the
     * tests that run: the test JVM lists the tests it leaves out beside them, in the listener's own
     * directory and under its file prefix. Absent, it lists nothing.
     */
    public static final String NATIVE_TEST_IDS_PROPERTY = "yoriwake.internal.nativeTestIds";

    /**
     * {@code true} when the build adds the tests this run leaves out to its JUnit XML report: each record
     * then names them as a report would, in {@link #LEFT_OUT_NAME_LINE_PREFIX} lines. It decides nothing.
     * Absent, the record is as it is without.
     */
    public static final String REPORT_DESELECTED_PROPERTY = "yoriwake.internal.reportDeselected";

    /** {@link #NARROW_PLAIN_RUNNERS_PROPERTY}'s value for plain JUnit 4. */
    public static final String NARROW_PLAIN_JUNIT4 = "junit4";

    /**
     * {@code true} when every native library load counts as unreviewed: the reviewed list is not
     * consulted, so each load selects every later test in its JVM. Unset, the list applies.
     */
    public static final String NATIVE_REVIEWED_STRICT_PROPERTY = "yoriwake.native.reviewedStrict";

    /**
     * {@code true} when a launcher started while the outer one discovers tests is not filtered, and a
     * run whose JUnit Platform listener is switched off runs every test. Unset, neither is told apart.
     */
    public static final String NESTED_LAUNCHER_STRICT_PROPERTY = "yoriwake.launcher.nestedStrict";

    /**
     * {@code true} when a test's query of a file's size, time, type, access or existence counts as a read
     * of the file. Unset, only an open does.
     */
    public static final String ATTRIBUTE_READS_STRICT_PROPERTY = "yoriwake.attribute.readsStrict";

    /**
     * {@code true} when code let into the JDK's class- or library-loading internals ({@link
     * #TOUCH_JDK_INTERNALS}) counts as having touched every class from there. Unset, that is only recorded.
     */
    public static final String JDK_INTERNALS_STRICT_PROPERTY = "yoriwake.jdk.internalsStrict";

    /** The changed classes, comma-separated. */
    public static final String CHANGED_CLASSES_PROPERTY = "yoriwake.change.classes";

    /** Changed paths no class could be derived from, comma-separated. Any one forces. */
    public static final String UNMAPPABLE_PATHS_PROPERTY = "yoriwake.change.unmappable";

    /**
     * Every changed path relative to the root project, before any is dropped as off the classpath
     * or declared unread, comma-separated. Only matched against tests' declared dependencies
     * ({@code @Tag("yoriwake-depends-on:<glob>")} and {@link #DEPENDS_ON_TESTS_PROPERTY}), each of
     * which it can only add.
     */
    public static final String CHANGED_PATHS_PROPERTY = "yoriwake.change.paths";

    /**
     * The build's {@code dependsOn} entries scoped to tests, comma-separated, each its test patterns
     * ({@code ;}-separated), {@code =} and its glob over root-relative paths, with {@code %} and
     * {@code ,} escaped as in {@link #CHANGED_PATHS_PROPERTY}. A changed path an entry's glob
     * matches selects the tests its patterns name; it can only add.
     */
    public static final String DEPENDS_ON_TESTS_PROPERTY = "yoriwake.dependsOn.tests";

    /**
     * {@code true} when the build prints the task's selection summary from every test JVM's notes, so
     * none prints its own.
     */
    public static final String TALLY_BY_DECODE_PROPERTY = "yoriwake.tally.decode";

    /** The test task's project directory relative to the root project, {@code ""} for the root. */
    public static final String PROJECT_DIR_PROPERTY = "yoriwake.project.dir";

    /**
     * Set when every changed path was accounted for: off this task's classpath, or unreadable.
     * Without it an empty change set is indistinguishable from git having nothing to say.
     */
    public static final String ACCOUNTED_PROPERTY = "yoriwake.change.accountedFor";

    /** Changed classes whose absence from the map the daemon could prove means untested. */
    public static final String ABSENCE_PROVABLE_PROPERTY = "yoriwake.change.absenceProvable";

    /**
     * For each changed class the daemon could not prove that of, {@code <class>=<check>}: the check
     * that refused it first. Comma-separated. It names a full run's cause and changes no decision;
     * absent when none was refused.
     */
    public static final String ABSENCE_REFUSED_PROPERTY = "yoriwake.change.absenceRefused";

    /** Changed classes that are this task's own test classes, which discovery already runs. */
    public static final String OWN_TEST_CLASSES_PROPERTY = "yoriwake.change.ownTestClasses";

    /**
     * Changed test classes of this task that nothing else names: no other compiled class or
     * resource holds their name, and each declares a test. JUnit instantiates them, so what their
     * code does can reach another test only through a lookup, a read or an execution the agent
     * sees, and their discovery-time loading opens no window.
     */
    public static final String EXEMPT_TEST_CLASSES_PROPERTY = "yoriwake.change.exemptTestClasses";

    /**
     * Classes whose compiled bytes differ from the capture's while no changed source accounts for
     * them, comma-separated: a weaver's or post-processor's output. Selects the tests that
     * recorded one; one no test recorded forces.
     */
    public static final String CHANGED_BYTES_PROPERTY = "yoriwake.change.bytes";

    /**
     * Changed classes, and classes of changed bytes, whose scan-visible declarations (header,
     * annotations, member signatures) are the capture's, by binary name, comma-separated. A metadata
     * read of one opens no window: what the reader handed on is unchanged.
     */
    public static final String METADATA_UNCHANGED_PROPERTY = "yoriwake.change.metadataUnchanged";

    /**
     * Classes of changed bytes, by binary name, comma-separated, for which the daemon established
     * every condition of absence but the class-level annotation one, waived because their
     * scan-visible declarations are the capture's. Such a class no test recorded does not force
     * when no capturing JVM loaded or touched it but by a metadata read.
     */
    public static final String METADATA_ABSENCE_PROVABLE_PROPERTY = "yoriwake.change.metadataAbsenceProvable";

    /**
     * Build-produced non-class files on the classpath whose content differs from the capture's, and
     * the build files a dependency bump accepted, by their {@link #RESOURCE_TOUCH_FILE} path, comma-separated. Each selects the tests from its
     * first read on in every JVM that read it; a JVM whose reads were not recorded runs whole. One that
     * ends in a {@code /} is a directory that answers otherwise since a class or a class source came, went or
     * moved, by its {@link #LISTING_TOUCH_FILE} path, and one that ends in {@code !/} such an archive: each
     * selects the tests from its first listing on in every JVM that listed it, and whole a JVM whose
     * listings were not recorded. {@code *}{@code /} is a
     * directory outside the root project, whose listings no JVM records. One that starts with a {@code /} is
     * the name of such a class's class file or source file, and selects from the first {@link #LISTING_NAME} row so named on.
     */
    public static final String MOVED_FILES_PROPERTY = "yoriwake.change.movedFiles";

    /**
     * Library modules on the classpath whose jar a dependency bump moved or removed, by identity,
     * comma-separated and escaped as {@link #IGNORED_PATHS_PROPERTY}'s entries. Each selects the
     * tests from their JVM's first touch of its jar on ({@link #JAR_TOUCH_FILE}).
     */
    public static final String CHANGED_JARS_PROPERTY = "yoriwake.change.jars";

    /**
     * Directories ({@code a/b/}, {@code /} for a jar's root) whose entry names a bumped module changed,
     * as {@link #CHANGED_JARS_PROPERTY}. Each selects the tests from their JVM's first lookup of an
     * absent name in it on ({@link #MISS_TOUCH_FILE}).
     */
    public static final String MISS_DIRECTORIES_PROPERTY = "yoriwake.change.missDirs";

    /**
     * Changed classes whose compiled form differs from the capture's in line information only,
     * comma-separated: class prefixes, matched as {@link #CHANGED_CLASSES_PROPERTY}'s are. Each
     * selects the tests from their JVM's first debug touch of it on ({@link #DEBUG_TOUCH_FILE}),
     * and forces nothing while the map records debug touches; without them each is judged as a
     * changed class. Set only when {@code narrowLineOnlyChanges} is on, empty when nothing
     * was line-only.
     */
    public static final String LINES_ONLY_PROPERTY = "yoriwake.change.linesOnly";

    /**
     * Set under {@code aliasReadsStrict}: a file of the project's directories a read through another
     * name of theirs is placed under, one absolute path a line. One that cannot be read leaves the
     * JVM's reads unknown.
     */
    public static final String INNER_DIRECTORIES_PROPERTY = "yoriwake.internal.capture.innerDirectories";

    /**
     * A file of the library module jars on the test JVM's classpath, one {@code path \t identity} row
     * each, whose touches and absent-name lookups the agent records.
     */
    public static final String JAR_MODULES_PROPERTY = "yoriwake.jars.modules";

    /**
     * Changed paths the build's {@code pathIgnore} took out of the change set, comma-separated, each
     * as {@code <path> \t <entry>} with {@code %} and {@code ,} written as {@code %25} and {@code %2C}.
     * Each runs the tests from its first read on in every JVM whose reads the map recorded.
     */
    public static final String IGNORED_PATHS_PROPERTY = "yoriwake.change.ignored";

    /**
     * {@code true} when the file system the project lies on ignores letter case, so a changed path is
     * the one a test JVM read, asked for in vain or listed under another letter case. Unset, it is not.
     */
    public static final String IGNORES_CASE_PROPERTY = "yoriwake.change.ignoresCase";

    /**
     * The base flag as the build's command line spells it, {@code -Dyoriwake.base} on Maven, for the
     * advice an empty change set gives. Unset, it is Gradle's {@code -Pyoriwake.base}.
     */
    public static final String BASE_FLAG_PROPERTY = "yoriwake.change.baseFlag";

    /**
     * The digest of the build-script filter this run runs under; unset for an unfiltered run. The
     * loaded-class union is trusted only when it was recorded under the same filter.
     */
    public static final String UNION_FILTER_PROPERTY = "yoriwake.change.unionFilter";

    /**
     * The identity of the map the change set was computed for, as {@code FilterRule.mapIdentity} gives
     * it. A test JVM that reads another map refuses as {@link #CHANGE_SET_STALE_KIND}: the change set
     * lacks what changed since that map's capture. Unset, nothing is compared.
     */
    public static final String CHANGE_SET_MAP_PROPERTY = "yoriwake.change.map";

    /**
     * The build process that started the test JVM, which its journal repeats: two builds running one
     * task at once share the map directory, and neither may take the other's failures for its own.
     */
    public static final String BUILD_PROPERTY = "yoriwake.internal.build";

    /**
     * In the {@link #CHANGE_SET_FILE}, for the decode alone: each changed file that counts for this
     * task, from the repository's top level. {@code <path> \t <class>} for each class of the change
     * set it gave, {@code <path> \t} for one no test can be linked to; items escaped as those of
     * {@link #MOVED_FILES_PROPERTY}. No input of the decision.
     */
    public static final String CHANGE_SOURCES_PROPERTY = "yoriwake.change.sources";

    /**
     * In the {@link #CHANGE_SET_FILE}, for the decode alone: {@code true} when the run was refused
     * while its change set was made, or runs everything over another change, so its lists leave out
     * something that may link a test.
     */
    public static final String CHANGE_LISTS_EMPTIED_PROPERTY = "yoriwake.change.listsEmptied";

    /**
     * The file holding every list-valued change-set property, a {@link #CHANGE_SET_FILE} in the map
     * directory. A change set can name tens of thousands of paths, more than one command line
     * carries, so those properties are never passed to the test JVM directly. Set means the file
     * alone answers for them; a file that cannot be read refuses as {@link
     * #CHANGE_SET_UNREADABLE_KIND}.
     */
    public static final String CHANGE_SET_FILE_PROPERTY = "yoriwake.change.file";

    /**
     * Which build forked this JVM: {@link #HOST_MAVEN}, or Gradle when absent. Read once, when the
     * agent starts, so a property a test runner applies later cannot change it.
     */
    public static final String HOST_PROPERTY = "yoriwake.host";

    /** The host name of Maven, whose contract properties come from {@link #RUN_FILE_PROPERTY}. */
    public static final String HOST_MAVEN = "maven";

    /**
     * Under Maven, the run file holding every contract property in {@code java.util.Properties}
     * form and ending with {@link #RUN_FILE_END}. One that cannot be read whole refuses the run.
     */
    public static final String RUN_FILE_PROPERTY = "yoriwake.run.file";

    /**
     * The run file's name, beside the map. Each build process writes its own, {@code
     * run-<machine>-<pid>.properties}, so two builds at once never read each other's; {@link
     * #RUN_FILE_PROPERTY} says which one a test JVM reads.
     */
    public static final String RUN_FILE = "run.properties";

    /** The run file's last line, so a file cut short is not read as a smaller run. */
    public static final String RUN_FILE_END = "#end";

    /**
     * Why the daemon refused this run, as prose. Its presence forces a full run and is checked
     * before {@link #SELECT_PROPERTY}, so a refusal always wins.
     */
    public static final String REFUSED_PROPERTY = "yoriwake.refused";

    /** Which refusal it was, as a machine-readable token. */
    public static final String REFUSED_KIND_PROPERTY = "yoriwake.refused.kind";

    /** Every decline that held on this run, as refusal tokens, comma-separated, first one first. */
    public static final String DECLINES_PROPERTY = "yoriwake.declines";

    /**
     * The system properties {@code systemPropertyIgnore} left out of this selecting run's
     * environment comparison, comma-separated. Set only when it left one out.
     */
    public static final String FINGERPRINT_IGNORED_PROPERTY = "yoriwake.fingerprint.ignored";

    /**
     * A fresh value per run of a selecting test task. Each decision record carries it, so the decode
     * merges only the records this run wrote.
     */
    public static final String RUN_TOKEN_PROPERTY = "yoriwake.run.token";

    /**
     * Set only on a run the build expects to run no test: where each test JVM says whether it did, a file
     * named after its worker. The build keeps such a run's result for another change only when each one says
     * that nothing started.
     */
    public static final String ATTESTATION_DIR_PROPERTY = "yoriwake.internal.attestationDir";

    /**
     * The selection record a complement run reads, {@link #COMPLEMENT_RECORD_FILE} beside the map. Set
     * only once the plugin found the record's stamp equal to this run's; the test JVM then leaves out
     * each test it lists as ran, unless its own identity differs from the record's.
     */
    public static final String COMPLEMENT_RECORD_PROPERTY = "yoriwake.complement.record";

    /** The test-name globs and {@code @} annotation names whose tests selection may never skip, comma-separated. */
    public static final String ALWAYS_RUN_PROPERTY = "yoriwake.alwaysRun";

    /**
     * The refusal kind of a run whose change-set file could not be written or read, or, on Maven,
     * whose run file could not be read. Defined here because the agent raises it too.
     */
    public static final String CHANGE_SET_UNREADABLE_KIND = "change-set-unreadable";

    /**
     * The refusal kind of a run whose change set no longer describes the working tree or the map.
     * Defined here because the agent raises it too.
     */
    public static final String CHANGE_SET_STALE_KIND = "change-set-stale";

    /**
     * The refusal kind of a run under {@link #NESTED_LAUNCHER_STRICT_PROPERTY} whose build switches
     * yoriwake's JUnit Platform listener off. Defined here because the agent raises it, from the
     * configuration the test JVM itself reads.
     */
    public static final String LISTENERS_DEACTIVATED_KIND = "listeners-deactivated";

    /**
     * The refusal and full-run kind of a test JVM newer than the agent's ASM reads. Defined here
     * because the daemon refuses it from the launcher and the agent from the JVM it runs in.
     */
    public static final String TEST_JVM_UNSUPPORTED_KIND = "test-jvm-unsupported";

    /**
     * Lowers the class-file version the agent takes its ASM to read, for tests that need a test JVM
     * above it on an installed JDK. Never raises it.
     */
    public static final String AGENT_ASM_CEILING_PROPERTY = "yoriwake.internal.agentAsmCeiling";

    /**
     * The refusal kind of a complement run whose selection record does not match it. Defined here
     * because the agent raises it too, when the record cannot be read or its test JVM is not this
     * one.
     */
    public static final String COMPLEMENT_RECORD_MISMATCH_KIND = "complement-record-mismatch";


    /** The directory under the project cache dir ({@code .gradle/}) that holds one map per task. */
    public static final String MAP_ROOT_DIR = "yoriwake";

    /**
     * The change-set properties {@link #CHANGE_SET_FILE_PROPERTY} names, in {@link
     * java.util.Properties} format and ending with {@link #CHANGE_SET_END}, so a file cut short is
     * refused rather than read as a smaller change set. Rewritten by every selecting run. Each build
     * process writes its own, this name followed by {@code -<machine>-<pid>}, so two builds at once
     * never read each other's.
     */
    public static final String CHANGE_SET_FILE = "change-set";

    /** The last line of a whole {@link #CHANGE_SET_FILE}. */
    public static final String CHANGE_SET_END = "#end";

    /** The decoded map: {@code outcome \t durationNanos \t class,class \t testId} per record. */
    public static final String COVERAGE_FILE = "coverage.tsv";

    /** The map's format version. Written last, so records without it are a capture that died. */
    public static final String MAP_SCHEMA_VERSION_FILE = "schema-version";

    /**
     * The SHA-256 of the map's files, written after every decode that writes them. A content hash,
     * not a credential: a run given a trusted-map list compares the map's recomputed digest with the
     * list, never with this file. See {@code docs/contract.md}.
     */
    public static final String MAP_DIGEST_FILE = "map-digest";

    /**
     * The commit the map was last captured at. Absent means "unknown", never "current". Read by
     * the GitHub Action to check that a restored map's history is on the base branch.
     */
    public static final String CAPTURE_COMMIT_FILE = "capture-commit";

    /** The instrumentation scope the map was captured under, one package prefix per line. */
    public static final String SCOPE_FILE = "scope";

    /**
     * The scope JaCoCo actually instrumented under, read off the live task. Absent means unknown; an
     * empty include list means everything. Compared for equality, never parsed.
     */
    public static final String EFFECTIVE_SCOPE_FILE = "effective-scope";

    /** Classes the test JVMs loaded, unioned across workers, one per line. */
    public static final String LOADED_FILE = "loaded.txt";

    /**
     * How {@link #LOADED_FILE} was produced: {@code full}, followed by the digest of the build-script
     * filter the run ran under when it had one; anything else is not trusted.
     */
    public static final String LOADED_PROVENANCE_FILE = "loaded-provenance";

    /** The filter the loaded union was recorded under. Absent means the union speaks for nothing. */
    public static final String LOADED_SCOPE_FILE = "loaded-scope";

    /**
     * Per-test decisions, written by the agent and deleted by the plugin before a run: a stale one
     * would describe a run that did not happen beside a fresh map.
     */
    public static final String DECISIONS_FILE = "decisions.tsv";

    /**
     * What an observing run's verdicts and outcomes say together, written by the decode after every
     * observing run and deleted before every run, so it never describes an earlier one.
     */
    public static final String OBSERVATION_FILE = "observation.json";

    /**
     * What a selecting run that narrowed left of the tests that ran to an outcome, stamped with what
     * decided what they exercised: {@code test \t outcome} per row, after {@code #!} notes. Written by
     * the decode after such a run, removed after any other selecting run; a complement run reads it.
     */
    public static final String SELECTION_FILE = "selection.tsv";

    /**
     * The start of the name of a complement run's copy of the selection record it validated, beside the
     * map and outside {@link #RAW_DIR}, which {@link #COMPLEMENT_RECORD_PROPERTY} names. Each build
     * process has its own, removed by its decode.
     */
    public static final String COMPLEMENT_RECORD_FILE = "complement.record";

    /** The selection record's version, its {@link #VERSION_NOTE}. */
    public static final String SELECTION_VERSION = "1";

    /** A selection record note: the commit the tests ran at, with a clean tree at both ends. */
    public static final String STAMP_COMMIT_NOTE = "commit";

    /** A selection record note: the test task's path. */
    public static final String STAMP_TASK_NOTE = "task";

    /** A selection record note: the build's root directory, relative to the repository's top level. */
    public static final String STAMP_BUILD_ROOT_NOTE = "build-root";

    /** A selection record note: the project's path in the build tree, which names an included build. */
    public static final String STAMP_BUILD_PATH_NOTE = "build-path";

    /** A selection record note: a digest of the test runtime classpath, file by file. */
    public static final String STAMP_CLASSPATH_NOTE = "classpath";

    /**
     * A selection record note: a digest of the task's system properties, JVM arguments, include and
     * exclude patterns and framework filters.
     */
    public static final String STAMP_CONFIGURATION_NOTE = "configuration";

    /**
     * A selection record note: the same digest as {@link #STAMP_CONFIGURATION_NOTE}, read right
     * before the test JVM started, after the task's own {@code doFirst} actions.
     */
    public static final String STAMP_LATE_CONFIGURATION_NOTE = "configuration-late";

    /** A selection record note, under {@code complementStampStrict}: the salt of the {@link #STAMP_EXTENDED_NOTE_PREFIX} digests. */
    public static final String STAMP_EXTENDED_SALT_NOTE = "extended-salt";

    /**
     * What such a record's notes start with for the working directory, each variable and each file read
     * by path, followed by its name: the note holds the value's salted or keyed digest, whether it is
     * set, or why it could not be told.
     */
    public static final String STAMP_EXTENDED_NOTE_PREFIX = "extended:";

    /**
     * A selection record note, only under {@code buildOutputStrict}: a digest of each file under a build
     * directory the map's tests read by path, as the tests started.
     */
    public static final String STAMP_READ_BY_PATH_NOTE = "read-by-path";

    /**
     * Ends each writer's own copy of its decisions, {@code decisions.tsv.<pid>-<start>-<writer>.part}. The
     * parts hold the whole task. {@link #DECISIONS_FILE} is last-writer-wins across test JVMs until
     * a build merges the parts into it, as Gradle's does once the test task ends.
     */
    public static final String DECISIONS_PART_SUFFIX = ".part";

    /**
     * Where each test record ran: {@code jvm \t sequence \t testId}. A test can appear more than
     * once. The jvm is an opaque id the decoder assigns to one worker of one capture.
     */
    public static final String POSITIONS_FILE = "positions.tsv";

    /**
     * {@code jvm \t sequence \t class}: the first record sequence at or before which each class was
     * loaded, executed, or had its class or source file read in that JVM. {@link #FIRST_TOUCH_ANY}
     * as the class stands for every class.
     */
    public static final String FIRST_TOUCH_FILE = "first-touch.tsv";

    /**
     * {@code jvm \t sequence \t class}, as {@link #FIRST_TOUCH_FILE}, counting only what can reach a
     * test class from outside its own tests: a lookup by name or a read after discovery, or an
     * execution in another class's window. What an exempt test class is dated by.
     */
    public static final String NAMED_TOUCH_FILE = "named-touch.tsv";

    /**
     * {@code jvm \t sequence \t class}: each {@link #FIRST_TOUCH_FILE} row whose sequence is a
     * metadata read's ({@link #TOUCH_METADATA_READ}), with the sequence of the JVM's first other
     * touch of the class, or {@link #NO_OTHER_TOUCH} when it had none. A class whose scan-visible
     * declarations did not change is dated by this sequence instead. Absent in a map recorded before
     * metadata reads were: every row of the touch files then stands.
     */
    public static final String METADATA_FIRST_TOUCH_FILE = "metadata-first-touch.tsv";

    /** As {@link #METADATA_FIRST_TOUCH_FILE}, for the rows of {@link #NAMED_TOUCH_FILE}. */
    public static final String METADATA_NAMED_TOUCH_FILE = "metadata-named-touch.tsv";

    /** The sequence of a {@link #METADATA_FIRST_TOUCH_FILE} row whose class nothing else touched. */
    public static final String NO_OTHER_TOUCH = "-";

    /**
     * {@code jvm \t sequence \t kind \t path}: the first record sequence at or before which each
     * JVM read each non-class file beneath the root, the path relative to the root project as the
     * classpath-file digests name it. Kind {@link #RESOURCE_READ} is a read by anything but the
     * JDK's class loader, {@link #RESOURCE_LOADER} one by it; {@link #FIRST_TOUCH_ANY} as the path
     * stands for every file. Every JVM whose reads were recorded has a {@link #RESOURCE_RECORDED}
     * row; one without reads everything from its first record.
     */
    public static final String RESOURCE_TOUCH_FILE = "resource-touch.tsv";

    /** A {@link #RESOURCE_TOUCH_FILE} kind: read by anything but the JDK's class loader. */
    public static final String RESOURCE_READ = "read";

    /** A {@link #RESOURCE_TOUCH_FILE} kind: a manifest read by the JDK's class loader. */
    public static final String RESOURCE_LOADER = "loader";

    /**
     * A {@link #RESOURCE_TOUCH_FILE} kind, with sequence 0: the JVM's reads were recorded. Its path
     * is {@link #RESOURCE_RECORDED_SOURCES} when source files it opened are among them, and empty
     * in a map recorded before they were.
     */
    public static final String RESOURCE_RECORDED = "recorded";

    /** The path of a {@link #RESOURCE_RECORDED} row whose JVM's reads include the source files it opened. */
    public static final String RESOURCE_RECORDED_SOURCES = "sources";

    /**
     * {@code jvm \t sequence \t module}: the first record sequence at or before which each JVM reached
     * each library module's jar (a class defined from it, an entry found in it, an entry read, its
     * entries listed, the file opened by other zip code), by the module's identity;
     * {@link #FIRST_TOUCH_ANY} as the module stands for every one. Every JVM whose touches were recorded has a {@link #JARS_RECORDED} row at
     * sequence 0; one without reached every jar from its first record.
     */
    public static final String JAR_TOUCH_FILE = "jar-touch.tsv";

    /**
     * {@code jvm \t sequence \t directory}: the first record sequence at or before which each JVM
     * looked up a name in a library module jar that no jar held, by the name's directory; rows as
     * {@link #JAR_TOUCH_FILE}'s.
     */
    public static final String MISS_TOUCH_FILE = "miss-touch.tsv";

    /**
     * {@code jvm \t sequence \t kind \t value}: the first record sequence at or before which each JVM
     * could have come across a class file it held no reference to. Kind {@link #LISTING_DIRECTORY} is a
     * directory it listed, relative to the root project ({@code .} is the root); {@link
     * #LISTING_ARCHIVE} an archive whose entries it listed or counted, or that other zip code opened,
     * relative to the root or absolute outside it, library jars from outside the build left out; {@link
     * #LISTING_NAME} a class or source file asked for as a resource, by the name asked for, found or
     * not. {@link #FIRST_TOUCH_ANY} as the value stands for every one of its kind. Every JVM whose
     * listings were recorded has a {@link #LISTINGS_RECORDED} row with sequence 0 and no value; what one
     * without it listed is unknown. A class the capture did not hold forces unless no JVM did anything
     * here that could have found it, or, in the task's own test output, runs the tests from each JVM's
     * first listing that could show it ({@link #MOVED_FILES_PROPERTY}).
     */
    public static final String LISTING_TOUCH_FILE = "listing-touch.tsv";

    /** A {@link #LISTING_TOUCH_FILE} kind: a directory was listed. */
    public static final String LISTING_DIRECTORY = "directory";

    /** A {@link #LISTING_TOUCH_FILE} kind: an archive's entries were listed. */
    public static final String LISTING_ARCHIVE = "archive";

    /** A {@link #LISTING_TOUCH_FILE} kind: a class or source file was asked for as a resource. */
    public static final String LISTING_NAME = "name";

    /** A {@link #LISTING_TOUCH_FILE} kind: the JVM's listings were recorded. */
    public static final String LISTINGS_RECORDED = "recorded";

    /** The {@link #JAR_TOUCH_FILE} and {@link #MISS_TOUCH_FILE} value of a JVM whose touches were recorded. */
    public static final String JARS_RECORDED = "#recorded";

    /**
     * {@code jvm \t sequence \t class}: the first record sequence at or before which each JVM could
     * have seen a class's line numbers or text: built a stack trace element naming it, or read its
     * class or source file. Touches before the test plan started are at sequence 0. {@link
     * #FIRST_TOUCH_ANY} as the class stands for every class. Every JVM whose stack traces were
     * recorded has a {@link #DEBUG_RECORDED} row at sequence 0; one without is judged as if this file
     * said nothing about it. The first line is {@link #DEBUG_TOUCH_STAMP}.
     */
    public static final String DEBUG_TOUCH_FILE = "debug-touch.tsv";

    /** The {@link #DEBUG_TOUCH_FILE} value of a JVM whose stack traces were recorded. */
    public static final String DEBUG_RECORDED = "#recorded";

    /**
     * Starts {@link #DEBUG_TOUCH_FILE}'s first line, {@code #stamp \t commit \t jvms}: the capture
     * commit the map was dated at, and a digest of the JVM ids of {@link #POSITIONS_FILE} when it was
     * written. A file whose stamp no longer matches the map reads as absent.
     */
    public static final String DEBUG_TOUCH_STAMP = "#stamp";

    /** A first-touch class meaning "every class": the JVM's loads and reads were not all observed. */
    public static final String FIRST_TOUCH_ANY = "*";

    /**
     * {@code jvm \t mode}: how each JVM of the map was recorded. A JVM with no row, or a map with no
     * file, reads as {@link #MODE_SHARED}. Selection does not read it: which tests shared a JVM is
     * already in {@link #POSITIONS_FILE}. A selecting run that falls back to a full run does, and
     * does not capture over a map any JVM of which is {@link #MODE_ISOLATED}.
     */
    public static final String JVM_MODE_FILE = "jvm-mode.tsv";

    /**
     * {@code jvm \t fingerprint-id}: the environment each JVM of the map was recorded in, named by
     * its block in {@link #ENVIRONMENT_FINGERPRINTS_FILE}. A JVM that ran a test and has no row
     * makes a selecting run run everything. Only the plugin reads it.
     */
    public static final String ENVIRONMENT_FILE = "environment.tsv";

    /**
     * {@code fingerprint-id \t component \t value}, one block per distinct environment: the JDK, OS
     * and architecture in plain text, each system property ({@code sys:<name>}) and environment
     * variable ({@code env:<name>}) as a salted digest of its value.
     */
    public static final String ENVIRONMENT_FINGERPRINTS_FILE = "environment-fingerprints.tsv";

    /** The JVM was forked for one test class and ran tests of that class alone. */
    public static final String MODE_ISOLATED = "isolated";

    /** Any other JVM. */
    public static final String MODE_SHARED = "shared";

    /** The raw records directory, beneath the map; {@link #RECORDS_DIR_PROPERTY} points at it. */
    public static final String RAW_DIR = "raw";


    /** One journal per test JVM, {@code <pid>-<start>.journal}, in the {@link #RAW_DIR}. */
    public static final String OUTCOMES_DIR = "outcomes";

    /** Ends a journal's name. Its lines are the {@code JOURNAL_*} ones, tab-separated and escaped. */
    public static final String JOURNAL_SUFFIX = ".journal";

    /**
     * Follows the name of a journal, or of a list of failures, that could not be written to its end: what
     * it holds happened, and what it lacks says nothing.
     */
    public static final String JOURNAL_LOST_SUFFIX = ".lost";

    /**
     * {@code failures-<build>} beside the map, {@code build} as {@link #BUILD_PROPERTY} names it: what failed
     * in the test JVMs of that build's run. Not in {@link #RAW_DIR}, which another build of the same test
     * task clears as it starts.
     */
    public static final String FAILURES_DIR = "failures";

    /**
     * Ends the name of the file in {@link #FAILURES_DIR} that lists what failed in one test JVM, one
     * {@code <build> \t <id>} a line, as it happens; a test JVM in which nothing failed leaves none, or an
     * empty one. A later test JVM of the run leaves out nothing it lists: a retry is handed a failed test
     * without the others that made it run. Where {@link #JOURNAL_LOST_SUFFIX} follows, a failure may be
     * missing from the list, and a later test JVM leaves out no test at all.
     */
    public static final String FAILURES_SUFFIX = ".failures";

    /** {@code jvm \t <epoch ms> \t <build>}: the test JVM started, for that {@link #BUILD_PROPERTY}. The first line. */
    public static final String JOURNAL_JVM = "jvm";

    /**
     * The outermost test plan started. One JVM may run several, one after the other. Off the JUnit
     * Platform {@code plan-start \t <runner>}, {@link #RUNNER_JUNIT4} or {@link #RUNNER_TESTNG}, before
     * the first test or failure of a run, or as it starts where the runner says so.
     */
    public static final String JOURNAL_PLAN_START = "plan-start";

    /** Plain JUnit 4, whose ids name it as their engine. */
    public static final String RUNNER_JUNIT4 = "junit4";

    /** Plain TestNG, whose ids name it as their engine. */
    public static final String RUNNER_TESTNG = "testng";

    /**
     * {@code depends-on \t <entries>}, once a plain runner's run started: {@link
     * #DEPENDS_ON_TESTS_PROPERTY} as the test JVM was handed it, empty without one. No plain runner's
     * test JVM need judge it, so the decode does. A run that was refused writes none.
     */
    public static final String JOURNAL_DEPENDS_ON = "depends-on";

    /** {@code unseen \t <runner>}: that runner may have run tests of this JVM that the journal lacks. */
    public static final String JOURNAL_UNSEEN = "unseen";

    /** {@code start \t <n> \t test|container \t <id>}: it started; {@code n} names it from here on. */
    public static final String JOURNAL_START = "start";

    /** {@code failure \t <n> \t <class of the throwable>}, before the end of one that failed. */
    public static final String JOURNAL_FAILURE = "failure";

    /** {@code end \t <n> \t SUCCESSFUL|FAILED|ABORTED|RETRIED}. */
    public static final String JOURNAL_END = "end";

    /** How an attempt ended that failed and that TestNG's own retry analyzer runs again. */
    public static final String JOURNAL_RETRIED = "RETRIED";

    /** The outermost test plan ended. */
    public static final String JOURNAL_PLAN_END = "plan-end";

    /** {@code exit \t <epoch ms>}: the test JVM shut down in order. A halted or killed one writes none. */
    public static final String JOURNAL_EXIT = "exit";

    /** A {@link #JOURNAL_START} line's type of a test. */
    public static final String JOURNAL_TEST = "test";

    /** A {@link #JOURNAL_START} line's type of a container. */
    public static final String JOURNAL_CONTAINER = "container";

    /** What each failing test of the last executed run did, in the {@link #RAW_DIR}; written by the decode. */
    public static final String LAST_RUN_FILE = "last-run.json";

    /** One directory per test JVM, {@code worker-<id>}, so two workers never share a sequence. */
    public static final String WORKER_DIR_PREFIX = "worker-";

    /**
     * Before the plan's number in a record directory for a JVM's second and later test plans,
     * {@code worker-<id>-p<n>}: Surefire can run several plans in one JVM. A touch is
     * recorded once per JVM, in the plan that ran when it was drained, so the decoder reads a JVM's
     * directories as one sequence. A plan whose records are incomplete counts as having touched
     * every class from its start.
     */
    public static final String PLAN_DIR_SUFFIX = "-p";

    /** {@code sequence \t durationNanos \t byteCount \t outcome \t testId} per record. */
    public static final String INDEX_FILE = "index.tsv";

    /** One JaCoCo execution-data blob per record, named by its sequence number. */
    public static final String EXEC_FILE_FORMAT = "%06d.exec";

    /**
     * {@code sequence \t kind \t value}: what the JVM loaded or read for the first time before the
     * record with that sequence was taken. Trusted only when it ends with {@link #TOUCHES_COMPLETE}.
     */
    public static final String TOUCHES_FILE = "touches.tsv";

    /** A touch kind: a class was defined; the value is its binary name. */
    public static final String TOUCH_LOADED = "loaded";

    /**
     * A touch kind: a class was defined by a class loader other than the JDK's application and
     * platform loaders, or as a hidden or anonymous class from code outside the JDK; the value is
     * its binary name. Such a definition can be a second copy of a class, so it reaches that class
     * as a lookup of its name does.
     */
    public static final String TOUCH_DEFINED = "defined";

    /** A touch kind: a class or source file was opened; the value is its path or jar entry name. */
    public static final String TOUCH_READ = "read";

    /**
     * A touch kind: a class file was opened by a reviewed metadata reader, which hands on only what
     * the class declares; the value as {@link #TOUCH_READ}'s. Recorded apart from a touch, in
     * {@link #METADATA_FIRST_TOUCH_FILE} and {@link #METADATA_NAMED_TOUCH_FILE}.
     */
    public static final String TOUCH_METADATA_READ = "metadata-read";

    /**
     * A touch kind: a class was looked up by its name ({@code Class.forName}, a class loader,
     * {@code Lookup.findClass}); the value is the name, or {@link #FIRST_TOUCH_ANY} for a call that
     * can reach any class, such as a reviewed native library.
     */
    public static final String TOUCH_LOOKUP = "lookup";

    /** The cause of a {@link #TOUCH_ALL} when a test started a process: what it ran is recorded nowhere. */
    public static final String CHILD_PROCESS_STARTED = "a child process was started";

    /**
     * How the cause of a {@link #TOUCH_ALL} begins when a native library off the reviewed list was
     * loaded; the file follows, then {@link #NATIVE_LOADED_BY} and the loading class when it is known.
     */
    public static final String NATIVE_UNREVIEWED = "a native library that is not on the reviewed list was loaded: ";

    /** As {@link #NATIVE_UNREVIEWED}, for any library under {@link #NATIVE_REVIEWED_STRICT_PROPERTY}. */
    public static final String NATIVE_UNDER_STRICT = "a native library was loaded under nativeReviewedStrict: ";

    /**
     * How the cause begins when a reviewed library was loaded without its condition; the file
     * follows, then {@link #NATIVE_CONDITION_UNMET} and the reason.
     */
    public static final String NATIVE_WITHOUT_CONDITION = "a reviewed native library was loaded without its condition: ";

    /** Between a native library's file and the class that loaded it, in a cause. */
    public static final String NATIVE_LOADED_BY = " from ";

    /** Between a reviewed native library's file and why its condition did not hold, in a cause. */
    public static final String NATIVE_CONDITION_UNMET = ", since ";

    /** A touch kind with no value: the test plan started, so what follows is not discovery. */
    public static final String TOUCH_PLAN_STARTED = "plan-started";

    /**
     * A touch kind: a file that is not a class file was opened beneath the {@link
     * #CAPTURE_ROOT_PROPERTY}, an archive read whole included; its absolute path, or a jar entry
     * that is neither a class nor a source file as {@code <jar>!/<entry>}. One read may give
     * several rows, one per name it went by, or, for a read the agent could not place, its path as
     * given. A database SQLite was asked to open counts too, as do its journal and its log;
     * {@link #FIRST_TOUCH_ANY} for one that could not be named, a read of every file.
     */
    public static final String TOUCH_RESOURCE = "resource";

    /**
     * A touch kind: the JDK's own class loader read a jar's manifest, to open the jar or to define a
     * package from it; the value as {@link #TOUCH_RESOURCE}'s. What such a read takes from the
     * manifest is fixed, so it reaches a test only through the attributes the loader exposes.
     */
    public static final String TOUCH_LOADER_MANIFEST = "loader-manifest";

    /**
     * A touch kind: this JVM records {@link #TOUCH_RESOURCE} and {@link #TOUCH_LOADER_MANIFEST}
     * reads beneath the root it names. Without it, which files the JVM read is unknown.
     */
    public static final String TOUCH_RESOURCES_RECORDED = "resources-recorded";

    /** A touch kind: a jar was opened by something other than the JDK's own zip code; its path. */
    public static final String TOUCH_JAR = "jar";

    /**
     * A touch kind: a library module jar ({@link #JAR_MODULES_PROPERTY}) was reached, by a class
     * defined from it, an entry found in it or read from it, or its entries listed; its absolute path.
     */
    public static final String TOUCH_JAR_REACHED = "jar-reached";

    /**
     * A touch kind: a name was looked up in a library module jar and no jar held it in the same
     * record window; the name's directory, {@code a/b/}, or {@code /} for the jar's root.
     */
    public static final String TOUCH_MISSED = "missed";

    /** A touch kind: this JVM records {@link #TOUCH_JAR_REACHED} and {@link #TOUCH_MISSED}. */
    public static final String TOUCH_JARS_RECORDED = "jars-recorded";

    /**
     * A touch kind: a directory beneath the {@link #CAPTURE_ROOT_PROPERTY}, or the root itself, was
     * listed, whether or not it exists; its absolute path, or {@link #FIRST_TOUCH_ANY} for one listed
     * relative to an open handle.
     */
    public static final String TOUCH_LISTED = "listed";

    /**
     * A touch kind: an archive's entries were listed or counted by the JDK's own zip code; its absolute
     * path. A library jar from outside the build is left out. One opened by other zip code is a {@link
     * #TOUCH_JAR}.
     */
    public static final String TOUCH_LISTED_ARCHIVE = "listed-archive";

    /**
     * A touch kind: a class or source file was asked for as a resource, or looked for by name in an
     * archive {@link #TOUCH_LISTED_ARCHIVE} would name; the name asked for, found or not.
     */
    public static final String TOUCH_RESOURCE_NAME = "resource-name";

    /** A touch kind: this JVM records its listings: it was given the root, and every hook that feeds them is in place. */
    public static final String TOUCH_LISTINGS_RECORDED = "listings-recorded";

    /** A touch kind: a listing could not be recorded, so anything may have been listed by now; why. */
    public static final String TOUCH_LISTINGS_LOST = "listings-lost";

    /**
     * A touch kind: code that is not the JDK's was let into the JDK's class- or library-loading internals,
     * from where it can reach a class by a call no hook sees; the member, lookup or class it was let into.
     * It touches no class: a {@link #TOUCH_ALL} beside it does, under {@link #JDK_INTERNALS_STRICT_PROPERTY}.
     */
    public static final String TOUCH_JDK_INTERNALS = "jdk-internals";

    /**
     * A touch kind: a stack trace element naming a class was built or handed to Java code (a
     * throwable's trace, a thread's, a stack walker's frame, a thread dump, an element built by
     * hand); the value is the class's binary name.
     */
    public static final String TOUCH_STACK = "stack";

    /** A touch kind: this JVM records {@link #TOUCH_STACK}, every hook in place. */
    public static final String TOUCH_STACKS_RECORDED = "stacks-recorded";

    /**
     * A touch kind: from here on a line number may reach code unrecorded (a stack hook this JDK
     * could not take, a native agent, a frame read without an element); why. Only {@link
     * #DEBUG_TOUCH_FILE} reads it: what the JVM loaded is still known.
     */
    public static final String TOUCH_STACK_ALL = "stack-all";

    /**
     * A touch kind: from here on not everything was observed (a hook missing, a child process
     * started, native code outside the reviewed libraries, a class defined from bytes whose name
     * could not be read), so every class counts as touched; why.
     */
    public static final String TOUCH_ALL = "all";

    /**
     * The environment variables the test JVM read, one name per line, escaped as {@link Tsv} escapes
     * a field; {@link #ENV_READ_WHOLE} for a read of the whole environment. Names only, never a
     * value. Written per worker when every read was observed; the decode writes the union beside the
     * map under the same name when every worker wrote one.
     */
    public static final String ENV_READS_FILE = "env-reads.tsv";

    /** A line of {@link #ENV_READS_FILE} meaning a test read the whole environment. */
    public static final String ENV_READ_WHOLE = "*";

    /**
     * The system properties the test JVM's tests read, one name per line, escaped as {@link Tsv}
     * escapes a field; {@link #PROPERTY_READ_WHOLE} for a read of the whole table. Names only, never
     * a value. Written per worker when every read was observed. The decode keeps one row per JVM of
     * the map beside it under the same name, {@code jvm \t name \t name ...}, the rows of the JVMs a
     * partial capture retains included; a JVM without a row was not recorded.
     */
    public static final String PROPERTY_READS_FILE = "property-reads.tsv";

    /** A name in {@link #PROPERTY_READS_FILE} meaning a test read the whole property table. */
    public static final String PROPERTY_READ_WHOLE = "*";

    /** The last line of a {@link #TOUCHES_FILE} whose observation ended normally. */
    public static final String TOUCHES_COMPLETE = "#complete";

    /**
     * The run's overhead line, written when capture ends. Its {@code jvmMs=} token is how long the
     * JVM had run by then, its start included.
     */
    public static final String OVERHEAD_FILE = "overhead.txt";

    /**
     * The raw record format's version, stamped before the first record. Named apart from
     * {@link #MAP_SCHEMA_VERSION_FILE} so neither format can be read as the other.
     */
    public static final String RAW_SCHEMA_VERSION_FILE = "raw-schema-version";

    /**
     * Set when the plugin asked the test JVM to run its tests one at a time; the test JVM then
     * captures only once it has confirmed that it does.
     */
    public static final String PARALLELISM_OVERRIDE_PROPERTY = "yoriwake.parallelism.override";

    /** How this run treats in-JVM parallelism, one of the {@code PARALLELISM_} values; unset when it does not. */
    public static final String PARALLELISM_PROPERTY = "yoriwake.parallelism";

    /** The decision record's note carrying {@link #PARALLELISM_PROPERTY}, or what the test JVM found. */
    public static final String PARALLELISM_NOTE = "parallelism";

    /** A recording run that turned the engines' parallel switches off, and the test JVM confirmed it. */
    public static final String PARALLELISM_RECORDED_SEQUENTIALLY = "recorded-sequentially";

    /** A selecting run that kept the suite's parallel scheduling and captured nothing. */
    public static final String PARALLELISM_KEPT_NOT_CAPTURED = "kept-not-captured";

    /** The test JVM found its tests may run concurrently, so it captured nothing. */
    public static final String PARALLELISM_OVERRIDE_UNCONFIRMED = "override-unconfirmed";

    /**
     * Written by a worker that captured nothing because its tests may run concurrently, holding
     * why. One in any worker leaves the map exactly as it was.
     */
    public static final String PARALLEL_UNCONFIRMED_FILE = "parallel-unconfirmed";

    /**
     * Written only once a worker's whole run ended normally. The decoder dates the map only when
     * every worker wrote it: a JVM that died mid-run leaves records that still decode cleanly.
     */
    public static final String PLAN_COMPLETE_FILE = "plan-complete";

    /**
     * The tests still open when a worker's run ended without finishing, one id per line, escaped
     * as {@link Tsv} escapes: what was running when its JVM exited. Absent when none was open.
     */
    public static final String OPEN_TESTS_FILE = "open-tests";


    /** Each worker's list is {@code loaded-<worker>.txt}. */
    public static final String LOADED_WORKER_PREFIX = "loaded-";

    public static final String LOADED_WORKER_SUFFIX = ".txt";

    /**
     * Ends {@code loaded-<worker>.complete}, written when the test plan finished normally. A union is
     * evidence only if every run it came from finished, so the decoder counts these, not the lists.
     */
    public static final String COMPLETE_SUFFIX = ".complete";


    /**
     * The map's format version. Bumped only when a stale record could stay {@code SUCCESSFUL} while
     * being wrong, since a never-selected record is never re-observed; a bump discards every cached
     * map.
     */
    public static final int MAP_SCHEMA_VERSION = 7;

    /**
     * The raw record format's version. Bump it whenever the index columns, the record-id shapes or
     * the outcome values change.
     */
    public static final int RAW_SCHEMA_VERSION = 3;

    /** The decision record's version. Bumped when the meaning of a field changes, never when one is added. */
    public static final String DECISIONS_VERSION = "2";


    /**
     * Coverage from JVM and test-plan startup, which no test and no class owns. Running any test
     * re-executes it, so nothing narrower than the whole suite is safe when a change touches it.
     */
    public static final String UNATTRIBUTED_RECORD_ID = "[yoriwake:unattributed]";

    /**
     * Prefix for coverage owned by test classes rather than one test -- the window between two
     * tests, holding {@code @AfterAll}, {@code @BeforeAll} and construction. Followed by one or more
     * class unique-id prefixes joined by {@code |}.
     */
    public static final String CLASS_SCOPED_RECORD_PREFIX = "[yoriwake:class]";

    public static final String OUTCOME_SUCCESSFUL = "SUCCESSFUL";

    /** A window that is not a test and therefore has no result. */
    public static final String OUTCOME_NOT_A_TEST = "NONE";

    /** The platform reported no result, or the decoder found no in-scope class for a test. */
    public static final String OUTCOME_UNKNOWN = "UNKNOWN";

    /** A test the platform skipped. Recorded, so a re-enabled test is still selectable. */
    public static final String OUTCOME_SKIPPED = "SKIPPED";

    /**
     * A test that both passed and failed in one capture, as a retried test does when its retry
     * round's result differs from its first. Written by the decoder only, never by the agent; like
     * any outcome but {@link #OUTCOME_SUCCESSFUL}, it runs the test whatever changed.
     */
    public static final String OUTCOME_FLAKY = "FLAKY";


    /**
     * Marks a note about the run as a whole: {@code #!key \t value}. A plain {@code #} would be
     * indistinguishable from the header, and a reader skipping comments would skip these too.
     */
    public static final String NOTE_PREFIX = "#!";

    /** The record's own version, so a reader can tell a token this jar predates from one not produced. */
    public static final String VERSION_NOTE = "record-version";

    /** The rows the writer intended to write, so a reader can tell a file whose tail was lost. */
    public static final String ROWS_NOTE = "rows";

    /**
     * Which writer's answer survived, as {@code <n> of <m>}. The file stays last-writer-wins; this
     * makes the survivor say it holds one discovery request's answer rather than the task's. Absent
     * from a merged file, which notes {@link #JVMS_NOTE} and {@link #WRITERS_NOTE} instead.
     */
    public static final String WRITER_NOTE = "writer";

    /** On a merged file: how many test JVMs wrote the records it merges. */
    public static final String JVMS_NOTE = "jvms";

    /** On a merged file: how many records it merges. */
    public static final String WRITERS_NOTE = "writers";

    /** On a merged file that does not hold the whole task: why, as prose. */
    public static final String PARTIAL_NOTE = "partial";

    /**
     * {@code <key>=<count>}, comma-separated: the tests this writer counted, by the console tally's
     * keys. Absent when it counted none.
     */
    public static final String TALLY_NOTE = "tally";

    /**
     * {@code 1} once a test was left out that the build's own filters let through, so without
     * selection it would have run. Absent when none was, or when that could not be told.
     */
    public static final String LEFT_OUT_OF_THE_BUILD_NOTE = "left-out-of-the-build";

    /**
     * {@code pinned \t patterns \t unreadable [\t class]}: the tests a pin kept, the always-run
     * entries configured, and the test classes pinned because their annotations could not be read,
     * with the first of them. Noted when a pin kept a test.
     */
    public static final String PINS_NOTE = "pins";

    /**
     * {@code entry \t 1|0}: an always-run entry, and whether it matched a test here. One per entry,
     * from a writer that counted or pinned a test.
     */
    public static final String ALWAYS_RUN_NOTE = "always-run";

    /** One of the {@code RUN_*} values. */
    public static final String OUTCOME_NOTE = "outcome";

    /**
     * The coarse token saying which side forced, when the outcome is {@link #RUN_FULL} because the
     * daemon or the selector forced it; absent for an observing run and a complement-record
     * mismatch.
     */
    public static final String FULL_RUN_KIND_NOTE = "full-run-kind";

    public static final String FULL_RUN_REASON_NOTE = "full-run-reason";

    /**
     * {@code <class>=<check>}, comma-separated: each changed class the map has no coverage for, when
     * that alone runs everything, with the first check that kept it from being left out. On an
     * observing run, what a selecting run would have noted.
     */
    public static final String UNCOVERED_NOTE = "uncovered";

    /**
     * {@code optimistic} on a selecting run in optimistic mode; absent on a safe one. A test that run
     * left out and the safe rule runs is recorded {@code LOOSENED}.
     */
    public static final String MODE_NOTE = "mode";

    /**
     * What a test JVM did about {@link #FAIL_FAST_ORDER_PROPERTY}: one of the {@code ORDER_*} values;
     * absent when it was not asked.
     */
    public static final String ORDER_NOTE = "order";

    /** {@link #ORDER_NOTE}: the Jupiter tests ran in fail-fast order. */
    public static final String ORDER_FAIL_FAST = "fail-fast";

    /** {@link #ORDER_NOTE}: the run records, and a map must hold the suite's own order. */
    public static final String ORDER_OFF_RECORDING = "off:recording";

    /** {@link #ORDER_NOTE}: the run leaves nothing out, or leaves out what another run ran. */
    public static final String ORDER_OFF_RUNS_EVERYTHING = "off:runs-everything";

    /** {@link #ORDER_NOTE}: the build or the suite sets Jupiter's default order itself. */
    public static final String ORDER_OFF_BUILD_ORDER = "off:build-order";

    /** {@link #ORDER_NOTE}: the run is under {@code nestedLauncherStrict}. */
    public static final String ORDER_OFF_NESTED_STRICT = "off:nested-launcher-strict";

    /** {@link #ORDER_NOTE}: yoriwake's JUnit Platform listener is switched off. */
    public static final String ORDER_OFF_LISTENERS_OFF = "off:listeners-off";

    /** {@link #ORDER_NOTE}: Jupiter 5.8 or later ordered no class or method here. */
    public static final String ORDER_OFF_NO_JUPITER = "off:no-jupiter";

    /** {@link #ORDER_NOTE}: the order could not be worked out. */
    public static final String ORDER_OFF_FAILED = "off:failed";

    /**
     * The refusal token: copied from {@link #REFUSED_KIND_PROPERTY}, or raised by the agent itself
     * (an unreadable change-set or run file, a complement-record mismatch).
     */
    public static final String REFUSAL_KIND_NOTE = "refusal-kind";

    /** Every decline that held, copied from {@link #DECLINES_PROPERTY}. */
    public static final String DECLINES_NOTE = "declines";

    /** The properties left out of the environment comparison, copied from {@link #FINGERPRINT_IGNORED_PROPERTY}. */
    public static final String FINGERPRINT_IGNORED_NOTE = "fingerprint-ignored";

    /** How many changed paths {@code pathIgnore} took out, from {@link #IGNORED_PATHS_PROPERTY}. */
    public static final String PATHS_IGNORED_NOTE = "paths-ignored";

    /**
     * How many changed classes changed in line information only, from {@link #LINES_ONLY_PROPERTY}:
     * noted, zero included, whenever {@code narrowLineOnlyChanges} was on.
     */
    public static final String LINES_ONLY_NOTE = "lines-only";

    /**
     * What a selecting run of the same inputs would have noted as its outcome, on an observing run:
     * {@code outcome [\t full-run-kind [\t refusal-kind]]}. The {@link #OUTCOME_NOTE} says what ran.
     */
    public static final String OBSERVED_OUTCOME_NOTE = "observed-outcome";

    /** Prefixes each recorded input property, {@code input.<property>}, to re-decide offline. */
    public static final String INPUT_NOTE_PREFIX = "input.";

    public static final String RUN_NARROWED = "narrowed";

    public static final String RUN_FULL = "full-run";

    public static final String RUN_NOT_REQUESTED = "selection-not-requested";

    /** Outcome: a complement run left out the tests a selecting run's record lists as ran. */
    public static final String RUN_COMPLEMENTED = "complemented";

    /** On a complement run: {@code leftOut \t ran}, the tests this writer left out and included. */
    public static final String COMPLEMENT_NOTE = "complement";

    /**
     * On a run that narrows a plain framework: whether its executor took the hook that leaves a
     * class out, as {@link #PLAIN_FILTER_HOOKED}, {@link #PLAIN_FILTER_UNHOOKED} or
     * {@link #PLAIN_FILTER_UNSUPPORTED}.
     */
    public static final String PLAIN_FILTER_NOTE = "plain-filter";

    /** The executor took the hook. */
    public static final String PLAIN_FILTER_HOOKED = "hooked";

    /** The executor's shape was not one the hook knows, so every class ran. */
    public static final String PLAIN_FILTER_UNHOOKED = "unhooked";

    /**
     * A judgement threw, so at least the class it was judging ran; a judgement the hook could not
     * reach goes unnoticed and reads as {@link #PLAIN_FILTER_HOOKED}.
     */
    public static final String PLAIN_FILTER_UNSUPPORTED = "unsupported";

    /**
     * {@code <token>=<count>}, comma-separated: how many classes ran whole because of a runner or
     * shape selection does not judge, by the closed tokens below.
     */
    public static final String CLASS_RUNS_WHOLE_NOTE = "class-runs-whole";

    /** {@code token \t class}: the first class {@link #CLASS_RUNS_WHOLE_NOTE} counts under that token. */
    public static final String CLASS_RUNS_WHOLE_FIRST_NOTE = "class-runs-whole-first";

    /** On a run that narrows a plain framework: how many classes this writer left out. */
    public static final String PLAIN_LEFT_OUT_NOTE = "plain-left-out";

    /**
     * {@code glob \t class [\t resolved]}: a {@code yoriwake-depends-on:} tag's glob as written, one
     * test class carrying it, and the glob over root-relative paths when the run was handed its
     * project's directory. One per distinct glob and class, on every run that discovers tests, so
     * the build can report a tag that matches no file.
     */
    public static final String DEPENDS_ON_TAG_NOTE = "depends-on-tag";

    /**
     * {@code glob \t pattern \t 1|0}: a {@code dependsOn} entry scoped to tests, its glob over
     * root-relative paths, one of its patterns, and whether that pattern named a test this JVM
     * discovered. One per pattern, from a JVM that judged tests against them; the build reports a
     * pattern no JVM of the task matched.
     */
    public static final String DEPENDS_ON_TESTS_NOTE = "depends-on-tests";

    /**
     * {@code directory \t failure}: the tests this writer left out could not be listed there for
     * GraalVM's native test image ({@link #NATIVE_TEST_IDS_PROPERTY}), so an image made from that
     * directory lacks them. The build says so.
     */
    public static final String NATIVE_TEST_IDS_NOTE = "native-test-ids-not-listed";

    /** A JUnit 4 class whose runner is not on the allow-list. */
    public static final String CLASS_RUNS_WHOLE_JUNIT4_RUNNER = "junit4-runner";

    /** A JUnit 4 class whose tests' descriptions name another class, no method, or none at all. */
    public static final String CLASS_RUNS_WHOLE_JUNIT4_SHAPE = "junit4-shape";

    /** A JUnit 4 class whose runner cannot be filtered. */
    public static final String CLASS_RUNS_WHOLE_JUNIT4_NOT_FILTERABLE = "junit4-not-filterable";

    /** Discovery never asked, so there is no decision to describe. */
    public static final String RUN_NOT_DECIDED = "not-decided";


    /**
     * Starts a rule line, {@code #+test \t rule,rule}: every rule that would run that test,
     * whichever one decided it. One per row, after the rows, and only when {@link #RULES_NOTE} is
     * {@link #RULES_COMPLETE} or {@link #RULES_FROM_REFUSED_INPUTS}. A {@code #} line, so a reader
     * of the rows alone never sees one.
     */
    public static final String RULES_LINE_PREFIX = "#+";

    /**
     * Starts a reached-by line, {@code #>test \t class,class}: every changed class behind the test's
     * coverage rules, as the rule matched it (a changed class prefix, an exact compiled name from
     * the changed bytes, or the changed test class itself), the class reaching the most included
     * rows of the record first, ties by name. One per row that has any, after the rule lines, and
     * only when they are written.
     */
    public static final String REACHED_BY_LINE_PREFIX = "#>";

    /**
     * Starts an observation line, {@code #?test \t verdict \t reason}: the row a selecting run would
     * have written for that test, on an observing run, whose own row says it ran. One per row, after
     * the rows and the rule lines.
     */
    public static final String OBSERVATION_LINE_PREFIX = "#?";

    /**
     * Starts a ran line, {@code #=test \t outcome}: an included row whose test finished
     * {@code SUCCESSFUL} or {@code FAILED} in the outermost test plan of this JVM. One per such row,
     * after the observation lines.
     */
    public static final String RAN_LINE_PREFIX = "#=";

    /**
     * Starts a left-out name line, {@code #~test \t kind}, one per excluded row whose names could be read, after the ran lines,
     * only under {@link #REPORT_DESELECTED_PROPERTY}. A {@link #LEFT_OUT_NAMED} one goes on with what a
     * report may call the test: {@code class \t the class's display name \t its title \t the test's
     * display name \t its legacy reporting name}. The title is the class's {@code @DisplayName}, else
     * its legacy reporting name.
     */
    public static final String LEFT_OUT_NAME_LINE_PREFIX = "#~";

    /** The test's names follow. */
    public static final String LEFT_OUT_NAMED = "named";

    /** Its tests are named only as they run, such as a {@code @ParameterizedTest}'s invocations. */
    public static final String LEFT_OUT_TEMPLATE = "template";

    /** Nothing tells the class a report would file it under, or whether the build runs it at all. */
    public static final String LEFT_OUT_UNNAMED = "unnamed";

    /** The build's own filters leave it out too, or it is no test. */
    public static final String LEFT_OUT_NOT_REPORTED = "not-reported";

    /** The run's {@link #RUN_TOKEN_PROPERTY}, noted only when the run was given one. */
    public static final String RUN_TOKEN_NOTE = "run-token";

    /**
     * Prefixes each of the test JVM's {@link #JVM_IDENTITY_PROPERTIES}, {@code jvm.<property>}, noted
     * beside {@link #RUN_TOKEN_NOTE}.
     */
    public static final String JVM_NOTE_PREFIX = "jvm.";

    /** The test JVM's system properties that say which runtime and platform it is, comma-separated. */
    public static final String JVM_IDENTITY_PROPERTIES = "java.version,java.vendor,java.vm.name,os.name,os.arch";

    /** What the rule lines were computed from: one of the {@code RULES_*} values. */
    public static final String RULES_NOTE = "rules";

    /**
     * Every full-run kind whose condition held, comma-separated in the order the selector checks
     * them, or {@link #RULE_NONE}. {@link #FULL_RUN_KIND_NOTE} names only the first.
     */
    public static final String FORCING_KINDS_NOTE = "forcing-kinds";

    /** The rules were computed from every input the selector reads. */
    public static final String RULES_COMPLETE = "complete";

    /**
     * The daemon refused after it had a change set, and the rules were computed from what it handed
     * over. A refusal the inline scan or the digest rule raised hands over the changed classes
     * without inline consumers and without changed bytes.
     */
    public static final String RULES_FROM_REFUSED_INPUTS = "from-refused-inputs";

    /** The daemon refused before it had a change set, so no rule could be computed. */
    public static final String RULES_NO_CHANGE_SET = "no-change-set";

    /** There was no usable map, so no rule could be computed. */
    public static final String RULES_NO_MAP = "no-map";

    /** Computing the rules threw. What ran is unaffected: the rules are computed after the decision. */
    public static final String RULES_FAILED = "failed";

    /** A rule line, or {@link #FORCING_KINDS_NOTE}, naming nothing. */
    public static final String RULE_NONE = "none";

    /** A rule line whose rules could not be computed for that one test. */
    public static final String RULE_UNKNOWN = "unknown";

    /** The test's own coverage holds a changed class. */
    public static final String RULE_REACHES_CHANGE = "reaches-change";

    /** Its own test class changed, and the map holds it as a test of that class. */
    public static final String RULE_OWN_CLASS_CHANGED = "own-class-changed";

    /** The test's own coverage holds a class whose bytes changed with no changed source behind them. */
    public static final String RULE_CHANGED_BYTES = "changed-bytes";

    /** A class-scoped record of the test's class (the window between two tests) reaches the change. */
    public static final String RULE_CLASS_SETUP = "class-setup";

    /** The test ran at or after its JVM first touched a changed class or its file. */
    public static final String RULE_SHARES_JVM_CHANGED_CLASS = "shares-jvm-changed-class";

    /** The test ran at or after its JVM first touched a class whose bytes changed. */
    public static final String RULE_SHARES_JVM_CHANGED_BYTES = "shares-jvm-changed-bytes";

    /**
     * The test ran at or after its JVM first read a build-produced classpath file that moved since
     * the capture, or first listed a directory or an archive that answers otherwise since a class or a
     * class source came, went or moved, or first asked for such a file by name, or in a JVM whose reads
     * or listings were not recorded.
     */
    public static final String RULE_SHARES_JVM_MOVED_CLASSPATH_FILE = "shares-jvm-moved-classpath-file";

    /**
     * The test ran at or after its JVM first read a changed path {@code pathIgnore} declares no test
     * reads, a directory above it, or every file.
     */
    public static final String RULE_SHARES_JVM_IGNORED_PATH = "shares-jvm-ignored-path";

    /**
     * The test ran at or after its JVM first reached the jar of a library module a dependency bump
     * moved or removed, or first looked up an absent name in a directory the bump changed, or in a
     * JVM whose touches of library jars were not recorded.
     */
    public static final String RULE_SHARES_JVM_CHANGED_JAR = "shares-jvm-changed-jar";

    /**
     * The test ran at or after the point from which its JVM's touches were not all observed
     * ({@link #FIRST_TOUCH_ANY}): a child process, a native library off the reviewed list, a hook
     * missing. Which one is in that worker's raw {@link #TOUCHES_FILE}, not in the map.
     */
    public static final String RULE_SHARES_JVM_UNOBSERVED = "shares-jvm-unobserved";

    /** The map holds no position for the test, so the first-touch rule cannot date it. */
    public static final String RULE_SHARES_JVM_UNPOSITIONED = "shares-jvm-unpositioned";

    /**
     * The test ran at or after its JVM first could have seen the line numbers or the text of a
     * class that changed in line information only, or of every class.
     */
    public static final String RULE_SHARES_JVM_LINES_OBSERVED = "shares-jvm-lines-observed";

    /** The map does not record the test as having passed. */
    public static final String RULE_NOT_KNOWN_TO_PASS = "not-known-to-pass";

    /** The map has never seen the test. */
    public static final String RULE_NOT_IN_MAP = "not-in-map";

    /** Pinned by pattern, tag or annotation. */
    public static final String RULE_ALWAYS_RUN = "always-run";

    /** Its {@code yoriwake-depends-on:} tag, or a {@code dependsOn} entry naming it, matches a changed path. */
    public static final String RULE_DECLARES_CHANGED_PATH = "declares-changed-path";

    /**
     * Its engine runs every test it discovered or none, so selection never leaves one out. Also the
     * console tally's spelling for such tests.
     */
    public static final String RULE_ENGINE_RUNS_EVERYTHING = "engine-runs-everything";

    /** Rounded up to its class because another test there is selected. */
    public static final String RULE_CLASS_GRANULARITY = "class-granularity";

    /** Its class uses a runner or construct selection does not leave out, so the whole class runs. */
    public static final String RULE_CLASS_RUNS_WHOLE = "class-runs-whole";

    /**
     * A TestNG test that runs depends on it, and TestNG runs none without it. Also the console tally's
     * spelling for such tests.
     */
    public static final String RULE_DEPENDED_ON = "depended-on";
}
