"""Reintroduces each defect the guards should catch, and reports whether they fire.

A guard that has only ever passed has not been shown to detect anything, and this project has
shipped a green test that could not fail more than once. This is what turns a green suite into a
suite known to go red.

Each guard is an entry in MUTATIONS: a literal fragment of a source, the defect to put in its
place, the suite to run, and the test that must be the one to fail. Every source is restored from
an in-memory copy and checked byte for byte afterwards.

    python3 scripts/prove_guards.py --mode fast           # the cheap suites, a few minutes
    python3 scripts/prove_guards.py                       # every guard, the gate for plugin/ and agent/
    python3 scripts/prove_guards.py --guard LABEL         # one guard, by its label
    python3 scripts/prove_guards.py --changed origin/main # the guards a change can affect
    python3 scripts/prove_guards.py --against origin/main # name guards a change removes or re-aims
    python3 scripts/prove_guards.py --shard 3/20          # the guards CI's shard 3 of 20 runs

Run from the repository root. Paths in MUTATIONS are relative to it. By default the guards run in
worker worktrees under `sandbox/prove-guards/`, and this tree is never written.

On Windows the same commands run under `python`, and Gradle starts through `gradlew.bat`. A suite
that cannot run there fails unmutated and is refused, naming its first failure, before any source
is mutated. One guard per suite on a Windows runner with a CRLF checkout: unit, agent,
functional, decoder, reference, jdk identity, sbom, configuration guards, break, portal, qualify,
replay, revert, process, config cost, order, mutations, sharding, sweep and corpus fire there;
python, ci, scan, controls, preflight, maven and maven break fail unmutated there.

**DO NOT EDIT A MUTATED SOURCE WHILE THIS IS RUNNING WITH `--jobs 1`.** That mode mutates this tree
in place, and the restore writes back the whole in-memory `original`, so an edit made to a mutated
file mid-run is DISCARDED -- and silently, because the byte-identical check compares against the
pre-mutation digest and still passes. Only an edit that destroys a mutation's anchor surfaces at
all, as `MUTATION DID NOT APPLY`. A run whose tree changed underneath it also proves nothing about
the tree you end up with, so the honest recovery is to stop it, not to read its report.

**Two modes, because a harness nobody runs proves nothing.** `--mode full` is everything and is the
gate before a change to `plugin/` or `agent/`. `--mode fast` runs the suites cheap enough to sit in
front of an ordinary commit, and says how many guards it did NOT attempt -- a run that proved a
third of them must not read like a run that proved all of them. The split is by measured cost, not
by guess; see SUITES. Count what a run will attempt from its first line, not from a duration
written anywhere: the table grows, and every written duration has gone stale.
"""
import argparse, atexit, contextlib, fnmatch, glob, itertools, json, os, re, shutil, signal, subprocess, sys, hashlib, math, time
from xml.etree import ElementTree

sys.path.insert(0, os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                                "bench"))
import checkout as yoriwake_checkout  # noqa: E402  (the one place the tree is resolved)
import progress  # noqa: E402  (the counted lines a CI log shows while a shard runs)

# Every source this script reads or writes is UTF-8, stated rather than inherited. The Kotlin
# sources carry em-dashes; under a non-UTF-8 default locale the first read of one aborts the run
# before any mutation applies, which diagnoses nothing and looks like a broken harness.
ENCODING = "utf-8"


def read_source(path):
    with open(path, encoding=ENCODING) as handle:
        return handle.read()


def write_source(path, text):
    with open(path, "w", encoding=ENCODING) as handle:
        handle.write(text)


# A mutation is applied to decoded text, so its anchors match a CRLF checkout too; the source is
# saved and restored as BYTES. Text-mode reads fold '\r\n' into '\n' and text-mode writes emit the
# platform's ending, so restoring the decoded text turned a CRLF file into LF on Linux and macOS and
# an LF file into CRLF on Windows -- and a check that hashed decoded text passed both.
def read_bytes(path):
    with open(path, "rb") as handle:
        return handle.read()


def write_bytes(path, data):
    with open(path, "wb") as handle:
        handle.write(data)


def check_restored(path, original):
    """Refuses a source whose bytes are not `original` after its restore."""
    assert hashlib.sha256(read_bytes(path)).hexdigest() == hashlib.sha256(original).hexdigest(), \
        f"restore failed: {path}"


def source(path):
    """Where a mutation's repository-relative path is on disk, in the tree under test.

    Resolved at call time rather than import, because each worker points the setting at its own
    tree after it starts.
    """
    return os.path.join(yoriwake_checkout.root(), path)


# Guards prove test outcomes, and the functional suite's coverage would only add time; the same
# arguments everywhere, so the warm-up's configuration cache entry is the one the runs reuse.
# A mutation may leave the compiler something to warn about; it is judged on its test, not refused.
# The Kotlin daemon gets 2 GB instead of the Gradle daemon's 512 MB it inherits: one daemon
# compiles every worker tree in turn, and at 512 MB it crashed on CI in the second to fourth tree,
# never the first ("Exception during IR lowering", "Couldn't transform method node"); the same code
# compiled when the shard ran again.
# Every build starts with --no-watch-fs: the daemon rescans the sources instead of trusting its
# file-system watcher, which on macOS missed a mutation's edit and left a compile task UP-TO-DATE,
# so the guard ran unmutated code (see `bench/run.py`, NO_WATCH_FS).
NO_WATCH_FS = "--no-watch-fs"
# No checksums either: a guard may put a library back to a version `gradle/verification-metadata.xml`
# does not hold, and nothing built here ships.
GRADLE_ARGS = [NO_WATCH_FS, "--dependency-verification=off", "-Pyoriwake.functional.coverage=false",
               "-Pyoriwake.kotlinWarningsAsErrors=false",
               "-Pkotlin.daemon.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=1g"]


def wrapper(tree):
    """The Gradle wrapper that starts a build in `tree`.

    `./gradlew` is a shell script, which Windows cannot execute, so there it is the batch file, by
    absolute path: Windows looks a bare program name up beside this process, not in `cwd=`.
    """
    return os.path.join(tree, "gradlew.bat") if os.name == "nt" else "./gradlew"


# The build the suite running in this process started last: its tree, when it started, what it
# printed and whether it failed. A suite returns only its failing tests' names, and a baseline that
# fails has to say why.
_LAST_BUILD = {}


def gradle(args):
    """The Gradle wrapper in the tree under test.

    No stdin: interrupted, `cmd.exe` would wait on a "Terminate batch job (Y/N)?" nobody sees.
    """
    tree = yoriwake_checkout.root()
    _LAST_BUILD.update(tree=tree, started=time.time(), output="", failed=False)
    done = subprocess.run([wrapper(tree)] + GRADLE_ARGS + args, capture_output=True, text=True,
                          stdin=subprocess.DEVNULL, cwd=tree)
    _LAST_BUILD.update(output=(done.stdout or "") + (done.stderr or ""), failed=done.returncode != 0)
    return done


def _restore_on_signal(path, original):
    """Puts `path` back if this process is interrupted. Returns a callable that disarms it.

    The `finally` around each mutation is enough for an exception and useless for a kill: SIGINT
    and SIGTERM do not run it, and neither does a `kill -9` (nothing can help there). What survives
    is a mutated source that looks like a hand edit. Registering the undo BEFORE the write is the
    half that matters -- armed after it, the window this exists to close is still open.
    """
    def put_back(*_):
        try:
            write_bytes(path, original)
        except Exception:
            pass
        raise SystemExit(130)

    previous = {}
    for received in (signal.SIGINT, signal.SIGTERM):
        try:
            previous[received] = signal.signal(received, put_back)
        except (ValueError, OSError):
            # Not the main thread, or a platform without it. The atexit hook below still stands.
            pass
    at_exit = lambda: write_bytes(path, original)  # noqa: E731
    atexit.register(at_exit)

    def disarm():
        for received, handler in previous.items():
            try:
                signal.signal(received, handler)
            except (ValueError, OSError):
                pass
        try:
            atexit.unregister(at_exit)
        except Exception:
            pass
    return disarm

PY_SRC = "bench/run.py"
MAVEN_HARNESS = "bench/maven_build.py"
SWEEP_SRC = "bench/sweep_corpus.py"
CORPUS_SRC = "bench/corpus_state.py"
CONTROLS_SRC = "bench/controls.py"
COST_SRC = "bench/cost.py"
VINTAGE_RUNNERS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/platform/VintageRunners.java"
PLATFORM_SUITES = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/platform/PlatformSuites.java"
SELECTION_FILTER = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/platform/SelectionFilter.java"
SELECTION_RUN = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/select/SelectionRun.java"
ALWAYS_RUN = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/select/AlwaysRun.java"
CLASS_ANNOTATIONS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/ClassAnnotations.java"
CLASS_VERDICTS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/select/ClassVerdicts.java"
JUNIT4_SELECTION = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/engines/JUnit4Selection.java"
LOADED_CLASS_RECORDER = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/LoadedClassRecorder.java"
JUNIT4_HOOK = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/engines/JUnit4Hook.java"
SELECTOR = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/select/Selector.java"
CHANGE_DETECTION = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ChangeDetection.kt"
INLINED_SOURCES = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/bytecode/InlinedSources.kt"
COMPILED_NAMES = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/CompiledNames.kt"
SCALA_PACKAGES = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ScalaPackages.kt"
DECISION_RECORD = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/platform/DecisionRecord.java"
REQUEST_FILTERS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/platform/RequestFilters.java"
AGENT_NATIVE_TEST_IDS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/platform/NativeTestIds.java"
FILTER_RULE = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/select/FilterRule.java"
MAP_READER = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/select/MapReader.java"
RULES = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/select/Rules.java"
REPLAY_SRC = "bench/replay_decisions.py"
BUILD_MEMO = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/facts/BuildMemo.kt"
YORIWAKE_PLUGIN = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/YoriwakePlugin.kt"
TEST_TASK_WIRING = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/TestTaskWiring.kt"
PROJECT_SETTINGS = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/ProjectSettings.kt"
JACOCO_SCOPING = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/JacocoScoping.kt"
AUDIT_TASK = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/tasks/AuditTask.kt"
DECODE_TASK = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/tasks/DecodeTask.kt"
EFFECTIVE_SCOPE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/bytecode/EffectiveScope.kt"
MAP_AGE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/MapAge.kt"
DECODE_RUN = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/DecodeRun.kt"
DECISION_PARTS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/DecisionParts.kt"
AGENT_CONTRACT = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/contract/AgentContract.java"
TEST_CLASS_IDS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/contract/TestClassIds.java"
# ChangeSelection.kt was split by responsibility; each anchor followed its function, unchanged.
SELECTION = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/Selection.kt"
CLASSPATH_SCOPE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ClasspathScope.kt"
LOOSE_FILES = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/LooseFiles.kt"
BUILD_FILE_REACH = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/BuildFileReach.kt"
POM_REACH = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/PomReach.kt"
CLASSPATH_VIEW = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/facts/ClasspathView.kt"
NOT_READ = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/NotRead.kt"
DECLARATIONS = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/Declarations.kt"
PATH_IGNORE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/PathIgnore.kt"
AFTER_TEST = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/AfterTest.kt"
LEFT_OUT_EVERYTHING = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/LeftOutEverything.kt"
SELECTION_WIRING = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/SelectionWiring.kt"
TAGGED_CONTENT = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/TaggedContentSource.kt"
WRITTEN_CONTENT = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/WrittenContentSource.kt"
CONTENT_INPUTS = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/ChangedContentInputs.kt"
CHANGED_CONTENT = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ChangedContentSource.kt"
IGNORED_DIRECTORY = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/IgnoredDirectorySource.kt"
CHANGE_SET_FILE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ChangeSetFile.kt"
RUNNING_TASKS = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/RunningTasks.kt"
BUILDS_AT_ONCE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/BuildsAtOnce.kt"
JDK_INSTALL = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/JdkInstall.kt"
NATIVE_TEST_IDS = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/NativeTestIds.kt"
ACTION_ORIGIN = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/ActionOrigin.kt"
SELECTING_STEP = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/SelectingStep.kt"
SELECTION_SETUP = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/SelectionSetup.kt"
PATH_GLOB = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/select/PathGlob.java"
LAST_LOOK = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/LastLook.kt"
MAP_COPY = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/MapCopy.kt"
LETTER_CASE = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/select/LetterCase.java"
READ_BY_PATH = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ReadByPath.kt"
INNER_ALIASES = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/InnerAliases.java"
COMPILED_SCOPE = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/CompiledScope.kt"
START_SCOPE = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/StartScope.kt"
CLASSPATH_FILES = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ClasspathFiles.kt"
TRANSFORM_CACHE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/TransformCache.kt"
DIGEST_MEMO = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/DigestMemo.kt"
WORKING_TREE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/WorkingTree.kt"
WORKING_TREE_GRADLE = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/WorkingTreeGradle.kt"
PATH_IGNORE_VALIDATION = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/PathIgnoreValidation.kt"
MAP_PROVENANCE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/MapProvenance.kt"
TRACKED_TEXT = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/TrackedText.kt"
DEVELOCITY_DETECTION = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/DevelocityDetection.kt"
FORCING_PATHS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ForcingPaths.kt"
UNTRACKED_UNREAD = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/UntrackedUnread.kt"
LOOSE_SOURCES = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/LooseSources.kt"
LOOSE_SOURCE_FACTS = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/facts/LooseSourceFacts.kt"
PROJECT_FACTS = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/facts/ProjectFacts.kt"
EARLY_FILES = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/facts/EarlyFiles.kt"
MODULE_IDENTITIES = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/facts/ModuleIdentities.kt"
CHANGED_NAMES = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ChangedNamesSource.kt"
PACKAGE_ROOTS = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/PackageRootsSource.kt"
CLASSPATH_FACTS = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/facts/ClasspathFacts.kt"
COVERAGE_DECODER = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/CoverageDecoder.kt"
LINE_ONLY = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/LineOnly.kt"
SETTINGS = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/Settings.kt"
RUN_PLAN = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/RunPlan.kt"
CAPTURE_SESSION = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/CaptureSession.java"
AGENT_LOOKUP = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/AgentLookup.java"
JUNIT4_EVENTS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/engines/JUnit4Events.java"
TESTNG_TESTS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/platform/TestNgTests.java"
TESTNG_EVENTS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/engines/TestNgEvents.java"
INSIDE = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/Inside.java"
TOUCH_RECORDER = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/TouchRecorder.java"
JAR_REACHES = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/JarReaches.java"
LISTINGS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/Listings.java"
RESOURCE_READS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/ResourceReads.java"
# Whether a class is the JDK's own, judged by the runtime image rather than by the loader alone.
JDK_CODE = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/JdkCode.java"
READ_HOOKS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/ReadHooks.java"
REVIEWED_LIBRARIES = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/ReviewedLibraries.java"
REVIEWED_CHILDREN = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/ReviewedChildren.java"
REVIEWED_READERS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/ReviewedReaders.java"
SQLITE_FILES = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/SqliteFiles.java"
GUARD_HOOKS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/GuardHooks.java"
JAR_IDENTITY = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/JarIdentity.java"
LIBRARY_DIGEST = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/LibraryDigest.java"
ATTACHED_LOADER = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/host/AttachedLoader.java"
CAPTURE_CLAIM = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/CaptureClaim.java"
PROBE_REPORTER = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/capture/ProbeReporter.java"
PLATFORM_EVENTS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/engines/PlatformEvents.java"
PARALLEL_READ_BACK = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/engines/ParallelReadBack.java"
MAVEN_HOST = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/host/MavenHost.java"
MAVEN_DECLINES = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/Declines.kt"
MAVEN_LISTENER = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/ChainedListener.kt"
MAVEN_DOCTOR = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/DoctorMojo.kt"
MAVEN_RECORDING = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/Recording.kt"
MAVEN_COMPILED_SCOPE = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/CompiledScope.kt"
MAVEN_JACOCO_ADOPTION = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/JacocoAdoption.kt"
MAVEN_AGENT_SCOPE = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/AgentScope.kt"
MAVEN_HOST_COVERAGE = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/HostCoverage.kt"
PRINTED_IDENTITY = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/PrintedIdentity.kt"
MAVEN_AGENT_JAR = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/AgentJarLocation.kt"
MAVEN_RUN_DECLINES = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/RunDeclines.kt"
MAVEN_UNION_TRUST = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/UnionTrust.kt"
MAVEN_SELECTION = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/Selection.kt"
MAVEN_SETTINGS = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/Settings.kt"
MAVEN_MODULE_SETTINGS = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/ModuleSettings.kt"
MAVEN_LIFECYCLE = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/YoriwakeLifecycle.kt"
MAVEN_PACKAGED = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/PackagedGoals.kt"
MAVEN_REPLAY_MOJO = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/ReplayMojo.kt"
MAVEN_EARLIER = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/EarlierExecutions.kt"
MAVEN_EXPLAIN = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/ExplainMojo.kt"
MAVEN_CLASSPATH_VIEWS = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/ClasspathViews.kt"
MAVEN_POM_ORIGINS = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/PomOrigins.kt"
MAVEN_EXPRESSIONS = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/Expressions.kt"
MAVEN_FORK_SYSTEM_PROPERTIES = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/ForkSystemProperties.kt"
MAVEN_BUILD_CACHE = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/BuildCache.kt"
MAVEN_DEVELOCITY = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/DevelocityDetection.kt"
MAVEN_AUDIT = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/AuditMojo.kt"
MAVEN_LICENCE_WALK = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/LicenceWalk.kt"
OUTCOME_JOURNAL = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/platform/OutcomeJournal.java"
FORK_FAILURES = "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/ForkFailures.kt"
OUTCOMES = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/Outcomes.kt"
LAST_RUN = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/LastRun.kt"
SHARED_JVM_ADVICE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/SharedJvmAdvice.kt"
RAN_TESTS = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/platform/RanTests.java"
SELECTION_RECORD_FILE = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/select/SelectionRecordFile.java"
LISTENER_SWITCH = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/platform/ListenerSwitch.java"
START_OPTIONS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/StartOptions.kt"
STRICT_START = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/StrictStart.kt"
JAVA_AGENTS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/JavaAgents.kt"
SELECTION_RECORD = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/SelectionRecord.kt"
CAPTURE_DECISION = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/CaptureDecision.kt"
EXPLAIN_TASK = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/tasks/ExplainTask.kt"
STRICT_CAPTURE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/StrictCapture.kt"
ENVIRONMENT_FINGERPRINT = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/EnvironmentFingerprint.kt"
JVM_ARG_FILES = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/JvmArgFiles.kt"
CLASS_FILE_CEILING = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ClassFileCeiling.kt"
JACOCO_SWAP = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/JacocoSwap.kt"
COORDINATE_DIFF = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/CoordinateDiff.kt"
DEPENDENCY_RULE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/DependencyRule.kt"
VALUE_PARTS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/SecretParts.kt"
MACHINE_DEFAULTS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/MachineDefaults.kt"
NAMED_TEXT = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/NamedText.kt"
REAL_PLACE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/RealPlace.kt"
VALUE_DIGESTS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/ValueDigests.kt"
JVM_RECORDS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/JvmRecords.kt"
EXTENDED_STAMP = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/ExtendedStamp.kt"
TEST_INPUTS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/TestInputs.kt"
MODULE_PATH = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ModulePath.kt"
CLASSPATH_RECORD = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ClasspathRecord.kt"
SCHEDULE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/Schedule.kt"
ISOLATED_PICK = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/capture/IsolatedPick.kt"
ISOLATED_COMPANION = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/IsolatedCompanion.kt"
LISTED_DIRECTORIES = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/ListedDirectories.kt"
UNFOUND_CLASSES = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/UnfoundClasses.kt"
# The audit's computation, split from its types (Audit.kt) and its rendering. The anchors moved
# with it, four columns left: the functions were members of `object Audit` and are now top level.
AUDIT_COMPUTE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/AuditCompute.kt"
AUDIT = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/Audit.kt"
DOCTOR = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/Doctor.kt"
TRIAL_REPORT = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/TrialReport.kt"
TRIAL_WIRING = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/TrialWiring.kt"
TRIAL_PRECONDITIONS = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/facts/TrialPreconditions.kt"
DOCTOR_BUILD_SERVICE = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/facts/DoctorBuildService.kt"
GUESSABLE_DIGESTS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/GuessableDigests.kt"
OBSERVATION = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/Observation.kt"
DOCTOR_RENDER = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/DoctorRender.kt"
DOCTOR_TASK = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/tasks/DoctorTask.kt"
COMMIT_STAMPS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/CommitStamps.kt"
DOCTOR_GAPS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/DoctorGaps.kt"
DOCTOR_REPLAY = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/DoctorReplay.kt"
# The payback engine moved out of Audit.kt; its mutation anchors moved with it, which is the
# check that the move changed no behaviour -- an anchor left behind refuses before any suite runs.
PAYBACK = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/Payback.kt"
AUDIT_RENDER = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/AuditRender.kt"
SCOPE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/bytecode/InstrumentationScope.kt"
CAFFEINE_PROJECT = "bench/projects/caffeine.toml"
QUALIFY_SRC = "bench/qualify.py"
CONFIG_COST = "bench/config_cost.py"
TASK_ARTIFACTS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/bytecode/TaskArtifacts.kt"
DIGEST_VISITOR = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/bytecode/DigestVisitor.kt"
RECORDABILITY = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/bytecode/Recordability.kt"
STAMPED_CONSTANTS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/StampedConstants.kt"
RUNTIME_NORMALIZATION = "plugin/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/RuntimeNormalization.kt"
ABSENCE_EVIDENCE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/AbsenceEvidence.kt"
PY_ISOLATION = "bench/isolation.py"
TARGET_ORDERING = "bench/target_ordering.py"
MUTATIONS_SRC = "bench/mutations.py"
POOL_MUTATIONS = "bench/pool_mutations.py"
FORCING_MUTATIONS = "bench/forcing_mutations.py"
FAMILY_ORDER = "bench/family_order.py"
REPLAY_ORDER = "bench/replay_order.py"
SWEEP_DATA = "bench/sweep_data.py"
OWN_PROCESSES = "bench/own_processes.py"
PREFLIGHT = "bench/sweep_preflight.py"
README_CHARTS = "bench/readme_charts.py"
INIT_SCRIPT = "scripts/yoriwake.init.gradle.kts"
# The plugin's own build file. A dependency VERSION is part of the selector's behaviour here: ASM
# decides which class files can be read at all, and one corpus guest compiles to a version an older
# ASM refuses.
PLUGIN_BUILD = "plugin/build.gradle.kts"
MAVEN_BUILD = "maven/build.gradle.kts"
MCP_BUILD = "mcp/build.gradle.kts"
MCP_JAR = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/McpJar.kt"
REPLACE_WHOLE = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/ReplaceWhole.kt"
AGENT_JAR = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/wiring/AgentJar.kt"
QUERY_ANSWER = "agent/src/main/java/io/github/zeuspizza/yoriwake/agent/select/QueryAnswer.java"
QUERY_REPORT = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/report/QueryReport.kt"
QUERY_INPUTS = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/change/QueryInputs.kt"
QUERY_SCAN = "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/bytecode/QueryScan.kt"
MCP_BUILD_QUERY = "mcp/src/main/java/io/github/zeuspizza/yoriwake/mcp/BuildQuery.java"
MCP_SELECT_TESTS = "mcp/src/main/java/io/github/zeuspizza/yoriwake/mcp/SelectTestsTool.java"
REPLAY_MAVEN_BUILD = "mcp/src/main/java/io/github/zeuspizza/yoriwake/mcp/replay/MavenBuild.java"
REPLAY_CLASSIFY = "mcp/src/main/java/io/github/zeuspizza/yoriwake/mcp/replay/Classify.java"
REPLAY_STEP = "mcp/src/main/java/io/github/zeuspizza/yoriwake/mcp/replay/Step.java"
REPLAY_RUNNER = "mcp/src/main/java/io/github/zeuspizza/yoriwake/mcp/replay/Runner.java"
REPLAY_SUBMODULE_KEYS = "mcp/src/main/java/io/github/zeuspizza/yoriwake/mcp/replay/SubmoduleKeys.java"
REPLAY_REPORT = "mcp/src/main/java/io/github/zeuspizza/yoriwake/mcp/replay/Report.java"
DOCTOR_WIZARD = "mcp/src/main/java/io/github/zeuspizza/yoriwake/mcp/doctor/Wizard.java"
# The user docs whose names, flags, tokens and printed lines the reference suite checks against the
# code.
REFERENCE_DOC = "docs/reference.md"
CONTRACT_DOC = "docs/contract.md"
# The property, extension and task tables moved out of the reference into the commands page.
COMMANDS_DOC = "docs/commands.md"
# The two halves of the audit's split between resolving a classpath and scanning it.
CLASSPATH_REFUSAL = (
    "            InlineScan.Kind.CLASSPATH_UNRESOLVED,\n"
    "        )\n"
    "    },\n"
    ")")
AUDIT_CLASSPATH_BLOCKER = (
    "InlineScan.Kind.CLASSPATH_UNRESOLVED -> Blocker(\n"
    '                    Audit.BlockerKind.CLASSPATH_UNRESOLVED_HERE,')


def _python_checks(script):
    """A Python suite's failing checks, or its crash reported as one.

    A mutation that makes the module unimportable exits non-zero with an empty check list, which
    would read as "nothing caught it" -- the same confusion the Gradle runners guard against, in the
    other direction.
    """
    # `-B`, AND IT IS LOAD-BEARING RATHER THAN TIDY. CPython invalidates a cached `.pyc` on
    # (mtime, size), and two guards that replace the same fragment leave the source at the SAME
    # SIZE -- so when their writes land inside one mtime second, the second guard's subprocess
    # imports bytecode compiled from the FIRST guard's mutation. The guard then fires on a mutation
    # it did not make and reports a failure under a name that is not its own.
    #
    # Measured: the Kotlin-constant guard run alone reports its own failure three times
    # out of three, and run straight after the Java-constant guard reports the JAVA failure three
    # times out of three. Clearing `__pycache__` between them fixes it, which is what named the
    # cause. It reads as flakiness because whether the two writes share a second depends on the
    # machine, and a guard suite that is occasionally right about the wrong line is worse than one
    # that is reliably wrong.
    # AND THE CACHE THAT IS ALREADY THERE IS PURGED, because `-B` only stops this run WRITING
    # bytecode -- CPython still READS a `__pycache__` left by anything else under the same
    # (mtime, size) rule, which is the unreliable comparison this whole guard exists to defeat.
    # Stopping the writer alone would have left the defect reachable from any earlier plain run.
    script = source(script)
    for stale in glob.glob(os.path.join(os.path.dirname(script) or ".", "__pycache__")):
        shutil.rmtree(stale, ignore_errors=True)
    done = subprocess.run([sys.executable, "-B", script], capture_output=True, text=True,
                          env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"})
    failures = [l.strip() for l in done.stdout.splitlines() if l.startswith("  FAIL")]
    if failures:
        return failures
    if done.returncode != 0:
        lines = (done.stderr or done.stdout).strip().splitlines()
        # A suite that asked a dirty tree for its commit names the files that dirtied it, and they
        # are the only evidence of what wrote into a worker tree mid-run: kept whole, on one line,
        # because a guard's result keeps only its first entry and a report takes one line each.
        refusal = next((i for i, line in enumerate(lines) if line.startswith("REFUSING:")), None)
        if refusal is not None:
            paths = [line.strip() for line in
                     itertools.takewhile(lambda line: line.startswith("  "), lines[refusal + 1:])]
            return [f"NOT THE GUARD -- {script} did not run: {lines[refusal]} {'; '.join(paths)}"]
        return [f"NOT THE GUARD -- {script} did not run: {lines[-1][:70] if lines else '?'}"]
    return []


def python_suite():
    """The sweep harness's own checks, which report failures rather than exiting non-zero."""
    return _python_checks("bench/test_run.py")


def process_suite():
    """How the harness runs a build: what it files as killed, and what it leaves behind."""
    return _python_checks("bench/test_process.py")


def preflight_suite():
    """The sweep pre-flight's checks, and which Gradle processes the harness may call its own."""
    return _python_checks("bench/test_sweep_preflight.py")


def mutations_suite():
    """The mutation grammar's own checks. A generator that emits source the guest cannot compile
    costs a project every row in its file, and `assert_recall.py` exits 1 on one such row."""
    return _python_checks("bench/test_mutations.py")


def revert_suite():
    """The revert set's checks: eligibility, the reverse patches and their variants, the strata
    and the draw, over fixture repositories and javac."""
    return _python_checks("bench/test_revert.py")


def order_suite():
    """`pool/v1`'s draw order and per-family stops, and the learned order's replay, over fixture
    rows, results files and `git init`s in temporary directories."""
    return [line for script in ("bench/test_family_order.py", "bench/test_replay_order.py")
            for line in _python_checks(script)]


def maven_harness_suite():
    """The harness's Maven build seam, over Maven-shaped logs, reports and POMs in temporary
    directories: what an arm runs, what its log and reports say, and the staged POM."""
    return _python_checks("bench/test_maven_build.py")


def controls_suite():
    """The sweep rules that run without a build: the planted-miss controls' verdict and the
    plant, and the cost projection and report."""
    return [line for script in ("bench/test_controls.py", "bench/test_cost.py")
            for line in _python_checks(script)]


def sharding_suite():
    """The CI sweep without a build: the merge's refusals and truncation, the slicing, the tier a
    change asks for, the dependency pack its jobs share, and a project's first build."""
    return [line for script in ("bench/test_merge.py", "bench/test_shard.py", "bench/test_tier.py",
                                "bench/test_deps_pack.py", "bench/test_first_build.py")
            for line in _python_checks(script)]


def scan_suite():
    """The private-reference scan's checks: what a push or pull request publishes, by path and text."""
    return _python_checks("bench/test_scan_private.py")


def same_build_suite():
    """The check that a build with yoriwake does what it does without it, over observed builds given
    as data: what counts as a difference, and what its list may allow."""
    return _python_checks("scripts/test_same_build.py")


def ci_suite():
    """The CI scripts' checks: the workflows' shapes and the rules their steps run."""
    return _python_checks(".github/test_ci.py")


def sweep_suite():
    """The corpus summary's classification gate, which runs without a corpus."""
    return _python_checks("bench/test_sweep_corpus.py")


def replay_suite():
    """The offline decision replay's checks, which run the agent jar through Replay.java.

    The jar is built HERE, from the tree the suite runs in: a jar left by some earlier build would
    answer for source that is not the source under test, in a worker copy most of all.
    """
    built = gradle(["-q", ":agent:shadowJar"])
    if built.returncode != 0:
        tail = (built.stderr or built.stdout).strip().splitlines()
        return [f"NOT THE GUARD -- the agent jar did not build: {tail[-1][:70] if tail else '?'}"]
    return _python_checks("bench/test_replay_decisions.py")


def corpus_suite():
    """The per-project verdict, which decides what the published figure is allowed to contain.

    It owns the staleness rule that says whether a results file still describes the selector in
    the tree -- the single check standing between a published number and rows measured by a
    different selector.
    """
    return _python_checks("bench/test_corpus_state.py")


def agent_suite():
    """The agent's own tests: the decision record, the selector, the capture lifecycle.

    Its own suite rather than folded into `unit`, because the agent is a separate module whose tests
    do not need the plugin compiled -- and because nothing in this harness pointed at it at all until
    a two-writer defect shipped to a real run.
    """
    done = gradle([":agent:test", "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    named = [l.strip() for l in lines if "Test > " in l and "FAILED" in l]
    if not named:
        compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
        return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
            if compile_errors else ["the agent suite failed without naming a test"]
    return named


def jdk_identity_suite():
    """The agent's tests that need a JVM the ordinary agent tests cannot be: a patched and upgraded
    java.base, and a boot class path with java.lang opened.

    Its own suite because each task forks a JVM with its own arguments, which is what the judgment
    under test reads; the agent `test` task cannot run them.
    """
    done = gradle([":agent:jdkIdentityTest", ":agent:jdkNestTest", "--rerun", "--continue"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    named = [l.strip() for l in lines if "Test > " in l and "FAILED" in l]
    if not named:
        compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
        return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
            if compile_errors else ["the jdk identity suite failed without naming a test"]
    return named


def sbom_suite():
    """The release SBOM's check against the jars it describes. Gradle exits non-zero when it fires."""
    done = gradle([":plugin:checkSbom", "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    failed = next((i for i, l in enumerate(lines) if "Execution failed for task ':plugin:checkSbom'" in l), None)
    if failed is not None:
        # The check's own message is the first "> " line after Gradle's "Execution failed" line: a
        # line before it can be a task or a "> Configure project" header over a compile warning.
        return [next((l.strip() for l in lines[failed + 1:] if l.startswith("> ")), "checkSbom failed")]
    compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
    return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
        if compile_errors else ["the SBOM suite failed somewhere other than checkSbom"]


def mcp_suite():
    """The entry jar's check that it runs on its own. Gradle exits non-zero when it fires."""
    done = gradle([":mcp:verifyNoRuntimeDependencies", "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    failed = next((i for i, l in enumerate(lines)
                   if "Execution failed for task ':mcp:verifyNoRuntimeDependencies'" in l), None)
    if failed is not None:
        return [next((l.strip() for l in lines[failed + 1:] if l.startswith("> ")), "verifyNoRuntimeDependencies failed")]
    return ["the entry jar suite failed somewhere other than verifyNoRuntimeDependencies"]


def mcp_unit_suite():
    """The entry jar's own tests: the MCP server against a fake build. Gradle exits non-zero when one fails."""
    done = gradle([":mcp:test", "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    named = [l.strip() for l in lines if "Test > " in l and "FAILED" in l]
    if not named:
        errors = [l.strip() for l in lines if ": error:" in l]
        return [f"NOT THE GUARD -- the mutation did not compile: {errors[0]}"] \
            if errors else ["the entry jar's tests failed without naming a test"]
    return named


def portal_suite():
    """The release's Portal upload, against a stand-in Portal: it must send the features the jar
    declares. `check_portal_upload.py` exits non-zero when it fires."""
    built = gradle([":plugin:publishAllPublicationsToBuildLocalRepository", "-PreleaseVersion=0.0.0-guard"])
    if built.returncode != 0:
        return ["the portal suite failed building the release repository"]
    done = subprocess.run([sys.executable, os.path.join("scripts", "check_portal_upload.py"), "0.0.0-guard"],
                          capture_output=True, text=True, cwd=yoriwake_checkout.root())
    if done.returncode == 0:
        return []
    return [next((l.strip() for l in done.stdout.splitlines() if l.startswith("FAIL")), "the portal check failed")]


def qualify_suite():
    """The qualification harness's checks, including the one that keeps a verdict in one place."""
    return _python_checks("bench/test_qualify.py")


def config_cost_suite():
    """The configure-cost instrument's own checks.

    Added after a review found that the instrument this project re-takes a published table with had
    no mutation aimed at it at all: reverting its attribution fix left every suite green.
    """
    return _python_checks("bench/test_config_cost.py")


def unit_suite():
    """The plugin's fast unit tests.

    Cheaper than the TestKit guards, and where the safety invariants that need no real build are
    pinned: what an unknown change set resolves, and what the audit reports about a git outage.
    """
    done = gradle(
        [":plugin:test",
         "--tests", "*ChangeSelectionTest*", "--tests", "*AuditTest*", "--tests", "*BuildMemoTest*",
         "--tests", "*InstrumentationScopeTest*", "--tests", "*PathTreeTest*", "--tests", "*ModulesHoldingTest*", "--tests", "*EarlyFilesTest*", "--tests", "*EffectiveScopeTest*",
         "--tests", "*StartScopeTest*", "--tests", "*AbsenceEvidenceTest*", "--tests", "*.CompiledScopeTest*", "--tests", "*JacocoScopingTest*", "--tests", "*ConfigurationSourcesTest*",
         # The query's answer file, its inputs and its scans: an answer narrower than the run.
         "--tests", "*QueryReportTest*",
         # A class missing from this filter proves nothing: its guards report "nothing caught it",
         # and are right. Widening it raises the cost of every guard on this suite, not only the
         # new ones, so the registry cost below is re-measured rather than adjusted.
         # The digest primitive and the walk that feeds it.
         "--tests", "*RecordabilityTest*", "--tests", "*TaskArtifactsTest*",
         # Which changed class sources no test of a task can load.
         "--tests", "*ClasspathScopeTest*", "--tests", "*LooseFilesTest*", "--tests", "*BuildFileReachTest*",
         # The regex that decides whether a changed path yields a class name at all -- the first
         # decision in the whole pipeline.
         "--tests", "*ChangeDetectionTest*",
         # What names a changed source by the classes compiled from it, which every rule after the
         # change set judges.
         "--tests", "*CompiledNamesTest*",
         # The reader that decides whether a class inlined a changed source, the mechanism the
         # misses seen in real projects are shaped like.
         "--tests", "*InlinedSourcesTest*",
         # The working-tree listing, which decides what enters a change set beyond `git diff`: a
         # Kotlin session marker in it once forced every row of a project.
         "--tests", "*WorkingTreeTest*",
         # The JVM argument files a test JVM is started with, and the fingerprint they feed.
         "--tests", "*JvmArgFilesTest*", "--tests", "*EnvironmentFingerprintTest*", "--tests", "*MachineDefaultsTest*",
         "--tests", "*JavaAgentsTest*",
         # What the decode adds to it of the variables the tests read.
         "--tests", "*PropertyReadsDecodeTest*",
         # How a value is kept and compared when its name is secret, and that no file holds a guessable digest of one.
         "--tests", "*ValueDigestsTest*", "--tests", "*SecretsInAMapTest*",
         # Map provenance: the digest a trusted-map list is compared with, and the list of files it
         # covers.
         "--tests", "*MapProvenanceTest*", "--tests", "*MapFilesReadTest*",
         # The Develocity decline: what reads a task's Develocity switches.
         "--tests", "*DevelocityDetectionTest*",
         # The trial's verdict: which evidence makes a task recorded, and when the trial fails.
         "--tests", "*TrialReportTest*",
         # The complement run: the selection record a complement run leaves tests out by, its
         # merge, its stamp and its removal.
         "--tests", "*SelectionRecordTest*", "--tests", "*TestInputsTest*", "--tests", "*ExtendedStampTest*",
         # The build's dependsOn entries, read into the globs a changed path is matched against.
         "--tests", "*change.DeclarationsTest*",
         # The full-run marker: how commit messages are read for it.
         "--tests", "*CommitScanTest*",
         # What a forced run says about its untracked paths: one git call however many there are.
         "--tests", "*ForcingPathsTest*",
         # Which moved classpath files reach the selector, and which force the run.
         "--tests", "*ClasspathFilesTest*", "--tests", "*ReadByPathTest*", "--tests", "*LetterCaseOfReadsTest*",
         "--tests", "*InnerDirectoriesTest*",
         # pathIgnore's grammar, checked against Gradle's own, and what it may never leave out.
         "--tests", "*PathIgnoreTest*",
         # What the test task's key holds of a changed path's content.
         "--tests", "*ChangedContentTest*",
         # What stampedConstants and Gradle's runtime classpath normalization leave out, and what
         # the last look compares again before the test JVM starts.
         "--tests", "*StampedConstantsTest*", "--tests", "*RuntimeNormalizationTest*", "--tests", "*LastLookTest*", "--tests", "*ActionOriginTest*", "--tests", "*ModulePath*Test*",
         # What the doctor takes as evidence of a gap.
         "--tests", "*DoctorGapsTest*",
         # Which test classes a budgeted recording runs alone, and how many the budget allows.
         "--tests", "*IsolatedPickTest*",
         # The JaCoCo a class is judged by: the map's and this run's, how the map keeps the older
         # one, and when the bundled agent replaces Gradle's default.
         "--tests", "*ClassFileCeilingTest*", "--tests", "*JacocoVersionRecordTest*",
         "--tests", "*JacocoSwapTest*",
         # Which classes count as the Develocity plugin's own test task actions on a build edit.
         "--tests", "*DevelocityActionTest*",
         # What the test-settings record leaves out as yoriwake's own.
         "--tests", "*TestInputsViewTest*",
         # The entry jar's extraction: written only when its bytes change, replaced whole.
         "--tests", "*AgentJarTest*", "--tests", "*McpJarTest*",
         # What the doctor offers as a fix, and what it reads from the audit's computation.
         "--tests", "*DoctorTest*",
         # Which system properties and generated files it takes for holding the commit id.
         "--tests", "*DoctorCommitStampsTest*",
         # Which untracked files it says force a run, and what an observing run's line says.
         "--tests", "*DoctorForcingTest*", "--tests", "*ObservationTest*",
         # What the doctor recommends from a replay's table, and what it refuses to.
         "--tests", "*DoctorReplayTest*",
         # Which untracked files testWrittenPathsUnread leaves out, and what the settings catalog holds
         # each host's readers, defaults and task key to.
         "--tests", "*UntrackedUnreadTest*", "--tests", "*SettingsCatalogTest*",
         # What a run's failures are said to have to do with the change, and when the list may miss one.
         "--tests", "*LastRunTest*",
         # When a run speaks of a class that failed in a JVM of its own.
         "--tests", "*SharedJvmAdviceTest*",
         # Which source files looseSourcesUnread leaves out, by which facts of the build.
         "--tests", "*LooseSourcesTest*", "--tests", "*LooseSourceFactsTest*",
         # Whose change set a test JVM reads when two builds run one task, and when a file goes.
         "--tests", "*ChangeSetFileNameTest*", "--tests", "*BuildsAtOnceTest*", "--tests", "*LastRunBeforeReturnTest*", "--tests", "*RunningTasksTest*",
         # One decision record out of every test JVM's, and what is told to the build of a run that ran none.
         "--tests", "*DecisionPartsTest*", "--tests", "*LeftOutEverythingTest*", "--tests", "*DeleteLeftExecutionFileTest*",
         # Where a changed path stands once its links are followed.
         "--tests", "*RealPlaceTest*",
         "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    named = [l.strip() for l in lines if "Test > " in l and "FAILED" in l]
    if not named:
        compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
        return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
            if compile_errors else ["the unit suite failed without naming a test"]
    return named


# The functional suite runs on every supported Gradle, one task per version; the harness runs only
# the floor's. No guard here needs the 9.x leg -- each fires on the first version it runs on -- and
# the second leg would double the harness's most expensive suite. `-x` because the 9.x task
# finalizes `functionalTest`, and a `--tests` filter does not reach a finalizer.
FUNCTIONAL_FLOOR_ONLY = [":plugin:functionalTest", "-x", ":plugin:functionalTestGradle9"]
FUNCTIONAL_FILTER = "*FunctionalTest"
FUNCTIONAL_SOURCES = os.path.join("plugin", "src", "functionalTest")
MAVEN_SOURCES = os.path.join("maven", "src", "functionalTest")
_FUNCTIONAL_CLASSES = {}


def functional_class(expect, checkout, sources=FUNCTIONAL_SOURCES):
    """The one functional class under `sources` whose test names contain `expect`, else None.

    None runs the whole suite, so a renamed or moved test costs time, never a proof.
    """
    key = (expect, checkout, sources)
    if key not in _FUNCTIONAL_CLASSES:
        found = set()
        if expect:
            pattern = os.path.join(checkout, sources, "**", FUNCTIONAL_FILTER + ".kt")
            for path in glob.glob(pattern, recursive=True):
                with open(path, encoding=ENCODING) as f:
                    if any(expect in name for name in re.findall(r"fun `([^`]+)`", f.read())):
                        found.add(os.path.basename(path)[:-len(".kt")])
        _FUNCTIONAL_CLASSES[key] = found.pop() if len(found) == 1 else None
    return _FUNCTIONAL_CLASSES[key]


def test_filter(test_class, expect):
    """The `--tests` filter of a class suite's run: the tests of `test_class` whose names hold
    `expect` (a class resolves only from an `expect`), and every functional class without one.

    A guard's verdict reads only whether the test its `expect` names failed, so the class's other
    tests cost minutes and decide nothing, and each test a class gained made every one of its
    guards slower. A filter that matches no test fails the run with Gradle's "No tests found", so
    the guard is refused, never proved.
    """
    return f"*.{test_class}.*{expect}*" if test_class else FUNCTIONAL_FILTER


def _suite_run(suite, test_class, expect=None):
    return suite(test_class, expect) if test_class else suite()


def _class_of(suite, expect):
    """The class a guard's suite runs alone, or None for the whole suite."""
    if suite is functional_suite:
        return functional_class(expect, yoriwake_checkout.root())
    if suite is maven_suite:
        return functional_class(expect, yoriwake_checkout.root(), MAVEN_SOURCES)
    return None


def functional_suite(test_class=None, expect=None):
    """The TestKit builds that drive a real Gradle build end to end, one class per feature.

    With `test_class`, that class alone, and with `expect` only its tests that name it
    (`test_filter`): a guard fires only when the test it names fails, so the other tests cost
    minutes and decide nothing. `--rerun` forces the tests and lets Gradle's own up-to-date checks
    rebuild what a mutation or its restore touched; `--rerun-tasks` recompiled and re-published the
    plugin on every run.
    """
    done = gradle(FUNCTIONAL_FLOOR_ONLY + ["--tests", test_filter(test_class, expect), "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    named = [l.strip() for l in lines if "Test > " in l and "FAILED" in l]
    if not named:
        compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
        return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
            if compile_errors else ["the functional suite failed without naming a test"]
    return named


def maven_suite(test_class=None, expect=None):
    """Real Maven builds over the Maven plugin's fixtures: the declines, the capture and its forks.

    With `test_class` and `expect`, the tests they name alone, as `functional_suite`: each Maven
    build is minutes on a runner, and every class at every guard ran a shard past its time limit. Without one, every
    functional class by the filter: a hand-kept list of classes missed the ones added after it.
    """
    done = gradle([":maven:functionalTest", "--tests", test_filter(test_class, expect), "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    named = [l.strip() for l in lines if "Test > " in l and "FAILED" in l]
    if not named:
        compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
        return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
            if compile_errors else ["the Maven suite failed without naming a test"]
    return named


def decoder_suite():
    """The decoder's own tests, where a map that parses and means something else is caught, and those
    of what it keeps of a JVM's listings and of the two rules that read them."""
    done = gradle([":plugin:test", "--tests", "*CoverageDecoderTest*", "--tests", "*SeveralPlansTest*", "--tests", "*ListingTouchDecodeTest*",
                   "--tests", "*UnfoundClassesTest*", "--tests", "*ListedDirectoriesTest*", "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    named = [l.strip() for l in lines if "Test > " in l and "FAILED" in l]
    if not named:
        compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
        return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
            if compile_errors else ["the decoder suite failed without naming a test"]
    return named


def maven_unit_suite():
    """The Maven plugin's unit tests of the classpath digest a Maven build stamps its record with,
    of the entry jar it nests, of the test results a replayed build reports, of what the trial
    refuses before any build, of where the agent jar is extracted, of the framework an execution is
    reported on, of the build's own JaCoCo file, of the packages its classes add to the scope, of the
    goals that scope reaches, of the warnings a goal prints before its tests, of what a POM's
    values were made from, and of what a goal's failure says of its forks."""
    done = gradle([":maven:test", "--tests", "*MavenStampTest*", "--tests", "*McpJarBundleTest*", "--tests", "*ReplayTrialTest*", "--tests", "*TrialChecksTest*", "--tests", "*AgentJarLocationTest*",
                   "--tests", "*RunDeclinesTest*", "--tests", "*HostCoverageTest*", "--tests", "*CompiledScopeTest*",
                   "--tests", "*AgentScopeTest*", "--tests", "*PackagedGoalsTest*", "--tests", "*LicenceWalkTest*", "--tests", "*BuildControlTest*",
                   "--tests", "*ExpressionsTest*", "--tests", "*ForkFailuresTest*", "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    named = [l.strip() for l in lines if "Test > " in l and "FAILED" in l]
    if not named:
        compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
        return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
            if compile_errors else ["the Maven unit suite failed without naming a test"]
    return named


def dependency_suite():
    """The dependency-bump classifier and rule: which build-file lines are a version bump, and which
    readers of a bumped value refuse."""
    done = gradle([":plugin:test", "--tests", "*CoordinateDiffTest*", "--tests", "*DependencyRuleTest*",
                   "--tests", "*capture.TestInputsTest*", "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    named = [l.strip() for l in lines if "Test > " in l and "FAILED" in l]
    if not named:
        compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
        return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
            if compile_errors else ["the dependency suite failed without naming a test"]
    return named


def line_only_suite():
    """The line digest, what a capture records for line-only changes, and which paths the rule
    takes out of the change set."""
    done = gradle([":plugin:test", "--tests", "*LineDigestTest*", "--tests", "*LineOnlyRecordTest*",
                   "--tests", "*LineOnlyClassifyTest*", "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    named = [l.strip() for l in lines if "Test > " in l and "FAILED" in l]
    if not named:
        compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
        return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
            if compile_errors else ["the line-only suite failed without naming a test"]
    return named


def reference_suite():
    """The checks that the reference and the contract name what the code has: flags, the extension,
    published tokens, quoted names, files, tasks and printed lines."""
    done = gradle([":plugin:test", "--tests", "*ReferenceTest*", "--tests", "*PublishedTokensTest*",
                   "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    named = [l.strip() for l in lines if "Test > " in l and "FAILED" in l]
    if not named:
        compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
        return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
            if compile_errors else ["the reference suite failed without naming a test"]
    return named


def guard_suite():
    """The configuration-work guards. Gradle exits non-zero when one fires."""
    done = gradle(FUNCTIONAL_FLOOR_ONLY + ["--tests", "*ConfigurationWorkGuardTest*", "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    # The test name, not the stack: a compile error also exits non-zero, and reporting that as
    # "the guard fired" would be exactly the vacuous pass this script exists to catch.
    named = [l.strip() for l in lines if "ConfigurationWorkGuardTest >" in l and "FAILED" in l]
    if not named:
        compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
        return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
            if compile_errors else ["the guard suite failed without naming a test"]
    return named


BREAK_FILE = ("plugin/src/functionalTest/kotlin/io/github/zeuspizza/yoriwake/gradle/breaking/"
              "verdict/Verdict.kt")
BREAK_FLOOR_ONLY = [":plugin:breakAttempts", "-x", ":plugin:breakAttemptsGradle9"]


def break_suite():
    """The break suite's self-test: one attempt of each outcome its helper tells apart.

    The attempts live in their own task, which `functionalTest` excludes, so no other suite runs
    them. Floor Gradle only, as for the functional suite, and `--rerun` for the same reason.
    """
    done = gradle(BREAK_FLOOR_ONLY + ["--tests", "*AttemptSelfTest*", "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    named = [l.strip() for l in lines if "Test > " in l and "FAILED" in l]
    if not named:
        compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
        return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
            if compile_errors else ["the break suite failed without naming a test"]
    return named


MAVEN_BREAK_FILE = ("maven/src/functionalTest/kotlin/io/github/zeuspizza/yoriwake/maven/breaking/"
                    "MavenBreakAttempt.kt")


def maven_break_suite():
    """The Maven break helper's self-test: one attempt of each outcome, over real Maven builds.

    A suite of its own beside `break`, so a Gradle helper guard never pays for Maven builds and a
    Maven one never pays for the Gradle self-test. No other suite runs these attempts either.
    """
    done = gradle([":maven:breakAttempts", "--tests", "*MavenAttemptSelfTest*", "--rerun"])
    if done.returncode == 0:
        return []
    lines = (done.stdout + done.stderr).splitlines()
    named = [l.strip() for l in lines if "Test > " in l and "FAILED" in l]
    if not named:
        compile_errors = [l.strip() for l in lines if l.startswith("e: ")]
        return [f"NOT THE GUARD -- the mutation did not compile: {compile_errors[0]}"] \
            if compile_errors else ["the Maven break suite failed without naming a test"]
    return named


# (name, function, seconds) -- ordered cheapest first, so a red baseline surfaces before the
# expensive suites are started.
#
# `seconds` is ONE run of that suite with a mutation applied, on the maintainers' machine (an M1 Max)
# with a warm daemon: what orders the work and splits the modes, not a promise. Mutated rather than
# idle, because a plugin mutation forces a Kotlin recompile and an idle timing does not carry it.
# When the costs were last reconciled with a whole run, baselines plus each suite's cost times its
# guard count came within a few seconds of the measured total.
#
# How many guards each suite proves is READ OFF THE MUTATION TABLE, not written beside it -- a
# hand-kept count goes wrong as soon as a guard is added:
#
#   python3 -c "import sys, collections; sys.path[:0] = ['scripts']; import prove_guards as g; \
#   print(collections.Counter(g.SUITE_NAMES[m[4]] for m in g.MUTATIONS))"
#
# Widening a suite's `--tests` filter costs every guard already on that suite, not only the new
# ones, so a widened suite is re-measured rather than adjusted. And the cheap-looking suites are not
# always cheap: `python_suite` runs `test_run.py`, which costs more per guard than the unit suite.
SUITES = [
    ("sweep", sweep_suite, 0.03),
    # Pure Python over dicts and one temporary directory.
    ("sharding", sharding_suite, 0.5),
    # Pure Python; a few `git init`s in temporary directories.
    ("scan", scan_suite, 1),
    # Pure Python; a dozen `git init`s in temporary directories.
    ("same build", same_build_suite, 1),
    # Pure Python over the workflow files and a dozen `git init`s; 3.7s for one unmutated run.
    ("ci", ci_suite, 3.7),
    # Pure Python; two `git init`s and a local clone in a temporary directory.
    ("controls", controls_suite, 0.3),
    # Pure Python plus a dozen `git init`s; 1.7s for one unmutated run on an Apple M1 Max.
    ("maven harness", maven_harness_suite, 1.7),
    # Pure Python; one `git init` in a temporary directory.
    ("preflight", preflight_suite, 0.3),
    # Real child processes that stall or run past a short limit; 5.6s for one unmutated run.
    ("process", process_suite, 5.6),
    ("corpus", corpus_suite, 0.6),
    # Pure Python plus one JVM for Replay.java against the jar the build already made.
    ("replay", replay_suite, 3),
    # Pure Python over temp files, so it is the cheapest suite here after `sweep`.
    ("mutations", mutations_suite, 0.5),
    # Pure Python; three `git init`s in temporary directories, and the import of `run.py`.
    ("order", order_suite, 3),
    # Pure Python over one fixture repository, with javac for the gate's stand-in.
    ("revert", revert_suite, 10.5),
    ("decoder", decoder_suite, 5),
    # Three classes, one of them forking a JVM; guard_costs.json's figure is the one-class suite's
    # until a guard run measures this one.
    ("maven unit", maven_unit_suite, 6),
    # Two classes, one of them a few dozen `git init`s.
    ("dependency", dependency_suite, 8),
    # Three classes, javac in-process for one; guard_costs.json carries its measured cost.
    ("line only", line_only_suite, 8),
    # 5.7s for one run with a Settings.kt mutation applied, its Kotlin recompile included; a doc
    # mutation recompiles nothing.
    ("reference", reference_suite, 6),
    ("agent", agent_suite, 6),
    # About 1.4s warm with a mutation applied, both tasks.
    ("jdk identity", jdk_identity_suite, 1.5),
    # 19.0-20.2s over three unmutated runs with the moved-classpath-files class, warm daemon, on
    # an Apple M1 Max; 18.9-19.3s without it. The three JaCoCo-ceiling classes add about 2%
    # (27.4-27.7s against 26.9-27.3s, three warm runs each, on a slower machine).
    ("unit", unit_suite, 20),
    ("qualify", qualify_suite, 12),
    ("config cost", config_cost_suite, 1),
    # The shaded jars and both direct SBOMs, then the merge and its check; an estimate until a
    # guard run measures it.
    ("sbom", sbom_suite, 10),
    # One small jar compiled and read; an estimate until a guard run measures it.
    ("mcp", mcp_suite, 3),
    # The server's tests against a shell-script build; an estimate until a guard run measures it.
    ("mcp unit", mcp_unit_suite, 8),
    # The release repository built at a throwaway version, then one upload to a stand-in Portal.
    ("portal", portal_suite, 3),
    ("configuration guards", guard_suite, 17),
    ("python", python_suite, 33),
    ("functional", functional_suite, 68),
    # An estimate: the three classes' twenty-seven tests, about 8s each warm on an Apple M1 Max, plus
    # the plugin's publish, until a guard run measures it.
    ("maven", maven_suite, 420),
    # 50s wall for one unmutated run, the plugin and agent compiled from
    # scratch in a fresh worktree; its eight tests took 39s of it.
    ("break", break_suite, 50),
    # 135s wall for one unmutated run, the plugin built and published in a fresh worktree; its
    # twelve attempts took 119s of it.
    ("maven break", maven_break_suite, 135),
]

SUITE_NAMES = {suite: name for name, suite, _cost in SUITES}

# What one run of each functional and Maven class costs on a GitHub runner, for balancing the
# shards: the registry's one figure per suite cannot tell a 30s class from a 1,200s one. Keyed
# `<suite>/<Class>`, each with the seconds of its baseline and of one guard's run, measured by a
# guard run on CI. `scripts/guard_costs.py derive` rewrites the file from such a run's results; it
# is not edited by hand. Classes no run has timed yet are listed under `estimated`. The same run's
# figures for every other suite (`suites`) and for a cold tree's compile (`warm_up`, by mode) project
# a shard's whole job, not only the classes it is balanced by; `suites` is keyed `<mode>/<suite>`.
COSTS_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "guard_costs.json")
_COSTS = {}
_TABLE = {}
# The suites the cost table weighs by class.
CLASS_SUITES = ("functional", "maven")


def _cost_table():
    """The whole cost table, read once."""
    if not _TABLE:
        with open(COSTS_FILE, encoding=ENCODING) as handle:
            _TABLE.update(json.load(handle))
    return _TABLE


def class_costs():
    """The cost table's classes, read once."""
    if not _COSTS:
        _COSTS.update(_cost_table()["classes"])
    return _COSTS


def suite_cost(name, mode):
    """The (baseline, guard) seconds of one guard's run of a suite the table does not weigh by
    class, in a step of `mode`: measured on CI in that mode, else in the other, else the registry's
    seconds for both."""
    suites = _cost_table().get("suites", {})
    cost = suites.get(f"{mode}/{name}") or next(
        (cost for key, cost in sorted(suites.items()) if key.split("/", 1)[1] == name), None)
    if cost is None:
        seconds = next(c for n, _fn, c in SUITES if n == name)
        return seconds, seconds
    return cost["baseline"], cost["guard"]


def warm_up_cost(mode):
    """The seconds a step of `mode` spends compiling its cold trees before any guard: measured for
    that mode, else for the other (an every-guard run has measured none yet), else none."""
    warm = _cost_table().get("warm_up", {})
    return warm.get(mode, next(iter(warm.values()), 0))


# The fast set: what runs on every pull request, so it must stay well inside a runner's patience.
# The next suite added to it should come with a measurement, not an estimate. `python`,
# `functional` and `agent` are what full mode is for: they are most of the harness's time, and a
# change to the agent or plugin sources runs full mode anyway. Treat the summary line the script
# PRINTS as the authority on what a mode covers.
FAST_SUITES = {"sweep", "sharding", "scan", "same build", "ci", "controls", "maven harness", "preflight", "corpus",
               "mutations", "order",
               "revert",
               "decoder", "line only", "reference",
               "jdk identity", "unit", "qualify", "config cost", "configuration guards"}

# The two staging fragments the guards below reintroduce defects into. Named constants because
# each is multi-line or backslash-heavy, and a mutation whose anchor no longer matches is a
# refusal this script makes before any suite runs.
STAGED_COMMIT_STEP = (
    '    subprocess.run(["git", "-C", checkout, "-c", "user.email=harness@yoriwake", "-c", "user.name=yoriwake",\n'
    '                    "-c", "commit.gpgsign=false",\n'
    '                    "commit", "--quiet", "--no-verify", "-m", STAGING_SUBJECT], check=True,\n'
    '                   env={**os.environ, "GIT_AUTHOR_DATE": pinned_date,\n'
    '                        "GIT_COMMITTER_DATE": pinned_date})')
CONDITION_STAMPS_WRITTEN = (
    '            "staged_sources": sorted(sources_to_drop(project)),\n'
    '            "flags": list(project.get("flags") or []),')
STAGING_CHANGED_RETURN = (
    '    return list(stored.get("staged_sources") or []) != sorted(sources_to_drop(project))')
STAGED_TRAVERSAL_CHECK = (
    '        if os.path.isabs(relative) or ".." in relative.replace("\\\\", "/").split("/"):')
# The decision record's completeness proof. Named because two guards replace it in different
# directions and a fragment spelled twice is a fragment that drifts.
COMPLETENESS = "    if declared is not None and declared.isdigit() and int(declared) != found:"

# (label, file, old, new, suite, the test that must be the one to fail)
#
# THE LAST FIELD MEANS TWO DIFFERENT THINGS, and getting it wrong makes a guard report success while
# proving a DIFFERENT test. It is matched as a substring against whatever the suite returns:
#
#   python suites  (`_python_checks`) return the printed `  FAIL: ...` check text
#                  -> expect must be a phrase from that SENTENCE, never the case function's name
#   Gradle suites  (unit/agent/functional/...) return `<Class> > <test name> FAILED` lines
#                  -> expect must be a phrase from the TEST NAME, never the assertion message
#
# AND FOR A GRADLE SUITE, TWO ASSERTIONS IN ONE @Test ARE INDISTINGUISHABLE. Both mutations report
# the same test name, so a guard aimed at one is "proved" by the other firing. The fix is to split
# the assertions into separate @Test methods, not to reword the expect.
MUTATIONS = [
    ("freshness check removed (a stale record is believed)", PY_SRC,
     "        return os.path.getmtime(path) >= since",
     "        return True", python_suite,
     "a record older than the arm was reported as that arm's answer"),
    ("digest stops normalising the identity hash", PY_SRC,
     'sorted(UNSTABLE_ID.sub("@?", test) for test in test_ids)', "sorted(test_ids)", python_suite,
     "an identity hash in a display name changes the digest"),
    ("map_fingerprint guesses 0 records when unreadable", PY_SRC,
     "    except OSError:\n        records = None", "    except OSError:\n        records = 0",
     python_suite,
     "an unreadable coverage.tsv reported 0 rather than absent"),
    # The staged-checkout refusal. A `drop_empty_sources` entry may only ever name a zero-byte file:
    # removing one cannot change what the guest compiles, and removing anything else edits the
    # guest's code. duckduckgo-android has two files called `SyncActivity.kt` -- one empty, one
    # 34,666 bytes -- so the size check is the whole distance between staging a checkout and
    # silently measuring an edited project.
    # THE ROOT CAUSE OF THE WHOLE FRESHNESS FAMILY, and it is in the WRITER rather than either
    # predicate. Writing these as `... or None` collapses "this project passes nothing" and
    # "this file predates the field" into one stored value, so the null tolerance that is
    # correct for an old file swallows a real transition from no flags to flags. It cost
    # duckduckgo-android a resumed sweep: three rows measured without
    # `--no-configure-on-demand` were about to be mixed with rows that would have had it.
    ("the condition stamps collapse an empty list back to null", PY_SRC,
     CONDITION_STAMPS_WRITTEN,
     '            "staged_sources": sorted(sources_to_drop(project)) or None,\n'
     '            "flags": list(project.get("flags") or []) or None,',
     python_suite, "null must mean only that the field did not exist"),
    # THE TWO FRESHNESS RULES THAT DECIDE WHETHER A SWEEP RESUMES, and they are the only stamps
    # that can witness a project-file change: `selector_digest` hashes the selector and not
    # `bench/`, and `commit` does not move either. Their null handling is deliberately
    # OPPOSITE; as one branch, it left duckduckgo-android resumable against sixteen rows measured
    # at the `*` scope its staging removes.
    ("staging freshness starts tolerating a stored null again", PY_SRC,
     STAGING_CHANGED_RETURN,
     '    if stored.get("staged_sources") is None:\n        return False\n'
     '    return list(stored.get("staged_sources") or []) != sorted(sources_to_drop(project))',
     python_suite, "a stored null was tolerated for a project that stages"),
    ("flags freshness stops tolerating a stored null, ageing every pre-stamp file", PY_SRC,
     '    if stored.get("flags") is None:\n        return False\n',
     '',
     python_suite, "a stored null aged a results file whose flags predate the stamp"),
    # THE LOAD-BEARING HALF OF STAGING, and the defect review caught before a sweep paid for
    # it. Staging deletes the named empty sources and COMMITS the deletion, so HEAD describes
    # the tree being measured. Left uncommitted, the deletion is reported by
    # `git diff --name-only HEAD` -- which is exactly what the selecting arm asks the plugin
    # for -- so all five paths join the change set of every row, force a full run, and the
    # sweep reports a `0 missed` that is true by construction.
    ("the staged deletion stops being committed, so it enters every change set", PY_SRC,
     STAGED_COMMIT_STEP, "    pass",
     python_suite, "the staged deletion is still in the change set"),
    # The traversal refusal. Its first test was VACUOUS -- both probes were caught by the
    # missing-file branch, so this check could be deleted with the suite staying green.
    ("the staged-drop traversal check stops refusing a path outside the checkout", PY_SRC,
     STAGED_TRAVERSAL_CHECK, "        if False:",
     python_suite, "was accepted as a path inside the checkout"),
    ("the staged-drop size check stops refusing a file with content", PY_SRC,
     "        size = os.path.getsize(path)\n        if size != 0:",
     "        size = os.path.getsize(path)\n        if False:",
     python_suite, "a file with content was accepted for deletion"),
    # THE COMPILE GATE'S OWN EXISTENCE, and the defect is that it had none. `test_classes_task`
    # derives `<test_task>Classes`, which `:app` on duckduckgo-android does not have -- so all 31
    # of that project's `compile-*.log` files end in "Cannot locate tasks" with no compiler
    # diagnostic anywhere, `mutations_rejected: 0` meant "never asked", and one invalid mutation
    # reached the arms as a `build-failed` row. A dry run of the task answers it in one
    # configuration pass, before the capture that costs hours.
    ("the classes-task check stops refusing a task the guest does not have", PY_SRC,
     '    code, _ = probe(checkout, project, [path, "--dry-run"], log_path)\n'
     '    if code == 0:\n        return',
     '    code, _ = probe(checkout, project, [path, "--dry-run"], log_path)\n'
     '    if True:\n        return',
     python_suite, "was not refused, so the sweep would pay for a capture"),
    # The other half: the refusal is only survivable because a guest may name the task it has.
    ("a guest's own classes-task name stops being read", PY_SRC,
     '    stated = project.get("test_classes_task")\n    if stated:\n        return str(stated)',
     '    stated = None\n    if stated:\n        return str(stated)',
     python_suite, "a guest naming its own compile task derived"),
    # THE THIRD MEMBER OF THE FRESHNESS FAMILY, and it is here for the reason the other two are:
    # `selector_digest` hashes the selector and not `bench/`, and `commit` does not move for a
    # project-file edit, so a stamp nothing reads back lets two populations share one header. How
    # firmly a row's already-failing set was established is a property of THAT ROW --
    # duckduckgo-android's suite swings ~100 tests between runs of itself, which is what the key
    # exists to span.
    ("a project's own baseline-repeats count stops being read", PY_SRC,
     '    stated = project.get("baseline_repeats")',
     '    stated = None  # noqa',
     python_suite, "a project with the key resolved to"),
    ("baseline-repeats freshness stops seeing a changed count", PY_SRC,
     '    return stored.get("baseline_repeats") != baseline_repeats_for(project, default)',
     '    return False',
     python_suite, "a project that now buys more repeats gave changed=False"),
    # The null half, mutated the way `flags` is: null means the FIELD did not exist, so reading it
    # as a mismatch ages every file written before the key and charges the corpus a re-sweep to
    # introduce a stamp.
    ("baseline-repeats freshness stops tolerating a stored null", PY_SRC,
     '    if stored.get("baseline_repeats") is None:\n        return False\n',
     '',
     python_suite, "a file written before the field existed"),
    # THE GRAMMAR STAMP, the fourth member of the family and the one `target_shapes` could not
    # be: a change to a generator's rules inside the `default` set leaves `target_shapes` alone.
    ("grammar freshness stops seeing a changed grammar", PY_SRC,
     '    return recorded is not None and recorded != current',
     '    return False',
     python_suite, "a changed grammar gave changed=False"),
    ("grammar freshness stops tolerating a stored null, ageing every pre-stamp file", PY_SRC,
     '    return recorded is not None and recorded != current',
     '    return recorded != current',
     python_suite, "a file from before the stamp gave changed=True"),
    ("the grammar digest stops covering the body generator", PY_SRC,
     '                        "bench/recall_check.py")',
     '                        )',
     python_suite, "a change to bench/recall_check.py did NOT move"),
    ("a resumed pre-stamp file is stamped with rules nobody recorded", PY_SRC,
     '    if findings and stored.get("grammar_digest") is None:\n        return None',
     '    if False:\n        return None',
     python_suite, "resuming rows written before the stamp existed stamped"),
    ("a history replay is stamped with a grammar that drew no targets", PY_SRC,
     '"grammar_digest": grammar if target_seed is not None else None,',
     '"grammar_digest": grammar,',
     python_suite, "a history replay recorded grammar_digest"),
    # THE DECISION RECORD'S COMPLETENESS PROOF, which three instruments rest on and nothing had
    # ever shown could fail. The writer counts from the same snapshot it iterates, so a file whose
    # header disagrees with its body cannot come from one write. Of the records once checked, the
    # few that disagreed all declared FEWER rows than they carried, which a lost tail cannot
    # produce. The reader COMPARES rather than bounds, which is what catches that direction.
    ("the completeness check bounds instead of comparing, missing the direction the corpus has",
     PY_SRC, COMPLETENESS,
     "    if declared is not None and declared.isdigit() and int(declared) > found:",
     python_suite, "was read as an answer; it cannot be a lost tail"),
    ("the completeness check stops rejecting a record whose tail was lost", PY_SRC,
     COMPLETENESS, "    if False:",
     python_suite, "a record whose tail was lost was read as a short answer"),
    # The tear the count cannot see, because the count is one of the notes that was lost.
    ("the notes-tear check stops rejecting a record cut between its first two notes", PY_SRC,
     "    if notes.get(DECISION_VERSION_NOTE) is not None and declared is None:",
     "    if False:",
     python_suite, "a record cut inside its notes was read as an answer"),
    # ASM DECIDES WHAT CAN BE READ AT ALL, so its version is selector behaviour and not packaging.
    # rxjava's pinned commit sets `sourceCompatibility = VERSION_26`, so all 4,599 of its compiled
    # classes are class-file major 70; ASM 9.8 throws `Unsupported class file major version 70` on
    # every one, `scan` turns that into `unknown`, and the inline scan refuses the whole walk. The
    # project has carried `inline-scan-incomplete` for that reason and it was read as an SMAP defect.
    ("ASM goes back to a version that cannot read a corpus guest's class files", PLUGIN_BUILD,
     'val asmVersion = "9.10.1"', 'val asmVersion = "9.8"',
     unit_suite, "a class file from a newer JDK is read"),
    # The refusal's own diagnosis. `Scan.unknown` has two causes and this branch named one of them,
    # which sent every reader of an unreadable class to a parser that was not at fault.
    ("an unreadable class is blamed on its SMAP again", TASK_ARTIFACTS,
     'return@walkOwnClasses "${entry.absolutePath}" +',
     'return@walkOwnClasses "${entry.absolutePath} carries an SMAP this parser did not understand" + "" +',
     unit_suite, "a scan that could not read something is a different kind"),
    # THE TWO FAILURES THE AUDIT USED TO CONFLATE. Resolving a classpath and scanning it have
    # unrelated remedies, and they were one `runCatching`. bitwarden-android carried
    # `inline-scan-incomplete` in bench/qualification.txt because yoriwakeAudit runs no tasks and an
    # Android unit-test classpath carries entries mapped from a transform task's output -- an
    # exception that appears in that project's audit.log and in NONE of its capture, baseline or
    # selecting-arm logs. The table stated a blocker the selector does not have.
    ("a classpath that will not resolve is folded back into the scan's failure", TASK_ARTIFACTS,
     CLASSPATH_REFUSAL, CLASSPATH_REFUSAL.replace("CLASSPATH_UNRESOLVED", "INCOMPLETE"),
     unit_suite, "a classpath that will not resolve is a different refusal"),
    ("the audit reports an unresolvable classpath as the selector's own blocker", AUDIT_COMPUTE,
     AUDIT_CLASSPATH_BLOCKER,
     AUDIT_CLASSPATH_BLOCKER.replace("CLASSPATH_UNRESOLVED_HERE", "INLINE_SCAN_INCOMPLETE"),
     unit_suite, "a classpath this instrument cannot resolve is not reported"),
    # THE HALF THAT MAKES ATTACHING TO MULTIPLATFORM SAFE. Widening the gate alone was tried on
    # kotlinx-coroutines: the plugin attached and derived thirteen packages, every one
    # belonging to a DIFFERENT module, with the module's own absent -- because a multiplatform
    # module has no SourceSetContainer and no src/main/*, so it contributed nothing to a union its
    # siblings filled. A non-empty scope over the wrong packages does not decline; it writes a map
    # claiming to speak for a task whose classes it never saw. Without this, the plugin withdraws
    # the attach.
    ("the multiplatform layout drops out of the scope union", PROJECT_FACTS,
     "                    .filter { it.isDirectory } +\n"
     "                    YoriwakePlugin.multiplatformSourceDirs(candidate.projectDir)",
     "                    .filter { it.isDirectory }",
     unit_suite, "a multiplatform module contributes its own packages"),
    # The same rule, through a real multiplatform build: its capture must scope the packages of
    # both commonMain and jvmMain.
    ("the multiplatform layout drops out of a real build's scope", PROJECT_FACTS,
     "                    .filter { it.isDirectory } +\n"
     "                    YoriwakePlugin.multiplatformSourceDirs(candidate.projectDir)",
     "                    .filter { it.isDirectory }",
     functional_suite, "a capture scopes the module's commonMain and jvmMain packages"),
    ("a module with no JVM target is attached to anyway", YORIWAKE_PLUGIN,
     "            MULTIPLATFORM_JVM_MARKERS\n"
     "                .any { File(project.projectDir, it).isDirectory }",
     "            MULTIPLATFORM_JVM_MARKERS\n                .any { true }",
     unit_suite, "a multiplatform module with no JVM target is not mistaken"),
    # A PROBE FAILURE THAT IS NOT A MISSING TASK MUST NOT BE REPORTED AS ONE. The refusal aborts a
    # 30-to-42-hour sweep, and a dependency that will not resolve or a dead daemon exits non-zero
    # here just as a missing task does -- so the remedy `test_classes_task` would be attached to a
    # failure it cannot fix. Same distinction `compile_or_reject` makes with its log read.
    ("the classes-task probe blames a missing task for any failure", PY_SRC,
     "    if code != STALLED and not task_is_missing(log_path):",
     "    if False:",
     python_suite, "was handed the missing-task remedy"),
    ("a boolean is accepted as a baseline-repeat count", PY_SRC,
     "    if isinstance(stated, bool):\n        return default",
     "    if False:\n        return default",
     python_suite, "a boolean, which Python calls an int"),
    # THE GATE AND THE SCOPE MUST AGREE. Accepting src/jvmTest alone while the scope contributed
    # only commonMain and jvmMain let a module attach and contribute none of its own packages --
    # the condition the plugin withdraws the attach for, reachable through the change meant to
    # prevent it.
    ("the multiplatform gate stops requiring a scopable module", YORIWAKE_PLUGIN,
     "            hasJvmTarget(project) && multiplatformSourceDirs(project.projectDir).isNotEmpty()",
     "            hasJvmTarget(project)",
     unit_suite, "a multiplatform module this plugin cannot scope is not attached to"),
    # ONE FILE THAT DECLARES NOTHING USED TO COLLAPSE A WHOLE BUILD TO `*`. kotest has two, wholly
    # commented out including their package line, and that alone took every module in that build to
    # a scope of `*` -- a map over the entire classpath, which can support no claim about the module
    # under test. Neither an empty file nor a commented-out one compiles to a class, so neither can
    # put anything in the default package.
    #
    # THE OTHER DIRECTION MUST NOT MOVE: a file with CODE and no package line genuinely is in the
    # default package and must still collapse. arrow has five (suspendapp-test-app/.../main.kt), and
    # its `*` is correct rather than defective. The mutation below removes exactly that distinction.
    ("a file that declares nothing collapses the build again", SCOPE,
     "        return if (sawCode) PackageScan.DefaultPackage else PackageScan.DeclaresNothing",
     "        return PackageScan.DefaultPackage",
     unit_suite, "a file that declares nothing at all does not collapse"),
    # AND AN UNREADABLE FILE MUST KEEP COLLAPSING, which is the half that costs recall. Reading it as
    # "declares nothing" would narrow the scope past a class nobody could see. Nothing tested this
    # branch until review found it: every existing test's files were readable.
    ("an unreadable source file reads as declaring nothing, narrowing the scope", SCOPE,
     "            .getOrDefault(PackageScan.DefaultPackage)",
     "            .getOrDefault(PackageScan.DeclaresNothing)",
     unit_suite, "a source file that cannot be read still collapses"),
    # The empty-pathspec defect, asked of the mutation grammar, which used to answer an empty
    # `sources` with an empty list and no sentence anywhere.
    # The staging name, back to per-process. Several records live in one test JVM -- the Platform
    # makes a discovery request each -- and a shared staging path means one publishes a blend while
    # the other finds its own file already moved.
    # EVERY TEST JVM'S ANSWER, not the last one's. duckduckgo-android's `forkEvery = 100` left 371
    # rows of a 5,041-test arm in the shared file, on the row that recorded a miss.
    ("each writer stops publishing its own decision part", DECISION_RECORD,
     '        publish(dir, DECISIONS_FILE + "." + JVM + "-" + writerId + DECISIONS_PART_SUFFIX, out.toString(), pid, write);',
     '',
     agent_suite, "every writer's whole answer survives in its own part"),
    # ONE TASK, ONE RECORD AND ONE SUMMARY, whatever number of test JVMs ran it. Each JVM's file replaces
    # the last one's, and Gradle loses some of what each prints as it exits.
    ("the decode leaves the last test JVM's decisions as the task's", DECODE_TASK,
     "            mergesDecisions = true,", "            mergesDecisions = false,",
     functional_suite, "the record and the summary cover every test JVM of the task"),
    ("a test JVM prints its own summary beside the task's", TEST_TASK_WIRING,
     '        test.systemProperty(TALLY_BY_DECODE_PROPERTY, "true")\n', "",
     # Not by the console: Gradle may drop the line this lets the test JVM print.
     functional_suite, "each test JVM is told that the build prints the summary"),
    ("a task that did no work rewrites its decision record", DECODE_RUN,
     "        if (mergesDecisions && marker.isFile) mergeDecisions()",
     "        if (mergesDecisions) mergeDecisions()",
     functional_suite, "a selecting run that did no work leaves the record and prints no summary"),
    # Gradle 8 takes a test task yoriwake emptied for one without tests, and `--warning-mode=fail` fails on it.
    ("Gradle 8 is not told that yoriwake left out every test", SELECTION_WIRING,
     "    if (mapDir != null) test.addTestListener(LeftOutEverything(test, mapDir, answersNotice = absent))\n", "",
     functional_suite, "a selecting run that leaves out every test of a task passes where the build fails on a warning"),
    ("a complement that leaves out every test is not told to Gradle 8", SELECTION_WIRING,
     "    // Everything the selecting run ran may be left out.\n    allowAnEmptyRun(test, mapDir)\n",
     "    // Everything the selecting run ran may be left out.\n    allowAnEmptyRun(test)\n",
     functional_suite, "a complement with nothing left to run passes where the build fails on a warning"),
    ("a selecting run hides that a test task holds no test", LEFT_OUT_EVERYTHING,
     "        if (!DecisionParts.leftOutOfTheBuild(mapDir)) return\n", "",
     functional_suite, "a selecting run keeps Gradle's notice on a task whose classes hold no test"),
    ("the pattern that answers Gradle 8 fails the task", LEFT_OUT_EVERYTHING,
     "        test.filter.isFailOnNoMatchingTests = false\n", "",
     functional_suite, "a selecting run that leaves out every test of a task passes where the build fails on a warning"),
    ("a build's own filter fails the task yoriwake emptied", SELECTION_WIRING,
     "    if (mapDir != null) test.addTestListener(LeftOutEverything(test, mapDir, answersNotice = absent))\n",
     "    if (mapDir != null && TestPatterns.of(test.filter).isEmpty()) test.addTestListener(LeftOutEverything(test, mapDir, answersNotice = absent))\n",
     functional_suite, "a selecting run that leaves out every test the build script's filter matches passes"),
    ("a task with name patterns of its own gets one of yoriwake's", LEFT_OUT_EVERYTHING,
     "        if (unfiltered) test.filter", "        test.filter",
     unit_suite, "a task with name patterns of its own gets no pattern, and no failure for want of a match"),
    ("a Gradle without the notice is answered as one with it", LEFT_OUT_EVERYTHING,
     "        if (unfiltered && !answersNotice) return\n", "",
     unit_suite, "a task without patterns is left alone where Gradle gives no notice"),
    # A pattern that matches nothing must fail the build: a green run would hide that none of its tests ran.
    ("a test the build's own filter excludes counts as one yoriwake left out", SELECTION_FILTER,
     "                && !descriptor.isRoot() && RequestFilters.keep(descriptor)) {", "                && !descriptor.isRoot()) {",
     agent_suite, "a test left out counts for the build only when each of the build's own filters keeps it"),
    ("a discovery whose filters are not known counts as one without any", REQUEST_FILTERS,
     "        if (request == null) {\n            return false;\n        }\n        try {",
     "        if (request == null) {\n            return true;\n        }\n        try {",
     agent_suite, "a test left out counts for the build only when each of the build's own filters keeps it"),
    ("an engine that found no test counts as a test yoriwake left out", SELECTION_FILTER,
     "!descriptor.isRoot() && RequestFilters.keep(descriptor)", "RequestFilters.keep(descriptor)",
     agent_suite, "an engine that found no test is not a test left out of the build"),
    ("a node the build keeps for its children counts as a test yoriwake left out", SELECTION_FILTER,
     "!run.leftOutOfTheBuild() && descriptor.getChildren().isEmpty()\n", "!run.leftOutOfTheBuild()\n",
     agent_suite, "a test with children found is not left out of the build by its own answer"),
    ("a JUnit 3 suite the build excludes counts as one yoriwake left out", SELECTION_FILTER,
     "        if (theBuildRunsOne && !run.observing()) {", "        if (!run.observing()) {",
     agent_suite, "a JUnit 3 suite left out counts for the build unless the build excludes every test in it"),
    ("a JUnit 3 suite a library's filter excludes counts as one yoriwake left out", SELECTION_FILTER,
     "                    && registered.stream().noneMatch(filter -> filter.apply(test).excluded()));", "                    );",
     functional_suite, "a selecting run fails as a full one where a library's filter leaves out every test of a JUnit 3 suite"),
    ("yoriwake's own filter is asked as if a library had registered it", REQUEST_FILTERS,
     "                .filter(provider -> !provider.type().getName().equals(SelectionFilter.class.getName()))\n", "",
     agent_suite, "a JUnit 3 suite left out counts for the build unless a filter a library registered excludes every test in it"),
    ("a library's filter that cannot be asked fails the selection", SELECTION_FILTER,
     "for a filter that matches no test.\n            return false;", "for a filter that matches no test.\n            return true;",
     agent_suite, "a JUnit 3 suite left out counts for the build unless a filter a library registered excludes every test in it"),
    ("a library's filter is made anew for each JUnit 3 suite", SELECTION_FILTER,
     "            if (registered == null) {", "            if (true) {",
     agent_suite, "a library's filter is made once, and asked nothing by an observing run or once a test counted"),
    ("an observing run asks a library's filter about a JUnit 3 suite", SELECTION_FILTER,
     "        if (run.observing() || run.leftOutOfTheBuild()) {", "        if (run.leftOutOfTheBuild()) {",
     agent_suite, "a library's filter is made once, and asked nothing by an observing run or once a test counted"),
    ("a library's filter is asked though a test already counted", SELECTION_FILTER,
     "        if (run.observing() || run.leftOutOfTheBuild()) {", "        if (run.observing()) {",
     agent_suite, "a library's filter is made once, and asked nothing by an observing run or once a test counted"),
    ("a JUnit 3 test vintage runs though excluded does not count for the build", SELECTION_FILTER,
     "        if (tests.stream().anyMatch(vintageRunners::runsExcluded)) {", "        if (false) {",
     agent_suite, "a JUnit 3 suite left out counts for the build unless the build excludes every test in it"),
    ("a JUnit 3 suite the build's own filter excludes is asked of the libraries' alone", SELECTION_FILTER,
     "anyMatch(test -> RequestFilters.keep(test)\n                    && registered", "anyMatch(test -> registered",
     agent_suite, "a JUnit 3 suite left out counts for the build unless the build excludes every test in it"),
    ("a JUnit 3 suite counts though the build's filter and a library's keep no test in common", SELECTION_FILTER,
     "anyMatch(test -> RequestFilters.keep(test)\n                    && registered",
     "anyMatch(RequestFilters::keep)\n                    && tests.stream().anyMatch(test -> registered",
     agent_suite, "a retry's filter and a library's together can leave a JUnit 3 suite no test, with and without class granularity"),
    ("a plain JUnit 4 class left out is not told to the build", JUNIT4_SELECTION,
     "        run.noteLeftOutOfTheBuild();\n", "",
     functional_suite, "a run that leaves out every plain JUnit 4 class the build script's filter matches passes"),
    ("a task whose tests ran is told as one yoriwake emptied", LEFT_OUT_EVERYTHING,
     " || result.testCount > 0", "",
     unit_suite, "only a whole run that ran no test is answered for"),
    ("one test JVM's end is told as the task's", LEFT_OUT_EVERYTHING,
     "suite.parent != null || ", "",
     unit_suite, "only a whole run that ran no test is answered for"),
    ("a run Develocity shapes is told as one yoriwake emptied", LEFT_OUT_EVERYTHING,
     " || declinedUnderDevelocity(test)", "",
     unit_suite, "a run declined under Develocity is not answered for"),
    ("the test task keeps the exclusion that answered Gradle 8", AFTER_TEST,
     "            LeftOutEverything.restoreFilter(test)\n", "",
     functional_suite, "a selecting run that leaves out every test of a task passes where the build fails on a warning"),
    ("a row alone counts as a test the build would have run", DECISION_PARTS,
     '.getOrNull() == listOf("1")', '.getOrNull() != listOf("0")',
     unit_suite, "any test JVM's note that the build would have run a test counts, no row alone does"),
    ("a decision part cut short is merged as whole", DECISION_PARTS,
     '                part.note(AgentContract.ROWS_NOTE)?.firstOrNull() != part.rows.size.toString() -> "was cut short"\n', "",
     unit_suite, "a part cut short or of another run is left out, and the record and the line say so"),
    ("another run's decision part is merged into this run's record", DECISION_PARTS,
     '                token != null && part.note(AgentContract.RUN_TOKEN_NOTE)?.firstOrNull() != token -> "was not written by this run"\n', "",
     unit_suite, "a part cut short or of another run is left out, and the record and the line say so"),
    ("a test JVM that left no decision record goes unsaid", DECISION_PARTS,
     "        if (problems.isEmpty() && workers > jvms)", "        if (false)",
     unit_suite, "a test JVM that captured and left no record makes the record partial"),
    ("each test plan of one JVM counts as a test JVM without a record", DECISION_PARTS,
     "        val workers = CoverageDecoder.jvmCount(\n", "        val workers = List<File>::size.invoke(\n",
     unit_suite, "a test JVM that ran several test plans is one, and its record is whole"),
    ("a failing test leaves no line of what it failed with", OUTCOME_JOURNAL,
     '        if (FAILED.equals(status) || AgentContract.JOURNAL_RETRIED.equals(status)) {',
     '        if (false) {',
     agent_suite, "a failing test is written with its throwable's class, every event with the number its start gave"),
    ("a journal holds the message of what a test failed with", OUTCOME_JOURNAL,
     'throwable == null ? "" : throwable.getClass().getName()',
     'throwable == null ? "" : throwable.toString()',
     agent_suite, "nothing of a message is written, and an id with a tab or a line break keeps its line whole"),
    ("a test JVM that died within its tests reads as whole", OUTCOMES,
     "        fun whole(taskFailed: Boolean) = if (plans > 0) !planOpen && (exited != null || !taskFailed) else exited != null",
     "        fun whole(taskFailed: Boolean) = plans > 0 || exited != null",
     unit_suite, "the test that was running when its JVM died is listed, and the list may miss some"),
    ("a pass counts as a retry where the build retries nothing", OUTCOMES,
     "            val passed = if (!policy.retries) emptySet() else bad.filter",
     "            val passed = bad.filter",
     unit_suite, "a pass is a retry only where the build retries, in a JVM that started after the failing one ended"),
    ("a retry's pass excuses a failure the build fails over", OUTCOMES,
     "            val marked = if (unexplained || policy.failsOnRetryPass) emptySet() else settled",
     "            val marked = if (unexplained) emptySet() else settled",
     unit_suite, "where the build fails over a pass on retry, no failure is said to have passed"),
    ("a plain test's pass in a later JVM counts as a retry, though its suite may have made it", OUTCOMES,
     "            if (!retriesAll) return false\n", "",
     unit_suite, "a plain test passed on a retry only in a later JVM of a build that retries every failure"),
    ("a second data row that passes hides the first one's failure", OUTCOMES,
     "                ran.all { it.status == AgentContract.OUTCOME_SUCCESSFUL || it.status == AgentContract.JOURNAL_RETRIED }",
     "                true",
     unit_suite, "an invocation that failed is no retry of its sibling's, in one JVM or in the round after"),
    ("a plain test JVM that ended before its first test reads as whole", OUTCOMES,
     " && !(runless && it.plans == 0)", "",
     unit_suite, "a plain runner is taken for heard only where its journals and the build's report say so"),
    ("a plain runner that journaled nothing leaves the list complete", LAST_RUN,
     "            val unheard = !outcomes.anyRun && (outcomes.anyJournal && said || reportedRuns == true)", "            val unheard = false",
     unit_suite, "a plain runner is taken for heard only where its journals and the build's report say so"),
    ("a suite's declaration on a changed file goes unsaid on a plain runner", LAST_RUN,
     "                return Declared(classes, whole)", "                return Declared(classes, whole || true)",
     unit_suite, "what the build declares for a plain runner's tests is held against the change"),
    ("a refused plain run says that it read what the build declares", OUTCOME_JOURNAL,
     "        if (host.property(AgentContract.REFUSED_PROPERTY) == null) {", "        if (true) {",
     agent_suite, "what the build declares per test is said once, and not on a run that was refused"),
    ("a failure two notifiers report is lost to the inner one", OUTCOME_JOURNAL,
     "        if (around != null && around.id.equals(id)) {", "        if (false) {",
     agent_suite, "junit4 - a test two notifiers report ends once, and as it did"),
    ("a failure a plain runner throws by itself hides behind another of its class", LAST_RUN,
     "count > (outcomes.plainFailures[type] ?: 0)", "count > Int.MAX_VALUE",
     unit_suite, "a failure the build reports beside a listed one of its class is said, off the Platform"),
    ("a retried TestNG attempt reads as skipped in the map", TESTNG_EVENTS,
     "            close(result, AgentContract.JOURNAL_RETRIED, FAILED);", "            close(result, AgentContract.JOURNAL_RETRIED, ABORTED);",
     agent_suite, "testng - a skip that stands for a failure is recorded failed, and one a test chose is not"),
    ("a plain class that fails as a whole leaves no line", OUTCOME_JOURNAL,
     "        if (runs(runner) && !nested(id)) {", "        if (false) {",
     agent_suite, "junit4 - a class or suite that fails as a whole is one container of its class"),
    ("a failure of a run a plain test starts is the task's", OUTCOME_JOURNAL,
     "        boolean nested = around != null;", "        boolean nested = false;",
     agent_suite, "junit4 - a run a test starts on its own thread is part of that test"),
    ("a plain run ends with a test still open", OUTCOME_JOURNAL,
     "        if (planOpen && runner.equals(owner) && open.isEmpty()) {", "        if (planOpen && runner.equals(owner)) {",
     agent_suite, "junit4 - the host's end of the run ends it as the JVM exits, and never with a test open"),
    ("a journal holds the name of a parameterized run", JUNIT4_EVENTS,
     "        if (type != null) {\n            return ENGINE + \"/[class:\" + ((Class<?>) type).getName() + \"]\";",
     "        if (true) {\n            return ENGINE + \"/[class:\" + description + \"]\";",
     agent_suite, "junit4 - a class or suite that fails as a whole is one container of its class"),
    ("a Gradle test process that died before the agent leaves the list complete", DECODE_TASK,
     'if (overTests) null else "Gradle reports',
     'if (true) null else "Gradle reports',
     functional_suite, "a test JVM that dies before the agent starts leaves no list complete, beside a failure of another"),
    ("a Surefire fork that died before the agent leaves the list complete", FORK_FAILURES,
     "        type != FAILURE || hasCause || !OF_TESTS.matchesAt(message, 0)",
     "        false",
     maven_unit_suite, "a goal that failed over its fork is more than failing tests, however many failed beside it"),
    ("a Failsafe fork that died before the agent leaves the list complete", FORK_FAILURES,
     "it.groupValues[1].isNotBlank() } ?: false",
     "false } ?: false",
     maven_unit_suite, "a summary that names a fork's end is more than failing tests, though the goal passed"),
    ("a failure only its class links to the change has no link", LAST_RUN,
     "                ofClass.isNotEmpty() -> Link.CLASS\n",
     "",
     unit_suite, "a class only another test of the class ran links the class, one in a nested class included"),
    ("what could not be judged is not said beside a link that was found", LAST_RUN,
     "Json.string(unjudged?.token)",
     "Json.string(unjudged?.token?.takeIf { link == Link.UNKNOWN })",
     unit_suite, "what could not be judged is said beside whatever link was found"),
    ("what a test declares counts as read on a run that was refused", LAST_RUN,
     "            if (AgentContract.REFUSAL_KIND_NOTE in notes) return false\n",
     "",
     unit_suite, "what could not be judged is said beside whatever link was found"),
    ("what a test that always runs declares counts as read", LAST_RUN,
     "Rule.ALWAYS_RUN.token() in rules || ",
     "",
     unit_suite, "what could not be judged is said beside whatever link was found"),
    ("what a class template's hidden tests declare counts as read", LAST_RUN,
     " || TEMPLATE_ALONE.containsMatchIn(id)",
     "",
     unit_suite, "a class template that lists no test hides what its tests declare"),
    ("a change set that names nothing counts as judged", LAST_RUN,
     "                emptyChange -> Unjudged.CHANGE_SET_EMPTY\n",
     "",
     unit_suite, "what could not be judged is said beside whatever link was found"),
    ("a changed class no test recorded counts as judged", LAST_RUN,
     "                unlinked -> Unjudged.CHANGED_CLASS_NOT_RECORDED\n",
     "",
     unit_suite, "what could not be judged is said beside whatever link was found"),
    ("the run's failures are read against the map after it was rewritten", DECODE_RUN,
     "            decodeRun()\n        } finally {",
     "            decodeRun()\n            writeLastRun(null)\n        } finally {",
     functional_suite, "a selecting run links each failure, and the recording runs after it say how each ended before"),
    ("a run takes the daemon's last change set for its own", TEST_TASK_WIRING,
     "            runCatching { ChangeSetFile.of(mapDir).delete() }\n",
     "",
     functional_suite, "a selecting run links each failure, and the recording runs after it say how each ended before"),
    ("a retry round is counted again", DECISION_PARTS,
     "            if (ids.isNotEmpty() && seen.containsAll(ids)) return@filter false\n", "",
     unit_suite, "a retry round that decides every test again adds no row and no count"),
    ("an always-run pattern is unmatched when any test JVM says so", DECISION_PARTS,
     'named + if ("1" in matched) "1" else "0"', 'named + if ("0" in matched) "0" else "1"',
     unit_suite, "patterns matched by different test JVMs raise no warning"),
    ("a test JVM whose every test is pinned leaves its patterns unmatched", SELECTION_RUN,
     "            if (counts.isEmpty() && pinned.get() == 0) {", "            if (counts.isEmpty()) {",
     agent_suite, "a test JVM whose every test is pinned still notes the patterns it matched"),
    # A REUSED MAP HAS TO BE RELATABLE TO THE NEXT RUN'S HEAD. A staging commit dated "now" gave
    # every run a new SHA, so every row of a reused map on a staging project forced a full run.
    ("the staging commit is dated now again, so every run stages a new SHA", PY_SRC,
     '                   env={**os.environ, "GIT_AUTHOR_DATE": pinned_date,\n'
     '                        "GIT_COMMITTER_DATE": pinned_date})',
     '                   env=None)',
     python_suite, "staging the same tree again made a different commit"),
    # THE REPLAY'S CLAIM TO BE A REPLAY. A row recorded by the current selector that does not
    # reproduce its own verdicts is a second opinion, and answering its recall question anyway is
    # how an offline check would publish a zero that the shipped rule does not agree with.
    ("the replay answers a row that does not reproduce its own record", REPLAY_SRC,
     '    if drift and row.get("replay", {}).get("digest") == run.selector_digest():',
     '    if False:',
     replay_suite, "a record the selector cannot reproduce was answered"),
    ("the replay stops reporting a skipped failing test as missed", REPLAY_SRC,
     '        elif not ran:',
     '        elif False:',
     replay_suite, "a skipped failing test was not reported missed"),
    ("the replay reads a test the recorded arm never saw as decided", REPLAY_SRC,
     '        if not found or ran != found and (',
     '        if ran != found and (',
     replay_suite, "an undiscovered failing test was not undetermined"),
    # A ROW'S KEPT PARTS ARE ONE RUN'S. The stem is the row's label, so a later run of the same row
    # writes to the same directory, and a leftover part merges two runs into one replayed answer.
    ("kept decision parts stop being cleared, so two runs of a row merge", PY_SRC,
     '    shutil.rmtree(stem + ".parts", ignore_errors=True)\n    if parts:\n'
     '        os.makedirs(stem + ".parts")',
     '    if parts:\n        os.makedirs(stem + ".parts", exist_ok=True)',
     python_suite, "a second keep merged two runs' parts"),
    ("the harness stops reading the decision parts", PY_SRC,
     '    parts = [p for p in decision_parts(map_dir) if _fresh(p, since)]',
     '    parts = []',
     python_suite, "the parts did not reach the row"),
    ("a torn decision part is dropped and the rest published as the whole answer", PY_SRC,
     '    if any(record is None for record in records):\n        return None',
     '    records = [record for record in records if record is not None]',
     python_suite, "a torn part was dropped"),
    # Re-anchored: the staging file is declared outside the try, so a failed move can
    # delete it.
    ("the decision record's staging file goes back to one name per process", DECISION_RECORD,
     '                dir, name + "." + pid + "." + writerId + "." + write + ".writing");',
     '                dir, name + "." + pid + ".writing");',
     agent_suite, "do not fight over one staging file"),
    # The constant generator's own version of the braces defect: a value pattern that cannot see an
    # escaped quote corrupts the literal and the guest build stops compiling.
    ("the constant pattern stops understanding escaped quotes", MUTATIONS_SRC,
     r'(?:int|long|short|byte|double|float|String)\s+\w+\s*=\s*)(?P<value>\"(?:\\.|[^\"\\])*\"|-?(?:0[xXbB][0-9a-fA-F_]+|\d[\d_]*)[lLuUfFdD]?)',
     r'(?:int|long|short|byte|double|float|String)\s+\w+\s*=\s*)(?P<value>\"[^\"]*\"|-?(?:0[xXbB][0-9a-fA-F_]+|\d[\d_]*)[lLuUfFdD]?)', mutations_suite,
     # A CHECK name, not the case name: `_python_checks` returns the `  FAIL <check>` lines, so an
     # expect matched against the case name can never be satisfied and the guard reports as unproved.
     "the mutated line is a complete assignment"),
    ("the Java constant pattern only knows decimal digits again", MUTATIONS_SRC,
     r'(?:int|long|short|byte|double|float|String)\s+\w+\s*=\s*)(?P<value>\"(?:\\.|[^\"\\])*\"|-?(?:0[xXbB][0-9a-fA-F_]+|\d[\d_]*)[lLuUfFdD]?)',
     r'(?:int|long|short|byte|double|float|String)\s+\w+\s*=\s*)(?P<value>\"(?:\\.|[^\"\\])*\"|-?\d+)', mutations_suite,
     "a hex literal with separators is replaced whole"),
    ("the Kotlin constant pattern only knows decimal digits again", MUTATIONS_SRC,
     '    r"(?m)^(?P<head>[^\\S\\n]*(?:public|private|internal)?\\s*const\\s+val\\s+\\w+(?:\\s*:\\s*\\w+)?\\s*=\\s*)"\n    r"(?P<value>\\"(?:\\\\.|[^\\"\\\\])*\\"|-?(?:0[xXbB][0-9a-fA-F_]+|\\d[\\d_]*)[lLuUfFdD]?)"',
     '    r"(?m)^(?P<head>[^\\S\\n]*(?:public|private|internal)?\\s*const\\s+val\\s+\\w+(?:\\s*:\\s*\\w+)?\\s*=\\s*)"\n    r"(?P<value>\\"(?:\\\\.|[^\\"\\\\])*\\"|-?\\d+)"', mutations_suite,
     "no fragment of the binary literal survives"),
    # The `pool/v1` generators, one guard each. Each reintroduces a defect class the default
    # generators already paid for, or one that would edit something the family excludes.
    ("the void-return edit goes braceless", POOL_MUTATIONS,
     '    _write(path, _entry(text, match, ("if (true) {", "    " + statement, "}")))',
     '    _write(path, _entry(text, match, ("if (true) " + statement,)))', mutations_suite,
     "one return at its entry, braced on its own lines"),
    ("a constructor is drawn as a method for throw-entry", POOL_MUTATIONS,
     'if m.group("type") not in _JAVA_NOT_A_TYPE and m.group("name") not in _JAVA_NOT_A_TYPE]',
     'if True]', mutations_suite,
     "Shapes.java yields no throw-entry target"),
    ("override-add adds equals to a class with no hashCode", POOL_MUTATIONS,
     "        for name, declared, lines in OVERRIDES[extension]:",
     "        for name, declared, lines in reversed(OVERRIDES[extension]):", mutations_suite,
     "hashCode is added before equals"),
    ("member-delete leaves the deleted method's Javadoc dangling", POOL_MUTATIONS,
     '        found.append((_with_leading_comment(text, start), end, match.group("name")))',
     '        found.append((start, end, match.group("name")))', mutations_suite,
     "it is gone whole, with its Javadoc"),
    ("a project that names no sources yields no targets in silence again", TARGET_ORDERING,
     '    if not project.get("sources"):', '    if False:', python_suite,
     "the refusal named neither the key nor the project"),
    ("a narrowed row inherits a force kind", PY_SRC,
     '"full_run_kind": notes.get("full-run-kind"),',
     '"full_run_kind": notes.get("full-run-kind") or "map-unusable",', python_suite,
     "a narrowed row carries a force kind"),
    ("record/arm disagreement stops being flagged", PY_SRC,
     '"decision_matches_arm": (len(included) == selected_distinct) if narrowed else None,',
     '"decision_matches_arm": True if narrowed else None,', python_suite,
     "one included test against nine that ran was not flagged as a disagreement"),
    ("a forced row compares discovery against execution again", PY_SRC,
     '"decision_matches_arm": (len(included) == selected_distinct) if narrowed else None,',
     '"decision_matches_arm": len(included) == selected_distinct,', python_suite,
     "a forced row compared discovery against execution"),
    ("decision_included stops being recorded", PY_SRC,
     '"decision_included": len(included),', '"decision_included": None,', python_suite,
     "the selector's own count"),
    ("the third capture opener is dropped again (the real defect)", PY_SRC,
     '    "narrowing, so nothing is instrumented and the map is left alone",\n', "", python_suite,
     "which no opener matches"),

    # -- the configuration-work guards --------------------------------------------------------
    ("git is asked once per Test task again (the memo stops memoising)", BUILD_MEMO,
     "        instances.computeIfAbsent(key) { create() }",
     "        create()", guard_suite, "the git command set does not grow"),
    ("an eighth git command joins the hoisted path", CHANGE_DETECTION,
     '        mergeBase(git, "@{upstream}")?.let {',
     '        git.run(listOf("log", "-1"))\n'
     '        mergeBase(git, "@{upstream}")?.let {', guard_suite,
     "the git command set does not grow"),
    ("the scope is derived once per Test task again", JACOCO_SCOPING,
     "        return if (buildMemo == null) compute() else buildMemo.value(SCOPE_KEY + project.rootDir.path, compute)",
     "        return compute()", guard_suite, "the git command set does not grow"),
    ("the cross-project walk goes back to once per classpathFacts call", PROJECT_FACTS,
     "    return if (memo == null) compute() else memo.value(YoriwakePlugin.FACTS_KEY + project.rootDir.path, compute)",
     "    return compute()", guard_suite, "the git command set does not grow"),
    # Hashed once per `Test` task, the untracked and ignored tree kept a build with a large
    # node_modules and hundreds of test tasks configuring for over ten minutes.
    ("the working tree is hashed once per Test task again", TEST_TASK_WIRING,
     '            m.provider(YoriwakePlugin.CAPTURE_SNAPSHOT_KEY + rootDir.path + "\\u0000" + start.path) {',
     '            m.provider(YoriwakePlugin.CAPTURE_SNAPSHOT_KEY + rootDir.path + "\\u0000" + mapDir.path) {',
     guard_suite, "a capture hashes the working tree once"),
    # Named for what each actually breaks. The first was labelled "encoded as not asked again",
    # which is not what removing this branch does -- it reclassifies a refusal as an ordinary forced
    # run, which is a different defect and the one the test catches.
    ("a refusal is counted as an ordinary forced run", SWEEP_SRC,
     '        elif outcome == "full-run" and row.get("full_run_kind") == "daemon-refused":',
     '        elif False:', sweep_suite,
     "a kindless daemon refusal was not counted as refused"),
    ("a row in no bucket stops being named", SWEEP_SRC,
     '            classified["unclassified"].append(row)',
     '            pass', sweep_suite,
     "the unclassified row was not counted"),
    # And the sum itself, which neither of the two above touches: `classification_sums` is computed
    # from the three buckets against the answered population and never reads `unclassified`.
    ("the three-way sum stops being checked", SWEEP_SRC,
     '        "classification_sums": (\n'
     '            len(classified["narrowed"]) + len(classified["forced"]) + len(classified["refused"])\n'
     '            + len(classified["requested"]) == len(answered)\n'
     '        ),',
     '        "classification_sums": True,', sweep_suite,
     "a row in no bucket was reported as a corpus that adds up"),
    # The filter branch. Note what is NOT here: nulling `daemonRefusal()` in the decide() call
    # alone changes nothing observable, because this branch forces before the decision is consulted.
    # The two are deliberate defence in depth and no single mutation can expose the second; that is
    # said in SelectionFilter rather than dressed up as a guard here.
    ("the refused run's own rows stop naming the refusal", SELECTION_FILTER,
     '            record(descriptor, Verdict.DAEMON_REFUSED);',
     '            record(descriptor, Verdict.SELECTION_NOT_REQUESTED);',
     functional_suite, "a run the daemon refused is a refusal in the record"),
    # -- the constant guard's runtime-escape branch ---------------------------------------------
    #
    # A change to shipped selection logic, so each of its three halves gets a mutation rather than
    # the rule getting one. The first two fail in the direction that SKIPS a test; the third is the
    # cost half, and it is the one that brought back armeria's 698 tests the last time it was wrong.
    ("a private constant written into a field goes back to being exempt", RECORDABILITY,
     "        val carriable = declared.filterNot { it.isSerialVersionUid }.mapTo(mutableSetOf()) { it.value }\n"
     "        if (carriable.isEmpty()) {",
     "        val carriable = mutableSetOf<Any>()\n"
     "        if (carriable.isEmpty()) {", unit_suite,
     "cached into a field escapes at runtime"),
    # The fourth escape route, one indirection from a measured miss. Clearing the tracked operand on
    # a call is what made `private final Integer x =
    # CONST` exempt while `private final int x = CONST` forced.
    ("a call between the constant load and the field write hides the escape again", RECORDABILITY,
     "            override fun visitMethodInsn(\n"
     "                opcode: Int,\n"
     "                owner: String,\n"
     "                name: String,\n"
     "                descriptor: String,\n"
     "                isInterface: Boolean,\n"
     "            ) {\n"
     "                // Deliberately NOT cleared.\n"
     "            }",
     "            override fun visitMethodInsn(\n"
     "                opcode: Int,\n"
     "                owner: String,\n"
     "                name: String,\n"
     "                descriptor: String,\n"
     "                isInterface: Boolean,\n"
     "            ) {\n"
     "                pushed = null\n"
     "            }", unit_suite,
     "a call between the load and the write does NOT hide the escape"),
    ("a conditional field initialiser hides the escape again", RECORDABILITY,
     "            override fun visitLabel(label: org.objectweb.asm.Label) {\n"
     "                // Deliberately NOT cleared.\n"
     "            }",
     "            override fun visitLabel(label: org.objectweb.asm.Label) {\n"
     "                pushed = null\n"
     "            }", unit_suite,
     "control flow between the load and the write does NOT hide the escape"),
    ("a jump between the constant load and the field write hides the escape again", RECORDABILITY,
     "            override fun visitJumpInsn(opcode: Int, label: org.objectweb.asm.Label) {\n"
     "                // Deliberately NOT cleared.\n"
     "            }",
     "            override fun visitJumpInsn(opcode: Int, label: org.objectweb.asm.Label) {\n"
     "                pushed = null\n"
     "            }", unit_suite,
     "control flow between the load and the write does NOT hide the escape"),
    ("a class whose instructions could not be walked is exempted rather than forced", RECORDABILITY,
     "        }.getOrElse { true }",
     "        }.getOrElse { false }", unit_suite,
     "cannot be read forces rather than exempting"),
    ("a constant written into a static field stops counting as an escape", RECORDABILITY,
     "                if ((opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC) && pushed in values) {",
     "                if (opcode == Opcodes.PUTFIELD && pushed in values) {", unit_suite,
     "a constant written into a STATIC field is detected"),
    ("serialVersionUID loses its carve-out and collides with a same-valued field", RECORDABILITY,
     "        val carriable = declared.filterNot { it.isSerialVersionUid }.mapTo(mutableSetOf()) { it.value }",
     "        val carriable = declared.mapTo(mutableSetOf()) { it.value }", unit_suite,
     "serialVersionUID beside a field written with the same literal"),
    # -- a parameterised container reported as a test, measured on gradle ------------------------
    #
    # Four failing tests were skipped because a Spock data-driven feature carries a coverage record
    # of its own, describing none of the work its iterations did. Both halves get a mutation: the
    # rule, and the filter's use of it. Each fails in the direction that SKIPS a test.
    ("a descriptor that says it is a test is judged on its own record alone again", SELECTOR,
     "            if (!hasRecordedChildren(knownTestIds, testId)) {\n"
     "                return exact;\n"
     "            }\n"
     "            return subtreeReason(testId);",
     "            return exact;", agent_suite,
     "a parameterised feature whose iterations reach the change is not skipped"),
    ("the subtree short-circuit starts changing answers", SELECTOR,
     "            if (!hasRecordedChildren(knownTestIds, testId)) {\n"
     "                return exact;\n"
     "            }\n"
     "            return subtreeReason(testId);",
     "            if (hasRecordedChildren(knownTestIds, testId)) {\n"
     "                return exact;\n"
     "            }\n"
     "            return subtreeReason(testId);", agent_suite,
     "a parameterised feature whose iterations reach the change is not skipped"),
    # CLASS GRANULARITY. It can only ever INCLUDE, so it cannot lose a failure --
    # what it can do is become the default nobody chose, which is a narrowing change for every
    # adopter made by a one-word edit.
    # A declared dependency is one coverage cannot see: a changed path a test's tag or a task's
    # dependsOn matches must run its declarers, or the declaration protects nothing.
    ("a test's declared dependency no longer selects it", SELECTION_FILTER,
     "        if (declaresChangedPath(descriptor)) {",
     "        if (false) {",
     agent_suite, "a test whose declared dependency matches a changed path is selected"),
    ("a task's declared dependency no longer runs it in full", SELECTING_STEP,
     "        if (declaredHit != null && !widening.forces && !noMap) {",
     "        if (false && declaredHit != null && !widening.forces && !noMap) {",
     functional_suite, "a path the build declares for a task runs that task in full"),
    # A changed path reaches the test JVM in a comma-joined list, so a comma in its name must be
    # escaped there and undone before a declared glob is matched against it.
    ("changed paths reach the test JVM unescaped", SELECTING_STEP,
     "                CHANGED_PATHS_PROPERTY to paths.map(PathIgnore::escape),",
     "                CHANGED_PATHS_PROPERTY to paths,",
     functional_suite, "a test that declares a dependency runs when a file with a comma in its name changes"),
    ("declared dependencies match changed paths still escaped", SELECTION_FILTER,
     "                    if (!path.isEmpty() && PathGlob.matches(resolved, FilterRule.unescape(path))) {",
     "                    if (!path.isEmpty() && PathGlob.matches(resolved, path)) {",
     agent_suite, "a changed path with a comma or a percent in its name matches a declared dependency"),
    ("a handed-over verdict narrows though the last look was never handed it", SELECTING_STEP,
     "            if (handedOver || (verdict != ClasspathFilesVerdict.Unchanged && verdict !is ClasspathFilesVerdict.Handed)) verdict",
     "            if (handedOver || verdict != ClasspathFilesVerdict.Unchanged) verdict",
     functional_suite, "a generated resource that changed runs everything when the last look cannot be handed it"),
    ("a moved classpath file reaches the test JVM unescaped", SELECTING_STEP,
     "                MOVED_FILES_PROPERTY to if (widening.forces) emptyList() else widening.movedFiles.map(PathIgnore::escape),",
     "                MOVED_FILES_PROPERTY to if (widening.forces) emptyList() else widening.movedFiles,",
     functional_suite, "a generated resource with a comma in its name runs the test that reads it"),
    ("a moved classpath file is read back still escaped", FILTER_RULE,
     "                values.add(unescape(item));",
     "                values.add(item);",
     agent_suite, "the moved files come from the file with commas, percents and spaces restored"),
    # TestNG runs no test once one depends on a test it was not given: the build fails.
    ("a TestNG test is left out though one that runs depends on it", SELECTION_FILTER,
     "        if (!verdict.included() && isDependedOn(descriptor)) {",
     "        if (false) {",
     agent_suite, "a reached TestNG test keeps the tests it depends on, by method and group, in any class"),
    ("a complement run leaves out what its TestNG tests depend on", SELECTION_FILTER,
     "            if (isDependedOn(descriptor)) {",
     "            if (false) {",
     agent_suite, "a complement run runs again what its TestNG tests depend on"),
    ("a TestNG test left out in one discovery stays out for one that needs it", SELECTION_FILTER,
     "                    && (earlier.included() || !isDependedOn(descriptor))\n", "",
     agent_suite, "a TestNG test left out in one discovery runs in the next one that needs it"),
    ("a TestNG test kept for its class brings nothing it depends on", SELECTION_FILTER,
     "                || run.classGranularity() && anySiblingSelects(test, current);",
     "                ;",
     agent_suite, "a TestNG test kept for its class keeps what it depends on"),
    ("what a TestNG test's dependency depends on is left out", TESTNG_TESTS,
     "                if (method.dependsOnAny() && seen.add(method)) {",
     "                if (false) {",
     agent_suite, "a reached TestNG test keeps the tests it depends on, by method and group, in any class"),
    ("a TestNG method its class overrides is not found", TESTNG_TESTS,
     "            found = matching(here, dependent, tests, true);",
     "            found = new ArrayList<>();",
     agent_suite, "an inherited TestNG test keeps what it depends on in its own class"),
    ("a TestNG test the build leaves out keeps the tests it depends on", TESTNG_TESTS,
     "        tests.keySet().removeIf(RequestFilters::exclude);\n", "",
     agent_suite, "a TestNG test the build leaves out keeps none, and stays out for one that depends on it"),
    # Heard by the agent's own TestNG listener during the engine's dry run. Without it, unknown.
    ("TestNG tests narrow though what they depend on is unknown", TESTNG_TESTS,
     "            return declared && tests.keySet().stream().anyMatch(runs) ? null : new HashSet<>();",
     "            return new HashSet<>();",
     agent_suite, "where TestNG's listener heard nothing, a declared dependency runs all of its tests once one runs"),
    ("the listener stops hearing what TestNG's tests depend on", TESTNG_EVENTS,
     "            for (ITestNGMethod method : context.getAllTestMethods()) {",
     "            for (ITestNGMethod method : new ITestNGMethod[0]) {",
     agent_suite, "a reached TestNG test that depends on nothing keeps no other"),
    ("a TestNG method named in another class hides behind the dependent's own of that name", TESTNG_TESTS,
     "                found.addAll(matching(name, dependent, tests, false));\n", "",
     agent_suite, "a TestNG test keeps the method it names in another class though its own class has one of that name"),
    ("a listener that gives TestNG tests dependencies as they run is not looked for", TESTNG_TESTS,
     "        boolean transformed = transformedBy(\"setDependsOn\") || declared && transformedBy(\"setGroups\");",
     "        boolean transformed = false;",
     agent_suite, "a listener the engine loads only to run the tests, one that sets dependencies, runs all of them"),
    ("the console does not say that TestNG's dependencies are unknown", TESTNG_TESTS,
     "        return settledEngine != null && needed == null;",
     "        return false;",
     agent_suite, "where TestNG's listener heard nothing, a declared dependency runs all of its tests once one runs"),
    ("one TestNG engine's answers serve the next one's tests", TESTNG_TESTS,
     "        if (engine != settledEngine) {",
     "        if (settledEngine == null) {",
     agent_suite, "each Platform Suite's TestNG tests are settled apart"),
    ("a percent in a changed path reaches the test JVM unescaped", PATH_IGNORE,
     '    fun escape(value: String) = value.replace("%", "%25").replace(",", "%2C")',
     '    fun escape(value: String) = value.replace(",", "%2C")',
     unit_suite, "a change-set item escapes a comma and a percent, and the test JVM reads back the path"),
    ("a double star in a declared dependency matches exactly one directory", PATH_GLOB,
     "            for (int next = s; next <= segments.length; next++) {",
     "            for (int next = s + 1; next <= Math.min(s + 1, segments.length); next++) {",
     agent_suite, "a star stays within a directory, a double star crosses any number"),
    ("class granularity becomes the default nobody asked for", SELECTION_RUN,
     'Boolean.parseBoolean(HostBuild.current().property(CLASS_GRANULARITY_PROPERTY))',
     '!"false".equals(HostBuild.current().property(CLASS_GRANULARITY_PROPERTY))',
     agent_suite, "without the flag the same test is still excluded"),
    # And the nested-class specification, which is the half a reader would get wrong: rounding to
    # the INNERMOST class leaves the enclosing class's other tests skipped, which is the shared
    # static state that actually breaks them.
    ("class granularity rounds to the innermost class instead of the outermost", SELECTION_FILTER,
     '            if (TestClassIds.scopeOf(at.getUniqueId().toString()) != null) {',
     '            if (found == null && TestClassIds.scopeOf(at.getUniqueId().toString()) != null) {',
     agent_suite, "rounding is to the outermost class, so a nested sibling is included"),
    # A parameterized test or a test factory is a container whose tests appear only as it runs, so it is
    # judged itself. A container that lists its tests is judged by them: the map may hold others.
    ("a selected parameterized test or test factory keeps no class", SELECTION_FILTER,
     "        if ((at.isTest() || at.getChildren().isEmpty())",
     "        if (at.isTest()",
     agent_suite, "class granularity includes a skipped test beside a selected container of each kind"),
    ("a class is rounded up for a test it no longer has", SELECTION_FILTER,
     "        if ((at.isTest() || at.getChildren().isEmpty())",
     "        if (true",
     agent_suite, "class granularity asks a class's listed tests, not one the map still holds"),
    # A retry's filter takes a selected sibling off the tree before the failed test is judged, so the
    # class is answered as JUnit visits it, before its tests, or the failed test never runs again.
    ("a class is rounded up only from the tests a retry left in it", SELECTION_FILTER,
     "        if (run.classGranularity()) {",
     "        if (false) {",
     agent_suite, "class granularity runs a failed test again after its selected sibling left the tree"),
    ("a class is rounded up only from the tests another filter left in it", SELECTION_FILTER,
     "        if (run.classGranularity()) {",
     "        if (run.classGranularity() && !judgedThroughChildren(descriptor)) {",
     agent_suite, "class granularity runs a failed test again though another filter drops its selected sibling first"),
    # Surefire discovers a class it runs twice in one JVM. Judged again, each test would have two
    # rows and count twice.
    ("a test discovered again is judged and recorded again", SELECTION_FILTER,
     "            if (earlier != null && (earlier.included() || !judgedThroughChildren(descriptor))",
     "            if (false",
     agent_suite, "a test discovered twice is judged and recorded once"),
    # ...but an exclusion given to a container alone must not drop children a later pass finds in it.
    ("a container's earlier exclusion drops the children found later", SELECTION_FILTER,
     "            if (earlier != null && (earlier.included() || !judgedThroughChildren(descriptor))",
     "            if (earlier != null",
     agent_suite, "a container left out as a leaf is kept once it is discovered with children"),
    ("the filter stops asking the container-aware rule", FILTER_RULE,
     "        return isTest ? decision.reasonForTest(id) : decision.subtreeReason(id);",
     "        return isTest ? decision.reasonFor(id) : decision.subtreeReason(id);", agent_suite,
     "a parameterised test whose iterations reach the change is included"),
    ("an unknown change set stops resolving the classpath", CLASSPATH_FACTS,
     "        if (changedPaths == null ||\n"
     "            reachesOutsideModule(ownDir, ownPath, changedPaths, facts.moduleDirs)\n"
     "        ) {",
     "        if (reachesOutsideModule(ownDir, ownPath, changedPaths.orEmpty(), facts.moduleDirs)) {",
     unit_suite, "an unknown change set resolves the classpath"),
    ("the audit stops seeing a git failure from a later project", AUDIT_TASK,
     "        val gitUnavailable = gitFailed.getOrElse(false)",
     "                val gitUnavailable = false", functional_suite,
     "a build whose git cannot answer says so in its audit"),
    # THE LIMIT THAT USED TO FAIL A GUEST BUILD, in both directions. The first restores the throw;
    # the second is the one that matters, because a decline which stops selecting and keeps
    # capturing trades a loud failure for a blended map that outlives the run and is believed by
    # every later one.
    ("in-JVM parallelism fails the build again instead of declining", TEST_TASK_WIRING,
     "            source ?: return@doFirst\n",
     "            check(source == null) { \"in-JVM parallelism\" }\n            if (source == null) return@doFirst\n",
     functional_suite, "in-JVM parallel execution is declined"),
    ("capture proceeds under the parallelism decline, so the map can be blended", TEST_TASK_WIRING,
     '            test.systemProperty(RECORDS_DIR_PROPERTY, "")\n'
     "            runCatching {\n"
     "                JacocoScoping.switchOff(test, jacoco)",
     "            runCatching {\n"
     "                jacoco?.isEnabled = true",
     # The agent's own read-back now keeps the map whole too; the host's JaCoCo left on is what shows.
     functional_suite, "a run declined over in-JVM parallelism leaves no host file"),
    # The unpack, back inside configuration. Every first build after an install then configures
    # twice, which is invisible in a build log and costs every two-arm cache measurement a third arm.
    ("the agent is unpacked during configuration again", TEST_TASK_WIRING,
     "        val agent = AgentJar.locationUnder(project.cacheDir())",
     "        val agent = AgentJar.extractTo(File(project.cacheDir(), AgentJar.DIRECTORY))!!",
     functional_suite, "reuses its configuration-cache entry"),
    # The jar is an input Gradle reads before the task's first action: put in place by an action alone, it
    # is new to a fresh checkout's second build, and that build runs every test again.
    ("the agent is put in place only by an action of the test task", TEST_TASK_WIRING,
     "        test.onlyIf(\"yoriwake's agent is in place\") {\n"
     "            AgentJar.extractTo(agent.parentFile)\n"
     "            true\n"
     "        }\n",
     "",
     functional_suite, "the second identical build of a fresh checkout runs no test task"),
    # A result from the build cache brings no map: a CI job that starts without one would record none, and
    # every selecting run after it would run every test.
    ("a recording with no map is answered from the build cache", TEST_TASK_WIRING,
     "        test.outputs.upToDateWhen { (mapInPlace(mapDir) ?: (Audit.TaskFacts.read(mapDir).recorded == true)) || recordsNothing(it as Test) }\n",
     "",
     functional_suite, "a recording with no map in place runs whatever the build cache holds, one with a map takes its result"),
    ("a task declined over parallel execution runs again on every build", TEST_TASK_WIRING,
     "        test.outputs.upToDateWhen { (mapInPlace(mapDir) ?: (Audit.TaskFacts.read(mapDir).recorded == true)) || recordsNothing(it as Test) }\n",
     "        test.outputs.upToDateWhen { mapInPlace(mapDir) ?: (Audit.TaskFacts.read(mapDir).recorded == true) }\n",
     functional_suite, "a task that records nothing over parallel execution is up to date and from the build cache as before"),
    ("a run that left no map by the way it started stands for a recording", TEST_TASK_WIRING,
     "                recorded = recordsNothing?.let { !it(task) },\n",
     "                recorded = true,\n",
     functional_suite, "a run of some tests is answered from the build cache with no map, and the whole suite after it records"),
    ("an agent already in place is taken without looking at its bytes", AGENT_JAR,
     "        if (!target.isFile || target.length() != bytes.size.toLong() || !target.readBytes().contentEquals(bytes)) {",
     "        if (!target.isFile) {",
     functional_suite, "an agent that is gone or another version's is put back without running a test"),
    ("a build that replaced the test task's conditions starts its tests without the agent", TEST_TASK_WIRING,
     "            // Again, for a build that replaced the task's conditions since.\n"
     "            AgentJar.extractTo(agent.parentFile)\n",
     "",
     functional_suite, "a build that replaces the test task's conditions still starts its tests with the agent"),
    ("the agent is rewritten on every extraction", AGENT_JAR,
     "        if (!target.isFile || target.length() != bytes.size.toLong() || !target.readBytes().contentEquals(bytes)) {",
     "        if (true) {",
     unit_suite, "the same bytes leave the agent untouched"),
    ("only the build's own user can read the agent", REPLACE_WHOLE,
     '    val partial = File(target.parentFile, "${target.name}.${UUID.randomUUID()}.part").toPath()\n',
     '    val partial = Files.createTempFile(target.parentFile.toPath(), target.name, UUID.randomUUID().toString())\n',
     unit_suite, "the agent is as readable as any file the build writes"),
    # Two builds of one checkout may both find no jar; on Windows the second cannot replace the one the
    # first one's test JVM has open.
    ("a jar another build put in place first fails the build", REPLACE_WHOLE,
     "        if (target.isFile && target.readBytes().contentEquals(bytes)) return\n",
     "",
     unit_suite, "a file that cannot be replaced is taken when it holds the bytes by then, and named when it does not"),
    # The test tasks of a build look at one jar side by side, each module's with its own copy of the plugin
    # when the projects declare it themselves; on Windows one that reads it while another moves it fails.
    ("the lock on a shared jar is each copy of the plugin's own", REPLACE_WHOLE,
     "            return synchronized(lock) { step() }\n",
     "            return synchronized(AgentJar) { step() }\n",
     unit_suite, "threads of two copies of the plugin look at one jar and replace it one at a time"),
    ("a shared jar that cannot be read or replaced fails the build at once", REPLACE_WHOLE,
     "        if (now - since >= patienceMillis * 1_000_000) throw failure\n",
     "        if (now - since >= 0) throw failure\n",
     unit_suite, "a read or a move that fails is tried again until the time is up, and then fails as the last one did"),
    ("the agent is written over the file a test JVM may have open", AGENT_JAR,
     "            replaceWhole(target, bytes)\n",
     "            target.parentFile.mkdirs()\n            target.writeBytes(bytes)\n",
     unit_suite, "another version's agent is replaced whole, so a test JVM that opened it keeps what it opened"),
    ("the Isolated Projects decline stops firing", YORIWAKE_PLUGIN,
     "        if (declineIsolatedProjects(project, extension)) {\n            return\n        }\n",
     "", functional_suite, "Isolated Projects gets a named decline"),
    # The Gradle floor. Below 8.14 API the plugin reads is missing and the failure is swallowed into
    # an empty set of declared modules, which drops a sibling module's changes: a skip.
    ("the Gradle version decline stops firing", YORIWAKE_PLUGIN,
     "        if (declineOldGradle(project, extension)) {\n            return\n        }\n",
     "", functional_suite, "older than 8_14 gets a named decline"),
    # The ordering, which is the whole fix. A decline decided in this project's own afterEvaluate
    # races a host that applies `java` in one of its own, and the loser is the audit: the refusal is
    # baked into a task the real configuration then finds already registered.
    ("the no-host-plugin decline goes back to racing the host's own afterEvaluate", YORIWAKE_PLUGIN,
     "        project.gradle.projectsEvaluated { declareNoHostPluginDecline(project, configured, extension) }",
     "        project.afterEvaluate { declareNoHostPluginDecline(project, configured, extension) }",
     functional_suite, "applies java from its own afterEvaluate"),
    ("a build with no host plugin goes back to saying nothing", YORIWAKE_PLUGIN,
     "        declineWhenNoHostPlugin(project, configured, extension)\n", "",
     functional_suite, "no host plugin is declined by name"),
    ("records from another schema version are merged again", COVERAGE_DECODER,
     "        refuseForeignWorkers(workers)\n\n", "", decoder_suite,
     "records left by another version of the agent are refused"),
    ("map health goes back to measuring only what this run captured", COVERAGE_DECODER,
     "            mapUnattributable = mapTestRecords.count { line ->\n"
     "                val parts = line.split('\t')\n"
     "                parts.size >= 4 && parts[2].isBlank()\n"
     "            },\n"
     "            mapTests = mapTestRecords.size,",
     "            mapUnattributable = unattributable,\n"
     "            mapTests = captured.size,", decoder_suite,
     "map health is measured over the whole map"),
    ("a disabled jacoco extension is configured as though it worked", JACOCO_SCOPING,
     "        if (!jacoco.isEnabled) {", "        if (false) {", functional_suite,
     "jacoco extension is switched off is declined before the run"),
    # Gradle's own cleanup does not run for an agent yoriwake turned off, but with the configuration
    # cache on, where it keeps the value it was stored with: only a build without it shows the rule gone.
    ("a run yoriwake does not instrument keeps an earlier run's execution file", JACOCO_SCOPING,
     "        runCatching { Files.deleteIfExists(left.toPath()) }",
     "        runCatching { left.toPath() }", functional_suite,
     "a narrowed run nothing instruments deletes the execution file an earlier run left"),
    ("a selecting run turns the agent off and keeps an earlier run's execution file", SELECTION_WIRING,
     "            JacocoScoping.switchOff(test, jacoco)",
     "            jacoco?.isEnabled = false", functional_suite,
     "a narrowed run nothing instruments deletes the execution file an earlier run left"),
    ("a suite kept parallel turns the agent off and keeps an earlier run's execution file", TEST_TASK_WIRING,
     "        runCatching { JacocoScoping.switchOff(test, jacoco) }",
     "        runCatching { jacoco?.isEnabled = false }", functional_suite,
     "a suite kept parallel deletes the execution file an earlier run left"),
    ("an execution file goes before the build's own actions can copy it", JACOCO_SCOPING,
     "        test.addTestListener(DeleteLeftExecutionFile(test, jacoco))",
     "        jacoco.destinationFile?.delete()", functional_suite,
     "a build's own action still finds the execution file, and may move it"),
    ("an execution file goes even though the build itself turned JaCoCo off", JACOCO_SCOPING,
     "        if (jacoco?.isEnabled != true) return\n",
     "        if (jacoco == null) return\n", functional_suite,
     "an agent the build turned off for the run keeps the execution file"),
    ("a file an agent does not write is deleted with it", JACOCO_SCOPING,
     "suite.parent != null || jacoco.output != JacocoTaskExtension.Output.FILE",
     "suite.parent != null", unit_suite,
     "an agent that writes no file keeps the execution file"),
    ("the map location goes back to reading rootProject", TEST_TASK_WIRING,
     '    gradle.startParameter.projectCacheDir ?: File(rootDir, ".gradle")',
     '    gradle.startParameter.projectCacheDir ?: rootProject.file(".gradle")',
     functional_suite, "Isolated Projects gets a named decline"),
    ("the audit recognises one decline token again, not every kind", AUDIT_COMPUTE,
     "        val declined = blockers.any { it.token in DECLINED_TOKENS }",
     '        val declined = blockers.any { it.token == "scope-not-applied" }',
     functional_suite, "Isolated Projects gets a named decline"),
    ("a project file may carry its own qualification verdict again", CAFFEINE_PROJECT,
     "# The qualification verdict for this project lives",
     "# NOT QUALIFIED.\n# The qualification verdict for this project lives",
     qualify_suite,
     "states a qualification verdict"),
    # The Python side of the same rule. `recordedTime` had no reader here at all, and the
    # three answers it distinguishes -- a number, a map that records no durations, and a payload
    # written before the field existed -- collapse into a plausible zero with one edit.
    ("a map that records no durations reports zero seconds to the corpus", QUALIFY_SRC,
     '        return {"recorded_seconds": "unknown", "recorded_workers": "unknown"}',
     '        return {"recorded_seconds": 0, "recorded_workers": 1}',
     qualify_suite,
     "recorded_seconds read as 0, expected 'unknown'"),
    ("a Maven build that fails after its tests, none failing, qualifies", QUALIFY_SRC,
     "    if not failures and maven_build.build_failed(log):",
     "    if False:",
     qualify_suite,
     "a build that failed after its tests, none failing, qualified"),
    ("a refused merge stops being a blocker, so a map that stopped updating looks healthy", AUDIT_COMPUTE,
     "    facts.decodeRefused?.let { reason ->", "    (null as String?)?.let { reason ->",
     unit_suite, "a refused merge is its own blocker"),
    ("the same test id is summed once per record again, so a retry counts twice", AUDIT_COMPUTE,
     "                    if (timedById.containsKey(id)) duplicatedIds += id\n"
     "                    timedById[id] = maxOf(nanos, timedById[id] ?: 0L)",
     "                    if (timedById.containsKey(id)) duplicatedIds += id\n"
     "                    timedById[id] = (timedById[id] ?: 0L) + nanos",
     unit_suite, "a test id recorded twice contributes one duration"),
    ("the audit's headline names a native library however few tests it keeps running", AUDIT_COMPUTE,
     "widening.nativeLibraries.filter { it.tests.toDouble() / widening.tests >= NATIVE_HEADLINE_SHARE }",
     "widening.nativeLibraries",
     unit_suite, "the headline names a native library that keeps a tenth of the suite running, and none below it"),
    ("a native library extracted under a random name is one library per JVM", AUDIT_COMPUTE,
     '    return file.replace(EXTRACTED_NAME, "*") to loader',
     "    return file to loader",
     unit_suite, "a native library extracted under a random name counts as one over the JVMs that loaded it"),
    ("any outcome that is not NONE is a test again, duration and all", AUDIT_COMPUTE,
     "        if (parts[OUTCOME] !in TEST_OUTCOMES && parts[OUTCOME] !in NON_TEST_OUTCOMES) {",
     "            if (false) {",
     unit_suite, "a record whose outcome is not an outcome is malformed"),
    # The statement, not the arithmetic. `meanShare` counts tests rather than seconds, so break-even
    # assumes the selected tests are of average length -- true of no suite with a few long
    # integration tests. The assumption is only honest where the number is, and a line that loses it
    # reads as a measurement.
    ("the break-even line stops saying it counts tests rather than seconds", PAYBACK,
     '"than seconds -- so it assumes the tests a change selects are of average length, " +',
     '"than seconds. " +',
     unit_suite, "the assumption about test length sits in the line that makes it"),
    # The build-wide payback aggregate had no mutation at all: nine tests and nothing proving any
    # of them could fail. Its failure mode is going QUIET -- an aggregate that reads nothing prints
    # a refusal, which looks exactly like a build nobody has audited yet.
    ("the build-wide aggregate reads no task records and refuses instead", PAYBACK,
     "        val dirs = mapRoot.listFiles()?.filter(File::isDirectory).orEmpty().sortedBy { it.name }",
     "        val dirs = emptyList<File>()", unit_suite,
     "a task record round-trips through the file a sibling audit reads"),
    # The weighting is the whole of the unit: without it the aggregate answers best-case, which is
    # the one thing it exists not to do.
    ("the aggregate stops weighting the saving by the forced-run share", PAYBACK,
     "        val expected = (saved * (1.0 - share)).toLong()",
     "        val expected = saved", unit_suite,
     "the aggregate moves when the forced-run share moves"),
    # And the refusal that keeps an unweighted figure from being published at all.
    ("an unsupplied forced-run share is defaulted instead of refused", PAYBACK,
     "        val share = forcedShare?.let {", "        val share = (forcedShare ?: \"0.0\").let {",
     unit_suite, "a project whose forced-run share is unknown reports no net figure"),
    # A torn or unreadable record read as a task that never ran, which shrinks the denominator.
    ("an unreadable task record goes back to being dropped", PAYBACK,
     '                    dir.name, missing = "its record names no task, so it was written mid-run",',
     "                    dir.name, missing = null,", unit_suite,
     "an unreadable task record is a refusal, not a task that never ran"),
    # The per-row attribution stamp. Written per instrument version it labelled two quantities the
    # same, which is what put the retracted summing formula in a published column unmarked.
    ("the attribution stamp goes back to one label for every row", CONFIG_COST,
     "        attribution = SUMMED_PARTS_ATTRIBUTION if attributed is not None else NO_TIMERS",
     "        attribution = \"containing-timer\"", config_cost_suite,
     "a row with no containing timer was stamped"),
    # The instrument that re-took a published table. Reverting this made every row read 2x high and
    # the residual go negative, and nothing in this harness pointed at the file.
    ("the configure-cost total goes back to summing a timer with the timers inside it", CONFIG_COST,
     "    attributed = mechanisms.get(CONTAINING_TIMER)\n",
     "    attributed = None\n",
     config_cost_suite,
     "the container was summed with its contents"),
    ("a map with no durations reports zero seconds instead of unknown", PAYBACK,
     "        if (timedRecords == 0) return null",
     "        if (false) return null", unit_suite,
     "a map whose records carry no duration says so"),
    ("an unknown worker count is assumed to be one", PAYBACK,
     "            workers = workers,",
     "            workers = workers ?: 1,", unit_suite,
     "an unknown worker count is reported as unknown"),
    # The comparison, not a constant. `if (false)` was tried at both sites below and did not
    # compile: the first body reads `instrumented` through a smart cast the constant condition
    # discards, and the second returns before a `cost` the code after it dereferences. A mutation
    # that does not compile proves nothing about the guard it was aimed at, so both are rewritten as
    # defects that do: a flipped comparison, and a refusal that names the wrong missing input.
    ("the payback verdict divides a figure larger than the run it came from", PAYBACK,
     "        if (instrumented != null && wallClockNanos > instrumented * 1_000_000_000L) {",
     "        if (instrumented != null && wallClockNanos < instrumented * 1_000_000_000L) {",
     unit_suite, "recorded time above the observed wall clock is refused"),
    # The refusal names the WRONG missing input, which is the realistic defect: every branch here
    # returns prose, and prose that names the wrong arm sends the reader to run the wrong one.
    ("a missing configure cost is reported as a missing duration", PAYBACK,
     '        if (cost == null) {\n'
     '            return listOf(\n'
     '                "PAYBACK NOT ANSWERED: no configure cost has been measured',
     '        if (cost == null) {\n'
     '            return listOf(\n'
     '                "PAYBACK NOT ANSWERED: this map records no per-test durations',
     unit_suite, "no configure cost refuses by naming that input"),
    ("a real sub-second duration rounds to zero seconds again", PAYBACK,
     "        nanos >= 1_000_000L -> String.format(Locale.ROOT, \"%dms\", nanos / 1_000_000L)\n"
     "        else -> String.format(Locale.ROOT, \"%.2fms\", nanos / 1_000_000.0)",
     "        else -> String.format(Locale.ROOT, \"%.1fs\", nanos / 1_000_000_000.0)", unit_suite,
     "a real duration under a second is never printed as zero"),
    ("the pay verdict is stated in the wrong direction", PAYBACK,
     "            if (savedNanos > costPerBuild) {",
     "            if (savedNanos < costPerBuild) {", unit_suite,
     "a configure cost larger than the saving says selection cannot pay"),
    ("the per-task configure cost truncates to whole milliseconds again", PAYBACK,
     "        val perTestTaskNanos: Long get() = nanos / testTasks.coerceAtLeast(1)",
     "        val perTestTaskNanos: Long get() =\n"
     "            (nanos / 1_000_000L / testTasks.coerceAtLeast(1)) * 1_000_000L", unit_suite,
     "a configure cost under a millisecond per task is not rounded away"),
    # THE FINDING REVIEW CAUGHT, and the guard that stops it coming back. The change set is also the
    # ANCHOR SET for `Selector.isNestedUnder`: a digest-derived name in it can certify a prefix
    # nothing covers and suppress the full run that absence of coverage requires. So digest-derived
    # names reach the selector as a separate set, and this mutation is the union returning on the
    # daemon side; the agent-side half is "changed bytes join the change set the selector anchors on".
    ("digest-derived names go back into the change set the selector anchors on", SELECTION,
     "        (prefixes - accounted + inliners).distinct().sorted(),",
     "        (prefixes - accounted + inliners + digest?.added.orEmpty()).distinct().sorted(),",
     unit_suite, "a digest-derived name never reaches the change set the selector anchors on"),
    # A Kotlin file whose name holds a dot (`Platform.jvm.kt`) compiles to `Platform_jvmKt`. Named
    # by its path, the change matched no class and forced every multiplatform `actual` edit; the
    # SMAP reader must name the file the same way, or the classes that inlined it are never found.
    ("a dotted Kotlin file name maps to its raw path again", CHANGE_DETECTION,
     "        if (path.endsWith(\".kt\")) InlinedSources.kotlinSourcePrefix(fqn) else fqn.replace('/', '.')",
     "        fqn.replace('/', '.')",
     unit_suite, "a dotted Kotlin file name maps to the class Kotlin names it"),
    # A source under a root the build compiles beside `src/<set>/java` (a multi-release overlay)
    # is a class source; without the roots it would force every run, and with a wrong root it
    # would name a class nothing ran.
    ("a source under a further compile root is unmappable again", CHANGE_DETECTION,
     "        val root = compileRoots.map { it.trim('/') }",
     "        val root = emptyList<String>().map { it.trim('/') }",
     unit_suite, "a source under a further compile root is named by its path below that root"),
    # A directory's multi-release variant is loaded through a jar built from it or the versioned
    # directory handed to the test JVM; reading it as carried by nothing would drop its change.
    ("a directory's multi-release class is carried by nothing again", TASK_ARTIFACTS,
     '            val bases = packageDirs(root, "")',
     "            val bases = listOf(root)",
     unit_suite, "a class compiled only into a directory's multi-release folder is known by its binary name"),
    # A class with a base and a variant digests every version: keeping one would read a change to
    # the other as no change.
    ("a multi-release class digests one version only", TASK_ARTIFACTS,
     "            byRelease.values.singleOrNull() ?: Recordability.variantsDigest(byRelease)",
     "            byRelease.values.last()",
     unit_suite, "a class and its multi-release variant digest as one name that a change to either moves"),
    # A changed source is named by the classes compiled from it only when they can be listed; a
    # listing that found nothing would otherwise drop every name the file's text gives.
    ("a file whose classes cannot be listed loses every name", COMPILED_NAMES,
     "            return listed(path, packageName, path.substringAfterLast('/'))?.takeIf { it.isNotEmpty() }",
     "            return listed(path, packageName, path.substringAfterLast('/')) ?: emptyList()",
     unit_suite, "a file whose classes cannot be listed keeps the names its text gives"),
    ("a declared name no compiled class carries is kept", COMPILED_NAMES,
     "            result += classes.filter { carries(it, simple) }",
     "            result += classes.filter { carries(it, simple) }.ifEmpty { listOf(name) }",
     unit_suite, "a typealias no class carries is dropped and the class stays"),
    ("only the first class carrying a declared name is named", COMPILED_NAMES,
     "            result += classes.filter { carries(it, simple) }",
     "            result += classes.filter { carries(it, simple) }.take(1)",
     unit_suite, "a nested name two types share names both"),
    ("a compiled class no name covers goes unnamed", COMPILED_NAMES,
     "            if (result.none { covers(cls, it) }) {",
     "            if (false && result.none { covers(cls, it) }) {",
     unit_suite, "a facade JvmName renames is named"),
    # A Kotlin file whose path name no class carries is still named by that path in its inliners'
    # SMAP; without it the classes that inlined the file are never found.
    ("the inline scan stops asking for dropped path names", SELECTION,
     "    val scan = runCatching { artifacts.classesInlining(prefixes + inlineSources, inlinableSourceChanged) }",
     "    val scan = runCatching { artifacts.classesInlining(prefixes, inlinableSourceChanged) }",
     unit_suite, "a class that inlined a file named by a path no class carries is still found"),
    # A test JVM that read a changed source file touched it by its path name alone.
    ("a path name a test JVM read the source by is dropped", COMPILED_NAMES,
     "                if (pathName in read) byPath[path] = byPath.getValue(path) + pathName",
     "                if (false && pathName in read) byPath[path] = byPath.getValue(path) + pathName",
     unit_suite, "a path name a test JVM read the source file by stays"),
    # Another module's same-named file in the same package compiles to classes with the same
    # `SourceFile`; they must not answer for this one.
    ("a file's classes are listed from every module's output", TASK_ARTIFACTS,
     "        val roots = (directories + testOutputs).filter { it.isDirectory && below(it) }.distinct()",
     "        val roots = (directories + testOutputs).filter { it.isDirectory }.distinct()",
     unit_suite, "a changed file is named by its own module's classes"),
    # A file of constants alone leaves the unmappable paths only as the classes it compiled to.
    ("a code-less file is routed though its classes cannot be listed", COMPILED_NAMES,
     "            val classes = classesOf(path) ?: continue",
     "            val classes = classesOf(path) ?: emptyList()",
     unit_suite, "a file of constants alone whose class is not listed stays unmappable"),
    ("a routed code-less file adds no changed class", COMPILED_NAMES,
     "            byPath[path] = resolved\n",
     "",
     unit_suite, "a file of constants alone whose class is listed is judged as that class"),
    ("a routed Kotlin file counts as Java for the inline scan", COMPILED_NAMES,
     "            inlinable = inlinable || ChangeDetection.inlinable(path)",
     "            inlinable = inlinable || path.endsWith(\".java\")",
     unit_suite, "a Kotlin file the scan reads as code-less is routed as its file class"),
    # A moved Kotlin file's new file class is a class the map never saw; the selector judges it as
    # the file it moved from, whose tests ran this code.
    ("a moved file's names reach the selector as its own", SELECTING_STEP,
     "CHANGED_CLASSES_PROPERTY to changed.map(scoped.change::movedFrom).distinct(),",
     "CHANGED_CLASSES_PROPERTY to changed,",
     functional_suite, "a Kotlin file of top-level functions moved and edited runs the test that called them"),
    ("a moved file's class of its own new name is judged as the old file's", COMPILED_NAMES,
     "pathName in resolved && pathName !in classes && pairable(pathName)) movedNames[pathName] = old",
     "pathName in resolved && pairable(pathName)) movedNames[pathName] = old",
     unit_suite, "a moved file that declares a class of its new name keeps that class's own name"),
    ("a moved file is paired with a path outside the change set", COMPILED_NAMES,
     "movedFrom[path]?.takeIf { it in change.prefixesByPath }?.let(::pathNameOf)",
     "movedFrom[path]?.let(::pathNameOf)",
     unit_suite, "a moved file whose old path is not in the change set keeps its own names"),
    ("a moved file class's constants are read under its new name", SELECTION,
     "            val recorded = recordedConstants[recordedAs(name)]",
     "            val recorded = recordedConstants[name]",
     unit_suite, "a moved file class's constant is read under the name the map recorded it by"),
    ("a moved file class's annotations are read under its new name", SELECTION,
     "            if (recordedAs(name) in recorded) continue",
     "            if (name in recorded) continue",
     unit_suite, "a moved file class's annotations are read under the name the map recorded them by"),
    ("a moved file's classes are looked for among the capture's under their new names", SELECTION,
     "firstOrNull { (name, _) -> recordedAs(name) !in held }",
     "firstOrNull { (name, _) -> name !in held }",
     unit_suite, "after widening, an inliner the capture held under the name it moved from is vouched for"),
    ("a moved file's path name is rewritten though it may not be", COMPILED_NAMES,
     " && pathName !in classes && pairable(pathName)) movedNames[pathName] = old",
     " && pathName !in classes) movedNames[pathName] = old",
     unit_suite, "a moved file whose path name a class elsewhere carries, or whose file class the map held, keeps its own names"),
    ("a moved file's path name is rewritten though another file's class carries it", SELECTION,
     "    classesFor(pathName)?.none { (name, _) -> name == pathName } == true",
     "    true",
     unit_suite, "a moved file's path name is judged as the old file's only when no class carries it"),
    ("a moved file's path name is rewritten though the map recorded its file class", SELECTION,
     "held != null && pathName + \"Kt\" !in held &&",
     "held != null &&",
     unit_suite, "a moved file's path name is judged as the old file's only when no class carries it"),
    ("a moved file's provable name masks the refusal of the name it is judged as", SELECTION,
     "established.provable.map(change::movedFrom).filterNot { it in refused }.distinct()",
     "established.provable.map(change::movedFrom).distinct()",
     unit_suite, "a moved file's name provable under its own name is not provable as a name that was refused"),
    ("the SMAP reader names a dotted source file by its raw path again", INLINED_SOURCES,
     "                byId[id] = if (path.endsWith(\".kt\")) kotlinSourcePrefix(path) else path.replace('/', '.')",
     "                byId[id] = path.removeSuffix(\".kt\").replace('/', '.')",
     unit_suite, "an SMAP naming a dotted source file names it the way a change to that file does"),
    # A file of only `inline` functions leaves the change set when the classes that inlined it
    # were found and its own class left no trace. The allowlist is what keeps a file with state or
    # a plain function out of that rule; the per-file inliner check is what keeps a file nothing
    # inlined from leaving with nobody standing in for it.
    ("the only-inline allowlist accepts any top-level declaration", CHANGE_DETECTION,
     "                    else -> return false\n",
     "                    else -> Unit\n",
     unit_suite, "a file that declares anything beside its inline functions is not"),
    ("an inline-only file leaves the change set with no inliner of its own", SELECTION,
     "            (artifacts.classesInlining(listOf(prefix), exact = true) as? InlineScan.Found)?.classes?.isNotEmpty() == true",
     "            true",
     unit_suite, "an inline-only file that nothing inlined keeps its place, beside one that something did"),
    ("an inline-only file inlined away is no changed source to the bytes comparison", SELECTION,
     "Selector.bytesOnly(it, prefixes + accountedByInliners)",
     "Selector.bytesOnly(it, prefixes)",
     unit_suite, "an inline-only file inlined away is still a changed source to the bytes comparison"),
    ("the per-file inliner check takes a file whose name begins with the changed one's", TASK_ARTIFACTS,
     "            prefixes.any { if (exact) ownedBy(name, it) else name.startsWith(it) }",
     "            prefixes.any { name.startsWith(it) }",
     unit_suite, "an inline-only file whose name begins another inlined file's keeps its place"),
    ("a read of a dotted Kotlin source file stops answering to its change", SELECTOR,
     "        return prefix.indexOf('_', fileStart) >= 0",
     "        return false && prefix.indexOf('_', fileStart) >= 0",
     agent_suite, "a test that read a dotted Kotlin source file runs when that file changes"),
    ("an inline-only file whose class a test covered leaves the change set", SELECTOR,
     "        if (!map.isUsable() || knownToMap(map.entries(), prefix, changedClassPrefixes)\n",
     "        if (!map.isUsable()\n",
     agent_suite, "an inline-only file whose class a test covered keeps its place in the change set"),
    # The other half of the same review. A test that fails alone twice of three is mostly a real
    # miss, and erasing it is a recall figure improving for the wrong reason.
    ("a majority that fails alone is erased from the miss count again", PY_ISOLATION,
     "            if alone.count(FAILS_ALONE) > alone.count(PASSES_ALONE):\n                continue\n",
     "",
     # The PRINTED check, not the case name: `_python_checks` returns the `  FAIL:` lines a case
     # emits, so naming the function here reported the guard as proving a different test -- which
     # is the harness catching its own author, and the reason that check exists.
     python_suite, "failed alone twice of three was erased"),
    # The control arm, and the inversion is the one that would be believed: a test that PASSES with
    # the change reverted is the textbook induced failure, so disqualifying on that answer would
    # erase precisely the real misses while leaving the environmental ones in the count.
    ("the control arm disqualifies on the wrong answer", PY_ISOLATION,
     '                                 phase="control arm") == FAILS_ALONE:',
     '                                 phase="control arm") == PASSES_ALONE:',
     python_suite, "failing alone with the change reverted did not disqualify"),
    # The other direction of the same rule. Reading a failed build as "passed alone" whenever the
    # results mention ANY failure -- including this test's own -- would clear real misses wholesale.
    ("an unexplained failed build is read as an answer again", PY_ISOLATION,
     "    if {other for other in failed if other != test}:",
     "    if True:",
     python_suite, "an unexplained failed build was read as an answer"),
    # The inversion that would be believed: `>` instead of `>=` lets the exactly-equal row through,
    # which is the ordinary forced row and the common case.
    ("a forced row can report a miss again", PY_SRC,
     "    if not missed or len(selected_ran) < len(full_ran):",
     "    if not missed or len(selected_ran) <= len(full_ran):",
     python_suite, "exactly as many"),
    # THE MISS-POSSIBLE POPULATION. The refusal once counted `narrowed_rows` while
    # printing "rows where a miss was possible" -- a strictly wider population, because a row can
    # narrow without breaking anything. An arm made of those would have passed having asked nothing.
    ("the reduced arm counts narrowed rows instead of miss-possible ones", SWEEP_SRC,
     '        "miss_possible_rows": sum(1 for r in checked\n'
     '                                  if r.get("full_failures") and assert_recall.answered_failures(r)\n'
     '                                  and assert_recall.narrowed_at_all(r)),',
     '        "miss_possible_rows": sum(1 for r in checked\n'
     '                                  if assert_recall.narrowed_at_all(r)),',
     sweep_suite, "only the row that both narrowed AND broke something"),
    # And the build files the old pathspec covered. Dropping them was the review's sharpest find:
    # `agent/build.gradle.kts` pins the ASM version the agent instruments with.
    ("the digest stops covering the plugin and agent build files", PY_SRC,
     'SELECTOR_SOURCE_FILES = ("plugin/build.gradle.kts", "core/build.gradle.kts", "agent/build.gradle.kts")',
     'SELECTOR_SOURCE_FILES = ()',
     python_suite, "did not move the digest"),
    # THE SELECTOR DIGEST. It decides whether a results file still describes the
    # selector in the tree, so getting it wrong publishes rows measured by a different selector as
    # current evidence -- the exact failure the stale check exists to prevent, wearing its name.
    ("the digest stops covering the agent, so agent-only changes read fresh", PY_SRC,
     'SELECTOR_SOURCE_DIRS = ("plugin/src/main", "core/src/main", "agent/src/main")',
     'SELECTOR_SOURCE_DIRS = ("plugin/src/main", "core/src/main")',
     python_suite, "did NOT move the digest"),
    # And the absent-digest REASON. Note what this guard does NOT claim: with the branch removed
    # the verdict is still stale, because `None != current` is also true -- so safety does not
    # depend on it. What it buys is a reason that says the digest is absent rather than one that
    # prints `None` as though it were a selector somebody could look up. Claiming more than that
    # would be a guard asserting a property it cannot lose.
    ("the absent-digest refusal stops saying the digest is absent", CORPUS_SRC,
     "    if digest is None:\n        return {**entry, \"verdict\": STALE_STAMP,",
     "    if False:\n        return {**entry, \"verdict\": STALE_STAMP,",
     corpus_suite, "does not say the digest is absent"),
    # THE EVIDENCE REQUIREMENT ON A DENOMINATOR EXCLUSION. Honouring a bare `true`
    # would let a project leave the recall denominator while stating nothing, which is the silent
    # sampling change this corpus has already withdrawn a figure over.
    ("a guest can leave the denominator without stating why", CORPUS_SRC,
     "        if not stated:",
     "        if False:",
     corpus_suite, "excluded a project while stating no evidence"),
    # An unstamped file counted as drawn under the current grammar is the matching claim nothing
    # supports.
    ("an unstamped grammar is counted as the current one", CORPUS_SRC,
     '    under = [e for e in counted if e.get("grammar") == current]',
     '    under = [e for e in counted if e.get("grammar") in (None, current)]',
     corpus_suite, "only the matching file counted as drawn under it"),
    # THE UNMERGED-CAPTURE DISTINCTION. Collapsing it back is silent: both
    # cases print "no map", one of them wrongly blaming the guest for a defect of ours.
    ("an unmerged capture is reported as a missing map again", PY_SRC,
     "        if os.path.isdir(os.path.join(directory, \"raw\")):\n            return directory",
     "        if False:\n            return directory",
     python_suite, "the unmerged capture was not found"),
    # AND THE OTHER HALF OF THE CONTAINER CATEGORY, found by review: a container subtracted from
    # `missed` reappeared as a test that RAN AND PASSED, so one undecidable thing was published in
    # two lists that contradict each other.
    ("a container is republished as a test that ran and passed", PY_SRC,
     "    skip = (set(missed) | set(undetermined) | set(nondeterministic) | set(container_failed)\n"
     "            | set(shared_key))",
     "    skip = (set(missed) | set(undetermined) | set(nondeterministic)\n"
     "            | set(shared_key))",
     python_suite, "published as ran-but-passed"),
    # THE CONTAINER CATEGORY. It SUBTRACTS from the miss count, which is the one
    # direction that needs a guard: a rule that quietly took real misses with it would improve every
    # recall figure this corpus publishes and nothing would look wrong.
    # The inversion that matters: route every miss into the category, not only containers.
    ("the container rule swallows every miss, not only containers", PY_SRC,
     "    containers = [test for test in missed\n"
     "                  if is_container_failure(sweep_data.runner_and_name(*test)[1])]",
     "    containers = list(missed)",
     python_suite, "a real miss beside a container"),
    # And the scope removed, so a forced row is re-decided by a second rule after the first
    # already disqualified it.
    ("the container split stops being scoped to narrowed rows", PY_SRC,
     "    if len(selected_ran) >= len(full_ran):\n        return missed, []",
     "    if False:\n        return missed, []",
     python_suite, "was re-decided"),
    # THE COMPILE GATE. It is the one change here that can take a row out of a count
    # without anybody seeing it, which is exactly why it ships with these three.
    # The inversion that would be believed: the gate simply stops rejecting, and every sweep looks
    # the way it did before -- `build-failed` rows and all.
    ("the compile gate stops rejecting anything", PY_SRC,
     "    return code, compiler_rejected_the_source(log_path)",
     "    return code, False",
     python_suite, "a compile error"),
    # And the plausible mis-write of the same line: `!= 0` swallows a KILLED build as a rejected
    # mutation, which files a stalled sweep as a grammar defect and loses the stall entirely.
    ("a killed build is read as a rejected mutation", PY_SRC,
     "    if code in (0, STALLED):\n        return code, False",
     "    if code == 0:\n        return code, False",
     python_suite, "a killed build"),
    # AND THE GUEST'S OWN BROKEN BUILD IS NOT THE GENERATOR'S FAULT: dropping the diagnostic check
    # launders an OOM or a dead daemon into a grammar defect and takes the row out of build-failed.
    ("any non-zero exit is laundered into a generator rejection", PY_SRC,
     "    return code, compiler_rejected_the_source(log_path)",
     "    return code, True",
     python_suite, "no compiler diagnostic"),
    # The ceiling raised until it cannot fire. The ceiling exists because the gate converts the
    # signal that exposed every grammar defect -- rows and whole sweeps lost -- into a silent
    # discard.
    ("the rejection ceiling is raised until it never refuses", PY_SRC,
     "MUTATION_REJECTION_CEILING = 0.2",
     "MUTATION_REJECTION_CEILING = 1.0",
     python_suite, "one-line braces"),
    # The suffix regression: mockito and rxjava lost five rows apiece to
    # "error: integer number too large" because the bump dropped the `L` off a long constant.
    ("the numeric bump drops the type suffix again", MUTATIONS_SRC,
     '        suffix = text[-1] + suffix\n', '', mutations_suite,
     "-1172445254382395149L bumps to -1172445254382395148L"),
    # And the half the suffix did not cover. A hex literal may fill the full unsigned width and
    # wrap into the signed range; the same value written in decimal is simply out of range.
    ("a hex literal is re-rendered as decimal again", MUTATIONS_SRC,
     "    if base != 10:", "    if False:", mutations_suite,
     "0x9E3779B9 bumps to 0x9E3779BA"),
    # ------------------------------------------------ the bytes rule: changed bytes select, apart
    #
    # A class whose bytes changed with no source change (a weaver, a post-processor) selects
    # the tests that recorded it, through a set kept apart from the change set. Every one of these
    # is a way for the rule to go QUIET, and quiet here is a skipped test: no answer looks exactly
    # like "the output agrees with the map".
    ("the digest comparison stops noticing that a class moved", SELECTION,
     "                if (recorded[name] != value) added += name",
     "                if (false) added += name",
     unit_suite,
     "a class whose bytecode moved since the capture is handed to the selector apart from the "
     "change set"),
    # An `expect` default's bytes live in the `actual`'s class, which no changed path names: in a
    # real multiplatform build only this comparison runs the default's caller.
    ("the digest comparison stops noticing an expect default", SELECTION,
     "                if (recorded[name] != value) added += name",
     "                if (false) added += name",
     functional_suite, "a changed expect default runs its caller"),
    # ------------------------------------------------ the release SBOM: it lists what the jars carry
    #
    # An SBOM that drifts from the jar it describes is worse than none, and nothing a user runs would
    # notice: the check on every build is what notices, so each way of drifting must trip it.
    ("the SBOM drops a library the plugin jar bundles", PLUGIN_BUILD,
     '.filterNot { "project_path=" in it["purl"] as String }',
     '.filterNot { "project_path=" in it["purl"] as String }.filter { it["name"] != "asm-tree" }',
     sbom_suite, "the SBOM lists"),
    ("the SBOM lists the core module as a library the plugin jar bundles", PLUGIN_BUILD,
     '.filterNot { "project_path=" in it["purl"] as String }', '',
     sbom_suite, "the SBOM lists"),
    ("the SBOM stops naming where ASM was relocated", PLUGIN_BUILD,
     'val packageOf = mapOf("org.jacoco:org.jacoco.core" to "org.jacoco.core", "org.ow2.asm" to "org.objectweb.asm")',
     'val packageOf = mapOf("org.jacoco:org.jacoco.core" to "org.jacoco.core")',
     sbom_suite, "the plugin jar carries"),
    # ------------------------------------------------ the entry jar both plugins nest
    #
    # A rewrite on every extraction would replace a jar a running process holds; a Maven plugin
    # without the jar would fail only when a goal first forks it; a library on the jar's runtime
    # classpath would fail only when the entry that needs it runs.
    ("the entry jar is rewritten on every extraction", MCP_JAR,
     "        if (target.isFile && target.length() == bytes.size.toLong() && Files.readAllBytes(target.toPath()).contentEquals(bytes)) return target\n",
     "",
     unit_suite, "the same bytes leave the file untouched"),
    ("the Maven plugin stops nesting the entry jar", MAVEN_BUILD,
     '    output.dir(mapOf("builtBy" to bundleMcp), layout.buildDirectory.dir("bundled-mcp"))\n',
     "",
     maven_unit_suite, "the Maven plugin bundles a jar that runs"),
    ("the entry jar takes a runtime dependency", MCP_BUILD,
     "dependencies {\n",
     'dependencies {\n    implementation("org.ow2.asm:asm:9.10.1")\n',
     mcp_suite, "The entry jar must run on its own"),
    ("the Gradle plugin stops nesting the entry jar", PLUGIN_BUILD,
     '    output.dir(mapOf("builtBy" to bundleMcp), layout.buildDirectory.dir("bundled-mcp"))\n',
     "",
     sbom_suite, "the plugin jar lacks yoriwake-mcp.jar"),
    # The Portal refuses a version that drops a feature declaration an earlier one made, after the
    # signed files are sent; the upload must carry what the jar's descriptor declares.
    ("the release upload stops sending the jar's declared features", PLUGIN_BUILD,
     "    requests.forEach { request -> features.forEach { (feature, state) -> request.addFeatureCompatibility(feature, state) } }",
     "    requests.forEach { request -> features.size }",
     portal_suite, "FAIL: the request does not declare the configuration cache"),
    ("the SBOM goes out without the serial number GitHub's attestation requires", PLUGIN_BUILD,
     '            "serialNumber" to serial) + bom',
     '            "serialNumber" to null) + bom',
     sbom_suite, "the SBOM lacks bomFormat, specVersion or serialNumber"),
    ("the selector stops selecting on changed bytes", SELECTOR,
     "        Set<String> changedBytes = bytesOnly(change.changedBytes(), changedClassPrefixes);",
     "        Set<String> changedBytes = new HashSet<>();",
     agent_suite, "a class whose bytes changed selects the tests that recorded it and no others"),
    # An edited test class JaCoCo could not instrument records nothing of itself, so its known tests
    # run by a rule of their own, not through their coverage of it.
    ("an edited own test class's known tests are not selected", SELECTOR,
     "            if (ofChangedOwnClass(test.testId(), ownTestClasses, changedClassPrefixes)\n",
     "            if (false\n",
     agent_suite, "an edited test class with no coverage of itself runs its known tests"),
    ("the own-class rule stops being recorded", SELECTOR,
     "                add(byTest, test.testId(), Rule.OWN_CLASS_CHANGED);",
     "",
     agent_suite, "an edited test class names own-class-changed on its tests"),
    ("the plugin stops handing changed bytes to the test JVM", SELECTING_STEP,
     "                CHANGED_BYTES_PROPERTY to if (widening.forces) emptySet() else widening.changedBytes,",
     "                CHANGED_BYTES_PROPERTY to emptySet<String>(),",
     functional_suite, "a class rewritten after compilation selects the tests that recorded it"),
    # A suite that runs builds writes thousands of files under buildSrc's or a TestKit project's
    # `build/`. Counted as changes they force every run, and on spring-boot they made a command line
    # the OS refused, so the test JVM never started.
    # Asked while configuring, the untracked answers are re-checked by the configuration cache: what
    # the Kotlin plugin writes into `.kotlin/` during a build would cost the next build its entry.
    ("the listing's git answer carries the Kotlin plugin's state again", WORKING_TREE,
     '":(exclude,glob)**/.gradle/**", ":(exclude,glob)**/.kotlin/**") +',
     '":(exclude,glob)**/.gradle/**") +',
     unit_suite, "git's answer for the listing leaves the Kotlin plugin's state out"),
    ("the untracked paths' git answer carries the Kotlin plugin's state again", CHANGE_DETECTION,
     '"--exclude-standard", "--", ".", ":(exclude,glob)**/.kotlin/**"))',
     '"--exclude-standard"))',
     unit_suite, "git's answer for untracked files leaves an unignored Kotlin state directory out"),
    ("the Kotlin plugin's session markers enter the change set again", WORKING_TREE,
     '".gradle" in directories || ".kotlin" in directories ||',
     '".gradle" in directories ||',
     unit_suite, "the Kotlin plugin's state written during a build is build state"),
    # The IntelliJ Platform Gradle Plugin writes its cache into the root during the build, after
    # the change set is taken: counted as changes, every run on such a build refused as stale.
    ("the IntelliJ Platform plugin's cache enters the change set again", WORKING_TREE,
     '            ".intellijPlatform" in directories ||',
     '            false ||',
     unit_suite, "the IntelliJ Platform plugin's cache is build state, a tracked file under it is not"),
    ("build output of another Gradle build enters the change set again", WORKING_TREE,
     "                directories[i] == \"build\" && isGradleBuild(",
     "                false && isGradleBuild(",
     functional_suite, "build output of another Gradle build below the root is not a change"),
    # A selecting run filters the working tree once per build while configuring, memoised by build
    # root and excluded directories. Keyed without the root, a build sharing the memo would be
    # handed another's listing and miss its own new ignored files.
    ("one build's working-tree listing is handed to another", WORKING_TREE_GRADLE,
     '    val key = YoriwakePlugin.WORKTREE_KEY + rootDir.path + "\\u0000" +',
     '    val key = YoriwakePlugin.WORKTREE_KEY +',
     unit_suite, "two builds in one memo each get their own working-tree listing"),
    # Filtered once per `Test` task, the listing took minutes on spring-boot's 527 tasks.
    ("the working tree is filtered once per Test task again", WORKING_TREE_GRADLE,
     "    return memo.value(key) { memo.time(YoriwakePlugin.WORKTREE_LISTING_COUNTER, filtered) }",
     "    return memo.time(YoriwakePlugin.WORKTREE_LISTING_COUNTER, filtered)",
     guard_suite, "the git command set does not grow with the number of projects"),
    ("the unmappable paths are passed on the test JVM's command line again", SELECTING_STEP,
     "        writeChangeSet(\n            host, changeSetFile,",
     "        host.property(UNMAPPABLE_PATHS_PROPERTY, scoped.change.unmappablePaths.sorted().joinToString(\",\"))\n"
     "        writeChangeSet(\n            host, changeSetFile,",
     functional_suite, "a change set longer than a command line still starts the test JVM"),
    # Two builds running one task at once shared its change set, so a test JVM could read the other
    # build's, which leaves out a test this build's change reaches.
    ("the change-set file is shared by every build of a task again", CHANGE_SET_FILE,
     'File(mapDir, "${AgentContract.CHANGE_SET_FILE}-$process")',
     'File(mapDir, AgentContract.CHANGE_SET_FILE)',
     unit_suite, "two processes never share a file"),
    ("a build's test JVM reads the change set another build of the task wrote after it", CHANGE_SET_FILE,
     'File(mapDir, "${AgentContract.CHANGE_SET_FILE}-$process")',
     'File(mapDir, "${AgentContract.CHANGE_SET_FILE}-shared-1")',
     functional_suite, "an edit between two builds running at once leaves the first the test whose tag names its own edit"),
    # The last look before the tests start then finds another build's comparison, or none.
    ("two builds of a task share what the last look compares again", CHANGE_SET_FILE,
     'File(mapDir, "$COMPARED-$process")',
     'File(mapDir, "$COMPARED-shared-1")',
     unit_suite, "two processes never share a file"),
    ("a last look that finds nothing to compare again says nothing", LAST_LOOK,
     "            if (!wasHanded && !handed.isFile) return",
     "            if (!handed.isFile) return",
     functional_suite, "a classpath file the test task writes runs every test though what it was compared with is gone"),
    ("a complement run's test JVM reads the record another complement run copied", CHANGE_SET_FILE,
     'File(mapDir, "${AgentContract.COMPLEMENT_RECORD_FILE}-$process")',
     'File(mapDir, "${AgentContract.COMPLEMENT_RECORD_FILE}-shared-1")',
     functional_suite, "a complement run leaves out what its own record lists though another complement runs beside it"),
    ("a budgeted recording's isolated task runs another build's pick", CHANGE_SET_FILE,
     'File(mapDir, "${IsolatedPick.PENDING_FILE}-$process")',
     'File(mapDir, "${IsolatedPick.PENDING_FILE}-shared-1")',
     functional_suite, "a budgeted recording runs every class it picked though another build picks beside it"),
    ("a failure another build cleared is left out of the next run", DECODE_RUN,
     "        if (other != null && !BuildsAtOnce.passed(mapDir) && ",
     "        if (other != null && mapDir.name.isEmpty() && ",
     unit_suite, "a run beside another build's that did not pass leaves no map to select from"),
    ("an observing run beside another build's tells of what that one ran", DECODE_RUN,
     "                other != null -> besideAnother(other) to null\n",
     "",
     unit_suite, "an observing run beside another build's claims nothing of what selection would have done"),
    ("a Failsafe run beside another build's counts as passed with a failing test", FORK_FAILURES,
     "        !failsafe && !ignores.isSet",
     "        !ignores.isSet",
     maven_unit_suite, "a goal that succeeds says its tests passed only where it would have failed over one"),
    # Two recordings at once: the map then holds the tests of one under the environment of the other.
    ("a recording beside another build's changes the map", BUILDS_AT_ONCE,
     "        ChangeSetFile.overlapped(mapDir).takeIf(File::exists)",
     "        ChangeSetFile.overlapped(mapDir).takeIf { false }",
     functional_suite, "a recording that ends while another runs is not taken for the other's environment"),
    ("a Maven build does not say that its test execution runs", MAVEN_RECORDING,
     "        BuildsAtOnce.begin(mapDir)\n",
     "        File(mapDir.apply { mkdirs() }, \"running-${ChangeSetFile.process}\").writeText(\"\")\n",
     maven_suite, "a recording that ends while another runs is not taken for the other's environment"),
    ("a selecting run beside another build's leaves a record", DECODE_RUN,
     "        if (asksSelection && other != null) ",
     "        if (false) ",
     functional_suite, "a selection record never names the configuration of another build's test JVM"),
    ("the decode of a task that did not run takes another build's files", DECODE_RUN,
     "        if (!BuildsAtOnce.began(mapDir)) {",
     "        if (false) {",
     unit_suite, "a build whose task did not run takes nothing another one left"),
    ("a run whose marker another build's decode took says it did no work", DECODE_RUN,
     "        if (!marker.delete() && other == null) return didNoWork()",
     "        if (!marker.delete()) return didNoWork()",
     unit_suite, "a run beside another build's says so where the other took its marker and its records"),
    ("the decode task of a test task that did not run takes another build's start", DECODE_TASK,
     "        val began = BuildsAtOnce.began(mapDir)",
     "        val began = true",
     functional_suite, "a build whose test task is up to date leaves the recording of another alone"),
    ("a cancelled build counts as running for as long as its daemon", RUNNING_TASKS,
     "    override fun close() = begun.forEach(BuildsAtOnce::end)",
     "    override fun close() = Unit",
     unit_suite, "a build that ends without its decode no longer counts as running"),
    ("a Maven complement run copies its record where another build reads it", MAVEN_SELECTION,
     "        val copy = ChangeSetFile.complementRecord(mapDir)",
     "        val copy = File(mapDir, AgentContract.COMPLEMENT_RECORD_FILE)",
     maven_suite, "a complement run leaves out what its own record lists though another complement runs beside it"),
    ("a decode another build overtakes completes the map", COVERAGE_DECODER,
     '        requireAlone()\n        writeAtomically(File(mapDir, MAP_SCHEMA_VERSION_FILE)',
     '        writeAtomically(File(mapDir, MAP_SCHEMA_VERSION_FILE)',
     decoder_suite, "a decode another build overtakes keeps the map, or leaves one that selects nothing"),
    ("of two builds at once, only the later one knows", BUILDS_AT_ONCE,
     "            runCatching { ChangeSetFile.overlapped(mapDir, other).writeText(ChangeSetFile.process) }\n",
     "",
     unit_suite, "whichever began first, both know of the other"),
    ("the run file is shared by every build of an execution again", CHANGE_SET_FILE,
     'File(mapDir, "$RUN-$process.properties")',
     'File(mapDir, AgentContract.RUN_FILE)',
     unit_suite, "two processes never share a file"),
    # Surefire names the statistics `balanced` and `failedfirst` read after its argLine, among others.
    ("Surefire's run statistics start over on every build", MAVEN_RECORDING,
     'ChangeSetFile.runFile(mapDir, "@{$PROCESS_PROPERTY}").path',
     'ChangeSetFile.runFile(mapDir).path',
     maven_suite, "a second build finds Surefire's run statistics and clears the first's files"),
    ("a Maven build leaves its run file beside the map for good", MAVEN_RECORDING,
     "        ChangeSetFile.sweep(mapDir)\n",
     "",
     maven_suite, "a second build finds Surefire's run statistics and clears the first's files"),
    ("a selecting run leaves an ended build's change set beside the map", SELECTING_STEP,
     "        ChangeSetFile.sweep(mapDir)\n",
     "",
     functional_suite, "a selecting run writes its daemon's own change set and clears an ended build's"),
    # A reused configuration-cache entry would hand one daemon the name of another's file.
    ("the change-set file is named while configuring", SELECTION_WIRING,
     '    test.systemProperty(SELECT_PROPERTY, "true")\n    // A test\'s declared',
     '    test.systemProperty(CHANGE_SET_FILE_PROPERTY, ChangeSetFile.of(mapDir).absolutePath)\n'
     '    test.systemProperty(SELECT_PROPERTY, "true")\n    // A test\'s declared',
     functional_suite, "a selecting run writes its daemon's own change set and clears an ended build's"),
    ("a build deletes the change set of one still running", CHANGE_SET_FILE,
     "ProcessHandle.of(it).isEmpty",
     "true",
     unit_suite, "only files of ended builds are swept"),
    # The change set left the test JVM's command line, and with it the task's inputs: Gradle then
    # found a task whose change had grown to a forcing one up to date, and ran nothing.
    ("the change set stops being an input of the test task", SELECTION_WIRING,
     "    test.inputs.property(\n        \"yoriwake.changeSet\",",
     "    if (false) test.inputs.property(\n        \"yoriwake.changeSet\",",
     functional_suite, "a change set that grows by a dependency's class runs the task again"),
    # The change set is fixed at configuration. A task earlier in the same build that writes into the
    # tree, or a continuous build's later cycle, changes a resource no class change reveals, and the
    # test that reads it was skipped on the old change set.
    ("a tree edited after configuration selects on the configured change set", SELECTION_WIRING,
     "    refuseAStaleChangeSet(project, test, mapDir, against, stamp, paths, jacoco, buildMemo, observing, notReadByTests, ideStateStrict)",
     "    if (false) refuseAStaleChangeSet(project, test, mapDir, against, stamp, paths, jacoco, buildMemo, observing, notReadByTests, ideStateStrict)",
     functional_suite, "a file edited after configuration runs the whole suite"),
    # The capture commit is read while configuring. A map restored by a task, or recorded by another
    # build, after that was selected from without the diff from its own capture commit.
    ("a map that appeared after configuration narrows", SELECTION_WIRING,
     "        val otherMap = found != stamp ||\n            (stamp == null &&",
     "        val otherMap = false &&\n            (stamp == null &&",
     functional_suite, "a map restored after configuration is not selected from"),
    ("a map that names no commit and appeared after configuration narrows", SELECTION_WIRING,
     "            (stamp == null && File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).isFile)",
     "            (stamp == null && false)",
     functional_suite, "a map without a capture commit restored after configuration is not selected from"),
    ("a run refused over another map passes that map for current", SELECTION_WIRING,
     "                ageKnown = !otherMap,",
     "                ageKnown = true,",
     functional_suite, "a run refused over another map records its own"),
    # Every test JVM reads the map for itself, after the build's checks: with a JVM per test class,
    # as long after them as the suite runs.
    ("a test JVM selects from a map its change set was not computed for", SELECTION_RUN,
     "                if (checked != inputs()) {",
     "                if (false) {",
     functional_suite, "a map restored by the test task's own first action is not selected from"),
    ("a Maven run names no map to its test JVMs", MAVEN_SELECTION,
     "        host.property(AgentContract.CHANGE_SET_MAP_PROPERTY, map)\n",
     "",
     maven_suite, "a map replaced while the forks run is not selected from by the later ones"),
    ("a map being rewritten keeps the old map's digest", COVERAGE_DECODER,
     "        File(mapDir, AgentContract.MAP_DIGEST_FILE).delete()\n",
     "",
     decoder_suite, "a decode removes the digest of the map it rewrites"),
    # The configuration-time listing is shared by every task of a build; the staleness check's is
    # not. An ignored file a task writes between two `Test` tasks is seen only by the later task's
    # own fresh listing, which `git diff` cannot stand in for.
    ("the staleness check stops listing ignored files afresh", SELECTION_WIRING,
     "            val drift = WorkingTree.drift(rootDir, mapDir, excluded) as? WorkingTree.Drift.Moved",
     "            val drift = WorkingTree.Drift.Moved(emptySet()) as? WorkingTree.Drift.Moved",
     functional_suite,
     "a task between two test tasks that adds an ignored file makes the later one run everything"),
    # The base was widened only to the common ancestor with the capture stamp. A map captured on
    # another branch, then used on one forked before that branch's commit, recorded a resource the
    # ancestor shares with the tree, and the test that reads it was skipped.
    ("a map captured off this history selects without the capture commit's diff", SELECTION_SETUP,
     "        val stamp = age.stamp\n",
     "        val stamp: String? = null\n",
     functional_suite, "a map captured on another branch counts what differs from its capture commit"),
    # The comparison left out every path under build output or Gradle's state, tracked ones too, so
    # an edit to a committed TestKit fixture under a `build/` selected on the configured change set.
    ("a tracked file under a build directory is compared as build output", SELECTION_WIRING,
     "        val tracked = listed?.first.orEmpty().toSet()",
     "        val tracked = emptySet<String>()",
     functional_suite, "a tracked file under a build directory edited after configuration"),
    ("a change set git cannot compute again at execution selects on the configured one",
     SELECTION_WIRING,
     "        if (now == configured) {\n            return@doFirst",
     "        if (now == configured || now == null) {\n            return@doFirst",
     functional_suite, "a change set git cannot compute again when the task runs"),
    # Fallbacks never overwrite a map recorded in isolation. The run git could not report changes
    # for kept capture as configured, so its decode merged shared-JVM records into that map.
    ("a run git cannot report changes for rewrites an isolated map", SELECTING_STEP,
     '        // left as it is, as by every other fallback.\n        applyCapture(\n',
     '        // left as it is, as by every other fallback.\n        if (false) applyCapture(\n',
     functional_suite, "a selecting run git cannot report changes for leaves an isolated map alone"),
    ("a change-set file that cannot be read narrows as an empty change set", FILTER_RULE,
     "            if (AgentContract.REFUSED_PROPERTY.equals(name)) {\n                return refusal;",
     "            if (AgentContract.REFUSED_PROPERTY.equals(name)) {\n                return null;",
     agent_suite, "a change-set file that is missing or cut short refuses"),
    # A DRY RUN. spring-boot-webmvc-test's selecting arm once never started a test JVM, and its
    # eight rows were filed as mutations that broke nothing.
    ("a selecting arm that decided nothing is filed as a mutation that broke nothing", PY_SRC,
     "    if decisions is not None or selected_ran:\n        return None",
     "    if True:\n        return None",
     sweep_suite, "an arm with no decision record and no test run was not invalid"),
    ("invalid rows count in the summary's figures", SWEEP_SRC,
     '    rows = [r for r in rows if r.get("status") != "invalid"]',
     "    rows = list(rows)",
     sweep_suite, "invalid rows were counted as rows"),
    ("the charts stop saying why they left rows out", README_CHARTS,
     '                skipped[why] = skipped.get(why, 0) + 1',
     '                skipped["rows"] = skipped.get("rows", 0) + 1',
     sweep_suite, "the charts did not say how many rows they left out and why"),
    # The same dry run reused a map qualify.py had captured under an older plugin commit.
    ("a map this run did not capture is reused", SWEEP_DATA,
     "        if found.get(key) != wanted[key]:",
     "        if False:",
     sweep_suite, "a map captured with another"),
    # A reap that matched every GradleDaemon on the machine stopped other projects' builds.
    ("a reap signals every Gradle process on the machine again", OWN_PROCESSES,
     "    ours, _foreign = split()",
     "    ours = [p for group in split() for p in group]",
     preflight_suite, "signalled"),
    ("a Kotlin daemon is no longer claimed through the daemon that started it", OWN_PROCESSES,
     "            if pid not in ours and ppid in ours:",
     "            if False:",
     preflight_suite, "ours were"),
    # An idle daemon works in its own state directory, so its cwd says nothing about whose it is.
    ("an idle daemon is judged by its working directory instead of its last build", OWN_PROCESSES,
     "        if pid in last_builds:",
     "        if False:",
     preflight_suite, "idle daemons were claimed by their cwd"),
    ("the pre-flight refuses over any Gradle daemon again", PREFLIGHT,
     'MEASURING = ("bench/run.py", "sweep_corpus.py")',
     'MEASURING = ("GradleDaemon", "bench/run.py", "sweep_corpus.py")',
     preflight_suite, "expected run.py"),
    ("the pre-flight stops naming a loaded machine", PREFLIGHT,
     "    if load is not None and cpus and load > BUSY_SHARE * cpus:",
     "    if False:",
     preflight_suite, "was not named"),
    ("changed bytes no test recorded stop forcing", SELECTOR,
     "            if (!recordedByAny(map.entries(), name) && !ownTestClasses.contains(name)) {",
     "            if (false) {",
     agent_suite, "a class whose bytes changed and that no test recorded forces a full run"),
    # The nested-class rule's anchor set, from the agent's side: bytes merged into the change set
    # certify an uncovered same-named nested prefix.
    ("changed bytes join the change set the selector anchors on", SELECTOR,
     "        Collection<String> changedClassPrefixes = changedWithUnjudgedLines(map, change);",
     "        Collection<String> changedClassPrefixes = new ArrayList<>(changedWithUnjudgedLines(map, change));\n"
     "        changedClassPrefixes.addAll(change.changedBytes());",
     agent_suite, "changed bytes never anchor the nested-class rule"),
    # A comparison that could not run is not agreement, with a change set and without one.
    ("a missing digest table reads as unchanged bytes", SELECTION,
     "    if (bytesUnknown) return bytesRefusal(digest)",
     "    if (false) return bytesRefusal(digest)",
     unit_suite, "a missing table forces, and says it was the table"),
    ("an unfinished bytes walk reads as agreement on an empty change set", SELECTION,
     "        return if (bytesUnknown) bytesRefusal(digest)",
     "        return if (false) bytesRefusal(digest)",
     unit_suite, "a walk that could not finish forces, even on an empty change set"),
    # A test class that copied a constant moves its own bytes with no source change, and discovery
    # is what loads it, so no test may have recorded it. Its tests are known all the same; forcing
    # here is a cost, and selecting none of its tests is the miss the second guard catches.
    ("an own test class whose bytes moved forces as unrecorded again", SELECTOR,
     "            if (!recordedByAny(map.entries(), name) && !ownTestClasses.contains(name)) {",
     "            if (!recordedByAny(map.entries(), name)) {",
     agent_suite, "an own test class whose bytes moved with no source change runs its known tests"),
    # The selector's rule reaches only the names the daemon hands it as own test classes. A test
    # class whose bytes moved with no source change is handed over only through this union; without
    # it, a constant copied into a test class no test recorded runs every test again.
    ("a test class whose bytes moved is not handed to the test JVM as its own", SELECTING_STEP,
     "                OWN_TEST_CLASSES_PROPERTY to ownTestClasses,",
     "                OWN_TEST_CLASSES_PROPERTY to established.testClasses,",
     functional_suite, "a test class JaCoCo could not instrument that copied a changed constant runs its known tests"),
    # The step's own outlook decides capture: one that still counts the test class as unrecorded
    # instruments and captures a run the test JVM narrows.
    ("the step's outlook of the run leaves out a test class whose bytes moved", SELECTING_STEP,
     "        val outlook = wouldRunEverything(mapDir, changed, scoped, established.copy(testClasses = ownTestClasses), widening, paths, bump, inputs.unionFilter, metadata)",
     "        val outlook = wouldRunEverything(mapDir, changed, scoped, established, widening, paths, bump, inputs.unionFilter, metadata)",
     functional_suite, "a test class JaCoCo could not instrument that copied a changed constant runs its known tests"),
    # The boundary: a class of the test output with no test of its own is discovered by nothing, so
    # standing for itself would select none of what reads it.
    ("a test-output class whose bytes moved stands for itself without a test", SELECTION,
     "                    ?.let { (_, bytes) -> Recordability.declaresTestMethod(bytes) } == true &&",
     "                    ?.let { true } == true &&",
     unit_suite, "a test fixture whose bytes moved does not stand for itself"),
    # A test class a child JVM may load (a TestKit build, an invoker) is seen by no agent there.
    ("a test class whose bytes moved stands for itself in a task that runs unobserved JVMs", SELECTION,
     "    if (artifacts.runsCodeInUnobservedJvms()) return emptySet()\n    return unrecorded",
     "    return unrecorded",
     unit_suite, "a task that runs code in JVMs the agent cannot see has no test class standing for itself"),
    # A base class's tests run under its subclass's id, so its own known tests are not what runs them.
    ("a test class another test extends stands for itself", SELECTION,
     "                !artifacts.namedOutsideItself(name)\n",
     "                true\n",
     unit_suite, "a test class another test extends does not stand for itself"),
    ("an own test class whose bytes moved no longer selects its own tests", SELECTOR,
     "                    || ofChangedOwnClass(test.testId(), ownTestClasses, changedBytes)) {",
     "                    || false) {",
     agent_suite, "an own test class whose bytes moved with no source change runs its known tests"),
    ("the rules record no longer names the tests of an own test class whose bytes moved", SELECTOR,
     "                    || ofChangedOwnClass(test.testId(), change.ownTestClasses(), bytes)) {",
     "                    || false) {",
     agent_suite, "own-class-changed names the tests of an own test class whose bytes moved"),
    # A changed constant narrows only because the bytes comparison names every class compiled with
    # the new value. A comparison that did not run names none; the run then still forces, but on
    # the walk's token, and the cause the user can act on (the constant) is no longer said.
    ("a changed constant stands down though the compiled classes were never compared", SELECTION,
     "    val compared = comparison != null && comparison.silence == null",
     "    val compared = comparison != null",
     unit_suite, "a constant that moved forces when the map holds no digest table to compare the bytes with"),
    # A constant the capture never recorded did not exist then, or the map predates the table: no
    # class the capture ran holds a copy the bytes comparison misses. Forcing on it anyway runs every
    # test for each new holder, which no capture can fix.
    ("an unrecorded constant forces though the compiled classes were compared", SELECTION,
     "            if (compared && digest != null) {",
     "            if (compared && digest != null && recorded != null) {",
     unit_suite, "a constant the map never recorded stands down when the bytes were compared"),
    # With no map the test JVM runs everything and names the missing map; a rule that reads the map
    # refusing first names a table instead, and the record no longer says what the user can act on.
    ("a run with no map names a table", SELECTING_STEP,
     "        val noMap = io.github.zeuspizza.yoriwake.agent.select.MapReader.noMap(mapDir)",
     "        val noMap = false",
     functional_suite, "a selecting run with no map names the missing map and the next one narrows"),
    # A changed annotation on a class the map holds selects the tests that loaded the class or read
    # its class file. A class the map never saw has no such record: a scan finds it by listing a
    # directory. Reading every annotation as one the compiler wrote lets a new `@Profile` class
    # narrow past the test that scans for it.
    ("a new class's annotations all read as compiler-written", RECORDABILITY,
     "        !other\n", "        true\n",
     unit_suite, "a class the table does not hold forces only when someone wrote an annotation on it"),
    # The same boundary where the refusal is raised, proved through a build.
    ("a new annotated class no longer forces", SELECTION,
     "            if (compilerWritten) continue",
     "            if (compilerWritten || true) continue",
     functional_suite, "a new annotated class runs every test"),
    # The exemption's boundary. A new test class this task runs is exempt because its own tests are
    # selected anyway; a new helper in the same test output (a `@TestConfiguration`, a fixture) runs
    # no test of its own, so exempting the whole output skips whatever scans it.
    ("every class in this task's test output is exempt from the annotation refusal", SELECTION,
     "            if (prefix in ownTestClasses && Recordability.declaresTestMethod(bytes)) continue",
     "            if (prefix in ownTestClasses) continue",
     unit_suite, "a new annotated test helper that declares no test still forces"),
    # A new Groovy closure of a specification this task runs is reached only by its features, which
    # run anyway. Without the exemption, a closure added to a feature body runs every test.
    ("a new closure of an own specification is no longer exempt from the annotation refusal", SELECTION,
     "            if (prefix in ownTestClasses && closureOfFeatures(name, bytes, prefix, classes)) continue\n", "",
     unit_suite, "a new closure in a feature of a specification this task runs does not force"),
    # A condition closure (`@IgnoreIf`, `@Requires`) is named by an annotation of its specification and
    # run by Spock at discovery, before any test; exempting it narrows past every test its side
    # effects reach.
    ("a condition closure named by its specification's annotation is exempt too", SELECTION,
     "    return classes.all { (_, each) -> Recordability.annotationClassValues(each)?.isEmpty() == true }",
     "    return classes.all { (_, each) -> Recordability.annotationClassValues(each) != null }",
     unit_suite, "a new condition closure of a specification forces"),
    # Spock writes each feature's line into an annotation on its method, so a line added above a
    # feature moves the specification's annotations. Not reading its feature annotation as a test
    # method sends every new specification to the annotation refusal and the whole suite.
    ("a Spock feature is no test method again", RECORDABILITY,
     '        "Lorg/spockframework/runtime/model/FeatureMetadata;",\n', '',
     unit_suite, "a Spock feature method is a test method"),
    # ---------------------------------------------------------------------------- Groovy sources
    #
    # A Groovy source directory compiles `.groovy` and, jointly, `.java`. A Groovy file anywhere
    # else is compiled by nothing or read at run time, so naming a class for it would skip the
    # tests that read it.
    ("a Groovy file outside a Groovy source directory maps to a class", CHANGE_DETECTION,
     '            """(?:(?:kotlin|java)/(?=.+\\.(?:kt|java)$)|groovy/(?=.+\\.(?:groovy|java)$))""" +',
     '            """(?:kotlin|java|groovy)/""" +',
     unit_suite, "a Groovy file outside a Groovy source directory is unmappable"),
    # Groovy's own string forms are not lexed, and a triple double quote inside one opens a range
    # that swallows the declarations after it: a dropped declaration is a skipped test.
    ("a Groovy string hides the declarations after it again", CHANGE_DETECTION,
     '        if (path.endsWith(".groovy")) emptyList() else rawStringRanges(text)',
     '        rawStringRanges(text)',
     unit_suite, "a Groovy string of any form never hides a declaration after it"),
    # Groovy has no `inline`. Counted as inlinable, a Groovy change in a module whose Kotlin carries
    # no SMAP is refused as `smap-absent`.
    ("a Groovy change counts as inlinable again", CHANGE_DETECTION,
     '    private val INLINABLE_SOURCE = Regex(""".*\\.(?!(?:java|groovy)$)[A-Za-z0-9_]+$""")',
     '    private val INLINABLE_SOURCE = Regex(""".*\\.(?!java$)[A-Za-z0-9_]+$""")',
     unit_suite, "a java-only change set is not inlinable, and anything else is"),
    # ----------------------------------------------------------------------------- Scala sources
    #
    # Many a Scala class is not named after its file, and its directories need not be its package: a
    # name read from the text is one no test loaded, which absence can then clear.
    ("a Scala file is named from its text", CHANGE_DETECTION,
     "            } else if (path.endsWith(SCALA)) {",
     "            } else if (false) {",
     unit_suite, "a Scala source is set aside with its path name and named by nothing its text declares"),
    # A nested clause or a package object puts classes in another package than the first clause's.
    ("a Scala file is looked for in one of its packages only", COMPILED_NAMES,
     "        return packages.flatMap { listed(path, it, path.substringAfterLast('/'))",
     "        return packages.take(1).flatMap { listed(path, it, path.substringAfterLast('/'))",
     unit_suite, "a Scala file is named in every package it declares"),
    # A package it declares something in that holds no class of it was not compiled as it now reads,
    # and a same-named file's classes must not answer for the rest.
    ("a Scala file is judged by the packages whose classes were found", COMPILED_NAMES,
     "?.takeIf(List<String>::isNotEmpty) ?: return null }\n",
     ".orEmpty() }\n",
     unit_suite, "a Scala file whose classes cannot be listed for certain runs everything"),
    ("a Scala operator's class is named though another's name extends it", COMPILED_NAMES,
     " && classes.none { OPERATOR_TYPE.containsMatchIn(it.substringAfterLast('.')) } }",
     " }",
     unit_suite, "a Scala file whose classes cannot be listed for certain runs everything"),
    # Nothing else would name a class of the file that lost its `SourceFile`.
    ("a class of a jar naming no source leaves a Scala file listed", TASK_ARTIFACTS,
     '                    if (source.isEmpty() && fileName.endsWith(".scala")) return null\n'
     "                    if (source == fileName) found += name.removeSuffix",
     "                    if (source == fileName) found += name.removeSuffix",
     unit_suite, "a class naming no source refuses a Scala file's listing, in a directory, a jar and off the classpath"),
    # What may be a clause but was read as part of a literal must not leave its package out.
    ("a Scala clause the reader may have missed goes unsaid", SCALA_PACKAGES,
     '        if (LOOKS_LIKE_CLAUSE.findAll(text).any { it.groups["word"]!!.range.first !in clauses }) return null\n',
     "",
     unit_suite, "a Scala file with a clause that may be missed runs everything"),
    # A test that reads the source as text is recorded under the suffix of its path in scope, or,
    # when its directories leave out its package, by its path alone.
    ("a read of a Scala file is looked up by its path name alone", CHANGE_DETECTION,
     "        if (!path.endsWith(SCALA)) return setOf(nameOf(path, fqn))",
     "        if (true) return setOf(nameOf(path, fqn))",
     unit_suite, "a Scala file a test read as text keeps the name of that read"),
    ("a Scala file a test opened is judged by its classes alone", COMPILED_NAMES,
     "                if (readAs.isEmpty() && opened(path)) {",
     "                if (false) {",
     unit_suite, "a Scala file a test opened keeps forcing when its directories leave its package out"),
    # Another project's Groovy or Scala source follows the rule of a Java one.
    ("another module's Groovy or Scala source is judged as a file again", CLASSPATH_SCOPE,
     "|groovy/.+\\.(?:groovy|java)|scala/.+\\.(?:scala|java))$",
     ")$",
     unit_suite, "another module's Groovy and Scala sources drop as its Java ones, whatever the facts for other files say"),
    ("a never-compiled Scala source is named after its file", CLASSPATH_SCOPE,
     "        if (packageName == null || path.endsWith(ChangeDetection.SCALA)) return null",
     "        if (packageName == null) return null",
     unit_suite, "a never-compiled Scala source has no names, and a Groovy one its package and file name"),
    # A framework can wire a class from its annotation alone (a Dagger module whose `@Binds` are
    # abstract, a scanned bean), so no test need load it for one to depend on it. Reading the
    # annotations and ignoring them makes an annotated class nothing loads provable by absence again.
    ("a class-level annotation stops keeping an unloaded class from narrowing", ABSENCE_EVIDENCE,
     "            if (annotations.isEmpty() || (discovered && Recordability.declaresTestMethod(bytes))) {",
     "            if (true) {",
     functional_suite, "a class-level annotation keeps a class nothing executes or loads forcing"),
    # A Java test class's private constant stays in its own file. One another class can read, or a field
    # carries out, may be held by a class no recorded test links to the change.
    ("a test class's constant is waived though another class could hold it", ABSENCE_EVIDENCE,
     "        !Recordability.declaresEscapableConstant(bytes) &&\n", "",
     unit_suite, "a new test class with a constant others can read forces and says the constant is why"),
    ("a test-output helper's private constant is waived with no test of its own", ABSENCE_EVIDENCE,
     "        Recordability.declaresTestMethod(bytes) &&\n", "",
     unit_suite, "a test-output helper with a private constant and no test is no test class of the task"),
    ("a new test class with a private constant loses the exemption again", ABSENCE_EVIDENCE,
     "                constantsAccountedFor = constantsStayInTestClass(prefix, name, bytes, testOutput),",
     "                constantsAccountedFor = false,",
     functional_suite, "a new test class with a private constant beside a changed class still narrows"),
    # The annotations kotlinc writes unasked (`DebugMetadata` on every coroutine lambda) say nothing a
    # framework acts on. Counted as class-level annotations, they refuse every such lambda again.
    ("kotlinc's own annotations keep a Kotlin class from narrowing again", RECORDABILITY,
     "                if (descriptor !in COMPILER_WRITTEN_ANNOTATIONS) found += descriptor",
     "                found += descriptor",
     unit_suite, "a coroutine lambda carrying only the compiler's own annotations passes the annotation gate"),
    # The classes the inline scan adds exist only after widening. Skipping the pass leaves them
    # unassessed, and an inline function's lambda no test loads forces the whole suite again.
    ("the classes the inline scan added are never vouched for again", SELECTING_STEP,
     "        val established = establishAfterWidening(\n"
     "            beforeWidening, mapDir, classpathFacts, widening, scoped.change.inlineOnly, scoped.change::movedFrom,\n"
     "            scoped.change, inputs.unionFilter,\n"
     "        )",
     "        val established = beforeWidening",
     functional_suite, "an inline function's sequence lambda no test loads narrows to the tests of its callers"),
    # A file of only inline functions is waived only by the inliners found for it. With none found,
    # a root whose SMAP a tool stripped cannot be told from no caller, so it keeps the Kotlin refusal.
    ("an inline-only file nothing was found inlining is vouched for", SELECTION,
     "    val candidates = widening.prefixes.toSet() - established.provable - inlineOnly",
     "    val candidates = widening.prefixes.toSet() - established.provable",
     unit_suite, "after widening, an inline-only file keeps the Kotlin refusal"),
    # ------------------------------------------------ once-per-JVM code and class-file readers
    #
    # A JVM runs a static initialiser, or builds a cached context, once, and coverage credits
    # it to the first test that triggers it; a test that reflects on a class or reads its class
    # file executes none of it. So a change selects every test that ran at or after its class was
    # first loaded, executed or read in that JVM. Each mutation below makes the rule go quiet, and
    # quiet is a later dependent test skipped.
    ("the selector stops selecting what ran after a changed class arrived in its JVM", SELECTOR,
     "            for (String id : ranAfterFirstTouch(map, tests, changedClassPrefixes, changedBytes, exempt, loosened)) {",
     "            for (String id : new HashSet<String>()) {",
     agent_suite, "a test that ran after its JVM first loaded a changed class is selected"),
    # Startup work is a first touch of each JVM that ran it, so every test of those JVMs stands in
    # for the force: a touch after the first test may be a teardown of a class that ran before it.
    # The force stays where no JVM's touches name the startup class, where a mode drops the
    # windows, or where they reach every test: a run of every test that records nothing.
    ("startup coverage no JVM's touches date stops forcing", SELECTOR,
     "            if (undated != null) {",
     "            if (false) {",
     agent_suite, "a change touching startup coverage that no JVM's first touches date forces a full run"),
    ("a JVM that touched a startup class after its first test runs only from the touch", SELECTOR,
     "                if (ranInAny(map, test, jvms) && selected.add(test.testId())) {",
     "                if (false && selected.add(test.testId())) {",
     agent_suite, "a startup change touched between two classes of a JVM runs the class before the touch"),
    ("a JVM that touched every class is left out of a startup change", SELECTOR,
     "                    jvms.computeIfAbsent(Rule.SHARES_JVM_UNOBSERVED, key -> new HashSet<>()).add(touch.jvm());",
     "                    jvms.computeIfAbsent(Rule.SHARES_JVM_UNOBSERVED, key -> new HashSet<>());",
     agent_suite, "a startup change runs every test of a JVM that touched every class after its first test"),
    ("a JVM that touched every class is left out of a startup change in changed bytes", SELECTOR,
     "                    jvms.computeIfAbsent(Rule.SHARES_JVM_UNOBSERVED, key -> new HashSet<>()).add(byteTouch.jvm());",
     "                    jvms.computeIfAbsent(Rule.SHARES_JVM_UNOBSERVED, key -> new HashSet<>());",
     agent_suite, "a startup change in changed bytes runs every test of a JVM that touched every class after its first test"),
    ("the rules leave a late startup touch's earlier tests unexplained", SELECTOR,
     "                    if (ranInAny(map, test, jvms.getValue())) {",
     "                    if (false) {",
     agent_suite, "a change touching a class no test owns first run after a test of its JVM runs every test of that JVM"),
    ("a startup class a JVM first ran after its first test is reported as one every test depends on", SELECTOR,
     "            if (firstTest != null && touch.sequence() <= firstTest",
     "            if (firstTest != null",
     agent_suite, "a startup change one JVM first ran after its first test runs every test without saying every test depends on it"),
    ("startup coverage under the optimistic mode stops forcing", SELECTOR,
     "            if (!loosened.isEmpty()) {",
     "            if (false) {",
     agent_suite, "a change touching startup coverage under the optimistic mode forces a full run"),
    ("startup coverage every test depends on narrows to every test without recording", SELECTOR,
     "        if (startupTouched && selected.containsAll(knownTestIds)) {",
     "        if (false) {",
     agent_suite, "a change touching startup coverage forces a full run when it reaches every test"),
    # At, not after: a test that loads a class in its own window and executes none of it (a
    # reflective check) is dated at its own record.
    ("a test whose own window first touched the class is no longer at or after it", SELECTOR,
     "                if (first != null && position.sequence() >= first) {",
     "                if (first != null && position.sequence() > first) {",
     functional_suite, "a test that only introspects a class another test executes is selected when it changes"),
    ("a test the map cannot place is let go", SELECTOR,
     "            if (positions.isEmpty()) {\n                after.add(test.testId());",
     "            if (positions.isEmpty()) {\n                if (false) after.add(test.testId());",
     agent_suite, "a test the map holds no position for runs whenever something changed"),
    ("a JVM whose loads and reads were not all observed reads as touching nothing", SELECTOR,
     "        boolean unobserved = !loosened.contains(Rule.SHARES_JVM_UNOBSERVED);",
     "        boolean unobserved = false;",
     agent_suite, "a JVM whose touches were not all observed selects every test that ran in it"),
    # The absence rule's side of it: a class a reader parsed was never loaded, so the loaded union
    # alone would call it untested.
    ("a class only read as a class file is proven untested by its absence again", SELECTOR,
     "            if (AgentContract.FIRST_TOUCH_ANY.equals(touch.className())\n"
     "                    || touchMatches(touch.className(), prefix, changedClassPrefixes)) {\n"
     "                return true;",
     "            if (false) {\n                return true;",
     agent_suite, "a class some JVM read the class file of, or may have, is not proven untested by its absence"),
    # A changed class no test executed is dated by its first touches instead of forcing, but only by
    # a touch that names it, on a map one capture wrote, and only where its window is kept.
    ("a JVM whose reads were not all observed dates every changed class no test executed", SELECTOR,
     "            if (AgentContract.FIRST_TOUCH_ANY.equals(touch.className())\n"
     "                    || !matchesSourceFile(touch.className(), prefix, changedClassPrefixes)) {",
     "            if (!AgentContract.FIRST_TOUCH_ANY.equals(touch.className())\n"
     "                    && !matchesSourceFile(touch.className(), prefix, changedClassPrefixes)) {",
     agent_suite, "a class some JVM read the class file of, or may have, is not proven untested by its absence"),
    ("a map merged from two captures dates a changed class no test executed", SELECTOR,
     "        return runs.size() <= 1;",
     "        return true;",
     agent_suite, "a changed class no test executed forces on a map merged from two captures"),
    ("a touch after a JVM's last test dates a changed class no test executed", SELECTOR,
     "                    && (inJvm.higherKey(touch.sequence()) == null || !tornDownByClasses(teardownScopes(ran, touch)))) {",
     "                    && (!tornDownByClasses(teardownScopes(ran, touch)))) {",
     agent_suite, "a changed class no test executed forces when a JVM first touched it after its last test"),
    # A touch between two tests may be the teardown of the class before it, whose tests run it again.
    ("a touch between tests leaves out the tests of the class whose teardown took it", SELECTOR,
     "            scopes.addAll(teardownScopes(ran, touch));",
     "",
     agent_suite, "a changed class first touched between tests runs the tests of the class before the touch"),
    ("a skipped test hides the class whose teardown took a touch", SELECTOR,
     "            if (AgentContract.OUTCOME_SUCCESSFUL.equals(before.outcome())) {\n                break;",
     "            if (true) {\n                break;",
     agent_suite, "a changed class first touched after a skipped test runs the class that ran before it"),
    ("optimistic mode dates a changed class no test executed by the window it drops", SELECTOR,
     "        boolean datesByTouch = !loosened.contains(Rule.SHARES_JVM_CHANGED_CLASS);",
     "        boolean datesByTouch = true;",
     agent_suite, "a changed class no test executed forces under the optimistic mode"),
    # A class defined from bytes no file holds (a proxy, a generated subclass) is seen only here;
    # one loaded from a class directory or a jar is also read through the read hooks.
    ("a stack overflow in the recorder turns the thread's recording off", INSIDE,
     "        headroom(HEADROOM);\n        mine[0] = true;\n",
     "        mine[0] = true;\n        headroom(HEADROOM);\n",
     agent_suite, "a stack that overflows in the recorder leaves the thread recording"),
    ("the agent stops seeing class loads", TOUCH_RECORDER,
     "                        recorder.loaded(name);",
     "                        name.length();",
     agent_suite, "a class definition is a first touch, and a redefinition of a loaded class is not"),
    ("the read hooks are installed with no sink behind them", READ_HOOKS,
     '            holder.getField("SINK").set(null, reads);',
     "            holder.getClass();",
     functional_suite, "a test that reads a class file is selected when the class it reads changes"),
    # A JaCoCo runtime on the test classpath names an agent that never started; the one that did
    # holds the coverage.
    ("a capture behind another JaCoCo runtime records nothing", AGENT_LOOKUP,
     "        if (held == null || !(result.isFound() || result.reason().rtAgentNotStarted)) {",
     "        if (true) {",
     functional_suite, "a capture behind another JaCoCo runtime records a map and a selecting run narrows on it"),
    # The lookup's own scan of the loaded classes is not a test looking up every class.
    ("the agent's own scan of the loaded classes widens every selection", AGENT_LOOKUP,
     "() -> TouchRecorder.JVM.unobserved(held::getAllLoadedClasses);",
     "held::getAllLoadedClasses;",
     functional_suite, "an edit to a test class nothing else names selects its own tests and the tests after them"),
    # Two started agents split the coverage: either one alone leaves classes out of the map.
    ("a capture uses one of two started JaCoCo agents", AGENT_LOOKUP,
     "        if (started.size() > 1) {",
     "        if (false) {",
     agent_suite, "two started agents are refused, since coverage would split between them"),
    ("a capture ends complete with another JaCoCo agent started", CAPTURE_SESSION,
     "            if (another != null) {",
     "            if (false) {",
     agent_suite, "a capture whose agent finds another started by its end is not marked complete"),
    ("an observation the agent could not complete is filed as complete", CAPTURE_SESSION,
     "        if (incomplete != null && !touchesIncomplete) {",
     "        if (false) {",
     agent_suite, "an observation that is not complete says so once, at the first record"),
    # Without the agent attached nothing is observed, which must read as "everything touched".
    ("the agent is no longer attached to a JUnit Platform test JVM", TEST_TASK_WIRING,
     '                (task as Test).jvmArgs("-javaagent:$path")',
     "                (task as Test).path",
     functional_suite, "a test that ran before the changed class was first loaded in its JVM stays skipped"),
    ("a carried failure is matched by the escaped id", COVERAGE_DECODER,
     "        val idOf = { line: String -> Tsv.unescape(testIdOf(line)) }",
     "        val idOf = { line: String -> testIdOf(line) }",
     decoder_suite, "a carried failure finds its test by the id the map escaped"),
    ("touches with no end marker are trusted", COVERAGE_DECODER,
     "        if (lines == null || lines.lastOrNull { it.isNotBlank() } != TOUCHES_COMPLETE) {",
     "        if (lines == null) {",
     decoder_suite, "touches without their end marker touch every class from the first record"),
    ("a class read as a file is no longer dated", COVERAGE_DECODER,
     "                TOUCH_READ -> namesForPath(parts[2]).forEach { name ->\n                    named(name)\n",
     "                TOUCH_READ -> namesForPath(parts[2]).forEach { name ->\n",
     decoder_suite, "a load or a class-file read before a record dates the class at that record"),
    ("a class's first execution no longer dates it", COVERAGE_DECODER,
     "            inScopeClasses.forEach { touch(it, sequence) }",
     "            inScopeClasses.size",
     decoder_suite, "each test is placed at its sequence in its worker's JVM"),
    # A merge keeps an old test's position only with the touches of the JVM it ran in, and two
    # captures must never share a JVM id, or one capture's order dates the other's tests.
    ("a merge drops the positions of tests this run did not recapture", COVERAGE_DECODER,
     "            existing(POSITIONS_FILE).filter { Tsv.split(it).last() !in recaptured }",
     "            existing(POSITIONS_FILE).filter { false }",
     decoder_suite, "a recaptured test replaces its position and a retained one keeps its JVM's touches"),
    ("two captures give their workers the same JVM id", COVERAGE_DECODER,
     "        val run = UUID.randomUUID().toString().substring(0, 8)",
     '        val run = "run"',
     decoder_suite, "a recaptured test replaces its position and a retained one keeps its JVM's touches"),
    # A test retried by test-retry or Develocity runs again in a new JVM of the same task, so one
    # capture can hold a pass and a failure for it. Written as passing, it would be skipped
    # by a change it does not reach; read in the rounds' order, a test that passed and then failed
    # would keep a passing line beside its failing one, and the map would not say it was flaky.
    ("a flaky test is written as passing", COVERAGE_DECODER,
     "                OUTCOME_FLAKY + line.substring(was.length)\n",
     "                OUTCOME_SUCCESSFUL + line.substring(was.length)\n",
     functional_suite, "a test that passed and then failed when its class was retried is flaky, not successful"),
    ("the flaky rule reads the rounds' order", COVERAGE_DECODER,
     "            .filterValues { OUTCOME_SUCCESSFUL in it && OUTCOME_FAILED in it }\n",
     "            .filterValues { it.first() == OUTCOME_FAILED && OUTCOME_SUCCESSFUL in it }\n",
     decoder_suite, "a test that passed and then failed is flaky too, whichever JVM ran first"),
    # the test-class exemption. A test class that declares a test and that nothing else names
    # is instantiated by its engine alone, so its load at discovery opens no window; a lookup by
    # name, a read after discovery or another class's execution of it does. Each mutation below
    # lets such a class narrow when something could reach it.
    ("a test class another class names is exempt again", SELECTION,
     "            !artifacts.namedOutsideItself(prefix)",
     "            true",
     functional_suite, "a test class production code names is not exempt, so its edit selects every test in its JVM"),
    ("the selector dates an exempt class the map holds no test of by named touches", SELECTOR,
     "                if (prefix.equals(testClassOf(id))) {\n                    known.add(prefix);",
     "                if (true) {\n                    known.add(prefix);",
     agent_suite, "a class called exempt that the map holds no test of is dated like any class"),
    ("named touches stop dating an exempt test class", SELECTOR,
     "            for (MapReader.FirstTouch touch : map.namedTouches()) {",
     "            for (MapReader.FirstTouch touch : new ArrayList<MapReader.FirstTouch>()) {",
     agent_suite, "an exempt test class opens its window at its first named touch"),
    # Its own code can hand its Class to a later test, and project code run during discovery is
    # handed every test class; neither leaves a touch, so both date the class.
    ("the selector stops dating an exempt test class by its own first test", SELECTOR,
     "            if (ofChangedOwnClass(test.testId(), exempt, exempt)) {",
     "            if (false) {",
     agent_suite, "an exempt test class opens its window at its own first test, not at its discovery load"),
    ("a test class's own first test stops being recorded as a named touch", COVERAGE_DECODER,
     "                owners.firstOrNull()?.let { if (inScope(it)) touchNamed(it, sequence) }",
     "                owners.size",
     decoder_suite, "a test class's own first test dates it, and a later capture of its tests elsewhere keeps that"),
    ("project code run during discovery stops dating what discovery touched", COVERAGE_DECODER,
     "            discovery.touched.forEach { touchNamed(it, 0) }",
     "            discovery.touched.size",
     functional_suite, "a test that depends on what a class orderer read from an edited test class at discovery runs"),
    ("the lookup hooks are installed with no sink behind them", READ_HOOKS,
     '            holder.getField("LOOKUP").set(null, lookups);',
     "            holder.getClass();",
     functional_suite, "a test class looked up by a name built at runtime is dated at that lookup"),
    ("lookups and reads after discovery stop dating a test class", COVERAGE_DECODER,
     "if (inScope(name)) { touch(name, sequence); if (planStarted) touchNamed(name, sequence) } }",
     "if (inScope(name)) { touch(name, sequence) } }",
     decoder_suite, "lookups and reads during discovery do not date a test class, and those after do"),
    ("another class's execution of a test class stops dating it", COVERAGE_DECODER,
     "            inScopeClasses.filter { name -> owners.none { ownedBy(name, it) } }.forEach { touchNamed(it, sequence) }",
     "            owners.size",
     decoder_suite, "lookups and reads during discovery do not date a test class, and those after do"),
    # A Spock specification is the class its features belong to, read alike by capture, selection
    # and the decoder; any other engine's spec segment is not.
    ("any engine's spec segment is read as a class", TEST_CLASS_IDS,
     "earliest(id.indexOf(CLASS_SEGMENT), specSegmentAt(id.indexOf(SPOCK_SPEC)))",
     'earliest(id.indexOf(CLASS_SEGMENT), id.indexOf("[spec:"))',
     agent_suite, "a spec segment under another engine is not a class"),
    ("capture stops scoping a window to a Spock specification", CAPTURE_SESSION,
     "        return TestClassIds.scopeOf(id);",
     '        return id == null || !id.contains("[class:") ? null : TestClassIds.scopeOf(id);',
     agent_suite, "a Spock feature and its iterations are scoped to their specification"),
    ("an edited Spock specification stops being its features' own class", SELECTOR,
     "        return TestClassIds.nameOf(TestClassIds.scopeOf(testId));",
     '        return testId.contains("[class:") ? TestClassIds.nameOf(TestClassIds.scopeOf(testId)) : null;',
     agent_suite, "an edited Spock specification runs its own features and those after it, not those before it"),
    ("a Spock specification stops owning its windows in the decoder", COVERAGE_DECODER,
     "            .mapNotNull { TestClassIds.nameOf(TestClassIds.scopeOf(it)) }",
     '            .filter { "[class:" in it }.mapNotNull { TestClassIds.nameOf(TestClassIds.scopeOf(it)) }',
     decoder_suite, "a Spock specification owns its windows, so its own code there is no named touch"),
    ("touches with no plan start are read as though discovery ended at once", COVERAGE_DECODER,
     "        if (!startRecorded) touchNamed(FIRST_TOUCH_ANY, 0)",
     "        if (false) touchNamed(FIRST_TOUCH_ANY, 0)",
     decoder_suite, "touches that never marked the plan's start date every test class from the start"),
    ("a lookup the agent could not observe stops dating every test class", COVERAGE_DECODER,
     "                TOUCH_LOOKUP -> if (parts[2] == FIRST_TOUCH_ANY) touchNamed(FIRST_TOUCH_ANY, if (planStarted) sequence else 0)",
     "                TOUCH_LOOKUP -> if (parts[2] == FIRST_TOUCH_ANY) Unit",
     decoder_suite, "a lookup the agent could not observe dates every test class from there"),
    ("an engine not known to own its classes no longer falls back", COVERAGE_DECODER,
     "            named[FIRST_TOUCH_ANY] = 0\n",
     "",
     decoder_suite, "a JVM that ran an engine not known to own its classes dates every test class from the start"),
    ("an engine inside a Platform Suite passes for the suite's own", COVERAGE_DECODER,
     "engines.all { it in ENGINES_THAT_OWN_THEIR_CLASSES }",
     "engines.first() in ENGINES_THAT_OWN_THEIR_CLASSES",
     decoder_suite, "an engine inside a Platform Suite is judged by its own name, not the suite's"),
    ("lookups the agent could not observe are filed as observed", CAPTURE_SESSION,
     "        if (touches.lookupsIncomplete() != null && !lookupsIncomplete) {",
     "        if (false) {",
     agent_suite, "lookups the agent could not observe are filed as a lookup of every class"),
    ("a call that can reach any class no longer counts as a lookup of every class", TOUCH_RECORDER,
     "            } else {\n                touchNamed(AgentContract.TOUCH_LOOKUP, AgentContract.FIRST_TOUCH_ANY);",
     "            } else {\n                named.hashCode();",
     agent_suite, "a call that can reach any class, such as the whole loaded set, counts as a lookup of every class"),
    # A class file read by anything but the JDK's own loaders is a read; calling every read a load
    # would drop the reader's touch.
    ("every class-file read is taken for the JDK defining a class", RESOURCE_READS,
     "    private static boolean definingAClass() {",
     "    private static boolean definingAClass() {\n        if (true) { return true; }",
     functional_suite, "a test that reads a class file is selected when the class it reads changes"),
    # Only the JDK's own frames may stand between a class-file read and the JDK's definition: a
    # loader override, a transformer or a URL handler running inside the definition is a reader.
    ("project code running inside a class definition is taken for the JDK reading the class", RESOURCE_READS,
     "                    if (!JdkCode.isJdk(frame.getDeclaringClass())) {",
     "                    if (false) {",
     agent_suite, "a class file read by project code running inside a class definition is a read"),
    # The agent's own leading frames are passed over; judging them as the project's would take every
    # JDK definition read for a reader's read.
    ("the agent's own frames are taken for project code standing inside a class definition", RESOURCE_READS,
     "                    if (!pastAgent && frame.getClassName().startsWith(AGENT_PACKAGE)) {",
     "                    if (false) {",
     agent_suite, "a class file read with only the JDK's frames between it and the definition is not a read"),
    # a channel the agent cannot follow is either observed or, once used, dates every class.
    # A child process runs out of sight, so it touches every class from the record it started in.
    ("a child process no longer touches every class", TOUCH_RECORDER,
     '            touch(AgentContract.TOUCH_ALL, "a child process was started");',
     '            if (false) touch(AgentContract.TOUCH_ALL, "a child process was started");',
     agent_suite, "a child process touches every class, once"),
    # Byte Buddy's attacher is the one child trusted: started by ByteBuddyAgent at a version
    # reviewed, with the reviewed command, in an environment that adds no launcher options.
    ("every child process counts as reviewed", TOUCH_RECORDER,
     "            if (outer && ReviewedChildren.reviewed(ReviewedChildren.caller(), command)) {",
     "            if (outer) {",
     agent_suite, "a child process touches every class, once"),
    ("a reviewed command matches without its caller", REVIEWED_CHILDREN,
     '            if (caller == null || !(caller.getName().equals(CALLER) || caller.getName().startsWith(CALLER + "$"))) {',
     "            if (caller == null) {",
     agent_suite, "the attacher started by another class touches every class"),
    ("the reviewed version is not checked", REVIEWED_CHILDREN,
     "            return reviewedVersion(home, source);",
     "            return true;",
     agent_suite, "the attacher of a Byte Buddy version not reviewed, or of none read, is not reviewed"),
    ("a native agent's attacher counts as reviewed", REVIEWED_CHILDREN,
     '            if (!"false".equals(c[8])) {',
     "            if (false) {",
     agent_suite, "any other command from ByteBuddyAgent is not reviewed"),
    ("the inherited launcher options are not checked", REVIEWED_CHILDREN,
     "            if (launcherOptions) {",
     "            if (false) {",
     agent_suite, "the attacher is not reviewed while the environment sets launcher options"),
    # A ByteBuddyAgent a sandbox defined with no code source is tied to the jar whose entry holds
    # exactly the bytes defined, which the load observer kept.
    ("a caller with no code source is never tied to a jar", REVIEWED_CHILDREN,
     "                : definedFrom(caller);",
     "                : null;",
     agent_suite, "the attacher of a ByteBuddyAgent a sandbox defined from its jar's bytes, with no code source, is reviewed"),
    ("a caller with no code source is tied to a jar without its bytes compared", REVIEWED_CHILDREN,
     "        if (!Arrays.equals(defined, held)) {",
     "        if (false) {",
     agent_suite, "the attacher of a ByteBuddyAgent defined with no code source from bytes no reviewed jar holds is not reviewed"),
    ("the load observer keeps no bytes of a caller defined with no code source", TOUCH_RECORDER,
     "                        ReviewedChildren.defined(loader, name, domain, bytes);\n",
     "",
     functional_suite, "a test that mocks inline inside a sandbox that defines Mockito with no code source does not select every later test"),
    # A Spring scan's read of a class file dates the class apart from a touch. Each half that widens
    # what counts as such a read, or what it lifts, fails toward a skipped test.
    ("a Spring reader of a release outside the review counts as reviewed", REVIEWED_READERS,
     "                    && versions.contains(of.getImplementationVersion()) && home(reader) != null;",
     "                    && home(reader) != null;",
     agent_suite, "the same reader from a release outside the review is a touch"),
    ("a project's code between the open and the reader is passed over", REVIEWED_READERS,
     "            if (!read(owner.getName(), frame.getMethodName()) || !REVIEWED.get(owner)) {\n"
     "                return false;",
     "            if (!read(owner.getName(), frame.getMethodName()) || !REVIEWED.get(owner)) {\n"
     "                continue;",
     agent_suite, "a resource of the project's between the reader and the file is a touch"),
    ("the ClassFile reader of a release outside the review counts as reviewed", REVIEWED_READERS,
     "                    && versions.contains(of.getImplementationVersion()) && home(reader) != null;",
     "                    && (versions == CLASS_FILE_VERSIONS || versions.contains(of.getImplementationVersion()))\n"
     "                    && home(reader) != null;",
     agent_suite, "the ClassFile reader from a release outside the review is a touch"),
    ("a reader's read method called outside its constructor counts as the reader's read", REVIEWED_READERS,
     "            if (caller.getDeclaringClass() != owner || !\"<init>\".equals(caller.getMethodName())) {",
     "            if (caller.getDeclaringClass() != owner) {",
     agent_suite, "the ClassFile reader's read called from anywhere but its constructor is a touch"),
    ("a reader of the reviewed name that opens the file itself counts as reviewed", REVIEWED_READERS,
     "            if (resources.isEmpty() || !frames.hasNext()) {",
     "            if (!frames.hasNext()) {",
     agent_suite, "a reader of the reviewed name that opens the file without a resource is a touch"),
    ("one reader's read method counts as the other reader's", REVIEWED_READERS,
     "        return ASM_READER.equals(owner) ? ASM_READ.equals(method)\n"
     "                : CLASS_FILE_READER.equals(owner) && CLASS_FILE_READ.equals(method);",
     "        return (ASM_READER.equals(owner) || CLASS_FILE_READER.equals(owner))\n"
     "                && (ASM_READ.equals(method) || CLASS_FILE_READ.equals(method));",
     agent_suite, "each reader's read method is reviewed for that reader only"),
    ("a scan's read of a class entry in a jar is a touch", RESOURCE_READS,
     "                        recorder.touchNamed(readKind(entry.getName()), entry.getName());",
     "                        recorder.touchNamed(AgentContract.TOUCH_READ, entry.getName());",
     functional_suite, "a body change to a bean in a sibling module's jar runs only the test whose context loads it"),
    ("a later touch of a class only a scan read first is dropped with the read", MAP_READER,
     "                if (other != null) {\n"
     "                    kept.add(touch.jvm(), other, touch.className());",
     "                if (false) {\n"
     "                    kept.add(touch.jvm(), other, touch.className());",
     agent_suite, "a later load in the same JVM dates the class from the load"),
    ("a changed class no test recorded loses its scan's window", SELECTOR,
     "            unchanged.removeIf(name -> matchesSourceFile(name, prefix, changedClassPrefixes));\n",
     "",
     agent_suite, "a changed class no test recorded keeps its read's window, as before"),
    ("changed bytes are lifted as only scanned in a test JVM that runs Spring in AOT mode", SELECTION,
     "    if (candidates.isEmpty() || springAot || artifacts.runsCodeInUnobservedJvms()) return MetadataVerdicts(unchanged, emptySet())",
     "    if (candidates.isEmpty() || artifacts.runsCodeInUnobservedJvms()) return MetadataVerdicts(unchanged, emptySet())",
     functional_suite, "the same bytes force a full run in a test JVM that runs Spring in AOT mode"),
    ("changed bytes a capturing JVM loaded are lifted as only scanned", SELECTOR,
     "        if (loaded == null || !map.unionSpeaksFor(name) || loaded.contains(name)) {",
     "        if (loaded == null || !map.unionSpeaksFor(name)) {",
     agent_suite, "the same bytes force when a capturing JVM loaded the class"),
    ("changed bytes nothing read are lifted as only scanned", SELECTOR,
     "        if (!map.metadataRead(name)) {",
     "        if (false) {",
     agent_suite, "the same bytes force when no scan read them"),
    ("changed bytes something else read are lifted as only scanned", SELECTOR,
     "        for (MapReader.FirstTouch touch : map.firstTouches()) {\n"
     "            if (name.equals(touch.className())) {\n"
     "                return false;",
     "        for (MapReader.FirstTouch touch : map.firstTouches()) {\n"
     "            if (name.equals(touch.className())) {\n"
     "                continue;",
     agent_suite, "the same bytes force when anything but the reader read them"),
    ("the child-process hook no longer passes the command", READ_HOOKS,
     '            + "[Ljava/lang/ProcessBuilder$Redirect;Z)Ljava/lang/Process;", "0"},',
     '            + "[Ljava/lang/ProcessBuilder$Redirect;Z)Ljava/lang/Process;", "-2"},',
     functional_suite, "a test that mocks inline does not select every later test in its JVM"),
    ("the child-process hook is installed with no sink behind it", READ_HOOKS,
     '            holder.getField("PROCESS").set(null, processes);',
     "            holder.getClass();",
     functional_suite, "a test that starts a child process selects every later test in its JVM"),
    # A second copy of a class, defined by a loader of the host's own, reaches it as a lookup does.
    ("a class another loader defines is filed as an ordinary load", TOUCH_RECORDER,
     "                        recorder.definedElsewhere(name);",
     "                        recorder.loaded(name);",
     functional_suite, "a class loader that defines its own copy of a test class dates that class"),
    ("a class another loader defined no longer dates it", COVERAGE_DECODER,
     "                TOUCH_DEFINED -> named(parts[2])",
     "                TOUCH_DEFINED -> Unit",
     decoder_suite, "a class another loader defined dates it as a lookup would, and a child process dates everything"),
    ("a class defined from bytes with no readable name is dropped", TOUCH_RECORDER,
     "                        recorder.touch(AgentContract.TOUCH_ALL, UNNAMED);",
     "                        recorder.hashCode();",
     agent_suite, "a class defined from bytes no name can be read from touches every class"),
    ("a hidden class is no longer kept by the name in its bytes", TOUCH_RECORDER,
     "                touchNamed(AgentContract.TOUCH_DEFINED, name.replace('/', '.'));",
     "                name.length();",
     agent_suite, "a hidden class defined from outside the JDK is kept by the name in its bytes, and the JDK's own are not"),
    ("a call from outside the JDK is taken for the JDK's own", TOUCH_RECORDER,
     "        return caller != null && !throughAProxy[0] && JdkCode.isJdk(caller);",
     "        return caller != null && !throughAProxy[0];",
     agent_suite, "a hidden class defined from outside the JDK is kept by the name in its bytes, and the JDK's own are not"),
    # Reflection and method-handle frames call on someone else's behalf, and a method reference's
    # proxy is hidden: judged as the caller, either made a test's own call look like the JDK's.
    ("a call made through a method handle is taken for the JDK's own", TOUCH_RECORDER,
     "                    } else if (frame != hooked && !passesOver(frame)) {",
     "                    } else if (frame != hooked) {",
     agent_suite, "a hooked method called through reflection or a method handle is judged by who called it"),
    # A proxy dispatches to a handle its maker chose: JDK code that calls the proxy did not ask
    # for the hooked call, so a walk that passed over a proxy class records it.
    ("a hooked call through a proxy JDK code calls is taken for the JDK's own", TOUCH_RECORDER,
     "        return caller != null && !throughAProxy[0] && JdkCode.isJdk(caller);",
     "        return caller != null && JdkCode.isJdk(caller);",
     agent_suite, "a hooked method reached through an interface proxy that JDK code calls is judged as the project's"),
    ("a varargs collector, a constant bootstrap or an interpreted lambda form is taken for the caller", TOUCH_RECORDER,
     '        return name.startsWith("java.lang.invoke.")',
     '        return name.startsWith("java.lang.invoke.none.")',
     agent_suite, "a hooked method called through reflection or a method handle is judged by who called it"),
    ("a method reference handed to JDK code is taken for the JDK's own", TOUCH_RECORDER,
     "                    StackWalker.Option.SHOW_HIDDEN_FRAMES)).walk(frames -> {",
     "                    StackWalker.Option.RETAIN_CLASS_REFERENCE)).walk(frames -> {",
     agent_suite, "a hooked method called through reflection or a method handle is judged by who called it"),
    # The same three, each where a real Gradle build selects the test it would skip. Showing
    # hidden frames shows reflection frames too, so the walk must pass over both: a hidden copy
    # defined through Method.invoke or a method handle, and the foreign-function API reached through
    # a method reference JDK code calls.
    ("a call made through a method handle is taken for the JDK's own, functional", TOUCH_RECORDER,
     "                    } else if (frame != hooked && !passesOver(frame)) {",
     "                    } else if (frame != hooked) {",
     functional_suite, "a hidden copy of a class defined through Method invoke dates that class"),
    ("a varargs collector, a constant bootstrap or an interpreted lambda form is taken for the caller, functional",
     TOUCH_RECORDER,
     '        return name.startsWith("java.lang.invoke.")',
     '        return name.startsWith("java.lang.invoke.none.")',
     functional_suite, "a hidden copy of a class defined through a method handle dates that class"),
    ("a method reference handed to JDK code is taken for the JDK's own, functional", TOUCH_RECORDER,
     "                    StackWalker.Option.SHOW_HIDDEN_FRAMES)).walk(frames -> {",
     "                    StackWalker.Option.RETAIN_CLASS_REFERENCE)).walk(frames -> {",
     functional_suite, "the foreign-function API reached through a method reference JDK code calls selects"),
    ("native code reached through the foreign-function API no longer touches every class", TOUCH_RECORDER,
     '                touch(AgentContract.TOUCH_ALL, "native code was reached through the foreign-function API"\n'
     '                        + (from != null ? ": from " + from.getName() : ""));',
     "                touchNamed(AgentContract.TOUCH_LOOKUP, AgentContract.FIRST_TOUCH_ANY);",
     agent_suite, "native code reached through the foreign-function API from outside the JDK touches every class"),
    # Native code reads any file out of sight, so a native library touches every class from its
    # load unless its sources were reviewed and it is loaded by the class that ships with it.
    ("a native library not on the reviewed list no longer touches every class", TOUCH_RECORDER,
     # Re-anchored: the cause's wording moved to the contract the audit reads it by.
     "                touch(AgentContract.TOUCH_ALL, AgentContract.NATIVE_UNREVIEWED + file\n"
     "                        + (caller != null ? AgentContract.NATIVE_LOADED_BY + caller.getName() : \"\"));",
     "                touchNamed(AgentContract.TOUCH_LOOKUP, AgentContract.FIRST_TOUCH_ANY);",
     agent_suite, "a native library that is not on the reviewed list touches every class from its load"),
    # A native load is judged by what the JDK opened: a by-name attempt that found no file is
    # not one, and a library the JDK did open always is.
    # netty-tcnative's BoringSSL build counts only by its bytes, against the resource of the one
    # jar that declares that artifact at a version reviewed; its OpenSSL build shares its names.
    ("a tcnative library is identified without comparing its bytes", JAR_IDENTITY,
     "                    if (x != y) {\n                        return \"\";",
     "                    if (false) {\n                        return \"\";",
     agent_suite, "a library whose bytes differ, or that no jar holds, is not identified"),
    ("the jar holding the bytes may be any artifact", JAR_IDENTITY,
     "            if (!artifact.equals(declared)) {",
     "            if (false) {",
     agent_suite, "the same bytes in a jar of the OpenSSL build or of two artifacts are not identified"),
    ("a jar declaring two artifacts identifies the library", JAR_IDENTITY,
     "                if (declared != null) {\n                    return jar.getName() + \" declares more",
     "                if (false) {\n                    return jar.getName() + \" declares more",
     agent_suite, "the same bytes in a jar of the OpenSSL build or of two artifacts are not identified"),
    ("any version of the BoringSSL build is identified", JAR_IDENTITY,
     "            return artifact + \" \" + version + \" is not a version reviewed\";",
     "            return null;",
     functional_suite, "netty-tcnative's BoringSSL build at a version nobody reviewed selects every later test"),
    ("netty-tcnative is listed by its name alone", REVIEWED_LIBRARIES,
     "\"libnetty_tcnative(_[a-z0-9_]+)?[0-9]*\\\\.(so|dylib|jnilib)\",\n            \"identity:io.netty\", \"netty-tcnative-boringssl-static\", \"2.0.84.Final,2.0.85.Final,2.0.86.Final,2.0.87.Final\"},",
     "\"libnetty_tcnative(_[a-z0-9_]+)?[0-9]*\\\\.(so|dylib|jnilib)\"},",
     agent_suite, "netty-tcnative not identified as the BoringSSL build by its bytes touches every class from its load"),
    # The host's compression libraries count for RocksDB only at a version reviewed.
    ("a host compression library counts at any version", REVIEWED_LIBRARIES,
     "\"libz\\\\.so\\\\.1\\\\.(2\\\\.11|3)|",
     "\"libz\\\\.so(\\\\.[0-9.]+)?|",
     agent_suite, "the host's compression libraries RocksDB loads count only at a version reviewed, by RocksDB itself"),
    ("a library the JDK resolved and opened is not judged", TOUCH_RECORDER,
     "    void resolved(Object loaded) {\n        judgeLoad(loaded);\n",
     "    void resolved(Object loaded) {\n",
     functional_suite, "a test that loads a native library not on the reviewed list selects every later test in its JVM"),
    ("a load that opened nothing is judged as one", READ_HOOKS,
     "        body.visitVarInsn(Opcodes.ALOAD, 0);\n        body.visitJumpInsn(Opcodes.IFNULL, done);\n",
     "        body.visitVarInsn(Opcodes.ALOAD, 0);\n        body.visitInsn(Opcodes.POP);\n",
     # On Linux the JDK drops a missing file before this method; on macOS it reaches it.
     agent_suite, "the holder reports a library the JDK opened, and nothing for a miss"),
    ("every attempt is judged though the JDK's resolution is hooked", TOUCH_RECORDER,
     "        if (!resolving) {\n            judgeLoad(loaded);",
     "        if (true) {\n            judgeLoad(loaded);",
     agent_suite, "once the JDK's resolution is hooked, an attempt is not a load and only a library it opened counts"),
    ("the native-library hook is installed with no sink behind it", READ_HOOKS,
     '            holder.getField("RESOLVED").set(null, resolved);',
     "            holder.getClass();",
     functional_suite, "a test that loads a native library not on the reviewed list selects every later test in its JVM"),
    ("a native library the host loads is taken for one the JDK loads", TOUCH_RECORDER,
     "            if (caller != null && JdkCode.isJdk(caller)) {",
     "            if (caller != null) {",
     agent_suite, "a native library that is not on the reviewed list touches every class from its load"),
    # A scanner's own zip code reads entries no hook sees; an archive is known by its content, not
    # its name, and a jar nested in one counts too.
    # Re-anchored: the content test moved to a class the plugin shares.
    ("an archive the test opens itself counts only when its name ends in .jar", RESOURCE_READS,
     '            boolean archive = path.endsWith(".jar") || ZipContent.holdsAZip(file);',
     '            boolean archive = path.endsWith(".jar");',
     functional_suite, "a test that reads a class out of a zip with its own zip code is selected when the class changes"),
    ("an archive a JDK zip entry holds is taken for a plain entry", RESOURCE_READS,
     "                    if (entryHoldsAZip(zip, entry)) {",
     "                    if (false) {",
     agent_suite, "an archive entry that is an archive itself counts as every class in the outer archive"),
    ("a jar nested in an archive a scanner opened is not listed", COVERAGE_DECODER,
     "        if (depth > MAX_ARCHIVE_DEPTH) return null",
     "        return emptyList()",
     functional_suite, "a test that reads a class out of a jar nested in an archive with no extension is selected when it changes"),
    # The JDK's own code is the code its runtime image holds: the boot class path, a patched
    # module and an upgraded one put other code on the JDK's loaders, so the loader alone cannot say.
    ("a class outside the image's java and jdk modules is judged by its loader alone", JDK_CODE,
     "        if (!module.isNamed() || !imageModule(module.getName())) {\n"
     "            return false;\n"
     "        }\n"
     "        URL file = lookup.apply(type);\n"
     '        return file != null && "jrt".equals(file.getProtocol());',
     "        return true;",
     agent_suite, "a class on the boot class path is not the JDK's own"),
    ("a class outside the image's java and jdk modules is judged by its loader alone, functional", JDK_CODE,
     "        if (!module.isNamed() || !imageModule(module.getName())) {\n"
     "            return false;\n"
     "        }\n"
     "        URL file = lookup.apply(type);\n"
     '        return file != null && "jrt".equals(file.getProtocol());',
     "        return true;",
     functional_suite, "a native library loaded by a class on the boot class path selects every later test in its JVM"),
    ("a class outside the image's java and jdk modules is judged by its loader alone, appended at run time", JDK_CODE,
     "        if (!module.isNamed() || !imageModule(module.getName())) {\n"
     "            return false;\n"
     "        }\n"
     "        URL file = lookup.apply(type);\n"
     '        return file != null && "jrt".equals(file.getProtocol());',
     "        return true;",
     functional_suite,
     "a native library loaded by a class an agent appends to the bootstrap search selects every later test in its JVM"),
    ("a test JVM that patches an image module is observed as complete", TOUCH_RECORDER,
     "            incomplete = hooks.reads != null ? hooks.reads : JdkCode.imageAltered();",
     "            incomplete = hooks.reads;",
     functional_suite, "a test JVM that patches the JDK's base module runs every test after a change"),
    ("a patched class is taken for the JDK's own", JDK_CODE,
     '        return file != null && "jrt".equals(file.getProtocol());',
     "        return true;",
     jdk_identity_suite, "a class patched into java.base is not the JDK's own"),
    ("an image module the application loader defines is taken for the JDK's own", JDK_CODE,
     "        if (loader != null && loader != PLATFORM) {",
     "        if (false) {",
     agent_suite, "an image module the application loader defines is the project's"),
    ("a module outside java and jdk is taken for the JDK's own", JDK_CODE,
     '        return name.startsWith("java.") || name.startsWith("jdk.");',
     "        return true;",
     agent_suite, "only java and jdk modules are the JDK's"),
    # A hidden class stands for its nest host's file, and code outside the JDK can join a JDK nest.
    ("a hidden class the project defined into a JDK nest is taken for the JDK's own", JDK_CODE,
     "        if (PROJECT_DEFINED.contains(baseName(type))) {",
     "        if (false) {",
     jdk_identity_suite, "a hidden class defined from outside the JDK into a JDK nest is not the JDK's own"),
    ("a class named like a proxy is passed over", JDK_CODE,
     "        return isJdk(frame) || java.lang.reflect.Proxy.isProxyClass(frame) || methodHandleProxy(frame);",
     "        return true;",
     agent_suite, "a class that only carries a proxy's name is judged as the caller"),
    # Cost, not safety: the JDK's hidden classes judged the project's record what the JDK does.
    ("the JDK's own hidden classes count as the project's", JDK_CODE,
     "        return host != type && !hidden(host) ? host : null;",
     "        return null;",
     agent_suite, "the JDK's own hidden classes are the JDK's"),
    ("the JDK's own lambda forms count as the project's", JDK_CODE,
     '        if (host == type && type.getClassLoader() == null && "java.lang.invoke".equals(type.getPackageName())) {',
     "        if (false) {",
     agent_suite, "the JDK's own lambda forms are the JDK's"),
    # Code inside a patched or upgraded image module passes no hook, so the capture is incomplete.
    ("an upgraded image module is observed as complete", JDK_CODE,
     '            if (argument.startsWith("--upgrade-module-path")) {',
     "            if (false) {",
     agent_suite, "an upgrade module path marks the capture incomplete"),
    ("arguments that cannot be read are taken for an unaltered image", JDK_CODE,
     '            return "the JVM\'s own arguments could not be read: " + t;',
     "            return null;",
     agent_suite, "arguments that cannot be read mark the capture incomplete"),
    ("a patched system module is observed as complete", JDK_CODE,
     "            if (patchesSystemModule(argument)) {",
     "            if (false) {",
     agent_suite, "a patch of the base module marks the capture incomplete"),
    # Each entry this list gained after its first review, struck out: its test must fail.
    ("Netty's macOS DNS resolver is not reviewed", REVIEWED_LIBRARIES,
     '"libnetty_resolver_dns_native_macos(_(x86_64|aarch_64))?[0-9]*\\\\.(dylib|jnilib)"',
     '"libnetty_resolver_dns_native_macos_struck"',
     functional_suite, "Netty's macOS DNS resolver and Amazon Corretto Crypto Provider narrow as reviewed libraries"),
    ("Robolectric's native runtime is not reviewed", REVIEWED_LIBRARIES,
     '"librobolectric-nativeruntime\\\\.(so|dylib)"',
     '"librobolectric-nativeruntime_struck"',
     agent_suite, "every reviewed entry matches the names its loader gives the file, and nothing else"),
    ("JavaFX's software renderer is not reviewed", REVIEWED_LIBRARIES,
     '"lib(prism_sw|decora_sse|prism_common|javafx_iio)\\\\.(so|dylib)"',
     '"libprism_sw_struck"',
     agent_suite, "every reviewed entry matches the names its loader gives the file, and nothing else"),
    ("JavaFX's text library is reviewed on Linux too", REVIEWED_LIBRARIES,
     '"libjavafx_font\\\\.dylib"',
     '"libjavafx_font\\\\.(so|dylib)"',
     agent_suite, "every reviewed entry matches the names its loader gives the file, and nothing else"),
    # Robolectric's runtime from SDK 35 counts only for a reviewed build's bytes and reviewed classes.
    ("a library identified by its digest is taken on its name alone", TOUCH_RECORDER,
     "            return LibraryDigest.unmet(loaded,",
     "            return true ? null : LibraryDigest.unmet(loaded,",
     agent_suite, "Robolectric's SDK 35 and later runtime of bytes nobody reviewed touches every class from its load"),
    ("any build of a library listed by its digest counts", LIBRARY_DIGEST,
     "        if (!Arrays.asList(digests).contains(digest)) {",
     "        if (false) {",
     agent_suite, "another build of the same name does not count"),
    ("a library listed by its digest may register any class", LIBRARY_DIGEST,
     "                if (!names.contains(listed)) {",
     "                if (false) {",
     agent_suite, "a list naming a class nobody reviewed, or an empty name, does not count"),
    ("a library listed by its digest counts without its class lists", LIBRARY_DIGEST,
     '                return name + " is not set";',
     "                continue;",
     agent_suite, "a list that is not set does not count"),
    ("a library listed by its digest ignores DYLD variables", LIBRARY_DIGEST,
     "        if (redirected != null) {\n            return redirected;\n        }\n        String digest;",
     "        if (false) {\n            return redirected;\n        }\n        String digest;",
     agent_suite, "on macOS a set DYLD variable leaves the library uncounted"),
    ("Amazon Corretto Crypto Provider is not reviewed", REVIEWED_LIBRARIES,
     '"libamazonCorrettoCryptoProvider\\\\.(so|dylib)"',
     '"libamazonCorrettoCryptoProvider_struck"',
     functional_suite, "Netty's macOS DNS resolver and Amazon Corretto Crypto Provider narrow as reviewed libraries"),
    ("a reviewed library's file counts as reviewed whatever class loads it", REVIEWED_LIBRARIES,
     '            boolean own = loadingClass.equals(owner) || loadingClass.startsWith(owner + "$");',
     "            boolean own = true;",
     agent_suite, "a reviewed library's file loaded by any other class touches every class"),
    ("any file a reviewed class loads counts as reviewed", REVIEWED_LIBRARIES,
     "            if (own && PATTERNS[i].matcher(fileName).matches()) {",
     "            if (own) {",
     agent_suite, "every reviewed entry matches the names its loader gives the file, and nothing else"),
    # A conditional reviewed library counts only while the call that would turn its unreviewed
    # feature on is wrapped in the loader that loads it, at a version reviewed, and that call,
    # turned on, touches every class.
    ("a conditional reviewed library counts without its guard", TOUCH_RECORDER,
     "        if (entry.length == 2) {",
     "        if (entry.length > 0) {",
     agent_suite, "SQLite whose guard cannot be armed touches every class from its load"),
    ("a guarded call that turns its feature on is not recorded", TOUCH_RECORDER,
     "            if (Boolean.TRUE.equals(pair[1])) {",
     "            if (Boolean.FALSE.equals(pair[1])) {",
     agent_suite, "SQLite loaded with its guard armed counts as a lookup of every class, until a connection enables extensions"),
    ("a guard class defined without its guard is not recorded", TOUCH_RECORDER,
     "            touch(AgentContract.TOUCH_ALL, (String) why);",
     "            why.getClass();",
     agent_suite, "a guard class defined without its guard touches every class"),
    # Every way SQLite's driver names a database file is wrapped too, and the file counts as read: it is
    # opened by native code alone, which no read hook sees.
    ("a database SQLite opens is not handed over", GUARD_HOOKS,
     '        {"org/sqlite/core/NativeDB", "_open_utf8", "([BI)V", DATABASE_NAME},\n',
     "",
     agent_suite, "each native that names a database hands its name or its SQL over before it runs"),
    ("a restore hands over the database it restores into", GUARD_HOOKS,
     '                handedOver = "[B".equals(type.getDescriptor()) ? at : handedOver;',
     '                handedOver = "[B".equals(type.getDescriptor()) && handedOver < 0 ? at : handedOver;',
     agent_suite, "each native that names a database hands its name or its SQL over before it runs"),
    ("SQLite counts as guarded with only its first native wrapped", TOUCH_RECORDER,
     "            for (String[] wrap : GuardHooks.wrapsFor(guardClass)) {",
     "            for (String[] wrap : GuardHooks.wrapsFor(guardClass).subList(0, 1)) {",
     agent_suite, "SQLite without one of the natives that name a file touches every class from its load"),
    ("a file SQL names other than by a literal is passed over", SQLITE_FILES,
     "        return end < 0 || !word(sql, blanks(sql, end + 1), AS) ? null",
     "        return end < 0 ? NONE : !word(sql, blanks(sql, end + 1), AS) ? null",
     agent_suite, "ATTACH of anything but a literal cannot be told"),
    ("a literal that is only part of an expression names the file", SQLITE_FILES,
     "        return end < 0 || !word(sql, blanks(sql, end + 1), AS) ? null",
     "        return end < 0 ? null",
     agent_suite, "ATTACH of anything but a literal cannot be told"),
    ("a column named attach is taken for the statement", SQLITE_FILES,
     "                boolean attach = starts && word(sql, i, ATTACH);",
     "                boolean attach = word(sql, i, ATTACH);",
     agent_suite, "either word in a string, a comment or a name is no statement"),
    ("a string is no token of its own, so the word in one counts", SQLITE_FILES,
     "            } else if (b == '\\'' || b == '\"' || b == '`' || b == '[') {",
     "            } else if (b == '[') {",
     agent_suite, "either word in a string, a comment or a name is no statement"),
    ("a database URI that turns back from memory names no file", SQLITE_FILES,
     '                mode = parameter.substring("mode=".length());',
     '                mode = mode == null ? parameter.substring("mode=".length()) : mode;',
     agent_suite, "a URI whose last mode is not plainly memory is a file"),
    ("a database's URI is recorded with its parameters", SQLITE_FILES,
     "        if (!memory && question < 0 && fragment < 0 || new File(name).exists()) {",
     "        if (!memory) {",
     agent_suite, "a file URI is its path, and its spelling where that can be a file's name"),
    ("a database that cannot be told is no read", TOUCH_RECORDER,
     "                touchNamed(AgentContract.TOUCH_RESOURCE, AgentContract.FIRST_TOUCH_ANY);\n                return;",
     "                return;",
     agent_suite, "a database that cannot be told is a read of every file, and no SQL is kept"),
    ("a database's journal and log are not read", RESOURCE_READS,
     'new String[] {"", "-journal", "-wal"}',
     'new String[] {""}',
     agent_suite, "a database SQLite opens or attaches is read with its journal and its log"),
    ("recording a database opens it, which drops SQLite's locks", RESOURCE_READS,
     "        places.add(absolute);\n        try {",
     "        places.add(absolute);\n        try (java.io.FileInputStream opened = new java.io.FileInputStream(absolute)) {",
     agent_suite, "recording a database opens no file"),
    ("a query of an open database's size looks into it", RESOURCE_READS,
     "!forms.isEmpty() && !isDatabase(file, forms)",
     "!forms.isEmpty()",
     agent_suite, "a query of an open database or its lock file does not look into it"),
    ("a file the agent could not name is keyed as a file", COVERAGE_DECODER,
     "                val key = if (path == FIRST_TOUCH_ANY) null else ClasspathFiles.keyOf(rootDir, path)\n                if (key == null) resource(",
     "                val key = ClasspathFiles.keyOf(rootDir, path)\n                if (key == null) resource(",
     decoder_suite, "a file the JVM could not name reads every file from there"),
    # Netty's in-tree io_uring transport counts as reviewed only for the operations Netty itself
    # submits: any other, an open among them, must report before the ring sees it.
    ("the io_uring entry check lets every operation through", GUARD_HOOKS,
     "        body.visitLookupSwitchInsn(report, allowed, targets);",
     "        body.visitInsn(Opcodes.POP);\n        body.visitJumpInsn(Opcodes.GOTO, proceed);",
     agent_suite, "an operation Netty submits goes on unreported, any other is reported before the body runs"),
    ("the io_uring entry check is not injected", GUARD_HOOKS,
     "                        writeCheck(mv, holder, argument, check[3], allowed);\n",
     "",
     agent_suite, "an operation Netty submits goes on unreported, any other is reported before the body runs"),
    ("an open is among the io_uring operations allowed", GUARD_HOOKS,
     "\"0,2,6,9,10,11,13,14,15,16,19,",
     "\"0,2,6,9,10,11,13,14,15,16,18,19,",
     agent_suite, "no operation that takes a path or names a file is allowed"),
    ("Netty's io_uring loads without its condition", REVIEWED_LIBRARIES,
     "\"libnetty_transport_native_io_uring42(_[a-z0-9_]+)?[0-9]*\\\\.so\",\n            \"io/netty/channel/uring/SubmissionQueue\",\n            \"META-INF/maven/io.netty/netty-transport-classes-io_uring/pom.properties\",\n            \"4.2.18.Final,4.2.19.Final,4.2.20.Final,4.2.21.Final,4.2.22.Final\"},",
     "\"libnetty_transport_native_io_uring42(_[a-z0-9_]+)?[0-9]*\\\\.so\"},",
     agent_suite, "Netty's io_uring at a version nobody reviewed touches every class from its load"),
    ("Netty's io_uring is listed at a version nobody reviewed", REVIEWED_LIBRARIES,
     "\"4.2.18.Final,4.2.19.Final,4.2.20.Final,4.2.21.Final,4.2.22.Final\"},",
     "\"4.2.17.Final,4.2.18.Final,4.2.19.Final,4.2.20.Final,4.2.21.Final,4.2.22.Final\"},",
     functional_suite, "Netty's own io_uring transport at a version nobody reviewed selects every later test"),
    ("the wrapped native no longer reports its argument", GUARD_HOOKS,
     '        body.visitMethodInsn(Opcodes.INVOKEINTERFACE, consumer, "accept", "(Ljava/lang/Object;)V", true);\n'
     '        body.visitLabel(done);',
     "        body.visitInsn(Opcodes.POP2);\n        body.visitLabel(done);",
     agent_suite, "a wrapped native reports its argument before the native runs"),
    ("the renamed native stays public", GUARD_HOOKS,
     "                int hidden = (access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED))\n"
     "                        | Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC;",
     "                int hidden = access;",
     agent_suite, "the renamed native is private and synthetic"),
    ("a guard no JVM could arm counts as armed", GUARD_HOOKS,
     "        if (disarmed != null) {\n            return disarmed;",
     "        if (false) {\n            return disarmed;",
     agent_suite, "no guard is armed where native methods cannot be wrapped"),
    ("a guard class that cannot take the wrap counts as armed", GUARD_HOOKS,
     "            if (!declares(new ClassReader(in), wrap)) {",
     "            if (false) {",
     agent_suite, "a guard is armed in a loader that defined its class wrapped, and in no other"),
    ("a guard class defined without its wrap goes unreported", GUARD_HOOKS,
     '                failures.accept(className.replace(\'/\', \'.\') + " was defined without its guard: " + t);',
     "                t.getClass();",
     agent_suite, "a guard class defined without its native counts as a guard lost"),
    ("a conditional library counts at any version", GUARD_HOOKS,
     "                if (listed.equals(version)) {",
     "                if (version != null) {",
     agent_suite, "only a version reviewed, read beside the guard class, is listed"),
    ("the guard sink is never set", GUARD_HOOKS,
     '.getField("GUARD").set(null, guard);',
     '.getField("GUARD");',
     functional_suite, "a SQLite connection that enables extension loading selects every later test in its JVM"),
    # Gradle's native-platform counts as reviewed only while both natives that hide later reads,
    # a link and a working-directory change, are wrapped, at a version told apart by its natives' hash.
    ("Gradle native-platform is not reviewed", REVIEWED_LIBRARIES,
     '"libnative-platform\\\\.(so|dylib)"',
     '"libnative-platform_struck"',
     functional_suite, "a test that uses Gradle's native-platform and file events narrows as on any reviewed library"),
    ("Gradle file events is not reviewed", REVIEWED_LIBRARIES,
     '"libgradle-fileevents\\\\.(so|dylib)"',
     '"libgradle-fileevents_struck"',
     functional_suite, "a test that uses Gradle's native-platform and file events narrows as on any reviewed library"),
    ("native-platform's link native is not wrapped", GUARD_HOOKS,
     '{"net/rubygrapefruit/platform/internal/jni/PosixFileFunctions", "symlink",',
     '{"net/rubygrapefruit/platform/internal/jni/PosixFileFunctions", "symlink_struck",',
     functional_suite, "a link native-platform makes or a working directory it changes selects every later test"),
    ("native-platform's working-directory native is not wrapped", GUARD_HOOKS,
     '{"net/rubygrapefruit/platform/internal/jni/PosixProcessFunctions", "setWorkingDirectory",',
     '{"net/rubygrapefruit/platform/internal/jni/PosixProcessFunctions", "setWorkingDirectory_struck",',
     functional_suite, "a link native-platform makes or a working directory it changes selects every later test"),
    ("the wrapper loads every argument from one slot each", GUARD_HOOKS,
     "            slot += type.getSize();",
     "            slot += 1;",
     agent_suite, "a wrapped instance native with wide arguments passes each one on in its own slots"),
    ("a conditional library's guard classes after the first are not checked", TOUCH_RECORDER,
     "        for (String guardClass : guardClasses) {",
     "        for (String guardClass : new String[] {guardClasses[0]}) {",
     agent_suite, "native-platform counts as reviewed only while both its link and its working-directory natives are guarded"),
    ("a wrapped native without a boolean argument reports nothing turned on", GUARD_HOOKS,
     '            body.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", "TRUE", "Ljava/lang/Boolean;");',
     '            body.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", "FALSE", "Ljava/lang/Boolean;");',
     agent_suite, "a wrapped native without a boolean first argument reports every call"),
    ("the wrapper passes its arguments on unloaded", GUARD_HOOKS,
     "            body.visitVarInsn(type.getOpcode(Opcodes.ILOAD), slot);\n",
     "",
     agent_suite, "a wrapped native without a boolean first argument reports every call"),
    ("a version constant is not read", GUARD_HOOKS,
     "                    value[0] = (String) constant;",
     "                    value[0] = null;",
     agent_suite, "a version read from a class's string constant is listed only when it is one reviewed"),
    # A looked-up name is a descriptor only with a leading `L` AND a trailing `;`: `LoginTest` in
    # the default package, unwrapped, dates a class that does not exist and lets LoginTest go.
    ("a looked-up name starting with L is unwrapped as if it were a descriptor", COVERAGE_DECODER,
     '        val unwrapped = if (element.startsWith("L") && element.endsWith(";")) {',
     '        val unwrapped = if (element.startsWith("L")) {',
     decoder_suite, "a looked-up name that starts with L is kept whole, and only a descriptor is unwrapped"),
    # Files, FileChannel and a direct provider call all end in the default provider's own methods.
    ("the default file-system provider is no longer hooked", READ_HOOKS,
     '                    into.add(new String[] {Type.getInternalName(k), read[0], read[1], read[2], "SINK"});',
     "                    into.size();",
     functional_suite, "a test that reads a class file through the file-system provider is selected when it changes"),
    # isolated capture. `-Pyoriwake.isolatedCapture` forks a JVM per test class on a run that
    # records the map, so the rule above stays inside one class; it must never change how a
    # selecting run, or a run that captures nothing, runs the host's tests. The map says per JVM
    # whether it was isolated, and only a JVM that ran one class under the flag may say so.
    ("isolated capture no longer forks a JVM per test class", TEST_TASK_WIRING,
     "            test.forkEvery = 1",
     "            test.forkEvery = test.forkEvery",
     functional_suite, "with an isolated map a change reached from one test class selects it and not the classes after it"),
    # A narrowing run has already emptied the records directory by then, so only a selecting run
    # that falls back to capturing shows this.
    ("a selecting run with the isolation flag forks per test class too", TEST_TASK_WIRING,
     "        if (!settings.isolatedCapture || runPlan.selecting) {",
     "        if (!settings.isolatedCapture) {",
     functional_suite, "a selecting run that falls back to capturing keeps the host's fork settings"),
    ("the forks setting leaves an isolated recording at the build's forks", TEST_TASK_WIRING,
     "            forks?.let { test.maxParallelForks = maxOf(test.maxParallelForks, it.resolve()) }",
     "",
     functional_suite, "an isolated recording run takes the forks setting"),
    ("the forks setting raises a Maven selecting run's forkCount", MAVEN_RECORDING,
     "        if (isolated && keepsParallelism == null && (kind == RunPlan.Kind.RECORD || kind == RunPlan.Kind.OBSERVE)) {",
     "        if (isolated && keepsParallelism == null) {",
     maven_suite, "a selecting run keeps the build's forkCount under the forks setting"),
    ("a class that failed beside others in its JVM is said to have failed alone", OUTCOMES,
     "executions.filter { it.bad }.all { it.journal.onlyClass == own }", "true",
     unit_suite, "a failure is alone where every JVM it failed in ran no other class"),
    ("a test whose retry passed alone too is said to need others", OUTCOMES,
     "own != null && id !in settled &&", "own != null &&",
     unit_suite, "a failure is alone where every JVM it failed in ran no other class"),
    ("a class the budget left in a shared JVM is blamed on the budget", SHARED_JVM_ADVICE,
     "            .filter { picked == null || it in picked }\n", "",
     unit_suite, "a failure the setting has no part in is not told of it"),
    ("the only test class of a run is said to need others", SHARED_JVM_ADVICE,
     "if (failed.isEmpty() || ran.size < 2 && outcomes.incomplete.none { it.kind == Outcomes.STOPPED_EARLY }) return null",
     "if (failed.isEmpty()) return null",
     unit_suite, "a failure the setting has no part in is not told of it"),
    ("the command to check with leaves the budget on", SHARED_JVM_ADVICE,
     "picked != null || budgetBeside", "picked != null",
     unit_suite, "a class that failed alone is told how to find out whether it needs the others"),
    ("a complement run speaks of a failure as a recording does", DECODE_RUN,
     "            complementing && ChangeSetFile.complementRecord(mapDir).isFile\n",
     "            false\n",
     unit_suite, "only a recording that gave test classes a JVM of their own speaks of one that failed there"),
    ("a run that kept the build's test JVMs blames the setting for a failure", DECODE_RUN,
     "        if (outcomes != null && !selecting && !capturedNothing) {",
     "        if (outcomes != null) {",
     unit_suite, "only a recording that gave test classes a JVM of their own speaks of one that failed there"),
    ("a declined run within a budget leaves the budget's own map alone", SELECTION_WIRING,
     "    val isolatedCapture = settings.isolatedCapture || settings.isolatedWithinBudget != null",
     "    val isolatedCapture = settings.isolatedCapture",
     functional_suite, "a declined run within a budget records again over the map the budget recorded"),
    ("the isolation flag gives a Maven selecting run a JVM per test class", MAVEN_RECORDING,
     "        val isolated = Declines.property(project, session, SettingNames.ISOLATED_CAPTURE)\n"
     "            ?.let { it.isEmpty() || it.equals(\"true\", ignoreCase = true) } == true\n",
     "        val isolated = Declines.property(project, session, SettingNames.ISOLATED_CAPTURE)\n"
     "            ?.let { it.isEmpty() || it.equals(\"true\", ignoreCase = true) } == true\n"
     "        if (isolated) child(configuration, \"reuseForks\").value = \"false\"\n",
     maven_suite, "a selecting run keeps the build's forkCount under the forks setting"),
    ("a Maven selecting run that captures labels its JVMs isolated", MAVEN_RECORDING,
     "isolated && kind != RunPlan.Kind.SELECT, kind,",
     "isolated, kind,",
     maven_suite, "a selecting run that falls back to capturing labels its map shared"),
    ("a run whose capture a refusal switched off is still isolated", TEST_TASK_WIRING,
     "            if (test.systemProperties[RECORDS_DIR_PROPERTY]?.toString().isNullOrEmpty()) {",
     "            if (false) {",
     functional_suite, "the flag on a run declined over in-JVM parallelism changes nothing"),
    ("a selecting run that captures labels its JVMs isolated", TEST_TASK_WIRING,
     "                isolated = settings.isolatedCapture && !selecting,",
     "                isolated = settings.isolatedCapture,",
     functional_suite, "a selecting run that falls back to capturing labels its map shared"),
    ("a malformed isolation flag reads as on", SETTINGS,
     "    val isolatedCapture: Boolean = parseFlag(ISOLATED_CAPTURE, lookup(ISOLATED_CAPTURE))",
     "    val isolatedCapture: Boolean = lookup(ISOLATED_CAPTURE) != null",
     functional_suite, "an isolatedCapture value that is not a boolean fails the build and names the flag"),
    # What the configuration cache keys on after an edit: a source read directly, or git's answer as an
    # input of a recording run, costs the entry on every edit and changes no result.
    ("each main source is an input of the configuration cache again", JACOCO_SCOPING,
     "            PackageRootsSource.decode(roots)",
     "            deriveRoots(facts.sourceDirs, facts.compiledSourceDirs, facts.buildDirs.values.map(::File))",
     functional_suite, "a build without a test task keeps its entry over an edit"),
    ("git's listing is an input of a recording run's entry again", TEST_TASK_WIRING,
     "            recording = runPlan.asked == RunPlan.Kind.RECORD,\n        )\n        discard",
     "            recording = false,\n        )\n        discard",
     functional_suite, "a recording that reuses its entry after an edit"),
    ("a changed source's text is an input of a selecting run's entry again", SELECTION_WIRING,
     "    val names = changedNames(project, paths, buildMemo)",
     "    val names = ChangedNamesSource.Names.of(ChangeDetection.split(paths, project.rootDir))",
     functional_suite, "a selecting run that reuses its entry decides"),
    ("another module's sources are an input of a selecting run's entry again", CLASSPATH_FACTS,
     "earlyFiles(task.inputs.files, facts.moduleDirectories)", "earlyFiles(task.inputs.files)",
     functional_suite, "a selecting run keeps its entry over edits of another module"),
    ("a file a task reads counts for its module only once it is there", EARLY_FILES,
     'linkedSetOf(File(root, "any"))', "linkedSetOf<File>()",
     unit_suite, "a tree in a module counts for it whatever is there, one above modules for those that have a file"),
    ("a part of a collection counts for its module only by what a condition keeps now", EARLY_FILES,
     "if (modules != null) walk.files else walk.files.filter", "if (false) walk.files else walk.files.filter",
     functional_suite, "a selecting run sees a file a copy names that is there at last"),
    ("a module of a tree with a condition of the build's own counts only once it has a file", EARLY_FILES,
     "            told += without\n", "",
     functional_suite, "a selecting run sees a file a copy names that is there at last"),
    ("a first file in a module below a task's tree is no input of a selecting run's entry", EARLY_FILES,
     "        without.forEach(::name)\n", "        return told\n",
     functional_suite, "a selecting run sees a file a copy names that is there at last"),
    ("one file stands for a directory that has a module in it", EARLY_FILES,
     "                generateSequence(details.file.parentFile)", "                details.stopVisiting()\n                generateSequence(details.file.parentFile)",
     functional_suite, "a task that reads two modules by one directory counts for both"),
    ("what lies in no module is watched for a task that reads the whole repository", EARLY_FILES,
     "if (watched(details.file)) name", "name",
     functional_suite, "a task that reads two modules by one directory counts for both"),
    ("each test task goes through the tree of a task before it again", PROJECT_FACTS,
     "    val moduleDirectories: ModuleDirectories by lazy {\n", "    val moduleDirectories: ModuleDirectories get() = run {\n",
     guard_suite, "a tree many tasks before a test read is gone through twice, however many ask"),
    ("a file the build writes between two test tasks' looks at a tree is seen by none", CLASSPATH_FACTS,
     "        val moved = modules.moved()\n", "        val moved = false\n",
     functional_suite, "a file the build writes as its task graph is ready counts for a test task that asks later"),
    ("the last look at the trees waits for a listener Gradle never runs", CLASSPATH_FACTS,
     "        val runs = graph.allTasks.isEmpty()\n", "        val runs = true\n",
     functional_suite, "a test left out stays left out where a listener of the build configures every task"),
    ("a tree whose names the build changed tells for another it stood for", EARLY_FILES,
     "last.named() != tree || ", "",
     unit_suite, "a tree told before is told again where it holds files of other modules, or its names have changed"),
    ("one tree's modules stand for another of the same root", EARLY_FILES,
     "all.map { Names(it.includes.toSet(), it.excludes.toSet(), it.isCaseSensitive) }.toList()", "emptyList()",
     unit_suite, "a tree is read once for all of its names, and again for others, a condition and the next build"),
    ("a tree stands for another of the same names below another root", EARLY_FILES,
     "            NamedTree(root, all", "            NamedTree(File(\"\"), all",
     unit_suite, "a tree is read once for all of its names, and again for others, a condition and the next build"),
    ("a tree filtered again is taken for the filter alone", EARLY_FILES,
     "generateSequence(this) { (it as? IntersectionPatternSet)?.other }", "sequenceOf(this)",
     unit_suite, "a tree is read once for all of its names, and again for others, a condition and the next build"),
    ("a tree with a condition of the build's own is read once for all", EARLY_FILES,
     "if (all.any { !it.isGradles() || it.hasCondition() })", "if (all.any { !it.isGradles() })",
     unit_suite, "a tree is read once for all of its names, and again for others, a condition and the next build"),
    ("a recording that git could not date says nothing", WORKING_TREE_GRADLE,
     "        failure = failure ?: failed\n", "",
     functional_suite, "a recording without a repository says what git could not answer"),
    ("the names a changed source declares are no input of the entry", CHANGED_NAMES,
     "(change.classPrefixes.sorted() + ", "(listOf<String>() + ",
     unit_suite, "the names of a change set move with its declarations"),
    ("no package and the default package read back alike", PACKAGE_ROOTS,
     "value.split('\\n').dropLast(1)", "value.split('\\n')",
     unit_suite, "package roots read back as they were"),
    ("an included build's tests get the scope of the build that includes it", JACOCO_SCOPING,
     "SCOPE_KEY + project.rootDir.path", "SCOPE_KEY",
     functional_suite, "an included build's tests are scoped to its own packages"),
    # The start parameter is no input of the configuration cache: without the two reads an entry made
    # with the mode on the command line serves a run that takes the same value from elsewhere.
    ("where a mode comes from is no input of the configuration cache", SETTINGS,
     "            if (given(MODE) != null && !parseFlag(DISABLED, given(DISABLED))) {",
     "            if (false) {",
     functional_suite, "a mode a later run sets only as a daemon property is refused"),
    ("a disabled build reads where a mode would come from", SETTINGS,
     "            if (given(MODE) != null && !parseFlag(DISABLED, given(DISABLED))) {",
     "            if (true) {",
     functional_suite, "a disabled build leaves no configuration cache report at the root"),
    # isolated capture within a budget. `-Pyoriwake.isolatedCaptureBudget` moves the test classes
    # the previous map ranks widest out of the test task into a companion task, one JVM each, into
    # the same records; the decode labels those JVMs isolated. A picked class that never runs leaves
    # its tests out of the map, which is safe but undoes the narrowing.
    ("the budget is ignored", SETTINGS,
     "    }?.takeIf { it > 1.0 }",
     "    }?.takeIf { false }",
     functional_suite, "a budgeted recording runs the picked class in its own JVM"),
    ("picked classes are recorded as shared", DECODE_RUN,
     "                isolated = isolated || pick?.classes.orEmpty().isNotEmpty(),",
     "                isolated = isolated,",
     functional_suite, "a budgeted recording labels the picked class's JVM isolated and the rest shared"),
    ("picked classes are excluded and never run", ISOLATED_COMPANION,
     "        project.tasks.named(testName).configure { it.finalizedBy(name) }",
     "",
     functional_suite, "a budgeted recording keeps the picked class's tests in the map"),
    ("a budgeted recording whose picked class's JVM died is up to date", TEST_TASK_WIRING,
     "        test.outputs.upToDateWhen { !left.isFile }\n",
     "",
     functional_suite, "a budgeted recording whose picked class's JVM died runs again on the next build"),
    ("a budgeted recording is never up to date", ISOLATED_COMPANION,
     "            task.doLast(YORIWAKE_ACTION) { left.delete() }",
     "",
     functional_suite, "another budget records again"),
    ("a test task switched off takes the picked classes with it", ISOLATED_COMPANION,
     "            task.enabled = true\n",
     "",
     functional_suite, "a build that switches off every test task but its own still runs the picked class"),
    ("the isolated JVMs write into the test task's JaCoCo file", TEST_TASK_WIRING,
     "IsolatedPick.ownCoverageFile(IsolatedPick.withoutDebugger(test.allJvmArgs), companion)",
     "IsolatedPick.withoutDebugger(test.allJvmArgs)",
     functional_suite, "another budget records again"),
    ("a list of failures is complete though the picked classes ran nowhere", DECODE_TASK,
     '                if (leftOut()) "${IsolatedCompanion.nameFor(taskPath)} did not run"\n                else if (overTests)',
     "                if (overTests)",
     functional_suite, "a build that ends up not running the isolated task fails and says so"),
    ("classes left to a task that never ran pass the build", DECODE_TASK,
     "            requireNothingLeftOut()",
     "",
     functional_suite, "a build that ends up not running the isolated task fails and says so"),
    ("a killed build's left-out classes are forgotten", TEST_TASK_WIRING,
     "        test.doLast(YORIWAKE_ACTION) {\n            if (IsolatedPick",
     "        test.doFirst(YORIWAKE_ACTION) {\n            if (IsolatedPick",
     functional_suite, "classes left out stay owed until a recording ran every class"),
    ("a clean build cannot leave its classes to the isolated task", TEST_TASK_WIRING,
     "                left.parentFile.mkdirs()\n",
     "",
     functional_suite, "a budgeted recording after clean isolates its pick"),
    # The two tasks hand the test JVM's arguments over in memory: a file of them outlives a killed
    # build, with any password among them.
    ("the test JVM's arguments are written beside the map", TEST_TASK_WIRING,
     "                arguments.get().handOver(mapDir, IsolatedPick.ownCoverageFile(IsolatedPick.withoutDebugger(test.allJvmArgs), companion))\n",
     "                File(mapDir, \"handed.txt\").writeText(test.allJvmArgs.joinToString())\n"
     "                arguments.get().handOver(mapDir, IsolatedPick.ownCoverageFile(IsolatedPick.withoutDebugger(test.allJvmArgs), companion))\n",
     functional_suite, "a budgeted recording writes no JVM argument to a file of the project"),
    ("arguments an earlier release left beside the map stay while the tests run", TEST_TASK_WIRING,
     "            observation.delete()\n            deleteLeftHandOff(mapDir)\n",
     "            observation.delete()\n",
     functional_suite, "the next run deletes the JVM arguments an earlier release left beside the map"),
    ("arguments an earlier release left beside the map stay when the task is declined", TEST_TASK_WIRING,
     "                deleteLeftHandOff(mapDir)\n",
     "",
     functional_suite, "a declined run deletes the JVM arguments an earlier release left beside the map"),
    ("a budgeted test task is up to date though its picked classes never ran", TEST_TASK_WIRING,
     "                writeAtomically(left, \"\")\n",
     "",
     functional_suite, "the build after one stopped before the picked classes ran runs them"),
    ("arguments an earlier release left beside the map stay when the tests are up to date", DECODE_RUN,
     "        deleteLeftHandOff(mapDir)\n",
     "",
     functional_suite, "an up-to-date run deletes the JVM arguments an earlier release left beside the map"),
    ("the pick ignores the budget", ISOLATED_PICK,
     "            if (makespan(costs.values + slotOf(name), parallel) > allowance) continue",
     "",
     unit_suite, "the pick stops at the budget"),
    ("a recording over the budget drops nothing", ISOLATED_PICK,
     "            val over = measured != null && previous.isolatedWallSeconds != null && measured > (if (previous.fromScratch) aim else ceiling)",
     "            val over = false",
     unit_suite, "over the budget, the classes that free the fewest changes per second go first"),
    ("a drop takes a retry's empty JVMs to come back whatever is kept", ISOLATED_PICK,
     "                        outside + makespan(idleBeside(keep.size) + keep.map(shareOf), parallel)",
     "                        outside + makespan(idle + keep.map(shareOf), parallel)",
     unit_suite, "a drop takes the JVMs that ran no test to shrink with the pick"),
    ("a pick from scratch just under the budget is left there", ISOLATED_PICK,
     "measured > (if (previous.fromScratch) aim else ceiling)",
     "measured > ceiling",
     unit_suite, "the recording after a pick from scratch settles it, a later one within the budget keeps it"),
    ("a small budget's headroom reaches under the shared recording", ISOLATED_PICK,
     "            val aim = maxOf(ceiling * (1 - HEADROOM), (shared + ceiling) / 2)",
     "            val aim = ceiling * (1 - HEADROOM)",
     unit_suite, "a budget little over 1x keeps the classes that fit half of it"),
    ("a drop leaves less room than two recordings of one pick differ by", ISOLATED_PICK,
     "    private const val HEADROOM = 0.10",
     "    private const val HEADROOM = 0.05",
     unit_suite, "a drop leaves room for two recordings of one pick to differ"),
    ("classes over the budget are dropped by score alone", ISOLATED_PICK,
     "            val dropOrder = kept.keys.sortedWith(compareBy<String> { kept.getValue(it) / maxOf(own(it), 1e-9) }.thenBy { it })",
     "            val dropOrder = kept.keys.sortedWith(compareBy<String> { kept.getValue(it).toDouble() }.thenBy { it })",
     unit_suite, "over the budget, the classes that free the fewest changes per second go first"),
    ("every recording picks from scratch", ISOLATED_PICK,
     "        val sticky = sameBudget && previous!!.candidateClasses != null &&",
     "        val sticky = sameBudget && previous!!.budget < 0 && previous.candidateClasses != null &&",
     unit_suite, "within the budget, the pick stays as it was"),
    ("a pick of nothing leaves no stamp", ISOLATED_PICK,
     "        if (pick == null) file.delete() else writeAtomically(file, pick.encode())",
     "        if (pick == null || pick.classes.isEmpty()) file.delete() else writeAtomically(file, pick.encode())",
     unit_suite, "a pick of nothing is stamped, and the next recording starts from it"),
    ("the isolated task is predicted at its mean JVM", ISOLATED_PICK,
     "        return loads.maxOrNull() ?: 0.0",
     "        return loads.sum() / loads.size",
     unit_suite, "fewer classes than JVMs are predicted at the slowest of them"),
    ("a narrowed selecting run's lists replace the union", COVERAGE_DECODER,
     "            (!selecting || datesTheMap) &&\n",
     "",
     decoder_suite, "a selecting decode that does not date the map keeps the union"),
    # A union is kept only when every test JVM the run started finished: one that stopped early
    # listed less than it would have loaded.
    ("a capture short of a completion marker keeps its union", COVERAGE_DECODER,
     "            completed.size == workers\n",
     "            true\n",
     decoder_suite, "a capture keeps its union only when each of its test JVMs listed and finished"),
    # A capture that keeps no union says why, whether or not the map had one: without a union no
    # absence proof holds, and nothing else on the console would say so.
    ("a full capture that keeps no union says nothing", DECODE_RUN,
     '                    logger.lifecycle("[yoriwake] $taskPath keeps no loaded-class union: $reason. $unionDiscarded")',
     '                    logger.info("[yoriwake] $taskPath keeps no loaded-class union: $reason. $unionDiscarded")',
     functional_suite, "a capture that keeps no union says why"),
    # A union recorded with tests left out by the build's own filter lacks what they load, so only a
    # run under the same filter may take it for everything the task loads.
    ("a union keyed to one build-script filter is trusted under another", MAP_READER,
     "            if (!loadedProvenance(unionFilter).equals(how)) {",
     '            if (!how.startsWith("full")) {',
     agent_suite, "a union recorded under a build-script filter narrows only a run under the same filter"),
    # The declared packages are kept beside the default package for the union; JaCoCo must still
    # watch everything, or a default-package class goes unrecorded.
    ("a default-package source stops widening the scope", SCOPE,
     "        return if (DEFAULT_PACKAGE in packages) roots.toSet() + DEFAULT_PACKAGE else roots.toSet()",
     "        return roots.toSet()",
     unit_suite, "a file in the default package widens the scope to everything"),
    ("the agent is attached to the test task at configuration time", TEST_TASK_WIRING,
     "        if (recording) {\n            test.systemProperty(LOADED_DIR_PROPERTY, loadedDir.absolutePath)\n",
     "        if (recording) {\n            agent?.let { test.jvmArgs(AgentJar.argument(it)) }\n"
     "            test.systemProperty(LOADED_DIR_PROPERTY, loadedDir.absolutePath)\n",
     functional_suite, "the agent's path is not among the test task's configured JVM arguments"),
    ("a capture lists no loaded classes unless asked to", SETTINGS,
     "    val loaded: Boolean = lookup(LOADED)?.let { parseFlag(LOADED, it) } ?: true",
     "    val loaded: Boolean = lookup(LOADED)?.let { parseFlag(LOADED, it) } ?: false",
     functional_suite, "a class nothing executes, loads or names stops forcing a full run"),
    ("a class the capture did not hold is absent for a reason", SELECTION,
     "    val unheld = unheldAtCapture(mapDir, verdicts.filterValues { it.provable }.keys - exemptTestClasses, artifacts, recordedAs, unfound)\n",
     "    val unheld = emptyMap<String, AbsenceEvidence.Verdict>()\n",
     functional_suite, "a new class runs every test once one walked the sources"),
    # A new test class is exempt because its own tests run; what listed its directory runs beside it.
    ("a new test class leaves out the test that listed its directory", SELECTING_STEP,
     "if (directories.isEmpty() || it.forces) it else",
     "if (true) it else",
     maven_suite, "a new test class runs the test that lists the test classes, and no test of another fork"),
    ("a listed directory opens no window", SELECTOR,
     "        if (directories && listings != null) {",
     "        if (false) {",
     agent_suite, "a changed directory runs the tests from its first listing on in the JVM that listed it"),
    ("a listing no JVM recorded reads as none", SELECTOR,
     "(anywhere || listings == null || !listings.recorded(position.jvm()))",
     "anywhere",
     agent_suite, "a JVM whose listings were not recorded runs whole on a changed directory"),
    ("a directory outside the root project runs nothing", SELECTOR,
     "(anywhere || listings == null",
     "(listings == null",
     agent_suite, "a changed directory outside the root project runs every test"),
    ("a class source that came or went is no change of a listing", LISTED_DIRECTORIES,
     "!= changes.wasThere(path)",
     "!= changes.wasThere(path) && false",
     decoder_suite, "a held class in a new file of its own changes the listings of the sources"),
    ("an edited source counts as one that came", LISTED_DIRECTORIES,
     "!= changes.wasThere(path)",
     "!= changes.wasThere(path) || true",
     decoder_suite, "an edit changes no listing"),
    ("a class that left a test class changes no directory", LISTED_DIRECTORIES,
     "{ it !in stayed && !isNestedInMain(it, stayed, artifacts) }",
     "{ false }",
     decoder_suite, "a named class nested in a test class that came or went changes the class listings alone, and one in a main class none"),
    ("a class nested in a main class counts as one of its own", LISTED_DIRECTORIES,
     "{ it !in stayed && !isNestedInMain(it, stayed, artifacts) }",
     "{ it !in stayed }",
     decoder_suite, "a named class nested in a test class that came or went changes the class listings alone, and one in a main class none"),
    ("a test class new beside a held one changes no directory", LISTED_DIRECTORIES,
     "outer != name && outer in stayed && !artifacts.onlyInTestOutput(listOf(outer to ByteArray(0)))",
     "outer != name && outer in stayed",
     decoder_suite, "a named class nested in a test class that came or went changes the class listings alone, and one in a main class none"),
    ("an anonymous class counts as one that came", LISTED_DIRECTORIES,
     '        names.removeAll(::isAnonymous)\n',
     "",
     decoder_suite, "an anonymous class, a lambda or a closure that came or went changes no listing"),
    ("a moved source leaves its class where it was", LISTED_DIRECTORIES,
     '            names += prefix\n            artifacts.classesFor(prefix).orEmpty().mapTo(names) { it.first }\n',
     "",
     decoder_suite, "a class moved to another output changes the listings of the one it left"),
    ("a new class's class file is not a name a test can have asked for", LISTED_DIRECTORIES,
     '        names.mapTo(changed) { "/" + it.substringAfterLast(\'.\') + ".class" }\n',
     "",
     decoder_suite, "a class that went changes the listings of its package, of its sources, and the names of its two files"),
    ("a new class's source file is not a name a test can have asked for", LISTED_DIRECTORIES,
     '        (sources.keys + offClasspath).mapTo(changed) { "/" + it.substringAfterLast(\'/\') }\n',
     "",
     decoder_suite, "a class that went changes the listings of its package, of its sources, and the names of its two files"),
    ("an output outside the root project changes no directory", LISTED_DIRECTORIES,
     "if (names.isNotEmpty() && outputs.any(places::isOutside) ||",
     "if (",
     decoder_suite, "an output reached through a link counts under both names, and one outside the root as any"),
    ("a deleted class source changes no directory", LISTED_DIRECTORIES,
     "(sources.keys + offClasspath).flatMapTo(HashSet()) { places.above(parent(it)) }",
     "emptySet<String>()",
     decoder_suite, "a new test class changes the listings of its sources and of its package in every output, and its two files"),
    ("a source off the class path changes no listing", LISTED_DIRECTORIES,
     '        val offClasspath = changes.offClasspath.filter(::moved)\n',
     '        val offClasspath = emptyList<String>()\n',
     decoder_suite, "a source off the class path changes the listings of its own module, and none of the class path"),
    ("a class off the class path changes the listings of the class path", LISTED_DIRECTORIES,
     " - onClasspath.toSet(), onClasspath)",
     " - onClasspath.toSet(), emptyList())",
     decoder_suite, "a source off the class path changes the listings of its own module, and none of the class path"),
    ("a directory above the compiled classes answers as before", LISTED_DIRECTORIES,
     '            if (path in aboveRoots) return true\n',
     "",
     decoder_suite, "a new test class changes the listings of its sources and of its package in every output, and its two files"),
    ("a listed copy of a package's directory answers as before", LISTED_DIRECTORIES,
     "(it == 0 || path[it - 1] == '/') && path.substring(it) in leading",
     "false",
     decoder_suite, "a class changes the listings of its package in a module that is a jar here, and in a copy"),
    ("a listed copy of the classes answers as before from above", LISTED_DIRECTORIES,
     "topDirectories.any { File(there, it).exists() } ||",
     "",
     decoder_suite, "a class changes the listings of its package in a module that is a jar here, and in a copy"),
    ("a directory leading to a new package answers as before", LISTED_DIRECTORIES,
     'paths.flatMapTo(HashSet(), ::upwards) - ""',
     'paths.toSet() - ""',
     decoder_suite, "a walk that shows a class of a new package had listed a directory leading to it"),
    ("a class of the default package changes no copy", LISTED_DIRECTORIES,
     "defaultPackage && there.list()",
     "false && there.list()",
     decoder_suite, "a class of the default package changes the listings of directories with class files"),
    ("a test's temporary directory counts as a copy of the classes", LISTED_DIRECTORIES,
     '                if (!there.exists() && builds.any { path.startsWith("$it/tmp/") }) return false\n',
     "",
     decoder_suite, "a class changes the listings of its package in a module that is a jar here, and in a copy"),
    ("a directory outside the build directories counts as a copy of the classes", LISTED_DIRECTORIES,
     "return upwards.any(builds::contains) && upwards",
     "return upwards",
     decoder_suite, "a new test class changes the listings of its sources and of its package in every output, and its two files"),
    ("a listed archive that holds the package answers as before", LISTED_DIRECTORIES,
     "counts(listed.lowercase(Locale.ROOT)) && (",
     "false && (",
     decoder_suite, "a class changes the archives that hold its package, or may have"),
    ("an archive answers for a class that left", LISTED_DIRECTORIES,
     "(left || defaultPackage ||",
     "(defaultPackage ||",
     decoder_suite, "a class changes the archives that hold its package, or may have"),
    ("an archive that cannot be read holds no package", LISTED_DIRECTORIES,
     "        }.getOrDefault(true))",
     "        }.getOrDefault(false))",
     decoder_suite, "a class changes the archives that hold its package, or may have"),
    ("a listing in another letter case is another one", LISTED_DIRECTORIES,
     '            val path = listed.lowercase(Locale.ROOT)\n',
     '            val path = listed\n',
     decoder_suite, "a listing counts in another letter case"),
    ("a listing by where a link leads is another one", LISTED_DIRECTORIES,
     ", realRoot to RealPlace.of(file).toPath())",
     ")",
     decoder_suite, "an output reached through a link counts under both names, and one outside the root as any"),
    ("a source outside the root project changes no listing there", LISTED_DIRECTORIES,
     " || sources.keys.any { places.isOutside(parent(it)) }) changed", ") changed",
     decoder_suite, "a source reached through a link out of the root changes any listing"),
    ("a new test class asks after every module's output", LISTED_DIRECTORIES,
     "val inTestOutput = !left && ", "val inTestOutput = false && ",
     decoder_suite, "a new test class asks nothing of another module's output outside the root"),
    ("a listing nobody can judge fails the build", LISTED_DIRECTORIES,
     "runCatching { judge(changes, facts, artifacts, listings) }.getOrDefault(setOf(ANYWHERE))",
     "judge(changes, facts, artifacts, listings)",
     decoder_suite, "a path that cannot be asked after changes any listing"),
    ("a test output in no build directory changes no listing", LISTED_DIRECTORIES,
     "facts.buildDirs.values.map(::File) + ownRoots,", "facts.buildDirs.values.map(::File),",
     decoder_suite, "a new test class changes the listings of a test output that is in no build directory"),
    ("a jar in a listed jar holds no class", LISTED_DIRECTORIES,
     "NESTED.any(entry::endsWith) || ", "",
     decoder_suite, "a class changes the archives that hold its package, or may have"),
    ("a copy that lost a class answers as before", LISTED_DIRECTORIES,
     "                if (left) return true\n", "",
     decoder_suite, "a class changes the listings of its package in a module that is a jar here, and in a copy"),
    ("a class directory below the temporary files answers as before", LISTED_DIRECTORIES,
     "if (upwards(path).none(roots::contains)) {", "if (true) {",
     decoder_suite, "a class directory below the build's temporary files is no temporary directory"),
    ("a class file off the class path is no name a test can have asked for", LISTED_DIRECTORIES,
     """        offClasspath.mapTo(changed) { "/" + it.substringAfterLast('/').substringBeforeLast('.') + ".class" }\n""", "",
     decoder_suite, "a source off the class path changes the listings of its own module, and none of the class path"),
    ("a class source off the class path is forgotten", SELECTION,
     "        offClasspath = (restriction.dropped - restriction.droppedFiles.toSet() + unloadable).distinct(),\n", "",
     unit_suite, "a changed file is named by its own module's classes, not by a same-named file's in another"),
    ("a class that is gone reads as one that stayed", SELECTION,
     "                gone = gone,\n", "",
     unit_suite, "a class the build no longer holds is told apart from one that changed"),
    ("a file the map's snapshot holds was not there at the capture", WORKING_TREE,
     "seen[path]?.let { it !== Absent } ?: tracked?.contains(path)",
     "tracked?.contains(path)",
     unit_suite, "a file was there at the capture when its commit or its snapshot says so"),
    ("a listed archive opens no window", SELECTOR,
     "            for (MapReader.FirstTouch listing : listings.archives()) {",
     "            for (MapReader.FirstTouch listing : new ArrayList<MapReader.FirstTouch>()) {",
     agent_suite, "a changed archive runs the tests from its first listing on"),
    ("an archive listed in another letter case is another file", SELECTOR,
     'moved.contains(letterCase.fold(listing.className()) + "!/")', 'moved.contains(listing.className() + "!/")',
     agent_suite, "a file asked for in vain and added in another letter case runs the tests from there on, where the file system ignores case"),
    ("a new class's file asked for before opens no window", SELECTOR,
     'if (files.contains("/" + name.toLowerCase(java.util.Locale.ROOT))) {',
     "if (false) {",
     agent_suite, "a new class's file asked for before runs the tests from there on"),
    # A class the capture did not hold is let through only when nothing could have found it: each line
    # of that rule missing would skip the test that did.
    ('a listed directory does not hold a new class back', UNFOUND_CLASSES,
     '        listings.values(AgentContract.LISTING_DIRECTORY).firstOrNull()?.let { return "a test JVM listed the directory $it" }\n',
     '',
     decoder_suite, 'any directory listed below the root could have found it, one that is gone now included'),
    ('an own jar that is gone shows no new class', UNFOUND_CLASSES,
     '!File(it).isAbsolute || File(it).exists()',
     'File(it).exists()',
     decoder_suite, 'an archive listed below the root could have found it, and one outside it only while it exists'),
    ('a file asked for as a resource does not hold a new class back', UNFOUND_CLASSES,
     "            .firstOrNull { asked -> files.any { it.equals(asked.substringAfterLast('/'), ignoreCase = true) } }\n",
     '            .firstOrNull { false }\n',
     decoder_suite, 'its class or source file asked for as a resource could have found it, and another file could not'),
    ('a missed lookup of a new class lets it through', UNFOUND_CLASSES,
     '.firstOrNull { it.className() in names }',
     '.firstOrNull { false }',
     decoder_suite, 'a lookup that missed it, before the plan or after, could have found it'),
    ('what could have seen every class lets a new one through', UNFOUND_CLASSES,
     'touches.any { it.className() == ANY } || KINDS',
     'KINDS',
     decoder_suite, 'whatever could have seen every class could have found it, in any table'),
    ('an unplaced listing lets a new class through', UNFOUND_CLASSES,
     ' || KINDS.any { ANY in listings.values(it) }',
     '',
     decoder_suite, 'whatever could have seen every class could have found it, in any table'),
    ('a JVM that did not record its listings lets a new class through', UNFOUND_CLASSES,
     'jvms.any { !listings.recorded(it) || !reads.recorded(it) }',
     'jvms.any { !reads.recorded(it) }',
     decoder_suite, 'a JVM whose listings or reads were not recorded could have found it'),
    ('a JVM that ran no test is not asked for its listings', UNFOUND_CLASSES,
     'map.jvms() + (recordedJvms(mapDir)',
     'map.jvms() + (emptySet<String>().takeIf { File(mapDir, AgentContract.JVM_MODE_FILE).isFile }',
     decoder_suite, 'a JVM whose listings or reads were not recorded could have found it'),
    ('a new class is let through with no trusted loaded-class list', UNFOUND_CLASSES,
     '        if (map.loadedClasses() == null) return "no loaded-class list this run can trust was recorded"\n',
     '',
     decoder_suite, 'a loaded-class list this run cannot trust, or that does not speak for the class, vouches for nothing'),
    ('an output outside the root project counts as listed by nobody', UNFOUND_CLASSES,
     '!beneath(facts.rootDir, File(it))',
     'false',
     decoder_suite, 'an output outside the root project leaves no listing to go by'),
    ('a runtime annotation does not hold a new class back', UNFOUND_CLASSES,
     '.takeUnless { Recordability.declaresTestMethod(bytes) }',
     '.takeIf { false }',
     decoder_suite, 'an annotation a program can read could have it found, and one kept in the class file cannot'),
    ('a class of a new package is let through', UNFOUND_CLASSES,
     '!artifacts.sitsBesideAnother(name) { it in held && !isOf(it, change.classPrefixes) }',
     'false',
     decoder_suite, 'a package with no other class the capture held may not have existed'),
    ('a class of a moved file is let through under its new name', UNFOUND_CLASSES,
     'change.movedFrom(name) != name',
     'false',
     decoder_suite, 'a class judged under the name it moved from is not let through'),
    ('a class that writes the new name down lets it through', UNFOUND_CLASSES,
     '        reasons += artifacts.mentionsOutside(left) { isOf(it, change.classPrefixes) }\n',
     '',
     decoder_suite, 'an unchanged class that writes its name down could have found it'),
    ('a build file a test read does not hold a new class back', UNFOUND_CLASSES,
     'isBuildState(file, facts) && !artifacts.onClasspath(file)',
     'false',
     decoder_suite, 'any build file a test read off the classpath could list it by the time the tests run, there now or not'),
    ('any number of new files is looked for', UNFOUND_CLASSES,
     'new.size > MOST_JUDGED',
     'false',
     decoder_suite, 'more new files than are looked for one by one hold each other back'),
    ('a class refused before the widening is judged afresh after it', SELECTION,
     ' - earlier.reasons.keys\n',
     '\n',
     decoder_suite, 'a class refused before the widening keeps its reason after it'),
    ('what cannot be searched names nothing', TASK_ARTIFACTS,
     '                unsearched(path)\n',
     '                Unit\n',
     decoder_suite, 'what cannot be searched counts as naming it, and says so'),
    ('an annotation kept in the class file holds a new class back', RECORDABILITY,
     'carriesOnlyCompilerWrittenAnnotations(classBytes, invisibleToo = false)',
     'carriesOnlyCompilerWrittenAnnotations(classBytes, invisibleToo = true)',
     decoder_suite, 'an annotation a program can read could have it found, and one kept in the class file cannot'),
    ('a new class nothing could have found is refused all the same', SELECTION,
     '    return (prefixes - unfound.unfound).mapNotNull',
     '    return prefixes.mapNotNull',
     decoder_suite, 'a new class nothing could have found is vouched for, and one a test could have found is refused, saying how'),
    ('a read file that names a new class lets it through', UNFOUND_CLASSES,
     ' || artifacts.anyHolds(files, forms)',
     '',
     decoder_suite, 'a file a test read that names it could have found it, and a changed source or a file that is gone could not'),
    ("a new class of this task's own tests is asked whether it could be found", SELECTION,
     'verdict.provable && !artifacts.onlyInTestOutput(artifacts.classesFor(prefix)) }.keys - earlier',
     'verdict.provable }.keys - earlier',
     decoder_suite, "a new class of this task's own test output is not asked"),
    ('the annotation refusal lets every new class through', SELECTION,
     '            if (prefix in unfound.unfound) continue\n',
     '            continue\n',
     functional_suite, 'a new class with an annotation a scan can read runs every test'),
    # Maven reads the switch itself, so its default is guarded apart from Gradle's.
    ("a Maven capture lists no loaded classes unless asked to", MAVEN_RECORDING,
     "INTERNAL_LOADED)?.let { Settings.parseFlag(\"-D$INTERNAL_LOADED\", it.trim()) } ?: true)",
     "INTERNAL_LOADED)?.let { Settings.parseFlag(\"-D$INTERNAL_LOADED\", it.trim()) } ?: false)",
     maven_suite, "a class nothing executes, loads or names stops forcing a full run"),
    ("a class a Maven capture did not hold is absent for a reason", SELECTION,
     "    val unheld = unheldAtCapture(mapDir, verdicts.filterValues { it.provable }.keys - exemptTestClasses, artifacts, recordedAs, unfound)\n",
     "    val unheld = emptyMap<String, AbsenceEvidence.Verdict>()\n",
     maven_suite, "a class added after the capture runs no test, and every test once one listed a directory"),
    ("the decoder labels a JVM isolated without the run having asked", COVERAGE_DECODER,
     "        val mode = if (isolated && testClasses.size <= 1 && null !in testClasses) MODE_ISOLATED else MODE_SHARED",
     "        val mode = if (testClasses.size <= 1 && null !in testClasses) MODE_ISOLATED else MODE_SHARED",
     decoder_suite, "a capture that did not ask for isolation labels even a one-class JVM shared"),
    ("a JVM that ran several test classes is labelled isolated", COVERAGE_DECODER,
     "        val mode = if (isolated && testClasses.size <= 1 && null !in testClasses) MODE_ISOLATED else MODE_SHARED",
     "        val mode = if (isolated && null !in testClasses) MODE_ISOLATED else MODE_SHARED",
     decoder_suite, "an isolated capture labels a JVM that ran one test class isolated and one that ran two shared"),
    ("a JVM whose test names no class is labelled isolated", COVERAGE_DECODER,
     "        val mode = if (isolated && testClasses.size <= 1 && null !in testClasses) MODE_ISOLATED else MODE_SHARED",
     "        val mode = if (isolated && testClasses.filterNotNull().size <= 1) MODE_ISOLATED else MODE_SHARED",
     decoder_suite, "a JVM that ran a test naming no class is not labelled isolated"),
    ("a merge drops the mode of a JVM a retained test ran in", COVERAGE_DECODER,
     "            (retained(JVM_MODE_FILE) + decoded.map(WorkerRecords::mode)).distinct().sorted(),",
     "            decoded.map(WorkerRecords::mode).distinct().sorted(),",
     decoder_suite, "a merge keeps the mode of every JVM a retained test ran in"),
    ("a mode the reader does not know reads as isolated", COVERAGE_DECODER,
     "        val isolated = rows(JVM_MODE_FILE).filter { it.size == 2 && it[1] == MODE_ISOLATED }.mapTo(HashSet()) { it[0] }",
     "        val isolated = rows(JVM_MODE_FILE).filter { it.size == 2 && it[1] != MODE_SHARED }.mapTo(HashSet()) { it[0] }",
     decoder_suite, "a JVM the mode file does not name, or names with another word, reads as shared"),
    # The Platform's TestNG engine discovers by a TestNG dry run, before the plan starts, and
    # TestNG calls every listener as if each test ran. Taken as real, the dry run handed TestNG's
    # listener the JVM's capture claim, and in a JVM running Jupiter and Vintage beside TestNG
    # the Platform's listener recorded nothing: spring-test's map held only its TestNG tests.
    ("a TestNG dry run is captured as if its tests ran", TESTNG_EVENTS,
     "            return Boolean.parseBoolean(System.getProperty(DRY_RUN_PROPERTY));",
     "            return false;",
     agent_suite, "a TestNG dry run reaches no capture"),
    # `constantDigests` recorded 6 entries on spring-beans where the jar-aware lookup found
    # 176, so 170 classes read as unrecorded and forced. The walk's reach is asserted against the
    # lookup's reach for that reason, and this is the mutation that says the assertion works.
    ("the digest walk stops reading this build's own jars", TASK_ARTIFACTS,
     "        for (jar in ownJars) {\n            var refusal: DigestScan.Refused? = null",
     "        for (jar in emptyList<File>()) {\n            var refusal: DigestScan.Refused? = null",
     unit_suite, "the names recorded are the names the lookup will ask about, jar included"),
    # Absence is not equality. An empty map here says "this build compiled nothing", which is a fact;
    # returning it when the walk could not START says the same thing about a question nobody asked.
    ("a walk that could not start answers an empty map instead of refusing", TASK_ARTIFACTS,
     "            return DigestScan.Refused(\n"
     '                "there is nothing to walk: no own output directory and no own jar on the classpath",\n'
     "                DigestScan.Kind.NOTHING_TO_SCAN,\n"
     "                DigestScan.Counts(),\n"
     "            )",
     "            return DigestScan.Found(emptyMap(), DigestScan.Counts())",
     unit_suite, "a module with no build directory refuses, and a module with no classes does not"),
    # The digest's stability. Feeding line numbers makes a comment-only edit move the digest, so the
    # rule would add every class in every file anyone commented on -- safe, useless, and the kind of
    # uselessness that gets a flag turned off rather than measured.
    ("the digest stops ignoring which line an instruction came from", DIGEST_VISITOR,
     "        override fun visitLineNumber(line: Int, start: Label?) = Unit",
     '        override fun visitLineNumber(line: Int, start: Label?) = feed("line", line, id(start))',
     unit_suite, "a comment-only edit does not move the digest"),
    # The digest's reproducibility. An array of primitives rendered by its own `toString` names a
    # heap address, so the class reads as changed on every run and takes its tests with it.
    ("the class digest renders a boolean array by its address", DIGEST_VISITOR,
     '        is BooleanArray -> value.joinToString(",", "Z[", "]")\n',
     "",
     unit_suite, "a primitive-array annotation value digests the same on every read"),
    # The read side of the same rule. A dropped line reads as "this class did not change", which is
    # the quiet direction, so the table is refused whole rather than half-read.
    ("a torn digest table is half-read instead of refused", COVERAGE_DECODER,
     "            if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) return null",
     "            if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) continue",
     decoder_suite, "a truncated table is refused whole rather than half-read"),
    ("the configure cost stops being timed, so payback loses an axis", TEST_TASK_WIRING,
     "            return memo.time(CONFIGURE_COUNTER, body)",
     "            return body()", functional_suite,
     "the payback verdict names both axes from one real build"),
    # The scope scan, in both directions. A fixed bound and an unstripped comment are the two ways
    # a licence header decides a whole build's instrumentation scope, and they fail differently:
    # the bound widens the scope to `*`, the comment narrows it to a package nothing declares.
    ("the package scan stops after a fixed fifty lines again", SCOPE,
     "        for (line in lines) {", "        for (line in lines.take(50)) {", unit_suite,
     "a package declaration behind a licence header longer than fifty lines is still read"),
    ("a licence header stops being stripped, so its prose can become the scope", SCOPE,
     '                    line.startsWith("/*", i) -> { inBlockComment = true; i += 2 }',
     '                    line.startsWith("/*", i) -> { inBlockComment = false; i += 2 }',
     unit_suite, "prose inside a licence header does not become the scope"),
    ("the init script attaches under Isolated Projects again", INIT_SCRIPT,
     "if (!isolatedProjects) allprojects {", "if (true) allprojects {",
     functional_suite, "the init script declines Isolated Projects"),
    # Gradle 8 with the Android Gradle plugin 8 cannot store the configuration cache once `jacoco`
    # precedes AGP, which the Kotlin Multiplatform hook reaches first when the build lists it first.
    ("the init script applies jacoco before the build's other plugins on a multiplatform module", INIT_SCRIPT,
     "            applyThisCopy(reason, jacocoOnceEvaluated = multiplatform && !state.executed)",
     "            applyThisCopy(reason, jacocoOnceEvaluated = false)",
     functional_suite, "the init script attaches to a multiplatform module that lists Kotlin before AGP"),
    # A module on it with no JVM target passes no other gate: the plugin would decline it, and the
    # init script would skip it without a word.
    ("the Android multiplatform library plugin leaves the host plugins", YORIWAKE_PLUGIN,
     '            "com.android.kotlin.multiplatform.library",\n', "",
     unit_suite, "the init script reads the plugin's host-plugin list rather than copying it"),
    # The same list, through a real build of such a module.
    ("a multiplatform library module with no JVM target is not attached to", YORIWAKE_PLUGIN,
     '            "com.android.kotlin.multiplatform.library",\n', "",
     functional_suite, "the plugin attaches to a multiplatform library module with no JVM target"),
    # A capture that cannot date the map leaves it as it was: merged undated, its records would
    # describe a commit no diff covers, and a revert would hide the difference.
    ("a capture that cannot date the map still merges its records", DECODE_RUN,
     "        if (!datesMap && hasWorkerRecords) {",
     "        if (false) {",
     # A capture whose fork halted, not a filtered run: since a build-script filter dates the map like
     # `--tests`, a filtered run's next run already refuses, and the gate is not what decides there.
     functional_suite, "a revert after a capture whose fork halted runs the test it hid"),
    ("a capture that cannot date the map still merges its records, fail-fast", DECODE_RUN,
     "        if (!datesMap && hasWorkerRecords) {",
     "        if (false) {",
     functional_suite, "a fail-fast capture leaves the map byte-identical"),
    ("a HEAD that moved during a capture is trusted", DECODE_RUN,
     "        val headMoved = startHead != headNow",
     "        val headMoved = false",
     functional_suite, "a commit during a capture in a repository without reflogs leaves the map as it was"),
    ("a reflog that changed during a capture is ignored", DECODE_RUN,
     "        val reflogMoved = startReflogs != reflogsNow",
     "        val reflogMoved = false",
     functional_suite, "a checkout to another branch and back during a capture leaves the map as it was"),
    # What a discarded capture still keeps: a failure only ever runs a test, and without it a test
    # that failed under a filter would be skipped on its older passing record.
    # Re-anchored: the decode also passes the classes Gradle's report saw fail.
    ("a discarded capture forgets the failures it saw", DECODE_RUN,
     "            val failures = runCatching { CoverageDecoder.carryFailures(mapDir, reported) }.getOrElse { problem ->",
     "            val failures = runCatching { 0 }.getOrElse { problem ->",
     functional_suite, "a class whose teardown fails after its tests passed still runs on the next unrelated change"),
    # The other half of what a discarded capture keeps: a failure only Gradle's report holds, from a
    # test JVM stopped before its records were written.
    ("a discarded capture forgets the failures only Gradle's report saw", DECODE_RUN,
     "                JUnitXmlFailures.classes(junitXml) { report, problem ->",
     "                JUnitXmlFailures.classes(null) { report, problem ->",
     functional_suite, "a failure only Gradle's report kept still runs on the next unrelated change"),
    ("the decode is never told where Gradle's report is", DECODE_TASK,
     "                task.junitXml = test.reports.junitXml.outputLocation.asFile.orNull",
     "                task.junitXml = (null as File?)",
     functional_suite, "a failure only Gradle's report kept still runs on the next unrelated change"),
    # A path touched during a dating capture stays in the change set until the next one.
    # Anchored on the decode handing the whole re-observation through.
    ("a tree that moved during a capture is trusted", DECODE_RUN,
     "                        WorkingTree.readStart(startStats, pending?.statsId),\n                        ideStateStrict = ideStateStrict,\n"
     "                        hidden = { path, sha -> WorkingTree.hiddenForm(mapDir, protection, path, sha) },\n                    )\n",
     "                        WorkingTree.readStart(startStats, pending?.statsId),\n                        ideStateStrict = ideStateStrict,\n"
     "                        hidden = { path, sha -> WorkingTree.hiddenForm(mapDir, protection, path, sha) },\n                    )?.let { "
     "WorkingTree.Reobserved(WorkingTree.readStart(datedSnapshot, pending?.snapshotId) ?: it.undated, it.moved) }\n",
     functional_suite, "a file edited during a capture stays in the change set until the next capture"),
    ("a start snapshot another build rewrote is read", WORKING_TREE,
     "        return if (text.startsWith(header)) text.removePrefix(header) else null",
     "        return text.substringAfter('\\n')",
     functional_suite, "a capture whose start snapshot another build rewrote writes no snapshot"),
    ("a path touched during a capture is trusted when its content returned", WORKING_TREE,
     "    private fun touched(startToken: String, nowToken: String) = startToken != nowToken",
     "    private fun touched(startToken: String, nowToken: String) = false",
     functional_suite,
     "a tracked file rewritten and restored during a capture stays in the change set until the next capture"),
    # Maven 4 hard-links every POM it installs, which moves only the POM's ctime: judged by its
    # stat token alone, every POM of a module built earlier in the capture forced every run after it.
    ("a file whose only change during a capture is a hard link is unknown again", WORKING_TREE,
     "            start[0] == now[0] && start[1] == now[1] && start[3] == now[3] && start[2] != now[2]",
     "            false",
     unit_suite, "a tracked file given a hard link during a capture is judged by its content"),
    # A forced run names where each untracked forcing path came from, and only says so: the
    # classification never reaches the change set, and only a path the capture saw move is offered
    # the build-directory remedy.
    ("test-written files leave the change set", SELECTING_STEP,
     "                UNMAPPABLE_PATHS_PROPERTY to scoped.change.unmappablePaths,",
     "                UNMAPPABLE_PATHS_PROPERTY to scoped.change.unmappablePaths.filterNot { "
     "forcing.origins[it] == ForcingPaths.Origin.WRITTEN_DURING_CAPTURE },",
     functional_suite, "a file one test writes and a later test reads runs the reader after a hand edit"),
    ("every untracked forcing path is called test-written", FORCING_PATHS,
     "                path in moves -> Origin.WRITTEN_DURING_CAPTURE",
     "                true -> Origin.WRITTEN_DURING_CAPTURE",
     functional_suite, "an untracked fixture added after the capture forces the selecting run"),
    # One pathspec per forcing path overran the command line on a large untracked tree; git then
    # failed, and a run forced by tens of thousands of files said nothing about them.
    ("git is asked one pathspec per forcing path", FORCING_PATHS,
     "            tracked = { paths -> tree?.let { listed -> paths.filterTo(mutableSetOf(), listed::tracks) } },",
     "            tracked = { paths -> git(listOf(\"ls-files\", \"--\") + paths); "
     "tree?.let { listed -> paths.filterTo(mutableSetOf(), listed::tracks) } },",
     unit_suite, "git is asked the same arguments for ten thousand forcing paths as for ten"),
    ("a run whose forcing paths git could not tell apart says nothing", FORCING_PATHS,
     "            if (!classified.untold || count == 0) return emptyList()",
     "            if (classified.untold || count >= 0) return emptyList()",
     unit_suite, "when git cannot say what is tracked the forcing paths are still counted"),
    # A run forced by a tracked file names it; an entry is offered only where pathIgnore would take it.
    ("a run forced by a tracked file does not name it", SELECTING_STEP,
     "        ForcingPaths.lines(host.name, forcing, host.explain, listable = offered)",
     "        ForcingPaths.lines(host.name, forcing, host.explain, listable = null)",
     functional_suite, "a changed file outside every source set is named with the entry that leaves it out, and listed it narrows"),
    ("a tracked path pathIgnore never leaves out is offered as an entry", FORCING_PATHS,
     "paths.take(NAMED).filter(listable)",
     "paths.take(NAMED)",
     unit_suite, "tracked paths are named five at a time, and only those an entry can leave out are offered"),
    # A build in a subdirectory of its repository: a directory is looked up under the build's
    # prefix, or every untracked path there is offered as one glob over the whole tree above it.
    ("a directory is looked up only from the repository's top", FORCING_PATHS,
     '        fun holds(dir: String) = "$prefix$dir" in held || dir in held',
     "        fun holds(dir: String) = dir in held",
     unit_suite, "a build under a subdirectory of the repo names an untracked directory by its own path"),
    # A build-produced file on the test classpath that moved since the capture forces, named, unless
    # the map records which tests read it, and a map that records no such files forces once and
    # captures them: a file generated from git state or the clock reaches a test through no tracked
    # path.
    # A copy of a tracked text file git writes with CRLF compares by its LF form, and nothing else
    # does: not a generated file, not one pinned to eol=lf.
    ("a copy of a tracked text file compares by its bytes", CLASSPATH_FILES,
     "        return runCatching { text.digest(bytes, relative) }.getOrNull() ?: sha256(ByteArrayInputStream(bytes))",
     "        return sha256(ByteArrayInputStream(bytes))",
     unit_suite, "a copy of a tracked text file digests the same whatever its line endings"),
    ("every file with CRLF compares by its LF form", TRACKED_TEXT,
     "        val paths = index?.get(blobId(lf)) ?: return null\n",
     "        if (true) return hex(MessageDigest.getInstance(\"SHA-256\").digest(lf))\n"
     "        val paths = index?.get(blobId(lf)) ?: return null\n",
     unit_suite, "a file no tracked blob matches, or matched at another path, keeps its bytes digest"),
    ("a copy matches a tracked file at any path", TRACKED_TEXT,
     '            (path == relative || path.endsWith("/$relative")) &&',
     '            true &&',
     unit_suite, "a file no tracked blob matches, or matched at another path, keeps its bytes digest"),
    ("a copy need not match what git checked out", TRACKED_TEXT,
     "                runCatching { File(rootDir, path).readBytes().contentEquals(bytes) }.getOrDefault(false)",
     "                true",
     unit_suite, "a copy with carriage returns git did not write keeps its bytes digest"),
    ("a moved classpath file is ignored", SELECTION,
     "    if (verdict == ClasspathFilesVerdict.Unchanged || forces) return this",
     "    if (verdict is ClasspathFilesVerdict.Moved || verdict == ClasspathFilesVerdict.Unchanged || forces) return this",
     functional_suite, "a file that appeared in a sibling jar runs everything"),
    # A moved file the map records the readers of runs them, from each JVM's first read on; what
    # the class loader takes from a manifest, a file that appeared or is gone, and a JVM whose reads
    # are unknown still force.
    ("a moved file's readers are not selected", SELECTOR,
     "        if (!change.movedFiles().isEmpty()) {",
     "        if (false) {",
     functional_suite, "a generated resource that changed runs the test that reads it"),
    ("a JVM whose reads were not recorded is taken to have read nothing", SELECTOR,
     "                if (reads == null || !reads.recorded(position.jvm())) {",
     "                if (false) {",
     agent_suite, "a JVM whose reads were not recorded runs whole on a moved file"),
    # Re-anchored: a read of an entry counts as a read of the moved file holding it too.
    ("a whole-jar read is not a read of its entries", SELECTOR,
     '            if (file.equals(path) || file.startsWith(path + "!/") || path.startsWith(file + "!/")) {',
     '            if (file.equals(path) || path.startsWith(file + "!/")) {',
     functional_suite, "a build time a test reads from the whole jar runs that test"),
    # Re-anchored: a jar entry read is recorded under every name its jar went by.
    ("every manifest read is taken for the class loader's", RESOURCE_READS,
     "                        String kind = MANIFEST.equals(entry.getName()) && loaderReadingManifest()",
     "                        String kind = MANIFEST.equals(entry.getName())",
     functional_suite, "a revision stamped into a sibling jar's manifest runs the test that reads it"),
    # A read is kept under each name that can match the walked file: the resolved one carries the
    # case on disk and outlives a link the test removes.
    ("a read is recorded under its given path alone", RESOURCE_READS,
     "                    : java.util.Arrays.asList(absolute, resolved);",
     "                    : java.util.Collections.singletonList(absolute);",
     agent_suite, "a file read through a link inside the root is kept under the file it reached, after the link is gone"),
    ("a read under an alias of the root is dropped", RESOURCE_READS,
     "                return root + dir.relativize(path);",
     "                return null;",
     agent_suite, "a file read through another name for the root is kept beneath the root"),
    ("a read that cannot be placed is dropped", RESOURCE_READS,
     "        } catch (IOException | RuntimeException e) {\n            return java.util.Collections.singletonList(absolute);",
     "        } catch (IOException | RuntimeException e) {\n            return java.util.Collections.emptyList();",
     agent_suite, "a read whose place cannot be told is kept as given, which counts as a read of every file"),
    ("a manifest attribute the class loader keeps is handed over as a plain file", CLASSPATH_FILES,
     '                if (how != "changed" || path.endsWith(EXPOSED_SUFFIX) || path.endsWith(".class")) return null',
     '                if (how != "changed" || path.endsWith(".class")) return null',
     functional_suite, "an implementation version a test reads through its package runs everything"),
    ("a file gone from the classpath is handed over", CLASSPATH_FILES,
     '                if (how != "changed" || path.endsWith(EXPOSED_SUFFIX) || path.endsWith(".class")) return null',
     '                if (how == "appeared" || how == "unreadable" || path.endsWith(EXPOSED_SUFFIX) || path.endsWith(".class")) return null',
     functional_suite, "a file gone from a sibling jar runs everything"),
    # A moved file is handed to the selector only when a read of it is recorded as the file's. A
    # source file's reads are recorded as its class's, and an archive in a directory is read by its
    # entries, so neither can ever match a read: handed over, the test reading it is skipped.
    ("a moved source file is handed over", CLASSPATH_FILES,
     "                if (SOURCE_SUFFIXES.any(path::endsWith)) return null",
     "                if (false) return null",
     unit_suite, "a moved source file is not handed over, its reads are recorded as a class's"),
    ("an archive inside a directory is handed over", CLASSPATH_FILES,
     '                if ("!/" !in path && isArchive(File(rootDir, path))) return null',
     "                if (false) return null",
     unit_suite, "an archive inside a directory is not handed over, by its name or by its content"),
    # The agent records a zip it knows by its content, one behind a launch script among them, by its
    # entries: handed over as a plain file, it matches no read.
    ("a zip behind a launch script is handed over as a plain file again", CLASSPATH_FILES,
     "        if (ZipContent.holdsAZip(file)) return true\n", "",
     functional_suite, "a zip behind a launch script in a resource directory runs everything when it changed"),
    ("a read of an entry stops counting as a read of the moved file holding it", SELECTOR,
     'file.startsWith(path + "!/") || path.startsWith(file + "!/")', 'file.startsWith(path + "!/")',
     agent_suite, "a read of an entry of a moved file reads it"),
    ("the decode writes reads without the root", DECODE_RUN,
     "                rootDir = rootDir,",
     "                rootDir = null,",
     functional_suite, "a build time stamped into a sibling jar's manifest that no test reads runs nothing more"),
    ("a map without classpath digests is trusted", SELECTION,
     '        ?: return ClasspathFilesVerdict.Unrecorded("the map records no digests of this task\'s classpath files")',
     "        ?: return ClasspathFilesVerdict.Unchanged",
     functional_suite, "a map without classpath digests runs everything once"),
    # The test task's own doFirst actions run after the selecting comparison, and a manifest's
    # Class-Path puts jars on the class path no listed entry is: both reach a test unseen.
    ("the last look before the test JVM never forces", LAST_LOOK,
     "            if (!wasHanded && !handed.isFile) return",
     "            if (true) return",
     functional_suite, "a resource the test task's own doFirst writes runs the test that reads it"),
    ("the last look stays before doFirst actions added ahead of the plugin", LAST_LOOK,
     "                if (own < 0 || look < 0 || look == own - 1) return",
     "                if (true) return",
     functional_suite, "a resource a doFirst from the root project's subprojects block writes runs the test that reads it"),
    ("a complement run hands the last look nothing to compare", SELECTION_WIRING,
     "                    runCatching {\n                        LastLook.write(\n"
     "                            mapDir, rootDir, buildDirs, classes = true, walk.digests, homes,\n"
     "                            lineEndingsStrict = lineEndingsStrict,\n                        )\n                    }\n",
     "                    runCatching { Unit }\n",
     functional_suite, "a classpath file the test task's doFirst writes from a property differently runs every test"),
    # The configuration and fail-fast are read again after the test task's own doFirst actions: a
    # property one of them sets differently in the two runs reaches the test unseen otherwise.
    ("a selecting run's record carries the configuration before the build's doFirst", LAST_LOOK,
     "SelectionRecord.Start(start.token, start.stamp, late())",
     "SelectionRecord.Start(start.token, start.stamp, start.stamp.configuration)",
     functional_suite, "a system property only the selecting run's doFirst sets runs every test in the complement"),
    ("a complement run's last look never compares the configuration", LAST_LOOK,
     "            configurationMoved(copy) { configurationOf(test, agentArgument, secretNames.getOrElse(emptyList()), strict) }",
     "            configurationMoved(copy) { configurationOf(test, agentArgument, secretNames.getOrElse(emptyList()), strict) }.takeIf { false }",
     functional_suite, "a JVM argument only the complement's doFirst adds runs every test, naming the configuration"),
    # The agent's absolute path differs between checkouts: kept in the late digest, it forces every
    # complement run in another job.
    ("the last look's configuration keeps the plugin's own agent argument", YORIWAKE_PLUGIN,
     "                AgentJar.argument(AgentJar.locationUnder(cacheDir))",
     "                AgentJar.argument(AgentJar.locationUnder(cacheDir.parentFile))",
     functional_suite, "a complement in a fresh clone of the same commit leaves out what the selecting run ran"),
    # The listener that drops the start once tests begin also sees a doFirst's fail-fast, so the
    # check before it is proved only with the listener off too.
    ("a selecting run's doFirst fail-fast still leaves a record", LAST_LOOK,
     "        if (test.failFast) {\n"
     "            runCatching { File(mapDir, SelectionRecord.START_FILE).delete() }\n"
     "            test.logger.info(\"[yoriwake] ${test.path}: --fail-fast drops the results of tests that finish after the first failure, so this run leaves no selection record\")\n"
     "            return\n"
     "        }\n"
     "        val failure = addLateConfiguration(mapDir) { configurationOf(test, agentArgument, secretNames.getOrElse(emptyList()), strict) }\n"
     "        if (failure != null) {\n"
     "            test.logger.info(\"[yoriwake] ${test.path}: the selection record's start could not be completed ($failure), so this run leaves no selection record\")\n"
     "            return\n"
     "        }\n"
     "        test.addTestListener(FailFastOnceStarted(test, mapDir))",
     "        if (false) {\n"
     "            runCatching { File(mapDir, SelectionRecord.START_FILE).delete() }\n"
     "            test.logger.info(\"[yoriwake] ${test.path}: --fail-fast drops the results of tests that finish after the first failure, so this run leaves no selection record\")\n"
     "            return\n"
     "        }\n"
     "        val failure = addLateConfiguration(mapDir) { configurationOf(test, agentArgument, secretNames.getOrElse(emptyList()), strict) }\n"
     "        if (failure != null) {\n"
     "            test.logger.info(\"[yoriwake] ${test.path}: the selection record's start could not be completed ($failure), so this run leaves no selection record\")\n"
     "            return\n"
     "        }\n"
     "        Unit",
     functional_suite, "a selecting run whose test task's doFirst turns on fail-fast leaves no record"),
    ("a selecting run's fail-fast set after the last look still leaves a record", LAST_LOOK,
     "            if (suite.parent != null || !test.failFast) return",
     "            if (true) return",
     functional_suite, "a selecting run whose test task turns on fail-fast in an action after the last look leaves no record"),
    ("a complement run never looks for an action after the last look", LAST_LOOK,
     "            if (look < 0 || own in 0 until look) return emptyList()",
     "            if (true) return emptyList()",
     functional_suite, "a complement whose configuration an action after the last look sets differently runs every test"),
    ("a selecting run with an action after the last look still narrows", LAST_LOOK,
     "            if (late.isNotEmpty()) return@run lateActions(late)",
     "            if (late.isNotEmpty()) return",
     functional_suite, "a resource an action after the last look writes runs everything"),
    ("a manifest's Class-Path is not followed by the selecting walk", CLASSPATH_FILES,
     "                                    pending.addLast(named to true)",
     "                                    pending.size",
     functional_suite, "a jar only another jar's manifest names runs the test that reads it when it changed"),
    ("a manifest's Class-Path is not followed by the complement's classpath digest", CLASSPATH_FILES,
     "                                    pending.addLast(named to true)",
     "                                    pending.size",
     functional_suite, "a jar only another jar's manifest names, built from a property differently, runs every test"),
    # A dependency resolved to another jar reaches every test with no changed path behind it: a
    # version read from a file `pathIgnore` leaves out, a `-P` property, a dynamic version.
    ("the classpath-files table leaves the dependencies out", CLASSPATH_FILES,
     "            is Walk.Found -> Walk.Found((walk.digests + rows).toSortedMap())",
     "            is Walk.Found -> walk",
     functional_suite, "a dependency version bumped in a properties file the build loads runs every test"),
    # A path does not pin a released version's bytes: a copy, an install of the same version or a
    # redeployed release downloaded afresh replaces it in place.
    ("a released Maven version copied over is named by its path", CLASSPATH_FILES,
     '                    home.key == USER_HOME -> contentDigest(entry)\n',
     '                    home.key == MAVEN_REPOSITORY && "-SNAPSHOT" !in relative -> NAMED_BY_PATH\n                    home.key == USER_HOME -> contentDigest(entry)\n',
     maven_suite, "a released dependency copied over in the local repository runs every test"),
    ("a released Maven version installed again is named by its path", CLASSPATH_FILES,
     '                    home.key == USER_HOME -> contentDigest(entry)\n',
     '                    home.key == MAVEN_REPOSITORY && "-SNAPSHOT" !in relative -> NAMED_BY_PATH\n                    home.key == USER_HOME -> contentDigest(entry)\n',
     maven_suite, "a released dependency installed again at the same version runs every test"),
    ("a redeployed released Maven version is named by its path", CLASSPATH_FILES,
     '                    home.key == USER_HOME -> contentDigest(entry)\n',
     '                    home.key == MAVEN_REPOSITORY && "-SNAPSHOT" !in relative -> NAMED_BY_PATH\n                    home.key == USER_HOME -> contentDigest(entry)\n',
     maven_suite, "a released dependency redeployed and downloaded afresh runs every test"),
    # Gradle generates its API jars on each machine and unpacks a distribution keyed by its URL:
    # either can change in place under the Gradle user home.
    ("a generated Gradle jar is named by its path", CLASSPATH_FILES,
     '        Regex("^caches/modules-2/"),\n',
     '        Regex("^caches/modules-2/"),\n        Regex("^caches/[^/]+/generated-gradle-jars/"),\n',
     functional_suite, "a generated Gradle jar replaced in place runs every test"),
    ("a wrapper distribution's jar is named by its path", CLASSPATH_FILES,
     '        Regex("^caches/modules-2/"),\n',
     '        Regex("^caches/modules-2/"),\n        Regex("^wrapper/dists/"),\n',
     functional_suite, "a wrapper distribution's jar replaced in place runs every test"),
    # A build may keep a jar it fetches under its project cache directory and replace it there.
    ("a jar under the project cache directory is named by its path", CLASSPATH_FILES,
     '                    home.key == PROJECT_CACHE_DIR -> contentDigest(entry)\n',
     '                    home.key == PROJECT_CACHE_DIR -> NAMED_BY_PATH\n',
     functional_suite, "a jar the build keeps under its project cache directory replaced in place runs every test"),
    ("a dependency's manifest Class-Path is not followed by the classpath-files table", CLASSPATH_FILES,
     "            if (rows[key] != NAMED_BY_PATH) following.addLast(key to entry)\n",
     "",
     functional_suite, "a file only a dependency's manifest names runs every test when it is replaced"),
    # The JDK's class loader follows the manifest of every class-path file, whatever its name: a
    # vendor's `VENDOR.JAR` puts what it names on the class path as a `vendor.jar` would.
    ("a dependency's manifest Class-Path is followed only from a file named .jar or .zip", CLASSPATH_FILES,
     "            if (!jar.isFile) continue",
     '            if (!jar.isFile || !(jar.name.endsWith(".jar") || jar.name.endsWith(".zip"))) continue',
     functional_suite, "a file an upper-case JAR dependency's manifest names runs every test when it is replaced"),
    ("the selecting walk does not follow the manifest of a file it digests whole", CLASSPATH_FILES,
     "                            pending.add(named to true)",
     "                            pending.size",
     functional_suite, "a jar an upper-case JAR a build jar's manifest names runs the test that reads it when it changed"),
    # The JDK's class loader resolves a `Class-Path` token with `java.net.URL`, which takes
    # characters `java.net.URI` rejects: a `lib/a[1].jar` is on the class path as any other.
    ("a manifest's Class-Path token is resolved as a URI, which rejects what the class loader opens", CLASSPATH_FILES,
     "            val url = runCatching { URL(base, token) }.getOrNull() ?: return@mapNotNull null",
     "            val url = runCatching { base.toURI().resolve(token).toURL() }.getOrNull() ?: return@mapNotNull null",
     functional_suite, "a file a dependency's manifest names with brackets runs every test when it is replaced"),
    # A token the class loader throws on, or opens on another host, is not one it ignores.
    ("a dependency's token the class loader cannot turn into a file gets no row", CLASSPATH_FILES,
     "                    rows[key] = UNREADABLE\n                    continue",
     "                    continue",
     unit_suite, "a dependency's token the class loader cannot turn into a file never compares equal"),
    # A manifest may name any directory, the file system's root included.
    ("a directory a dependency's manifest names is read without a file budget", CLASSPATH_FILES,
     "                    if (overBudget()) return null",
     "                    overBudget()",
     unit_suite, "the files of a directory a dependency's manifest names count against the file budget"),
    ("the files a manifest's directories hold are not counted with the build's own", CLASSPATH_FILES,
     "            gradleUserHome = gradleUserHome, spent = named.files,",
     "            gradleUserHome = gradleUserHome, spent = 0,",
     unit_suite, "the files of a directory a dependency's manifest names count against the file budget"),
    # A JVM handed a jar on its class path opens it by its real path, and resolves the jar's
    # `Class-Path` from there: beside a link's target, not beside the link.
    ("a symlinked jar's Class-Path is resolved from the link's directory only", CLASSPATH_FILES,
     "?.takeIf { it != file }",
     "?.takeIf { false }",
     functional_suite, "a file a symlinked dependency's manifest names beside its target runs every test when it is replaced"),
    # A jar a token names is opened by the path the token gave, never by its real path.
    ("a jar a manifest names has its own Class-Path resolved from its real path too", CLASSPATH_FILES,
     "classPathOf(jar, manifest, jar.absoluteFile.normalize() in onClasspath)",
     "classPathOf(jar, manifest, true)",
     unit_suite, "a jar a manifest names is followed from where it was named, link or not"),
    # Under a link in a directory above, as macOS's /var, both resolutions name one file.
    ("a file found from a jar's real path is not spelled as the jar's path as given", CLASSPATH_FILES,
     "real[token]?.let { respelled(it, above) }",
     "real[token]",
     unit_suite, "a link beside its target, or a jar under a linked directory, names each file once"),
    ("a classpath directory from outside the build is read without a file budget", CLASSPATH_FILES,
     "        for (file in directory.walkTopDown().onFail { _, failure -> throw failure }.filter { it.isFile }) {\n            if (overBudget()) return null",
     "        for (file in directory.walkTopDown().onFail { _, failure -> throw failure }.filter { it.isFile }) {\n            overBudget()",
     unit_suite, "the files of a classpath directory from outside the build count against the file budget"),
    ("a directory that cannot be listed under a classpath directory from outside the build is skipped", CLASSPATH_FILES,
     "        for (file in directory.walkTopDown().onFail { _, failure -> throw failure }.filter { it.isFile }) {",
     "        for (file in directory.walkTopDown().filter { it.isFile }) {",
     unit_suite, "a directory that cannot be listed under a classpath directory from outside the build never compares equal"),
    ("the complement digest reads a classpath directory from outside the build without a file budget", SELECTION_RECORD,
     "            val digest = runCatching { contentDigest(file) { inHome == null && ++outside > maxFiles } }",
     "            val digest = runCatching { contentDigest(file) { false } }",
     unit_suite, "a classpath directory from outside the build over the file budget digests to a value no run matches"),
    ("the complement digest does not count outside directories' files with the build's own", SELECTION_RECORD,
     "        val following = ClasspathFiles.classPathRows(read, files.toList(), gradleUserHome, maxFiles, outside)",
     "        val following = ClasspathFiles.classPathRows(read, files.toList(), gradleUserHome, maxFiles, 0)",
     unit_suite, "a classpath directory from outside the build over the file budget digests to a value no run matches"),
    ("the complement digest skips a directory it cannot list under a classpath directory", SELECTION_RECORD,
     "                for (each in file.walkTopDown().onFail { _, failure -> throw failure }.filter(File::isFile)) {",
     "                for (each in file.walkTopDown().filter(File::isFile)) {",
     unit_suite, "a directory that cannot be listed under a classpath directory from outside the build digests to a value no run matches"),
    ("the files of classpath directories from outside the build are not counted with the build's own", CLASSPATH_FILES,
     "        val named = classPathRows(following, classpath, gradleUserHome, maxFiles, outside)",
     "        val named = classPathRows(following, classpath, gradleUserHome, maxFiles, 0)",
     unit_suite, "the files of a classpath directory from outside the build count against the file budget"),
    ("a file that cannot be read under a directory a manifest names lets its row compare equal", CLASSPATH_FILES,
     "            if (digest == UNREADABLE) return UNREADABLE\n",
     "",
     unit_suite, "a file that cannot be read under a directory a dependency's manifest names never compares equal"),
    # Gradle's module cache is told by where it lies, under the Gradle user home: any other
    # directory may spell its path alike and hold what the tests read.
    ("Gradle's module cache is told by a path that spells caches/modules-2", CLASSPATH_FILES,
     '        gradleUserHome != null && file.startsWith(File(gradleUserHome.absoluteFile.normalize(), "caches/modules-2"))',
     '        "/caches/modules-2/" in file.invariantSeparatorsPath',
     functional_suite, "a directory a build jar's manifest names whose path only spells like Gradle's module cache runs the test that reads it when it changed"),
    # A task Develocity runs or chooses tests for is declined, and nothing of yoriwake's acts on it
    #: Test Distribution recorded half a suite's coverage even locally.
    ("Test Distribution is no longer detected", DEVELOCITY_DETECTION,
     '        RefusalKind.DEVELOCITY_TEST_DISTRIBUTION, "getTestDistribution", "distribution",',
     '        RefusalKind.DEVELOCITY_TEST_DISTRIBUTION, "getTestDistributionX", "distributionX",',
     functional_suite, "a test task with Test Distribution enabled declines and leaves the map byte-identical"),
    ("Predictive Test Selection is no longer detected", DEVELOCITY_DETECTION,
     '        RefusalKind.DEVELOCITY_TEST_SELECTION, "getPredictiveTestSelection", "predictiveSelection",',
     '        RefusalKind.DEVELOCITY_TEST_SELECTION, "getPredictiveTestSelectionX", "predictiveSelectionX",',
     functional_suite, "a test task with Develocity test selection enabled declines and leaves the map byte-identical"),
    ("an unreadable Develocity extension reads as off", DEVELOCITY_DETECTION,
     "                        .getOrElse { unread = unread ?: Undetermined(feature, describe(it)); null }",
     "                        .getOrElse { null }",
     unit_suite, "an extension whose getter throws is undetermined"),
    ("the Develocity decline is not registered", TEST_TASK_WIRING,
     "        declineUnderDevelocity(project, test, mapDir)\n",
     "",
     functional_suite, "a test task with Test Distribution enabled declines and leaves the map byte-identical"),
    ("a declined run's records are decoded", DECODE_RUN,
     "        if (develocityDeclined.delete()) {",
     "        if (false) {",
     functional_suite, "a declined run's decode reports the decline and nothing else"),
    ("the agent is attached on a declined run", TEST_TASK_WIRING,
     "            if (declinedUnderDevelocity(task as Test)) return@doFirst\n",
     "",
     functional_suite, "a declined run starts its test JVM without the yoriwake agent"),
    ("the provenance check runs on a declined run", SELECTION_WIRING,
     "        // A declined run leaves the map exactly as it was: no check, no clear.\n"
     "        if (refusedAtExecution(test)) return@doFirst\n",
     "",
     functional_suite, "a declined selecting run leaves an unlisted map byte-identical"),
    ("the parallelism decline overrides the Develocity one", TEST_TASK_WIRING,
     "            // Already declined, with the host's JaCoCo left as the host set it, or with tests named,\n"
     "            // which select nothing and, unless the run observes, capture nothing.\n"
     "            if (declinedUnderDevelocity(test) || (!observing && declinedForNamedTests(test, planned))) return@doFirst\n",
     "",
     functional_suite, "a declined run with in-JVM parallelism keeps its token and the host's JaCoCo"),
    ("the unknown-age fallback captures on a declined run", SELECTION_WIRING,
     '    test.doFirst(YORIWAKE_ACTION) {\n        if (refusedAtExecution(test)) return@doFirst\n        // Read here, where',
     '    test.doFirst(YORIWAKE_ACTION) {\n        // Read here, where',
     functional_suite, "a declined selecting run on a map of unknown age writes nothing"),
    # Tests named with `--tests` all run on a selecting run: selection used to drop a named
    # test the change did not reach, and the build failed on "No tests found".
    ("the named-tests decline is not registered", TEST_TASK_WIRING,
     "        if (runPlan.asked != RunPlan.Kind.RECORD) declineNamedTests(test, mapDir, fromBuildScript, runPlan.observing)\n",
     "",
     functional_suite, "a test named with --tests runs every method under selection"),
    ("the stale-change-set check overrides the named-tests decline", SELECTION_WIRING,
     "        // A provenance refusal already runs everything over a cleared map, which has no drift to compare.\n"
     "        if (refusedAtExecution(test)) {\n",
     "        // A provenance refusal already runs everything over a cleared map, which has no drift to compare.\n"
     "        if (declinedUnderDevelocity(test)) {\n",
     functional_suite, "named tests decline when the tree changes after configuration"),
    # Tests an IDE adds to the filter after the build script ran all run on a selecting run, with
    # the configuration cache on: its test launcher adds them after the cache entry is
    # stored, so a decline decided from a stored provider let selection drop the test it named.
    ("patterns added for the run do not decline selection", TEST_TASK_WIRING,
     "        addedIncludePatterns.isNotEmpty() -> RefusalKind.TESTS_NAMED to\n"
     "            \"tests were named for this run (filter.includePatterns=${addedIncludePatterns.sorted()})\"\n",
     "",
     functional_suite, "a test named for this run after the build script ran runs every method under selection"),
    ("the named-tests decline reads the filter when the configuration cache stores", SELECTION_WIRING,
     "    test.doFirst(YORIWAKE_ACTION) {\n"
     "        if (declinedUnderDevelocity(test)) return@doFirst\n"
     "        val (kind, reason) = readFilterVerdict(test, fromBuildScript).namedTestsDecline() ?: return@doFirst\n",
     "    val stored = test.project.provider { readFilterVerdict(test, fromBuildScript) }\n"
     "    test.doFirst {\n"
     "        if (declinedUnderDevelocity(test)) return@doFirst\n"
     "        val (kind, reason) = stored.get().namedTestsDecline() ?: return@doFirst\n",
     functional_suite, "a test class an IDE asks for runs every method under selection"),
    # The explanation compares the filter with the build script's copy: compared with itself, it
    # never sees a pattern a `whenReady` hook added, and promises a narrowing the run declines.
    ("the explanation compares the filter with itself", EXPLAIN_TASK,
     "                    readFilterVerdict(test, buildScriptPatterns).namedTestsDecline()\n",
     "                    readFilterVerdict(test, TestPatterns.of(test.filter)).namedTestsDecline()\n",
     functional_suite, "the explanation names the decline for a test named for this run"),
    # A selecting run asked to run everything records instead, from the command line or a
    # commit message; a scan git cannot answer still leaves the parallelism refusal in force.
    ("a full run asked for on the command line still selects", RUN_PLAN,
     "            if (fullRun) {\n",
     "            if (false) {\n",
     functional_suite, "a full run asked for on the command line runs everything and records the map"),
    ("a commit asking for a full run still selects", RUN_PLAN,
     "                        read.marked?.let {\n",
     "                        read.marked.takeIf { false }?.let {\n",
     functional_suite, "a commit asking for a full run runs everything, records the map and names the commit"),
    # A message may hold any byte but NUL: cutting it at a record separator, as the scan once
    # framed its records, drops a marker written after one.
    ("a commit message is cut at a record separator byte", CHANGE_DETECTION,
     "        val commits = raw.split('\\u0000').mapNotNull { record ->\n",
     "        val commits = raw.split('\\u0000').map { it.substringBefore('\\u001e') }.mapNotNull { record ->\n",
     unit_suite, "a marker after a record separator byte in the same message is found"),
    # A branch the build lists in fullRunBranches runs everything and records: a matcher that
    # never matches leaves the default branch selecting, and its map never refreshes.
    ("a listed branch never matches", RUN_PLAN,
     "            fullRunBranches.firstOrNull { Glob.matches(it, name) }\n",
     "            fullRunBranches.firstOrNull { false && Glob.matches(it, name) }\n",
     functional_suite, "on a listed branch a selecting run runs everything and dates the map"),
    # An observing run decides as a selecting run does and runs every test anyway: the filter
    # returning the selecting verdict skips the tests the report exists to show failing.
    ("an observing run leaves out what selection would leave out", SELECTION_FILTER,
     "        if (run.observing()) {\n"
     "            return FilterResult.included(\"the run observes selection\");\n"
     "        }\n",
     "",
     functional_suite, "an observing run executes every test and records what selection would have left out"),
    # ...and captures as a recording run does: taking a selecting run's capture decision leaves a
    # narrowed observation's map uncaptured, and the map it reports against stops refreshing.
    ("an observing run takes a selecting run's capture decision", SELECTING_STEP,
     "            observing -> OBSERVING_CAPTURE\n",
     "            false -> OBSERVING_CAPTURE\n",
     functional_suite, "an observing run writes the map a recording run writes on the same state"),
    # A complement run leaves out a test only when the selecting run's record shows it ran to
    # an outcome under the same commit, tree, task, build, classpath, configuration and test JVM.
    # One guard per way a test that should run could be left out; each removes its check.
    ("a complement record lists an included test that never finished", DECISION_RECORD,
     "            String ran = row.verdict.included() ? RanTests.outcome(row.testId) : null;",
     "            String ran = row.verdict.included() ? \"SUCCESSFUL\" : null;",
     agent_suite, "each included row whose test passed or failed carries a ran line"),
    ("a complement record lists an aborted or skipped test as ran", RAN_TESTS,
     "        if (testId != null && (\"SUCCESSFUL\".equals(status) || \"FAILED\".equals(status))) {",
     "        if (testId != null && status != null) {",
     agent_suite, "only a passed or failed outcome is kept"),
    ("a complement run takes a record from another commit", SELECTION_RECORD,
     "        now.commit == null || now.commit != recorded.commit ->",
     "        false ->",
     functional_suite, "a commit since the selecting run runs every test"),
    ("a complement run takes a record on a tree that is not clean", SELECTION_RECORD,
     "        !now.clean -> \"the working tree, which is not clean\"",
     "        false -> \"the working tree, which is not clean\"",
     functional_suite, "an untracked file since the selecting run runs every test"),
    ("a selecting run records over a tree not clean where it started", SELECTION_RECORD,
     "            !start.stamp.clean -> return remove(",
     "            false -> return remove(",
     unit_suite, "a tree not clean where the run started removes the record"),
    ("a selecting run records over a tree not clean where it ended", SELECTION_RECORD,
     "            status.isNotEmpty() -> return remove(",
     "            false -> return remove(",
     unit_suite, "a tree not clean where the run ended removes the record"),
    ("a selecting run records though HEAD moved during it", SELECTION_RECORD,
     "            head != start.stamp.commit -> return remove(",
     "            false -> return remove(",
     unit_suite, "HEAD moving during the run removes the record"),
    ("a complement run takes a record over another classpath", SELECTION_RECORD,
     "        now.classpath != recorded.classpath ->",
     "        false ->",
     functional_suite, "a classpath resolved differently runs every test"),
    # A read-only dependency cache names its jars as the Gradle home's module cache does, wherever it lies.
    ("the complement digest names a read-only cache's jar by its absolute path", SELECTION_RECORD,
     "            val inHome = (sequenceOf(gradleUserHome to \"\") + readOnlyHomes.entries.asSequence().map { it.toPair() })",
     "            val inHome = (sequenceOf(gradleUserHome to \"\"))",
     unit_suite, "the classpath digest names a read-only dependency cache's jars as the Gradle home's"),
    ("the complement digest trusts a read-only module cache on the classpath whole, unread", SELECTION_RECORD,
     "                        ?.let { if (prefix.isEmpty() || it.isEmpty()) prefix + it else \"$prefix/$it\" }",
     "                        ?.let { if (prefix.isEmpty()) it else \"$prefix/$it\" }",
     unit_suite, "the classpath digest names a read-only dependency cache's jars as the Gradle home's"),
    ("a Gradle build's complement digest does not read GRADLE_RO_DEP_CACHE", SELECTION_RECORD,
     "        readOnlyHomes: Map<File, String> = ClasspathFiles.readOnlyModuleCache()?.let { mapOf(it to \"caches/modules-2\") }.orEmpty(),",
     "        readOnlyHomes: Map<File, String> = emptyMap(),",
     functional_suite, "a read-only dependency cache moved, or swapped for the Gradle home's cache"),
    # A Maven invocation keeps only the git answers that cannot move with HEAD or the work tree.
    ("a Maven invocation keeps git answers that move with the tree", CHANGE_DETECTION,
     "        else -> false\n",
     "        else -> true\n",
     unit_suite, "an invocation asks the top level and a git path once, and HEAD and status each time"),
    ("a Maven invocation keeps a merge base of a named ref", CHANGE_DETECTION,
     "            COMMIT_ID.matches(arguments[2]) && COMMIT_ID.matches(arguments[3])",
     "            true",
     unit_suite, "a merge base is kept only between two commits named by id"),
    # A stamp digests its classpath only when a comparison can read it, and reads it whole then.
    ("a stamp skips the classpath digest on a clean tree", SELECTION_RECORD,
     "                else -> classpath\n",
     "                else -> notDigested(\"always\")\n",
     unit_suite, "a selecting run that starts clean digests its classpath once"),
    ("a complement skips the classpath comparison", SELECTION_RECORD,
     "                ?: mismatch(recorded, fields.copy(classpath = classpath))",
     "                ?: null",
     unit_suite, "a complement digests its classpath once the fields before it match, and reports what mismatch does"),
    ("a complement run takes a record of another task configuration", SELECTION_RECORD,
     "        now.configuration != recorded.configuration ->",
     "        false ->",
     functional_suite, "a task configured differently runs every test"),
    ("a complement run takes a record from another test JVM", SELECTION_RUN,
     "            if (!here.equals(recorded)) {",
     "            if (false) {",
     agent_suite, "a complement run on another Java runtime than the record's runs everything"),
    ("a selecting run records parts from different test JVMs", SELECTION_RECORD,
     "            if (identity != null && identity != own) {",
     "            if (false) {",
     unit_suite, "parts from test JVMs on different runtimes remove the record"),
    ("a complement run takes a record of another task", SELECTION_RECORD,
     "        now.task != recorded.task ->",
     "        false ->",
     unit_suite, "a record of another task never matches"),
    ("a complement run takes a record of another build", SELECTION_RECORD,
     "        now.buildRoot != recorded.buildRoot || now.buildPath != recorded.buildPath ->",
     "        false ->",
     functional_suite, "a record another build of the same repository wrote runs every test"),
    ("a selecting run merges a part another run left", SELECTION_RECORD,
     "            if (notes[AgentContract.RUN_TOKEN_NOTE] != token) {",
     "            if (false) {",
     unit_suite, "a part another run left removes the record"),
    ("a complement run leaves out a test of a class the record names", SELECTION_FILTER,
     "        if (descriptor.getType() == TestDescriptor.Type.TEST && read.ran.containsKey(id)) {",
     "        if (descriptor.getType() == TestDescriptor.Type.TEST && read.ran.keySet().stream().anyMatch(k -> k.startsWith(id.substring(0, id.lastIndexOf('/') + 1)))) {",
     agent_suite, "a complement run leaves out exactly the tests the record lists as ran"),
    ("a complement run leaves out a leaf container the record lists", SELECTION_FILTER,
     "        if (descriptor.getType() == TestDescriptor.Type.TEST && read.ran.containsKey(id)) {",
     "        if (read.ran.containsKey(id)) {",
     agent_suite, "a complement run runs a leaf container whatever the record lists"),
    ("a complement run leaves out a test of an engine that runs everything", SELECTION_FILTER,
     "        if (FilterRule.engineRunsEverything(id)) {\n            run.countComplementRan();",
     "        if (false) {\n            run.countComplementRan();",
     agent_suite, "a complement run runs every test of an engine that runs everything"),
    # The test JVM has the last word on whether its tests run one at a time: a setting the plugin
    # did not see must still keep interleaved tests out of the map.
    ("a test JVM that sees parallel execution captures", PLATFORM_EVENTS,
     "        if (concurrent != null) {",
     "        if (false && concurrent != null) {",
     agent_suite, "a test JVM whose tests may run concurrently captures nothing and says why"),
    ("a capture that could not start or lost records goes unsaid", PROBE_REPORTER,
     "            if (capturing && result.isFailure()) {",
     "            if (false) {",
     agent_suite, "prints what went wrong and nothing else, and the probe file holds both"),
    ("a test JVM whose agent the build turned off says capture failed", PROBE_REPORTER,
     "            if (capturing && result.isFailure()) {",
     "            if (result.isFailure()) {",
     agent_suite, "an agent that is not there is printed only where the build asked for a capture"),
    ("a worker that captured nothing over parallelism lets the decode go on", DECODE_RUN,
     "        if (unconfirmed.isNotEmpty()) {",
     "        if (false) {",
     functional_suite, "parallel execution a host's doFirst turns on records nothing"),
    # A flagged recording run turns the engines' parallel switches off, and only then captures.
    ("a flagged recording run leaves parallel execution on", TEST_TASK_WIRING,
     '                ParallelismDetector.SWITCHES.forEach { test.systemProperty(it, "false") }',
     '                ParallelismDetector.SWITCHES.forEach { test.systemProperty(it, "true") }',
     functional_suite, "a flagged recording run of a parallel suite records it one test at a time"),
    ("a flagged selecting run of a parallel suite is declined", TEST_TASK_WIRING,
     "            if (recordSequentially && platform) {\n                keepParallelism(",
     "            if (false) {\n                keepParallelism(",
     functional_suite, "a flagged selecting run narrows with the suite's own scheduling and captures nothing"),
    ("recordSequentially is always on", PROJECT_SETTINGS,
     "            s.settings.recordSequentially ?: s.extension { it.recordSequentially.getOrElse(false) } ?: false",
     "            true",
     functional_suite, "the extension property alone records sequentially, and the command line turns it off"),
    ("the read-back ignores the vintage engine's switch", PARALLEL_READ_BACK,
     "        if (enabled(parameters.apply(VINTAGE))) {",
     "        if (false) {",
     agent_suite, "the vintage engine's switch on is unconfirmed, naming it"),
    ("a flagged selecting run overrides parallelism and captures", TEST_TASK_WIRING,
     "            if (recordSequentially && platform && recording) {",
     "            if (recordSequentially && platform) {",
     functional_suite, "a flagged selecting run on a map of unknown age keeps the suite's scheduling and records nothing"),
    ("a flagged TestNG task takes the JUnit Platform override", TEST_TASK_WIRING,
     "            val platform = test.options is org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions\n",
     "            val platform = true\n",
     functional_suite, "the flag leaves a parallel TestNG suite declined, and says it covers the JUnit Platform only"),
    ("a run that kept its parallel scheduling is not counted by the schedule", DECODE_RUN,
     "            if (marker.delete()) recordSchedule(taskPath, fullRun = datesTheMap && (!selecting || fullRunMarker.delete()))\n",
     "            marker.delete()\n",
     functional_suite, "flagged selecting runs count toward the scheduled full run"),
    ("the build's recordSequentially is ignored", PROJECT_SETTINGS,
     "            s.settings.recordSequentially ?: s.extension { it.recordSequentially.getOrElse(false) } ?: false",
     "            s.settings.recordSequentially ?: false",
     functional_suite, "the extension property alone records sequentially, and the command line turns it off"),
    ("the decision record keeps the plugin's word over the test JVM's", SELECTION_RUN,
     "            String parallelism = Concurrency.unconfirmed() != null",
     "            String parallelism = false",
     functional_suite, "a flagged run whose host turns parallel execution back on records nothing"),
    # A test an engine starts and never finishes is closed not known to pass, so the rest of the
    # capture can date the map; at JVM shutdown nothing is closed.
    ("a finished container leaves the tests beneath it open", CAPTURE_SESSION,
     '                closeOpen(container + "/");',
     '                if (false) closeOpen(container + "/");',
     agent_suite, "a test left open is closed not known to pass when its container finishes, and the next keeps its outcome"),
    ("a late finish of a test closed early takes the next test's window", CAPTURE_SESSION,
     "            if (!ended && !closedEarly.remove(id)) {",
     "            if (!ended) {",
     agent_suite, "a finish that comes after its container closed the test takes nothing from the next test"),
    ("the run's end leaves the tests still open", CAPTURE_SESSION,
     '                closeOpen("");',
     '                if (false) closeOpen("");',
     agent_suite, "a test still open when the plan finishes is closed not known to pass, and the worker completes"),
    # Under Maven the run file alone answers: Surefire lets a user property override a system one.
    ("the Maven host answers from system properties", MAVEN_HOST,
     "            read = read(runFile);\n",
     "            read = new HashMap<>();\n            for (String key : System.getProperties().stringPropertyNames()) {\n                read.put(key, System.getProperty(key));\n            }\n",
     agent_suite, "the run file answers, never a system property of the same name"),
    ("a run file cut short answers nothing, not a refusal", MAVEN_HOST,
     "            answers.clear();\n",
     "            answers.clear();\n            if (answers.isEmpty()) return answers;\n",
     agent_suite, "a run file cut short refuses the run and names only the map directory"),
    # A JVM that runs several test plans records each into its own directory, and is read as one JVM:
    # what a plan touched is there for every later plan's tests, and is written once.
    ("a JVM's later test plan is decoded as if it started the JVM", COVERAGE_DECODER,
     "            offset = highest\n",
     "            offset = 0\n",
     decoder_suite, "a JVM's test plans are decoded as one JVM, each after the one before it"),
    ("a JVM's test plans are decoded as JVMs of their own", COVERAGE_DECODER,
     "        val jvms = workers.groupBy { jvmDirectory(it.name) }\n",
     "        val jvms = workers.groupBy { it.name }\n",
     decoder_suite, "a JVM's test plans are decoded as one JVM, each after the one before it"),
    ("a later plan's teardown counts for the tests after it only", COVERAGE_DECODER,
     "            if (at in windows) return at\n            val first",
     "            if (at > 0) return at\n            val first",
     decoder_suite, "a class executed outside every test is dated at the class before it"),
    ("a file read in a later plan's teardown counts for the tests after it only", COVERAGE_DECODER,
     "            read.merge(kind to path, timeline.touched(sequence), ::minOf)\n",
     "            read.merge(kind to path, timeline.position(sequence), ::minOf)\n",
     decoder_suite, "a touch after the last plan's last record is dated at the class before it, in every table"),
    ("a teardown's touch counts for its class's last test alone", COVERAGE_DECODER,
     "            datedAfter[at] = if (passed) classStart else",
     "            datedAfter[at] = if (passed) at else",
     decoder_suite, "a touch in a teardown is dated at its class's first test, for a runner as for a class"),
    ("what closes with a plan counts for its last class alone", COVERAGE_DECODER,
     "minOf(first, datedAfter.lastEntry().value)",
     "datedAfter.lastEntry().value",
     decoder_suite, "what closes with a plan of several classes is dated at the plan's first test"),
    ("a skipped test hides its own class's first test", COVERAGE_DECODER,
     "minOf(classStart, datedAfter.lowerEntry(at)?.value ?: 0)",
     "(datedAfter.lowerEntry(at)?.value ?: 0)",
     decoder_suite, "a class whose last test was skipped keeps its own first test when another class ran in between"),
    ("a suite's teardown counts for its last member alone", COVERAGE_DECODER,
     'if (testId.startsWith("[suite:", underEngine + 2)) outermost else ',
     "",
     decoder_suite, "a suite's teardown is dated at the first test of its first member"),
    ("a class whose tests ran in turns with another's is dated at its last turn", COVERAGE_DECODER,
     'classStarts.getOrPut(classOf(testId) ?: "plan $plan") { at }',
     'if (classOf(testId) == classStarts.keys.lastOrNull()) classStarts.values.last() else at.also { classStarts.clear(); classStarts[classOf(testId) ?: "plan $plan"] = at }',
     decoder_suite, "a teardown after two classes ran in turns is dated at its own class's first test"),
    ("a skipped class stands for the one whose teardown came after it", COVERAGE_DECODER,
     "            datedAfter[at] = if (passed) classStart else",
     "            datedAfter[at] = if (true) classStart else",
     decoder_suite, "a failed or skipped test does not stand for the class before a touch"),
    ("a test its container's end closed owns the teardown its window holds", COVERAGE_DECODER,
     "exec.length() > 0L && parts[3] != OUTCOME_UNKNOWN",
     "exec.length() > 0L",
     decoder_suite, "a test its container's end closed holds the teardown, so a touch there is the whole class's"),
    ("a skipped test owns the touches filed under it", COVERAGE_DECODER,
     "exec.length() > 0L && parts[3] != OUTCOME_UNKNOWN",
     "parts[3] != OUTCOME_UNKNOWN",
     decoder_suite, "a touch filed under a skipped test is not that test's"),
    ("a jar reached between two plans is dated in its own plan", COVERAGE_DECODER,
     "reached.merge(value, timeline.touched(sequence), ::minOf)",
     "reached.merge(value, timeline.position(sequence), ::minOf)",
     decoder_suite, "a touch in a middle plan's teardown is dated at the class before it, in every table"),
    ("a name missed between two plans is dated in its own plan", COVERAGE_DECODER,
     "missed.merge(value, timeline.touched(sequence), ::minOf)",
     "missed.merge(value, timeline.position(sequence), ::minOf)",
     decoder_suite, "a touch in a middle plan's teardown is dated at the class before it, in every table"),
    ("a line seen between two plans is dated in its own plan", COVERAGE_DECODER,
     "debug.merge(name, timeline.touched(sequence), ::minOf)",
     "debug.merge(name, timeline.position(sequence), ::minOf)",
     decoder_suite, "a touch in a middle plan's teardown is dated at the class before it, in every table"),
    ("a class file scanned between two plans is dated in its own plan", COVERAGE_DECODER,
     "first = { name, sequence -> first.merge(name, timeline.touched(sequence), ::minOf) }",
     "first = { name, sequence -> first.merge(name, timeline.position(sequence), ::minOf) }",
     decoder_suite, "a touch in a middle plan's teardown is dated at the class before it, in every table"),
    ("a lookup between two plans is read as discovery's", COVERAGE_DECODER,
     "        var planStarted = plan > 1\n",
     "        var planStarted = false\n",
     decoder_suite, "a touch between two plans is dated at the class before it, in every table, startup record or not"),
    ("a class handed to project code between two plans is not dated by it", COVERAGE_DECODER,
     "                if (several) first.filterValues(timeline::isBeforePlan).keys.forEach { touchNamed(it, 0) }\n",
     "",
     decoder_suite, "project code that ran between two plans may have kept every class the JVM had by then"),
    ("a plan that failed to record something is trusted", COVERAGE_DECODER,
     "                !File(worker, INDEX_FILE).isFile || !File(worker, PLAN_COMPLETE_FILE).isFile ->\n",
     "                false ->\n",
     decoder_suite, "a plan that failed to record something touches every class from its start"),
    ("a missing plan is passed over", COVERAGE_DECODER,
     "                number != expected ->",
     "                false ->",
     decoder_suite, "a missing plan touches every class from where it would have begun, and the plans before it keep their touches"),
    ("every test plan records into the JVM's one directory", PLATFORM_EVENTS,
     "                captured == 1 ? worker : worker + AgentContract.PLAN_DIR_SUFFIX + captured, false);",
     "                worker, false);",
     agent_suite, "each test plan a JVM runs records into a directory of its own, each complete on its own"),
    ("a launcher a test started records its tests as the task's", PLATFORM_EVENTS,
     "        outermost = EXECUTING.incrementAndGet() == 1;",
     "        outermost = EXECUTING.incrementAndGet() > 0;",
     agent_suite, "a launcher started inside a test records none of its tests"),
    ("a selecting run merges a part cut short", SELECTION_RECORD,
     "            if (notes[AgentContract.ROWS_NOTE] != rows.toString()) {",
     "            if (false) {",
     unit_suite, "a part cut short removes the record"),
    ("a selection record cut short is read", SELECTION_RECORD_FILE,
     "        if (!String.valueOf(rows).equals(notes.get(AgentContract.ROWS_NOTE))) {",
     "        if (false) {",
     unit_suite, "a record whose rows were cut short reads as unusable"),
    ("a selecting run that did not narrow keeps an earlier record", SELECTION_RECORD,
     "        File(mapDir, AgentContract.SELECTION_FILE).delete()\n        return Outcome.Removed(reason)",
     "        return Outcome.Removed(reason)",
     unit_suite, "a selecting run that did not narrow removes the record"),
    ("the decode never removes an earlier selection record", DECODE_RUN,
     "        if (asksSelection && marker.isFile) {",
     "        if (false) {",
     functional_suite, "a selecting run that runs everything removes an earlier run's record"),
    ("a new selection record is not a complement run's input", SELECTION_WIRING,
     "    test.inputs.property(\"yoriwake.complement\", text?.let(::complementDigest) ?: \"none\")",
     "    test.inputs.property(\"yoriwake.complement\", \"none\")",
     functional_suite, "a complement run whose record was replaced since the last one is not up to date"),
    # Under a trusted-map list the map directory is unreviewed input a cache could have written, and
    # the record in it is outside the map's digest: only a record handed over as a directory is used.
    ("a complement run under a trusted-map list takes the record in the map directory", SELECTION_WIRING,
     "        from.isEmpty() && settings.trustedMaps != null -> RefusalKind.COMPLEMENT_RECORD_MISMATCH to",
     "        false -> RefusalKind.COMPLEMENT_RECORD_MISMATCH to",
     functional_suite, "with a trusted-map list, this build's own record runs every test"),
    # A complement leaves out a test only when it ran against identical classpath content: the
    # build's own outputs (generated resources, class files, jar entries) are digested by content.
    ("a complement's classpath digest names the build's outputs by path only again", SELECTION_RECORD,
     "ClasspathFiles.walk(built, emptyList(), rootDir, classes = true, text = text, gradleUserHome = gradleUserHome, maxFiles = maxFiles, spent = following.files)",
     "ClasspathFiles.walk(emptyList(), emptyList(), rootDir, classes = true, text = text, gradleUserHome = gradleUserHome, maxFiles = maxFiles, spent = following.files)",
     unit_suite, "the classpath digest follows what the build generated into a directory under it"),
    # What the classpath holds under the root's `.gradle` is outside that walk, so it is read beside its name.
    ("a complement's classpath digest names what the classpath holds under .gradle by path only", SELECTION_RECORD,
     'return@map "root:$it " + digest',
     'return@map "root:$it"',
     functional_suite, "a jar the build keeps under its project cache directory, replaced between the two runs, runs every test"),
    ("a complement run leaves out tests that ran against another generated classpath file", SELECTION_RECORD,
     "ClasspathFiles.walk(built, emptyList(), rootDir, classes = true, text = text, gradleUserHome = gradleUserHome, maxFiles = maxFiles, spent = following.files)",
     "ClasspathFiles.walk(emptyList(), emptyList(), rootDir, classes = true, text = text, gradleUserHome = gradleUserHome, maxFiles = maxFiles, spent = following.files)",
     functional_suite, "a file the build generates from a property differently runs every test"),
    # A walk that cannot vouch for every file must digest to a value no other run matches.
    ("a classpath walk that cannot vouch for every file digests alike in both runs", SELECTION_RECORD,
     "    private fun unmatched(reason: String) = \"$UNMATCHED${UUID.randomUUID()} $reason\"",
     "    private fun unmatched(reason: String) = \"$UNMATCHED $reason\"",
     unit_suite, "a classpath entry under the build that cannot be read digests to a value no run matches"),
    ("class files leave the complement's classpath digest", SELECTION_RECORD,
     "ClasspathFiles.walk(built, emptyList(), rootDir, classes = true, text = text, gradleUserHome = gradleUserHome, maxFiles = maxFiles, spent = following.files)",
     "ClasspathFiles.walk(built, emptyList(), rootDir, classes = false, text = text, gradleUserHome = gradleUserHome, maxFiles = maxFiles, spent = following.files)",
     unit_suite, "the classpath digest follows what the build generated into a directory under it"),
    # A jar a dependency's manifest names lies outside the build, where neither the commit nor a
    # clean tree keeps it from being replaced between a selecting run and its complement.
    ("the complement's classpath digest does not follow a dependency's manifest Class-Path", SELECTION_RECORD,
     "            read += name to file\n",
     "",
     unit_suite, "the classpath digest follows a jar only a dependency's manifest names, at the same path"),
    ("a complement run leaves out tests that ran against another jar a dependency's manifest names", SELECTION_RECORD,
     "            read += name to file\n",
     "",
     functional_suite, "a jar only a dependency's manifest names, replaced in place, runs every test"),
    ("a named jar that cannot be read lets the complement's classpath digest match", SELECTION_RECORD,
     "        (followed.entries + content.entries).firstOrNull",
     "        content.entries.firstOrNull",
     unit_suite, "a jar a dependency's manifest names that cannot be read digests to a value no run matches"),
    # An unreadable selection record must not reach Gradle's configuration-time read.
    ("an unreadable selection record is handed to Gradle to read at configuration", SELECTION_WIRING,
     "    val text = if (!record.isFile || java.nio.file.Files.isReadable(record.toPath())) {",
     "    val text = if (true) {",
     functional_suite, "a record that cannot be read runs every test, as having no record"),
    # Not a way to skip a test: a complement run that captured nothing on purpose is decoded as one
    # whose listener never loaded, and warns that it recorded no coverage.
    ("a complement run's decode reads it as a capture", DECODE_RUN,
     "        if (complementing && complemented.isFile) {",
     "        if (false) {",
     functional_suite, "a selecting run and its complement at one commit run every test exactly once"),
    ("a planned undetermined decline skips the parallelism refusal", SELECTION_WIRING,
     "    return kind in NAMED_TESTS_REFUSALS && kind != planned?.token\n",
     "    return kind in NAMED_TESTS_REFUSALS\n",
     functional_suite, "a run declined because git cannot list the messages still refuses in-JVM parallelism"),
    ("the parallelism refusal overrides the named-tests decline", TEST_TASK_WIRING,
     "            if (declinedUnderDevelocity(test) || (!observing && declinedForNamedTests(test, planned))) return@doFirst\n",
     "            if (declinedUnderDevelocity(test)) return@doFirst\n",
     functional_suite, "named tests decline under in-JVM parallelism"),
    ("the provenance check overrides the named-tests decline", SELECTION_WIRING,
     "        // A declined run leaves the map exactly as it was: no check, no clear.\n"
     "        if (refusedAtExecution(test)) return@doFirst\n",
     "        // A declined run leaves the map exactly as it was: no check, no clear.\n"
     "        if (declinedUnderDevelocity(test)) return@doFirst\n",
     functional_suite, "named tests decline on a map the trusted list does not name, and leave it in place"),
    ("a later selection action overrides the named-tests decline", SELECTION_WIRING,
     "        .map { it.token } + DEVELOCITY_REFUSALS + NAMED_TESTS_REFUSALS\n",
     "        .map { it.token } + DEVELOCITY_REFUSALS\n",
     functional_suite, "named tests decline even when a change would force a full run"),
    # The host's JaCoCo file holds what an instrumented run executed: the agent's per-test
    # take used to leave it with almost nothing, and the host's report read close to zero.
    ("the host's JaCoCo file is not restored after a run", TEST_TASK_WIRING,
     "        afterTest.attachTo(test)\n",
     "",
     functional_suite, "the report of a capture run equals the report of a run without the plugin"),
    ("a failed run's host JaCoCo file is not restored", DECODE_TASK,
     "        afterTest.runIfPending(taskPath, logger)\n",
     "",
     functional_suite, "a failing test restores the host file before the host's report reads it"),
    # On a run given a trusted-map list, a map narrows only when the list names its exact digest
    #: a pull request can restore a map from a cache scope it wrote.
    # A list an earlier release wrote vouches for none of the files this version added to the digest:
    # recognising it may only change the refusal's reason, never trust the map.
    ("an earlier digest scheme's match is trusted", MAP_PROVENANCE,
     "                return Verdict.Untrusted(\n                    \"the trusted-map list was written by",
     "                if (true) return Verdict.Trusted(digest)\n"
     "                return Verdict.Untrusted(\n                    \"the trusted-map list was written by",
     unit_suite, "a file only this version digests, changed under an earlier list, is still not trusted"),
    ("a listed map is trusted whatever its content", MAP_PROVENANCE,
     "        if (listed != digest) {",
     "        if (false) {",
     functional_suite, "a map that differs from its trusted digest runs every test"),
    # A change above the large-change threshold runs everything without its analysis; counted
    # against the requested base, or an aging map would turn every small change into a full run.
    ("a change above the large-change threshold is analysed", SELECTION_SETUP,
     "            LargeChange.refusal(counted(asked.ref, changed), largeChange, asked.ref)?.let { reason ->",
     "            LargeChange.refusal(counted(asked.ref, changed), Int.MAX_VALUE, asked.ref)?.let { reason ->",
     functional_suite, "more changed paths than the threshold run everything and record the map"),
    ("the large-change threshold counts the change widened to the map's age", SELECTION_SETUP,
     "        val asked = widening.requested ?: widened\n",
     "        val asked = widened\n",
     functional_suite, "an old map does not push a small change over the threshold"),
    ("the large-change threshold counts paths pathIgnore takes out", SELECTION_WIRING,
     "            changed, pathIgnoreDeclaration(project, pathIgnore, pathIgnoreDefaults, sourceDirs, listOf(base), changed, buildMemo),",
     "            changed, pathIgnoreDeclaration(project, emptyList(), false, sourceDirs, listOf(base), changed, buildMemo),",
     functional_suite, "paths pathIgnore takes out are not counted"),
    ("the large-change threshold counts paths notReadByTests lists", SELECTION_WIRING,
     "            notReadByTests,\n",
     "",
     functional_suite, "paths notReadByTests lists are not counted"),
    ("yoriwakeExplain counts paths notReadByTests lists", EXPLAIN_TASK,
     "            LargeChange.counted(changed, ignore, values[SettingsCatalog.notReadByTests])",
     "            LargeChange.counted(changed, ignore)",
     functional_suite, "paths notReadByTests lists are not counted"),
    ("the provenance check is not registered", SELECTION_WIRING,
     "        refuseAnUnverifiedMap(project, test, mapDir, listed.digest, jacoco, observing)\n",
     "",
     functional_suite, "a map the list does not name runs every test"),
    ("the coverage file is left out of the digest", MAP_PROVENANCE,
     "        AgentContract.COVERAGE_FILE,\n",
     "",
     unit_suite, "an edited coverage file changes the digest"),
    ("an untrusted map is merged into instead of removed", MAP_PROVENANCE,
     "        (DIGESTED + AgentContract.MAP_DIGEST_FILE).forEach { File(mapDir, it).delete() }",
     "        Unit",
     functional_suite, "the capture after an untrusted map keeps none of its records"),
    ("the provenance verdict is not a task input", SELECTION_WIRING,
     "    test.inputs.property(\"yoriwake.mapProvenance\", provenance)\n",
     "    provenance.hashCode()\n",
     functional_suite, "a cached narrowed result is not reused under another verdict"),
    ("a later action replaces the provenance refusal", SELECTION_WIRING,
     "        if (refusedAtExecution(test)) {\n            return@doFirst\n        }\n"
     "        val git = ChangeDetection.directRunner(rootDir)",
     "        val git = ChangeDetection.directRunner(rootDir)",
     functional_suite, "an untrusted map whose snapshot drifted still reports its provenance"),
    # A 0.1.0 map may hold records merged without being dated, and nothing on disk tells them apart
    #: its version is refused and the map rebuilt.
    ("a map written by 0.1.0 is read", AGENT_CONTRACT,
     "    public static final int MAP_SCHEMA_VERSION = 7;",
     "    public static final int MAP_SCHEMA_VERSION = 6;",
     functional_suite, "a map from 0_1_0 is rebuilt before selection"),
    # Read before compilation, HEAD names the commit the compiled classes came from; read at the test
    # start, a commit during compilation would stamp older classes with a newer commit.
    ("the start reading of HEAD is skipped on a run that can date the map", TEST_TASK_WIRING,
     "        if (\"--tests\" in arguments || \"--fail-fast\" in arguments) {",
     "        if (true) {",
     functional_suite, "a commit during compilation leaves the map as it was"),
    # The divisor, end to end. The unit-suite mutation beside this one proves the audit REFUSES an
    # unknown worker count; this one proves the count that arrives is the one that really forked,
    # which no test asserted until a two-class fixture existed to fork over.
    ("the decode finalizer stops recording the real worker count", DECODE_RUN,
     "Audit.TaskFacts.recordWorkers(mapDir, decoded.workers)",
     "Audit.TaskFacts.recordWorkers(mapDir, 1)", functional_suite,
     "parallel forks are not refused"),
    ("git creeps back into the configuration phase", TEST_TASK_WIRING,
     "        val mapDir = MapLocation.forTask(project.cacheDir(), test.path)",
     # Qualified, because ChangeDetection moved out of this file's imports with the selection
     # wiring; unqualified, the mutation stopped compiling and proved nothing.
     "        io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.head(project.providers, "
     "project.rootDir, buildMemo)\n"
     "        val mapDir = MapLocation.forTask(project.cacheDir(), test.path)", guard_suite,
     "a build that never selects asks git only where a capture starts"),
    # EVERY RULE BEHIND EACH DECISION, recorded for an optimistic mode decided on evidence. A
    # rule that stops being recorded changes nothing that runs, so nothing but these would notice:
    # the sweep would count fewer tests under it and a looser mode would look cheaper than it is.
    ("a test that reaches the change stops recording reaches-change", SELECTOR,
     "            if (intersects(test, changed)) {\n"
     "                add(byTest, test.testId(), Rule.REACHES_CHANGE);",
     "            if (false) {\n"
     "                add(byTest, test.testId(), Rule.REACHES_CHANGE);",
     agent_suite, "a test two rules select records both, whichever one decided it"),
    ("a test that recorded changed bytes stops recording changed-bytes", SELECTOR,
     "                add(byTest, test.testId(), Rule.CHANGED_BYTES);", "",
     agent_suite, "a window is named by what opened it"),
    ("a class-scoped record that reaches the change stops recording class-setup", SELECTOR,
     "                        add(byTest, test.testId(), Rule.CLASS_SETUP);", "",
     agent_suite, "setup coverage, an unknown outcome, a test the map never saw and a pin are each a rule"),
    ("a window a changed class opened stops being recorded", SELECTOR,
     "                    && !AgentContract.FIRST_TOUCH_ANY.equals(name)) {\n"
     "                open(opened, openers, Rule.SHARES_JVM_CHANGED_CLASS, touch);",
     "                    && !AgentContract.FIRST_TOUCH_ANY.equals(name)) {\n",
     agent_suite, "a test two rules select records both, whichever one decided it"),
    ("a window changed bytes opened stops being recorded", SELECTOR,
     "                open(opened, openers, Rule.SHARES_JVM_CHANGED_BYTES, touch);", "",
     agent_suite, "a window is named by what opened it"),
    ("a window an unobserved touch opened stops being recorded", SELECTOR,
     "            if (AgentContract.FIRST_TOUCH_ANY.equals(name)) {\n"
     "                open(opened, openers, Rule.SHARES_JVM_UNOBSERVED, touch);\n            }",
     "            if (AgentContract.FIRST_TOUCH_ANY.equals(name)) {\n            }",
     agent_suite, "a window is named by what opened it"),
    ("a test with no position stops recording that the JVM rule cannot date it", SELECTOR,
     "                add(byTest, test.testId(), Rule.SHARES_JVM_UNPOSITIONED);", "",
     agent_suite, "a window is named by what opened it"),
    ("a test not known to pass stops recording it", SELECTOR,
     "                add(byTest, test.testId(), Rule.NOT_KNOWN_TO_PASS);", "",
     agent_suite, "setup coverage, an unknown outcome, a test the map never saw and a pin are each a rule"),
    ("a test the map never saw stops recording not-in-map", RULES,
     "            found.add(Rule.NOT_IN_MAP);", "",
     agent_suite, "setup coverage, an unknown outcome, a test the map never saw and a pin are each a rule"),
    # A test's id names a nested class by its simple name and gives no class to a vintage test or a
    # Spock feature, so a pattern naming the class misses them, silently once it matched a sibling.
    # A submodule whose `ignore` setting hides its changes from git diff is then in no change set.
    ("the change set lets a submodule's ignore setting hide it again", CHANGE_DETECTION,
     '"diff", "--name-only", "--no-renames", "--ignore-submodules=none",',
     '"diff", "--name-only", "--no-renames",',
     functional_suite, "a data file committed inside a submodule that ignores all changes runs the test that reads it"),
    ("the working-tree listing lets a submodule's ignore setting hide it again", WORKING_TREE,
     '"diff", "--name-only", "--no-renames", "--ignore-submodules=none", "--relative"',
     '"diff", "--name-only", "--no-renames", "--relative"',
     functional_suite, "a submodule edit a capture saw and then reverted runs the test that reads it"),
    # The flag does not reach a submodule's own `.gitmodules`, which git reads when it asks that
    # submodule whether it is dirty.
    ("a submodule nested in one that ignores it hides its edits again", CHANGE_DETECTION,
     "        return spawn(workingDir, overrides + arguments)",
     "        return spawn(workingDir, arguments)",
     functional_suite, "a data file edited inside a submodule nested in one whose gitmodules ignores it runs the test that reads it"),
    ("an always-run pattern stops matching the name a test's source gives", SELECTION_FILTER,
     "            String sourced = sourcedNameOf(descriptor);",
     "            String sourced = null;",
     agent_suite, "a pin on a specification or on a feature by its name keeps the Spock feature"),
    ("an always-run pattern stops matching the class an inherited nested test runs under", SELECTION_FILTER,
     "                pinned |= alwaysRun.matches(ran);\n                pinned |= alwaysRun.matches(ran.replace('$', '.'));\n",
     "",
     agent_suite, "a class's name reaches the nested tests it inherits, in a pin and in a scoped build entry"),
    ("a pinned test stops recording always-run", RULES,
     "            found.add(Rule.ALWAYS_RUN);", "",
     agent_suite, "setup coverage, an unknown outcome, a test the map never saw and a pin are each a rule"),
    # An always-run annotation entry reaches a class through its meta-annotations and supertypes.
    ("an always-run annotation stops following meta-annotations", CLASS_ANNOTATIONS,
     "                types.add(annotation);\n", "",
     agent_suite, "meta-annotations are followed two levels deep"),
    ("an always-run annotation stops reaching a class through its supertypes", CLASS_ANNOTATIONS,
     "            types.addAll(shape.supertypes);\n", "",
     agent_suite, "a superclass's annotation counts without @Inherited, as do an interface's and an enclosing class's"),
    ("the Platform filter stops pinning by annotation", SELECTION_FILTER,
     "        return isPinnedByName(descriptor) | isPinnedByAnnotation(descriptor) | isPinnedByAContainer(descriptor);",
     "        return isPinnedByName(descriptor) | isPinnedByAContainer(descriptor);",
     functional_suite, "an annotation in the build script pins every test class carrying it"),
    ("an annotation above the class that declares a test stops pinning it", SELECTION_FILTER,
     "            for (String className : classes) {\n",
     "            for (String className : classes.stream().limit(1).toArray(String[]::new)) {\n",
     agent_suite, "an annotation on a class pins the nested tests it inherits"),
    # The suite engine gives a @Suite's tags and name to no test in it.
    ("an always-run tag on a Platform Suite stops keeping its tests", SELECTION_FILTER,
     "                    pinned |= tags.contains(AlwaysRun.TAG);\n", "",
     agent_suite, "an always-run tag on a Platform Suite keeps every test under it, and no other"),
    ("an always-run pattern naming a Platform Suite stops keeping its tests", SELECTION_FILTER,
     "            for (String name : containerNamesOf(descriptor)) {\n                pinned |= alwaysRun.matches(name);\n            }\n", "",
     agent_suite, "a pin or a scoped build entry naming a Platform Suite keeps every test under it, one naming a member that member"),
    ("a scoped build entry naming a Platform Suite stops selecting its tests", SELECTION_FILTER,
     "        names.addAll(containerNamesOf(descriptor));\n", "",
     agent_suite, "a pin or a scoped build entry naming a Platform Suite keeps every test under it, one naming a member that member"),
    ("a depends-on tag on a Platform Suite stops selecting its tests", SELECTION_FILTER,
     "        for (TestDescriptor at = descriptor; at != null; at = at.getParent().orElse(null)) {\n            Set<String> tags = tagsOf(at);",
     "        for (TestDescriptor at = descriptor; at == descriptor; at = at.getParent().orElse(null)) {\n            Set<String> tags = tagsOf(at);",
     agent_suite, "a depends-on tag on a Platform Suite selects every test under it when its path changed, and is noted"),
    ("a Platform Suite's tags stop being read from its class", SELECTION_FILTER,
     "        if (PlatformSuites.isSuite(descriptor.getUniqueId())) {",
     "        if (false) {",
     agent_suite, "an always-run tag on a Platform Suite keeps every test under it, and no other"),
    ("a Platform Suite whose class cannot be read stops keeping its tests", SELECTION_FILTER,
     "                    pinned = true;\n", "",
     agent_suite, "a Platform Suite whose class file cannot be read keeps its tests, and is counted"),
    ("a suite's tag on a class it extends or an annotation it carries is not read", CLASS_ANNOTATIONS,
     "                tagValues.addAll(shape.tags);\n",
     "                if (type.equals(className)) { tagValues.addAll(shape.tags); }\n",
     agent_suite, "a class's tags are read by value, one or several, through a supertype and an annotation"),
    ("a suite takes the tags of a class that encloses it or its annotation", CLASS_ANNOTATIONS,
     "            if (shape.outer != null && tagValues == null) {", "            if (shape.outer != null) {",
     agent_suite, "a class's tags are read by value, one or several, through a supertype and an annotation"),
    ("a query takes the text of a vintage container for a pinned class", QUERY_ANSWER,
     "                if (BINARY_NAME.matcher(name).matches()) {", "                if (true) {",
     agent_suite, "a pin that matches only the text a vintage container is given keeps nothing, as in the run"),
    ("a query stops naming the tests a pinned suite keeps", QUERY_ANSWER,
     "        for (String suite : suitesOf(id)) {", "        for (String suite : new ArrayList<String>()) {",
     agent_suite, "a pin naming a suite keeps the tests it holds, those of a suite inside it included"),
    ("a class's name stops reaching the nested tests it inherits", SELECTION_FILTER,
     "        for (String name : new String[] {named, sourced, ran}) {\n",
     "        for (String name : new String[] {named, sourced}) {\n",
     agent_suite, "a class's name reaches the nested tests it inherits, in a pin and in a scoped build entry"),
    ("an inherited nested class JUnit names by its declaring class is not named by the class it runs under", QUERY_ANSWER,
     '            } else if ("fq-nested-class".equals(kind) && found != null) {',
     '            } else if (false) {',
     agent_suite, "an inherited nested class's own name reaches its tests, however JUnit writes its id"),
    ("an inherited nested class's test is not named by the class that runs it", QUERY_ANSWER,
     'id.contains("nested-class:") ? classOf(id) : null;',
     'id.contains("/[nested-class:") ? classOf(id) : null;',
     agent_suite, "an inherited nested class's own name reaches its tests, however JUnit writes its id"),
    ("an inherited nested class's simple name stops reaching its tests in a pin", SELECTION_FILTER,
     '            pinned |= alwaysRun.matches(QueryAnswer.inheritedNameOf(id));\n',
     '',
     agent_suite, "an inherited nested class's own name reaches its tests, however JUnit writes its id"),
    ("an inherited nested class's simple name stops reaching its tests in a scoped build entry", SELECTION_FILTER,
     '            names.add(inherited);\n',
     '',
     agent_suite, "an inherited nested class's own name reaches its tests, however JUnit writes its id"),
    ("plain JUnit 4 stops pinning by annotation", JUNIT4_SELECTION,
     "                        | pins.matchesClass(classes.get(id), ClassAnnotations.JVM::of),",
     "                        ,",
     functional_suite, "an annotation entry pins a plain JUnit 4 class carrying it"),
    # An entry never marked matched is named as protecting nothing while it pins.
    ("an always-run annotation entry that pinned a class still reads as unmatched", ALWAYS_RUN,
     "                    matched.add(entry);\n", "",
     agent_suite, "an annotation entry pins a class carrying it, and tracks its match apart from the patterns"),
    # A build-declared dependsOn entry scoped to tests selects them in the test JVM, on both filters.
    ("a dependsOn entry scoped to tests stops selecting them", SELECTION_FILTER,
     "        if (declared) {",
     "        if (false) {",
     agent_suite, "a build entry scoped to tests selects the tests it names when its glob matches a changed path"),
    ("plain JUnit 4 stops honouring a dependsOn entry scoped to tests", JUNIT4_SELECTION,
     "                declared::get, ids, keepReason);",
     "                id -> false, ids, keepReason);",
     functional_suite, "a dependsOn entry scoped to a plain JUnit 4 class runs it when its glob matches"),
    # The agent's own read of a class file is not a test's: recorded, it would widen later selections.
    ("reading a class's annotations is recorded as a test's read", CLASS_ANNOTATIONS,
     "        Set<String> annotations = TouchRecorder.JVM.unobserved(() -> walk(className, tagValues));",
     "        Set<String> annotations = walk(className, tagValues);",
     agent_suite, "reading a class's annotations records no read or lookup of its class files"),
    # A Kotest spec left out makes Kotest run no test at all, and the task still passes.
    ("a Kotest spec the change cannot reach is excluded again", FILTER_RULE,
     "        if (engineRunsEverything(id)) {\n            return Verdict.ENGINE_RUNS_EVERYTHING;",
     "        if (false) {\n            return Verdict.ENGINE_RUNS_EVERYTHING;",
     agent_suite, "a Kotest spec the change cannot reach is still included"),
    # Leaving out every listed test of a vintage runner prunes it, and the tests it reports only
    # while it runs never run.
    ("a vintage runner that reports tests at run time is pruned again", SELECTOR,
     "            if (runTimeReporters.isEmpty()) {\n                return false;",
     "            if (true) {\n                return false;",
     agent_suite, "a vintage runner's listed test is kept when its run-time test reaches nothing"),
    # A JUnit 3 suite's runner cannot drop a test below its top-level tests, so vintage runs it
    # anyway: left out, it would only be recorded and counted as skipped while it ran.
    ("a test its vintage runner runs whole is recorded skipped again", SELECTION_FILTER,
     "        if (!verdict.included() && vintageRunners.runsWhole(descriptor)) {",
     "        if (false) {",
     agent_suite, "a vintage test a JUnit 3 suite runs whatever the filter answers is kept and recorded so"),
    ("a complement run leaves out a test its vintage runner runs whole", SELECTION_FILTER,
     "        if (vintageRunners.runsWhole(descriptor)) {\n            run.countComplementRan();",
     "        if (false) {\n            run.countComplementRan();",
     agent_suite, "a complement run runs a vintage test its JUnit 3 suite runs whole though the record lists it"),
    # Such a suite goes only as a whole, by removing its runner, and only when none of its tests runs.
    ("a JUnit 3 suite none of whose tests runs is run whole again", SELECTION_FILTER,
     "            if (leavesOutSuite(descriptor)) {", "            if (false) {",
     agent_suite, "a JUnit 3 suite none of whose tests runs is left out whole, each test recorded once"),
    ("a JUnit 3 suite is left out though one of its tests runs", SELECTION_FILTER,
     "            if (verdict.included() || declaredSelects(test) || declaresChangedPath(test) || isPinned(test)",
     "            if (declaredSelects(test) || declaresChangedPath(test) || isPinned(test)",
     agent_suite, "a JUnit 3 suite with a reached, new or failed test runs whole"),
    ("a JUnit 3 suite is left out though one of its tests is pinned or declared", SELECTION_FILTER,
     "            if (verdict.included() || declaredSelects(test) || declaresChangedPath(test) || isPinned(test)",
     "            if (verdict.included()",
     agent_suite, "a pin or a declared dependency on one test or on the class keeps a JUnit 3 suite"),
    ("a JUnit 3 suite is left out though it adapts a JUnit 4 class", SELECTION_FILTER,
     "                    || vintageRunners.mayHideAnAbort(test)) {", "                    ) {",
     agent_suite, "a JUnit 3 suite holding a test an assumption may have aborted runs whole"),
    ("a TestCase with a runner of its own is taken for one JUnit 3 runs", VINTAGE_RUNNERS,
     " && runnerOf(type) == null && !declaresJUnit4Tests(type);", " && !declaresJUnit4Tests(type);",
     agent_suite, "a JUnit 3 suite holding a test an assumption may have aborted runs whole"),
    ("a TestCase with JUnit 4 tests is taken for one JUnit 3 runs", VINTAGE_RUNNERS,
     " && runnerOf(type) == null && !declaresJUnit4Tests(type);", " && runnerOf(type) == null;",
     agent_suite, "a JUnit 3 suite holding a test an assumption may have aborted runs whole"),
    ("a test under a runner that is not Filterable is left out with its suite", VINTAGE_RUNNERS,
     "                if (kind == Kind.NOT_FILTERABLE || kind == Kind.UNKNOWN) {", "                if (kind == Kind.UNKNOWN) {",
     agent_suite, "a JUnit 3 suite holding a test an assumption may have aborted runs whole"),
    ("a suite's test under a runner that is not known is left out with it", VINTAGE_RUNNERS,
     "                if (kind == Kind.NOT_FILTERABLE || kind == Kind.UNKNOWN) {", "                if (kind == Kind.NOT_FILTERABLE) {",
     agent_suite, "a JUnit 3 suite holding a test an assumption may have aborted runs whole"),
    ("a vintage test stays left out though its class now runs", SELECTION_FILTER,
     "                    && !nowRunsWithItsClass(descriptor, earlier)) {", "                    ) {",
     agent_suite, "a vintage class that lists a reached test only when discovered again runs whole then"),
    ("a class adapted by a member of a Suite is taken for a plain member", VINTAGE_RUNNERS,
     "                    || adapted(leaf, listedWith(leaf));", "                    ;",
     agent_suite, "a class a JUnit 3 suite adapts as a member of a Suite is kept, a plain member is not"),
    ("a JUnit 3 suite in a Suite is left out though its class is pinned", SELECTION_FILTER,
     "        if (tests.isEmpty() || namesASuiteIn(runner)) {", "        if (tests.isEmpty()) {",
     agent_suite, "a pin or a declared dependency on a JUnit 3 suite keeps the Suite it is a member of"),
    ("a JUnit 3 suite that could not be removed is recorded left out", SELECTION_FILTER,
     "        return !runner.getParent().isPresent();", "        return true;",
     agent_suite, "a JUnit 3 suite that cannot be removed runs, and is recorded so"),
    ("a JUnit 3 suite discovered again has its tests recorded again", SELECTION_FILTER,
     "            if (judged.putIfAbsent(tests.get(index).getUniqueId().toString(), answer) == null) {",
     "            if (true) {",
     agent_suite, "a JUnit 3 suite none of whose tests runs is left out whole, each test recorded once"),
    ("an observing run takes a JUnit 3 suite off the tree", SELECTION_FILTER,
     "        if (!run.observing() && !removed(runner)) {", "        if (!removed(runner)) {",
     agent_suite, "an observing run keeps a JUnit 3 suite and records what a selecting run would leave out"),
    ("a JUnit 3 suite's tests left out are not listed for the native test image", SELECTION_FILTER,
     "            nativeTestIds.leaveOut(forTheImage);",
     "            // not listed",
     agent_suite, "the tests of a JUnit 3 suite left out are listed for the native test image, one the build excludes only if the suite runs it"),
    ("a JUnit 3 suite's tests are listed for the native test image though the build leaves them out", SELECTION_FILTER,
     "            nativeTestIds.leaveOut(forTheImage);",
     "            nativeTestIds.leaveOut(tests);",
     agent_suite, "the tests of a JUnit 3 suite left out are listed for the native test image, one the build excludes only if the suite runs it"),
    ("a test the build leaves out, which its JUnit 3 suite runs all the same, is missing from the native test image", VINTAGE_RUNNERS,
     "            excluded.removeAll(runner.getDescendants());\n", "",
     agent_suite, "the tests of a JUnit 3 suite left out are listed for the native test image, one the build excludes only if the suite runs it"),
    ("a test the build leaves out, which its JUnit 3 suite drops, is listed for the native test image", VINTAGE_RUNNERS,
     "            left.removeAll(excluded);\n", "",
     agent_suite, "the tests of a JUnit 3 suite left out are listed for the native test image, one the build excludes only if the suite runs it"),
    ("a JUnit 3 suite the build leaves out whole is listed for the native test image", VINTAGE_RUNNERS,
     "            runner.prune();\n", "",
     agent_suite, "the tests of a JUnit 3 suite left out are listed for the native test image, one the build excludes only if the suite runs it"),
    ("a test the build keeps in an unnamed JUnit 3 suite is missing from the native test image", VINTAGE_RUNNERS,
     "            left.removeAll(excluded);\n", "            left.retainAll(runner.getDescendants());\n",
     agent_suite, "a test the build keeps is listed for the native test image though its unnamed JUnit 3 suite is renamed"),
    ("a JUnit 3 suite's tests vintage cannot tell about are missing from the native test image", VINTAGE_RUNNERS,
     "        } catch (Throwable unanswered) {\n            return tests;",
     "        } catch (Throwable unanswered) {\n            return Collections.emptyList();",
     agent_suite, "every test of a JUnit 3 suite left out is listed for the native test image when vintage cannot tell"),
    ("an observing run takes a JUnit 3 suite's excluded tests off the tree", SELECTION_FILTER,
     "        if (nativeTestIds != null && !run.observing()) {", "        if (nativeTestIds != null) {",
     agent_suite, "only a selecting run that makes the native test image takes a JUnit 3 suite's excluded tests off the tree"),
    ("a run that makes no native test image takes a JUnit 3 suite's excluded tests off the tree", SELECTION_FILTER,
     "        if (nativeTestIds != null && !run.observing()) {", "        if (!run.observing()) {",
     agent_suite, "only a selecting run that makes the native test image takes a JUnit 3 suite's excluded tests off the tree"),
    ("a test the build leaves out, which its JUnit 3 suite drops, counts as one yoriwake left out", VINTAGE_RUNNERS,
     "                    && kindOfClass(classNameOf(leaf.getParent().get()), listedWith(leaf).loader) != Kind.JUNIT3_SUITE;",
     "                    ;",
     agent_suite, "a JUnit 3 suite left out counts for the build unless the build excludes every test in it"),
    ("a JUnit 3 suite left out leaves its Platform Suite empty", SELECTION_FILTER,
     "            PlatformSuites.removeEmptied(parent, this::isLeftOut);",
     "            PlatformSuites.removeEmptied(descriptor.getParent().orElse(null), this::isLeftOut);",
     agent_suite, "a JUnit 3 suite left out takes the Platform Suite it leaves empty"),
    ("a Platform Suite stays for a test the build's own filter leaves out, and fails the build", SELECTION_FILTER,
     "                || RequestFilters.exclude(descriptor) && !vintageRunners.runsWhole(descriptor);",
     "                ;",
     agent_suite, "a Platform Suite goes though the build's own filter leaves out its last test"),
    ("a Platform Suite goes though vintage runs a test in it the build's own filter leaves out", SELECTION_FILTER,
     "RequestFilters.exclude(descriptor) && !vintageRunners.runsWhole(descriptor);",
     "RequestFilters.exclude(descriptor);",
     agent_suite, "a Platform Suite stays for a test vintage runs though the build's own filter leaves it out"),
    ("a pin on a vintage suite's class does not reach the tests it holds", QUERY_ANSWER,
     '        if (id.contains("[engine:junit-vintage]/[runner:")) {', "        if (false) {",
     agent_suite, "a pin or a declared dependency on one test or on the class keeps a JUnit 3 suite"),
    ("a class that names SuiteMethod as its runner is taken for one vintage can filter", VINTAGE_RUNNERS,
     '"org.junit.internal.runners.SuiteMethod";', '"org.junit.runners.AllTests";',
     agent_suite, "a vintage test a JUnit 3 suite runs whatever the filter answers is kept and recorded so"),
    # A runner that drops or renames more than it is asked to leaves vintage running none of its tests.
    ("a vintage runner of no known kind is narrowed", VINTAGE_RUNNERS,
     "                    return FILTER_ONE_TEST.contains(runWith.getName())",
     "                    return implementsNamed(runWith, FILTERABLE)",
     agent_suite, "a vintage test under a runner not known to drop one test at a time is kept"),
    ("a subclass of a known vintage runner is narrowed", VINTAGE_RUNNERS,
     "                    return FILTER_ONE_TEST.contains(runWith.getName())",
     "                    return (FILTER_ONE_TEST.contains(runWith.getName())"
     " || FILTER_ONE_TEST.contains(runWith.getSuperclass().getName()))",
     agent_suite, "a vintage test under a runner not known to drop one test at a time is kept"),
    ("a Parameterized class with a factory of its own is narrowed", VINTAGE_RUNNERS,
     "                            && !buildsOwnParameters(type) && ", "                            && ",
     agent_suite, "a vintage test under a runner not known to drop one test at a time is kept"),
    ("a runner known to drop one test at a time runs whole", VINTAGE_RUNNERS,
     '            "org.springframework.test.context.junit4.SpringJUnit4ClassRunner",\n', "",
     agent_suite, "a vintage test under a runner known to drop one test at a time is left out"),
    ("a member no one knows how to filter does not keep its suite", VINTAGE_RUNNERS,
     "            return in == null || !in.unknown ?", "            return true ?",
     agent_suite, "a member no one knows how to filter keeps the other members of its suite"),
    ("a member whose runner names it its own way is taken for a known one", VINTAGE_RUNNERS,
     "        if (kindOfClass(classNameOf(at), into.loader) == Kind.UNKNOWN) {",
     "        if (!at.getChildren().isEmpty() && kindOfClass(classNameOf(at), into.loader) == Kind.UNKNOWN) {",
     agent_suite, "a member whose runner names it its own way is known by its tests' class"),
    ("a PowerMock class run through an unknown runner is narrowed", VINTAGE_RUNNERS,
     "            if (annotation.annotationType().getName().equals(POWERMOCK_DELEGATE)", "            if (false",
     agent_suite, "a vintage test under a runner not known to drop one test at a time is kept"),
    ("a PowerMock class run in several parts is narrowed", VINTAGE_RUNNERS,
     "                    if (annotation.annotationType().getName().startsWith(POWERMOCK_ANNOTATIONS)) {",
     "                    if (false) {",
     agent_suite, "a vintage test under a runner not known to drop one test at a time is kept"),
    ("a class under an unknown vintage runner is left out though one of its tests is declared", SELECTION_FILTER,
     "declaresChangedPath(test) || declaredSelects(test)", "declaresChangedPath(test)",
     agent_suite, "a new, pinned, declared or failed test keeps its class under a runner not known to drop one test at a time"),
    ("a suite is not judged by the classes it holds", VINTAGE_RUNNERS,
     "                            && !holdsUnknown(runWith, type, seen) ? ", "                            ? ",
     agent_suite, "a suite is judged by the classes it holds, whatever names its tests carry"),
    ("an inner class's runner is read from the class alone", VINTAGE_RUNNERS,
     "at.isMemberClass() && !Modifier.isStatic(at.getModifiers()) ? at.getEnclosingClass() : null", "null",
     agent_suite, "a suite is judged by the classes it holds, whatever names its tests carry"),
    ("a class under an unknown vintage runner runs though none of its tests is to run", SELECTION_FILTER,
     "        return !judgedRunnerRuns;", "        return false;",
     agent_suite, "a class under a runner not known to drop one test at a time is left out when none of its tests runs"),
    ("a class under an unknown vintage runner is left out though one of its tests runs", SELECTION_FILTER,
     "        return !judgedRunnerRuns;", "        return true;",
     agent_suite, "a vintage test under a runner not known to drop one test at a time is kept"),
    ("a class under an unknown vintage runner is judged by another class's tests", SELECTION_FILTER,
     "        if (listed != judgedRunner) {", "        if (judgedRunner == null) {",
     agent_suite, "each class under a runner not known to drop one test at a time is judged by its own tests"),
    # Vintage excludes by description, so a test listed twice goes twice.
    ("a vintage test is left out though an equal one runs", SELECTION_FILTER,
     "        if (!verdict.included() && anyRuns(vintageRunners.twins(descriptor), current)) {", "        if (false) {",
     agent_suite, "a vintage test a suite lists twice runs in both places when it runs in one"),
    ("vintage tests one runner lists twice are not read as equal", VINTAGE_RUNNERS,
     '.getValue().replaceFirst("\\\\[\\\\d+]$", "");', ".getValue();",
     agent_suite, "a vintage test equal to one that is pinned by its suite, or listed twice by its runner, is kept"),
    ("a vintage test is left out though an equal one is pinned", SELECTION_FILTER,
     "            if (isPinned(test) || declaresChangedPath(test)", "            if (declaresChangedPath(test)",
     agent_suite, "a vintage test equal to one that is pinned by its suite, or listed twice by its runner, is kept"),
    ("a complement run leaves out a vintage test though an equal one did not run", SELECTION_FILTER,
     "            if (aTwinHasNotRun(descriptor, read.ran)) {", "            if (false) {",
     agent_suite, "a complement run runs a vintage test again when an equal one did not run"),
    ("a JUnit 4 class adapted in a member of a Suite is recorded skipped though it runs", VINTAGE_RUNNERS,
     "                } else if (aboveClass) {", "                } else if (false) {",
     agent_suite, "a vintage test a JUnit 3 suite runs whatever the filter answers is kept and recorded so"),
    # A Platform @Suite puts its own engine and class before the vintage engine in a test's id.
    ("the vintage engine is looked for only at the start of a test's id", VINTAGE_RUNNERS,
     '            if ("engine".equals(segment.getType())) {',
     '            if (depth == 1 && "engine".equals(segment.getType())) {',
     agent_suite, "vintage inside a Platform Suite is judged as vintage on its own"),
    ("a Platform suite above the vintage engine is read as one of its runners", VINTAGE_RUNNERS,
     "                if (at.getUniqueId().getSegments().size() <= engineDepth) {",
     "                if (!at.getParent().isPresent()) {",
     agent_suite, "vintage inside a Platform Suite is judged as vintage on its own"),
    ("a class template whose tests a Platform Suite hides is left out", SELECTION_FILTER,
     "        if (!verdict.included() && hidesTests(descriptor)) {",
     "        if (false) {",
     agent_suite, "a class template whose tests a Platform Suite hides is kept"),
    ("a nested class template whose tests a Platform Suite hides is left out", SELECTION_FILTER,
     '                && ("class-template".equals(type) || "nested-class-template".equals(type));',
     '                && "class-template".equals(type);',
     agent_suite, "a class template whose tests a Platform Suite hides is kept"),
    # A @Suite without a test fails the build, and the launcher never drops one.
    ("a Platform Suite whose tests are all left out stays and fails the build", SELECTION_FILTER,
     "        if (answer.excluded() && descriptor.getChildren().isEmpty()) {",
     "        if (false) {",
     agent_suite, "a Platform Suite goes with the last of its tests left out"),
    ("a Platform Suite goes though a test in it is left", PLATFORM_SUITES,
     "                    if (holdsTest(child, leftOut)) {",
     "                    if (false) {",
     agent_suite, "a Platform Suite with a test left keeps it, wherever it is"),
    ("a Platform Suite stays for a test left out that its vintage runner did not drop", PLATFORM_SUITES,
     "            return TestDescriptor.containsTests(at) && !leftOut.test(at);",
     "            return TestDescriptor.containsTests(at);",
     agent_suite, "a Platform Suite goes though its vintage runner did not drop a test left out"),
    ("a Platform Suite goes though the test holding the last step left out still runs", PLATFORM_SUITES,
     "        if (at.isTest() || at.mayRegisterTests()) {",
     "        if (false) {",
     agent_suite, "a test with children of its own keeps its Platform Suite"),
    ("a Platform Suite goes though a container in it may still register tests", PLATFORM_SUITES,
     "        if (at.isTest() || at.mayRegisterTests()) {",
     "        if (at.isTest()) {",
     agent_suite, "a container that may register tests keeps its Platform Suite though its listed ones are left out"),
    ("an inherited nested class template whose tests a Platform Suite hides is left out", SELECTION_FILTER,
     '.getType().replaceFirst("^fq-", "");',
     '.getType();',
     agent_suite, "a class template whose tests a Platform Suite hides is kept"),
    ("a query's pin misses a vintage test inside a Platform Suite", QUERY_ANSWER,
     '        if (!id.contains("[engine:junit-vintage]")) {',
     '        if (!id.startsWith("[engine:junit-vintage]")) {',
     agent_suite, "a pin names a vintage test inside a Platform Suite by its class and method"),
    # Vintage files a run-time test under the suite its runner lists for the test's class, which
    # need not hold the listed test that reports it.
    ("a vintage runner's run-time test filed under a suite of its class keeps only that suite", SELECTOR,
     "                    reporters.add(runnerEnd >= 0 && runnerEnd < dynamic",
     "                    reporters.add(false",
     agent_suite, "a runner that reported a test at run time under a suite of its class runs whole"),
    ("a Kotest spec stops recording that its engine runs it", RULES,
     "            found.add(Rule.ENGINE_RUNS_EVERYTHING);", "",
     agent_suite, "a Kotest spec records that its engine runs it whatever changed"),
    ("a test rounded up to its class stops recording the rounding", RULES,
     "            found.add(Rule.CLASS_GRANULARITY);", "",
     agent_suite, "a test rounded up to its class records the rounding"),
    ("a test another depends on stops recording it", RULES,
     "            found.add(Rule.DEPENDED_ON);", "",
     agent_suite, "a test another one that runs depends on records that it does"),
    ("a template stops carrying the rules of its invocations", RULES,
     "            found.addAll(children);", "",
     agent_suite, "a template carries the rules of the invocations beneath it"),
    ("a full-run kind after the first stops being named", SELECTOR,
     "                forcing.add(Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED);", "",
     agent_suite, "a full run names every kind that held, and the coverage beneath it"),
    ("a refused run stops recording the selection beneath it", SELECTOR,
     "            if (!changeKnown) {\n                return Rules.notComputed(AgentContract.RULES_NO_CHANGE_SET, forcing);",
     "            if (true) {\n                return Rules.notComputed(AgentContract.RULES_NO_CHANGE_SET, forcing);",
     agent_suite, "a refused run records the refusal and the selection coverage alone makes beneath it"),
    ("a refusal before any change set is recorded as if its inputs were whole", FILTER_RULE,
     "            boolean changeKnown = property.apply(AgentContract.CHANGED_CLASSES_PROPERTY) != null;",
     "            boolean changeKnown = true;",
     agent_suite, "a refusal that came before any change set says the selection beneath it is unknown"),
    ("the decision record stops writing its rule lines", DECISION_RECORD,
     "        if (rules != null && rules.computed()) {", "        if (false) {",
     agent_suite, "every rule behind each row follows the rows, and leaves the rows as they were"),
    ("the test JVM stops handing its rules to the decision record", SELECTION_RUN,
     "                decisions.writeTo(mapDir(), current == null ? null : current.rules());",
     "                decisions.writeTo(mapDir(), null);",
     functional_suite, "a test two rules select records both, and the row keeps the one that decided it"),
    ("run.py stops reading the rule lines", PY_SRC,
     "                    rules[unescape_decision(test)] = tuple(tokens.split(\",\"))\n", "",
     python_suite, "the per-rule counts are wrong"),
    ("run.py reads a torn rule block as the rules", PY_SRC,
     "    elif rule_lines != found:", "    elif False:",
     python_suite, "a torn rule block was read as the rules"),
    ("the coverage-only selection counts a shared JVM as coverage", PY_SRC,
     "    return any(not token.startswith(SHARES_JVM_RULE_PREFIX)\n               and token not in (",
     "    return any(token not in (",
     python_suite, "the selection beneath the refusal is not coverage alone's"),
    ("a part without rules is merged into the task's rules", PY_SRC,
     '    if all(record.get("rules") is not None for record in records if record["decided"]):',
     "    if True:",
     python_suite, "a part without rules was merged into a task-wide count"),
    # A class loader built from the test classpath (spring-core-test's forked loader) defines the
    # agent a second time and runs a nested launcher with it. Only the attached copy, serving the
    # outer launcher, may select, capture or write; a nested launcher runs every test.
    ("a copy of the agent in another class loader passes for the attached one", ATTACHED_LOADER,
     "            return Class.forName(type.getName(), false, ClassLoader.getSystemClassLoader()) == type;",
     "            return Class.forName(type.getName(), false, ClassLoader.getSystemClassLoader()) != null;",
     agent_suite, "a copy another loader defined is not the attached copy, asked from either copy"),
    ("a copy of the filter deselects a nested launcher's tests", SELECTION_FILTER,
     "            if (!ATTACHED) {\n"
     "                return FilterResult.included(\"a copy of the agent in another class loader does not select\");\n"
     "            }\n", "",
     agent_suite, "a copy of the filter includes a test the attached filter deselects"),
    ("a filter a running test created deselects its nested launcher's tests", SELECTION_FILTER,
     "        this(PlatformEvents.planExecuting() || PlatformEvents.nestedInDiscovery(), PlatformEvents::place);",
     "        this(PlatformEvents.nestedInDiscovery(), PlatformEvents::place);",
     agent_suite, "a filter created while a test plan executes serves a nested launcher and includes everything"),
    # Anchored on the count's increment, which also says whether the plan is outermost.
    ("the Platform listener stops saying a test plan is executing", PLATFORM_EVENTS,
     "        outermost = EXECUTING.incrementAndGet() == 1;\n", "        outermost = EXECUTING.get() == 0;\n",
     agent_suite, "a filter created while a test plan executes serves a nested launcher and includes everything"),
    ("a nested launcher's filter is counted as one of the task's writers", SELECTION_FILTER,
     "        this.run = nested ? null : new SelectionRun();",
     "        this.run = new SelectionRun();",
     functional_suite, "the decision record is the outer launcher's alone, whole and single-writer"),
    ("a copy of the decision record writes under the attached copy's names", DECISION_RECORD,
     "        if (dir == null || !ATTACHED) {", "        if (dir == null) {",
     agent_suite, "a copy of the decision record writes nothing"),
    ("a copy of the agent takes the capture claim", CAPTURE_CLAIM,
     "        if (!ATTACHED || !AttachedLoader.attached(owner)) {\n"
     "            return null;\n"
     "        }\n", "",
     agent_suite, "a copy never takes the capture claim, even when nothing holds it"),
    ("a copy of the Platform listener probes", PLATFORM_EVENTS,
     "        if (!ATTACHED) {\n"
     "            return;\n"
     "        }\n"
     "        outermost = EXECUTING.incrementAndGet() == 1;",
     "        outermost = EXECUTING.incrementAndGet() == 1;",
     agent_suite, "a copy of the Platform listener does not probe"),
    # A selecting run keeps the host's fork settings, so a fallback that captured would replace a map
    # recorded in isolation with shared-JVM records. Only a recording run updates such a map, and a
    # map with any isolated JVM counts: a full run supersedes every record it re-runs.
    ("a fallback captures over a map recorded in isolation", CAPTURE_DECISION,
     "    val keepsIsolation = mode != MODE_SHARED",
     "    val keepsIsolation = false",
     unit_suite, "a full run over a map recorded in isolation, wholly or in part, does not instrument"),
    ("a fallback captures over a map only partly recorded in isolation", CAPTURE_DECISION,
     "    val keepsIsolation = mode != MODE_SHARED",
     '    val keepsIsolation = mode == "isolated"',
     unit_suite, "a full run over a map recorded in isolation, wholly or in part, does not instrument"),
    ("a run refused over the map's age captures over a map recorded in isolation", SELECTING_STEP,
     '        ).takeUnless { it.capture }\n',
     '        ).takeUnless { true }\n',
     functional_suite, "a selecting run that refuses over the map's age leaves an isolated map alone"),
    # Cost, not safety: a map selection cannot read holds nothing isolation could keep.
    ("an unusable map labelled isolated is never rebuilt", CAPTURE_DECISION,
     "    val mode = if (fullRun && !current && mapUsable) CoverageDecoder.captureMode(mapDir) else MODE_SHARED",
     "    val mode = if (fullRun && !current) CoverageDecoder.captureMode(mapDir) else MODE_SHARED",
     unit_suite, "a full run over a shared map, or an unusable one labelled isolated, still instruments"),
    # `yoriwakeExplain` reads compiled classes; without the test task's compilation it digests the
    # bytes from before an edit and misses a changed constant the real run then forces on.
    ("yoriwakeExplain reads class files no compile task of this build produced", EXPLAIN_TASK,
     "                task.dependsOn(facts.classpath, facts.testOutputs)\n", "",
     functional_suite, "yoriwakeExplain before a compile answers what the selecting run then does"),
    # Cost, not safety: the JDK's own libraries include the platform loader's modules.
    ("a native library a JDK module on the platform loader loads counts as the host's", JDK_CODE,
     "        if (loader != null && loader != PLATFORM) {",
     "        if (loader != null) {",
     agent_suite, "a native library a JDK module on the platform loader loads is not recorded"),
    # A JVMTI agent reaches any class with no Java call the lookup hooks see.
    ("a native agent given with -agentlib is not noticed", TOUCH_RECORDER,
     '                if (argument.startsWith("-agentlib:") || argument.startsWith("-agentpath:")) {',
     '                if (argument.startsWith("-agentpath:")) {',
     functional_suite, "a native agent given with -agentlib dates every test class from the start"),
    ("a native agent given with -agentpath is not noticed", TOUCH_RECORDER,
     '                if (argument.startsWith("-agentlib:") || argument.startsWith("-agentpath:")) {',
     '                if (argument.startsWith("-agentlib:")) {',
     functional_suite, "a native agent given with -agentpath dates every test class from the start"),
    ("a native agent's options are written to the raw records", TOUCH_RECORDER,
     '                    return "a native agent is attached: " + argument.split("=", 2)[0];',
     '                    return "a native agent is attached: " + argument;',
     functional_suite, "a native agent's options are written to no file of the map directory"),
    ("the whole loaded set is no longer hooked", READ_HOOKS,
     '        {"sun/instrument/InstrumentationImpl", "getAllLoadedClasses", "()[Ljava/lang/Class;", "0"},\n', "",
     functional_suite, "a test that asks for every loaded class dates every test class from that point"),
    ("where every child process starts is no longer hooked", READ_HOOKS,
     '        {"java/lang/ProcessImpl", "start", "([Ljava/lang/String;Ljava/util/Map;Ljava/lang/String;"\n'
     '            + "[Ljava/lang/ProcessBuilder$Redirect;Z)Ljava/lang/Process;", "0"},\n', "",
     functional_suite, "a child JVM started with Runtime exec that reads a class file selects every later test in its JVM"),
    # A test a dating capture did not report (its class's setup threw, it was deleted, a filter left
    # it out) kept its older SUCCESSFUL record under the newer stamp, and the next unrelated change
    # skipped it. Dropped, it is not in the map, and a test not in the map runs.
    ("a capture that dates the map keeps test records it did not re-observe", COVERAGE_DECODER,
     ".filterNot(superseded).filter { !datesTheMap || keptByDatingRun(it) }",
     ".filterNot(superseded)",
     decoder_suite, "a capture that dates the map drops every test record it did not re-observe"),
    ("a capture that dates the map keeps the positions of tests it dropped", COVERAGE_DECODER,
     "        val retainedPositions = if (datesTheMap) {",
     "        val retainedPositions = if (false) {",
     decoder_suite, "a capture that dates the map drops every test record it did not re-observe"),
    # Startup coverage forces a full run when touched, so dropping what a selecting run did not
    # replace only ever narrows.
    ("a selecting capture that dates the map drops startup coverage it did not replace", COVERAGE_DECODER,
     "            (selecting && id == UNATTRIBUTED_RECORD_ID) || id in unread",
     "            id in unread",
     decoder_suite, "a selecting capture that dates the map still keeps the startup coverage"),
    # A container that fails reports none of the tests it did not reach, and one that fails after
    # them leaves them passed; either way the class still fails.
    ("a failed container leaves its tests without a failed record", PLATFORM_EVENTS,
     "        if (result == null || result.getStatus() != TestExecutionResult.Status.SUCCESSFUL) {\n"
     "            notPassedBeneath(capture, identifier,\n"
     "                    result != null && result.getStatus() == TestExecutionResult.Status.ABORTED);\n"
     "        }\n",
     "",
     agent_suite, "a class container that fails records every test beneath it as failed"),
    # A container's own assumption skips its tests: on a green build they are no failure.
    ("a class-level assumption counts its tests as failed", PLATFORM_EVENTS,
     "                    result != null && result.getStatus() == TestExecutionResult.Status.ABORTED);",
     "                    false);",
     agent_suite, "a class container an assumption aborts records every test beneath it as aborted, not failed"),
    # A test template whose argument source throws, or a test factory that throws, fails with no
    # invocation beneath it; its older SUCCESSFUL invocations then read as known to pass.
    ("a failed container with nothing beneath it records nothing failed", PLATFORM_EVENTS,
     "                if (identifier.isTest() || current.getChildren(identifier).isEmpty()) {",
     "                if (identifier.isTest()) {",
     agent_suite, "a class of test templates whose setup fails records each template as failed"),
    ("a failed test template stops recording itself", PLATFORM_EVENTS,
     "            beneath.add(container);\n", "",
     agent_suite, "a test template that fails before any invocation records itself as failed"),
    # A run that leaves tests out by tag, engine, category or group loaded only part of the suite;
    # a loaded-class union from it must be keyed to that filter, or it would read as the whole
    # task's and skip more under any other.
    ("a recording run filtered by the framework speaks for the whole task", TEST_TASK_WIRING,
     "        framework != null -> FilterVerdict(false, framework, byFramework = true)\n"
     "        else -> FilterVerdict(true, unfilteredDetail)",
     "        else -> FilterVerdict(true, unfilteredDetail)",
     functional_suite, "every framework filter dates the map and keys its union to the filter"),
    # Undated, a build whose test task always filters by tag refuses selection forever; dating is
    # safe because the capture drops the records of what the filter left out.
    ("a recording run filtered by the framework no longer dates the map", TEST_TASK_WIRING,
     "        !(unfiltered || byFramework || byBuildScript) -> ",
     "        !(unfiltered || byBuildScript) -> ",
     functional_suite, "a capture that leaves tests out by tag dates the map without them"),
    # The same for a filter the build script sets on a JUnit Platform task: undated, every
    # selecting run on that task refuses and runs the whole suite.
    ("a build-script filter no longer dates the map", TEST_TASK_WIRING,
     "        !(unfiltered || byFramework || byBuildScript) -> ",
     "        !(unfiltered || byFramework) -> ",
     functional_suite, "a capture under a build-script filter dates the map without what it left out"),
    # A pattern an IDE's test launcher or a `whenReady` hook adds narrows one run; counted as the
    # build script's, that run would date the map with only what it ran.
    ("a pattern added for the run counts as the build script's", TEST_TASK_WIRING,
     "        !added.isEmpty() -> FilterVerdict(false, \"${added.describe()} added after the build script ran\")\n",
     "",
     functional_suite, "a pattern added after the build script ran leaves the map undated"),
    # The decode's inputs are fixed when the configuration cache stores its entry, before an IDE's
    # test launcher adds its patterns: without the marker the test task writes as it
    # executes, a recording request for one class dated the map and dropped every other record.
    ("a run whose filter gained patterns as it ran dates the map", TEST_TASK_WIRING,
     "                marker.parentFile.mkdirs()\n"
     "                marker.writeText(reason)\n",
     "                marker.parentFile.mkdirs()\n",
     functional_suite, "a recording request for one class leaves the map's age and other records alone"),
    # A reason an earlier run left behind, when its decode never ran, must not keep an unfiltered
    # capture from dating the map: undated for good, every selecting run refuses.
    ("an earlier run's undated reason outlives it", TEST_TASK_WIRING,
     "            marker.delete()\n"
     "            if (declinedUnderDevelocity(test)) return@doFirst\n"
     "            val reason = readFilterVerdict(test, fromBuildScript).undatedBy(test.failFast) ?: return@doFirst\n",
     "            if (declinedUnderDevelocity(test)) return@doFirst\n"
     "            val reason = readFilterVerdict(test, fromBuildScript).undatedBy(test.failFast) ?: return@doFirst\n",
     functional_suite, "an unfiltered capture dates the map over a reason an earlier filtered run left behind"),
    # `--tests` beside a build-script filter must stay a per-run filter, which leaves the map
    # undated, however the build script filters the task.
    ("command-line patterns lose to a build-script filter", TEST_TASK_WIRING,
     "        commandLine.isNotEmpty() -> FilterVerdict(false, \"--tests $commandLine\")\n"
     "        !added.isEmpty() -> FilterVerdict(false, \"${added.describe()} added after the build script ran\")\n"
     "        !live.isEmpty() -> FilterVerdict(\n"
     "            false,\n"
     "            listOfNotNull(\"${live.describe()} from the build script\", framework).joinToString(\" \"),\n"
     "            byBuildScript = onPlatform,\n"
     "        )\n",
     "        !added.isEmpty() -> FilterVerdict(false, \"${added.describe()} added after the build script ran\")\n"
     "        !live.isEmpty() -> FilterVerdict(\n"
     "            false,\n"
     "            listOfNotNull(\"${live.describe()} from the build script\", framework).joinToString(\" \"),\n"
     "            byBuildScript = onPlatform,\n"
     "        )\n"
     "        commandLine.isNotEmpty() -> FilterVerdict(false, \"--tests $commandLine\")\n",
     functional_suite, "--tests over a build-script filter leaves the map's stamp as it was"),
    # An unreadable blob used to yield no record, so a test that may just have failed kept its
    # older SUCCESSFUL one.
    ("an attributable test with an unreadable blob keeps its older record", COVERAGE_DECODER,
     "?: if (attributable) emptySet() else {",
     "?: if (false) emptySet() else {",
     decoder_suite, "an attributable test with an unreadable blob is recorded UNKNOWN"),
    # A window no test owns with an unreadable blob has nothing to replace its older coverage with,
    # and that coverage only ever forces or selects.
    ("a dating capture drops the older coverage of an unreadable window no test owns", COVERAGE_DECODER,
     "            (selecting && id == UNATTRIBUTED_RECORD_ID) || id in unread",
     "            selecting && id == UNATTRIBUTED_RECORD_ID",
     decoder_suite, "an unreadable window no test owns keeps its older coverage"),
    ("a readable sibling supersedes the older coverage of an unreadable window", COVERAGE_DECODER,
     " && !(selecting && id == UNATTRIBUTED_RECORD_ID) && id !in unread",
     " && !(selecting && id == UNATTRIBUTED_RECORD_ID)",
     decoder_suite, "an unreadable window no test owns keeps its older coverage"),
    # The wiring found the task broken (no agent on its classpath, a map directory overwritten)
    # and used to fail the build; degraded, it must still run everything.
    ("a test task whose wiring is broken still selects", TEST_TASK_WIRING,
     '            test.systemProperty(SELECT_PROPERTY, "false")\n'
     '            test.systemProperty(RECORDS_DIR_PROPERTY, "")\n'
     "            test.logger.warn(",
     "            test.logger.warn(",
     functional_suite, "a test task whose agent was taken off its classpath runs everything"),
    ("a map directory overwritten after configuration is not noticed", TEST_TASK_WIRING,
     "                mapDir.absolutePath != liveMapDir ->",
     "                false ->",
     functional_suite, "a test task whose map directory was overwritten runs everything"),
    # A LABEL IS NOT A MUTATION. Keyed by label, the paired file's last row of a shared name wins,
    # and the isolated arm judges one declaration against another's failures: mockk's isolated arm
    # reported 2 misses on a row that excluded nothing.
    ("paired ground truth keyed by label", PY_SRC,
     "    table = {row_key(row): row for row in usable}",
     '    table = {row["target"]: row for row in usable}',
     python_suite, "index 0 was judged against another row's ground truth"),
    # PER-METHOD KEYS. A key two methods share let a selected method clear an excluded
    # one's failure (iceberg's `TestMetadataTableScans`: 66 methods on 4 XML keys). The reader keeps
    # each method's own key, and every comparison asks one rule whether a key may stand for another.
    ("per-method keys are dropped for XML keys", PY_SRC,
     "    return Outcomes(ran, failed, methods, cause)",
     "    return Outcomes(ran, failed, methods and Methods(ran, failed), cause)",
     python_suite, "per-method keys are"),
    ("the shared-key rule stops firing in unmatched", PY_SRC,
     "        if test in exact:\n            if shared(test):\n                shared_key.append(test)\n"
     "            continue",
     "        if test in exact:\n            continue",
     python_suite, "cleared by a selected sibling's key"),
    ("the baseline subtracts a shared key", PY_SRC,
     "        return test not in self.unsettled and not self.shared(key, XML)",
     "        return test not in self.unsettled",
     python_suite, "subtracted as already failing because a sibling flaked"),
    # A report names an inherited nested test by the class that declares it, whichever class ran it.
    ("a new failure of an inherited nested test is subtracted as an old one", PY_SRC,
     "            self.unsettled.add(test)\n        return test not in",
     "            pass\n        return test not in",
     python_suite, "a failure that may be new was read as"),
    ("a nested class the reports never name is not looked for under its declaring class", PY_SRC,
     '                names |= nested.get(cls.rpartition("$")[2], set())',
     "                pass",
     python_suite, "the new failure was read as"),
    ("a paired row that names no runner clears an inherited nested test's miss", PY_SRC,
     '        nameless = not sweep_data.names_runners(row) and any("$" in cls for cls, _ in tests)',
     "        nameless = False",
     python_suite, "was caught by another class's run"),
    # A class the record excluded whole is read from another build by the baseline, the re-runs and
    # the control arm, where any of its tests may have produced the key.
    ("the shared-key rule exempts a class excluded whole", PY_SRC,
     "    return bool(index.excluded[cls])",
     "    return bool(index.included[cls] and index.excluded[cls])",
     python_suite, "excluded whole was subtracted because a sibling flaked"),
    ("a re-run clears a shared-key miss", PY_ISOLATION,
     "            if keys.shared_alone((cls, name)):\n                continue\n            alone = [",
     "            alone = [",
     python_suite, "reclassified by its siblings' re-runs"),
    ("the control arm sets aside a shared-key miss", PY_ISOLATION,
     "            if keys.shared_alone((cls, name)):\n                continue\n"
     "            for attempt in range(ISOLATED_REPEATS):",
     "            for attempt in range(ISOLATED_REPEATS):",
     python_suite, "set aside by a sibling failing unmutated"),
    # The isolated arm's selected run may keep one of two methods sharing a display name, so only
    # the paired row knows the key collapsed.
    ("paired ground truth drops its collapsed keys", PY_SRC,
     "            methods = Methods(None, tests, collapsed)",
     "            methods = Methods(None, tests)",
     python_suite, "a paired collapsed key was cleared by the selected sibling"),
    ("skipped-nothing ignores the record", PY_SRC,
     '    if decisions is None or not all(verdict.partition("/")[0] == "included"\n'
     '                                    for verdict in decisions["verdicts"]):',
     "    if False:",
     python_suite, "dropped as a discovery difference"),
    # Exact names only. A prefix match sets aside a real test whose name starts like a container's,
    # and `container_failed` is subtracted from the headline.
    # each setup-forced rule and the reset, dropped, lets a project whose setup forces
    # every row draw its rows, or removes nothing a test run wrote.
    ("the setup-forced streak never fires", PY_SRC,
     "                         or names_change(reason, row[\"target\"], declared) for row in last):\n"
     "        return None\n    return reason",
     "                         or names_change(reason, row[\"target\"], declared) for row in last):\n"
     "        return None\n    return None",
     python_suite, "three identical on a path none changed"),
    ("the setup-forced streak ignores what the rows changed", PY_SRC,
     "                         or names_change(reason, row[\"target\"], declared) for row in last):",
     "                         for row in last):",
     python_suite, "identical, naming a class one row changed"),
    ("the setup-forced streak counts a fixed-text kind", PY_SRC,
     'SETUP_FORCED_KINDS = ("unmappable-paths", "map-unusable")',
     'SETUP_FORCED_KINDS = ("unmappable-paths", "map-unusable", "startup-coverage")',
     python_suite, "three of a fixed-text kind"),
    ("the preflight never reads a setup force", PY_SRC,
     "            or not reason or names_change(reason, label, declared)):\n        return None\n"
     "    return reason",
     "            or not reason or names_change(reason, label, declared)):\n        return None\n"
     "    return None",
     python_suite, "read as setup-forced None"),
    ("another file that shares a class's name reads as the row's change", PY_SRC,
     "                    and OTHER_FILE.match(reason, found.end())):",
     "                    and False):",
     python_suite, "meta/Foo.xml'} read as setup-forced None"),
    ("the untracked reset removes nothing", PY_SRC,
     "    removed = sorted(untracked_files(checkout, project) - set(snapshot))",
     "    removed = []",
     python_suite, "survived the reset"),
    ("the untracked reset takes build output", PY_SRC,
     "    names = {\"build\", build_dir(project)}",
     "    names = {\"build\"}",
     python_suite, "which is the map, build output or a file present at checkout"),
    ("the sweep names no setup-forced project", SWEEP_SRC,
     "            if s.get(\"project_outcome\") == run.SETUP_FORCED]",
     "            if False]",
     sweep_suite, "the setup-forced projects named are"),
    ("the charts draw a setup-forced project", README_CHARTS,
     '        if data.get("project_outcome") == "setup-forced":',
     "        if False:",
     sweep_suite, "a setup-forced project's rows were drawn"),
    ("the corpus verdict ignores a setup-forced project", CORPUS_SRC,
     '    if data.get("project_outcome") == SETUP_FORCED:',
     "    if False:",
     corpus_suite, "a setup-forced project read as"),
    # the timing cap, dropped, times every row or leaves a forced timed row unpaired.
    ("the timing cap times every row", PY_SRC,
     "    return not recall_only and (timing_cap is None or position <= timing_cap)",
     "    return not recall_only",
     python_suite, "a timing project capped at 8 timed"),
    ("a timed forced row skips its full arm", PY_SRC,
     "    return (not timed and decisions is not None\n",
     "    return (decisions is not None\n",
     python_suite, "skipped its full arm"),
    ("the sweep passes no timing cap", SWEEP_SRC,
     '    command += (["--timing-cap", str(TIMING_CAP)] if name in TIMING_SUBSET else ["--recall-only"])',
     '    command += ([] if name in TIMING_SUBSET else ["--recall-only"])',
     sweep_suite, "timing cap None"),
    ("the time chart draws untimed rows", README_CHARTS,
     '        timed = [r for r in p["rows"] if r.get("timed") is not False\n',
     '        timed = [r for r in p["rows"] if True\n',
     sweep_suite, "drew an untimed row"),
    ("the time chart pools timing caps silently", README_CHARTS,
     "    if not pool:\n        raise SystemExit(",
     "    if False:\n        raise SystemExit(",
     sweep_suite, "pooled without saying so"),
    # a control that accepts a silent project, or a reader that draws a control row.
    ("the controls accept a project that reported no miss", CONTROLS_SRC,
     "        if not missed:\n            failures.append(",
     "        if False:\n            failures.append(",
     controls_suite, "a control project at zero misses was not named"),
    ("the corpus verdict reads control rows", CORPUS_SRC,
     '    if data.get("control") or any(row.get("control") for row in rows):',
     "    if False:",
     corpus_suite, "a file holding control rows read as"),
    ("the charts draw a control row", README_CHARTS,
     '        if data.get("control") or any(row.get("control") for row in data.get("mutations") or []):',
     "        if False:",
     sweep_suite, "the charts drew a planted-miss control row"),
    # each complement rule, dropped, lets a row take less than full-arm truth where a
    # full arm must stand behind it.
    ("the complement skips its first-rows check", PY_SRC,
     '        ("first-rows", untimed_narrowed_before < COMPLEMENT_FIRST_ROWS),',
     '        ("first-rows", False),',
     python_suite, "untimed narrowed row 1 ran"),
    ("the complement ignores a shared-JVM neighbour", PY_SRC,
     "    return any(order[jvm][d] > order[jvm][k] for jvm in order",
     "    return False and any(order[jvm][d] > order[jvm][k] for jvm in order",
     python_suite, "was not a check row"),
    ("the complement is never priced", PY_SRC,
     "    if priced and share > COMPLEMENT_COST_SHARE:",
     "    if False:",
     python_suite, "80 of 100 suite seconds"),
    ("the complement answers on XML keys", PY_SRC,
     "    if keys.scheme != PER_METHOD:\n        return True\n    induced = subtract_baseline(",
     "    if keys.scheme != PER_METHOD:\n        return False\n    induced = subtract_baseline(",
     python_suite, "on XML keys took the complement"),
    ("a complement disagreement goes unseen", PY_SRC,
     '                          "full": test in by_full[which]})\n    return found\n',
     '                          "full": test in by_full[which]})\n    return []\n',
     python_suite, "its class alone passes gave"),
    ("the complement's failures leave the row's truth", PY_SRC,
     "    failed = set(selected[1] or ()) | set(complement[1] or ())",
     "    failed = set(selected[1] or ())",
     python_suite, "induced set is"),
    ("an isolated row pairs with a complement row", PY_SRC,
     '              and row.get("ground_truth") != COMPLEMENT_TRUTH]',
     "              ]",
     python_suite, "an isolated arm would pair with"),
    ("a plain run takes complement truth", PY_SRC,
     '    parser.add_argument("--ground-truth", choices=GROUND_TRUTH_MODES, default="full",',
     '    parser.add_argument("--ground-truth", choices=GROUND_TRUTH_MODES, default="auto",',
     python_suite, "a run launched without --ground-truth takes"),
    ("the shared-JVM control accepts any row", CONTROLS_SRC,
     "        elif complement_mode and name == SHARED_JVM_CONTROL and not any(",
     "        elif False and not any(",
     controls_suite, "passed"),
    ("the cost charges follow-up re-runs", COST_SRC,
     '                                                 "complement_seconds")))',
     '                                                 "complement_seconds", "followup_seconds")))',
     controls_suite, "charged a project for its follow-up re-runs"),
    ("the reduced arm compares on complement truth", SWEEP_SRC,
     '    if arm == "reduced":\n        return "check"',
     '    if arm == "reduced":\n        return requested',
     sweep_suite, "the reduced arm runs"),
    ("a resumed leg forgets the switch-off", PY_SRC,
     '    return previous.get("complement_switched_off") if findings else None',
     "    return None",
     python_suite, "forgot that the complement was switched off"),
    ("an owed complement row leaves before its full arm", PY_SRC,
     "            if not (row.get(\"ground_truth\") == COMPLEMENT_TRUTH and row_key(row) in replaced)]",
     "            if not row.get(\"ground_truth\") == COMPLEMENT_TRUTH]",
     python_suite, "after one re-measured row the file holds"),
    ("the controls overlook a complement disagreement", CONTROLS_SRC,
     "        if complement_mode and (data.get(\"complement_switched_off\")",
     "        if False and (data.get(\"complement_switched_off\")",
     controls_suite, "whose complement disagreed with a full arm passed"),
    ("the controls accept a miss a full arm stood behind", CONTROLS_SRC,
     "        elif complement_mode and name in COMPLEMENT_CONTROLS and not any(",
     "        elif False and not any(",
     controls_suite, "every miss a full arm stood behind"),
    # a named set's control that blesses a family, a forcing row or a null change it should fail.
    ("a set's control accepts a family with no miss", CONTROLS_SRC,
     '        if any(r.get("missed") for each in rows.values() for r in each):',
     "        if True:",
     controls_suite, "a family at zero misses was not named"),
    ("the no-force control accepts a family no project holds", CONTROLS_SRC,
     "        if not any(rows.values()):",
     "        if False:",
     controls_suite, "a family no fixture holds passed"),
    ("the no-force control accepts a row that still forced", CONTROLS_SRC,
     "                if not assert_recall.forcing_row_narrowed(row):",
     "                if False:",
     controls_suite, "a family whose row still forced passed"),
    ("the no-force control forgets the files tests read", CONTROLS_SRC,
     "            if family in READ_BY_A_TEST.get(name, ()) and not any(",
     "            if False and not any(",
     controls_suite, "read by a test of demo, narrowed with no miss passed"),
    ("the no-force plant leaves the services files read", CONTROLS_SRC,
     '    "services": r"(^|/)src/main/resources/META-INF/services/",',
     '    "services": r"(^|/)src/main/resources/META-INF/service/",',
     controls_suite, "services's plant leaves"),
    ("the no-force plugin leaves the rules behind the path rule on", CONTROLS_SRC,
     '"plants": (planted_no_force(),) + NO_FORCE_RULES,',
     '"plants": (planted_no_force(),),',
     controls_suite, "the no-force plugin plants 1 of the rules"),
    ("a control of the default set runs on a corpus checkout", PY_SRC,
     "CORPUS_CONTROL_SETS = (REVERT_SET, FORCING_SET, POOL_SHAPES)",
     "CORPUS_CONTROL_SETS = (REVERT_SET, FORCING_SET, POOL_SHAPES, DEFAULT_SHAPES)",
     python_suite, "a default control on a corpus checkout was accepted"),
    ("the pool corpus leg runs nowhere", PY_SRC,
     "CORPUS_CONTROL_SETS = (REVERT_SET, FORCING_SET, POOL_SHAPES)",
     "CORPUS_CONTROL_SETS = (REVERT_SET, FORCING_SET)",
     python_suite, "a pool control on a corpus checkout was refused"),
    ("the pool corpus leg asks the fixture families", CONTROLS_SRC,
     '"families": POOL_CORPUS_FAMILIES,',
     '"families": POOL_FIXTURE_FAMILIES,',
     controls_suite, "the pool legs ask"),
    ("a pool kind is asked by no leg", CONTROLS_SRC,
     'POOL_CORPUS_FAMILIES = ("aliased", "constant", "renamed", "schema", "groovy-body", "scala-body")',
     'POOL_CORPUS_FAMILIES = ("aliased", "constant", "renamed", "groovy-body", "scala-body")',
     controls_suite, "the pool legs ask"),
    ("scala-body is asked on the fixtures", CONTROLS_SRC,
     'POOL_CORPUS_FAMILIES = ("aliased", "constant", "renamed", "schema", "groovy-body", "scala-body")',
     'POOL_CORPUS_FAMILIES = ("aliased", "constant", "renamed", "schema", "groovy-body")',
     controls_suite, "scala-body is asked on the fixtures"),
    ("the pool corpus leg leaves out the Scala project", CONTROLS_SRC,
     '"grails-core", "kafka-streams-scala"),', '"grails-core"),',
     controls_suite, "the pool corpus leg is not moshi"),
    ("the forcing corpus leg asks the fixture families", CONTROLS_SRC,
     '"families": FORCING_CORPUS_FAMILIES,',
     '"families": FORCING_FIXTURE_FAMILIES,',
     controls_suite, "not every family once"),
    ("a family off the uncontrolled list passes with no miss-possible row", CONTROLS_SRC,
     "            if family not in UNCONTROLLED:",
     "            if False:",
     controls_suite, "a family off the uncontrolled list passed"),
    ("the uncontrolled list is not printed", CONTROLS_SRC,
     '    notes = [f"UNCONTROLLED:',
     '    notes = [] if True else [f"UNCONTROLLED:',
     controls_suite, "is not printed with its reason"),
    ("an uncontrolled family's lost miss passes", CONTROLS_SRC,
     "        if not any(_miss_possible(r) for each in rows.values() for r in each):",
     "        if family in UNCONTROLLED or not any(_miss_possible(r) for each in rows.values()\n"
     "                                             for r in each):",
     controls_suite, "an uncontrolled family's row that narrowed"),
    ("the pool corpus leg draws every family", CONTROLS_SRC,
     '"--families", *POOL_CORPUS_FAMILIES)',
     ")",
     controls_suite, "draws families it does not ask"),
    ("a forcing row coverage reached goes unnoted", CONTROLS_SRC,
     'and _miss_possible(row) and not row.get("missed")):',
     "and False):",
     controls_suite, "coverage reached is not noted"),
    ("a measurement draws only some families", PY_SRC,
     "    if families and not (control and shapes == POOL_SHAPES):",
     "    if False:",
     python_suite, "--families on a measurement was accepted"),
    ("a control's stalled row reads as a measurement's", PY_SRC,
     '            if control:\n                row.setdefault("control", True)',
     '            if False:\n                row.setdefault("control", True)',
     python_suite, "was not stamped a control row"),
    ("the null change accepts an empty selection", CONTROLS_SRC,
     '            elif not row.get("selected_distinct"):',
     "            elif False:",
     controls_suite, "a null change that selected no test passed"),
    ("the null change accepts a full run of any kind", CONTROLS_SRC,
     '                    or row.get("full_run_kind") != EMPTY_CHANGE_SET):',
     "                    ):",
     controls_suite, "a null change forced for another kind passed"),
    ("the neutral edit's miss goes unreported", CONTROLS_SRC,
     '            elif row.get("missed"):',
     "            elif False:",
     controls_suite, "a neutral edit that reported a miss passed"),
    ("the neutral edit's induced failure goes unreported", CONTROLS_SRC,
     '            elif row.get("induced"):',
     "            elif False:",
     controls_suite, "a neutral edit that induced a failure passed"),
    ("the neutral control accepts a fixture without a neutral edit", CONTROLS_SRC,
     "        if not edits:",
     "        if False:",
     controls_suite, "a fixture without a neutral-edit row passed"),
    ("the no-force control does not say which families only narrowed", CONTROLS_SRC,
     "        unread = [family for family in families if family not in read]",
     "        unread = []",
     controls_suite, "the families only asked to narrow are not printed"),
    ("the no-force plant leaves a dependency revert's properties file read", CONTROLS_SRC,
     '|(^|/)gradle\\.properties$",',
     '",',
     controls_suite, "plant leaves gradle.properties read"),
    ("the neutral set measures without --control", PY_SRC,
     "    if shapes == NEUTRAL_SET and not control:",
     "    if False:",
     python_suite, "the neutral set without --control was accepted"),
    ("a control of another set runs on a corpus checkout", PY_SRC,
     "            and shapes not in CORPUS_CONTROL_SETS:",
     "            and False:",
     python_suite, "a neutral control on a corpus checkout was accepted"),
    ("the container names accept any suffix", PY_SRC,
     "    return CONTAINER_FAILURE.fullmatch(name) is not None",
     "    return CONTAINER_FAILURE.match(name) is not None",
     python_suite, "was set aside as a container"),
    # THE BREAK SUITE'S HELPER PROVES EACH ATTEMPT BEFORE IT CLASSIFIES IT. Without the
    # full-run check an attempt whose change cannot fail its target reads as a gap; without the
    # left-out check one that narrowed nothing reads as held; without the declared-verdict check one
    # that held by another rule reads as reaching the boundary it aimed at.
    ("the break helper stops asking whether the change fails the target under a full run", BREAK_FILE,
     "    if (!observed.targetFailsUnderFullRun) {",
     "    if (false && !observed.targetFailsUnderFullRun) {",
     break_suite, "does not fail the target under a full run is vacuous"),
    ("the break helper stops asking whether the selecting run left anything out", BREAK_FILE,
     "    if (observed.leftOut.isEmpty() && observed.forcedKinds.isEmpty()) {",
     "    if (false && observed.leftOut.isEmpty() && observed.forcedKinds.isEmpty()) {",
     break_suite, "leaves no test out is vacuous"),
    ("the break helper stops comparing the recorded verdict with the declared one", BREAK_FILE,
     "    if (!onTarget(observed, aim, held)) {",
     "    if (false && !onTarget(observed, aim, held)) {",
     break_suite, "ran by another rule than the one it aims at is off target"),
    # THE MAVEN BREAK HELPER READS WHAT SUREFIRE LEFT, and classifies by the verdicts above. A target
    # with a second method would hide a skipped one behind it; a report read as passed, a decline
    # not read, or a capture's report left beside the selecting run's each misclassify an attempt.
    ("the Maven break helper takes a target holding two test methods", MAVEN_BREAK_FILE,
     "        check(targetCases == 1) {",
     "        check(true) {",
     maven_break_suite, "an attempt whose target holds two test methods is refused"),
    ("the Maven break helper reads every report as passed", MAVEN_BREAK_FILE,
     "            if (results.all { it == null }) null else results.none { it == false }",
     "            if (results.all { it == null }) null else true",
     maven_break_suite, "an attempt through a documented limit that skips its failing target is a gap"),
    ("the Maven break helper no longer reads an execution's decline", MAVEN_BREAK_FILE,
     '        val DECLINED = Regex("""\\[yoriwake] [^\\n]* declined, ([a-z0-9-]+):|',
     '        val DECLINED = Regex("""\\[yoriwake] [^\\n]* declined; ([a-z0-9-]+):|',
     maven_break_suite, "a declined execution holds by force, naming the decline"),
    ("the Maven break helper keeps the capture's reports for the selecting run", MAVEN_BREAK_FILE,
     "        deleteReports(project)\n        change(project)\n",
     "        change(project)\n",
     maven_break_suite, "an attempt that reaches the rule it aims at is held by rule"),
    # A changed file no class or build script names may still be read: found by a pattern, walked
    # to, listed in another file, or handed over by path. Dropping it skips the test that reads it.
    ("a changed path outside a source tree is dropped as unread again", SELECTION,
     "        ChangeDetection.split(restriction.kept - unloadable.toSet(), facts.rootDir, compileRoots),",
     '        ChangeDetection.split((restriction.kept - unloadable.toSet()).filter { "src/" in it }, facts.rootDir, compileRoots),',
     functional_suite, "a file the build script finds by its extension and hands to the tests forces the run"),
    # A changed class no classpath entry carries cannot be loaded by the test JVM, so it is no
    # change for the task; each way a test can still reach it keeps it. Dropping it past one of
    # them skips the test that reaches it that way.
    ("an unloadable class drops though a class of the task names its path", CLASSPATH_SCOPE,
     "            path !in named &&\n", "            true &&\n",
     unit_suite, "a class source a gate names or cannot answer for stays"),
    ("an unloadable class drops though a capturing JVM read it as a source", CLASSPATH_SCOPE,
     "                path !in read &&\n", "",
     unit_suite, "a class source a gate names or cannot answer for stays"),
    ("an unloadable class drops though a capturing JVM loaded one of its classes", CLASSPATH_SCOPE,
     "                names.none { it in loaded } &&\n", "",
     unit_suite, "a class source a gate names or cannot answer for stays"),
    ("an unloadable class drops though a resource names it", CLASSPATH_SCOPE,
     "                names.none { it in inResources } &&\n", "",
     unit_suite, "a class source a gate names or cannot answer for stays"),
    ("an unloadable class drops though a handed path reaches its module", CLASSPATH_SCOPE,
     "                loadability.handsOver(dir) == false\n", "                true\n",
     unit_suite, "a class source a gate names or cannot answer for stays"),
    ("an unloadable class drops though the task runs JVMs the agent cannot see", CLASSPATH_SCOPE,
     "        if (unobserved != false) return emptyList()\n", "",
     unit_suite, "a class source a gate names or cannot answer for stays"),
    # A class source never compiled is judged by the names its source gives, which hold only while
    # nothing built from it can reach the test JVM: its source set's output on the classpath, or a
    # class compiled from it in any module's output, would load under another name.
    ("a never-compiled class drops though its source set's output is on the classpath", CLASSPATH_SCOPE,
     "        if (held.any { entry -> outputs.any { it.startsWith(entry) || entry.startsWith(it) } }) return null\n", "",
     unit_suite, "a never-compiled source keeps forcing unless its source set alone is known and unreachable"),
    ("a never-compiled class drops though a class compiled from it is on the classpath", CLASSPATH_SCOPE,
     "            if (found.isNotEmpty()) return null\n", "",
     unit_suite, "a never-compiled source keeps forcing unless its source set alone is known and unreachable"),
    ("a class a jar on the classpath carries reads as unloadable", TASK_ARTIFACTS,
     "        for (jar in jars) {\n            ZipFile(jar).use { zip ->\n                for (entry in zip.entries()) {\n                    val path",
     "        for (jar in emptyList<File>()) {\n            ZipFile(jar).use { zip ->\n                for (entry in zip.entries()) {\n                    val path",
     unit_suite, "a class name is carried by a class directory or by any jar, a library's included"),
    ("another module's test class forces a task that cannot load it again", SELECTION,
     "    val unloadable = judged.dropped\n",
     "    val unloadable = emptyList<String>()\n",
     functional_suite, "another module's changed test class is no change for a task that cannot load it"),
    ("any file under an absent module's src drops again", CLASSPATH_SCOPE,
     "            owner != null && owner.second !in present && isClassSource(path, owner.first)",
     '            owner != null && owner.second !in present && path.startsWith("${owner.first}/src/")',
     functional_suite, "a sibling's file an own resource lists forces the run"),
    # A sibling's build file or other `src` file drops only when nothing carries it to the test: a
    # class or resource naming it, a path the task hands into its module, a task of it the test
    # task depends on, or a build script reaching across. Each check alone keeps its attempt.
    ("a sibling's build file or resource is dropped though a class names it", SELECTION,
     "            inClasses + (byResources - unread)",
     "            emptySet<String>()",
     functional_suite, "a sibling's file a test reads by path still selects that test"),
    ("a path the task hands into a module reaches nothing", CLASSPATH_VIEW,
     "        reached += modulesHolding(handed, rootDir, moduleDirs)",
     "",
     functional_suite, "a sibling's resource a test walks to from the directory its environment hands it forces the run"),
    ("a task the test task depends on reaches nothing", CLASSPATH_VIEW,
     "        val reached = closure.toMutableSet()",
     "        val reached = mutableSetOf<String>()",
     functional_suite, "a sibling's resource in a jar a task the test depends on copies outside the sibling forces the run"),
    ("a file a task the test task depends on reads reaches nothing", CLASSPATH_FACTS,
     "                    read += inputs.files\n",
     "",
     functional_suite, "a sibling's file a task the test depends on copies elsewhere forces the run"),
    ("a sibling's script may call project(...) anywhere", BUILD_FILE_REACH,
     "            if (!asDependency(text, call.range.first, call.range.last)) return",
     "            if (false) return",
     functional_suite, "a sibling's build script that starts configuring the tested project forces the run"),
    ("a sibling's script may name rootProject and its kin", BUILD_FILE_REACH,
     "        REACHING.forEach { (pattern, what) -> pattern.find(text)?.let { return",
     "        emptyList<Pair<Regex, String?>>().forEach { (pattern, what) -> pattern.find(text)?.let { return",
     functional_suite, "a sibling's build script that configures the root project's test task forces the run"),
    ("a sibling's script may change the plugins it applies", BUILD_FILE_REACH,
     "                    if (pluginsDiffer(then.text, current)) return",
     "                    if (false) return",
     functional_suite, "a sibling's build script that newly applies a plugin which configures every test task forces the run"),
    ("no script the tested project reads is asked whether it names a sibling", BUILD_FILE_REACH,
     "        return readerRefusal(module, dir, view, read, exists)",
     "        return null",
     functional_suite, "a sibling's version the tested project's script hands its test forces the run when it changes"),
    # A file outside an absent module's `src` drops only when more is said of it: the directory
    # also holds build logic, other modules' files, and data a script or a test finds by path.
    ("a file outside an absent module's src asks nothing more", CLASSPATH_SCOPE,
     "            !loose || runCatching { others.looseRefusal(path, module, dir) }",
     "            true || runCatching { others.looseRefusal(path, module, dir) }",
     functional_suite, "a sibling's file outside its src a test read by joined names forces the run"),
    ("a Maven module's file outside src drops", CLASSPATH_SCOPE,
     "            if (loose && !gradleScript) return@mapNotNull null",
     "",
     unit_suite, "a Maven module's file outside src, or one of a module with no known build file, is kept"),
    ("a file outside src drops though a test JVM read it", LOOSE_FILES,
     '        return if (read) "a test JVM read it" else null',
     "        return null",
     functional_suite, "a sibling's file outside its src a test read by joined names forces the run"),
    ("a file outside src drops though the map cannot say what was read", LOOSE_FILES,
     '        val rows = reads.takeUnless { path.endsWith(".class") || isArchive(path) } ?: return NOT_KNOWN_UNREAD',
     '        val rows = reads.takeUnless { path.endsWith(".class") || isArchive(path) } ?: return null',
     unit_suite, "a file a test JVM read stays, and so does every file when the map cannot say"),
    ("a file outside src drops though a pathIgnore protection kept it", LOOSE_FILES,
     '            path in protectedPaths -> "a pathIgnore protection keeps it"',
     "",
     functional_suite, "a sibling's documentation a task input keeps a change stays one"),
    ("build logic outside src drops", LOOSE_FILES,
     "            PathIgnore.isBuildFile(segments.last(), segments.dropLast(1)) ||",
     "            false ||",
     unit_suite, "build logic stays"),
    ("a file of an included build drops", LOOSE_FILES,
     '                declaration.buildLogicDirs.any { path.startsWith("$it/") } -> "it is build logic"',
     '                false -> "it is build logic"',
     unit_suite, "a file of an included build stays, and every file when the included builds are not known"),
    ("a path outside the root drops as a loose file", LOOSE_FILES,
     '            path in declaration.outsideRoot -> "it lies outside the root"',
     "",
     unit_suite, "a path outside the root stays"),
    ("a submodule drops as a loose file", LOOSE_FILES,
     '            File(view.rootDir, path).isDirectory -> "it is a directory"',
     "",
     unit_suite, "a submodule stays"),
    ("an archive a class loader may have opened counts as unread", LOOSE_FILES,
     '        val rows = reads.takeUnless { path.endsWith(".class") || isArchive(path) } ?',
     '        val rows = reads.takeUnless { path.endsWith(".class") } ?',
     unit_suite, "an archive outside src stays, by its name or by its content"),
    ("a file deleted outside src drops", LOOSE_FILES,
     '        if (!File(view.rootDir, path).exists()) return "it is gone, which the map cannot show a test did not ask about"',
     "",
     unit_suite, "a file that is gone stays"),
    ("a file a reached project's script names in itself keeps another project's", BUILD_FILE_REACH,
     "                    files = if (script in ownScripts && !reachesElsewhere(text)) withoutOwnFiles(text) else text,",
     "                    files = text,",
     unit_suite, "a project's script that names a file of its own project does not name another's of that name"),
    ("a file any script names in itself is taken for its own project's", BUILD_FILE_REACH,
     "                    files = if (script in ownScripts && !reachesElsewhere(text)) withoutOwnFiles(text) else text,",
     "                    files = withoutOwnFiles(text),",
     unit_suite, "a project's script that names a file of its own project does not name another's of that name"),
    ("a script an unreached project applies is not read", BUILD_FILE_REACH,
     "                gather(listOf(script to false), own)?.let { why -> untold += why }",
     "                own[script] = Script(read(script).orEmpty())",
     unit_suite, "an unreached project's script that reaches another project keeps the file, its own or one that names it"),
    ("a class source outside src counts as unread", LOOSE_FILES,
     "sourceRead(path) ?: return NOT_KNOWN_UNREAD else false",
     "false else false",
     unit_suite, "a class source outside src stays unless the map shows that no test JVM opened it, and a class file always"),
    ("a loose file is judged only beside a change pathIgnore matches", SELECTION_WIRING,
     "    if (paths.none { untrackedUnread || probe.matches(it) || probe.mayBeLoose(it) }) return null",
     "    if (paths.none { untrackedUnread || probe.matches(it) }) return null",
     functional_suite, "a sibling's file outside its src that nothing reads is no change, and counts under otherModulesStrict"),
    ("an unreached project's own script may hand on a value it reads", BUILD_FILE_REACH,
     "            return if (own.values.any { reachesElsewhere(it.text) })",
     "            return if (false)",
     functional_suite, "a sibling's file its own script hands on as a value forces the run"),
    ("a settings helper handed a file's path declares a module", BUILD_FILE_REACH,
     """(?:"[^"$\\\\/\\n]*"|'[^'\\\\/\\n]*')(?:""",
     """(?:"[^"$\\\\\\n]*"|'[^'\\\\\\n]*')(?:""",
     unit_suite, "a settings helper call that is not a plain declaration names the module"),
    ("a script the settings and a project apply is read as the settings' alone", BUILD_FILE_REACH,
     "                if (script in into && (ofSettings || script !in bySettings)) continue",
     "                if (script in into) continue",
     unit_suite, "a script applied by a project as well as the settings names the module it declares"),
    ("a script naming the file alone does not keep it", BUILD_FILE_REACH,
     '            texts.entries.firstOrNull { (_, script) -> name in script.files }?.let { return "${it.key} names the file" }',
     "",
     unit_suite, "a script that configures a module the task reaches, and names the file or its module, keeps it"),
    ("a module's file outside src is not named from the module's own name on", TASK_ARTIFACTS,
     "                fromModule(looseIn.split('/').size)",
     "",
     unit_suite, "a module's file outside its src is named from the module's own name on, or by that directory listed"),
    ("a file of a directory with no build script drops", LOOSE_FILES,
     '            view.buildFiles[module]?.let(exists) != true -> "its module has no build script"',
     "",
     unit_suite, "a file of a module with no build script stays"),
    ("a file of a directory that holds a reached module drops", LOOSE_FILES,
     '            view.moduleDirs.any { (other, owner) -> owner in present && other.startsWith("$dir/") } ->',
     "            false ->",
     unit_suite, "a file of a module whose directory holds one the task reaches stays"),
    ("no script is asked whether it reads a file outside src", LOOSE_FILES,
     "            else -> readRefusal(path) ?: scripts.refusal(path, module, dir)",
     "            else -> readRefusal(path)",
     functional_suite, "a sibling's file the tested project's script reads when it configures forces the run"),
    ("a script another applies is not read", BUILD_FILE_REACH,
     "                    queue += found.map { it to ofSettings }",
     "",
     functional_suite, "a sibling's file a script the tested project applies reads forces the run"),
    ("an applied script that cannot be told is passed over", BUILD_FILE_REACH,
     '                val applied = applied(text) ?: return "$script applies a script this cannot tell"',
     "                val applied = applied(text) ?: emptyList()",
     unit_suite, "a script that cannot be read, or an applied one that cannot be told or found, keeps the file"),
    ("any settings call named include... declares its modules", BUILD_FILE_REACH,
     r'            """(?=[ \t]*;?[ \t]*(?:\r?$|//))(?![ \t]*(?://[^\n]*)?\s*\??\.)"""',
     '            """"""',
     unit_suite, "a settings helper call that is not a plain declaration names the module"),
    ("a settings helper's declaration names its module again", BUILD_FILE_REACH,
     '        out = INCLUDE_HELPER.replace(out, "")',
     "",
     functional_suite, "a sibling a settings helper declares is not named by it, for a file in and outside its src"),
    ("a module's file outside src is not named by its directory", TASK_ARTIFACTS,
     """                forms += "../" + looseIn.substringAfterLast('/')""",
     "",
     functional_suite, "a file added to a sibling's directory a test lists forces the run"),
    # On Gradle a module the test task reaches by a handed path or a task it depends on is present,
    # as Maven counts a module its fork values name, so its class sources stay too.
    ("Gradle counts no module the test task reaches as present", CLASSPATH_FACTS,
     "        return named + (reachedModules() ?: return null)",
     "        return named",
     functional_suite, "a sibling's jar the test task builds and hands as a system property keeps its source edits"),
    # On Maven a sibling's POM or `src/` file drops on the same terms: the paths the tested module's
    # build reads keep its module, and a POM that reaches out or changes its plugins keeps forcing.
    ("Maven reads no path of the effective model", MAVEN_CLASSPATH_VIEWS,
     "    val values = modelValues(project).toMutableList()",
     "    val values = mutableListOf<String>()",
     maven_suite, "a sibling's file the build reads as a resource filter still forces"),
    ("Maven reads no file that activates a profile", MAVEN_CLASSPATH_VIEWS,
     "                profile.activation?.file?.let { file -> activations += listOfNotNull(file.exists, file.missing) }",
     "",
     maven_suite, "a sibling's file that activates a profile still forces"),
    ("a sibling POM may name its parent's directory", POM_REACH,
     "            KEYWORDS.firstOrNull { it.containsMatchIn(value) }?.let { keyword ->",
     "            emptyList<Regex>().firstOrNull { it.containsMatchIn(value) }?.let { keyword ->",
     maven_suite, "a sibling's pom that names its parent's directory, adds a plugin or declares an extension still forces"),
    ("a sibling POM may change its plugins", POM_REACH,
     "                if (plugins(then) != plugins(now)) return",
     "                if (false) return",
     maven_suite, "a sibling's pom that names its parent's directory, adds a plugin or declares an extension still forces"),
    ("a sibling POM may declare a build extension", POM_REACH,
     "        if (elements(project).any { it.isExtension() }) return",
     "        if (false) return",
     maven_suite, "a sibling's pom that names its parent's directory, adds a plugin or declares an extension still forces"),
    # A test reads a sibling's source by a path it holds, often relative to that module.
    ("a class source off the classpath is named by none of its trailing parts", TASK_ARTIFACTS,
     "            (2 until segments.size).flatMapTo(forms) { n ->",
     "            (2 until 2).flatMapTo(forms) { n ->",
     functional_suite, "a sibling's Java source a test reads by its module-relative path still selects that test"),
    ("a module under a directory named src is named only from the path's first src", TASK_ARTIFACTS,
     '            segments.indices.filter { it > 0 && segments[it] == "src" }.forEach { src ->',
     '            listOf(segments.indexOf("src")).filter { it > 0 }.forEach { src ->',
     unit_suite, "a module under a directory named src is named from its own name on"),
    ("a module's own build directory is named only as build or target", TASK_ARTIFACTS,
     '                val below = listOf("build", "target") + buildDirsBelow(moduleDir)',
     '                val below = listOf("build", "target")',
     unit_suite, "a module's own build directory is named from the module's name on"),
    ("a module's build directory outside it is not named", TASK_ARTIFACTS,
     "                forms += buildDirForms(moduleDir)",
     "",
     functional_suite, "a sibling's build directory outside its own directory keeps its source edits"),
    # Classes the fork is handed by path put that module in its JVM, whatever its dependencies say.
    ("Maven reads no path in the fork's added classpath elements", MAVEN_CLASSPATH_VIEWS,
     "    ) + added?.children.orEmpty().mapNotNull { it.value }",
     "    )",
     maven_suite, "a sibling's classes added to the fork's classpath keep its edits"),
    ("Maven reads no path in the provider's properties", MAVEN_CLASSPATH_VIEWS,
     "        forked.filter { it.fromPom }.map { it.value } + provider +",
     "        forked.filter { it.fromPom }.map { it.value } +",
     maven_suite, "a sibling's path in Surefire's configurationParameters keeps its edits"),
    # A sibling's sources compiled in, or its files copied in, through a module's own roots.
    ("Maven names no module by a source root", MAVEN_CLASSPATH_VIEWS,
     "            dirs.filter { (_, dir) -> path.startsWith(dir) || dir.startsWith(path) && copies(dir) }.forEach { (holder, _) -> named += holder }",
     "            dirs.filter { false }.forEach { (holder, _) -> named += holder }",
     maven_suite, "a sibling's sources a build-helper source root compiles in keep their edits"),
    ("Maven reads no source root a plugin's configuration names", MAVEN_CLASSPATH_VIEWS,
     "    val configured = module.buildPlugins.flatMap { plugin -> listOf(plugin.configuration) + plugin.executions.map { it.configuration } }.filterIsInstance<Xpp3Dom>().flatMap { rootValues(it, false) }",
     "    val configured = emptyList<String>()",
     maven_suite, "a sibling's sources the compiler's compileSourceRoots compiles in keep their edits"),
    ("Maven reads no source root of the model", MAVEN_CLASSPATH_VIEWS,
     "    val model = (module.compileSourceRoots + module.testCompileSourceRoots).map { it to null } + (module.build.resources + module.build.testResources).mapNotNull { resource -> resource.directory?.let { it to resource.includes.orEmpty().ifEmpty { null } } }",
     "    val model = emptyList<Pair<String, List<String>?>>()",
     maven_suite, "a sibling's sources a POM sourceDirectory compiles in keep their edits"),
    # A resource root above a module copies its files only through its includes; a sibling's own copied
    # files are kept by their content on the classpath whatever the includes say, so this guards the
    # narrowing, not the keeping.
    ("Maven takes every resource root above a module for one that copies from it", MAVEN_CLASSPATH_VIEWS,
     "            val copies = { dir: Path -> includes?.any { includeReaches(it, path.relativize(dir).invariantSeparatorsPathString) } ?: true }",
     "            val copies = { _: Path -> true }",
     maven_suite, "a sibling's pom under a resource root whose includes select only root files is no change"),
    ("Maven reads no source root of a module it reaches", MAVEN_CLASSPATH_VIEWS,
     "        unread += named - read\n",
     "\n",
     maven_suite, "a sibling's sources a dependency compiles in keep their edits"),
    # Maven 4 hands every fork the reactor root as two user properties; there they reach nothing.
    ("Maven 4's session directories at the root name every module", MAVEN_CLASSPATH_VIEWS,
     "            .filterNot { it in Recording.SESSION_DIRECTORIES && holdsRoot(root, session.userProperties.getProperty(it)) }",
     "            .filterNot { false }",
     maven_suite, "a sibling outside a -pl -am selection is owned as in a whole-reactor run"),
    ("Maven 4's session.topDirectory is compared with the map's", MAVEN_RECORDING,
     "        internal val SESSION_DIRECTORIES = setOf(ROOT_DIRECTORY, TOP_DIRECTORY)",
     "        internal val SESSION_DIRECTORIES = setOf(ROOT_DIRECTORY)",
     maven_suite, "a sibling's pom is another build's file in a reactor of one module"),
    # An own resource names a sibling's path to a test only when the test read it; whether it did
    # is the map's word, and only where that word covers every resource holding the name.
    ("every own resource that names a path counts as unread", PATH_IGNORE,
     "        return locations.filterTo(mutableSetOf()) { location ->",
     "        return mutableSetOf<String>().takeIf { locations.isNotEmpty() } ?: locations.filterTo(mutableSetOf()) { location ->",
     unit_suite, "a resource counts as read through itself, a directory above it, its archive read whole or every file"),
    ("another copy of a naming resource a test read leaves its names unread", SELECTION,
     "    if (unread.isEmpty() || artifacts.anyHolds(readFiles, unread.keys.flatMap(namings::getValue).distinct())) return emptySet()",
     "    if (unread.isEmpty()) return emptySet()",
     functional_suite, "a sibling's file an own resource lists forces the run when a test reads the list's source"),
    ("an own resource too large to search is pinned to no location", TASK_ARTIFACTS,
     "                        entry.length() > MAX_RESOURCE_BYTES -> return null\n",
     "                        entry.length() > MAX_RESOURCE_BYTES -> Unit\n",
     unit_suite, "an own resource too large to search leaves the locations unknown"),
    ("an archive read whole does not count as reading its entries", PATH_IGNORE,
     "                row == AgentContract.FIRST_TOUCH_ANY || row == location || location.startsWith(\"$row/\") ||\n                    location.startsWith(\"$row!/\")",
     "                row == AgentContract.FIRST_TOUCH_ANY || row == location || location.startsWith(\"$row/\")",
     unit_suite, "a resource counts as read through itself, a directory above it, its archive read whole or every file"),
    ("Gradle names no module by a source directory", CLASSPATH_FACTS,
     "            withSourceRootModules(project, facts.moduleDirs, resolvedProjectDependencies(project))",
     "            resolvedProjectDependencies(project)",
     functional_suite, "a sibling's sources a source set the tests do not build compiles in keep their edits"),
    # The two exemptions from that: an IDE's state, and what the build declares unread.
    ("an IDE state directory is a change again", NOT_READ,
     '    private val IDE_STATE_DIRECTORIES = setOf(".idea", ".vscode", ".fleet")',
     '    private val IDE_STATE_DIRECTORIES = setOf<String>()',
     functional_suite, "a map with no working-tree snapshot refuses once, then narrows"),
    ("a file notReadByTests lists is a change again", SELECTION,
     "    val read = paths.filterNot { isIdeState(it) || declared(it) }",
     "    val read = paths.filterNot { isIdeState(it) }",
     functional_suite, "a changed file notReadByTests lists is no change"),
    # PATHIGNORE. A declared path leaves the change set; what compiles or what the build reads
    # never does, every use is named, and a read the map recorded runs the tests after it.
    ("an entry outside pathIgnore's grammar is accepted", PATH_IGNORE_VALIDATION,
     "    problem(entry)?.let { why ->",
     "    problem(entry)?.takeIf { false }?.let { why ->",
     unit_suite, "entries written for another dialect fail the build naming pathIgnore and the entry"),
    ("a pathIgnore star crosses directories", PATH_IGNORE,
     '        if (pattern[p] == "**") return (s..segments.size).any { matchFrom(pattern, p + 1, segments, it) }',
     '        if ("*" in pattern[p]) return (s..segments.size).any { matchFrom(pattern, p + 1, segments, it) }',
     unit_suite, "each pattern matches what Gradle's include matches"),
    ("pathIgnore protects nothing", PATH_IGNORE,
     "            why?.let { protectedBy[path] = it }",
     "            why?.let { }",
     unit_suite, "a double star alone leaves out only unprotected paths"),
    ("pathIgnore leaves out a file under a src directory Gradle does not report", PATH_IGNORE,
     '            (default && srcProtects(directories, declaration, entry)) || declaration.sourceDirs.any { path.startsWith("$it/") } -> Protection.SOURCE_SET',
     '            declaration.sourceDirs.any { path.startsWith("$it/") } -> Protection.SOURCE_SET',
     unit_suite, "a file under any src directory is kept from a default as source-set"),
    ("the build's own pathIgnore entry cannot name a src file no root holds", PATH_IGNORE,
     '            (default && srcProtects(directories, declaration, entry)) || declaration.sourceDirs.any { path.startsWith("$it/") } -> Protection.SOURCE_SET',
     '            srcProtects(directories, declaration, entry) || declaration.sourceDirs.any { path.startsWith("$it/") } -> Protection.SOURCE_SET',
     unit_suite, "the build's own entry leaves out a file under src that no declared root holds"),
    # A space around the glob matches no path, so the entry would protect nothing.
    ("a space around a dependsOn glob is matched as part of it", DECLARATIONS,
     "            val glob = written.trim()\n",
     "            val glob = written\n",
     unit_suite, "a space around an entry's glob is not part of it"),
    ("pathIgnore leaves out a build file", PATH_IGNORE,
     "            isBuildFile(segments.last(), directories) ||",
     "            false ||",
     unit_suite, "build files and build logic are kept as build-file"),
    ("pathIgnore leaves out a submodule that is buildSrc or the gradle directory", PATH_IGNORE,
     "        val directories = if (isDirectory) segments else segments.dropLast(1)",
     "        val directories = segments.dropLast(1)",
     unit_suite, "a submodule that is or holds build logic, a module or a source directory stays"),
    ("pathIgnore leaves out a submodule that is build logic or a module", PATH_IGNORE,
     "            holds(declaration.buildLogicDirs + declaration.includedBuildDirs.orEmpty() + declaration.moduleDirs) -> Protection.BUILD_FILE",
     "            false -> Protection.BUILD_FILE",
     unit_suite, "a submodule that is or holds build logic, a module or a source directory stays"),
    ("pathIgnore leaves out a submodule holding a build script", PATH_IGNORE,
     "            isDirectory -> heldProtection(whole, declaration, default, entry)",
     "            isDirectory -> null",
     unit_suite, "a submodule holding a build file anywhere stays, and one holding data does not"),
    ("a default leaves out a submodule holding a src directory", PATH_IGNORE,
     "                    if (default && srcProtects(directories, declaration, entry)) held = Protection.SOURCE_SET",
     "                    if (false) held = Protection.SOURCE_SET",
     unit_suite, "a default keeps a submodule holding a src directory, as it keeps the files below one"),
    ("pathIgnore leaves out a submodule it cannot read through", PATH_IGNORE,
     "        }.onFailure { held = Protection.BUILD_FILE }",
     "        }",
     unit_suite, "a submodule that cannot be read through stays"),
    ("a read inside an ignored clone is not a read of it", SELECTOR,
     '            String file = listed.endsWith("/") ? listed.substring(0, listed.length() - 1) : listed;',
     "            String file = listed;",
     agent_suite, "a read inside an ignored clone git lists with a trailing slash reads it"),
    ("a clone a class names is looked up with its trailing slash", PATH_IGNORE,
     '        val listed = (matched.keys - protectedBy.keys).groupBy { it.removeSuffix("/") }',
     "        val listed = (matched.keys - protectedBy.keys).groupBy { it }",
     unit_suite, "a clone git lists with a trailing slash is looked up in the classes without it"),
    ("a declared submodule's state is not a task input", SELECTION_WIRING,
     "            file.isDirectory -> {\n                val state = {",
     "            !file.exists() -> {\n                val state = {",
     unit_suite, "each change git sees in a listed submodule moves the declared-path digest, its ignored outputs do not"),
    ("a second edit in a declared submodule leaves the task up to date", IGNORED_DIRECTORY,
     '"${file.length()} ${file.lastModified()}"',
     '""',
     unit_suite, "each change git sees in a listed submodule moves the declared-path digest, its ignored outputs do not"),
    ("a link inside a declared submodule is followed", IGNORED_DIRECTORY,
     "            Files.isSymbolicLink(path) -> Files.readSymbolicLink(path).toString()",
     '            Files.isSymbolicLink(path) -> "followed ${File(file, "a.json").length()}"',
     unit_suite, "a link in a listed submodule is not followed, and Kotlin's session marker moves nothing"),
    ("a second bump of a declared submodule leaves the task up to date", IGNORED_DIRECTORY,
     "        return head.trim() + changed.joinToString",
     "        return changed.joinToString",
     unit_suite, "each change git sees in a listed submodule moves the declared-path digest, its ignored outputs do not"),
    ("Maven's pathIgnore leaves out a clone a module copies files of", MAVEN_SELECTION,
     "                            !File(root, path).isFile && PathIgnore.reachesBelow(pattern, relative)",
     "                            false",
     maven_suite, "a declared clone a module copies files of onto the classpath stays"),
    ("pathIgnore leaves out a submodule that is a source directory", PATH_IGNORE,
     "            holds(declaration.sourceDirs) -> Protection.SOURCE_SET",
     "            false -> Protection.SOURCE_SET",
     unit_suite, "a submodule that is or holds build logic, a module or a source directory stays"),
    ("pathIgnore leaves out a path outside the Gradle root", PATH_IGNORE,
     "            path in declaration.outsideRoot -> Protection.OUTSIDE_ROOT",
     "            false -> Protection.OUTSIDE_ROOT",
     unit_suite, "a path outside the Gradle root is kept as outside-root"),
    ("pathIgnore leaves out a path a compiled class names", PATH_IGNORE,
     "            val named = runCatching { namedInClasses(candidates) }.getOrNull() ?: candidates",
     "            val named = emptySet<String>()",
     unit_suite, "a path a compiled class names is kept as named-in-classes"),
    ("the selecting run places no changed path outside the Gradle root", SELECTION_WIRING,
     "    return probe.withOutsideRoot(if (null in outside) paths.toSet() else outside.flatMap { it.orEmpty() }.toSet())",
     "    return probe.withOutsideRoot(emptySet())",
     functional_suite, "a declared path outside a build below the repository root stays in the change set"),
    ("a change set pathIgnore emptied is not accounted for", SELECTING_STEP,
     "            accountedFor(paths, scoped, lines?.prefixes.orEmpty()).toString(),",
     "            accountedFor(scoped.ignore.kept, scoped, lines?.prefixes.orEmpty()).toString(),",
     functional_suite, "a change to declared paths only runs nothing extra and names each path"),
    ("a declared file's content is not a task input", SELECTION_WIRING,
     "            (ignore?.let { \":\" + ignoredContentDigest(project, it, paths) } ?: \"\"),",
     "            \"\",",
     functional_suite, "editing the same declared file twice runs the task both times"),
    ("a second edit of a path dependsOn watches is not a task input", CONTENT_INPUTS,
     "        everyPath || declarations.any { PathGlob.matches(it.resolved, path) } ||\n",
     "        everyPath ||\n",
     functional_suite, "a second edit of an unrelated module's class source runs the tests a dependsOn entry scopes to it"),
    ("under otherModulesStrict a second edit of any changed path is not a task input", SELECTION_WIRING,
     "everyPath = otherModulesStrict || !pathIgnoreDefaults, projectDir",
     "everyPath = false, projectDir",
     functional_suite, "under otherModulesStrict a second edit of another module's test class runs the task again"),
    ("a second edit of a path coverage cannot see is not a task input", CONTENT_INPUTS,
     "(path.normalizeSeparators() in unseen || owner().let {",
     "(owner().let {",
     functional_suite, "a second edit of an unrelated module's file coverage cannot see runs every test again"),
    ("a second edit of a class source of no module is not a task input", CONTENT_INPUTS,
     "owner().let { it == null || it == facts.ownPath })",
     "owner().let { it == facts.ownPath })",
     functional_suite, "a second edit of a buildSrc class source runs the task again"),
    ("a second edit of the project's own class source counts only by its class", CONTENT_INPUTS,
     "owner().let { it == null || it == facts.ownPath })",
     "owner().let { it == null })",
     functional_suite, "a second edit of the project's own class source runs the task again when the class stays the same"),
    ("a second edit of a path only a tag names is not a task input", CONTENT_INPUTS,
     "    if (tagged.isNotEmpty()) {\n",
     "    if (false) {\n",
     functional_suite, "a second edit of an unrelated module's class source runs the test whose tag names it"),
    ("what every run writes into a build directory git lists runs the task each time", CONTENT_INPUTS,
     " || (buildState(path) && path in untracked) }",
     " }",
     functional_suite, "with nothing edited the task is up to date, also when git does not ignore the build directory"),
    ("a file above the build's root is taken for one a pathIgnore entry leaves out", CONTENT_INPUTS,
     "ignore.matches(it) && it !in ignore.outsideRoot && ",
     "ignore.matches(it) && ",
     functional_suite, "a second edit of a file above the build's root runs the task again"),
    ("the test task looks for a file above the build's root below it", CONTENT_INPUTS,
     "                it.parameters.repositoryDir.set(repositoryDir)\n                it.parameters.paths.set(counted)\n",
     "                it.parameters.paths.set(counted)\n",
     functional_suite, "a second edit of a file above the build's root runs the task again"),
    ("without the pathIgnore defaults a second edit of any changed path is not a task input", SELECTION_WIRING,
     "everyPath = otherModulesStrict || !pathIgnoreDefaults, projectDir",
     "everyPath = otherModulesStrict, projectDir",
     functional_suite, "without the pathIgnore defaults a second edit of an unrelated module's class source runs the task again"),
    ("a changed path's content is read while configuring", CONTENT_INPUTS,
     "                it.parameters.paths.set(counted)\n            },\n",
     "                it.parameters.paths.set(counted)\n            }.get(),\n",
     functional_suite, "a second edit of a file that forces runs every test again, from the same configuration-cache entry"),
    ("a log that only grew is a task input under testWrittenPathsUnread", CONTENT_INPUTS,
     "        ignore?.untrackedUnread == true && declarations.none",
     "        ignore?.untrackedUnread == true && false && declarations.none",
     functional_suite, "under testWrittenPathsUnread a log that only grew leaves the task up to date"),
    ("a written file a tag names is not a task input under testWrittenPathsUnread", CONTENT_INPUTS,
     "    val tagged = asked + written\n",
     "    val tagged = asked\n",
     functional_suite, "under testWrittenPathsUnread a second edit of a written file runs the test whose tag names it"),
    ("explain fails on a file a test task beside it replaced", MAP_COPY,
     "            if (file.exists()) throw failed\n",
     "            throw failed\n",
     unit_suite, "a map is copied without a file that was gone by then, as one a running test task had just replaced"),
    ("explain asks a selecting test task for its inputs before the build made its classpath", EXPLAIN_TASK,
     "if (written == null || hasContentJudgedByClasspath(test)) null",
     "if (written == null) null",
     functional_suite, "nothing asks for a module's jar before the build made it, whatever the run"),
    ("a log a class names is not a task input under testWrittenPathsUnread", WRITTEN_CONTENT,
     "unread - namedInClasses(unread)",
     "unread",
     unit_suite, "a log's content counts for the test task unless the run would leave the log out"),
    ("a log no JVM's reads vouch for is not a task input under testWrittenPathsUnread", WRITTEN_CONTENT,
     " || !PathIgnore.recordsEveryJvm(mapDir)",
     "",
     unit_suite, "a log's content counts for the test task unless the run would leave the log out"),
    ("a log kept for the task's own inputs is not a task input under testWrittenPathsUnread", WRITTEN_CONTENT,
     " || taskInputs().isNotEmpty()",
     "",
     unit_suite, "a log's content counts for the test task unless the run would leave the log out"),
    ("a second edit of a tracked IDE file is not a task input under ideStateStrict", CONTENT_INPUTS,
     "NotRead.ideStateFilter(ideStateStrict)",
     "NotRead.ideStateFilter(false)",
     functional_suite, "under ideStateStrict the test task runs again for the setting, a second edit and a file git starts to track"),
    ("a changed path git quotes is looked for under its quoted name", CHANGED_CONTENT,
     "val name = unquoted(path)",
     "val name: String? = path",
     unit_suite, "a path git quotes is read under its own name"),
    ("the tags are searched for in every downloaded library", TAGGED_CONTENT,
     "file.absoluteFile.startsWith(File(gradleUserHome, \"caches\").absoluteFile) && ",
     "false && ",
     unit_suite, "a downloaded library and the agent are not searched, a transformed artifact is"),
    ("the search for tags has no budget", QUERY_SCAN,
     "                read += jar.bytes\n                if (read > budget) return null\n",
     "                read += jar.bytes\n",
     unit_suite, "classes past the budget name every path, whether or not the jar was read before"),
    ("tags that could not be read name no path", TAGGED_CONTENT,
     "QueryScan.dependsOnGlobs(classes, budget) ?: return paths",
     "QueryScan.dependsOnGlobs(classes, budget) ?: return emptyList()",
     unit_suite, "tags that cannot be told name every path"),
    ("a tag completed at run time names no path", TAGGED_CONTENT,
     "PathGlob.problem(it) != null || it.any(Char::isISOControl) }) return paths",
     "PathGlob.problem(it) != null }) return paths",
     unit_suite, "tags that cannot be told name every path"),
    ("a jar rebuilt in place keeps the tags the daemon read from it", QUERY_SCAN,
     "\\u0000${stat.size()}\\u0000${stat.lastModifiedTime()}\\u0000${stat.fileKey()}",
     "",
     unit_suite, "a rebuilt jar is read again"),
    ("a second class loader's copy of the plugin takes the first one's build service for its own", BUILD_MEMO,
     "                .takeIf { BuildMemo::class.java.isInstance(anyOf(it)) }\n", "",
     functional_suite, "sibling projects that each load the plugin themselves both record"),
    ("yoriwakeExplain applies no pathIgnore", EXPLAIN_TASK,
     "                    values[SettingsCatalog.notReadByTests], declaration, declared, observing = false,",
     "                    values[SettingsCatalog.notReadByTests], null, declared, observing = false,",
     functional_suite, "a change to declared paths only runs nothing extra and names each path"),
    # The selecting run refuses when a path the build declares for the whole task changed; an
    # explanation handed no declaration predicts a narrowing the run never makes.
    ("yoriwakeExplain is handed no path the build declares for the task", EXPLAIN_TASK,
     "                    values[SettingsCatalog.notReadByTests], declaration, declared, observing = false,",
     "                    values[SettingsCatalog.notReadByTests], declaration, emptyList(), observing = false,",
     functional_suite, "yoriwakeExplain names a path the build declares for a task, as the run does"),
    # The defaults: documentation and CI configuration leave the change set with nothing set,
    # after the build's own entries, and only on the map's word and with no task input of the
    # test task's own under the root.
    ("pathIgnore has no defaults", PATH_IGNORE,
     '    val DEFAULTS = listOf(\n        ".github/", "docs/", "**/README*", "**/*.md", "**/*.adoc", "**/RELEASE-NOTES*", "**/RELEASE_NOTES*",\n'
     '        "**/*.mdx", "**/mkdocs.yml", "**/antora-playbook.yml", "**/api/**/*.api",\n    )',
     "    val DEFAULTS = emptyList<String>()",
     unit_suite, "the docs default is the top-level directory only"),
    # Another build's directory is left out only when nothing says this build includes, builds or
    # runs it, and documentation under src only where the directory below is no source set.
    ("an includeBuild leaves a nested build to the default", PATH_IGNORE,
     "            if ((included + declaration.buildLogicDirs + declaration.sourceDirs).any(::related)) return null",
     "            if (false) return null",
     unit_suite, "a nested build any includeBuild names, or holding a project or a source directory, stays a build file"),
    ("a nested build holding a project is left to the default", PATH_IGNORE,
     "            if (declaration.moduleDirs.any { it.isNotEmpty() && related(it) }) return null",
     "            if (false) return null",
     unit_suite, "a build under src, under buildSrc or inside a module is no nested build to leave out"),
    ("a fixture build under src is left to the default", PATH_IGNORE,
     '            if ("src" in segments || "buildSrc" in segments) return null',
     '            if ("buildSrc" in segments) return null',
     unit_suite, "a build under src, under buildSrc or inside a module is no nested build to leave out"),
    ("a nested build a test class names is left out", PATH_IGNORE,
     "                    in named -> protectedBy[path] = Protection.NAMED_IN_CLASSES",
     "                    in emptySet<String>() -> protectedBy[path] = Protection.NAMED_IN_CLASSES",
     unit_suite, "a nested build a test class names or the test task hands over keeps every file in it"),
    ("a nested build the test task hands over is left out", PATH_IGNORE,
     "                    in handedRoots -> protectedBy[path] = Protection.HANDED_TO_TESTS",
     "                    in emptySet<String>() -> protectedBy[path] = Protection.HANDED_TO_TESTS",
     unit_suite, "a nested build a test class names or the test task hands over keeps every file in it"),
    # A Node project beside the build is left out only when it is no project's, and kept when a
    # test may run a Node tool there or is handed its directory.
    ("a Node project holding a project is left to the default", PATH_IGNORE,
     "            return dir.takeIf { projects.none(::related) && builds.none(::related) }",
     "            return dir.takeIf { builds.none(::related) }",
     unit_suite, "a package json at the root, under src, at a module or holding one makes no Node project"),
    ("a Node project under src is left to the default", PATH_IGNORE,
     '            if (segments.any { it == "src" || it == "buildSrc" }) return null',
     '            if (segments.any { it == "buildSrc" }) return null',
     unit_suite, "a package json at the root, under src, at a module or holding one makes no Node project"),
    ("a Node project's src is kept as a source set", PATH_IGNORE,
     "        if (entry == NODE_PROJECT) return false",
     "        if (false) return false",
     unit_suite, "the files of a Node project beside the build are left out by default, its src too"),
    ("a Node project the test task hands over is left out", PATH_IGNORE,
     "                    root in handedRoots -> protectedBy[path] = Protection.HANDED_TO_TESTS",
     "                    false -> protectedBy[path] = Protection.HANDED_TO_TESTS",
     unit_suite, "a Node project handed to tests or run by a Node tool a test class names keeps every file"),
    ("a Node project a Node tool may run in is left out", PATH_IGNORE,
     "                    launcherNamed -> protectedBy[path] = Protection.NAMED_IN_CLASSES",
     "                    false -> protectedBy[path] = Protection.NAMED_IN_CLASSES",
     unit_suite, "a Node project handed to tests or run by a Node tool a test class names keeps every file"),
    ("a Node project is left out beside an included build of unknown name", PATH_IGNORE,
     "        val included = declaration.includedBuildDirs ?: return null\n        if (declaration.defaults.isEmpty()) return null",
     "        val included = declaration.includedBuildDirs.orEmpty()\n        if (declaration.defaults.isEmpty()) return null",
     unit_suite, "defaults off or an included build of unknown name turn the Node project off"),
    ("a strict build's Node project is left out when a class names node", PATH_IGNORE,
     '            val launchers = if (declaration.nodeStrict) NODE_LAUNCHERS + "node" else NODE_LAUNCHERS',
     "            val launchers = NODE_LAUNCHERS",
     unit_suite, "a class naming node keeps a Node project's files only when the build is strict about Node"),
    ("the selecting run ignores pathIgnoreNodeStrict", SELECTION_WIRING,
     "        nodeStrict = pathIgnoreNodeStrict(project),\n",
     "",
     functional_suite, "a test class naming node keeps a Node project's change only when the build is strict about Node"),
    ("explain ignores pathIgnoreNodeStrict", EXPLAIN_TASK,
     "            nodeStrict = pathIgnoreNodeStrict,\n",
     "",
     functional_suite, "a test class naming node keeps a Node project's change only when the build is strict about Node"),
    ("Maven reads no pathIgnoreNodeStrict", MAVEN_SELECTION,
     "            nodeStrict = ignore.nodeStrict,\n",
     "",
     maven_suite, "a test class naming node keeps a Node project's change only with pathIgnoreNodeStrict"),
    # testWrittenPathsUnread leaves out only what the map's own capture saw, git tracks nowhere, no
    # test JVM read and no source lies beside.
    ("an untracked file a test read is left out", PATH_IGNORE,
     "        untracked?.read.orEmpty().forEach { protectedBy.putIfAbsent(it, Protection.READ_AT_CAPTURE) }\n",
     "",
     unit_suite, "a file a test JVM read stays, by itself, above it, below it or as every file"),
    ("an untracked file the capture never saw is left out", UNTRACKED_UNREAD,
     "        val captured = candidates.filter { it in snapshot.entries && readByPath(rootDir, it) }",
     "        val captured = candidates.filter { readByPath(rootDir, it) }",
     unit_suite, "a file stays when the capture did not see it or git cannot answer for every base"),
    ("a tracked file the capture saw is left out as unread", UNTRACKED_UNREAD,
     "            !tree.tracks(path) && !holdsSources.getOrPut(name(path)) {",
     "            !holdsSources.getOrPut(name(path)) {",
     unit_suite, "a file git tracks in the index or at any base stays"),
    ("a file tracked at the capture commit alone is taken for untracked", FORCING_PATHS,
     "                bases.distinct().ifEmpty { listOf(null) }.forEach { base ->",
     "                bases.take(1).ifEmpty { listOf(null) }.forEach { base ->",
     unit_suite, "a file git tracks in the index or at any base stays"),
    ("an untracked file beside sources is left out", UNTRACKED_UNREAD,
     '                named in besideSources || (named.endsWith("/**") && ForcingPaths.holdsSourceRoot(File(rootDir, named.removeSuffix("/**"))))',
     "                false",
     unit_suite, "a source, an archive, a class file, a link, a directory or a file beside sources is never left out"),
    ("an archive the capture saw is left out as unread", UNTRACKED_UNREAD,
     '        if (path.endsWith("/") || ForcingPaths.isSource(path) || BY_CLASS_NAME.any(path::endsWith)) return false\n',
     "",
     unit_suite, "a source, an archive, a class file, a link, a directory or a file beside sources is never left out"),
    ("a file is left out as unread by a JVM that read every file", UNTRACKED_UNREAD,
     "        if (AgentContract.FIRST_TOUCH_ANY in reads) return paths\n",
     "",
     unit_suite, "a file a test JVM read stays, by itself, above it, below it or as every file"),
    ("an untracked file is held to no default's protections", PATH_IGNORE,
     "associateWith { UNTRACKED_UNREAD to true }",
     "associateWith { UNTRACKED_UNREAD to false }",
     unit_suite, "every protection of a default keeps the file"),
    ("an untracked dotenv file is left out", PATH_IGNORE,
     '            entry == UNTRACKED_UNREAD && (segments.last().startsWith(".env") || segments.last() == "local.properties") ->',
     "            false ->",
     unit_suite, "every protection of a default keeps the file"),
    ("untracked files are judged with testWrittenPathsUnread off", PATH_IGNORE,
     "        val untracked = if (!declaration.untrackedUnread) null else runCatching",
     "        val untracked = runCatching",
     unit_suite, "off, neither git nor the map is asked"),
    ("a left-out file git comes to track leaves the task up to date", SELECTION_WIRING,
     "        trackedKey,\n",
     "",
     functional_suite, "with testWrittenPathsUnread a log a test declares runs every test once git tracks it"),
    ("testWrittenPathsUnread is on by default", YORIWAKE_PLUGIN,
     "        testWrittenPathsUnread.convention(false)",
     "        testWrittenPathsUnread.convention(true)",
     unit_suite, "each extension property has the catalog's type and default"),
    ("testWrittenPathsUnread is not in the task key", SELECTION_WIRING,
     ', "untracked-unread".takeIf { declaration.untrackedUnread }',
     "",
     unit_suite, "each setting that keys the declared-path digest changes it"),
    ("the selecting run ignores testWrittenPathsUnread", SELECTION_WIRING,
     "        untrackedUnread = values[SettingsCatalog.testWrittenPathsUnread],\n",
     "",
     functional_suite, "with testWrittenPathsUnread a log the tests append to and never read runs only the changed class's tests"),
    ("explain ignores testWrittenPathsUnread", EXPLAIN_TASK,
     "            untrackedUnread = values[SettingsCatalog.testWrittenPathsUnread],\n",
     "",
     functional_suite, "with testWrittenPathsUnread a log the tests append to and never read runs only the changed class's tests"),
    ("Maven reads no testWrittenPathsUnread", MAVEN_SELECTION,
     "            untrackedUnread = ignore.untrackedUnread,\n",
     "",
     maven_suite, "with testWrittenPathsUnread a log another module's tests append to runs only the changed class's tests"),
    # looseSourcesUnread leaves out only a class source git tracks in no source set, which no script
    # names, and only where every JVM's reads are known.
    ("an untracked source in no source set is left out", LOOSE_SOURCES,
     "            tree.tracksBelowRoot(path) && ",
     "            ",
     unit_suite, "an untracked file stays, and one tracked in the index or at any base is left out, deleted or not"),
    ("a source tracked at the repository's top is taken for the build's own", FORCING_PATHS,
     '        fun tracksBelowRoot(path: String) = "$prefix$path" in files && !outside(path)',
     "        fun tracksBelowRoot(path: String) = tracks(path)",
     unit_suite, "below the repository's top, only the file tracked under the build's own directory counts"),
    ("a file under a source set's directory is taken for loose", LOOSE_SOURCES,
     "        return holder(path) !in unreported && roots()?.let { !it.hold(file) } == true\n",
     "        return holder(path) !in unreported\n",
     unit_suite, "a directory any source set of any project names holds no loose source"),
    ("a source directory reached through a link leaves its files loose", LOOSE_SOURCES,
     "                real(file)?.let { at -> sources?.let { !it.hold(at) } } == true\n",
     "                real(file) != null\n",
     unit_suite, "a source directory reached through a link keeps the files where they lie, and a link is never left out"),
    ("a file under a src directory no source set names is taken for loose", LOOSE_SOURCES,
     """ && "src" !in path.split('/').dropLast(1)""",
     "",
     unit_suite, "a file under a source directory or any src directory stays"),
    ("an Android project's file is taken for loose", PROJECT_FACTS,
     "                unreported += moduleDir\n",
     "",
     unit_suite, "an Android project's files are not loose, nor what it compiles from elsewhere"),
    ("a multiplatform project's file is taken for loose", PROJECT_FACTS,
     'candidate.extensions.findByName("android") != null || candidate.pluginManager.hasPlugin("org.jetbrains.kotlin.multiplatform")',
     'candidate.extensions.findByName("android") != null',
     functional_suite, "a source file beside a multiplatform project's source sets runs every test under looseSourcesUnread"),
    ("files are loose where a project's source directories cannot be told", LOOSE_SOURCE_FACTS,
     "sourceDirectories(it) ?: return null",
     "sourceDirectories(it).orEmpty()",
     unit_suite, "no file is loose where a project's source directories cannot be told"),
    ("a POM that cannot be read lets a loose source go", LOOSE_SOURCES,
     ".getOrNull() ?: return { true } }",
     ".getOrNull() ?: return { false } }",
     unit_suite, "on Maven a POM that names the file or cannot be read keeps it, and a source root does"),
    ("a link is taken for a loose source", LOOSE_SOURCES,
     " && !Files.isSymbolicLink(file.toPath())",
     "",
     unit_suite, "a source directory reached through a link keeps the files where they lie, and a link is never left out"),
    ("a file that is no class source is taken for loose", LOOSE_SOURCES,
     "SOURCE_SUFFIXES.any(path::endsWith) && ",
     "",
     unit_suite, "a tracked source of each language in no source set is left out, and a script or another file is not"),
    ("a loose source a build script names is left out", LOOSE_SOURCES,
     "                naming(path) -> PathIgnore.Protection.NAMED_IN_BUILD\n",
     "",
     unit_suite, "a file stays when a script names it or a directory above it"),
    ("a script that cannot be told lets a loose source go", LOOSE_SOURCES,
     "        } ?: return { true }\n",
     "        } ?: return { false }\n",
     unit_suite, "gradle properties and an applied script count, and a script that cannot be told keeps every file"),
    ("a loose source of an included build is left out", LOOSE_SOURCES,
     '                includedBuildDirs?.any { path.startsWith("$it/") } != false -> PathIgnore.Protection.BUILD_FILE\n',
     "",
     unit_suite, "a file of an included build stays, and every file when a settings file names one this cannot tell"),
    ("a loose source a JVM the agent cannot see may read is left out", PATH_IGNORE,
     "takeIf { it.isNotEmpty() && unobservedJvms() }",
     "takeIf { false }",
     unit_suite, "every protection of a default keeps the file"),
    ("a loose source notReadByTests lists opens a window", LOOSE_SOURCES,
     " || NotRead.declared(notReadByTests)(path)) return false",
     ") return false",
     unit_suite, "a file notReadByTests lists or an IDE keeps is left to that rule"),
    ("a loose source its own rule keeps is kept by the unreached module's too", SELECTION,
     "applied.notIgnored.filterNot(::looseSource).mapTo",
     "applied.notIgnored.mapTo",
     functional_suite, "a file of a module the tests do not reach, whose name the settings hold, runs nothing with the setting or without it"),
    ("a new loose source in a directory a test lists is left out", LOOSE_SOURCES,
     "                (path in new || ",
     "                (false || ",
     unit_suite, "a new file stays where a test JVM listed a directory above it, or its listings are unknown"),
    ("a loose source deleted from a directory a test lists is left out", LOOSE_SOURCES,
     "(path in new || !File(rootDir, path).exists())",
     "(path in new)",
     unit_suite, "a deleted file stays where a test JVM listed a directory above it, or its listings are unknown"),
    ("a listing in another letter case does not count for a loose source", LOOSE_SOURCES,
     "directoriesAbove(path).any { letterCase.fold(it) in dirs }", "directoriesAbove(path).any { it in dirs }",
     unit_suite, "a listing counts under another letter case where the file system ignores case"),
    ("a loose source a script reaches by a partial name is left out", LOOSE_SOURCES,
     "segment.lowercase() in words || patterns.any { it.matches(segment) } ||",
     "segment.lowercase() in words ||",
     unit_suite, "a file stays when a script reaches it by a partial name or lists the root"),
    ("looseSourcesUnread is on by default", YORIWAKE_PLUGIN,
     "        looseSourcesUnread.convention(false)",
     "        looseSourcesUnread.convention(true)",
     unit_suite, "each extension property has the catalog's type and default"),
    ("looseSourcesUnread is not in the task key", SELECTION_WIRING,
     '"loose-source".takeIf { declaration.looseSources != null }',
     '"loose-source".takeIf { false }',
     unit_suite, "each setting that keys the declared-path digest changes it"),
    ("a loose source taken out of git leaves the task up to date", SELECTION_WIRING,
     "    val trackedKey = if (ignore == null || !ignore.untrackedUnread && ignore.looseSources == null) null else",
     "    val trackedKey = if (ignore?.untrackedUnread != true) null else",
     functional_suite, "a second edit runs the task again, and a script taken out of git counts"),
    ("the selecting run ignores looseSourcesUnread", SELECTION_WIRING,
     "        looseSources = { if (values[SettingsCatalog.looseSourcesUnread]) looseSources(project, notReadByTests, buildMemo) else null },\n",
     "",
     functional_suite, "a changed script in no source set runs no test with the setting, and every test without it"),
    ("Maven reads no looseSourcesUnread", MAVEN_SELECTION,
     "            looseSources = looseSources(ignore, paths),\n",
     "",
     maven_suite, "with looseSourcesUnread a changed script in no source root runs nothing, unless a POM names its directory"),
    ("loadedClassesStrict keeps the loaded-class union", TEST_TASK_WIRING,
     "        val recording = settings.loaded && !strictUnion\n",
     "        val recording = settings.loaded\n",
     functional_suite, "a class no test JVM loads runs no test, and every test under loadedClassesStrict"),
    ("Maven's loadedClassesStrict keeps the loaded-class union", MAVEN_RECORDING,
     "    private val strictUnion = session.projects.associate { it.id to settingsOf(it)[SettingsCatalog.loadedClassesStrict] }\n",
     "    private val strictUnion = session.projects.associate { it.id to false }\n",
     maven_suite, "a class no test JVM loads runs no test, and every test under loadedClassesStrict"),
    ("normalizationStrict honours the runtime classpath normalization", SELECTION_WIRING,
     "    val normalization = if (values[SettingsCatalog.normalizationStrict]) null else when (val read = RuntimeNormalization.read(project)) {\n",
     "    val normalization = when (val read = RuntimeNormalization.read(project)) {\n",
     functional_suite, "under normalizationStrict a generated resource the normalization ignores runs the test that reads it"),
    ("a path that led out of the root keeps its first answer", RESOURCE_READS,
     "            if (below.equals(resolvedBelow) && settled) {\n",
     "            if (settled) {\n",
     agent_suite, "a file read through a link that led out of the root before is kept"),
    ("a path that was a plain file keeps its answer once links are made", RESOURCE_READS,
     "        List<String> known = settled ? rootChecked.get(absolute) : null;\n",
     "        List<String> known = rootChecked.get(absolute);\n",
     agent_suite, "a file read through a link that took a plain file's place is kept"),
    ("paths are remembered where the links made go unseen", TOUCH_RECORDER,
     "            reads.relocated();\n        }\n    }\n",
     "        }\n    }\n",
     agent_suite, "without the listing hooks no path is remembered, since a link goes unseen"),
    ("a file looked for in vain through a link is kept by its own name alone", RESOURCE_READS,
     "                places.addAll(missing(Paths.get(absolute)));\n",
     "",
     agent_suite, "a file looked for in vain through a link is kept where the link leads too"),
    ("a file read where the file system resolves nothing is lost", RESOURCE_READS,
     "                if (below(climbed(absolute), prefixes) != null) {\n",
     "                if (false) {\n",
     agent_suite, "a file is kept by its name where the file system refuses to resolve it"),
    ("a directory listed where the file system resolves nothing is lost", RESOURCE_READS,
     "            return byName == null ? java.util.Collections.<String>emptyList() : java.util.Collections.singletonList(inRoot(byName));\n",
     "            return java.util.Collections.<String>emptyList();\n",
     agent_suite, "a file is kept by its name where the file system refuses to resolve it"),
    ("a class file read through a link named as another class is no read of it", RESOURCE_READS,
     "            if (!form.equals(absolute)) {\n",
     "            if (false) {\n",
     agent_suite, "a class file read through a link named as another class is a read of both"),
    ("a class file read through a link named otherwise is no read of the class", RESOURCE_READS,
     "            if (!named && isClassOrSource(form)) {\n",
     "            if (false) {\n",
     agent_suite, "a class file read through a link under another name is a read of the class"),
    ("nativeReviewedStrict still reads the reviewed list", TOUCH_RECORDER,
     "            String[] entry = caller != null && !reviewedStrict ? ReviewedLibraries.entry(caller.getName(), file) : null;\n",
     "            String[] entry = caller != null ? ReviewedLibraries.entry(caller.getName(), file) : null;\n",
     functional_suite, "under nativeReviewedStrict a reviewed native library selects every later test in its JVM"),
    ("Maven passes no nativeReviewedStrict", MAVEN_RECORDING,
     "            if (settingsOf(project)[SettingsCatalog.nativeReviewedStrict]) setProperty(AgentContract.NATIVE_REVIEWED_STRICT_PROPERTY, \"true\")\n",
     "",
     maven_suite, "a reviewed native library narrows, and under nativeReviewedStrict selects every later test in its JVM"),
    ("a File's existence asked for is not seen under attributeReadsStrict", READ_HOOKS,
     "        {\"java/io/File\", \"exists\", \"()Z\", \"0\"},\n",
     "",
     agent_suite, "each query of a file's attributes is a read under its test when asked for, and none the JDK makes itself"),
    ("a file's size asked for through Files is not seen under attributeReadsStrict", READ_HOOKS,
     "        {\"java/nio/file/Files\", \"size\", \"(Ljava/nio/file/Path;)J\", \"0\"},\n",
     "",
     agent_suite, "every query File and Files offer of a file's attributes is hooked, or named with why not"),
    ("a query of the file system provider itself is not seen under attributeReadsStrict", READ_HOOKS,
     "                addProviderAttributes(readHooks);\n",
     "",
     agent_suite, "each query of a file's attributes is a read under its test when asked for, and none the JDK makes itself"),
    ("a queried path keeps its answer once a link takes its place", RESOURCE_READS,
     "            boolean keeps = settled && recorder.planStarted;\n",
     "            boolean keeps = recorder.planStarted;\n",
     agent_suite, "a path queried in discovery is a read again once the plan started, and through a link made since"),
    ("a path queried in discovery is kept from the plan's tests", RESOURCE_READS,
     "            boolean keeps = settled && recorder.planStarted;\n",
     "            boolean keeps = settled;\n",
     agent_suite, "a path queried in discovery is a read again once the plan started, and through a link made since"),
    ("Gradle passes no attributeReadsStrict", TEST_TASK_WIRING,
     "        if (values[SettingsCatalog.attributeReadsStrict]) test.systemProperty(ATTRIBUTE_READS_STRICT_PROPERTY, \"true\")\n",
     "",
     functional_suite, "a test that only asks a class file's size runs when the class changes under attributeReadsStrict alone"),
    ("Maven passes no attributeReadsStrict", MAVEN_RECORDING,
     "            if (settingsOf(project)[SettingsCatalog.attributeReadsStrict]) setProperty(AgentContract.ATTRIBUTE_READS_STRICT_PROPERTY, \"true\")\n",
     "",
     maven_suite, "a test that only asks a class file's size runs when the class changes under attributeReadsStrict alone"),
    ("a map does not say it was recorded without a setting that records more", TEST_TASK_WIRING,
     "            StrictCapture.components(StrictCapture.names(test.systemProperties)),\n",
     "            emptyMap(),\n",
     functional_suite, "a map recorded without attributeReadsStrict runs every test once, and one recorded with it narrows"),
    ("a Maven map does not say it was recorded without a setting that records more", MAVEN_RECORDING,
     "            return view.copy(plain = view.plain + capture) to rules\n",
     "            return view to rules\n",
     maven_suite, "a test that only asks a class file's size runs when the class changes under attributeReadsStrict alone"),
    ("a strict setting a map lacks is compared as nothing", ENVIRONMENT_FINGERPRINT,
     "                    component.startsWith(STRICT) -> component in current.plain\n",
     "                    component.startsWith(STRICT) -> false\n",
     unit_suite, "a map recorded without a setting that records more is no match for a run with it, and a run without it compares nothing of it"),
    ("editedTestClassStrict keeps the edited test class exemption", SELECTION,
     "    val exemptTestClasses = if (editedTestClassStrict) mutableSetOf() else testClasses.filterTo(mutableSetOf()) { prefix ->\n",
     "    val exemptTestClasses = testClasses.filterTo(mutableSetOf()) { prefix ->\n",
     functional_suite, "under editedTestClassStrict an edit to a test class nothing else names selects every test of its JVM"),
    ("a JDK loader member made accessible is not seen", READ_HOOKS,
     "        {\"java/lang/reflect/AccessibleObject\", \"checkCanSetAccessible\", \"(Ljava/lang/Class;Ljava/lang/Class;Z)Z\", \"g0,1,2\"},\n",
     "",
     agent_suite, "being let into the JDK's loading internals is recorded under its test, and touches every class when asked to"),
    ("a private lookup in the JDK's loader package is not seen", READ_HOOKS,
     "        {\"java/lang/invoke/MethodHandles\", \"privateLookupIn\",\n            \"(Ljava/lang/Class;Ljava/lang/invoke/MethodHandles$Lookup;)Ljava/lang/invoke/MethodHandles$Lookup;\", \"g0,1\"},\n",
     "",
     agent_suite, "being let into the JDK's loading internals is recorded under its test, and touches every class when asked to"),
    ("a class a lookup defines into the JDK is not seen", READ_HOOKS,
     "        {\"java/lang/invoke/MethodHandles$Lookup\", \"defineClass\", \"([B)Ljava/lang/Class;\", \"g0,1\"},\n",
     "",
     agent_suite, "being let into the JDK's loading internals is recorded under its test, and touches every class when asked to"),
    ("a class the platform loader is made to define is not seen", TOUCH_RECORDER,
     "                if (redefined == null && loader != null && loader == platform) {\n",
     "                if (false) {\n",
     agent_suite, "being let into the JDK's loading internals is recorded under its test, and touches every class when asked to"),
    ("jdkInternalsStrict only records the reach", TOUCH_RECORDER,
     "        if (internalsStrict) {\n",
     "        if (false) {\n",
     agent_suite, "being let into the JDK's loading internals is recorded under its test, and touches every class when asked to"),
    ("a map recorded without jdkInternalsStrict is trusted under it", STRICT_CAPTURE,
     "        SettingsCatalog.jdkInternalsStrict,\n",
     "",
     unit_suite, "a map recorded without a setting that records more is no match for a run with it, and a run without it compares nothing of it"),
    ("Gradle passes no jdkInternalsStrict", TEST_TASK_WIRING,
     "        if (values[SettingsCatalog.jdkInternalsStrict]) test.systemProperty(JDK_INTERNALS_STRICT_PROPERTY, \"true\")\n",
     "",
     functional_suite, "a test class reached through the JDK's own lookup by reflection runs its test under jdkInternalsStrict alone, and the doctor offers it"),
    ("Maven passes no jdkInternalsStrict", MAVEN_RECORDING,
     "            if (settingsOf(project)[SettingsCatalog.jdkInternalsStrict]) setProperty(AgentContract.JDK_INTERNALS_STRICT_PROPERTY, \"true\")\n",
     "",
     maven_suite, "a test let into the JDK's class lookup runs when a class changes under jdkInternalsStrict alone"),
    ("otherModulesStrict still leaves other modules' files out", SELECTION,
     "    val present = if (otherModulesStrict) emptySet() else modulesOnClasspath(facts)\n",
     "    val present = modulesOnClasspath(facts)\n",
     maven_suite, "under otherModulesStrict a change in a module this execution cannot see runs its tests"),
    ("otherModulesStrict still leaves another module's unloadable classes out", SELECTION,
     "        restriction.kept, facts.moduleDirs, if (otherModulesStrict) emptySet() else runtimeModules(facts) - facts.ownPath,\n",
     "        restriction.kept, facts.moduleDirs, runtimeModules(facts) - facts.ownPath,\n",
     functional_suite, "under otherModulesStrict another module's changed test class counts for a task that cannot load it"),
    ("ideStateStrict changes nothing", SELECTING_STEP,
     "        val isIdeState = NotRead.ideStateFilter(inputs.ideStateStrict) {\n",
     "        val isIdeState = NotRead.ideStateFilter(false) {\n",
     functional_suite, "a committed IDE file a test reads is no change, and one like any other under ideStateStrict"),
    ("the test task's key leaves out ideStateStrict", SELECTION_WIRING,
     "        if (ideStateStrict) \":ide-state-strict:\" + ideStateDigest(project, paths, listOfNotNull(against, stamp), buildMemo) else null,\n",
     "",
     functional_suite, "under ideStateStrict the test task runs again for the setting, a second edit and a file git starts to track"),
    ("the ideStateStrict digest leaves out which files git tracks", SELECTION_WIRING,
     "            digest.update(if (path in tracked) 1 else 0)\n",
     "",
     unit_suite, "an IDE file's name and whether git tracks it change the ideStateStrict digest"),
    ("a file a base tracked counts as untracked under ideStateStrict", CHANGE_DETECTION,
     "left - (trackedPaths(git, projectDir, base) ?: return null).toSet()",
     "left",
     unit_suite, "a file a base tracked is not untracked once it leaves the index, and git failing says nothing"),
    ("a recording names a restored IDE file with ideStateStrict off", WORKING_TREE,
     "        val stats = if (ideStateStrict) tracked else tracked.filterKeys { !NotRead.isIdeState(it) }\n",
     "        val stats = tracked\n",
     unit_suite, "a tracked IDE file rewritten and restored during a capture is unknown only under ideStateStrict"),
    ("explain passes no ideStateStrict", EXPLAIN_TASK,
     "                    ideStateStrict = values[SettingsCatalog.ideStateStrict],\n",
     "                    ideStateStrict = false,\n",
     functional_suite, "a committed IDE file a test reads is no change, and one like any other under ideStateStrict"),
    ("the stale check leaves a tracked IDE file out under ideStateStrict", SELECTION_WIRING,
     "(!ideStateStrict && NotRead.isIdeState(path))",
     "NotRead.isIdeState(path)",
     functional_suite, "a committed IDE file edited after configuration is a stale change set only under ideStateStrict"),
    ("Maven passes no ideStateStrict", MAVEN_SELECTION,
     "                ideStateStrict = module[SettingsCatalog.ideStateStrict],\n",
     "                ideStateStrict = false,\n",
     maven_suite, "a committed IDE file a test reads is no change, and one like any other under ideStateStrict"),
    ("a capture does not see a tracked IDE file rewritten and restored", WORKING_TREE,
     "        val isBuildState = buildState(rootDir, excluded, withIdeState = false)\n",
     "        val isBuildState = buildState(rootDir, excluded)\n",
     unit_suite, "a tracked IDE file rewritten and restored during a capture is unknown only under ideStateStrict"),
    ("lineEndingsStrict changes nothing", TRACKED_TEXT,
     "        if (byBytes || !hasCrlf(bytes)) return null\n",
     "        if (!hasCrlf(bytes)) return null\n",
     unit_suite, "compared by bytes, a copy git converted keeps its bytes digest and git is not asked"),
    ("a recording passes no lineEndingsStrict", TEST_TASK_WIRING,
     "                    classpath.files, buildDirs, rootDir, homes, text = TrackedText(rootDir, byBytes = lineEndingsStrict),\n",
     "                    classpath.files, buildDirs, rootDir, homes, text = TrackedText(rootDir),\n",
     functional_suite, "under lineEndingsStrict a map from a checkout with other line endings runs the test that reads the resource"),
    ("a selecting run passes no lineEndingsStrict", SELECTION_WIRING,
     "                text = TrackedText(rootDir, byBytes = lineEndingsStrict), dependencies = dependencies,\n",
     "                text = TrackedText(rootDir), dependencies = dependencies,\n",
     functional_suite, "under lineEndingsStrict a map from a checkout with the same line endings selects as without it"),
    ("a strict run trusts a map recorded without lineEndingsStrict", SELECTION,
     "    if (text.byBytes && ClasspathFiles.BY_BYTES !in recorded) {\n",
     "    if (false) {\n",
     functional_suite, "under lineEndingsStrict a map recorded without it runs every test, though its digests match"),
    ("a strict digest table does not say so", CLASSPATH_FILES,
     "        if (text.byBytes) digests[BY_BYTES] = \"true\"\n",
     "",
     unit_suite, "a stamp taken by bytes never equals one that leaves line endings out, even of the same bytes"),
    ("a selecting run hands the last look no lineEndingsStrict", SELECTION_WIRING,
     "                stamped = stampedFiles, normalization = normalization, lineEndingsStrict = lineEndingsStrict,\n",
     "                stamped = stampedFiles, normalization = normalization,\n",
     functional_suite, "under lineEndingsStrict a map from a checkout with the same line endings selects as without it"),
    ("a complement hands the last look no lineEndingsStrict", SELECTION_WIRING,
     "                            lineEndingsStrict = lineEndingsStrict,\n",
     "",
     functional_suite, "under lineEndingsStrict a record from a checkout with other line endings leaves nothing out, one's own does"),
    ("the doctor forgets the project's own jar", DOCTOR_TASK,
     "if (\"test-fixtures\" in entry.name) \"testFixtures\" else \"main\"",
     "if (\"test-fixtures\" in entry.name) \"testFixtures\" else null",
     unit_suite, "the resource directories are those whose files the classpath holds, as processed or in a jar"),
    ("Maven explain passes no lineEndingsStrict", MAVEN_SELECTION,
     "        text: TrackedText = TrackedText(root, byBytes = module[SettingsCatalog.lineEndingsStrict]),\n",
     "        text: TrackedText = TrackedText(root),\n",
     maven_suite, "a map from an autocrlf checkout runs the test that reads a converted resource only under lineEndingsStrict"),
    ("the last look forgets lineEndingsStrict", LAST_LOOK,
     "        fun text() = TrackedText(rootDir, byBytes = lineEndingsStrict)\n",
     "        fun text() = TrackedText(rootDir)\n",
     unit_suite, "the last look digests a copy git converted as the comparing action did, under lineEndingsStrict or not"),
    ("explain passes no lineEndingsStrict", EXPLAIN_TASK,
     "                    text = TrackedText(rootDir, byBytes = values[SettingsCatalog.lineEndingsStrict]),\n",
     "                    text = TrackedText(rootDir),\n",
     functional_suite, "under lineEndingsStrict a map from a checkout with the same line endings selects as without it"),
    ("a selection record's stamp passes no lineEndingsStrict", TEST_TASK_WIRING,
     "                test.classpath.files, rootDir, gradleUserHome, TrackedText(rootDir, byBytes = lineEndingsStrict),\n",
     "                test.classpath.files, rootDir, gradleUserHome, TrackedText(rootDir),\n",
     functional_suite, "under lineEndingsStrict a record from a checkout with other line endings leaves nothing out, one's own does"),
    ("a recording stays up to date when lineEndingsStrict is turned on", TEST_TASK_WIRING,
     "        if (lineEndingsStrict) test.inputs.property(\"yoriwake.lineEndingsStrict\", true)\n",
     "",
     functional_suite, "turning lineEndingsStrict on runs an up-to-date recording again"),
    ("Maven passes no lineEndingsStrict", MAVEN_RECORDING,
     "        val text = TrackedText(root, byBytes = settingsOf(project)[SettingsCatalog.lineEndingsStrict])\n",
     "        val text = TrackedText(root)\n",
     maven_suite, "a map from an autocrlf checkout runs the test that reads a converted resource only under lineEndingsStrict"),
    ("the doctor lists the text .gitattributes pins", DOCTOR_GAPS,
     "workingTree in CRLF_HERE && !pinned &&",
     "workingTree in CRLF_HERE &&",
     unit_suite, "the text git converts here is listed under the resource roots only, and none it pins or a build wrote"),
    # A Java agent of the build's own can rewrite JDK methods unseen: under javaAgentStrict a run
    # that starts with one, or whose map was not recorded under the setting, runs everything.
    ("an agent in the test JVM's environment is not looked for", START_OPTIONS,
     "        return variable(\"JAVA_TOOL_OPTIONS\") +\n",
     "        return emptyList<Option>() +\n",
     functional_suite, "under javaAgentStrict a run whose test JVM starts with a Java agent runs every test, however it is attached"),
    ("the last look ignores a Java agent", LAST_LOOK,
     "            strict.refusal(agents, wrapped)\n",
     "            strict.refusal(agents, wrapped).takeIf { false }\n",
     functional_suite, "under javaAgentStrict a run whose test JVM starts with a Java agent runs every test, however it is attached"),
    ("an agent a doFirst attaches to a recording is not in its map", LAST_LOOK,
     "            runCatching { EnvironmentFingerprint.amendPending(recordsInto, strict.components(agents, wrapped)) }\n",
     "            runCatching { Unit }\n",
     functional_suite, "under javaAgentStrict a map recorded without it, or with an agent attached, runs every test once"),
    ("a strict setting is compared with a map that says nothing of it as absent", ENVIRONMENT_FINGERPRINT,
     "                    component.startsWith(STRICT) -> component in current.plain\n",
     "                    component.startsWith(STRICT) -> false\n",
     unit_suite, "a map recorded without a strict setting is no match for a run with it, and a run without it compares nothing of it"),
    ("a run without a strict setting compares what a map says of it", ENVIRONMENT_FINGERPRINT,
     "                    component.startsWith(STRICT) -> component in current.plain\n",
     "                    component.startsWith(STRICT) -> true\n",
     unit_suite, "a map recorded without a strict setting is no match for a run with it, and a run without it compares nothing of it"),
    ("a complement refused for how its test JVM starts says it left tests out", SELECTION_RECORD,
     "            RefusalKind.LISTENERS_DEACTIVATED.token, RefusalKind.WRAPPED_TASK_ACTIONS.token,\n",
     "",
     unit_suite, "a complement run its start or its task made run every test says so"),
    ("a Maven complement ignores how its fork starts", MAVEN_SELECTION,
     "        val unusable = unseenStart ?: when {\n",
     "        val unusable = when {\n",
     maven_suite, "under javaAgentStrict a fork that starts with a Java agent runs every test, and still records"),
    ("the listener switch is not read from junit-platform.properties", LISTENER_SWITCH,
     "        if (file == null) {\n",
     "        if (true) {\n",
     agent_suite, "a system property is read before the configuration file, and either is named"),
    ("a selecting run compares nothing of its strict settings", SELECTION_WIRING,
     "environmentView(test, strict = strictStart), rules, observing,",
     "environmentView(test), rules, observing,",
     functional_suite, "under javaAgentStrict a map recorded without it, or with an agent attached, runs every test once"),
    ("explain ignores a Java agent", EXPLAIN_TASK,
     "        strictStartKind.orNull?.let { it to strictStartReason.get() }?.let { (kind, reason) ->\n",
     "        strictStartKind.orNull?.takeIf { false }?.let { it to strictStartReason.get() }?.let { (kind, reason) ->\n",
     functional_suite, "under javaAgentStrict a run whose test JVM starts with a Java agent runs every test, however it is attached"),
    ("Maven looks for no Java agent", MAVEN_RECORDING,
     "                ?.refusal(fork.agents(project, configuration, hostArguments, classpath).foreign),\n",
     "                ?.refusal(emptyList()),\n",
     maven_suite, "under javaAgentStrict a fork that starts with a Java agent runs every test, and still records"),
    # A reviewed agent is told by its published name, its version and the class it starts together.
    # Each check left out trusts an agent nobody looked at.
    ("a reviewed agent is told by its jar's name alone", JAVA_AGENTS,
     "        if (premainClass != agent.premainClass) return false\n",
     "        if (premainClass == null) return false\n",
     unit_suite, "an agent only its name or only its manifest tells is unknown, as is a release nobody reviewed"),
    ("any release of a reviewed agent is trusted", JAVA_AGENTS,
     ".removePrefix(\"$artifact-\").removeSuffix(\".jar\") in versions\n",
     ".isNotEmpty()\n",
     unit_suite, "an agent only its name or only its manifest tells is unknown, as is a release nobody reviewed"),
    ("a reviewed agent is trusted whatever a property has it rewrite", JAVA_AGENTS,
     "        if (agent.unless != null && options.any { it.text.substringBefore('=') == \"-D${agent.unless}\" }) return false\n",
     "",
     unit_suite, "Mockito's agent counts where a property has it rewrite static initializers"),
    ("a relative agent path is looked up from the daemon's directory", JAVA_AGENTS,
     "        if (!jar.isAbsolute) return false\n",
     "",
     unit_suite, "a reviewed agent given by a relative path counts, as the test JVM resolves it from its own directory"),
    ("a copy of a reviewed agent's class on the test classpath is not looked for", JAVA_AGENTS,
     "        return agent.boot || runCatching {",
     "        return true || runCatching {",
     unit_suite, "a reviewed agent counts where the test classpath holds another copy of the class it starts"),
    ("explain lists the test classpath for a reviewed agent before the build made it", TEST_TASK_WIRING,
     "{ checkNotNull(earlyFiles(test.classpath)).files }",
     "{ test.classpath.files }",
     functional_suite, "nothing asks for a module's jar before the build made it, whatever the run"),
    ("a map does not say which reviewed agents it was recorded with", STRICT_START,
     "mapOf(EnvironmentFingerprint.REVIEWED_AGENTS to found(reviewed))",
     "mapOf(EnvironmentFingerprint.REVIEWED_AGENTS to found(emptyList()))",
     unit_suite, "a recording says which reviewed agents it started with, and an agent without a jar is named so"),
    # A launcher started while another discovers, or with yoriwake's listener switched off, looks like
    # the outer one: under nestedLauncherStrict the first is never filtered and the second selects nothing.
    ("the discovery listener counts no discovery", PLATFORM_EVENTS,
     "        DISCOVERING.incrementAndGet();\n",
     "        DISCOVERING.get();\n",
     functional_suite, "under nestedLauncherStrict a launcher an engine starts while it discovers runs every test it discovers"),
    ("a filter made early filters a launcher that runs nested", SELECTION_FILTER,
     "                if (now == PlatformEvents.Place.NESTED) {\n",
     "                if (false) {\n",
     agent_suite, "under nestedLauncherStrict a filter made early includes everything once its launcher runs nested"),
    ("a strict run stays up to date when an agent arrives in the environment", TEST_TASK_WIRING,
     "        test.outputs.upToDateWhen { !stale(it as Test) }\n",
     "",
     functional_suite, "under javaAgentStrict a complement run is not up to date once an agent arrives in the environment"),
    ("a launcher started during discovery records its tests as the task's", PLATFORM_EVENTS,
     "        if (nestedInDiscovery()) {\n",
     "        if (false) {\n",
     agent_suite, "under nestedLauncherStrict a plan started while a launcher discovers is nested, and nothing is taken of it"),
    ("a switched-off listener refuses nothing", SELECTION_FILTER,
     "                refuseWithoutListeners(now);\n",
     "",
     agent_suite, "under nestedLauncherStrict a filter whose run has no listener includes everything, saying why"),
    ("the Platform's listener patterns are read as whole names", LISTENER_SWITCH,
     ".replace(\"*\", \".+\");",
     ";",
     agent_suite, "patterns match the listener as the Platform matches them"),
    ("Gradle passes no nestedLauncherStrict", TEST_TASK_WIRING,
     "        if (strictStart.nestedLauncher) test.systemProperty(AgentContract.NESTED_LAUNCHER_STRICT_PROPERTY, \"true\")\n",
     "",
     functional_suite, "under nestedLauncherStrict a run whose listeners are switched off runs every test"),
    ("Maven passes no nestedLauncherStrict", MAVEN_RECORDING,
     "            if (settingsOf(project)[SettingsCatalog.nestedLauncherStrict]) setProperty(AgentContract.NESTED_LAUNCHER_STRICT_PROPERTY, \"true\")\n",
     "",
     maven_suite, "under nestedLauncherStrict a fork whose listeners are switched off runs every test"),
    # A build that wraps every action hides what runs after the last look.
    ("a build that wraps the test task's actions still selects under wrappedActionsStrict", LAST_LOOK,
     "        fun isWrapped(names: List<String?>): Boolean = \"Execute $NAME\" !in names\n",
     "        fun isWrapped(names: List<String?>): Boolean = false\n",
     functional_suite, "under wrappedActionsStrict a run whose build wraps the test task's actions runs every test"),
    # A file under a build directory a test opens by path is in no classpath row: under
    # buildOutputStrict the recording digests it once the tests ran, and a changed one runs its readers.
    ("a file the tests wrote is digested as if they had read what it holds now", READ_BY_PATH,
     "                changed >= since -> WRITTEN\n",
     "",
     unit_suite, "a file written while the tests ran is named for its readers on every run, unless stampedFiles lists it"),
    ("a secret file under a build directory leaves a digest anybody can recompute", READ_BY_PATH,
     "                hides(path.substringBefore(\"!/\")) -> HIDDEN\n",
     "",
     unit_suite, "a file named as secret leaves no digest, and its readers run on every run"),
    ("a file behind a link that leads nowhere yet is placed at the link", REAL_PLACE,
     "        if (links == 0 || !Files.isSymbolicLink(there)) return path.normalize()\n",
     "        if (links >= 0) return path.normalize()\n",
     unit_suite, "a link that leads nowhere yet is followed, and one that leads to itself is left"),
    ("a link under a build directory hides that it leads to a secret file", VALUE_DIGESTS,
     "            val names = TestInputs.namesOf(root, path)\n",
     "            val names = listOf(path)\n",
     unit_suite, "a file read through a link is hidden when the file it leads to is named as secret"),
    ("a selecting run is up to date after a file its tests read got other line endings", TEST_TASK_WIRING,
     "        test.outputs.upToDateWhen { !differs() }\n",
     "",
     functional_suite, "under lineEndingsStrict a file rewritten with other line endings leaves no selecting run up to date"),
    ("a file copied in with an old time passes for one the tests read", READ_BY_PATH,
     "        return maxOf(modified, changed)\n",
     "        return minOf(modified, changed)\n",
     unit_suite, "a file copied in with an old time while the tests ran is written, where the file system keeps the change's own time"),
    ("a run under buildOutputStrict trusts a map recorded without it", SELECTION,
     "    if (buildOutputStrict && readByPath == null) {\n",
     "    if (false) {\n",
     unit_suite, "without the setting the rows count for nothing, and with it a map without them runs everything"),
    ("a run without buildOutputStrict compares what a map recorded under it", SELECTION,
     "    val byPath = readByPath?.takeIf { buildOutputStrict }?.digests.orEmpty()\n",
     "    val byPath = readByPath?.digests.orEmpty()\n",
     unit_suite, "without the setting the rows count for nothing, and with it a map without them runs everything"),
    ("what Surefire hands its fork counts as a file a test read", READ_BY_PATH,
     " && !FORK_FILES.containsMatchIn(path) &&",
     " &&",
     unit_suite, "the files Surefire hands each fork and JaCoCo's agent are no read of a test's"),
    ("JaCoCo's agent under the build directory counts as a file a test read", READ_BY_PATH,
     "                !JavaAgents.trusted(File(path)) &&\n",
     "",
     unit_suite, "the files Surefire hands each fork and JaCoCo's agent are no read of a test's"),
    ("a jar of the classpath read whole counts as read by path", READ_BY_PATH,
     " && path !in jars &&",
     " &&",
     unit_suite, "a jar on the classpath read whole is the classpath's, known by its rows alone"),
    ("the last look leaves out the files read by path", LAST_LOOK,
     "            return walk.plus(ReadByPath.again(compared.digests, compared.rootDir, text))\n",
     "            return walk.plus(compared.digests.filterKeys { it.startsWith(\"read-by-path:\") })\n",
     unit_suite, "a file read by path rewritten since it was compared forces, unless it is stamped or still absent"),
    ("a complement ignores what its record says of the files read by path", SELECTION_RECORD,
     "                ?: readByPath?.let {",
     "                ?: null?.let {",
     unit_suite, "a complement compares the files its record names, whatever map it has, and none without the setting"),
    ("a Gradle recording under buildOutputStrict keeps no file read by path", TEST_TASK_WIRING,
     "if (buildOutputStrict) ReadByPath.started(walk.digests, mapDir, buildDirs) else walk.digests",
     "walk.digests",
     functional_suite, "under buildOutputStrict a changed file a test reads by path runs that test, and without it does not"),
    ("the readers of a file the tests wrote are not run", SELECTING_STEP,
     "            .let { if (writtenByTests.isEmpty()) it else",
     "            .let { if (true) it else",
     functional_suite, "under buildOutputStrict the test that reads what it wrote under the build directory always runs, named"),
    ("a test task whose tests read a changed file by path stays up to date", TEST_TASK_WIRING,
     "        test.outputs.upToDateWhen { ReadByPath.upToDate(mapDir, rootDir, TrackedText(rootDir, byBytes = lineEndingsStrict), stampedFiles, narrows) }\n",
     "",
     functional_suite, "under buildOutputStrict a test task whose tests read a changed file by path is not up to date"),
    ("the build cache serves a result found with another file read by path", TEST_TASK_WIRING,
     "            !ReadByPath.cacheable(mapDir)\n",
     "            false\n",
     functional_suite, "under buildOutputStrict the build cache holds no result of a task whose tests read a file by path"),
    ("a Gradle complement ignores the files read by path", TEST_TASK_WIRING,
     "            readByPath = readsOf?.let {",
     "            readByPath = readsOf?.takeIf { false }?.let {",
     functional_suite, "under buildOutputStrict a complement leaves a test out only while the file it read holds what it did"),
    ("a selection record holds a digest of a file named as secret since the recording", READ_BY_PATH,
     "            if (recorded == null && digest != ABSENT && hides(path.substringBefore(\"!/\"))) HIDDEN else digest\n",
     "            digest\n",
     unit_suite, "a file named as secret since the recording leaves no digest in a selection record, and a complement leaves nothing out"),
    ("a selection record leaves out a file named as secret since the recording", READ_BY_PATH,
     "        return (listOf(STAMP) + now.toSortedMap().map",
     "        return (listOf(STAMP) + now.filterValues { it != HIDDEN }.toSortedMap().map",
     unit_suite, "a file named as secret since the recording leaves no digest in a selection record, and a complement leaves nothing out"),
    ("a selecting run is up to date on a record that holds a digest of a secret file", TEST_TASK_WIRING,
     "                !ReadByPath.recordTells(mapDir) { path -> secret.hidesRead(rootDir, path) }\n",
     "                true\n",
     functional_suite, "under buildOutputStrict the selection record holds no digest of a file named as secret since the recording"),
    ("a Gradle selection record asks nothing whether a file is secret", TEST_TASK_WIRING,
     "recorded) { protection.hidesRead(rootDir, it) }\n",
     "recorded) { protection.hidesRead(rootDir, it) && false }\n",
     functional_suite, "under buildOutputStrict the selection record holds no digest of a file named as secret since the recording"),
    ("a Maven selection record asks nothing whether a file is secret", MAVEN_RECORDING,
     "recorded) { path -> protection.hidesRead(root, path) }\n",
     "recorded) { path -> protection.hidesRead(root, path) && false }\n",
     maven_suite, "under buildOutputStrict a changed file a test reads by path under target runs that test, and without it does not"),
    ("a Maven recording under buildOutputStrict keeps no file read by path", MAVEN_RECORDING,
     "if (strict) ReadByPath.started(walk.digests, mapDir, buildDirs) else walk.digests",
     "walk.digests",
     maven_suite, "under buildOutputStrict a changed file a test reads by path under target runs that test, and without it does not"),
    ("the doctor offers buildOutputStrict on no evidence", DOCTOR_GAPS,
     "        return if (files.isEmpty()) null else Evidence(\n            \"a test JVM of this task read a file under a build directory",
     "        return if (false) null else Evidence(\n            \"a test JVM of this task read a file under a build directory",
     unit_suite, "a file under a build directory a test read by path is offered buildOutputStrict, and only until it is set"),
    ("a read through an alias of an inner directory is dropped under aliasReadsStrict", RESOURCE_READS,
     "        List<String> all = withInnerPlace(absolute, forms, prefixes);\n",
     "        List<String> all = forms;\n",
     agent_suite, "a file read through an alias of a directory inside the root is kept under the root's own path"),
    ("where file keys are missing every directory is compared", INNER_ALIASES,
     "dir.getParent() == null ? compared(dir) : Optional.empty();",
     "compared(dir);",
     agent_suite, "where the platform gives no keys only the root of a path is compared"),
    ("a missing list of inner directories leaves the reads known", TOUCH_RECORDER,
     "            return \"the project's directories could not be read for aliasReadsStrict: \" + e;\n",
     "            return null;\n",
     agent_suite, "the directories the host lists are read back, and a list that is missing leaves the reads unknown"),
    ("an agent that could not read the list of inner directories says it saw everything", TOUCH_RECORDER,
     "            if (innerUnread != null && incomplete == null) {\n",
     "            if (false) {\n",
     agent_suite, "a JVM whose list of inner directories is missing says it did not see everything"),
    ("a Gradle recording passes no inner directories", TEST_TASK_WIRING,
     "        if (aliasReads) test.systemProperty(AgentContract.INNER_DIRECTORIES_PROPERTY, inner.absolutePath)\n",
     "",
     functional_suite, "under aliasReadsStrict a recording lists the classpath's directories for its test JVMs, and a map without it runs every test"),
    ("jvmArgumentsStrict compares no option", ENVIRONMENT_FINGERPRINT,
     "        if (rules.jvmArguments) {\n",
     "        if (false) {\n",
     unit_suite, "under jvmArgumentsStrict another option of the JVM is a change, its value not named, and without it none"),
    ("a map recorded with jvmArgumentsStrict refuses once it is off", ENVIRONMENT_FINGERPRINT,
     "                    component == JVM_ARGUMENTS -> rules.jvmArguments\n",
     "",
     unit_suite, "under jvmArgumentsStrict another option of the JVM is a change, its value not named, and without it none"),
    ("jvmArgumentsStrict leaves out the variables the JVM takes options from", ENVIRONMENT_FINGERPRINT,
     "    val OPTION_VARIABLES = listOf(\"JAVA_TOOL_OPTIONS\", \"JDK_JAVA_OPTIONS\", \"_JAVA_OPTIONS\")\n",
     "    val OPTION_VARIABLES = listOf(\"JAVA_TOOL_OPTIONS\")\n",
     unit_suite, "under jvmArgumentsStrict the variables the JVM takes options from are compared, set or not"),
    ("a secret only a new setting compares stays guessable without a key", ENVIRONMENT_FINGERPRINT,
     "told = protection.left(name), known, rules::normalize)",
     "told = protection.left(name), true, rules::normalize)",
     unit_suite, "a secret in an option compared only by jvmArgumentsStrict is withheld without a key, and what stands beside it compared"),
    ("a recording passes no jvmArgumentsStrict", TEST_TASK_WIRING,
     "            jvmArguments = values[SettingsCatalog.jvmArgumentsStrict],\n",
     "",
     functional_suite, "under jvmArgumentsStrict another heap size runs everything, and the same options narrow"),
    ("yoriwake's own agent is an option of the test JVM", TEST_TASK_WIRING,
     "        arguments = arguments.filterNot(::ownAgent),\n",
     "        arguments = arguments,\n",
     unit_suite, "the options compared are the build's, without yoriwake's agent and JaCoCo's"),
    ("a recording stays up to date when jvmArgumentsStrict is turned on", TEST_TASK_WIRING,
     "        ENVIRONMENT_SETTINGS.filter { values[it] }.forEach { test.inputs.property(\"yoriwake.${it.name}\", true) }\n",
     "",
     functional_suite, "turning on a setting that adds to the environment records an up-to-date suite again"),
    ("a narrowed run is up to date, or from the build cache, in another environment", TEST_TASK_WIRING,
     "        if (selecting && !runPlan.observing) keyOnWhatIsCompared(test, mapDir, project.rootDir, environment, strictStart, buildOutputStrict, lineEndingsStrict)\n",
     "",
     functional_suite, "a narrowed run is up to date, or from the build cache, only while the environment compares equal"),
    ("a run whose tests read other files than the last one is up to date once they are the map's again", TEST_TASK_WIRING,
     "    if (!buildOutput && !lineEndings || ",
     "    if (true || ",
     unit_suite, "the state of the files read tells the map's from others, and one map's from another's"),
    ("a test JVM's command line shows a digest of what a secret file holds", TEST_TASK_WIRING,
     "then.keys.filter { now[it] != then[it] })",
     "then.keys.filter { now[it] != then[it] }.map { now[it] })",
     unit_suite, "the state of the files read holds nothing of what a secret one holds, and its task runs all the same"),
    ("a build's doFirst action may set another value on a run that is up to date", TEST_TASK_WIRING,
     "                if (late) \"of this run",
     "                if (false) \"of this run",
     functional_suite, "a narrowed run is up to date, or from the build cache, only while the environment compares equal"),
    ("two runs compared with other records of the environment share a result", TEST_TASK_WIRING,
     ".filter(File::isFile).forEach { record.update(it.readBytes()) }",
     "",
     unit_suite, "the environment's state is the map's record of it while it compares equal, and no other run's once it does not"),
    ("Maven passes no jvmArgumentsStrict", MAVEN_RECORDING,
     "                jvmArguments = lists.jvmArguments,\n",
     "",
     maven_suite, "under jvmArgumentsStrict another option in a file the argLine names runs every test, and the same options narrow"),
    ("Maven reads no file the argLine names for jvmArgumentsStrict", MAVEN_RECORDING,
     "            return JvmArgFiles.expand(hostArguments, workingDir) { file ->\n",
     "            return JvmArgFiles.expand(hostArguments.filterNot { it.startsWith(\"@\") }, workingDir) { file ->\n",
     maven_suite, "under jvmArgumentsStrict another option in a file the argLine names runs every test, and the same options narrow"),
    ("Maven looks for a file the argLine names below the directory it was started in", MAVEN_HOST_COVERAGE,
     "    text.trim().let { if (it.isEmpty() || it == UNKNOWN) basedir else under(basedir, it) }\n",
     "    text.trim().let { if (it.isEmpty() || it == UNKNOWN) basedir else File(it) }\n",
     maven_suite, "under jvmArgumentsStrict a file the argLine names is read from the working directory the module sets"),
    ("a secret argument file Maven's fork alone can find compares as one that is not there", MAVEN_RECORDING,
     "                isReadable(file) && (listed",
     "                (listed",
     maven_suite, "under jvmArgumentsStrict a file the argLine names is read from the working directory the module sets"),
    ("a working directory only Maven resolves counts as the module's", MAVEN_HOST_COVERAGE,
     "OF_MAVEN.takeIf { MAVEN_NAMES.containsMatchIn(name) }",
     "OF_MAVEN.takeIf { false }",
     maven_unit_suite, "a test JVM's directory is taken from its module's, one of its fork's number standing for no directory"),
    ("Maven compares a variable's expression, not what a plugin set it to", MAVEN_RECORDING,
     "                .associate { it.name to resolved(project, it.value).orEmpty() }\n            val environment =",
     "                .associate { it.name to it.value.orEmpty() }\n            val environment =",
     maven_suite, "a variable an expression names is compared by the value a plugin gives it during the build"),
    ("a secret file Maven's argLine names is digested open", MAVEN_RECORDING,
     "(listed.hidesFile(path) || ValueDigests.looksSecretFile(path)).also",
     "false.also",
     maven_suite, "under jvmArgumentsStrict another option in a file the argLine names runs every test, and the same options narrow"),
    ("the doctor forgets the variables environmentInclude lists", DOCTOR,
     "SettingsCatalog.secretNames, SettingsCatalog.environmentInclude,\n",
     "SettingsCatalog.secretNames,\n",
     functional_suite, "the settings that widen the environment compared are each offered on what the build shows, and not once it is gone"),
    ("the doctor prints the value of a test JVM's option", DOCTOR_GAPS,
     "            argument.substringBefore('=').let {",
     "            argument.let {",
     unit_suite, "a build that gives its test JVM options is offered jvmArgumentsStrict, by their names alone"),
    ("zoneAndLocaleStrict compares nothing of the machine", ENVIRONMENT_FINGERPRINT,
     "        if (rules.zoneAndLocale) {\n",
     "        if (false) {\n",
     unit_suite, "under zoneAndLocaleStrict another machine's time zone or locale is a change that names both, and without it none"),
    ("a map recorded with zoneAndLocaleStrict refuses once it is off", ENVIRONMENT_FINGERPRINT,
     "                    component == ZONE || component == LOCALE -> rules.zoneAndLocale\n",
     "",
     unit_suite, "under zoneAndLocaleStrict another machine's time zone or locale is a change that names both, and without it none"),
    ("a language the build sets hides the machine's country", MACHINE_DEFAULTS,
     "            LocaleFrom.MACHINE -> locale(secret)\n",
     "            LocaleFrom.MACHINE -> if (view.arguments.any { setsAny(it, LANGUAGE) }) null else locale(secret)\n",
     unit_suite, "the locale is compared whatever part of it the build sets, on machines that differ and on images that do not"),
    ("what stands where a zone's name should is stored as it is", MACHINE_DEFAULTS,
     "else if (NAME.matches(value)) value else \"(no name)\"",
     "else value",
     unit_suite, "a listed variable's zone, and what is no name of one, are not shown"),
    ("a value nobody could read is taken for one the recording set", ENVIRONMENT_FINGERPRINT,
     "    private const val UNKNOWN = \"not-known\"\n",
     "    private const val UNKNOWN = \"unknown\"\n",
     unit_suite, "the parallel switches a recording turns off itself are no action of the build's"),
    ("another agent's reads at its start are the tests'", TOUCH_RECORDER,
     "equals(jar.getCanonicalFile())) {\n                        return true;",
     "equals(jar.getCanonicalFile())) {\n                        return false;",
     agent_suite, "another agent's class is told by the jar this JVM was given as an agent"),
    ("Maven reads no property for the variables the fork is not given", MAVEN_RECORDING,
     ".orEmpty().split(',')\n",
     ".orEmpty().take(0).split(',')\n",
     maven_suite, "a variable the command line keeps from the test JVM is no change under environmentReadsStrict"),
    ("a file another module lists is read into the options", MAVEN_RECORDING,
     "ValueDigests.Protection(lists.secretNames, null, lists.secretFiles)",
     "ValueDigests.Protection(lists.secretNames, null)",
     maven_suite, "under jvmArgumentsStrict another option in a file the argLine names runs every test, and the same options narrow"),
    ("a time zone in JAVA_TOOL_OPTIONS is not told", MACHINE_DEFAULTS,
     "EnvironmentFingerprint.OPTION_VARIABLES.flatMap {",
     "emptyList<String>().flatMap {",
     unit_suite, "a zone or locale set where no comparison shows it is told itself"),
    ("an empty TZ reads as a time zone the build sets", MACHINE_DEFAULTS,
     "it.isNotEmpty() && it != \"localtime\" && !it.startsWith(\"/\")",
     "tz != null",
     unit_suite, "a time zone the build sets for the test JVM is compared by what sets it, wherever the machine is"),
    ("the machine's time zone is the one the build's own JVM was given", MACHINE_DEFAULTS,
     "zoneOf(File(\"/etc/localtime\"), File(\"/etc/timezone\")) ?: java.util.TimeZone.getDefault().id",
     "java.util.TimeZone.getDefault().id",
     unit_suite, "a time zone the build's own JVM was given is not the machine's"),
    ("a recording passes no zoneAndLocaleStrict", TEST_TASK_WIRING,
     "            zoneAndLocale = values[SettingsCatalog.zoneAndLocaleStrict],\n",
     "",
     functional_suite, "under zoneAndLocaleStrict a map from another time zone runs everything, one from this narrows"),
    ("Maven passes no zoneAndLocaleStrict", MAVEN_RECORDING,
     "                zoneAndLocale = lists.zoneAndLocale,\n",
     "",
     maven_suite, "under zoneAndLocaleStrict a map from another time zone or locale runs every test, one from this narrows"),
    ("a map recorded without environmentReadsStrict is trusted under it", ENVIRONMENT_FINGERPRINT,
     "            (READS to COMPARED).takeIf { rules.environmentReads },",
     "",
     unit_suite, "under environmentReadsStrict a variable a test reads is compared, set or not, and no other is recorded"),
    ("a variable the tests read is recorded and not compared", ENVIRONMENT_FINGERPRINT,
     "                .filter { rules.comparesVariable(it) || rules.environmentReads && !ValueDigests.isKeyVariable(it) }\n",
     "                .filter { rules.comparesVariable(it) }\n",
     unit_suite, "under environmentReadsStrict a variable a test reads is compared, set or not, and no other is recorded"),
    ("yoriwake's own key is recorded when a test reads it", ENVIRONMENT_FINGERPRINT,
     "it != ENV_READ_WHOLE && !ValueDigests.isKeyVariable(it) && VARIABLE",
     "it != ENV_READ_WHOLE && VARIABLE",
     unit_suite, "a secret a test reads is withheld without a key, listed or not, keyed under one, and yoriwake's own key left out"),
    ("a JVM whose reads nobody knows keeps a fingerprint", ENVIRONMENT_FINGERPRINT,
     "        if (pending == null || names == null || handed == null) return null\n",
     "        if (pending == null || names == null || handed == null) return pending\n",
     unit_suite, "reads or an environment nobody knows leave the JVM without a fingerprint"),
    ("the decode adds no variable the tests read", COVERAGE_DECODER,
     "if (withReads == null) environment else withReads(variableReads?.mapTo(HashSet(), Tsv::unescape))",
     "environment",
     unit_suite, "the decode adds the variables the workers read, or no fingerprint when one's reads are not known"),
    ("the test task hands its environment to no decode", TEST_TASK_WIRING,
     "                handOver?.get()?.handOver(mapDir, EnvironmentFingerprint.Handed(view, rules))\n",
     "",
     functional_suite, "under environmentReadsStrict a variable a test reads runs everything once it differs, and a run's own variables do not"),
    ("Maven passes no environmentReadsStrict", MAVEN_RECORDING,
     "                environmentReads = lists.environmentReads,\n",
     "",
     maven_suite, "under environmentReadsStrict a variable a test reads runs every test once it differs, and a run's own variables do not"),
    ("a map no last look saw is trusted under doFirstEnvironmentStrict", ENVIRONMENT_FINGERPRINT,
     " (ACTIONS to COMPARED).takeIf { rules.doFirstEnvironment },",
     "",
     unit_suite, "under doFirstEnvironmentStrict a map no last look saw runs everything before the actions, where it records again"),
    ("the last look compares what was recorded before the build's actions", ENVIRONMENT_FINGERPRINT,
     "        if (!afterActions) return before\n",
     "        return before\n",
     unit_suite, "under doFirstEnvironmentStrict what the build's actions set is compared after them, and before them as without it"),
    ("the parallel switches a recording sets read as the build's", ENVIRONMENT_FINGERPRINT,
     " + unknown.associate { AFTER_ACTIONS + it to UNKNOWN }",
     "",
     unit_suite, "the parallel switches a recording turns off itself are no action of the build's"),
    ("a secret an action sets stays guessable without a key", ENVIRONMENT_FINGERPRINT,
     "forms(component, it, salt, rules, protection, own, known = false)",
     "forms(component, it, salt, rules, protection, own)",
     unit_suite, "a secret an action sets is withheld without a key, listed or not, and compared under one"),
    ("the decode is not told what the build's actions made of a variable", LAST_LOOK,
     "                handOver?.get()?.afterActions(mapDir, view)\n",
     "",
     functional_suite, "a variable a doFirst action sets and a launcher listener reads runs everything once it differs"),
    ("a variable read before the first test is not recorded", TOUCH_RECORDER,
     "            if (!planStarted) {\n                Class<?> caller = callerOfHooked(new boolean[1]);\n                if (caller == null ||",
     "            if (!planStarted) {\n                Class<?> caller = callerOfHooked(new boolean[1]);\n                if (true ||",
     functional_suite, "a variable a doFirst action sets and a launcher listener reads runs everything once it differs"),
    ("a variable read in another case hides no secret", ENVIRONMENT_FINGERPRINT,
     "salt, handed.rules, protection, own = nameIn(handed.view, name))",
     "salt, handed.rules, protection)",
     unit_suite, "a variable read in another case on Windows is kept secret by the name it has, and found"),
    ("a read variable made from a secret is digested whole", ENVIRONMENT_FINGERPRINT,
     "view.environment[own]?.let { NamedText.read(it, view.origins, own) }",
     "view.environment[own]?.let { NamedText.read(it) }",
     unit_suite, "a read variable made from a listed secret under another name is withheld"),
    ("the last look compares no environment", LAST_LOOK,
     "        val differs = if (selecting && late.isEmpty() && unseen == null) environment?.differs(test, mapDir, strict) else null\n",
     "        val differs: Pair<RefusalKind, String>? = null\n",
     functional_suite, "under doFirstEnvironmentStrict a value a doFirst action sets runs everything once it differs, and narrows while it does not"),
    ("the doctor offers doFirstEnvironmentStrict for an action after the tests", DOCTOR_GAPS,
     "facts.untrustedAction?.takeUnless { it.startsWith(\"Execute doLast\") }?.let",
     "facts.untrustedAction?.let",
     unit_suite, "a test task with an action before its tests is offered doFirstEnvironmentStrict, one with a later action is not"),
    ("strict turns on no setting it covers", YORIWAKE_PLUGIN,
     "        followStrict(project, extension, settings)\n",
     "",
     functional_suite, "strict keeps a Node project's change, and a setting the build gives or strict=false leaves it out"),
    ("Maven's strict turns on no setting it covers", MAVEN_MODULE_SETTINGS,
     "    private val strict by lazy { Settings.strictOf(project, session) ?: false }\n",
     "    private val strict by lazy { false }\n",
     maven_suite, "strict keeps a Node project's change, and a setting the module gives leaves it out"),
    ("the wizard asks strict before the settings it covers", DOCTOR_WIZARD,
     "            if (strictOn && covers.contains(c.get(\"setting\"))) {\n",
     "            if (false) {\n",
     mcp_unit_suite, "strictIsAskedFirstAndAYesSkipsTheSettingsItCovers"),
    ("Gradle passes no nativeReviewedStrict", TEST_TASK_WIRING,
     "        if (values[SettingsCatalog.nativeReviewedStrict]) test.systemProperty(NATIVE_REVIEWED_STRICT_PROPERTY, \"true\")\n",
     "",
     functional_suite, "under nativeReviewedStrict a reviewed native library selects every later test in its JVM"),
    ("Gradle passes no editedTestClassStrict", SELECTION_WIRING,
     "                editedTestClassStrict = editedTestClassStrict,\n",
     "                editedTestClassStrict = false,\n",
     functional_suite, "under editedTestClassStrict an edit to a test class nothing else names selects every test of its JVM"),
    ("the test task's key leaves out otherModulesStrict", SELECTION_WIRING,
     "        \":other-modules-strict\".takeIf { otherModulesStrict },\n",
     "",
     functional_suite, "turning otherModulesStrict on runs the task again where the content of every changed path is already in its key"),
    ("the test task's key leaves out narrowDependencies", SELECTION_WIRING,
     "        \":narrow-dependencies\".takeIf { narrowDependencies },\n",
     "",
     functional_suite, "turning narrowDependencies off again runs the tests it left out of the same bump"),
    ("the test task's key leaves out narrowLineOnlyChanges", SELECTION_WIRING,
     "        \":narrow-line-only-changes\".takeIf { narrowLineOnlyChanges },\n",
     "",
     functional_suite, "turning narrowLineOnlyChanges off again runs the tests it left out of the same change"),
    ("the test task's key leaves out stampedFiles", SELECTION_WIRING,
     "        listKey(\"stamped-files\", stampedFiles),\n",
     "",
     functional_suite, "a stampedFiles entry removed again runs the test that reads the file it left out"),
    ("the test task's key leaves out stampedConstants", SELECTION_WIRING,
     "        listKey(\"stamped-constants\", stampedConstants),\n",
     "",
     functional_suite, "a stampedConstants entry removed again runs the tests that executed its copies"),
    ("the test task's key leaves out notReadByTests", SELECTION_WIRING,
     "        listKey(\"not-read-by-tests\", notReadByTests),\n",
     "",
     functional_suite, "a notReadByTests entry removed again counts for a class source a tag had kept in the key"),
    ("the test task's key leaves out a plain dependsOn entry", SELECTION_WIRING,
     "declarations.filter { it.tests == null && paths.any",
     "declarations.filter { false && paths.any",
     functional_suite, "a new dependsOn entry runs the task in full over a change whose content already counted"),
    ("explain passes no editedTestClassStrict", EXPLAIN_TASK,
     "                    editedTestClassStrict = values[SettingsCatalog.editedTestClassStrict],\n",
     "                    editedTestClassStrict = false,\n",
     functional_suite, "under editedTestClassStrict an edit to a test class nothing else names selects every test of its JVM"),
    ("Gradle passes no otherModulesStrict", SELECTION_WIRING,
     "                otherModulesStrict = otherModulesStrict,\n",
     "                otherModulesStrict = false,\n",
     functional_suite, "under otherModulesStrict another module's test source the task cannot load runs its tests"),
    ("explain passes no otherModulesStrict", EXPLAIN_TASK,
     "                    otherModulesStrict = values[SettingsCatalog.otherModulesStrict],\n",
     "                    otherModulesStrict = false,\n",
     functional_suite, "under otherModulesStrict another module's test source the task cannot load runs its tests"),
    ("Maven passes no editedTestClassStrict", MAVEN_SELECTION,
     "                editedTestClassStrict = module[SettingsCatalog.editedTestClassStrict],\n",
     "                editedTestClassStrict = false,\n",
     maven_suite, "an edited test class runs the tests from its window, and under editedTestClassStrict every test of its JVM"),
    ("explain honours the normalization under normalizationStrict", EXPLAIN_TASK,
     "                    ?.takeUnless { values[SettingsCatalog.normalizationStrict] }?.let {\n",
     "                    ?.let {\n",
     functional_suite, "under normalizationStrict a generated resource the normalization ignores runs the test that reads it"),
    ("loadedClassesStrict still trusts the map's union on a selecting run", SELECTING_STEP,
     "        val unionFilter: String? = if (loadedClassesStrict) UNVETTED_UNION else unionFilter\n",
     "        val unionFilter: String? = unionFilter\n",
     functional_suite, "a class no test JVM loads runs no test, and every test under loadedClassesStrict"),
    ("a Node project's files are no default", PATH_IGNORE,
     "                ?: nodeProjectRoot(path, declaration)?.let { root -> nodeRoots[path] = root; path to (NODE_PROJECT to true) }\n",
     "",
     unit_suite, "the files of a Node project beside the build are left out by default, its src too"),
    ("an includeBuild by a computed name is read as none", PATH_IGNORE,
     "        if (literals.size != calls || literals.any { '$' in it || '\\\\' in it }) return null",
     "        if (false) return null",
     unit_suite, "includeBuild names its build by literals only"),
    ("documentation in a source set's directory is left out", PATH_IGNORE,
     "            names == null || below == null || below in names",
     "            names == null || below == null",
     unit_suite, "documentation under a src directory that names no source set of a fully reported module is left out"),
    ("a default entry stands without read evidence", PATH_IGNORE,
     "        } else if (!everyJvmRecorded()) {",
     "        } else if (false) {",
     unit_suite, "a default-matched path the map cannot show unread stays, where a build's own entry leaves it out"),
    ("a test task input of its own leaves the defaults standing", PATH_IGNORE,
     "        val putBack: Map<Ignored, Protection> = if (taskInputs().isNotEmpty()) {",
     "        val putBack: Map<Ignored, Protection> = if (false) {",
     unit_suite, "a test task input of its own under the root keeps every default-matched path"),
    ("the selecting run reads no input of the test task's own", SELECTION_WIRING,
     "                taskInputs = { extraTaskInputs(rootDir, test.inputs.files.files, test.classpath.files + test.testClassesDirs.files) },",
     "                taskInputs = { emptyList() },",
     functional_suite, "a default-matched path stays when the test task declares an input of its own under the root"),
    ("a coverage agent's jar keeps the defaults", SELECTION_WIRING,
     "        .filterNot { path -> COVERAGE_AGENT_JARS.any { it.matches(path) } }",
     "        .filterNot { false }",
     unit_suite, "the agent jars yoriwake and Kover put in a build directory are no task input of the build's own"),
    ("a default wins over the build's own entry", PATH_IGNORE,
     "            declaration.entries.firstOrNull { matches(it, path) }?.let { path to (it to false) }",
     "            declaration.defaults.firstOrNull { matches(it, path) }?.let { path to (it to true) }",
     unit_suite, "a build's own entry wins over a default that matches the same path"),
    # pathIgnore on Maven: read per module and validated, applied to the selecting step and the
    # large-change count, with the defaults, and with Maven's build files kept.
    ("a Maven selecting run applies no pathIgnore", MAVEN_SELECTION,
     "                notReadByTests = ignore.notReadByTests, ignore = declaration(ignore, listOfNotNull(widened.ref, selected.stamp), paths),",
     "                notReadByTests = ignore.notReadByTests, ignore = null,",
     maven_suite, "a change to declared paths only runs nothing extra and names each path"),
    ("Maven counts the paths pathIgnore takes out towards largeChangeThreshold", MAVEN_SELECTION,
     "        ) { base, changed -> LargeChange.counted(changed, declaration(ignore, listOf(base), changed), ignore.notReadByTests) }",
     "        ) { _, changed -> LargeChange.counted(changed, null, ignore.notReadByTests) }",
     maven_suite, "paths pathIgnore takes out are not counted towards largeChangeThreshold"),
    ("Maven has no pathIgnore defaults", MAVEN_SETTINGS,
     "        val defaultEntries: List<String> get() = if (defaults) PathIgnore.DEFAULTS else emptyList()",
     "        val defaultEntries: List<String> get() = emptyList()",
     maven_suite, "with nothing set a change to documentation and CI configuration only runs nothing extra"),
    ("Maven accepts a pathIgnore entry outside the grammar", MAVEN_SETTINGS,
     "                PathIgnore.problem(entry)?.let { why ->",
     "                PathIgnore.problem(entry)?.takeIf { false }?.let { why ->",
     maven_suite, "an entry outside the grammar fails the build naming pathIgnore and the entry"),
    ("Maven's pathIgnore leaves out a resource directory outside src", MAVEN_SELECTION,
     "                (module.resources + module.testResources).mapNotNull { it.directory?.let(::File) }",
     "                emptyList<File>()",
     maven_suite, "a file in a test resource directory outside src stays in the change set"),
    ("pathIgnore leaves out a file a module copies from its own directory", PATH_IGNORE,
     "            path in declaration.sourceFiles -> Protection.SOURCE_SET",
     "            false -> Protection.SOURCE_SET",
     maven_suite, "a file a module copies from its own directory onto the classpath stays, and its other files do not"),
    # stampedFiles: a declared file of build output whose content changed is no move, on both
    # hosts and in the last look; what appeared, is gone or the class loader keeps still moves.
    ("stampedFiles leaves out nothing", SELECTION,
     "            val declared = ClasspathFiles.stamped(ClasspathFiles.Moved(counted, byPath.keys), stamped, facts.rootDir)",
     "            val declared = emptySet<String>()",
     functional_suite, "a generated resource stampedFiles declares runs no test that reads it, and the run names it"),
    ("stampedFiles leaves out a file that appeared, is gone, or the class loader keeps", CLASSPATH_FILES,
     "            stamped.any { PathIgnore.matches(it, path) } && Moved(mapOf(path to how), moved.byPath).traceable(rootDir) != null",
     "            stamped.any { PathIgnore.matches(it, path) }",
     unit_suite, "a changed file stampedFiles names is no move, and every other move stays"),
    ("Maven reads no stampedFiles", MAVEN_SETTINGS,
     '            return Ignore(entries("pathIgnore"), defaults, entries("stampedFiles"), notReadByTests, nodeStrict)',
     '            return Ignore(entries("pathIgnore"), defaults, notReadByTests = notReadByTests, nodeStrict = nodeStrict)',
     maven_suite, "a resource stamped on every build that stampedFiles declares runs no test that reads it"),
    # notReadByTests and dependsOn on Maven: read per module, dependsOn validated against every
    # test execution of the reactor, both handed to the selecting step.
    ("a Maven selecting run reads no notReadByTests", MAVEN_SELECTION,
     "                notReadByTests = ignore.notReadByTests, ignore = declaration(ignore, listOfNotNull(widened.ref, selected.stamp), paths),",
     "                notReadByTests = emptyList(), ignore = declaration(ignore, listOfNotNull(widened.ref, selected.stamp), paths),",
     maven_suite, "a changed file notReadByTests lists is no change, with a deprecation warning"),
    ("a Maven selecting run applies no dependsOn", MAVEN_SELECTION,
     "                declared = dependsOn.filter { it.tests == null }.map { it.resolved to it.glob }, observing = observing, text = text,",
     "                declared = emptyList(), observing = observing, text = text,",
     maven_suite, "a path the pom-packaged root declares for an execution runs its module's execution in full"),
    # A Maven dependsOn entry scoped to tests selects them in the test JVM, and never runs the
    # execution in full.
    ("Maven hands the test JVM no scoped dependsOn entry", MAVEN_SELECTION,
     "            host.property(AgentContract.DEPENDS_ON_TESTS_PROPERTY, scoped.joinToString(\",\") { DependsOn.Declared.encode(it.resolved, it.tests!!) })",
     "            scoped.size",
     maven_suite, "a changed path a scoped dependsOn entry matches selects only the tests it names on Maven"),
    ("Maven runs an execution in full for a scoped dependsOn entry", MAVEN_SELECTION,
     "                declared = dependsOn.filter { it.tests == null }.map { it.resolved to it.glob }, observing = observing, text = text,",
     "                declared = dependsOn.map { it.resolved to it.glob }, observing = observing, text = text,",
     maven_suite, "a changed path a scoped dependsOn entry matches selects only the tests it names on Maven"),
    ("Maven names no dependsOn entry whose execution the build lacks", MAVEN_SETTINGS,
     "                    if (id !in executionIds) {",
     "                    if (false) {",
     maven_suite, "a dependsOn entry naming no execution of the build is unused and named"),
    ("Maven counts the paths notReadByTests lists towards largeChangeThreshold", MAVEN_SELECTION,
     "        ) { base, changed -> LargeChange.counted(changed, declaration(ignore, listOf(base), changed), ignore.notReadByTests) }",
     "        ) { base, changed -> LargeChange.counted(changed, declaration(ignore, listOf(base), changed)) }",
     maven_suite, "paths notReadByTests lists are not counted towards largeChangeThreshold"),
    # Gradle's runtime classpath normalization: what it ignores is no move, under stampedFiles'
    # conditions; a manifest compares attribute by attribute against a map that records them.
    ("the build's runtime classpath normalization leaves out nothing", SELECTION,
     "                ClasspathFiles.Moved(counted - declared), recorded, current, normalization, facts.classpathFiles(), facts.rootDir, renamed,",
     "                ClasspathFiles.Moved(counted - declared), recorded, current, null, facts.classpathFiles(), facts.rootDir, renamed,",
     functional_suite, "a generated resource the build's runtime classpath normalization ignores runs no test that reads it"),
    ("the normalization leaves out a file that appeared, is gone, or the class loader keeps", CLASSPATH_FILES,
     "            Moved(mapOf(path to how)).traceable(rootDir) != null && (",
     "            true && (",
     unit_suite, "a changed file the normalization ignores within its classpath entry is no move, and every other move stays"),
    ("the normalization ignores a path no classpath directory holds, or one deeper than it names", CLASSPATH_FILES,
     "        return within.isNotEmpty() && within.all(normalization::ignoresResource)",
     "        return true",
     unit_suite, "a changed file the normalization ignores within its classpath entry is no move, and every other move stays"),
    ("a manifest whose unignored attribute changed is left out", CLASSPATH_FILES,
     "            .all { normalization.ignoresAttribute(it.substringAfter('/')) }",
     "            .all { true }",
     unit_suite, "a jar manifest moves unless only attributes the normalization ignores changed, and an older map's still moves"),
    ("a manifest is left out against a map that records no attributes", CLASSPATH_FILES,
     "        val then = recorded[manifest + ATTRIBUTES_SUFFIX]?.takeIf { it != UNREADABLE }?.let(::parseAttributes) ?: return false",
     "        val then = recorded[manifest + ATTRIBUTES_SUFFIX]?.takeIf { it != UNREADABLE }?.let(::parseAttributes) ?: return true",
     unit_suite, "a jar manifest moves unless only attributes the normalization ignores changed, and an older map's still moves"),
    ("a manifest's attribute row is compared as a file", CLASSPATH_FILES,
     "            if (path.endsWith(ATTRIBUTES_SUFFIX)) continue",
     "            if (false) continue",
     unit_suite, "a jar manifest moves unless only attributes the normalization ignores changed, and an older map's still moves"),
    ("the last look ignores the normalization", LAST_LOOK,
     "                        val files = moved.files - ClasspathFiles.normalized(moved, then, now, filters, classpath, compared.rootDir)",
     "                        val files = moved.files",
     unit_suite, "a file the normalization ignores, rewritten since it was compared, does not force"),
    ("Gradle's runtime classpath normalization is read as none", RUNTIME_NORMALIZATION,
     '            val read = RuntimeNormalization(declared("resourceFilter"), declared("manifestAttributeResourceFilter"))',
     "            val read = RuntimeNormalization(emptyList(), emptyList())",
     unit_suite, "a build's runtime classpath normalization is read without fixing it, and matched as Gradle matches it"),
    # stampedConstants: constants that moved with no source change are named; a class whose only
    # change is declared constants' values is left out, only when every constant that moved is
    # declared, and only for a holder or a class compiled from a tracked source that did not change.
    ("the run names no constant stamped on every build", STAMPED_CONSTANTS,
     "        if (found.moved.isNotEmpty()) {",
     "        if (false) {",
     unit_suite, "a stamped constant is named, and a class whose only change is a declared value is left out"),
    ("stampedConstants leaves out nothing", SELECTION,
     "        else runCatching { StampedConstants.apply(rule, compared.added, asked, artifacts) }.getOrNull()",
     "        else runCatching { StampedConstants.apply(rule, compared.added, asked, artifacts) }.getOrNull()?.takeIf { false }",
     functional_suite, "a constant stampedConstants declares runs no test that executed its copies, and the run names it"),
    ("a capture under stampedConstants records no masked digests", DECODE_TASK,
     "            stampedConstants = stampedConstants.getOrElse(emptyList()),",
     "            stampedConstants = emptyList(),",
     functional_suite, "a constant stampedConstants declares runs no test that executed its copies, and the run names it"),
    ("masking replaces a literal that is not a constant's value", RECORDABILITY,
     "        fun fieldOf(value: Any?): String? = value?.let(byValue::get)",
     "        fun fieldOf(value: Any?): String? = value?.let { byValue[it] ?: byValue.values.firstOrNull() }",
     unit_suite, "a masked digest leaves out constant values and their inlined copies, and nothing else"),
    # A declared String value folded into a longer string constant is masked there, only a
    # declared one, and the rest of the string still counts.
    ("a declared value folded into a string is not masked", DIGEST_VISITOR,
     "        (value as? String)?.let { mask?.foldedIn(it) }?.let(::Folded) ?: value",
     "        value",
     unit_suite, "a declared value folded into a string is masked there, and nothing else is"),
    ("a folded string's other pieces are masked too", RECORDABILITY,
     "                    piece.append(text[at++])",
     "                    at++",
     unit_suite, "a declared value folded into a string is masked there, and nothing else is"),
    ("a capture masks no folded value", DECODE_RUN,
     "                    val mask = Recordability.ConstantMask(constantFields, stampedConstants)",
     "                    val mask = Recordability.ConstantMask(constantFields)",
     functional_suite, "a declared constant folded into a longer string runs no test that executed its copies"),
    ("a selecting run masks no folded value", STAMPED_CONSTANTS,
     "        val mask = all?.let { Recordability.ConstantMask(it, rule.declared) }",
     "        val mask = all?.let { Recordability.ConstantMask(it) }",
     functional_suite, "a declared constant folded into a longer string runs no test that executed its copies"),
    ("an undeclared value folded into a string is masked", RECORDABILITY,
     "        private val folded: List<Pair<String, String>> = declared",
     '        private val folded: List<Pair<String, String>> = fields.flatMap { (owner, all) -> all.map { "$owner#${it.name}" } }',
     unit_suite, "a declared value folded into a string is masked there, and nothing else is"),
    ("a value two constants share is masked as one of them", RECORDABILITY,
     "            .filterValues { it.size == 1 }",
     "            .filterValues { it.isNotEmpty() }.mapValues { listOf(it.value.first()) }",
     unit_suite, "a masked digest leaves out constant values and their inlined copies, and nothing else"),
    ("masking applies though an undeclared constant moved", STAMPED_CONSTANTS,
     '            undeclared.isNotEmpty() -> "${undeclared.take(NAMED).joinToString()} moved too and stampedConstants does not declare " +',
     '            false -> "${undeclared.take(NAMED).joinToString()} moved too and stampedConstants does not declare " +',
     unit_suite, "nothing is left out when an undeclared constant moved too, or a class cannot qualify"),
    ("masking applies to a class whose source changed", STAMPED_CONSTANTS,
     "        val masked = unchangedSource.filterTo(sortedSetOf()) { name ->",
     "        val masked = added.filterTo(sortedSetOf()) { name ->",
     unit_suite, "nothing is left out when an undeclared constant moved too, or a class cannot qualify"),
    ("masking applies to a generated class that holds no declared constant", STAMPED_CONSTANTS,
     "            val eligible = name in holders || Recordability.sourceFile(b)?.let { rule.tracked(name, it) } == true",
     "            val eligible = true",
     unit_suite, "nothing is left out when an undeclared constant moved too, or a class cannot qualify"),
    ("a constant missing from the map's table reads as unmoved", STAMPED_CONSTANTS,
     "            val moved = (then.keys + now.keys).filter { then[it] != now[it] }.sorted()",
     "            val moved = then.keys.filter { then[it] != now[it] }.sorted()",
     unit_suite, "nothing is left out when an undeclared constant moved too, or a class cannot qualify"),
    ("a source file under a build directory counts as tracked", SELECTING_STEP,
     "        buildDirs.none { build -> dir == build || dir.path.startsWith(build.path + File.separator) }",
     "        true",
     unit_suite, "a class is tracked only when its source file lies in a source directory outside every build directory"),
    ("normalization ignores an entry of a jar only a manifest names", CLASSPATH_FILES,
     "        if (bang >= 0) return path.substring(0, bang) in jars && normalization.ignoresResource(path.substring(bang + 2))",
     "        if (bang >= 0) return normalization.ignoresResource(path.substring(bang + 2))",
     unit_suite, "a changed file the normalization ignores within its classpath entry is no move, and every other move stays"),
    ("an entry naming no constant field is honoured", STAMPED_CONSTANTS,
     "            all?.get(owner)?.any { it.name == entry.substringAfter('#', \"\") } == true",
     "            true",
     unit_suite, "a stamped constant is named, and a class whose only change is a declared value is left out"),
    # A class whose bytes differ from the capture's only in where synthetic methods with a name of
    # their own sit is no change, when its source did not change and the map holds the table.
    ("a written method's order is ignored with the synthetic ones", DIGEST_VISITOR,
     '            if (synthetic && named[name] == 1) moved += digest else feed("method", digest)',
     '            if (named[name] == 1) moved += digest else feed("method", digest)',
     unit_suite, "methods a person wrote, or a synthetic method that shares a name, keep their order"),
    ("a synthetic method that shares a name moves freely", DIGEST_VISITOR,
     '            if (synthetic && named[name] == 1) moved += digest else feed("method", digest)',
     '            if (synthetic) moved += digest else feed("method", digest)',
     unit_suite, "methods a person wrote, or a synthetic method that shares a name, keep their order"),
    ("the unordered digest ignores a synthetic method's body", DIGEST_VISITOR,
     '            if (synthetic && named[name] == 1) moved += digest else feed("method", digest)',
     '            if (synthetic && named[name] == 1) moved += name.orEmpty() else feed("method", digest)',
     unit_suite, "a reordered class is kept when its source changed, when a synthetic body changed, or without the table"),
    ("a map without the unordered table leaves out every class whose source did not change", SELECTION,
     "    if (recorded == null || compared.silence != null) return compared\n",
     "    if (compared.silence != null) return compared\n"
     "    if (recorded == null) return compared.copy(added = compared.added - "
     "io.github.zeuspizza.yoriwake.agent.select.Selector.bytesOnly(compared.added, asked))\n",
     unit_suite, "a reordered class is kept when its source changed, when a synthetic body changed, or without the table"),
    ("a class whose source changed is left out by its unordered digest", SELECTION,
     "        io.github.zeuspizza.yoriwake.agent.select.Selector.bytesOnly(compared.added, asked).filterTo(HashSet()) { name ->",
     "        compared.added.filterTo(HashSet()) { name ->",
     unit_suite, "a reordered class is kept when its source changed, when a synthetic body changed, or without the table"),
    ("a class the unordered table does not name is left out", SELECTION,
     "            val then = recorded[name] ?: return@filterTo false",
     "            val then = recorded[name] ?: return@filterTo true",
     unit_suite, "a class the unordered table does not name, or this build no longer holds, stays changed"),
    ("a capture records no unordered digests", DECODE_RUN,
     "                    (artifacts?.classDigests(Recordability::unorderedDigest) as? DigestScan.Found)?.digests",
     "                    null",
     functional_suite, "a class whose synthetic methods only changed order adds nothing"),
    ("a map captured without stampedConstants is masked", STAMPED_CONSTANTS,
     '            rule.recordedMasked == null -> "the map was not captured under stampedConstants; a capture records what it needs"',
     '            false -> "the map was not captured under stampedConstants; a capture records what it needs"',
     unit_suite, "nothing is left out when an undeclared constant moved too, or a class cannot qualify"),
    ("the Maven explanation applies no pathIgnore", MAVEN_EXPLAIN,
     "                module = settings,",
     "",
     maven_suite, "with nothing set a change to documentation and CI configuration only runs nothing extra"),
    ("pathIgnore leaves out a Maven build file", PATH_IGNORE,
     "            declaration.maven && isMavenBuildFile(segments.last(), directories, declaration) -> Protection.BUILD_FILE",
     "            false -> Protection.BUILD_FILE",
     unit_suite, "on Maven the POMs, the wrapper, mvn configuration and another build are kept as build-file"),
    # A class a framework can only run or skip whole is left out only when it holds a test and
    # every one is skipped; any other answer runs it, and its skipped tests are named as rounded up.
    # Plain JUnit 4: a class is left out only through Gradle's own early return, only when the run
    # asked for it, only for runners that run exactly the class's own methods, ignored tests unjudged.
    # narrowPlainRunners reaches the test JVM only on a selecting or observing run of a JUnit 4
    # task, is a task input there, and only a run that had it clears the audit's blocker.
    ("plain JUnit 4 is narrowed without narrowPlainRunners", TEST_TASK_WIRING,
     "            if (narrowPlainRunners && junit4 && (selecting || observing)) {",
     "            if (junit4 && (selecting || observing)) {",
     functional_suite, "without narrowPlainRunners, every class runs"),
    ("a recording run hands narrowPlainRunners to the agent", TEST_TASK_WIRING,
     "            if (narrowPlainRunners && junit4 && (selecting || observing)) {",
     "            if (narrowPlainRunners && junit4) {",
     functional_suite, "a recording run with the flag hands the agent nothing to judge"),
    ("an observing run hands narrowPlainRunners to no agent", TEST_TASK_WIRING,
     "            if (narrowPlainRunners && junit4 && (selecting || observing)) {",
     "            if (narrowPlainRunners && junit4 && selecting) {",
     functional_suite, "an observing run records what it would leave out and leaves out nothing"),
    ("the audit takes the flag for the agent's hook", AUDIT,
     "                    it.copy(plainNarrowed = notes.isNotEmpty() && notes.all { note -> note == AgentContract.PLAIN_FILTER_HOOKED })",
     "                    it.copy(plainNarrowed = true)",
     functional_suite, "the audit stops asking for the JUnit Platform once a selecting run narrowed plain JUnit 4"),
    ("narrowPlainRunners is not a task input", TEST_TASK_WIRING,
     "            test.inputs.property(NARROW_PLAIN_RUNNERS_PROPERTY, true)\n",
     "",
     functional_suite, "the audit stops asking for the JUnit Platform once a selecting run narrowed plain JUnit 4"),
    ("the audit drops the Platform blocker for any plain JUnit 4 task", AUDIT_COMPUTE,
     "        facts.framework == TaskFacts.JUNIT4 && facts.plainNarrowed == true -> Unit",
     "        facts.framework == TaskFacts.JUNIT4 -> Unit",
     functional_suite, "the audit stops asking for the JUnit Platform once a selecting run narrowed plain JUnit 4"),
    ("the build's narrowPlainRunners is ignored", PROJECT_SETTINGS,
     "            s.settings.narrowPlainRunners ?: s.extension { it.narrowPlainRunners.getOrElse(false) } ?: false",
     "            s.settings.narrowPlainRunners ?: false",
     functional_suite, "the build's narrowPlainRunners alone narrows"),
    ("the agent's answer to leave a JUnit 4 class out is not taken", JUNIT4_SELECTION,
     "            return current.judge(runner);",
     "            current.judge(runner);\n            return false;",
     functional_suite, "a class whose tests a change cannot reach is left out when its runner is judged"),
    ("a JUnit 4 runner off the allow-list is judged", JUNIT4_SELECTION,
     "        if (!ALLOWED_RUNNERS.contains(runner.getClass().getName())) {",
     "        if (false) {",
     agent_suite, "a runner that generates tests, or any runner not on the list, keeps its class"),
    ("a JUnit 4 test named for another class is judged as the class's own", JUNIT4_SELECTION,
     "            if (!className.equals(invoke(leaf, \"getClassName\")) || invoke(leaf, \"getMethodName\") == null) {",
     "            if (invoke(leaf, \"getMethodName\") == null) {",
     agent_suite, "JUnit 3's runner over another class's tests keeps its class"),
    ("a retry judges a plain JUnit 4 class by the failed tests alone", JUNIT4_SELECTION,
     "        if (keepReason == null && !ids.isEmpty()) {",
     "        if (false) {",
     functional_suite, "a plain JUnit 4 test kept only for its class runs again when it fails"),
    ("a retry judges a plain JUnit 4 class without its inherited tests", JUNIT4_SELECTION,
     "at != null; at = at.getSuperclass()) {",
     "at != null; at = null) {",
     agent_suite, "the tests a filter took out of the runner are the class's others"),
    ("an ignored JUnit 3 test, which runs anyway, is not judged", JUNIT4_SELECTION,
     "            if (!JUNIT3_RUNNER.equals(runner.getClass().getName()) && ignored(leaf)) {",
     "            if (ignored(leaf)) {",
     functional_suite, "a class whose tests a change cannot reach is left out when its runner is judged"),
    ("an observing run leaves a plain JUnit 4 class out", JUNIT4_SELECTION,
     "        if (run.observing() || !judged.leaveOut()) {",
     "        if (!judged.leaveOut()) {",
     functional_suite, "an observing run records what it would leave out and leaves out nothing"),
    ("an ignored JUnit 4 test is judged", JUNIT4_SELECTION,
     "            if (!JUNIT3_RUNNER.equals(runner.getClass().getName()) && ignored(leaf)) {",
     "            if (false) {",
     functional_suite, "a class whose tests a change cannot reach is left out when its runner is judged"),
    ("Gradle's JUnit 4 executor is rewritten on every run", LOADED_CLASS_RECORDER,
     "            if (AgentContract.NARROW_PLAIN_JUNIT4.equals(\n"
     "                    HostBuild.current().property(AgentContract.NARROW_PLAIN_RUNNERS_PROPERTY))) {",
     "            if (true) {",
     functional_suite, "without narrowPlainRunners, every class runs"),
    ("a Maven run on plain JUnit 4 does not switch on the agent's JUnit 4 hook", MAVEN_RECORDING,
     "            if (facts.junit4Provider != null) setProperty(AgentContract.JUNIT4_HOOK_PROPERTY, \"true\")\n",
     "",
     maven_suite, "an execution on JUnit 4 alone records a map"),
    ("a JUnit 4 provider named beside the JUnit Platform is accepted", MAVEN_RUN_DECLINES,
     "        if (facts.namedJUnit4Provider != null && facts.framework == Audit.TaskFacts.PLATFORM) {",
     "        if (false) {",
     maven_suite, "a JUnit 4 provider named in the POM beside the JUnit Platform is declined"),
    ("JUnit 4's end of run is not hooked where the host says it ends the run", JUNIT4_HOOK,
     "            if (hook == null && endsRun && \"fireTestRunFinished\".equals(name)",
     "            if (hook == null && false && \"fireTestRunFinished\".equals(name)",
     agent_suite, "the end of run is hooked only where the host says it ends the run"),
    ("Surefire's JUnit 4 provider is not rewritten at its check", JUNIT4_HOOK,
     "            if (state == 0 && surefire && opcode == Opcodes.INVOKESTATIC && MavenHost.JUNIT4_HAS_TESTS[0].equals(name)",
     "            if (state == 0 && false && opcode == Opcodes.INVOKESTATIC && MavenHost.JUNIT4_HAS_TESTS[0].equals(name)",
     agent_suite, "Surefire's JUnit 4 provider is rewritten to ask"),
    ("a class with no test is left out", CLASS_VERDICTS,
     "        boolean allSkipped = !ids.isEmpty();",
     "        boolean allSkipped = true;",
     agent_suite, "a class with no test runs"),
    ("a class is left out when any one of its tests is skipped", CLASS_VERDICTS,
     "            allSkipped &= verdict == Verdict.SKIPPED || verdict == Verdict.LOOSENED;",
     "            allSkipped |= verdict == Verdict.SKIPPED || verdict == Verdict.LOOSENED;",
     agent_suite, "one test reaching the change keeps the class"),
    ("a kept class's skipped tests are recorded as skipped", CLASS_VERDICTS,
     "                entry.setValue(Verdict.CLASS_GRANULARITY);",
     "                entry.getValue();",
     agent_suite, "one test reaching the change keeps the class, and the rest are rounded up to it"),
    ("a pinned test no longer keeps its class", CLASS_VERDICTS,
     "        if (pinned.test(id)) {",
     "        if (false) {",
     agent_suite, "a pinned test keeps its class"),
    ("a reason to run a class whole leaves its tests to the selector", CLASS_VERDICTS,
     "        return keepReason != null ? Verdict.CLASS_RUNS_WHOLE : verdict;",
     "        return verdict;",
     agent_suite, "a keep reason keeps the class"),
    ("a forced run leaves no paths-ignored note", SELECTION_RUN,
     "            if (pathsIgnored > 0) {",
     "            if (pathsIgnored > 0 && daemonRefusal() == null && decision != null && !decision.isFullRun()) {",
     functional_suite, "a forced run still names what it left out"),
    ("a read ignored path opens no window", SELECTOR,
     "            Map<String, Integer> opens = ignoredPathWindows(map, change.ignoredPaths(), opening);",
     "            Map<String, Integer> opens = new HashMap<>();",
     agent_suite, "a read ignored path runs the tests from its first read on in the JVM that read it"),
    ("a read of a directory above an ignored path is not a read of it", SELECTOR,
     '            if (file.equals(path) || file.startsWith(path + "/")) {',
     "            if (file.equals(path)) {",
     agent_suite, "a read of a directory above an ignored path reads it"),
    ("a read below an ignored path is not a read of it", SELECTOR,
     '            if (path.startsWith(file + "/")) {',
     "            if (false) {",
     agent_suite, "a read below an ignored path reads it"),
    ("a JVM that read every file did not read an ignored path", SELECTOR,
     "    public static boolean readsIgnored(String path, Collection<String> ignored) {\n"
     "        if (AgentContract.FIRST_TOUCH_ANY.equals(path)) {",
     "    public static boolean readsIgnored(String path, Collection<String> ignored) {\n"
     "        if (false) {",
     agent_suite, "a JVM that read every file from a point runs from there on an ignored path"),
    ("a test with no position stays skipped when a JVM read an ignored path", SELECTOR,
     "            return !opens.isEmpty();",
     "            return false;",
     agent_suite, "a test the map holds no position for runs once a JVM read an ignored path"),
    ("a read of an entry of an ignored archive is not a read of it", SELECTOR,
     '            if (path.startsWith(file + "!/")) {',
     "            if (false) {",
     agent_suite, "a read of an entry of an ignored archive reads it"),
    ("a JVM whose record leaves out the sources it opened vouches for an ignored source file", SELECTOR,
     "                    if (reads == null || !reads.recordedSources(position.jvm())) {",
     "                    if (false) {",
     agent_suite, "an ignored source file runs every test of a JVM whose record leaves out the sources it opened"),
    ("pathIgnore leaves out a path git printed in quotes", PATH_IGNORE,
     '            path.startsWith("\\"") -> Protection.GIT_QUOTED',
     "            false -> Protection.GIT_QUOTED",
     unit_suite, "a path git printed in quotes is kept as git-quoted"),
    ("the selecting run knows no build this one includes", SELECTION_WIRING,
     "    runCatching { project.gradle.includedBuilds.map { it.projectDir } }.getOrDefault(emptyList())",
     "    emptyList<File>()",
     functional_suite, "a declared path in a build this one includes stays in the change set"),
    ("a source file a test opens is not a read of its path", RESOURCE_READS,
     '                if (!path.endsWith(".class")) {',
     "                if (false) {",
     agent_suite, "a source file read beneath the root is kept by its path too"),
    # THE ENVIRONMENT FINGERPRINT. A map recorded under another JDK, other system properties
    # or another value of a listed variable says which tests a change reaches somewhere else.
    ("the environment comparison always matches", ENVIRONMENT_FINGERPRINT,
     "        for (whole in recorded) {",
     "        for (whole in recorded.take(0)) {",
     functional_suite, "a map recorded on another JDK runs everything, names both, and records this one"),
    # A rebuild of the same release keeps the map; an update is a change.
    ("a JDK update reads as the same release", ENVIRONMENT_FINGERPRINT,
     "        return a.feature() == b.feature() && a.interim() == b.interim() && a.update() == b.update()",
     "        return a.feature() == b.feature()",
     unit_suite, "a JDK update names both versions"),
    ("a map with no fingerprint reads as a match", ENVIRONMENT_FINGERPRINT,
     "            ?: return Check(Verdict.Unrecorded(UNRECORDED), current.ignored)",
     "            ?: return Check(Verdict.Matches, current.ignored)",
     functional_suite, "a map recorded with no fingerprint runs everything once"),
    ("the environment check is not registered", SELECTION_WIRING,
     "    refuseAChangedEnvironment(test, mapDir, environment, jacoco, observing, StrictStart.of(values))",
     "    if (false) refuseAChangedEnvironment(test, mapDir, environment, jacoco, observing, StrictStart.of(values))",
     functional_suite, "another value of a system property runs everything, and no value is printed or stored"),
    # Without it the old fingerprint stays, and every later selecting run refuses again.
    ("a refusal over the environment calls the map current and records nothing", SELECTING_STEP,
     "                ageKnown = false,\n            ),\n        )\n    }\n\n    /**\n     * Hands the list-valued",
     "                ageKnown = true,\n            ),\n        )\n    }\n\n    /**\n     * Hands the list-valued",
     functional_suite, "a map recorded on another JDK runs everything, names both, and records this one"),
    ("environmentInclude adds no variable to the comparison", PROJECT_SETTINGS,
     "            val names = s.extension { it.environmentInclude.getOrElse(emptyList()) }.orEmpty()",
     "            val names = emptyList<String>()",
     functional_suite, "a listed variable with another value runs everything"),
    ("a system property's value is stored in plain text", VALUE_PARTS,
     "} + (component to EnvironmentFingerprint.digest(salt, component, rest))",
     "} + (component to rest.ifEmpty { \"-\" })",
     functional_suite, "another value of a system property runs everything, and no value is printed or stored"),
    # SECRETS IN A MAP. Whoever reads a map can test guesses against a digest it can recompute.
    ("a secret stays in the digest of a text it is part of", VALUE_PARTS,
     "component, text, normalize, { protection.hide(it.names, it.file, known) },",
     "component, text, normalize, { null },",
     unit_suite, "with a key, or with the names listed, the right guess is found nowhere and neither the value nor the key is written"),
    ("a listed file's content digest stays in the snapshot", WORKING_TREE,
     "        if (protection.hidesFile(path)) protection.fileForm(",
     "        if (false) protection.fileForm(",
     unit_suite, "with a key, or with the names listed, the right guess is found nowhere and neither the value nor the key is written"),
    ("a secret stays in the selection record's digest", SELECTION_RECORD,
     "text.spans, { protection.secretName(it.names) })",
     "text.spans, { null })",
     unit_suite, "the configuration holds a secret by its key or its presence, and as before when none is hidden"),
    ("a missing key reads as a match", VALUE_DIGESTS,
     "                key == null -> Match.NO_KEY",
     "                key == null -> Match.SAME",
     unit_suite, "each reader tells of each form what its key allows, and never takes a missing key for a match"),
    ("a build edit a key is missing for is judged by its text", DEPENDENCY_RULE,
     "            is Effect.Uncomparable -> return Verdict.Forced(",
     "            is Effect.Uncomparable -> return if (inputs.context.narrowDependencies) null else Verdict.Forced(",
     dependency_suite, "an effect that cannot be compared for want of the key forces, with the flag or without"),
    ("another key reads as a match", VALUE_DIGESTS,
     "+ \":\") -> Match.OTHER_KEY",
     "+ \":\") -> Match.SAME",
     unit_suite, "each reader tells of each form what its key allows, and never takes a missing key for a match"),
    ("a file that could not be read matches itself", VALUE_DIGESTS,
     "        content == UNREADABLE || recorded == UNREADABLE -> Match.DIFFERENT",
     "        content == UNREADABLE || recorded == UNREADABLE -> Match.SAME",
     unit_suite, "a file that cannot be read is never the same, and an empty one is not told by its known digest"),
    ("an environment no key could compare matches", ENVIRONMENT_FINGERPRINT,
     "        return Check(uncomparable?.let(Verdict::Unrecorded) ?: Verdict.Matches, current.ignored)",
     "        return Check(Verdict.Matches, current.ignored)",
     unit_suite, "a keyed secret matches and differs under its key, and without it runs everything naming why"),
    ("test inputs no key could compare match", TEST_INPUTS,
     "        return uncomparable?.let(Verdict::Uncomparable) ?: Verdict.Matches",
     "        return Verdict.Matches",
     dependency_suite, "a secret among the joined properties is a component of its own, and both sides still compare"),
    ("a hidden file that cannot be compared has not moved", WORKING_TREE,
     "if (recorded is Hidden) now is Present && sameHidden(path, recorded.form, now.sha)",
     "if (recorded is Hidden) now is Present",
     unit_suite, "an environment file is kept hidden with a protection, and moves as it did by what a reader can compare"),
    ("a reverted edit to a listed file is withheld", WORKING_TREE,
     "                path in pinned && !ValueDigests.isKeyed(form) -> Unknown",
     "                false -> Unknown",
     unit_suite, "a listed file git tracks that was edited when recorded counts as moved once the edit is reverted"),
    ("what follows a withheld option is hidden with it", VALUE_DIGESTS,
     "            openEnded && !value.isNullOrEmpty() -> UNTOLD",
     "            false -> UNTOLD",
     unit_suite, "a withheld option whose end is not told hides nothing of what follows it"),
    ("text written after a withheld option is not told", VALUE_PARTS,
     "                part.openEnded && ValueDigests.isWithheld(form)",
     "                false && ValueDigests.isWithheld(form)",
     unit_suite, "a withheld option whose end is not told hides nothing of what follows it"),
    ("two secrets that change places compare the same", VALUE_PARTS,
     '            "\\u0001$normalized\\u0001"',
     '            "\\u0001"',
     unit_suite, "two secrets that change places are a change"),
    ("a glob for variables hides a source file", VALUE_DIGESTS,
     "PathGlob.problem(it) == null && PathGlob.matches(it, path)",
     "Glob.matches(it, path)",
     unit_suite, "a glob written for variables hides no source file, and a file is listed by its path or an Ant-style glob"),
    ("a partial recording keeps the rows made without its protection", JVM_RECORDS,
     "            .partition { protection == null || ",
     "            .partition { true || ",
     unit_suite, "a partial recording under a protection drops the rows made without it, and one without keeps all"),
    ("a key short enough to guess is used", VALUE_DIGESTS,
     "require(key.length >= MIN_KEY_LENGTH) {",
     "require(true) {",
     unit_suite, "a key of few different characters is refused as a short one is, and neither is quoted"),
    ("a secret the POM hands on under another name is not told", MAVEN_POM_ORIGINS,
     "written[place].orEmpty().filter { fits(it, value) }",
     "emptySet<String>().filter { fits(it, value) }",
     maven_unit_suite, "what a value was made from is told by what the POM writes at that place, and by nothing that reads alike"),
    ("a value the POM writes more than one way at a place passes for the secret", MAVEN_POM_ORIGINS,
     "if (each.all { span in it }) span else",
     "if (true) span else",
     maven_unit_suite, "a value a place holds more than one way is not told from the secret it equals"),
    ("a variable made from a secret is digested whole", ENVIRONMENT_FINGERPRINT,
     "            values[VARIABLE + name] = view.environment[name]?.let { NamedText.read(it, view.origins, name) }",
     "            values[VARIABLE + name] = view.environment[name]?.let { NamedText.read(it) }",
     unit_suite, "a property handed a listed variable's value under another name is withheld too"),
    ("a POM with a byte order mark tells of no secret", MAVEN_POM_ORIGINS,
     "        starts(0xEF, 0xBB, 0xBF) -> after(3, Charsets.UTF_8)",
     "        starts(0xEF, 0xBB, 0xBF) -> after(0, Charsets.UTF_8)",
     maven_unit_suite, "a POM is read as Maven reads it, by its byte order mark or its declared encoding"),
    ("a POM nobody could read passes for one without expressions", MAVEN_POM_ORIGINS,
     "visit(parsedPom(pom) ?: error(",
     "visit(parsedPom(pom) ?: return@forEach) ; if (false) (error(",
     maven_unit_suite, "a POM that cannot be read is an error, never a value made from nothing"),
    ("a piece of a secret's value is reported as a name", NAMED_TEXT,
     " && left(span)) taken += ",
     " && left(span) && false) taken += ",
     unit_suite, "a piece of a secret's value that reads as a name is not reported as one"),
    ("a withheld option hides what a bracket or a hash sets apart from it", NAMED_TEXT,
     "quoted == null && !WHOLE.matches(",
     "quoted == null && SEPARATOR.containsMatchIn(",
     unit_suite, "a withheld option whose end is not certain never hides a change to what follows it"),
    ("a record made while another project listed the name passes for this project's", VALUE_DIGESTS,
     "(names + \"\\u0001\" + paths + \"\\u0001\" + keyId(key, salt).orEmpty())",
     "((names + paths).distinct().sorted() + keyId(key, salt).orEmpty())",
     unit_suite, "a record made while only another project listed the name says so"),
    ("the file Surefire hands its test JVM every property in is digested", TEST_INPUTS,
     "            .filterNot { SUREFIRE_HAND_OVER.matches(it.substringAfterLast('/')) }\n",
     "",
     dependency_suite, "the files Surefire hands its test JVM, all system properties in one, are no file a test read"),
    ("a listed file git tracks below a build directory is withheld after an edit", WORKING_TREE,
     "        val pinned = tracked.keys + said.tracked.split('\\u0000')",
     "        val pinned = tracked.keys",
     unit_suite, "a listed file git tracks that was edited when recorded counts as moved once the edit is reverted"),
    ("a value is not told by the attribute that names it", MAVEN_EXPRESSIONS,
     "named.takeIf { node.children.isEmpty() }, node.name)",
     "node.name)",
     maven_unit_suite, "a secret in a configuration is named by its element, its attribute, the name beside it, an option or its expression"),
    ("an argument made whole from a property hides its secret from the record", NAMED_TEXT,
     "NamedText(it.text, whole + it.spans)",
     "it",
     unit_suite, "a whole argument made from a secret is told by it, and only the value's part of it is hidden"),
    ("the configuration cache keeps the variables a budgeted recording was configured with", ISOLATED_COMPANION,
     "            task.workingDir = source.workingDir\n",
     "            task.workingDir = source.workingDir\n            task.environment = source.environment\n",
     functional_suite, "a reused configuration cache entry starts both tasks' tests with the variables of now, not of the build that stored it"),
    ("Maven's start file holds a listed file's digest", MAVEN_RECORDING,
     "{ path -> protection.hidesFile(path) }",
     "{ false }",
     maven_suite, "the start file a cache of the maps keeps holds nothing of a listed file"),
    ("the OS version in a system property is compared", ENVIRONMENT_FINGERPRINT,
     '            return osVersionToken?.replace(paths, "<os-version>") ?: paths',
     "            return paths",
     functional_suite, "a property carrying the build's OS version narrows on another kernel, and still differs by the rest"),
    ("yoriwakeExplain stops comparing the environment", EXPLAIN_TASK,
     "        environment?.let { rules ->",
     "        environment?.takeIf { false }?.let { rules ->",
     functional_suite, "a map recorded on another JDK runs everything, names both, and records this one"),
    # The java launcher expands an `@file` argument into the arguments the file holds.
    ("a JVM argument file is not read for the fingerprint", TEST_TASK_WIRING,
     "    val arguments = JvmArgFiles.expand(allJvmArgs, test.workingDir)\n    return ", "    val arguments = allJvmArgs\n    return ",
     functional_suite, "another value of a system property from a JVM argument file runs everything"),
    ("an argument file that cannot be read sets nothing", JVM_ARG_FILES,
     '            ?: return listOf("-D$unreadable$path=${UUID.randomUUID()}")', "            ?: return emptyList()",
     unit_suite, "an argument file that cannot be read matches no other run"),
    ("a VM options file is not read for the fingerprint", JVM_ARG_FILES,
     "            if (!argument.startsWith(VM_OPTIONS_FILE) || leftOut(", "            if (true || leftOut(",
     unit_suite, "a VM options file is read as the JVM reads it, also when an argument file names it"),
    ("a VM options file that cannot be read sets nothing", JVM_ARG_FILES,
     "            else listOf(argument) + read(argument.removePrefix(VM_OPTIONS_FILE), workingDir, VM_OPTIONS_FILE, ::vmOptions)",
     "            else listOf(argument) + read(argument.removePrefix(VM_OPTIONS_FILE), workingDir, VM_OPTIONS_FILE, ::vmOptions)"
     ".filterNot { it.startsWith(\"-D$VM_OPTIONS_FILE\") }",
     unit_suite, "a VM options file that cannot be read matches no other run"),
    # Gradle lists the properties it sets ahead of an argument file and sets them after the JVM
    # starts, so the last value on the list is not always the one a test sees.
    ("a property given twice is compared by its last value only", ENVIRONMENT_FINGERPRINT,
     "                    given.forEachIndexed { i, value ->",
     "                    given.takeLast(1).forEachIndexed { i, value ->",
     unit_suite, "a property given twice is compared by both values"),
    # NEW JDK RELEASES. A class or test JVM newer than a reader of it must be refused by
    # name; without the check the run still forces, but as an unreadable digest or as nothing.
    ("a class above the ceiling is not refused", CLASS_FILE_CEILING,
     "    if (versions.maxMajor > ceiling) return ceilingRefusal(versions, jacocoVersion, jacocoCeiling, facts.jacocoSetting())",
     "    if (false) return ceilingRefusal(versions, jacocoVersion, jacocoCeiling, facts.jacocoSetting())",
     functional_suite, "a class compiled for a newer Java than the plugin reads runs every test"),
    ("the JaCoCo ceiling is ignored", CLASS_FILE_CEILING,
     "    val ceiling = minOf(ClassFileSupport.asmCeiling(), jacocoCeiling)",
     "    val ceiling = ClassFileSupport.asmCeiling()",
     functional_suite, "classes newer than the host's JaCoCo officially instruments run every test"),
    ("a test JVM above the agent's ceiling is not refused", CLASS_FILE_CEILING,
     "    if (jvmMajor != null && jvmMajor > agentCeiling) return testJvmRefusal(jvmMajor, agentCeiling, classes)",
     "    if (false) return testJvmRefusal(jvmMajor!!, agentCeiling, classes)",
     functional_suite, "a test JVM newer than the agent reads runs every test"),
    # A map is only as good as the oldest JaCoCo that recorded it, and a run's records only as good
    # as the JaCoCo capturing them; the bundled agent replaces only Gradle's default.
    ("the ceiling ignores the map's recorded JaCoCo", CLASS_FILE_CEILING,
     "    val jacocoCeiling = jacocoVersion?.let { minOf(majorCeiling(it.capturing), majorCeiling(it.recorded)) }",
     "    val jacocoCeiling = jacocoVersion?.let { majorCeiling(it.capturing) }",
     unit_suite, "a map that does not say which JaCoCo recorded it is judged by the host's, and lifted by a recording run"),
    ("the ceiling ignores this run's capturing JaCoCo", CLASS_FILE_CEILING,
     "    val jacocoCeiling = jacocoVersion?.let { minOf(majorCeiling(it.capturing), majorCeiling(it.recorded)) }",
     "    val jacocoCeiling = jacocoVersion?.let { majorCeiling(it.recorded) }",
     unit_suite, "a run captured by a JaCoCo older than the map's is judged by its own"),
    ("a merge keeps the newer recorded JaCoCo", COVERAGE_DECODER,
     "        return if (java(b) < java(a)) b else a",
     "        return if (java(b) > java(a)) b else a",
     unit_suite, "a dating capture names its own JaCoCo and a merge keeps the older"),
    ("a pinned toolVersion is replaced by the bundled agent", JACOCO_SWAP,
     "        if (toolVersion == null || toolVersion != default || java == null || bundled == null) return null",
     "        if (toolVersion == null || java == null || bundled == null) return null",
     unit_suite, "a version the build chose is never replaced"),
    ("the agent backstop does not force", SELECTOR,
     "            return Decision.fullRun(reason, Decision.FullRunKind.TEST_JVM_UNSUPPORTED, knownTestIds);",
     "            ;",
     agent_suite, "an over-ceiling JVM runs every test"),
    # THE SCHEDULED FULL RUN. Past the configured bound a selecting run runs everything; an
    # unreadable count is due, or a broken counter would postpone the bound forever.
    ("the scheduled full run never falls due", SCHEDULE,
     "        if (!mapExists) return null",
     "        if (true) return null",
     functional_suite, "the Nth build after a full run runs every test and starts the count again"),
    ("an unreadable count reads as zero", SCHEDULE,
     '            val n = countIn(count) ?: return "the count of builds since the last full run ($COUNT_FILE) could not be read"',
     "            val n = countIn(count) ?: 0",
     functional_suite, "a count that cannot be read runs every test and says so"),
    # The sharded sweep: the merge, the slicing, and a shard's reuse of the recording job.
    ("the merge accepts a sweep missing a shard", "bench/merge.py",
     "    if missing:\n        raise Refused(f\"{recording['project']}: no output from \"",
     "    if False:\n        raise Refused(f\"{recording['project']}: no output from \"",
     sharding_suite, "a missing shard"),
    ("the merge mixes rows measured under another selector", "bench/merge.py",
     "            if data.get(stamp) != recording.get(stamp):",
     "            if False:", sharding_suite, "a mixed selector"),
    ("the merge keeps rows past the narrowed target", "bench/merge.py",
     "        if run.narrowed_target_reached(kept, accepted.get(\"narrowed_target\")):",
     "        if False:", sharding_suite, "not the prefix ending at the row that reached the target"),
    ("the merge publishes an arm that asked no recall question", "bench/merge.py",
     "    if not possible:", "    if False:", sharding_suite, "an arm that asked nothing"),
    ("the recall block subtracts order-dependent misses from missed", "bench/merge.py",
     '            "missed": missed, "order_dependent": order_dependent,',
     '            "missed": missed - order_dependent, "order_dependent": order_dependent,',
     sharding_suite, "the recall block"),
    ("a project's failing tests cover for a build yoriwake broke earlier", "bench/first_build.py",
     "    if got >= plain:",
     "    if plain != PASSED:", sharding_suite,
     "a build broken before the tests, of a project with failing tests"),
    ("a sweep's first build applies no plugin", "bench/run.py",
     "[*(INIT_SCRIPT_ARGS if with_yoriwake else off), task_path,",
     "[*([] if with_yoriwake else off), task_path,", sharding_suite, "the builds applied yoriwake as"),
    ("a sweep's first build finds the jars of an earlier one", "bench/run.py",
     "            first_build.clean(checkout, names, remove_tree)\n", "            pass\n", sharding_suite,
     "a build found an earlier one's jars"),
    ("the same-build check does not look at what a task did", "scripts/same_build.py",
     'KINDS = ("exit", "failure", "task", "test",', 'KINDS = ("exit", "failure", "test",', same_build_suite,
     "a changed task gave []"),
    ("the same-build check accepts an entry no job used", "scripts/same_build.py",
     "            if idle:\n", "            if False:\n", same_build_suite, "idle: judged []"),
    ("the same-build check lets a selecting build leave out a failing test", "scripts/same_build.py",
     """            if "failed: " in end and "failed: " not in having["test"].get(name, "")]""",
     """            if "failed: " in end and "failed: " not in having["test"].get(name, "failed: ")]""", same_build_suite,
     "with {}, lost []"),
    ("the dependency pack keeps the plugin under test", "bench/deps_pack.py",
     "        return tuple(parts[:3]) != PLUGIN_GROUP", "        return True", sharding_suite,
     "the pack holds"),
    ("a slice is planned around a row no job can finish", "bench/shard.py",
     "        if overhead + seconds > JOB_LIMIT_SECONDS:", "        if False:", sharding_suite,
     "a row longer than a job's limit was planned"),
    ("a recording run without a map passes on to its shards", "bench/run.py",
     "    if not recording or capture_map:", "    if True:", python_suite,
     "a recording run without a map was not refused"),
    ("a build killed at the timeout passes as one that ran", "bench/process.py",
     "                return STALLED, round(time.time() - started, 1)\n            size = ",
     "                return -1, round(time.time() - started, 1)\n            size = ", process_suite,
     "a build killed at the timeout was not dumped and filed as stalled"),
    ("the harness goes on while a killed build's daemon still writes", "bench/run.py",
     "    if result[0] == STALLED:\n        stop_daemons(checkout)",
     "    if result[0] == STALLED:\n        pass", python_suite,
     "a build that returned"),
    ("a shard measures a list drawn under another grammar", "bench/run.py",
     "        if accepted.get(key) != stamps.get(key):", "        if False:", python_suite,
     "a list drawn under another grammar was accepted"),
    ("a shard times its rows as if it were the first", "bench/run.py",
     "    return [(path, kind, index) for path, kind, index, _ in accepted[\"targets\"][start:end]], start",
     "    return [(path, kind, index) for path, kind, index, _ in accepted[\"targets\"][start:end]], 0",
     python_suite, "so its timed rows would be chosen as if it were first"),
    ("a shard copies its fixture afresh, as a commit the map cannot relate to", "bench/run.py",
     "        if keep_state and os.path.isdir(os.path.join(path, \".git\")):",
     "        if False:", python_suite, "discarded the recording job's map"),
    ("a CI row stops naming its runner and job", "bench/run.py",
     "    if os.environ.get(\"GITHUB_ACTIONS\") != \"true\":", "    if True:", python_suite,
     "the CI stamp is"),
    ("the workflow's plan drops the reduced arm's ground truth", "bench/sweep_corpus.py",
     "                                        ground_truth=ground_truth_for(name, args.arm,\n"
     "                                                                      args.ground_truth))[2:]}",
     "                                        ground_truth=args.ground_truth)[2:]}",
     sweep_suite, "the reduced arm's rules were not carried"),
    ("a change to selection logic alone is swept rather than replayed", "bench/tier.py",
     "    elif all(path.startswith(SELECTION) for path in selector):", "    elif False:",
     sharding_suite, "expected replay"),
    ("a capture rewrite is swept as a small capture change", "bench/tier.py",
     "    if major_release or CAPTURE_SESSION in selector:", "    if major_release:",
     sharding_suite, "expected full"),
    ("a replay that replayed nothing passes", "bench/replay_decisions.py",
     "    if not any(e[\"verdict\"] != \"not-replayed\" for e in results):", "    if False:",
     replay_suite, "a replay of zero rows passed"),
    ("the time chart takes a ratio across two jobs", "bench/readme_charts.py",
     "    return row.get(\"full_ci\", row.get(\"ci\")) == row.get(\"ci\")", "    return True",
     sweep_suite, "a ratio whose arms ran in two jobs was drawn into the median"),
    ("the time chart quotes absolute seconds from a shared runner", "bench/readme_charts.py",
     "    on_ci = any(r.get(\"ci\") for p in drawn.values() for r in p[\"rows\"])",
     "    on_ci = False", sweep_suite, "quoted an absolute time measured on a shared runner"),
    ("the headline drops an unstable test from its missed list", "bench/readme_charts.py",
     '            for test in r.get("missed") or []:',
     '            for test in [t for t in r.get("missed") or [] if t not in unstable]:',
     sweep_suite, "an unstable miss"),
    # A shard's rows, and what the scan reads.
    ("a stalled row on a shard carries no kind or index", "bench/run.py",
     '            row.setdefault("kind", kind)\n', "            pass\n", python_suite,
     "a stalled row was not stamped"),
    ("the merge keeps rejections drawn past the narrowed target", "bench/merge.py",
     "                   else entry[3] < len(kept))]",
     "                   else True)]", sharding_suite,
     "rejections after truncation"),
    ("the scan skips a file whose name git quotes", "bench/scan_private.py",
     '        hits += scan_added(sha, git(root, "-c", "core.quotePath=false", "show", "--format=",',
     '        hits += scan_added(sha, git(root, "show", "--format=",', scan_suite,
     "in a file git quotes was not scanned"),
    ("the scan passes a path it cannot read", "bench/scan_private.py",
     '            hits.append(f"commit {sha[:9]} {line[4:]}: unscannable path: rename it")',
     "            pass", scan_suite, "a path git must still quote passed unscanned"),
    ("the scan stops reading a pull request's title and body", "bench/scan_private.py",
     '    return scan_text(label, text or "", message_rules(fork))', "    return []", scan_suite,
     "a plan id in a pull request title passed"),
    ("the scan lets every branch name the assistant in a message", "bench/scan_private.py",
     '    return [rule for rule in MESSAGE_RULES if rule[0] != "assistant"] if fork else MESSAGE_RULES',
     '    return [rule for rule in MESSAGE_RULES if rule[0] != "assistant"]', scan_suite,
     "the assistant named in a commit message on a branch here passed"),
    # The changelog check: a line under a released version, the release entry it must let through,
    # and the workflow that runs it.
    ("the changelog check stops refusing a released version", ".github/ci.py",
     "        if version in released:", "        if False:", ci_suite,
     "a line added under 0.2.0 should be one problem"),
    ("the changelog check reads released versions after the change", ".github/ci.py",
     "    released = {match.group(1) for match in map(VERSION_HEADING.match, before.split(\"\\n\")) if match}",
     "    released = {match.group(1) for match in map(VERSION_HEADING.match, after.split(\"\\n\")) if match}",
     ci_suite, "a release entry was refused"),
    # The paths verify.yml's jobs are scoped by: a path no list names must run everything.
    ("an unlisted path narrows verify's jobs", ".github/ci.py",
     '        else:\n            return {"unit": True, "maven": True, "gradle": True}',
     "        else:\n            continue", ci_suite, "should be (True, True, True)"),
    # A push to main skips a job group only for the tree its pull request's run tested.
    ("a push to main reuses a run that tested another tree", ".github/ci.py",
     "    if tested_tree(log) != tree:", "    if tested_tree(log) is None:", ci_suite,
     "the run tested another tree:"),
    # Changelog fragments: the check that reads each one a change adds, the join at release, and the
    # tag that refuses one left unjoined.
    ("the changelog check stops reading fragments", ".github/ci.py",
     "            problems += fragment_problems(path, text)", "            pass", ci_suite,
     "the changelog check passed an added invalid fragment"),
    ("a fragment passes under a section the changelog does not use", ".github/ci.py",
     "            if section not in FRAGMENT_SECTIONS:", "            if False:", ci_suite,
     "should fail with 'is not one of the sections'"),
    ("the join leaves its fragments behind", ".github/ci.py",
     "        os.remove(path)", "        pass", ci_suite, "the join left fragments behind"),
    ("a tag publishes with a fragment left unjoined", ".github/workflows/release.yml",
     '            [ -z "$left" ] || {', "            true || {", ci_suite,
     "holding ['a.md'] was let through"),
    # A rehearsal attests the files only when every suite passed on them: the jobs it waits for, the
    # comparison of each job's own build with them, and the classes a shard is held to.
    ("a rehearsal attests without waiting for the Maven suite", ".github/workflows/release.yml",
     "    needs: [verify, suite-unit, suite-gradle, suite-gradle-nine, suite-maven]\n",
     "    needs: [verify, suite-unit, suite-gradle, suite-gradle-nine]\n", ci_suite,
     "`attest-rehearsal` waits for `[verify, suite-unit, suite-gradle, suite-gradle-nine]`"),
    ("a rehearsal attests whatever its suites said", ".github/workflows/release.yml",
     "    needs: [verify, suite-unit, suite-gradle, suite-gradle-nine, suite-maven]\n    if: github",
     "    needs: [verify, suite-unit, suite-gradle, suite-gradle-nine, suite-maven]\n    if: always() && github", ci_suite,
     "`attest-rehearsal` runs `if: always()"),
    # A publishing job holds its files against the list in `verify`'s output, and `verify` lists and
    # uploads them before any test runs.
    ("a publishing job trusts the list beside the files", ".github/workflows/release.yml",
     "They alone are not listed.\n      - name: check the files against their checksums\n        env:\n"
     "          SUMS: ${{ needs.verify.outputs.sums }}\n        run: |\n          [ -n \"$SUMS\" ] &&",
     "They alone are not listed.\n      - name: check the files against their checksums\n        env:\n"
     "          SUMS: ${{ needs.verify.outputs.sums }}\n        run: |\n          true ||", ci_suite,
     "`github-release` accepts an artifact replaced with its list"),
    ("a publishing job signs a file nobody listed", ".github/workflows/release.yml",
     '          [ -z "$unlisted" ] || { echo "the artifact holds files verify did not list: $unlisted"; exit 1; }\n'
     "      # A re-run after the Portal",
     "      # A re-run after the Portal", ci_suite, "`publish` accepts a-extra.jar beside the listed files"),
    ("a tag tests before its files are listed", ".github/workflows/release.yml",
     "      - name: build the release files without the suites\n",
     "      - name: test first\n        run: python3 .github/test_ci.py\n"
     "      - name: build the release files without the suites\n", ci_suite, "the files uploaded before any test"),
    ("a suite job accepts files of other bytes", ".github/release_reuse.py",
     "            if here != digest:", "            if False:", ci_suite,
     "yoriwake-agent.jar changed, or did not name it"),
    ("a shard passes without one of its classes", ".github/functional_shards.py",
     'for name in sorted(expected - ran)] \\\n', 'for name in sorted(expected - ran) if False] \\\n', ci_suite,
     "a shard with another shard's class alone was reported as"),
    # What ships is built from pinned bytes, whoever serves them: the repositories are compared before a
    # file is pinned, and a wrong checksum ends the release's download.
    ("a file is pinned though Central and its mirror disagree", ".github/pin_dependencies.py",
     "    if central != mirror:", "    if False:", ci_suite, "a mirror with other bytes"),
    ("bytes no repository holds are pinned", ".github/pin_dependencies.py",
     "    if unknown:\n        raise ValueError", "    if False:\n        raise ValueError", ci_suite, "bytes no repository holds"),
    ("a published version is pinned again with other bytes", ".github/pin_dependencies.py",
     "        if key in before and not set(values) <= set(before[key][0]):", "        if False:", ci_suite,
     "a pinned version served with other bytes"),
    ("a wrong checksum is taken for a download to try again", ".github/ci.py",
     "    if CHECKSUM_REFUSED not in output:\n        return False", "    if True:\n        return False", ci_suite,
     "does not name the command that repairs it"),
    ("a mirror that fails is asked for the rest of the job", ".github/ci.py",
     "    if code != 0 and blamed and drop_central_mirror(gradle_home):", "    if False:", ci_suite,
     "a 429 of the mirror"),
    ("the changelog workflow stops running the check", ".github/workflows/changelog.yml",
     '        run: python3 .github/ci.py changelog "$BASE" "$HEAD"', "        run: true", ci_suite,
     "no step runs the changelog check"),
    # The revert set: which commits it reverts, how, and in what order.
    ("a test-compile failure counts as build-failed again", "bench/revert.py",
     '    if compiles:\n        return "test-compile"', '    if compiles:\n        return None',
     revert_suite, "read as None, not test-compile"),
    ("a revert reaches paths outside the source roots", "bench/revert.py",
     "    paths = sorted({p for _, old, new in changes for p in (old, new) if _under(p, roots)})",
     "    paths = sorted({p for _, old, new in changes for p in (old, new)})",
     revert_suite, "the revert reaches beyond the roots"),
    ("a reverse patch that does not apply takes a slot", "bench/revert.py",
     "    if not applies(checkout, text):", "    if False:", revert_suite,
     "a commit whose lines a later commit changed was drawn"),
    ("one patch reverted twice is drawn twice", "bench/revert.py",
     '        if candidate.get("patch_id") in seen:', "        if False:", revert_suite,
     "of the two identical patches were drawn"),
    ("a stratum is drawn out before the next is reached", "bench/revert.py",
     "            if by_stratum[name]:\n                ordered.append(by_stratum[name].pop(0))",
     "            while by_stratum[name]:\n                ordered.append(by_stratum[name].pop(0))",
     revert_suite, "a stratum was drawn twice before every one was drawn once"),
    ("the revert draw reads whether a row missed", "bench/revert.py",
     "    reached = sum(1 for row in rows if counts_toward(row))",
     '    reached = sum(1 for row in rows if counts_toward(row) and not row.get("missed"))',
     revert_suite, "missed set changed the draw"),
    ("a second revert shortfall widens the window again", "bench/revert.py",
     "    if WIDENED_WINDOW not in by_window:", "    if True:", revert_suite,
     "a second shortfall widened again"),
    ("a failed compile task with no compiler diagnostic is a revert rejection", "bench/revert.py",
     "    if compiles and not DIAGNOSTIC.search(log):", "    if False:", revert_suite,
     "Java heap space' read as main-compile"),
    ("an unresolved dependency is a revert rejection", "bench/revert.py",
     "    if UNRESOLVED.search(log):\n        return None", "    if False:\n        return None",
     revert_suite, "Could not resolve all files"),
    ("a revert row is labelled several-modules for code it left in place", "bench/revert.py",
     '        dropped.add("several-modules")', "        pass", revert_suite,
     "which it left in place"),
    ("a main-compile revert rejection is retried as the full revert", "bench/revert.py",
     '    if reason != "test-compile":', "    if reason is None:", revert_suite,
     "a main-compile failure gave"),
    ("a revert results file is held to the shared rejection ceiling", "bench/corpus_state.py",
     '    if rejected and data.get("target_shapes") != run.REVERT_SET \\',
     "    if rejected and True \\", corpus_suite, "offered in revert/v1 read"),
    ("every set skips the shared rejection ceiling", "bench/corpus_state.py",
     '    if rejected and data.get("target_shapes") != run.REVERT_SET \\',
     "    if rejected and False \\", corpus_suite, "offered in recall-arm read"),
    # The `forcing/v1` set: its generators, the cap a project, the Groovy gate and the flag-off
    # finding.
    ("a resource edit lands on a continued properties line", FORCING_MUTATIONS,
     '            if not above.endswith("\\\\"):', "            if True:", mutations_suite,
     "a value continued over two lines is left alone"),
    ("the services edit empties a file naming one provider", FORCING_MUTATIONS,
     "    if len(providers) < 2 or index >= len(providers):",
     "    if index >= len(providers):", mutations_suite, "and is never emptied"),
    ("the build-script edit takes a script outside the measured module", FORCING_MUTATIONS,
     '        relative = f"{module}/{name}" if module else name', "        relative = name",
     mutations_suite, "the measured module's script is the one drawn"),
    ("the build-script property is named where the fingerprint never looks", FORCING_MUTATIONS,
     'PROPERTY = ("mutation.marker", "true")', 'PROPERTY = ("yoriwake.mutated", "true")',
     mutations_suite, "which its fingerprint leaves out"),
    ("groovy-body globs no Groovy source", POOL_MUTATIONS,
     '        paths = glob.glob(os.path.join(base, "**", "*.groovy"), recursive=True)',
     '        paths = glob.glob(os.path.join(base, "**", "*.java"), recursive=True)', mutations_suite,
     "a .groovy source under the roots is globbed"),
    ("the groovy-body edit goes braceless", POOL_MUTATIONS,
     '    _write(path, _entry(text, match, ("if (true) {", "    " + throw, "}")))\n'
     '    return match.group("name")',
     '    _write(path, _entry(text, match, ("if (true) " + throw,)))\n'
     '    return match.group("name")',
     mutations_suite, "the second method throws at its entry"),
    ("a forcing family draws a second row a project", FORCING_MUTATIONS,
     "    return rows >= limit", "    return rows > limit", mutations_suite,
     "a second row of a family is not drawn"),
    ("a forcing family is drawn out before the next is reached", FORCING_MUTATIONS,
     "            if by_family[family]:\n                ordered.append(by_family[family].pop(0))",
     "            while by_family[family]:\n                ordered.append(by_family[family].pop(0))",
     mutations_suite, "every family's first draw comes before any second"),
    ("a narrowing flag leaves the forcing rows flag-off", FORCING_MUTATIONS,
     '        if name in NARROWING_FLAGS and value.strip().lower() != "false":',
     "        if False:", mutations_suite, "a narrowing flag makes the rows a flag-on population"),
    ("groovyc's startup failure reads as build-failed", PY_SRC,
     '    return ("error:" in log or "Compilation error" in log or "startup failed:" in log',
     '    return ("error:" in log or "Compilation error" in log', mutations_suite,
     "groovyc's startup failed: is a rejection"),
    ("Gradle's Groovy compile banner reads as build-failed", PY_SRC,
     "            or BANNER_COMPILE_FAILURE.search(log) is not None)",
     "            or False)", mutations_suite,
     "Gradle's Groovy Compilation failed banner is a rejection"),
    ("Gradle's Scala compile banner reads as build-failed", PY_SRC,
     "(?:Groovy|Scala)'[^", "(?:Groovy)'[^", mutations_suite,
     "Gradle's Scala Compilation failed banner is a rejection"),
    ("a Java failure beside a Scala task that passed is a rejection", PY_SRC,
     "            or BANNER_COMPILE_FAILURE.search(log) is not None)",
     '            or ("Compilation failed" in log and "Scala" in log)'
     "\n            or BANNER_COMPILE_FAILURE.search(log) is not None)",
     mutations_suite, "a Java failure beside a Scala task that passed stays build-failed"),
    ("scala-body globs no Scala source", POOL_MUTATIONS,
     '        paths = glob.glob(os.path.join(base, "**", "*.scala"), recursive=True)',
     '        paths = glob.glob(os.path.join(base, "**", "*.java"), recursive=True)', mutations_suite,
     "a .scala source under the roots is globbed"),
    ("a Scala draw takes its rows from one file", POOL_MUTATIONS,
     "    return (target_ordering.by_reach(others, reach, seed)",
     "    return target_ordering.by_reach(targets, reach, seed) or (\n"
     "        target_ordering.by_reach(others, reach, seed)", mutations_suite,
     "the first three rows are a hub, a mid and a leaf"),
    ("a pool run orders its draw as the default set does", PY_SRC,
     "    if pool:\n        return pool_mutations.by_coverage(",
     "    if False:\n        return pool_mutations.by_coverage(", mutations_suite,
     "a pool run draws in that order, its Scala files covered"),
    ("a Scala project's preflight has no file to edit", PY_SRC,
     '                 if kind == "scala-body"])', '                 if kind == "body"])',
     mutations_suite, "a project with no body target has its Scala files for the preflight"),
    ("a string nested in a Scala interpolation reads as code", POOL_MUTATIONS,
     '        if interpolated and text.startswith("${", position):', "        if False:",
     mutations_suite, "every method with a body is a target, and no other"),
    ("scala-body edits an abstract method's successor", POOL_MUTATIONS,
     "                if typed or not re.match(r\"\\s*\\(\", code[position:]):\n"
     "                    return None",
     "                if False:\n                    return None", mutations_suite,
     "every method with a body is a target, and no other"),
    ("a dependency revert also reverts code", FORCING_MUTATIONS,
     "    if not paths or None in kinds.values():", "    if not paths:", revert_suite,
     "the version-only commits drawn were"),
    ("a build-script line that moves no version is a dependency revert", FORCING_MUTATIONS,
     "    return all(VERSION_LINE.search(line[1:]) for line in changed)",
     "    return True", revert_suite, "the version-only commits drawn were"),
    ("a commit that adds a dependency is a dependency revert", FORCING_MUTATIONS,
     "    if not changed or removed * 2 != len(changed):", "    if not changed:", revert_suite,
     "the version-only commits drawn were"),
    ("an unresolved artifact is build-failed for a dependency revert", FORCING_MUTATIONS,
     '    if revert.UNRESOLVED.search(log):\n        return "dependency-resolution"',
     '    if False:\n        return "dependency-resolution"', revert_suite,
     "not dependency-resolution"),
    ("a forcing row that narrowed with the flags off passes the recall gate",
     "bench/assert_recall.py",
     '        if narrowed and population == "flag-off":', "        if False:", sweep_suite,
     "a narrowed forcing row with flags [] exited 0"),
    ("a forcing results file is held to the shared rejection ceiling", "bench/corpus_state.py",
     '            and data.get("target_shapes") != run.FORCING_SET \\\n', "", corpus_suite,
     "offered in forcing/v1 read"),
    ("the forcing set sweeps the whole corpus", "bench/sweep_corpus.py",
     "    if args.set == run.FORCING_SET:", "    if False:", sweep_suite, "forcing/v1 planned"),
    ("the forcing set is stamped with the default grammar digest", PY_SRC,
     '                     FORCING_SET: ("bench/forcing_mutations.py", "bench/revert.py",',
     '                     "unused": ("bench/forcing_mutations.py", "bench/revert.py",',
     python_suite, "the forcing set is stamped with another set's grammar digest"),
    ("a forcing row the selector narrowed onto every test reads as forced",
     "bench/assert_recall.py",
     '    return narrowed_at_all(finding) or finding.get("decision_outcome") == "narrowed"',
     "    return narrowed_at_all(finding)", corpus_suite, "a forcing file with flags [] read"),
    ("a forcing file that narrowed with the flags off is not dirty", "bench/corpus_state.py",
     '        if escaped and population == "flag-off":\n            return {**entry, "verdict": DIRTY,',
     '        if False:\n            return {**entry, "verdict": DIRTY,', corpus_suite,
     "a forcing file with flags [] read"),
    ("a forcing survey prints a recall composition", "bench/corpus_state.py",
     '    if shape_set == run.FORCING_SET:\n        print(f"\\nCOMPOSITION: none',
     '    if False:\n        print(f"\\nCOMPOSITION: none', corpus_suite,
     "a forcing survey printed a recall composition"),
    ("the forcing set runs on the reduced arm", "bench/sweep_corpus.py",
     '    if args.set == run.FORCING_SET and args.arm == "reduced":', "    if False:",
     sweep_suite, "forcing/v1 ran on the reduced arm"),
    # `pool/v1`'s family round-robin, its per-family stops and the learned order.
    ("the draw reads whether a row missed", FAMILY_ORDER,
     '    reached = sum(1 for row in findings if row.get("kind") == kind and counts_toward(row))',
     '    reached = sum(1 for row in findings if row.get("kind") == kind and counts_toward(row)\n'
     '                  and not row.get("missed"))', order_suite,
     "flipping every row's missed set changed the draw"),
    ("a family gets a second draw before every family got one", FAMILY_ORDER,
     "    families = sorted(queues, key=lambda family: _rank(seed, family))",
     "    return [t for f in sorted(queues, key=lambda f: _rank(seed, f)) for t in queues[f]]",
     order_suite, "not one of each family"),
    ("a family stops at the project's target, not its own", FAMILY_ORDER,
     '    reached = sum(1 for row in findings if row.get("kind") == kind and counts_toward(row))',
     "    reached = sum(1 for row in findings if counts_toward(row))", order_suite,
     "stopped with body instead of at its own cap"),
    ("a family's row cap counts every family's rows", FAMILY_ORDER,
     "    if family_rows(kind, findings, recorded) >= cap:",
     "    if len(findings) + len(recorded) >= cap:", order_suite,
     "did not stop at the cap of 3"),
    ("the learned order ranks an archived target", FAMILY_ORDER,
     "    fresh = [t for t in ordered if t not in archived]",
     "    fresh, archived = list(ordered), set()", order_suite,
     "an archived target was ranked"),
    ("the learned order is stamped as the round-robin", FAMILY_ORDER,
     '    return f"{ORDERING}+{LEARNED}" if adopted else ORDERING', "    return ORDERING",
     order_suite, "the learned order is stamped as the round-robin"),
    ("a pool merge stops every family at the project's target", "bench/merge.py",
     '    pool = recording.get("target_shapes") == run.POOL_SHAPES',
     "    pool = False", order_suite, "the merge kept"),
    ("a pool merge keeps a rejection drawn after its family's last row", "bench/merge.py",
     "               if (entry[3] <= stopped_at.get(entry[1], len(ordered)) if pool",
     "               if (entry[3] < stopped_at.get(entry[1], len(ordered)) if pool", order_suite,
     "a rejection drawn after its family stopped was kept, or one before dropped"),
    ("a pool merge keeps the recording job's empty family counters", "bench/merge.py",
     "    if pool and stops is not None:", "    if False:", order_suite,
     "the merged file's family counters are not a single job's"),
    ("a recording job's family cap ignores the targets it accepted", FAMILY_ORDER,
     "            + sum(1 for entry in recorded if entry[1] == kind))", "            )",
     order_suite, "a family with its cap of targets accepted still draws"),
    ("the accepted list does not carry the pool's family target", PY_SRC,
     '                   "family_target": (RUN_STAMPS.get("family_order") or {}).get("target"),',
     '                   "family_target": None,', order_suite,
     "the accepted list has family_target"),
    ("a sharded pool run takes a timing cap", PY_SRC,
     "    if sharding and args.timing_cap is not None and args.shapes == POOL_SHAPES:",
     "    if False:", python_suite, "with --timing-cap was not refused"),
    ("a sharded pool plan takes a timing cap", "bench/sweep_corpus.py",
     "        if args.set == run.POOL_SHAPES and timed:", "        if False:", sweep_suite,
     "pool/v1 was planned with a timing cap on a sharded run"),
    ("the order replay reads whether a row missed", REPLAY_ORDER,
     "    return run.counts_toward_narrowed_target(row)",
     '    return run.counts_toward_narrowed_target(row) and not row.get("missed")', order_suite,
     "every row's missed set flipped changed the comparison"),
    ("a project losing its last miss-possible row does not block adoption", REPLAY_ORDER,
     '                             and not result["projects_losing"])', ")", order_suite,
     "a family where a project loses its last such row was adopted"),
    ("the pool's draw order is not in its grammar digest", PY_SRC,
     '{POOL_SHAPES: ("bench/pool_mutations.py", "bench/family_order.py",',
     '{POOL_SHAPES: ("bench/pool_mutations.py",', python_suite,
     "a change to family_order.py left the pool's grammar digest alone"),
    # The docs' claims about names. Each starts where the claim does: a doc that names something
    # the code lacks, or code that gains something the doc does not name.
    ("the reference's Properties table lists a flag Settings does not read", COMMANDS_DOC,
     "| `yoriwake.base=<ref>` |", "| `yoriwake.baseRef=<ref>` |", reference_suite,
     "every property the table lists is read"),
    ("Settings reads a flag the reference's Properties table does not list", SETTINGS,
     '        const val BASE = SettingNames.BASE\n',
     '        const val BASE = SettingNames.BASE\n        const val BASE_REF = "yoriwake.baseRef"\n',
     reference_suite, "every flag the plugin reads is listed"),
    ("the reference names a -P flag Settings does not read", REFERENCE_DOC,
     "**`-Pyoriwake.fullRun`**", "**`-Pyoriwake.fullrun`**", reference_suite,
     "every -P flag the docs name is read"),
    ("the plugin reads a Gradle property outside Settings", YORIWAKE_PLUGIN,
     "public fun isDisabled(project: Project): Boolean = Settings.of(project).disabled",
     "public fun isDisabled(project: Project): Boolean =\n"
     "            project.providers.gradleProperty(Settings.DISABLED).isPresent", reference_suite,
     "only Settings reads Gradle properties"),
    ("the reference names a -D property the plugin never names", REFERENCE_DOC,
     "`-Dpts.enabled=true`", "`-Dpts.enable=true`", reference_suite,
     "every -D flag the reference names is in the code"),
    ("the plugin reads a system property of the daemon", SETTINGS,
     "            return Settings({ project.providers.gradleProperty(it).orNull }) { passed[it] }",
     "            return Settings({ project.providers.gradleProperty(it).orNull ?: project.providers.systemProperty(it).orNull }) { passed[it] }",
     reference_suite, "the plugin reads no undocumented -D flag"),
    ("the extension's enabled defaults to false", YORIWAKE_PLUGIN,
     "enabled.convention(true)", "enabled.convention(false)", reference_suite,
     "each extension default is the table's"),
    ("the reference's extension table gives a property another type", COMMANDS_DOC,
     "| `fullRunEveryDays` | `Int` |", "| `fullRunEveryDays` | `Long` |", reference_suite,
     "each extension property has the table's type"),
    ("the reference's extension table leaves a property out", COMMANDS_DOC,
     "| `notReadByTests` | `List<String>` |", "| `notReadByTest` | `List<String>` |",
     reference_suite, "every extension property is listed"),
    ("an extension example sets a property the table does not list", COMMANDS_DOC,
     "    fullRunEveryDays = 7   ", "    fullRunEveryWeeks = 1  ", reference_suite,
     "every extension example names only listed properties"),
    ("the contract leaves a published token out", CONTRACT_DOC,
     "`git-unavailable`, ", "", reference_suite, "the contract lists every published token"),
    ("the contract lists a token the code does not publish", CONTRACT_DOC,
     "| framework | `junit-platform` |", "| framework | `junit-platform`, `junit-vintage` |",
     reference_suite, "the contract lists no other token"),
    ("the reference quotes a reason the code does not have", REFERENCE_DOC,
     "| `not-in-map` |", "| `not-in-the-map` |",
     reference_suite, "every quoted name exists in the code"),
    ("the reference lists a map file the code does not write", REFERENCE_DOC,
     "- `selection.tsv`:", "- `selections.tsv`:",
     reference_suite, "every quoted file exists in the code"),
    ("the reference's Tasks table leaves a registered task out", COMMANDS_DOC,
     "| `yoriwakeDecode<Task>` |", "| `yoriwakeDecoder<Task>` |",
     reference_suite, "every registered task is listed"),
    ("the reference's Tasks table names a task the plugin does not register", COMMANDS_DOC,
     "| `yoriwakeAudit<Task>` |", "| `yoriwakeAudits<Task>` |", reference_suite,
     "every task the docs name is registered"),
    ("the reference quotes a printed line the code does not print", REFERENCE_DOC,
     "`:test map updated: N records captured, M known`", "`:test map refreshed: N records captured, M known`",
     reference_suite, "every printed line is printed"),
    # forkCount=0 runs Surefire inside Maven's own JVM, which no agent joins: it must be declined
    # by name rather than wired and silently capture nothing.
    ("forkCount 0 is not declined", MAVEN_DECLINES,
     "        if (forkCount != null && forks(forkCount) == 0) {",
     "        if (false) {",
     maven_suite, "forkCount 0 runs Surefire inside Maven's own JVM and is declined"),
    # Android is supported on Gradle only: a module the android-maven-plugin packages is declined by
    # name rather than wired.
    ("a module with Android packaging is not declined", MAVEN_DECLINES,
     "        if (project.packaging in ANDROID_PACKAGINGS) {",
     "        if (false) {",
     maven_suite, "a module with Android packaging is declined"),
    # Surefire fails its mojo when a test fails, and the decode must run then too, as Gradle's
    # finalizer does: otherwise a failing capture never reaches the map.
    ("the Maven decode does not run after a failed test", MAVEN_LISTENER,
     "    override fun mojoFailed(event: ExecutionEvent) {\n        hooks.forEach { it.ended(event, succeeded = false) }\n",
     "    override fun mojoFailed(event: ExecutionEvent) {\n",
     maven_suite, "a run with a failing test still decodes and dates the map"),
    # Classes this session did not compile cannot be vouched for, so their run captures nothing.
    ("a Maven run that compiled nothing captures", MAVEN_RECORDING,
     "        if (!compiledHere(project)) {",
     "        if (false) {",
     maven_suite, "a goal typed on its own did not compile the classes and captures nothing"),
    # A reactor module this invocation did not build came from a repository: its bytes are not the
    # checkout's, so the run must not stamp them at HEAD.
    ("a Maven run against a module from a repository captures", MAVEN_RUN_DECLINES,
     "        if (facts.fromRepository.isNotEmpty()) {",
     "        if (false) {",
     maven_suite, "a module built against a reactor module from a repository captures nothing"),
    # A `-D` version property, a version range or an updated SNAPSHOT resolves another jar with no
    # changed path: the capture must record the dependencies for a selecting run to compare.
    ("a Maven capture records no dependencies", MAVEN_RECORDING,
     "ClasspathFiles.table(classpath, buildDirs, root, dependencyHomes(session), text = text)",
     "ClasspathFiles.walk(classpath, buildDirs, root, text = text)",
     maven_suite, "a dependency a version property resolves to another version runs every test"),
    # Surefire hands the JUnit Platform its parallel switch through its own parameters: missed there,
    # interleaved tests would blend into one another's coverage.
    ("Surefire's parameters are left out of the parallelism check", MAVEN_RUN_DECLINES,
     "        return ParallelismDetector.detect(parameters, Recording.arguments(resolvedArgLine(project, configuration)), classpath)",
     "        return ParallelismDetector.detect(emptyMap(), Recording.arguments(resolvedArgLine(project, configuration)), classpath)",
     maven_suite, "parallel execution enabled for the JUnit Platform is declined and captures nothing"),
    # Surefire builds the fork's system properties from three places in its configuration: a switch
    # in the two this leaves out would be caught, if at all, only inside the test JVM.
    ("the Maven parallelism check reads only systemPropertyVariables", MAVEN_RUN_DECLINES,
     "        forkSystemProperties(project, session, configuration, failsafe).forEach { parameters[it.name] = fork.valueOf(project, it) }",
     "        forkSystemProperties(project, session, configuration, failsafe).filter { it.source == ForkSystemProperty.SYSTEM_PROPERTY_VARIABLES }"
     ".forEach { parameters[it.name] = fork.valueOf(project, it) }",
     maven_suite, "parallel execution enabled in Surefire's systemProperties is declined as well"),
    # From Surefire 3.4 a build can keep the command line's -D out of the fork: a false there that
    # the check still believed would let the POM's parallel switch through.
    ("the Maven parallelism check reads user properties Surefire does not promote", MAVEN_RUN_DECLINES,
     "        if (promotesUserProperties(project, version, configuration)) {",
     "        if (true) {",
     maven_suite, "a command line switch Surefire does not promote leaves the POM's parallel execution declined"),
    # What reaches the JVM is the authority: an argLine without JaCoCo's agent records no coverage.
    ("a Maven argLine without JaCoCo's agent is captured", MAVEN_RUN_DECLINES,
     "        if (facts.agentMissing) {",
     "        if (false) {",
     maven_suite, "an argLine that drops JaCoCo's agent captures nothing"),
    # The fork's java launcher prepends JDK_JAVA_OPTIONS to its arguments: an agent only there
    # instruments the run, and the map must record the scope it was given.
    ("Maven reads no JaCoCo agent from JDK_JAVA_OPTIONS", MAVEN_RUN_DECLINES,
     "        val environment = listOf(toolOptionsOf(configuration), launcherOptionsOf(configuration)).mapNotNull { fork.resolved(project, it) }",
     "        val environment = listOf(toolOptionsOf(configuration)).mapNotNull { fork.resolved(project, it) }",
     maven_suite, "a JaCoCo agent handed over only in JDK_JAVA_OPTIONS captures and records its scope"),
    # prepare-agent hands its agent over as a property, which the variable names: read as written, it holds no agent.
    ("Maven reads the fork's environment options unresolved", MAVEN_RUN_DECLINES,
     "        val environment = listOf(toolOptionsOf(configuration), launcherOptionsOf(configuration)).mapNotNull { fork.resolved(project, it) }",
     "        val environment = listOfNotNull(toolOptionsOf(configuration), launcherOptionsOf(configuration))",
     maven_suite, "a JaCoCo agent JDK_JAVA_OPTIONS names by a property captures and records its scope"),
    ("a Maven map records no scope from JDK_JAVA_OPTIONS", MAVEN_RECORDING,
     "            hostArguments + arguments(resolved(project, toolOptionsOf(configuration)).orEmpty()) +\n"
     "                arguments(resolved(project, launcherOptionsOf(configuration)).orEmpty())",
     "            hostArguments + arguments(resolved(project, toolOptionsOf(configuration)).orEmpty())",
     maven_suite, "a JaCoCo agent handed over only in JDK_JAVA_OPTIONS captures and records its scope"),
    # Maven leaves an expression nothing defines before the build as written; a plugin may set it
    # during the build, and Surefire resolves it then, so the check resolves it as late.
    ("the Maven parallelism check reads the POM's system properties unresolved", MAVEN_RUN_DECLINES,
     "        forkSystemProperties(project, session, configuration, failsafe).forEach { parameters[it.name] = fork.valueOf(project, it) }",
     "        forkSystemProperties(project, session, configuration, failsafe).forEach { parameters[it.name] = it.value }",
     maven_suite, "parallel execution enabled through a property a plugin sets during the build is declined as well"),
    # With promotion off the fork never gets the command line's switch: believed anyway, a true
    # there declines a suite that runs one test at a time.
    ("Maven believes Surefire promotes user properties whatever the build says", MAVEN_EXPRESSIONS,
     "    return major < 3 || (major == 3 && parts.getOrElse(1) { 0 } < 4)",
     "    return true",
     maven_suite, "a command line parallel switch Surefire does not promote leaves the run captured"),
    # The fork inherits Maven's own environment: an agent only there instruments the run.
    ("Maven reads JDK_JAVA_OPTIONS from the execution's environment only", MAVEN_CLASSPATH_VIEWS,
     'internal fun launcherOptionsOf(configuration: Xpp3Dom?): String? =\n'
     '    configuration?.getChild("environmentVariables")?.getChild("JDK_JAVA_OPTIONS")?.value ?: System.getenv("JDK_JAVA_OPTIONS")',
     'internal fun launcherOptionsOf(configuration: Xpp3Dom?): String? =\n'
     '    configuration?.getChild("environmentVariables")?.getChild("JDK_JAVA_OPTIONS")?.value',
     maven_suite, "a JaCoCo agent only in Maven's own JDK_JAVA_OPTIONS captures and records its scope"),
    # Surefire and the java launcher keep a quoted run inside an argument in that argument: split
    # there, the agent's options after a quoted destfile are lost, and with them its includes.
    ("Maven splits an argLine at a space inside quotes", MAVEN_EXPRESSIONS,
     "            c == '\"' || c == '\\'' -> quote = c",
     "            c == '\"' && current.isEmpty() -> quote = c",
     maven_suite, "a JaCoCo agent whose destfile is quoted around a space records the options after it"),
    # Asked again in a later execution, the default base moves with the default branch, and a
    # change an earlier execution selected on drops out of the change set.
    ("a Maven invocation reads the default base again in each execution", MAVEN_SELECTION,
     "        defaultBase ?: synchronized(this) { defaultBase ?: ChangeDetection.defaultBase(git).also { defaultBase = it } }",
     "        ChangeDetection.defaultBase(git)",
     maven_suite, "a later execution keeps the default base after main moved"),
    # Only a run asked to record takes a flagged suite's parallelism away; a complement keeps it.
    ("a Maven complement run under recordSequentially records one test at a time", MAVEN_SELECTION,
     "    val asksRecording: Boolean get() = !asked.select && !asked.observe && asked.complement == null",
     "    val asksRecording: Boolean get() = !asked.select && !asked.observe",
     maven_suite, "a flagged complement run keeps the suite's scheduling"),
    # JUnit 4 reports a failing @BeforeClass, @AfterClass or @ClassRule against the class: each
    # test beneath it is recorded failed, so a capture that dates the map leaves none known to pass.
    ("a JUnit 4 class-level failure is dropped", JUNIT4_EVENTS,
     "            } else if (classNameOf(description) != null) {",
     "            } else if (false) {",
     functional_suite, "a plain JUnit 4 class whose teardown fails after its tests passed still runs"),
    # JUnit 4's assumption failure is neither a pass nor a failure: read as a failure it is a would-be
    # miss on a green build, and read as a pass the test is skipped where the assumption holds.
    ("a JUnit 4 test an assumption skipped counts as failed", JUNIT4_HOOK,
     "                return \"aborted\";", "                return \"failed\";",
     agent_suite, "an assumption failure is recorded as aborted, neither a pass nor a failure"),
    ("a JUnit 4 test an assumption skipped reads as passed", CAPTURE_SESSION,
     "didFail ? OUTCOME_FAILED : didAbort ? OUTCOME_ABORTED : OUTCOME_SUCCESSFUL;",
     "didFail ? OUTCOME_FAILED : OUTCOME_SUCCESSFUL;",
     agent_suite, "a test an assumption skipped is aborted, one that failed too is failed, and the next run of either starts clean"),
    ("a JUnit 4 class-level assumption counts its tests as failed", JUNIT4_EVENTS,
     "                    JvmSession.EVENTS.abortedByContainer(container, () -> testsBeneath(description));",
     "                    JvmSession.EVENTS.failedByContainer(container, () -> testsBeneath(description));",
     functional_suite, "on plain JUnit 4 a test's or a class's assumption is no failure, and the tests run on the next selecting run"),
    ("a carried failure is hidden by an assumption that skipped the test first", COVERAGE_DECODER,
     "if (next == OUTCOME_FAILED) next else first }", "first }",
     decoder_suite, "a test its class's assumption skipped before an outer class failed is carried as failed"),
    # What a newcomer reads: a task with no tests is no failed recording, and each answer is said once.
    ("the audit of a task with no tests asks for a run that cannot help", AUDIT_COMPUTE,
     "    if (noTests) {", "    if (false) {",
     unit_suite, "a task with no tests is said to have none, whatever map is left, until a run finds one"),
    ("a second task's blocker is only counted", DOCTOR_RENDER,
     "report.findings.partition { it.severity == Doctor.Severity.BLOCKS }", "report.findings.partition { false }",
     unit_suite, "what reads the same for a second task is named, its blockers and its own findings are printed"),
    # The doctor's lines for a build that hands its tests the commit id: only where a value holds it, and
    # never one a test is known to read.
    ("the doctor takes any hex text for the commit id", COMMIT_STAMPS,
     "HEX.findAll(text).any { head.startsWith(it.value, ignoreCase = true) }", "HEX.containsMatchIn(text)",
     unit_suite, "a value holds the commit whole, cut to seven digits or inside a version, and no other commit's"),
    ("the doctor offers a property the build already ignores", COMMIT_STAMPS,
     ".filter { name -> ignored.none { Glob.matches(it.trim(), name) } }", "",
     unit_suite, "no property is offered where none compared holds the commit, or a test is known to read one"),
    ("the doctor offers to ignore a property a test read by name", COMMIT_STAMPS,
     " || reads.any { read -> globs.any { Glob.matches(it, read) } }", "",
     unit_suite, "no property is offered where none compared holds the commit, or a test is known to read one"),
    ("the doctor offers a generated file without the commit id", COMMIT_STAMPS,
     "given.any { (_, value) -> value.contains(head, ignoreCase = true) } && ", "given.isNotEmpty() || ",
     unit_suite, "no file is offered that is listed, unread, off the class path, no build output or without the commit"),
    ("the doctor offers a file that holds the build's own values beside the commit", COMMIT_STAMPS,
     " && keys.all { key -> globs.any { Glob.matches(it, key) } }", "",
     unit_suite, "a file that holds a value of the build's own beside the commit is not offered"),
    ("the doctor takes any commit.id for a Git plugin's", COMMIT_STAMPS,
     '            if (plugins.count { it.startsWith("$prefix.commit.") } < 2) return null\n', "",
     unit_suite, "another prefix is offered as the build set it, and any other name alone"),
    ("the doctor takes a build's own name under a Git plugin's prefix for the plugin's", COMMIT_STAMPS,
     'if (others.isEmpty()) listOf("$prefix.*") else plugins', 'listOf("$prefix.*")',
     unit_suite, "a property of the build's own under a plugin's prefix is not left out with the plugin's"),
    ("the doctor forgets a read where another test JVM's are unknown", DOCTOR,
     "EnvironmentFingerprint.knownPropertyReads(mapDir)", "EnvironmentFingerprint.propertyReads(mapDir).orEmpty()",
     unit_suite, "no property is offered where none compared holds the commit, or a test is known to read one"),
    ("the doctor's Maven line drops what the element holds", COMMIT_STAMPS,
     "(there + values).distinct()", "values",
     unit_suite, "on Maven the line repeats what the element holds now, and on Gradle it adds"),
    ("the doctor offers a generated file no test read", COMMIT_STAMPS,
     "found.filterKeys { it in read }", "found",
     unit_suite, "no file is offered that is listed, unread, off the class path, no build output or without the commit"),
    ("the Maven doctor does not look at the test JVM's properties for the commit id", MAVEN_DOCTOR,
     "forked?.jvmArgs.orEmpty().mapNotNull(CommitStamps::property)", "emptyList()",
     maven_suite, "a build that hands its tests the commit is offered both lines, and with them a new commit runs no test"),
    # The doctor's statements about what a run leaves out, compares and knows already.
    ("the doctor says a file the build ignores forces a run", DOCTOR,
     '.filter(untracked::contains)', '.filter { false }',
     unit_suite, 'a file pathIgnore lists forces nothing, and one beside it still does'),
    ("the doctor says an IDE's own file forces a run", DOCTOR,
     'NotRead.isIdeState(it) || declared(it)', 'declared(it)',
     unit_suite, "an IDE's own files force nothing, nor do those notReadByTests lists"),
    ("the doctor says a file testWrittenPathsUnread leaves out forces a run", DOCTOR,
     'if (facts.settings[SettingsCatalog.testWrittenPathsUnread]) declaration.withUntrackedUnread() else declaration', 'declaration',
     unit_suite, 'with testWrittenPathsUnread on, a file no test read forces nothing, and one a test read does'),
    ("the doctor offers a build-wide setting that is on", DOCTOR_GAPS,
     'facts.settings?.let { closed(entry, it) } == true', 'false',
     unit_suite, 'a build-wide setting the build has on is not offered'),
    ("the Gradle doctor does not read the build's settings for a build-wide one", DOCTOR_BUILD_SERVICE,
     '            settings = settings,\n', '',
     functional_suite, 'what the build ignores is not said to force a run, and strict set for the build is not offered again'),
    ("the doctor counts every file of another module as left out on Maven", DOCTOR_GAPS,
     'val maven = facts.host == Doctor.Host.MAVEN', 'val maven = false',
     unit_suite, "on Maven only another module's POM and the files under its src are said to be left out"),
    ("the doctor names strict by the settings left to print", DOCTOR_RENDER,
     'report.strict?.takeIf(said::add)', 'report.strict?.takeIf { Doctor.strictCovers(closes).isNotEmpty() && said.add(it) }',
     unit_suite, 'strict is named by the first task that offers two settings it covers, whatever another task printed'),
    ("the doctor takes a map without the JDK internals' file for one that let nothing in", COVERAGE_DECODER,
     'if (!file.isFile && !File(mapDir, AgentContract.COVERAGE_FILE).isFile) emptyList()', 'if (!file.isFile) emptyList()',
     unit_suite, "a map recorded before the JDK's internals were is said not to tell"),
    ("the Maven doctor does not read the build's settings for a build-wide one", MAVEN_DOCTOR,
     '                settings = module,\n', '',
     maven_suite, 'what the build ignores is not said to force a run, and strict set for the build is not offered again'),
    # What an observing run says where selection would have skipped nothing.
    ("an observing run without a change reads as a fault", OBSERVATION,
     'if (report.fullRunKind == Selector.Decision.FullRunKind.EMPTY_CHANGE_SET.token()) return nothingChanged(report) + partial', '',
     unit_suite, 'with no change the line says so in words, and what to do'),
    ("an observing run that skips nothing does not say why", OBSERVATION,
     'if (report.complete && counts != null && ranAll(report, counts)) return nothingSkipped(report, counts, advised)', '',
     unit_suite, 'where selection skips nothing the line says why, once'),
    ("an observing run counts its own rows and not what selection would have run", DECISION_PARTS,
     'sharedJvm(judged(rows, counted), counted)', 'sharedJvm(rows, counted)',
     unit_suite, "an observing run's counts are of what a selecting run would have run"),
    ("the test JVM of an observing run without a change says it runs everything", SELECTION_RUN,
     '!observing() || decision.fullRunKind()', 'true || decision.fullRunKind()',
     maven_suite, 'an observing run runs every test and reports what selection would have done'),
    ("the doctor's line for a secret does not compile in a build script", GUESSABLE_DIGESTS,
     'yoriwake { secretNames.add(\\"$name\\") }', 'secretNames.add(\\"$name\\")',
     unit_suite, 'a digest a guess can be tested against is named with the line that ends it'),
    # Tests named on the command line are not the execution's own: such a run neither selects nor dates the map.
    ("tests named with -Dtest are taken for the execution's own", MAVEN_RECORDING,
     "(session.userProperties.getProperty(name) ?: session.systemProperties.getProperty(name))?.let { return \"-D$name=$it\" }", "",
     maven_suite, "an execution the POM pins to some tests records and selects among them, and names on the command line still decline"),
    ("tests a profile's <test> names are taken for the execution's own", MAVEN_RECORDING,
     "        return if (spelledOut) null else", "        return if (true) null else",
     maven_suite, "a profile's test names tests for that build alone"),
    # A runner test's fixture class failing inside JUnitCore is that nested run's, not a test of the run.
    ("a nested run's class-level failure is recorded", CAPTURE_SESSION,
     "        if (nestedRuns) {\n            // A nested run reports its own class-level failures",
     "        if (false) {\n            // A nested run reports its own class-level failures",
     agent_suite, "a class-level failure inside an open test is a nested run's, and records nothing"),
    # A selecting Maven run must tell its test JVM to select, through the run file.
    ("a Maven selecting run runs every test", MAVEN_SELECTION,
     '        host.property(AgentContract.SELECT_PROPERTY, "true")',
     '        host.property(AgentContract.SELECT_PROPERTY, "false")',
     maven_suite, "a change to one class runs the tests that reach it"),
    # Develocity's workspace id, untracked, is build state on Maven: kept in the change set, it
    # forces every selecting run on a project with the extension.
    ("Develocity's untracked workspace id forces a Maven selecting run", MAVEN_SELECTION,
     "            { ChangeDetection.changedPaths(git, root, it) { path -> Recording.isBuildState(path) || ReplayWiring.wroteExtensions(session, root, path) } },",
     "            { ChangeDetection.changedPaths(git, root, it) },",
     maven_suite, "Develocity's untracked workspace id does not force a selecting run"),
    ("Develocity's untracked workspace id keeps a Maven complement from narrowing",
     "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/MavenStamp.kt",
     "            clean = ChangeDetection.status(git) { Recording.isBuildState(it) }?.isEmpty() == true,",
     "            clean = ChangeDetection.status(git)?.isEmpty() == true,",
     maven_suite, "with an untracked workspace id a complement run runs what the selecting run left out"),
    # A restored map directory is unreviewed input under a trusted-map list: a complement reads a
    # record only from a directory the selecting run handed over.
    ("a Maven complement trusts a restored record under a trusted-map list", MAVEN_SELECTION,
     "            from.isEmpty() && trusted != null -> RefusalKind.COMPLEMENT_RECORD_MISMATCH to",
     "            false -> RefusalKind.COMPLEMENT_RECORD_MISMATCH to",
     maven_suite, "with a trusted-map list a complement reading this build's own record runs everything"),
    ("a Maven selecting run narrows the tests -Dtest names", MAVEN_SELECTION,
     "            listOfNotNull(namedTests?.takeIf { plan.selecting || observing }?.let { RunPlan.Decline(RefusalKind.TESTS_NAMED, it) })",
     "            listOfNotNull<RunPlan.Decline>(null)",
     maven_suite, "tests named with -Dtest all run in a selecting run"),
    # A full run asked for runs every test and records, as on Gradle.
    ("a Maven full run asked for still selects", MAVEN_SELECTION,
     "        if (declines.isNotEmpty()) {",
     "        if (false) {",
     maven_suite, "a full run asked for on the command line runs everything and records the map"),
    # An observing Maven run must tell its test JVM to record what selection would leave out.
    ("a Maven observing run observes nothing", MAVEN_SELECTION,
     '        if (observing) host.property(AgentContract.OBSERVE_PROPERTY, "true")',
     '        if (false) host.property(AgentContract.OBSERVE_PROPERTY, "true")',
     maven_suite, "an observing run runs every test and reports what selection would have done"),
    # A test the build pins must reach the Maven test JVM, which reads its contract from the run file.
    ("a Maven alwaysRun never reaches the test JVM", MAVEN_SELECTION,
     '        if (alwaysRun.isNotEmpty()) host.property(AgentContract.ALWAYS_RUN_PROPERTY, alwaysRun.joinToString(","))',
     '        if (false) host.property(AgentContract.ALWAYS_RUN_PROPERTY, alwaysRun.joinToString(","))',
     maven_suite, "a test alwaysRun names runs though the change cannot reach it"),
    # Every run kind carries the pin, as on Gradle: an observing run must report it as always-run.
    ("a Maven observing run drops the pins", MAVEN_SELECTION,
     '        if (alwaysRun.isNotEmpty()) host.property(AgentContract.ALWAYS_RUN_PROPERTY, alwaysRun.joinToString(","))',
     '        if (alwaysRun.isNotEmpty() && !asked.observe) host.property(AgentContract.ALWAYS_RUN_PROPERTY, alwaysRun.joinToString(","))',
     maven_suite, "an observing run records a pinned test as always-run"),
    # A module's own <alwaysRun> counts in a full reactor run, not only the first module's.
    ("a Maven execution reads the reactor's first module's pins", MAVEN_RECORDING,
     "            alwaysRun = modules[project.id]?.get(SettingsCatalog.alwaysRun).orEmpty(),",
     "            alwaysRun = modules[session.projects.first().id]?.get(SettingsCatalog.alwaysRun).orEmpty(),",
     maven_suite, "a module's own alwaysRun pins its test in a full reactor run"),
    # A branch the POM lists runs everything and records, so the default branch's map refreshes.
    ("a Maven branch fullRunBranches lists still selects", MAVEN_SELECTION,
     "                settings.fullRunBranches,\n",
     "                emptyList(),\n",
     maven_suite, "on a branch fullRunBranches lists a selecting run runs everything and records the map"),
    # A change past the threshold runs everything rather than paying to analyse it.
    ("a Maven change above largeChangeThreshold is analysed", MAVEN_SELECTION,
     "            settings.largeChangeThreshold,\n",
     "            Int.MAX_VALUE,\n",
     maven_suite, "more changed paths than largeChangeThreshold run everything"),
    # A scheduled full run keeps the map fresh on a build that always selects.
    ("a Maven scheduled full run never falls due", MAVEN_SELECTION,
     "                    settings.schedule.takeIf { it.set }?.let { Schedule.dueIn(mapDir, it.builds, it.days) }\n",
     "                    null\n",
     maven_suite, "a scheduled full run falls due after fullRunEveryBuilds builds"),
    # A complement run hands its test JVM the selecting run's record, or it leaves nothing out.
    ("a Maven complement run leaves nothing out", MAVEN_SELECTION,
     "        host.property(AgentContract.COMPLEMENT_RECORD_PROPERTY, copy.absolutePath)\n",
     "",
     maven_suite, "a complement run runs what the selecting run left out"),
    # Surefire promotes user properties to the test JVM: one that changed must not match the record.
    ("a Maven 4 complement compares session.rootDirectory", MAVEN_RECORDING,
     "        session.userProperties.stringPropertyNames().filter { it != ROOT_DIRECTORY }\n",
     "        session.userProperties.stringPropertyNames()\n",
     maven_suite, "on Maven 4 a complement run after a selecting run that gave the project its root narrows"),
    ("a Maven complement stamp compares a flag that steers only the build", MAVEN_RECORDING,
     "            .minus(BUILD_CONTROL_PROPERTIES)\n",
     "",
     maven_suite, "a complement run without the selecting run's failure flag runs what that run left out"),
    ("a Maven complement stamp ignores runLastFailed", MAVEN_RECORDING,
     '            listOf("runLastFailed").filter { runsLastFailed(project, execution, configuration) } +\n',
     "",
     maven_suite, "a capture of only the last failures keeps the map of every test"),
    ("a Maven complement stamp ignores user properties", MAVEN_RECORDING,
     "        session.userProperties.stringPropertyNames().filter { it != ROOT_DIRECTORY }\n"
     "            .minus(BUILD_CONTROL_PROPERTIES)\n"
     "            .associateWith { session.userProperties.getProperty(it) } +\n",
     "        emptyMap<String, String>() +\n",
     maven_suite, "a complement run with another user property runs everything and names the configuration"),
    # The map keeps the POM's value of a name systemPropertyVariables also sets; the fork gets the command line's.
    ("a Maven complement stamp lets systemPropertyVariables hide a user property", MAVEN_RECORDING,
     '                .filter { configuration.getChild("systemPropertyVariables")?.getChild(it) != null }\n',
     "                .filter { false }\n",
     maven_suite, "a complement run with another user property a systemPropertyVariables entry names runs everything"),
    # Surefire and Failsafe executions of one module keep their own maps, keyed by the plugin too.
    ("a Maven map key leaves out the plugin", MAVEN_RECORDING,
     '            "${project.groupId}:${project.artifactId}:${execution.artifactId}:${execution.executionId}"',
     '            "${project.groupId}:${project.artifactId}:${execution.executionId}"',
     maven_suite, "integration tests are captured into their own map"),
    # Failsafe's verify shares the execution; wiring it breaks its configuration.
    ("Failsafe's verify goal is wired", MAVEN_RECORDING,
     "        if (outcome is ScopeOutcome.NotApplied || !isTestGoal(execution)) return\n",
     "        if (outcome is ScopeOutcome.NotApplied) return\n",
     maven_suite, "integration tests are captured into their own map"),
    # A loaded-class union recorded with tests left out by groups, tags, engines or suite files speaks
    # only for runs under the same filter: each one keys it, or a run under another filter takes a
    # union that lacks what the left-out tests load.
    ("a Maven union is keyed to no groups", MAVEN_UNION_TRUST,
     '        val lines = listOf("groups", "excludedGroups").mapNotNull { name -> (value(name) ?: property(name))?.let { "$name $it" } } +\n',
     '        val lines = emptyList<String>() +\n',
     maven_suite, "a capture filtered by groups keys the union to them"),
    ("a Maven union is keyed to no engines", MAVEN_UNION_TRUST,
     '            listOf("includeJUnit5Engines", "excludeJUnit5Engines").mapNotNull { name ->\n',
     '            emptyList<String>().mapNotNull { name ->\n',
     maven_suite, "an engine excluded in the POM keys the union to it"),
    ("a Maven union is keyed to no tags in its properties", MAVEN_UNION_TRUST,
     '            listOf("includeTags", "excludeTags").mapNotNull { name -> platformProperty(name)?.let { "$name $it" } } +\n',
     '',
     maven_suite, "tags Surefire hands the JUnit Platform key the union to them"),
    ("a Maven union is keyed to no TestNG suite files", MAVEN_UNION_TRUST,
     '            listOfNotNull(listed("suiteXmlFiles", "surefire.suiteXmlFiles").takeIf(List<String>::isNotEmpty)?.let { "suiteXmlFiles $it" })\n',
     '            emptyList<String>()\n',
     maven_suite, "a capture run through a TestNG suite file keys the union to it"),
    # Integration tests commonly drive an application another JVM runs, which no union lists: a
    # Failsafe execution neither keeps nor trusts one.
    ("a Failsafe execution keeps a union", MAVEN_UNION_TRUST,
     '        if (!failsafe) return null\n',
     '        return null\n',
     maven_suite, "a Failsafe execution records no union"),
    ("a Failsafe selecting run trusts a union", MAVEN_RECORDING,
     '            unionFilter = failsafeDoubt(execution)?.let { UnionTrust.UNVETTED } ?: unionFilter,\n',
     '            unionFilter = unionFilter,\n',
     maven_suite, "a union in a Failsafe map is not trusted"),
    # Kept from a union by design, a Failsafe execution has nothing to say about it on every verify.
    ("a Failsafe execution says it keeps no union", MAVEN_RECORDING,
     "            notWholeTask = run.notWholeTask.takeIf { it != failsafeDoubt(execution) }.orEmpty(),\n",
     "            notWholeTask = run.notWholeTask.orEmpty(),\n",
     maven_suite, "a Failsafe execution records no union"),
    # A compiler execution told to skip built no classes: counted as compiled, a capture would
    # record tests over classes this session never built.
    ("a skipped Maven compile counts as compiled", MAVEN_RECORDING,
     "            if (succeeded && !skipped(event.project, execution)) {",
     "            if (succeeded) {",
     maven_suite, "a skipped testCompile in the compile phase captures nothing"),
    # A jar resolved from a read-only tail repository (maven.repo.local.tail) is named as its copy
    # in the local repository would be, so the same repository at another place stamps alike.
    ("a Maven tail repository's jar is named by where it lies", "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/MavenStamp.kt",
     'readOnlyHomes = tails.associateWith { "" })',
     "readOnlyHomes = emptyMap())",
     maven_unit_suite, "a jar from a tail repository at another place stamps alike"),
    # Surefire puts the agent on a modular suite's module path, where a name ending in a digest
    # that starts with a digit derives no module and the test JVM does not start.
    ("the Maven agent jar is named by its digest", MAVEN_AGENT_JAR,
     "File(File(File(home, \"agent\"), digest), \"yoriwake-agent.jar\")",
     "File(File(home, \"agent\"), \"yoriwake-agent-$digest.jar\")",
     maven_unit_suite, "the agent derives an automatic module even when its digest starts with a digit"),
    # The modules of a parallel Maven build come here side by side; on Windows one that opens or replaces
    # the file while another moves it fails, and its module then records nothing.
    ("a Maven module that cannot put the agent in place at once records nothing", MAVEN_AGENT_JAR,
     "        return AgentJar.extractTo(of(home, digest).parentFile, bytes)\n",
     "        return of(home, digest).also { io.github.zeuspizza.yoriwake.gradle.wiring.replaceWhole(it, bytes) }\n",
     maven_unit_suite, "a module that cannot put the agent in place yet tries again"),
    ("a Maven module that cannot write the ignore file at once records nothing", MAVEN_RECORDING,
     "            oneAtATime(ignore) { if (!ignore.isFile) replaceWhole(ignore, \"*\\n\".toByteArray()) }\n",
     "            if (!ignore.isFile) replaceWhole(ignore, \"*\\n\".toByteArray())\n",
     maven_unit_suite, "a module that cannot write the ignore file yet tries again"),
    # The agent sits a directory below the agent home: matching only its direct parent would put it
    # into the environment fingerprint, and every map recorded before would run in full once.
    ("the Maven fingerprint keeps the agent of a digest directory", MAVEN_AGENT_JAR,
     "File(entry).absoluteFile.normalize().startsWith(File(home, \"agent\").absoluteFile.normalize())",
     "File(entry).absoluteFile.parentFile == File(home, \"agent\").absoluteFile",
     maven_unit_suite, "the agent of this or an earlier version is no Surefire classpath entry of the user's"),
    # A test that runs a Maven build through maven-verifier runs code in JVMs the agent never sees.
    ("a task that forks a Maven build narrows on absence", TASK_ARTIFACTS,
     '"gradle-testkit", "maven-verifier", ',
     '"gradle-testkit", ',
     unit_suite, "a library that forks a Maven build runs code in JVMs the agent cannot see"),
    # CORE DECIDES, MAVEN BUILDS WHAT IT COMPARES. Each guard below drops what Maven hands a shared
    # rule: the test JVM's arguments and environment, its call into the environment comparison, the
    # map's capture stamp, and Surefire's stop-after-failure and failIfNoTests. The SNAPSHOT
    # one is core's: no one-line Maven change hides a replaced SNAPSHOT, since a wrong repository
    # home reads the jar by its content anyway.
    ("a Maven selecting run compares no argLine property", MAVEN_RECORDING,
     '                hostArguments + forkSystemProperties(project, execution, configuration)',
     '                emptyList<String>() + forkSystemProperties(project, execution, configuration)',
     maven_suite, "another value of a property the argLine passes runs every test"),
    ("a Maven selecting run compares none of Maven's environment", MAVEN_RECORDING,
     '            val environment = System.getenv() - excluded + own\n',
     '            val environment = emptyMap<String, String>() + own\n',
     maven_suite, "another time zone in Maven's environment runs every test"),
    # Surefire hands the test JVM every user property of the invocation, after the POM's.
    ("a Maven selecting run compares no user property", MAVEN_RECORDING,
     '.map { "-D${it.name}=${valueOf(project, it)}" } + userProperties,',
     '.map { "-D${it.name}=${valueOf(project, it)}" },',
     maven_suite, "another value of a user property runs every test"),
    # Surefire also hands the fork its deprecated <systemProperties> and the file systemPropertiesFile names.
    ("a Maven fingerprint reads no systemProperties", MAVEN_FORK_SYSTEM_PROPERTIES,
     "        if (name != null) properties += ForkSystemProperty(ForkSystemProperty.SYSTEM_PROPERTIES, name, value.orEmpty())",
     "        if (false) properties += ForkSystemProperty(ForkSystemProperty.SYSTEM_PROPERTIES, name!!, value.orEmpty())",
     maven_suite, "another value in Surefire's systemProperties runs every test"),
    ("a Maven fingerprint reads no systemPropertiesFile", MAVEN_FORK_SYSTEM_PROPERTIES,
     "    systemPropertiesFile(project, session, configuration, failsafe)?.takeIf(File::exists)?.let { file ->",
     "    systemPropertiesFile(project, session, configuration, failsafe)?.takeIf { false }?.let { file ->",
     maven_suite, "another value in the systemPropertiesFile runs every test"),
    ("an unreadable Maven systemPropertiesFile reads as nothing", MAVEN_FORK_SYSTEM_PROPERTIES,
     '            properties += ForkSystemProperty(ForkSystemProperty.SYSTEM_PROPERTIES_FILE, ForkSystemProperty.UNREADABLE_FILE, UUID.randomUUID().toString())',
     '            UUID.randomUUID()',
     maven_suite, "a systemPropertiesFile that cannot be read runs every test"),
    ("a Maven complement stamp reads no systemPropertiesFile", MAVEN_RECORDING,
     "            forkSystemProperties(project, execution, configuration).filter { it.source != ForkSystemProperty.SYSTEM_PROPERTY_VARIABLES }",
     "            forkSystemProperties(project, execution, configuration).filter { it.source == ForkSystemProperty.SYSTEM_PROPERTIES }",
     maven_suite, "a complement run with another value in the systemPropertiesFile runs everything"),
    # A map recorded before user properties were compared stored none, and would match any.
    ("a Maven fingerprint does not say it compares user properties", MAVEN_RECORDING,
     '                plain = mapOf(USER_PROPERTIES_COMPONENT to "compared") +',
     '                plain = emptyMap<String, String>() +',
     maven_suite, "a map recorded before user properties were compared runs every test once"),
    ("a Maven module's systemPropertyIgnore is not handed to the comparison", MAVEN_RECORDING,
     "                lists.systemPropertyIgnore + SESSION_DIRECTORIES, lists.environmentInclude, root.path,",
     "                SESSION_DIRECTORIES.toList(), lists.environmentInclude, root.path,",
     maven_suite, "a user property left out by systemPropertyIgnore narrows"),
    # Surefire promotes its own failure and report switches too; no test runs differently by them.
    ("a Maven failure flag is compared", MAVEN_RECORDING,
     "            val lists = configured.ignoring(BUILD_CONTROL_PROPERTIES)\n",
     "            val lists = configured\n",
     maven_suite, "a flag that only says how to treat a failure narrows, and explain says so"),
    ("a Maven module's environmentInclude is not handed to the comparison", MAVEN_RECORDING,
     "                lists.systemPropertyIgnore + SESSION_DIRECTORIES, lists.environmentInclude, root.path,",
     "                lists.systemPropertyIgnore + SESSION_DIRECTORIES, emptyList(), root.path,",
     maven_suite, "a listed variable with another value runs every test"),
    # Under recordSequentially a recording run turns the engines' parallel switches off and records;
    # any other run keeps them on and must record nothing.
    ("a flagged Maven recording run of a parallel suite declines", MAVEN_RECORDING,
     "        val recordsSequentially = covered && selection.asksRecording",
     "        val recordsSequentially = false",
     maven_suite, "a flagged recording run of a parallel suite records it one test at a time"),
    ("a flagged Maven recording run leaves the parallel switches on", MAVEN_RECORDING,
     '        parameters.value = listOfNotNull(parameters.value?.takeIf(String::isNotBlank), switches).joinToString("\\n")',
     "        parameters.value = parameters.value",
     maven_suite, "parallelism turned on on the command line is turned off too"),
    ("a Maven selecting run never compares the environment", MAVEN_SELECTION,
     "        if (environment != null) {",
     "        if (environment != null && false) {",
     maven_suite, "a map recorded on another JDK runs every test, names both versions, and the next run narrows"),
    # Gradle names an immutable transform workspace by a hash of what produced it, so a fresh user
    # home running the transform again writes other bytes at the same path, and a parameter that
    # lists the classpath writes the same bytes at another.
    ("a transformed dependency is read by its bytes", CLASSPATH_FILES,
     "        if (!entry.isFile || !(transformed || entry.name.endsWith",
     "        if (transformed || !entry.isFile || !(entry.name.endsWith",
     functional_suite, "a transformed dependency Gradle writes again with other timestamps selects as before"),
    ("the complement's stamp reads a transformed dependency by its bytes", SELECTION_RECORD,
     "                val digest = transforms.digest(entry)\n",
     '                val digest = contentDigest(file) { false } ?: ""\n',
     unit_suite, "the classpath digest leaves out a transformed jar's workspace and entry timestamps"),
    ("a transformed dependency is named by its path", CLASSPATH_FILES,
     "rows[it] = transforms.digest(transformed) }\n",
     "rows[it] = NAMED_BY_PATH }\n",
     functional_suite, "a transformed dependency Gradle writes again with other content runs every test"),
    ("the complement's stamp names a transformed dependency by its path", SELECTION_RECORD,
     '                return@map "gradle:${entry.key} $digest"\n',
     '                return@map "gradle:${entry.key}"\n',
     unit_suite, "the classpath digest moves with a transformed jar's content at the same path, and with a jar's elsewhere under the Gradle home"),
    ("the complement's stamp takes a transformed dependency it cannot read", SELECTION_RECORD,
     '                if (digest == ClasspathFiles.UNREADABLE) return unmatched("gradle:$inHome could not be read")\n',
     "",
     unit_suite, "a transformed jar that cannot be read digests to a value no run matches"),
    ("a transformed dependency is keyed by its workspace's hash", TRANSFORM_CACHE,
     '        val key = "$cache*/$output$rest"\n',
     "        val key = relative\n",
     functional_suite, "a bump that writes every transformed jar again runs only the tests that reached the bumped one"),
    ("a transformed jar's directory entries are not compared", CLASSPATH_FILES,
     "zip.entries().asSequence().sortedBy",
     "zip.entries().asSequence().filter { !it.isDirectory }.sortedBy",
     unit_suite, "a transformed jar that gains a directory entry moves"),
    ("the directory entries of a jar outside the build are not compared", CLASSPATH_FILES,
     "zip.entries().asSequence().sortedBy",
     "zip.entries().asSequence().filter { transformed || !it.isDirectory }.sortedBy",
     unit_suite, "a jar outside the build moves with a directory's entry gained or lost, and with an empty directory's"),
    ("the directory entries of a jar the build makes are not recorded", CLASSPATH_FILES,
     "                            directoryEntries(zip.entries().asSequence().map { it.name })?.let { digests[jar + DIRECTORIES_SUFFIX] = it }\n",
     "",
     functional_suite, "a sibling's jar a build edit gives directory entries runs the test that looked for the directory, and it fails"),
    ("a built jar's directory that holds class files alone is not compared", CLASSPATH_FILES,
     "directoryEntries(zip.entries().asSequence().map { it.name })",
     'directoryEntries(zip.entries().asSequence().map { it.name }.filterNot { it.endsWith(".class") })',
     unit_suite, "an own jar moves with a directory's entry gained or lost"),
    ("a new package moves a built jar without directory entries", CLASSPATH_FILES,
     '            holding.size -> "none"\n',
     "",
     unit_suite, "a package that comes or goes moves no own jar whose directories all have an entry, or none"),
    ("an empty directory left in a built jar moves it", CLASSPATH_FILES,
     "        val without = holding - listed\n",
     "        val without = (holding - listed) + (listed - holding)\n",
     unit_suite, "an empty directory an incremental compiler left behind moves no own jar"),
    ("the first package of a built jar moves it", CLASSPATH_FILES,
     "        if (holding.isEmpty()) return null\n",
     "",
     unit_suite, "the first package of an own jar without one moves nothing, listed or not"),
    ("a built jar's directory entries are handed over as a file some test read", CLASSPATH_FILES,
     "                if (path.endsWith(DIRECTORIES_SUFFIX)) return null\n",
     "",
     unit_suite, "an own jar moves with a directory's entry gained or lost"),
    ("a map without a built jar's directory entries moves for them", CLASSPATH_FILES,
     "            if (then == null && path.endsWith(DIRECTORIES_SUFFIX)) continue\n",
     "",
     unit_suite, "a map recorded before an own jar's directory entries were moves nothing for them"),
    ("a built jar's directory entries only the map holds move", CLASSPATH_FILES,
     "            if (path.endsWith(DIRECTORIES_SUFFIX)) continue\n",
     "",
     unit_suite, "a map recorded before an own jar's directory entries were moves nothing for them"),
    # A doFirst runs after the complement's stamp was compared: a jar it wrote is build output or not.
    ("a complement hands the last look the build's output alone", SELECTION_WIRING,
     "test.classpath.files, buildDirs, rootDir, homes, classes = true,",
     "test.classpath.files.filter { it.startsWith(rootDir) }, buildDirs, rootDir, homes, classes = true,",
     functional_suite, "a jar outside the build the test task's doFirst writes alike in both runs keeps the complement"),
    ("a complement's last look compares no dependency", LAST_LOOK,
     "ClasspathFiles.compare(then, now).files",
     "ClasspathFiles.compare(then, now + then.filterKeys { it.startsWith(ClasspathFiles.DEPENDENCY_PREFIX) }).files",
     unit_suite, "a complement's hand-over names each file its doFirst moved, wherever the file lies"),
    ("what a transform wrote beside a jar on the classpath is not compared", CLASSPATH_FILES,
     '        transforms.beside(transformedEntries).forEach { (key, digest) -> rows["$DEPENDENCY_PREFIX$GRADLE_USER_HOME/$key"] = digest }\n',
     "",
     unit_suite, "what a transform wrote beside its jar has a row, and another file the jar's manifest names has none"),
    ("the complement's stamp leaves out what a transform wrote beside its jar", SELECTION_RECORD,
     "return sha256(converted + named + beside + followed",
     "return sha256(converted + named + followed",
     unit_suite, "the classpath digest moves with what a transform wrote beside its jar, and not with another file the jar's manifest names"),
    ("a transformed jar's manifest Class-Path is followed", CLASSPATH_FILES,
     "                transformedEntries += transformed\n                continue\n",
     "                transformedEntries += transformed\n",
     unit_suite, "what a transform wrote beside its jar has a row, and another file the jar's manifest names has none"),
    ("files beside a transformed jar are read whatever their size", TRANSFORM_CACHE,
     "            if (bytes > maxBytes) return null\n",
     "",
     unit_suite, "files beside a jar too large to read for it move with the workspace Gradle gives them"),
    ("a directory that cannot be listed in a transformed one is skipped", TRANSFORM_CACHE,
     ".onFail { _, failure -> throw failure }",
     "",
     unit_suite, "a transformed directory holding one that cannot be listed never compares equal"),
    ("a build's kept digest hides a transformed file written again", DIGEST_MEMO,
     "attributes.size(), attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS)",
     "0L, 0L",
     unit_suite, "a build's memo gives a file's digest again until its length or time moves, one file of a directory at a time"),
    ("a bumped transformed module is compared by its bytes", CLASSPATH_RECORD,
     "if (transformed != null) transforms.digest(transformed) else if",
     "if",
     dependency_suite, "a transform whose parameters name the bumped jar moves that module alone"),
    ('a changed module descriptor is accepted on the module path', DEPENDENCY_RULE,
     '        if (recorded != new[ClasspathRecord.DESCRIPTOR]) return',
     '        if (false) return',
     dependency_suite, "on the module path a transformed jar whose module descriptor declares something else forces, and one with another version alone does not"),
    ('a changed module descriptor forces on the class path', DEPENDENCY_RULE,
     'if (onModulePath(old, new)) {',
     'if (true) {',
     dependency_suite, "on the module path a bumped automatic module forces on another name or service, and on the class path never does"),
    ('a module path that cannot be told counts as the class path', DEPENDENCY_RULE,
     'inputs.context.modulePath() }.getOrDefault(ModulePath.Libraries.ANY)',
     'inputs.context.modulePath() }.getOrDefault(ModulePath.Libraries.NONE)',
     dependency_suite, "on the module path a bumped automatic module forces on another name or service, and on the class path never does"),
    ('a map that records no module descriptor passes a bump on the module path', DEPENDENCY_RULE,
     '            ?: return "the bumped $identity may declare',
     '            ?: return if (true) null else "the bumped $identity may declare',
     dependency_suite, "a record without a module descriptor forces a bump on the module path alone"),
    ('a package new to a bumped library is accepted on the module path', DEPENDENCY_RULE,
     '        return ClasspathRecord.addedPackage(old, new)\n',
     '        return ClasspathRecord.addedPackage(new, new)\n',
     dependency_suite, 'on the module path a library that gains a package forces, and one that gains a directory without classes or loses a package does not'),
    ('a directory that was none of its packages is taken for one the library had', CLASSPATH_RECORD,
     '?.get(part) ?: "0"',
     '?.get(part)?.takeIf { it != "-" } ?: "0"',
     dependency_suite, 'on the module path a library that gains a package forces, and one that gains a directory without classes or loses a package does not'),
    ("an automatic module's services are not recorded", CLASSPATH_RECORD,
     '$MODULE_NAME=$name" + services',
     '$MODULE_NAME=$name"',
     dependency_suite, "on the module path a bumped automatic module forces on another name or service, and on the class path never does"),
    ("the module name a jar's file name gives it is not recorded", CLASSPATH_RECORD,
     'manifestName ?: automaticName(file.name)',
     'manifestName.orEmpty()',
     dependency_suite, "on the module path a bumped automatic module forces on another name or service, and on the class path never does"),
    ('a versioned class of a multi-release jar counts under its versioned name alone', CLASSPATH_RECORD,
     'val names = lowestVersions(files, multiRelease)',
     'val names = lowestVersions(files, false)',
     dependency_suite, 'a versioned class of a multi-release jar counts under its plain name'),
    ('a versioned class counts under its plain name without its version', CLASSPATH_RECORD,
     'if (version == 0) "" else "@$version"',
     '""',
     dependency_suite, "a class that moves between a multi-release jar's versions and its base names its directory"),
    ("a versioned directory's entry does not name its plain directory", CLASSPATH_RECORD,
     'lowestVersions(entries, multiRelease = true)',
     'lowestVersions(entries, multiRelease = false)',
     dependency_suite, "a class that moves between a multi-release jar's versions and its base names its directory"),
    ("a versioned copy of a file the base holds names its plain directory", CLASSPATH_RECORD,
     "versions.merge(it, versionOf(entry), ::minOf)",
     "versions.merge(it, versionOf(entry), ::maxOf)",
     dependency_suite, "a versioned copy of what a multi-release jar's base holds names no plain directory"),
    ('a package an older JDK finds now is not added', CLASSPATH_RECORD,
     'it == null || from < it',
     'it == null',
     dependency_suite, 'on the module path a package an older JDK finds now is added, and one only a newer JDK finds now is not'),
    ('a descriptor only a newer JDK finds counts as none', CLASSPATH_RECORD,
     'DECLARED_FOR_SOME -> listOf(classes, anyFile)',
     'DECLARED_FOR_SOME -> listOf(classes)',
     dependency_suite, 'on the module path a library whose descriptor only a newer JDK finds gains a package with a class or any file'),
    ("a descriptor only a newer JDK finds counts as every JDK's", CLASSPATH_RECORD,
     'DECLARED_FOR_SOME -> listOf(classes, anyFile)',
     'DECLARED_FOR_SOME -> listOf(anyFile)',
     dependency_suite, 'on the module path a library whose descriptor only a newer JDK finds gains a package with a class or any file'),
    ('where a jar holds its manifest is not recorded', CLASSPATH_RECORD,
     'JarInputStream(it).manifest != null }',
     'JarInputStream(it).let { true } }',
     dependency_suite, 'where Gradle infers the module path, a library that names its module forces when its manifest moves to or from the start of the jar'),
    ('a versioned class a later entry shares does not count as shadowing', DEPENDENCY_RULE,
     'listOfNotNull(name, if (multiRelease) ClasspathRecord.plainName(name) else null)',
     'listOf(name)',
     dependency_suite, "a versioned class of a multi-release jar counts under its plain name"),
    ("a directory's entry that comes or goes names nothing", DEPENDENCY_RULE,
     '            directories += movedEntries(old, new)\n',
     '',
     dependency_suite, "a directory's entry that comes or goes names the directory and the one above it"),
    ("a directory's entry that comes or goes does not name the directory above", DEPENDENCY_RULE,
     'flatMap { listOf(it, ClasspathRecord.parentOf(it.removeSuffix("/"))) }',
     'toList()',
     dependency_suite, "a directory's entry that comes or goes names the directory and the one above it"),
    ('a directory of a jar without an entry for it is recorded as having one', CLASSPATH_RECORD,
     '        (listed.keys - own - "/").forEach { rows[NO_ENTRY + it.removeSuffix("/")] = "-" }\n',
     '',
     dependency_suite, "a directory's entry that comes or goes names the directory and the one above it"),
    ('the entry of an empty directory is not recorded', CLASSPATH_RECORD,
     '        (own - listed.keys).forEach { rows[ENTRY_ONLY + it.removeSuffix("/")] = "-" }\n',
     '',
     dependency_suite, "a directory's entry that comes or goes names the directory and the one above it"),
    ('a resource alone makes no package of a library that declares its module', CLASSPATH_RECORD,
     'DECLARED -> listOf(anyFile)',
     'DECLARED -> listOf(classes)',
     dependency_suite, "on the module path a library that declares its module gains a package with any file, and one with another module's name does not"),
    ('the services of a library that declares its module are compared', CLASSPATH_RECORD,
     '        if (declaresItsModule(files, multiRelease)) return described\n',
     '        if (MODULE_INFO in files) return described\n',
     dependency_suite, "on the module path a library that declares its module gains a package with any file, and one with another module's name does not"),
    ('a library that starts to name its module as its file name did is accepted', CLASSPATH_RECORD,
     'if (MODULE_INFO in files || descriptors.isEmpty() && manifestName == null) descriptors',
     'if (MODULE_INFO in files || descriptors.isEmpty()) descriptors',
     dependency_suite, 'where the module path holds only libraries that name their module, any other narrows, and one that starts to name it forces'),
    ('a library that names no module is judged on an inferred module path', DEPENDENCY_RULE,
     'versions.any(ClasspathRecord::namesItsModule)',
     'true',
     dependency_suite, 'where the module path holds only libraries that name their module, any other narrows, and one that starts to name it forces'),
    ('a module gone from the module path is accepted', DEPENDENCY_RULE,
     'gone.sorted().firstOrNull {',
     'gone.sorted().take(0).firstOrNull {',
     dependency_suite, 'a module gone from the module path forces, and one gone from the class path does not'),
    ('an action that may add a module path is trusted', TEST_TASK_WIRING,
     ' || untrustedAction(test, jacocoOn) != null',
     '',
     unit_suite, 'a test task asks for a module path in its arguments, its environment, or an action that may add one'),
    ("Surefire's useModulePath is not read", MAVEN_RECORDING,
     '        if (uses?.trim().equals("false", ignoreCase = true)) return false\n',
     '',
     maven_suite, 'with useModulePath off a bump narrows, and an argLine that hands the fork a module path runs every test'),
    ('a module declared in a test classes directory is not seen', MODULE_PATH,
     'entry.isDirectory -> File(entry, DESCRIPTOR).isFile',
     'entry.isDirectory -> false',
     unit_suite, "test classes that declare a module do, a directory, a jar and one that cannot be read"),
    ('a module declared in a jar is not seen', MODULE_PATH,
     'jar.getEntry(DESCRIPTOR) != null ||',
     '',
     unit_suite, "test classes that declare a module do, a directory, a jar and one that cannot be read"),
    ('a jar whose manifest names a module is not taken for one as Gradle takes it', MODULE_PATH,
     'automatic && jar.manifest',
     'false && jar.manifest',
     unit_suite, "a jar whose manifest alone names a module declares one only where the build tool takes it for one"),
    ("a module path among the test JVM's arguments is not seen", MODULE_PATH,
     "argument.substringBefore('=') in OPTIONS",
     'false',
     unit_suite, "an option that hands the JVM a module path asks for it, and one that adds the JDK's modules does not"),
    ('a module path in a variable the JVM reads options from is not seen', MODULE_PATH,
     'OPTION_VARIABLES.any { name ->',
     'OPTION_VARIABLES.none { name ->',
     unit_suite, "each variable a JVM reads options from can ask for a module path"),
    ("Gradle's inferred module path is not seen", SELECTION_WIRING,
     'test.modularity.inferModulePath.getOrElse(true), test.testClassesDirs.files,',
     'false, test.testClassesDirs.files,',
     functional_suite, "a bumped module that gains a provider runs the test asking for one"),
    ("Surefire's module path is not seen", MAVEN_RECORDING,
     '        return ModulePath.declares(listOf(tests, main))',
     '        return false',
     maven_suite, "a bumped module that gains a package runs the test probing for a class of it"),
    ("Failsafe's module path is told from the class directory, not the jar", MAVEN_RECORDING,
     'project.artifact?.file?.takeIf { failsafe && it.isFile }',
     'null',
     maven_suite, "an integration test whose module only the packaged jar declares runs over a bump that gains a provider"),
    ("a moved module accounts for another file that took its jar's key", DEPENDENCY_RULE,
     ".all { it.kind == ClasspathRecord.MODULE && it.identity in accounted }",
     ".isNotEmpty()",
     dependency_suite, "a moved module does not account for another file that took its transformed jar's key"),
    ("a module descriptor newer than the daemon's JDK is compared by its bytes", CLASSPATH_RECORD,
     "it[6] = 0; it[7] = 53",
     "it[6] = it[6]",
     dependency_suite, "on the module path a transformed jar whose module descriptor declares something else forces, and one with another version alone does not"),
    ("unchanged files beside a renamed transformed jar move", CLASSPATH_FILES,
     "            moved -= listOf(gone, now)\n",
     "",
     unit_suite, "unchanged files beside a jar whose name moved are no move of their own, and changed ones are"),
    ("an executable bit a transform sets beside its jar is not compared", TRANSFORM_CACHE,
     "file.isFile && file.canExecute()",
     "false",
     unit_suite, "an executable bit a transform sets beside its jar moves the row"),
    ("a moved module accounts for a dependency whose key begins with its own", DEPENDENCY_RULE,
     "!key.startsWith(ClasspathFiles.DEPENDENCY_PREFIX) && (row",
     "(row",
     dependency_suite, "a module that leaves with a transformed directory does not account for another entry beneath the same key"),
    ("a repeated jar's number hides it from the test JVM's arguments", CLASSPATH_FILES,
     'key.substringAfterLast(\'/\').replace(REPEATED, "")',
     "key.substringAfterLast('/')",
     dependency_suite, "a bumped transformed jar whose repeated name the test JVM's arguments hold forces"),
    ("a SNAPSHOT in the Maven repository is named by its path", CLASSPATH_FILES,
     '                    home.key == USER_HOME -> contentDigest(entry)\n',
     '                    home.key == MAVEN_REPOSITORY -> NAMED_BY_PATH\n                    home.key == USER_HOME -> contentDigest(entry)\n',
     maven_suite, "a SNAPSHOT dependency replaced in the repository runs every test"),
    # The map's age, not the merge-base: the change set is the union of the diffs against the
    # widened base and against the stamp, so a merge-base of the base with itself changes nothing.
    ("a Maven selecting run does not widen to the map's age", MAVEN_SELECTION,
     "            base, readCaptureStamp(mapDir), File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).isFile,",
     "            base, null, false,",
     maven_suite, "a change committed after the capture runs its tests though the base is newer"),
    ("a Maven capture that stops after a failure dates the map", MAVEN_RECORDING,
     "        if ((stopAfter?.toIntOrNull() ?: 0) > 0) return",
     "        if (false) return",
     maven_suite, "a capture that stops after a failure leaves the map's stamp as it was"),
    ("a Maven capture of only the last failures dates the map", MAVEN_RECORDING,
     '            return "runLastFailed is set, so the run may hold only the tests that failed last time"\n',
     "            return null\n",
     maven_suite, "a capture of only the last failures keeps the map of every test"),
    ("a Maven run with no earlier reports counts as one of only the last failures", MAVEN_RECORDING,
     "runsLastFailed(project, execution, configuration) && (reports == null || holdsAnEarlierRun(reports))\n",
     "runsLastFailed(project, execution, configuration)\n",
     maven_suite, "a capture of only the last failures keeps the map of every test"),
    ("Surefire's marker of an interrupted run is not looked for", MAVEN_RECORDING,
     '            File(reports.absoluteFile.parentFile, ".${reports.name}-run-in-progress").exists()',
     "            false",
     maven_suite, "a capture of only the last failures keeps the map of every test"),
    ("Failsafe's capture of only the last failures asks Surefire's property", MAVEN_RECORDING,
     'if (execution.artifactId == FAILSAFE) "failsafe.runLastFailed" else "surefire.runLastFailed"',
     '"surefire.runLastFailed"',
     maven_suite, "a capture of only the last failed integration tests leaves their map as it was"),
    ("a Maven selecting run that stops after a failure leaves a record", MAVEN_RECORDING,
     "                ?.toIntOrNull()?.let { it > 0 } == true,",
     "                ?.toIntOrNull()?.let { false } == true,",
     maven_suite, "a selecting run that stops after a failure leaves no record, so a complement runs every test"),
    ("a Maven selecting or complement run keeps failIfNoTests", MAVEN_RECORDING,
     "                allowNoTests(configuration)\n",
     "",
     maven_suite, "a module whose every test is left out passes under failIfNoTests"),
    # Failsafe's verify reads its own failIfNoTests, over the summary of what integration-test ran.
    ("a Maven selecting run keeps failIfNoTests on Failsafe's verify", MAVEN_RECORDING,
     "                if (execution.artifactId == FAILSAFE) narrowedSummaries += summariesOf(project, execution)\n",
     "",
     maven_suite, "a selecting run that leaves out every integration test passes a verify that fails on none"),
    ("a Maven run that leaves nothing out turns failIfNoTests off on Failsafe's verify", MAVEN_RECORDING,
     " && summariesOf(event.project, execution).any { it in narrowedSummaries }) {",
     ") {",
     maven_suite, "a selecting run that leaves out every integration test passes a verify that fails on none"),
    ("a refused Maven selection turns failIfNoTests off on Failsafe's verify", MAVEN_RECORDING,
     "            if (leavesOut && properties.getProperty(AgentContract.REFUSED_PROPERTY) == null) {\n                allowNoTests(configuration)\n",
     "            if (leavesOut && (execution.artifactId == FAILSAFE || properties.getProperty(AgentContract.REFUSED_PROPERTY) == null)) {\n                allowNoTests(configuration)\n",
     maven_suite, "a selecting run that leaves out every integration test passes a verify that fails on none"),
    ("a refused Maven selection turns Surefire's failIfNoTests off", MAVEN_RECORDING,
     "            if (leavesOut && properties.getProperty(AgentContract.REFUSED_PROPERTY) == null) {\n                allowNoTests(configuration)\n",
     "            if (leavesOut && (execution.artifactId != FAILSAFE || properties.getProperty(AgentContract.REFUSED_PROPERTY) == null)) {\n                allowNoTests(configuration)\n",
     maven_suite, "a refused selection that finds no test fails under failIfNoTests, as the build does without it"),
    ("a Maven selection without a map turns failIfNoTests off", MAVEN_RECORDING,
     "            val leavesOut = kind == RunPlan.Kind.COMPLEMENT || !MapReader.noMap(mapDir)\n",
     "            val leavesOut = true\n",
     maven_suite, "a refused selection that finds no test fails under failIfNoTests, as the build does without it"),
    ("an unset expression in Failsafe's skipTests falls back to the property", MAVEN_RECORDING,
     'resolved(project, it).orEmpty().ifEmpty { "false" }',
     "resolved(project, it)",
     maven_suite, "integration tests Failsafe runs under skipTests are recorded"),
    # Failsafe 3.6 reads no property for skipTests: the tests run, so the run must be wired.
    ("Failsafe is taken to read the skipTests property at any version", MAVEN_RECORDING,
     'execution.artifactId != FAILSAFE || configuration.getChild("skipTests") != null',
     "true",
     maven_suite, "integration tests Failsafe runs under skipTests are recorded"),
    ("a Maven selecting run says nothing of runLastFailed", MAVEN_RECORDING,
     "            if (runsOnlyLastFailed(project, execution, configuration, knownReports)) {",
     "            if (false) {",
     maven_suite, "a capture of only the last failures keeps the map of every test"),
    # A POM edit that sets a failure switch reaches the record by the property and by the parameter reading it.
    ("a failure switch in a POM's properties is compared by its name", MAVEN_RECORDING,
     "name !in BUILD_CONTROL_PROPERTIES && ",
     "",
     maven_suite, "a POM property that is a switch for treating failures runs nothing extra"),
    ("a failure switch in a POM's properties is compared by the parameter that reads it", MAVEN_RECORDING,
     "canonical(configuration, fork.origins(project), BUILD_CONTROL.keys)",
     "canonical(configuration, fork.origins(project))",
     maven_suite, "a POM property that is a switch for treating failures runs nothing extra"),
    ("a failure switch in a POM's properties is compared by an earlier test execution", MAVEN_EARLIER,
     "BUILD_CONTROL.keys else emptySet()",
     "emptySet<String>() else emptySet()",
     maven_suite, "a POM property that is a switch for treating failures runs nothing extra"),
    # RAT reads the root's ignore file, not the one beside the maps, and lists hidden directories before 0.16.1.
    ("RAT before 0.16.1 is not named as listing the state directory", MAVEN_LICENCE_WALK,
     '"com.mycila:license-maven-plugin", RAT)',
     '"com.mycila:license-maven-plugin")',
     maven_suite, "RAT up to 0_16 refuses the state directory and is named, until an exclude or a file it reads holds it"),
    ("RAT is named though the root's gitignore holds the state directory", MAVEN_LICENCE_WALK,
     "(gitignore == null || !ignoresState(gitignore)) && ",
     "",
     maven_suite, "RAT up to 0_16 refuses the state directory and is named, until an exclude or a file it reads holds it"),
    # Explain's documented command skips the tests with a property no selecting run has.
    ("Maven explain compares the skipTests it was given", MAVEN_EXPLAIN,
     "Settings.Environment.of(module, session).ignoring(ANSWER_SKIPS),",
     "Settings.Environment.of(module, session),",
     maven_suite, "explain after package answers for a module behind a sibling's jar as the selecting run decides"),
    ("no map is known to have been recorded with a system property", ENVIRONMENT_FINGERPRINT,
     '.any { "$PROPERTY$name" in it }',
     ".any { false }",
     unit_suite, "a map says which system properties its JVMs ran with"),
    ("Maven explain does not say the map was recorded under skipTests", MAVEN_EXPLAIN,
     "ANSWER_SKIPS.filter { EnvironmentFingerprint.recordsProperty(mapDir, it) }",
     "ANSWER_SKIPS.filter { false }",
     maven_suite, "explain says that a map recorded under skipTests narrows only with it"),
    # A POM's own <skipTests> outranks the property, so the documented command would run and record the suite.
    ("a packaged Maven goal leaves the tests to the POM's skipTests", MAVEN_LIFECYCLE,
     "        if (answering) session.request.executionListener =",
     "        if (false) session.request.executionListener =",
     maven_suite, "asked after package, explain runs no test and leaves the map alone, whatever the POM makes of skipTests"),
    ("a packaged Maven goal says nothing of JaCoCo switched off with the tests", MAVEN_LIFECYCLE,
     "it is ScopeOutcome.NotApplied && it.kind == ScopeOutcome.NotApplied.Kind.JACOCO_DISABLED",
     "false",
     maven_suite, "asked after package, explain runs no test and leaves the map alone, whatever the POM makes of skipTests"),
    ("a goal that packages is warned about", MAVEN_PACKAGED,
     "    if (goals.any { it in FROM_PACKAGE }) return null\n",
     "",
     maven_unit_suite, "a goal after package, or another goal, needs none"),
    ("integration tests whose agent is yet to come are answered as declined", MAVEN_PACKAGED,
     "goals.any { it in FROM_INTEGRATION } else hasPhase(goals)", "hasPhase(goals) else hasPhase(goals)",
     maven_unit_suite, "the integration tests' agent can be missing only once the phase that prepares it has run"),
    ("one module alone is asked for its jar", MAVEN_PACKAGED,
     "    if (phased && modules == 1) return null\n",
     "",
     maven_unit_suite, "one module alone needs a phase that compiles it, not its jar"),
    ("RAT 0.16.1 is taken to list hidden directories", MAVEN_LICENCE_WALK,
     "?.let { it.groupValues[1].toInt() <= 16 } == true",
     "!= null",
     maven_unit_suite, "RAT lists hidden directories up to 0_16 only"),
    ("a gitignore line RAT does not honour is taken to hold the state directory", MAVEN_LICENCE_WALK,
     'in setOf(".yoriwake/", ".yoriwake/**")',
     'in setOf(".yoriwake/", ".yoriwake/**", ".yoriwake")',
     maven_unit_suite, "an ignore file that holds the state directory is recognised"),
    ("an exclude of every hidden directory is not seen to cover the state directory", MAVEN_LICENCE_WALK,
     "    return STATE_FILES.all { file -> patterns.any { it.matches(file) } }\n",
     "    return false\n",
     maven_unit_suite, "excludes that leave out every hidden directory are not named"),
    ("the doctor's Maven replay runs each commit without its tests", MAVEN_REPLAY_MOJO,
     "                    !skipsAnswerTests(name, user.getProperty(name))\n",
     "                    true\n",
     maven_suite, "the doctor replays the history, judging the commits before adoption, and recommends in Maven's form"),
    # The replay loads the plugin by a file of its own, which would force every commit it judges.
    ("the Maven replay counts the extensions file it writes as a change", MAVEN_SELECTION,
     " || ReplayWiring.wroteExtensions(session, root, path)",
     "",
     maven_suite, "the doctor replays the history, judging the commits before adoption, and recommends in Maven's form"),
    ("the Maven replay counts what it merges into a commit's extensions file as a change", REPLAY_MAVEN_BUILD,
     '            Runner.git(worktree, "update-index", "--assume-unchanged", EXTENSIONS);\n',
     "",
     maven_suite, "a commit's own extensions file forces the commit that edits it and no other"),
    ("a resumed Maven replay leaves the extensions file hidden from git", REPLAY_MAVEN_BUILD,
     '            Runner.git(worktree, "update-index", "--no-assume-unchanged", EXTENSIONS);\n',
     "",
     maven_suite, "a replay stopped after its first run resumes onto a commit that edits its extensions file, or deletes it"),
    ("the Maven replay takes any file named extensions.xml for its own", "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/ReplayWiring.kt",
     "path.endsWith(EXTENSIONS) && ",
     "",
     maven_unit_suite, "only the reactor root's own extensions file is the replay's"),
    ("the Maven replay drops an explicit skipTests=false", MAVEN_PACKAGED,
     'name in ANSWER_SKIPS && value != null && (value.isEmpty() || value.equals("true", ignoreCase = true))',
     "name in ANSWER_SKIPS && value != null",
     maven_unit_suite, "an answering goal asked to run no test runs none, by either switch"),
    ("a packaged Maven goal fails on the integration tests an earlier run failed", "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/SkippedTests.kt",
     'execution.artifactId == Recording.FAILSAFE && execution.goal == "verify"',
     "false",
     maven_suite, "asked after verify without a test, explain does not fail on an earlier run's failed integration tests"),
    ("RAT's settings are not read from its executions", MAVEN_LIFECYCLE,
     "(listOf(plugin.configuration) + plugin.executions.map { it.configuration })",
     "listOf(plugin.configuration)",
     maven_suite, "RAT up to 0_16 refuses the state directory and is named, until an exclude or a file it reads holds it"),
    ("a failure switch is missing from the build's own", "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/BuildControl.kt",
     '    "trimStackTrace" to setOf("trimStackTrace"),\n',
     "",
     maven_unit_suite, "a switch for treating failures or for the report is no change"),
    ("every failed Maven query is blamed on a missing download", MCP_BUILD_QUERY,
     'tail.stream().anyMatch(line -> line.contains("offline mode"))',
     "true",
     mcp_unit_suite, "aFailedMavenBuildNamesTheDownloadOnlyWhenSomethingWasMissingOffline"),
    ("the Maven replay asks before the modules' jars exist", REPLAY_MAVEN_BUILD,
     '                "package", "-Dmaven.test.skip.exec=true", "-Dmaven.test.failure.ignore=true", PLUGIN_GROUP',
     '                "test-compile", PLUGIN_GROUP',
     maven_suite, "a commit's own extensions file forces the commit that edits it and no other"),
    ("a Maven goal that needs the jars gives no warning before them", MAVEN_LIFECYCLE,
     "        if (!replay) packageWarning(",
     "        if (false) packageWarning(",
     maven_suite, "explain after package answers for a module behind a sibling's jar as the selecting run decides"),
    # Explain works on a copy: the selecting steps write the change set and capture markers.
    ("Maven explain writes into the map it explains", MAVEN_EXPLAIN,
     "                name, copy, project.basedir",
     "                name, mapDir, project.basedir",
     maven_suite, "explain says what a selecting run would run and writes its file"),
    # Explain compares the environment the selecting run would, and names what nobody compares.
    ("Maven explain compares no environment", MAVEN_EXPLAIN,
     "                environment = environment, undated = null,",
     "                environment = null, undated = null,",
     maven_suite, "explain over a map recorded under another user property says the run would run everything"),
    ("Maven explain names no variable the tests read uncompared", MAVEN_EXPLAIN,
     "                EnvironmentFingerprint.uncomparedReads(copy, rules).forEach {",
     "                emptyList<String>().forEach {",
     maven_suite, "explain under the recorded environment narrows and names a variable a test read that nobody compares"),
    # With a trusted-map list, a map it does not vouch for never narrows.
    ("the Maven provenance check refuses nothing", MAVEN_SELECTION,
     "            MapProvenance.verify(mapDir, listed[listedName]).refusal?.let { (refusal, reason) ->",
     "            MapProvenance.verify(mapDir, listed[listedName]).refusal?.takeIf { false }?.let { (refusal, reason) ->",
     maven_suite, "a map the list does not name runs every test and records a new map"),
    # The Apache build cache restores an execution without starting it, so nothing could select it.
    ("the Apache build cache is ignored", MAVEN_BUILD_CACHE,
     "        if (!loaded || property.equals(\"false\", ignoreCase = true)) return null",
     "        if (true) return null",
     maven_suite, "with the Apache build cache on every execution declines"),
    # Develocity chooses or distributes these tests where yoriwake cannot see them.
    ("Develocity's Predictive Test Selection is ignored", MAVEN_DEVELOCITY,
     "            selection == true -> ScopeOutcome.NotApplied(",
     "            false && selection == true -> ScopeOutcome.NotApplied(",
     maven_suite, "Predictive Test Selection on an execution declines it"),
    ("Develocity's Test Distribution is ignored", MAVEN_DEVELOCITY,
     "            distribution == true -> ScopeOutcome.NotApplied(",
     "            false && distribution == true -> ScopeOutcome.NotApplied(",
     maven_suite, "Test Distribution on an execution declines it"),
    # Two run kinds together must fail the build before any execution is wired.
    ("Maven run kinds asked together only warn", MAVEN_SELECTION,
     '            RunPlan.check(asked) { "-D$it" }\n',
     "",
     maven_suite, "two run kinds asked together fail the build before any test runs"),
    # Explain says what the build would do, declines included.
    ("Maven explain ignores the declines", MAVEN_EXPLAIN,
     "        if (declined != null) {",
     "        if (declined != null && false) {",
     maven_suite, "explain reports a declined execution as running everything"),
    # Develocity loaded and its settings unreadable: doubt declines.
    ("Develocity's unreadable settings are read as off", MAVEN_DEVELOCITY,
     "            distribution == null || selection == null -> ScopeOutcome.NotApplied(",
     "            false -> ScopeOutcome.NotApplied(",
     maven_suite, "a setting that cannot be read as true or false declines"),
    # A map whose capture commit git cannot relate refuses, as on Gradle.
    ("a Maven selecting run trusts a map git cannot relate", MAVEN_SELECTION,
     "            if (a.startsWith(\"-\") || b.startsWith(\"-\")) null\n            else git.run(",
     "            if (true) a\n            else git.run(",
     maven_suite, "a map captured at a commit git cannot relate refuses and captures"),
    # MAVEN USERS READ MAVEN REMEDIES. Each line below is shared with Gradle and says a setting or a
    # command; on Maven `-P` selects a profile and a Gradle task path names nothing.
    # Maven records the framework its executions run on, or every audit lists `framework-unknown`,
    # whose remedy no Maven run can clear.
    ("Maven records no framework for the audit", MAVEN_RECORDING,
     "        Audit.TaskFacts.write(mapDir, facts.reported, parallelism = inJvm, agentNotOnArgLine = agentMissing.takeIf { it })\n",
     "",
     maven_suite, "an execution on JUnit 4 alone audits as off the Platform with a Maven remedy"),
    # From Surefire 3.6 plain JUnit 4 runs on the Platform and narrows: the classpath's framework
    # alone would print a blocker that does not hold.
    ("the Maven audit and doctor read plain JUnit 4 on the Platform as off it", MAVEN_RUN_DECLINES,
     "        val reported get() = if (onPlatform && parallelism == null) Audit.TaskFacts.PLATFORM else framework\n",
     "        val reported get() = framework\n",
     maven_unit_suite, "plain JUnit 4 is reported on the Platform where Surefire runs it there, unless it runs in parallel"),
    # A run declined because its argLine drops the JaCoCo agent says so to the audit, which can
    # read no argLine of its own: prepare-agent sets it only in a run.
    ("Maven records no argLine decline for the audit", MAVEN_RECORDING,
     "agentNotOnArgLine = agentMissing.takeIf { it })\n",
     "agentNotOnArgLine = null)\n",
     maven_suite, "an argLine without the JaCoCo agent audits as declined with the Maven remedy"),
    # The JaCoCo declines reach the Maven audit too, where Gradle's `jacoco` plugin names nothing.
    ("the Maven audit gives a skipped JaCoCo agent Gradle's remedy", AUDIT_COMPUTE,
     "                    ScopeOutcome.NotApplied.Kind.JACOCO_DISABLED -> if (maven) {",
     "                    ScopeOutcome.NotApplied.Kind.JACOCO_DISABLED -> if (false) {",
     unit_suite, "on Maven the JaCoCo declines and in-JVM parallelism name Maven's settings"),
    ("Maven records a JUnit 4 execution as on the JUnit Platform", MAVEN_RUN_DECLINES,
     '            "junit:junit" in artifacts -> Audit.TaskFacts.JUNIT4\n',
     '            "junit:junit" in artifacts -> Audit.TaskFacts.PLATFORM\n',
     maven_suite, "an execution on JUnit 4 alone audits as off the Platform with a Maven remedy"),
    # The audit takes declines from Maven's own route, so a declined execution reads its remedy.
    ("the Maven audit leaves an execution's decline out", MAVEN_AUDIT,
     "            val blockers = Audit.blockers(Audit.TaskFacts.read(mapDir), scopeRefusal = declined, maven = true)",
     "            val blockers = Audit.blockers(Audit.TaskFacts.read(mapDir), scopeRefusal = null, maven = true)",
     maven_suite, "a legacy provider named in the POM audits with its decline's remedy"),
    ("a declined run's line names Gradle's flag on Maven", SELECTING_STEP,
     '                "test runs as on a run without ${host.flag(flag)}."',
     '                "test runs as on a run without -P$flag."',
     maven_suite, "on a branch fullRunBranches lists a selecting run runs everything and records the map"),
    # The selector's advice on an empty change set runs in the test JVM and, for an explanation, in
    # Maven's own JVM: the host's spelling of the base flag reaches it only through the change set.
    ("the change set names Gradle's base flag on Maven", SELECTING_STEP,
     "                else mapOf(BASE_FLAG_PROPERTY to listOf(host.flag(SettingNames.BASE)))",
     "                else emptyMap()",
     maven_suite, "explain on an empty change set names Maven's base flag"),
    ("the selector is not handed the base flag", FILTER_RULE,
     "                .withBaseFlag(property.apply(AgentContract.BASE_FLAG_PROPERTY))\n",
     "",
     agent_suite, "an empty change set names the base flag the change set file spells"),
    ("the base flag is read from the test JVM's properties, not the change set file", FILTER_RULE,
     "                    AgentContract.IGNORED_PATHS_PROPERTY,\n                    AgentContract.BASE_FLAG_PROPERTY)));",
     "                    AgentContract.IGNORED_PATHS_PROPERTY)));",
     agent_suite, "an empty change set names the base flag the change set file spells"),
    ("an isolated map's reason names Gradle's flags whatever the host", CAPTURE_DECISION,
     '                "Only a run without ${flag(SettingNames.SELECT)} updates it; pass " +',
     '                "Only a run without -P${SettingNames.SELECT} updates it; pass " +',
     unit_suite, "a full run over a map recorded in isolation names the flags as the host spells them"),
    ("a forced run points to a Gradle task to explain it whatever the host", FORCING_PATHS,
     '"told apart from tracked ones; $explain lists a sample in explain.json."',
     '"told apart from tracked ones; ${explainTask(task)} lists a sample in explain.json."',
     unit_suite, "paths git could not tell apart point to the explain step their caller names"),
    ("the Maven audit gives a JUnit 4 execution Gradle's remedy", AUDIT_COMPUTE,
     "        maven -> add(\n",
     "        false -> add(\n",
     unit_suite, "on Maven no blocker's remedy is a Gradle setting, flag or script"),
    ("the Maven audit asks a declined execution to record its framework", AUDIT_COMPUTE,
     "        facts.framework == null && maven && scopeRefusal != null -> Unit\n",
     "        false -> Unit\n",
     unit_suite, "on Maven a declined execution names its decline, not a framework no run of it records"),
    # Two timings answer the payback question on Maven as on Gradle.
    ("the Maven audit passes no toll", MAVEN_AUDIT,
     "toll = toll, blockers = blockers, maven = true)",
     "toll = null, blockers = blockers, maven = true)",
     maven_suite, "an audit given two timings answers the payback question"),
    # The harness's Maven build seam (bench/maven_build.py and run.py's dispatch to it).
    ("a Maven arm reads an earlier arm's reports as its own", MAVEN_HARNESS,
     "    fresh = [p for p in glob.glob(pattern) if os.path.getmtime(p) >= since]",
     "    fresh = glob.glob(pattern)", maven_harness_suite,
     "a report older than the arm was read as that arm's results"),
    ("a Maven map is taken from whichever execution's directory sorts first", MAVEN_HARNESS,
     "    directory = map_dir_of(checkout, key)\n    return directory if",
     "    directory = (sorted(glob.glob(os.path.join(maps_root(checkout), \"*\"))) or [\"\"])[0]\n"
     "    return directory if", maven_harness_suite,
     "another module's default-test map was handed over"),
    ("a skipped Maven execution counts as one that ran", MAVEN_HARNESS,
     "        elif any(marker in line for marker in SKIPPED):", "        elif False:",
     maven_harness_suite, "a skipped execution counted as run"),
    ("a Maven execution Develocity's extension skipped counts as one that ran", MAVEN_HARNESS,
     "        elif line.rstrip() == EXTENSION_SKIPPED:", "        elif False:",
     maven_harness_suite, "Develocity's extension skipped counted as run"),
    ("a Maven capture line is read as why selection ran everything", MAVEN_HARNESS,
     "        if reason.startswith(skip_openers):\n            continue",
     "        if False:\n            continue", maven_harness_suite, "the reason read as"),
    ("a declined Maven execution is scored as a selection", PY_SRC,
     "        if token:\n            return (f\"ran {self.name} declined",
     "        if False:\n            return (f\"ran {self.name} declined", maven_harness_suite,
     "an arm whose execution was declined was scored"),
    ("a Maven arm that ran an upstream module's tests is scored", PY_SRC,
     "        if others:\n            return (f\"ran tests of",
     "        if False:\n            return (f\"ran tests of", maven_harness_suite,
     "a row whose upstream module's tests ran was scored"),
    ("any failed Maven compile is discarded as the generator's", MAVEN_HARNESS,
     '    return "COMPILATION ERROR" in log or re.search(r"^\\[ERROR\\] e: ", log, re.M) is not None',
     "    return True", maven_harness_suite,
     "a dependency resolution failure was read as a generator rejection"),
    ("a missing Maven artifact is retried as a transient download", MAVEN_HARNESS,
     "    if not transfers or any(NOT_TRANSIENT_MAVEN.search(line) for line in errors) \\",
     "    if not transfers or False \\", maven_harness_suite, "a 404 was retried"),
    ("a Maven row builds over a resource the tree no longer has", MAVEN_HARNESS,
     "            os.remove(path)\n            removed.append(output)",
     "            removed.append(output)", maven_harness_suite,
     "a resource renamed away survived"),
    ("a Gradle project's arm is driven through Maven", PY_SRC,
     "    if maven_build.is_maven(project):\n        return _maven_build(",
     "    if True:\n        return _maven_build(", maven_harness_suite,
     "a Gradle project's arm did not run Gradle"),
    ("a Maven sweep runs complement ground truth", PY_SRC,
     '                                    args.ground_truth != "full")',
     "                                    False)", maven_harness_suite,
     "a Maven run with --ground-truth check was not refused"),
    ("a Maven recording run without a map passes on to its shards", PY_SRC,
     "        if capture_map or not recording:", "        if True:", maven_harness_suite,
     "a recording run without a map was not refused naming"),
    ("a Maven build killed without its failure banner is filed as not run", MAVEN_HARNESS,
     '    return log is None or "[INFO] BUILD SUCCESS" not in log',
     '    return log is not None and "[INFO] BUILD FAILURE" in log', maven_harness_suite,
     "killed without its failure banner"),
    ("a resource a mutation added outlives its restore into a later invocation", MAVEN_HARNESS,
     "        seen = set()\n    removed = []", "        return []\n    removed = []",
     maven_harness_suite, "a resource a mutation added survived its restore"),
    ("staging reformats POM lines it did not edit", MAVEN_HARNESS,
     '            written += lines[i1:i2] if tag == "equal" else after[j1:j2]',
     "            written += after[j1:j2]", maven_harness_suite,
     "staging rewrote lines it did not edit"),
    ("staging adds a second JaCoCo agent beside the guest's", MAVEN_HARNESS,
     "    if not any(execution.agent_goal in other.agent_goals() for other in poms):",
     "    if True:", maven_harness_suite, "a reactor with its own agent gained a second"),
    ("staging declares JaCoCo twice in a root POM that already declares it", MAVEN_HARNESS,
     "        if theirs is not None:", "        if False:", maven_harness_suite,
     "gained a second declaration"),
    ("staging adds a second execution beside one declared without an id", MAVEN_HARNESS,
     '                  and (pom.text(e, "id") or "default") == execution.id), None)',
     '                  and pom.text(e, "id") == execution.id), None)', maven_harness_suite,
     "gained a second one named default"),
    ("staging cannot place its edit under a tag spread over lines", MAVEN_HARNESS,
     '            if spread and not markup.group().startswith(("<!", "<?")):',
     "            if False:", maven_harness_suite, "the root's tag spread over lines"),
    ("staging counts a tag inside a comment as a tag spread over lines", MAVEN_HARNESS,
     '            if spread and not markup.group().startswith(("<!", "<?")):',
     "            if spread:", maven_harness_suite, "a nested tag spread over lines"),
    ("staging writes a POM that does not read back as the tree it edited", MAVEN_HARNESS,
     "        if reread is None or self.serialized(reread) != self.serialized(self.tree):",
     "        if False:", maven_harness_suite, "does not read back as the tree it edited"),
    # A dependency bump selects the tests that reached the moved jars, and forces for all else.
    ("the dependency classifier accepts a line of any shape", COORDINATE_DIFF,
     '                } ?: return Verdict.Refused(path, after, "not a version change of a shape this rule knows")',
     "                } ?: Bump(path, shape)",
     functional_suite, "a build script edit that is no version bump runs every test, flag or not"),
    # An input with no content of its own prints by its identity hash, a random number of up to eight
    # digits. Taken for content, it runs every test; a value taken for one hides that value's change.
    ("an object whose identity hash is short is taken for a setting", PRINTED_IDENTITY,
     "if (printsIdentity(value, it) || namesObject(it, bareName = true)) NO_CONTENT",
     "if (namesObject(it, bareName = true)) NO_CONTENT",
     unit_suite, "an object printed by its identity is no input, however short its hash is"),
    ("a setting such as user@1a2b3c is taken for an object's identity", PRINTED_IDENTITY,
     "        ('$' in type || named && (bareName || '.' in type || array))\n",
     "        true\n",
     unit_suite, "a text that only looks like an object's identity stays compared"),
    ("a change to an array a build gives its tests as an input is not seen", PRINTED_IDENTITY,
     "        value.javaClass.isArray -> ",
     "        value is Thread -> ",
     unit_suite, "an array is compared by its elements"),
    ("an object in a list hides the values beside it", PRINTED_IDENTITY,
     "                else -> held.withContent()\n",
     "                else -> NO_CONTENT\n",
     unit_suite, "an object printed by its identity is no input, however short its hash is"),
    # A build file's edit is accepted by its effect only on what every record compares: the test
    # task's actions, settings, environment and dependency outputs, the Surefire configuration, the
    # files the build writes that tests read, and a map that holds the record at all.
    ("a build's action on the test task is trusted", TEST_TASK_WIRING,
     "            else -> return name",
     "            else -> Unit",
     functional_suite, "an action the build adds to the test task runs every test when a build file changes, and the test it breaks fails"),
    ("a build's own action is trusted as test-retry's", TEST_TASK_WIRING,
     "    inner.javaClass.name in TEST_RETRY_ACTIONS",
     "    true",
     functional_suite, "a build edit that adds its own action beside the retry's runs every test"),
    ("a build's own action is trusted as Develocity's", TEST_TASK_WIRING,
     "    inner.javaClass.name in TEST_RETRY_ACTIONS || isDevelocityAction(inner.javaClass)",
     "    inner.javaClass.name in TEST_RETRY_ACTIONS || inner.javaClass.name.isNotEmpty()",
     functional_suite, "a build edit that adds its own action beside the retry's runs every test"),
    ("GraalVM's test-id cleanup is not trusted", TEST_TASK_WIRING,
     "        inner.javaClass.name == GRAALVM_CLEANUP_ACTION",
     "        false",
     functional_suite, "a build edit that leaves the test task as recorded runs nothing extra, GraalVM's native plugin applied"),
    ("a build's own action is trusted as GraalVM's", TEST_TASK_WIRING,
     "        inner.javaClass.name == GRAALVM_CLEANUP_ACTION",
     "        inner.javaClass.name.isNotEmpty()",
     functional_suite, "a build edit that adds an action named as the GraalVM plugin's runs every test"),
    # GraalVM's native test image is made from the ids `test` listed and waits for no later task, so a
    # budgeted recording in a build that makes it isolates no class. An application's image takes no ids
    # and costs nothing.
    ("any native test image counts as made from a test task's tests", NATIVE_TEST_IDS,
     "        images.firstOrNull { written == null || it.ids == null || it.ids in written }?.let { build.set(it.path) }",
     "        images.firstOrNull()?.let { build.set(it.path) }",
     functional_suite, "a second test task the image is not made from still isolates"),
    ("an image build whose test ids cannot be read counts as taking none", NATIVE_TEST_IDS,
     "        }.getOrElse { NativeTestImage(task.path, null) }",
     "        }.getOrNull()",
     functional_suite, "a budgeted recording isolates no class for an image build whose test ids cannot be read"),
    ("a test task is up to date for the image after a recording that left classes out", TEST_TASK_WIRING,
     "        test.outputs.upToDateWhen { !left.isFile }\n",
     "",
     functional_suite, "the image holds the classes a budgeted recording left to a task that never ran"),
    ("an application's image counts as taking test ids", NATIVE_TEST_IDS,
     "            (directory.orNull as FileSystemLocation?)?.let {",
     "            (directory.orNull as FileSystemLocation).let {",
     functional_suite, "an application image takes no test ids, so a budgeted recording isolates"),
    ("the image made from a test task's ids is not found", NATIVE_TEST_IDS,
     "        images.firstOrNull { written == null || it.ids == null || it.ids in written }?.let { build.set(it.path) }",
     "        images.firstOrNull { written == null || it.ids == null }?.let { build.set(it.path) }",
     functional_suite, "a budgeted recording that makes the image leaves no class to a later task"),
    ("a budgeted recording makes the image without the classes it isolates", TEST_TASK_WIRING,
     "            imageBuild.orNull?.let { image ->",
     "            imageBuild.orNull?.takeIf { it.isEmpty() }?.let { image ->",
     functional_suite, "a budgeted recording that makes the image leaves no class to a later task"),
    # The image comes from the ids a run left behind: the tests a narrowed run left out are listed beside
    # them, and only where GraalVM's plugin reads the list.
    ("the tests left out are not listed for the native test image", SELECTION_FILTER,
     "        if (nativeTestIds != null && selected.excluded()) {",
     "        if (nativeTestIds != null && selected.included()) {",
     agent_suite, "the selection filter lists what it leaves out and nothing it runs, observing or not"),
    ("a test the build's own filters leave out is listed for the native test image", AGENT_NATIVE_TEST_IDS,
     "        if (!test.isRoot() && !RequestFilters.exclude(test)) {",
     "        if (!test.isRoot()) {",
     agent_suite, "a test the build's own filter leaves out is not listed"),
    ("a list that cannot be written is not noted", DECISION_RECORD,
     "            noteFields(AgentContract.NATIVE_TEST_IDS_NOTE, ids.dir.getPath(), String.valueOf(failed));",
     "            // not said",
     agent_suite, "a list that cannot be written is noted with its directory"),
    ("the tests left out are listed for any build that uses JUnit's id listener", AGENT_NATIVE_TEST_IDS,
     "        if (!Boolean.parseBoolean(HostBuild.current().property(AgentContract.NATIVE_TEST_IDS_PROPERTY))\n                || ",
     "        if (",
     agent_suite, "nothing is listed when no image is made, the listener is off or it names no directory"),
    ("the test JVM is not told that GraalVM's plugin reads the ids", TEST_TASK_WIRING,
     "        if ((selecting || runPlan.complementing) && project.plugins.hasPlugin(GRAALVM_PLUGIN)) {",
     "        if (project.plugins.hasPlugin(GRAALVM_PLUGIN) && !selecting && !runPlan.complementing) {",
     functional_suite, "an image a later build makes without the tests holds those an earlier run left out"),
    ("a complement run's test JVM is not told that GraalVM's plugin reads the ids", TEST_TASK_WIRING,
     "        if ((selecting || runPlan.complementing) && project.plugins.hasPlugin(GRAALVM_PLUGIN)) {",
     "        if (selecting && project.plugins.hasPlugin(GRAALVM_PLUGIN)) {",
     functional_suite, "an image a later build makes holds the tests a complement run left out"),
    ("Surefire's test JVM is not told that GraalVM's plugin reads the ids", MAVEN_RECORDING,
     " && project.getPlugin(GRAALVM_PLUGIN) != null) {",
     " && project.getPlugin(GRAALVM_PLUGIN) == null) {",
     maven_suite, "the image's ids name every test class when a selecting run left them all out"),
    ("an engine that found no test is listed as a test left out", AGENT_NATIVE_TEST_IDS,
     "        if (!test.isRoot() && !RequestFilters.exclude(test)) {",
     "        if (!RequestFilters.exclude(test)) {",
     agent_suite, "an engine that found no test in this JVM is not listed"),
    ("a discovery an engine starts hides the build's filters from the rest of the outer one", REQUEST_FILTERS,
     "        RUNNING.get().poll();",
     "        RUNNING.get().clear();",
     agent_suite, "a test is listed when a filter of the build cannot judge it, or no discovery is known"),
    ("the list is lost when a test replaces the system properties", AGENT_NATIVE_TEST_IDS,
     "        if (ids.isEmpty()) {",
     "        if (ids.isEmpty() || System.getProperty(LISTENER_DIR) == null) {",
     agent_suite, "a test that replaces the system properties does not lose the list"),
    ("a Gradle build that lists its test ids for itself is told of GraalVM's plugin", TEST_TASK_WIRING,
     "        if ((selecting || runPlan.complementing) && project.plugins.hasPlugin(GRAALVM_PLUGIN)) {",
     "        if (selecting || runPlan.complementing) {",
     functional_suite, "a build that lists its test ids for itself gets only those that ran"),
    ("a Maven build that lists its test ids for itself is told of GraalVM's plugin", MAVEN_RECORDING,
     " && project.getPlugin(GRAALVM_PLUGIN) != null) {",
     ") {",
     maven_suite, "a build that lists its test ids for itself gets only those that ran"),
    ("the test JVM is not told that another project's image reads the ids", TEST_TASK_WIRING,
     "            test.doFirst(YORIWAKE_ACTION) { if (image.isPresent) test.systemProperty(NATIVE_TEST_IDS_PROPERTY, \"true\") }",
     "            // not told",
     functional_suite, "the tests left out are listed for an image made outside GraalVM's plugin"),
    ("a run that could not list the tests it left out is up to date", TEST_TASK_WIRING,
     "            test.outputs.upToDateWhen { !NativeImageIds.notListed(mapDir) }",
     "            // up to date",
     functional_suite, "a list of the tests left out that cannot be written is said"),
    ("the build does not say that a native test image would lack tests", DECODE_RUN,
     "        if (marker.isFile) runCatching { NativeImageIds.line(taskPath, mapDir)?.let(logger::warn) }",
     "        // not said",
     functional_suite, "a list of the tests left out that cannot be written is said"),
    ("a class of the Develocity jar is trusted under any name", TEST_TASK_WIRING,
     "    if (declared.name !in DEVELOCITY_ACTIONS) return false",
     "    if (declared.name.isEmpty()) return false",
     unit_suite, "a class under another name from the same jar is not trusted"),
    ("a retry action's name is trusted without its superclass", TEST_TASK_WIRING,
     '    if (declared.name.startsWith(DEVELOCITY_TEST + "f.") && declared.superclass?.name != DEVELOCITY_RETRY_ACTION) return false',
     '    if (declared.name.startsWith(DEVELOCITY_TEST + "f.") && declared.superclass == null) return false',
     unit_suite, "a retry action's name on a class not extending the pair's superclass is not trusted"),
    ("a Develocity action's name is trusted without the bundled executer", TEST_TASK_WIRING,
     "    val executer = runCatching { Class.forName(DEVELOCITY_RETRY_EXECUTER, false, type.classLoader) }.getOrNull() ?: return false",
     "    val executer = runCatching { Class.forName(DEVELOCITY_RETRY_EXECUTER, false, type.classLoader) }.getOrNull() ?: type",
     unit_suite, "a known name whose loader cannot load the bundled executer is not trusted"),
    ("a Develocity action's name is trusted from any jar", TEST_TASK_WIRING,
     "    return listOf(type, declared).all { jar == it.protectionDomain?.codeSource?.location }",
     "    return listOf(type, declared).all { jar.protocol.isNotEmpty() }",
     unit_suite, "a known name from another jar than the executer's is not trusted"),
    ("a generated subclass is trusted from any jar", TEST_TASK_WIRING,
     "    return listOf(type, declared).all { jar == it.protectionDomain?.codeSource?.location }",
     "    return listOf(declared).all { jar == it.protectionDomain?.codeSource?.location }",
     unit_suite, "a subclass named as Gradle's generated one but from another jar is not trusted"),
    ("a dependency task without outputs is trusted", TEST_TASK_WIRING,
     "    dependencyOutputs.firstOrNull { it.parent == NO_OUTPUTS }?.let { \"${it.name}, which declares no outputs\" }",
     "    null",
     functional_suite, "a sibling's task without outputs that the test task depends on runs every test when its script changes, and the test it breaks fails"),
    ("what a task the test task depends on writes is not compared", TEST_TASK_WIRING,
     "            .forEach { file -> components[TestInputs.DEPENDENCY_OUTPUT + file.relativeTo(root).invariantSeparatorsPath] = TestInputs.contentOf(file) }",
     "            .forEach { _ -> }",
     functional_suite, "a file a task the test task depends on writes, read by path, runs every test when the build changes it"),
    ("a dependency task's output is left out when the classpath cannot be listed yet", TEST_TASK_WIRING,
     "                    task in producers -> emptyList()",
     "                    owned == null -> emptyList()",
     functional_suite, "a file a task the test task depends on writes runs every test when the build changes it, a classpath entry written by a task"),
    ("a directory above a module that a test is handed reaches none", CLASSPATH_VIEW,
     "        if (path != root && path.startsWith(root)) held += below[path].orEmpty()\n",
     "",
     unit_suite, "a directory above a module hands over what is under it, the root and those above it nothing"),
    ("a file in a nested module is told of the inner one alone", CLASSPATH_VIEW,
     "        upwards(path).forEach { held += at[it].orEmpty() }\n",
     "        held += upwards(path).firstNotNullOfOrNull { at[it] }.orEmpty()\n",
     unit_suite, "a path in a module is in every module around it"),
    ("a dependency task's output is left out for a name that only starts like a classpath entry's", TEST_TASK_WIRING,
     "path in holding || upwards(path).any { it in entries }",
     "path in holding || entries.any { path.path.startsWith(it.path) }",
     unit_suite, "a sibling whose name only starts the same does not"),
    ("another project's task writing the classpath is trusted when the classpath cannot be listed yet", TEST_TASK_WIRING,
     "                    .filter { it.project == test.project }.toSet()",
     "                    .toSet()",
     functional_suite, "a sibling's jar a build edit changes runs every test, a classpath entry written by a task"),
    ("a file the build writes that a test read is not compared", DEPENDENCY_RULE,
     "        return recorded.filterValues { it }.keys.sorted()",
     "        return emptyList()",
     functional_suite, "a file the build writes while configuring, read by path, runs its reader when the build changes it"),
    ("the Surefire configuration is not compared", MAVEN_RECORDING,
     '            put("configuration", configuration)',
     '            put("configuration", NamedText(""))',
     maven_suite, "a POM edit to Surefire's configuration or a property it reads runs every test"),
    ("the executions run before the tests are not compared", MAVEN_RECORDING,
     '            earlier.forEach { (name, record) -> put(name, record ?: error("$name could not be read")) }',
     '            earlier.forEach { (name, record) -> if (false) put(name, record ?: error("$name could not be read")) }',
     maven_suite, "a POM edit to a plugin run before the tests or to Surefire's plugin dependencies runs every test"),
    ("Surefire's plugin dependencies are not compared", MAVEN_RECORDING,
     '            components["plugin-dependencies"] = execution.dependencies',
     '            components["plugin-dependencies"] = ""',
     maven_suite, "a POM edit to a plugin run before the tests or to Surefire's plugin dependencies runs every test"),
    ("the test task's own settings are not compared", TEST_TASK_WIRING,
     '    components["setting:workingDir"] = ',
     '    if (false) components["setting:workingDir"] = ',
     functional_suite, "a build edit to the test task's settings, environment or working directory runs every test"),
    ("the test task's environment is not compared", TEST_TASK_WIRING,
     '        if (daemon[name] != now) put("env:$name", NamedText.read(now))',
     '        if (false) put("env:$name", NamedText.read(now))',
     functional_suite, "a build edit to the test task's settings, environment or working directory runs every test"),
    # The JDK is compared by its files: by its path, the same one installed elsewhere ran every test;
    # by nothing, or by sizes, an edit that moves the tests to another JDK ran none of them.
    ("the JDK a build edit's tests run on is compared by its path", TEST_TASK_WIRING,
     "if (name == LAUNCHER_METADATA) byJdkFiles(test, shown, jdk) else shown",
     "shown",
     functional_suite, "a build edit runs nothing extra when the same JDK is installed under another path"),
    ("the JDK a build edit's tests run on is not compared", JDK_INSTALL,
     'return shown.replace(home.path, "<jdk ${jdk(home) ?: return shown}>")',
     'return shown.replace(home.path, "<jdk ${jdk(home)?.let { "" } ?: return shown}>")',
     functional_suite, "a build edit runs every test when the JDK at another path has another security configuration"),
    ("a JDK's files are compared by size", JDK_INSTALL,
     " ?: contentOf(file)}",
     " ?: attributes.size()}",
     unit_suite, "a JDK with one other file is recorded as another, at equal size too"),
    ("a JDK changed in place is not read again", JDK_INSTALL,
     "last?.takeIf { it.state == state }",
     "last",
     unit_suite, "a JDK changed in place is read again"),
    ("a JDK's files behind links are not compared", JDK_INSTALL,
     "EnumSet.of(FileVisitOption.FOLLOW_LINKS)",
     "EnumSet.noneOf(FileVisitOption::class.java)",
     unit_suite, "a JDK reached through links is recorded by the files they lead to"),
    ("a file a JDK's copy can no longer run is not compared", JDK_INSTALL,
     "val runs = Files.isExecutable(file)",
     "val runs = true",
     unit_suite, "a JDK whose copy lost a file's executable bit is recorded as another"),
    ("a JDK without its class-data archive counts as one with it", JDK_INSTALL,
     "if (emptyMarker(name, attributes)) return",
     "if (emptyMarker(name, attributes) || CLASS_DATA_ARCHIVE.matches(name)) return",
     unit_suite, "a JDK without its class-data archive is recorded as another"),
    ("any file named as a marker is left out of a JDK's files", JDK_INSTALL,
     "attributes.size() == 0L && name in MARKERS",
     "name in MARKERS",
     unit_suite, "what Gradle, Java's preferences and a class-data dump write into an installed JDK leaves it the same"),
    ("a trust store opened by another password is compared by its certificates", JDK_INSTALL,
     'load(bytes.inputStream(), "changeit".toCharArray())',
     "load(bytes.inputStream(), null)",
     unit_suite, "a trust store is recorded by its certificates, not by when they were imported"),
    ("a trust store's certificates are not compared", JDK_INSTALL,
     "        \"certificates \" + digest(certificates)\n",
     "        \"certificates \" + certificates.size\n",
     unit_suite, "a trust store is recorded by its certificates, not by when they were imported"),
    ("explain compares the JDK by its path", EXPLAIN_TASK,
     "project.providers.of(JdkInstallSource::class.java) { it.parameters.home.set(home.path) }.orNull",
     "project.provider { home.path }.orNull",
     functional_suite, "a build edit runs nothing extra when the same JDK is installed under another path"),
    ("a JDK whose files cannot be told counts as any other", JDK_INSTALL,
     '        if (!File(home, "release").isFile) return null\n',
     '        if (!File(home, "release").isFile) return ""\n',
     unit_suite, "a JDK whose files cannot be told is recorded by its path"),
    ("a map without the test-input record hands the edit on", DEPENDENCY_RULE,
     "            is Effect.Unrecorded -> return if (inputs.context.narrowDependencies) null else Verdict.Forced(",
     "            is Effect.Unrecorded -> return if (true) null else Verdict.Forced(",
     functional_suite, "a map recorded without the test task's inputs runs every test on a build edit, and the next capture records them"),
    ("a sibling's build script is not judged by its effect", SELECTION_WIRING,
     "            ownBuildFile = ownBuildFile(classpathFacts),",
     "            ownBuildFile = ownBuildFile(classpathFacts), effectBuildFiles = "
     "setOfNotNull(classpathFacts.buildFiles[classpathFacts.ownPath], classpathFacts.buildFiles[\":\"]),",
     functional_suite, "a sibling's script edit that leaves the test task as recorded runs nothing extra"),
    ("a jar renamed by its version pairs with one of several candidates", CLASSPATH_FILES,
     "            val then = pairs(now, gone).singleOrNull() ?: return@mapNotNull null",
     "            val then = pairs(now, gone).firstOrNull() ?: return@mapNotNull null",
     unit_suite, "a built jar renamed by its version pairs only one to one, in its own directory"),
    ("any two jars in one directory pair, whatever their names", CLASSPATH_FILES,
     "                renamedByVersion(path.substringAfterLast('/'), other.substringAfterLast('/'))",
     "                true",
     unit_suite, "a built jar renamed by its version pairs only one to one, in its own directory"),
    ("an entry new to a renamed jar is dropped", SELECTION,
     "            current to ClasspathFiles.compare(recorded - ClasspathFiles.BY_BYTES, current - ClasspathFiles.BY_BYTES)",
     "            current to ClasspathFiles.compare(recorded - ClasspathFiles.BY_BYTES, (current - ClasspathFiles.BY_BYTES).filterKeys { it in recorded || renamed.values.none { jar -> it.startsWith(\"$jar!/\") } })",
     unit_suite, "a renamed jar's entries are compared under its recorded name, and only what moved in it moves"),
    ("a renamed jar takes over rows its recorded name already has", CLASSPATH_FILES,
     "        val kept = renamed.filterValues { it !in clashing }",
     "        val kept = renamed",
     unit_suite, "a renamed jar keeps its own rows when its recorded name is walked too"),
    ("a renamed jar that moved in the classpath order is accepted", DEPENDENCY_RULE,
     "        val nowSequence = current.entries.map { if (it.kind == ClasspathRecord.PROJECT) renamed[it.identity] ?: it.identity else it.identity }",
     "        val nowSequence = current.entries.map { it.identity }",
     dependency_suite, "a sibling's jar a version bump renamed keeps its identity under an edit judged by effect, unless it moved in the order"),
    ("a refusal prints the value of the JVM argument that names a bumped jar", DEPENDENCY_RULE,
     "arguments (${optionOf(argument)}), so it acts",
     "arguments ($argument), so it acts",
     dependency_suite, "the refusal names the argument that holds a bumped jar and never its value"),
    ("any jar beneath the root pairs, not only a module's build output", DEPENDENCY_RULE,
     "        ).filterKeys { path -> current.entries.any { it.identity == path && built(it) } }",
     "        )",
     dependency_suite, "a jar renamed outside every module's build directory is not paired"),
    ("the jars a version bump renamed are not handed to the classpath comparison", SELECTING_STEP,
     "            renamed = bump?.renamed.orEmpty(),",
     "            renamed = emptyMap(),",
     functional_suite, "a version bump that renames a sibling's jar runs nothing extra"),
    ("a module's own gradle.properties is not judged by its effect", SELECTION_WIRING,
     "            moduleProperties = moduleProperties(classpathFacts.moduleDirs.keys),\n",
     "",
     functional_suite, "a sibling's own gradle properties edit that leaves the test task as recorded runs nothing extra"),
    ("a build file the effect rule does not judge never reaches the text rule", DEPENDENCY_RULE,
     "        if (buildFiles.isEmpty()) return null",
     "        if (buildFiles.isEmpty()) return Verdict.NotApplicable",
     dependency_suite, "on Maven a sibling's POM is not judged by effect, so only the flag judges it, by its text"),
    ("the text rule reads a build file the other rules drop", DEPENDENCY_RULE,
     "        val candidates = if (shaped.isEmpty()) shaped else inputs.unmappable?.let { kept -> shaped.filter(kept::contains) } ?: shaped",
     "        val candidates = shaped",
     dependency_suite, "a sibling's script the other rules drop is no change, flag or not, even when the map records no classpath"),
    ("a catalog version key a plugin shares is accepted", DEPENDENCY_RULE,
     "                if (pluginsUsing(text, key)) {",
     "                if (false) {",
     functional_suite, "a version key a plugin shares runs every test, naming the plugin"),
    ("a version a build script reads as a value is accepted", DEPENDENCY_RULE,
     '                if (Regex("""versions\\.$dotted(?![A-Za-z0-9_])""").containsMatchIn(text) ||',
     "                if (false &&",
     functional_suite, "a version a build script expands into a resource runs every test, naming the script"),
    ("a library new to the classpath is narrowed", DEPENDENCY_RULE,
     "        if (added.isNotEmpty()) {\n            return Verdict.Forced(\n                RefusalKind.DEPENDENCY_ADDED,",
     "        if (false) {\n            return Verdict.Forced(\n                RefusalKind.DEPENDENCY_ADDED,",
     functional_suite, "a bump that puts a new library on the classpath runs every test"),
    ("a bumped coordinate no classpath holds is narrowed", DEPENDENCY_RULE,
     "                if (coordinate !in onClasspath) {",
     "                if (false) {",
     functional_suite, "a bump of a library only an agent configuration holds runs every test"),
    ("a notation nested in any block but dependencies is accepted", COORDINATE_DIFF,
     "        if (blocks !in NOTATION_BLOCKS) return null",
     "        if (\"dependencies\" !in blocks.split('/')) return null",
     dependency_suite, "a notation nested for other projects, a source set or a plugin is refused"),
    ("a build file refused beside an accepted one leaves the change set accepted", DEPENDENCY_RULE,
     '                is CoordinateDiff.Verdict.Refused -> return Verdict.Unaccepted(path, "${verdict.why}: `${verdict.hunk.trim()}`")',
     "                is CoordinateDiff.Verdict.Refused -> continue",
     dependency_suite, "a bump beside another build file's change leaves the whole change set unaccepted"),
    ("a build script value read outside a notation is accepted", DEPENDENCY_RULE,
     '                    } ?: return unaccepted("$path names the value `$name` outside a dependency notation\'s version: `${lineAt(text, offset).trim()}`")',
     "                    } ?: continue",
     dependency_suite, "a value also read as a system property, a tool's version or a plugin's classpath stays unaccepted"),
    ("a build script value no script reads is accepted", DEPENDENCY_RULE,
     "            if (found.isEmpty()) return unaccepted(",
     "            if (false) return unaccepted(",
     dependency_suite, "a value no script reads stays unaccepted"),
    ("the build's properties read in bulk leave a value accepted", DEPENDENCY_RULE,
     "            BULK_READ.find(scan.masked)?.let {",
     '            BULK_READ.find("")?.let {',
     dependency_suite, "the build's properties read in bulk, or a property looked up by a computed name"),
    ("a property looked up by a computed name leaves a value accepted", DEPENDENCY_RULE,
     "            DYNAMIC_LOOKUPS.firstNotNullOfOrNull { it.find(scan.masked) }?.let {",
     '            DYNAMIC_LOOKUPS.firstNotNullOfOrNull { it.find("") }?.let {',
     dependency_suite, "the build's properties read in bulk, or a property looked up by a computed name"),
    ("a reader's block is read through braces inside strings", DEPENDENCY_RULE,
     "                val blocks by lazy { CoordinateDiff.blocks(scan.masked.lines()) }",
     "                val blocks by lazy { CoordinateDiff.blocks(text.lines()) }",
     dependency_suite, "braces inside a multi-line string do not hide the block a reader is in"),
    ("a build script value's notations are not located", DEPENDENCY_RULE,
     "                bump.valueName != null -> valueReaders[bump.valueName].orEmpty()",
     "                bump.valueName != null -> emptyList()",
     dependency_suite, "a value read by a notation in a configuration no classpath extends forces as unlocated"),
    ("a failed listing of the included builds reads as none", DEPENDENCY_RULE,
     "        if (listed == null) return Verdict.Unaccepted(candidates.first(), LS_FILES_FAILED)",
     "        if (false) return Verdict.Unaccepted(candidates.first(), LS_FILES_FAILED)",
     dependency_suite, "a git that cannot list the build's scripts leaves a bump unaccepted"),
    ("a failed listing of build logic reads as nothing reading the version", DEPENDENCY_RULE,
     "        )?.filter { path -> SOURCE_SUFFIXES.any(path::endsWith) }?.distinct() ?: return unaccepted(LS_FILES_FAILED)",
     "        )?.filter { path -> SOURCE_SUFFIXES.any(path::endsWith) }?.distinct() ?: emptyList()",
     dependency_suite, "a git that cannot list the build's scripts leaves a bump unaccepted"),
    ("a failed listing of a value's readers reads as no script reading it", DEPENDENCY_RULE,
     "            ?: return unaccepted(LS_FILES_FAILED)",
     "            ?: emptyList()",
     dependency_suite, "a git that cannot list the build's scripts leaves a bump unaccepted"),
    ("a test that reads an accepted build file is left out", SELECTING_STEP,
     "            .let { if (bump == null) it else it.withMovedFiles((it.movedFiles + bump.paths + bump.builtReads).distinct().sorted()) }",
     "            .let { it }",
     functional_suite, "a notation bump in a build script runs the tests that reached the moved jar or read the script"),
    ("a bump narrows without narrowDependencies", SELECTION_WIRING,
     "            narrowDependencies = narrowDependencies,\n            effect = {",
     "            narrowDependencies = true,\n            effect = {",
     functional_suite, "a catalog bump runs the tests that reached the moved jar, and only with the flag"),
    ("a library jar under the root is taken for build output", CLASSPATH_RECORD,
     "                identity != null -> Entry(MODULE,",
     "                identity != null && read != ClasspathFiles.Read.BUILT -> Entry(MODULE,",
     functional_suite, "a catalog bump runs the tests that reached the moved jar, and only with the flag"),
    ("a resource miss is dropped, as an answered class miss is", JAR_REACHES,
     '                if (name.endsWith(".class") && answered.contains(name)) {',
     '                if (!name.endsWith(".class") || answered.contains(name)) {',
     agent_suite, "a resource two of three jars lack stands as a miss though the third holds it"),
    ("a miss is deduplicated when it is looked up, not when it stands", JAR_REACHES,
     "            if (missedDirectories.contains(directory)) {",
     "            if (!missedDirectories.add(directory)) {",
     agent_suite, "a probe of an absent class after a class of its package loaded from a later jar still stands"),
    ("a JVM whose jar touches were not recorded opens no window", SELECTOR,
     "                if (touched == null || !touched.recorded(position.jvm())",
     "                if (touched == null",
     agent_suite, "a JVM whose touches were not recorded runs whole"),
    # What a JVM listed is recorded and read by nothing yet, so a listing missed now would skip a test
    # only once something narrows by it: each hook, and each case that must read as "anything".
    ('a directory listed through File is not seen', READ_HOOKS,
     '        {"java/io/File", "normalizedList", "()[Ljava/lang/String;", "0"},\n',
     '',
     agent_suite, 'each way of listing a directory or a jar, or asking for a class file, is recorded under its test'),
    ('a directory listed through Files is not seen', READ_HOOKS,
     '        into.add(new String[] {Type.getInternalName(declaring), LIST_PROVIDER[0], LIST_PROVIDER[1], LIST_PROVIDER[2], "LIST"});',
     '        into.add(new String[] {"java/util/zip/ZipFile", "size", "()I", "0", "LIST"});',
     agent_suite, 'each way of listing a directory or a jar, or asking for a class file, is recorded under its test'),
    ("a jar's entries counted are not seen", READ_HOOKS,
     '        {"java/util/zip/ZipFile", "size", "()I", "0"},\n',
     '',
     agent_suite, 'each way of listing a directory or a jar, or asking for a class file, is recorded under its test'),
    ("a loader's getResource is not seen", READ_HOOKS,
     '        {"java/lang/ClassLoader", "getResource", "(Ljava/lang/String;)Ljava/net/URL;", "1"},\n',
     '',
     agent_suite, 'each way of listing a directory or a jar, or asking for a class file, is recorded under its test'),
    ("a loader's getResources is not seen", READ_HOOKS,
     '        {"java/lang/ClassLoader", "getResources", "(Ljava/lang/String;)Ljava/util/Enumeration;", "1"},\n',
     '',
     agent_suite, 'each way of listing a directory or a jar, or asking for a class file, is recorded under its test'),
    ("a loader's lookup in a module is not seen", READ_HOOKS,
     '        {"java/lang/ClassLoader", "findResource", "(Ljava/lang/String;Ljava/lang/String;)Ljava/net/URL;", "2"},\n',
     '',
     agent_suite, 'each way of listing a directory or a jar, or asking for a class file, is recorded under its test'),
    ("a child-first loader's lookup is not seen", READ_HOOKS,
     '        {"java/net/URLClassLoader", "findResource", "(Ljava/lang/String;)Ljava/net/URL;", "1"},\n',
     '',
     agent_suite, 'each way of listing a directory or a jar, or asking for a class file, is recorded under its test'),
    ("a child-first loader's lookup of all is not seen", READ_HOOKS,
     '        {"java/net/URLClassLoader", "findResources", "(Ljava/lang/String;)Ljava/util/Enumeration;", "1"},\n',
     '',
     agent_suite, 'each way of listing a directory or a jar, or asking for a class file, is recorded under its test'),
    ("a named module's getResource is not seen", READ_HOOKS,
     '        {"jdk/internal/loader/BuiltinClassLoader", "findResource",\n            "(Ljava/lang/String;Ljava/lang/String;)Ljava/net/URL;", "2"},\n',
     '',
     agent_suite, 'each way of listing a directory or a jar, or asking for a class file, is recorded under its test'),
    ("a named module's getResourceAsStream is not seen", READ_HOOKS,
     '        {"jdk/internal/loader/BuiltinClassLoader", "findResourceAsStream",\n            "(Ljava/lang/String;Ljava/lang/String;)Ljava/io/InputStream;", "2"},\n',
     '',
     agent_suite, 'each way of listing a directory or a jar, or asking for a class file, is recorded under its test'),
    ("a module directory's find is not seen", READ_HOOKS,
     '        {"jdk/internal/module/ModuleReferences$ExplodedModuleReader", "find", "(Ljava/lang/String;)Ljava/util/Optional;", "1"},\n',
     '',
     agent_suite, 'each way of listing a directory or a jar, or asking for a class file, is recorded under its test'),
    ("a module directory's open is not seen", READ_HOOKS,
     '        {"jdk/internal/module/ModuleReferences$ExplodedModuleReader", "open", "(Ljava/lang/String;)Ljava/util/Optional;", "1"},\n',
     '',
     agent_suite, 'each way of listing a directory or a jar, or asking for a class file, is recorded under its test'),
    ("a module directory's read is not seen", READ_HOOKS,
     '        {"jdk/internal/module/ModuleReferences$ExplodedModuleReader", "read", "(Ljava/lang/String;)Ljava/util/Optional;", "1"},\n',
     '',
     agent_suite, 'each way of listing a directory or a jar, or asking for a class file, is recorded under its test'),
    ('a missing directory is not kept as listed', RESOURCE_READS,
     '                existing = existing.getParent();',
     '                return java.util.Collections.emptyList();',
     agent_suite, 'a directory that does not exist is kept by where it would be, never as every directory'),
    ('a directory listed while missing is answered once', RESOURCE_READS,
     'byPlace.equals(byName) && real == located)',
     'byPlace.equals(byName))',
     agent_suite, 'a directory answered once as missing, or as a link out of the root, is asked about again'),
    ('a directory listed again keeps its first place after a copied link', READ_HOOKS,
     '        {"copy", "(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)V", "-3"},\n',
     '',
     agent_suite, 'a directory listed again once a link into the root has its name is recorded, however the link got there'),
    ('a directory listed again keeps its first place after a moved link', READ_HOOKS,
     '        {"move", "(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)V", "-3"},\n',
     '',
     agent_suite, 'a directory listed again once a link into the root has its name is recorded, however the link got there'),
    ('a directory listed again keeps its first place after a link made', READ_HOOKS,
     '        {"createSymbolicLink",\n            "(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/attribute/FileAttribute;)V", "-3"},\n',
     '',
     agent_suite, 'a directory listed again once a link into the root has its name is recorded, however the link got there'),
    ('a directory listed again keeps its first place after a renamed link', READ_HOOKS,
     '        {"java/io/File", "renameTo", "(Ljava/io/File;)Z", "-1"},\n',
     '',
     agent_suite, 'a directory listed again once a link into the root has its name is recorded, however the link got there'),
    ('a link that leads nowhere yet is not followed', RESOURCE_READS,
     '        Path followed = throughDanglingLinks(given);',
     '        Path followed = given;',
     agent_suite, 'a directory behind a link that leads nowhere yet is kept by where the link leads'),
    ('an entry asked for by itself is taken for a class path search', LISTINGS,
     '        return name.endsWith(".class") && lookedUp.contains(',
     '        return name.endsWith(".class") || lookedUp.contains(',
     agent_suite, 'an entry a class path search asks for is not kept beside the lookup, and one asked for by itself is'),
    ('a directory that cannot be placed is no directory', RESOURCE_READS,
     '                forms.add(AgentContract.FIRST_TOUCH_ANY);',
     '                forms.isEmpty();',
     agent_suite, 'a directory of the root under another name is kept beneath the root, and one that cannot be told is every directory'),
    ('the root under another name is not the root', RESOURCE_READS,
     '                    same = sameFile.test(dir, root);',
     '                    same = sameFile.test(dir, root) && false;',
     agent_suite, 'a directory of the root under another name is kept beneath the root, and one that cannot be told is every directory'),
    ('listings are vouched for with a listing hook missing', TOUCH_RECORDER,
     '        if (hooks.listings == null && hooks.entries == null &&',
     '        if (hooks.entries == null &&',
     agent_suite, 'listings are recorded only with every hook that feeds them, and a root'),
    ('listings are vouched for with an entry hook missing', TOUCH_RECORDER,
     '        if (hooks.listings == null && hooks.entries == null &&',
     '        if (hooks.listings == null &&',
     agent_suite, 'listings are recorded only with every hook that feeds them, and a root'),
    ('listings are vouched for without a root', TOUCH_RECORDER,
     'hooks.entries == null && !reads.roots.isEmpty()) {',
     'hooks.entries == null) {',
     agent_suite, 'listings are recorded only with every hook that feeds them, and a root'),
    ('the per-JDK scan passes a listing that no hook sees', READ_HOOKS,
     '        {"java/io/File", "normalizedList", "()[Ljava/lang/String;", "0"},\n',
     '',
     jdk_identity_suite, "every caller of the JDK's native directory reads is hooked or known to list nothing"),
    ('a directory listed through a handle is no directory', LISTINGS,
     '                    recorder.touch(AgentContract.TOUCH_LISTED, AgentContract.FIRST_TOUCH_ANY);',
     '                    directory(path.toString());',
     agent_suite, 'a directory listed through a handle is every directory, unless its path is absolute'),
    ('a jar of the build named among the libraries is no listing', LISTINGS,
     '            known = jars.modulePath(path) == null || !reads.recordedAs(new File(path).getAbsolutePath()).isEmpty();',
     '            known = jars.modulePath(path) == null;',
     agent_suite, 'an archive listed or counted is kept unless it is a library jar from outside the root'),
    ('a listing that failed to record is forgotten', TOUCH_RECORDER,
     '            if (listings.lost()) {',
     '            if (false) {',
     agent_suite, 'a listing that cannot be recorded says so at every later drain, and leaves the reads as they were'),
    ('a lost listing reads as none', COVERAGE_DECODER,
     '                TOUCH_LISTINGS_LOST -> listings.all(sequence)',
     '                TOUCH_LISTINGS_LOST -> Unit',
     decoder_suite, 'an unplaced directory is every directory, and what went unobserved is every listing'),
    ('a listing touches every class, as a kind the decode does not know', COVERAGE_DECODER,
     '                TOUCH_LISTED -> listings.directory(parts[2], sequence)\n',
     '',
     decoder_suite, 'no listing touches a class or a file, so selection reads the map as before'),
    ('a JVM that lists unobserved is not told from one that lists nothing', COVERAGE_DECODER,
     '                listings.all(sequence)\n                debug(FIRST',
     '                debug(FIRST',
     decoder_suite, 'whatever touches every class lists everything from there'),
    ("a retained JVM's listings are dropped", COVERAGE_DECODER,
     '            (retained(LISTING_TOUCH_FILE) + decoded',
     '            (emptyList<String>() + decoded',
     decoder_suite, "a retained JVM's listings survive a capture that does not date the map, and one that does drops them"),
    # -- optimistic mode ---------------------------------------------------------------------------
    #
    # A mode that runs fewer tests than the safe rule must stay inert unless asked for, drop nothing
    # but its two windows, and never write the map.
    ("optimistic mode applies whatever the run asked for", FILTER_RULE,
     "        Strictness strictness = Strictness.of(property.apply(AgentContract.MODE_PROPERTY));",
     "        Strictness strictness = Strictness.OPTIMISTIC;",
     agent_suite, "on any map and change, the optimistic selection is the tests a kept rule runs"),
    ("optimistic mode leaves out a test the map has never seen", SELECTOR,
     "            if (!knownToMapAtClassGranularity(testId)) {",
     "            if (!knownToMapAtClassGranularity(testId) && safe == null) {",
     agent_suite, "each window the change opens is left out, and every other rule still runs its test"),
    ("an optimistic run that runs everything captures", SELECTING_STEP,
     "            host.optimistic -> CaptureDecision(",
     "            false -> CaptureDecision(",
     functional_suite, "a map of unknown age runs every test in optimistic mode and captures nothing"),
    ("the Gradle run stops reading optimistic mode where it decides capture", SELECTION_WIRING,
     "        get() = test.systemProperties[AgentContract.MODE_PROPERTY]?.toString() == Strictness.OPTIMISTIC.token()",
     "        get() = false",
     functional_suite, "a base git cannot diff against runs every test in optimistic mode and captures nothing"),
    ("the Maven execution stops reading optimistic mode where it decides capture", MAVEN_SELECTION,
     "            get() = properties.getProperty(AgentContract.MODE_PROPERTY) == Strictness.OPTIMISTIC.token()",
     "            get() = false",
     maven_suite, "a map of unknown age runs every test in optimistic mode and captures nothing"),
    # A changed path leaves the change set as line-only only when everything it rests on holds, and
    # then runs every test that could have seen a line number or read the file.
    ("a line-only class is judged without its line digest", LINE_ONLY,
     "            if (now == null || recorded[name] != now) return Kept(LineOnlyKept.CLASS_UNMATCHED, name)",
     "            if (now == null) return Kept(LineOnlyKept.CLASS_UNMATCHED, name)",
     line_only_suite, "a changed operator stays changed"),
    ("a line-only path no longer needs the whole-output walk", LINE_ONLY,
     "    if (digest == null || digest.silence != null) return keepAll(LineOnlyKept.WALK_INCOMPLETE, digest?.silence)",
     "    if (digest == null) return keepAll(LineOnlyKept.WALK_INCOMPLETE, null)",
     line_only_suite, "a walk that did not finish keeps every path"),
    ("a task running code in unobserved JVMs can be line-only", LINE_ONLY,
     "    if (runCatching { artifacts.runsCodeInUnobservedJvms() }.getOrDefault(true)) return keepAll(LineOnlyKept.UNOBSERVED_JVMS)\n",
     "",
     line_only_suite, "a task that runs code in JVMs the agent cannot see keeps every path"),
    ("a deleted source can be line-only", LINE_ONLY,
     "        if (!File(rule.rootDir, path).isFile) {",
     "        if (false) {",
     line_only_suite, "a deleted file stays changed though its class lingers"),
    ("a moved build output file no longer keeps paths changed", LINE_ONLY,
     "    rule.movedOutput?.let { return keepAll(LineOnlyKept.OUTPUT_FILE_CHANGED, it) }\n",
     "",
     line_only_suite, "a build output file that moved keeps every path"),
    ("line digests another capture stamped are believed", COVERAGE_DECODER,
     "        if (table[DEBUG_TOUCH_STAMP] != commit) return null\n",
     "",
     line_only_suite, "line digests are read back only under the map's capture commit"),
    ("constant fields another capture stamped are believed", COVERAGE_DECODER,
     "        if (fields[DEBUG_TOUCH_STAMP] != commit) return null\n",
     "",
     line_only_suite, "constant fields and masked digests are read back only under the map's capture commit"),
    ("masked digests another capture stamped are believed", COVERAGE_DECODER,
     "        if (masked[DEBUG_TOUCH_STAMP] != commit) return null\n",
     "",
     line_only_suite, "constant fields and masked digests are read back only under the map's capture commit"),
    ("unordered digests another capture stamped are believed", COVERAGE_DECODER,
     "        if (unordered[DEBUG_TOUCH_STAMP] != commit) return null\n",
     "",
     line_only_suite, "unordered digests are read back only under the map's capture commit"),
    ("a jacoco-version another capture stamped is believed", COVERAGE_DECODER,
     "        if (recorded.getOrNull(1) != debugStamp(commit, positions)) return null\n",
     "",
     unit_suite, "a JaCoCo another capture stamped is not believed"),
    ("stack touches stop reaching the debug touches", COVERAGE_DECODER,
     "                TOUCH_STACK -> if (inScope(parts[2])) debugged(parts[2], sequence)",
     "                TOUCH_STACK -> Unit",
     line_only_suite, "a stack touch becomes a debug touch"),
    ("class and source reads stop reaching the debug touches", COVERAGE_DECODER,
     "                    named(name)\n                    if (inScope(name)) debugged(name, sequence)\n"
     "                }\n                TOUCH_STACKS_RECORDED",
     "                    named(name)\n                }\n                TOUCH_STACKS_RECORDED",
     line_only_suite, "a read of a class or source file becomes a debug touch"),
    ("a JVM whose stack traces were not recorded is windowed as if they were", SELECTOR,
     "                if (!recorded || first != null && position.sequence() >= first) {",
     "                if (first != null && position.sequence() >= first) {",
     agent_suite, "a JVM whose stack traces were not recorded runs what a changed class would"),
    ("a line window opens before the class arrived", SELECTOR,
     "                if (opens == null || position.sequence() < opens) {",
     "                if (false) {",
     agent_suite, "a debug touch opens no window before the class arrived in that JVM"),
    ("a change set the line-only rule emptied is not accounted for", SELECTING_STEP,
     "            accountedFor(paths, scoped, lines?.prefixes.orEmpty()).toString(),",
     "            accountedFor(paths, scoped).toString(),",
     functional_suite, "with the flag, a comment above a Java method runs no test that only covers its class"),
    ("the line digest believes an attribute it cannot read", DIGEST_VISITOR,
     "        if (lines) throw UnknownAttribute(attribute?.type)",
     "        if (false) throw UnknownAttribute(attribute?.type)",
     line_only_suite, "a class carrying an attribute ASM does not know is refused"),
    ("line-only narrowing runs without the flag", SELECTING_STEP,
     "            lineOnly = if (!inputs.narrowLineOnlyChanges) null else LineOnlyRule.of(mapDir, rootDir, scoped.change, classpathFiles, inputs.asked),",
     "            lineOnly = LineOnlyRule.of(mapDir, rootDir, scoped.change, classpathFiles, inputs.asked),",
     functional_suite, "a comment above a Java method selects the tests that cover its class"),
    ("a Maven execution stops reading narrowLineOnlyChanges", MAVEN_RECORDING,
     "            narrowLineOnlyChanges = settingsOf(project)[SettingsCatalog.narrowLineOnlyChanges],",
     "            narrowLineOnlyChanges = false,",
     maven_suite, "with the flag, a comment edit runs no test that only covers the class"),
    ("a class outside the map's scope can be line-only", LINE_ONLY,
     "            if (!inScope(name)) return Kept(LineOnlyKept.OUT_OF_SCOPE, name)",
     "            if (false) return Kept(LineOnlyKept.OUT_OF_SCOPE, name)",
     line_only_suite, "a class outside the scope the map was captured under keeps its file changed"),
    # Not a safety guard: the guard that the feature exists at all.
    ("the line digest feeds line numbers", DIGEST_VISITOR,
     "        override fun visitLineNumber(line: Int, start: Label?) = Unit",
     "        override fun visitLineNumber(line: Int, start: Label?) = feed(\"line\", line)",
     line_only_suite, "a line number alone does not"),
    ("a licence plugin that lists the state directory is not named", MAVEN_LICENCE_WALK,
     "    if (excludesState(set.excludes)) return false",
     "    if (true) return false",
     maven_suite, "a licence plugin without the exclude is named with the exclude to add"),
    ("a differing system property's reason names no remedy", ENVIRONMENT_FINGERPRINT,
     '            " ($also$REMEDY)"',
     '            ""',
     maven_suite, "another value of a user property runs every test"),
    # A decision that failed, retried for each test, read a map too large for the heap once per
    # test: every test of the JVM ran out of memory with it.
    ("a failed decision is attempted again for every test", SELECTION_RUN,
     "                decisionFailure = failure;\n", "",
     agent_suite, "a failed decision is not attempted again for the next test"),
    # A row per class per JVM is millions of rows in a map captured one class per JVM; held as
    # strings of their own they do not fit a test JVM's heap.
    ("touch rows stop sharing their names", MAP_READER,
     "                indexes.put(name, index);\n", "",
     agent_suite, "a map with a row per class per JVM reads every touch, in order, sharing repeated names"),
    # A JUnit 4 class's teardown runs in the window before the next class: filed under that class
    # alone, nothing selects the class whose teardown it was.
    ("a window after a test whose id names no class is filed under the next class", CAPTURE_SESSION,
     "        if ((endingClass == null && startingClass == null) || nextScopeUnknown || endingScopeUnknown) {",
     "        if ((endingClass == null && startingClass == null) || nextScopeUnknown) {",
     agent_suite, "a window after a vintage test and before a Jupiter class belongs to no test"),
    # A build may keep a jar of its own named like the plugin's agent under the root's `.gradle`:
    # told by name, it would be named only, and its replacement left the complement's record equal.
    ("the complement's stamp tells the plugin's agent jar by its path", SELECTION_RECORD,
     '                if (it.startsWith(".gradle/") && !it.endsWith("/${AgentJar.DIRECTORY}/${AgentJar.RESOURCE}")) when {\n',
     '                if (it.startsWith(".gradle/") && file.name != AgentJar.RESOURCE) when {\n',
     unit_suite, "the classpath digest follows the content of a build's jar under the root's gradle directory named like the plugin's agent"),
    # A build task may write the list of files its tests read in UTF-16, where a sibling's path has
    # no ASCII form: searched as ASCII alone, the sibling's file left the change set.
    ("this build's own resources are searched for a path as ASCII alone", TASK_ARTIFACTS,
     "        val OWN_RESOURCE_CHARSETS = listOf(Charsets.ISO_8859_1, Charsets.UTF_16LE, Charsets.UTF_16BE)",
     "        val OWN_RESOURCE_CHARSETS = listOf(Charsets.ISO_8859_1)",
     unit_suite, "a path one of this build's own resources lists in UTF-16 is found, in either byte order"),
    # A build may put a jar of its own named like the plugin's agent on the test classpath: told by
    # name, it got no row in the classpath-files table, and its replacement ran no test.
    ("the classpath-files table tells the plugin's agent jar by its path", CLASSPATH_FILES,
     "    private fun isPluginAgent(entry: File) = entry.name == AgentJar.RESOURCE && entry.parentFile?.name == AgentJar.DIRECTORY\n",
     "    private fun isPluginAgent(entry: File) = entry.name == AgentJar.RESOURCE\n",
     unit_suite, "a build's own jar named like the plugin's agent is a dependency, its change seen"),
    # A build's own jar outside the root, or its own -javaagent, may be named like the plugin's
    # agent: told by name, it was left out of the test-settings record, and its change unseen.
    ("the test-settings record tells the plugin's agent jar by its path", JAVA_AGENTS,
     "    fun yoriwake(jar: File): Boolean = jar.name == AgentJar.RESOURCE && jar.parentFile?.name == AgentJar.DIRECTORY\n",
     "    fun yoriwake(jar: File): Boolean = jar.name == AgentJar.RESOURCE\n",
     unit_suite, "a build's own -javaagent named like the plugin's agent is a recorded argument"),
    # ------------------------------------------------ the query and its MCP server
    #
    # Each makes an answer narrower than the selecting run, which an agent acting on it cannot see.
    ("the query names no test class the map has never seen", QUERY_REPORT,
     "                notInMapClasses = io.github.zeuspizza.yoriwake.gradle.bytecode.QueryScan.testClasses(testOutputs) - answer.knownClasses,\n",
     "                notInMapClasses = emptyList(),\n",
     functional_suite, "a new test class and a changed known one are named"),
    ("the query names no changed test class the map knows", QUERY_REPORT,
     "                changedTestClasses = answer.knownClasses.filter { known -> changed.any { known == it || known.startsWith(\"$it$\") } },\n",
     "                changedTestClasses = emptyList(),\n",
     functional_suite, "a new test class and a changed known one are named"),
    ("the query reads the test classpath as configured, not as the run reads it", CLASSPATH_FACTS,
     "    classpath = project.files(java.util.concurrent.Callable { test.classpath }),\n",
     "    classpath = test.classpath,\n",
     functional_suite, "a test task without the agent answers that every test runs"),
    ("the Maven query leaves the run's declines out", MAVEN_EXPLAIN,
     "        runDeclines.decline(project, facts, module[SettingsCatalog.recordSequentially])?.let { (token, sentence) ->\n",
     "        runDeclines.decline(project, facts, module[SettingsCatalog.recordSequentially])?.takeIf { false }?.let { (token, sentence) ->\n",
     maven_suite, "query declines where the run declines in-JVM parallelism"),
    ("the query leaves in-JVM parallelism out", EXPLAIN_TASK,
     "        )?.takeUnless { keepsParallelism.getOrElse(false) }?.let { source ->\n",
     "        )?.takeIf { false }?.let { source ->\n",
     functional_suite, "in-JVM parallelism refuses as the run refuses"),
    ("the query's paths replace the pending change", EXPLAIN_TASK,
     "        val paths = asked?.let { (gitPaths + it.paths).distinct() } ?: gitPaths\n",
     "        val paths = asked?.let { it.paths.ifEmpty { gitPaths } } ?: gitPaths\n",
     functional_suite, "asking about one file keeps every pending change"),
    ("the query drops a class it cannot resolve", QUERY_INPUTS,
     "            sourcesOf(rootDir, sourceDirs, name).ifEmpty { unresolved += name; emptyList() }\n",
     "            sourcesOf(rootDir, sourceDirs, name)\n",
     unit_suite, "classes resolve to their sources in any project, and an unknown one is named"),
    ("the query does not say that TestNG dependencies run too", QUERY_REPORT,
     "            .takeIf { platform && tests.any {",
     "            .takeIf { false && tests.any {",
     unit_suite, "an answer that lists a TestNG test on the Platform says the tests it depends on run too"),
    ("a full-run answer carries an empty list", QUERY_REPORT,
     "            if (!everything) {\n",
     "            if (true) {\n",
     unit_suite, "a full run carries no list at all"),
    ("the tag scan skips jars", QUERY_SCAN,
     "                } else if (entry.name.endsWith(\".jar\") || entry.name.endsWith(\".zip\")) {\n",
     "                } else if (false) {\n",
     unit_suite, "the tag scan finds a tag in a jar"),
    ("the query ignores always-run patterns", QUERY_ANSWER,
     "            Verdict verdict = pinned(alwaysRun, id) ? Verdict.ALWAYS_RUN\n",
     "            Verdict verdict = false ? Verdict.ALWAYS_RUN\n",
     agent_suite, "a pattern pin keeps a test nothing else selects"),
    ("the query lists invocations the run never decides", QUERY_ANSWER,
     "            String lifted = discoveryLevel(id);\n",
     "            String lifted = id;\n",
     agent_suite, "recorded invocations are listed once"),
    ("the server reads a failed build as an answer", MCP_BUILD_QUERY,
     "            if (exit != 0) {\n",
     "            if (false) {\n",
     mcp_unit_suite, "aFailedBuildIsAToolErrorWithItsLastLines"),
    ("the server's Maven query runs before the modules' jars exist", MCP_BUILD_QUERY,
     '            command.add("package");\n',
     '            command.add("test-compile");\n',
     mcp_unit_suite, "aMavenBuildGetsItsValuesThroughTheRequestFile"),
    ("the server forgets projects that wrote no answer", MCP_BUILD_QUERY,
     "        projects.removeAll(answered);\n",
     "        projects.clear();\n",
     mcp_unit_suite, "aProjectWithoutAnAnswerIsNamedAndLeavesTheAnswerOpen"),
    ("the server passes a value that starts with a dash", MCP_SELECT_TESTS,
     "        if (value.isEmpty() || value.startsWith(\"-\") || value.indexOf('\\n') >= 0",
     "        if (value.isEmpty() || value.indexOf('\\n') >= 0",
     mcp_unit_suite, "aValueThatCouldBeASwitchNeverStartsTheBuild"),
    # The replay: a failure is a miss only when the commit caused it, nothing it cannot settle reads
    # as caught, no task a guest's own selection shapes is judged, and no stale map judges a commit.
    ("the replay judges a task the plugin declined", REPLAY_STEP,
     "        if (\"declined\".equals(trialTask.get(\"state\"))) {\n",
     "        if (false) {\n",
     mcp_unit_suite, "aTaskThePluginDeclinedIsNeverJudgedEvenWithAPrediction"),
    ("the replay ignores the re-runs before the commit", REPLAY_CLASSIFY,
     "        long failedBefore = atBase.stream().filter(o -> o == Outcome.FAILED).count();\n",
     "        long failedBefore = 0;\n",
     mcp_unit_suite, "failingTwiceOfThreeBeforeTheCommitIsPreExisting"),
    ("the replay reads an identity-hash failure as settled", REPLAY_CLASSIFY,
     "        if (IDENTITY_HASH.matcher(id).find()) {\n",
     "        if (false) {\n",
     mcp_unit_suite, "anIdWithAnIdentityHashIsUndeterminedWhateverTheReRunsSay"),
    ("the replay judges from a map an earlier step should have dated", REPLAY_STEP,
     "            if (!leftMapCurrent.test(step)) {\n",
     "            if (false) {\n",
     mcp_unit_suite, "aMapOlderThanAStepThatShouldHaveDatedItIsNotDated"),
    # `git submodule update --init` in the worktree writes the keys to the config the user's checkout
    # shares: left there, a submodule the user never initialised counts as active in it.
    ("a replay that ends leaves its submodule keys in the user's config", REPLAY_RUNNER,
     "                boolean settled = submodules.restore(out, \"replay\");\n",
     "                boolean settled = true;\n",
     mcp_unit_suite, "aReplayThatEndsTakesItsSubmoduleKeysOutOfTheConfigAndLeavesTheUsersOwn"),
    ("a stopped trial leaves its submodule keys in the user's config", REPLAY_RUNNER,
     "                submodules.restore(out, \"trial\");\n            }\n        }, \"yoriwake-trial-stop\");\n",
     "            }\n        }, \"yoriwake-trial-stop\");\n",
     mcp_unit_suite, "aStoppedTrialTakesItsSubmoduleKeysOutOfTheConfigAndLeavesTheUsersOwn"),
    ("a replay takes back a submodule key the user set since", REPLAY_SUBMODULE_KEYS,
     "                if (state.getProperty(note).equals(config.get(key)) && (",
     "                if ((",
     mcp_unit_suite, "aSubmoduleTheUserSwitchedOffIsOffAgainAndAValueTheUserSetSinceStays"),
    ("the trial names no licence check as its build's failure", REPLAY_MAVEN_BUILD,
     "                if (check.getKey().matcher(line).find()) {\n",
     "                if (false) {\n",
     mcp_unit_suite, "aFailedLicenceCheckIsNamedAsTheCauseWithTheSwitchThatSkipsIt"),
    ("a licence check that failed after another goal is named as the cause", REPLAY_MAVEN_BUILD,
     "                }\n            }\n            break;\n",
     "                }\n            }\n",
     mcp_unit_suite, "anotherFailureNamesTheFilesGitIgnoresAsTheLikelyCause"),
    ("the replay's report drops what a share is not", REPLAY_REPORT,
     '        md.append("\\n").append(ONE_REPOSITORY).append("\\n\\n").append(NOT_A_SPEED).append("\\n");\n',
     '        md.append("\\n");\n',
     mcp_unit_suite, "noPercentOutsideTheShareTableAndTheConditionsSayWhatAShareIsNot"),
    ("the replay files an order-dependent failure as already broken", REPLAY_CLASSIFY,
     "        return atCommit.contains(Outcome.FAILED) ? Kind.INDUCED : Kind.ORDER_DEPENDENT;\n",
     "        return atCommit.contains(Outcome.FAILED) ? Kind.INDUCED : Kind.PRE_EXISTING;\n",
     mcp_unit_suite, "passingAloneOnBothSidesIsOrderDependentNotClean"),
    # A setting's row in the replay's table is its query variant: a variant decided without its own
    # flag would print the default's selection under the setting's name, and no miss.
    ("a query's optimistic variant is decided without optimistic mode", EXPLAIN_TASK,
     "                        if (variant.optimistic) Strictness.OPTIMISTIC else strictness,\n",
     "                        strictness,\n",
     functional_suite, "a query's optimistic variant decides what an optimistic query and run decide"),
    ("a query's narrowDependencies variant is decided without the flag", EXPLAIN_TASK,
     "                        variant.narrowDependencies || dependencies?.narrowDependencies == true,\n",
     "                        dependencies?.narrowDependencies == true,\n",
     functional_suite, "a query's narrowDependencies variant decides what the flag decides"),
    ("a query's narrowLineOnlyChanges variant is decided without the flag", EXPLAIN_TASK,
     "                        variant.narrowLineOnlyChanges || values[SettingsCatalog.narrowLineOnlyChanges],\n",
     "                        values[SettingsCatalog.narrowLineOnlyChanges],\n",
     functional_suite, "a query's narrowLineOnlyChanges variant decides what the flag decides"),
    # The doctor: it reads the build before any test runs, never touches the map, and offers a
    # setting that runs fewer tests only among the opt-ins, with what it can skip.
    ("the doctor stops reading in-JVM parallelism", DOCTOR_TASK,
     "        val parallelism = if (declined) null else ParallelismDetector.detect(",
     "        val parallelism = if (true) null else ParallelismDetector.detect(",
     functional_suite, "a parallel suite is named before any test runs"),
    ("the doctor leaves a file in the map", DOCTOR_RENDER,
     "    writeAtomically(File(mapDir, Doctor.DOCTOR_FILE), text)",
     "    writeAtomically(File(mapDir, Doctor.DOCTOR_FILE), text); File(mapDir, \"map-stamp\").writeText(\"\")",
     functional_suite, "the doctor adds the map's findings and leaves the map as it was"),
    # The trial: a build where nothing recorded, or where the run changed the user's tree, never
    # reads as a pass, and a task Develocity shapes is named as declined, not as a quiet empty map.
    ("the trial passes a task that recorded no coverage", TRIAL_REPORT,
     "            e.coverageRecords == 0 -> Reason.NO_COVERAGE",
     "            false -> Reason.NO_COVERAGE",
     unit_suite, "the first missing piece of evidence names why a task is not recorded"),
    ("the trial stops naming a Develocity decline", TRIAL_REPORT,
     "        e.develocity?.let { return Row(e, State.DECLINED, it) }",
     "",
     unit_suite, "a decline is read before the missing task facts a decline at configuration leaves"),
    ("the trial passes a run that changed the working tree", TRIAL_REPORT,
     "            changedPaths.isNotEmpty() -> ",
     "            false -> ",
     unit_suite, "the trial fails unless a task recorded and none failed to"),
    ("the trial passes when no task recorded", TRIAL_REPORT,
     '            count(State.RECORDED) == 0 -> "no task recorded"',
     '            false -> "no task recorded"',
     unit_suite, "the trial fails unless a task recorded and none failed to"),
    # Maven's trial: a decline its build reported, a changed checkout, a Maven that would wire
    # nothing, and test results its reports directory holds are never read as a recording.
    ("the Maven trial reads a decline its build reported as recorded", TRIAL_REPORT,
     "        e.declined?.let { return Row(e, State.DECLINED, it) }",
     "",
     unit_suite, "on Maven, a decline the build reported is declined, and a changed checkout is worded as one"),
    ("the Maven trial passes a run that changed the checkout",
     "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/TrialMojo.kt",
     "        val changed = (after?.let { TrialReport.changedPaths(before, it) }",
     "        val changed = (after?.let { emptyList<String>() }",
     maven_suite, "a test writing into the checkout by absolute path fails the trial naming the file"),
    ("the Maven trial runs on a Maven below the floor",
     "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/TrialChecks.kt",
     "            if (a != b) return a < b",
     "            if (a != b) return false",
     maven_unit_suite, "a Maven below the floor, or a pre-release not allowed, is refused in the lifecycle's words"),
    ("a replayed execution's reports directory loses its build directory",
     "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/ReplayWiring.kt",
     '                    "project.build.directory" -> buildDirectory.path',
     '                    "project.build.directory" -> null',
     maven_unit_suite, "a reports directory given by the project's own expressions is read there, another expression from the default"),
    ("Kotlin's daemon session file fails the trial again", TRIAL_REPORT,
     """        return lines.filterNot { it.startsWith("?? ") && NotRead.isKotlinState(it.drop(3).trim('"')) }.associate { line ->""",
     "        return lines.associate { line ->",
     functional_suite, "a Kotlin build whose gitignore leaves out the compiler's session directory passes the trial"),
    ("the trial no longer checks buildSrc's own directories", TRIAL_WIRING,
     "                val answer = nested.get()",
     "                if (root.rootDir.name == \"buildSrc\") return@projectsEvaluated\n                val answer = nested.get()",
     functional_suite, "a trial refuses when buildSrc would leave files git sees, naming them"),
    ("an included build outside any git work tree refuses the trial", TRIAL_PRECONDITIONS,
     "            ?: return if (nested) checked(started, root) else",
     "            ?: return if (false) checked(started, root) else",
     functional_suite, "a trial of a build whose included build lies outside any git work tree passes"),
    ("an included build's test tasks are wired for the trial", TEST_TASK_WIRING,
     "if (settings.trial && project.gradle.parent == null) TrialWiring.wire(",
     "if (settings.trial) TrialWiring.wire(",
     functional_suite, "an included build's own test task is neither wired for the trial nor judged in its verdict"),
    ("a blocker's remedy names a setting that runs fewer tests", DOCTOR,
     "        val safe = parts.filterNot(::narrows)",
     "        val safe = parts",
     unit_suite, "in-JVM parallelism is a blocker whose narrowing remedy appears only among the opt-ins"),
    ("the Maven doctor stops reading in-JVM parallelism", MAVEN_DOCTOR,
     "                    parallelism = facts?.parallelism,",
     "                    parallelism = null,",
     maven_suite, "a parallel suite is named before any test runs, its opt-in only among the opt-ins"),
    # A replay where no commit broke a test is no evidence: "0 missed" over nothing at risk.
    ("the doctor recommends from a table with no failure at risk", DOCTOR_REPLAY,
     "        if (m == 0L || (a != null && a.absent == null && a.atRisk == 0L)) {\n",
     "        if (false) {\n",
     unit_suite, "a table whose failures at risk are 0 recommends nothing, even with a row A"),
    ("the doctor recommends a combined row that missed a failure", DOCTOR_REPLAY,
     "        if (a == null || a.absent != null || a.missed > 0) {\n",
     "        if (a == null || a.absent != null) {\n",
     unit_suite, "a row A that missed a failure recommends nothing"),
    # The wizard adds no rule of its own: each answer's lines are the doctor's, as printed.
    ("the wizard gives its own lines for an answer", DOCTOR_WIZARD,
     '            configuration.addAll(strings(question.get(yes ? "yes" : "no")));\n',
     '            configuration.addAll(strings(question.get("yes")));\n',
     mcp_unit_suite, "everyCombinationOfAnswersGivesTheRecommendedLinesAndEachAnswersOwnLines"),
    ("the doctor's widest classes come from the narrow end", DOCTOR,
     "        details = d.hubs.take(3).map {",
     "        details = d.hubs.takeLast(3).map {",
     unit_suite, "the one-class width is the audit's distribution, with its three widest classes"),
    # A replayed commit from before the POM declared JaCoCo records only through the agent the replay adds.
    ("a replayed commit without JaCoCo of its own gets no agent",
     "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/YoriwakeLifecycle.kt",
     "            session.projects.filter { TestExecutions.of(session, listOf(it)).isNotEmpty() }.forEach(ReplayWiring::addJacoco)",
     "            session.projects.filter { false }.forEach(ReplayWiring::addJacoco)",
     maven_suite, "the doctor replays the history, judging the commits before adoption, and recommends in Maven's form"),
    # A test deleted at a commit leaves its old report behind: counting it judges a test that no longer exists.
    ("a replayed execution's results count a report from an earlier build",
     "maven/src/main/kotlin/io/github/zeuspizza/yoriwake/maven/ReplayWiring.kt",
     '            val files = reports.listFiles { f -> f.name.startsWith("TEST-") && f.name.endsWith(".xml") && f.lastModified() >= from }',
     '            val files = reports.listFiles { f -> f.name.startsWith("TEST-") && f.name.endsWith(".xml") }',
     maven_unit_suite, "each test case of a report written since the execution started is one line, an older report none"),
    # The map claims the whole scope JaCoCo had, so a class it dropped the reads of left out the tests that read it.
    ("Gradle keeps no record of a class only an include with an inner wildcard matches", DECODE_RUN,
     "                patterns.takeIf { effectiveScope?.let(EffectiveScope::parse)?.keptBy(patterns) != false }.orEmpty(),\n",
     "                patterns,\n",
     functional_suite, "a class only an include with an inner wildcard matches selects the tests that read it"),
    ("Maven keeps no record of a class only an include with an inner wildcard matches", DECODE_RUN,
     "                patterns.takeIf { effectiveScope?.let(EffectiveScope::parse)?.keptBy(patterns) != false }.orEmpty(),\n",
     "                patterns,\n",
     maven_suite, "a class only a Maven include with an inner wildcard matches selects the tests that read it"),
    ("an include with an inner wildcard counts as a package prefix", EFFECTIVE_SCOPE,
     "        name.none { it in \"*?:\" } && prefixes.any(name::startsWith)\n",
     "        prefixes.any(name::startsWith)\n",
     unit_suite, "prefixes keep a scope only when every include is one of them"),
    # JaCoCo's agent reads a slash in a pattern as a dot, so such an include or exclude counts as the other form does.
    ("a JaCoCo pattern with slashes matches no class", EFFECTIVE_SCOPE,
     "        fun dotted(pattern: String): String = pattern.replace('/', '.')\n",
     "        fun dotted(pattern: String): String = pattern\n",
     unit_suite, "a pattern with slashes is the same prefix as one with dots"),
    ("an include that ends in two wildcards counts as no package prefix", EFFECTIVE_SCOPE,
     "        val name = dotted(include).trimEnd('*')\n",
     '        val name = dotted(include).removeSuffix("*")\n',
     unit_suite, "a pattern with slashes is the same prefix as one with dots"),
    ("a class a JaCoCo exclude with slashes names counts as watched", ABSENCE_EVIDENCE,
     'patterns.joinToString(":", transform = EffectiveScope::dotted)',
     'patterns.joinToString(":")',
     unit_suite, "patterns with slashes match the classes JaCoCo's agent matches"),
    ("an include with slashes a build's own action sets adds no prefix", START_SCOPE,
     "effective.includes.map(EffectiveScope::prefixOf)",
     'effective.includes.map { it.removeSuffix("*").removeSuffix("?").removeSuffix(".") }',
     unit_suite, "an include with slashes adds the prefix the one with dots adds"),
    ("Gradle keeps records by the text of an include with slashes, which no class begins with", DECODE_TASK,
     "}.map(EffectiveScope::prefixOf).filter(String::isNotEmpty)",
     '}.map { it.removeSuffix("*").removeSuffix(".") }.filter(String::isNotEmpty)',
     functional_suite, "a test is left out under includes written with slashes"),
    ("Maven records every test as unknown under includes with slashes", MAVEN_RECORDING,
     "run.patterns.map(EffectiveScope::prefixOf)",
     'run.patterns.map { it.removeSuffix("*").removeSuffix("?").removeSuffix(".") }',
     maven_suite, "a test is left out under Maven includes written with slashes"),
    ("a map that dropped the records of an include is trusted", MAP_AGE,
     "    if (mapPresent && dropped != null) {\n",
     "    if (false) {\n",
     unit_suite, "a map that dropped the records of an include refuses, and one that kept them all does not"),
    ("Gradle does not ask whether an earlier release's map dropped records", SELECTION_WIRING,
     "    return widenToMapAge(base, stamp, mapPresent, dropped) { a, b ->",
     "    return widenToMapAge(base, stamp, mapPresent, null) { a, b ->",
     functional_suite, "a map an earlier release recorded under an inner wildcard runs everything once and is recorded again"),
    ("a test that covered only a library's class is left out as known", DECODE_RUN,
     "                ownPackages = patterns,\n",
     "",
     functional_suite, "a test that covers no class under a prefix still runs on every change"),
    ("yoriwakeExplain trusts an earlier release's map that dropped records", EXPLAIN_TASK,
     "            droppedInclude(mapDir),\n",
     "            null,\n",
     functional_suite, "a map an earlier release recorded under an inner wildcard runs everything once and is recorded again"),
    ("Maven does not ask whether an earlier release's map dropped records", MAVEN_SELECTION,
     "            droppedInclude(mapDir),\n        ) { a, b ->",
     "            null,\n        ) { a, b ->",
     maven_suite, "a Maven map an earlier release recorded under an inner wildcard runs everything once and is recorded again"),
    # Listed before the build made them, a sibling's jar was the one an earlier build left, and the tests ran on it, green.
    ("the test classpath is listed as Gradle lists it before the build made it", EARLY_FILES,
     "            VisitType.NoContents\n        }\n        // Files named",
     "            VisitType.Visit\n        }\n        // Files named",
     functional_suite, "tests run on the jar this build makes, not on the one an earlier build left"),
    ("a collection of an unknown kind is listed as Gradle lists it", EARLY_FILES,
     "visitStructure(it) }.found() }.getOrNull()",
     "visitStructure(it) }.found() }.getOrElse { EarlyFiles(collection.files, emptySet()) }",
     unit_suite, "a collection that is not Gradle's own as this release knows it is unknown, and never listed"),
    ("a copy task's input lists its jars before they are made", EARLY_FILES,
     "        is FileCollectionBackedFileTree -> goesOnWithout(fileCollection.collection)\n",
     "",
     functional_suite, "nothing asks for a module's jar before the build made it, whatever the run"),
    ("a provider of a configuration's jars is asked for them before they are made", EARLY_FILES,
     "        is ProviderBackedFileCollection -> !transforms(fileCollection.provider)\n",
     "",
     functional_suite, "nothing asks for a module's jar before the build made it, whatever the run"),
    ("a module behind a transform is not told as reached", EARLY_FILES,
     "            source.targetVariant.let { projects += TransformedProject(it.componentId as ProjectComponentIdentifier, it) }\n",
     "",
     functional_suite, "a module whose jar only a dependency of the test task transforms still counts as reached"),
    ("a file opened by its name in a directory held open leaves no record", RESOURCE_READS,
     '                    recorder.touch(AgentContract.TOUCH_ALL, "a file was opened by its name in a directory held open");\n',
     "",
     agent_suite, "a file opened by its name in a directory held open may be any, one opened by its whole path is that one"),
    # A file system that ignores letter case finds the file a test asked for in vain once it is added in
    # another one: every comparison of a recorded name with a changed one asks how that system tells names apart.
    ("a directory whose names tell nothing of letter case ignores it", LETTER_CASE,
     "            if (known == null) {\n                return TOLD_APART;",
     "            if (known == null) {\n                return IGNORED;",
     agent_suite, "a directory is asked by a name it holds, and tells nothing without one"),
    ("a Kotlin file with a dotted name asked for in another letter case opens no window", LETTER_CASE,
     "                dotted.put(folded(name).replace('.', '_'), name);",
     "",
     agent_suite, "a class asked for takes the changed one's spelling, its nested classes too, and an exact name stays"),
    ("a file without a dot in its name is named by any word that holds it", TASK_ARTIFACTS,
     "val bare = '.' !in path.substringAfterLast('/')",
     "val bare = false",
     unit_suite, "a file without a dot in its name is named by a whole constant or the end of a path, not by a name that holds it"),
    ("a class file read in another letter case leaves no debug touch", COVERAGE_DECODER,
     "                if (planStarted) touchNamed(name, sequence)\n                debugged(name, sequence)\n",
     "                if (planStarted) touchNamed(name, sequence)\n",
     line_only_suite, "a read of a class file by its package's name in another letter case becomes a debug touch too"),
    ("the letter case of an archive's entry is ignored", LETTER_CASE,
     '        int bang = path.indexOf("!/");',
     "        int bang = -1;",
     agent_suite, "names are one by Unicode's case, whatever the machine's language, and an archive's entry keeps its own"),
    ("a read of an ignored path in another letter case is not a read of it", SELECTOR,
     "readsIgnored(path, paths)",
     "readsIgnored(read.className(), ignored)",
     agent_suite, "a file asked for in vain and added in another letter case runs the tests from there on, where the file system ignores case"),
    ("a read of a moved file in another letter case is not a read of it", SELECTOR,
     "readsMoved(folded == null ? read.className() : folded.get(next++), moved)",
     "readsMoved(read.className(), movedFiles)",
     agent_suite, "a file asked for in vain and added in another letter case runs the tests from there on, where the file system ignores case"),
    ("a listing of a changed directory in another letter case is not one of it", SELECTOR,
     'moved.contains(letterCase.fold(listing.className()) + "/")',
     'movedFiles.contains(listing.className() + "/")',
     agent_suite, "a file asked for in vain and added in another letter case runs the tests from there on, where the file system ignores case"),
    ("a name asked for as a resource is compared by letter case alone where the file system ignores more", SELECTOR,
     'moved.contains(letterCase.fold("/" + name))',
     "false",
     agent_suite, "a file asked for in vain and added in another letter case runs the tests from there on, where the file system ignores case"),
    ("a class asked for in vain in another letter case opens no window", MAP_READER,
     "            copy.firstTouches = renamed(firstTouches, spelled);",
     "            copy.firstTouches = firstTouches;",
     agent_suite, "a file asked for in vain and added in another letter case runs the tests from there on, where the file system ignores case"),
    ("a touch in another letter case dates a class the map never saw", SELECTOR,
     "datesByTouch && datedByTouch(exact, tests,",
     "datesByTouch && datedByTouch(map, tests,",
     agent_suite, "a class asked for under another letter case is not proven untested, nor dated by that touch"),
    ("the selector is not told that the file system ignores case", FILTER_RULE,
     "                    AgentContract.IGNORES_CASE_PROPERTY,\n                    AgentContract.IGNORED_PATHS_PROPERTY,",
     "                    AgentContract.IGNORED_PATHS_PROPERTY,",
     agent_suite, "the change set file says that the file system ignores case"),
    ("a location read in another letter case counts as unread", PATH_IGNORE,
     "        if (letterCase.ignored()) {\n            val read = readLocations",
     "        if (false) {\n            val read = readLocations",
     unit_suite, "a location counts as read under another letter case, a directory's or an archive's too, where case is ignored"),
    ("a missing build file asked for in another letter case leaves no row", READ_BY_PATH,
     "File(letterCase.fold(file.normalize().path))",
     "file.normalize()",
     unit_suite, "a file asked for in vain under a build directory spelled otherwise is kept as a read there"),
    ("a file a class names in another letter case is left out", SELECTION,
     "if (letterCase.ignored()) candidates.intersect(changed.toSet()) else emptySet()",
     "emptySet<String>()",
     unit_suite, "a changed file a test class names in another letter case stays, where case is ignored"),
    ("the change does not say that the file system ignores case", SELECTION,
     "        letterCase = letterCase,\n    )\n}",
     "    )\n}",
     unit_suite, "the change says which file system it was judged on"),
    ("a new class a test looked for in another letter case is let through", UNFOUND_CLASSES,
     "MapReader.read(mapDir, unionFilter).comparedIn(letterCase, names)",
     "MapReader.read(mapDir, unionFilter)",
     decoder_suite, "where the file system ignores case, a lookup or a read of its name in another letter case could have found it"),
    ("a new class a read file is named after in another letter case is let through", UNFOUND_CLASSES,
     "val paths = read + read.map(letterCase::fold)",
     "val paths = read",
     decoder_suite, "where the file system ignores case, a lookup or a read of its name in another letter case could have found it"),
    ("names are compared by the machine's own language", LETTER_CASE,
     ".toLowerCase(Locale.ROOT).toUpperCase(Locale.ROOT)",
     ".toLowerCase().toUpperCase()",
     agent_suite, "names are one by Unicode's case, whatever the machine's language, and an archive's entry keeps its own"),
    ("a Kotlin file's class asked for in another letter case keeps that name", LETTER_CASE,
     '            spelled.putIfAbsent(folded(name + "Kt"), name + "Kt");\n',
     "",
     agent_suite, "a class asked for takes the changed one's spelling, its nested classes too, and an exact name stays"),
    ("a touch in another letter case dates startup coverage", SELECTOR,
     "String undated = undatedStartup(exact, global,",
     "String undated = undatedStartup(map, global,",
     agent_suite, "startup coverage no touch names exactly forces, under another letter case too"),
    ("a class changed in its lines alone is not looked for in another letter case", SELECTOR,
     "        changed.addAll(change.linesOnly());\n",
     "",
     agent_suite, "a class changed in its lines alone and asked for in another letter case runs the tests from there on"),
    ("a recorded decision does not say that the file system ignores case", FILTER_RULE,
     "            AgentContract.IGNORED_PATHS_PROPERTY,\n            AgentContract.IGNORES_CASE_PROPERTY,\n",
     "            AgentContract.IGNORED_PATHS_PROPERTY,\n",
     agent_suite, "the change set file says that the file system ignores case"),
    ("an inline function's class asked for in another letter case left no trace", SELECTION,
     "MapReader.read(mapDir, unionFilter).comparedIn(letterCase, change.classPrefixes)",
     "MapReader.read(mapDir, unionFilter)",
     unit_suite, "a file of inline functions whose class a test asked for in another letter case left a trace"),
    ("an untracked file read in another letter case is left out", UNTRACKED_UNREAD,
     "letterCase.fold(it).let { path -> path in above",
     "it.let { path -> path in above",
     unit_suite, "where the file system ignores case, a file read under another letter case stays"),
    ("a file outside src read in another letter case drops", LOOSE_FILES,
     "recordedReads()?.map(letterCase::fold)",
     "recordedReads()",
     unit_suite, "where the file system ignores case, a file read under another letter case stays"),
    ("an absent module's file a class names in another letter case drops", TASK_ARTIFACTS,
     "        if (inAnyCase.isEmpty()) return\n",
     "        if (true) return\n",
     unit_suite, "an absent module's file a class names in another letter case stays, where case is ignored"),
    ("a class source of an absent module a class names in another letter case drops", SELECTION,
     "TaskArtifacts.Naming.CLASS_SOURCE, ignoringCase = letterCase.ignored()) + opened(candidates)",
     "TaskArtifacts.Naming.CLASS_SOURCE) + opened(candidates)",
     unit_suite, "an absent module's file a class names in another letter case stays, where case is ignored"),
    ("a resource of an absent module a class names in another letter case drops", SELECTION,
     "TaskArtifacts.Naming.FILE_NAME, ignoringCase = letterCase.ignored())",
     "TaskArtifacts.Naming.FILE_NAME)",
     unit_suite, "an absent module's file a class names in another letter case stays, where case is ignored"),
    ("a file asked for in its package's directory in another letter case is no touch", COVERAGE_DECODER,
     "filter { !inScope(it) && fileInScope(it) }",
     "filter { false }",
     decoder_suite, "a file asked for by its package's name in another letter case is kept, a class of another package is not"),
    # Loaded from the configuration cache's entry, the provider no longer names its project: read then, it reaches nothing.
    ("a transformed jar the test task takes by its elements reaches no module once the configuration is reused", CLASSPATH_FACTS,
     "            val transformed = transformedInputs(test).toMutableSet()\n",
     "            val transformed = mutableSetOf<TransformedProject>()\n",
     functional_suite, "a module whose transformed jar the test task takes by its elements counts as reached, from a reused configuration too"),
    ("a module whose classes a transformed jar holds, but no resolution names, is not reached", CLASSPATH_FACTS,
     "                    if (task == test) behind else emptySet()\n",
     "                    emptySet()\n",
     functional_suite, "a module whose transformed jar the test task takes by its elements counts as reached, from a reused configuration too"),
    ("a provider among the test task's inputs is asked for the machine's value while the build is configured", EARLY_FILES,
     "        if (found.projects.isEmpty()) return !asks\n",
     "        if (found.projects.isEmpty()) return false\n",
     unit_suite, "which projects a transform rewrites is told without asking a provider for the machine's value"),
    ("every suite's classpath is resolved as one starts", MODULE_IDENTITIES,
     "                    view.componentFilter { it is ModuleComponentIdentifier }\n",
     "",
     functional_suite, "a later suite's classpath is not resolved as an earlier one starts"),
    # The build's own coverage check read a file the agent had emptied, and failed a build that passes without the plugin.
    ("a Maven recording run leaves the build's JaCoCo file without its tests", MAVEN_RECORDING,
     "        run.hostCoverage.restore(nameOf(event.project, execution), run.mapDir, log::info, log::warn)\n",
     "",
     maven_suite, "a recording build meets its coverage check, and every report is the one without the plugin"),
    # Surefire's own placeholder: Maven knows no such name, and an unknown one names no file.
    ("a JaCoCo file per fork is not recognised", MAVEN_HOST_COVERAGE,
     "if (name in FORK_NUMBER_NAMES) FORK_NUMBER else lookup(name) ?: UNKNOWN",
     "lookup(name) ?: UNKNOWN",
     maven_suite, "a file per fork, and a JVM per test class, lose nothing"),
    ("a narrowed Maven run says nothing of its partial coverage", MAVEN_HOST_COVERAGE,
     "        if (read && runCatching",
     "        if (false && runCatching",
     maven_suite, "a narrowed run's file holds only what ran, and says so"),
    ("a selecting run that ran every test calls its coverage partial", MAVEN_HOST_COVERAGE,
     'Tsv.split(it).getOrNull(1) == "excluded"',
     'Tsv.split(it).getOrNull(1) != null',
     maven_unit_suite, "only an excluded test counts as left out"),
    # Raw records would grow a file no clean removes by tests times classes on every build.
    ("each test's record is a session of its own in the build's JaCoCo file", MAVEN_HOST_COVERAGE,
     "        ByteArrayOutputStream().also { out ->\n",
     "        ByteArrayOutputStream().also { out ->\n            records.forEach { out.write(it.readBytes()) }\n",
     maven_unit_suite, "the records join what the file holds, as one session"),
    ("a JaCoCo agent that writes no file is given one", MAVEN_HOST_COVERAGE,
     '|| options["dumponexit"] == "false") return null',
     ") return null",
     maven_unit_suite, "an agent that writes no file at exit gets none"),
    ("modules built side by side write one JaCoCo file at once", MAVEN_HOST_COVERAGE,
     "    synchronized(APPENDING) {\n",
     "    synchronized(Any()) {\n",
     maven_unit_suite, "modules built side by side add to one file whole"),
    ("a comma in a JaCoCo option's value ends it", "core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/bytecode/EffectiveScope.kt",
     "options.split(OPTION_SEPARATOR)",
     "options.split(',')",
     maven_unit_suite, "a comma in the agent's path is part of it"),
    ("half a write is left in the build's JaCoCo file", MAVEN_HOST_COVERAGE,
     "                    runCatching { out.channel.truncate(end) }.onFailure(failure::addSuppressed)\n",
     "",
     maven_unit_suite, "a write that fails half way leaves the file as JaCoCo wrote it"),
    # Under `append=false` no test JVM would ever replace it, and a later build's check would read it.
    ("a run's coverage goes into the first fork's file whatever fork ran", MAVEN_HOST_COVERAGE,
     ".maxByOrNull(File::lastModified) ?: numbered(1)",
     ".minByOrNull(File::lastModified) ?: numbered(1)",
     maven_unit_suite, "a file per fork is the one a test JVM of this run wrote"),
    ("an expression nobody can resolve is dropped from the JaCoCo file's path", MAVEN_HOST_COVERAGE,
     "FORK_NUMBER else lookup(name) ?: UNKNOWN",
     "FORK_NUMBER else lookup(name)",
     maven_unit_suite, "an expression in the agent's path is kept apart until it is known"),
    ("records an earlier run left behind count as this run's coverage", MAVEN_HOST_COVERAGE,
     ".filter { it.parentFile.name !in stale }",
     "",
     maven_unit_suite, "a run's records are added, and an earlier run's that could not be cleared are not"),
    # The scope is derived before the build generates a source, so a build that meets its coverage check failed it.
    ("Maven's JaCoCo agent leaves out the packages only generated sources declare", MAVEN_COMPILED_SCOPE,
     "        rewritten.forEach { (name, value) -> project.properties.setProperty(name, value) }\n",
     "",
     maven_suite, "a package only generated sources declare counts as it does without the plugin"),
    ("a declined Maven execution keeps the scope the sources alone gave", MAVEN_RECORDING,
     "val patterns = compiledScope.of(project, outcome, listOf(host, toolOptionsOf(configuration), launcherOptionsOf(configuration)), log::warn)",
     "val patterns by lazy { compiledScope.of(project, outcome, listOf(host, toolOptionsOf(configuration), launcherOptionsOf(configuration)), log::warn) }",
     maven_suite, "an execution declined as it starts reports a generated package too"),
    ("packages compiled in another module of the reactor are left out of Maven's scope", MAVEN_COMPILED_SCOPE,
     ' || "${it.groupId}:${it.artifactId}:${it.version}" in used }',
     " || used.isEmpty() }",
     maven_suite, "a package only generated sources declare counts as it does without the plugin"),
    ("compiled packages are added past what a command line holds", MAVEN_COMPILED_SCOPE,
     "<= MAX_INCLUDES",
     "<= Int.MAX_VALUE",
     maven_suite, "more packages than a command line may hold leave the scope as the sources declare it, with a warning"),
    ("a map names no scope once a package only generated sources declare is watched", MAVEN_RECORDING,
     "        val patterns = run.patterns.map",
     "        val patterns = (wired[key] as? ScopeOutcome.Applied)?.patterns.orEmpty().map",
     maven_suite, "a change behind a generated class runs the tests that ran it, integration tests on the same agent too"),
    ("a second execution on one agent records under the scope before it was widened", MAVEN_COMPILED_SCOPE,
     "setOfNotNull(derived, given[project.id], wider)",
     "setOfNotNull(derived, wider.takeIf { given[project.id] == null })",
     maven_suite, "a change behind a generated class runs the tests that ran it, integration tests on the same agent too"),
    ("includes the build set itself are widened when they equal the derived ones", MAVEN_COMPILED_SCOPE,
     "        is ScopeOutcome.AdoptedFromHost -> outcome.patterns\n",
     "        is ScopeOutcome.AdoptedFromHost -> widen(project, outcome.patterns, options, warn)\n",
     maven_suite, "includes the build sets are not widened, though they are the packages its sources declare"),
    ("an agent's own includes are taken for the ones yoriwake gave it", MAVEN_COMPILED_SCOPE,
     """(?=[,"'\\s]|$)""",
     "",
     maven_unit_suite, "other includes, the excludes and an agent without any are left alone"),
    # `report` and `check` read it as file patterns that match no class: an empty report, and a rule that passes unseen.
    ("the scope of JaCoCo's agent reaches the goals that share its execution", MAVEN_AGENT_SCOPE,
     " || execution.goal !in AGENT_GOALS) return",
     ") return",
     maven_suite, "report and check in one execution with prepare-agent read what they read without the plugin"),
    ("an agent the lifecycle did not scope is scoped as it starts", MAVEN_AGENT_SCOPE,
     "scopes[keyOf(event.project, execution.executionId)] ?: return",
     "scopes[keyOf(event.project, execution.executionId)] ?: scopes.values.first()",
     maven_unit_suite, "an agent of an execution not to be scoped is left as configured"),
    ("the includes a POM names on prepare-agent are replaced", MAVEN_JACOCO_ADOPTION,
     "if (derived == null || ownIncludes(declared) != null) return",
     "if (derived == null) return",
     maven_unit_suite, "the includes and excluded loaders an execution names itself are kept"),
    ("the loaders JaCoCo's agent excludes are read from the goal, an expression when nobody set them", MAVEN_JACOCO_ADOPTION,
     'declared?.getChild("exclClassLoaders")',
     'goal.getChild("exclClassLoaders")',
     maven_unit_suite, "only the agent's goal of a shared execution is scoped"),
    ("the integration agent of an execution that holds both is left unscoped", MAVEN_AGENT_SCOPE,
     "setOf(JacocoAdoption.PREPARE_AGENT, JacocoAdoption.PREPARE_AGENT_INTEGRATION)",
     "setOf(JacocoAdoption.PREPARE_AGENT)",
     maven_unit_suite, "both agents of one execution are scoped, since either may reach the tests"),
    ("the scope is widened by a directory that holds no class", SCOPE,
     '.filter { it.extension == "class" && it.name !in DECLARES_NO_CLASS && it.isFile }',
     ".filter { it.name !in DECLARES_NO_CLASS && it.isFile }",
     unit_suite, "classes the declared packages cover leave the scope as it was"),
    ("a compiled package that only starts like a declared one counts as covered", SCOPE,
     'else if (roots.none { name == it || name.startsWith("$it.") }) packages += name',
     "else if (roots.none { name.startsWith(it) }) packages += name",
     unit_suite, "a compiled package above a declared one stands for both, and one that only starts alike does not"),
    ("a class compiled for a newer Java lies in no package", SCOPE,
     "if (versioned) path.drop(3) else path",
     "path",
     unit_suite, "class files that lie in no package are resources, and a versioned one has its own package"),
    # `*` would instrument every library class on the classpath for one generated class.
    ("a class compiled into the default package widens the scope to everything", SCOPE,
     "            if (name.isEmpty()) classes += simpleNames.map { it.substringBefore('$') }.filter(::namesPackage)\n",
     "            if (name.isEmpty()) packages += DEFAULT_PACKAGE\n",
     unit_suite, "a compiled class in the default package joins by its own name, its nested ones with it"),
    ("a selecting run's configuration cache entry holds the environment", SELECTION_WIRING,
     "classpathFacts(project, test, paths, storesHanded = false)",
     "classpathFacts(project, test, paths)",
     functional_suite, "a selecting run stores no value of the environment in its entry, and reuses it when one changes"),
    ("a selecting run reads no path its test task hands over", CLASSPATH_FACTS,
     "        val paths by lazy { runCatching { handedPaths(test, rootDir, moduleDirs, buildPath) }.getOrNull() }",
     "        val paths by lazy { emptySet<File>() }",
     functional_suite, "a sibling's resource a test walks to from the directory its environment hands it forces the run"),
    ("the query leaves out the pins of the command line", EXPLAIN_TASK,
     "                    alwaysRun = ProjectSettings.alwaysRun(values, settings),",
     "                    alwaysRun = values[SettingsCatalog.alwaysRun],",
     functional_suite, "a test -Pyoriwake alwaysRun pins is in the answer and in every variant's, beside the build's own pins"),
    ("Maven's query leaves out every pin", MAVEN_EXPLAIN,
     "                alwaysRun = module[SettingsCatalog.alwaysRun],\n",
     "",
     maven_suite, "query lists a test alwaysRun names, though the change cannot reach it"),
    ("a moved file a teardown reads first leaves its class out", SELECTOR,
     "movedFileWindows(map, tests, change.movedFiles(), opening);\n            Set<String> owners = teardownOwners(map, tests, opening);",
     "movedFileWindows(map, tests, change.movedFiles(), opening);\n            Set<String> owners = new HashSet<>();",
     agent_suite, "what is first met between two classes runs the class before it"),
    ("a changed jar a teardown uses first leaves its class out", SELECTOR,
     "change.missDirectories(), opening);\n            Set<String> owners = teardownOwners(map, tests, opening);",
     "change.missDirectories(), opening);\n            Set<String> owners = new HashSet<>();",
     agent_suite, "what is first met between two classes runs the class before it"),
    ("an ignored path a teardown reads first leaves its class out", SELECTOR,
     "ignoredPathWindows(map, change.ignoredPaths(), opening);\n            Set<String> owners = teardownOwners(map, tests, opening);",
     "ignoredPathWindows(map, change.ignoredPaths(), opening);\n            Set<String> owners = new HashSet<>();",
     agent_suite, "what is first met between two classes runs the class before it"),
    ("a line only a teardown could see leaves its class out", SELECTOR,
     "        Set<String> selected = teardownOwners(map, tests, opening);",
     "        Set<String> selected = new HashSet<>();",
     agent_suite, "what is first met between two classes runs the class before it"),
    ("a touch after the JVM's last test is no teardown's", SELECTOR,
     "        if (inJvm == null || inJvm.containsKey(touch.sequence())) {",
     "        if (inJvm == null || inJvm.containsKey(touch.sequence()) || inJvm.higherKey(touch.sequence()) == null) {",
     agent_suite, "what is first met after the JVM's last test runs the last class"),
    ("a vintage class has no teardown", SELECTOR,
     "            scope = TestClassIds.runnerScopeOf(testId);",
     "            scope = null;",
     agent_suite, "a vintage class is found by its runner, inside a suite too"),
    ("a teardown of a test naming no class runs that test alone", SELECTOR,
     "            if (scope.equals(before.testId())) {",
     "            if (false) {",
     agent_suite, "a test naming no class and no runner runs with every test of its JVM before the read"),
    ("the rules forget the class whose teardown reads a moved file", SELECTOR,
     "            openers.put(Rule.SHARES_JVM_MOVED_CLASSPATH_FILE, opening);\n",
     "",
     agent_suite, "what is first met between two classes runs the class before it"),
    ("the rules forget the class whose teardown uses a changed jar", SELECTOR,
     "            openers.put(Rule.SHARES_JVM_CHANGED_JAR, opening);\n",
     "",
     agent_suite, "what is first met between two classes runs the class before it"),
    ("the rules forget the class whose teardown reads an ignored path", SELECTOR,
     "            openers.put(Rule.SHARES_JVM_IGNORED_PATH, opening);\n",
     "",
     agent_suite, "what is first met between two classes runs the class before it"),
    ("the count of a moved file's readers leaves out a teardown's class", SELECTOR,
     "        Set<String> readers = teardownOwners(map, tests, opening);",
     "        Set<String> readers = new HashSet<>();",
     agent_suite, "the readers of a moved file count the class whose teardown reads it"),
    ("a line-only class's teardown window opens before the class arrived", SELECTOR,
     "Math.max(first, arrival.getValue())",
     "first",
     agent_suite, "lines a teardown could first see once the class arrived, or in a JVM whose traces were not recorded, run its class"),
    ("a test naming no class dates a changed class its teardown touched", SELECTOR,
     "            if (TestClassIds.scopeOf(scope) == null) {",
     "            if (false) {",
     agent_suite, "a changed class no test executed forces when a vintage teardown may have touched it"),
    ("a tracked file a test read by its path is never compared", SELECTING_STEP,
     "(tracked?.read.orEmpty() - paths.toSet()).sorted()",
     "emptyList<String>()",
     functional_suite, "under lineEndingsStrict a file read by its source path runs its reader in a checkout with other line endings"),
    ("a map that holds no tracked read has none that differs", TEST_INPUTS,
     "        if (states.any { it != \"recorded\" && it != \"recorded-all\" }) return null\n",
     "",
     unit_suite, "a map recorded without the setting, or where git or the root was unknown, holds no tracked read to compare"),
    ("a test JVM that may have read every file is told by the files it named", TEST_INPUTS,
     "            !anyReadsEveryFile(resourceTouches, jvms) ->",
     "            true ->",
     unit_suite, "a test JVM that may have read every file differs where the checkouts convert other files"),
    ("a test JVM whose reads were not recorded read none", TEST_INPUTS,
     "        return jvms.any { it !in recorded } || rows.any",
     "        return rows.any",
     unit_suite, "a test JVM that may have read every file differs where the checkouts convert other files"),
    ("a tracked file whose name is not ASCII passes for untracked", TEST_INPUTS,
     "\"ls-files\", \"-z\", \"--cached\", \"--recurse-submodules\", \"--\") + chunk.map { \"./$it\" },\n            ) ?: return null\n            listed.split('\\u0000')",
     "\"ls-files\", \"--cached\", \"--recurse-submodules\", \"--\") + chunk.map { \"./$it\" },\n            ) ?: return null\n            listed.split('\\n')",
     unit_suite, "a tracked file a test read differs in a checkout with other line endings, whatever its name"),
    ("a tracked environment file is kept by a guessable digest", TEST_INPUTS,
     "protection.hide(namesOf(root, path), file = true, comparedBefore = false) != null) endingsOf(",
     "protection.hide(namesOf(root, path), file = true) != null) endingsOf(",
     unit_suite, "a tracked file whose name is secret is kept by its line endings alone, and still differs by them"),
    ("a map without the bytes of tracked reads narrows", SELECTING_STEP,
     "            if (tracked != null || verdict",
     "            if (true || verdict",
     functional_suite, "under lineEndingsStrict a map without the bytes of what tests read by path runs every test"),
    ("a file only one checkout converts opens no window of a JVM that read every file", SELECTING_STEP,
     "readHere + listOfNotNull(convertedHere)",
     "readHere",
     functional_suite, "under lineEndingsStrict a test that started a process runs where the checkouts convert other files, and a full run records"),
    ("a map whose tracked reads moved passes for current", SELECTING_STEP,
     "ClasspathFilesVerdict.Unchanged && movedReads.isEmpty(),",
     "ClasspathFilesVerdict.Unchanged,",
     functional_suite, "under lineEndingsStrict a test that started a process runs where the checkouts convert other files, and a full run records"),
    ("Gradle records no tracked read under lineEndingsStrict", TEST_TASK_WIRING,
     "rules, protection, lineEndingsStrict) }",
     "rules, protection) }",
     functional_suite, "under lineEndingsStrict a file read by its source path runs its reader in a checkout with other line endings"),
    ("Maven records no tracked read under lineEndingsStrict", MAVEN_RECORDING,
     "TestInputs.writePending(mapDir, view, rules, protection, text.byBytes)",
     "TestInputs.writePending(mapDir, view, rules, protection)",
     maven_suite, "under lineEndingsStrict a file read by its source path runs its reader in a checkout with other line endings"),
    ("a complement takes a record from a checkout that converts other files", SELECTION_RECORD,
     "        return sha256(converted + named +",
     "        return sha256(named +",
     functional_suite, "under lineEndingsStrict a record from a checkout that converts a file off the classpath leaves nothing out"),
    ("a complement takes a record whose extended stamp differs", SELECTION_RECORD,
     "recorded.extended != null && extended != null -> extended.mismatch(recorded.extended)",
     "recorded.extended != null && extended != null -> null",
     functional_suite, "under complementStampStrict a file read by path, a variable or a working directory that differs leaves nothing out"),
    ("a complement takes a record made without its setting", SELECTION_RECORD,
     "                    recorded.extended == null && extended == null -> null",
     "                    recorded.extended == null || extended == null -> null",
     functional_suite, "under complementStampStrict a file read by path, a variable or a working directory that differs leaves nothing out"),
    ("a complement never compares the working directory", EXTENDED_STAMP,
     "            if (workingDirForm(salt) != recorded.components[WORKING_DIR]) return describe(WORKING_DIR)\n",
     "",
     unit_suite, "a variable a test reads and the working directory are compared, and each record has a salt of its own"),
    ("a complement never compares the variables tests read", EXTENDED_STAMP,
     "EnvironmentFingerprint.compareReads(view, variables.associate { it.key to it.value }, salt, rules, key) +",
     "emptyMap<String, Match>() +",
     unit_suite, "a variable a test reads and the working directory are compared, and each record has a salt of its own"),
    ("a complement never compares the files tests read by path", EXTENDED_STAMP,
     "Match.DIFFERENT else ValueDigests.compareFile(form, salt, key, component, TestInputs.contentOf(file))",
     "Match.DIFFERENT else Match.SAME",
     unit_suite, "an untracked file read by path is compared by content, a tracked one and one on the classpath are not"),
    ("a test that may have read every file read none", EXTENDED_STAMP,
     "            if (AgentContract.FIRST_TOUCH_ANY in reads) return unknown(\"a test may have read every file\")\n",
     "",
     unit_suite, "what the map or git cannot say leaves nothing out, and says why"),
    ("a record's reason why it cannot be compared is read as a value", EXTENDED_STAMP,
     "            recorded.components.entries.firstOrNull { it.value.startsWith(UNMATCHED) }",
     "            recorded.components.entries.firstOrNull { false }",
     unit_suite, "what the map or git cannot say leaves nothing out, and says why"),
    ("a selection record holds a guessable digest of a secret variable", ENVIRONMENT_FINGERPRINT,
     "own = nameIn(view, name), known = false))\n        }\n    }\n",
     "own = nameIn(view, name), known = true))\n        }\n    }\n",
     unit_suite, "a secret is withheld without a key, and with one compared only by a run that has it"),
    ("a selection record holds a guessable digest of an environment file", EXTENDED_STAMP,
     "file = true, comparedBefore = false)",
     "file = true)",
     unit_suite, "a secret is withheld without a key, and with one compared only by a run that has it"),
    ("a link to an environment file is no secret of the record", EXTENDED_STAMP,
     "TestInputs.namesOf(rootDir, each)",
     "listOf(each)",
     unit_suite, "a link is judged by its target's name too, and a tracked one that leaves the project by its content"),
    ("a tracked link that leaves the project is told by the commit", EXTENDED_STAMP,
     "it !in tracked || it in links",
     "it !in tracked",
     unit_suite, "a link is judged by its target's name too, and a tracked one that leaves the project by its content"),
    ("a file new in a directory a test read is no difference", EXTENDED_STAMP,
     "if (below != null && names(salt, path, below) == form) Match.SAME else Match.DIFFERENT",
     "Match.SAME",
     unit_suite, "a directory read by path is compared file by file, a secret one among them hidden"),
    ("a complement under its strict stamp is up to date with an earlier one", SELECTION_WIRING,
     "        test.outputs.upToDateWhen { false }\n        // Nor may",
     "        // Nor may",
     functional_suite, "under complementStampStrict a file read by path, a variable or a working directory that differs leaves nothing out"),
    ("a complement without its strict stamp is up to date with one under it", SELECTION_WIRING,
     "        test.inputs.property(\"yoriwake.complementStampStrict\", true)\n",
     "",
     functional_suite, "under complementStampStrict a file read by path, a variable or a working directory that differs leaves nothing out"),
    ("Maven passes no complementStampStrict", MAVEN_RECORDING,
     "text, origins, extended = extended)",
     "text, origins)",
     maven_suite, "under complementStampStrict an untracked file a test reads by path that differs makes a complement run every test"),
    ("the doctor finds no complement in a workflow", DOCTOR_GAPS,
     "it.runsBuild && it.complementsUnstamped",
     "false",
     unit_suite, "a workflow that runs a complement without the strict stamp is offered complementStampStrict"),
    # The Gradle half of the rule above: the scope is configured before the build generates a source.
    ("Gradle's JaCoCo agent leaves out the packages only generated sources declare", COMPILED_SCOPE,
     "        jacoco.includes = widened\n",
     "",
     functional_suite, "a clean build's report and verification are those of a build without the plugin"),
    ("Gradle's compiled packages are added past what a command line holds", COMPILED_SCOPE,
     "> MAX_INCLUDES)",
     "> Int.MAX_VALUE)",
     functional_suite, "more packages than a command line may hold leave the scope as the sources declare it, with a warning"),
    ("includes a Gradle build sets to the packages yoriwake derives are widened", COMPILED_SCOPE,
     " || !untouched.getOrElse(false)) return",
     ") return",
     functional_suite, "includes the build sets are not widened, whenever it sets them"),
    ("a module off the test classpath widens Gradle's scope", COMPILED_SCOPE,
     "return modules.filter { it.behind || it.path in holding }",
     "return modules",
     unit_suite, "only a module with a file on the classpath counts"),
    ("a file in a nested build directory counts for the outer module too", COMPILED_SCOPE,
     "generateSequence(file) { it.parentFile }.firstNotNullOfOrNull { buildDirs[it] }.orEmpty()",
     "generateSequence(file) { it.parentFile }.flatMap { buildDirs[it].orEmpty() }.toList()",
     unit_suite, "a file in a nested build directory is the inner module's"),
    ("the map claims the scope yoriwake configured, not the one JaCoCo's agent had", LAST_LOOK,
     "        StartScope.complete(mapDir, if (late.isEmpty()) JacocoSwap.agentScope(test) else null)\n",
     "",
     functional_suite, "includes the build's own action narrows are the map's scope, on a stored and a reused configuration"),
    ("an action after the last look leaves the map a scope the agent may not have had", LAST_LOOK,
     "if (late.isEmpty()) JacocoSwap.agentScope(test) else null",
     "JacocoSwap.agentScope(test)",
     functional_suite, "an action the build runs after yoriwake's last look leaves the map without a scope"),
    ("a test that ran generated classes only runs on every change", DECODE_TASK,
     "patterns = StartScope.patterns(patterns.get(), scope),",
     "patterns = patterns.get(),",
     functional_suite, "a test that ran generated classes only is left out when another class changes"),
    ("the loaded-class union does not speak for the compiled packages", DECODE_TASK,
     "InstrumentationScope.ownedPackages(loadedScope.getOrElse(emptyList()), it.packages)",
     "loadedScope.getOrElse(emptyList())",
     functional_suite, "a source in the default package leaves the union to speak for the generated package"),
    ("a start scope that was not completed is read", START_SCOPE,
     "            if (lines.last() != END) return null\n",
     "",
     unit_suite, "a file that was not completed says nothing and is removed"),
    ("the configured scope follows what an earlier build generated", JACOCO_SCOPING,
     "sourceDirs.filterNot { dir -> dir in compiled && buildDirs.any { dir.startsWith(it) } }",
     "sourceDirs",
     functional_suite, "the build after a clean one runs no test again and reuses its configuration"),
    ("a build whose only sources are generated loses its scope", JACOCO_SCOPING,
     "if (roots.isNotEmpty() || written.size == sourceDirs.size) roots else InstrumentationScope.derive(sourceDirs, onFilesOpened)",
     "roots",
     unit_suite, "a build whose only sources are generated keeps them in its scope"),
    ("a jar outside its module's build directory counts for whoever holds it", COMPILED_SCOPE,
     "                jars[file]?.let { return@flatMapTo listOf(it) }\n",
     "",
     unit_suite, "a jar counts for the module that makes it, wherever it lies"),
    ("a module behind a transform does not widen Gradle's scope", COMPILED_SCOPE,
     "early?.projects?.pathsIn(buildPath).orEmpty()",
     "emptySet<String>()",
     functional_suite, "a sibling behind a transform has its generated package counted, and a later suite's is left alone"),
    ("a jar outside its module's build directory is nobody's", COMPILED_SCOPE,
     "jarsOf(project, module) else emptySet()",
     "emptySet() else emptySet<File>()",
     functional_suite, "a sibling module's generated package counts in the module that tests it"),
    # What a transform makes of a jar not built yet, Gradle keeps for the build: a later suite's then fails.
    ("every suite's jars are resolved as the first starts, to scope JaCoCo", COMPILED_SCOPE,
     "        val compiled = runCatching {\n",
     "        val compiled = runCatching {\n            test.project.configurations.filter { it.isCanBeResolved && it.name.endsWith(\"RuntimeClasspath\") }.forEach { c -> c.incoming.artifactView { it.lenient(true) }.artifacts.artifacts.forEach { it.file } }\n",
     functional_suite, "a sibling behind a transform has its generated package counted, and a later suite's is left alone"),
    ("a package a Gradle build takes out of the includes is added back", JACOCO_SCOPING,
     "jacoco.includes = patterns.toMutableList()",
     "jacoco.includes = patterns",
     functional_suite, "a package the build takes out of the includes is not added back"),
    ("a run whose start scope is lost keeps a loaded-class union", DECODE_TASK,
     "wholeTask = wholeTask.getOrElse(false) && scope != null,",
     "wholeTask = wholeTask.getOrElse(false),",
     functional_suite, "a run whose start scope is lost leaves the map without a scope and a union"),
    ("an earlier run's start scope outlives it", START_SCOPE,
     "            runCatching { file.delete() }\n            val lines",
     "            val lines",
     unit_suite, "what the test task's start leaves is read back once"),
    ("an observing run stops naming the check that refused an uncovered class", SELECTION_RUN,
     "                decisions.noteFields(OBSERVED_OUTCOME_NOTE, selectedOutcome());\n                noteUncovered();\n",
     "                decisions.noteFields(OBSERVED_OUTCOME_NOTE, selectedOutcome());\n",
     agent_suite, "a run forced for want of coverage notes each class's check, an observing one too"),
    ("the test JVM is not handed the checks the build refused a class by", SELECTING_STEP,
     "                if (refusedChecks.isEmpty()) emptyMap()\n",
     "                if (true) emptyMap()\n",
     functional_suite, "a full run for want of coverage names each class's check, in the record, on the console and in the explanation"),
    ("a full run for want of coverage stops saying so on the console", DECODE_RUN,
     "            if (!observing) merged.uncoveredLine(taskPath)?.let(logger::lifecycle)\n", "",
     functional_suite, "a full run for want of coverage names each class's check, in the record, on the console and in the explanation"),
    ("a class refused before the inline scan keeps that check after it", SELECTION,
     "        refusedBy = established.refusedBy - candidates + gated.refusedBy(),\n",
     "        refusedBy = established.refusedBy + gated.refusedBy(),\n",
     unit_suite, "after widening, a changed Kotlin class and its inliner are vouched for with the Kotlin refusal waived"),
    ("a build edit is refused naming JaCoCo's own action", ACTION_ORIGIN,
     "candidates.firstOrNull { !isJacocoAction(it) } ?: candidates.firstOrNull()",
     "candidates.lastOrNull()",
     unit_suite, "with JaCoCo on, the build's unnamed action is named and not JaCoCo's"),
    ("the last part of an applied script's URL is shown whatever it holds", ACTION_ORIGIN,
     ".takeIf(SCRIPT_NAME::matches) ?: \"a URL\"\n",
     "\n",
     unit_suite, "a script is named by its path in the build, and by its file's name elsewhere"),
]
# THE TESTS EACH SUITE RUNS, so a change to a test selects the guards that test is what proves.
SUITE_TESTS = {
    "sweep": ("bench/test_sweep_corpus.py",),
    "scan": ("bench/test_scan_private.py",),
    "same build": ("scripts/test_same_build.py",),
    "ci": (".github/test_ci.py",),
    "sharding": ("bench/test_merge.py", "bench/test_shard.py", "bench/test_tier.py",
                 "bench/test_deps_pack.py", "bench/test_first_build.py"),
    "controls": ("bench/test_controls.py", "bench/test_cost.py"),
    "maven harness": ("bench/test_maven_build.py",),
    "preflight": ("bench/test_sweep_preflight.py",),
    "process": ("bench/test_process.py",),
    "corpus": ("bench/test_corpus_state.py",),
    "replay": ("bench/test_replay_decisions.py", "bench/Replay.java"),
    "mutations": ("bench/test_mutations.py",),
    "order": ("bench/test_family_order.py", "bench/test_replay_order.py"),
    "revert": ("bench/test_revert.py",),
    "decoder": ("plugin/src/test/",),
    "maven unit": ("maven/src/test/", "maven/build.gradle.kts"),
    "dependency": ("plugin/src/test/",),
    "line only": ("plugin/src/test/",),
    "reference": ("plugin/src/test/", REFERENCE_DOC, COMMANDS_DOC, CONTRACT_DOC, "llms.txt"),
    # The agent `test` task puts the boot fixture on the boot class path, so it proves agent guards.
    "agent": ("agent/src/test/", "agent/src/bootFixture/"),
    "jdk identity": ("agent/src/jdkIdentity/", "agent/src/bootFixture/"),
    "unit": ("plugin/src/test/",),
    "qualify": ("bench/test_qualify.py",),
    "config cost": ("bench/test_config_cost.py",),
    "sbom": ("plugin/build.gradle.kts", "agent/build.gradle.kts"),
    "mcp": ("mcp/",),
    "mcp unit": ("mcp/src/test/",),
    "portal": ("plugin/build.gradle.kts", "scripts/check_portal_upload.py"),
    "configuration guards": ("plugin/src/functionalTest/",),
    "python": ("bench/test_run.py",),
    "functional": ("plugin/src/functionalTest/",),
    "break": ("plugin/src/functionalTest/",),
    # Its source set compiles the break suite's verdicts too (maven/build.gradle.kts).
    "maven": ("maven/src/functionalTest/", "samples/demo-maven/",
              "plugin/src/functionalTest/kotlin/io/github/zeuspizza/yoriwake/gradle/breaking/verdict/"),
    # The verdicts the Maven helper classifies by are the Gradle suite's own.
    "maven break": ("maven/src/functionalTest/", "plugin/src/functionalTest/kotlin/io/github/zeuspizza/yoriwake/gradle/breaking/verdict/"),
}
# A change to how the Gradle suites are BUILT can break any of them, so it selects all of them.
GRADLE_SUITES = {"decoder", "maven unit", "line only", "agent", "jdk identity", "unit", "configuration guards", "functional",
                 "replay", "break", "sbom", "mcp", "mcp unit", "dependency", "portal", "reference", "maven",
                 "maven break"}
# Run with NOTHING beside them. The functional suite has failed unmutated in a worker while only
# Python suites ran next to it, and passed alone in the same tree: its TestKit builds compare
# file timestamps, and load moves them. Its guards run after the parallel phase, one at a time. The
# configuration guards start TestKit builds too, and since the suites below run unlocked beside each
# other, holding the lock would no longer keep that load away from them.
EXCLUSIVE_SUITES = {"functional", "configuration guards", "break"}
# Gradle suites that start no TestKit build and compare no file timestamps, so they run in parallel
# across the workers, each in its own worktree. Named rather than the locked ones listed, so a
# suite added later runs under the lock until shown safe.
UNLOCKED_SUITES = {"agent", "unit", "decoder", "maven unit", "line only", "reference"}


# Functional guards run two at a time in the alone phase, each class in one tree only, so each of
# its builds runs beside one other build. Earned by measurement: one guard of each
# functional class, its class baseline and mutated run beside another class's, three rounds: every
# baseline passed, and every guard fired its named test. Configuration guards still run one at a
# time after them.
ALONE_SLOTS = 2


def _alone_bins(exclusive, slots):
    """The alone phase: one group per functional class, heaviest by the cost table first, each
    handed whole to whichever tree is free -- a fixed split by guard count left one tree idle for
    minutes -- and the guards that run one at a time after them. One slot pairs nothing."""
    by_class, serial = {}, []
    for index in exclusive:
        suite, expect = MUTATIONS[index][4], MUTATIONS[index][5]
        if suite is functional_suite and slots > 1:
            by_class.setdefault(_class_of(suite, expect), []).append(index)
        else:
            serial.append(index)
    heaviest = sorted(by_class.items(), key=lambda item: (
        -_class_weight("functional", item[0], len(item[1])), item[0] or ""))
    return [indices for _name, indices in heaviest], serial


def _init_alone(slots):
    _enter(slots.get())
    _WORKER["baselined"] = {}
    _WORKER["gradle_lock"] = contextlib.nullcontext()


def _prove_bin(indices):
    return os.getcwd(), [_prove_in_worker(index) for index in indices]


def _locked(name):
    """Whether a suite's runs take the Gradle lock: every Gradle suite not named safe without it."""
    return name in GRADLE_SUITES and name not in UNLOCKED_SUITES
BUILD_FILES = ("build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradle/",
               "agent/build.gradle.kts", "plugin/build.gradle.kts", "core/build.gradle.kts", "maven/build.gradle.kts",
               "mcp/build.gradle.kts")


def _under(path, prefixes):
    return any(path == p or (p.endswith("/") and path.startswith(p)) for p in prefixes)


def changed_files(base):
    """Every path that differs from `base` in this tree, untracked files included."""
    names = set()
    for command in (["git", "-C", yoriwake_checkout.root(), "diff", "--name-only", base],
                    ["git", "-C", yoriwake_checkout.root(), "ls-files", "--others",
                     "--exclude-standard"]):
        done = subprocess.run(command, capture_output=True, text=True, check=True)
        names |= {line for line in done.stdout.splitlines() if line}
    return names


def guards_at(base):
    """The mutation table as `base` had it, keyed by label, to find guards that are new or edited.

    Also carries, under the key None, the names of suites whose RUNNER changed since `base`: a
    different `--tests` list is a different proof for every guard that suite runs.
    """
    namespace = _harness_at(base)
    if namespace is None:
        return {}
    table = _table(namespace["MUTATIONS"])
    then = {fn.__name__: _code_of(fn) for _n, fn, _c in namespace["SUITES"]}
    table[None] = {name for name, fn, _c in SUITES if then.get(fn.__name__) != _code_of(fn)}
    return table


def _harness_at(base):
    """This script as `base` had it, executed, or None when `base` has no such file."""
    done = subprocess.run(["git", "-C", yoriwake_checkout.root(), "show",
                           f"{base}:scripts/prove_guards.py"], capture_output=True, text=True)
    if done.returncode != 0:
        return None
    namespace = {"__name__": "prove_guards_at_base", "__file__": __file__}
    exec(compile(done.stdout, f"prove_guards.py@{base}", "exec"), namespace)
    return namespace


def _table(mutations):
    return {m[0]: (m[1], m[2], m[3], m[4].__name__, m[5]) for m in mutations}


# What a guard's entry fixes, by position in `_table`'s value. Its replacement text is left out: a
# replacement that no longer breaks anything is caught by the guard not firing.
GUARD_FIELDS = (("target", 0), ("anchor", 1), ("suite", 3), ("expected test", 4))


def weakened(then, then_fast, mutations, fast):
    """Each guard `then` had that `mutations` removes or re-aims, and each suite `fast` no longer
    runs: one line apiece, empty when the change lowers no bar. A new guard lowers none."""
    now = _table(mutations)
    lines = []
    for label, entry in sorted((k, v) for k, v in then.items() if k is not None):
        if label not in now:
            lines.append(f"{label}: removed")
            continue
        lines.extend(f"{label}: its {field} changed" for field, at in GUARD_FIELDS
                     if entry[at] != now[label][at])
    lines.extend(f"the {name} suite left the fast set" for name in sorted(set(then_fast) - set(fast)))
    return lines


def _code_of(fn):
    return (fn.__code__.co_code, fn.__code__.co_consts)


# Each class suite's break package: the break suite's attempts, in the same source set.
BREAK_PACKAGES = {"functional": "plugin/src/functionalTest/kotlin/io/github/zeuspizza/yoriwake/gradle/breaking/",
                  "maven": "maven/src/functionalTest/kotlin/io/github/zeuspizza/yoriwake/maven/breaking/"}


def _can_prove(path, suite, expect):
    """Whether a change to `path`, one of the tests of a guard's suite, can change its verdict.

    A guard of a class suite runs its own class alone (`_class_of`), so another class the suite
    runs leaves it be: a run of the whole suite on every test edit cost a functional or Maven guard
    run per class, and neither does the break suite's package, which no class imports and the
    suite's run excludes. Any other file there (a shared helper, a fixture, a resource, a test the
    suite's filter does not run) can reach every class and selects, as does any test of a guard
    whose class does not resolve, which runs the whole suite.
    """
    own = _class_of(suite, expect)
    if own is not None and path.startswith(BREAK_PACKAGES[SUITE_NAMES[suite]]):
        return False
    name = os.path.basename(path)
    if own is None or not fnmatch.fnmatchcase(name, FUNCTIONAL_FILTER + ".kt"):
        return True
    return name == own + ".kt"


def why_affected(mutation, changed, before):
    """The reason a change touches this guard, or None. Never selects by guess."""
    label, path, old, new, suite, expect = mutation
    name = SUITE_NAMES[suite]
    if path in changed:
        return "its target changed"
    if any(_under(c, SUITE_TESTS.get(name, ())) and _can_prove(c, suite, expect) for c in changed):
        return "the tests that prove it changed"
    if name in GRADLE_SUITES and any(_under(c, BUILD_FILES) for c in changed):
        return "a build file changed"
    if name in (before.get(None) or ()):
        return "the suite that proves it was edited"
    if before.get(label) != (path, old, new, suite.__name__, expect):
        return "the guard is new or edited"
    return None


# ------------------------------------------------------------------ parallel workers
#
# EACH WORKER OWNS A GIT WORKTREE of this repository, synced to its working tree (tracked edits,
# deletions and untracked files), and mutates ONLY that. The worker runs in its tree with
# `YORIWAKE_CHECKOUT` naming it, so the harness under test builds and reads the worker's tree and
# never the real one. The real tree is not written -- its `.git` gains only worktree bookkeeping --
# so an edit made there during a run is safe, unlike with `--jobs 1`. Worktrees are kept between
# runs under sandbox/prove-guards/, so their Gradle build directories stay warm; `git clean` resets
# them without touching what is ignored.

WORKER_ROOT = os.path.join("sandbox", "prove-guards")
# Where the results of a build that failed unmutated are kept, in this repository whichever tree
# the build ran in: that tree's next build of the task replaces them, and a failed CI shard uploads
# this directory.
UNMUTATED_RESULTS = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                                 WORKER_ROOT, "unmutated")
_WORKER = {}


def _sync_worktree(repo, path):
    """A worktree of `repo` at `path`, at its HEAD plus its uncommitted edits. `repo` is not written."""
    def git(*args):
        return subprocess.run(["git", "-C", repo, *args], capture_output=True, text=True,
                              check=True).stdout
    head = git("rev-parse", "HEAD").strip()
    # Against HEAD rather than the index, so a staged edit or a `git rm` reaches the worker too.
    edited = (git("diff", "--name-only", "--no-renames", "--diff-filter=d", "HEAD").splitlines()
              + git("ls-files", "--others", "--exclude-standard").splitlines())
    deleted = set(git("diff", "--name-only", "--no-renames", "--diff-filter=D", "HEAD").splitlines())
    if not os.path.exists(os.path.join(path, ".git")):
        subprocess.run(["git", "-C", repo, "worktree", "add", "--detach", "--force", path, head],
                       check=True, capture_output=True)
    else:
        subprocess.run(["git", "-C", path, "checkout", "--quiet", "--detach", "--force", head],
                       check=True, capture_output=True)
        subprocess.run(["git", "-C", path, "clean", "-fdq"], check=True)
    for name in edited:
        if name in deleted or not os.path.isfile(os.path.join(repo, name)):
            continue
        target = os.path.join(path, name)
        os.makedirs(os.path.dirname(target) or ".", exist_ok=True)
        shutil.copyfile(os.path.join(repo, name), target)
    for name in deleted:
        if os.path.isfile(os.path.join(path, name)):
            os.remove(os.path.join(path, name))
    # Committed on the worker's own detached HEAD, so the worker is a clean tree: the harness's
    # checks refuse to stamp one with uncommitted changes, and would fail unmutated in it.
    if edited or deleted:
        subprocess.run(["git", "-C", path, "add", "-A"], check=True, capture_output=True)
        subprocess.run(["git", "-C", path, "-c", "user.email=guards@yoriwake", "-c",
                        "user.name=guards", "-c", "commit.gpgsign=false", "commit", "--quiet",
                        "--no-verify", "-m", "the working state the guards run against"],
                       check=True, capture_output=True)


def prepare_workers(count):
    """`count` worker trees, each synced to the real tree's working state."""
    real = yoriwake_checkout.root()
    trees = []
    for index in range(count):
        tree = os.path.join(real, WORKER_ROOT, f"worker-{index}")
        _sync_worktree(real, tree)
        trees.append(tree)
    return trees


# What each Gradle suite compiles before it can run. A cold tree compiles all of it on its first
# baseline, and four cold trees compiling Kotlin at once ran the compiler out of memory: a worker's
# baselines then failed unmutated and every guard it held went unproved. So each tree compiles
# these first, one tree at a time, and the parallel phase only recompiles what a mutation touched.
WARM_UP = {
    "unit": ":plugin:testClasses", "decoder": ":plugin:testClasses", "reference": ":plugin:testClasses",
    "line only": ":plugin:testClasses", "dependency": ":plugin:testClasses",
    "agent": ":agent:testClasses", "jdk identity": ":agent:testClasses",
    "functional": ":plugin:functionalTestClasses",
    "configuration guards": ":plugin:functionalTestClasses",
    "break": ":plugin:functionalTestClasses",
    "maven": ":maven:functionalTestClasses",
    "maven break": ":maven:functionalTestClasses",
}


def warm_up_tasks(selected):
    """The compile tasks the selected guards' suites need, in a stable order."""
    return sorted({WARM_UP[SUITE_NAMES[m[4]]] for m in selected if SUITE_NAMES[m[4]] in WARM_UP})


def compile_errors(output, limit=10):
    """The compiler's own error lines in a failed Gradle build's output, else what Gradle says went
    wrong. Gradle's last line alone ("BUILD FAILED in 1m 3s") once left a red nightly unexplained."""
    lines = output.splitlines()
    errors = [line.strip() for line in lines
              if line.startswith("e: ") or ": error: " in line]
    if not errors:
        for i, line in enumerate(lines):
            if line.strip() == "* What went wrong:":
                errors = [l.strip() for l in lines[i + 1:i + 4] if l.strip()]
                break
    return errors[:limit]


# A dependency the build could not fetch: Central serving a 404 or a dropped transfer for one that
# exists, for its file or, as once for kotlin-metadata-jvm, its metadata. A dependency that
# truly does not exist costs one more compile.
FETCH_FAILED = re.compile(r"Could not (?:download|find) \S+\.(?:jar|pom|module) \(|Could not (?:GET|HEAD) '"
                          r"|Could not find [\w.-]+:[\w.-]+:[\w.-]+\.")
# Seconds before the one rerun of a warm-up that failed on a fetch.
WARM_UP_RETRY_PAUSE = 60


def _warm_up(trees, tasks):
    """Compiles `tasks` in each tree, one tree at a time. Returns a refusal, with the compiler's
    error lines below it, or None. A failed build's whole output is kept in UNMUTATED_RESULTS: the
    error lines alone left a compiler crash without its cause. A build that failed fetching a
    dependency file runs once more after a pause: Central's hiccup is not the tree failing to compile."""
    for tree in trees:
        command = [wrapper(tree), "-q", *GRADLE_ARGS, *tasks]
        done = subprocess.run(command, capture_output=True, text=True, stdin=subprocess.DEVNULL, cwd=tree)
        fetch = FETCH_FAILED.search((done.stderr or "") + (done.stdout or "")) if done.returncode != 0 else None
        if fetch:
            print(f"{tree}: the warm-up failed fetching a dependency ({fetch.group(0)}...); "
                  f"compiling again in {WARM_UP_RETRY_PAUSE}s, once", flush=True)
            time.sleep(WARM_UP_RETRY_PAUSE)
            done = subprocess.run(command, capture_output=True, text=True, stdin=subprocess.DEVNULL, cwd=tree)
        if done.returncode != 0:
            output = (done.stderr or "") + "\n" + (done.stdout or "")
            tail = (done.stderr or done.stdout).strip().splitlines()
            refusal = f"{tree} does not compile unmutated: {tail[-1] if tail else '?'}"
            kept = os.path.join(UNMUTATED_RESULTS, f"warm-up-{os.path.basename(os.path.normpath(tree))}.log")
            try:
                os.makedirs(UNMUTATED_RESULTS, exist_ok=True)
                with open(kept, "w", encoding="utf-8") as handle:
                    handle.write(output)
                note = f"    the build's output, whole, is kept in {kept}"
            except OSError as error:
                note = f"    the build's output could not be kept in {kept}: {error}"
            return "\n".join([refusal] + ["    " + line for line in compile_errors(output)] + [note])
    return None


def _enter(tree):
    """Makes this process work in a worker's tree: as its cwd, and by setting."""
    os.chdir(tree)
    os.environ[yoriwake_checkout.SETTING] = tree


def _init_worker(slots, gradle_lock):
    _enter(slots.get())
    _WORKER["baselined"] = {}
    _WORKER["gradle_lock"] = gradle_lock


def _run_suite(suite, test_class=None, expect=None):
    """A suite in this worker's tree -- one GRADLE suite at a time across every worker.

    Measured: four functional suites at once failed unmutated in every worker. TestKit
    keeps its daemons and configuration cache under the machine's shared temp directory, so
    concurrent TestKit builds read each other's state, and the other Gradle suites failed beside
    them under the same load. Python suites share nothing and still run in parallel. Returns its
    failures and the seconds it ran, the wait for the lock left out.
    """
    if _locked(SUITE_NAMES[suite]):
        with _WORKER["gradle_lock"]:
            return _timed_run(suite, test_class, expect)
    return _timed_run(suite, test_class, expect)


def _timed_run(suite, test_class, expect=None):
    """A suite's failures and the seconds it ran. Timed inside the lock, so a wait for another
    worker's build is not counted as this one's cost."""
    _LAST_BUILD.clear()
    start = time.monotonic()
    fired = _suite_run(suite, test_class, expect)
    return fired, round(time.monotonic() - start, 1)


# How much of a failed baseline reaches the log: of each failing test's message, both ends kept,
# and of the end of Gradle's output. The kept results hold the rest.
MESSAGE_LINES = 40
OUTPUT_LINES = 60


# Maven's resolver, naming an artifact Central did not serve: a 404 the CDN gave for one that exists,
# a dropped transfer, a 5xx. Not the change under test, though nothing is proved either.
INFRASTRUCTURE = "infrastructure"
# The second form is the same failure, cached by an earlier build of the same local repository.
CENTRAL_FAILED = re.compile(r"Could not (?:find|transfer) artifact (\S+) (?:in|from/to) central\b"
                            r"|(\S+) was not found in https://repo\.maven\.apache\.org/maven2 during a previous attempt")
# A Maven older than 3.9 asks the dependency seeds first, and when every repository misses, its
# resolver names the first one: a seed, though Central was asked after it and did not serve the
# artifact either. A seed's failed transfer is the seed's, not Central's.
SEED_MISSED = re.compile(r"Could not find artifact (\S+) in yoriwake-seed-\d+ ")


# Gradle's words for the same failures: a module it searched for on Central among other locations
# and did not find, and a 5xx or a dropped transfer of one of Central's files.
CENTRAL = "https://repo.maven.apache.org/maven2/"
GRADLE_NOT_FOUND = re.compile(r"Could not find ([^\s:]+):([^\s:]+):([^\s:]+)\.$"
                              r"|Could not find \S+ \(([^\s:]+):([^\s:]+):([^\s:)]+)\)\.$")
GRADLE_TRANSFER = re.compile(r"Could not (?:GET|HEAD) '" + re.escape(CENTRAL) + r"([^']+)'")
# Searched in the following locations: comes next, then one location a line.
SEARCHED_LINES = 5
# What the fixtures publish themselves, into a file repository listed after Central: a miss there
# is the fixture's own.
OWN_GROUPS = ("io.github.zeuspizza", "dev")


def _gradle_coordinate(group, module, version):
    if any(group == own or group.startswith(own + ".") for own in OWN_GROUPS):
        return None
    return f"{group}:{module}:{version}"


def central_failure(lines):
    """The artifact Maven Central did not serve, as `group:artifact:type:version` in Maven's words
    or `group:module:version` in Gradle's, when a line of a failed build's log names one;
    otherwise None."""
    lines = list(lines)
    for number, line in enumerate(lines):
        found = CENTRAL_FAILED.search(line)
        if found:
            return found.group(1) or found.group(2)
        found = SEED_MISSED.search(line)
        # A fixture's own artifact is not looked for on Central: missing everywhere, it is the
        # fixture's miss.
        group = found.group(1).split(":")[0] if found else ""
        if found and not any(group == own or group.startswith(own + ".") for own in OWN_GROUPS):
            return found.group(1)
        found = GRADLE_NOT_FOUND.search(line.rstrip())
        if found and any(CENTRAL in later for later in lines[number + 1:number + 1 + SEARCHED_LINES]):
            coordinate = _gradle_coordinate(*[part for part in found.groups() if part is not None])
            if coordinate:
                return coordinate
        found = GRADLE_TRANSFER.search(line)
        parts = found.group(1).split("/") if found else []
        if len(parts) >= 4 and parts[-1].startswith(f"{parts[-3]}-{parts[-2]}"):
            coordinate = _gradle_coordinate(".".join(parts[:-3]), parts[-3], parts[-2])
            if coordinate:
                return coordinate
    return None


def why_unmutated_fails():
    """What the build of the suite that just failed unmutated left, as lines for the log under its
    refusal: each failing test's message, where the build's results are kept, and the end of
    Gradle's output. Empty for a suite whose build passed or that started none: what failed then
    is a check after the build, and a passing build's output would point away from it.

    The refusal alone names a test. A class that failed in one worker tree of one CI run, and
    passed in every other, left nothing to tell a slow runner from a defect."""
    if not _LAST_BUILD.get("failed"):
        return []
    tree, started = _LAST_BUILD["tree"], _LAST_BUILD["started"]
    lines, failed = [], []
    # Only what this build wrote: another task's results in the tree are an earlier build's.
    for path in sorted(glob.glob(os.path.join(tree, "*", "build", "test-results", "*", "TEST-*.xml"))):
        # A file that cannot be read costs a line here, never the refusal these lines stand under.
        try:
            if os.path.getmtime(path) < started:
                continue
            cases = list(ElementTree.parse(path).getroot().iter("testcase"))
        except (OSError, ElementTree.ParseError) as error:
            failed.append(path)
            lines.append(f"    {os.path.basename(path)} cannot be read: {error}")
            continue
        for case in cases:
            for failure in case.findall("failure") + case.findall("error"):
                if path not in failed:
                    failed.append(path)
                message = (failure.get("message") or failure.text or "no message").strip().splitlines()
                if len(message) > MESSAGE_LINES:
                    half = MESSAGE_LINES // 2
                    message[half:-half] = [f"... {len(message) - 2 * half} lines left out ..."]
                lines.append(f"    {case.get('classname', '').rsplit('.', 1)[-1]} > {case.get('name')}:")
                lines += ["        " + line for line in message]
    if failed:
        kept = os.path.join(UNMUTATED_RESULTS, f"{os.path.basename(tree)}-"
                            f"{time.strftime('%H%M%S', time.localtime(started))}")
        try:
            os.makedirs(kept, exist_ok=True)
            for path in failed:
                shutil.copy(path, kept)
            lines.append(f"    the build's results, whole, are kept in {kept}")
        except OSError as error:
            lines.append(f"    the build's results could not be kept in {kept}: {error}")
    output = _LAST_BUILD["output"].strip().splitlines()
    if output:
        lines.append(f"    the last {min(len(output), OUTPUT_LINES)} of the {len(output)} lines Gradle printed:")
    return lines + ["        " + line for line in output[-OUTPUT_LINES:]]


def _prove_in_worker(index):
    """One guard, in this worker's own tree: the run it makes unmutated once, then mutated. Returns
    its index, what fired, a refusal, and the seconds of its run and of the baseline it paid, if any.

    A guard that runs only its named tests is baselined on exactly those: another guard's baseline
    of the same class proved other tests, and a test already failing would read as fired."""
    label, path, old, new, suite, expect = MUTATIONS[index]
    name = SUITE_NAMES[suite]
    test_class = _class_of(suite, expect)
    key = (name, test_class, expect if test_class else None)
    timing = _timing(name, test_class)
    why = []
    if key not in _WORKER["baselined"]:
        _WORKER["baselined"][key], timing["baseline_seconds"] = _run_suite(suite, test_class, expect)
        # Said once, by the guard that paid the baseline; the guards that share it repeat its line.
        why = why_unmutated_fails() if _WORKER["baselined"][key] else []
        _WORKER.setdefault("central", {})[key] = central_failure(why)
    standing = _WORKER["baselined"][key]
    if standing:
        scope = f" ({test_class})" if test_class else ""
        central = _WORKER.get("central", {}).get(key)
        head = (f"{INFRASTRUCTURE}: Maven Central did not serve {central} (run again; if it repeats, check "
                f"that it exists); " if central else "")
        return index, None, "\n".join([f"{head}the {name} suite{scope} fails unmutated in {os.getcwd()}: "
                                       f"{standing[0]}"] + why), timing
    target = source(path)
    original = read_bytes(target)
    write_source(target, read_source(target).replace(old, new, 1))
    try:
        fired, timing["seconds"] = _run_suite(suite, test_class, expect)
        return index, fired, None, timing
    finally:
        write_bytes(target, original)
        check_restored(target, original)


def _timing(name, test_class):
    """A guard's entry in `--results`' timings, before anything ran: its suite and class as the
    cost table keys them, the seconds of its mutated run, and of the baseline it paid, if any."""
    return {"suite_class": f"{name}/{test_class}" if test_class else None, "seconds": None,
            "baseline_seconds": None}


def parallel_tasks(chosen, workers):
    """The parallel phase's two task lists from `chosen`, its guards costliest first: the Maven
    lane, every Maven guard grouped by class for one worker of its own, and the other guards in the
    order the remaining workers take them. With one worker there is no lane: the Maven guards, in
    the same order, come first in its one list.

    The Maven guards share one lane because each of their builds holds the Gradle lock anyway, so
    one worker runs them as fast as four, and the others stay free for the unlocked suites. The other
    guards go one Gradle guard, then enough others to fill the remaining workers, repeated: Gradle
    suites run one at a time, so queueing them together would leave every other worker waiting on
    the lock. Costliest first within each kind, so the long ones are not left to run alone at the
    end."""
    by_class = {}
    for i in chosen:
        if MUTATIONS[i][4] is maven_suite:
            by_class.setdefault(_class_of(maven_suite, MUTATIONS[i][5]), []).append(i)
    lane = [i for indices in by_class.values() for i in indices]
    in_lane = set(lane)
    rest = [i for i in chosen if i not in in_lane]
    gradle = [i for i in rest if _locked(SUITE_NAMES[MUTATIONS[i][4]])]
    others = [i for i in rest if not _locked(SUITE_NAMES[MUTATIONS[i][4]])]
    # The lane holds one worker, so the others share one fewer.
    fill = max(1, workers - (2 if lane else 1))
    indices = []
    while gradle or others:
        if gradle:
            indices.append(gradle.pop(0))
        indices.extend(others[:fill])
        del others[:fill]
    if workers <= 1:
        return [], lane + indices
    return lane, indices


def _run_parallel(args, selected, skipped, reasons):
    """The guard loop across worker trees. Same verdicts, same closing sentence, real tree untouched."""
    import concurrent.futures
    import multiprocessing

    slots_needed = min(args.jobs, len(selected))
    print(f"preparing {slots_needed} worker tree(s) under {WORKER_ROOT}/", flush=True)
    paths = prepare_workers(slots_needed)
    tasks = warm_up_tasks(selected)
    if tasks:
        _phase("warm_up")
        print(f"compiling {' '.join(tasks)} in each worker tree, one at a time", flush=True)
        refusal = _warm_up(paths, tasks)
        if refusal:
            _refuse(refusal)
            return 1
    context = multiprocessing.get_context("spawn")
    manager = context.Manager()
    slots = manager.Queue()
    for path in paths:
        slots.put(path)
    gradle_lock = manager.Lock()
    cost = {fn: c for _n, fn, c in SUITES}
    wanted = {m[0] for m in selected}
    chosen = sorted((i for i in range(len(MUTATIONS)) if MUTATIONS[i][0] in wanted),
                    key=lambda i: -cost[MUTATIONS[i][4]])
    exclusive = [i for i in chosen if SUITE_NAMES[MUTATIONS[i][4]] in EXCLUSIVE_SUITES]
    lane, indices = parallel_tasks([i for i in chosen if i not in exclusive], slots_needed)
    failures = 0
    results = []
    _phase("parallel")
    if indices or lane:
        with contextlib.ExitStack() as stack:
            futures = []
            if lane:
                maven = stack.enter_context(concurrent.futures.ProcessPoolExecutor(
                    max_workers=1, mp_context=context, initializer=_init_worker, initargs=(slots, gradle_lock)))
                futures += [maven.submit(_prove_in_worker, i) for i in lane]
            if indices:
                pool = stack.enter_context(concurrent.futures.ProcessPoolExecutor(
                    max_workers=slots_needed - (1 if lane else 0), mp_context=context,
                    initializer=_init_worker, initargs=(slots, gradle_lock)))
                futures += [pool.submit(_prove_in_worker, i) for i in indices]
            for future in concurrent.futures.as_completed(futures):
                results.append(future.result())
                failures += _report(*results[-1])
    slots = min(ALONE_SLOTS, len(paths))
    bins, serial = _alone_bins(exclusive, slots)
    if len(bins) > 1:
        print(f"\n{sum(map(len, bins))} functional guard(s) in {len(bins)} classes, {slots} at a time, "
              f"each class whole to whichever of {', '.join(paths[:slots])} is free:",
              flush=True)
        _phase("functional")
        alone = manager.Queue()
        for path in paths[:slots]:
            alone.put(path)
        phase = time.monotonic()
        last = {}
        with concurrent.futures.ProcessPoolExecutor(max_workers=slots, mp_context=context,
                                                    initializer=_init_alone, initargs=(alone,)) as pool:
            for future in concurrent.futures.as_completed([pool.submit(_prove_bin, b) for b in bins]):
                tree, results = future.result()
                for result in results:
                    failures += _report(*result)
                last[tree] = time.monotonic() - phase
                cls = _class_of(functional_suite, MUTATIONS[results[0][0]][5])
                print(f"    {cls} done in {tree} at {last[tree]:.0f}s", flush=True)
        if len(last) > 1:
            _RUN["idle_tail"] = round(max(last.values()) - min(last.values()), 1)
            print(f"    idle tail: {_RUN['idle_tail']:.0f}s", flush=True)
    else:
        serial = [i for b in bins for i in b] + serial
    if serial:
        _phase("serial")
        print(f"\n{len(serial)} guard(s) whose suite runs alone, in {paths[0]}:", flush=True)
        with _in_tree(paths[0]):
            for index in serial:
                failures += _report(*_prove_in_worker(index))
    if failures and failures == len(_RUN["infrastructure"]):
        failures = _rerun_infrastructure(paths[0])
    print()
    if failures:
        print(f"{failures} guard(s) did not fire. A guard that cannot fail is not a guard.")
        return 1
    return _closing(args, selected, skipped)


@contextlib.contextmanager
def _in_tree(tree):
    """This process working in `tree` with no baseline of its own yet, and back where it was after."""
    here, setting = os.getcwd(), os.environ.get(yoriwake_checkout.SETTING)
    _enter(tree)
    _WORKER.update(baselined={}, central={}, gradle_lock=contextlib.nullcontext())
    try:
        yield
    finally:
        os.chdir(here)
        if setting is None:
            os.environ.pop(yoriwake_checkout.SETTING, None)
        else:
            os.environ[yoriwake_checkout.SETTING] = setting


# How long a run whose only failures were INFRASTRUCTURE waits before running those guards again:
# a Central miss that a rerun cured had cost a manual rerun of the whole job.
RERUN_WAIT = 60


def _rerun_infrastructure(tree):
    """The guards reported INFRASTRUCTURE, run once more in `tree` after `RERUN_WAIT`, each paying
    its baseline again. Their new verdicts replace the first ones, in the log and in `--results`.
    Returns how many still do not count as proved; nothing reruns a second time."""
    again = _RUN["infrastructure"][:]
    _RUN["infrastructure"].clear()
    _RUN["rerun"] = [MUTATIONS[i][0] for i in again]
    _RUN["progress"] = progress.Progress(len(again), "guards", "guards rerun")
    _phase("rerun")
    print(f"\nevery failure was INFRASTRUCTURE: {len(again)} guard(s) run once more in {RERUN_WAIT}s, "
          f"in {tree}:", flush=True)
    time.sleep(RERUN_WAIT)
    with _in_tree(tree):
        return sum(_report(*_prove_in_worker(index)) for index in again)


def _not_proof(line):
    """A suite result that says the suite broke, not that any check in it fired."""
    return line.startswith("NOT THE GUARD") or line.endswith("failed without naming a test")


# What this run decided, for `--results`: each guard's outcome by label, and the first refusal that
# stopped it, so a guard the run never reached is written as not proved, with the reason. Also what
# it cost: each guard's timings by label, and the seconds of each phase of the run.
_RUN = {"outcomes": {}, "refused": None, "selection": 0, "timings": {}, "phases": {}, "phase": None,
        "started": None, "idle_tail": None, "infrastructure": [], "rerun": [], "progress": None}

# Each phase's name in its progress line.
PHASE_LINES = {"setup": "setup", "warm_up": "warm-up", "parallel": "parallel",
               "functional": "functional classes", "serial": "alone", "rerun": "rerun"}


def _phase(name):
    """Ends the run's current phase and starts `name`; None ends it alone."""
    now = time.monotonic()
    if _RUN["phase"]:
        current, since = _RUN["phase"]
        _RUN["phases"][current] = _RUN["phases"].get(current, 0) + now - since
    _RUN["phase"] = (name, now) if name else None
    if name:
        print(f"{progress.PREFIX}phase: {PHASE_LINES.get(name, name)}", flush=True)


def _refuse(message):
    """Prints a refusal that stops the run, and keeps its first line for `--results`."""
    print(f"REFUSING: {message}")
    _RUN["refused"] = _RUN["refused"] or message.splitlines()[0]


def _report(index, fired, refusal, timing=None):
    """Prints one guard's verdict, and keeps its timing. Returns 1 when it does not count as proved."""
    label, _path, _old, _new, _suite, expect = MUTATIONS[index]
    outcomes = _RUN["outcomes"]
    # Counted as its verdict comes in, before the verdict's line.
    if _RUN["progress"]:
        _RUN["progress"].step()
    if timing:
        _RUN["timings"][label] = timing
    if refusal:
        # Whole in the log; `--results` keeps its first line, as for a refusal that stops the run.
        # Still not proved there: the readers of `--results` know no other verdict.
        verdict = "INFRASTRUCTURE" if refusal.startswith(INFRASTRUCTURE + ":") else "NOT PROVED"
        if verdict == "INFRASTRUCTURE":
            _RUN["infrastructure"].append(index)
        print(f"{label:62} -> {verdict}: {refusal}", flush=True)
        outcomes[label] = ("not proved", refusal.splitlines()[0])
        return 1
    # A CRASH IS NOT A GUARD FIRING, with or without an `expect`. Only the expect check used to see
    # this, so a guard with none was proved by a mutation that merely stopped its suite running.
    if fired and all(_not_proof(line) for line in fired):
        print(f"{label:62} -> NOT PROVED: {fired[0][:64]}", flush=True)
        outcomes[label] = ("not proved", fired[0])
        return 1
    if fired:
        print(f"{label:62} -> {len(fired)} fired: {fired[0][:64]}", flush=True)
        if expect and not any(expect in line for line in fired):
            print(f"{'':62}    *** but not `{expect}` -- this proves a different test ***")
            outcomes[label] = ("wrong test", fired[0])
            return 1
        outcomes[label] = ("fired", fired[0])
        return 0
    print(f"{label:62} -> *** NOTHING CAUGHT IT ***", flush=True)
    outcomes[label] = ("nothing caught", None)
    return 1


def _place(units, count, shards):
    """Each (weight, name, guards) unit, heaviest first, to a shard that holds no other chunk of its
    class (two would break its run of guards), then
    the least weight so far, then the fewest units, then the lowest index; returns each shard's
    weight, and each unit with the shard it went to."""
    load, held, placed = [0.0] * count, [0] * count, []
    names = [set() for _ in range(count)]
    for unit in sorted(units, key=lambda unit: (-unit[0], unit[1])):
        lightest = min(range(count), key=lambda i: (unit[1] in names[i], load[i], held[i], i))
        names[lightest].add(unit[1])
        load[lightest] += unit[0]
        held[lightest] += 1
        shards[lightest].extend(unit[2])
        placed.append((lightest, unit))
    return load, placed


def class_cost(suite, name):
    """The (baseline, guard) seconds of one class of `suite` on CI: measured, the median of the
    suite's classes for one not yet in the table, and the whole suite for a guard whose class does
    not resolve."""
    known = [cost for key, cost in class_costs().items() if key.split("/", 1)[0] == suite]
    baselines = sorted(cost["baseline"] for cost in known)
    guards = sorted(cost["guard"] for cost in known)
    if name is None:
        return sum(baselines), sum(guards)
    cost = class_costs().get(f"{suite}/{name}")
    if cost is None:
        return baselines[len(baselines) // 2], guards[len(guards) // 2]
    return cost["baseline"], cost["guard"]


# The parallel phase's workers: `--jobs`' default, and what CI runs.
JOBS = 4


def _class_weight(suite, name, guards):
    """The seconds a run of `guards` guards of one class costs. Each guard of a class runs and is
    baselined on its own named tests, so each pays a baseline and its run; a guard whose class does
    not resolve runs the whole suite, baselined once per tree."""
    baseline, guard = class_cost(suite, name)
    if name is None:
        return baseline + guards * guard
    return guards * (baseline + guard)


def partition(mutations, count):
    """`mutations` in `count` shards balanced by cost, each in `mutations`' order, and each shard's
    projection: its wall seconds and its functional, Maven and other parts. Computed from the
    selection, `guard_costs.json` and the checkout only, so every machine splits a commit's
    selection alike.

    A functional or Maven class's guards stay together unless the class outweighs a shard's share of
    its suite; then it splits into near-equal chunks. Each guard pays its own baseline, so a cut
    costs nothing. Both are placed on one scale, the seconds a chunk adds to its shard's wall
    clock: a functional chunk runs beside another on one of `ALONE_SLOTS` trees, a Maven chunk under
    the Gradle lock, one build at a time. The other guards are placed after them by their suite's
    registry seconds, a scale balanced apart and never added.
    """
    # How many of a suite's builds run at once in a shard.
    slots = {"functional": ALONE_SLOTS, "maven": 1}
    by_class, other = {}, []
    for m in mutations:
        if SUITE_NAMES.get(m[4]) in slots:
            by_class.setdefault((SUITE_NAMES[m[4]], _class_of(m[4], m[5])), []).append(m)
        else:
            other.append(m)
    totals = {}
    for (suite, name), guards in by_class.items():
        totals[suite] = totals.get(suite, 0) + _class_weight(suite, name, len(guards))
    units = []
    for (suite, name), guards in by_class.items():
        weight = _class_weight(suite, name, len(guards))
        share = totals[suite] / (count * slots[suite])
        pieces = 1 if weight <= share else min(len(guards), math.ceil(weight / share))
        for piece in range(pieces):
            chunk = guards[piece * len(guards) // pieces:(piece + 1) * len(guards) // pieces]
            units.append((_class_weight(suite, name, len(chunk)) / slots[suite],
                          f"{suite}/{name or ''}", chunk))
    shards = [[] for _ in range(count)]
    _load, placed = _place(units, count, shards)
    # Chunks of one class are near-equal, so they are dealt to the shards they went to in order: a
    # shard that took two of them holds adjacent ones, one cut of the class rather than two.
    went = {}
    for index, (_weight, name, _chunk) in placed:
        went.setdefault(name, []).append(index)
    shards = [[] for _ in range(count)]
    wall = [0.0] * count
    parts = [{"functional": 0.0, "maven": 0.0} for _ in range(count)]
    for name, indices in went.items():
        suite = name.split("/", 1)[0]
        for index, (weight, _name, chunk) in zip(sorted(indices), [unit for unit in units if unit[1] == name]):
            shards[index].extend(chunk)
            wall[index] += weight
            parts[index][suite] += weight * slots[suite]
    cost = {fn: c for _n, fn, c in SUITES}
    rest, _placed = _place([(cost.get(m[4], 0), m[0], [m]) for m in other], count, shards)
    order = {m[0]: i for i, m in enumerate(mutations)}
    loads = [{"wall": wall[i], **parts[i], "other": rest[i]} for i in range(count)]
    return [sorted(shard, key=lambda m: order[m[0]]) for shard in shards], loads


def in_shard(mutations, shard):
    """The guards of `mutations` that `shard`, an (index, count) pair, runs, in their order."""
    index, count = shard
    return partition(mutations, count)[0][index - 1]


# What a shard's job spends outside its guard steps: checkout, the JDK, Gradle's setup and the
# artifact upload: under a minute as measured.
JOB_SETUP = 60
# The wall clock a shard's job is held under, so a red shard's re-run costs about an hour, not a
# release check's afternoon; and how far past its projection a shard has run on an every-guard run
# (`guard_costs.py report`'s "furthest over its projection"). test_prove_guards.py fails a change
# whose worst projected shard, with that on top, passes the target or its job's limit.
TARGET = 120 * 60
OVER_PROJECTION = 0.26
GUARDS_WORKFLOW = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                               ".github", "workflows", "guards.yml")


def step_projection(mutations, mode, first=True):
    """The seconds one `prove_guards.py` step over `mutations` takes on CI, by its phases as it runs
    them: the cold trees' compile (a later step of the same job finds them compiled), the parallel
    phase, the functional classes two at a time, and the suites that run alone. The parallel phase
    is the longer of the Gradle lock's queue and all its work spread over `JOBS` workers."""
    count, by_class = {}, {}
    for m in mutations:
        name = SUITE_NAMES[m[4]]
        if name in CLASS_SUITES:
            key = (name, _class_of(m[4], m[5]))
            by_class[key] = by_class.get(key, 0) + 1
        else:
            count[name] = count.get(name, 0) + 1
    functional = sum(_class_weight(suite, name, n) for (suite, name), n in by_class.items()
                     if suite == "functional")
    locked = sum(_class_weight(suite, name, n) for (suite, name), n in by_class.items() if suite == "maven")
    unlocked = serial = 0
    for name, n in count.items():
        baseline, guard = suite_cost(name, mode)
        if name in EXCLUSIVE_SUITES:
            serial += baseline + n * guard
        elif _locked(name):
            locked += baseline + n * guard
        else:
            # Each worker that runs one of the suite's guards baselines it first.
            unlocked += min(n, JOBS) * baseline + n * guard
    # One functional class has nothing to pair with: it runs with the serial guards, in one tree.
    if sum(1 for suite, _name in by_class if suite == "functional") > 1:
        functional /= ALONE_SLOTS
    else:
        serial, functional = serial + functional, 0
    phases = {"warm_up": warm_up_cost(mode) if first and warm_up_tasks(mutations) else 0,
              "parallel": max(locked, (locked + unlocked) / JOBS), "functional": functional,
              "serial": serial}
    return {**phases, "total": sum(phases.values())}


def job_projection(steps):
    """The seconds a shard's job takes: its setup, then each step's projection."""
    return JOB_SETUP + sum(step["total"] for step in steps)


def job_limit(job):
    """The `timeout-minutes` of `job` in the guards workflow, or None."""
    try:
        with open(GUARDS_WORKFLOW, encoding=ENCODING) as handle:
            text = handle.read()
    except OSError:
        return None
    found = re.search(rf"^  {re.escape(job)}:\n(?:    .*\n|\s*\n)*?    timeout-minutes: (\d+)$", text, re.M)
    return int(found.group(1)) if found else None


def phases_text(step):
    """A step projection's phases, in minutes."""
    return ", ".join(f"{name.replace('_', '-')} {step[name] / 60:.1f}"
                     for name in ("warm_up", "parallel", "functional", "serial"))


def shard_projections(mutations, count, mode="full", first=True, job=None):
    """One line per shard: its guards and projected weights, so the balance reads before a dispatch,
    and its step's projection on CI. With `job`, the step is that job's only one, and the line gives
    the job's projection and its margin to the job's limit."""
    shards, loads = partition(mutations, count)
    limit = job_limit(job) if job else None
    lines = []
    for i, (shard, load) in enumerate(zip(shards, loads)):
        step = step_projection(shard, mode, first)
        line = (f"shard {i + 1}/{count}: {len(shard)} guard(s), ~{load['wall'] / 60:.0f} min projected on "
                f"CI (functional ~{load['functional']:.0f}s over {ALONE_SLOTS} trees, Maven "
                f"~{load['maven']:.0f}s), other ~{load['other']:.0f}s by the registry; step "
                f"~{step['total'] / 60:.0f} min ({phases_text(step)})")
        if job:
            minutes = job_projection([step]) / 60
            line += f"; job ~{minutes:.0f} min"
            if limit:
                line += f", {limit - minutes:.0f} min under {job}'s {limit}"
        lines.append(line)
    return lines


def _step_on_ci(args):
    """Where these flags' step sits in the CI job that runs them: `--changed` is the pull request's
    second step, after fast mode; every guard is the whole of its job."""
    whole = args.mode == "full" and not args.changed and not args.guard
    return {"mode": args.mode, "first": not args.changed, "job": "full-shard" if whole else None}


def parse_shard(text):
    """`I/N` as (I, N), or None unless 1 <= I <= N."""
    match = re.fullmatch(r"(\d+)/(\d+)", text)
    if not match:
        return None
    index, count = int(match.group(1)), int(match.group(2))
    return (index, count) if 1 <= index <= count else None


def _write_json(path, payload):
    with open(path, "w", encoding=ENCODING) as handle:
        json.dump(payload, handle, indent=1)
        handle.write("\n")


def _selection_header(args, selection):
    """What a selection was made by, so a check can tell a shard that selected otherwise."""
    return {"shard": args.shard, "mode": args.mode, "changed": args.changed, "guard": args.guard,
            "selected": len(selection)}


def write_results(path, args, selection, ran):
    """`--results`: each guard this run held, with its outcome and the seconds it took. A guard the
    run stopped before is not proved, with the refusal that stopped it, and has no seconds. Also
    the run's seconds, and each phase's: they sum to the run's."""
    stopped = _RUN["refused"] or "the run ended before it was proved"
    _phase(None)
    guards = []
    for mutation in ran:
        outcome, detail = _RUN["outcomes"].get(mutation[0], ("not proved", stopped))
        timing = _RUN["timings"].get(mutation[0]) or _timing(None, None)
        guards.append({"label": mutation[0], "suite": SUITE_NAMES.get(mutation[4]),
                       "outcome": outcome, "detail": detail, **timing})
    started = _RUN["started"]
    _write_json(path, {**_selection_header(args, selection), "refused": _RUN["refused"],
                       "seconds": round(time.monotonic() - started, 1) if started else None,
                       "phases": {name: round(seconds, 1) for name, seconds in _RUN["phases"].items()},
                       "idle_tail": _RUN["idle_tail"], "rerun": _RUN["rerun"], "guards": guards})


def _shard_line(args, selected):
    """A shard's closing line: the rest of its run's selection is the other shards' to prove."""
    if args.shard:
        print(f"shard {args.shard}: the other {_RUN['selection'] - len(selected)} guard(s) this "
              f"run selected are the other shards' to prove.")


def _closing(args, selected, skipped):
    """The closing sentence of a parallel run that proved everything it selected."""
    print(f"every guard this run selected fired ({len(selected)} of {len(MUTATIONS)}), each in a "
          f"worker tree, with this tree never written.")
    if skipped:
        if args.changed:
            print(f"{len(skipped)} guard(s) NOT attempted: no change since {args.changed} touches "
                  f"their target, their tests, a build file or the guard. Run without --changed "
                  f"before pushing a batch.")
        else:
            unproved = {}
            for mutation in skipped:
                unproved[SUITE_NAMES[mutation[4]]] = unproved.get(SUITE_NAMES[mutation[4]], 0) + 1
            named = ", ".join(f"{name} {count}" for name, count in sorted(unproved.items()))
            print(f"{len(skipped)} guard(s) NOT attempted ({named}). Run --mode full before "
                  f"committing to plugin/ or agent/.")
    _shard_line(args, selected)
    return 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--mode", choices=("fast", "full"), default="full",
                        help="fast: the cheap suites only. full (default): every guard.")
    parser.add_argument("--changed", nargs="?", const="HEAD", default=None, metavar="BASE",
                        help="only the guards a change since BASE (default HEAD, so the working "
                             "tree) can affect: their target, the tests that prove them, a build "
                             "file, or the guard itself changed")
    parser.add_argument("--guard", action="append", default=[], metavar="LABEL",
                        help="only the guard with this label (repeatable): a task proves the guards "
                             "it adds or re-anchors this way; the full run waits for the release "
                             "check")
    parser.add_argument("--jobs", type=int, default=JOBS, metavar="N",
                        help="guards run in parallel, each worker in its own git worktree under "
                             "sandbox/prove-guards/ (default 4; 1 runs in this tree, one at a "
                             "time)")
    parser.add_argument("--against", metavar="BASE",
                        help="run nothing; name each guard removed or re-aimed since BASE, and each "
                             "suite taken out of the fast set, and exit 1 if there is any")
    parser.add_argument("--shard", metavar="I/N",
                        help="only shard I of N of the selected guards, split by measured cost with "
                             "a functional or Maven class's guards together, as CI runs them; with "
                             "the same flags, reproduces one CI shard")
    parser.add_argument("--results", metavar="FILE",
                        help="write each guard this run held and its outcome to FILE as JSON, on "
                             "every exit")
    parser.add_argument("--list-selection", metavar="FILE",
                        help="run nothing; write the guards these flags select, before any shard, "
                             "to FILE as JSON")
    args = parser.parse_args(argv)
    _RUN.update(outcomes={}, refused=None, selection=0, timings={}, phases={}, phase=None,
                started=time.monotonic(), idle_tail=None, infrastructure=[], rerun=[])
    _phase("setup")
    held = {"selection": [], "ran": []}
    try:
        return _main(args, held)
    finally:
        if args.results and not args.against:
            write_results(args.results, args, held["selection"], held["ran"])


def _main(args, held):
    """`main` after its flags: fills `held` with the selection and the guards this run proves."""
    shard = None
    if args.shard is not None:
        shard = parse_shard(args.shard)
        if shard is None:
            _refuse(f"--shard takes I/N with 1 <= I <= N, not {args.shard!r}.")
            return 1

    if args.against:
        namespace = _harness_at(args.against)
        if namespace is None:
            print(f"{args.against} has no scripts/prove_guards.py, so no guard can have been weakened.")
            return 0
        lines = weakened(_table(namespace["MUTATIONS"]), namespace["FAST_SUITES"], MUTATIONS,
                         FAST_SUITES)
        for line in lines:
            print(f"WEAKENED  {line}")
        print(f"{len(lines)} guard change(s) since {args.against} lower the bar a change is held to."
              if lines else f"no guard removed or re-aimed since {args.against}.")
        return 1 if lines else 0

    # THE MUTATION TABLE IS THE POPULATION, and the registry only says what each suite costs and
    # when to baseline it. Selecting from the registry instead looked equivalent and is not: a suite
    # missing from it would drop its mutations from BOTH modes, and full mode would report "every
    # guard fired" over a population quietly smaller than the table. So a mutation whose suite the
    # registry does not know is a refusal, not an omission -- staged and confirmed, because the
    # first version of this split had exactly that hole.
    unregistered = sorted({m[0] for m in MUTATIONS if m[4] not in SUITE_NAMES})
    if unregistered:
        _refuse(f"{len(unregistered)} mutation(s) name a suite that is in no registry entry, "
                f"so their cost is unknown and nothing baselines them: {unregistered[0]}")
        return 1

    registered = {name for name, _fn, _cost in SUITES}
    if FAST_SUITES - registered:
        _refuse(f"the fast set names {sorted(FAST_SUITES - registered)}, which no registry "
                f"entry defines, so that suite would be silently absent from fast mode.")
        return 1

    active = {name for name in registered if args.mode == "full" or name in FAST_SUITES}
    selected = [m for m in MUTATIONS if SUITE_NAMES[m[4]] in active]
    reasons = {}
    if args.guard:
        unknown = sorted(set(args.guard) - {m[0] for m in MUTATIONS})
        if unknown:
            _refuse(f"no guard is labelled {unknown[0]!r}.")
            return 1
        selected = [m for m in MUTATIONS if m[0] in args.guard]
    if args.changed:
        changed, before = changed_files(args.changed), guards_at(args.changed)
        reasons = {m[0]: why_affected(m, changed, before) for m in selected}
        selected = [m for m in selected if reasons[m[0]]]
    held["selection"] = selected
    _RUN["selection"] = len(selected)
    if args.list_selection:
        _write_json(args.list_selection, {**_selection_header(args, selected), "guards": [
            {"label": m[0], "suite": SUITE_NAMES[m[4]]} for m in selected]})
        print(f"{len(selected)} of {len(MUTATIONS)} guards selected, written to "
              f"{args.list_selection}; none was run.")
        if shard:
            for line in shard_projections(selected, shard[1], **_step_on_ci(args)):
                print(line)
        return 0
    if args.changed and not selected:
        print(f"nothing since {args.changed} can affect any guard ({len(changed)} changed "
              f"file(s)); no guard was run, and none is claimed.")
        return 0
    skipped = [m for m in MUTATIONS if m not in selected]
    if not selected:
        # A run that proves nothing must not print the sentence a run that proved everything prints.
        _refuse(f"{args.mode} mode selected 0 of {len(MUTATIONS)} mutations.")
        return 1
    # AFTER SELECTION, so a shard is a slice of exactly what the unsharded run would prove, and
    # every step below sees only the shard's guards.
    if shard:
        whole, selected = selected, in_shard(selected, shard)
        if not selected:
            print(f"shard {args.shard} holds none of the {len(whole)} guard(s) this run selected; "
                  f"no guard was run here, and none is claimed.")
            shards, _loads = partition(whole, shard[1])
            for i, held_there in enumerate(shards):
                for m in held_there:
                    print(f"  {m[0]} is shard {i + 1}'s")
            return 0
        projection = shard_projections(whole, shard[1], **_step_on_ci(args))[shard[0] - 1]
    held["ran"] = selected

    # STRUCTURALLY. The baseline set is DERIVED from the mutations about to run rather than
    # declared beside them, so a mode cannot run a suite it did not verify unmutated. A declared
    # list once fell five mutations behind the mutation table; a derivation cannot fall behind.
    # The baseline set is DERIVED from the mutations about to run, so a mode
    # cannot execute a suite it did not verify unmutated. A refusal used to sit here as well, and it
    # could not fire -- it computed `running` minus a filter of `running`, which is empty by
    # construction. The check that does the work is the registry check above: a suite the registry
    # does not know refuses before any suite runs.
    running = {SUITE_NAMES[m[4]] for m in selected}
    needed = [(name, fn) for name, fn, _cost in SUITES if name in running]

    # ANCHORS FIRST, BEFORE A SINGLE SUITE RUNS. Every mutation is pinned to literal source text, so
    # an ordinary refactor moves one and the mutation stops applying. That was already reported --
    # as one line in a report twenty minutes long, arriving after the run it invalidated, and
    # noticed only by whoever read to the end. Checking every anchor is a handful of file reads, so
    # it happens at second zero and stops the run.
    # A PATH THAT RESOLVES TO NO FILE is refused first, naming where it was looked for: a moved or
    # renamed source fails here.
    absent = [(label, source(path)) for label, path, _old, _new, _suite, _expect in selected
              if not os.path.isfile(source(path))]
    if absent:
        _refuse(f"{len(absent)} mutation target(s) do not exist, so the guard cannot apply:\n"
                + "\n".join(f"  {label}  ({path})" for label, path in absent))
        return 1

    moved = [(label, path) for label, path, old, _new, _suite, _expect in selected
             if old not in read_source(source(path))]
    if moved:
        _refuse(f"{len(moved)} anchor(s) no longer appear in their source. The mutation "
                f"cannot apply, so the guard it aims at would be reported unproved after a full run:\n"
                + "\n".join(f"  {label}  ({path})" for label, path in moved))
        return 1

    # AND AN ANCHOR THAT APPEARS MORE THAN ONCE IS NOT AN ANCHOR. `replace(old, new, 1)` takes the
    # FIRST match, so a guard whose text occurs several times mutates whichever happens to sort
    # first -- and then proves whatever that line happens to break, under the name of the line it
    # meant. Two guards here anchored on a regex fragment shared by three patterns in
    # `mutations.py` and hit the Java one only by position; both fired, neither was shown to prove
    # its own rule. Checking presence and not uniqueness is what let that stand.
    #
    # Refused rather than disambiguated automatically: which of several matches a guard MEANT is a
    # question only its author can answer, and guessing here would reproduce the defect one layer up.
    ambiguous = [(label, path, read_source(source(path)).count(old))
                 for label, path, old, _new, _suite, _expect in selected
                 if read_source(source(path)).count(old) > 1]
    if ambiguous:
        _refuse(f"{len(ambiguous)} anchor(s) appear more than once in their source, so the "
                f"mutation lands on whichever match sorts first and the guard proves a line it does "
                f"not name:\n"
                + "\n".join(f"  {label}  ({path}, {count} matches)" for label, path, count in ambiguous))
        return 1

    print(f"mode={args.mode}{f' changed since {args.changed}' if args.changed else ''}: "
          f"{len(selected)} of {len(MUTATIONS)} guards, {len(needed)} of {len(SUITES)} suites"
          f"{f', {args.jobs} workers' if args.jobs > 1 else ''}"
          f"{f', shard {args.shard} of the {len(whole)} selected' if shard else ''}")
    if shard:
        print(projection)
    _RUN["progress"] = progress.Progress(len(selected), "guards",
                                         f"guards, shard {args.shard}" if shard else "guards")
    if args.jobs > 1:
        return _run_parallel(args, selected, skipped, reasons)
    # THE BASELINE, FIRST. Every line below reads "the guard fired" from a failing suite, so a suite
    # that was already failing would report every mutation as caught while catching nothing.
    _phase("serial")
    print("baseline, unmutated:")
    # A functional or Maven guard that runs its named tests is baselined on those, just before its
    # mutation; the whole suite here only if some guard falls back to it.
    narrowed = {}
    for m in selected:
        if m[4] is functional_suite or m[4] is maven_suite:
            narrowed.setdefault(m[4], set()).add(_class_of(m[4], m[5]))
    for name, suite in needed:
        if suite in narrowed and None not in narrowed[suite]:
            continue
        standing, _seconds = _timed_run(suite, None)
        print(f"  {name:22} -> {len(standing)} failing"
              + ("" if not standing else f"  <-- MUST BE 0: {standing[0]}"))
        if standing:
            print("\n".join(why_unmutated_fails()
                            + ["\nThe suite fails before any mutation, so nothing below can be believed."]))
            _RUN["refused"] = f"the {name} suite fails unmutated: {standing[0]}"
            return 1
    print()

    failures = 0
    baselined = set()
    for mutation in selected:
        label, relative, old, new, suite, expect = mutation
        test_class = _class_of(suite, expect)
        timing = _timing(SUITE_NAMES[suite], test_class)
        if test_class and (SUITE_NAMES[suite], test_class, expect) not in baselined:
            standing, timing["baseline_seconds"] = _timed_run(suite, test_class, expect)
            print(f"  baseline {test_class:44} -> {len(standing)} failing"
                  + ("" if not standing else f"  <-- MUST BE 0: {standing[0]}"))
            if standing:
                print("\n".join(why_unmutated_fails()
                                + ["\nThe guard's tests fail before any mutation, so it cannot be believed."]))
                _RUN["refused"] = f"{test_class} fails unmutated: {standing[0]}"
                return 1
            baselined.add((SUITE_NAMES[suite], test_class, expect))
        path = source(relative)
        original = read_bytes(path)
        text = read_source(path)
        if old not in text:
            # Unreachable via the pre-flight check above, which refuses before any suite runs. Kept
            # for the one case that check cannot cover: a source edited while this is running, which
            # is how a mutation once survived into a working tree. It says so rather than being
            # counted among the guards this script has shown to fail.
            print(f"{label:62} -> MUTATION DID NOT APPLY; the source changed mid-run")
            _RUN["outcomes"][label] = ("not proved", "the source changed mid-run")
            failures += 1
            continue
        # ARMED BEFORE THE WRITE, because a `finally` is exactly what a kill skips. An
        # interrupted run used to leave its mutation in the tree, where `git status` reports it as
        # an ordinary edit and nothing says a machine wrote it -- two survived that way and were
        # caught only because a later pre-flight refused. `run.py` carries the same
        # atexit-plus-signal restore for its checkouts, for the same reason.
        undo = _restore_on_signal(path, original)
        write_source(path, text.replace(old, new, 1))
        try:
            fired, timing["seconds"] = _timed_run(suite, test_class, expect)
        finally:
            write_bytes(path, original)
            undo()
            check_restored(path, original)
        failures += _report(MUTATIONS.index(mutation), fired, None, timing)

    print()
    if failures:
        print(f"{failures} guard(s) did not fire. A guard that cannot fail is not a guard.")
        return 1
    # WHAT WAS NOT ATTEMPTED, every time, in the same sentence as what passed. A fast run that
    # printed the full run's closing line would be the vacuous pass this script exists to catch,
    # wearing the words of the script that catches it.
    print(f"every guard this mode runs fired ({len(selected)} of {len(MUTATIONS)}), and every "
          f"source restored byte-identical.")
    if skipped:
        unproved = {}
        for mutation in skipped:
            unproved[SUITE_NAMES[mutation[4]]] = unproved.get(SUITE_NAMES[mutation[4]], 0) + 1
        named = ", ".join(f"{name} {count}" for name, count in sorted(unproved.items()))
        print(f"{len(skipped)} guard(s) NOT attempted ({named}). Run --mode full before committing "
              f"to plugin/ or agent/.")
    _shard_line(args, selected)
    return 0


if __name__ == "__main__":
    sys.exit(main())
