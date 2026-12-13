# yoriwake reference

Everything the [README](../README.md) leaves out. The ordering governs all of it: never skip a
test that should have run; subject to that, skip as much as possible; subject to both, keep
overhead low. Wherever this page says "forces", that is the ordering choosing a full run over a
guess.

## How it works

- **Capture.** A run that executes the whole suite is instrumented with JaCoCo, scoped to your
  build's own packages. A Java agent on the test runtime classpath dumps and resets coverage around
  every test, so each test gets its own record: the classes it executed and whether it passed.
- **The map.** Records are decoded on the Gradle daemon, never in the test JVM, into
  `.gradle/yoriwake/<task>-<hash>/`. It is plain text with no machine-specific field, one
  directory per test task, outside `build/` so `clean` leaves it alone.
- **Change detection.** With `-Pyoriwake.select`, the plugin diffs the working tree against a base
  commit (the merge base with your branch's upstream by default, then with `origin/HEAD`;
  `origin/main`, `origin/master`, `main`, `master` as fallbacks) and widens that base back to the
  commit the map was captured at. Uncommitted, untracked and gitignored files count too, by content,
  so an edited ignored fixture selects the tests that read it. A changed git submodule counts as its
  path whatever its `ignore` setting, or that of a submodule nested in it, untracked files in it
  included, its own build output too. Build state does not: `.gradle/`, `.kotlin/` (an untracked file
  in it still counts unless `.gitignore` covers it; see [What is not supported](#what-is-not-supported)),
  `.intellijPlatform/`, the build directories of this build's projects, and a `build/` directory
  beside any other Gradle build script (`buildSrc`, an included build, a project a TestKit test
  wrote). A change reaches a test
  that reads such a file through the tracked sources that produce it. A non-class file the build
  put on a test task's runtime classpath (a resource, an entry of one of your own jars) is the
  exception: it counts by content, compared with the capture's just before the tests start, so one
  generated from git state, the clock or the environment (a `git.properties`, a build date or
  revision in a manifest) runs everything when it changed; see [Generated files on the test
  classpath](#generated-files-on-the-test-classpath). A build-directory file off the classpath,
  put there by hand or by a build step, is never seen as a change.
- **Changed classes.** A changed Java, Kotlin or Groovy source stands for the classes the build
  compiled from it: those of its package in its own module's output whose `SourceFile` is that
  file. A nested or local type is named as compiled (`Outer$Inner`, `Outer$1Local`), a typealias or
  a word in a comment names no class, and a `@file:JvmName` or multifile facade is named. A
  source whose classes cannot be listed (no `SourceFile` attribute, its module's output not on the
  classpath) is named from its text: its path and the types it declares.
  A source that declares no executable code (an interface or annotation type of constants) is
  judged as the class it compiled to, and runs everything (`unmappable-paths`) when that class
  cannot be listed.
  On Maven, a `.java` or `.kt` file under any root the compiler compiles counts as a class source,
  a multi-release overlay's `src/main/java11` included; on Gradle, a source outside
  `src/<set>/(java|kotlin|groovy)` runs everything (`unmappable-paths`). On both, a class compiled
  into `META-INF/versions/<n>/` of the build's own output is the class it overlays: a change to any
  of its versions changes it.
- **Other modules.** A changed Java or Kotlin source under `src/` of a module the test task does
  not reach is left out of its change set, unless one of the task's compiled classes holds a path
  to it of two or more segments: `../beta/src/main/java/dev/beta/Thing.java`,
  `src/main/java/dev/beta/Thing.java`, `beta/src` or its output's `beta/build` all keep it, as
  does the module's build directory wherever it lies (`build/beta`). A test that builds the path from
  single names or walks the tree to it is not seen. The module's build script and its other files
  under `src/` are left out too when nothing else can carry them to a test: no class or resource
  of the task holds their path or file name (a resource as ASCII or UTF-16 text; one in another
  encoding, or compressed, is not read for it), the task hands its test JVM no path into the module
  (in a JVM argument, an environment value, a declared input or its working directory) and depends
  on no task of it, and no build script reaches across. A resource of the build's own output under
  the root that no test JVM read does not count when the map recorded every test JVM's reads, no
  file a test JVM read holds the path or name, and the task runs no test code in a JVM the agent
  cannot see; a jar's manifest, a source file and a multi-release variant always count, and a test
  that starts a plain child process reading the resource is not seen. The build script reaches
  across when either revision configures another project or the build at large (`project(":x") {}`,
  `rootProject`, `allprojects`, `gradle.`, `apply from`, a `..` path), changes the plugins it applies, or belongs
  to a module that holds the tested one; and so does the settings script, or the build script of
  the tested module, one above it or the root, that names the module. The module's other files keep
  counting. A module counts as reached when a source or resource directory of the tested module, or
  of a module it reaches, lies in it or above it (`java.srcDir("../beta/src/main/java")`), when the
  test task hands its test JVM a path in it or above it below the root (`-javaagent:beta/build/...`,
  a system property, an environment value, a declared input), or when the test task depends on a
  task of it (`dependsOn(":beta:jar")`) or on a task that reads a file of it; a source added on a
  compile task alone
  (`tasks.compileJava { source(...) }`) is not read.
- **Selection.** A JUnit Platform `PostDiscoveryFilter` in the test JVM deselects every test whose
  recorded coverage cannot reach the change. It runs at discovery, so it sees the tests that exist
  now and always runs one the map has never seen.
- **Nested launchers.** A JUnit launcher a test starts itself, in its own class loader or one it
  builds from the test classpath (as spring-core-test's `@CompileWithForkedClassLoader` does), is
  never filtered: it runs every test it discovers, and its coverage belongs to the test that
  started it. Only the outer launcher's decisions are written to `decisions.tsv`.
- **Refresh.** A narrowed run does not update the map; only a capture that ran the whole suite,
  finished, and kept HEAD and its reflog where they were from before compilation to the end writes
  it. A filtered, fail-fast or interrupted run leaves the map as it was, except that a test it saw
  fail or skip keeps that outcome. A change large enough to force a full run refreshes the map as a side effect,
  except a map [recorded in isolation](#recording-each-test-class-in-its-own-jvm). A run of the
  whole suite drops the record of any test it did not report, such as a deleted test or one under a
  class whose setup failed, so that test runs until a capture sees it again.
- **Isolation.** The agent's only dependency is ASM, shaded into
  `io.github.zeuspizza.yoriwake.shaded.asm`, so nothing it carries collides with your classpath.

## What it prints

Every line carries the `[yoriwake]` prefix.

| Line | Meaning |
|---|---|
| `:test map=… scope=… includes=… agent=… forks=…` | the configuring line: what this run was set up with. Include it in bug reports. |
| `:test selecting against <sha> (<origin>): N changed classes, M paths coverage cannot see` | selection is active, and against which base |
| `of N tests discovered: reaches-change=… skipped=…` | how many tests each rule decided |
| `:test map updated: N records captured, M known` | a capture completed. The line ends with `S on disk`: the map's size without `raw/` and `selection.tsv`, what a CI cache keeps, before compression (absent when it could not be read) |
| `:test keeps no loaded-class union: <why>. …` | a capture kept no list of the classes its test JVMs loaded: filtered for this run, a test JVM that listed nothing or did not finish, or `-Pyoriwake.internal.loaded=false` (`-D` on Maven). Until a capture keeps one, a change to code no test executes runs everything. A filter the build script sets on every run keeps one, trusted only by runs under the same filter. On Maven, a Failsafe execution, which keeps none by design, prints no line for that reason alone |
| `:test: <reason>, so this run's coverage was not kept and the map is as it was` | a run of the whole suite that could not date the map, such as a filtered one or one during which HEAD moved; the tests it saw fail or skip keep that outcome |
| `:test ran but recorded no coverage, …` | something is wrong: no map was built. Alert on this one. |
| `:test would run everything: <reason>` | from `yoriwakeExplain<Task>`: what forced it |
| `:test: <paths> changed during :test's last capture build …` | on a forced run: untracked files that force it, by where they came from, and how to list them in `pathIgnore`; see [Files written into the source tree](#files-written-into-the-source-tree) |
| `:test: N changed file(s) of modules this task neither loads nor reaches, … are no change: <paths>` | another module's build script or files under `src/` left out of the change set, as nothing carries them to a test; see [How it works](#how-it-works) |
| `:test N changed class source(s) compiled to classes no entry of this task's classpath carries, … are no change: <paths>` | another module's class sources, such as its tests, whose compiled classes the test JVM cannot load by any name, left out of the change set as nothing else carries them to a test; see [How it works](#how-it-works) |
| `:test N changed class source(s) of which no compiled class was found, … are no change: <paths>` | the same for another module's class sources not compiled yet, whose source set's output the test JVM cannot load: a test source set of a module the task needs only the main output of |
| `pathIgnore left out N changed paths (…): <paths>` | the changed paths `pathIgnore` took out of the change set, counted by entry; see [Paths no test reads](#paths-no-test-reads) |
| `pathIgnore entry '<entry>' matches <path>, which stays in the change set (<protection>)` | a declared path that is protected, and why |
| `<path> was read at capture, … despite pathIgnore entry '<entry>' …` | a test JVM read a declared path when the map was recorded, so the tests from that read on run |

Reasons, one per test:

| Reason | Meaning |
|---|---|
| `reaches-change` | its recorded coverage touches a changed class, or its own test class changed |
| `shares-jvm-with-change` | it ran at or after the point its test JVM first loaded or executed a changed class, or read its class or source file, or read a build-produced classpath file that changed, or reached a jar a dependency bump moved, could see a line-only change's line numbers, read a path `pathIgnore` left out, or stopped being fully observed; see [what coverage does not record](#what-coverage-does-not-record) and [generated files on the test classpath](#generated-files-on-the-test-classpath) |
| `not-known-to-pass` | the map does not record it as having passed, so it runs whatever changed; this includes a test recorded `FLAKY`, see [retrying failed tests](#retrying-failed-tests) |
| `not-in-map` | the map has never seen it, so no change could be shown not to reach it |
| `engine-runs-everything` | its engine runs every test it discovered or none, so it is never left out; see [Kotlin](#kotlin) |
| `full-run` | nothing may be skipped this run |
| `skipped` | nothing selected it |

Files in the map directory that are meant to be read:

- `decisions.tsv`: one row per test, `id <tab> included|excluded <tab> reason`. The test result
  XML shows what ran; this shows why anything did not. After the rows, `#+` lines name every rule
  that would run each test, not only the one that decided it, and `#>` lines the changed classes
  behind each test its coverage selected, the widest first; see
  [the contract](contract.md#decision-rules).
- `explain.json`: written by `yoriwakeExplain<Task>`. Carries `fullRunKind` and `refusalKind` as
  tokens, so a script can branch on the cause without matching English. `forcingPathOrigins` lists
  the paths that force the run, the first 40 in sorted order, each with `written-during-capture`,
  `generated-in-sources`, `untracked`, or no origin for a path HEAD tracks. `ignoredPaths` lists
  every path `pathIgnore` left out, with its entry and what the map says about it (`read`,
  `not-read` or `no-read-evidence`); `notIgnored` each one an entry matched that stayed, with its
  protection. An entry that is one of the [defaults](#the-defaults) carries `"default": true`.
  `parallelismUnconfirmed` says why the last run's test JVM recorded nothing, when it found its
  tests may run concurrently. `reachedBy` lists each test selected by its coverage, with the
  changed classes behind it (`classes`), the class reaching the most selected tests first; empty
  for a full run. `unmatchedDeclarations` lists each `dependsOn` entry (`"kind": "dependsOn"`) and
  each tag of the last test run (`"kind": "tag"`, with `testClass` and `testClasses`) whose `glob`
  matches no file.
- `audit.json`: written by `yoriwakeAudit<Task>`. The suite's shape and every blocker as tokens,
  and [what widens selection](#what-widens-selection) as `widening`.
- `doctor.json`: written by `yoriwakeDoctor<Task>`:
  [what the doctor found](#checking-a-build-before-its-first-run). The one in the map root is
  `yoriwakeDoctor`'s [answer from a replay](#settings-measured-on-your-history).
- `observation.json`: written by an [observing run](#observing-before-you-select): what selection
  would have left out, and which of those failed.
- `selection.tsv`: written by a selecting run that narrowed at a clean tree: the tests that ran, for
  a [complement run](#running-what-a-selection-skipped).
- `map-digest`: the map's digest, which [`-Pyoriwake.trustedMaps`](#who-can-write-the-map-you-restore)
  lists.

## When it refuses to select

It forces a full run whenever it cannot prove a narrower one is safe, and says which cause.
[Optimistic mode](#optimistic-mode) loosens none of these:

- the map is missing, empty, unfinished, or from a different format version;
- the map's age cannot be established (no capture stamp, or one that cannot be related to the
  base);
- a changed build file whose edit changes what the test task runs its tests with, or that the map
  cannot compare (`build-edit-inputs-changed`, `build-edit-task-actions`,
  `build-edit-dependency-outputs`, `build-edit-inputs-unrecorded`); one that leaves it as recorded
  is no change, see [Build file edits](#build-file-edits);
- a changed path coverage cannot see: a build script that section does not judge, a
  resource, or any other file, a README or a CI workflow included. Nothing named in the code is
  needed: a test or the build can find a file by a pattern, by walking a directory, or through
  another file that lists it. That includes a file your tests or your build write into the source
  tree outside `build/`, such as a `derby.log`: untracked and ignored files count. The run names
  each such file; see [Files written into the source tree](#files-written-into-the-source-tree).
  Five kinds of file are no change: an IDE's state (anything under an `.idea`, `.vscode` or
  `.fleet` directory at any depth, and `*.iml` files); a file the build's `notReadByTests` lists
  (see [Properties and tasks](#properties-and-tasks)); a path the build's `pathIgnore` declares, or
  one of its [defaults](#the-defaults) matches (README, Markdown, AsciiDoc and release-notes files,
  docs-site sources, API dumps, `docs/`, `.github/`, another build this one does not include and a
  Node project beside the build), unless kept (see [Paths no test reads](#paths-no-test-reads));
  and a Java or Kotlin source of a module that is not
  on the task's runtime classpath, which no compiled class of the task names, or that module's build
  script or other file under `src/` when nothing carries it to a test (see [How it
  works](#how-it-works)); and a Java or Kotlin source of another module on the task's runtime
  classpath compiled to classes no entry of that classpath carries, or of one of its source sets
  other than `main` whose output is neither built nor on that classpath, such as the module's test
  classes, which no class, resource or path the task hands its tests names. The console counts the first two and names each
  of the third, each build script or other file of the fourth, and each source of the fifth;
- a changed path a `dependsOn` entry matches, for that entry's task (`declared-path-changed`); see
  [Properties and tasks](#properties-and-tasks);
- a changed class the map has never recorded (`no-coverage-for-changed`), because uncovered and
  unrecordable look the same. A test class this task runs is one exception: discovery runs it
  whatever the map knows. A class a capturing test JVM loaded or read but never executed (an
  interface, a mocked collaborator, an exception never thrown) is another: it runs the tests that
  ran from that JVM's first load or read of it on, in each JVM that loaded or read it. A first load
  or read between two tests also runs the tests of the class before it, whose teardown may have
  made it. The full run stays when a JVM first did so after its last test (a shutdown hook), the map
  holds JVMs of more than one capture (no run writes such a map: a narrowed run leaves the map as
  it was), or the run is optimistic. A third exception selects nothing for the class: a capture of
  the whole task lists the classes its test JVMs loaded, and a class the capture held that is absent from that list, that no capturing
  test JVM loaded or read as a class or source file, and that JaCoCo was instrumenting under the
  scope in force now is one no test depended on. It still forces when the class did not exist at the
  capture, has no line a probe could fire on (a plain interface), is outside the packages the
  build's sources declare, declares a constant, carries a class annotation, is named in a resource
  the task can read, or is a Kotlin class (except a file of nothing but `inline` functions, read
  through the classes that inlined it); when the capture left tests out for that run only
  (`--tests`, an IDE), or one of its test JVMs listed nothing or did not finish; and after
  `-Pyoriwake.internal.loaded=false` (on Maven `-Dyoriwake.internal.loaded=false`), which records no
  list and drops the one the map had. A capture that leaves tests out by a filter the build sets (a
  tag, engine, category or group, or a name pattern of the build script) keeps its list for runs
  under the same filter only. A selecting run that runs everything records the list as a capture
  does; a narrowed one keeps the list it found. On Maven the filters that key it are `groups`, tags,
  engines and suite files; a Failsafe execution keeps none, since integration tests commonly drive
  an application another JVM runs (a server `docker compose` or a CI service started, a process the
  test starts), whose classes no list sees;
- a changed source that compiles to a class the map never saw, when that class carries an
  annotation, on itself or any member, other than the ones the Kotlin compiler writes on its own
  (`annotations-unrecorded`); a map that recorded no annotations at all forces the same way. A new
  test class this task runs that declares a test is exempt, because its own tests run anyway. A
  changed annotation on a class the map holds does not force: it selects like any other change to
  the class, and `annotations-changed` is no longer produced;
- compiled bytes that changed with no source change, in a class no test executed
  (`no-coverage-for-changed-bytes`), or a map holding no digest of the compiled classes to compare
  against (`bytes-unrecorded`). A test class whose bytes changed this way (it copied a constant
  that moved) runs its own tests instead, as an edited test class does, when it is a top-level
  class of this task's tests that declares a test and that no other class names, in a task that
  starts no JVM the agent cannot see. A class only a Spring scan read, such as a generated
  `__TestContext` class, does not force either when the scan's view of it is unchanged; see
  [Spring applications](#spring-applications);
- a non-class file the build produced on the test runtime classpath that appeared or is gone
  since the capture, or changed where the map cannot say which tests read it
  (`classpath-files-changed`), or a map that records no such digests (`classpath-files-unrecorded`,
  once: the forced run records them, unless the classpath holds over 200,000 such files, those of
  its directories from outside the build counted with them, which are then never recorded; a
  complement run's classpath digest counts them alike, and past them runs every test as
  `complement-record-mismatch`). One whose readers the map records runs only them. The run names up to five
  files; see [Generated files on the test classpath](#generated-files-on-the-test-classpath);
- a jar or directory the test runtime classpath takes from outside the build (a dependency) that
  differs from the capture's: another version, one added, removed or reordered, or other content at
  the same place, whatever changed it, a file `pathIgnore` leaves out, a `-P` or `-D` property or
  nothing in the tree (`dependencies-changed`). The run names up to five. A map recorded before
  dependencies were runs every test once (`classpath-files-unrecorded`) and records them;
- a change touching startup coverage (code a test JVM ran outside any test) when the JVMs that ran
  it hold every test, or when no JVM's first touches name it;
- more changed paths than `largeChangeThreshold` (5,000 by default) against the base the run was
  asked about, with untracked files and the working tree's drift, less the paths `pathIgnore` takes
  out and those `notReadByTests` lists (`large-change`). A change that
  size selects almost everything or forces anyway, so the run skips the analysis and records the
  map. The count does not grow with the map's age. The default is Datadog's published bound;
  whether the analysis saved is worth it at that size is unmeasured;
- an empty change set, which cannot be told apart from not having one;
- git could not report a change set, or no base could be resolved;
- the working tree changed between configuring the build and running the task, for instance
  a task earlier in the same build wrote into it (`change-set-stale`). The check runs before the
  test task's own `doFirst` actions from the build script, since Gradle runs yoriwake's actions
  first, so a file such an action writes into the source tree is not compared. Untracked files
  under build output and Gradle's own state are never a change, by design;
- a changed class declaring a compile-time constant another class could reference, when the
  compiled classes could not be compared with the map's digests and the value differs from the
  map's (`constant-changed`) or the map never recorded the constant (`constant-unrecorded`). When
  they were compared, the classes compiled with the new value are the ones whose bytes changed,
  and their tests run as for any other changed bytes;
- a changed Kotlin source in a build that emits no `SourceDebugExtension` (see [Kotlin](#kotlin));
- Develocity Test Distribution or Predictive Test Selection is enabled on the task
  (`develocity-test-distribution`, `develocity-test-selection`, `develocity-undetermined`): a
  decline, so nothing is recorded either; see [What is not supported](#what-is-not-supported);
- the test JVM's JDK, OS, system properties, time zone or locale, or a variable `environmentInclude`
  lists, differ from those the map was recorded under (`environment-changed`), or the map records
  none (`environment-unrecorded`, once); see [The environment
  fingerprint](#the-environment-fingerprint);
- on a run given `-Pyoriwake.trustedMaps`, a map the list does not name (`map-unverified`) or names
  with another digest (`map-untrusted`). The map is cleared and the run records a new one; see
  [Who can write the map you restore](#who-can-write-the-map-you-restore).
- a class of the task's own output compiled for a newer Java than the plugin reads, or than the
  project's JaCoCo officially instruments (`class-file-unsupported`), or a test JVM newer than the
  agent reads (`test-jvm-unsupported`); see [New JDKs](#new-jdks).

Tests named on the command line with `--tests`, or added to the task's filter after the build
script ran, all run: a selecting run declines selection for that task (`tests-named`), runs every
test the filter matches whatever the map says, and leaves the map as it was. The decline takes the
place of any other refusal on the task except a Develocity decline, which also runs every test the
filter matches, and `explain.json` reports it when `yoriwakeExplain<Task>` runs in the same build. A
task whose `--tests` patterns cannot be read declines too (`decline-undetermined`) and runs
everything.

That covers an IDE that runs a test through Gradle: its test launcher adds the class or method it
was asked for to the task's filter, and the run declines as it would for `--tests`, with the
configuration cache on or off, storing or reusing its entry. The filter is read as the task
executes. `explain.json` sees a pattern a `gradle.taskGraph.whenReady` hook adds, but never a test
launcher's, which asks for the test task alone. A pattern counts as added only when the build
script did not set the same one: on Gradle 9, a test launcher asking for exactly the class an
`includeTestsMatching` in the build script already names adds nothing new, and that run narrows
within the build script's filter.

A filter given for one run, with `--tests` or as patterns an IDE's test launcher adds, does not
speak for the whole suite: the run leaves the map as it was. On the JUnit Platform, a filter the
build script sets on the task (`filter.includeTestsMatching`, `excludeTestsMatching`,
`includeTest`, `excludeTest`) dates the map instead, as a tag or engine filter does: the tests it
left out drop out of the map, so a run without it runs them as not in it. That includes a filter
the build script sets only under a property (`if (hasProperty("quick")) ...`), which Gradle cannot
tell from a permanent one: a run with the property drops the other tests from the map, as a tag
filter under a property does. A pattern is the build script's when it is set by the time every
build script and `afterEvaluate` has run; one added later, by an IDE's test launcher or a
`gradle.taskGraph.whenReady` hook, counts as given for the run, and a recording or observing run
under it keeps the records of every test it did not run. On JUnit 4 or TestNG off the
Platform, a filter in the build script leaves the map undated. A run that leaves tests out by tag
or engine (`includeTags`, `excludeTags`, `includeEngines`, `excludeEngines`), JUnit 4 category or
TestNG group does not speak for the whole suite either, but it does date the map: the tests it
left out drop out of the map, so the next selecting run runs them as not in it.

Separately from those, a test the map does not record as passing always runs, and a test the map
has never seen always runs.

### Files written into the source tree

A file the tests or the build write into the source tree outside the build directories counts as
a change by its content, tracked or not, ignored or not. A run that sees it changed runs
everything, and names it, one line per kind. Files under a directory git tracks nothing in are named
by the outermost such directory, as a glob with its file count (`docs-client/node_modules/** (62,444
files)`), the largest first; a file beside a tracked one is named as itself. Each line ends with the
globs to list in [`pathIgnore`](#paths-no-test-reads), and the condition under which that is
safe. No glob is offered for a directory that holds sources: a source file among the changed files,
or a source tree laid out as a source set's (`main/java`, `main/kotlin`) in it or one level below.
Listed, a later change to those sources would no longer count as one. Nor for a path under a source
set's directory or any `src` directory: generating it under the build directory instead stops the
full runs.

- **Changed during the last capture build** (`written-during-capture`): created, rewritten or
  deleted while the capture that dated the map ran, by its tests or its tasks. If a test writes it
  and no test, the writer included, ever reads it back, have the test write it into the project's
  build directory (`layout.buildDirectory`); for Derby's `derby.log`, set the
  `derby.stream.error.file` system property. If a test reads it back (a database, a golden file
  recorded when missing), or a build task writes it, leave it where it is: under the build
  directory its changes are never seen, as for any build output, and tests that hand data to each
  other through it are [order-dependent](#what-is-not-supported). Gitignoring it does not help,
  since ignored files count; deleting it before each run does not either, since the capture marks
  it again; nor does another directory such as `out/` or `tmp/`.
- **In CI**, a file the capture's tests create is in the change set of every fresh checkout that
  lacks it, so such a project runs everything on every pull request until the file moves.
- **Untracked in a source directory** (`generated-in-sources`): a file a build task generates into
  a source or resource directory, or one not yet added to git. Tests read the copy the build puts
  on the classpath, which is compared on its own (see [Generated files on the test
  classpath](#generated-files-on-the-test-classpath)). `pathIgnore` keeps it, as everything under a
  source directory; generating it under the build directory stops the full runs.
- **Untracked** (`untracked`): any other untracked or ignored file; it counts by content.

A file HEAD tracks gets no line: the run cannot tell a test's write from your edit. When git cannot
say which forcing paths it tracks, one line counts them and `yoriwakeExplain<Task>` lists a sample.

### Generated files on the test classpath

Every non-class file the build produced on a test task's runtime classpath counts by content: each
file of a resource or output directory under the root or a build directory, and each entry of one
of your own jars (never the jar whole, so a rebuild that only moves entry timestamps changes
nothing). A copy of a tracked text file git checks out with `\r\n` counts with its line endings
as `\n` ([Windows](#windows)). The capture records them just before its tests start, and which test JVM read each one
and when; a selecting run compares them at the same point. A file whose content changed runs the
tests that read it, from the first test in each test JVM that read it on, since a value read once
can be kept for later tests (`shares-jvm-with-change`); a read through `getResource`, a file
stream, or a jar read whole counts, by whatever name opened the file: a link, another letter
case, a short name, or a mount or drive alias of the project or of a directory above it. A read
the run cannot place counts as a read of every file. One no test read runs nothing more. The run
names them. A file that appeared or is gone, one outside the root project, a class file, and one the map records no
reads for (a map recorded by 0.2.0, a test JVM whose reads were not all observed) run everything,
naming it (`classpath-files-changed`). A jar or directory a walked jar's manifest `Class-Path`
names is on the test JVM's class path too, so it counts the same way, its class files included,
wherever it lies but in Gradle's module cache under the Gradle user home. A dependency jar or directory that moved runs
everything (`dependencies-changed`), naming it: one in Gradle's module cache by its path, which
names its content, one in Gradle's transform cache by its path, which names the transform's input,
parameters and implementation, and every other one by its content. A transform's entry written
again, as on a fresh machine or after Gradle's cache cleanup, may hold other bytes at the same
path, and they run nothing. A transformed jar of one of the build's own projects counts by its
content instead: a `normalization { runtimeClasspath { ignore(...) } }` rule keeps its path across
a change in a file the rule ignores. While Gradle keeps the old output, the tests read it, as
without the plugin; every test runs once Gradle writes it again. The limits: a transform
that reads something it does not declare (an environment variable, an `@Internal` parameter's
file) or whose declared input normalization leaves out something its output carries keeps its
path across that change, as Gradle's own up-to-date check does; so does such a project jar put on
the classpath as plain files (`files(view.files)`), for which Gradle reports no project; what a
transformed jar's manifest `Class-Path` names is not compared; and a transform whose input path differs between machines,
under Gradle's default absolute-path normalization, writes under another path there and runs
everything once. A file a dependency read by its content names
in its manifest `Class-Path`, such as a `lib/a.jar` beside a vendor jar, counts the same way, by its
content, whether it is there or not. Where such a dependency is reached through a symbolic link,
each name counts both from its path as given and from its real path, since which one the test JVM
opens depends on how it was started. Each name is read as the JDK's class loader
reads it, so a `lib/a[1].jar` counts too. A name the class loader takes for a file that cannot be told (a
malformed `%` escape, a file on another host) and a named directory holding a file that cannot be
read run everything on every run, and the files of a named directory count against the same
200,000 files as the build's own (`classpath-files-unrecorded` past them).

The JDK's class loader reads each of your jars' manifests itself, to open the jar and to define a
package from it, and keeps only what it acts on: `Class-Path`, `Multi-Release`,
`Automatic-Module-Name`, and the `Specification-*`, `Implementation-*` and `Sealed` attributes a
package reports. A change to one of those runs everything. Any other attribute, such as a
`Build-Time` or a bundle header, reaches a test only through a read of the manifest by code other
than that loader, and runs only the tests from such a read on.

Three ways of depending on such a file are not seen, and each ran everything before 0.3.0: a test
that only checks a changed file's size, a process the test hands the file's path to over a
socket, such as a container or a server, that reads it there, and a read through a mount or drive
alias of a directory inside the project rather than of the project itself. A file a test writes
into such a directory is not there when a fresh checkout's tests start; where the build directory
survives between runs, one a test rewrites with new content each run forces every selecting run,
so have the test write elsewhere in the build directory.

The test task's own `doFirst` actions run after that comparison: the plugin wires the task once
every build script has run, and `doFirst` prepends. So it looks again right before the test JVM
starts, from an action that runs after every other `doFirst`, and a file one of those actions wrote
onto the classpath runs everything, named, as `classpath-files-changed`. The map records the files
as they were before those actions, so a build whose action changes a file runs everything on every
selecting run; write the file in a task the test task depends on instead.

A build that writes the commit, a tag or the time into such a file therefore runs the tests that
read it on every selecting run where that value moved, a `git.properties` from
`gradle-git-properties` or a `Build-Revision` in your own jar's manifest, and everything when the
value sits in an attribute the class loader keeps, such as an `Implementation-Version` with a
commit. A test that reads the value early, or code that reads it for every test, makes that most
of the suite. To keep such builds narrowing, write those values only in release builds, for example
behind a property:

```kotlin
val release = providers.gradleProperty("release").isPresent
tasks.jar {
    if (release) manifest { attributes("Build-Date" to java.time.Instant.now().toString()) }
}
```

and apply `gradle-git-properties`, or its task, the same way. A test that asserts on such a value
then needs the release build to see it.

Where the value cannot be made stable, declare the file in `stampedFiles`, as `pathIgnore`'s globs
over the root-relative path of a file in an output directory or of an entry in one of your jars:

```kotlin
yoriwake {
    stampedFiles.addAll("**/META-INF/MANIFEST.MF", "build/resources/main/build-info.properties")
}
```

On Maven, the plugin's `<configuration>` takes `<stampedFiles><path>target/classes/META-INF/MANIFEST.MF</path></stampedFiles>`,
read as `<pathIgnore>` is. A declared file whose content changed is no change, even for a test the
map saw reading it, unlike a `pathIgnore` path: its readers are the whole cost. A declared file that
appeared, is gone or cannot be read, and an attribute the class loader keeps from a declared
manifest, still count as above. Every run that leaves one out names it, with its digest at capture
and now and how many tests read it then, which did not run for it. What a wrong declaration costs:
a test whose outcome depends on the value, such as one asserting the build time or the commit, is
skipped when only that file changed, until something else selects it or a full run comes.

A build that already tells Gradle such a change does not matter needs no `stampedFiles`: what its
`normalization { runtimeClasspath { ... } }` ignores, Gradle leaves out of the test task's
up-to-date check, and a selecting run leaves it out too, under the same conditions as a declared
file. That is a file `ignore(...)` names, as Gradle matches it within each classpath entry
(`metaInf { ignoreManifest() }` and `ignoreCompletely()` included), and a jar manifest whose
attributes, less those `metaInf { ignoreAttribute(...) }` names, are what they were at capture (a
map captured before 0.7.0 records no attributes, so such a manifest still counts until the next
capture). `properties { ignoreProperty(...) }` is not honoured: declare such a file in
`stampedFiles`. Gradle does not publish its normalization; yoriwake reads Gradle's internal state,
and where a Gradle version keeps it elsewhere the run says so and the change counts.

How often this cost a narrowed run before reads were recorded, measured at the 0.2.0 release on 31
open-source test tasks: in
three, JUnit 5, Resilience4j and OpenTelemetry Java, a jar manifest on the test classpath takes a
new `Build-Time` or new OSGi bundle headers on every build, so no selecting run narrowed even at
the commit the map was recorded at. A day of commits later, Kafka, Gradle, Iceberg, Micrometer and
Grails builds had also moved a commit id, a build date or an SBOM.

Measured again at 0.3.0 (`0326e9d`, 2026-10-20, one run each) on the same tasks, 29 with a result
at the commit the map was recorded at and 28 a day later, this rule ran everything on none of them.
At the recorded commit, Resilience4j narrowed, running 176 of its 234 tests. OpenTelemetry Java
narrowed but still ran all 262: 147 reached by the edit and 115 sharing a test JVM with it, and the
run cannot tell how many of those 115 the moved manifest added. JUnit 5 ran everything because its
map had no coverage for the edited file. A day later no task narrowed, and none ran everything for
this rule.

### Constants stamped on every build

Android's `BuildConfig`, and any generated class like it, can carry the build time or the commit as
a compile-time constant (`BUILD_TIME`, `GIT_COMMIT_HASH`). The compiler copies such a value into
every class that reads it, so those classes change on every build with no source change behind
them, and their tests run; when one is startup code, every test runs. Every selecting run names
such constants, whatever it then decides: the class, the fields whose value moved, and how many
other changed classes load one of the new values.

The fix that keeps every test honest is a fixed value for test builds: on Android a fixed
`buildConfigField` for the test variant, or a value the build takes from a property that CI keeps
the same on every build; the commit likewise. A build that holds the commit fixed between the capture and
the change sees no move at all.

Where the value cannot be fixed, declare the constants in `stampedConstants`, `<class>#<field>`
each, a Java `static final` constant or a Kotlin `const val` of the build's own classes:

```kotlin
yoriwake {
    stampedConstants.addAll("com.example.BuildConfig#BUILD_TIME", "com.example.BuildConfig#GIT_COMMIT_HASH")
}
```

On Maven, `<stampedConstants><constant>com.example.BuildConfig#BUILD_TIME</constant></stampedConstants>`.
The next capture records what each class digests to with constant values left out. From then on,
when every constant whose value moved since the capture is declared, a class whose source did not
change and whose only difference is the values of declared constants is no change: the holder, and
each class compiled from a source file of yours that copied the value. A value the compiler pushes
as a literal (a `boolean`, a `char`, an `int` between -32768 and 32767) is left out in its holder
only, and a value two constants share, in an annotation or in a `switch` still count. A declared
`String` value the compiler folded into a longer string (`"v ${BuildConfig.GIT_COMMIT_HASH}"` in
Kotlin, `"v " + BuildConfig.GIT_COMMIT_HASH` in Java) is left out there too, and the rest of that
string still counts; a map captured before this needs a capture to leave it out. A constant
elsewhere that copies a declared one (`const val APP_VERSION = BuildConfig.VERSION_NAME`) moved too,
so nothing is left out until it is declared as well; the run names it. An entry that names no such
field declares nothing, and the run says so.

Every run that leaves classes out names the constants, their value digests at capture and now, and
how many tests executed the classes it left out, which did not run for them. What a wrong
declaration costs: a test whose outcome depends on the value, such as an About screen asserting the
build time or an upgrade path keyed on a version code, is skipped when only that value changed,
until something else selects it or a full run comes. A version code is usually read by tests; a
build time or a commit rarely is.

### The environment fingerprint

A map says which tests a change reaches in the environment it was recorded in. On another JDK, or
with other system properties or another locale, a test can take other paths, so each recording
stores the test JVM's environment beside the map, and a selecting run whose environment differs
runs every test (`environment-changed`), names the first thing that differs (for a system property,
the others that differ too), and records the map again. A map with no fingerprint, as one recorded by 0.2.0, runs everything once
(`environment-unrecorded`). A map recorded with a fresh test JVM per test class is left as it is,
as on every other refusal: selecting runs run everything until a run without `-Pyoriwake.select`
records it again. Both are read from the test task as it starts, before its own
`doFirst` actions from the build script.

What it compares:

- the JDK the test task's launcher names, by runtime version and vendor (or, with no launcher
  metadata, the `executable` path), and the OS and architecture. These are stored as they are and
  named with both values: `jdk.version was 17.0.9+9 when the map was recorded and is 21.0.4+7 now`.
  The runtime version is compared by its feature, interim and update version (21.0.13): a
  vendor's rebuild or patch of the same release (`21.0.13+9` and `21.0.13.1+2`) keeps the map.
  A pre-release build (`26-ea`, `-internal`), and a version that does not parse as a runtime
  version (Java 8's), match only the same string;
- every system property the task passes to the test JVM, `-D` arguments, argument providers and
  JVM argument files (`@file`, read as the `java` launcher reads them) and the file
  `-XX:VMOptionsFile` names (read as the JVM reads it) included, Gradle's own
  (`file.encoding`, `user.language`, `user.country`, `user.variant`) included, yoriwake's
  excluded, as `sys:<name>`. A property given more than once is compared by every value; an
  argument file or VM options file that cannot be read when the run starts makes the environment
  differ;
- `TZ`, `LANG` and `LC_ALL`, and the environment variables `environmentInclude` lists, as
  `env:<name>`. A listed name is compared whether or not it is set.

On Maven the system properties are the `argLine`'s `-D` arguments, `<systemProperties>`, the
properties in the file `systemPropertiesFile` names (a file that exists and cannot be read makes the
environment differ; an absent one hands the test JVM nothing), `systemPropertyVariables`, and every
user property of the invocation (`-Dfeature=off`, `.mvn/maven.config`), which Surefire and
Failsafe hand the test JVM unless `promoteUserPropertiesToSystemProperties` is `false` (3.4.0 and
newer). A selecting run with a `-D` the recording run did not have, or with another value, runs
everything, naming the property: `-Dtest`, `-DskipITs` or an IDE's injected properties too. A
per-build value, such as the CI-friendly `revision` set to `1.0.$BUILD`, belongs in
`<systemPropertyIgnore>`. The variables are Maven's own environment and the execution's
`<environmentVariables>`.

Property and variable values are never stored, printed or logged: each is kept as a SHA-256 digest
salted with 32 random bytes the map's first recording created (`fingerprint-salt`). Before a value
is digested, the root project's directory, the Gradle user home and the user's home directory are
replaced by placeholders, so a checkout in another directory or on another runner is no change.
So is the build JVM's OS version (`os.version`), as a User-Agent string or a banner can carry it:
the OS is compared by name and architecture, not by version, so a runner with another kernel is no
change either. An OS version of only two numbers, such as Windows' `10.0`, stays compared, as it
could as well be a version of the build's own.

What it does not compare:

- environment variables nobody listed, even ones a test reads. `yoriwakeExplain<Task>` names the
  variables the tests read by name and are not compared, and says when a test read the whole
  environment, from the last recording;
- what the build sets in its own `doFirst` actions, which run after yoriwake's;
- JVM options other than `-D` (`-Xmx`, `--add-opens`, GC flags), and files on the classpath or in
  the JDK;
- a variable read only by a child process the tests start;
- the machine's own time zone and locale when `TZ`, `LANG` and `LC_ALL` are unset: two machines in
  different zones compare equal. Set `TZ`, or `-Duser.timezone` on the task, to compare it.

A property whose value changes on every build, such as a build number, makes every selecting run
run everything. The run says so, naming up to five more properties that differ and the setting:

```
... sys:build.number has another value than when the map was recorded (1 other system property
differs too: sys:git.commit; systemPropertyIgnore leaves out a property that differs between builds
or checkouts)
```

Leave them out with `systemPropertyIgnore`, by name or by a glob: a build extension that puts the
checkout's state into user properties, such as its commit or whether the tree is clean, needs one
such as `nisse.jgit.*`. The decision record lists what it left out as `fingerprint-ignored`:

```kotlin
yoriwake {
    systemPropertyIgnore.add("build.number")   // `*` matches any characters
    environmentInclude.add("DB_MODE")          // compared besides TZ, LANG and LC_ALL
}
```

List a variable only when tests behave differently by its value, and never one whose value differs
between the build that saves the map and the builds that restore it, such as `GITHUB_REF`: a pull
request's capture is never saved, so every pull request build would run everything. Never list a
secret. The salt travels with the map, so whoever restores the map can test guesses against a
listed variable's digest; under the CI recipes that includes a pull request's build. System
properties are compared without being listed, so a property that carries a secret (a password, a
token) is digested the same way: leave it out with `systemPropertyIgnore`, such as
`systemPropertyIgnore.add("*password*")`, before relying on a cache other builds restore.

## What coverage does not record

Coverage records what each test executed. Some tests depend on a class without executing it, and
these are the rules that keep them selected:

- **Annotations.** A framework's scan, condition, profile or qualifier, or an `@Aspect`'s pointcut,
  acts on a class through its annotations, and to read them it loads the class or opens its class
  file. The map holds both for every test, so a changed annotation runs the tests that executed,
  loaded or read the class, as any other change to it does. A scan can also find a class by
  listing a directory, which the map does not hold: a new class that carries an annotation runs
  everything (see [above](#when-it-refuses-to-select)).
- **Rewritten bytes.** A weaver, a generator or a post-processor can change a class without
  touching its source. Such a class selects every test that executed it; one no test executed
  forces a full run. One exception: a class whose only difference is where its synthetic methods
  sit, as the AspectJ weaver writes them in another order from build to build, is no change. That
  order is not visible to a test: HotSpot's reflection lists methods in the order the JVM first met
  their names, not by their place in the class file. A synthetic method that shares its name with
  another method (a bridge) keeps its place, since reflection lists same-named methods in
  class-file order. Any other difference counts: the order of the methods you wrote, of fields, or
  anything inside a synthetic method. A map recorded before 0.8.0 compares as before until the
  next recording.

  Anvil's `@MergeComponent` and `@MergeSubcomponent` can merge contributions in the order the build
  lists files on disk, and the Dagger components generated from them follow that order: fields,
  methods and numbered names move with it. On one machine the order holds from build to build;
  between machines whose file systems list files differently it does not, so a map recorded on one
  and read on another finds these classes changed and, when no test recorded them, runs every test.
  The run says so when a changed class is in `anvil.component`. Record the map on the machine, or
  the kind of machine with the same file system, that runs the selecting builds.
- **Code a JVM runs once, reflection, and file readers.** A static initialiser, or a context built
  once and cached, is credited to the first test that triggers it. A test that reflects on a class,
  or reads its class or source file (an architecture rule, a class-path scanner, a header check),
  executes none of it. So a changed class selects every test that ran at or after the point it was
  first loaded, executed, or had its class or source file read in the same test JVM
  (`shares-jvm-with-change`). Tests that ran before that point stay skipped. Code a JVM runs outside
  any test (before its first test, between two classes, at shutdown) runs every test of that JVM.
  - An archive a test opens with code other than the JDK's `ZipFile` (a `ZipInputStream` over the
    file, a scanner's own zip reader) counts as a read of every class file in it, and in every
    archive nested in it. An archive is known by its content, not its name: a `.zip`, `.war` or
    `.aar`, or a file with no extension, counts as a `.jar` does.
  - **This widens selection a lot when a suite runs in one JVM.** Discovery loads every test class,
    and often production classes with them, before the first test runs, so a change to any of those
    selects every test in that JVM. [Recording each test class in its own
    JVM](#recording-each-test-class-in-its-own-jvm), an opt-in for the runs that record the map,
    keeps the rule inside the class.
  - A class defined by a class loader of your own, or as a hidden class from your code, counts as
    touched when it is defined, because it can be a second copy of a class the JVM already has.
  - Whatever the agent could not observe in a JVM (a hook it could not install, a record cut short,
    a jar it could not list, a class defined from bytes whose name cannot be read) counts as every
    class touched from that point. So does a child process started from it: what the child reads
    or runs is out of the agent's sight, so every later test in that JVM runs after any change,
    unless it is a [reviewed child process](#reviewed-child-processes). So
    does native code loaded or reached from outside the JDK, unless it is a [reviewed native
    library](#native-libraries) loaded by its own class.
- **An edit to a test class.** Every test of an edited test class that the map knows runs, whatever
  its recorded coverage. A test class is exempt from the rule above when it declares a test
  method (JUnit Jupiter's `@Test`, `@RepeatedTest`, `@TestFactory`, `@TestTemplate` or
  `@ParameterizedTest`, JUnit 4's `@Test` or TestNG's `@Test`), the map holds tests of it, and no
  other class or resource of this build names it. An edit to it then selects its own tests and what
  coverage selects, plus every test at or after the first of its own tests in that JVM, since its
  code can hand its class to whatever runs later, and every test at or after the first time, after
  discovery, that something looked it up by name, defined a copy of it in another class loader, read
  its class or source file, or executed it from another test class. The tests before those points
  stay skipped. It falls back to the wider rule, so that every test in its JVM runs on an edit to
  it, when:
  - a test in that JVM ran on an engine other than JUnit Jupiter, JUnit Vintage, the JUnit Platform
    Suite, JUnit 4, TestNG, Spock, Kotest, ArchUnit or jqwik;
  - your own code ran in that JVM during discovery: a class or method orderer, a display-name
    generator, a post-discovery filter, a discovery or launcher session listener, a runner or engine
    that runs test code while it builds the tests. Discovery hands such code every test class;
  - a lookup hook could not be installed, or a native agent (`-agentlib`, `-agentpath`) is attached.

  From the point where a [reviewed native library](#native-libraries) is loaded, or something asks
  the JVM for every loaded class, every later test in that JVM runs on an edit to it.

## Native libraries

Native code can read any file, a class file or a jar included, without a call the agent can see.
So from the point where code outside the JDK loads a native library (`System.load`,
`System.loadLibrary`), or uses the foreign-function API (`Linker.nativeLinker`,
`SymbolLookup.libraryLookup`), every later test in that JVM runs after any change. The JDK's own
libraries do not count.

The exception is a library on the list below, loaded by the class listed with it. Its native
sources were read at the version shown, and every file it opens, maps or lists was traced to where
its path comes from; none can be a class file or a jar unless a test passes that path as data. A
listed library still counts as a lookup of every class, since it can find any class by name. An
entry matches on the loading class, or a class nested in it, and on the file name its own loader
gives the library, including the renamed copy it extracts to a temporary directory. The same file
loaded by any other class, a shaded copy, or a file renamed through the library's own override
property applies the wide rule. A file of the same name on `java.library.path` is taken to be the
library.

A load counts once the JDK has opened a library: judged by the file it resolved, not the name asked
for, so a class loader's `findLibrary` that returns another file is judged by that file. An attempt
that finds no file, as a library trying several names for its platform makes, is not a load. On
macOS 11 or later, where system libraries have no file on disk, the JDK skips that check and an
attempt is not a load only when opening it fails.

| Library | Loading class | Reviewed | What its native code opens |
|---|---|---|---|
| Netty epoll transport | `io.netty.util.internal.NativeLibraryUtil` | [4.2.18.Final](https://github.com/netty/netty/tree/netty-4.2.18.Final/transport-native-epoll/src/main/c) | `/proc/sys/net/ipv4/tcp_fastopen`; a file whose path is passed to `FileDescriptor.from`, opened write-only; otherwise only descriptors Java opened |
| Netty kqueue transport | `io.netty.util.internal.NativeLibraryUtil` | [4.2.18.Final](https://github.com/netty/netty/tree/netty-4.2.18.Final/transport-native-kqueue/src/main/c) | a file whose path is passed to `FileDescriptor.from`, opened write-only; otherwise only descriptors Java opened |
| Netty io_uring transport (conditional, below) | `io.netty.util.internal.NativeLibraryUtil` | [4.2.18.Final and 4.2.19.Final](https://github.com/netty/netty/tree/netty-4.2.19.Final/transport-native-io_uring/src/main/c) only | a probe file in the temporary directory, written and never read; as epoll otherwise; the kernel opens nothing for the operations Netty submits |
| Netty io_uring transport (incubator) | `io.netty.util.internal.NativeLibraryUtil` | [0.0.26.Final](https://github.com/netty/netty-incubator-transport-io_uring/tree/netty-incubator-transport-parent-io_uring-0.0.26.Final/transport-native-io_uring/src/main/c) | a probe file in the temporary directory, written and never read; as epoll otherwise |
| netty-tcnative BoringSSL build (conditional, below) | `io.netty.util.internal.NativeLibraryUtil` | [2.0.84.Final](https://github.com/netty/netty-tcnative/tree/netty-tcnative-parent-2.0.84.Final) only | certificate and key files a test names by path; `/dev/urandom` where `getrandom` is missing |
| Netty macOS DNS resolver | `io.netty.util.internal.NativeLibraryUtil` | [4.2.19.Final](https://github.com/netty/netty/tree/netty-4.2.19.Final/resolver-dns-native-macos/src/main/c) | nothing; it asks the system's DNS configuration service, which reads its fixed files in its own process |
| Conscrypt | `org.conscrypt.NativeLibraryUtil` | [2.7.0](https://github.com/google/conscrypt/tree/2.7.0/common/src/jni) | `/dev/urandom` where `getrandom` is missing; no path from Java |
| Amazon Corretto Crypto Provider | `com.amazon.corretto.crypto.provider.Loader` | [2.5.0](https://github.com/corretto/amazon-corretto-crypto-provider/tree/2.5.0/csrc) (AWS-LC v1.47.0) | `/dev/urandom` where `getrandom` is missing, and `/dev/sysgenid`; no path from Java, and no configuration file |
| snappy-java | `org.xerial.snappy.SnappyLoader` | [1.1.10.8](https://github.com/xerial/snappy-java/tree/v1.1.10.8/src/main/java/org/xerial/snappy) | nothing |
| zstd-jni | `com.github.luben.zstd.util.Native` | [1.5.7-20](https://github.com/luben/zstd-jni/tree/v1.5.7-20/src/main/native) | nothing |
| lz4-java (`at.yawk.lz4`, and `org.lz4` 1.8.0) | `net.jpountz.util.Native` | [1.12.0](https://github.com/yawkat/lz4-java/tree/v1.12.0/src/jni) | nothing |
| RocksDB | `org.rocksdb.NativeLibraryLoader` | [11.8.1](https://github.com/facebook/rocksdb/tree/v11.8.1/java/rocksjni) | the files of a database in the directories a test names, only by the names RocksDB itself writes; fixed `/proc` and `/sys` paths |
| Gradle native-platform (conditional, below) | `net.rubygrapefruit.platform.internal.NativeLibraryLoader` | [0.22-milestone-29 and -30](https://github.com/gradle/native-platform/tree/0.22-milestone-30/native-platform/src/main/cpp) only | nothing; it lists directories and reads file metadata and link text for paths a test names, and on Linux the mount table |
| Gradle file events | `org.gradle.fileevents.FileEvents` | [0.2.8](https://github.com/gradle/gradle-fileevents/tree/0.2.8/src/main/cpp) | nothing; it watches the directories a test names for changes |
| SQLite JDBC (conditional, below) | `org.sqlite.SQLiteJDBCLoader` | [3.53.4.0](https://github.com/xerial/sqlite-jdbc/tree/3.53.4.0/src/main/java/org/sqlite/core) only | the database files a test names and the journal, WAL and lock files SQLite names after them; random temporary files; `/dev/urandom` |
| Robolectric native runtime, SDK 34 and lower | `org.robolectric.nativeruntime.DefaultNativeRuntimeLoader` | [nativeruntime-dist-compat 1.0.18](https://android.googlesource.com/platform/superproject/+/c296012b54d9fe7c63f6059bd423f3169ef59c95) (AOSP, android12-hostruntime-dev branch) | the ICU data and hyphenation files its loader extracts; the database files a test names and the journal, WAL and lock files SQLite names after them; font files by a path from Java; ICU's own `.dat` and `.res` files in the directories `ICU_DATA`, `ICU_TIMEZONE_FILES_DIR` and, on Linux, the `ANDROID_*` roots name; `/etc/localtime` and `/usr/share/zoneinfo`. SQLite extension loading and ICU plugins are compiled out |
| Robolectric runtime from the android-all jar, SDK 36 (conditional, below) | `org.robolectric.nativeruntime.DefaultNativeRuntimeLoader` | [AOSP android-16.0.0_r1](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-16.0.0_r1/core/jni/platform/host/HostRuntime.cpp) (android-all `16-robolectric-13921718`, build `BLR2.250402.052`), for the classes Robolectric 4.16.1 registers | the ICU data and hyphenation files its loader extracts; the database files a test names and the journal, WAL and lock files SQLite names after them; font files and a shader cache file by a path from Java; ICU's own `.dat` and `.res` files in the directories `ICU_DATA`, `ICU_TIMEZONE_FILES_DIR` and the `ANDROID_*` roots name; `/etc/localtime` and `/usr/share/zoneinfo`. SQLite extension loading and ICU plugins are compiled out |

Notes on the list:

- `RocksDB.loadLibrary`, which RocksDB calls for itself, first tries to load the system's
  compression libraries by name (`snappy`, `z`, `bzip2`, `lz4`, `zstd`); an attempt that finds no
  file is no load. Found, one counts as reviewed only when RocksDB loads it at a version reviewed,
  read from the file the JDK resolved: zlib 1.2.11 and 1.3, snappy 1.1.8 and 1.1.10, lz4 1.9.3 and
  1.9.4, zstd 1.4.8 and 1.5.5 (Ubuntu 22.04 and 24.04), and Homebrew's zlib 1.3.2, snappy 1.3.1,
  lz4 1.10.0 and zstd 1.5.7. Any other version, macOS's own `libz.dylib`, whose name carries none,
  and bzip2 apply the wide rule.
- Netty's io_uring transport is listed on a condition. Its public API lets any caller hand the
  kernel an operation, a file open among them. Every operation reaches the ring through one Java
  method, `SubmissionQueue.enqueueSqe`, which the agent checks as it is entered: one of the 19
  operations Netty itself submits goes on, and any other, before the kernel sees it, touches every
  class from there. No operation that takes a path or gives a file a new name is among the 19. The
  entry counts only at the versions listed, read from the classes jar's own version file, and only
  when that method in the loading class's loader takes the check; otherwise the load applies the
  wide rule.
- From SDK 35 Robolectric's loader loads `libandroid_runtime` out of the android-all jar. Each
  SDK's jar ships a different build of that name, holding the natives of the whole framework, jar
  and APK readers among them; it binds those of the classes named in the system properties
  `core_native_classes` and `graphics_native_classes` when it loads. It is listed on a condition:
  the loaded file counts only when its SHA-256 is that of SDK 36's Linux x86_64 or macOS aarch64
  or x86_64 build, and every class both properties name is one Robolectric 4.16.1 names. Another
  SDK's build, a list naming any other class or a missing list, and on macOS a set `DYLD_`
  variable apply the wide rule.
- Reviewed and left off: netty-tcnative's OpenSSL build, which reads a configuration file and
  loads modules from paths the environment names; and JNA, which calls any native function.
- netty-tcnative's BoringSSL build is listed by what the file is, not its name, which its OpenSSL
  build shares: the loaded file counts only when its bytes equal the native resource of a jar on
  the loading class's class path whose Maven metadata names `netty-tcnative-boringssl-static`, and
  no other artifact of Netty's, at the version listed. A copy on `java.library.path` counts when
  it is byte for byte that resource. On macOS, a set `DYLD_` variable applies the wide rule, since
  it can load another library than the file compared.
- SQLite JDBC is listed on a condition. Once a connection enables extension loading (the
  `enable_load_extension` property, `SQLiteConfig.enableLoadExtension(true)`,
  `SQLiteDataSource.setLoadExtension(true)`, or a direct call), SQL can load any native library by
  name. Every one of those ends in the driver's native `NativeDB.enable_load_extension`, which the
  agent wraps as the class is defined, so a call that turns it on touches every class from there.
  The entry counts only at the exact version listed, read from the driver jar's own version file,
  and only when the JVM can wrap a native method and the driver's `NativeDB` in the loading class's
  loader takes the wrap; otherwise the load applies the wide rule. On Linux the driver runs `uname`
  to find its library unless `org.sqlite.lib.path` names its folder, and that child process runs
  every later test in the JVM anyway.
- Gradle's native-platform is listed on a condition. It reads no file's content, but two of its
  calls hide later reads from the agent: a symbolic link it creates gives a class file a name that
  no longer says so, and a working directory it changes makes relative paths resolve elsewhere than
  the agent records. Both end in natives of its own (`PosixFileFunctions.symlink`,
  `PosixProcessFunctions.setWorkingDirectory`), which the agent wraps as each class is defined, so
  either call touches every class from there. The entry counts only at the versions listed, told
  apart by the hash of their natives the jar carries, and only when both classes in the loading
  class's loader take the wrap; otherwise the load applies the wide rule. Its curses library is not
  listed.
- Only the Linux and macOS builds (`.so`, `.dylib`, `.jnilib`) were reviewed. A library's Windows
  build (`.dll`) is not on the list, so on Windows each of these applies the wide rule.

An entry covers the version reviewed. Each is reviewed again when its library ships a new major
version, and until then a later version counts as the one reviewed. To propose a library, open a
[native library proposal](https://github.com/zeuspizza/yoriwake/issues/new?template=native-library.yml):
it asks for its version, a link to its native sources at that tag, every file open, `mmap`,
directory scan and `dlopen` in them with where each path comes from, the file names its loader
gives the library, and the class that calls `System.load` or `System.loadLibrary`.

### Reviewed child processes

One child process is reviewed: Byte Buddy's attacher, which `ByteBuddyAgent` starts when the JDK
does not let a JVM attach to itself (its default), as Mockito's inline mock maker has it do. The
child only asks the JDK to load a Java agent into the test JVM; that agent's classes are then loaded
there, in the agent's sight. Such a child touches nothing. Every other child process applies the
wide rule, and so does the attacher unless all of these hold:

- it was started by `net.bytebuddy.agent.ByteBuddyAgent` or a class nested in it;
- the version in `META-INF/maven/net.bytebuddy/byte-buddy-agent/pom.properties`, at the root of
  that class's jar, is one reviewed: every release from 1.14.0 to 1.18.17. A class defined with no
  code source, as Robolectric's sandbox defines the classes it takes over, has as its jar the one
  whose entry for that class, as its class loader finds it, holds exactly the bytes it was defined
  from;
- its command is the one those releases build: the test JVM's own `java`, the attacher's dump
  property, a class path of Byte Buddy's jar or its temporary copy of the attacher, main class
  `net.bytebuddy.agent.Attacher`, the JDK's attach API, the test JVM's own process id, Byte Buddy's
  jar or its temporary agent jar as the agent, and a Java agent rather than a native one;
- none of `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` and `_JAVA_OPTIONS` is set in the test JVM's
  environment, which the child inherits.

A JVM started with `-Djdk.attach.allowAttachSelf=true` starts no attacher, but attaching loads the
JDK's attach library, which is not a reviewed native library, so it applies the wide rule all the
same.

## Your JaCoCo report

- **A run yoriwake instruments** leaves the test task's JaCoCo destination file holding what the
  run executed, as it would without yoriwake. The agent takes JaCoCo's data and resets it around
  every test, so after the tests yoriwake appends each test's record to what JaCoCo wrote. A run
  whose tests failed has its file completed before the project's JaCoCo report and verification
  tasks run. JaCoCo's Sessions page then lists one session per test, and the file is about as
  large as the run's own records under `.gradle/yoriwake`: it grows with tests times instrumented
  classes, and it is part of the test task's build cache entry.
- **A run yoriwake does not instrument** leaves no execution file: Gradle removes the previous
  run's, so `jacocoTestReport` and `jacocoTestCoverageVerification` are skipped for want of data.
  A skipped verification has checked nothing. These runs are:
  - selecting runs that narrow;
  - selecting runs that run everything while the map already covers the commit;
  - selecting runs that run everything over a map recorded with a test JVM per class;
  - runs declined over in-JVM parallelism.
- **A job whose coverage report matters** runs without `-Pyoriwake.select`. It records, so it
  reports everything it ran.
- **A test JVM newer than Gradle's default JaCoCo** (see [New JDKs](#new-jdks)) gets the plugin's
  bundled JaCoCo agent. `jacocoTestReport` keeps `jacoco.toolVersion` and reads that agent's
  execution file as it reads its own.

## Kover

Tested with Kover 0.9.8 on Gradle 8.14 and 9.8.0.

- **Kover's default agent** runs beside yoriwake. Each test's captured classes and the JaCoCo
  report are the same as without Kover, and Kover's report is the same as with
  `-Pyoriwake.disabled`. Applying Kover first does not change what each test captures.
- **On a narrowed run** Kover's agent still runs, over the selected tests only. `koverXmlReport`
  covers only those tests, and `koverVerify` can fail a rule the full suite meets. Run Kover's
  reports and verification in the job that records, without `-Pyoriwake.select`.
- **Kover's JaCoCo mode (`useJacoco()`)** adds a second JaCoCo agent. Beside Gradle's `jacoco`
  plugin the test JVM fails at start (`duplicate class definition for java.lang.$JaCoCo`), with or
  without yoriwake. Where it does run, with Gradle's JaCoCo switched off on the test task or not
  applied, yoriwake has no JaCoCo to capture through: it captures and selects nothing for that
  task, and Kover's report is whole.

## Requirements

- **The [supported matrix](#supported-matrix):** the Gradle versions, daemon and test-JVM JDKs,
  operating systems and test engines a release was tested on.
- **`git` on the daemon's `PATH`.** A git that cannot be started is a change set that cannot be
  computed, so every selecting run is a full run and says so.
- **A [supported host](#supported-hosts) plugin** on the project whose tests are selected.

### Supported matrix

A release supports what its functional suite ran, green, on the release's gate commit, and again
on the candidate when its build files or dependency versions changed after it. Each cell is one job of `.github/workflows/matrix.yml`: an operating system, a Gradle version
and the JDK Gradle's daemon runs on, written `<os>/<gradle>/<jdk>` below. Each row names the cells
that ran it and the tests that prove it, and a check on every pull request keeps the table and the
cells in step.

| Axis | Value | Cells | Proved by |
|---|---|---|---|
| Gradle | 8.14 | `*/8.14/*` | `MatrixCellIdentityTest` |
| Gradle | 9.8.0 | `*/9.8.0/*` | `MatrixCellIdentityTest` |
| Daemon JDK | 21 | `*/*/21` | `MatrixCellIdentityTest` |
| Daemon JDK | 25, on Gradle 9.8.0 | `*/9.8.0/25` | `MatrixCellIdentityTest` |
| Test JVM JDK | 11 | all | `TestJvmRangeFunctionalTest.test JVM on JDK 11` |
| Test JVM JDK | 17 | all | `TestJvmRangeFunctionalTest.test JVM on JDK 17` |
| Test JVM JDK | 21 | all | `TestJvmRangeFunctionalTest.test JVM on JDK 21` |
| Test JVM JDK | 25, on Gradle 9.8.0 | `*/9.8.0/*` | `TestJvmRangeFunctionalTest.test JVM on JDK 25` |
| OS | Linux | `linux/*/*` | `SelectionFunctionalTest` |
| OS | macOS | `macos/*/*` | `SelectionFunctionalTest` |
| OS | Windows | `windows/*/*` | `SelectionFunctionalTest` |
| Engine | JUnit Jupiter 5.11.4, narrowed | all | `SelectionFunctionalTest.a change selects only the tests that reach it` |
| Engine | JUnit Jupiter 6.1.3, narrowed | all | `EngineSupportTest.a Jupiter suite on JUnit 6 is captured and selected` |
| Engine | JUnit 4.13.2 on the vintage engine 5.11.4, narrowed | all | `EngineSupportTest.a JUnit 4 suite on the vintage engine is captured and selected` |
| Engine | Spock 2.3-groovy-4.0, narrowed | all | `EngineSupportTest.a Spock specification is captured and selected` |
| Host | `java` | all | `SelectionFunctionalTest` |

The same run captures a map on Linux and selects against it on Linux, and shows that a map from
another operating system is refused: one from Linux on macOS, and one from macOS on Linux, each run
everything as `environment-changed` ([The environment fingerprint](#the-environment-fingerprint)).

- **Gradle.** 8.14 is the plugin's compile floor; 9.8.0 is the newest version run. Versions between
  them are not run. A newer Gradle is untested, not declined: the plugin keeps running there.
  Below 8.14, on a JDK 21 daemon, the plugin declines: every run is a full run, and the audit
  reports `gradle-too-old`. On an older daemon JDK the plugin does not resolve at all: its metadata
  asks for JVM 21, so the build fails. Gradle before 8.5 cannot run on JDK 21 (Gradle's
  compatibility matrix), so it always takes this path.
- **Daemon JDK.** The plugin's classes are compiled for Java 21, so 21 is the floor.
- **Test JVM JDK.** The agent is compiled with `release = 11`, so 11 is the floor. A test JVM on 25
  is tested with Gradle 9.8.0 only: Gradle runs Java 25 toolchains from 9.1.
- **Not in the table, so not tested on a release:** Android hosts (below), and Kotlin Multiplatform
  until a release's matrix run has run its functional test; Kotest and TestNG, which the suite runs
  in every cell but which are captured and always run in full rather than narrowed, and plain
  JUnit 4, which with `narrowPlainRunners` narrows only by whole class
  ([JUnit 4 and the vintage engine](#junit-4-and-the-vintage-engine), [Kotlin](#kotlin)).
- **[Maven](#maven).** Not a cell of `matrix.yml`: a release runs the Maven plugin's own functional
  suite (`:maven:functionalTest`) on the candidate, on the JDK and operating system that build runs
  on. It attaches on Maven 3.9.0, 3.9.16, 3.10.0 and 4.0.0-rc-7, and captures and selects on
  3.9.16, with Surefire and Failsafe 3.5.6 and JUnit Jupiter 5.11.4; capture also runs on
  4.0.0-rc-7. Outside that suite a Maven pre-release is declined.

### New JDKs

Three readers parse class files whose version each new JDK raises, and each has a ceiling:

| Reader | Reads | Ceiling in this release | Above it |
|---|---|---|---|
| The plugin's ASM | the task's own compiled classes, for digests, constants, annotations and inline bodies | Java 27 | `class-file-unsupported` |
| The JaCoCo that recorded the map, and the one capturing this run | the same classes, to instrument them | the newest Java its release notes officially support; experimental support does not count | `class-file-unsupported` |
| The agent's ASM | the test JVM's own JDK classes, to see what tests read | Java 27 | `test-jvm-unsupported` |

A selecting run checks both before anything else that reads the classes, from each class file's
header, so it holds whatever the map records. It runs every test, names the first class at the
newest version (or the test JVM's Java version), each reader it is above, and what lifts it:

- **`class-file-unsupported`**, from the plugin's ASM: a newer yoriwake. From JaCoCo: a
  `jacoco.toolVersion` that officially supports that Java; when the map was recorded by an older
  JaCoCo than this run's, a recording run. The map keeps the oldest JaCoCo that recorded any of its
  records; a map from before it did is taken as recorded by `jacoco.toolVersion`. A JaCoCo newer
  than any yoriwake knows is held to the newest one it does, and an older or unreadable one to the
  oldest; the run says so in one line. A build that swaps the JaCoCo agent artifact is judged by the
  `toolVersion` it sets. A multi-release jar entry counts only where the test JVM would load it.
- **`test-jvm-unsupported`**: a newer yoriwake, or a test toolchain of an older Java. When Gradle
  cannot report the test JVM's version (an `executable` it cannot probe), the agent checks the JVM
  it runs in: the run is a full run of that kind, and a recording run marks every class touched.

A recording run in either situation records as usual and prints one line saying selecting runs will
run every test, and why. `yoriwakeAudit<Task>` reports both as blockers.

Gradle 8.14 defaults to JaCoCo 0.8.13 (Java 24) and Gradle 9.8.0 to 0.8.15 (Java 26). When a
project leaves `jacoco.toolVersion` at the running Gradle's default and declares no JaCoCo agent of
its own, and a test task yoriwake instruments runs on a Java newer than that default officially
supports, the plugin attaches its bundled JaCoCo 0.8.15 agent to the project's test tasks instead,
when that one supports the Java, and each run says so in one line. A map recorded before then
runs every test until the next recording run. A `toolVersion` the build sets is never replaced (one equal to
Gradle's default reads as left alone), and the report tasks keep it. On Maven the
jacoco-maven-plugin `<version>` is always the agent.

### Supported hosts

The plugin attaches to a project that applies one of these:

- `java`, and the plugins that apply it, such as `java-library` and `org.jetbrains.kotlin.jvm`;
- `com.android.application`, `com.android.library`, `com.android.test` or
  `com.android.dynamic-feature`, for their unit-test tasks (Robolectric suites: [Android and
  Robolectric](#android-and-robolectric));
- `org.jetbrains.kotlin.multiplatform`, for a module with a JVM target: a `src/jvmMain` or
  `src/jvmTest` directory beside at least one `<target>Main` source directory.

Kotlin Multiplatform is tested with the Kotlin Gradle plugin 2.1.20 on Gradle 8.14 and 9.8.0
(`MultiplatformFunctionalTest`), with the plugin applied and through the init script. The plugin
reads a multiplatform module by that directory layout, not through the Kotlin plugin's model:

- **Narrowed:** a module with `jvm()`. A change in `commonMain` or `jvmMain` runs the JVM tests that
  ran it; an edited `commonTest` class in a package the module's main code uses runs (one in a
  package of its own is a change no class answers to, and runs everything); a module, multiplatform
  or `java`, that depends on it runs its own tests that ran the change. A changed `expect` default
  runs its callers through the `actual`'s class, whose bytes changed. A platform-suffixed file such
  as `Platform.jvm.kt` is read as the class it compiles to, `Platform_jvmKt`. A changed `inline`
  function in a file that declares nothing but `inline` functions runs the tests of the classes
  that inlined it ([Kotlin](#kotlin)), as long as no test ran the file's own class, the class was
  instrumented, and a loaded-class union, where there is one, does not hold it. A change in a
  module with no JVM target, or in a module the plugin declines, leaves out the tests of every
  task that does not reach that module.
- **Runs everything:** a changed `const val`; a changed `inline` function whose file declares
  nothing a test runs but something besides `inline` functions, or that no class inlined, since its
  own class has no coverage; a change in a non-JVM source set (`jsMain`, `nativeMain`) of a module
  the task tests.
- **Declined** (`kotlin-multiplatform`): a JVM target with its own name, such as `jvm("desktop")`,
  whose sources are not under a `jvm*` directory.
- **Not covered:** `withJava()` on a Kotlin Gradle plugin before 2.1.20, where the module also
  applies `java`, its own packages leave the scope, and every change runs everything; source
  directories moved out of `src/<set>/kotlin`, or JVM sources in an intermediate source set, which
  are not in the functional test; `androidTarget()` beside `jvm()`, where `jvmTest` narrows with the
  plugin applied and the Android unit tests always run in full, but through the init script with
  the configuration cache on the build currently fails. Native, JS and Wasm test tasks are not
  `Test` tasks and always run in full.

On any other project with test tasks it declines by name. Nothing is captured or selected there,
every run is a full run, the console says `[yoriwake] <project> declined, <token>: ...`, as every
Gradle decline line does, and `yoriwakeAudit<Task>` reports one of these as a blocker:

| Token | Meaning |
|---|---|
| `no-host-plugin` | The project has test tasks but applies none of the plugins above. Apply `java` or an Android plugin to the project whose tests you want selected. |
| `kotlin-multiplatform` | A Kotlin Multiplatform module whose JVM target the plugin cannot see, or cannot scope from its own source directories. |

### Android and Robolectric

**Supported with limits**, on Gradle only. Robolectric tests are captured with the class each test
runs inside Robolectric's sandbox, and selection on the JUnit Platform narrows them. A change runs
the tests that ran it, and the tests after its first use in the same JVM, as on any JVM; no failure
was missed. Measured on `samples/demo-robolectric` (AGP 8.13.2, Gradle 8.14, Robolectric 4.16.1,
SDKs 34 and 36, JDK 21, vintage 5.13.4) and on three apps' unit tests:

- **The path that narrows is the vintage engine** ([The vintage engine](#the-vintage-engine)): on
  the sample a `NoteStore` change ran 4 of 9 tests and a `Pricing` change 3 of 9, and
  duckduckgo-android's ran 186-4,525 of 6,349. On those rows 14 failures were induced in
  Robolectric tests that could have been skipped (4 on the sample, 10 in duckduckgo-android's
  `AndroidJUnit4` classes); none was missed. bitwarden-android narrowed too, but the failures on its
  narrowed rows were in its JUnit Jupiter tests.
- **JUnit 4's own runner does not narrow them.** Without `narrowPlainRunners` the task runs every test
  (`not-on-junit-platform`). With `narrowPlainRunners` a `RobolectricTestRunner` or
  `AndroidJUnit4` class runs whole (`junit4-runner`), so only plain JUnit 4 classes can be left
  out.
- **Vintage 5.12 and older fail discovery** of a whole suite whose test sources hold a helper class
  (not a test) naming a framework type `android.jar` hides, such as `android.app.IActivityManager`:
  discovery reads each class outside the sandbox, where that type does not exist. Vintage 5.13.4
  skips such a helper and runs the suite.
- **A native library of the app's own** that is not on [the reviewed list](#native-libraries)
  runs every later test of its JVM: anki-android loads one in every test JVM, and none of its 16
  rows narrowed. Robolectric's own native runtime (native SQLite, native and legacy graphics) is
  reviewed: on the sample it widened no change to a production class.
- **Each SDK a test runs on is its own record:** `@Config(sdk = [34, 36])` records the method once
  per SDK, both naming the classes they ran.
- **Not checked:** another major version of Robolectric; AGP 9; a change that skips a per-SDK or
  `Activity` test on the sample (their classes are first used by its first test, so every such
  change ran all 9); attribution of the sample's `MainActivity`, which no mutation made fail.

### Windows

The functional suite runs on Windows in every cell of the matrix above, for each release, and the
unit suites on every pull request, from a checkout with Windows line endings. A map is per
operating system: one recorded on Linux or macOS makes a selecting run on Windows run every test
as `environment-changed`, and the reverse, so a CI job that tests on several keeps one map per
operating system, with the OS in its cache key.
Three things differ:

- **Paths longer than 260 characters.** Git for Windows lists them only with long paths enabled
  (`git config core.longpaths true`). Without it, git fails on such a checkout, the change set
  cannot be computed, and every selecting run is a full run that says so.
- **Line endings, when a map or a selection record moves between Windows machines.** Under
  `core.autocrlf`, Git for Windows' default, text files check out with `\r\n`, and resources
  copied onto the test classpath keep it. A copy of a tracked text file that git converts compares
  by its content with line endings aside, as git's own diff does, so a map or a
  [selection record](#running-what-a-selection-skipped) crosses a developer's `autocrlf` checkout
  and a CI runner's without it. A generated file, a binary one, and one `.gitattributes` pins
  (`eol=lf`, `-text`, `binary`) still compare by their bytes: one that differs only in its line
  endings runs every test, as `classpath-files-changed`. A test that asserts a text resource's exact
  bytes can pass in one checkout and fail in the other, and selection does not see that; pin such a
  file with `eol=` in `.gitattributes` so every checkout writes it alike.
- **Native libraries.** No Windows build is on the [reviewed list](#native-libraries), so on
  Windows every native library applies the wide rule.

## What is not supported

- **Known in 0.6.0 to 0.10.0, not fixed yet.** It can leave out a test that should run. Until it is,
  pin the tests concerned with `alwaysRun`.
  - A file of another module that only a resource of the tested module names, when that resource is
    written in an encoding that does not keep ASCII bytes as they are and is not UTF-16, or is
    compressed: the name is not found, and an edit to the file is dropped when nothing else keeps it.
- **Known in 0.10.0, not fixed yet: the doctor's measured set does not count possible misses.** A
  setting joins the set the doctor recommends from a replay when it missed none of the failures the
  replayed commits caused ("0 of m"). A possible miss, a test the setting left out that failed only
  inside the suite and passes alone (an [order-dependent](#what-is-not-supported) failure), does not
  keep it out. Before taking the set, read the possible misses in the replay's `settings.md`.
- **Known in 0.10.0, not fixed yet: Kotlin's live daemon session file.** Kotlin's compiler daemon
  writes `.kotlin/sessions/*.salive` while a build runs. Where `.gitignore` does not cover
  `.kotlin/`, that file is untracked, and a selecting run counts it as a changed path no map covers
  and runs every test (`unmappable-paths`); the trial reads it as a change it made and fails. Add
  `.kotlin/` to `.gitignore`, as Kotlin's project templates do.
- **Large multi-project builds with many untracked or ignored files, at execution.** While
  configuring, a selecting run lists the working tree once per build. Every `Test` task that a
  selecting or recording run then executes lists it again with git, ignored files included, so it
  never selects on, or records against, a tree an earlier task changed. That costs what `git
  ls-files --others` costs on the tree, once per executing task: up to about 9 seconds on
  spring-boot (about 265,000 untracked and ignored files, most of them TestKit output under
  `buildSrc/build`; measured 2026-10-03 with this release). Across all 527 of its test tasks that
  comes to over an hour (computed, not measured). Builds with few test tasks or a clean tree are
  unaffected.
- **Order-dependent tests.** Selection removes tests, so it changes what ran before what. Coverage
  cannot see that dependency. Pin the ones you know about: `@Tag("yoriwake-always-run")`,
  `yoriwake { alwaysRun.add("com.acme.FlakyTest") }`, or `-Pyoriwake.alwaysRun=<glob>`. A pin only
  ever adds tests, and a pattern that matches nothing is reported.
- **State kept outside the test JVM.** A server, a database, the network, or a file one test JVM
  writes and a later one reads. The agent sees only its own JVM, and a socket or a database
  connection says nothing about which classes the other side depends on; forcing on them would run
  most integration suites in full every time. A child process started from a test JVM is the one
  case it can see begin, so every later test in that JVM runs after any change; a class only that
  child runs counts as one no test JVM recorded, which runs every test. A changed class that no
  test JVM loaded otherwise selects nothing ([When it refuses to select](#when-it-refuses-to-select)),
  so a class only an outside process runs, from the build's output rather than through a test JVM,
  is not protected by a full run:
  - A server the build starts before the tests (a task the `Test` task depends on, an async `exec`
    or `spring-boot:start` in Maven's `pre-integration-test`), or a container run from an image the
    build made from the project (a `docker build` in an `Exec` task, Jib, `bootBuildImage`). A
    test that only talks to it is skipped when the change reaches only the classes it runs, over a
    Unix socket or TCP alike: Testcontainers' connection to Docker records nothing. On Maven,
    Failsafe keeps no loaded-class union, so such a change runs every integration test unless
    another one executes the class in its own JVM.
  - Declare that dependency on the tests that drive such a server or container: `@Tag("yoriwake-depends-on:src/main/**")`
    (a glob over the server's sources; a leading `/` for another module's) selects them when such a
    path changes, on Gradle and Maven. `dependsOn("integrationTest", "src/main/**")` (on Maven,
    `<entry>integration-test=src/main/**</entry>`) runs the whole task or execution in full on such
    a change, so it suits one that holds only such tests.
    `alwaysRun` runs them every time.
  - A container image the test builds itself from the project's jar (Testcontainers'
    `ImageFromDockerfile().withFileFromPath(...)`) is different: the test JVM reads the jar, which
    counts as a read of each class file in it, under `BOOT-INF/classes/` or `WEB-INF/classes/`
    too, so a change to one selects that test and the later ones of its JVM.
- **What the agent cannot observe.** The rules in [what coverage does not
  record](#what-coverage-does-not-record) rest on what the agent sees in the test JVM: every class
  a class loader defines and every hidden class your code defines, every file open, copy or link
  through `FileInputStream`, `RandomAccessFile`, `ZipFile` and the default file-system provider
  (which `Files`, `FileChannel` and a direct provider call all reach), every lookup by name through
  a public API, every child process, and every native library load and use of the foreign-function
  API. A library load, a class definition or a foreign-function call counts as the JDK's own only
  when the class making it is one the runtime image holds in a `java.*` or `jdk.*` module. A class
  on `-Xbootclasspath/a`, in a `Boot-Class-Path` agent jar, or appended through
  `appendToBootstrapClassLoaderSearch` (as Mockito's inline mock maker does) is yours, and what it
  does is recorded. A test JVM that patches a JDK module (`--patch-module`) or upgrades one
  (`--upgrade-module-path`), or whose own arguments cannot be read, counts every class touched from
  its start, so it narrows nothing: code inside a JDK module calls that module's internals without
  a call the agent can see. A test is skipped, when nothing else selects it, if it depends on a
  changed class only through:
  - a [reviewed native library](#native-libraries) given the path of a class file or jar as data,
    such as a database file or directory a test names. The review found no other way for one to
    read a class file;
  - a call, made by reflection with `setAccessible`, to the renamed native method the agent leaves
    behind when it wraps [SQLite JDBC's](#native-libraries) `enable_load_extension`. The renamed
    method is private and synthetic, so no lookup of public methods reaches it by accident;
  - an operation written into [Netty's io_uring](#native-libraries) ring without its
    `SubmissionQueue.enqueueSqe`, by reflection into Netty's package-private classes;
  - the JDK's class-loading or library-loading internals called by reflection (a native lookup
    such as `Class.forName0`, a class loader's protected `loadClass(String, boolean)`, or
    `ClassLoader.loadLibrary`), which needs `java.base` opened to your code. A class your code
    defines into a JDK package that way reaches them with no further flag, and one it defines under
    the exact name of a JDK class not yet loaded counts as that JDK class. No public entry point is
    on that path, a native method cannot be wrapped once its class is loaded, and code generators
    reflect into class loaders routinely to define classes, so forcing on such reflection would
    widen ordinary suites;
  - a class inside a dependency jar that names one of your test classes. The JVM resolves such a
    reference without a call the agent can see, and the check that nothing else names a test class
    searches this build's own classes and jars and every resource, not the classes of dependencies;
  - an edited test class nothing else names, through code that is handed the class without a lookup
    before the class's first test, but is not your build's own code run during discovery: a class
    orderer or listener from a dependency jar, or a test execution listener whose plan-start
    callback runs after yoriwake's own;
  - a class or source file's size, time or existence, asked without opening the file
    (`Files.size`, `File.length`, `Files.exists`), such as a test that keeps a class file under a
    byte budget. The agent sees a file opened, not its attributes read; a test that also opens or
    loads the class is seen.
- **Another module's source a test finds without holding its path.** A Java or Kotlin source of a
  module the test task does not reach counts only when one of the task's classes holds a path to
  it of two or more segments. A module the test task hands a path into, or depends on a task of,
  is reached. A test that joins single names (`Path.of("..", "beta", "src", ...)`)
  or walks the tree to the file is skipped when nothing else selects it. So is one that holds a
  middle part of the path, which neither starts at the module's name nor ends in the file's name
  (`src/main/java/dev/beta`), and joins the rest. Write the path from the module, or from `src` to
  the file's name, as one string, or pin the test. The same holds for a class source of a module the
  task does reach whose compiled classes no classpath entry carries, such as that module's test
  class, for that module's build script
  and other files under `src/`, and for a test handed the repository root, or a directory above
  it, that walks to one of them. So does a convention plugin, already applied and unchanged, that
  configures the test from a value the module's build script sets, a script of the tested module,
  one above it or the root that reads every project without naming one
  (`subprojects.map { it.version }`), and a `buildSrc` or `build-logic` class that reads the
  module's file. A `dependsOn` entry, or a test's
  `yoriwake-depends-on:` tag, naming the path keeps such a test running.
- **Build output a test reads by path.** A file under a build directory that is not on the test
  runtime classpath, such as a fixture under `build/` a test opens with `File`, is build state and
  never a change, so one generated from git state, the clock or the environment can change while
  every tracked source stays the same. A test that asserts on its content is skipped when nothing
  else selects it. Pin such tests, or put the file on the test classpath, where it [counts by
  content](#generated-files-on-the-test-classpath).
- **Build steps that write into the working tree.** A file outside the build directories that a
  build step writes during a capture, such as a generator writing into `src/`, was touched while the
  tests ran, so it counts as changed on every selecting run until a capture in which nothing writes
  it, and the tests that reach it always run. A file whose only change is its ctime, such as a
  POM Maven 4 hard-links into its project-local repository, counts by its content.
- **A nested JUnit launcher the agent cannot tell apart.** A launcher a test starts from the test
  class path itself, not from a class loader of its own, is recognised as nested because the outer
  test plan is still executing, which the agent learns through its JUnit Platform listener. With
  listeners switched off (`junit.platform.execution.listeners.deactivate`), or for a launcher
  created while the outer launcher is still discovering tests, it is filtered like the outer one:
  it can deselect tests the map holds, and its decisions are written beside the outer launcher's.
  A launcher running on agent classes another class loader defined is never filtered.
- **Gradle older than 8.14.** API the plugin reads is missing there, and reading around the gap
  could skip a test that should run. On a JDK 21 daemon the plugin declines: every run is a full
  run, and the audit reports `gradle-too-old`. On an older daemon JDK Gradle cannot resolve the
  plugin, because its metadata asks for JVM 21: the build fails loudly rather than running in full.
- **Gradle Isolated Projects.** The instrumentation scope is derived by reading every project in the
  build, which Isolated Projects forbids. The plugin detects it and declines: every run is a full
  run, and the audit reports `isolated-projects`.
- **In-JVM parallelism** (JUnit Jupiter's parallel mode, TestNG `parallel` / `threadCount`).
  Interleaved tests in one JVM share one coverage agent and cannot be told apart. The task runs in
  full, nothing is captured, the map is left as it was, and the audit reports `in-jvm-parallelism`.
  Parallel forks (`maxParallelForks`) are fine. It is detected from the test task's system
  properties and JVM arguments, `junit-platform.properties` on the test runtime classpath, and the
  TestNG options. The test JVM checks again before it records: when the JUnit Platform's
  configuration still has Jupiter's or Vintage's parallel switch on, or `testng.parallel` set (by a
  task action, a JVM argument provider or `JAVA_TOOL_OPTIONS`), it records nothing and the map is
  left as it was. Parallelism switched on where the Platform's configuration does not show it, such
  as a JUnit `@Suite`'s configuration parameters or Spock's and Kotest's own settings, is not
  detected: tests that overlap in one JVM are recorded as unknown and always run. A JUnit Platform
  suite can still be selected on by
  [recording it one test at a time](#recording-a-parallel-suite-one-test-at-a-time).
- **Two builds at once in one project.** Two builds running the same test task at the same time
  share one change-set file, so one build's test JVM can read the change set the other wrote.
- **A working directory the complement stamp does not see.** The record's stamp does not include
  the test task's `workingDir`, so a [complement run](#running-what-a-selection-skipped) whose task
  differs from the selecting run's only there uses its record.
- **Develocity Test Distribution and Predictive Test Selection.** A test task on which either is
  enabled when it runs, through the `develocity` task extension (Develocity 3.17+), the
  `distribution` or `predictiveSelection` extensions of the Gradle Enterprise plugin, or
  `-Dpts.enabled=true`, is declined: yoriwake neither selects nor records there, its agent is not
  attached, none of its paths reach the test JVM, the host's JaCoCo stays switched on, and the map is
  left exactly as it was. The JaCoCo scope yoriwake sets at configuration (its includes when the
  host sets none, classes with no code-source location, the excluded reflection class loaders)
  still applies, as on a task it declines for any other reason. Test Distribution may run the tests on other machines, and
  even run locally it records only part of the suite's coverage; Predictive Test Selection leaves
  out tests yoriwake would keep. The console names the feature and the setting that turns it off
  for the task, and the audit reports `develocity-test-distribution`, `develocity-test-selection`,
  or `develocity-undetermined` when the extension is there but its switches cannot be read. Checked
  against the Develocity plugin 4.6.0, 3.17 and Gradle Enterprise 3.19.2 and 3.16.2 on 2026-10-06,
  with Test Distribution run locally; what a remote Test Distribution agent does with the agent jar
  on the classpath is not yet investigated. To use yoriwake on such a task, turn the feature off
  for it; how the two could compose is not yet investigated.
- **Plain TestNG selection.** Captured, never narrowed. Plain JUnit 4 narrows by whole class with
  `narrowPlainRunners`; see the next section.
- **Changes coverage cannot see.** Resources, build scripts and version catalogs force a full run by
  design.
- **Tests that commit, check out or stash.** A capture during which HEAD or its reflog moves is not
  kept, so a suite whose tests do that in the project's own repository never updates its map.
  Selection still widens from the map's commit; it never skips a test for it.
- **Files the tests write into the source tree.** A tracked file a test rewrites, even back to the
  same content, stays in every selecting run's change set until the next capture, so a test that
  rewrites one on every run keeps it there. A file the tests create outside the build directory is
  in the change set of every fresh checkout that lacks it, such as a CI runner's, which then runs
  everything. See [Files written into the source tree](#files-written-into-the-source-tree).
- **Java agents that rewrite JDK methods.** An agent the build attaches to the test JVM can insert
  a call into a JDK class's bytecode, which then runs as the JDK's own code, and can remove the
  hooks yoriwake's agent relies on. Such calls are not recorded, and a test that depends on them can
  be skipped. Such agents are trusted as the JDK is.
- **Runtime images holding more than the JDK, and exploded JDK builds.** A class the runtime image
  holds outside the `java.*` and `jdk.*` modules (JavaFX in some distributions) counts as yours, so
  a native library it loads makes every later test in that JVM run after any change. An exploded
  JDK build's classes are not in an image, so all of them count as yours. Both select wider, never
  narrower.
- **Edits that do not change bytecode.** A comment or formatting change is already served by
  Gradle's build cache, which is better than this tool for anything it covers.

## JUnit 4 and the vintage engine

Deselection is a JUnit Platform `PostDiscoveryFilter`. A task that never calls
`useJUnitPlatform()` runs on JUnit 4's own runner, so the filter is never consulted. Such a task
is still captured (the agent hooks JUnit 4's `RunNotifier`; TestNG through a listener) and keeps
its map current, but it runs its whole suite and says so on every selecting run. The audit reports
it as `not-on-junit-platform`.

### Narrowing plain JUnit 4 by class

With `narrowPlainRunners = true` (or `-Pyoriwake.narrowPlainRunners`), a selecting run of a
`useJUnit()` task leaves out whole test classes. Each class is judged in the test JVM, after
Gradle's own filters, with the runner JUnit picked for it:

- A class is left out only when its runner is on the list below, it holds at least one test, and
  every test it holds now is one selection would skip. A class with one test that can reach the change, one the map has never
  seen or one not known to pass runs whole; its other tests are recorded `CLASS_GRANULARITY`.
- Runners on the list run exactly the class's own methods, one test each: JUnit 4's own
  (`BlockJUnit4ClassRunner`, `JUnit4`), Mockito's `MockitoJUnitRunner` and its `Silent`, `Strict`
  and `StrictStubs` variants, and JUnit 3's runner for a `TestCase`. Any other runner, a subclass
  of one of these, or a class whose tests name another class runs whole, recorded
  `CLASS_RUNS_WHOLE`, counted under `junit4-runner`, `junit4-shape` or `junit4-not-filterable`.
- An `@Ignore`d test is not judged, since it never runs and the map never records it. A JUnit 3
  `TestCase` runs its methods whatever `@Ignore` says, so there every method is judged.
- A class left out takes the same way out Gradle takes for a class its own filter empties: it
  leaves no entry in the test report.
- Mockito's default mock maker and member accessor attach an agent to the test JVM, and a JVM an
  agent was attached to runs every later test. A suite on those defaults keeps running its classes.
- `--tests` declines selection as on the Platform. TestNG is not covered yet: with the flag a
  `useTestNG()` task runs every test and says so.
- `yoriwakeExplain<Task>` names the classes it expects left out; each runner is judged only when
  the tests run, so the run may keep more.

Map: left alone. Turning the flag off runs every test again.

### The vintage engine

Without the flag, or for runners the flag runs whole, the JUnit team's own supported path is to
run JUnit 4 tests through the vintage engine.

```kotlin
dependencies {
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine:<version>")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
tasks.test { useJUnitPlatform() }
```

To try it without editing the build, [`scripts/junit-vintage.init.gradle.kts`](../scripts/junit-vintage.init.gradle.kts)
applies the same change: `./gradlew -I scripts/junit-vintage.init.gradle.kts test`.

- Check that the suite runs the same tests under vintage before trusting a selection on it: the
  test runtime gained an engine.
- It does not make JUnit 3 `TestCase`s, or a custom `Runner` that bypasses the Platform,
  selectable. Where it does not apply, the run forces.
- A runner the map recorded reporting a test at run time, one its description never listed, runs
  whole on every selecting run, a suite with every member class, so each test it reports runs,
  even one the map has never seen.
  `decisions.tsv` records its listed tests as `CLASS_RUNS_WHOLE`. A runner whose first such test
  appears after the map was recorded is judged by its listed tests until the next capture.
- A vintage test's id names no class, so its class's `@BeforeClass` and `@AfterClass` run in a
  window no test owns (as a Kotest spec's do), with the setup of the class that runs next: a
  change only they reach runs every test of their JVM, and every test (`startup-coverage`) when
  that is all of them.
- Robolectric suites narrow through it; a suite whose test sources name a type only Robolectric's
  sandbox has needs vintage 5.13.4 or newer ([Android and Robolectric](#android-and-robolectric)).

## Kotlin

- JUnit 5 on the Platform captures and narrows. Kotest 5 captures.
- Kotest specs always run under selection: the Kotest engine runs its own spec list and would run
  nothing if one spec were left out. `decisions.tsv` records them as `ENGINE_RUNS_EVERYTHING`.
- An `inline` function's body is compiled into its call sites, so a caller runs it without
  executing the declaring class and coverage records no edge. The plugin reads the
  `SourceDebugExtension` Kotlin emits for debuggers to find who inlined a changed file, and adds
  those callers to the change.
- A changed file of nothing but `inline` functions, whose own class no test ran or loaded, is
  answered by those callers alone: the run narrows to their tests rather than running everything.
- A build whose Kotlin classes carry no `SourceDebugExtension` at all cannot answer that question,
  so any changed Kotlin source forces a full run. A change set of Java sources alone still narrows.
  The audit reports `smap-absent`.

## Groovy

- A changed `.groovy` file, or a `.java` file compiled with it, under `src/<set>/groovy/` names the
  classes its path and its declarations name, as a Java source does: a method body edit runs the
  tests that executed it. Closures, trait helpers and inner classes compile to classes named after
  the class that declares them, so the same path covers them. A script names the class it compiles
  to after its file.
- Spock 2 specifications capture, and a change to the code they test narrows. A specification is
  read as the class its features belong to: an edited specification runs its own features, those
  of the specification that ended just before it, whose teardown shares its setup's window
  (`class-setup`), and the tests after it in its JVM. Code that ran before the test plan started,
  such as a Spock global extension's `start`, still runs every test of the JVMs that ran it
  (`startup-coverage`). A map recorded before 0.6 keeps that reading for a specification until
  a run that records afresh. A closure added to a feature narrows the same way, since only the
  specification's features reach it, unless its file holds an `@IgnoreIf` or `@Requires` condition
  (any annotation naming a class): a closure added there runs everything, as a new class does.
- An `@IgnoreIf` or `@Requires` condition runs every test of the JVMs that evaluated it, edited
  (`startup-coverage`) or added (`annotations-unrecorded`): Spock evaluates it while discovering
  tests, before any of them starts, even one that reads `instance`, `shared` or `data`, so what it
  does can reach any test.
- Groovy shapes that run everything:
  - an edit that adds a closure or a class outside a specification's features: groovyc marks the
    methods it generates with an annotation, so the new class carries annotations the map never
    recorded (`annotations-unrecorded`);
  - a file named after none of the classes it declares: its path names a class no test recorded
    (`no-coverage-for-changed`);
  - a global AST transform edited in another module: it runs in the compiler, never in a test
    (`no-coverage-for-changed`);
  - a Groovy file outside `src/<set>/groovy/`, a script read from resources at run time or a
    `build.gradle` among them: no class is named for its path (`unmappable-paths`).

## CI

A CI job starts with no map, so every run captures and none selects unless one is restored.

On GitHub Actions, use [yoriwake-action](https://github.com/zeuspizza/yoriwake-action), at the
release named after the plugin's (`v0.3.0` for `0.3.0`), in place of the step that runs Gradle:

```yaml
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v5
        with: { distribution: temurin, java-version: '21' }
      - uses: zeuspizza/yoriwake-action@v0.10.0
```

In one step it caches the map, fetches the history selection needs, records on the default branch,
and on pull requests selects only from a map a run of the default branch vouched for (see [Who can
write the map you restore](#who-can-write-the-map-you-restore)). Its README has [the whole
workflow](https://github.com/zeuspizza/yoriwake-action#usage), with the permissions and events it
needs, and lists [when it runs
everything](https://github.com/zeuspizza/yoriwake-action#when-it-runs-everything) and the warning
each case prints.

### Without the action

On another CI system, or in a workflow written by hand: cache `.gradle/yoriwake`, restore the
newest one available, and let a miss run everything.

Where one test command runs on every event, list the repository's default branch, so the command
can select elsewhere and still run everything, and refresh the map, on that branch:

```kotlin
yoriwake { fullRunBranches.add("main") }
```

The list is per project: a project that applies the plugin without it selects on the default
branch, and its map is never refreshed. In a multi-project build, set it in the convention plugin
that applies yoriwake, or for every project from the root build script:

```kotlin
allprojects {
    plugins.withId("io.github.zeuspizza.yoriwake") {
        configure<io.github.zeuspizza.yoriwake.gradle.YoriwakeExtension> {
            fullRunBranches.add("main")
        }
    }
}
```

```yaml
env:
  YORIWAKE_VERSION: 0.10.0      # the version your build applies

jobs:
  test:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
        with:
          fetch-depth: 0         # selection diffs against a base; a shallow clone has none
      - uses: actions/setup-java@v5
        with: { distribution: temurin, java-version: '21' }
      - uses: gradle/actions/setup-gradle@v4

      - uses: actions/cache/restore@v4
        with:
          path: .gradle/yoriwake
          key: yoriwake-${{ runner.os }}-${{ github.job }}-${{ env.YORIWAKE_VERSION }}-${{ github.sha }}
          restore-keys: yoriwake-${{ runner.os }}-${{ github.job }}-${{ env.YORIWAKE_VERSION }}-

      # Records: this workflow passes no trusted-map list, so it does not select.
      - run: ./gradlew test

      # Not cached: an excluding `!` path under a cached directory keeps nothing out.
      - if: github.ref == format('refs/heads/{0}', github.event.repository.default_branch)
        run: rm -rf .gradle/yoriwake/*/raw .gradle/yoriwake/*/selection.tsv
      - if: github.ref == format('refs/heads/{0}', github.event.repository.default_branch)
        uses: actions/cache/save@v4
        with:
          path: .gradle/yoriwake
          key: yoriwake-${{ runner.os }}-${{ github.job }}-${{ env.YORIWAKE_VERSION }}-${{ github.sha }}
```

This hand-written workflow only records and saves. A selecting step in it would narrow from
whatever its restore found, a cache entry a pull request saved included; leave selection on pull
requests to the action, which passes the trusted-map list.

### What the key is for

- **OS.** Maps are plain text, but a map is only shown to move between Linux and macOS; keeping
  one per OS costs nothing.
- **Job.** The directory holds one map per test task, and a job that runs a different set of tasks
  should not overwrite another job's maps.
- **Plugin version.** A map records its format version, and a plugin reading a different one
  refuses the whole map. With the version in the key, an upgrade is an ordinary cache miss: one full
  run, which captures.
- **JDK, when the job tests on several.** A map recorded on another JDK makes a selecting run run
  everything as `environment-changed`, so each leg of a JDK matrix keeps its own map: add the
  leg's JDK to the key, such as `${{ matrix.java }}`.
- **Commit, with a prefix fallback.** An exact hit almost never happens. A map from an older commit
  is still useful and still safe.
- **Not `raw/`,** deleted before the save. The undecoded records are cleared by the next capture
  before it writes anything.
- **Not `selection.tsv`,** deleted before the save. A complement run leaves out the tests it lists,
  and no map digest covers it, so it comes only from the selecting job of the same workflow run,
  never from a cache.

### How much cache it takes

The action saves one entry per default-branch commit for each job and matrix leg that uses it; the
recipe above does the same per job. GitHub keeps 10 GB of caches per repository by default, shared
with every other cache the repository saves, and administrators can raise it. Over the limit it
evicts the entries accessed longest ago, and it removes any entry not accessed in 7 days. A miss
runs every test in that job; it never skips one. Pull requests do not save, so once a job's entries
are gone each of its pull-request builds runs in full until the default branch saves again.

Entries measured at 0.3.0, one recording build of one test task each, compressed as the cache
stores them (more in [the benchmarks](benchmarks.md#cache-entry-size)):

| project | test task | tests run | entry |
|---|---|---:|---:|
| okhttp | `:okhttp-tls:test` | 112 | 0.07 MB |
| grpc-java | `:grpc-core:test`, 2 tests failing | 1,536 | 0.23 MB |
| iceberg | `:iceberg-core:test` | 8,785 | 0.91 MB |
| rxjava | `test` | 14,221 | 1.29 MB |
| rxjava, `-Pyoriwake.isolatedCapture` | `test` | 14,221 | 2.76 MB |

The size follows more than the test count: before compression, iceberg's map is nearly four times
rxjava's on fewer tests. A job that runs several test tasks, as `./gradlew test` does in a
multi-module build, saves one map per task in its entry, so its entry is larger by theirs; that was
not measured. For a job running one test task, budget with the largest, 2.76 MB: 10 GB divided by
it is about 3,600 entries, arithmetic rather than a measurement, before the other caches the
repository keeps. yoriwake-action v0.2.1 and earlier also saved `raw/`, which made the same entries
0.14 to 8.25 MB.

Each recording run prints its task's map size on its `map updated` line (`S on disk`): what the
cache keeps of that task, before compression. The cache stores it compressed, so the entry is
smaller, as the table above shows.

### When to refresh

You do not schedule it. Save only from the default branch, whose run executes the whole suite and
so captures a complete map. Pull request builds narrow and refresh nothing, and need not.

`fullRunBranches` is what makes the default branch's run a full one while CI passes
`-Pyoriwake.select` everywhere. Such a run declines selection as `full-run-branch`, names the
branch, and records like a run without the flag, except on a suite recorded with
`recordSequentially` ([Forcing a full run](#forcing-a-full-run)); `-Pyoriwake.isolatedCapture`
applies to it. Entries
are branch names matched whole, in which `*` matches any characters: `main` does not match
`main.old`, and `release/*` matches `release/1.2`. An entry that is empty or only `*` fails the
build. The branch is read from git:

- **Attached**, as on a push build, the checked-out branch's name is matched.
- **Detached**, as some CI systems check out the pipeline commit, HEAD counts as a listed branch when
  that branch, local or remote-tracking under a configured remote, contains it: its tip is HEAD or
  a descendant. So a build of the default branch still matches after the branch moved on. A pull
  request's merge commit is in no listed branch and selects. A detached checkout must therefore
  fetch the listed branch's ref (`origin/main`); a shallow or single-ref clone that lacks it selects.
- A local detached checkout that a listed branch contains, a bisect step or an old commit, also
  runs in full and dates the map at that commit.

While `fullRunBranches` is set, a run that still selects says what it detected, "on branch
feature/x" or "detached; no listed branch contains HEAD", in the console and as `branch` in
`explain.json`. If git cannot read the branch, the run runs everything as `decline-undetermined`,
naming the git command. The list only switches selection off: without `-Pyoriwake.select` a run
records as always.

To bound how old a restored map may be, put a period in the key rather than pruning entries, for
example the ISO week: one full run at each rollover.

To bound how long a map can go without a full run on any branch, set `fullRunEveryBuilds` or
`fullRunEveryDays`, or both; they are off by default. A `Test` task's selecting run that is its
`fullRunEveryBuilds`-th build since its last full run, or that comes `fullRunEveryDays` days or more
after it, runs every test as `full-run-scheduled`, naming the limit reached, and records like a run
without the flag. Running every test for any reason, a full run that is not dated included, starts
the count again. The count and the time live beside the map, so builds count per copy of the map: a
pull request build restored from the default branch's entry starts from the saved count and saves
nothing. On those builds days is the
limit that means what it says. A count or time that cannot be read is due, as is a map recorded before
either was written, so enabling a limit costs each task one full run. The cache key's period bounds
how old a restored entry may be; the schedule bounds how long a map can hide a gap. With
`fullRunBranches`, the default branch already runs in full on every build, so the schedule fires only
where the map is not refreshed. `yoriwakeExplain<Task>` says how far away the next scheduled full run is.

### Recording a parallel suite one test at a time

A JUnit Platform suite that runs its tests in parallel inside one JVM is declined, because tests
interleaved there share one coverage agent. `-Pyoriwake.recordSequentially` (or
`recordSequentially = true` in the `yoriwake` block) records its map anyway: a recording run turns
Jupiter's and Vintage's parallel switches off for that run, so it takes longer, and every other run
(selecting, observing, or one declined into a full run) keeps the suite's own scheduling and records
nothing. Selection decides which tests run before they are scheduled, so running them in parallel
afterwards changes nothing it relies on. Each test JVM confirms the switches are off before it
records; one that finds them on (a task action or JVM argument provider that turns them back on)
records nothing, the map is left as it was, and the audit names what it found. What the switches
cannot reach, a `@Suite`'s own configuration parameters or Spock's and Kotest's settings, still
overlaps, and those tests are recorded as unknown and always run. A failure that shows only when
tests run in parallel is outside what a map recorded one test at a time can see. TestNG off the
Platform is still declined.

### What widens selection

`yoriwakeAudit<Task>` (`mvn yoriwake:audit`) lists the classes of your build that widen selection
most. A change to a class selects every test its JVM ran at or after the class was first touched
there, so a class touched early selects most of that JVM's tests on any change to it. Each line gives
how many recorded tests ran at or after that touch, over every JVM, how many JVMs touched it, and
whether the touch came during discovery, before the first test ran. Up to ten classes are listed,
widest first; when more classes tie with the last, a line counts them. A class that owns tests is
dated as selection dates it, by the first time something outside its own tests reached it.

- **During discovery** means the test engine loaded the class while it read the test classes: a
  class a test class names in a field, a method signature or an annotation. Moving that dependency
  into the tests that use it, or out of a static initialiser, narrows every change to it.
- **Later in the JVM**, a class touched by a shared fixture, a registry or a framework context every
  test reaches widens the same way. The other remedy is to
  [record each test class in its own JVM](#recording-each-test-class-in-its-own-jvm), which confines
  every window to one class; a map recorded that way lists no class and says so.
- **Every class at once:** where a JVM could not observe what its tests reached (a child process
  started, native code outside the reviewed libraries, touches it could not write), every class
  counts as touched from that point. Those tests are a line of their own with the cause, never
  pinned on a class; a line for test classes only means the JVM could not say what reached its test
  classes from outside their own tests. A map recorded in isolation still lists these. A map recorded before this section existed says the cause was not kept, and
  marks no touch as during discovery, until its next recording.

`audit.json` carries the same list as `widening`: `classes` (`class`, `tests`, `jvms`,
`discoveryJvms`), `tiedBeyond`, `unobserved` (`cause`, `tests`, `jvms`, `testClassesOnly`), `tests`, and
`unavailable`, which is `no-positions` for a map that does not record where its tests ran,
`all-isolated` for one recorded in isolation, and null otherwise.

### Recording each test class in its own JVM

A test JVM runs some code once, such as a static initialiser or a context it builds and caches, and
coverage credits that work to the first test that triggers it. So in a normal map, a change selects
every test that ran after the changed class arrived in the same JVM (`shares-jvm-with-change`).
On a suite whose classes share setup, that can be most of the suite.

`-Pyoriwake.isolatedCapture` records the map with a fresh test JVM for each test class
(`forkEvery = 1`). Each class then triggers everything it depends on itself, so that rule stays
inside the class and selection narrows further, a change to code that ran before a JVM's first test
included. It applies only to a run that records the map. A
run with `-Pyoriwake.select`, or one that captures nothing, keeps your own fork settings, so
selecting builds run your tests exactly as they did.

- **It is meant for a nightly or main-branch job** that records the map other builds restore, not
  for every build. Recording takes several times longer: every test class pays for a JVM start,
  instrumentation against a cold JIT, and any setup a shared JVM would have reused.
- **Raise the forks for that job** with `-Pyoriwake.isolatedCaptureForks=cores` (or a count;
  `-Dyoriwake.isolatedCaptureForks` on Maven), where your tests tolerate parallel JVMs. Without it
  the flag keeps whatever the task sets (`maxParallelForks`, Surefire's `forkCount`) and starts
  that many JVMs at a time; with it, a run that records in isolation starts the larger of the two,
  never fewer than the build's. That is a recording or observing run, and a selecting or
  complement run that runs everything as a recording run from its start; a run that stays
  selecting, or captures nothing, keeps the build's. It reaches every test task, or Surefire and
  Failsafe execution, that the invocation records in isolation, so record tests that cannot run
  concurrently in an invocation without it. Gradle also caps test JVMs at `--max-workers`, which
  defaults to the machine's processors; Maven has no such cap, so under `-T` each module building
  at the same time starts its own. Measured on GitHub's 4-core `ubuntu-24.04`
  runners at `6d15f47` (the plugin of 0.4.0), three recordings per arm, four forks took 20 to 31%
  off the isolated recording of opentelemetry-java, micronaut-core and moshi, which stayed 3.5 to
  34 times the shared one. The cost follows the number of test classes, each paying a JVM start.
- **What it buys, measured at 0.6.0** (`941d581`) on 42 open-source Gradle projects, 460 generated
  single-file changes each selected against both maps, on GitHub's shared runners. On the 38
  whose isolated arm finished, the isolated map ran fewer tests on 28 (809,275 against 987,979 over
  all rows) but narrowed fewer changes (242 against 260), and its recording took a median of 8.7
  times the shared one (1.1 to 83 times). Weighing the extra recording against the selecting time
  it saves, the median project needs about 88 selecting runs per recording to pay it back; 13 of the
  42 never do, the four that did not finish among them. That is why it stays a choice and not the
  default. These are rows of one sample, not rates.
- **Where it paid back within ten selecting runs:** okhttp, okio, resilience4j, opentelemetry-java,
  and Kafka's `clients` and `core` modules. On their changes the isolated map ran 46 to 84% of the
  tests the shared one ran. Other suites held as much by `shares-jvm-with-change` did not pay it
  back, so compare both maps on a few of your own changes, with the recording time, before
  switching. The plugin does not choose this per project: you set it on the job that records the
  map.
- **Only a recording run updates it.** A selecting run that falls back to a full run still runs
  every test, with your fork settings, but leaves a map holding any JVM recorded in isolation
  exactly as it is, and says so. Recording that run would replace the isolated records with
  shared-JVM ones. Until the next recording run, selection widens the diff base back to the
  isolated map's capture commit, so a map that ages runs more tests, never fewer. A map selection
  cannot read at all is rebuilt as before.
- **It does not catch order dependence.** A class recorded alone never sees state an earlier class
  left behind, so a test that fails only because of such state is not selected on a change that
  reaches it only through that state. A shared-JVM map sometimes selects such a test, by the rule
  above. Neither protects [order-dependent tests](#what-is-not-supported).

#### Spring applications

A Spring test context's component scan reads the class file of every class in its packages, the
beans its slice leaves out included, and loads only the ones it keeps. The agent records such a read
apart from a load. It dates the class for a test only when what the scan could see of it changed:
its header, annotations, or method signatures and their order. A change to a method's body runs the
tests whose context loads the class, and not every test whose context only scanned it. A class that
nothing but a scan read and no test loaded, such as a `__TestContext` class Spring's AOT processing
writes anew on each build, forces no full run while the scan's view of it is unchanged.

In a shared JVM the first context's scan still reads every class before the first test, so a
Spring application narrows with isolated capture: each test class then builds and scans its own
context. Recorded this way, slice tests (`@WebMvcTest`, `@DataJpaTest`) select by the beans they use.

- **The reviewed reader** is spring-core's `SimpleMetadataReader`, releases 6.0.0 to 7.1.0, reading
  through its own file, URL and class path resources from the same jar: the component scan, Spring
  Data's repository scan and Boot's entity scan use it. Each was checked to parse with code, debug
  information and frames skipped and to keep only runtime-visible annotations and member signatures.
  Any other reader, or code of the project's between the reader and the file (a resource, a
  `TypeFilter`, a protocol resolver), is a read like any other. So is Spring's class-file reader for
  Java 24 and later (`ClassFileMetadataReader`), not reviewed yet.
- **AOT mode** (`spring.aot.enabled`, as a system property of the test JVM or in a
  `spring.properties` on its class path) loads the generated classes, so in a test JVM that sets it
  their changed bytes force as before.
- **A map recorded before this** dates a class by its scan read until it is recorded again.

#### Isolating only the widest classes, within a budget

`-Pyoriwake.isolatedCaptureBudget=<n>x` (such as `2x` or `1.5x`) on the job that records the map
lets that recording take up to n times a shared recording, wall clock, and spends the extra on the
test classes whose tests the shared JVMs hold most. `1x`, the default, records as before.
`-Pyoriwake.isolatedCapture` still isolates every class and wins when both are set, with one line
saying the budget was ignored. On Maven, `-Dyoriwake.isolatedCaptureBudget` is accepted and the run
records shared, with one line saying the budget is Gradle-only for now.

- **The pick comes from the previous map.** Each test class is scored by its tests in shared
  JVMs: the classes of your project that JVM had first loaded at or before a test, less those the
  test covers itself. That counts the changes that would select the test only because of its JVM.
  The first recording of a task has no map, records shared and says so; the next one picks.
- **The budget is wall clock.** The first budgeted recording, and one whose task's test classes
  changed by more than a quarter, picks from scratch: a class costs what its own JVM took when
  recorded alone, else a shared JVM's start overhead (its time less its tests') plus its tests'
  recorded time times how much slower tests ran alone than shared, measured over every class
  recorded alone under the budget (twice until a recording has measured it, so the first budgeted
  recording may run over), plus what an isolated JVM took beyond its own clock, as last measured.
  The picked classes are shared out over the JVMs the isolated part runs at once (4, or
  `-Pyoriwake.isolatedCaptureForks`, and never more than the machine's processors), each to the
  least busy, and take as long as the busiest. Classes are taken by score, each that fits within
  (n - 1) times the shared recording: its test task's wall time, recorded by every recording (its
  JVMs' time over the task's `maxParallelForks` until one is). The test task's time outside its
  JVMs is charged once. Your task always keeps at least one class.
- **The pick is sticky.** Every later recording keeps the classes the last one picked, a pick of
  none included (a pick whose isolated part never finished starts over). When the last recording
  took more than n times the shared recording, it drops the classes that free the fewest changes
  per second of their own JVM's time first, skipping one whose drop would not shorten the
  recording while another's would, until what it keeps is predicted 5% under: your task as it
  took, with the dropped classes' tests back in it, and the kept classes on the isolated JVMs.
  When it took 15% or more under, it adds a few classes, by score: a tenth of those picked, at
  least one, each costing what it adds to the busiest isolated JVM less its tests' time in your
  task, while it stays 5% under. In between, nothing moves. A class recorded alone has no shared JVM left to score it, so it keeps the
  score it was picked with, stamped beside the map in `isolated-pick` with the budget, its cost and
  the shared recording it was picked against.
- **The picked classes run in `<task>YoriwakeIsolated`**, a test task the plugin registers beside
  yours and runs after it, one JVM per class, with your task's classpath, framework, JVM arguments,
  system properties and environment. Your task leaves them out through its scan patterns, so the
  run still records the whole task, and one map holds both: `mixed`. They have their own results
  and reports, and your task's extensions (test retry, a JaCoCo report reading your task's data) do
  not see them. If that task does not run, their tests are missing from the map and run on every
  selecting build until the next recording.
- **Measured on one machine**, with the plugin's development line before 0.7.0, on generated
  single-file changes; rows of one sample, not rates. Recording time is against a shared recording
  of the same task on the same machine; tests selected are against the same changes selected from
  a map recorded shared. grpc-java recorded in 1.72 times the shared recording, both tasks in one
  invocation, with 17 of 81 classes alone, and its 9 changes selected 7,506 tests instead of
  14,263. mockito recorded in 1.91 times and okio, where every class fits the budget, in 1.07
  times, each as two separate invocations without the companion task; their changes selected
  11,850 tests instead of 23,046 (12 changes) and 5,091 instead of 15,921 (4 changes). No failing
  test was missed because of it.
- **Not used:** a class-data-sharing archive to start the isolated JVMs faster. Gradle puts class
  directories first on the test classpath, and a dynamic archive refuses them.
- It does not catch order dependence, as above.

`yoriwakeExplain<Task>` says how the map was recorded: `isolated`, `shared`, or `mixed` for a map
that holds both, as a budgeted recording's does or a map from an earlier release can. For a map
recorded within a budget it adds how many classes were recorded alone, and under which budget.

### An old map costs speed, not safety

Selection reads the commit the map was captured at and widens the diff base back to it, so every
change since the capture is in the change set. The older the map, the more tests run, until a run
goes full, captures, and resets the map's age.

### Retrying failed tests

`org.gradle.test-retry` (checked with 1.6.6) and Develocity's own test retry (checked with the
Develocity plugin 4.6.0) run a failed test again inside the same test task, in a new test JVM.
Every round is recorded:

- A capture in which a test both passed and failed, in either order, records it `FLAKY`. Each of
  its lines keeps the classes its round executed. `FLAKY` is not a pass, so the test runs on every
  selecting run whatever changed, until a capture sees it pass every time. A test that failed every
  round stays `FAILED`.
- A retry round does not stop a capture of the whole suite dating the map.
- On a selecting run, a retry round decides as the first round did, so every test that round ran
  and saw fail runs again, one its class alone selected included. `decisions.tsv` lists each test
  once. A test that flipped there is kept as failed, as any failure on a selecting run is.

### Forcing a full run

A selecting run can be asked to run every test instead, without changing the CI command:

- **`-Pyoriwake.fullRun`** for one run, for example when a pull request carries a label your
  workflow maps to it. The decision record says `full-run-requested`.
- **A branch `fullRunBranches` lists**, checked out: see [When to refresh](#when-to-refresh). The
  record says `full-run-branch`.
- **A `yoriwake: full` line in a commit message**, alone on its line, in any case, with any spacing
  around the colon. Every commit the run selects over is read: those since the base, widened to the
  map's age, and HEAD itself. The console names the commit; the record says `full-run-commit`. A
  line that starts with `yoriwake:` and is anything else asks for nothing, and the run says so.
- **`fullRunEveryBuilds` or `fullRunEveryDays` reached** since the task's last full run: see [When to
  refresh](#when-to-refresh). The record says `full-run-scheduled`.

Any of these makes the run a recording run: it captures and dates the map, and
`-Pyoriwake.isolatedCapture` applies to it. The exception is a suite that runs tests in parallel
inside one JVM under [`recordSequentially`](#recording-a-parallel-suite-one-test-at-a-time): a run
given `-Pyoriwake.select` keeps its parallel scheduling and records nothing, even when one of these
makes it run everything, so only a run without `-Pyoriwake.select` refreshes its map. A map recorded
with a fresh test JVM per test class is left as it is unless that flag is passed. With a pull
request base, the marker stays in the range until the pull request merges, so it makes every push of
it run in full; the flag is the one-run alternative. If git cannot list the commit messages, the run
runs everything as `decline-undetermined`. `yoriwakeExplain<Task>` reports both, with or without
`-Pyoriwake.select`, so a commit can be checked before it is pushed. Tests named with `--tests`
still run as named, and the record's `declines` note lists every decline that held.

### Giving selection a base

When no base resolves, the plugin says so and every run is a full run. Two common causes:

- `actions/checkout` leaves a detached HEAD with no upstream.
- The name fallback covers `main` and `master` only.

Pass `-Pyoriwake.base=<ref>` explicitly: the pull request base, or `github.event.before` on a push
(all zeroes on a branch's first push, so gate it). `./gradlew yoriwakeExplain<Task>` prints the base
it resolved as its first line.

### Recognising a cache miss

- No `selecting against` line: no map was restored, the run captured instead.
- `ran but recorded no coverage`: setup is broken, no map was built.
- `map updated: N records captured`: capture worked.

Log lines say what the build believed. To prove what it did, assert over the run's own test
results: [`.github/assert_selection.py`](../.github/assert_selection.py) breaks one class, runs with
`-Pyoriwake.select`, and checks that the broken tests ran and failed, that unreachable tests did
not run, and that the result is not empty. Adapt its `RESULTS` path and its expected tests.

Other CI systems work the same way if they can restore the newest directory from an earlier build,
fetch enough history to resolve the base, and continue when the restore misses.

### Who can write the map you restore

A restored map is input no reviewer sees, and a map decides which tests are skipped. A pull request
can write a cache entry its own later runs restore: on GitHub, a run of the pull request saves into
the pull request's own scope, which its later runs search before the default branch's. It gets a
save by pushing a workflow or build edit that saves, then reverting it, or through a recipe that
saves on every event. A crafted map can list every test as passing and executing nothing the change
touches, so every test whose own class did not change is skipped.

`-Pyoriwake.trustedMaps=<file>` closes that for the map. The file lists, one per line, a map
directory's name (`.gradle/yoriwake/<name>`), a tab, and the SHA-256 digest a trusted run recorded
for it: every recording writes its digest to `map-digest` in the map directory. On a run given the
list, a selecting run recomputes the map's digest before its tests start and narrows only when the
list names that digest. Otherwise it runs everything, as `map-untrusted` when the list names
another digest or `map-unverified` when it names none (an empty list is valid), clears the map and
records a new one. The verdict is part of the test task's inputs, so a result the build cache holds
from a run under another verdict is not reused. An unreadable list or a malformed line fails the
build.

The list is only as good as where it comes from: write it from the digests a run on the default
branch recorded, never from the restored directory. After an upgrade, the first default-branch run
renews it ([Upgrading and your map](#upgrading-and-your-map)). Where no list is passed, nothing is checked and
selection trusts any restored map, as in 0.1.0.

On GitHub, [yoriwake-action](https://github.com/zeuspizza/yoriwake-action#which-maps-a-pull-request-trusts)
writes the list: a push to the default branch or a schedule that saves the map uploads its digests
as an artifact, and a pull request lists the digests of the artifact whose run GitHub records as
such a run of this repository, at a commit the default branch contains. When none qualifies, the
pull request passes no selection flag and records every test.
Nothing supplies a list yet on GitLab, CircleCI, Jenkins or Azure Pipelines, or in a hand-written
GitHub workflow: selection there runs without one.

What the check cannot cover:

- **Runs without a list.** A pull request that writes a cache scope its later runs restore can
  narrow past a broken test.
- **Code in a cache entry the pull request wrote.** An entry saved through the cache API can carry
  files outside the cached paths, such as a Gradle init script or a dependency jar; they run in the
  job, outside any diff, and can change the map after the check. Restore only the map directory,
  from a cache entry nothing else shares.
- **Persistent self-hosted runners.** Code an earlier pull request job left on the machine runs in
  later jobs, the default branch's included. Run pull requests on ephemeral runners.
- **Other build-cache entries.** The verdict keys only the selecting test task's result; compiled
  classes restored from a cache a pull request wrote are outside it.

A restored map can also be read. Besides which tests reach which classes, it holds the salted
digests of the test task's system properties and of the variables `environmentInclude` lists,
with their salt: whoever restores it, a pull request's build included, can check a guessed value
against them. See [The environment fingerprint](#the-environment-fingerprint).

## Try it without editing your build

On a Gradle build that does not apply yoriwake, two commands try it without changing a tracked
file: fetch the release's init script and check its SHA-256 against the release's `SHA256SUMS`,
then run every test task once with recording on.

```sh
v=<version>
curl -fsSLO https://github.com/zeuspizza/yoriwake/releases/download/v$v/yoriwake.init.gradle.kts
curl -fsSL https://github.com/zeuspizza/yoriwake/releases/download/v$v/SHA256SUMS | grep ' yoriwake.init.gradle.kts$' | shasum -a 256 -c - &&
  ./gradlew -I yoriwake.init.gradle.kts --continue --project-cache-dir ../yoriwake-trial-cache -Pyoriwake.trial yoriwakeTrial
```

```powershell
$v = "<version>"
Invoke-WebRequest "https://github.com/zeuspizza/yoriwake/releases/download/v$v/yoriwake.init.gradle.kts" -OutFile yoriwake.init.gradle.kts
$sum = ((Invoke-WebRequest "https://github.com/zeuspizza/yoriwake/releases/download/v$v/SHA256SUMS").Content -split "`n" | Select-String ' yoriwake.init.gradle.kts$').ToString().Split(' ')[0]
if ((Get-FileHash yoriwake.init.gradle.kts -Algorithm SHA256).Hash -ne $sum) { throw "checksum mismatch" } else {
  .\gradlew.bat -I yoriwake.init.gradle.kts --continue --project-cache-dir ..\yoriwake-trial-cache -Pyoriwake.trial yoriwakeTrial
}
```

The check is what makes the script the release's: the script decides which plugin your build
loads. The script pins that release's plugin; setting the system property
`yoriwake.initScriptVersion` to another version loads that one, and the run is then no longer the
checked release.

`yoriwakeTrial` runs every test task in full, never from the build cache or up to date, then each
task's `yoriwakeDoctor<Task>` and `yoriwakeTrialReport`, which says per task whether this run left
the evidence that yoriwake applied and recorded: the task's facts, its map, coverage records with a
class, a map stamped with `HEAD`, and the doctor's report. It writes `build/yoriwake-trial/trial.json`
and `trial.md`, prints one line per task and a build line, and ends with `TRIAL: PASS` or
`TRIAL: FAIL (<reason>)`:

| State | Meaning |
|---|---|
| `recorded` | Every piece of evidence is there. Failing tests are the build's own: Gradle still exits non-zero for them, so read the `TRIAL:` line. |
| `declined` | yoriwake declined the task, with the doctor's reason, or Develocity's when Test Distribution or Predictive Test Selection shapes it. The trial does not turn Develocity off; that task cannot be tried until your team does. |
| `not-recorded` | A piece of evidence is missing, named by the first one: `not-wired` (the script could not apply the plugin to its project), `not-run` (it has test classes but did not run, as when its compile failed), `no-map`, `no-coverage`, `stale-stamp`, `no-doctor`. |
| `no-tests` | The task has no test classes, or ran no test. It does not fail the trial. |

The trial fails when any task is `not-recorded`, or when none is `recorded`. It never prints a
share, a time or a saving.

Your working tree stays as it was. Before anything is built the trial refuses, with the reason,
outside a git work tree, without `--project-cache-dir` outside the tree (Gradle would otherwise keep
its project cache, and the map, in `.gradle/`), or when a project's build directory is neither
ignored by git nor outside the tree. An included build or `buildSrc` keeps its own project cache in
its `.gradle/` whatever `--project-cache-dir` says, so the trial refuses when that directory or one of
its build directories is neither ignored nor outside the tree. At the end it fails when `git status` or the content of a path
that was already modified differs, naming the paths: a test that writes into the source tree shows up
here. `--continue` lets the verdict print after a module fails to compile; without it Gradle stops
first.

A second trial runs every test again and records again. A failing test does not stop it.

- **Dependency verification.** A build with strict `verification-metadata.xml` rejects the
  injected plugin before the script runs. The trial cannot add itself there without editing your
  build. `--dependency-verification=lenient` lets the run go on, and also accepts every other
  unverified artifact for that run; that is your choice to make, and the trial never passes it.
- **Isolated Projects.** `yoriwakeTrial` fails saying so: everything the plugin needs to see the
  whole build is a cross-project read Isolated Projects forbids.
- **A build that applies yoriwake itself.** The script leaves each project that applies the plugin
  to the build's own copy, whatever its release, and applies its own only to the others.
- **Maven.** There is no trial without a build edit: Maven has no init script that reaches
  Surefire's `argLine`. Apply the plugin and run `mvn yoriwake:doctor` (see [Maven](#maven)).

## Replay your own history

Every safety figure this project publishes was measured on projects it chose. The replay gives you
the same answer for your own repository: for each of your last commits, what a selecting run would
have run, and whether any test the commit broke would have been skipped.

```sh
./gradlew -I yoriwake.init.gradle.kts yoriwakeReplay --commits 10
```

It takes the last 10 first-parent commits (`--commits N`, at least 1; `--all` for the whole
first-parent history, not with `--commits`). It works in a git worktree in a temporary directory,
with its own project cache, running each commit's own Gradle wrapper with `--no-daemon`: your
checkout, its map and your daemons are left alone, and you can keep working. It runs the full suite
at the oldest commit to record a map, then, for each later commit, oldest first:

1. asks `yoriwakeQuery` which tests a selecting run would run, judged from the commit the map was
   recorded at;
2. runs the whole suite at the commit, recording, as `yoriwakeTrial` does: this is the ground truth,
   and its map judges the next commit;
3. re-runs every test that failed, alone: twice at the commit and three times at the commit it was
   judged from, reading each re-run's own result.

A failure is a **miss** only when the commit caused it (it passes three times of three before the
commit and fails again at it, or the commit added the test) and the selecting run would not have run
it. What the re-runs cannot settle stays in the report, never counted as caught:

| Class | Meaning |
|---|---|
| `induced` | The commit caused it: it passed every re-run before the commit and failed at least one at it, or the commit added the test. |
| `pre-existing` | It failed at least two of three re-runs before the commit: it was already broken. |
| `undetermined: order-dependent` | It passes alone on both sides: it failed only inside the suite. Listed as a possible miss when not selected. |
| `undetermined: unstable` | It failed one of three re-runs before the commit. |
| `undetermined: identity` | Its name holds an object's identity hash, which no other run reproduces. |
| `undetermined: rerun-failed` | A re-run gave no result for it. |

A commit that does not compile is listed as not built, and the next commit is judged from the last
map a build recorded, over the changes since. A task the plugin declines (Develocity's selection
shapes it), one whose tests did not run, or one whose map was not recorded at the commit before is
listed as not judged, with its reason.

A commit whose build applies yoriwake itself runs with its own copy of the plugin, as it does for
you. Each row records the release that ran; a task whose project applied another release than the
replay's is not judged (`plugin-version`), since its run and its prediction came from that release.

Each build after the first may run five times as long as the first full run, and at least 30
minutes. One that runs longer, as a hung test makes it, is stopped with every process it started:
a full run's commit is listed as not built, with the deadline as its error, and a re-run gives no
result. `--build-timeout <minutes>` sets the limit for every build, the first included; 0 lifts it.

Cost: one full run per commit plus one at the start, a query per commit, and five filtered runs per
task with a failing test. The replay prints an estimate from the commit count before it starts, and a
warning with `--all` or above 50 commits. After the first full run it times one query and prints the
measured estimate, each commit's queries counted, and when that is over two hours it stops there unless `--yes` was given: run the same command with
`--resume --yes` to go on. Every step's row is written to `replay.jsonl` as it finishes; `--resume`
continues a stopped replay, and refuses when the history, the plugin, the JDK or the Gradle wrapper
differ, naming what changed. The worktree is removed at the end and kept, with its path printed,
when the replay fails or with `--keep`.

The report is `build/yoriwake-replay/replay.md` and `replay.json` (`--output` moves them; `clean`
deletes the default): missed failures first, each with why selection skipped it, and the possible
misses; recall as counts with their denominators (commits that broke a test, and among them those
whose every failure was selected; failures caused, and selected); forced runs by kind; each commit's
share of the tests selected, with the median, forced runs counted as the whole suite; what was not
judged; and the conditions. A replay where no commit broke a test says recall is not measurable on
that history. A figure from it is your repository's own, on your machine; a selected share is not a
speed, since a build's fixed costs do not shrink. The full runs record, as every trial run does.

The replay refuses, before any build, a shallow clone shorter than the replay (or any shallow clone
with `--all`; `git fetch --unshallow` first), and a repository using Git LFS without `git lfs`
installed. A worktree holds only what git tracks: a file your build reads but git ignores
(`local.properties`, a secret) is missing there, which the replay names when the first commit does
not build. On Maven it is `mvn yoriwake:replay`: see [On Maven](#replaying-on-maven).

### Every setting on your history

```sh
./gradlew -I yoriwake.init.gradle.kts yoriwakeReplay --commits 10 --per-setting
```

`--per-setting` decides each replayed commit under every opt-in setting too, against the same full
runs and the same classified failures, and writes one table, `settings.md` beside the report and
`settings` in `replay.json`: per setting, the failures the commits caused that it would not have
run, of those it could have missed ("k of m"; with none caused, "not measurable on this history"),
the possible misses, the median tests run per commit and share of the suite (forced commits as the
whole suite), the cost of its own recording against the default's, and the commits it could not
judge. `--settings a,b` measures only those; the rest are listed "not requested".

- **Settings read when selecting** (optimistic mode, `narrowDependencies`, `narrowLineOnlyChanges`,
  `narrowPlainRunners`) are decided from each commit's map, a decision only: they cost no test run.
- **Settings that change what is recorded** (`isolatedCapture`, `isolatedCaptureBudget`, at 2x
  unless `--settings isolatedCaptureBudget=<n>x` names values) record once, at the first commit,
  each a full run of its own; `-Pyoriwake.isolatedCaptureForks` is passed on to them. Each later
  commit is decided from that one map over every change since, so the row runs more than real use
  would and its misses are a lower bound; the default rules decided from the default's map of the
  first commit stand beside it for comparison.
- A setting that cannot change this build's selection is listed with why: `narrowPlainRunners`
  without a plain JUnit 4 task, the isolated recordings when the build records isolated already, a
  setting the build already turns on in `gradle.properties` or its `yoriwake {}` block (the
  default row is then that setting; a `-P` flag given to `yoriwakeReplay` reaches no replayed build
  and counts for nothing). `recordSequentially` is no row. A setting that selected as the default on every commit says so.
- **Combined rows:** the selection-time settings that missed none of the failures at risk, decided
  together (row A), and with them the recording-time setting that missed none and ran the fewest
  tests (row B). Neither is inferred from its members. Optimistic mode is never combined.

Cost: the same full runs as without `--per-setting`, one recording per recording-time setting, and
one more query per commit for each map recorded once (the default's and each setting's). The
estimate before the first commit counts the recordings, and the one after it those queries. More commits give more failures at risk.

A setting with no missed failure on these commits has not been shown safe: it missed none of the
failures they caused. A resume with other `--settings` is refused.

### Replaying on Maven

```sh
mvn yoriwake:replay -Dyoriwake.replay.commits=10
mvn yoriwake:replay -Dyoriwake.replay.commits=10 -Dyoriwake.replay.perSetting
```

The same replay, with user properties for its options: `-Dyoriwake.replay.commits=N` or
`-Dyoriwake.replay.all` (both together are refused before any build), `.resume`, `.keep`, `.yes`,
`.output=<dir>`, `.buildTimeout=<minutes>`, `.perSetting` and `.settings=a,b`. Every rule above
holds; only how each commit is built differs:

- Each commit is built by the Maven running the goal, with its settings, local repository and
  `-D` properties, to `verify` over the whole reactor, with test failures ignored and the build cache
  extension's cache off. A Surefire `test` or Failsafe `integration-test` execution of a module is
  what a task is on Gradle; a failure is re-run in its module alone (`-pl <module> -am`, `-Dtest`
  or `-Dit.test`).
- The plugin, at the version running the replay, joins each build through `.mvn/extensions.xml`
  (merged with the commit's own), and JaCoCo's `prepare-agent` is added to each module whose POM
  has none. A commit from before the POM declared yoriwake or JaCoCo is therefore recorded and judged
  too; a copy of the plugin a commit's POM declares is switched off for the replay.
- Every commit is judged under HEAD's yoriwake `<configuration>`, not the one it declared; the
  report's conditions say so, and a resume with another configuration is refused.
- A reactor where any module fails to build is listed as not built, with Maven's first `[ERROR]`
  line, and the maps are put back as they were before it.
- Per setting: optimistic mode and `narrowLineOnlyChanges` are decided; `narrowPlainRunners` is
  listed "not on Maven", `isolatedCaptureBudget` "records shared on Maven", and `narrowDependencies`
  as not judged on Maven (the replay's query judges no dependency bump). `isolatedCapture` records
  once at the first commit, as on Gradle.

The report is `target/yoriwake-replay/` of the reactor root, which `mvn clean` deletes
(`-Dyoriwake.replay.output` moves it). The cost is Gradle's: one full `verify` per commit plus one at
the start, so a build whose `verify` starts external services pays for them at every commit.

To collect the same evidence going forward on every build instead, see
[Observing before you select](#observing-before-you-select).

## Checking a build before its first run

`./gradlew yoriwakeDoctor` reports, before any test runs, what yoriwake will make of this build and
what to change: the Gradle version, the git checkout and the base a selecting run would diff
against, the CI files at the root and whether one caches `.gradle/yoriwake`, and per test task its
test JVM's Java version, its framework and JUnit Platform engines, in-JVM parallelism, native
libraries on its classpath and paths that would force a full run. After a recording run it adds what
the map shows: the classes that [widen selection](#what-widens-selection), how many test classes
one changed class reaches, how many test classes shared a JVM, and the size of a cache entry. It
builds the test classpath to scan it, runs no test, and writes nothing but `doctor.json` beside each
task's map. `yoriwakeDoctor<Task>` checks one test task. On Maven it is
`mvn test-compile yoriwake:doctor`, and the map directory to cache is `.yoriwake`.

Each finding is one line: its severity (`BLOCKS`, `widens`, `narrows`, `ok`), what was found, and on
the next line what to do about it. The tokens are in the [contract](contract.md#published-tokens).

```
[yoriwake] :test
[yoriwake]   BLOCKS  in-JVM parallel execution is enabled via src/test/resources/junit-platform.properties, and the plugin refuses to capture under it
[yoriwake]           -> Parallel FORKS (maxParallelForks) are unaffected and remain safe. Or an opt-in lifts this at a cost; see "Opt-ins that run fewer tests" below
```

The settings it suggests come in two blocks, never mixed:

- **Recommended settings** change nothing about which tests run: caching the map in CI, tagging a
  test that must always run.
- **Opt-ins that run fewer tests** are the settings that can skip a test the safe rule would run
  (`recordSequentially`, `narrowPlainRunners`, `narrowDependencies`, `narrowLineOnlyChanges`), each
  offered only where it applies and stated with what it can skip. They are off by default, and the
  doctor never turns one on for you or offers turning yoriwake off.

What it cannot see:

- A native library a loader extracts from elsewhere, or a system library: the classpath scan reads
  only the classpath, and lists what it read up to a budget. The capture records every native load
  it sees.
- What a test reaches. One changed class's width comes from the map, and is a property of the
  suite at its last recording, not a forecast for the next change.
- A finding it could not check says so (`not-checked`), with the reason, rather than passing.

`doctor.json` holds `version` (`1`), `task`, `build` and `buildRecommended` (the build-wide
findings), `findings`, `recommended` and `optIns`. Each entry has `token`, `severity`, `source`
(`static`, `recorded` or `map`), `sentence`, `remedy`, `details` and `line` (the setting to add).

### Settings measured on your history

```sh
./gradlew yoriwakeDoctor --replay              # the last 10 commits
./gradlew yoriwakeDoctor --replay --commits 50 # up to 200
```

`--replay` runs, after the checks above, the [replay of every setting](#every-setting-on-your-history)
over the last N first-parent commits (`--commits N`, 1 to 200, default 10; `--yes` and `--resume`
as for `yoriwakeReplay`), with its estimate, its two-hour stop and its checkpoint, then reads its
table; a replay that stops (its two-hour stop, a failed build) recommends nothing, and
`--replay --resume --yes` with the same `--commits` continues it. Without `--replay` the doctor reads the table a replay left in `build/yoriwake-replay`
(`-Pyoriwake.replay=<dir>` reads another), and runs no test. Its answer, printed once per build
under "From a replay of this build's history":

- **A measured set.** The selection-time settings that, decided together, missed none of the
  failures the replayed commits caused ("0 of m"), with the tests they ran against the default's,
  listed as opt-ins that run fewer tests, each with what it can skip before its line. Possible
  misses do not keep a setting out of the set ([not supported](#what-is-not-supported)).
- **Nothing to add** when the table cannot back a set: no commit broke a test (m is 0: replay more
  commits); the settings together missed a failure, or none missed nothing (the single settings
  that missed none are listed, without lines); or the table is stale, from another plugin version
  or ending at a commit outside HEAD's history (replay again).
- **Questions the replay cannot decide**, each with what yes and no add: optimistic mode, when it
  ran fewer tests than the default, with the failures it missed; and a recording-time setting
  (isolated capture), when one missed nothing on top of the set, with its fewer tests and its longer
  recording. Neither is ever part of the set.
- **No table:** which settings a replay would decide for this build, which it would not and why,
  what it costs (for 10 commits, 11 full runs plus re-runs, and one recording per setting that
  records), and the command.

The answer is also written to `doctor.json` in the map root (`.gradle/yoriwake/doctor.json`): `version`,
and `replay` with `state` (`recommended`, `no-set`, `cannot-tell`, `stale`, `no-table` or
`not-checked`), `findings`, `recommended` (each with its `line`) and `questions` (`token`,
`question`, and the lines `yes` and `no` add).

On Maven, `mvn test-compile yoriwake:doctor -Dyoriwake.replay` runs
[the Maven replay](#replaying-on-maven) with every setting decided (`-Dyoriwake.replay.commits=N`,
1 to 200, default 10, or `.all`; `.yes` and `.resume`), as `mvn yoriwake:replay
-Dyoriwake.replay.perSetting` followed by `mvn yoriwake:doctor` would. Without the flag it reads
`target/yoriwake-replay` (`-Dyoriwake.replay.output=<dir>` reads another), and the answer goes to
`.yoriwake/doctor.json`. Its lines are Maven's: an element of the plugin's `<configuration>` where
the plugin reads one (`<narrowLineOnlyChanges>true</narrowLineOnlyChanges>`), otherwise the `-D`
property and the job it belongs on.

With questions, the doctor prints a command that asks them one at a time in a terminal:

```sh
java -jar .gradle/yoriwake-mcp/yoriwake-mcp.jar doctor --interactive .gradle/yoriwake/doctor.json
```

It asks each question, prints the configuration your answers give (the same lines the printed form
gives for them), and on a final yes writes them to a file you name. It never edits a build script.
Without a terminal it prints the questions and asks nothing.

## Observing before you select

`-Pyoriwake.observe` runs every test and records what `-Pyoriwake.select` would have left out, so a
team can see on its own builds what selection would do before it lets selection skip anything. The
run decides exactly as a selecting run of the same build, flags and map would, then runs everything
and captures the map as a run without either flag does. Passing both flags fails the build.

After each such run the map directory holds `observation.json` for that run, and one console line
summarises it:

```
[yoriwake] :test observed: selection would have narrowed; 2 tests failed, 1 of them kept; 1 would-be miss; 41 tests would have been skipped, 12.3 s of recorded test time (instrumented, summed over forks; not a wall-clock saving). observation.json lists them.
```

| Field | Meaning |
|---|---|
| `version` | The format of this file, `1`; it changes when a field's meaning changes |
| `task` | The test task's path |
| `commit` | The commit the tests ran at |
| `mapCaptureCommit` | The capture commit of the map the selection was computed against |
| `note` | Why no outcome of this run was read (the task did no work, or captured nothing), or null |
| `outcomesRecorded` | Whether this run's test outcomes were read; `false` with a `note` |
| `observedOutcome` | `narrowed`, or `full-run` when selection would have run everything, with its `fullRunKind` and `refusalKind`. A [requested full run](#forcing-a-full-run) shows here: `-Pyoriwake.fullRun` reads `daemon-refused` and `full-run-requested` |
| `failures`, `failuresKept` | How many tests failed in this run, and how many of them selection would have run |
| `wouldBeMisses` | Each failing test selection would have left out, with its outcome (`FAILED` or `ABORTED`). A failing invocation of a parameterised test counts under its template, and a failing `@BeforeAll` or `@AfterAll` fails every test of its class |
| `wouldBeSkipped`, `recordedInstrumentedTestNanos` | How many tests selection would have left out, and their recorded durations, measured under instrumentation and summed over forks |
| `complete`, `testsWithoutVerdict` | `false` when a test JVM's decision record is missing or cut short. Its tests ran with no verdict and are not counted as skipped |
| `caveats` | Fixed sentences on what an observation cannot show, the ones listed below |

What it does not show:

- A would-be miss is a test that failed and that selection would have left out. A test that fails
  only when the whole suite runs in this order, or that is flaky, is listed too.
- Selection can make a test fail by changing what runs before it. A run that does not select cannot
  observe that.
- Each observing run refreshes the map, so the selection it observes was computed against a fresher
  map than a regime that only selects, and refreshes on its default branch, would read. The skipped
  time is an upper bound for that regime. A parallel suite under `recordSequentially` is the
  exception: an observing run keeps its scheduling and records nothing
  ([Recording a parallel suite one test at a time](#recording-a-parallel-suite-one-test-at-a-time)).
- No would-be miss on a run where no test failed, or where the outcome was `full-run`, says nothing
  about how often selection misses a failure. The report counts; it never gives a rate.
- The skipped time is not a wall-clock saving: instrumented durations, summed over forks.
- A task off the JUnit Platform never asks the filter: its outcome is `not-decided`, and its tests
  are counted in `testsWithoutVerdict`.

## Build file edits

A changed build file is judged by what it does to the test task. Every capture records what the
test task runs its tests with apart from its classpath and its test classes: on Gradle, the Gradle
version, the task's input properties, its working directory, `failFast`, include and exclude
patterns, test framework, `forkEvery` and `maxParallelForks` (as the build sets them, before an
isolated capture raises them), its JVM arguments and system properties, the files it declares
as inputs, its environment where it differs from the daemon's, and what the tasks it depends on
write off its classpath; on Maven, the Maven and Surefire or Failsafe versions, the execution's
configuration as the POM sets it, its plugin dependencies, the properties Surefire reads by name,
the resolved `argLine`, and each plugin execution of the module that ran before it in the default
lifecycle: its version, plugin dependencies and configuration (JaCoCo's left out), expressions
resolved against the properties set before any plugin ran. A value that differs on every build, such as
`${maven.build.timestamp}` in a jar manifest, makes every POM edit run the tests of the executions
after it.
The versions are kept as they are, every other value as a digest salted per map. System properties
are in this record as well as the [environment fingerprint](#the-environment-fingerprint), those
`systemPropertyIgnore` leaves out included: a build edit that changes one gives
`build-edit-inputs-changed`. The JDK and the listed variables are the fingerprint's alone. Left
out, as yoriwake's own: its properties and agent, JaCoCo's agent options, a selecting run's
relaxed empty-run checks, and `forkEvery` and `maxParallelForks`, which an isolated capture sets.

A selecting run whose changed paths include a module's build script (the tested module's, the
root's or another module's, when it is still a change after the rules above), the root's settings
script, `gradle.properties` or version catalog under `gradle/`, or, on Maven, the tested module's
POM or one of its parent POMs, compares that record with its own, flag or not. On Maven another
module's POM is not judged this way: the record holds the tested module's own plugin executions
only, not what another module's write, so it stays a path coverage cannot see
(`unmappable-paths`), or with `narrowDependencies`, changed without a file judged this way, is judged
by its text. When they match, those files leave the change set and the
classpath and the class bytes decide what runs, as for an accepted
[dependency bump](#dependency-bumps): a library new to the classpath still runs every test, moved
libraries run the tests that reached them, and changed classes run the tests that loaded them.
Each test that ran at or after its JVM first read an accepted file, or a file the build wrote beneath
the root (one git does not track and no classpath entry holds) whose content changed since the
capture, runs too. The console names the accepted files.

Otherwise every test runs, naming why:

- A component differs (`build-edit-inputs-changed`); the console names it, never its value.
- The test task runs an action of the build's or a plugin's, whose code no record shows
  (`build-edit-task-actions`): anything but Gradle's own test execution, yoriwake's actions, the
  two actions of the `org.gradle.test-retry` plugin and the one action JaCoCo adds. So does a
  task the test task depends on that runs actions but declares no outputs: nothing shows what it
  writes.
- What a task the test task depends on wrote off its classpath differs
  (`build-edit-dependency-outputs`).
- The map records no such record, or some test JVM's file reads were not recorded
  (`build-edit-inputs-unrecorded`), as a map recorded before this release; the next capture
  records them. So does a run whose tasks the test task depends on could not be told, the console
  naming what stopped it. A classpath entry a task writes, such as the classes Android instruments
  for Hilt, is told by that task. With `narrowDependencies`, a map with no such record judges a bump by its text
  instead; unrecorded file reads force all the same.

The wrapper, `buildSrc`, an included build's files and anything under `.mvn` stay paths coverage
cannot see (`unmappable-paths`): their code runs in the build itself.

## Dependency bumps

With `narrowDependencies = true` in the extension (or `-Pyoriwake.narrowDependencies` for one
invocation), a selecting run whose map holds no record of the test task's inputs (see
[Build file edits](#build-file-edits)) judges a build file by its text instead: it runs the tests
whose JVM reached a jar the bump moved. A build file that section never judges, such as another
module's POM, is judged by its text whatever the map records, when it changed without a file that
section judges. Off by default.

A changed build file is accepted when every line it changes is one of these, identical to the line
it replaces but for one version literal:

- a value in a version catalog's `[versions]` (`lib-json = "1.1"`), or a `[libraries]` entry's own
  `version`, or its `"group:name:version"` notation; any catalog in the root's `gradle/`;
- a `"group:name:version"` notation, alone on its line, inside a top-level `dependencies { }` block
  of a module's own `build.gradle(.kts)`, the root's included, or a `constraints { }` block in it,
  `platform(...)` and `enforcedPlatform(...)` wrappers included;
- a version held in a named value of such a script (a top-level `val` or `def`, `ext.name`,
  `extra["name"]`, an entry of a top-level `ext { }` block), when every place the build names the
  value is the version of such a notation (`"group:name:$name"`, `"group:name:${rootProject.ext.name}"`,
  `"group:name:${extra["name"]}"`), across every build script, applied script, settings file,
  `buildSrc`, `build-logic` and `gradle.properties`;
- on Maven (`-Dyoriwake.narrowDependencies` or `<narrowDependencies>`), the `<version>` of a
  dependency in a reactor POM's `<dependencies>` or `<dependencyManagement>`, or a `<properties>`
  value that only such versions read; a bumped property counts only when no parent POM lies outside
  the checkout and no POM imports a BOM.

The resolved test runtime classpath, compared with the one the map recorded, then says which
libraries moved, transitive ones and BOM-managed ones included. Each moved or removed library runs
every test that ran at or after its JVM first reached the library's jar (a class loaded from it, an
entry found or read in it). A directory whose entry names the new version changed also runs every
test that ran at or after its JVM first looked there for a name no jar held: a probe for an optional
class, a scan for a service file. Each test so selected names the rule `shares-jvm-changed-jar` in
`decisions.tsv`.

Everything else still runs every test, saying why:

- Any other change to a build file: a plugin, a `buildscript` or `settings` file, `buildSrc` or an
  included build, `gradle.properties`, a notation nested in `subprojects`, `allprojects`,
  `configure(...)`, `project(...)` or a Kotlin source set's block, a lockfile, verification metadata,
  a rich version or range. The file stays a path coverage cannot see (`unmappable-paths`), and so do
  the other build files the same change set changed.
- A changed named value read anywhere else (a system property, a tool's version, a plugin's
  `classpath`, `buildSrc`), read by nothing, or reachable unnamed: the build's properties read in
  bulk (`project.properties`, `getProperties()`, `gradlePropertiesPrefixedBy`) or a property looked
  up by a name the build computes (`property("${lib}Version")`, `ext[name]`). Same token, naming the
  value.
- A catalog version key a `[plugins]` entry also uses, a library alias named in build logic, a
  settings file or a `buildscript` block, or a version key a build script reads as a value
  (`libs.versions.<key>`, `findVersion("<key>")`). Same token, naming the file.
- A library new to the classpath, or a bumped one whose manifest changes its `Class-Path` or
  `Multi-Release` (`dependency-added`): nothing recorded bounds what a new service provider or
  auto-configuration does.
- A changed classpath order (`classpath-reordered`), or a bumped library that now holds a class a
  later classpath entry also holds (`dependency-shadows`).
- A bumped coordinate on no runtime classpath of the task, or a notation in a configuration its
  classpaths do not extend, such as an agent's or a code generator's (`dependency-unlocated`).
- A bumped jar named in the test JVM's arguments or system properties, as a `-javaagent` is
  (`dependency-in-jvm-arguments`).
- A map recorded before the classpath was (`classpath-unrecorded`); the next capture records it.

Own classes compiled against the new version that changed (an inlined constant, a Kotlin `inline`
body) select their tests through the class digests, as any other bytecode change does.

An accepted build file leaves the change set, and a test may still read it as a file: each test that
ran at or after its JVM first read it runs too, as for a moved classpath file
(`shares-jvm-moved-classpath-file`), and every test of a JVM whose reads were not recorded.

A test that first reaches a library during discovery or startup selects its whole JVM, so a shared
test JVM narrows little: record with [`-Pyoriwake.isolatedCapture`](#recording-each-test-class-in-its-own-jvm)
beside the flag. To see what it would leave out before trusting it, run
`-Pyoriwake.observe -Pyoriwake.narrowDependencies` on your dependency-bump pull requests.

Every capture records the libraries each JVM reached, whether or not the flag is set, so the map
holds what the flag needs the first time it is set.

## Line-only changes

A comment edit is a changed source file, so every test that covers its classes runs. In Kotlin the
same edit costs more in a file declaring an `inline` function: it changes the SMAP of every class
that inlined it, and their tests run too. With
`narrowLineOnlyChanges = true` in the extension (or `-Pyoriwake.narrowLineOnlyChanges` for one
invocation; on Maven `-Dyoriwake.narrowLineOnlyChanges` or `<narrowLineOnlyChanges>`), a changed
source whose compiled classes moved in line information only leaves the change set. Off by default.

Line information is what the class's *line digest* leaves out: the line-number table, the SMAP and
Kotlin's annotation copy of it, the `l` and `nl` elements of a coroutine's `DebugMetadata`, and the
labels only a line entry refers to. Everything else is in it, the local variable table included,
since frameworks read parameter names from it. A class carrying an attribute ASM does not know is
never line-only.

A line-only class forces nothing, and still runs every test that could have seen its line numbers
or its text: each test at or after its JVM first built or was handed a stack trace element naming
it (a throwable's trace however it is read, a thread's or a thread dump's, a stack walker frame's
line or file, an element built by hand), or read its class or source file, and never before the
class arrived in that JVM. Each test so selected names the rule `shares-jvm-lines-observed` in
`decisions.tsv`, and `decisions.tsv` notes how many classes were line-only as `lines-only`. In a JVM
whose stack traces were not recorded, the class runs what a changed class would there. A class
whose bytes moved with no source change, in line information only (a class that inlined a
line-only Kotlin function), is treated the same way. Optimistic mode loosens this window as it
does a changed class's: it opens only where the unobserved window does, so it never runs a test the
same edit, judged changed, would leave out.

A changed source stays changed when any of this cannot be established, and `explain.json` names
the reason for each path in `keptChanged`, beside `linesOnly` and `linesOnlyPaths`:

- `line-digests-absent`, `debug-touch-absent`: the map holds no line digests or debug touches, or
  ones another capture wrote. The next capture records them.
- `path-deleted`: the file is gone, and its class may linger in the output.
- `asked`: a query named it before it was edited, so its classes are still the capture's.
- `class-unmatched`: a class it compiles to differs in more than line information, or cannot be
  read; or a class whose line digest moved is one nothing still changed accounts for.
- `class-vanished`: a class the map recorded for it is no longer compiled.
- `walk-incomplete`: this build's output could not be walked whole.
- `output-file-changed`: a file the build produced on the test classpath changed since the capture,
  as an annotation processor can from a comment. A build that writes a timestamp there
  (`build-info.properties`) never narrows.
- `unobserved-jvms`: the task runs code in JVMs the agent cannot see.
- `out-of-scope`: a class it compiles to is outside the packages the map was recorded for, so no
  touch of it was recorded.

The stack hooks are checked against each JDK: every method and field of `java.base`,
`java.management`, `jdk.management` and `jdk.jfr` whose descriptor names `StackTraceElement` is
hooked or recorded as unreachable from Java, and a JDK where a required hook cannot be taken, or a
native agent (`-agentlib`, `-agentpath`: a debugger) is attached, counts every class's lines as seen
from the JVM's start. A flight recording's frame line counts every class from where it was read.
Kotlin's `DebugMetadata` line elements count as line information because of what reads them: in
kotlin-stdlib 2.1 to 2.4, `l` is read only to build a `StackTraceElement` (`getStackTraceElement`,
which kotlinx-coroutines' stack recovery and debug probes call), and `nl` only by
`getNextLineNumber`, which neither library calls: a debugger evaluates it.

What it cannot see, besides what [coverage does not record](#what-coverage-does-not-record):

- a test that reads a file of stack traces an earlier JVM wrote;
- a deserialised throwable whose trace field is read by reflection rather than through
  `getStackTrace`;
- `DebugMetadata` read reflectively by name, outside the Kotlin libraries;
- an observation of a line that depends on test order and that the recording run did not make.

A compiler plugin that bakes a line number into code as a constant (Spock's condition positions,
Kotlin's power-assert) changes the line digest itself, so its edits are never line-only.

Suites that log exceptions, start child processes or load native code early narrow little: from
that point on, every later test of the JVM runs. Every capture records the line digests and the
debug touches whether or not the flag is set, so the map holds what the flag needs the first time
it is set.

## Paths no test reads

A change to documentation, a changelog or CI configuration is a changed path coverage cannot see,
so it runs every test. `pathIgnore` declares the paths in the repository no test reads, and a change
to only those runs nothing extra:

```kotlin
yoriwake {
    pathIgnore.addAll("docs/**", "**/*.md", ".github/")
}
```

Entries are Ant-style globs over paths relative to the root project, as Gradle's `include` and
`exclude` take them, matched whole and in the letter case git reports: `*` matches within one
directory, `?` one character within one, `**` as a whole segment any number of directories, none
included (`**/*.md` matches `README.md`), and a trailing `/` everything below a directory. An entry
that starts with `!` or `/`, names a drive, holds a backslash, a `.` or `..` segment, `**` inside a
segment, `[`, `]`, `{` or `}`, a control character, or nothing, fails the build naming
`pathIgnore` and the entry. The list is per project, like `fullRunBranches`; a convention plugin
sets it everywhere. There is no `-P` flag: a declaration that stops a change from running tests
belongs in the reviewed build.

Some paths stay in the change set whatever an entry matches, so `**` cannot switch off what
compiles or what the build reads. The run names each, with the protection that kept it:

- `source-set`: a path under any source set's directory of any project of the build (on Maven, any
  module's source roots and resource and test-resource directories). So a Markdown fixture under
  `src/test/resources` keeps forcing with `**/*.md` declared. A default entry also keeps out of any
  directory named `src`; the build's own entry may name a file there that no source set holds,
  such as the changes plugin's `src/changes/changes.xml`. On Gradle, the documentation defaults
  (`**/*.md`, `**/*.adoc`) may leave out a file under `src/<name>/` when `<name>` is no source set
  of the project that holds it and that project has no Android or Kotlin Multiplatform plugin, such
  as `docs/src/docs/asciidoc/index.adoc`;
- `build-file`: a build script (`*.gradle`, `*.gradle.kts`), `gradle.properties`, a version
  catalog, anything under a `gradle` directory, the wrapper, and build logic: `buildSrc`, a build
  this one includes, and any directory below the root that holds its own settings file. On Maven:
  any `pom.xml` (or polyglot `pom.*`), anything under a `.mvn` directory, `mvnw`, `mvnw.cmd`, and anything under a
  directory below the reactor root that holds a `pom.xml` and is no module of the reactor;
- `outside-root`: a path in the repository outside the root project's directory, when the build
  lives in a subdirectory;
- `named-in-classes`: a path whose full path or file name a compiled class of the task holds as a
  string, such as a `ReadmeTest` naming `README.md`; for a file `default:nested-build` matches, the
  other build's directory, by its path or its name; for a file `default:node-project` matches,
  `npm`, `npx`, `yarn` or `pnpm`, which a test that starts a Node tool names;
- `handed-to-tests`: a file `default:nested-build` or `default:node-project` matches, when the test
  task hands its test JVM the other build's or the Node project's directory, or a directory above
  it below the root (a JVM argument, a system property, an environment value), or when what it
  hands over cannot be read;
- `git-quoted`: a path git printed in quotes, as it does a name with bytes it escapes, which no
  rule above can be judged on.

A dependency the build resolves to another jar runs every test whatever changed it, a declared
path included, such as a `versions.properties` the build script reads its versions from
(`dependencies-changed`).

A path left out is still a changed path a test may read, and the map says so where it can: a test
JVM that read the path at capture, a directory above it, a file below it (through a link to a
directory), or every file (from a child process or an unreviewed native library on), runs every
test from that read on (`shares-jvm-ignored-path`), and the
console says the path was read despite its entry. A changed source file left out runs every test
of a test JVM whose record does not include the source files it opened, which a map recorded before
this release does not. A map recorded before the plugin recorded reads,
or a test JVM whose reads were not recorded, leaves the declaration as made, and `explain.json`
says `no-read-evidence`. A file the build copies from a declared path onto the test
classpath, such as `processResources { from("CHANGELOG.md") }`, is compared on the classpath as
[generated files on the test classpath](#generated-files-on-the-test-classpath) are: its readers
run, or every test does.

What a wrong declaration costs: a test that depends on a declared path and that nothing above
catches is skipped when only that path changed. A README snippet check, a changelog-version test or
a test that validates `.github/workflows` is caught when it opens the file in its own test JVM. One
is skipped when it only asks whether the file exists or lists its directory, or when the file
reaches it from outside its JVM's view: a container or a server the test talks to, or the build
reading the file and passing it on. Every run that left a path out names it in the console, in
`decisions.tsv` (the `paths-ignored` note and the `input.yoriwake.change.ignored` list) and in
`explain.json`. To try a declaration before relying on it, run with
[`-Pyoriwake.observe`](#observing-before-you-select): the run applies it, runs every test, and lists
each failing test selection would have left out.

### The defaults

A build that sets nothing ignores these entries, matched after its own: `.github/`, `docs/`
(the root project's `docs` directory only), `**/README*`, `**/*.md`, `**/*.adoc`,
`**/RELEASE-NOTES*`, `**/RELEASE_NOTES*`, the docs-site sources `**/*.mdx`, `**/mkdocs.yml` and
`**/antora-playbook.yml`, and the binary-compatibility dumps `**/api/**/*.api`, which a check task
reads, not a test. So a commit that touches only documentation, a docs site, an API dump or CI
configuration runs nothing extra. Under a `src` directory, an `.api` file stays in the change set,
and the docs-site sources narrow as Markdown does.

One more default, `default:nested-build`, leaves out every file inside another build below the
root: a directory with its own settings file (on Maven, its own `pom.xml`) that this build neither
includes nor builds, build files included, as a sample or a tool kept beside the build. It does not
apply to a directory that an `includeBuild` names in any settings file of this build or of a build
it includes (`pluginManagement` blocks too), that holds or lies inside a project, a reported source
directory or an included build, or that lies under `src` or `buildSrc`; on Maven, to a module of
the reactor or a directory under `src`, such as an invoker test's project. A settings file that
names an included build by anything but a plain string leaves every such directory a build file.

`default:node-project` leaves out every file inside a Node project kept beside the build, such as a
web UI or an end-to-end suite: the shallowest directory below the root above the file that holds a
`package.json`, when it is no project of the build, holds or lies inside none, nor a reported
source directory or an included build, and lies under no `src` or `buildSrc`. A `package.json` at
the root makes no such directory, and a settings file that names an included build by anything but
a plain string turns this default off. Its build files stay, and on Maven anything under a `src`
directory stays. Its files also stay when the test task hands its test JVM the directory, or when
a compiled class of the task names `npm`, `npx`, `yarn` or `pnpm` (see the protections above).

A default entry has every protection above and the same read check, and two rules a declared entry
does not, since nobody vouched for it:

- `no-read-evidence`: every path a default matches stays in the change set unless the map recorded
  the reads of every test JVM. A declared entry is left as made instead.
- `task-input`: every path a default matches stays when the test task declares an input file of
  its own under the root project's directory, beyond its runtime classpath and test classes, such
  as `inputs.dir("docs")` or a file another task writes for the test to read. A stock `Test` task,
  JaCoCo's included, declares none.

The console and `decisions.tsv` name a default entry `default:docs/`. The defaults
leave the same tests exposed as a declaration does: one that only asks whether a README exists,
or that receives a `docs/` file through a container, a server or the build without the test task
declaring it, is skipped when only that file changed, as is one that runs `node` on an unchanged
script in a Node project that then reads the changed file. `pathIgnoreNodeStrict = true` (on Maven,
`<pathIgnoreNodeStrict>`) closes that gap: a Node project's files then also stay whenever a
compiled class of the task names `node`, which, being part of names such as `nodes` and `nodeId`,
keeps most such projects. Off by default. To turn them off, the declared entries
still applying:

```kotlin
yoriwake {
    pathIgnoreDefaults = false
}
```

### On Maven

A module's plugin `<configuration>` takes the same list, one child element per entry, relative to
the reactor root, `<pathIgnoreDefaults>` and `<pathIgnoreNodeStrict>`; a module with no plugin entry of its own takes the
root's. The defaults and every rule above apply alike. A directory the POM puts on the test
classpath as a resource or test resource is kept as `source-set`; one that is a module's own
directory, as commons-parent copies `NOTICE.txt`, keeps the files its `<includes>` name (all of
them when it names none). `task-input` never applies: Surefire and Failsafe declare no input
files, and a run compares the system properties file they read as it compares the rest of the
test JVM's environment. A TestNG suite file (`<suiteXmlFiles>`) outside `src` that an entry or a
default matches is left out like any other file, though Surefire reads it outside the test JVM.

```xml
<configuration>
  <pathIgnore><path>notes/**</path></pathIgnore>
  <pathIgnoreDefaults>true</pathIgnoreDefaults>
</configuration>
```

`notReadByTests` takes a list for the same purpose with none of this: its `*` crosses directories,
nothing is protected, no read is checked, and only a count is printed. It is deprecated: a build
that sets it is warned, and a later release removes it.

## Running what a selection skipped

A selecting run on a pull request leaves out the tests the change cannot reach. Later in the same
pipeline, `-Pyoriwake.complement` runs exactly those: every test but the ones the selecting run
shows it ran. The two runs together run every test once, for less time than running everything a
second time.

```
./gradlew test -Pyoriwake.select       # first: what the change reaches
./gradlew test -Pyoriwake.complement   # later, at the same commit: everything else
```

**Both runs must test the same code.** After a selecting run that narrowed, the task's map
directory holds `selection.tsv`: every test whose execution finished `SUCCESSFUL` or `FAILED`,
stamped with the commit, the task, the build, a digest of the test runtime classpath (what a
manifest `Class-Path` of a jar the build produced, or of a dependency read by its content, names
included) and one of the
task's configuration (its system properties, JVM arguments and test filters), and the test JVM's
Java version, vendor and VM, OS and architecture. A complement run uses the record only when every
field equals its own (its classpath looked at again after the task's own `doFirst` actions; see
[Generated files on the test classpath](#generated-files-on-the-test-classpath)) and its working
tree is clean, so a test is left out only when it already ran on this code, this way. A test that ran on other code says nothing about this code.

The classpath digest names a dependency in Gradle's module cache by its path below that cache,
which names its content, whether the cache is the Gradle user home's or the read-only dependency
cache `GRADLE_RO_DEP_CACHE` names: the two runs may read it from caches at other places, or one
from each. On Maven, a dependency from a read-only tail repository (`maven.repo.local.tail`) is
named by its path below that repository, as one in the local repository is, and read by its
content.

The configuration is read again right before the test JVM starts, after the task's own `doFirst`
actions, in both runs; the complement uses the record only when that reading equals the selecting
run's too. A system property or JVM argument that a `doFirst` sets differently in the two runs, or
in only one of them, makes the complement run every test as `complement-record-mismatch`. One set
there alike in both keeps the complement. Set what differs at configuration, or through a
`jvmArgumentProviders` entry, so the complement names it as soon as it starts.

That reading, and the last look at the classpath files, come from an action the plugin places
right before the task's own, behind every `doFirst`. A build that inserts an action of its own
between the two (into the task's `actions` list, before "Execute executeTests") could change either
unseen, so a selecting run that would leave tests out, and a complement run, run every test instead,
as `late-task-action`, and the selecting run leaves no record. Add the action with `doFirst`, which
runs before that look. The same holds for a build that wraps or replaces the task's own action. A
build that wraps every action of the task hides the plugin's too, and the plugin cannot tell what
follows its own there: what such a wrapper sets or writes after the plugin's last action is not seen.

A selecting run leaves no record, and removes an older one, when it ran everything, declined, ran
with fail-fast however it is set (`--fail-fast`, `failFast` in the task's configuration or in its
own `doFirst`; Gradle drops the results of tests that finish after the first failure), or
started or ended on a tree `git status` does not report clean, untracked files included. A test JVM
that died, a test an assumption aborted and a test its engine skipped are never listed, so they run
in the complement.

The flag takes two forms:

- **`-Pyoriwake.complement`** reads the record from this build's own map directories, for a
  complement run in the same checkout as the selecting run.
- **`-Pyoriwake.complement=<dir>`** reads it from a directory holding a copy of a build's
  `.gradle/yoriwake`, by task, for a complement run in another job. A relative path is resolved
  against the root project. Keep the directory outside the checkout: a file in it makes the tree
  not clean.

With `-Pyoriwake.trustedMaps`, only the second form is used: the map directory may come from a
cache a pull request wrote, and the record is outside the map's digest, so a bare
`-Pyoriwake.complement` runs every test as `complement-record-mismatch`.

A run that cannot use a record runs every test and records the map, as a run without the flag
does (a parallel suite under
[`recordSequentially`](#recording-a-parallel-suite-one-test-at-a-time) keeps its scheduling and
records nothing), and names why: `complement-no-record` when the task has none, `complement-record-mismatch`
when its stamp differs, naming the first field that does (the commit, the working tree, the task,
the build, the classpath, the configuration). A record from another test JVM is found in that JVM:
it runs every test without recording, and `decisions.tsv` notes `refusal-kind`
`complement-record-mismatch` with the property that differs. One that matches captures nothing, and
leaves the map and `selection.tsv` as they are:

```
[yoriwake] :test complemented the selecting run at 1a2b3c4d5e6f: 41 tests left out as already run, 1158 run; nothing was captured, and the map and selection.tsv are as they were.
```

`decisions.tsv` gives each test `ALREADY_RAN` (left out) or `NOT_ALREADY_RAN`. A parameterised
test, a test factory and a Kotest spec always run again, whatever the record lists, and so does a
test whose id the record does not hold exactly. Tests named with `--tests` run as named
(`tests-named`), and a [requested full run](#forcing-a-full-run) records as it does on a selecting
run. Passing the flag beside `-Pyoriwake.select` or `-Pyoriwake.observe` fails the build.

In CI, the complement is a later job of the same workflow run: it checks out the same commit (each
job of one run checks out `github.sha`, for a pull request its merge commit), on the same runner
image and JDK, and restores the selecting job's record outside the checkout:

```yaml
jobs:
  select:
    # ... a selecting job: yoriwake-action on a pull request, or ./gradlew test -Pyoriwake.select ...
    steps:
      # ...
      - uses: actions/upload-artifact@v4
        with:
          name: yoriwake-selection
          path: .gradle/yoriwake/*/selection.tsv
          include-hidden-files: true    # .gradle is a hidden directory
          if-no-files-found: ignore      # a run that ran everything leaves none

  complement:
    needs: select
    runs-on: ubuntu-latest              # the selecting job's runner image and JDK
    steps:
      - uses: actions/checkout@v4       # the same commit as the selecting job
      - uses: actions/setup-java@v5
        with: { distribution: temurin, java-version: '21' }
      - uses: gradle/actions/setup-gradle@v4
      - uses: actions/download-artifact@v4
        continue-on-error: true         # no record: the complement runs everything
        with:
          name: yoriwake-selection
          path: ${{ runner.temp }}/yoriwake
      - run: ./gradlew test -Pyoriwake.complement=${{ runner.temp }}/yoriwake
```

A matrix leg the stamp cannot tell apart from another, such as one set only by an environment
variable, needs a record per leg: name the artifact after the leg, and restore that leg's.

Each job compiles on its own, so the stamp matches only when the build's output on the classpath
comes out the same in both: compiled classes, processed resources and the entries of your own jars
do, but a file the build writes the time or the host into does not (a Spring Boot
`build-info.properties`, a `git.properties` with `git.build.time`), and every complement then runs
everything, naming the classpath. Write such values only in release builds, as for a
[selecting run](#generated-files-on-the-test-classpath).

What it cannot see:

- a file the test runtime classpath does not hold, such as a fixture git ignores that a test reads
  by its path. Changed between the two runs, it is in neither stamp: the classpath digest reads the
  content only of what the classpath holds;
- environment variables, which are in no stamp: a test that reads one runs with whatever the
  complement run has.

## Optimistic mode

`-Pyoriwake.mode=optimistic` beside `-Pyoriwake.select` runs fewer tests than the safe rule, and
only because that invocation asked for it. It drops the two windows a change opens in a shared test
JVM (`shares-jvm-changed-class` and `shares-jvm-changed-bytes`): a test that ran after the changed
class or its recompiled bytes first reached its JVM, and that reaches the change by no other rule,
is left out. Every other rule still runs its test: coverage of the change, a test the map has never
seen or does not record as passing, a pin, the unobserved and unpositioned windows. Every full run
and refusal stays.

```
./gradlew test -Pyoriwake.select -Pyoriwake.mode=optimistic
```

**When to use it:** an agent loop, or a daily CI job followed by a full run after merge. **When not
to:** a release gate, or a suite that depends on state a changed class leaves in its JVM: a context
built once and cached (Spring's test context, a `@WebMvcTest` slice), a static initialiser another
test reads, reflection over a class, or a test that reads class files. That state is what the two
windows exist for, and with them dropped such a test fails only on the full run.

In Groovy, a method an extension module or a category adds that shadows another (a GDK method or
one of your own) changes what a test's call does without the test executing the class that adds
it: Groovy's metaclass registry only loads that class. Such a test reaches the change through the
shared-JVM window alone, so optimistic mode leaves it out. So does a test that only reads a
changed constant or annotation (a scan, a condition, a reflective lookup), which the safe rule
selects through the same windows.

What it misses, measured at 0.10.0 (`aaad2f9`): replayed offline from the per-test rules recorded
on 354 narrowed generated edits in 37 open-source projects, it would have missed 18 of the 3,910
failures the two windows put at risk (0.46%), with dubbo, kafka, micrometer and opentelemetry-java
the suites over 5%: suites not to use it on. Not comparable with 0.9.0's 54 missed: its replay left
out 21 of glide's 31 edits, which this one covers; without glide, 17 were missed then and 16 now. How far it narrows: it ran 251,696 of the 650,157
tests the safe rule ran on those edits (61.3% fewer); on the 213 of them in single-JVM suites the
median ran 44.3 percentage points less of the suite, but the answer is per suite: 67 to 94 points
on grpc-java, camel, spring-test, spring-boot, dubbo, mockk, spring-security, moshi and
spring-framework; at most 6 on armeria, iceberg, junit5, kotlinx-serialization,
spring-boot-webmvc-test, spring-petclinic, conductor, micronaut-core and kestra. Shares of tests,
not of time. On the latest real commits of 12 projects it missed none of 6 failures at risk, a weak
figure on its own: few real commits break a test. [What each setting buys](#what-each-setting-buys-measured)
sets it beside the other settings.

What the run says and keeps:

- Every test the safe rule runs and this run left out is `LOOSENED` (excluded) in `decisions.tsv`,
  with its rule line unchanged; the record notes `mode` `optimistic`, and `explain.json` carries
  `mode` and the `loosened` tests with their rules.
- Each test task prints one line on every optimistic run, even when it left nothing out, summed
  over its forks, and says when the build sets no full-run policy:

  ```
  [yoriwake] :test: optimistic mode: 3 tests the safe rule runs were left out (shares-jvm-changed-class, shares-jvm-changed-bytes). Keep a full run after merge, nightly or before a release.
  ```

- It never captures, dates or refreshes the map, not when it narrows and not when it runs
  everything (a map of unknown age, a full-run kind, git failing to give a change set). A later
  safe run selects as if it never ran. Its own records still update: `decisions.tsv`,
  `selection.tsv`, the scheduled full run's count.
- `yoriwakeExplain<Task> -Pyoriwake.mode=optimistic` reports the optimistic selection and lists
  what it leaves out, with the rules that would have run each test.
- On a recording, observing or complement run the flag has no effect, and the run says so. A
  [full run requested or declined](#forcing-a-full-run) records and captures as usual, and tests
  named with `--tests` run as named; either says the mode was ignored. A `yoriwake.mode` a build
  script hands the test JVM is overwritten with the run's own.

The backstops are the [full-run branches and scheduled full runs](#forcing-a-full-run), and a
[complement run](#running-what-a-selection-skipped) at the same commit, which runs every
`LOOSENED` test. The value is read only from the command line: set in `gradle.properties` or
`ORG_GRADLE_PROJECT_yoriwake_mode`, it fails the build, so a release gate cannot inherit it.
`safe` is the default; any value but `safe` or `optimistic` fails the build. On Maven it is
`-Dyoriwake.mode`, read as a typed user property only; set in `.mvn/maven.config`, `MAVEN_ARGS`, a
`maven-user.properties`, a POM's `<properties>` or the plugin's `<configuration>`, it fails the
build naming the place. The rules are the same there; the figures above include three Maven projects
(camel, dubbo and jsoup).

## Maven

yoriwake also runs in Maven builds, for Surefire's `test` and Failsafe's `integration-test`. It is a
build extension: one entry in the root POM turns it on, and it needs JaCoCo's `prepare-agent` (and
`prepare-agent-integration` for Failsafe, whose JVMs otherwise take `prepare-agent`'s agent) as
Gradle needs the JaCoCo plugin. It needs Maven 3.9.0 or newer and Surefire or Failsafe 3.0.0 or
newer on the JUnit Platform. The plugin is on Maven Central from 0.4.0, signed with the same key as
the Gradle plugin.

```xml
<plugin>
  <groupId>io.github.zeuspizza</groupId>
  <artifactId>yoriwake-maven-plugin</artifactId>
  <version>VERSION</version>
  <extensions>true</extensions>
</plugin>
```

- **Flags** are user properties with the Gradle names: `-Dyoriwake.select`, `-Dyoriwake.observe`,
  `-Dyoriwake.complement`, `-Dyoriwake.fullRun`, `-Dyoriwake.base`, `-Dyoriwake.mode` (command
  line only; see [Optimistic mode](#optimistic-mode)), `-Dyoriwake.trustedMaps`,
  `-Dyoriwake.isolatedCapture`, `-Dyoriwake.isolatedCaptureForks=<N>` (or `cores`, with
  `isolatedCapture` only), `-Dyoriwake.isolatedCaptureBudget` (accepted; records shared),
  `-Dyoriwake.recordSequentially`, `-Dyoriwake.narrowDependencies`,
  `-Dyoriwake.narrowLineOnlyChanges`, the audit's
  `-Dyoriwake.audit.measureToll` with its two timings, and `-Dyoriwake.alwaysRun=<glob>[,<glob>…]`
  for one run. The off switch is `-Dyoriwake.enabled=false`; Gradle's `yoriwake.disabled` is not
  read here.
- **Settings** go in the plugin's `<configuration>`, read from the first module of the build that
  declares the plugin, usually the root POM: `<enabled>`, `<fullRunBranches>` (one `<branch>`
  each), `largeChangeThreshold`, `fullRunEveryBuilds`, `fullRunEveryDays`. `<alwaysRun>` (one
  `<pattern>` each) is read per module, beside `-Dyoriwake.alwaysRun`; a pattern that pins every
  test fails the build, as on Gradle. `<environmentInclude>` and `<systemPropertyIgnore>` (one name
  per child element, `<variable>DB_MODE</variable>`, `<property>build.*</property>`) and
  `<recordSequentially>`, `<narrowDependencies>` and `<narrowLineOnlyChanges>` are read per module
  too, a module with no plugin entry of its own taking the root's; the `-D` of the same name
  overrides each of the last three. `<pathIgnore>`, `<pathIgnoreDefaults>`, `<pathIgnoreNodeStrict>`, `<stampedFiles>`,
  `<stampedConstants>`, the deprecated `<notReadByTests>` (one `<path>` each) and `<dependsOn>`
  (one `<entry>` each, `default-test=/docker/**`: a Surefire or Failsafe execution's id for
  Gradle's `Test` task) are read the same way, with no `-D` form ([on Maven](#on-maven)). An
  entry a parent POM hands a module without that execution is unused there; one whose id no
  execution of the build has is unused too, with a warning naming it.

  ```xml
  <configuration>
    <environmentInclude><variable>DB_MODE</variable></environmentInclude>
    <systemPropertyIgnore><property>build.*</property></systemPropertyIgnore>
    <recordSequentially>true</recordSequentially>
  </configuration>
  ```

- **`-Dtest`** (or `-Dit.test` for Failsafe) makes a selecting run run every test it names
  (`tests-named`), as `--tests` does on Gradle.
- **Not on Maven**: `narrowPlainRunners`.
- **Recording a parallel suite**: under `recordSequentially`, a recording run turns Jupiter's and
  Vintage's parallel switches off through `<properties><configurationParameters>`, which outrank
  every other route, and each test JVM confirms it before recording. Any other run (selecting,
  observing or complement) keeps the suite's scheduling, decides as usual and records nothing, so
  only a recording run refreshes that map; the build's JaCoCo agent stays on, so it still pays the
  toll.
- **Plain JUnit 4 is not captured on Maven**: an execution on Surefire's or Failsafe's JUnit 4
  provider records no coverage, so it builds no map and every run of it runs every test; its warning
  says so. Run the JUnit 4 tests on the JUnit Platform (`org.junit.vintage:junit-vintage-engine`)
  to be captured.
- **JaCoCo's agent** may reach the test JVM through `JAVA_TOOL_OPTIONS` or `JDK_JAVA_OPTIONS`
  instead of the `argLine`, set in the execution's `<environmentVariables>` or in Maven's own
  environment: the execution captures, and its map records the scope that agent was given. A
  second JaCoCo agent beside the first fails the test JVM at start (`duplicate class definition
  for java.lang.$JaCoCo`), with or without yoriwake.
- **Maps** live under `.yoriwake/yoriwake/` at the reactor root, one per execution, and survive
  `mvn clean`; yoriwake writes a `.gitignore` into `.yoriwake/`. Surefire and Failsafe executions
  of a module keep separate maps.
- **A licence check that walks the root module's tree** sees `.yoriwake/` too, which `.gitignore`
  does not hide from it: `com.mycila:license-maven-plugin` fails `check` on its files and adds
  headers to some with `format`. Add `<exclude>.yoriwake/**</exclude>` to its `<excludes>`; until
  then each build prints a warning naming the plugin.
- **Develocity's workspace id** (`.mvn/.develocity/develocity-workspace-id`), untracked, is build
  state, as `.yoriwake/` is: it neither forces a selecting run nor keeps a complement run from
  narrowing. An untracked file of that name in a nested module's `.mvn/.develocity/` directory is
  passed over the same way, but counts when it appeared or its content changed since the map was
  captured, as an ignored file does. Tracked, a change to it forces like any other path.
- **Maven 4's project local repository** (`.mvn/target/project-local-repo`), which Maven 4 writes
  into a project with no `.mvn` directory and no `root="true"` POM, is build state too. Maven's own
  `session.rootDirectory`, set once that directory exists, is compared neither with the test JVM's
  environment nor by a complement run, so a complement after the selecting run that created the
  directory still narrows. `session.topDirectory`, the directory Maven was started from, is not
  compared with the test JVM's environment either: a test that reads it runs with another value,
  when Maven is started elsewhere, without being selected for it. A complement run still compares
  it.
- **CI**: cache `.yoriwake/` as the [recipe](#without-the-action) caches `.gradle/yoriwake`, leaving
  out `.yoriwake/yoriwake/*/raw` and `.yoriwake/yoriwake/*/selection.tsv`. yoriwake-action runs
  Gradle only.
- **Other modules**: an execution reaches a reactor module its build names anywhere: a dependency
  of any scope, an annotation processor path, a plugin, extension or plugin dependency, coordinates
  in any plugin's configuration, or a path into it, or above it, among what the fork is handed: its
  `argLine`, added classpath, classes directories, working directory, system properties, the
  provider's `<properties>` (JUnit Platform's `configurationParameters` among them) and
  environment, and the invocation's `-D` properties, or a source or resource root of its own or of
  a module it reaches (build-helper's, the compiler's `compileSourceRoots`, `<sourceDirectory>`,
  `<resources>`) that lies in it or above it. A `<resources>` or `<testResources>` root of the
  model that lies above it reaches it only when one of its `<includes>` can select a file in it:
  one without includes, or with a `%regex[...]` include, reaches every module under it; excludes are
  not read. Edits to the others' sources are left out as on Gradle. An expression there that the build's properties cannot resolve leaves them in. Their POMs
  and other files under `src/` are left out too when no class or resource of the execution names
  them (a resource no test read does not count, as on Gradle), no path any value of the module's
  effective `<build>` or `<properties>`, or a file that
  activates a profile of its POM or a parent's, holds lies in them or above them, they are not
  upstream of the module in the reactor, and the POM, in either revision, is not a parent, BOM,
  aggregator or `maven-plugin`, declares no build extension, names no path outside its module (`..`,
  an absolute path, `${project.parent.basedir}`, `${maven.multiModuleProjectDirectory}`, the
  session) and keeps its plugins. A plugin already declared and unchanged that changes another
  module from a value the POM sets is not seen. `session.rootDirectory` and `session.topDirectory`,
  which Maven 4 hands every fork, name no module when they are the reactor root or above it: a test
  that walks from them to another module's POM or `src/` file is not selected for its edits, as a
  Gradle test handed the repository root is not.
- **`-pl` and `-am`**: a module built against a module of the same reactor that this invocation
  did not build gets its bytes from a repository, not the checkout, so it neither captures nor
  selects (`reactor-module-from-repository`). Build it with `-am`. Which module a changed file
  belongs to does not depend on `-pl`: every module of the reactor counts, built or
  not. Run from a module's directory, or with `-f <module>/pom.xml`, the reactor is that module:
  with a `.mvn/` directory at the reactor root the maps stay the root's and each other module, with
  a POM of its own, is a build this one does not include, whose files are left out
  (`default:nested-build`); without one, the module's directory is the root, with maps of its own.
- **Goals**: `mvn yoriwake:audit` and `mvn test-compile yoriwake:explain` are `yoriwakeAuditTest`
  and `yoriwakeExplain`, `mvn test-compile yoriwake:doctor` is
  [`yoriwakeDoctor`](#checking-a-build-before-its-first-run) (without `test-compile`, what needs
  compiled resources is not checked), `mvn test-compile yoriwake:query` and `mvn yoriwake:mcp-setup` are
  `yoriwakeQuery` and `yoriwakeMcpSetup` ([For coding agents](#for-coding-agents)), and
  `mvn yoriwake:replay` is `yoriwakeReplay` ([Replaying on Maven](#replaying-on-maven));
  `-Dyoriwake.execution=<id>` picks one execution. `explain` compares the
  environment as the selecting run would, so pass it the same `-D` values, and names the variables
  the tests read that are not compared.
- **Declined**: such an execution runs every test, captures nothing, and names its token on the
  console:
  - the whole build, on Maven below 3.9.0 or a pre-release (`maven-version`);
  - Surefire or Failsafe below 3.0.0 (`surefire-version`), a POM that gives it the junit3, junit4,
    junit47 or testng provider (`surefire-legacy-provider`), or `forkCount=0`
    (`surefire-in-process`);
  - no JaCoCo agent execution for its goal, or an `argLine` that drops the agent while neither
    `JAVA_TOOL_OPTIONS` nor `JDK_JAVA_OPTIONS` hands it to the test JVM (`no-jacoco-plugin`), a
    skipped one (`jacoco-disabled`), or no packages found in the reactor's sources
    (`no-packages-derived`);
  - tests that may run concurrently in one JVM (`in-jvm-parallelism`), unless `recordSequentially`
    covers them: JUnit Jupiter and Vintage on the JUnit Platform only;
  - an execution Develocity distributes or selects for (`develocity-test-distribution`,
    `develocity-test-selection`, `develocity-undetermined`), and every execution while the Apache
    build cache extension is on (`maven-build-cache`; `-Dmaven.build.cache.enabled=false` turns it
    off for a run). With Develocity loaded, its build cache is told not to restore the test goals.

  An execution whose JaCoCo agent also reaches a declined one is declined with it, under the same
  token.

## What each setting buys, measured

Measured at 0.10.0 (`aaad2f9`) on two samples, on GitHub's shared runners. Generated edits: 460
single-file changes that break tests, in 39 open-source Gradle and Maven projects, each selected
against a map recorded with each setting. Real commits: the 20 latest first-parent commits of 12
projects ([per project](#real-commits-per-project)), each selected against its parent's map and
checked against its own full run; 0.9.0 measured 34, so the real-commit columns do not compare
with its figures. Rows of one sample, not rates.

| Setting | Projects | Changes | Failures missed | Tests selected per change (median) | Share of suite (median) | Recording time vs default | Real commits: test executions of full | Real commits: missed of at risk |
|---|--:|--:|--:|--:|--:|---|--:|--:|
| Default (shared recording) | 39 | 460 (354 narrowed) | 0 of 5,064 | 1,523 | 100.0% | 1x | 73.1% | 0 of 6 |
| Isolated recording (`isolatedCapture`), forks 2, 4 | 34 | 407 (334 narrowed) | 9 of 4,736 (9 order-dependent) | 676 | 65.8% | 4.06x (median of 34 projects) | 28.8% | 0 of 1 |
| &nbsp;&nbsp;default on the same rows |  | 407 (321 narrowed) | 0 of 4,736 | 1,523 | 100.0% |  |  |  |
| Isolated-capture budget (`isolatedCaptureBudget`), 2x | 18 | 227 (212 narrowed) | 5 of 2,570 (5 order-dependent) | 797 | 83.4% | 1.27x (median of 18 projects) | not measured | not measured |
| &nbsp;&nbsp;default on the same rows |  | 227 (200 narrowed) | 0 of 2,570 | 1,013 | 100.0% |  |  |  |
| Optimistic mode (`mode=optimistic`) | 37 | 354 (354 narrowed) | 18 of 3,917 | 210 | 31.8% | same as default (records nothing of its own) | 69.5% | 0 of 6 |
| &nbsp;&nbsp;default on the same rows |  | 354 (354 narrowed) | 0 of 3,917 | 1,220 | 100.0% |  |  |  |

- **Failures missed:** the induced failures a setting's selection did not run, of those induced on
  the same changes; only a change that narrowed could miss one. The default missed none. Every miss
  of the isolated recording and the budget is an [order-dependent test](#what-is-not-supported): it
  passes alone and fails only in the order the narrowed run put it in. Optimistic mode's misses are
  the cost it is chosen for.
- **Each setting is compared on the changes both it and the default measured**, with the default's
  figures on those changes beneath it. Isolated recording and the budget are Gradle-only here:
  camel, dubbo and jsoup are Maven projects. Isolated recording has no result for
  bitwarden-android and kotest, the budget none for anki-android, detekt, duckduckgo-android,
  gradle, grpc-java, iceberg, junit5, kafka, Kafka's `core` module, kotest, kotlinx-serialization,
  ktlint, moshi, okhttp, spring-boot, spring-boot-webmvc-test, spring-framework and spring-test.
  mockito's two builds have none at all: every selecting run there ran all tests on Kotlin's live
  daemon session file (see [What is not supported](#what-is-not-supported)). The budget row is the
  first budgeted recording after a shared one. Optimistic mode is replayed offline from each
  narrowed change's decision record; unlike 0.9.0's, it covers all of glide's edits, so its misses do
  not compare with 0.9.0's 55.
- **Tests and shares count tests, not time.** The default's median share is 100% because most
  changes still ran the whole suite; a narrowed run also keeps its fixed costs (configuration,
  compilation, JVM start).
- **Recording time** is each project's recording with the setting over its shared recording in the
  same job, the median of those ratios.
- **Real commits** rarely break a test: 6 failures were at risk over the 12 projects, 4 of them in
  commons-io. "0 missed" there is weak alone; the generated edits stay the figure for what a
  setting misses. The isolated row there is resilience4j's 20 commits alone, and optimistic mode's
  counts the commits it answered, all 224.
- **Where a miss was possible:** over the 44 projects of the same run, the default's selections
  left out tests on 88 changes that broke tests; 935 failures were induced there and none was
  missed.

### Real commits, per project

The default setting's real-commit figures above, per project, at 0.10.0 (`aaad2f9`): the 20 latest
first-parent commits of each project's default branch, each selected against its parent's map and
checked against its own full run. Fewer executions is the share of test executions the selection
did not run, pooled over the project's commits; at risk is the tests that fail at a commit and
passed at its parent. One run each. This run measured 12 projects; the 34 of 0.9.0's run follow
below it, unchanged.

| Project | Commits measured | Narrowed | Test executions selected / full | Fewer executions | Missed of at risk |
|---|--:|--:|--:|--:|--:|
| camel | 20 | 0 | 7,260 / 7,260 | 0.0% | 0 of 0 |
| commons-io | 15 of 20 | 14 | 19,135 / 115,439 | 83.4% | 0 of 4 |
| dubbo | 20 | 14 | 23,639 / 23,849 | 0.9% | 0 of 0 |
| duckduckgo-android | 17 of 20 | 0 | 131,922 / 131,922 | 0.0% | 0 of 0 |
| fineract | 20 | 5 | 63,628 / 65,819 | 3.3% | 0 of 0 |
| grpc-java | 20 | 14 | 10,528 / 30,375 | 65.3% | 0 of 0 |
| httpcomponents-client | 20 | 12 | 55,284 / 61,729 | 10.4% | 0 of 1 |
| jsoup | 20 | 10 | 26,073 / 52,271 | 50.1% | 0 of 0 |
| jsoup, Failsafe tests | 20 | 7 | 759 / 1,100 | 31.0% | 0 of 0 |
| moshi | 20 | 16 | 5,057 / 25,285 | 80.0% | 0 of 0 |
| resilience4j | 20 | 13 | 1,740 / 4,965 | 65.0% | 0 of 1 |
| shenyu | 12 of 20 | 1 | 130,944 / 130,945 | 0.0% | 0 of 0 |
| All 12 | 224 of 240 | 106 | 475,969 / 650,959 | 26.9% | 0 of 6 |

The median project ran 20.7% fewer test executions; camel, duckduckgo-android and shenyu ran every
test on every commit. All 6 failures at risk were in a test class the commit left alone, the only
kind a selection can leave out; 5 of them on a commit that narrowed. camel and dubbo are measured on
one module each (camel's core/camel-util, dubbo's dubbo-common). A commit is left out when it or its
parent did not build (duckduckgo-android 3, commons-io 2) or when the project's time ran out (shenyu
8, commons-io 3). A test that fails at both a commit and its parent, or only beside other classes
and passes alone, is not at risk. shenyu's selecting runs counted one test execution fewer than its
full runs. resilience4j with isolated recording: 20 commits, 1,429 / 4,965 (71.2% fewer), 0 of 1 at
risk.

At 0.9.0 (`f924ecf`), the 20 latest first-parent commits of 34 projects (10 of bitwarden-android
and iceberg), measured the same way:

| Project | Commits measured | Narrowed | Test executions selected / full | Fewer executions | Missed of at risk |
|---|--:|--:|--:|--:|--:|
| anki-android | 14 of 20 | 0 | 64,328 / 64,328 | 0.0% | 0 of 0 |
| apache-groovy | 10 of 20 | 2 | 9,216 / 11,020 | 16.4% | 0 of 0 |
| armeria | 20 | 0 | 16,900 / 16,900 | 0.0% | 0 of 0 |
| bitwarden-android | 10 | 0 | 75,379 / 75,379 | 0.0% | 0 of 0 |
| commons-io | 19 of 20 | 17 | 26,119 / 145,476 | 82.0% | 0 of 3 |
| conductor | 20 | 7 | 23,765 / 23,961 | 0.8% | 0 of 0 |
| detekt | 20 | 7 | 48,179 / 74,078 | 35.0% | 0 of 0 |
| glide | 19 of 20 | 9 | 27,590 / 29,669 | 7.0% | 0 of 0 |
| grails-core | 20 | 4 | 18,708 / 23,340 | 19.8% | 0 of 0 |
| grpc-java | 20 | 12 | 12,118 / 30,281 | 60.0% | 0 of 0 |
| httpcomponents-client | 20 | 12 | 53,374 / 60,640 | 12.0% | 0 of 0 |
| iceberg | 10 | 5 | 82,455 / 82,470 | 0.0% | 0 of 0 |
| jsoup | 20 | 10 | 26,073 / 52,271 | 50.1% | 0 of 0 |
| junit5 | 18 of 20 | 0 | 58,986 / 58,986 | 0.0% | 0 of 0 |
| kafka | 20 | 14 | 278,918 / 280,549 | 0.6% | 0 of 1 |
| kestra | 20 | 1 | 92,652 / 94,249 | 1.7% | 0 of 2 |
| kotest | 20 | 0 | 72,331 / 72,331 | 0.0% | 0 of 0 |
| kotlinx-serialization | 20 | 0 | 1,580 / 1,580 | 0.0% | 0 of 0 |
| ktlint | 20 | 5 | 44,117 / 56,477 | 21.9% | 0 of 0 |
| micrometer | 20 | 13 | 15,499 / 22,122 | 29.9% | 0 of 10 |
| micronaut-core | 20 | 2 | 162,258 / 162,568 | 0.2% | 0 of 0 |
| mockito | 20 | 6 | 32,460 / 46,356 | 30.0% | 0 of 0 |
| mockk | 20 | 0 | 21,928 / 21,928 | 0.0% | 0 of 1 |
| moshi | 20 | 16 | 5,057 / 25,284 | 80.0% | 0 of 0 |
| okio | 20 | 14 | 61,177 / 99,479 | 38.5% | 0 of 0 |
| opentelemetry-java | 20 | 2 | 5,840 / 6,476 | 9.8% | 0 of 0 |
| resilience4j | 20 | 10 | 2,483 / 4,965 | 50.0% | 0 of 1 |
| rxjava | 20 | 2 | 255,885 / 276,173 | 7.3% | 0 of 0 |
| shenyu | 17 of 20 | 0 | 179,517 / 179,516 | 0.0% | 0 of 0 |
| spring-boot-webmvc-test | 20 | 8 | 828 / 1,280 | 35.3% | 0 of 0 |
| spring-framework | 20 | 1 | 46,006 / 48,380 | 4.9% | 0 of 3 |
| spring-petclinic | 17 of 20 | 1 | 1,293 / 1,299 | 0.5% | 0 of 0 |
| spring-security | 20 | 10 | 43,618 / 73,612 | 40.7% | 0 of 0 |
| spring-test | 20 | 1 | 75,188 / 79,065 | 4.9% | 0 of 0 |
| All 34 | 634 of 660 | 191 | 1,941,825 / 2,302,488 | 15.7% | 0 of 21 |

The median project ran 7.2% fewer test executions; eight ran every test on every commit. Of the 21
failures at risk, 20 were in a test class the commit left alone, the only kind a selection can
leave out; 12 of them on a commit that narrowed. A commit is left out when it or its parent did not
build (apache-groovy 10, spring-petclinic 3, anki-android 3, junit5 2, glide 1), when the project's
time ran out (anki-android 3, commons-io 1, shenyu 2), or when its selection failed (shenyu 1).
A test that fails at both a commit and its parent, or only beside other classes and passes alone,
is not at risk. shenyu's selecting runs counted one test execution more than its full runs.
resilience4j with isolated recording:
20 commits, 2,172 / 4,965 (56.3% fewer), 0 of 1 at risk.

Not measured in 0.9.0's run: camel and dubbo (Maven projects measured on one module, which the
commit replay did not walk then); arrow and gradle (their runners failed before any result was kept);
duckduckgo-android (the replay could not prepare any of its 20 commits: a file it removes before
each run no longer exists there); fineract (19 of 20 parents' recording runs ran out of test heap,
the cause not known then; 1 timed out); okhttp (its latest commits enable Gradle Isolated Projects,
which yoriwake does not support); spring-boot (a full run took over an hour, the replay's limit per
run, on every parent tried). camel, dubbo, duckduckgo-android and fineract are in 0.10.0's table
above.

At 0.7.0 (`02e5ef6`), over longer windows of eight projects:

| Project | Commits measured | Narrowed | Test executions selected / full | Fewer executions | Missed of at risk |
|---|--:|--:|--:|--:|--:|
| commons-io | 174 of 197 | 79 | 647,116 / 1,087,201 | 40.5% | 0 of 181 |
| grails-core | 50 | 4 | 29,073 / 31,603 | 8.0% | 0 of 0 |
| grpc-java | 50 | 29 | 31,773 / 75,619 | 58.0% | 0 of 0 |
| httpcomponents-client | 166 of 200 | 73 | 343,870 / 399,904 | 14.0% | 0 of 0 |
| jsoup | 200 | 32 | 319,604 / 377,142 | 15.3% | 0 of 6 |
| moshi | 50 | 7 | 54,354 / 63,203 | 14.0% | 0 of 0 |
| resilience4j | 50 | 27 | 5,626 / 12,201 | 53.9% | 0 of 1 |
| shenyu | 190 of 200 | 0 | 605,684 / 605,684 | 0.0% | 0 of 182 |
| All eight | 930 | 251 | 2,037,100 / 2,652,557 | 23.2% | 0 of 370 |

commons-io's commits follow its first-parent history. A commit whose parent did not build is left
out (httpcomponents-client 34, shenyu 10), as are 23 of commons-io's. grpc-java with isolated
recording: 33 of 50 narrowed, 27,500 / 75,619 (63.6% fewer), 0 of 0 at risk.

## For coding agents

A coding agent, or any script, can ask which tests a change needs, and why, without running them:

```bash
./gradlew yoriwakeQuery                                   # the pending change
./gradlew yoriwakeQuery --file=src/main/java/a/Foo.java   # as if Foo.java changed too
mvn -o -q test-compile yoriwake:query -Dyoriwake.query.files=lib/src/main/java/a/Foo.java
```

Each test task (on Maven, each Surefire and Failsafe execution) writes `query.json` beside its map,
or into `--output-dir` (`-Dyoriwake.query.outputDir`), which belongs outside the working tree or in
an ignored directory: a file the query leaves untracked there is a change the next run forces on. It takes the selecting run's own steps on a
copy of the map and decides each test through the test JVM's own rule, as `yoriwakeExplain` does,
so it runs no test and leaves the map, the change set and `explain.json` as they were. It runs the
build's own configuration and compilation, which can do anything the build can; yoriwake's own code
opens no connection.

Options, each repeatable where it names a list: `--file` (a path, relative to the build's root, to
the repository, or absolute), `--class` (a class; its source file in any project of the build),
`--patch` (a unified diff file; both sides of each file it touches), `--test-task`, `--output-dir`,
`--limit`, `--variants` (see `variants` below), or `--request`, a file holding them,
which is how the MCP server passes them. On Maven:
`-Dyoriwake.query.files`, `classes` (comma-separated), `patch`, `outputDir`, `limit`, `variants`, or
`request`; there a `narrowDependencies` variant decides as the build's own settings do, since a query
on Maven judges no dependency bump. What they name only joins the pending change, every edit since the map's capture: the run
executes the whole working tree, so an answer for one file alone would name fewer tests than it
runs. A class no project's sources hold is listed in `inputs.unresolved`. Ask after editing where
you can: a file asked about before its edit is judged on the bytes it has now, and an edit to a
constant, an inline function or an annotation can make the run wider than the answer.

`query.json`, version 1:

| Field | Meaning |
|---|---|
| `task`, `pluginVersion`, `base`, `mapCommit`, `mode` | Which task, which plugin, against which commit, the map's capture commit, the mode |
| `selectable` | False when yoriwake neither captures nor selects for the task (declined, no agent on the classpath): every test runs |
| `fullRun`, `fullRunKind`, `refusalKind`, `reason` | Whether, and why, every test runs; the tokens `explain.json` uses |
| `run` | `selected`, or `everything`. With `everything` there is no `tests` field at all, so a reader that iterates it fails rather than running nothing |
| `tests` | Each test the run includes: `id`, `className`, `verdict` and `rules`, the reason and rule tokens `decisions.tsv` writes for it. A template's or factory's invocations are listed once, as the template |
| `known`, `selected`, `truncated` | How many tests the map knows, how many the run includes, whether `--limit` cut `tests` |
| `inputs` | What was asked: `files`, `classes`, `patchPaths`, `unresolved`, and `unedited`: the paths asked for that git does not report changed. They count as changed, but their classes are still the capture's, so the answer is not `complete` |
| `changedClasses`, `unmappablePathsSample` | How many classes changed; the paths no class maps to, which force |
| `alsoRuns` | What the run decides only when its tests start, which no list can name: `notInMapClasses` (test output classes no map id names: new test classes, and helpers), `changedTestClasses` (known test classes whose source changed, which may hold a new test), `alwaysRunPatterns`, `tags` (the pin and declared-dependency tags found on the test runtime classpath), `tagScanIncomplete` |
| `complete`, `incompleteReasons` | Whether the run runs only the listed tests, and if not, why |
| `runCommand` | The command that executes the selecting run of this task |
| `variants` | Only with `--variants`: each setting asked for, by name, decided from the same map and change set as the build's own settings with that setting's flags on, as a run with those flags decides it. A name is `default` or flags joined by `+` (`optimistic`, `narrowDependencies`, `narrowLineOnlyChanges`, `narrowPlainRunners`), such as `--variants=default,optimistic,narrowDependencies+narrowLineOnlyChanges`. Each holds `fullRun`, `fullRunKind`, `reason`, `known`, and when not a full run `selected`, `tests` (ids only) and `alsoRuns` (`notInMapClasses`, `changedTestClasses`) |

`complete: false` is the normal state of a real build, since helper classes land in
`notInMapClasses`. A task off the JUnit Platform (plain JUnit 4 without `narrowPlainRunners`,
TestNG) answers that every test runs, as its selecting run does. `complete: false` means the list is not the whole run, and `complete: true` is no licence to run
the list some other way either: **execute with `runCommand`**, never by turning `tests` into
`--tests` patterns, which miss the tests only the run can name. The answer covers what the build
settles at configuration; a task action that switches on parallelism later is seen only by the run.

### The MCP server

The plugin carries a small Model Context Protocol server, with no dependencies, that makes the
query a tool call in any MCP client:

```bash
./gradlew yoriwakeMcpSetup      # or: mvn yoriwake:mcp-setup
```

extracts it to `.gradle/yoriwake-mcp/yoriwake-mcp.jar` (`.yoriwake/yoriwake-mcp/` on Maven) and
prints the configuration to add to the project's .mcp.json:

```json
{"mcpServers": {"yoriwake": {"command": "java", "args": ["-jar", ".gradle/yoriwake-mcp/yoriwake-mcp.jar", "serve"]}}}
```

The server speaks MCP over stdio, revisions 2026-07-28 and 2025-11-25, and offers one tool,
`yoriwake_select_tests` (`files`, `classes`, `patch`, `base`, `testTask`, `limit`). A call runs
`yoriwakeQuery` (on Maven, `test-compile yoriwake:query`) offline in the build it was started in,
fixed when it starts (`--project <dir>`, else its working directory): no call can point it at
another checkout, and a value starting with `-` is refused, so none can become a build switch. It
returns every task's answer, the projects that wrote none (`unanswered`: every test of them runs),
whether the whole answer is `complete`, and one `runCommand` for every task with tests to run. A
failed or timed-out build (300 seconds) is a tool error, never an empty answer; so is a class no
project holds. A list cut at `limit` (500 by default) is saved whole to `last-query.json` beside the
jar. The tool is not marked read-only: a call runs the build's own code, so a client asks before
each call unless you allow it. Run `yoriwakeMcpSetup` again after upgrading the plugin; the server
refuses to answer for a plugin of another version.

An agent's loop: ask before editing, with the files about to change; edit; ask again with no input;
run the answer's `runCommand`; on `run: "everything"`, read `reason` before running the whole
suite. For the project's instructions to coding agents:

```text
Before and after editing, call yoriwake_select_tests (or ./gradlew yoriwakeQuery).
Run the tests with the answer's runCommand, never with --tests built from its list.
complete: false is normal: the run also runs tests the list cannot name.
run: "everything" means the whole suite; read reason first.
```

## Properties and tasks

Every property is a Gradle project property: `-P<name>` on the command line or in
`gradle.properties`, except `yoriwake.mode`, which only the command line may set. A switch is on when bare (`-Pyoriwake.select`) or `true`, off when absent or
`false`; any other value fails the build.

| Property | Meaning |
|---|---|
| `yoriwake.select` | Select. Without it nothing is ever skipped; a run only captures. |
| `yoriwake.fullRun` | On a selecting run, run every test and record the map instead. See [Forcing a full run](#forcing-a-full-run). |
| `yoriwake.observe` | Run every test, record the map, and report what selection would have left out. Not with `yoriwake.select`. See [Observing before you select](#observing-before-you-select). |
| `yoriwake.complement[=<dir>]` | Run every test but those the selecting run at this commit ran, from this build's record or from a saved `.gradle/yoriwake` in `<dir>`. Not a switch: bare or `true` reads this build's own record, `false` is off, any other value is a directory. Not with `yoriwake.select` or `yoriwake.observe`. See [Running what a selection skipped](#running-what-a-selection-skipped). |
| `yoriwake.mode=safe\|optimistic` | On a selecting run, `optimistic` drops the shared-JVM windows the change opens and runs fewer tests than the safe rule. Command line only. See [Optimistic mode](#optimistic-mode). |
| `yoriwake.base=<ref>` | What to diff against. Defaults to the merge base with the branch upstream, widened to the map's age. Must be a single commit, not a range. |
| `yoriwake.alwaysRun=<glob>[,<glob>…]` | Tests that may never be skipped, for this run. |
| `yoriwake.trustedMaps=<file>` | Narrow only from a map whose digest the file lists. See [Who can write the map you restore](#who-can-write-the-map-you-restore). |
| `yoriwake.disabled` | Leave the build entirely alone: nothing scoped, injected, captured or selected. |
| `yoriwake.trial` | Through the init script: run every test task in full, recording, and report whether each recorded. See [Try it without editing your build](#try-it-without-editing-your-build). Refuses `yoriwake.select` and `yoriwake.observe`. |
| `yoriwake.narrowPlainRunners` | Let a selecting run of a plain JUnit 4 task leave out whole test classes. Overrides the build's `narrowPlainRunners`; `=false` turns it off. See [Narrowing plain JUnit 4 by class](#narrowing-plain-junit-4-by-class). |
| `yoriwake.narrowDependencies` | Judge a changed build file by its text when the map records no test inputs. Overrides the build's `narrowDependencies`; `=false` turns it off. See [Dependency bumps](#dependency-bumps). |
| `yoriwake.narrowLineOnlyChanges` | Let a selecting run narrow an edit that changes only comments, blank lines or line breaks. Overrides the build's `narrowLineOnlyChanges`; `=false` turns it off. See [Line-only changes](#line-only-changes). |
| `yoriwake.isolatedCapture` | Record the map with a fresh test JVM per test class. Slower to record, narrower to select; a selecting run is unchanged. See [Recording each test class in its own JVM](#recording-each-test-class-in-its-own-jvm). |
| `yoriwake.isolatedCaptureForks=<N>` | With `yoriwake.isolatedCapture`: run up to `<N>` test JVMs at a time, or the machine's processors for `cores`, while recording in isolation; never fewer than the build's own. Off by default, and does nothing without `isolatedCapture`. See [Recording each test class in its own JVM](#recording-each-test-class-in-its-own-jvm). |
| `yoriwake.isolatedCaptureBudget=<n>x` | Let a recording run take up to n times a shared recording, wall clock, and record the test classes the previous map ranks widest each in its own JVM. `1x` (the default) is off; `isolatedCapture` wins. See [Isolating only the widest classes, within a budget](#isolating-only-the-widest-classes-within-a-budget). |
| `yoriwake.recordSequentially` | Record a suite that runs tests in parallel inside one JVM by running them one at a time; selecting runs keep its parallel scheduling. Overrides the extension's `recordSequentially`. |
| `yoriwake.audit.measureToll` | With the audit: answer the payback question from two supplied timings. `-D` on Maven. |
| `yoriwake.audit.instrumentedSeconds=<s>` | With `measureToll`: a full instrumented run's duration. `-D` on Maven. |
| `yoriwake.audit.uninstrumentedSeconds=<s>` | With `measureToll`: the same run with `yoriwake.disabled` (`-Dyoriwake.enabled=false` on Maven). |
| `yoriwake.replay=<dir>` | Where `yoriwakeDoctor` reads a replay's table; default `build/yoriwake-replay`. See [Settings measured on your history](#settings-measured-on-your-history). |

`yoriwake.internal.*` properties exist for this project's own measurements and are unsupported:
they may change or disappear in any release.

[`scripts/measure-toll.sh`](../scripts/measure-toll.sh) `<dir> <task>` runs both timed builds and
then the audit with them. It runs your suite twice. On a Maven build (a `pom.xml` and no Gradle
wrapper) it takes a goal, `<dir> verify -pl <module>`, runs `./mvnw` or `mvn`, and calls
`mvn yoriwake:audit`; the timings are the whole invocation's, so the audit answers only when it
audits one execution (`-pl`, `-Dyoriwake.execution=<id>`). Both runs keep the build's JaCoCo
agent, so the toll leaves JaCoCo's own cost out.

The extension, `yoriwake { }` in the build script of each project that applies the plugin:

| Property | Type | Default | Meaning |
|---|---|---|---|
| `enabled` | `Boolean` | `true` | `false` leaves the build entirely alone, as `-Pyoriwake.disabled` does. |
| `alwaysRun` | `List<String>` | empty | Tests that may never be skipped: a class, a method (`Class.method`), or a glob. |
| `fullRunBranches` | `List<String>` | empty | Branches on which a selecting run runs every test and records the map instead. See [When to refresh](#when-to-refresh). |
| `fullRunEveryBuilds` | `Int` | unset | Run every test on a task's Nth build since its last full run, N being this value. |
| `fullRunEveryDays` | `Int` | unset | Run every test once this many days have passed since a task's last full run; with both set, whichever comes first. |
| `notReadByTests` | `List<String>` | empty | Deprecated: use `pathIgnore`. Globs of files no test or build reads: a changed one is no change. |
| `pathIgnore` | `List<String>` | empty | Ant-style globs of paths no test reads: a changed one leaves the change set, unless protected. Matched before the defaults. See [Paths no test reads](#paths-no-test-reads). |
| `pathIgnoreDefaults` | `Boolean` | `true` | Ignore README, Markdown, AsciiDoc and release-notes files, docs-site sources, API dumps, `docs/`, `.github/`, builds this one does not include and Node projects beside the build without listing them. See [The defaults](#the-defaults). |
| `pathIgnoreNodeStrict` | `Boolean` | `false` | Keep a Node project's files, which the defaults leave out, whenever a compiled test class names `node`. See [The defaults](#the-defaults). |
| `stampedFiles` | `List<String>` | empty | Globs of build output on the test classpath stamped on every build that no test depends on: a changed one is no change. See [Generated files on the test classpath](#generated-files-on-the-test-classpath). |
| `stampedConstants` | `List<String>` | empty | `<class>#<field>` compile-time constants stamped on every build that no test depends on: a class whose only change is their values is no change. See [Constants stamped on every build](#constants-stamped-on-every-build). |
| `environmentInclude` | `List<String>` | empty | Environment variables compared besides `TZ`, `LANG` and `LC_ALL`. See [The environment fingerprint](#the-environment-fingerprint). |
| `systemPropertyIgnore` | `List<String>` | empty | System properties left out of that comparison. |
| `dependsOn` | `List<String>` | empty | `task=glob` entries: paths a `Test` task's tests depend on where coverage cannot see; a changed one runs that task in full. |
| `largeChangeThreshold` | `Int` | `5000` | Above this many changed paths, run every test without analysing the change. |
| `narrowPlainRunners` | `Boolean` | `false` | Let a selecting run of a plain JUnit 4 task (`useJUnit()`) leave out whole test classes. |
| `recordSequentially` | `Boolean` | `false` | Record in-JVM parallel suites one test at a time, so they can be selected on. |
| `narrowDependencies` | `Boolean` | `false` | Judge a changed build file by its text when the map records no test inputs. See [Dependency bumps](#dependency-bumps). |
| `narrowLineOnlyChanges` | `Boolean` | `false` | Let a selecting run narrow an edit that changes only line information. See [Line-only changes](#line-only-changes). |

For example:

```kotlin
yoriwake {
    enabled = false                        // same as -Pyoriwake.disabled
    alwaysRun.add("com.acme.FlakyTest")    // a class, a method (Class.method), or a glob
    fullRunBranches.add("main")            // a selecting run here runs everything; see CI
    fullRunEveryBuilds = 20                // every 20th build of a task runs everything; off by default
    fullRunEveryDays = 7                   // or a week after the last full run, whichever first
    notReadByTests.addAll("docs/*", "*.md") // changed files no test or build reads: no change
    pathIgnore.addAll("docs/**", "**/*.md") // paths no test reads, protected and logged
    environmentInclude.add("DB_MODE")      // a variable compared besides TZ, LANG and LC_ALL
    systemPropertyIgnore.add("build.number") // a property left out of that comparison
    dependsOn("integrationTest", "/docker/**") // a changed compose file runs integrationTest in full
    largeChangeThreshold = 20000           // more changed paths than this run everything
}
```

A pattern naming a class pins every test in it, its nested classes' included (`Outer.Inner` or
`Outer$Inner` names one nested class). A pattern naming a method pins every invocation of a
parameterised test and every dynamic test of a test factory. Vintage tests are named by their JUnit 4
class and method, and Spock features by their specification and feature name
(`com.acme.HandlerSpec.handles a request`).

`notReadByTests` takes globs over paths relative to the root project, each matched whole, with `*`
matching any characters, slashes included: `docs/*` is everything under `docs/`, `*.md` every
Markdown file at any depth. A changed file one matches is no change, where it would otherwise force
a full run. It is empty by default and per project, like `fullRunBranches`. Only list files that
no test and no build step reads, except to compile or copy them onto the test classpath: a selecting
run compares what lands there by content, a changed class running the tests that executed it and a
changed resource the tests that read it, but a test that reads a listed file itself is skipped when
only that file changed. Two shapes that fit: a resource directory a build task regenerates on every
run, such as `gen-src/*` holding a versions file stamped with the commit, and a package manager's
tree such as `docs-client/node_modules/*` that no test reads. A run forced by such files names the
globs; see [Files written into the source tree](#files-written-into-the-source-tree). A listed glob
also covers files added under it later, and a listed directory of generated sources no longer
forces a run when they change, nor gets the checks a changed source gets (annotations, constants):
list one only if no test depends on what is generated in it.

`pathIgnore` does the same job with guards; see [Paths no test reads](#paths-no-test-reads).

`dependsOn` declares what coverage cannot see a test depend on: a compose file handed to a
container, migrations a database runs, fixtures another process reads. Each entry is a `Test` task
of the project and an Ant-style glob, relative to the project or, with a leading `/`, to the root
project: `*` and `?` within a directory, `**` as a whole segment for any number of directories. A
changed path an entry matches runs that task in full, whatever else the change holds; a single test
or class declares the same with `@Tag("yoriwake-depends-on:<glob>")`, which selects it when such a
path changes; such a test is left out of the console's `of N tests discovered` count, and
`decisions.tsv` gives it the reason `DECLARES_CHANGED_PATH`. A declaration can only cause more
tests to run. An entry that matches every path, or names no `Test` task of its project, fails the
build. One or a tag whose glob matches no file the repository tracks or holds untracked (and not
ignored) protects nothing, so a selecting run and `yoriwakeExplain<Task>` (`yoriwake:explain` on
Maven) warn about it, naming the
entry and its task, or the tag, a test class carrying it and how many do; they never fail the
build. Tags are seen only by the test JVM, so explain reports them as the last test run saw them.

`environmentInclude` and `systemPropertyIgnore` take names, `*` matching any characters; an empty
entry or one of only `*` fails the build. See [The environment
fingerprint](#the-environment-fingerprint).

A test's own source can pin it with `@Tag("yoriwake-always-run")`, with nothing on the compile
classpath.

Tasks, registered per `Test` task (`<Task>` is its capitalised name, e.g. `yoriwakeAuditTest`):

| Task | Meaning |
|---|---|
| `yoriwakeDoctor<Task>` | What yoriwake will make of this task, and what to change, [before its first run](#checking-a-build-before-its-first-run) and after. Runs no tests. Registered even on a task the plugin declined; `yoriwakeDoctor` runs it for every test task of the project. |
| `yoriwakeAudit<Task>` | The suite's shape from its map, and every blocker with its remedy. Runs no tests. Registered even on a task the plugin declined. |
| `yoriwakeExplain<Task>` | What selection would do about the current change, and which class forces a full run if one does. Compiles what the test task compiles, and runs no tests. |
| `yoriwakeDecode<Task>` | Decodes a run's records into the map. A finalizer of the test task; you do not call it. |
| `<task>YoriwakeIsolated` | With `-Pyoriwake.isolatedCaptureBudget`: runs the test classes the budget picked, each in its own JVM. A finalizer of the test task; you do not call it. |

Per project: `yoriwakeQuery`, which answers for every test task of the project through each one's
`yoriwakeQuery<Task>` (see [For coding agents](#for-coding-agents)); on the root project,
`yoriwakeMcpSetup`; through the init script, `yoriwakeReplay` (see [Replay your own history](#replay-your-own-history)),
and with `-Pyoriwake.trial` also `yoriwakeTrial` and `yoriwakeTrialReport` on the root project. One task per project rather than per test task, so `./gradlew yoriwakeQuery
--file x` reaches every project without naming its test tasks.

## Upgrading and your map

Every [CHANGELOG](../CHANGELOG.md) entry says which of these a release does to a map you already
have:

- **Left alone.** Nothing about the format or the meaning of a record changed. The map keeps
  working.
- **Repaired on the next build.** What a capture records changed, but what an existing record means
  did not. Records written before are not recorded as passing, so the first build selects them
  whatever changed, re-observes them, and replaces them. That build runs wider than usual; the next
  is normal. Do not purge the cache over it: that turns a one-build repair into a full run.
- **Discarded.** The format version (`schema-version` in the map, `MAP_SCHEMA_VERSION` in
  [`AgentContract`](contract.md#versions)) was bumped. A plugin never reads part of a map written
  in another version; it refuses all of it:

  ```
  the map at <dir> is schema version 2 but this build reads 3; rebuild it by running the full suite
  ```

  The next full run rebuilds it. A version is bumped only when a stale record could still look
  like a passing one while being wrong, because nothing re-observes a record that is never
  selected.

With a [trusted-map list](#who-can-write-the-map-you-restore), a release that changes which map
files the digest covers changes every digest, so the list your default branch wrote on the earlier
version names none of the new one's. Until the default branch's first run on the new version
records and lists new digests, each pull request runs everything as `map-untrusted`, with a reason
that names the release that wrote the list rather than one that reads like a changed map. Do not
purge the cache over it: the default branch's next run restores narrowing.

Two other messages are not upgrades: a map holding records but no `schema-version` is a capture
that died partway (delete the directory and capture again), and a directory with neither predates
format versioning.

### From 0.1.0 to 0.2.0

- **Your map is discarded.** The format moves from 6 to 7, so the first 0.2.0 build refuses the
  0.1.0 map, runs everything and records; selection resumes on the next build. Do not purge
  caches. The entries marked "Map: left alone" describe each change on its own, not a 0.1.0 map.
- **A hand-written CI recipe:** set `YORIWAKE_VERSION` to `0.2.0`; it keys the cache, so the
  upgrade is one ordinary cache miss. The recipe above now only records: pull requests select
  through [yoriwake-action](https://github.com/zeuspizza/yoriwake-action), which passes the
  trusted-map list. A 0.1.0 pull-request step that still passes `-Pyoriwake.select` keeps working,
  but narrows from whatever entry it restores, a pull request's own included. Before using
  `-Pyoriwake.complement`, delete `.gradle/yoriwake/*/selection.tsv` in a step before the cache
  save, as the recipe above does; an excluding `!` path does not keep it out.
- **What runs changes without a new flag:** a Develocity Test Distribution or Predictive Test
  Selection task is declined; a JUnit Platform test filter set in the build script selects and
  dates the map; tests named with `--tests` or by an IDE run as named.

### From 0.2.0 to 0.3.0

- **Your map is repaired on the next build.** The format stays at 7, but a 0.2.0 map records no
  [environment](#the-environment-fingerprint), so the first 0.3.0 selecting run of each task runs
  everything and records it. Where pull requests only restore the default branch's map, each runs
  everything until a default-branch build on 0.3.0 has saved one. A trusted-map list built from
  0.2.0's `map-digest` values refuses that map as `map-untrusted` until then, with the same effect.
- **A hand-written CI recipe:** set `YORIWAKE_VERSION` to `0.3.0`, one ordinary cache miss.
- **What runs changes without a new flag:** a test task's JDK, OS, system properties, time zone or
  locale differing from the map's runs everything. A system property that changes on every build
  (a build number, a timestamp) does so on every run until it is left out with
  `systemPropertyIgnore`, and test legs on different JDKs need a cache key each.

### From 0.3.0 to 0.4.0

- **Your map is repaired on the next build**: a 0.3.0 map records no dependency jars, so each
  task's first selecting run runs every test once and records them. The format stays at 7, and the
  files a trusted-map digest covers are unchanged.
- **A hand-written CI recipe:** set `YORIWAKE_VERSION` to `0.4.0`, one ordinary cache miss.
- **What runs changes without a new flag:** a change of more than 5,000 paths runs everything
  without analysing them (`large-change`; `largeChangeThreshold` moves the bound).
  `notReadByTests` still works and warns that it is deprecated; `pathIgnore` replaces it.
- **Maven** builds are new: see [Maven](#maven).

### From 0.4.0 to 0.5.0

- **Your map is repaired on the next build.** The format stays at 7, and the files a trusted-map
  digest covers are unchanged. A Maven map recorded on 0.4.0 does not say its user properties were
  compared, so each Maven execution's first selecting run on 0.5.0 runs everything once. A Gradle
  task's first selecting run runs every test once where a released Maven jar, a generated Gradle API
  jar or a Gradle distribution's jar is on the classpath, or a dependency jar's manifest
  `Class-Path` names a file.
- **A hand-written CI recipe:** set `YORIWAKE_VERSION` to `0.5.0`, one ordinary cache miss.
- **What runs changes without a new flag (Maven):** the user properties of the invocation
  (`-Dfeature=off`, `.mvn/maven.config`) and Surefire's `systemProperties` and
  `systemPropertiesFile` are now compared. A selecting run whose `-D` values differ from the
  recording run's (`-Dtest`, `-DskipITs`, an IDE's injected properties, a CI-friendly
  revision with a build number) runs everything, naming the property, until the per-build ones are
  listed in `<systemPropertyIgnore>`. `<systemPropertyIgnore>` and `<environmentInclude>` take one
  child element per name; text placed directly in them, ignored before, now fails the build.

### From 0.5.0 to 0.6.0

- **Your map is left alone.** The format stays at 7. A task's first selecting run on 0.6.0 runs
  every test once where its classpath holds a transformed jar of one of the build's own projects, or
  a dependency jar behind a symlink whose manifest `Class-Path` names a file; one whose manifest
  names a file such as `lib/a[1].jar` is repaired on the next build. On Gradle, a changed class no
  test loaded selects nothing once the whole task has been captured on 0.6.0; an edited Spock
  specification narrows once re-recorded.
- **A trusted-map list names no 0.6.0 map:** the files the digest covers changed (the touch tables,
  the line digests and the classpath records were added), so each pull request runs everything as
  `map-untrusted` until the default branch's first run on 0.6.0 has written a new list.
- **A hand-written CI recipe:** set `YORIWAKE_VERSION` to `0.6.0`, one ordinary cache miss.
- **What runs changes without a new flag (Gradle):** a change to README or Markdown files, `docs/`
  or `.github/` alone runs nothing extra where the map records every test JVM's reads, instead of
  every test as `unmappable-paths`; see [The defaults](#the-defaults). `pathIgnoreDefaults = false`
  restores the old behaviour. A changed class no test executed or loaded, and no resource names,
  selects nothing. A test task with an action inserted just before its tests runs every test
  (`late-task-action`).

### From 0.6.0 to 0.7.0

- **Your map is left alone.** The format stays at 7. A map table an older yoriwake left behind is
  ignored until the next recording stamps it. Where a test JVM is newer than Gradle's default
  JaCoCo supports, a map an older JaCoCo recorded runs every test until the next recording run.
- **A trusted-map list names no 0.7.0 map:** the files the digest covers changed (`constant-fields`,
  `class-digests-masked` and `jacoco-version` were added), so each pull request runs everything as
  `map-untrusted` until the default branch's first run on 0.7.0 has written a new list.
- **A hand-written CI recipe:** set `YORIWAKE_VERSION` to `0.7.0`, one ordinary cache miss.
- **What runs changes without a new flag (Maven):** a change to README or Markdown files, `docs/`
  or `.github/` alone runs nothing extra, as on Gradle since 0.6.0; see [The
  defaults](#the-defaults).

### From 0.7.0 to 0.8.0

- **Your map is left alone.** The format stays at 7. The next capture adds the record of what the
  test task runs its tests with (`test-inputs.tsv`, `test-inputs-blocks.tsv`) and, on Maven, the
  loaded-class union.
- **A trusted-map list names no 0.8.0 map:** the files the digest covers changed (`test-inputs.tsv`,
  `test-inputs-blocks.tsv` and `class-digests-unordered` were added), so each pull request runs
  everything as `map-untrusted` until the default branch has re-recorded its map on 0.8.0 and
  written a new list.
- **A changed build file is judged by its effect only after the first 0.8.0 capture:** until then it
  runs every test (`build-edit-inputs-unrecorded`), or with `narrowDependencies` is judged by its
  text. With `narrowDependencies`, a bump in another module's build script or POM alone is no
  longer judged by its text: it runs every test. See [Build file edits](#build-file-edits).
- **Maven records the loaded-class union by default:** `-Dyoriwake.internal.loaded` takes only
  `true` or `false` (`=false` opts out); any other value, `=1` included, fails the build.
- **A hand-written CI recipe:** set `YORIWAKE_VERSION` to `0.8.0`, one ordinary cache miss.

### From 0.8.0 to 0.9.0

- **Your map is left alone otherwise.** The format stays at 7.
- **One run that does more than usual:** a class with a `META-INF/versions` variant reads as
  changed once. On Maven, a map recorded on Maven 4 (`environment-changed`), or under an argLine
  with quoted values, runs every test once.
- **A map recorded under `JDK_JAVA_OPTIONS`** keeps its scope until it is recorded again.
- **A hand-written CI recipe:** set `YORIWAKE_VERSION` to `0.9.0`, one ordinary cache miss.

### From 0.9.0 to 0.10.0

- **Your map is left alone otherwise.** The format stays at 7.
- **A trusted-map list names no 0.10.0 map:** the files the digest covers changed
  (`metadata-digests`, `metadata-first-touch.tsv` and `metadata-named-touch.tsv` were added), so
  each pull request runs everything as `map-untrusted` until the default branch has re-recorded its
  map on 0.10.0 and written a new list. What you do: upgrade the default branch first and let its
  first run on 0.10.0 record and list the map before relying on pull requests to narrow; do not
  purge the cache over it.
- **One run that does more than usual:** where a test `-D` value carries the OS version, one full
  run on another kernel; an Android module with instrumented classes keeps forcing build edits until
  its next capture.
- **What runs changes without a new flag:** `pathIgnore`'s defaults leave out Node projects beside
  the build, docs-site sources and API dumps.
- **A hand-written CI recipe:** set `YORIWAKE_VERSION` to `0.10.0`, one ordinary cache miss.

## Prior art

- **[Develocity Predictive Test Selection](https://docs.develocity.ai/predictive-test-selection/)**
  (Gradle, commercial, hosted). Learns from build history which tests are likely to fail; falls back
  to running everything when it cannot answer. This tool is not a better version of it.
- **[CloudBees Smart Tests](https://docs.cloudbees.com/docs/cloudbees-smart-tests/latest/features/predictive-test-selection)**
  (formerly Launchable; commercial, hosted). Predicts relevant tests from history and change
  content; its answer is a probability rather than a rule you can check.
- **[Ekstazi](https://github.com/gliga/ekstazi)** (research, Apache-2.0, Maven). Dynamic
  regression test selection at file granularity, by checksums of the files each test depended on.
- **[STARTS](https://github.com/TestingResearchIllinois/starts)** (research, Maven). Static,
  class-level: builds a dependency graph without executing anything, so it has no capture cost and
  cannot see what only happens at runtime.
- **[pytest-testmon](https://github.com/tarpas/pytest-testmon)** (Python). The same idea for pytest:
  records through `coverage.py` which code each test executed, and reruns the tests a change
  reaches.
