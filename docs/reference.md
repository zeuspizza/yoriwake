# yoriwake reference

Everything the [README](../README.md) leaves out. The name (選り分け, *yo-ri-wa-ke*) is Japanese for
sorting out.

One order governs all of it: never skip a test that should have run; subject to that, skip as much as
possible; subject to both, keep overhead low. Wherever this page says "forces", that is the order
choosing a full run over a guess.

## How it works

```mermaid
flowchart LR
    A["full run<br>(JaCoCo, one record per test)"] --> M[(".gradle/yoriwake<br>coverage map")]
    D["git diff against the base,<br>widened to the map's commit"] --> S{"select"}
    M --> S
    S -->|"change reaches test,<br>or cannot be proven not to"| R["runs"]
    S -->|"recorded coverage cannot reach the change"| K["skipped"]
    S -->|"Gradle wrapper, resource, unknown class"| F["full run, which re-records"]
```

- **Capture.** A run that executes the whole suite is instrumented with JaCoCo, scoped to your
  build's own packages. A Java agent on the test runtime classpath dumps and resets coverage around
  every test, so each test gets its own record: the classes it executed and whether it passed.
- **The map.** Records are decoded on the Gradle daemon, never in the test JVM, into
  `.gradle/yoriwake/<task>-<hash>/`. It is plain text with no machine-specific field, one
  directory per test task, outside `build/` so `clean` leaves it alone.
  On Gradle, a recording run that finds no map of its own there, or one of another format, runs the
  tests even where the build cache holds their result, since a cached result brings no map. With a
  map in place, and for a run that records nothing (`--tests`, `--fail-fast`, tests in parallel in
  one JVM, Develocity), the build cache answers as without yoriwake. A map deleted since the last
  run is recorded again. A recording that ended without a map, because HEAD moved while it ran or
  the map could not be written, stays up to date until an input changes; `--rerun` records it.
  Beside it yoriwake keeps its agent (`.gradle/yoriwake-agent/`) and what the working tree held when
  a recording started (`.gradle/yoriwake-capture-snapshot.pending`,
  `.gradle/yoriwake-capture-stats.pending`), and a file per run for [a report](#what-selection-left-out)
  (`.gradle/yoriwake-runs/`). Where a run [told to run no test](#observing-before-you-select) ran one, a note of it stays
  (`.gradle/yoriwake-may-run/`). With the configuration cache on, Gradle also writes its
  own report under the root's `build/reports/configuration-cache/` in every run that is not disabled,
  because of what yoriwake reads while the build is configured. Newer Gradle versions (seen on 9.8, not
  on 8.14) write one with `-Pyoriwake.disabled` too, since they list each Gradle property a plugin asks for.
- **Change detection.** With `-Pyoriwake.select`, the plugin diffs the working tree against a base
  commit (the merge base with your branch's upstream by default, then with `origin/HEAD`;
  `origin/main`, `origin/master`, `main`, `master` as fallbacks) and widens that base back to the
  commit the map was captured at. Uncommitted, untracked and gitignored files count too, by content,
  so an edited ignored fixture runs every test, as a tracked one does; from 0.14.0 on also by whether the file can be
  executed (not on Windows, not with a map from before, and not a file a map [keeps as a secret](#secrets-in-a-map)). A changed git submodule counts as its
  path whatever its `ignore` setting, or that of a submodule nested in it, untracked files in it
  included, its own build output too; a `dependsOn` glob or `yoriwake-depends-on:` tag below a
  submodule (`/specs/*.yaml`) therefore matches nothing, and the warning says to name the
  submodule's path instead (`/specs`). Build state does not: `.gradle/`, `.kotlin/` (a file tracked
  there still counts), `.intellijPlatform/`, the build directories of this build's projects, and a `build/` directory
  beside any other Gradle build script (`buildSrc`, an included build, a project a TestKit test
  wrote). That holds whether or not git ignores the root's `.gradle/`, a project's build
  directory, and `build/` and `.gradle/` directly below `buildSrc` and an included build: a file
  tracked there still counts, and so does an untracked file git does not ignore in a build directory
  that is or holds a module's own directory, its `src` or, on Maven, a source directory its POM
  declares. Two kinds of source or fixture below a build directory count only once git tracks them
  (`git add`): one `.gitignore` names as an exception (`!build/expected/`), and, on Gradle, one in a
  source directory below the build directory or a project below an included build's `build/`, which
  cannot be told from generated output. Where git does not ignore them, these still count and cost
  full runs: the build directory of an included build's own subproject, one an included build names
  otherwise, a project cache moved into the tree. A change reaches a test
  that reads such a file through the tracked sources that produce it. A non-class file the build
  put on a test task's runtime classpath (a resource, an entry of one of your own jars) is the
  exception: it counts by content, compared with the capture's just before the tests start, so one
  generated from git state, the clock or the environment (a `git.properties`, a build date or
  revision in a manifest) runs everything when it changed; see [Generated files on the test
  classpath](#generated-files-on-the-test-classpath). A file off the classpath that git does not track,
  put into a build directory by hand or by a build step, is never seen as a change, the cases above aside, unless
  [`buildOutputStrict`](#closing-the-known-gaps) is set.
- **A clone that is used again.** A CI machine's clone, or a developer's, keeps what an earlier build left in
  it, and git obeys some of that in a way that hides a change. yoriwake asks git for the commits and files that
  are there:
  - `git replace` and `.git/info/grafts` count for nothing: a commit is compared as it was made. A clone that
    joins an old history with them gets a larger change at most.
  - A file marked `--assume-unchanged` or `--skip-worktree` counts by its content, in a submodule too: an edit
    of it is a change like any other uncommitted one. So is one a sparse checkout leaves out and the map was
    recorded with: with a map from a full checkout every test runs, until you record once in the sparse one.
  - A submodule whose files stand there without its `.git` counts as changed. So does one that is checked out where the
    map was recorded without it, or the other way round, until you record once more. New in 0.14.0.
  - `core.fsmonitor` is not asked, `core.trustctime` and `core.checkStat` are at git's defaults,
    `status.showUntrackedFiles` is `all`, and `diff.relative` and, on a file system that tells letter case
    apart, `core.ignoreCase` are off.
  - Where `core.worktree` names a directory other than the build's, or a submodule's other than its own, every
    test runs. So it does where a shallow clone leaves out a commit whose message may ask for a full run.

  [Other limits](#other-limits) has what git alone knows and still decides.
- **Changed classes.** A changed Java, Kotlin, Groovy or Scala source stands for the classes the
  build compiled from it: those of its package in its own module's output whose `SourceFile` is that
  file. A nested or local type is named as compiled (`Outer$Inner`, `Outer$1Local`), a typealias or
  a word in a comment names no class, and a `@file:JvmName` or multifile facade is named. A
  source whose classes cannot be listed (no `SourceFile` attribute, its module's output not on the
  classpath) is named from its text: its path and the types it declares. A Scala source never is:
  it runs everything (`unmappable-paths`) when its classes cannot be listed ([Scala](#scala)).
  A source that declares no executable code (an interface or annotation type of constants) is
  judged as the class it compiled to, and runs everything (`unmappable-paths`) when that class
  cannot be listed.
  On Maven, a `.java` or `.kt` file under any root the compiler compiles counts as a class source,
  a multi-release overlay's `src/main/java11` included; on Gradle, a source outside
  `src/<set>/(java|kotlin|groovy|scala)` runs everything (`unmappable-paths`). On both, a class
  compiled into `META-INF/versions/<n>/` of the build's own output is the class it overlays: a
  change to any of its versions changes it.
- **Other modules.** A changed Java, Kotlin, Groovy or Scala source under `src/` of a module the
  test task does not reach is left out of its change set, unless one of the task's compiled classes
  holds a path to it of two or more segments: `../beta/src/main/java/dev/beta/Thing.java`,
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
  the tested module, one above it or the root, that names the module. Declaring the module is not
  naming it: an `include`, or a helper of the settings script's own named `include` and a capital
  (`includeWithFlags ':beta', 'java'`), called on a line of its own with string literals only, none
  holding a `/`.

  On Gradle a file outside `src/` goes too, on more conditions; on Maven it keeps counting. Such a
  file is left out only when:

  - the file still exists, and the map shows that no test JVM read it: the map recorded every test
    JVM's reads, and the task runs no test code in a JVM the agent cannot see. A `.class` file and
    an archive always count, as the map does not hold every read of one;
  - it is no build logic: no `*.gradle`, `*.gradle.kts`, `*.versions.toml`, `gradlew`, `gradlew.bat` or `gradle.properties`
    (the module's own counts by its effect: [Build file edits](#build-file-edits)), and
    nothing under a `gradle` or `buildSrc` directory, an included build or a directory with a
    settings script of its own. A submodule and a path outside the root count as well;
  - its module has a build script, and no module the task reaches lies in that module's directory;
  - no script that configures a module the task reaches names the file, its module or a directory
    above the module, or lists the root's tree: the settings script, the build script and
    `gradle.properties` of each such module and of those above it, and every script one of these
    applies with `apply from`. A project's own `file("package.json")` names that project's file, not
    another's of the same name;
  - no other project's script that names the file or its module, and no script of the module itself,
    uses another project or the root for more than a dependency, its path or whether it has a
    property (`rootProject.ext.v = file("version.txt").text`);
  - every script these projects apply can be told: a string literal, which may start with
    `$rootDir`, `$projectDir` or a variable the script declares as such a literal or as a directory
    beside itself;
  - no [`pathIgnore`](#the-defaults) entry matched it and was held back by a protection.

  A module counts as reached when a source or resource directory of the tested module, or of a
  module it reaches, lies in it or above it (`java.srcDir("../beta/src/main/java")`), when the test
  task hands its test JVM a path in it or above it below the root (`-javaagent:beta/build/...`, a
  system property, an environment value, a declared input; one its own `doFirst` hands over runs
  everything, see
  [below](#generated-files-on-the-test-classpath)), on its own, or in a list, a map, a URL or a
  text where a blank, a bracket, a quote or one of `= , ; : | & ? # +` stands before it (not in `-I/repo/lib`,
  and in a list a relative path only with a slash), or when a symbolic link on the way of such a path
  leads into it, or when the test task depends on a task
  of it (`dependsOn(":beta:jar")`) or on a task that reads a file of it, or that runs after a task of it
  in the same build by their order alone (`mustRunAfter`, `shouldRunAfter`, `finalizedBy`), or when the
  test task itself runs after one so and declares its output as an input (or a file in a build directory that no
  task of the build says it makes, where that one names no output); a source added on a compile
  task alone (`tasks.compileJava { source(...) }`) is not read.

  A copy or an archive from a directory above modules reads each of them, unless every name it includes is
  that of a file of the directory itself, without `*` or `?`, there already and no link:
  `from(rootDir) { include("LICENSE") }` reads none.

  A changed file has a second name where git tracks a symbolic link that leads to it or to a directory
  above it (`app/src/test/data`, a link to `../../../beta/src/fixtures`): it counts as changed there too,
  for the module the link lies in, on Gradle and Maven, and for a `dependsOn` entry. The console names
  both. A link further on that leads elsewhere now, or a submodule on the way at another commit, is a
  change of the link itself. What `pathIgnore` or `notReadByTests` says of the file holds for the second
  name too; what a [default](#the-defaults) says of it (documentation, for example) holds only for a name
  in no module and under no `src`. A link to the project's
  root or above it, one inside a git submodule, and one git ignores add no name; a link git does not
  track yet is a change itself.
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

### Continuous builds

`./gradlew -t test -Pyoriwake.select` runs, after each save, the tests a selecting run started by hand at
that moment would run. Gradle configures the build again for each cycle, or loads the configuration
cache entry a new build would load, so a later cycle keeps nothing of an earlier one: not its change set,
not a refusal, not a filter.

- **A cycle counts every change a run by hand would count,** not the last save alone: what differs from
  the [base](#giving-selection-a-base), and what moved since the map was recorded. The tests an edit
  reaches run in each cycle for as long as the edit differs from the base, so a test you broke keeps
  running while you edit something else. Add `-Pyoriwake.base=HEAD` to count your commits only as far as
  the map does not hold them yet.
- **Only an input of a task the build runs starts a cycle.** That is Gradle's rule: saving a file no task
  declares, such as a build script or a fixture a test opens by its path, runs nothing. The next cycle,
  whatever starts it, counts that file as a run by hand would. Declare a fixture (`inputs.file(...)` on the
  test task) to have a save of it start one.
- **An input saved while a cycle runs** starts another when it ends. Saved before the running cycle's tests
  start, a file that was no change until then also makes that cycle run every test (`change-set-stale`).
- **The first session after yoriwake is added or updated** can run a second cycle on its own: yoriwake
  unpacks its agent into `.gradle`, and Gradle takes the new file for an edit. It leaves out nothing.

Maven has no continuous build. A file watcher that starts a new `mvn test -Dyoriwake.select` on each save
selects the same way. Have it leave out `target/` and `.yoriwake/`, which every run writes, and start
another run for a file saved while one is going.

On a Mac Gradle may hear of a save late, and its cycle starts late; see
[When Gradle misses an edit](#when-gradle-misses-an-edit).

## What it prints

Every line carries the `[yoriwake]` prefix.
On Maven the test JVM prints `running everything: <reason>` itself where it is the one to find that no
test may be left out, as when a selecting run sees no change, so Surefire and Failsafe write it into the
`<system-out>` of the result file of the test class that ran first. A failure it has to report, such
as a capture that lost records, lands in the result file of the class that runs then. Otherwise
yoriwake adds nothing to a result file.

| Line | Meaning |
|---|---|
| `:test map=… scope=… includes=… agent=… forks=…` | the configuring line: what this run was set up with. Include it in bug reports. |
| `:test selecting against <sha> (<origin>): N changed classes, M paths coverage cannot see` | selection is active, and against which base |
| `:test of N tests discovered: reaches-change=… skipped=…` | how many tests each rule decided, over the whole task; several test JVMs are named (`in 4 test JVMs`). Ends with `Partial: <why>` when a test JVM's record is missing. On Maven one line per execution; see [What each count counts](#what-each-count-counts) |
| `:test: the N … left out would take … of test time …` | the sum of the durations the map holds for the tests this run left out: an estimate of test time, [not how much sooner the build ended](#what-selection-left-out), and with yoriwake's own work not taken off. Not printed by a run that left nothing out, left out whole JUnit 4 classes, ran tests named for it, is in [optimistic mode](#optimistic-mode) or ran beside another build, nor where not all it left out is known (it stopped at a failure, or a test JVM died) or the map holds no duration for any of them |
| `:test: N of the M tests that ran were not seen to use the code you changed. …` | most tests ran, or on an observing run would run, only because they share a test JVM with the change, and which setting can leave more of them out. From 50 such tests on, when they are a quarter of the suite or more; at most once a build (once for each build of a composite), and not once the map is recorded that way. See [Recording each test class in its own JVM](#recording-each-test-class-in-its-own-jvm) |
| `:test: <class> failed in a Java process (a test JVM) of its own, …` | a recording with `isolatedCapture` or `isolatedCaptureBudget` had failing tests in classes it ran alone, which may need tests that usually run before them, or be failing anyway; five by name, with the command that tells. See [When a test fails only in its own JVM](#when-a-test-fails-only-in-its-own-jvm) |
| `… BYPASS (…): …`, `… Filtered run (…): …`, `… Complement run: …` | a run asked to select or to complement that does not verify the change by itself, and what it ran; see [What a run says of itself](#what-a-run-says-of-itself) |
| `:test: no test of this task ran a change that nothing has compiled: <sources>. …` | on Gradle: the task's tests ran, or count as up to date, on the classes of an earlier version of these sources; see [When Gradle misses an edit](#when-gradle-misses-an-edit) |
| `:test every test ran: the map has no coverage for <class> (<why>), …` | changed classes that ran everything, five by name, and what kept each from being left out. On Maven it follows the line each test JVM prints itself, which names every class; see [Why a class with no coverage runs everything](#why-a-class-with-no-coverage-runs-everything) |
| `:test map updated: N records captured, M known` | a capture completed; `, K of them unattributable (they always run: …)` follows when no class could be matched to K records, whose tests then always run. See [What a recording counts](#what-a-recording-counts). The line ends with `S on disk`: the map's size without `raw/` and `selection.tsv`, what a CI cache keeps, before compression (absent when it could not be read) |
| `First recording done: this full test run (…) is what yoriwake learns from. …` | at the end of the build that recorded for the first time: a table of what each setting would change here. See [What each setting would change](#what-each-setting-would-change) |
| `First recording done: … That is too little to gain from a setting; keep …` | the same, for tests that take under 30 seconds: the doctor shows the table |
| `First recording done. The table of what each setting would change could not be worked out here…` | the same, where a map could not be read or the table took over five seconds; the recording stands. The doctor has no such limit |
| `:test keeps no loaded-class union: <why>. …` | a capture kept no list of the classes its test JVMs loaded: filtered for this run, a test JVM that listed nothing or did not finish, [`loadedClassesStrict`](#closing-the-known-gaps), or `-Pyoriwake.internal.loaded=false` (`-D` on Maven). Until a capture keeps one, a change to code no test executes runs everything. A filter the build script sets on every run keeps one, trusted only by runs under the same filter. On Maven, a Failsafe execution, which keeps none by design, prints no line for that reason alone |
| `:test: <reason>, so this run's coverage was not kept and the map is as it was` | a run of the whole suite that could not date the map, such as a filtered one or one during which HEAD moved; the tests it saw fail or skip keep that outcome |
| `:test could not update the map (<error>), so …` | the recording's tests ran, and then its map could not be written. Then `the older map stays as it was`, or stays `with the N test(s) this run saw fail or skip marked to run`, or `the next selecting run runs every test`: there was no older map, this run had begun to replace it, or not every test that failed could be marked in it. Where memory ran out, the line names the setting to raise |
| `the last recording did not finish (<error>), …` | on a selecting run: there is no map to select with, so every test runs. The next run that records makes one with the settings it has itself: to have one recorded with `isolatedCapture` again, set `isolatedCapture` on that run. Without an error in the line, the recording was stopped |
| `the map was given up (<why>), …` | as the line above, where a whole map was put out of use by a later run |
| `:test ran but recorded no coverage, …` | something is wrong: no map was built. Alert on this one. |
| `:test: no test classes here, …`, `:test: no tests ran here, …` | Maven: the execution has no test, so there is nothing to record. Nothing to fix; the doctor and the audit (`NO TESTS`) say the same, on Gradle too |
| `:test would run everything: <reason>` | from `yoriwakeExplain<Task>`: what forced it |
| `:test: <paths> changed during :test's last capture build …` | on a forced run: untracked files that force it, by where they came from, and how to list them in `pathIgnore`; see [Files written into the source tree](#files-written-into-the-source-tree) |
| `:test: N changed tracked paths coverage cannot see force this run: <paths>. …` | on a forced run: the files git tracks that force it, five at most, and which of those `pathIgnore` could leave out; see [Paths no test reads](#paths-no-test-reads) |
| `:test: N changed file(s) of modules this task neither loads nor reaches, … are no change: <paths>` | another module's build script or other files (on Maven, those under `src/`) left out of the change set, as nothing carries them to a test; see [How it works](#how-it-works) |
| `:test N changed class source(s) compiled to classes no entry of this task's classpath carries, … are no change: <paths>` | another module's class sources, such as its tests, whose compiled classes the test JVM cannot load by any name, left out of the change set as nothing else carries them to a test; see [How it works](#how-it-works) |
| `:test N changed class source(s) of which no compiled class was found, … are no change: <paths>` | the same for another module's class sources not compiled yet, whose source set's output the test JVM cannot load: a test source set of a module the task needs only the main output of |
| `:test N changed class source(s) of other modules' non-main source sets on this task's runtime classpath still count as changes (<reason> <count>, …): <path>: <reasons>; …` | such class sources kept in the change set, and the checks that kept each: `unobserved-jvm` (the task runs code in JVMs the agent cannot see), `not-compiled`, `carried` (a classpath entry carries one of its classes), `named-in-class`, `named-in-resource`, `read-as-source`, `loaded`, `handed-path` (a path handed to the test JVM reaches its module), `unanswered` (a check could not be answered); `(touches incomplete)` marks a read or load counted because the map could not tell which names were touched |
| `pathIgnore left out N changed paths (…): <paths>` | the changed paths `pathIgnore` took out of the change set, counted by entry; see [Paths no test reads](#paths-no-test-reads) |
| `pathIgnore entry '<entry>' matches <path>, which stays in the change set (<protection>)` | a declared path that is protected, and why |
| `<path> was read at capture, … despite pathIgnore entry '<entry>' …` | a test JVM read a declared path when the map was recorded, so the tests from that read on run |

Reasons, one per test:

| Reason | Meaning |
|---|---|
| `reaches-change` | its recorded coverage touches a changed class, or its own test class changed |
| `shares-jvm-with-change` | it ran at or after the point its test JVM first loaded or executed a changed class, or read its class or source file, or read a build-produced classpath file that changed, or reached a jar a dependency bump moved, could see a line-only change's line numbers, read a path `pathIgnore` left out, or stopped being fully observed; [why, and what to do](#recording-each-test-class-in-its-own-jvm); see [what coverage does not record](#what-coverage-does-not-record) and [generated files on the test classpath](#generated-files-on-the-test-classpath) |
| `not-known-to-pass` | the map does not record it as having passed, so it runs whatever changed; this includes a test recorded `FLAKY`, and one that failed in an earlier test JVM of this run, see [retrying failed tests](#retrying-failed-tests) |
| `not-in-map` | the map has never seen it, so no change could be shown not to reach it |
| `engine-runs-everything` | its engine runs every test it discovered or none, so it is never left out; see [Kotlin](#kotlin) |
| `class-runs-whole` | its class's runner runs it whatever selection leaves out, so it is never left out; see [The vintage engine](#the-vintage-engine) |
| `depended-on` | nothing selected it, but a TestNG test that runs depends on it; see [TestNG on the JUnit Platform](#testng-on-the-junit-platform) |
| `full-run` | nothing may be skipped this run |
| `skipped` | nothing selected it |

Files in the map directory that are meant to be read:

- `decisions.tsv`: one row per test, `id <tab> included|excluded <tab> reason`. The test result
  XML shows what ran; this shows why anything did not. It covers every test JVM of the task
  (`forkEvery`, `maxParallelForks`, Maven's `forkCount`), and a `#!partial` line says when one is missing; a test JVM that
  was killed during a run that captured nothing leaves no trace, and its tests are absent unsaid. So
  are those of a test JVM whose tests cleared its system properties; it prints its own summary. After the rows, `#+` lines name every rule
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
  tests may run concurrently. `uncovered` lists the classes behind `no-coverage-for-changed`, each
  with the check that refused it (`check`, see
  [below](#why-a-class-with-no-coverage-runs-everything)). `reachedBy` lists each test selected by
  its coverage, with the changed classes behind it (`classes`), the class reaching the most selected
  tests first; empty for a full run. `unmatchedDeclarations` lists each `dependsOn` entry (`"kind":
  "dependsOn"`) and each tag of the last test run (`"kind": "tag"`, with `testClass` and
  `testClasses`) whose `glob` matches no file.
- `audit.json`: written by `yoriwakeAudit<Task>`. The suite's shape and every blocker as tokens,
  and [what widens selection](#what-widens-selection) as `widening`.
- `doctor.json`: written by `yoriwakeDoctor<Task>`:
  [what the doctor found](#checking-a-build-before-its-first-run). The one in the map root is
  `yoriwakeDoctor`'s [answer from a replay](#settings-measured-on-your-history).
- `observation.json`: written by an [observing run](#observing-before-you-select): what selection
  would have left out, and which of those failed.
- `last-run.json`, in `raw/`: written by every run that executed: which tests failed and what each has
  to do with the change. See [after a run with failing tests](#after-a-run-with-failing-tests).
- `selection.tsv`: written by a selecting run that narrowed at a clean tree: the tests that ran, for
  a [complement run](#running-what-a-selection-skipped).
- `line-coverage.tsv`: which lines the recorded tests ran, for the
  [changed-coverage report](#changed-code-no-recorded-test-executes) alone.
- `map-recorded-here`: this clone's note that it recorded the map, for that report; see
  [who can write the map](#who-can-write-the-map-you-restore).
- `test-probes.gz`: what each recorded test covered, under [`carryCoverage`](#the-coverage-of-left-out-tests) alone.
- `compiled-sources.tsv`, `uncompiled-sources.tsv`: this checkout's notes of which text the classes of the changed
  sources were made from, and of those [nothing compiled](#when-gradle-misses-an-edit); no part of the map.
- `map-digest`: the map's digest, which [`-Pyoriwake.trustedMaps`](#who-can-write-the-map-you-restore)
  lists.

### What each count counts

The counts of one task differ, because each has its own unit:

- **`of N tests discovered`:** tests the test JVMs discovered and selection judged. A parameterised
  test, a test factory or another test whose cases appear only as it runs counts once. A test kept by
  an [`alwaysRun` entry](#what-is-not-supported) or a declared dependency is not counted: `decisions.tsv`
  has its row.
- **`selection.tsv lists the N tests this run ran`:** the plain tests among those that ran and passed
  or failed. A parameterised test or a factory is not listed, and a complement run runs it again.
- **`would run X of Y known tests`** (`yoriwakeExplain<Task>`): tests the map holds, not the ones the
  next run discovers.
- **Gradle's test report:** executions, so each case of a parameterised test counts.

### What a recording counts

`map updated: N records captured, M known, K of them unattributable` counts records, not tests:

- **captured:** what this run recorded. A record is the coverage of one test, or of the setup and
  teardown around the tests of a class.
- **known:** the records the map holds after the run, older ones included.
- **unattributable:** the captured records in which no class of your build ran, or that could not be
  told apart from another test's running at the same time in the same JVM. Such a test runs on every
  selecting run, whatever changed: it costs time, and skips nothing. When they are most of the map, a
  warning names the usual cause, a framework that runs tests in its own class loader.

## When it refuses to select

It forces a full run whenever it cannot prove a narrower one is safe, and says which cause.
[Optimistic mode](#optimistic-mode) loosens none of these:

- the map is missing, empty, unfinished, or from a different format version;
- the map's age cannot be established (no capture stamp, or one that cannot be related to the
  base);
- the map was recorded by an earlier release under JaCoCo `includes` it did not keep every class of
  (`map-records-incomplete`): 0.10.0 or earlier, see [From 0.10.0 to 0.11.0](#from-0100-to-0110), or
  0.12.0 or earlier with an include such as `org/acme/*`;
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
  `.fleet` directory at any depth, and `*.iml` files), a tracked one only until
  [`ideStateStrict`](#closing-the-known-gaps) is set; a file the build's `notReadByTests` lists
  (see [Properties and tasks](commands.md#properties-and-tasks)); a path the build's `pathIgnore` declares, or
  one of its [defaults](#the-defaults) matches (README, Markdown, AsciiDoc and release-notes files,
  docs-site sources, API dumps, `docs/`, `.github/`, another build this one does not include and a
  Node project beside the build), unless kept (see [Paths no test reads](#paths-no-test-reads));
  and a Java, Kotlin, Groovy or Scala source of a module that is not
  on the task's runtime classpath, which no compiled class of the task names, or that module's build
  script or other file (on Maven, one under `src/`) when nothing carries it to a test (see [How it
  works](#how-it-works)); and a Java, Kotlin, Groovy or Scala source of another module on the task's runtime
  classpath compiled to classes no entry of that classpath carries, or of one of its source sets
  other than `main` whose output is neither built nor on that classpath, such as the module's test
  classes, which no class, resource or path the task hands its tests names. The console counts the first two and names each
  of the third, each build script or other file of the fourth, and each source of the fifth;
- a changed path a plain `dependsOn` entry matches, for that entry's task (`declared-path-changed`;
  one scoped to tests, `task=glob{pattern,...}`, runs only the tests it names); see
  [Properties and tasks](commands.md#properties-and-tasks);
- a changed class the map has never recorded (`no-coverage-for-changed`), because uncovered and
  unrecordable look the same. A test class this task runs is one exception: discovery runs it
  whatever the map knows, and [the tests that listed where it came to](#a-new-class) run with it. A class a capturing test JVM loaded or read but never executed (an
  interface, a mocked collaborator, an exception never thrown) is another: it runs the tests that
  ran from that JVM's first load or read of it on, in each JVM that loaded or read it. A first load
  or read between two tests also runs the tests of the class before it, whose teardown may have
  made it. The full run stays when a JVM first did so after its last test (a shutdown hook). A JVM in
  which no test ran (each one disabled) is passed over there: its tests run every time, and the other
  JVMs decide, or every test runs when there is none. The full run also stays when the map
  holds JVMs of more than one capture (no run writes such a map: a narrowed run leaves the map as
  it was), or the run is optimistic. A third exception selects nothing for the class: a capture of
  the whole task lists the classes its test JVMs loaded, and a class the capture held that is absent from that list, that no capturing
  test JVM loaded or read as a class or source file, and that JaCoCo was instrumenting under the
  scope in force now is one no test depended on. A class that did not exist at the capture is judged the
  same way when [no test could have found it](#a-new-class). It still forces when the class has no line a probe could fire on (a plain interface), is outside the packages the
  build's sources declare, declares a constant, carries a class annotation (one
  [kept in the class file only](#an-annotation-kept-in-the-class-file) counts only where a test could have
  learned of it), is named in a resource the task can read, or is a Kotlin class (except a file of nothing but `inline` functions, read
  through the classes that inlined it); when the capture left tests out for that run only
  (`--tests`, an IDE), or one of its test JVMs listed nothing or did not finish; and after
  `loadedClassesStrict` ([Closing the known gaps](#closing-the-known-gaps)), which trusts no list
  and records none, as the unsupported `-Pyoriwake.internal.loaded=false` does. A capture that
  leaves tests out by a filter the build sets (a
  tag, engine, category or group, or a name pattern of the build script) keeps its list for runs
  under the same filter only. A selecting run that runs everything records the list as a capture
  does; a narrowed one keeps the list it found. On Maven the filters that key it are `groups`, tags,
  engines and suite files; a Failsafe execution keeps none, since integration tests commonly drive
  an application another JVM runs (a server `docker compose` or a CI service started, a process the
  test starts), whose classes no list sees;
- a changed source that compiles to a class the map never saw, when that class carries an
  annotation, on itself or any member, other than the ones the Kotlin compiler writes on its own (`annotations-unrecorded`), unless
  [no test could have found it](#a-new-class); a map that recorded no annotations at all forces the same way. A new
  test class this task runs that declares a test is exempt, because its own tests run anyway. It
  loses the exemption when nothing vouches for it, and the message then says why: for example, it
  holds a compile-time constant another class could have copied (not private, stored in a field, or
  in a nested class), a resource names it, or it is Kotlin. A changed annotation on a class the map
  holds does not force: it selects like any other change to the class, and `annotations-changed` is
  no longer produced;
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
  out ([`testWrittenPathsUnread`](#files-the-tests-write-and-never-read)'s and
  [`looseSourcesUnread`](#source-files-in-no-source-set)'s aside) and those
  `notReadByTests` lists (`large-change`). A change that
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
- the map was replaced after the change set was computed for it: another build in the checkout
  recorded one meanwhile, or, on Gradle, a task or a `doFirst` action restored one
  (`change-set-stale`). Each test JVM compares the map it reads, so one started after that runs all
  its tests. Restore a map before the build starts;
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
  agent reads or, on Maven, older than it starts on (`test-jvm-unsupported`); see [New JDKs](#new-jdks);
- under `javaAgentStrict`, a test JVM that starts with a Java agent besides yoriwake's, JaCoCo's and
  the reviewed ones (`java-agent`); see [Closing the known gaps](#closing-the-known-gaps);
- under `nestedLauncherStrict`, a build that switches yoriwake's JUnit Platform listener off
  (`listeners-deactivated`);
- under `wrappedActionsStrict`, a test task whose actions the build wraps (`wrapped-task-actions`).

Tests named on the command line with `--tests`, or added to the task's filter after the build
script ran, all run: a selecting run declines selection for that task (`tests-named`), runs every
test the filter matches whatever the map says, and leaves the map as it was. The build then says
[whether others ran the changed classes](#after-a-run-of-tests-you-named). The decline takes the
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

### Why a class with no coverage runs everything

When a changed class the map has no coverage for runs every test (`no-coverage-for-changed`), the run
names the first check that kept the class from being left out as one no test depends on. The console
(`:test every test ran: the map has no coverage for …`, the first five classes) and `full-run-reason`
in `decisions.tsv` say it in words after each class; `uncovered`, in
`decisions.tsv` and `explain.json`, carries it as one of these. A later check may refuse the same class,
so lifting the one named need not be enough.

| Check | What it says |
|---|---|
| `kotlin` | It is Kotlin, whose inline code is copied into its callers |
| `constant` | It declares a compile-time constant, which the compiler copies |
| `annotated` | It carries a class-level annotation a framework can act on, or [one kept in the class file only](#an-annotation-kept-in-the-class-file) that a test could have learned of |
| `named-in-resource` | A resource the task can read names it |
| `no-probe` | It has no code that could be covered, as a plain interface |
| `not-instrumented` | JaCoCo's includes or excludes left it out |
| `new-class` | The map was recorded without it, and [a test could have found it](#a-new-class) since |
| `no-compiled-class` | No compiled class was found for the changed file |
| `unreadable` | Its compiled class could not be read |
| `unobserved-jvms` | The task runs code in JVMs the agent cannot see |
| `loaded` | A test JVM loaded it when the map was recorded |
| `loaded-or-read` | A test JVM loaded it or read its file, or could have, and no test can stand for that |
| `loaded-classes-unrecorded` | The map holds no list of loaded classes this run can trust |
| `loaded-classes-silent` | That list does not cover the class's package |
| `classes-unrecorded` | The map does not list the classes it was recorded with |
| `scope-unrecorded` | The map does not say which classes were instrumented |
| `not-judged` | The build could not judge the class |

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

Where the tests write files none of them reads, such as logs,
[`testWrittenPathsUnread`](#files-the-tests-write-and-never-read) stops them forcing, at a cost.

A file HEAD tracks gets none of these origins: the run cannot tell a test's write from your edit. One
line names up to five such files, and which of them `pathIgnore` could leave out. When git cannot
say which forcing paths it tracks, one line counts them and `yoriwakeExplain<Task>` lists a sample.

### Generated files on the test classpath

Every non-class file the build produced on a test task's runtime classpath counts by content: each
file of a resource or output directory under the root or a build directory, and each entry of one
of your own jars (never the jar whole, so a rebuild that only moves entry timestamps changes
nothing). A copy of a tracked text file git checks out with `\r\n` counts with its line endings
as `\n` ([Windows](#windows)). The capture records them just before its tests start, and which test JVM read each one
and when; a selecting run compares them at the same point. A file whose content changed runs the
tests that read it, from the first test in each test JVM that read it on, since a value read once
can be kept for later tests (`shares-jvm-with-change`). A first read between two tests, or after the
last, also runs the tests of the class before it, whose teardown may have made it.
A read through `getResource`, a file
stream, or a jar read whole counts, by whatever name opened the file: a link, another letter
case, a short name, or a mount or drive alias of the project or of a directory above it. So does a
database [SQLite JDBC](#native-libraries) opens. A read
the run cannot place counts as a read of every file. One no test read runs nothing more. The run
names them. A file that appeared or is gone, one outside the root project, a class file, and one the map records no
reads for (a map recorded by 0.2.0, a test JVM whose reads were not all observed) run everything,
naming it (`classpath-files-changed`). A jar or directory a walked jar's manifest `Class-Path`
names is on the test JVM's class path too, so it counts the same way, its class files included,
wherever it lies but in Gradle's module cache under the Gradle user home. A dependency jar or directory that moved runs
everything (`dependencies-changed`), naming it: one in Gradle's module cache by its path, which
names its content, and every other one by its content. A jar read by its content counts by its
entries, those of its directories included, which a package scan or `getResource("templates/")`
finds a directory by, and entry timestamps left out.
A jar or directory an artifact transform wrote counts by its content too. So does every other file
that transform wrote beside it, such as the resources of an exploded AAR; past 5,000 files or 64 MB
of them, as beside the jars of an unpacked distribution, the transform's input, parameters and implementation
count in their place. Where in its transform cache Gradle keeps the output counts for nothing, so a
bump that has a transform write every jar again, as one whose parameters list the whole classpath
does, moves only the jars whose content changed, and a fresh machine or Gradle's cache cleanup moves
none. While Gradle keeps an old output, such as that of a transform that reads something it does not
declare (an environment variable, an `@Internal` parameter's file), the tests read it, as without
the plugin; every test runs once Gradle writes it again with other content. A transform that writes
something different on every run, such as a timestamp file, or a jar that carries the commit,
therefore runs everything on each fresh machine, and one whose output depends on the machine (its
JDK, its line separator, an absolute path) runs everything on every machine but the one that
recorded the map. The limits: what a transformed jar's manifest `Class-Path` names is not compared,
unless the same transform wrote it, and neither are the order and the compression of a jar's
entries. A file a dependency read by its content names in its manifest `Class-Path`, such as a
`lib/a.jar` beside a vendor jar, counts the same way, by its content, whether it is there or not.
Where such a dependency is reached through a symbolic link, each name counts both from its path as
given and from its real path, since which one the test JVM opens depends on how it was started. Each
name is read as the JDK's class loader reads it, so a `lib/a[1].jar` counts too. A name the class
loader takes for a file that cannot be told (a malformed `%` escape, a file on another host) and a
named directory holding a file that cannot be read run everything on every run, and the files of a
named directory count against the same 200,000 files as the build's own
(`classpath-files-unrecorded` past them).

A package scan or `getResource("templates/")` finds a directory of a jar only where the jar has an
entry for the directory itself. Gradle's and Maven's jar tasks write one for each; another tool, or a
step that writes the jar again, may write none. So when a directory of one of your own jars gains or
loses its entry and keeps its files, every test runs (`classpath-files-changed`), the console naming
the jar and `its directory entries`. An empty directory does not count, as an incremental compiler
leaves one behind for a package that is gone: a test that asks for an empty one is not run. A package
that comes or goes in a jar that has an entry for all its directories, or for none, counts by its
files alone. In a jar that has one for some of them only, a new directory without one runs every test
too. A map recorded by 0.11.0 or earlier holds none of this: it counts from the next recording on.

The JDK's class loader reads each of your jars' manifests itself, to open the jar and to define a
package from it, and keeps only what it acts on: `Class-Path`, `Multi-Release`,
`Automatic-Module-Name`, and the `Specification-*`, `Implementation-*` and `Sealed` attributes a
package reports. A change to one of those runs everything. Any other attribute, such as a
`Build-Time` or a bundle header, reaches a test only through a read of the manifest by code other
than that loader, and runs only the tests from such a read on.

A jar renamed by a project version bump in a build file is compared by its entries under its
recorded name ([Build file edits](#build-file-edits)).

Three ways of depending on such a file are not seen, and each ran everything before 0.3.0: a test
that only checks a changed file's size, unless [`attributeReadsStrict`](#closing-the-known-gaps) is
set, a process the test hands the file's path to over a
socket, such as a container or a server, that reads it there, and, unless
[`aliasReadsStrict`](#closing-the-known-gaps) is set, a read through a mount or drive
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

The same look reads again what the task hands its test JVM: its arguments, system properties and
environment variables, and its working directory. Where a `doFirst` hands over a path in a module, or
one above it and below the root, and the run had left out a changed file of that module as one the
tests do not reach, every test runs (`path-handed-late`), the console naming the module and the file.
The same holds for a file of another build or a Node project that a [default entry](#the-defaults) left
out. The root itself, or a directory above it, hands over no module, as outside `doFirst`. `yoriwakeExplain<Task>`
runs no action of the test task, so it still says that such a file is no change; it does see a path
the build sets outside `doFirst`.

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

Where the value cannot be made stable (for the commit, [the system properties beside the
file](#the-commit-id) matter too), declare the file in `stampedFiles`, as `pathIgnore`'s globs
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
and where a Gradle version keeps it elsewhere the run says so and the change counts. A test that
reads such a file and asserts on it is skipped when only it changed; `normalizationStrict`
([Closing the known gaps](#closing-the-known-gaps)) makes the change count.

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
`doFirst` actions from the build script. A property the build sets in a `gradle.taskGraph.whenReady`
hook only on the graph's tasks is missing from `yoriwakeExplain<Task>` and `yoriwakeQuery<Task>`,
whose test task is not in the graph: they answer that everything runs, while the test run narrows.
Gradle itself takes no variable of the machine for an input of a test task, so a run without
`-Pyoriwake.select` stays up to date when only one changed. A selecting run does not: it is up to
date, or from the build cache, only while all below is as it was, compared with the same recording.
That is asked before the task's actions run: a property a `whenReady` hook sets in a `doFirst` of the
task makes every selecting run execute.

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
  `env:<name>`. A listed name is compared whether or not it is set;
- with [settings of their own](#closing-the-known-gaps), the JVM's other options, the machine's time
  zone and locale, every variable the tests read, and what the test task's `doFirst` actions set;
- whether the map was recorded under `attributeReadsStrict`, `jdkInternalsStrict`,
  `aliasReadsStrict`, `javaAgentStrict`, `nestedLauncherStrict` or `wrappedActionsStrict`, as
  `strict.<setting>`, compared only by a run under that setting.

On Maven the system properties are the `argLine`'s `-D` arguments, `<systemProperties>`, the
properties in the file `systemPropertiesFile` names (a file that exists and cannot be read makes the
environment differ; an absent one hands the test JVM nothing), `systemPropertyVariables`, and every
user property of the invocation (`-Dfeature=off`, `.mvn/maven.config`), which Surefire and
Failsafe hand the test JVM unless `promoteUserPropertiesToSystemProperties` is `false` (3.4.0 and
newer). A selecting run with a `-D` the recording run did not have, or with another value, runs
everything, naming the property: `-Dtest`, `-DskipITs` or an IDE's injected properties too. Only
Surefire's and Failsafe's own switches for how to treat a failure (`maven.test.failure.ignore`,
`surefire.rerunFailingTestsCount`) and what to report (`trimStackTrace`, `surefire.useFile`), and
the switch of Apache's build cache (`maven.build.cache.enabled`), are left out without being listed, wherever they are set, and the two directories Maven 4 hands every
test JVM (`session.rootDirectory`, `session.topDirectory`): a test that reads one itself is not
selected for its value. A [POM edit](#build-file-edits) that sets one of these properties is no difference
either; one that writes the switch into the plugin's `<configuration>` is. A
per-build value, such as the CI-friendly `revision` set to `1.0.$BUILD`, belongs in
`<systemPropertyIgnore>`. The variables are Maven's own environment and the execution's
`<environmentVariables>`.

This comparison never stores, prints or logs a property's or variable's value: each is kept as a
SHA-256 digest salted with 32 random bytes the map's first recording created (`fingerprint-salt`),
or, for a secret, as [Secrets in a map](#secrets-in-a-map) says. Before a value is digested, the root project's directory, the Gradle user home and the user's home
directory are replaced by placeholders, so a checkout in another directory or on another runner is
no change. So is the build JVM's OS version (`os.version`), as a User-Agent string or a banner can
carry it: the OS is compared by name and architecture, not by version, so a runner with another
kernel is no change either. An OS version of only two numbers, such as Windows' `10.0`, stays
compared, as it could as well be a version of the build's own.

What it does not compare:

- environment variables nobody listed, even ones a test reads, until
  [`environmentReadsStrict`](#closing-the-known-gaps) is set. `yoriwakeExplain<Task>` names the
  variables the tests read by name and are not compared, and says when a test read the whole
  environment, from the last recording;
- what the build sets in its own `doFirst` actions, which run after yoriwake's, or a test task type of
  its own or a plugin's in its `executeTests`, until [`doFirstEnvironmentStrict`](#closing-the-known-gaps)
  is set;
- JVM options other than `-D` (`-Xmx`, `--add-opens`, GC flags) and `JAVA_TOOL_OPTIONS`,
  `JDK_JAVA_OPTIONS` and `_JAVA_OPTIONS`, until [`jvmArgumentsStrict`](#closing-the-known-gaps) is
  set; and files on the classpath or in the JDK;
- a variable read only by a child process the tests start;
- the machine's own time zone and locale when `TZ`, `LANG` and `LC_ALL` are unset: two machines in
  different zones compare equal. A map notes them for
  [a copy into another worktree](#several-worktrees-of-one-clone) alone, in a form
  [nobody else can compare](#secrets-in-a-map). Set `TZ`, or `-Duser.timezone` on the task, to pin and compare it,
  or [`zoneAndLocaleStrict`](#closing-the-known-gaps) to compare the machines'.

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
request's capture is never saved, so every pull request build would run everything.

#### The commit id

A build that hands its tests the commit id can do so in two places, and each needs its own line. On
Maven, git-commit-id-maven-plugin does both: it sets `git.*` user properties, which Surefire hands the
test JVM, and writes `git.properties` into `target/classes` where the POM asks for the file, as Spring
Boot's parent does. The properties make every commit run everything; the file runs the tests that read
it and, in a shared test JVM, every test after them. `gradle-git-properties` writes only the file.

```xml
<systemPropertyIgnore><property>git.*</property></systemPropertyIgnore>
<stampedFiles><path>target/classes/git.properties</path></stampedFiles>
```

```kotlin
yoriwake {
    systemPropertyIgnore.add("git.*")
    stampedFiles.add("build/resources/main/git.properties")
}
```

With them, a test whose result depends on one of those properties or on the file is skipped when only
that changed; a value that holds the id is left out whole, the version in `1.0.<commit>` too. In a POM each element is the whole list: add to the one that is there, and put the paths
of several modules into one. [`yoriwakeDoctor`](#checking-a-build-before-its-first-run) offers each
line where the build shows the case, by the value and not by the plugin's name. Record again after adding them: they
edit a build file, and until the next recording the tests that read the file can still run.

### Secrets in a map

A map holds no value, only digests, and whoever reads the map can test a guess against most of
them: the salt is in the map, and some digests have none. A random token cannot be guessed; a
password or a short code can. Under the CI recipes a pull request's build reads the map, a fork's
included. Name such values in `secretNames`:

```kotlin
yoriwake {
    secretNames.addAll("DATABASE_URL", "ldap.*")   // `*` matches any characters
}
```

A name is an environment variable's, a system property's, an option's (`password` in
`-javaagent:probe.jar=password=...`), or a file's: its path from the root project
(`local.properties`), or a glob of such paths in which `*` stays within one directory
(`**/*.keystore`). A file listed in one project is hidden in the maps of all the build configures.
The value of a listed name is kept as whether it is set, empty or unset, so **a listed secret whose
value changes runs no test**.

To compare secrets still, give the builds a key, as a CI secret in the environment variable
`YORIWAKE_FINGERPRINT_KEY` (`openssl rand -hex 32` makes one):

```yaml
- run: ./gradlew test -Pyoriwake.select
  env:
    YORIWAKE_FINGERPRINT_KEY: ${{ secrets.YORIWAKE_FINGERPRINT_KEY }}
```

Each secret is then kept as a digest only that key can recompute (HMAC-SHA256). yoriwake reads the
key from the environment alone, writes it nowhere, and fails the build when it is shorter than 32
characters or repeats fewer than 8. An empty one, which GitHub gives a fork's pull request, is no key.

With a key, names that look secret are kept under it without being listed: those with a word such
as `password`, `passphrase`, `secret`, `token` or `credentials`, or `api`, `access`, `private`,
`signing` or `encryption` before `key` (`DB_PASSWORD`, `apiToken`; not `PWD` or
`tokenizer.path`), and files named `.env` or `.env.*`. Without a key they stay guessable digests,
as in every earlier release, and a recording names up to five of them; only what a [setting that
closes a gap](#closing-the-known-gaps) adds to the comparison is withheld instead. Such a setting takes nothing out of the map: an option
written into the build, or a variable the build sets on the test task, is a guessable digest there
all the same, among what [build file edits](#build-file-edits) are judged by, until you list its name
or set a key. The rule reads names only: list the property or variable whose value is a
URL with a password in it (`https://user:password@host`).

| Recorded | A build with the key | A build without it (a fork, a laptop) |
|---|---|---|
| not secret, or before the names were listed or the key was set | compared | compared |
| under a key | compared | the secret unset or empty here: differs, runs everything. Set here: cannot be compared, runs everything (`environment-unrecorded`, or `build-edit-inputs-unrecorded` for a build edit) |
| under another key | runs everything until the next recording | runs everything |
| listed, without a key | set, empty or unset only | the same |
| looks secret, without a key, and compared only because `jvmArgumentsStrict`, `environmentReadsStrict`, `doFirstEnvironmentStrict` or `complementStampStrict` is on | set, empty or unset only; the run names it. A tracked file compared under `lineEndingsStrict`, with a key too: how many of its lines end with `\r\n`. Where a text does not show its end, as in the row above | the same |
| listed, without a key, in a text that does not say where it ends (`token=abc,debug`, `token=abc@host/v1`: anything but letters, digits, `_`, `.`, `-` and `=` at its end), or equal to another value the POM writes at a place of that name | runs everything (`environment-unrecorded`, or `build-edit-inputs-unrecorded` for a build edit) | the same |

A file recorded under a key counts as changed where it cannot be compared, and so does a listed file
git tracks that had an uncommitted edit when the map was recorded without a key. If your builds give a
secret-named value to everyone, such as a test database's password in the build script, a key makes
every build without it run everything: leave the key out, and the value is compared as any other.

A map also says in which time zone and locale, on which OS version, as which user (`user.name`) and with
which home directory (`user.home`) it was recorded, for
[a copy into another worktree](#several-worktrees-of-one-clone). None of these can be guessed from it:
each is an HMAC-SHA256 under 32 random bytes that the clone's first recording writes to
`yoriwake-clone-secret` in the clone's git directory, readable by that user alone where the file system
allows it, and that no map holds. Do not publish that file with a map. Where it cannot be written or
read, the map says nothing of the place and is copied nowhere. A name `secretNames` lists
(`user.name`; `user.timezone` and `user.language` for the zone and the locale) is kept under
`YORIWAKE_FINGERPRINT_KEY` besides, or withheld without one, and then the map is not copied.

What a map and `selection.tsv` hold a digest of:

- system properties, `environmentInclude`'s variables, and every variable the build sets on the
  test task, listed or not. Where the build sets any (`environment("MODE", "x")`), a reused
  configuration cache entry starts the tests with all of the environment as it was when the entry
  was stored: a variable that changed since, such as a rotated secret, is then digested too, with
  its old value. Name it in `secretNames`. `yoriwakeExplain<Task>` and `yoriwakeQuery` run on their own
  answer for the environment as it is now;
- what [build file edits](#build-file-edits) are judged by: the system properties together, those
  `systemPropertyIgnore` leaves out included (**it keeps no secret out of the map**), the JVM
  arguments, the task's inputs (`inputs.property("apiToken", ...)`), and on Maven the configuration
  of the plugins that ran before the tests;
- the content of files git does not track, some without a salt;
- in `selection.tsv`, the test task's system properties, JVM arguments and filters, without a salt,
  and with [`complementStampStrict`](#closing-the-known-gaps), under a salt beside them, the
  variables the tests read and the untracked files they read by path.

A secret inside one of these is found by the name of its variable, property, option, or element or
attribute of a plugin's configuration, by the `<name>` beside a `<value>`, as `name=value` inside a
text, and on Maven where the POM or a parent wrote `${...}` for it. Only the secret is then hidden,
and the text around it is still compared. Not found:

- one that follows its option as a separate argument (`--password`, then the value), or is written
  without `=` right after its name (`password = x`, `{"password": "x"}`, `ds[0].password=x`);
- one a Gradle build script, or a profile in Maven's `settings.xml`, passes on under another name;
- the rest of a value that itself holds a separator and `name=`, or a space and `-`;
- on Maven, one that changes on its way: a quote or a space in it in an `argLine`, or a `${...}` in it;
- inside a text, one whose name holds anything but letters, digits, `_`, `.` and `-` (`db/pin=x`).

A name found inside a value is stored and printed as it is written: list the whole property when
its value can hold a piece of a secret followed by `=`.

List the name of the whole variable or property the tests get it by. A secret equal to another part
of the same text can be guessed from where it is missing.

Not protected, listed or not, and with a key or without:

- **Files on the test classpath.** `resource-digests` holds an unsalted digest of each file there
  that is no class, other files hold digests of the classes, and `selection.tsv` one of the whole
  classpath: a secret the build compiles or
  filters into its output (`BuildConfig.API_KEY`, a filtered `application.properties`) can be
  guessed from the map. Selection needs these exact, and the value is readable in the built
  artifact. Give tests such a secret when they run instead.
- **A secret inside a file,** unless you list the file.
- **The inputs of a task without outputs that the test task depends on,** files included: the map
  holds one digest of them together.
- **Names**: of tests, classes, paths and variables, and whether a secret is set.

Cache `.gradle/yoriwake`, never all of `.gradle`: Gradle itself keeps the test tasks' system
properties as plain text in `.gradle/<version>/executionHistory`. Its configuration cache holds
what the build gives the test task, a value made from a variable included. Where the build sets any
variable on that task, the entry of a build that runs the tests holds the whole environment, with or without
yoriwake. `yoriwakeExplain<Task>`, `yoriwakeQuery` and `yoriwakeDoctor` store the variables the build
sets, the system properties, the JVM arguments, the content of the argument files these name and, but for the
doctor, the task's inputs; of the other variables no value, and where the build sets any, one salted digest
of them all. Gradle's configuration cache keeps the old value of a variable a script takes from another
task's `environment`. The tests, the selection, explain and query all see that old value.

The test JVM inherits `YORIWAKE_FINGERPRINT_KEY`, as it does any variable of the job. The most
private choice stays to let tests read a secret from a variable of the CI job that no build script
or POM reads and `environmentInclude` does not list: the map then holds its name at most, and with
[`environmentReadsStrict`](#closing-the-known-gaps) what the table above says of it.
`yoriwakeExplain<Task>` names such a variable apart from those it suggests listing.

A recording with `isolatedCaptureBudget` on Gradle by 0.7.0 to 0.11.0 that was killed can have left
the test JVM's arguments as they are in `isolated-pick.jvm-args`, in the map's directory. The next run
of the test task with yoriwake on deletes the file there, not in a cache or an artifact.

A map recorded earlier keeps working and keeps its digests until the next recording of the whole
task. After listing a name or setting a key, let the default branch record, delete the older cache
entries (`gh cache delete`) and artifacts, and change the secret if it could be guessed.
[`yoriwakeDoctor`](#checking-a-build-before-its-first-run)
names the variables, properties and files it still finds in a map. It cannot see one inside another
value, such as an agent's option, so finding none does not clear a map recorded before.

### A new class

A class added since the capture is in nothing the map records. A test can still depend on it: one that
lists a directory and checks every class in it, or asks for a file that was not there. So a new class
runs only the tests of the changed classes that call it when no test JVM of the capture did anything
that could have found it, and every test otherwise. These could have:

- listing any directory below the root project (`File.list`, `Files.walk`, a classpath scan), whatever
  the directory is and whether or not it is still there, or the entries of a jar that is not a library's;
- asking for the class file or its source file as a resource, or looking the class up by name;
- naming it: a compiled class outside the change, a resource, or a file a test read holds its name;
- reading a file of a module's build directory that is not on the test classpath: the build can write a
  list of its classes there just before the tests start;
- anything that widens to every class (a child process, a native library that is not reviewed), and a
  recording that is incomplete or older than this rule.

A new class also runs everything when it carries an annotation that can be read at run time (one kept
only in the class file, `RetentionPolicy.CLASS`, cannot), when no other class of its package that the capture held, itself unchanged, sits beside it in its output, when any module builds outside the root project, when the change adds more than 50 source files with new classes, and for every reason a class the
capture held still forces. A new class of another module that declares a test counts whatever its
annotations. The run says which of these it was.

A new class in the task's own test output keeps [its own rule](#when-it-refuses-to-select), since its own
tests run anyway. Beside them run the tests that listed where it came to: a naming check over the test
classes, an ArchUnit import, a Spring scan. The same holds for every class and class source, main or test,
that was added, deleted or moved since the capture, and for a class moved to a file of its own. In each test
JVM that listed one of these, the tests from that listing on run (`shares-jvm-moved-classpath-file`):

- a directory above the source file;
- in any module's build directory, a directory of the class's package or one leading to it, one that holds
  the package's top directory, or one above the compiled classes, whichever output the class was or is in:
  a copy the build makes counts too, and once a class was deleted or moved, any other directory there that
  is no output of the task's class path and no temporary one;
- a jar in a build directory that holds a class of the package or another jar, or that cannot be read; once
  a class was deleted or moved, any jar there;
- for a source in a source set that is not on the task's class path, only what lies in its own module's
  build directory.

A test that asked for the class file or the source file as a resource, found or not, runs from that request
on, with those after it in its JVM. An edit that adds or removes no class and no source file runs none of
these. Every test runs when it cannot be told: the map was recorded before 0.12.0, or the classes on
the task's class path are compiled to a place outside the root project.

A named class nested in a test class counts as a class of its own when it is added or removed. These do
not count, so pin a test that lists them with `alwaysRun`:

- a class nested in a main class that stays: ordinary edits add and remove these, and each would run every
  test after a Spring scan;
- a class the compiler names, such as an anonymous class, a lambda or a Groovy closure (`OrderTest$1`): a
  test that only counts class files is not run for one;
- a package's first class in the test output, if a scan looked for that package earlier and found nothing;
- a class moved from one source file to another that both stay, one main and one test or in two modules: the
  map does not say which output held it;
- a class added to or removed from a source file that stays, in a source set that is not on the task's class
  path;
- a class in a copy the build makes outside its build directories, or without the package's directories.

What the rule cannot see, each closed by [`loadedClassesStrict`](#closing-the-known-gaps):

- a server, container or compiler daemon outside the test JVMs that scans the compiled classes;
- a test that checks whether a directory exists, or a directory's or jar's time or size, which
  `attributeReadsStrict` does not see either;
- a list of classes in an encoded form, in a cache outside the root project, or written by the build just before the tests start to a place that is no module's build directory (an included Gradle build's is none);
- a copy of the classes outside the root project;
- a directory listed through a mount or drive that shows it, but not the whole root project, from outside;
- a file only probed for on disk under a name put together at run time, or by a class loader that is not
  the JDK's and probes for files on its own.

### An annotation kept in the class file

An annotation with `RetentionPolicy.CLASS`, Java's default (`@Contract`, `@Internal`, many
`@Experimental`), or Kotlin's `BINARY` is in the class file, and reflection never returns it. An edited
class whose class-level annotations are all of that kind runs no test when no test JVM loaded it or read
its class or source file, as one without annotations does. A test that opened the class file, itself or
through a library, runs, and so do the tests that ran after it in the same JVM. Which kind an
annotation is comes from the edited class's own file, so its type is not looked up. Such a class still
runs every test, and `yoriwakeExplain<Task>` says why, when:

- its annotations, or those of its members, are not the capture's: one was added, removed, given another
  value or another retention. An annotation processor or another tool of the build can then write what it
  did not write before. In a Kotlin class this includes `kotlin.Metadata`, which changes with its
  declarations. So does an annotated nested class that is gone or changed. A class left with no class-level
  annotation is judged as any other without one;
- a test JVM read a file, other than a class file, or listed a directory or a jar in a module's build
  directory that is not on the test classpath, or one whose place could not be told, or its reads and
  listings were not all recorded, as before 0.12.0: the build can write there what it found in the
  annotations, just before the tests start. What it writes on the classpath is compared. Where Maven runs
  in one module's directory over the root's map, any file a test read, and any directory or jar it listed,
  below the root and outside that module counts as one the build may write;
- a module builds outside the root project, where such a read is not recorded;
- it is in the task's own test output and declares no test;
- the map records no annotations, or was recorded without the class.

The gaps are those of a class with no annotation, each closed by
[`loadedClassesStrict`](#closing-the-known-gaps): a server, container or compiler daemon outside the test
JVMs that scans the compiled classes, a copy of the class outside the root project, a file the build
writes just before the tests start outside its modules' build directories (in an included Gradle build's,
for one), and a class the build generates from
the edited one off the test classpath (an index class, a shrunk jar) that a test loads or reads under
another name. A test that only asks whether a file the build writes exists, or its size or time, without
opening it is not seen either, unless [`attributeReadsStrict`](#closing-the-known-gaps) is set.

## What coverage does not record

Coverage records what each test executed. Some tests depend on a class without executing it, and
these are the rules that keep them selected:

- **Annotations.** A framework's scan, condition, profile or qualifier, or an `@Aspect`'s pointcut,
  acts on a class through its annotations, and to read them it loads the class or opens its class
  file. The map holds both for every test, so a changed annotation runs the tests that executed,
  loaded or read the class, as any other change to it does. A scan can also find a class by listing a directory, which the map holds too: once
  any test listed one, a new class runs everything (see [a new class](#a-new-class)).
- **Rewritten bytes.** A weaver, a generator or a post-processor can change a class without
  touching its source. Such a class selects every test that executed it; one no test executed
  forces a full run. One exception: a class whose only difference is where its synthetic methods
  sit, as the AspectJ weaver writes them in another order from build to build, is no change. That
  order is not visible to a test: reflection does not list methods by their place in the class
  file, and the order it uses is not specified and can differ between two JVMs. A synthetic method
  that shares its name with another method (a bridge) keeps its place, out of caution. Any other
  difference counts: the order of the methods you wrote, of fields, or anything inside a synthetic
  method. A map recorded before 0.8.0 compares as before until the next recording.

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
    unless it is a [reviewed child process](#reviewed-child-processes). So does a file opened by its
    name in a directory held open (a `SecureDirectoryStream`), which no path tells. So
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
    Suite, JUnit 4, TestNG, Spock, Kotest, ArchUnit or jqwik, on its own or inside a `@Suite`;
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
property applies the wide rule. A file of the same name on `java.library.path`, or beside the
library's jar where its loader looks there, is taken to be the library.

A load counts once the JDK has opened a library: judged by the file it resolved, not the name asked
for, so a class loader's `findLibrary` that returns another file is judged by that file. An attempt
that finds no file, as a library trying several names for its platform makes, is not a load. On
macOS 11 or later, where system libraries have no file on disk, the JDK skips that check and an
attempt is not a load only when opening it fails.

| Library | Loading class | Reviewed | What its native code opens |
|---|---|---|---|
| Netty epoll transport | `io.netty.util.internal.NativeLibraryUtil` | [4.2.18.Final](https://github.com/netty/netty/tree/netty-4.2.18.Final/transport-native-epoll/src/main/c) | `/proc/sys/net/ipv4/tcp_fastopen`; a file whose path is passed to `FileDescriptor.from`, opened write-only; otherwise only descriptors Java opened |
| Netty kqueue transport | `io.netty.util.internal.NativeLibraryUtil` | [4.2.18.Final](https://github.com/netty/netty/tree/netty-4.2.18.Final/transport-native-kqueue/src/main/c) | a file whose path is passed to `FileDescriptor.from`, opened write-only; otherwise only descriptors Java opened |
| Netty io_uring transport (conditional, below) | `io.netty.util.internal.NativeLibraryUtil` | [4.2.18.Final to 4.2.22.Final](https://github.com/netty/netty/tree/netty-4.2.22.Final/transport-native-io_uring/src/main/c) only | a probe file in the temporary directory, written and never read; as epoll otherwise; the kernel opens nothing for the operations Netty submits |
| Netty io_uring transport (incubator) | `io.netty.util.internal.NativeLibraryUtil` | [0.0.26.Final](https://github.com/netty/netty-incubator-transport-io_uring/tree/netty-incubator-transport-parent-io_uring-0.0.26.Final/transport-native-io_uring/src/main/c) | a probe file in the temporary directory, written and never read; as epoll otherwise |
| netty-tcnative BoringSSL build (conditional, below) | `io.netty.util.internal.NativeLibraryUtil` | [2.0.84.Final to 2.0.87.Final](https://github.com/netty/netty-tcnative/tree/netty-tcnative-parent-2.0.87.Final) only | certificate and key files a test names by path; `/dev/urandom` where `getrandom` is missing |
| Netty macOS DNS resolver | `io.netty.util.internal.NativeLibraryUtil` | [4.2.19.Final](https://github.com/netty/netty/tree/netty-4.2.19.Final/resolver-dns-native-macos/src/main/c) | nothing; it asks the system's DNS configuration service, which reads its fixed files in its own process |
| Conscrypt | `org.conscrypt.NativeLibraryUtil` | [2.7.0](https://github.com/google/conscrypt/tree/2.7.0/common/src/jni) | `/dev/urandom` where `getrandom` is missing; no path from Java |
| Amazon Corretto Crypto Provider | `com.amazon.corretto.crypto.provider.Loader` | [2.5.0](https://github.com/corretto/amazon-corretto-crypto-provider/tree/2.5.0/csrc) (AWS-LC v1.47.0) | `/dev/urandom` where `getrandom` is missing, and `/dev/sysgenid`; no path from Java, and no configuration file |
| snappy-java | `org.xerial.snappy.SnappyLoader` | [1.1.10.8](https://github.com/xerial/snappy-java/tree/v1.1.10.8/src/main/java/org/xerial/snappy) | nothing |
| zstd-jni | `com.github.luben.zstd.util.Native` | [1.5.7-20](https://github.com/luben/zstd-jni/tree/v1.5.7-20/src/main/native) | nothing |
| lz4-java (`at.yawk.lz4`, and `org.lz4` 1.8.0) | `net.jpountz.util.Native` | [1.12.0](https://github.com/yawkat/lz4-java/tree/v1.12.0/src/jni) | nothing |
| RocksDB | `org.rocksdb.NativeLibraryLoader` | [11.8.1](https://github.com/facebook/rocksdb/tree/v11.8.1/java/rocksjni) | the files of a database in the directories a test names, only by the names RocksDB itself writes; fixed `/proc` and `/sys` paths |
| Gradle native-platform (conditional, below) | `net.rubygrapefruit.platform.internal.NativeLibraryLoader` | [0.22-milestone-29 and -30](https://github.com/gradle/native-platform/tree/0.22-milestone-30/native-platform/src/main/cpp) only | nothing; it lists directories and reads file metadata and link text for paths a test names, and on Linux the mount table |
| Gradle file events | `org.gradle.fileevents.FileEvents` | [0.2.8](https://github.com/gradle/gradle-fileevents/tree/0.2.8/src/main/cpp) | nothing; it watches the directories a test names for changes |
| SQLite JDBC (conditional, below) | `org.sqlite.SQLiteJDBCLoader` | [3.53.4.0, 3.54.1.0 and 3.55.0.0](https://github.com/xerial/sqlite-jdbc/tree/3.55.0.0/src/main/java/org/sqlite/core) only | the database files a test names and the journal, WAL and lock files SQLite names after them; random temporary files; `/dev/urandom` |
| JavaFX software renderer, effects, JPEG decoder, and Swing and printing glue (`libprism_sw`, `libdecora_sse`, `libjavafx_iio`, `libprism_common`) | `com.sun.glass.utils.NativeLibLoader` | [27.0.1.1](https://github.com/openjdk/jfx27u/tree/27.0.1.1-ga/modules/javafx.graphics/src/main) | nothing; images are read through Java streams |
| JavaFX text, macOS only (`libjavafx_font`) | `com.sun.glass.utils.NativeLibLoader` | [27.0.1.1](https://github.com/openjdk/jfx27u/tree/27.0.1.1-ga/modules/javafx.graphics/src/main/native-font) | the fonts macOS's font service lists; a font file by a path from Java, which Java has read first |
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
  loads modules from paths the environment names; JNA, which calls any native function; JavaFX's
  text library on Linux, whose fontconfig reads its configuration and fonts from paths the
  environment names; JavaFX's windows (`libglass`), which on Linux load GTK and the modules the
  environment names, and on macOS open an icon at a path the environment names; and jkeychain,
  whose calls open the keychain files that a preferences file under `HOME` names.
- A JavaFX test JVM narrows past its native loads only when it opens no real window (such as with
  `-Dglass.platform=Headless`, JavaFX 26 or later) and renders in software (`-Dprism.order=sw`).
  Otherwise it loads `libglass`, or a GPU renderer (`libprism_mtl`, `libprism_es2`), which was not
  reviewed. On Linux it also applies the wide rule from its first use of a font, at the latest its
  first scene, which loads the text library. WebView's and media's libraries were not reviewed.
- netty-tcnative's BoringSSL build is listed by what the file is, not its name, which its OpenSSL
  build shares: the loaded file counts only when its bytes equal the native resource of a jar on
  the loading class's class path whose Maven metadata names `netty-tcnative-boringssl-static`, and
  no other artifact of Netty's, at a version listed. A copy on `java.library.path` counts when
  it is byte for byte that resource. On macOS, a set `DYLD_` variable applies the wide rule, since
  it can load another library than the file compared.
- SQLite JDBC is listed on a condition. Once a connection enables extension loading (the
  `enable_load_extension` property, `SQLiteConfig.enableLoadExtension(true)`,
  `SQLiteDataSource.setLoadExtension(true)`, or a direct call), SQL can load any native library by
  name. Every one of those ends in the driver's native `NativeDB.enable_load_extension`, which the
  agent wraps as the class is defined, so a call that turns it on touches every class from there.
  The entry counts only at the exact versions listed, read from the driver jar's own version file,
  and only when the JVM can wrap a native method and the driver's `NativeDB` in the loading class's
  loader takes the wrap; otherwise the load applies the wide rule. The agent wraps five more of its
  natives the same way, on the same condition: those that open, restore from or back up to a file and
  those that take SQL. So a database file the driver opens counts as read from there on, with its
  `-journal` and `-wal` files: one a connection's address names, one `restore` or `backup` names, and one
  `ATTACH` or `VACUUM INTO` names as a plain string. Where either names it another way, such as a
  parameter, the statement counts as a read of every file. A database in memory counts as none. On
  Linux the driver runs `uname` to find its library unless `org.sqlite.lib.path` names its folder,
  and that child process runs every later test in the JVM anyway.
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

- **On Gradle, a run yoriwake instruments** leaves the test task's JaCoCo destination file holding
  what the run executed, as it would without yoriwake. The agent takes JaCoCo's data and resets it
  around every test, so after the tests yoriwake appends each test's record to what JaCoCo wrote. A
  run whose tests failed has its file completed before the project's JaCoCo report and verification
  tasks run. JaCoCo's Sessions page then lists one session per test, and the file is about as large
  as the run's own records under `.gradle/yoriwake`: it grows with tests times instrumented classes,
  and it is part of the test task's build cache entry.
  - Without `includes` on the task's `jacoco` extension, yoriwake scopes JaCoCo to the build's own
    packages: those its sources declare, and, as the test task starts, those of the main classes
    compiled in its module and in the modules on its test classpath. Generated sources therefore
    count from a clean checkout on. Where the `includes` would then take more than 16,000 characters,
    about 500 separate packages, none is added and the run warns: name them in `includes`. A module
    is not told where its classes reach the tests only inside another module's jar, or where its own
    jar lies outside its build directory and the task does not run on its suite's classpath: name its
    generated packages there too.
  - `includes` the build sets are never changed. One written with slashes (`org/acme/**`) counts as
    the same one with dots, as in JaCoCo, `excludes` too and on Maven. The map records the scope
    JaCoCo's agent starts with, those a `doFirst` of the build sets among them. Where the build adds
    an action that runs after yoriwake last looks at the task, the map records none, and a change to
    a class no test ran runs every test.
- **On Gradle, a run yoriwake does not instrument** leaves no execution file, with or without `clean`, unless
  [`carryCoverage`](#the-coverage-of-left-out-tests) is on:
  the one an earlier run left is deleted, as Gradle deletes it before a run JaCoCo instruments. So
  `jacocoTestReport` and `jacocoTestCoverageVerification` are skipped for want of data. A skipped
  verification has checked nothing. These runs are:
  - selecting runs that narrow;
  - selecting runs that run everything while the map already covers the commit;
  - selecting runs that run everything over a map recorded with a test JVM per class;
  - selecting runs in optimistic mode, or with tests named (`--tests`);
  - complement runs, except one that runs everything and records;
  - runs declined over in-JVM parallelism, and with `recordSequentially` on every run of such a suite
    that keeps its parallel scheduling, an observing one included.
- **On Maven, a run yoriwake instruments** adds its tests' coverage to the file JaCoCo's agent
  writes (`prepare-agent`'s `destFile`, `target/jacoco.exec` by default) as soon as the Surefire or
  Failsafe execution ends, its tests passed or not. `jacoco:check`, `report` and `report-aggregate`
  then read what they would without yoriwake, for the packages JaCoCo's agent instruments. The
  coverage goes in as one session per execution.
  - A `destFile` with `${surefire.forkNumber}` gets the whole run's coverage in one fork's file; the
    others hold only what JaCoCo wrote. Merge them, as without yoriwake.
  - With `append=false` and several test JVMs on one file, JaCoCo alone keeps the last JVM's
    coverage. The added session holds every JVM's.
  - An agent that writes no file as its JVM exits (`output` other than `file`, `dumpOnExit=false`)
    gets none. A recording run then warns, since what is dumped from it lacks the tests' coverage.
  - Without `<includes>` on `prepare-agent`, yoriwake scopes that agent to the reactor's own packages:
    those its sources declare, and, once a test execution starts, those of the classes compiled into
    the output directories of its module and of the reactor modules it depends on. Generated sources
    therefore count, and a change to such a class runs the tests that ran it; over a map
    recorded before 0.12.0 it runs every test, as it did, until the next complete recording. A new
    source file in such a package is judged as [any new class](#a-new-class), and a change to one
    whose class no test loaded as in any other package; over a map recorded before 0.13.0 either
    runs every test, until the next complete recording. A generated class no test recorded still
    runs every test when it is new or changes. Where the added packages would make the test JVM's
    command line too long for Windows, none is added and the run warns: name them in `<includes>`. A
    reactor whose sources declare no package at all is [declined](#maven) (`no-packages-derived`).
  - That scope reaches the agent alone. `report`, `check` and the other goals an `<execution>` holds
    beside `prepare-agent` read every class the POM gives them, as without yoriwake.
- **On Maven, a run that leaves tests out** adds only the coverage of the tests it ran, and says so
  when a module declares a JaCoCo goal that reads it. JaCoCo appends, so without `clean` the file
  also holds earlier builds'. `jacoco:check` still runs and can fail a rule the whole suite meets:
  run it in a build that does not select.
- **On Maven, a run that captures nothing and runs every test** (a selecting run whose map already
  covers the commit, or one declined over in-JVM parallelism) leaves the file as JaCoCo wrote it,
  complete.
- **A job whose coverage report matters** runs without the select flag (`-Pyoriwake.select`, on
  Maven `-Dyoriwake.select`). It records, so it reports everything it ran. Or it adds
  [what the left-out tests covered](#the-coverage-of-left-out-tests).
- **A test JVM newer than Gradle's default JaCoCo** (see [New JDKs](#new-jdks)) gets the plugin's
  bundled JaCoCo agent. `jacocoTestReport` keeps `jacoco.toolVersion` and reads that agent's
  execution file as it reads its own.

### The coverage of left-out tests

A coverage gate or an upload reads a narrowed run as a drop, though the left-out tests still cover what
they did. With `carryCoverage = true` in the extension (`-Pyoriwake.carryCoverage` for one invocation; on Maven
`<carryCoverage>` or `-Dyoriwake.carryCoverage`), a recording also keeps what each test covered, and a
run that leaves tests out adds it to the build's JaCoCo report. Off by default, because it changes
that report's numbers. It changes no selection.

**Carried coverage was not measured by the run.** It stays apart from what was, on Gradle in
`build/yoriwake/<task>/`. The next run removes it, with the setting or without:

- `ran.exec`: what the tests this run ran covered. JaCoCo's usual place stays empty, so that no other
  report takes part of the suite for the whole.
- `carried.exec`: what the left-out tests covered when the map was recorded, as one session named
  `yoriwake-carried-<commit>`. JaCoCo's Sessions page and XML report list it.
- `carried.tsv`: the commit, each test carried, and whatever was not, with the reason. The run prints the counts.

`jacocoTestReport` reads both files. **A verification does not, and is skipped after a narrowed run, as
without the setting**, until the build says that it may pass on carried coverage. So is any other report:

```kotlin
tasks.jacocoTestCoverageVerification {
    executionData(fileTree(layout.buildDirectory.dir("yoriwake/test")) { include("*.exec") })
}
```

What is carried is what the tests the safe rule left out covered, of classes whose bytes are still the
recorded ones. In `carried.tsv`:

| Reason | Not carried |
|---|---|
| `class-not-matched` | A class whose bytes changed since the recording |
| `not-instrumented` | A class JaCoCo's `includes` or `excludes` leave out now |
| `not-recorded` | A class JaCoCo did not instrument when the map was recorded and does now |
| `class-partly-run` | The setup of a test class of which this run ran some tests |
| `not-decided` | A recorded test this run neither ran nor left out, such as a deleted one |
| `no-owner` | Code run before a test or between two that the engine names no class for, such as a JUnit 4 class's `@BeforeClass` |
| `no-coverage-recorded` | A left-out test whose coverage the recording could not read |

A run that cannot carry is as without the setting (on Gradle it leaves no file), and its line names why:

| Reason | Why |
|---|---|
| `no-recorded-coverage` | The map was recorded without the setting: record with it. A Gradle test task that is up to date or comes from the build cache records nothing: add `--rerun` |
| `recorded-in-isolation` | The map comes from an [isolated recording](#recording-each-test-class-in-its-own-jvm), where a test can cover code it never reaches beside the others |
| `jacoco-version-changed`, `filter-changed`, `forking-changed`, `scope-unknown` | JaCoCo, the build's test filter or whether each test class has a JVM of its own is not as at the recording, or what JaCoCo instruments cannot be told |
| `decisions-partial` | Which tests were left out, or by which rules, is not fully known, as after a test JVM that was killed |
| `not-measured` | JaCoCo left no file for the tests that ran |
| `earlier-coverage` | On Maven, JaCoCo's file already held an earlier build's coverage: run with `clean` |
| `classes-unreadable`, `not-written` | A file could not be read or written |

- **Where it differs from a full run's report.** It assumes that a left-out test runs the same code
  again: one that depends on time or chance may not. A selected test that starts without the tests before it
  can run code a full run would not, and what only the pieces in the first table covered is missing.
- **What it costs.** JaCoCo stays on in a narrowed run, and in a selecting run that runs every test
  without recording, whose report is then whole. The recorded coverage is part of the map, its CI cache and its
  [digest](#who-can-write-the-map-you-restore).
- **Never carried:** on a run in [optimistic mode](#optimistic-mode), a complement run, or one with `--tests`.
- **On Maven** `jacoco:report` and `jacoco:check` read one file each, so nothing is added by itself.
  The carried file is `target/yoriwake/surefire/<execution>/carried.exec` (`failsafe` for Failsafe's), and JaCoCo's own
  stays as it is. Merge the two into a third, and have the report read that:

```xml
<execution>
  <id>merge-carried</id>
  <phase>verify</phase>
  <goals><goal>merge</goal></goals>
  <configuration>
    <destFile>${project.build.directory}/jacoco-all.exec</destFile>
    <fileSets><fileSet>
      <directory>${project.build.directory}</directory>
      <includes><include>jacoco.exec</include><include>yoriwake/**/carried.exec</include></includes>
    </fileSet></fileSets>
  </configuration>
</execution>
<execution>
  <id>report-carried</id>
  <phase>verify</phase>
  <goals><goal>report</goal></goals>
  <configuration><dataFile>${project.build.directory}/jacoco-all.exec</dataFile></configuration>
</execution>
```

## Left-out tests in the JUnit XML report

A left-out test is in no report of the build's, so a CI dashboard shows a narrowed run as one that lost
tests. With `reportDeselected = true` in the extension (`-Pyoriwake.reportDeselected` for one invocation;
on Maven `<reportDeselected>` or `-Dyoriwake.reportDeselected`), a selecting run adds them to the JUnit XML the
build wrote, as skipped tests:

```xml
<testcase name="sub()" classname="com.acme.CalcTest" time="0.0">
  <skipped message="not selected: SKIPPED">yoriwake left this test out of the run: …</skipped>
</testcase>
```

Off by default: **it raises the report's `tests` and `skipped` counts**, and some dashboards and gates fail a build
over skipped tests. It changes no selection, and no test's result.

- **The names are the build's own.** A test has the class and name it has when it runs, so its history on a
  dashboard goes on across narrowed and full runs.
- **Where.** In the report of its class, where Gradle's or Surefire's own content stays as it is but for the two counts. A
  class that ran nothing gets a report of its own, with the property `yoriwake.deselected`. On Maven,
  Failsafe's reports too, never `failsafe-summary.xml`. A run whose tests fail reports them as well. The
  next run on Gradle then neither takes its result from the build cache nor stores it there.
- **The reason** after `not selected: ` is the test's in `decisions.tsv`:

| Reason | Meaning |
|---|---|
| `SKIPPED` | The change reaches nothing the test used when the map was recorded |

- **What is not added,** and counted in the line the run prints, as is a test whose report could not be written:
  - a parameterized, repeated or dynamic test, a Spock feature with a `where:` block and a Kotest spec: a report lists
    their invocations, which have no names until they run;
  - a test of an engine whose names in a report are not known. Known are JUnit Jupiter, Vintage, plain JUnit 4,
    Spock and the Platform's TestNG engine, and on Gradle ArchUnit;
  - a test the report already has under the same class and name, such as one that a `@Suite` also runs;
  - a test only [optimistic mode](#optimistic-mode) left out, which may reach the change.
  - every test on a JUnit Platform older than 1.8, which does not say what the build's own filter leaves out.
- **Never added:** a test the build's own filter leaves out, and those a complement run leaves out, which ran
  elsewhere.
- The run also says when a test JVM left no whole record, as one that was killed: its left-out tests may be missing.
- **Nothing is written** where the XML report is switched off, or on Maven where its directory cannot be told or its
  reporter names tests by their display names (`usePhrased…`).
- **On Maven without `clean`** Surefire leaves the reports of classes it did not run. One of an earlier build whose
  classes this run reports is replaced or removed.
- Gradle's HTML report and build scans do not show them: both are made from Gradle's own results.

Tested on Gradle 8.14 and 9.8.0, and with Surefire and Failsafe 3.0.0, 3.5.6 and 3.6.1.

## GraalVM native tests

GraalVM's native plugins (`org.graalvm.buildtools.native` on Gradle,
`org.graalvm.buildtools:native-maven-plugin` on Maven) have the test run list the ids of the tests that
ran, and build the native test image from that list alone: a test missing from it is never tested
natively, and the build passes.
Tested with version 1.1.21 of both plugins and images built by GraalVM Community 17.0.9.

- **An image made from a narrowed run holds every test.** A selecting or complement run adds the ids of
  the tests it left out, in a file of its own (`junit-platform-unique-ids-yoriwake-…txt`) beside JUnit's.
  It narrows on the JVM only: a test no change reaches there can still fail natively, where
  reachability metadata or build arguments changed. It holds for an image made in the same build and in
  a later one (`nativeTest -x test`).
- A test the build itself leaves out, by a tag or a name filter, is not added. When a whole JUnit 3
  `suite()` is left out, those of its tests that JUnit runs whatever the build's filter says are added,
  for example in a sub-suite or under a `TestSetup`. A test that only a library's JUnit filter leaves
  out of such a suite is added too.
- If that file cannot be written, the console says that an image made from there lacks the tests, and
  on Gradle the test task is not up to date for the next build.
- **A budgeted recording** (`-Pyoriwake.isolatedCaptureBudget`, Gradle) in a build that makes the image
  records every class in shared JVMs, since the classes it isolates can run in a later task the image build
  does not wait for.
- **A project that turns on JUnit's `UniqueIdTrackingListener` itself**, without GraalVM's plugin, gets
  the ids of the tests that ran and no others, unless a task of the same Gradle build makes a native test
  image from them.
- **On Maven the lists stay until `mvn clean`**, JUnit's and this one: the image can still name a test
  since renamed or removed, as it does without yoriwake.
- **Not covered:** `nativeTest -x test` after a budgeted recording that left classes to
  `testYoriwakeIsolated`, which then did not run, builds the image without them; run `test nativeTest`
  instead.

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

A release supports what its functional suite ran, green, on the release's gate commit, and again on
the candidate when its build files or dependency versions changed after it. Each cell runs as the
shards of its system (`.github/matrix-cells.json`), each a job of `.github/workflows/matrix.yml`
with its share of the test classes: an operating system, a Gradle version and the JDK Gradle's
daemon runs on, written `<os>/<gradle>/<jdk>` below. Each row names the cells that ran it and the
tests that prove it, and a check on every pull request keeps the table and the cells in step.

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
| OS | Linux | `linux/*/*` | `SelectionFunctionalTest.a change selects only the tests that reach it` |
| OS | macOS | `macos/*/*` | `SelectionFunctionalTest.a change selects only the tests that reach it` |
| OS | Windows | `windows/*/*` | `SelectionFunctionalTest.a change selects only the tests that reach it` |
| Engine | JUnit Jupiter 5.11.4, narrowed | all | `SelectionFunctionalTest.a change selects only the tests that reach it` |
| Engine | JUnit Jupiter 6.1.3, narrowed | all | `EngineSupportTest.a Jupiter suite on JUnit 6 is captured and selected` |
| Engine | JUnit 4.13.2 on the vintage engine 5.11.4, narrowed | all | `EngineSupportTest.a JUnit 4 suite on the vintage engine is captured and selected` |
| Engine | Spock 2.3-groovy-4.0, narrowed | all | `EngineSupportTest.a Spock specification is captured and selected` |
| Host | `java` | all | `SelectionFunctionalTest.a change selects only the tests that reach it` |

The same runs capture a map on Linux and select against it on Linux, and show that a map from
another operating system is refused: one from Linux on macOS, and one from macOS on Linux, each run
everything as `environment-changed` ([The environment fingerprint](#the-environment-fingerprint)).

- **Gradle.** 8.14 is the plugin's compile floor; 9.8.0 is the newest version run. Versions between
  them are not run. A newer Gradle is untested, not declined: the plugin keeps running there.
  Below 8.14, on a JDK 21 daemon, the plugin declines: every run is a full run, and the audit
  reports `gradle-too-old`. On an older daemon JDK the plugin does not resolve at all: its metadata
  asks for JVM 21, so the build fails. Gradle before 8.5 cannot run on JDK 21 (Gradle's
  compatibility matrix), so it always takes this path.
- **Daemon JDK.** The plugin's classes are compiled for Java 21, so 21 is the floor.
- **Test JVM JDK.** The agent is compiled with `release = 11`, so 11 is the floor. On Maven an
  execution whose tests run on an older one (`<jvm>`, `<jdkToolchain>`, maven-toolchains-plugin) is declined
  (`test-jvm-unsupported`) and runs every test. A test JVM on 25
  is tested with Gradle 9.8.0 only: Gradle runs Java 25 toolchains from 9.1.
- **Not in the table, so not tested on a release:** Android hosts (below), and Kotlin Multiplatform
  until a release's matrix run has run its functional test; Kotest and plain TestNG (`useTestNG()`), which
  the suite runs in every cell but which are captured and always run in full rather than narrowed, and plain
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
- **`test-jvm-unsupported`**: a newer yoriwake, or a test toolchain of an older Java, from 11 on. When Gradle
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
jacoco-maven-plugin `<version>` is always the agent; where [yoriwake adds it](#jacoco-on-maven), that is
0.8.15 or the version in `<pluginManagement>`.

### Supported hosts

The plugin attaches to a project that applies one of these:

- `java`, and the plugins that apply it, such as `java-library` and `org.jetbrains.kotlin.jvm`;
- `com.android.application`, `com.android.library`, `com.android.test`,
  `com.android.dynamic-feature` or `com.android.kotlin.multiplatform.library`, for their unit-test
  tasks (Robolectric suites: [Android and Robolectric](#android-and-robolectric));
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
- **Declined** (`kotlin-multiplatform`), in a module that applies none of the Android plugins above:
  a JVM target with its own name, such as `jvm("desktop")`, whose sources are not under a `jvm*`
  directory.
- **Not covered:** `withJava()` on a Kotlin Gradle plugin before 2.1.20, where the module also
  applies `java`, its own packages leave the scope, and every change runs everything; source
  directories moved out of `src/<set>/kotlin`, or JVM sources in an intermediate source set, which
  are not in the functional test. Native, JS and Wasm test tasks are not `Test` tasks and always
  run in full.
- **Android target:** `androidTarget()` beside `jvm()`, through the plugin or the init script,
  with the configuration cache on (tested with AGP 8.13.2 on Gradle 8.14, and AGP 9.5.2 with
  `android.builtInKotlin=false` and `android.newDsl=false` on Gradle 9.8): `jvmTest` narrows, the
  Android unit tests always run in full. On Gradle 8 with AGP 8, a build that applies `jacoco`
  before `com.android.library` fails storing the configuration cache, with or without this plugin;
  apply it after.
- **Android target on `com.android.kotlin.multiplatform.library`:** with or without `jvm()`, through
  the plugin or the init script, with the configuration cache on (tested with AGP 8.13.2 on Gradle
  8.14, and AGP 9.5.2 on Gradle 9.8, no opt-out properties): `jvmTest` and the Android host tests
  (`testAndroidHostTest`) narrow on the JUnit Platform. On JUnit 4's own runner they run in full,
  unless [`narrowPlainRunners`](#narrowing-plain-junit-4-by-class) is set.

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
- **On Maven, a module packaged `apk`, `aar` or `apklib`** (the abandoned android-maven-plugin) is
  declined (`maven-android-packaging`): every test runs and nothing is captured. Robolectric tests
  in a plain `jar` module are not Android packaging, and this decline does not apply to them.
- **Not checked:** another major version of Robolectric; AGP 9; a change that skips a per-SDK or
  `Activity` test on the sample (their classes are first used by its first test, so every such
  change ran all 9); attribution of the sample's `MainActivity`, which no mutation made fail.

### Windows

The functional suite runs on Windows in every cell of the matrix above, for each release, and the
unit suites on every pull request, from a checkout with Windows line endings. A map is per
operating system: one recorded on Linux or macOS makes a selecting run on Windows run every test
as `environment-changed`, and the reverse, so a CI job that tests on several keeps one map per
operating system, with the OS in its cache key.

[The done check](#the-done-check) and the [agents' hook](../integrations/README.md) run there with
each release, and with a change to more than the Maven half of the plugin: on one Gradle build through `gradlew.bat`, on one Maven build through `mvn.cmd`, and the hook under
the `sh` of Git for Windows, each with a yes, a no and a build that does not start. Not tried on Windows, as those tests
stand in a shell script for the wrapper: a filter, a skipped or declined task, and the other cases that turn a yes into
a no. They run on Linux and macOS, over the same code. `mvnw.cmd` was not tried either.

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
  file with `eol=` in `.gitattributes` so every checkout writes it alike, or set
  [`lineEndingsStrict`](#closing-the-known-gaps), which compares every classpath file, and every
  tracked file a test opens by its path, by its bytes.
- **Native libraries.** No Windows build is on the [reviewed list](#native-libraries), so on
  Windows every native library applies the wide rule.

## What is not supported

### Known, not fixed yet

What a default setup can meet comes first. Earlier releases have these too, unless an entry says otherwise.

**Can leave out a test, on default settings:**

- **A resource names another module's file in an unusual form** (since 0.6.0). When the only thing
  that names the file is a resource of the tested module that is compressed, or in an encoding that
  does not keep ASCII bytes as they are and is not UTF-16, the name is not found, and an edit to the
  file is dropped when nothing else keeps it. Pin the tests concerned with `alwaysRun`.
- **A name in another letter case than git's, where the file system ignores case** (macOS, Windows), when
  it is a path or class written as text in a resource or a file a test reads: it is not found. Write it as
  git does, or pin the tests with `alwaysRun`.
- **Gradle: a listener in the build script writes a file that a test reads** (`beforeSuite`, `beforeTest`,
  `addTestListener` and the like), and an edit of the script changes only what it writes, until
  [`doFirstEnvironmentStrict`](#closing-the-known-gaps) is set. See
  [Other limits](#other-limits), "Build output a test reads by path".
- **Gradle: a build edit changes what a task writes, and only tasks yoriwake does not follow stand between it
  and the test task,** such as a compilation or a jar, and a test only lists the folder, asks the file's size, or
  reads it outside the project. See [Build file edits](#build-file-edits).

**Can leave out a test, only with a setting you turned on:**

- **You take the settings the doctor recommends from a replay.** It counts a setting as safe when it
  missed none of the failures the replayed commits caused ("0 of m"). A possible miss, a test the
  setting left out that failed only inside the suite and passes alone (an order-dependent failure),
  does not keep it out. Read the possible misses in the replay's `settings.md` first.

**Costs time, leaves out nothing:**

- **Gradle, with the configuration cache on:** some edits make Gradle store a new entry where it alone
  reuses the one it has, and so configure the build again. Any build does so when an edit adds or
  removes a package the sources declare, and a run of the tests after a commit or a change of branch. A
  selecting, observing or complement run also stores one when a file joins or leaves the change set, when a
  changed source declares other types or stops holding code, when a changed file that `pathIgnore` matches
  is edited again, and, where a task before the tests reads a tree above other modules, when a file or a
  build directory comes or goes in one of those. Further edits of the same files keep the entry. What configuring
  the build does comes back with it: the tasks of an included build that holds build logic, and a notice
  of deprecated Gradle features.
- **Gradle, with the configuration cache on and a value source that holds a build service or files of a
  configuration** (Gradle's `ValueSource`, as in the IntelliJ Platform plugin), where an argument or an input of the test task comes
  of it: `yoriwakeDoctor`, `yoriwakeExplain<Task>`, `yoriwakeQuery` and `yoriwakeFetchMaps` store no entry,
  so each of these commands configures the build. Before Gradle 9.0 they print why they could not answer
  and ask for `--no-configuration-cache`. Recording and selecting store and reuse their entry as in any build.

### Other limits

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
  `yoriwake { alwaysRun.add("com.acme.FlakyTest") }`, or `-Pyoriwake.alwaysRun=<glob>`, or every
  test class carrying an annotation, `alwaysRun.add("@com.acme.OrderDependent")`
  ([Properties and tasks](commands.md#properties-and-tasks)). A pin only ever adds tests, and a
  pattern that matches nothing is reported. A pin of the class that declares a `@Nested` class holds for
  that nested class's tests in every subclass that inherits it, not for the subclass's other tests; a
  [query](../llms.txt) lists them as pinned only on JUnit 5.14.5 or 6.2 and later, whose test ids name
  the declaring class. A test that relies on the order of same-named members
  (`getDeclaredConstructors()[0]`) is flaky by itself: reflection's order is not specified, and
  JaCoCo's added method can move it. Every recording attaches JaCoCo's agent, so a build without
  JaCoCo can show such a test only once yoriwake records.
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
    `dependsOn("integrationTest", "src/main/**", "*ContainerIT")` (on Maven,
    `<entry>integration-test=src/main/**{*ContainerIT}</entry>`) runs just the tests it names. That
    narrows only a change that would not run everything anyway: a changed path no class is compiled
    from (a fixture, a migration) still runs every test, unless `pathIgnore` leaves it out, which it
    never does under a source set's directory ([Paths no test reads](#paths-no-test-reads)).
    `alwaysRun` runs them every time, and
    `alwaysRun.add("@org.testcontainers.junit.jupiter.Testcontainers")` every test class carrying
    that annotation ([Properties and tasks](commands.md#properties-and-tasks)).
  - Or set `loadedClassesStrict` ([Closing the known gaps](#closing-the-known-gaps)): a change to
    any class no test executes then runs every test of the task.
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
    read a class file. The same goes for a file the build generates onto the test classpath that only
    such a library opens: a RocksDB database, one Robolectric's native SQLite opens by its path, or a
    certificate or key file handed to netty-tcnative by path. A database SQLite JDBC opens is seen;
  - a call, made by reflection with `setAccessible`, to one of the renamed native methods the agent
    leaves behind when it wraps [SQLite JDBC's](#native-libraries). The renamed
    methods are private and synthetic, so no lookup of public methods reaches one by accident;
  - an operation written into [Netty's io_uring](#native-libraries) ring without its
    `SubmissionQueue.enqueueSqe`, by reflection into Netty's package-private classes.
    `nativeReviewedStrict` ([Closing the known gaps](#closing-the-known-gaps)) closes this case and
    the two above: every native library load then counts as unreviewed;
  - the JDK's class-loading or library-loading internals called by reflection (a native lookup
    such as `Class.forName0`, a class loader's protected `loadClass(String, boolean)`, or
    `ClassLoader.loadLibrary`), which needs `java.base` opened to your code. A class your code
    defines into a JDK package that way reaches them with no further flag, and one it defines under
    the exact name of a JDK class not yet loaded counts as that JDK class. No public entry point is
    on that path, a native method cannot be wrapped once its class is loaded, and code generators
    reflect into class loaders routinely to define classes, so forcing on such reflection would
    widen ordinary suites. `jdkInternalsStrict` ([Closing the known gaps](#closing-the-known-gaps))
    closes this case but for what it lists there, and leaves those generators' definitions out;
  - a class inside a dependency jar that names one of your test classes. The JVM resolves such a
    reference without a call the agent can see, and the check that nothing else names a test class
    searches this build's own classes and jars and every resource, not the classes of dependencies;
  - an edited test class nothing else names, through code that is handed the class without a lookup
    before the class's first test, but is not your build's own code run during discovery: a class
    orderer or listener from a dependency jar, or a test execution listener whose plan-start
    callback runs after yoriwake's own. `editedTestClassStrict` ([Closing the known
    gaps](#closing-the-known-gaps)) closes this case and the one above;
  - a class or source file's size, time or existence, asked without opening the file
    (`Files.size`, `File.length`, `Files.exists`), such as a test that keeps a class file under a
    byte budget. The agent sees a file opened, not its attributes read; a test that also opens or
    loads the class is seen. `attributeReadsStrict` ([Closing the known
    gaps](#closing-the-known-gaps)) closes this case but for what it lists there.
- **Another module's source a test finds without holding its path.** A Java, Kotlin, Groovy or
  Scala source of a module the test task does not reach counts only when one of the task's classes
  holds a path to it of two or more segments. A module the test task hands a path into, or depends
  on a task of, is reached. A test that joins single names (`Path.of("..", "beta", "src", ...)`)
  or walks the tree to the file is skipped when nothing else selects it, unless the source is a
  Groovy or Scala one and the map recorded the read. So is one that holds a
  middle part of the path, which neither starts at the module's name nor ends in the file's name
  (`src/main/java/dev/beta`), and joins the rest. Write the path from the module, or from `src` to
  the file's name, as one string, or pin the test. The same holds for a class source of a module the
  task does reach whose compiled classes no classpath entry carries, such as that module's test
  class, for that module's build script
  and other files (on Maven, those under `src/`), and for a test handed the repository root, or a directory above
  it, that walks to one of them. So does a convention plugin, already applied and unchanged, that
  configures the test from a value the module's build script sets, a script of the tested module,
  one above it or the root that reads every project without naming one
  (`subprojects.map { it.version }`), a `buildSrc` or `build-logic` class that reads the
  module's file, and a settings helper that reads a file of each module it declares by a joined
  path. A module's file outside `src/` that a test opened itself is seen, however it found the path
  (see [How it works](#how-it-works)); one only a child process of the test read is not, nor one a
  test asks for by joined names without opening it: its size, or, for a file the change
  adds, its existence or its place in a directory listing. A `dependsOn` entry, or a test's
  `yoriwake-depends-on:` tag, naming the path keeps such a test running, and `otherModulesStrict`
  ([Closing the known gaps](#closing-the-known-gaps)) every such test.
- **A second edit the Gradle test task does not count.** A changed file that forces a full run, or
  that a `dependsOn` entry or a `yoriwake-depends-on:` tag names, is an input of the test task by its
  content, so each edit runs the task again; for another module's resource or build file, every
  module's test task, which then leaves out what it does not reach. Another module's class source is
  one unless the last run over the same changes left tests out and left the source out too: that run notes
  so (`kept-sources.tsv`, beside the map and no part of it), and a further edit of it leaves the task up to
  date. One case leaves the task up to date, as Gradle without yoriwake does: a run that declined or
  refused before it had a change set (a base git cannot diff, a map of unknown age, more changed files
  than `largeChangeThreshold`). A tag is read from the compiled classes on the test runtime classpath but not from the
  libraries in Gradle's dependency cache: for a tag only such a library's annotation carries, or a
  Cucumber feature file, name the path in a `dependsOn` entry. A file outside the build directories
  that the build or its tests rewrite on every run, such as a log in the source tree, runs the task,
  and every test, on every invocation; listed in `pathIgnore` it still runs the task, and selects no
  test. Under [`testWrittenPathsUnread`](#files-the-tests-write-and-never-read) one the setting leaves
  out does not run the task, unless a tag names it or the tags cannot be read.
- **Build output a test reads by path.** A file under a build directory that is not on the test
  runtime classpath, such as a fixture under `build/` a test opens with `File`, is build state and
  never a change, so one generated from git state, the clock or the environment can change while
  every tracked source stays the same. A test that asserts on its content is skipped when nothing
  else selects it. Set [`buildOutputStrict`](#closing-the-known-gaps), pin such tests, or put the
  file on the test classpath, where it [counts by content](#generated-files-on-the-test-classpath).
  On Gradle the same holds for a file a listener of the build writes as the tests run (`beforeSuite`,
  `beforeTest`, `afterTest`, `addTestListener`, `addTestOutputListener`, `gradle.addListener`): an edit of the
  build script that changes only what the listener writes leaves the test that reads it out. Under
  [`doFirstEnvironmentStrict`](#closing-the-known-gaps) such an edit runs every test where the listener is one
  of the test task's own, wherever it writes. A listener of the whole build (`gradle.addListener`) and an
  action of `gradle.taskGraph` stay open: `buildOutputStrict` closes what they write below a build directory;
  pin the tests that read a file they write outside the root project with `alwaysRun`.
- **Build steps that write into the working tree.** A file outside the build directories that a
  build step writes during a capture, such as a generator writing into `src/`, was touched while the
  tests ran, so it counts as changed on every selecting run until a capture in which nothing writes
  it, and the tests that reach it always run. A file whose only change is its ctime, such as a
  POM Maven 4 hard-links into its project-local repository, counts by its content.
- **A nested JUnit launcher the agent cannot tell apart.** A launcher a test starts from the test
  class path itself, not from a class loader of its own, is recognised as nested because the outer
  test plan is still executing, which the agent learns through its JUnit Platform listener. With
  listeners switched off (`junit.platform.execution.listeners.deactivate`), or for a launcher
  created while the outer launcher is still discovering tests (by an engine whose `discover()` runs
  one), it is filtered like the outer one: it can deselect tests the map holds, and its decisions
  are written beside the outer launcher's. [`nestedLauncherStrict`](#closing-the-known-gaps) closes
  both.
  A launcher running on agent classes another class loader defined is never filtered.
- **Gradle older than 8.14.** API the plugin reads is missing there, and reading around the gap
  could skip a test that should run. On a JDK 21 daemon the plugin declines: every run is a full
  run, and the audit reports `gradle-too-old`. On an older daemon JDK Gradle cannot resolve the
  plugin, because its metadata asks for JVM 21: the build fails loudly rather than running in full.
- **Gradle Isolated Projects.** The instrumentation scope is derived by reading every project in the
  build, which Isolated Projects forbids. The plugin detects it and declines: every run is a full
  run, and the audit reports `isolated-projects`.
- **Gradle's configure on demand** (`--configure-on-demand`, or `org.gradle.configureondemand=true` in
  `gradle.properties`). Gradle then says that the build is configured only after it has listed the tasks, and
  leaves out the projects no asked task needs, so the plugin could neither see every module nor add what writes
  the map. It declines: every run is a full run, and the audit reports `configure-on-demand`, also on
  Gradle 8.14, where such a run once narrowed with a map recorded without it. To record or select, leave the
  flag out, or run with `-Dorg.gradle.configureondemand=false` where the property is set. A run that drops the
  flag alone may reuse a configuration cache entry the declined one stored, which Gradle does not tell apart:
  pass the `-D` there too. Where Gradle's properties or options turn it on, the command a query or the line
  after [a run of tests you named](#after-a-run-of-tests-you-named) gives you has it already.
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
  each hand their test JVMs their own change set, but they share the task's map, so neither changes
  it: the console says `another build ran this test task in this checkout at the same time`, and the
  map stays as it was. After such a run that did not pass, the next one runs every test. A selecting
  run still selects, but leaves no record, so a [complement run](#running-what-a-selection-skipped)
  after it runs every test. An observing run observes nothing. On Gradle a recording that kept
  nothing stays up to date; `--rerun` records it. A build killed on another machine, or in a
  container, counts as running for two days: delete the `running-` file it left beside the map.
  Gradle 9 itself can fail in such a build, whatever yoriwake does: both builds write their test
  results to `build/test-results/test`, and the test task then ends with a `java.io.EOFException`,
  even where its tests passed. Run it again alone.
  Each build keeps its own list of what failed, so a [test retry](#retrying-failed-tests) repeats every
  failed test though another build begins before it.
- **A working directory the complement stamp does not see.** The record's stamp does not include
  the test task's `workingDir`, so a [complement run](#running-what-a-selection-skipped) whose task
  differs from the selecting run's only there uses its record, unless
  [`complementStampStrict`](#closing-the-known-gaps) is set.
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
- **Plain TestNG selection.** Captured from TestNG 6.2 on, never narrowed; with an older one every test
  runs and nothing is recorded. Plain JUnit 4 narrows by whole class with `narrowPlainRunners`; see the
  next section.
- **Changes coverage cannot see.** An edited resource, the Gradle wrapper and a build file whose
  [effect](#build-file-edits) cannot be judged force a full run by design.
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
  be skipped. Such agents are trusted as the JDK is, unless
  [`javaAgentStrict`](#closing-the-known-gaps) is set, which trusts only the
  [reviewed ones](#reviewed-java-agents).
- **Runtime images holding more than the JDK, and exploded JDK builds.** A class the runtime image
  holds outside the `java.*` and `jdk.*` modules (JavaFX in some distributions) counts as yours, so
  an unreviewed [native library](#native-libraries) it loads makes every later test in that JVM run after any change. An exploded
  JDK build's classes are not in an image, so all of them count as yours. Both select wider, never
  narrower.
- **Uncommitted edits git is configured not to see.** Committed changes always count. An uncommitted edit does
  not where git itself takes the file for unchanged: a changed line ending alone under `core.autocrlf` or a
  `text` attribute, the executable bit under `core.fileMode=false`, a link replaced by a file that names its
  target under `core.symlinks=false`, and whatever a clean filter (`filter.<name>.clean`), `ident` or
  `working-tree-encoding` turns into the committed content. In a submodule, a new file git ignores there is no
  change either. A build that can write a clone's
  configuration can also run any command there: do not let untrusted pull requests share a clone, or
  [a map](#who-can-write-the-map-you-restore), with trusted runs.
- **Edits that do not change bytecode.** A comment or formatting change is already served by
  Gradle's build cache, which is better than this tool for anything it covers.

### When Gradle misses an edit

On a Mac Gradle can build without an edit made just before, with yoriwake or without. Its daemon watches the
files between two builds; the system may report a change late, and Gradle then takes the file for unchanged. The
compile task is `UP-TO-DATE`, the tests run on the old classes, and the build is green. Seen with Gradle 8.14 and
9.8, in 9 of 40 edits that a build followed at once in the worst of the runs tried, and never with
`--no-watch-fs`; on Linux two tries missed none, and Windows was not tried. Waiting a few seconds does not help.
Gradle has [a pull request](https://github.com/gradle/gradle/pull/38999) for it, open in January 2027. (Measured
2 January 2027: macOS 27, 10 cores, four daemons at work in turn, each on its own copy of a two-module project.)

**To rule it out,** have Gradle look at the files itself: `--no-watch-fs` for one build, or
`org.gradle.vfs.watch=false` in `gradle.properties`, the project's or the one in your Gradle user home, for all of
them. Gradle then looks at every file in each build: on the same machine 0.89 s in place of 0.86 s (means of 8) where
nothing was to do in 100 modules with 10,000 sources. A [continuous build](#continuous-builds) needs the watching. The
[done check](#the-done-check), the MCP tool, the commands it hands an agent and the sample
[git hooks](#git-hooks) have the flag already.

**A selecting run says when it happened:** `no test of this task ran a change that
nothing has compiled: <sources>`. The task may be up to date itself. It is a warning, as Gradle's own build is green
too; but the run's [`taskPassed`](#what-a-run-says-of-itself) is false, `incomplete` has `source-not-compiled`. Once
the source is compiled, that answer is removed where the task does not run again, as after an edit in a comment. The same is said, rightly, where you left
the compilation out with `-x`, where the build switches it off, and for a file saved while the build ran, after it was
compiled.

yoriwake tells it from the text the classes were made from, which a selecting run notes for each
changed source it finds compiled (`compiled-sources.tsv`, beside the map and no part of it), and for the first
edit after a recording from the map. So it does not see:

- a resource or another file that is no Java, Kotlin, Groovy or Scala source, or a new source: a missed one
  leaves nothing to compare;
- a second edit, where no selecting run of this test task came after the first was compiled: only such a run notes it;
- of the first edits since the recording: a deletion; a file moved into place with a time older than its classes; and one whose
  old classes are not the map's any more, as after an update of a dependency, or never were, as with a map recorded on another JDK
  or a module whose jar a plugin rewrites in place;
- a first edit in a selecting run that runs everything without comparing the change, as with a full-run branch,
  `largeChangeThreshold` or a map of unknown age, and any edit in a recording run. A map recorded so holds the new text with the old
  classes, and later runs cannot tell either;
- classes newer than the edit they are without: a source saved while it was being compiled, or, after a missed edit, a `clean`
  that has Gradle take the old classes from its build cache;
- a module of an included build, an Android or a Kotlin Multiplatform module, one whose jar is written outside its build directory, and
  classes compiled without the name of their source file (`options.debug = false`);
- anything in a build that runs no selecting test task.

It can speak without cause in one case: the classes are made from the text as it is, no selecting run of this test
task has seen them yet, and the source was saved again since, or a switch of branches or a CI checkout over a restored
build directory wrote it again. That takes an edit that leaves the classes as the map has them: in comments, blank
lines, the layout, the imports or a local variable's name, or a file recorded before it was committed whose line ends were
of both kinds and are of one kind now. A build with `--rerun-tasks` ends it.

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
- The tests a filter took out of the class count too, though they do not run: a
  [retry](#retrying-failed-tests) runs a failed test again when its class was kept for another one.
  So a class with a test the build's filter or categories always exclude, which the map has never
  seen, runs whole, its tests recorded `CLASS_GRANULARITY` though no row names the one behind it.
- Runners on the list run exactly the class's own methods, one test each: JUnit 4's own
  (`BlockJUnit4ClassRunner`, `JUnit4`), Mockito's `MockitoJUnitRunner` and its `Silent`, `Strict`
  and `StrictStubs` variants, and JUnit 3's runner for a `TestCase`. Any other runner, a subclass
  of one of these, or a class whose tests name another class runs whole, recorded
  `CLASS_RUNS_WHOLE`, counted under `junit4-runner`, `junit4-shape` or `junit4-not-filterable`.
- An `@Ignore`d test is not judged, since it never runs and the map never records it. A JUnit 3
  `TestCase` runs its methods whatever `@Ignore` says, so there every method is judged.
- A class left out takes the same way out Gradle takes for a class its own filter empties: it
  leaves no entry in the test report.
- Mockito's default mock maker and member accessor attach an agent to the test JVM. Through Byte
  Buddy's [reviewed attacher](#reviewed-child-processes) that widens nothing; through any other child
  process, or by the JVM attaching to itself, every later test of that JVM runs.
- `--tests` declines selection as on the Platform. TestNG is not covered yet: with the flag a
  `useTestNG()` task runs every test and says so.
- `yoriwakeExplain<Task>` names the classes it expects left out; each runner is judged only when
  the tests run, so the run may keep more.
- On Maven (`<narrowPlainRunners>true</narrowPlainRunners>` or `-Dyoriwake.narrowPlainRunners`),
  Surefire's and Failsafe's `surefire-junit4` provider (3.0.0 to 3.5.x) is judged the same way: a
  class left out reports no test. A class Surefire reruns after a failure
  (`rerunFailingTestsCount`) always runs. The `surefire-junit47` provider filters descriptions, not
  runners, so there the flag runs every test and says so.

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
- It does not make a custom `Runner` that bypasses the Platform selectable. Where it does not apply,
  the run forces.
- A runner the map recorded reporting a test at run time, one its description never listed, runs
  whole on every selecting run, a suite with every member class, so each test it reports runs,
  even one the map has never seen.
  `decisions.tsv` records its listed tests as `CLASS_RUNS_WHOLE`. A runner whose first such test
  appears after the map was recorded is judged by its listed tests until the next capture.
- A class with a JUnit 3 `suite()` method (or `@RunWith` of `AllTests` or `SuiteMethod`), alone or
  as a member of a `Suite`, runs whole when one of its tests is to run, and otherwise not at all,
  but for the cases below: its runner cannot drop a test in a sub-suite, under a `TestSetup` or in
  an adapted JUnit 4 class. The tests kept with a reached one are recorded `CLASS_RUNS_WHOLE` and
  counted `class-runs-whole`, also when a JUnit Platform `@Suite` runs the vintage engine. A plain
  JUnit 3 `TestCase`, alone or in a `Suite`, is still narrowed.
  - One that adapts a JUnit 4 class (`JUnit4TestAdapter`), or holds a test that is no JUnit 3
    `TestCase`, always runs whole: JUnit reports a test an assumption aborted there as passed. So
    does a class whose runner is not `Filterable`, and, on JUnit 5.3, every such class.
  - A library's own JUnit filter is not asked about the tests of a suite left out. So where it would have
    left out every test the build's filter matches, a selecting run on Gradle passes, and a full run fails
    with `No tests found`. Asking it could lose a test: one that shares the tests out over shards by a
    count would lose its place. In 0.13.0 it was asked.
  - Left out, its `TestSetup` does not run either. A change to a class only that setup or
    `suite()` itself runs still runs it; its teardown has the limit of
    [any class's](#what-is-not-supported).
- An `alwaysRun` or scoped `dependsOn` entry naming a suite's class, JUnit 3 or JUnit 4, keeps
  every test it holds when the build runs that class itself. One naming a `suite()` class that such a
  JUnit 4 `Suite` lists in `@SuiteClasses`, itself or through another `Suite`, keeps every test of the
  class the build runs, the other members' included: JUnit does not say which tests came from that
  `suite()`. A query, which reads only the tests' ids, does not show them as kept. One naming a class
  whose `suite()` only another `suite()` runs, by a call or through a `Suite` it adapts, reaches
  nothing, unless the `TestSuite` it returns has that class's name, and is reported as matching
  nothing: name the class the build runs. One naming a JUnit Platform `@Suite` keeps every test under
  it, those of a suite inside it included ([Properties and tasks](commands.md#properties-and-tasks)).
- A class whose runner Yoriwake does not know runs whole when one of its tests is to run, and not at
  all when none is: such a runner may drop or rename more than the test it is asked to leave out. A
  `Suite` with such a class in it is judged as one. An `@Ignore`d test counts as one to run, so a
  class holding one always runs its others. A subclass of a known runner, a project's own included,
  is not known. Known, by exact class, are JUnit's own (`Parameterized` with its default factory),
  Mockito's, Spring's, Robolectric's, AndroidX's `AndroidJUnit4`, `io.cucumber.junit.Cucumber`,
  Spock 1's, ScalaTest's, specs2's, `RandomizedRunner`, `JUnitParamsRunner`, Zohhak's, Concordion's,
  Serenity's for JUnit, Arquillian, `JUnitQuickcheck`, Jukito, `TestParameterInjector`,
  `VertxUnitRunner`, EasyMock's, Unitils', GwtMockito's, JMockit's, `CdiRunner`, `CdiTestRunner` and
  junit-toolbox's `ParallelRunner`; and PowerMock's, unless a method carries one of its annotations
  or it delegates to a runner that is not known. `DataProviderRunner` and the older
  `cucumber.api.junit.Cucumber` are not on it: their 1.x versions lose a kept test. To run single
  tests of such a class, move it to a runner on the list or to JUnit Jupiter.
- A test listed twice below one runner, as when two suites of a `Suite` hold its class, runs in both
  places when it runs in one: vintage leaves out both or neither.
- A vintage test's id names no class, so its class's `@BeforeClass` and `@AfterClass` run in a
  window no test owns (as a Kotest spec's do), with the setup of the class that runs next: a
  change only they reach runs every test of their JVM, and every test (`startup-coverage`) when
  that is all of them.
- Robolectric suites narrow through it; a suite whose test sources name a type only Robolectric's
  sandbox has needs vintage 5.13.4 or newer ([Android and Robolectric](#android-and-robolectric)).

### JUnit Platform suites

- A test inside a JUnit Platform `@Suite` is judged on its own, like any other. A `@Suite` whose
  tests are all left out does not run, with its `@BeforeSuite` and `@AfterSuite`: run without a
  test, it would fail the build. A `@Suite` inside another is left out the same way.
- `decisions.tsv` records each of its tests. It names no suite, and neither does a test report.
- A change only `@BeforeSuite` or `@AfterSuite` code reaches runs the suite with at least the test
  class next to that code: the suite's first, or its last.
- A `@Suite` whose other tests the build's own filters, such as its tags, or a library's JUnit filter
  leave out does not run either, from JUnit Platform 1.8 on. One still fails for finding no test when
  all it has left never gives any: an inner `@Suite` without one, a `@Disabled` parameterized or
  repeated test, a `@TestFactory` that returns nothing. A map holds no row for those, so they are kept.
  `@Suite(failIfNoTests = false)` avoids that.

### Class templates inside a `@Suite`

A `@ParameterizedClass` or other class template that a JUnit Platform `@Suite` runs is never left
out: the suite hides its tests from selection, so a pin or a tag on one of them cannot be seen. One
that no other rule selects is recorded `CLASS_RUNS_WHOLE`. Outside a suite each of its tests runs as
well, recorded `NOT_IN_MAP` unless it is pinned or declares a changed path.

## TestNG on the JUnit Platform

The JUnit Platform's TestNG engine (`org.junit.support:testng-engine`, which Surefire 3.6.1 adds by
itself) narrows test by test. TestNG stops the run when a test depends on one it was not given, so a
test that runs brings those it depends on:

- `dependsOnMethods` and `dependsOnGroups`, on the test or on its class, in any class, by pattern too,
  and what those tests depend on in turn. `ignoreMissingDependencies` and `alwaysRun = true` change
  nothing: the test may still rely on what ran before it.
- Such a test reads `DEPENDED_ON` in `decisions.tsv`, and the console counts it as `depended-on`.
- A test the build's own filters leave out stays out, with or without selection.
- The dependencies are those TestNG reports to yoriwake's listener while the engine discovers the
  tests. Where the listener did not hear of a test and some test declares a dependency, or a listener
  in `testng.listeners` (Surefire's `listener` property) sets dependencies, or the groups they name,
  itself, one selected test runs all of the engine's, and the console says so. Such a listener that a
  `@Suite` names in a `@ConfigurationParameter` is not seen.
- A [query](../llms.txt) does not list these tests; its
  `incompleteReasons` say that they run too.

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
  (any annotation naming a class): a closure added there runs everything, as one outside the features does.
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

## Scala

- A changed `.scala` file under `src/<set>/scala/` stands for the classes scalac compiled from it, in
  every package it declares something in: an `object` and its companion class, a class not named
  after the file, a package object, a top-level definition. The file's directories need not match
  its package. A `.java` file compiled with it is judged as any Java source.
- A constant (`final val`) or a method the optimizer copied into another class moves that class's
  bytes, and runs the tests that executed it (`changed-bytes`).
- Scala shapes that run everything:
  - a deleted file, one not compiled as it now reads, and one whose classes name no source file
    (`-g:none`): their classes cannot be listed (`unmappable-paths`);
  - a package the plugin cannot read for certain: a name in backticks, or a package body by
    indentation (`package a:`) (`unmappable-paths`);
  - a top-level type named with an operator (`class ::`): its class reads as another's outer class
    (`unmappable-paths`);
  - a file whose directories leave out part of its package, when a test opened it, or the map does not
    say which source files its JVMs opened (`unmappable-paths`);
  - a file outside `src/<set>/scala/`, such as `src/main/scala-2.13/` (`unmappable-paths`);
  - a class of Scala 2 that no test executed or loaded (`no-coverage-for-changed`), and a new one that
    declares no test (`annotations-unrecorded`): scalac writes its signature as an annotation, which
    may hold one of yours;
  - in a module that also has Kotlin classes, none carrying a `SourceDebugExtension`: any changed
    Scala source (`smap-absent`).
- Scala 3 writes a `.tasty` file beside each class. It counts by content, as any [generated file on
  the test classpath](#generated-files-on-the-test-classpath) does: one that appears or is gone runs
  everything.

## CI

A CI job starts with no map, so every run captures and none selects unless one is restored.

On GitHub Actions, use [yoriwake-action](https://github.com/zeuspizza/yoriwake-action), at the
release named after the plugin's (`v0.3.0` for `0.3.0`), in place of the step that runs Gradle or Maven:

```yaml
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v5
        with: { distribution: temurin, java-version: '21' }
      - uses: zeuspizza/yoriwake-action@v0.14.0
```

In one step it caches the map, fetches the history selection needs, records on the default branch,
and on pull requests and in [merge queues](#merge-queues) selects only from a map a run of the
default branch vouched for (see [Who can write the map you
restore](#who-can-write-the-map-you-restore)). Its README has [the whole
workflow](https://github.com/zeuspizza/yoriwake-action#usage), with the permissions and events it
needs, and lists [when it runs
everything](https://github.com/zeuspizza/yoriwake-action#when-it-runs-everything) and the warning
each case prints.

### Without the action

On GitLab CI, Jenkins, Azure Pipelines and CircleCI, use [their recipes](ci.md).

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
  YORIWAKE_VERSION: 0.14.0      # the version your build applies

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
  before it writes anything, and `last-run.json` tells another run nothing.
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

Entries measured at 0.3.0 for one test task were 0.07 to 2.76 MB
([each of them](benchmarks.md#cache-entry-size)); the budget arithmetic from them is in
[the history](history.md#cache-entry-sizes-at-030).

Each recording run prints its task's map size on its `map updated` line (`S on disk`): what the
cache keeps of that task, before compression. The cache stores it compressed, so the entry is
smaller, as [the sizes measured at 0.3.0](history.md#cache-entry-sizes-at-030) show.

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

A native library that keeps at least 10% of the recorded tests running on any change is also named in
the audit's headline:

```text
libcodec.so, loaded by com.acme.Codec, makes 300 of 900 tests (33.3%) run on any change.
```

This covers a library that is not [reviewed](#native-libraries), a reviewed one loaded without
its condition, and any library under `nativeReviewedStrict`. A library its loader extracts under a
random name is counted once over all its JVMs, the random part shown as `*`. When several reach 10%,
the widest is named and the others are counted.

`audit.json` carries the same list as `widening`: `classes` (`class`, `tests`, `jvms`,
`discoveryJvms`), `tiedBeyond`, `unobserved` (`cause`, `tests`, `jvms`, `testClassesOnly`), `tests`, and
`unavailable`, which is `no-positions` for a map that does not record where its tests ran,
`all-isolated` for one recorded in isolation, and null otherwise.

### Recording each test class in its own JVM

Gradle and Maven usually run many test classes one after another in the same Java process, a shared
test JVM. What one class loads or sets up stays there for the classes that run after it: a static
field, a cache, a Spring application context. The coverage record shows that work only for the test
that caused it. So when a class changes, yoriwake also runs every test that ran after the class
arrived in the same process, because it may still affect them. The summary counts them as
`shares-jvm-with-change`; on a suite whose classes share setup, that can be most of the suite.

**What to do:** add a setting to the test run that records the map, the one without `select`. On
Gradle, `-Pyoriwake.isolatedCaptureBudget=2x`
([within a budget](#isolating-only-the-widest-classes-within-a-budget)); on Maven, where the budget
has no effect, `-Dyoriwake.isolatedCapture`. On a run that skips tests both do nothing. Where
[`fullRunBranches`](#forcing-a-full-run) lets one command do both, add the setting to that command.
What each costs, and when not to use it: [which setting to choose](#which-setting-to-choose).

- **A GraalVM native image made from the tests** in the same Gradle build switches the budget off,
  and the run says so: use `-Pyoriwake.isolatedCapture`, or make the image in another build.
- **Classes run through one JUnit `@Suite`** share its JVM under both settings: have the build run
  the classes themselves.

`-Pyoriwake.isolatedCapture` records the map with a fresh test JVM for each test class
(`forkEvery = 1`). Each class then triggers everything it depends on itself, so that rule stays
inside the class and selection narrows further, a change to code that ran before a JVM's first test
included. It applies only to a run that records the map. A
run with `-Pyoriwake.select`, or one that captures nothing, keeps your own fork settings, so
selecting builds run your tests exactly as they did.

- **Classes without a test share a JVM** on Gradle: a helper, a configuration, an interface, an
  abstract class, a JUnit `@Nested` class (it runs with its outer one). They run first, with your
  build's own fork settings, then each other class in a JVM of its own. Every class is still handed
  to the test task, so a test yoriwake did not see in one of them runs too, in the shared JVM, and
  its class gets its own in the next recording that finds this map. When in doubt a class gets its
  own JVM, and so does each directory of test definitions (`testDefinitionDirs`).
  - It works on the JUnit Platform with the Jupiter, Vintage and suite engines, on Gradle 8.14 and 9.0
    to 9.9. With another engine only inner classes (`@Nested`, local) share
    a JVM, which Gradle never runs by themselves. On another Gradle version, where another plugin
    (Develocity's test distribution, for one) runs the tests, or where your build sets `forkEvery`
    to 1 itself, each class file gets a JVM of its own, as before: the same map, more slowly. `--info`
    says why. Under `--debug-jvm` Gradle itself runs every class in one JVM.
  - A task on JUnit 4 or TestNG without the JUnit Platform is unchanged: Gradle hands it only the
    classes it takes for tests.
  - It uses a part of Gradle that is not public API, which is why it is limited to versions it was
    tested on.
  - Maven needs none of this: Surefire starts a JVM only for a class with a test.
- **A test retry runs in JVMs as your build sets them** (new in 0.14.0; before, it started one for every test
  class again). With one fork, that is one JVM more for each round, whatever failed. Several failed classes can share it,
  and the map is then `mixed`; one that passes only beside another is recorded `FLAKY` and runs on every change. The
  retry still starts a JVM for every class file where the classes without a test do not share one: on a Gradle version not
  listed above, on a task without the JUnit Platform, and where another plugin runs the tests.
- **It is meant for one job, not for every build:** [when to record in isolation](#when-to-record-in-isolation).
  Recording takes several times longer: every test class pays for a JVM start, instrumentation against a
  cold JIT, and any setup a shared JVM would have reused.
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
  at the same time starts its own.
- **Earlier measurements:** what isolated recording bought at 0.6.0, and where it paid back, are in
  [the history](history.md#isolated-recording-measured-at-060).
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

#### When to record in isolation

Not in every build, and not on pull requests: one job records with `isolatedCapture`, and the other
builds use its map.

- **On each push to the default branch** (`isolated-capture: true` with yoriwake-action), when the extra
  recording time is acceptable. Recording took
  3.48 times as long (median of 36 Gradle projects, 2 or 4 test JVMs at a time; one at a time takes longer).
- **Nightly**, when recording is slow or merges are frequent. The map is then up to a day old, so a pull
  request may run more tests.
  - No other job may save a map over the nightly one: a full run without the setting records again as
    usual and replaces it.
  - With [yoriwake-action](https://github.com/zeuspizza/yoriwake-action#when-to-record-in-isolation), from
    `v0.15.0` on, set `isolated-capture: nightly` and add an `on: schedule` trigger to the workflow. Scheduled runs then
    record in isolation and save the map, and pushes to the default branch run every test and save none. Set it in the job that
    also runs on pull requests: a map is restored only by the workflow and job that saved it.

#### Which setting to choose

Spring applications are a typical case for these settings: the first test that starts the application
loads many of its classes, and every later test in that process shares them. A run says so when 50
tests or more ran only for that reason, and they are most of what ran and a quarter of the suite or more.

```bash
./gradlew test --rerun -Pyoriwake.isolatedCaptureBudget=2x    # Gradle, the cheaper one
./gradlew test --rerun -Pyoriwake.isolatedCapture             # Gradle, the one that skips most
mvn verify -Dyoriwake.isolatedCapture                         # Maven
```

`--rerun` makes Gradle run the tests even if nothing changed, so that they are recorded.

| Setting | What it does | What it costs | Works on | Use it when | Do not use it when |
|---|---|---|---|---|---|
| `isolatedCaptureBudget=2x` | Gives the test classes that gain most their own process, aiming at no more than twice the usual recording time | Recording took 1.17 times as long as a normal one with the build's own number of JVMs, 1.65 times with 4 at once (0.13.0) | Gradle. On Maven it changes nothing: use the next row | You use Gradle and want to try this | Your recording job is already close to its time limit. A test that passes only after other tests have run can fail in a process of its own: [what to do](#when-a-test-fails-only-in-its-own-jvm) |
| `isolatedCapture` | Gives every test class its own process | Recording took 3.48 times as long, with 2 or 4 processes at a time; one at a time takes longer | Gradle and Maven | You want to skip the most tests, or you use Maven, and one job has the time to record | The run that records has to be quick. A test that passes only after other tests have run can fail in a process of its own: [what to do](#when-a-test-fails-only-in-its-own-jvm) |
| `mode=optimistic` | Records nothing new. The run that selects usually skips most of these tests | No extra time, but **it can miss a failing test**: it missed 40 of 4,054 failures, the default none | Gradle and Maven | You want a quick answer while you work, and a full run still follows | It is the last check before a merge or a release |

- **How many tests still ran** after a typical edit: 86.2% of the suite with the budget (76.9% with
  4 JVMs at once, at 0.13.0), 51.7% with every class in its own process, 39.6% in optimistic mode.
  By default it was the whole suite.
- **Where the figures come from:** edits we generated in open-source projects, at 0.14.0 where
  nothing else is said ([what each setting buys](#what-each-setting-buys-measured)). Shares are the
  median edit, recording times the median project, and each setting has its own set of edits. The first
  two settings were measured on Gradle projects only. Your project can gain more, or nothing.
- **Another test task?** Use its name in place of `test`: `testDebugUnitTest` on Android, `jvmTest` in
  Kotlin Multiplatform.
- **The budget needs an earlier recording** to choose the classes from, so a CI job has to restore
  the last one (`.gradle/yoriwake`) before it runs. Without one, it records as usual.
- **The budget does nothing** in a build that also makes a GraalVM native image of its tests: use
  `isolatedCapture` there, or make the image in another build.
- **More processes at a time** make `isolatedCapture` faster, if your tests can run side by side:
  add `yoriwake.isolatedCaptureForks=cores`.
- **Optimistic mode** goes on the run that selects:
  `./gradlew test -Pyoriwake.select -Pyoriwake.mode=optimistic` (Maven: the same names with `-D`).
- **Try it on your own commits first:** `./gradlew yoriwakeDoctor --replay`, or
  `mvn package -DskipTests yoriwake:doctor -Dyoriwake.replay`, runs your last 10 commits with each
  setting it can compare. That is [more than ten full test runs](#settings-measured-on-your-history).
- **Or change the code:** [the audit](#what-widens-selection) names the classes that
  keep most tests running.
- If a test passes or fails depending on which tests ran before it, none of these settings protects it,
  and the first two can make it fail in the run that records.
- **Every run that records needs the setting.** A later full run without it, an
  [observing](#observing-before-you-select) one included, records again as usual and replaces the map: most
  edits then run every test again. A selecting run leaves the map alone.
- **A very large suite takes memory to record this way**, in the build tool's own process, as it writes the
  map. Recording rxjava's 1,354 test classes, each in a JVM of its own, writing it takes about 200 MB of
  heap, and fits in the 512 MB Gradle has by default. Up to 0.14.0 it took about 1 GB and ran out there. If a
  larger suite still runs out, the line says which setting to raise: `org.gradle.jvmargs` on Gradle,
  `MAVEN_OPTS` or `.mvn/jvm.config` on Maven.
- **Every project measured, one by one:** [results](results.md).

#### When a test fails only in its own JVM

A test can pass every day only because other tests run before it in the same process: one of them
creates a table, or sets a system property, that it needs. With `isolatedCapture`, or when
`isolatedCaptureBudget` picks its class, the class runs in a process of its own. Those other tests do
not run there, and it fails.

After such a run yoriwake prints a hint that names the classes that failed in a JVM of their own. It is
only a hint: the build fails, or not, as it would without it, and yoriwake does not know the reason. A
test that is simply broken fails there too.

1. **Run the whole test task once with the setting off.** The hint prints the command, such as
   `./gradlew :test --rerun -Pyoriwake.isolatedCapture=false -Pyoriwake.select=false` or
   `mvn verify -Dyoriwake.isolatedCapture=false -Dyoriwake.select=false` (`select=false` makes sure that no
   test is skipped). Running only the failing class proves nothing: it is alone again. This run records
   too, and replaces the map on this machine.
2. **It fails there too?** Then the setting is not the reason. Fix the test as usual.
3. **It passes there?** Then it very likely depends on a test that runs before it. Leave the setting out
   of the run that records until the test sets up what it needs by itself. A single class cannot be
   exempted from `isolatedCapture`, nor from the budget's pick.

A failure in a small selected run is a different case: [see below](#when-a-small-selected-run-fails-and-the-full-suite-passes).

The hint knows only the failures that [`last-run.json`](#after-a-run-with-failing-tests) lists, and only
tests whose id names their class, so not those of Kotest or Cucumber. When only one test class ran there
is no hint, since no other could have run before it, unless the run stopped at a failure before it
reached the rest.

#### When a small selected run fails and the full suite passes

A test can fail in a small selected run and pass in the full suite, when it depends on time, on a warm
JVM, or on a test that usually runs before it. Selection leaves out no test the change needs here; a
small run is a different setting for the tests in it. Seen on mockito: a selecting run of 49 tests was
red in 4 of 4 runs, the full suite of 2,326 is green, and a test that checks a 500 ms wait to within
15 ms also failed alone without yoriwake. A test JVM that has not warmed up is the likely cause, not a
proven one.

1. **Run that test alone, selection off.** On Gradle,
   `./gradlew :test --tests com.acme.FooTest --rerun -Pyoriwake.select=false`; on Maven,
   `mvn test -Dtest=FooTest -Dyoriwake.select=false` (add `-pl <module>` in a multi-module build). It fails there too? Then selection is
   not the reason.
2. **Run the full suite, selection off:** `./gradlew :test --rerun -Pyoriwake.select=false`, on Maven
   `mvn verify -Dyoriwake.select=false`. It passes there? Then the test likely depends on its setting.
   That does not clear your change: a change can make a test sensitive to time or order.
3. **Tell the two apart:** run the same small selection of tests without your change (stash it, or
   check out the base). Still red? The setting is likely the reason. Green? Look at your change.
4. **Fix the test when the setting is the reason.** Give it more room (a wider tolerance, a warm-up), or
   pin it with what usually runs before it, with `alwaysRun`, as for
   [order-dependent tests](#what-is-not-supported).

#### Spring applications

A Spring test context's component scan reads the class file of every class in its packages, the
beans its slice leaves out included, and loads only the ones it keeps. The agent records such a read
apart from a load. It dates the class for a test only when what the scan could see of it changed:
its header, annotations, or method signatures and their order. A change to a method's body runs the
tests whose context loads the class, and not every test whose context only scanned it. A class that
nothing but a scan read and no test loaded, such as a `__TestContext` class Spring's AOT processing
writes anew on each build, forces no full run while the scan's view of it is unchanged.

In a shared JVM ([what that is](#recording-each-test-class-in-its-own-jvm)) the first context's scan
still reads every class before the first test, so a Spring application narrows with isolated capture:
each test class then builds and scans its own context. Recorded this way, slice tests
(`@WebMvcTest`, `@DataJpaTest`) select by the beans they use.

- **The reviewed readers** are spring-core's `SimpleMetadataReader`, releases 6.0.0 to 7.0.11 and
  7.1.0, and, on Java 24 and later, its `ClassFileMetadataReader`, releases 7.0.0 to 7.1.1, each
  reading through spring-core's own file, URL and class path resources from the same jar: the
  component scan, Spring Data's repository scan and Boot's entity scan use them.
  `SimpleMetadataReader` was checked to parse with code, debug information and frames skipped and
  to keep only runtime-visible annotations and member signatures. `ClassFileMetadataReader` parses
  with the JDK's ClassFile API and was checked to read only the class header, its nest host and
  inner-class entries, and each method's flags, name, type and annotations, never a method's code.
  Any other reader, or code of the project's between the reader and the file (a resource, a
  `TypeFilter`, a URL handler), or a reader that opens the file without one of those resources, is
  a read like any other.
- **Beans in another module of the build** narrow the same way: on Gradle the scan reads them as
  entries of that module's jar, each a read of the one class it holds, not of the whole jar.
- **AOT mode** (`spring.aot.enabled`, as a system property of the test JVM or in a
  `spring.properties` on its class path) loads the generated classes, so in a test JVM that sets it
  their changed bytes force as before.
- **A map recorded before this** dates a class by its scan read until it is recorded again; so does
  one recorded on Java 24 or later with spring-core 7 before 0.11.

#### Isolating only the widest classes, within a budget

`-Pyoriwake.isolatedCaptureBudget=<n>x` (such as `2x` or `1.5x`) on the job that records the map
lets that recording take up to n times a shared recording, wall clock, and spends the extra on the
test classes whose tests the shared JVMs hold most. `1x`, the default, records as before.
`-Pyoriwake.isolatedCapture` still isolates every class and wins when both are set, with one line
saying the budget was ignored. On Maven, `-Dyoriwake.isolatedCaptureBudget` is accepted and the run
records shared, with one line saying the budget is Gradle-only for now. With the budget set, a
recording's test task is never from the build cache; a selecting run's still can be.

- **The pick comes from the previous map.** Each test class is scored by its tests in shared
  JVMs: the classes of your project that JVM had first loaded at or before a test, less those the
  test covers itself. That counts the changes that would select the test only because of its JVM.
  The first recording of a task has no map, records shared and says so; the next one picks.
- **Your task runs again under another budget:** which classes get a JVM of their own is decided as it runs.
- **The budget is wall clock.** The first budgeted recording, and one whose task's test classes
  changed by more than a quarter, picks from scratch: a class costs what its own JVM took when
  recorded alone, else a shared JVM's start overhead (its time less its tests') plus its tests'
  recorded time times how much slower tests ran alone than shared, measured over every class
  recorded alone under the budget (twice until a recording has measured it, so the first budgeted
  recording may run over), plus what an isolated JVM took beyond its own clock, as last measured.
  The picked classes are shared out over the JVMs that run them at once (4, or
  `-Pyoriwake.isolatedCaptureForks`, and never more than the machine's processors), each to the
  least busy, and take as long as the busiest. Classes are taken by score, each that fits within
  (n - 1) times the shared recording: its test task's wall time, recorded by every recording (its
  JVMs' time over the task's `maxParallelForks` until one is). The test task's time outside its
  JVMs is charged once. Your task always keeps at least one class.
- **The pick is sticky.** Every later recording keeps the classes the last one picked, a pick of
  none included (a pick whose isolated part never finished starts over). When the last recording
  took more than n times the shared recording, it drops the classes that free the fewest changes
  per second of their own JVM's time first, skipping one whose drop would not shorten the
  recording while another's would, until what it keeps is predicted 10% under: your task as it
  took, with the dropped classes' tests back in it, and the kept classes on the isolated JVMs. Two
  recordings of one pick differ by up to about 5%, so a pick settled there stays within the budget.
  The recording after a pick from scratch settles it there even when it was within the budget.
  When it took 15% or more under, it adds a few classes, by score: a tenth of those picked, at
  least one, each costing what it adds to the busiest isolated JVM less its tests' time in your
  task, while it stays 10% under. In between, nothing moves. A class recorded alone has no shared JVM left to score it, so it keeps the
  score it was picked with, stamped beside the map in `isolated-pick` with the budget, its cost and
  the shared recording it was picked against.
- **The picked classes run in your own test task** (since 0.14.0; before, always in a second one), after its
  other classes, one JVM each. Their results, reports and JaCoCo coverage are your task's, and a failure
  there is your task's failure. Of a picked class's nested classes, those the map recorded tests for get a
  JVM too. One map holds both kinds of JVM: `mixed`.
  - **A test retry** repeats a picked class's failed test as the build set it, in a shared JVM.
- **They share JVMs after all**, and the run says so, where TestNG runs suite files, which name the tests
  themselves, or where the build attaches a debugger only as the task starts.
- **In some builds they run in a second task**, `<task>YoriwakeIsolated`, which the plugin registers beside
  yours and which runs after it, with your task's classpath, framework, JVM arguments, system properties
  and environment. The recording's line says why. This is so:
  - on a Gradle version other than 8.14 and 9.0 to 9.9, as running them in your task uses a
    part of Gradle that is not public API;
  - where another plugin runs the task's tests in a way of its own;
  - with a debugger (`--debug-jvm`, or one among the task's JVM arguments);
  - with `failFast`, whose stop would always leave out the classes that come last;
  - where the task has a `timeout`: each of the two tasks then has the whole of it.

  What differs there:
  - The picked classes have their own results and reports, and your task's extensions (test retry, a JaCoCo
    report reading your task's data) do not see them. A retry of test-retry or Develocity set on that task
    too starts a JVM for every picked class even when nothing failed; yoriwake expects fewer of these when
    it picks fewer classes.
  - Your task is `UP-TO-DATE` only once both parts have run. Until the second task has run the classes
    yours left to it, yours runs again.
  - A build in which the second task never started, as when the build script switches it off, fails; one
    that excludes it with `-x` passes. The excluded tests are then missing from the map and run on every
    selecting build until the next recording.
- **Earlier measurements** on one machine, before 0.7.0, are in [the history](history.md#isolated-recording-measured-before-070).
- **Not used:** a class-data-sharing archive to start the isolated JVMs faster. Gradle puts class
  directories first on the test classpath, and a dynamic archive refuses them.
- It does not catch order dependence, as above.

`yoriwakeExplain<Task>` says how the map was recorded: `isolated`, `shared`, or `mixed` for a map
that holds both, as a budgeted recording's does, an isolated one whose test retry repeated several classes in
one JVM, or a map from an earlier release can. For a map
recorded within a budget it adds how many classes were recorded alone, and under which budget, and
how many isolated JVMs of the recording before ran no test, if any did.

### An old map costs speed, not safety

Selection reads the commit the map was captured at and widens the diff base back to it, so every
change since the capture is in the change set. The older the map, the more tests run, until a run
goes full, captures, and resets the map's age.

### Retrying failed tests

`org.gradle.test-retry` (checked with 1.6.6) and Develocity's own test retry (checked with the
Develocity plugin 4.6.0), like the one [Gradle 9.10 has of its own](#gradle-910s-own-retry), run a
failed test again inside the same test task, in a new test JVM.
Every round is recorded:

- A capture in which a test both passed and failed, in either order, records it `FLAKY`. Each of
  its lines keeps the classes its round executed. `FLAKY` is not a pass, so the test runs on every
  selecting run whatever changed, until a capture sees it pass every time. A test that failed every
  round stays `FAILED`.
- A retry round does not stop a capture of the whole suite dating the map.
- A build edit leaves the test task actions of test-retry and Develocity trusted. Develocity's retry settings are
  not task inputs, so a build edit changing only them can narrow; they change only the outcome of a
  test that passed or was skipped after a retry, and such a test is `FLAKY`.
- On a selecting run, a retry round decides as the first round did, so every test that round ran
  and saw fail runs again, one its class alone selected included. `decisions.tsv` lists each test
  once. A selecting run that leaves tests out records nothing, so the map does not learn that a test flipped there:
  it runs again while the change stands, and not once you undo it.
- What failed in a test JVM is never left out in a later one of the same run, so a retry repeats every failed
  test, also one that ran only for another test's sake: a [TestNG test](#testng-on-the-junit-platform) that a test
  of another class depends on (`depended-on`), or a test under a JUnit 4 runner that runs its class whole. New in 0.14.0:
  before, the TestNG test was not repeated, and on the previews of Gradle 9.10 the build then ended green over a
  broken one. An `alwaysRun` entry added for that can go. Where a test JVM could not write down its failures, the
  later ones of that run leave nothing out, and say so.

#### Gradle 9.10's own retry

Gradle 9.10 has a retry of its own, the `retry { }` block of every test task (tried on 9.10.0-milestone-3;
9.10 is not released and not a [tested version](#supported-matrix)). All of the above holds for it. With the
`org.gradle.test-retry` plugin beside it nothing is repeated twice, as the plugin's block is then Gradle's own. Its
settings are no task inputs, so a build edit changing only them can narrow, as with Develocity's.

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

- `actions/checkout` leaves a detached HEAD with no upstream on a pull request.
- The name fallback covers `main` and `master` only.

Pass `-Pyoriwake.base=<ref>` explicitly: the pull request base, or `github.event.before` on a push
(all zeroes on a branch's first push, so gate it). `./gradlew yoriwakeExplain<Task>` prints the base
it resolved as its first line.

### Merge queues

A GitHub merge queue tests each entry on a temporary branch, `gh-readonly-queue/<target>/pr-<n>-<sha>`,
that stacks the queued pull requests on the target branch.

- **Base.** Pass `-Pyoriwake.base=origin/<target>` (Maven: `-Dyoriwake.base`) with that branch
  fetched. Without one, the base resolves to HEAD, since the checked-out branch tracks itself. With
  either, the base is widened to the commit the map was recorded at. For a map recorded on the target
  branch, the change set then holds every entry's change up to this one.
- **Map.** Restore the target branch's map, and never save one from a queue run: a map recorded on
  an entry says nothing of what the entries ahead of it changed.
- **Selecting there or running everything.** Selecting saves the queue's CI time. A test selection
  wrongly leaves out then fails on the target branch, after the merge, instead of stopping it. To
  keep the queue as a gate that runs every test, list its branches:

  ```kotlin
  yoriwake { fullRunBranches.add("gh-readonly-queue/*") }
  ```

  On Maven, `<fullRunBranches><branch>gh-readonly-queue/*</branch></fullRunBranches>`. The queue's
  branch must be checked out, or fetched when HEAD is detached; the run then says `full-run-branch`.
- **One change that asks for a full run.** A `yoriwake: full` line in a commit message reaches the
  queue only when its merge method keeps the message.

[yoriwake-action](https://github.com/zeuspizza/yoriwake-action) does this from `v0.14.0` on: a
`merge_group` run selects against the queue's target from a map the default branch vouched for,
honours the queued pull request's `yoriwake:full-run` label, and saves nothing. Up to `v0.13.0` it
records every test there, so add the `fullRunBranches` entry before you upgrade to keep that.

On other merge queues, such as GitLab's merge trains, pass the target branch as the base the same way.

### Recognising a cache miss

- No `selecting against` line: no map was restored, the run captured instead.
- `ran but recorded no coverage`: setup is broken, no map was built.
- `map updated: N records captured`: capture worked.

Log lines say what the build believed. To prove what it did, assert over the run's own test
results: [`.github/assert_selection.py`](../.github/assert_selection.py) breaks one class, runs with
`-Pyoriwake.select`, and checks that the broken tests ran and failed, that unreachable tests did
not run, and that the result is not empty. Adapt its `RESULTS` path and its expected tests.

Other CI systems work the same way if they can hand over the default branch's map with proof of where
it comes from, fetch enough history to resolve the base, and continue when there is none. For GitLab CI,
Jenkins, Azure Pipelines and CircleCI, see [their recipes](ci.md).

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

[`yoriwakeChangedCoverage`](#changed-code-no-recorded-test-executes) takes the same list, and its gate
with it: it judges by a map the list names, or by one this checkout recorded itself, and by no other. A
recording notes the second in `map-recorded-here`, under a secret kept in the clone's git directory,
which a cache of maps does not hold. Delete that note from a restored map all the same, as yoriwake-action
does: an entry a pull request wrote may bring files outside its paths.

The list is only as good as where it comes from: write it from the digests a run on the default
branch recorded, never from the restored directory. After an upgrade, the first default-branch run
renews it ([Upgrading and your map](#upgrading-and-your-map)). Where no list is passed, nothing is checked and
selection trusts any restored map, as in 0.1.0.

On GitHub, [yoriwake-action](https://github.com/zeuspizza/yoriwake-action#which-maps-a-pull-request-trusts)
writes the list: a push to the default branch or a schedule that saves the map uploads its digests
as an artifact, and a pull request or merge queue run lists the digests of the artifact whose run GitHub records as
such a run of this repository, at a commit the default branch contains. When none qualifies, the
run passes no selection flag and records every test.
On GitLab CI, Jenkins, Azure Pipelines and CircleCI, [the recipes](ci.md) take the list and the map
from a run of the default branch. Nothing supplies a list in a hand-written GitHub workflow, or in a
configuration that restores the map from a cache: selection there runs without one. [`yoriwakeDoctor`](#checking-a-build-before-its-first-run)
names each CI file that restores the map on pull requests without one.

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

A restored map can also be read. Besides which tests reach which classes, it holds digests of what
the test task runs with, and whoever restores it, a pull request's build included, can check a
guessed value against those not named as secret. See [Secrets in a map](#secrets-in-a-map).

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

The trial fails when any task is `not-recorded`, or when none is `recorded`. It never says what
yoriwake would save. Above the verdict it prints
[what each setting would change](#what-each-setting-would-change), without a command to copy: its
recording is not kept for your build.

Your working tree stays as it was. Before anything is built the trial refuses, with the reason,
outside a git work tree, without `--project-cache-dir` outside the tree (Gradle would otherwise keep
its project cache, and the map, in `.gradle/`), or when a project's build directory is neither
ignored by git nor outside the tree. An included build or `buildSrc` keeps its own project cache in
its `.gradle/` whatever `--project-cache-dir` says, so the trial refuses when that directory or one of
its build directories is neither ignored nor outside the tree. The test tasks of an included build or
`buildSrc` are not run by `yoriwakeTrial` nor judged in its verdict, or in a replay's: only the root
build's are. At the end it fails when `git status` or the content of a path
that was already modified differs, naming the paths: a test that writes into the source tree shows up
here. An untracked file under `.kotlin/` is not compared: Kotlin's compiler daemon writes one there
while any build runs. `--continue` lets the verdict print after a module fails to compile; without it Gradle stops
first.

A second trial runs every test again and records again. A failing test does not stop it.

- **Dependency verification.** A build with strict `verification-metadata.xml` rejects the
  injected plugin before the script runs. The trial cannot add itself there without editing your
  build. `--dependency-verification=lenient` lets the run go on, and also accepts every other
  unverified artifact for that run; that is your choice to make, and the trial never passes it.
- **Isolated Projects.** `yoriwakeTrial` fails saying so: everything the plugin needs to see the
  whole build is a cross-project read Isolated Projects forbids.
- **Configure on demand.** `yoriwakeTrial` fails saying so: add `-Dorg.gradle.configureondemand=false`, and
  leave out `--configure-on-demand`.
- **A build that applies yoriwake itself.** The script leaves each project that applies the plugin
  to the build's own copy, whatever its release, and applies its own only to the others.

### The Maven trial

From the reactor root of a git checkout, one command with nothing to download by hand:

```sh
mvn io.github.zeuspizza:yoriwake-maven-plugin:<version>:trial
```

It builds `HEAD` once, in a git worktree under `target/yoriwake-trial/worktree`, never in your
checkout: the plugin at that version and JaCoCo's agent are added to that build as the
[replay](#replay-your-own-history) adds them, every Surefire and Failsafe execution runs in full
with test failures ignored and `--fail-at-end`, and `yoriwake:doctor` runs after it. The goal then
judges each execution by the evidence that build left, with the states and reasons of the table
above (`not-wired`: the build never listed the execution), writes
`target/yoriwake-trial/trial.json` and `trial.md`, prints one line per execution, a build line and
the `TRIAL:` line, removes the worktree, and fails only on `TRIAL: FAIL`. A failing test is counted
and does not fail it; a module that does not compile is reported with Maven's first `[ERROR]` line
and fails the trial through the executions it leaves `not-run`.

- **What is tried.** `HEAD`, not your working tree: uncommitted changes and git-ignored files are
  not in the worktree, and the trial says how many paths it leaves out. A build that reads a file
  git ignores (a local properties file, a secret) fails there.
- **A licence check** that lists untracked files refuses the two the trial adds,
  `.mvn/extensions.xml` and `.yoriwake/`: skip it for the trial, with `-Drat.skip=true` for Apache
  RAT up to 0.16 or `-Dlicense.skip=true` for `com.mycila:license-maven-plugin`.
- **Refusals**, before any build: outside a git work tree; when the output directory,
  `-Dyoriwake.trial.output` (default `target/yoriwake-trial`), is inside the work tree and not
  ignored by git, holds the repository, or already holds files no trial wrote; on a Maven below
  3.9.0 or a pre-release, in the `maven-version` words a build would print; and with a property
  that runs fewer tests (`-Dtest`, `-Dit.test`, `-Dgroups`, `-DskipTests`, `-DskipITs`, ...). Other
  `-D` properties and `-P` profiles given to the goal apply to the trial's build.
- **Your checkout afterwards.** The trial fails, naming the paths, when `git status` or the content
  of an already modified path differs from before, or when `git worktree list` does. A test that
  writes into your checkout by absolute path shows up here.
- **A POM that declares yoriwake.** The trial's version runs in its place, under the POM's
  `<configuration>`, and the output says so.
- **Options.** `-Dyoriwake.trial.keep` keeps the worktree and prints its path.
- **The plugin's integrity.** Maven resolves the plugin from your plugin repositories, so a mirror
  must carry it; `--strict-checksums` (`-C`) makes Maven fail rather than warn on a checksum
  mismatch.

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
  `narrowPlainRunners`, `testWrittenPathsUnread`, `looseSourcesUnread`) are decided from each commit's map, a decision only:
  they cost no test run.
- **Settings that change what is recorded** (`isolatedCapture`, `isolatedCaptureBudget`, at 2x
  unless `--settings isolatedCaptureBudget=<n>x` names values) record once, at the first commit,
  each a full run of its own; `-Pyoriwake.isolatedCaptureForks` is passed on to them. Each later
  commit is decided from that one map over every change since, so the row runs more than real use
  would and its misses are a lower bound; the default rules decided from the default's map of the
  first commit stand beside it for comparison.
- **Settings that close a known gap** (`pathIgnoreNodeStrict`, `pathIgnoreDefaults = false`) are
  decided from each commit's map at their closing value, each a row of its own: the tests they run
  beyond the default are their cost. They are never in a combined row nor recommended; [`yoriwakeDoctor
  --gap-history`](#how-often-a-gap-came-up-in-your-history) reads their cost.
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
  has none, one that declares the plugin for other goals
  included; it writes no `jacoco.exec`. A commit from before the POM declared yoriwake or JaCoCo is therefore recorded and judged
  too; a copy of the plugin a commit's POM declares is switched off for the replay.
- A licence check that refuses `.mvn/extensions.xml` or `.yoriwake/` fails every commit's build:
  skip it with `-Drat.skip=true` or `-Dlicense.skip=true`, as for [the trial](#the-maven-trial).
- The query of each commit runs after `package`, without Surefire's and Failsafe's tests, so a module
  sees its siblings' jars as in `verify`. What else is bound up to `package` runs, another plugin's
  tests included; a gate there that needs this commit's test results, such as `jacoco:check` moved
  from `verify`, can fail the query, and the commit is then not judged.
- The extensions file the replay writes is no change of the commit; one the commit tracks and edits is.
- Every commit is judged under HEAD's yoriwake `<configuration>`, not the one it declared; the
  report's conditions say so, and a resume with another configuration is refused.
- A reactor where any module fails to build is listed as not built, with Maven's first `[ERROR]`
  line, and the maps are put back as they were before it.
- Per setting: optimistic mode, `narrowLineOnlyChanges`, `testWrittenPathsUnread`, `looseSourcesUnread`,
  `pathIgnoreNodeStrict` and `pathIgnoreDefaults = false` are decided; `narrowPlainRunners` is
  listed "not judged on Maven", `isolatedCaptureBudget` "records shared on Maven", and
  `narrowDependencies` as not judged on Maven (the replay's query judges no dependency bump).
  `isolatedCapture` records once at the first commit, as on Gradle.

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
`mvn package -DskipTests yoriwake:doctor`, and the map directory to cache is `.yoriwake`, without `yoriwake-runs/`.

It also names what the map holds a guessable digest of although its name is a secret's
(`secret-digested`), up to five, with the line that keeps it out: see
[Secrets in a map](#secrets-in-a-map).

Each finding is one line: its severity (`BLOCKS`, `widens`, `narrows`, `ok`), what was found, and on
the next line what to do about it. The tokens are in the [contract](contract.md#published-tokens).
In a build of several test tasks, what reads the same for more than one is printed once and counted or
named for the others; each task's `doctor.json` holds all of it. A task with no tests gets one line.

```
[yoriwake] :test
[yoriwake]   BLOCKS  in-JVM parallel execution is enabled via src/test/resources/junit-platform.properties, and the plugin refuses to capture under it
[yoriwake]           -> Parallel FORKS (maxParallelForks) are unaffected and remain safe. Or an opt-in lifts this at a cost; see "Opt-ins that run fewer tests"
```

The settings it suggests come in three blocks, never mixed:

- **Recommended settings** change nothing about which tests run: caching the map in CI, tagging a
  test that must always run.
- **Settings that close a known gap** run more tests than the default, each offered only where the
  build shows the gap, with the evidence and what closing it costs, and never once it is set:
  `pathIgnoreNodeStrict` for a [Node project the defaults leave out](#the-defaults) where a compiled
  class names `node` and none names another Node tool; `pathIgnoreDefaults = false` for a build
  kept beside this one that the defaults leave out, which no class names and the test task is not
  handed; `loadedClassesStrict` for a process outside the test JVMs the tests may call;
  `normalizationStrict` for a runtime classpath normalization; `nativeReviewedStrict` for a reviewed
  native library on the classpath; `editedTestClassStrict` for a jar's discovery listener, filter or
  class orderer; `otherModulesStrict` for another module's directory a compiled class names, and on Gradle for a
  task before the tests that gets what it reads late;
  `ideStateStrict` for a committed IDE file the map records a test reading; `lineEndingsStrict` for a
  tracked text resource this checkout holds with other line endings than git keeps;
  `javaAgentStrict` for a Java agent the test JVM starts with that is neither JaCoCo's nor reviewed;
  `nestedLauncherStrict` for a pattern that switches yoriwake's JUnit Platform listener off;
  `wrappedActionsStrict` for a build that wraps the test task's actions; `buildOutputStrict` for a
  file under a build directory the map records a test opening by path; `aliasReadsStrict` for a mount
  or drive of this machine that shows a directory of the task's built classpath; `jvmArgumentsStrict` for
  an option of the test JVM that is no system property; `zoneAndLocaleStrict` for a test JVM that
  takes the machine's time zone or locale; `environmentReadsStrict` for a variable the map records a
  test reading; `doFirstEnvironmentStrict` for an action or a listener the build adds to the test task; `attributeReadsStrict` for
  a test class that asks after a file's size, time or existence and names class or source files; `jdkInternalsStrict` where the
  last recording saw a test JVM let into the JDK's loading internals; and, for
  the build, `trustedMaps` for a CI file that restores the map on pull requests
  without the action and without a trusted list ([how to write one](#who-can-write-the-map-you-restore)),
  and `complementStampStrict` for one that runs a complement.
- **Opt-ins that run fewer tests** are the settings that can skip a test the safe rule would run
  (`recordSequentially`, `narrowPlainRunners`, `narrowDependencies`, `narrowLineOnlyChanges`,
  `testWrittenPathsUnread`, `looseSourcesUnread`), each offered only where it applies and stated with what it can skip.
  So are `systemPropertyIgnore` and `stampedFiles` where the build hands its tests
  [the commit id](#the-commit-id): in a system property, or, whole, in a `.properties` file directly in
  one of the build's output directories on the test class path. Each names the properties or the file's
  keys its line would leave out, never a value. The first is not offered where the map shows that a test read such a property by
  name; the second where the file holds a key no Git plugin writes and no commit is in, where the
  build's runtime classpath normalization ignores it, or where no test read it.
  They are off by default, and the doctor never turns one on for you or offers turning yoriwake off.

What it cannot see:

- A native library a loader extracts from elsewhere, or a system library: the classpath scan reads
  only the classpath, and lists what it read up to a budget. The capture records every native load
  it sees.
- What a test reaches. One changed class's width comes from the map, and is a property of the
  suite at its last recording, not a forecast for the next change.
- A finding it could not check says so (`not-checked`), with the reason, rather than passing.

`doctor.json` holds `version` (`3`), `task`, `build`, `buildRecommended` and `buildCloses` (the
build-wide findings), `findings`, `recommended`, `closes` and `optIns`. Each entry has `token`,
`severity`, `source` (`static`, `recorded` or `map`), `sentence`, `remedy`, `details`, `line` (the
setting to add), `setting` and `gap` (the setting a `closes-gap` entry offers and the gap it closes,
otherwise null).

### What recent commits tell

From a checkout with full history, the doctor reads the paths each recent commit changed: the
commits of the newest replay it can read (see below), otherwise the last 50 first-parent commits up
to HEAD. It runs no build and no test for this, and states the sample beside each share ("3 of 50
commits (last 50 commits)"). A shallow clone, or a history of one commit, gives none of these
findings; one git could not list gives a `not-checked` finding.

- `outside-build-paths` (`widens`, once per build): trees outside every source set and build file
  that no [default](#the-defaults) leaves out, such as a Python project of system tests or a
  `scripts/` directory, with the share of commits that changed each (the five widest are named).
  A change there runs every test, whether or not the map records a test reading the file; on Gradle
  one in the directory of a project other than the root, only those of the test tasks that can
  reach that project or the file ([How it works](#how-it-works)). List a tree no test reads in `pathIgnore`.
- `commits-outside-classpath` (`ok`, per test task): the share of commits whose every kept path
  lies in modules not on the task's classpath, where selection can skip the task. It is an upper
  bound ("up to"): a compiled class that names such a file, or a build script that reaches across,
  keeps it, which shows only in a run. Not given with `otherModulesStrict` on.
- `untrusted-test-action` (`widens`, Gradle): the test task runs an action no rule trusts, so a
  commit that changes a build file may run every test of the task (`build-edit-task-actions`, under
  [Build file edits](#build-file-edits)); with the share of commits that changed one, up to which
  this happened. Move the action's work into a task of its own, or into an input the run reads. Also
  given for a test task whose type overrides a method of `Test`.

### How often a gap came up in your history

```sh
./gradlew yoriwakeDoctor --gap-history           # Maven: mvn package -DskipTests yoriwake:doctor -Dyoriwake.doctor.gapHistory
```

With `--gap-history`, each [setting that closes a known gap](#closing-the-known-gaps) the doctor
offers gets a history, printed per task after the replay section and written to `doctor.json` as a
`history` object, the last key of its `closes-gap` entry (and the wizard prints it before asking):

- **Came up:** how many commits of the window changed a path where the build shows the gap (under
  the Node project, the other build, a test source directory, or the other module the evidence
  names, or the IDE file itself), with the sample ("came up in 2 of 47 commits (replay window)"). The window is the newest
  usable replay's commits (with `--replay`, the one this invocation ran), otherwise the last 50
  first-parent commits. It reads git only: no build and no test runs for it. "Came up" means the
  changed files matched the case, not that a failure was caught. Some gaps have a case a commit's
  paths cannot show, and say "not checked per commit" and why:
  - `trustedMaps`: every pull-request run restores the map;
  - `loadedClassesStrict`: a commit's paths do not show whether a process outside the test JVMs
    loads a changed class;
  - `normalizationStrict`: what the normalization leaves out is a file the build writes, which a
    commit's paths do not show; a changed resource of the sources counts by its own path, ignored
    or not, unless notReadByTests lists it;
  - `nativeReviewedStrict`: a commit's paths do not show whether a reviewed native library reads a
    changed class or file;
  - `lineEndingsStrict`: a commit's paths do not show which checkout the map or selection record
    comes from;
  - `javaAgentStrict`: a commit's paths do not show what a Java agent rewrites;
  - `nestedLauncherStrict`: a commit's paths do not show whether a test starts a JUnit launcher;
  - `wrappedActionsStrict`: a commit's paths do not show what a wrapper around the test task's
    actions does;
  - `buildOutputStrict`: a file under a build directory is no commit's, so its paths do not show
    when one changed;
  - `aliasReadsStrict`: a commit's paths do not show the mounts and drives of the machine its tests
    run on;
  - `jvmArgumentsStrict`: a commit's paths do not show the options a run's machine or command line
    gives the test JVM;
  - `zoneAndLocaleStrict`: a commit's paths do not show the time zone or locale of the machine a run
    is on;
  - `environmentReadsStrict`: a commit's paths do not show the environment a run is given;
  - `doFirstEnvironmentStrict`: a commit's paths do not show what the build's own actions set as they
    run;
  - `complementStampStrict`: a commit's paths do not show what differs between the job that selects
    and the one that complements it;
  - `attributeReadsStrict`: a commit's paths do not show whether a test only asks after a changed file;
  - `jdkInternalsStrict`: a commit's paths do not show whether a test reaches a changed class
    through the JDK's internals.

  `otherModulesStrict` offered for a `doFirst` alone is not checked either: which module that reads
  shows only as it runs.
- **Cost:** from the replay alone, which decides `pathIgnoreNodeStrict` and `pathIgnoreDefaults =
  false` at every commit as rows of their own (never in a combined row or a recommendation): the
  tests the setting runs beyond the default's over every judged commit (`pathIgnoreDefaults = false`
  also costs on commits that only change documentation), and on the commits the case came up in,
  with an estimate of the time from each step's time per test. Without such a replay, or for any
  other setting, it says "cost not measured" and why. A failure the default skipped and the setting
  would have run is named only where the replay shows one.
- **Safety net:** a CI file that runs the build on a schedule without selecting (GitHub
  `schedule:`, GitLab's `schedule` pipeline source, Jenkins `cron`), unless the root
  `gradle.properties` (Maven: `.mvn/maven.config`) turns selection on for every build. It is stated
  beside the advice, and does not change it.
- **Advice:** `enable` when the case came up at least once; `optional` when it came up in none of
  the window's commits and the window is 50 commits or the whole history; `cannot tell` when it is
  not checked per commit, or when a replay window shorter than 50 commits saw none while the history
  is longer (replay more commits).

Where the doctor offers `strict`, its history is the sum of the came-up counts of the gaps it
closes (a commit two gaps share counts twice). Without the flag nothing of this is read or printed.

### What each setting would change

The build that records for the first time ends with a table: the build as it is now, then each
setting that runs fewer tests and that the build does not have. The doctor prints it too, last, once
there is a map, unless a [replay](#settings-measured-on-your-history) has measured the settings. It
is worked out from the maps just recorded: no test runs for it, and it changes nothing.

"First" means that no map of the current format was there, and that the tasks without one hold more
than half of all the tests recorded. So a new module does not print it, and an upgrade that
discarded the map does. A CI job that records without restoring a map prints it each time. Where
nobody saw it, as under `-q`, the doctor shows it. Each build of a composite has its own.

- **Tests run per edit.** The share of all the recorded tests that would run after an edit inside
  one class of the build: the median over the classes that are no test class and that a recorded
  test reached. Edits to build files, resources and dependencies are not in it.
  - *A percentage* follows from what the map holds: the tests that ran the class, those that may
    have met it in their test JVM, those that did not pass, and those with no class recorded. Off the
    JUnit Platform, and on Kotest, that is every test. The
    edit is one that leaves the class's declarations as they were.
  - *N%, or far more*, for `isolatedCapture`, is a lower end. What an earlier test loaded in the shared
    JVM is in no later test's record; alone, that test loads it again and runs. The real share can
    be far higher, even that of the default. It is given only where one test JVM ran all of a
    task's tests.
  - *Fewer, no estimate* and *cannot be estimated*: the map does not tell. A replay measures it.
- **Can it miss a failing test?** *Only one relying on test order:* a test that fails only because
  an earlier test left something behind. *YES:* what each setting can skip is in
  [Properties and tasks](#properties-and-tasks). The default's own limits are in
  [What is not supported](#what-is-not-supported).
- **What it costs** is for the run that records; "no extra time" settings act on selecting runs.

At most one setting is named as worth trying, `isolatedCaptureBudget=2x`, on Gradle: when one test
JVM ran each task's tests, these take 30 seconds or more, and the lower end of what it would run is
at least 25 points under the default. It may still gain little. Where a setting may help and the
map cannot tell which, as on Maven, where a budget has no effect, the replay's command is given
instead; where none clearly would, the advice is to keep what you have. The replay's duration is a lower bound: the test time of every
run it needs, without building the commits.

`settingsTable` in the map root's `doctor.json` holds the same, written by `yoriwakeDoctor` and null
where a replay measured the settings, no map can be read or the table could not be worked out:
`tests`, `testSeconds`, `classes` (how many the median is over),
`rows`, `recommended` (a row's name or null), `replayAtLeastSeconds` and `leftOut` (the tasks with
no map to read). Each row has a `name`, `basis` (`number`, `at-least` or `words`), `share` (null for
words), `canSkip` (`no`, `order-dependent` or `yes`), `cost` and the `line` that turns it on
(both null for the build as it is now).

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
`question`, and the lines `yes` and `no` add); and `closes`, every task's and the build's settings
that close a gap, one per line, with the tasks that showed each (`shownBy`, also named in its last
detail); and `strict`, null unless `closes` offers two or more settings `strict` turns on, then its
`line`, the `place` it goes and the settings it `covers`, which the wizard asks about first; and
`settingsTable`, [above](#what-each-setting-would-change).

On Maven, `mvn package -DskipTests yoriwake:doctor -Dyoriwake.replay` runs
[the Maven replay](#replaying-on-maven) with every setting decided (`-Dyoriwake.replay.commits=N`,
1 to 200, default 10, or `.all`; `.yes` and `.resume`), as `mvn yoriwake:replay
-Dyoriwake.replay.perSetting` followed by `mvn yoriwake:doctor` would. Without the flag it reads
`target/yoriwake-replay` (`-Dyoriwake.replay.output=<dir>` reads another), and the answer goes to
`.yoriwake/doctor.json`. Its lines are Maven's: an element of the plugin's `<configuration>` where
the plugin reads one (`<narrowLineOnlyChanges>true</narrowLineOnlyChanges>`), otherwise the `-D`
property and the job it belongs on.

With questions, or settings that close a gap, the doctor prints a command that asks them one at a
time in a terminal:

```sh
java -jar .gradle/yoriwake-mcp/yoriwake-mcp.jar doctor --interactive .gradle/yoriwake/doctor.json
```

It asks each question, then "Close this gap?" for each setting that closes one with a line to add,
prints the configuration your answers give (the same lines the printed form gives for them), and on
a final yes writes them to a file you name. A gap closed outside the build script (`trustedMaps`) is
listed with what to do. It never edits a build script, and refuses a `doctor.json` another release
wrote. Without a terminal it prints the questions and the gaps and asks nothing.

## Closing the known gaps

A known gap is a case where the default skips a test that should run, documented beside the rule
it bends. Each has a setting that closes it, off by default, which runs more tests than the
default; `yoriwakeDoctor` offers one only where the build shows its gap ([Checking a build before
its first run](#checking-a-build-before-its-first-run)). `pathIgnoreNodeStrict` and
`pathIgnoreDefaults` ([The defaults](#the-defaults)) are set in the build only, and `trustedMaps` is
a `-P` or `-D` property only. Each one below takes the extension property, the
`-P` property of its name with `yoriwake.` before it, which overrides the extension, the Maven
plugin's `<configuration>` element, or the `-D` property of the `-P` one's name, which overrides the
element.

- `loadedClassesStrict`: a class of the build that only a process outside the test JVMs loads, such
  as a server the tests start and call, is in no test JVM's loaded classes, so a change to it runs
  no test ([State kept outside the test JVM](#what-is-not-supported)). Nor does a new class one of them
  finds ([a new class](#a-new-class) lists what else that rule cannot see, and [an annotation kept in
  the class file](#an-annotation-kept-in-the-class-file) what a class no test loaded can hide). Set, no list of the classes
  the test JVMs loaded is trusted or recorded, so a change to any class no test executes runs every
  test instead of none, from the run that sets it. The doctor offers it when Testcontainers is on
  the test runtime classpath or, on Gradle, when the test task depends on a task that starts a
  process (`Exec`, `JavaExec`, `bootRun`, Jib, Docker, Compose). Maven's Failsafe executions trust no such list
  already.
- `normalizationStrict` (Gradle only: Maven has no such normalization): a classpath file or jar
  manifest attribute the build's `normalization { runtimeClasspath { ... } }` ignores is no change,
  so a test that reads and asserts on it is skipped when only it changed ([Generated files on the
  test classpath](#generated-files-on-the-test-classpath)). Set, the normalization is not honoured
  and such a change counts; `stampedFiles` still leaves out what it lists. The doctor offers it
  when the build declares a normalization it would honour.
- `nativeReviewedStrict`: a [reviewed native library](#native-libraries) given the path of a class
  file, a jar or, unless it is SQLite JDBC, a file the build generates as data, or reached past what
  its review covers (SQLite's renamed native methods, Netty io_uring's ring by reflection), can
  depend on a changed class or file with no load or read the capture sees ([What is not supported](#what-is-not-supported)). Set, every native library load counts as
  unreviewed, so each test JVM that loads one runs every test after that load whenever anything
  changes. It takes effect from the next recording. The doctor offers it when the test runtime
  classpath ships a reviewed native library.
- `editedTestClassStrict`: an edited test class nothing else names runs only its own tests and
  those after them, so a test is skipped when a dependency's class names the edited class, or a
  dependency's class orderer, listener or filter is handed it during discovery ([What is not
  supported](#what-is-not-supported)). Set, an edit to a test class runs every test of its JVM; a
  new test class still runs its own tests only. The doctor offers it when a jar on the test runtime classpath registers a JUnit Platform launcher
  session or discovery listener or a post-discovery filter, or its `junit-platform.properties`
  sets a class orderer.
- `otherModulesStrict`: a module's source, build script or other file (on Maven, its POM or a file under `src/`)
  that a test of another module reaches without naming its path (by joined names, a tree walk, the
  repository root, a convention plugin, `subprojects.map {}`, or a build script or settings helper
  that hands on a value it read from the file) is no change for that test's task when the task can
  neither load nor name it ([What is not supported](#what-is-not-supported)). So is a file a task
  before the tests reads only because its `doFirst` or a late `taskGraph.whenReady` adds it. Set, every other
  module's changed file counts as a change. The doctor offers it when a compiled class of the task
  names another module's directory. On Gradle also where a task the test task depends on gets what it reads late:
  - in a `doFirst`, whatever that does: the finding names it, and one that reads no other module needs no
    setting. Not one of Gradle, Kotlin, Android, Spring Boot or Error Prone, and none of a task that has only
    `doFirst` and `doLast` actions: declare what such a task reads.
  - in a `taskGraph.whenReady`, unless that acts only where the task runs (`hasTask`): the doctor runs none.

  A task that runs before the tests by order alone (`mustRunAfter`), or one of an included build, is not
  looked at.
- `ideStateStrict`: a committed file under `.idea`, `.vscode` or `.fleet`, or a committed `*.iml`
  file, is no change, so a test that reads one (a shared code style, a run configuration) is
  skipped when only it changed ([When it refuses to select](#when-it-refuses-to-select)). Set, a
  tracked one is judged as any other file: a change runs the tests recorded reading it, or every
  test when the map cannot say which. An untracked one is still no change: an IDE rewrites it as
  you work. Set it on the runs that record too: one rewritten and restored while its tests ran is
  noticed only by a recording made with it. The doctor offers it when the map records a test JVM reading a committed one, and says
  `not-checked` when one is committed and no map records what every test JVM read.
- `lineEndingsStrict`: a copy of a tracked text file git checks out with `\r\n` compares with its
  line endings aside, so a test that asserts such a resource's exact bytes is skipped when the map
  or selection record comes from a checkout with other line endings ([Windows](#windows)). Set,
  every classpath file compares by its bytes: such a map runs the tests recorded reading each
  converted resource, or every test when the map cannot say which, and such a selection record is
  not used. Within one checkout, only a file rewritten with other line endings counts as changed
  that did not before. Set it on the runs that record too: a map recorded without it leaves line
  endings out, so it runs every test (`classpath-files-unrecorded`) until one is recorded with it,
  and a selection record made without it is not used. A tracked file a test opens by its path in the
  source tree is compared the same way, by its content as the recording's checkout held it. A test
  JVM that counts as reading every file (after it starts a child process, for one) runs its tests
  from there on when the two checkouts convert different files; one a submodule holds counts then
  only where a test opened it by its path. A selection record is used only where both checkouts
  convert the same files, read by a test or not. The doctor offers it when this checkout holds a
  tracked file of the task's resource directories with `\r\n` that git keeps with `\n` and
  `.gitattributes` does not pin (`eol=`, `-text`); pinning the files a test reads byte for byte
  closes the gap without the setting.
- `javaAgentStrict`: a Java agent the build attaches to the test JVM can rewrite a JDK method
  unseen, so a test that depends on it can be skipped ([What is not
  supported](#what-is-not-supported)). Set, a selecting or complement run whose test JVM starts with
  a `-javaagent` besides yoriwake's, JaCoCo's and the [reviewed ones](#reviewed-java-agents) runs
  every test (`java-agent`), and leaves no selection record. The run looks for it in the test task's
  JVM arguments as the test JVM starts and their argument files, and in `JAVA_TOOL_OPTIONS`,
  `JDK_JAVA_OPTIONS`, `_JAVA_OPTIONS` and OpenJ9's `OPENJ9_JAVA_OPTIONS` and `IBM_JAVA_OPTIONS`. An argument
  file that cannot be read as the test JVM starts counts as such an agent. Native agents (`-agentpath`, `-agentlib`)
  and an agent a test attaches to its own JVM do not count. Set it on the runs that record too: a
  map recorded without it, or while such an agent was attached, runs every test
  (`environment-changed`) until one is recorded with it and without the agent; a run without the
  setting still selects from that map. The doctor offers it when the test task as configured starts
  the test JVM with such an agent; one only a `doFirst` or another machine's environment attaches
  is the run's to find.
- `nestedLauncherStrict`: a JUnit launcher started in the test JVM besides the one that runs the
  task's tests can be filtered as that one is, so tests it should run are skipped ([What is not
  supported](#what-is-not-supported)). Set, a launcher started while another discovers tests, such
  as by an engine whose `discover()` runs one, runs every test it discovers, writes no decisions, and
  is recorded as part of the JVM's startup, not as tests of the task. A
  JUnit Platform before 1.8 does not say when it discovers, so a selecting run there runs every test.
  And a selecting or complement run whose build switches yoriwake's listener off runs every test
  (`listeners-deactivated`): a `junit.platform.execution.listeners.deactivate` pattern that matches
  it, as a system property of the test JVM or in the `junit-platform.properties` its class path
  gives first. A pattern that spares `io.github.zeuspizza.yoriwake.*` selects as before; the
  parameter in Surefire's `configurationParameters` never reaches the listeners. Set it on the runs
  that record too: a map recorded without it runs every test once (`environment-changed`). The
  doctor offers it for such a pattern; a launcher started during discovery shows in nothing it reads.
- `wrappedActionsStrict` (Gradle only: Surefire and Failsafe have no list of actions a build can
  wrap): a build that wraps every action of the test task hides which of them follow yoriwake's last
  look at the task's configuration and classpath files, so what the wrapper sets or writes after it
  is not seen, and a test that depends on it can be skipped ([Running what a selection
  skipped](#running-what-a-selection-skipped)). Set, a selecting or complement run of such a task
  runs every test (`wrapped-task-actions`), and leaves no selection record. A wrapper that takes the
  display name of the action it wraps is not told from it, and a build that removes yoriwake's
  action is not noticed. Set it on the runs that record too: a map recorded without it, or while the
  actions were wrapped, runs every test (`environment-changed`) until one is recorded with it and
  unwrapped. The doctor offers it, and explain says so, when the
  actions are wrapped by the time the task graph is ready, whatever tasks it holds; a build that
  wraps only the tasks that will run, or from a `doFirst`, is the run's to find.
- `buildOutputStrict`: a file under a build directory that is not on the test classpath is build
  state, so a test that opens one by path, such as a fixture a task generates under `build/`, is
  skipped when only that file changed ([What is not supported](#what-is-not-supported)). Set,
  each such file the recording saw a test JVM open counts by its content: a changed one runs the
  tests that read it, from each test JVM's first read on (`shares-jvm-with-change`), and one that
  is gone runs every test (`classpath-files-changed`). An archive read whole counts by its
  entries. A file written after the test task started, by a test or by a task running beside it,
  has no known content: the tests that read it run on every selecting run, which names it.
  Opening a file through `java.nio.file` counts as a read even to write it, and so does opening a
  database with SQLite JDBC. So have the tests write outside the build directory, or list a file no test outcome depends on in `stampedFiles`.
  One a test deletes again counts for nothing while it stays gone; one the build then writes
  again runs its readers. One named as [secret](#secrets-in-a-map) is kept without a digest, as
  these have no salt: the tests that read it run on every selecting run too. A complement run
  leaves a test out only while each file the selecting run's map names holds what that run saw; one
  written while the map's tests ran, one named as secret, or one read only by a test the map does
  not hold, is not compared. A file named as secret only since the map was recorded, or named so,
  missing when it was and there again, is in the record without its digest, and the complement
  leaves nothing out.
  On Gradle a test task whose files changed is not up to date (one named as secret counts only for a
  run that selects, which also runs again while its record holds a digest of one named so since), and the results of a task
  whose tests read such files, or whose map does not say, are kept out of the build cache. Set it on the runs that record too: a map recorded without it
  runs every test (`classpath-files-unrecorded`) until one is recorded with it. What stays
  unseen: a class file, which counts as its class; a directory or an archive a test only lists,
  or looks a name up in; a file whose existence or size it only checks; a read by another process
  or by code the recording could not observe; and a build directory outside the root project or
  of a build this one includes. The doctor offers it when the map records a test JVM reading such
  a file and it is still there.
- `aliasReadsStrict`: a test that reads a generated classpath file through a bind mount or a
  `subst` drive of a directory inside the project, such as one that shows `build/resources/test`,
  is skipped when that file changed: the name it opened says nothing of the project ([Generated
  files on the test classpath](#generated-files-on-the-test-classpath)). Set, a recording
  compares each directory a test JVM reads a file in with the directories that hold the classpath
  files the build wrote, those above them and those below them, and records the read under the
  file's own path too, so a changed file runs the tests that read it. Up to 2,000 directories
  below them are compared, the nearest first: a read through an alias of one beyond them stays
  unseen, and so does one through an alias of any other directory of the project, such as a
  source directory. Set it on the runs that record: a map recorded without it runs every test
  (`environment-changed`) until one is recorded with it, and a selection record made without it
  is not used. The doctor offers it on Linux and Windows when the machine it runs on has such a
  mount or drive; macOS does not say, and a CI machine may have other mounts than yours.
  What it costs a recording on Windows, where each drive or share a test reads from is compared
  with every listed directory, was not measured.
- `jvmArgumentsStrict`: an option of the test JVM other than `-D` (`-Xmx`, `--add-opens`, a garbage
  collector's) is not compared, so a test that depends on one is skipped when only it changed
  outside a build file, as on another machine or by a command-line property ([The environment
  fingerprint](#the-environment-fingerprint)). Set, all of them, in order, are compared as
  `jvm:arguments`, those of the files they name included, and `JAVA_TOOL_OPTIONS`,
  `JDK_JAVA_OPTIONS` and `_JAVA_OPTIONS` as `env:<name>`: a selecting run that differs runs every
  test. yoriwake's agent and JaCoCo's are left out, and `GRADLE_OPTS` and `MAVEN_OPTS` are the
  build's own. Not read: a file one of the three variables names, or `-XX:Flags`. The line does not
  say which option differs. A property `systemPropertyIgnore` lists is left out, also from a file
  Maven's `argLine` names. A [secret](#secrets-in-a-map) found in one is kept keyed or withheld;
  without a key, one whose end the text does not show (`token=a@b`) runs every test until a key is
  set. On Maven a file that any module's `secretNames` lists is kept so as a whole; on Gradle list
  the names in it. Set it on the runs that record too: a map recorded without it runs every test
  once. An option that differs between builds, such as a path in a temporary directory, runs every
  test each time. The doctor offers it when the build gives the test JVM such an option, or one of
  the three variables is set.
- `zoneAndLocaleStrict`: a test JVM that is told no time zone or locale takes the machine's, which
  is not compared, so a test whose result depends on it is skipped on a machine in another one than
  the map was recorded in ([The environment fingerprint](#the-environment-fingerprint)). Set, the
  machine's time zone is compared as `tz.zone`, unless the test task sets `TZ` or `-Duser.timezone`,
  which is then what is compared; and on Maven its locale as `locale`. Both are stored and named as
  they are: `tz.zone was Europe/Vienna when the map was recorded and is Etc/UTC now`. Gradle hands
  the test JVM the build's locale as system properties, which are compared already. On Maven the
  locale is compared whatever the POM sets: `-Duser.language` leaves the country to the machine, and
  a JVM on macOS or Windows ignores `LANG` and `LC_ALL`. On Linux, where the execution sets or
  excludes one of `LC_ALL`, `LC_CTYPE`, `LC_MESSAGES` and `LANG`, these four are compared instead
  (which locales the system has installed is not). A `-Duser.timezone` or `-Duser.language` in
  `JAVA_TOOL_OPTIONS` or its like is compared too; of a variable `secretNames` lists, only that it
  sets one: `jvmArgumentsStrict` and a key compare its value. The zone is the system's
  (`/etc/localtime`, and `/etc/timezone` where it names another, which Java 11 and older use),
  whatever `-Duser.timezone` the build's own JVM was started with; on Windows it is the build JVM's,
  which such an option hides. The locale is the one Maven's JVM found at its start; one started with
  `-Duser.language` (`.mvn/jvm.config`) hides it, and only those four variables are then compared.
  Developers' machines and CI are often in different zones, so a map shared between them runs every
  test on one side: pinning the zone for the tests is the better cure where they can be pinned. Set
  it on the runs that record too: a map recorded without it runs every test once. The doctor offers
  it when the test JVM takes either from the machine.
- `environmentReadsStrict`: an environment variable a test reads that `environmentInclude` does not
  list is not compared, so the test is skipped when only that variable changed ([The environment
  fingerprint](#the-environment-fingerprint)). Set, every variable the recording's tests read by
  name is compared as `env:<name>`, set or not, and a selecting run where one differs runs every
  test and names it. What a launcher listener or a JUnit 4 class's parameters read before the first
  test counts too, but not what a `-javaagent` reads as it starts. No other variable is recorded,
  not as a digest either. Turn it on only where the tests read no variable whose value differs
  between the build that saves the map and those that restore it: a test that reads `GITHUB_REF` or
  a build number makes every selecting run run everything, naming that variable, and then
  `environmentInclude` with the names that matter is the setting to use. Not compared: a test that
  reads the whole environment (`System.getenv()`), which `yoriwakeExplain<Task>` says, and a
  variable only a child process reads. A read variable whose name is a [secret](#secrets-in-a-map)'s
  is kept keyed or withheld; one whose name does not show it, such as `DATABASE_URL` with a password
  in it, is now a digest in the map unless `secretNames` lists it. Set it on the runs that record
  too: a map recorded without it, or by a run that could not see what the tests read, runs every
  test. The doctor offers it when the map records a test reading such a variable.
- `doFirstEnvironmentStrict` (Gradle only): the environment is compared before the `doFirst` actions
  the build or a plugin adds to the test task, so a test switched by a system property, a variable
  or an option set in one is skipped when only that value changed outside a build file ([The
  environment fingerprint](#the-environment-fingerprint)). Set, it is compared again once they have
  run: a recording notes what they changed, and a selecting run where that differs runs every test.
  Such a run cannot record the map again, as its tests are about to start: a run without
  `-Pyoriwake.select` does, with `--rerun` where Gradle finds the task up to date. A value that
  differs on every build (a timestamp, a free port) then runs every test every time, until
  `systemPropertyIgnore` leaves a property out; for a variable the tests read, turn
  `environmentReadsStrict` off and list the names that matter in `environmentInclude`.
  `yoriwakeExplain<Task>` runs no action, so it does not see such a difference. Set it on the runs
  that record too: a map recorded without it runs every test once. A selecting run of a task that has
  such an action always executes, as what the action sets shows only then. What a test task type sets in
  its own `executeTests` comes after that second comparison: with the setting on, a selecting or complement
  run of a task whose type overrides a method of `Test` ([Build file edits](#build-file-edits)) runs every
  test (`late-task-action`), whatever the type sets, unless it is one of the three named there; explain and
  query do not show that. The doctor offers it when the test task has an action yoriwake does not know, or,
  naming that price, when its type overrides `executeTests`. With the setting on, the listeners of the test
  task (`beforeSuite`, `addTestListener`, `addTestOutputListener` and their like), the build's or a plugin's,
  count as its actions do when a build file changes: such an edit runs every test
  (`build-edit-task-actions`), as nothing shows what a listener writes. Not so the ones Android's and Kotlin's plugins add, which only
  report the results. A listener of the whole build
  (`gradle.addListener`) does not count. The doctor names the listeners and offers the setting for them too.

- `complementStampStrict`: a [complement run](#running-what-a-selection-skipped) leaves out what the
  selecting run ran even where the two jobs differ in what a test reads outside the classpath. Set
  on both runs, the selection record also holds the test JVM's working directory, each environment
  variable the map records a test reading by name or [the environment
  fingerprint](#the-environment-fingerprint) compares, and each file under the root a test read by its
  path that git does not track and the classpath does not hold. A class file counts as its class and
  is not compared. Where one differs the complement runs every test, naming it (on Gradle its test
  task is then never up to date nor taken from the build cache, which compare none of these), and so
  does one with the setting on in only one of the two. The working directory and the variables are as
  the test task has them before its own `doFirst` actions. The names come from the map's last recording: what a new test reads is not
  compared until it was recorded, and of a test that reads the whole environment
  (`System.getenv()`) only the variables read by name are. Where the map cannot say which files the
  tests read (a test JVM that counts as reading every file, after it starts a child process for one),
  no complement leaves anything out. A test that writes a file another reads, below `build/` for
  example, changes it between a selecting run and a complement in the same checkout, which then runs
  every test. The record holds these values as [a map does](#secrets-in-a-map), under a salt of its own:
  a value can be guessed from it, unless a key is set; one whose name looks secret, or that
  `secretNames` lists, is keyed, or without a key only set, empty or unset, so that
  another value of it is not seen. Map: left alone. The doctor offers it when a CI file runs a
  complement without it.
- `attributeReadsStrict`: a test that asks a class, source or classpath file's size, time or
  existence without opening it (`Files.size`, `File.length`, `Files.exists`) is skipped when only that
  file changed ([What is not supported](#what-is-not-supported)). Set, a query of a file's size, time,
  type, access or existence through `java.io.File`, `java.nio.file.Files` or the default file system
  counts as a read of the file, also one that finds no file there. A change is still told by content:
  a new timestamp alone is none. Still not seen: a directory's or an archive's own size or time, or
  that of an entry in an archive; what `Files.walk`, `Files.find` and `Files.walkFileTree` hand
  on of the files they visit; an attribute view the test held before, or one it takes from an open directory;
  whether a link leads to a directory, and to which; and a file asked after by the
  JDK for the test (`Path.toRealPath`, `Files.isSameFile`) or by failing to create it (`File.createNewFile`). It costs the
  recording a check of each query's caller, about 3% of the test JVMs' time on Apache Commons IO, whose
  tests are about files, and 2% on two modules of Apache HttpClient. Set it on the runs that record: a map
  recorded without it runs every test (`environment-changed`) until one is recorded with it. The doctor
  offers it when a test class of the task
  makes such a query and holds a string that names a class file, a classes directory or `src/main`.
- `jdkInternalsStrict`: a test that reaches a class through the JDK's class- or library-loading
  internals (`Class.forName0`, a loader's protected `loadClass(String, boolean)`), or through a class
  it defined into a JDK package, is skipped when that class changes ([What is not
  supported](#what-is-not-supported)). Set, a test JVM counts as having touched every class from the
  moment code that is not the JDK's is let in, so each later test in it runs whenever a class changes:
  a non-public member of `Class`, `ClassLoader`, `Runtime` or `System`, any member of
  `jdk.internal.loader` or the trusted `Lookup` made accessible; a private lookup in a class of
  `java.lang` or `jdk.internal.loader`; or a class defined beside a class of the JDK. Being let in
  counts, used or not. The members that define a class or name a package are left out, since the
  capture sees what they define: Mockito, Byte Buddy, Spring, Objenesis and Groovy, as tested on JDK 17
  and later, widen nothing. Still not seen: what `sun.misc.Unsafe` or `jdk.internal.misc.Unsafe` reaches,
  the constructor of `MethodHandles.Lookup` made accessible, and public members called through
  `--add-exports`. Set it on the runs that record: a map recorded without it runs every test
  (`environment-changed`) until one is recorded with it. The doctor offers it when the last recording
  saw such a reach, and names it.

`strict` turns on every such setting that needs no input from you: today `pathIgnoreNodeStrict`,
`pathIgnoreDefaults = false` and each of the settings above, and each such setting a later release
adds, whose changelog entry says so. It does not turn on `trustedMaps`, whose list only your
default-branch runs can write
([Who can write the map you restore](#who-can-write-the-map-you-restore)), turn off an opt-in that runs fewer tests, or change `yoriwake.mode`. A setting the build sets
itself, in any of its forms, keeps its value, even one a convention plugin sets to its default.
On Gradle, `yoriwake.strict=true` in the root `gradle.properties` covers every project of the
build (an included build reads its own), and the extension's `strict = true` its own project;
`-Pyoriwake.strict` overrides the extension. On Maven, `<strict>` is read per module like the
settings it turns on: `<strict>true</strict>` in the plugin's `<configuration>` of the parent POM
every module inherits covers them all, and `-Dyoriwake.strict` overrides it. When the doctor
offers two or more settings `strict` covers, it names `strict` once, as the one line that turns
them all on, where the build does not set them itself.

### Reviewed Java agents

`javaAgentStrict` does not count these agents. Every release listed was checked to leave the JDK
methods yoriwake hooks as they are and to make no JDK class call anything but the agent's own code.
With the newest one of each, each test records the classes it records without the agent, and a
change selects the same tests.

| Agent | Jar | Releases | What it does as the test JVM starts |
|---|---|---|---|
| Mockito | `mockito-core-<version>.jar` | every release from 5.14.0 to 5.25.0 | Keeps the JVM's instrumentation for the inline mock maker, which otherwise attaches an agent itself. |
| Byte Buddy | `byte-buddy-agent-<version>.jar` | every release from 1.14.0 to 1.18.17, not the `-jdk5` builds | Keeps the JVM's instrumentation for code that asks `ByteBuddyAgent` for it. |
| Kover | `kover-jvm-agent-<version>.jar` | every release from 0.9.0 to 0.9.11 | Adds coverage counters to the classes it covers, which call only Kover's own code. Without a filter those include libraries and the JDK's classes outside `java`, `sun`, `com.sun` and `jdk`. |

- An agent is told by its jar's published name, version and manifest `Premain-Class` together. A
  renamed or shaded copy, another version, or a jar given by a relative path counts as unknown.
- The JVM starts an agent's class from the test classpath when that holds one of the same name. A
  Mockito or Byte Buddy agent so counts when the classpath's copy is not a listed release.
- Mockito's agent counts when the test JVM's options set `mockito.suppress.clinit`, which has it
  remove static initializers from the classes named.
- A test may need the agent itself, so a run that starts without a reviewed agent the map was
  recorded with, or with another, runs every test (`environment-changed`). One a `doFirst` of the
  build attaches is not compared.
- What a test then does with the instrumentation, such as an inline mock of a JDK class, is as
  without the agent: the setting does not judge it.
- Every other agent counts. OpenTelemetry's rewrites JDK classes (`ClassLoader`, the executors,
  `HttpURLConnection`). AspectJ's weaver puts aspects into your classes: a pointcut changed to match
  more of them changes what their tests run, and without the setting those tests are skipped, since
  none of them ran the aspect before.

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

Where selection would have skipped no test, the line says why instead. Without a change there is
nothing to select by, which is no error:

```
[yoriwake] :test observed: every test ran, no test failed. Git shows no changed file since the last recording, and without one yoriwake skips nothing: a run with yoriwake.select would have run them all too. To see which tests it would skip, change a class and run the same command again.
```

With a change, tests often run because they share a test JVM with it
([Recording each test class in its own JVM](#recording-each-test-class-in-its-own-jvm)). In a small
suite that is usual and needs no setting:

```
[yoriwake] :test observed: every test ran, no test failed. For this change a run with yoriwake.select would have run all 4 tests too. 2 of them were not seen to use the code you changed. They share a Java process (a test JVM) with it, so it may still affect them. This is usual in a small suite, where there is little time to save: you need not change anything. More: https://github.com/zeuspizza/yoriwake/blob/main/docs/reference.md#recording-each-test-class-in-its-own-jvm
```

| Field | Meaning |
|---|---|
| `version` | The format of this file, `1`; it changes when a field's meaning changes |
| `task` | The test task's path |
| `commit` | The commit the tests ran at |
| `mapCaptureCommit` | The capture commit of the map the selection was computed against |
| `note` | Why no outcome of this run was read (the task did no work, or captured nothing), or null |
| `outcomesRecorded` | Whether this run's test outcomes were read; `false` with a `note` |
| `observedOutcome` | `narrowed`, or `full-run` when selection would have run everything, with its `fullRunKind` and `refusalKind`. A [requested full run](#forcing-a-full-run) shows here: `-Pyoriwake.fullRun` reads `daemon-refused` and `full-run-requested`. All three are null when `outcomesRecorded` is `false` |
| `failures`, `failuresKept` | How many tests failed in this run, and how many of them selection would have run |
| `wouldBeMisses` | Each failing test selection would have left out, with its outcome (`FAILED`). A test an assumption skipped (`ABORTED`), its own or its class's, did not fail: it counts in neither `failures` nor here. A failing invocation of a parameterised test counts under its template, and a failing `@BeforeAll` or `@AfterAll` fails every test of its class. A class-level assumption (`@BeforeAll`, `@BeforeClass`) fails none |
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
  Its console line names the explain command instead, which shows what selection would do without
  running tests, against the map as of the last recording run.
- No would-be miss on a run where no test failed, or where the outcome was `full-run`, says nothing
  about how often selection misses a failure. The report counts; it never gives a rate.
- The skipped time is not a wall-clock saving: instrumented durations, summed over forks.
- An observing or a selecting run executes the test task where Gradle alone finds it up to date, or
  takes its result from the build cache, once what the run is judged against has changed: the change set
  and the map are inputs of the task. Each observing run refreshes the map.
- With the build cache on, a selecting run that runs no test of a task takes the result of an earlier one
  that ran none either, though that one's change was another: on a clean checkout a module the change does not
  reach comes from the cache, as without yoriwake. It needs a job that writes the cache and a later one that
  reads it, both selecting, over the same map, with the same `maxParallelForks`, `forkEvery` and JVM options. A
  recording's result never serves a selecting run, so the first one after a new recording executes these tasks.
  A change that adds or removes a class, or a file that `pathIgnore` leaves out, takes only the result of one
  that did the same.
- A checkout that holds results of the task (`build/test-results/<task>/binary`) is no such place: there the
  change stays an input, and Gradle finds the task up to date as before. So the build after one whose tasks came
  from the cache this way, or ran no test, executes those tasks once. Restore no `build` directory in the job
  that is to gain.
- This holds on Gradle 8.14, 9.4.1, 9.8.0 and 9.9.4, with JUnit 5.11.4, 5.12.2, 5.13.4, 5.14.5, 6.0.3 or
  6.1.3. Elsewhere, and where yoriwake cannot tell beforehand that no test runs, the change stays an input of
  the task, and another change executes it. It can tell for a task whose tests are all JUnit Jupiter's own,
  each with a passing row in the map (a skipped test has none, so one `@Disabled` is enough), whose class path the change does not touch, and which has nothing of
  the build's that acts beside its tests: no action (`doFirst`, `doLast`), listener (`afterSuite`) or task type, no Java agent but
  JaCoCo's, no JUnit extension or listener registered as a service, no name generator or orderer, no
  `yoriwake-depends-on:` or always-run tag, no `dependsOn` entry for single tests. Of the settings, only these
  may be off their defaults: `base`, `alwaysRun` by name, `trustedMaps`, `fullRunBranches`, `fullRunEveryDays`,
  `largeChangeThreshold`, `pathIgnore`, `notReadByTests`, `dependsOn`, `environmentInclude`,
  `systemPropertyIgnore` and `secretNames`. `--info` says for each task what kept it; for a version or a
  setting it does so as the build is configured, not from a stored configuration cache entry.
- After such a run each test JVM says whether a test or a class started. Where one did, or a test JVM says
  nothing, yoriwake tells Gradle not to store the result, and the next build executes the task again.
- A task that comes from the cache leaves no `selection.tsv`, as it always did: a later
  `-Pyoriwake.complement` run of it then runs every test and records the map again.
- A task off the JUnit Platform never asks the filter, except plain JUnit 4 with
  `narrowPlainRunners`: its outcome is `not-decided`, and its tests are counted in
  `testsWithoutVerdict`.

## After a run of tests you named

A run of tests named on the command line (`--tests`, or `-Dtest` and `-Dit.test` on Maven) that passed
may leave out others the change reaches. Where the map shows that it did, the build says so:

```text
[yoriwake] :test: beside the tests that ran here, at least 41 recorded tests ran classes that changed since the map was recorded, in RouterTest, HandlerChainTest, AppTest and 9 more classes. To let yoriwake choose the tests for the change: ./gradlew :test -Pyoriwake.select. Other test tasks are not counted.
```

On Maven the command is `mvn verify -Dyoriwake.select`. Add the profiles and options your build needs, on either.

- The changed classes are those whose source differs from what the map was recorded on, committed or not. The
  test classes that touched the fewest classes come first. A parameterized or overloaded test counts once.
- It says "at least" because it counts too few: not a new test, a change to a resource, a build file or a submodule,
  code that ran before the first test or between two test classes, a test that shares a JVM with a changed class,
  a class deleted with a file of another name, a file that changed while the map was recorded, an edit made since
  of a file marked `--assume-unchanged` or `--skip-worktree`, unless the map was recorded with one of it, or a test
  that may be gone: one whose class is not among the task's compiled ones, one an edited test class no longer has
  or has switched off, one of a class that ran here where the build's JUnit XML does not say by its method which
  tests it skipped, any of an edited Spock or Kotest spec, and Cucumber's. The selecting run decides what the change
  needs, and may run more tests or fewer: a change to a comment counts here.
- **No line does not mean that nothing else is needed.** There is none without a map that says which commit it was
  recorded at, when git cannot compare with it, when no test ran or one failed, when what ran is not known
  whole, as under Develocity or beside another build of the task, or when the comparison takes more than about
  three seconds beside git's own time.
- It changes nothing: not what runs, not the map, not how the build ends. A filter an IDE's test launcher adds gets
  no line, and neither does Maven's `<test>` from a profile or a property.
- `namedTestsHint = false` in the extension (or `-Pyoriwake.namedTestsHint=false` for one invocation; on Maven
  `<namedTestsHint>` or `-Dyoriwake.namedTestsHint=false`) turns it off.

## After a run with failing tests

After every run that executed, recording or selecting, `last-run.json` in the map directory's `raw/` says
which tests failed, which changed classes each ran, how each ended when the map was recorded, and
whether the list may miss a failure. It is written on Gradle and Maven, whether or not the build
fails, for a script or a report to read; nothing yoriwake decides depends on it. A build in which
the task did not execute leaves the last one, and the next run that executes replaces it. A task or
execution yoriwake declined writes none and removes the last one. Under `-Pyoriwake.disabled`, or `-Dyoriwake.enabled=false` on
Maven, nothing touches the file, so it still describes an older run.

A test JVM that dies before yoriwake's agent starts in it, as for want of memory, writes nothing. The
build tool still fails over it in other words than over failing tests, and the list is then not
complete. In doubt it is not either: with `testFailureIgnore` and a fork time limit both set, Surefire
passes over a test JVM it killed, and every run of that execution says so.

| Field | Meaning |
|---|---|
| `version` | The format of this file, `1`; it changes when a field's meaning changes, not when one is added |
| `task` | The test task's path, or the Maven execution's name |
| `kind` | What the run did: `record`, `select`, `observe` or `complement` |
| `status` | Whether the run verified the change for this task: see [below](#what-a-run-says-of-itself) |
| `commit` | The commit the run started at, or the one checked out as it ended when a run that cannot date the map (`--tests`, `--fail-fast`) did not read it |
| `mapCommit`, `mapDigest` | The map the outcomes and links come from, as the run found it: its `capture-commit` and `map-digest`; null without one |
| `run` | The decision record's `outcome`, `fullRunKind`, `refusalKind`, `declines` and `mode`, each null when it has none |
| `map` | Whether there was a map |
| `changeSet` | Whether this run computed what changed since that map |
| `complete` | Whether every failure is listed |
| `incomplete[]` | Why one may be missing: each reason's `kind`, below, and its `detail` or null |
| `counts` | Tests by their last execution: `executed`, `passed`, `failed`, `aborted`. A failure a retry is not known to have passed counts as `failed`; a test that did not finish is in `executed` alone. `passedOnRetry` counts the entries of `failures` marked so |
| `alsoChangedUnlinked` | The changed files that count for this task and that no test can be linked to by the code it ran, such as a configuration file, or a build file whose dependency change was [narrowed](#dependency-bumps); from the repository's top level |
| `failures[]` | The tests and containers that failed, one entry each, sorted by `id` |

Each failure:

| Field | Meaning |
|---|---|
| `id` | The JUnit Platform's unique id, as in the map, or `[engine:junit4]/[class:...]/[method:...]` and `[engine:testng]/...` off the Platform. There it holds the name a parameterized JUnit 4 test gives each run, as the build's own report does |
| `type` | `test`, or `container` for a class or set-up that failed as a whole: for plain JUnit 4 and TestNG the class or suite whose `@BeforeClass`, `@AfterMethod` or the like failed, or that could not be initialized |
| `outcome` | `FAILED`, or `DID_NOT_FINISH` for what was running when its test JVM ended |
| `passedOnRetry` | Whether a retry of this run passed it. Said only where the build retries (test-retry, Develocity's retry or Gradle 9.10's own on Gradle, `rerunFailingTestsCount` on Maven) and the pass is certainly a later round's, or where TestNG's own retry analyzer passed it. For plain JUnit 4 and TestNG, where several runs share an id, that takes more: see [Plain JUnit 4 and TestNG](#failures-of-plain-junit-4-and-testng). None is marked where the build fails over such a pass (`failOnPassedAfterRetry`, `failOnFlakeCount`), or when the task failed and every failure would be |
| `throwable` | The class of what it failed with, or null. Never its message, which can hold a secret |
| `inMap` | Whether the map knows it. A new invocation of a parameterized test or a factory counts as known when the test is; null when the map could not be read |
| `outcomeAtCapture` | How it ended when the map was recorded: `SUCCESSFUL`, `FLAKY`, `FAILED`, `SKIPPED` or another status, null when the map does not say. For a container, the best among its tests |
| `link` | What it has to do with the change, below |
| `linkUnjudged` | Why something else in the change may reach it that `link` cannot show, below; null when every change that counts for this task was judged, but for the files in `alsoChangedUnlinked` |
| `changedClasses[]` | The changed classes it ran: `name`, and `file`, the one changed file the class came from, from the repository's top level. Null when the class is in the change for another reason, such as an inlined body, or came from more than one. The first 50 by name |
| `changedClassCount` | How many there are |
| `classChangedClasses[]`, `classChangedClassCount` | The same for every test of its outermost class, itself included |
| `rules` | The [rules](contract.md#decision-rules) that select it for this change |

`link` is the first of these that holds:

- `not-in-map`: the map does not know the test, or there is none.
- `no-change-set`: the run computed no change: a recording run, or one refused before it could.
- `coverage`: it ran a changed class.
- `class`: another test of its class ran one.
- `declares`: a test of its class declares a dependency on a changed file.
- `shared-jvm`: it ran in the same test JVM after something changed was first loaded or read.
- `none`: none of these. The test may be flaky, or depend on the change in a way coverage cannot
  show; see `alsoChangedUnlinked`.

In place of `declares`, `shared-jvm` or `none`, a run that was refused while it computed the change, or
in which a dependency or a classpath file moved that no list holds, says `unknown`, since one of them
may hold and not show. In place of `none`, so does one that runs everything because the map cannot say
which tests a changed class reaches. So does a failure whose id names no class, as
an engine's or a Cucumber scenario's, and every failure when the map could not be read.

`linkUnjudged` stands beside any `link`, so a test that ran a changed class can still be reached by a
change nobody could judge. Take `none` and `shared-jvm` as "no link found" only where it is null, and
beside the files in `alsoChangedUnlinked`, which it does not count. It is the first of these that holds:

- `no-map`, `not-in-map`: there is no map, or it does not know the test.
- `map-unreadable`: the map could not be read.
- `no-change-set`: the run computed no change.
- `no-class-in-id`: the failure's id names no class.
- `rules-not-computed`: what the change reaches could not be worked out.
- `change-incomplete`: the run was refused while it computed the change, or a dependency or a classpath
  file moved that no list holds.
- `class-not-named`: a changed class reaches it, and which one could not be told.
- `changed-class-not-recorded`: the map cannot say which tests one of the changed classes reaches.
- `change-set-empty`: no change that counts for this task was found, which cannot be told from one that
  was missed.
- `declarations-not-read`: what a test of its class, or the build for it, [declares that it depends
  on](#what-coverage-does-not-record) was not held against the change: the run was refused, one of
  them always runs, the class is a parameterized class in a JUnit Platform `@Suite`, which hides its
  tests' tags, or the test JVM left no decision record. On plain JUnit 4 and
  TestNG only the build declares it, and a run that was not refused holds it against the change. A test
  no entry on a changed file names still says this where one may name a JUnit 4 suite that runs it: an
  entry that names no test, or one with a wildcard.

`complete` is false for any of these:

| `kind` | Meaning |
|---|---|
| `jvm-did-not-finish` | A test JVM ended within its tests, or before it was handed any. What it was running is listed |
| `stopped-early` | The build stops after a number of failures (`--fail-fast`, `skipAfterFailureCount`) and did. A test that was cut off or refused for it is not listed |
| `reported-class-missing` | The build tool's own XML report names a failed class that no listed failure does, or, for plain JUnit 4 and TestNG, more failed tests of a class than the test JVMs saw, as when a runner itself throws: the class is the `detail`, null when the report gives a display name instead |
| `task-failed` | The build tool reports a failure the listed ones do not explain: a test process that could not start or crashed, a failed build step of the task, an isolated part of a budgeted recording that never ran, no failure listed at all, or only ones a retry passed. Also when it cannot tell. The `detail` says which tool |
| `runner-not-journaled` | Tests ran, or may have run, on a runner the test JVM could not listen to, such as JUnit 3's own; or on plain JUnit 4 or TestNG with the build's XML report off, which alone shows a class the build could not load. The `detail` names the runner |
| `develocity` | Develocity ran or chose the tests |
| `source-not-compiled` | On Gradle, a selecting run's tests ran on the classes of an earlier version of a changed source, the `detail`: nothing [compiled it](#when-gradle-misses-an-edit) |
| `journal-unreadable` | What a test JVM wrote could not be read whole, or is an earlier run's or another build's |

### What a run says of itself

Gradle and Maven print `BUILD SUCCESSFUL` or `BUILD SUCCESS` for a run of three tests as for one of all. `status` says which it was, so
that nobody, and no coding agent, takes a run of some tests for one of all the change needs:

| Field | Meaning |
|---|---|
| `kind` | The first below that holds |
| `bypass` | The mode that left out tests the safe rule runs (`optimistic`), else null |
| `filter` | What narrowed this one run, such as `--tests [*FooTest]`, else null |
| `notRun` | `count` and `byReason`: the tests left out as `no-change-reaches`, as `loosened` by the mode, or as `already-ran-at-commit` in a complement run. `notExecuted` counts apart the selected tests that never started: disabled, never reached, or under a set-up that failed; null where a filter, of the run or of the build, drops tests too. All null where the decision record may lack a test JVM, off the JUnit Platform, and under `narrowPlainRunners`, which leaves out whole classes |
| `taskPassed` | True only for a `safe-selection` or `full-run` whose task succeeded, with no failure but those a retry passed, none that may be missing (`complete`), and no other build running the task meanwhile |
| `statement` | All of it in one line to pass on. It holds counts, the names of kinds and the filter as it was given, never a test's id or output |

| `kind` | Meaning |
|---|---|
| `filtered` | Tests were named or left out for this run: `--tests`, patterns an IDE adds, `-Dtest`, `-Dit.test`, `-Dgroups` or another filter of Surefire's or Failsafe's given on Maven's command line, in `.mvn/maven.config` or by a profile of `settings.xml`, by the plugin's property or by one the POM puts into its filter, `runLastFailed`, a dry run, Develocity running or choosing the tests, a budgeted recording whose isolated task `-x` excludes, or a filter that cannot be read. One the build script or the POM sets is the task as the build defines it, and is not counted, even where a `-P` property or a Maven profile of this run switches it on; nor is one an init script sets before the build script is done |
| `full-run` | It left nothing out: a recording or observing run, or a selecting or complement run that ran everything |
| `bypass` | It selected in [optimistic mode](#optimistic-mode) |
| `complement` | It [left out what a selecting run had run](#running-what-a-selection-skipped); the two together cover the task |
| `safe-selection` | Any other selecting run |

It speaks for one test task and the code its run was started on: not for the build's other tasks, nor for an
edit made during the run or since. A test disabled or deleted in the change is not run and does not make
`taskPassed` false, nor does one that an assumption ends, which `statement` counts; what a test engine
skips by itself, as Cucumber does by its own tag filter, is not told from it. A selecting
or complement run that is `filtered`, `bypass` or `complement` prints the statement too. `query.json` has a
`status` with `kind`, `bypass`, `filter` and `statement` alone, where `not-selectable` is a task yoriwake declines;
its statement begins `Nothing has run yet.`

### Failures of plain JUnit 4 and TestNG

They are listed whether or not `narrowPlainRunners` is on. What differs from the JUnit Platform:

- Every row of a TestNG data provider shares one id, and so do a JUnit 4 class run by itself and in a
  suite. One failing run lists the id. A test that failed within its `successPercentage` is no failure.
- On Gradle `passedOnRetry` is said of a test that a later round passed only where the build surely
  retries every failure: not where a retry `filter` is set, once `maxFailures` was reached, or where
  two of test-retry, Develocity and Gradle itself retry. On Maven it is said
  of a JUnit 4 method that Surefire repeated before another class ran, never of a class, nor of TestNG,
  which Surefire does not repeat. In doubt the test is listed as failed.
- A suite's own failure is listed under the suite's class, which the map does not know: `not-in-map`.
  So is a new row of a parameterized JUnit 4 test.
- A run of JUnit 4 or TestNG that a test starts on another thread than its own cannot be told from the
  task's: its failures are listed too.

## Test suite survey

`./gradlew yoriwakeSurveyTest` (`mvn yoriwake:survey`) lists, from the recorded map, where a suite has
room to tidy up. It runs no test, and nothing yoriwake decides depends on it. It writes
`build/reports/yoriwake/survey/test.md`, named for the test task, and the same as `.json`; on Maven
`target/reports/yoriwake/survey/<execution id>.md` in each module, the id preceded by `surefire-` or
`failsafe-` where both plugins have an execution of that name. `-Dyoriwake.execution=<id>` picks one
execution. The Markdown holds the first 20 rows of each list, or as many as `--top=<n>`
(`-Dyoriwake.top=<n>`) says; the JSON holds them all, with `status` `ok`, or the reason there is
nothing to list.

| List | Holds | What it cannot see |
|---|---|---|
| Tests with no class of their own | The tests each class of which another test, or another test class's set-up, also ran | Lines, branches, inputs and assertions: two tests of one class can check different things |
| Tests with no coverage recorded | The tests with a record that names no class of the build; every selecting run runs them | Why: often a child process, a class loader of the test framework's own, or a skipped test |
| Slowest tests behind each class | For each class two or more tests ran, the three slowest and the fastest | How much of a test's time went into that class |
| Classes one test ran | The classes that one test, or one test class's set-up, ran | A test that relies on work done once per JVM, which is credited to the test that came first |
| Classes only slow tests ran | The classes whose every test takes longer than nine tenths of the suite's | Classes run by a test whose duration is not known; they are counted |

- **Coverage is per class.** A nested, inner or lambda class counts as the class it is in. The test
  classes themselves, what the module's test output directory holds, and classes a mocking library
  generated are left out. Helper classes of another module, such as test fixtures, are listed; so are
  the module's own while its tests are not compiled, and the report says so.
- **A test is a method:** the invocations of a parameterized test, a factory or a class template count
  as one, their durations added up. Spock's ids name a feature by its place in the specification, such
  as `$spock_feature_0_1`, and its time holds its iterations'. The rows of a TestNG data provider share
  one name, so their duration is the longest row's; the report says how many tests that is.
- **A test class's set-up**, which holds what runs between two tests, such as `@BeforeAll` and the
  construction of the test class, goes with that class's tests: it neither makes their classes shared
  nor takes them for its own. What ran between two test classes may be the set-up of either: a class
  only that keeps from one list or the other is in none, and is counted. JUnit 4 classes on the vintage
  engine, Kotest and Cucumber have no set-up the map can name a class for; `also-outside-tests` marks a
  class that ran there too.
- **`first-in-its-jvm`** marks a class that was first loaded or read, in its test JVM, while its one
  test ran. What ran of it may then be a static initializer or a context built once, on which other
  tests rely without showing. On a map whose test classes shared JVMs the whole list is open to that;
  [recording each class in its own JVM](#recording-each-test-class-in-its-own-jvm) tells them apart.
- **Tests with no coverage recorded** may run any class, so the last two lists say how many there are.
- **The map is as old as its recording.** A test that no longer exists still counts as one that ran a
  class, so a class shown with two may have one left.

## Slowest and failed tests

`./gradlew yoriwakeRankTest` (`mvn yoriwake:rank`) writes `build/reports/yoriwake/rank/test.md` and
`.json`, named and limited as the [survey](#test-suite-survey) is:

- **Slowest tests**, each invocation of a parameterized test for itself (a Spock feature as a whole),
  and **slowest test classes** by the sum of their tests. The durations are the map's: one per test, taken inside the instrumented
  test JVM when it was recorded. They leave out the set-up of the test class, JVM start and test
  discovery, and a sum over a class can span test JVMs that ran side by side. Read them as a ranking,
  not as what the suite takes or what a faster test would save. A test without a duration is counted
  and not ranked. A class whose time goes into its set-up, such as a Spring context, ranks too low.
  Where the map is one recording's, the report puts beside the sum how long that recording's test JVMs
  ran.
- **Tests that failed**: those in the last run's [`last-run.json`](#after-a-run-with-failing-tests),
  set-ups included, and those the map holds as failed or flaky. A failure stands in the map until a
  recording sees the test pass. Only each test's latest outcome is read, no earlier run, so the list
  does not say how often one failed, and its order is by where the failure stands, then by name. A
  last run that is not known, or whose list may lack a failure, is said to be so.

## Changed code no recorded test executes

Which lines a change adds that no test runs, and which tests run the classes it touches, as the maps
recorded it. While you still write the change, [`yoriwakeRelated`](#changed-code-in-the-list) names the classes. It runs no test, no run selects by it, and it is worth having where every test always
runs:

```bash
./gradlew test                                                # records
./gradlew yoriwakeChangedCoverage -Pyoriwake.base=origin/main # reports
mvn verify && mvn yoriwake:changed-coverage -Dyoriwake.base=origin/main
```

The change is what the merge base of `HEAD` and the base does not hold, uncommitted and untracked
files included; of a moved file, what was edited. Without `yoriwake.base`, the default branch is the
base, as on a selecting run. The
report covers the whole build, one section per module (a Gradle project), as a test of any module may run a
class of any other. It goes to `build/reports/yoriwake/` of the root project
(`target/reports/yoriwake/` on Maven), or where `--output-dir <dir>`
(`-Dyoriwake.changedCoverage.outputDir=<dir>`) says, as `changed-coverage.md` for a person or a pull request and
`changed-coverage.json` for a tool. The Gradle task compiles what the test tasks run; the Maven goal
compiles nothing, so call it after `verify`.
[yoriwake-action](https://github.com/zeuspizza/yoriwake-action) puts the report in the job summary and,
when asked, in a comment on the pull request.

Only lines that hold code in the compiled classes count: no comment, blank line, import or test source.
Each has one state:

| `state` | The line |
|---|---|
| `executed` | A recorded test runs it. |
| `not-executed` | Its class ran, and this line did not. |
| `method-not-entered` | The class changed since the recording, and no recorded test ran the method then. |
| `class-not-executed` | No recorded test ran any of the class. |
| `unjudged` | The maps cannot tell, for the `reason` beside it. |

`atHead` is true where the recording is of the checked-out commit, with no source edited since, and ran
the very class that is compiled now. Everything else is dated by the commit the map was recorded at: it
was so before the change. A pull request whose run selected records nothing, so its report speaks of the
default branch's recording. For an answer line by line, record the change itself: with
[`observe`](#observing-before-you-select), or a run without `yoriwake.select`. A test task Gradle takes
from its build cache, or finds up to date, records nothing either.

A line is called unexecuted only when nothing speaks against it. Otherwise it is `unjudged`:

| `reason` | Why |
|---|---|
| `map-unverified` | With [`yoriwake.trustedMaps`](#who-can-write-the-map-you-restore), a map the list does not name as it is, and which this checkout did not record. |
| `no-map`, `map-age-unknown`, `no-line-table` | A test task of the build has no map, one without a capture commit, or one recorded before 0.15.0. Its tests may run the line. |
| `tests-changed` | A test source changed since the recording. |
| `tests-filtered` | The build leaves tests out by a filter or by their class files; they may run elsewhere. |
| `integration-tests` | Failsafe's tests commonly drive an application in another process. |
| `unobserved-jvm` | A test started a process, or a library that runs builds in a JVM of its own is on the test classpath. |
| `records-without-coverage` | A test ran code the map cannot name. |
| `class-loaded` | A test loaded or read the class, and nothing shows whether it ran any of it. |
| `may-have-thrown` | An exception may have left the line, or one right after it: from a call, a division, an array, a cast, a null. JaCoCo notes code as run where control leaves it at its end, so a line left that way looks like one nothing reached. |
| `outside-scope` | The recording did not watch the class. |
| `class-not-matched` | The compiled class is not the one the tests ran: another variant's, or rewritten by another agent. |
| `method-entered` | The method changed, and a recorded test ran it before. |
| `new-since-recording`, `generated-method` | The recording knows no such class or method, or it is a lambda, whose name moves with the code. |
| `inlined` | A Kotlin `inline` function runs where it is called, not where it is declared. |

**Test tasks that never run here.** A build with a test task this checkout does not record calls no
line unexecuted. Name the tasks to judge by, and the report takes them for all there is, their filters
included: `--test-task test`, repeatable, by name or path; on Maven
`-Dyoriwake.changedCoverage.executions=default-test`, comma-separated, each an execution id or
`<artifactId>:<id>`.

**The recorded tests of a class.** For each changed class some recorded test executes, the report lists
those tests, per test task, 20 at most (`--reaching-cap <n>`,
`-Dyoriwake.changedCoverage.reachingCap=<n>`), and how many there are. They executed the class at the
commit the heading names, not necessarily the lines that changed. A test whose source the change edits
or deletes is marked so. One the change adds is in no earlier map, which the report says.

**`changed-coverage.json`** holds, beside `schemaVersion` and `pluginVersion`:

| Field | Meaning |
|---|---|
| `status`, `reason` | `judged`; `not-judged` when no test task has a map to judge by or git gives no base; `failed` when the report itself could not be made. The last two never fail the build, and `reason` says why. |
| `commit`, `base` | The checked-out commit, and the merge base it was compared with. |
| `testTasks` | Each `task` judged by: the commit its map was `recordedAt`, whether that is `atHead`, and the `problem` that keeps it from calling a line unexecuted, as a reason above, or null. |
| `addedTests` | The test files the change adds. |
| `modules` | Per `module`: the count of `lines` by state, the `gate` (null without a limit) and its changed `files`. |
| `files` | Per `path`: whether a `compiled` class of it was found; its `claims`, each a `state`, `reason`, `atHead`, the `lines` (`3-5,9`) and `methods`; and its `classes`, each with the `reachingTests` per `task`: their `count` and the first `tests`, by `id` and what the change did to them (`changed`). |

### Failing a build

`maxUncoveredChangedLines = 0` in the extension, or `-Pyoriwake.maxUncoveredChangedLines=0` for one
invocation (on Maven `<maxUncoveredChangedLines>` or `-Dyoriwake.maxUncoveredChangedLines`), fails
the report when a module has more such lines than that. Off by default, per module, and the flag, which
holds for every module, wins.

It counts only `not-executed`, `method-not-entered` and `class-not-executed` lines with `atHead` true:
what a recording of this commit shows. Each module's `gate` in the JSON has a `verdict`, `passed`,
`failed` or `not-evaluated`, with the lines `counted` and `notCounted`. `not-evaluated` never fails the
build: no changed line could be judged at this commit, as after a selecting run, without a map, or when
git cannot find the merge base. So a gate needs a run that records the change first.

Code that runs only after the last test, as in a shutdown hook, is recorded nowhere, and its lines read
as not executed.

## Mutation testing with PIT

[PIT](https://pitest.org) changes the code under test and checks that a test fails. It first runs every
test class once, to learn which test covers which line. With yoriwake's answer it mutates only the
classes the change touches, and covers them with only the tests that can reach them. Each mutant gets
the status, and the killing tests, that the same PIT run over every test gives it, with
[two exceptions](#what-the-pit-result-rests-on).

On Gradle, beside the plugin `info.solidsoft.pitest`:

```kotlin
plugins {
    java
    jacoco
    id("io.github.zeuspizza.yoriwake") version "VERSION"
    id("info.solidsoft.pitest") version "1.19.0"
    id("io.github.zeuspizza.yoriwake-pitest") version "VERSION"
}
```

```bash
./gradlew test                                  # records the map, once
./gradlew pitest -Pyoriwake.base=origin/main    # mutates what the branch changed
```

On Maven, as a dependency of PIT's plugin, where its JUnit 5 plugin already is:

```xml
<plugin>
  <groupId>org.pitest</groupId>
  <artifactId>pitest-maven</artifactId>
  <version>1.31.1</version>
  <dependencies>
    <dependency>
      <groupId>org.pitest</groupId>
      <artifactId>pitest-junit5-plugin</artifactId>
      <version>1.2.3</version>
    </dependency>
    <dependency>
      <groupId>io.github.zeuspizza</groupId>
      <artifactId>yoriwake-pitest</artifactId>
      <version>VERSION</version>
    </dependency>
  </dependencies>
</plugin>
```

```bash
mvn verify
mvn package -Dmaven.test.skip.exec=true org.pitest:pitest-maven:mutationCoverage -Dyoriwake.base=origin/main
```

`-DskipTests` would skip PIT too. In a build of one module, `test-compile` does in place of `package`.

Tested with PIT 1.15.0 and 1.31.1, and the Gradle plugin of PIT at 1.15.0 and 1.19.0. Your `targetClasses`, `targetTests`,
exclusions, mutators, thresholds and PIT plugins all still hold: yoriwake only takes classes away. The
change is a selecting run's: everything since [the base](#giving-selection-a-base), by default the
default branch, uncommitted edits included. When it touches no class PIT mutates, PIT mutates
nothing and passes, also under `failWhenNoMutations`. A threshold then judges the changed classes alone,
and the report is not the whole project's score.

### When PIT runs as configured

PIT's log says, in one line that starts with `[yoriwake]`, what was narrowed or why nothing was. PIT
runs over every class and test you configured when:

- a selecting run would run every test, as for a build file, without a map, or for a test task that
  yoriwake [does not select for](#when-it-refuses-to-select);
- the build sets `narrowLineOnlyChanges` or `mode=optimistic`, under which a test that reaches a changed
  class can be left out;
- a test may be pinned by the tag `yoriwake-always-run`, or the query could not look for it; a pin by
  `alwaysRun` is fine;
- PIT mutates classes of another module as well (`additionalMutableCodePaths`, or `crossModule` on Maven);
- PIT takes its tests from another source set than `test`;
- the query did not run in this build: with `-x yoriwakeQueryTest`, or on Maven where PIT's goal runs without
  `test-compile`.

To run PIT without yoriwake, turn its feature off: `features = listOf("-yoriwake")` in `pitest { }`, or
`<features><feature>-yoriwake</feature></features>` in the configuration of PIT's Maven plugin.

### What the PIT result rests on

A mutant changes one class. PIT runs every test the map saw execute that class, every test that ran after the
class was first used in its JVM, and every test class that is not in the map or declares a test the map does
not hold, such as one the `test` task leaves out by its tag. Any other test did not reach the class when it
was recorded. PIT then measures its own coverage and picks each mutant's tests from that, as always.

**One exception: tests that depend on each other's order.** When one test leaves a static value behind
that makes a later one take another path, what the later one covers depends on which tests ran
before it in PIT's own JVM. PIT over every test has the same dependence, on its own order. With fewer
tests the order differs, so such a mutant can get another status.

**The other: tests that run differently under PIT.** The map says what a test reached in the `test` task. PIT
starts JVMs of its own, without that task's system properties, environment variables and JVM arguments unless you give PIT the
same (`jvmArgs`). A test that takes another path for it can reach a class under PIT that it never
reached in the task, and a narrowed run does not know that.

## What selection left out

`./gradlew yoriwakeSavingsTest` (`mvn yoriwake:savings`) reports what the selecting runs of a task left
out, from what yoriwake kept of each run. It runs no test, and nothing yoriwake decides depends on it.
It writes `build/reports/yoriwake/savings/test.md`, named for the test task, and the same as `.json`; on
Maven `target/reports/yoriwake/savings/<execution id>.md` in each module, the id preceded by `surefire-`
or `failsafe-` where both plugins have an execution of that name. `-Dyoriwake.execution=<id>` picks one
execution. It looks 30 days back, or as many as `--days=<n>` (`-Dyoriwake.days`) says.
A selecting run under the safe rule prints the time of the tests it left out itself, estimated in the same way, where [all of
them are known](#what-it-prints), and names this report.

| Section | Holds | What it cannot say |
|---|---|---|
| Failures in tests selection had left out | Each test a selecting run left out and another run at the same state saw fail; never cut | Whether selection is at fault: a flaky test, which is marked where a run or a retry saw it pass there, or one that already failed before the change, looks the same |
| Failures whose cause is not known | The first failure of a left-out test at another commit, on a changed tree, or on another system, Java version or configuration; 50 in the Markdown | Whether selection, a later change or the machine is the reason |
| Runs | Runs by kind, and why a run asked to select ran every test | Runs yoriwake had no part in |
| Tests left out | How many tests selecting runs left out, and an estimate of their test time | How much sooner a build ended |

- **The same state** is a [complement run](#running-what-a-selection-skipped) that completed that very
  selecting run, or any run that started from the same commit on a clean tree, on the same system and
  Java version. A file git ignores leaves a tree clean. The second compares neither class path nor the task's configuration, and the report says so.
- **"None found"** stands beside how many selecting runs were looked at and how many of their left-out
  tests ran again. A run in which a failure may be missing, such as one whose test JVM died, checks nothing.
  A complement run in the pull request's pipeline checks each selecting run; without one the
  answer is mostly "not known".
- **The time** is the sum of the durations the map holds now for the tests left out, as if each selecting
  run had run every test. They were measured while recording, tests that run at once are added up, and
  the start of a test JVM, a class's set-up and compiling are not in them, so the build may have gained
  more or less. Tests that another run ran at the same state are not in the sum. What yoriwake's own work
  took is not subtracted.
- **Only the safe rule's runs count.** Runs in [optimistic mode](#optimistic-mode), of tests named for that
  run, or that left out whole JUnit 4 classes (`narrowPlainRunners`) are counted as runs, and in no figure.
- **What is kept:** one small compressed file per run of the task, with the commit, the kind of run and the
  names of the tests it left out, ran and saw fail. It lies beside the maps, in `.gradle/yoriwake-runs/`
  (Maven: `.yoriwake/yoriwake-runs/`), for 90 days, at most 1,000 runs and 50 MB a task, the oldest deleted
  first. Deleting the directory costs only the report.

**On CI** each job starts without the runs of the others. Upload them, and hand the report what you
download; it reads every run of the task below the directory, each once:

```yaml
      - if: ${{ !cancelled() }}
        uses: actions/upload-artifact@v4
        with:
          name: yoriwake-runs-${{ github.job }}-${{ strategy.job-index }}-${{ github.run_attempt }}
          path: .gradle/yoriwake-runs
          include-hidden-files: true
```

```bash
gh run download "$RUN_ID" --pattern 'yoriwake-runs-*' --dir .gradle/ci-runs   # once per workflow run
./gradlew yoriwakeSavingsTest --runs=.gradle/ci-runs                          # -Dyoriwake.runs=... on Maven
```

Runs of other checkouts are compared at one commit only: their order says nothing of which change came
first. The time needs a map in the checkout that reports.

## Build file edits

A changed build file is judged by what it does to the test task. Every capture records what the
test task runs its tests with apart from its classpath and its test classes: on Gradle, the Gradle
version, the task's input properties, its working directory, `failFast`, include and exclude
patterns, test framework, a task type that overrides a method of `Test`, under
[`doFirstEnvironmentStrict`](#closing-the-known-gaps) its listeners, `forkEvery` and `maxParallelForks` (as the build sets them, before an
isolated capture raises them), its JVM arguments and system properties, the files it declares
as inputs, its environment where it differs from the daemon's, and what the tasks it depends on
write off its classpath; on Maven, the Maven and Surefire or Failsafe versions, the execution's
configuration as the POM sets it, its plugin dependencies, the properties Surefire reads by name,
the resolved `argLine`, and each plugin execution of the module that ran before it in the default
lifecycle: its version, plugin dependencies and configuration (JaCoCo's left out), expressions
resolved against the properties set before any plugin ran. A value that differs on every build, such as
`${maven.build.timestamp}` in a jar manifest, makes every POM edit run the tests of the executions
after it.
The versions are kept as they are, every other value as a digest salted per map, or for a secret as
[Secrets in a map](#secrets-in-a-map) says. System properties
are in this record as well as the [environment fingerprint](#the-environment-fingerprint), those
`systemPropertyIgnore` leaves out included: a build edit that changes one gives
`build-edit-inputs-changed`. The variables `environmentInclude` lists are the fingerprint's alone.
On Gradle the JDK the tests run on is in this record too, by its files (their content, and whether
each may be run) and not by where it is installed: the same JDK unpacked under another path matches,
one with a file changed, such as a rebuild of the same release, does not. Not compared: the content
of the class-data archives `java -Xshare:dump` writes, the empty markers Gradle and `java.util.prefs`
leave in a JDK, and when a certificate was imported into its JKS trust store (`cacerts`, opened with
the stock password). A test whose result depends on the JDK's path, not its files, is not run for a
build edit that only moves it. A JDK with no `release` file (some Java 8 ones), or with a file that
cannot be read, is compared by its path.
Left out, as yoriwake's own: its properties and agent, JaCoCo's agent options, a selecting run's
relaxed empty-run checks, and `forkEvery` and `maxParallelForks`, which an isolated capture sets.

A selecting run whose changed paths include a module's build script or its own `gradle.properties`
(the tested module's, the root's or another module's, when it is still a change after the rules
above), the root's settings script, `gradle.properties` or version catalog under `gradle/`, or, on
Maven, the tested module's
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

An accepted edit that changes the project's version renames your own jars on the test classpath
(`core-1.2.jar` to `core-1.3.jar`). A jar under a module's build directory whose name changed only
in its version, in the same directory, with no other jar there renamed alike, keeps its place:
each of its entries is compared with the recorded jar's entry of the same path inside it, as
[generated files](#generated-files-on-the-test-classpath) are, so only the tests that read an entry whose
content changed run. An entry new to it or gone from it, a manifest attribute the class loader keeps
(an `Implementation-Version` stamped from the version), or a jar that moved in the classpath order
still runs everything. A test that reads its own jar's file name, such as a version parsed from a
code source location, is not seen: the name is in no record. A version computed from git renames
the jar with no build file changed, and still runs everything.

Otherwise every test runs, naming why:

- A component differs (`build-edit-inputs-changed`); the console names it, never its value.
- The test task runs an action of the build's or a plugin's, whose code no record shows
  (`build-edit-task-actions`): anything but Gradle's own test execution, yoriwake's actions, the
  two actions of the `org.gradle.test-retry` plugin, the six the Develocity plugin adds to every
  test task (its built-in test retry, Test Distribution, Predictive Test Selection and build scan;
  checked with the Develocity plugin 4.0.2 to 4.6.1, and a later version that renames them runs
  every test), the one the `org.graalvm.buildtools.native` plugin adds to clean its test-id
  directory (checked with 0.9.2 to 1.1.21; its native-image agent adds others, which run every test:
  releases 0.9.12 to 1.1.3 add them with the agent off too) and the one action JaCoCo adds. An action
  added without a name is called `Execute doFirst {} action` (or `doLast {}`) by Gradle, so the console
  and the record add what it came from, as far as Gradle tells it: `from build file 'app/build.gradle'`,
  `from script '<file>'` or `from plugin '<id>'` for a Groovy closure, a script outside the build by its
  file's name alone, else `from class <name>`, the class that holds its code (`Build_gradle` is
  a `build.gradle.kts`, of any module). So does a
  task the test task depends on that runs actions but declares no outputs: nothing shows what it
  writes.
- The test task's type is not Gradle's and overrides a method of `Test`, such as `executeTests` or
  `getEnvironment` (`build-edit-task-actions` too, as `Execute executeTests of the task type <type>, which
  overrides <method>`): it can hand its tests anything its inputs or its code hold, which no record shows. Set
  what the tests need on the task, or in a `jvmArgumentProviders` entry, instead. A type that overrides nothing
  is judged as a plain `Test`. So are three whose code was read and hands over only what the task's inputs show:
  Android's `AndroidUnitTest` (7.4.2 to 9.5.2), Kotlin's `KotlinJvmTest` (1.9.22 to 2.4.21) and the IntelliJ
  Platform's `TestIdeTask` (2.17.0); of Android's, the order of its native library directories
  (`java.library.path`) and one outside the root are not compared. Another version
  counts as read while it overrides the same methods, and runs every test once it overrides one more.
- What a task the test task depends on wrote off its classpath differs
  (`build-edit-dependency-outputs`), or what a task behind that one wrote, however many stand between. Of
  the tasks behind it these are not compared, nor what only they depend on: one that writes the classpath,
  compiles, copies a module's resources, or makes a jar or Javadoc, and all of Kotlin's and Android's, as
  what they make goes on into the classpath or the next task's output. Nor is a task there that declares no
  outputs, or a `node_modules`. So a test that only lists the folder of such a file, asks its size, or reads it
  outside the project is not seen: let the test task depend on the task that writes it. Above 200 files in
  these directories together the console names the directory (`out:build/web/**`), not the file.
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
entry found or read in it), and where that was outside every test, the tests of the class before it,
whose teardown may have reached it. A directory whose entry names the new version changed also runs every
test that ran at or after its JVM first looked there for a name no jar held: a probe for an optional
class, a scan for a service file, `getResource("templates/")` where the new version's jar gains an
entry for that directory. Each test so selected names the rule `shares-jvm-changed-jar` in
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
- Only where the tests run on the module path (`dependency-added`): a bumped library whose module
  descriptor declares something else, its version aside; one that gains a package, for some JDK where
  the jar holds files for several, which for a library with a descriptor is a directory holding any
  file and for one without a directory holding classes; and a library that is gone. The JDK settles
  these before any test runs, so no recorded lookup shows them. A library without a descriptor counts
  by its module name and its `META-INF/services` files.
  - Tests count as on the module path when their classes declare a module (a `module-info.java`; on
    Maven the main classes' or, for Failsafe, the module's jar's too), unless `inferModulePath` or
    `useModulePath` is off. On Gradle a library that names its module neither in a descriptor nor in
    its manifest stays on the class path then, and its bumps narrow as anywhere else. Gradle before 9.5
    finds a manifest only at the start of the jar, so one that moves to or from there in a library that
    names its module runs every test.
  - They also count when the test JVM's arguments, `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` or
    `_JAVA_OPTIONS` hold `--module-path`, `-p`, `--upgrade-module-path` or a file of further options,
    and on Gradle when the test task has an action of the build's, which may add one.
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
class arrived in that JVM. Where that was first outside every test, the tests of the class before it
run too, whose teardown it may have been. Each test so selected names the rule `shares-jvm-lines-observed` in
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
  directory below the reactor root that holds a `pom.xml` and is no module of the reactor. Git
  lists a changed submodule as its directory, not saying which of its files changed, so it stays
  when it is or holds a project of the build or, as checked out now, any of these files, or when it
  cannot be read through (as `source-set`, when it is or holds a source directory; under a default
  entry, any `src` directory);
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
- `read-at-capture`: a file [`testWrittenPathsUnread`](#files-the-tests-write-and-never-read) would
  leave out, when a test JVM read it while the map was recorded, or a new or
  deleted file [`looseSourcesUnread`](#source-files-in-no-source-set) would, when one listed a directory
  above it;
- `named-in-build`: a file [`looseSourcesUnread`](#source-files-in-no-source-set) would leave out,
  when a build script, `gradle.properties` or a POM names it or a directory above it, or when they
  could not all be read;
- `git-quoted`: a path git printed in quotes, as it does a name with bytes it escapes, which no
  rule above can be judged on.

A dependency the build resolves to another jar runs every test whatever changed it, a declared
path included, such as a `versions.properties` the build script reads its versions from
(`dependencies-changed`).

A path left out is still a changed path a test may read, and the map says so where it can: a test
JVM that read the path at capture, a directory above it, a file below it (through a link to a
directory), or every file (from a child process or an unreviewed native library on), runs every
test from that read on, and the tests of the class before a first read outside every test
(`shares-jvm-ignored-path`), and the
console says the path was read despite its entry. Where the project's file system ignores letter
case, as on macOS and Windows, a read of `Notes.md` counts as one of `notes.md`, also when
the file was missing at the time; entries still match in the case git reports. A changed source file left out runs
every test of a test JVM whose record does not include the source files it opened, which a map recorded before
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
a compiled class of the task names `npm`, `npx`, `yarn` or `pnpm` (see the protections above). A
name in an annotation counts too, such as an `npm install` example in a main class's documentation
annotation: where no test starts a Node tool, `pathIgnore.add("ui/")` declares the project unread.

A default entry has every protection above and the same read check, and two rules a declared entry
does not, since nobody vouched for it:

- `no-read-evidence`: every path a default matches stays in the change set unless the map recorded
  the reads of every test JVM. A declared entry is left as made instead.
- `task-input`: every path a default matches stays when the test task declares an input file of
  its own under the root project's directory, beyond its runtime classpath and test classes, such
  as `inputs.dir("docs")` or a file another task writes for the test to read. A stock `Test` task,
  JaCoCo's included, declares none. The agent jars Kover and yoriwake put in the build directory
  ([the bundled JaCoCo](#new-jdks)) do not count.

The console and `decisions.tsv` name a default entry `default:docs/`. The defaults
leave the same tests exposed as a declaration does: one that only asks whether a README exists,
or that receives a `docs/` file through a container, a server or the build without the test task
declaring it, is skipped when only that file changed, as is one that runs `node` on an unchanged
script in a Node project that then reads the changed file. `pathIgnoreNodeStrict = true` (on Maven,
`<pathIgnoreNodeStrict>`) closes that gap: a Node project's files then also stay whenever a
compiled class of the task names `node`, which, being part of names such as `nodes` and `nodeId`,
keeps most such projects. Off by default. [`yoriwakeDoctor`](#checking-a-build-before-its-first-run)
names the Node projects and the other builds the defaults leave out where one of these settings
would keep them. To turn them off, the declared entries still applying:

```kotlin
yoriwake {
    pathIgnoreDefaults = false
}
```

### Files the tests write and never read

A log the tests write into the source tree is an untracked file that changes on every run, so it
[runs every test](#files-written-into-the-source-tree) each time. `testWrittenPathsUnread = true` (or
`-Pyoriwake.testWrittenPathsUnread` for one invocation; on Maven `-Dyoriwake.testWrittenPathsUnread` or
`<testWrittenPathsUnread>`) leaves such a file out without naming it in `pathIgnore`:

```kotlin
yoriwake {
    testWrittenPathsUnread = true
}
```

A changed or missing file is left out, as `default:untracked-unread`, when all of these hold:

- git tracks it neither in the index nor at any commit the change is taken against;
- the task's own map saw it: the file was there, or appeared, while the map was recorded. The task
  of a module tested before another module first writes the file sees it from its next recording on
  that checkout; until then, and always where CI records from a fresh checkout, it runs every test;
- no test JVM of the map read it, a directory above it, or every file (from a child process or an
  unreviewed native library on). One that did keeps it, as `read-at-capture`;
- it is no link, and no source file, class file or archive, whose reads the map holds by class name,
  and its outermost untracked directory holds no sources;
- no [protection of a default entry](#the-defaults) keeps it: `source-set` (any `src` directory),
  `build-file` (here also any `.env*` file and `local.properties`), `outside-root`, `git-quoted`,
  `named-in-classes`, `task-input` or `no-read-evidence`.

The setting covers any such file, whoever wrote it. The build's own entries and the defaults are
matched first, and it applies with `pathIgnoreDefaults = false` too. `strict` neither turns it on
nor off. A path it leaves out still counts towards `largeChangeThreshold`.

It is mostly for what a logging framework writes. A file whose name a compiled class holds (`new
File("logs/app.log")` in a test) stays, as does one written through `java.nio.file` or
`RandomAccessFile`, whose opening the map records as a read.

Off by default, because the map shows that no test read the file, not that none would. With it on,
a change to the file, or its absence, can skip:

- a test that only asks whether the file exists or how big it is, or lists its directory: that
  leaves no read;
- a test that reads the file only once it is there, such as a golden file recorded when missing: the
  recording that created it holds no read;
- a test of another module that reads the file this module's tests write. That module's own task
  runs, but the writer may be left out, and on a fresh checkout the reader then finds no file;
- a test the file reaches from outside its JVM's view: a container or a server the test talks to, or
  the build reading the file and passing it on.

On Gradle, a file that changes between the build's configuration and its test task still runs
every test when the map recorded its content.

[`yoriwakeDoctor`](#checking-a-build-before-its-first-run) offers the setting where a run would leave
a file out, and names each one: twenty on the console, all of them in `doctor.json`.

### Source files in no source set

A changed source file that lies in no source set, such as a script in `.jbang/`, runs every test:
no compiled class says who uses it. `looseSourcesUnread = true` (or `-Pyoriwake.looseSourcesUnread`
for one invocation; on Maven `-Dyoriwake.looseSourcesUnread` or `<looseSourcesUnread>`) leaves such a
file out without naming it in `pathIgnore`:

```kotlin
yoriwake {
    looseSourcesUnread = true
}
```

A changed or deleted file is left out, as `default:loose-source`, when all of these hold:

- it ends in `.java`, `.kt`, `.groovy` or `.scala`. A `.kts` file stays: another script may apply it;
- git tracks it, in the index or at a commit the change is taken against. A new file runs every test
  until it is added;
- it lies under no source or resource directory of any project (on Maven, of any module of the
  reactor), and under no directory named `src`;
- on Gradle, the project that holds it has no Android or Kotlin Multiplatform plugin. When a
  project's source directories cannot be told, no file is left out;
- no build script names it, or it stays as `named-in-build`. Searched are the settings scripts, every
  project's build script, the scripts one of these applies, those that build `buildSrc` and
  the included builds, and the values in `gradle.properties`; on Maven, the POMs of the reactor and of
  their parents below the root, `.mvn/maven.config` and `.mvn/jvm.config`. The file's name counts, and
  the name of any directory above it below the root, in any letter case, in a comment too, as do a name
  with a part left open that fits one of them (`.jb*`, `tools-$kind`) and a listing of the root. A
  longer word (`dev.jbang` for `.jbang`) and a pattern over every file of a type (`**/*.java`) do not. So a file in a project's own directory usually stays, as the
  settings script names that directory. When a script cannot be read, or applies one that cannot be
  told, every such file stays;
- a new file (one some commit the change is taken against does not hold) or a deleted one also stays,
  as `read-at-capture`, when a test JVM listed a directory above it while the map was recorded, or
  when the map does not say what every test JVM listed;
- no [protection of a default entry](#the-defaults) keeps it: `source-set`, `build-file`,
  `outside-root`, `git-quoted`, `named-in-classes`, `task-input` or `no-read-evidence`, which here also
  keeps every file of a task that runs code in JVMs the agent cannot see, such as Gradle TestKit's. A
  script with the file name of a class the task compiles stays too, as that class holds the name.

A test JVM that read the file while the map was recorded runs its tests from that read on, as for
every entry. The build's own entries and the defaults are matched first, a path `notReadByTests` lists
is left to it, and the setting applies with `pathIgnoreDefaults = false` too. `strict` neither turns
it on nor off. A path it leaves out still counts towards `largeChangeThreshold`.

Off by default, because a test can depend on the file where neither the map nor a script shows it.
With it on, a change to only that file can skip:

- a test that only asks whether the file exists or how big it is, or reads it only once it is there:
  that leaves no read;
- a test the file reaches through a container or a server, or through a build step whose result the
  test task does not declare, where no build script names the file. A convention plugin in the `src`
  of `buildSrc` or an included build is not searched. What a build step compiles from the file onto the test
  classpath is compared there, so its readers run.

[`yoriwakeDoctor`](#checking-a-build-before-its-first-run) offers the setting once a map recorded every
test JVM's reads and the repository holds a file it would leave out, changed or not, and names each
one: twenty on the console, all of them in `doctor.json`.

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
there alike in both keeps the complement. The files on the classpath are read again then too, a jar
outside the build included, but not those in Gradle's module cache: one a `doFirst` wrote
differently makes the complement run every test the same way. Set what differs at configuration, or
through a `jvmArgumentProviders` entry, so the complement names it as soon as it starts.

That reading, and the last look at the classpath files, come from an action the plugin places
right before the task's own, behind every `doFirst`. A build that inserts an action of its own
between the two (into the task's `actions` list, before "Execute executeTests") could change either
unseen, so a selecting run that would leave tests out, and a complement run, run every test instead,
as `late-task-action`, and the selecting run leaves no record. Add the action with `doFirst`, which
runs before that look. The same holds for a build that wraps or replaces the task's own action. A
build that wraps every action of the task hides the plugin's too, and the plugin cannot tell what
follows its own there: what such a wrapper sets or writes after the plugin's last action is not
seen, unless [`wrappedActionsStrict`](#closing-the-known-gaps) is set.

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
test whose id the record does not hold exactly and a TestNG test that one of those running depends on
(recorded `DEPENDED_ON`). Tests named with `--tests` run as named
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

The record holds secrets under the [key](#secrets-in-a-map) the selecting job had: give both jobs
`YORIWAKE_FINGERPRINT_KEY` or neither, or the complement runs everything.

A matrix leg the stamp cannot tell apart from another, such as one set only by an environment
variable, needs a record per leg: name the artifact after the leg, and restore that leg's.
With [`complementStampStrict`](#closing-the-known-gaps), another leg's record makes the complement run
everything where a variable the tests read differs.

Each job compiles on its own, so the stamp matches only when the build's output on the classpath
comes out the same in both: compiled classes, processed resources and the entries of your own jars
do, but a file the build writes the time or the host into does not (a Spring Boot
`build-info.properties`, a `git.properties` with `git.build.time`), and every complement then runs
everything, naming the classpath. Write such values only in release builds, as for a
[selecting run](#generated-files-on-the-test-classpath).

What it cannot see, until [`complementStampStrict`](#closing-the-known-gaps) is set on both runs:

- a file the test runtime classpath does not hold, such as a fixture git ignores that a test reads
  by its path. Changed between the two runs, it is in neither stamp: the classpath digest reads the
  content only of what the classpath holds. Under [`buildOutputStrict`](#closing-the-known-gaps)
  the record names those under a build directory, with their content;
- environment variables, which are in no stamp: a test that reads one runs with whatever the
  complement run has;
- the test task's working directory.

## Fail-fast order

`failFastOrder = true` in the extension (or `-Pyoriwake.failFastOrder` for one invocation; on Maven
`<failFastOrder>` or `-Dyoriwake.failFastOrder`) has a selecting run start with the tests most likely to
fail, so a red build shows its first failure sooner. **The same tests run, in another order.** Off by
default. It pays off with a run that stops at the first failure:

```bash
./gradlew test -Pyoriwake.select -Pyoriwake.failFastOrder --fail-fast
```

(On Maven `-Dsurefire.skipAfterFailureCount=1`.)

- **What comes first,** in each test JVM: the JUnit Jupiter tests whose recorded coverage reaches the
  change, and those the map does not hold. Among them, the ones the map recorded as failed, then the
  shortest; one with no recorded time counts as the shortest. Every other test follows in the order it would have had. Classes are ordered so, the
  methods in each class, and its `@Nested` classes; under a `@Suite`, the Jupiter classes it selects.
- **What keeps its order:** other engines (Vintage, Spock, Kotest, TestNG) and plain JUnit 4 and TestNG
  tasks; a class with `@TestMethodOrder` or `@TestClassOrder`; a suite or build that sets
  `junit.jupiter.testclass.order.default` or `junit.jupiter.testmethod.order.default`, as a system
  property of the test JVM, a launcher parameter (Surefire's `configurationParameters`) or in
  `junit-platform.properties`, either key keeping both orders; a Jupiter older than 5.8; a launcher a test
  starts itself; a run under `nestedLauncherStrict`, or with yoriwake's JUnit Platform listener switched
  off. Which test JVM runs which class is the build tool's.
  Where Surefire runs each class in a test plan of its own (`forkCount` above 1 with `reuseForks`), only
  the methods are ordered.
- **A run that records is never reordered,** so the map holds the order the suite has by itself: a
  recording run, and a selecting run that runs everything and records.
- **The same tests run, but a test whose result depends on what ran before it** in the same JVM can
  pass, fail or hang in this order when it does not in the usual one. A hang ends at the build's
  time limit, if it has one, and the build is then red. If a run differs, repeat it without
  `failFastOrder`.
  `failFastOrder = false` in the module's build keeps its order whatever the command line says, unlike
  the other settings, where the command line wins.
- A run whose tests are up to date or come from the build cache runs none, with the setting or without:
  it is no input of the test task.

The build prints one line per test task that leaves tests out by name, `fail-fast order: …` or `fail-fast order off:` and why, and the
decision record holds it as the note `order`.

How much sooner, timed at 0.14.0 (`a27686a`): on 78 generated edits that break a test, in 17
open-source projects, each selected twice from the same map, once in each order. From the start of
the first test class to the end of the first failing one took a median of 14.1 s in the suite's
order and 2.2 s in this one, on GitHub's shared runners. Configuration, compilation and the start of
the test JVM are not in it.

- **It pays off where the first failure is late:** on the 22 edits whose first failure took 30 s or
  more, the median went from 117 s to 3.9 s.
- **It is not always sooner:** sooner on 63 edits, later on 15, by a median of 1.2 s there and 58 s
  at most.
- **Timed, but left out:** 16 edits of mockk, opentelemetry-java and spring-boot. Gradle runs the
  classes that failed in the build before first, and there we had not put its list of them back
  between the two runs, so their times may be off. With them the median goes from 11.1 s to 2.1 s,
  on 94 edits in 20 projects.
- **Not timed:** on 37 edits JUnit ordered no test by it, and the build said so. On 26 the two runs
  did not list the same test names, mostly as names of parameterized tests hold a memory address. On
  4 no first failure could be timed; 6 are of Maven projects, whose reports do not say when a test
  ran.
- **8 of mockk's 14 runs in this order ended early:** a test of mockk's shuts coroutines down for
  the whole JVM, the next test that uses them waits forever, and the build failed at the project's
  10-minute limit. In that order it hangs without yoriwake too. In the suite's own order that test
  comes late.

## Several worktrees of one clone

A map lives in the checkout that recorded it, so a new git worktree has none: its first run with
`-Pyoriwake.select` runs every test and records one. When another worktree of the clone has a map,
copy it first, in a build of its own:

```
git worktree add ../feature-x -b feature-x && cd ../feature-x
./gradlew yoriwakeFetchMaps              # mvn package -DskipTests yoriwake:fetch-map
./gradlew test -Pyoriwake.select
```

Coding agents that work in worktrees can run the command as the worktree's setup step. It needs no
network, compiles the test classes, runs no test and never fails the build over a map it cannot copy: only an
unusable [`YORIWAKE_FINGERPRINT_KEY`](#secrets-in-a-map) fails it. It prints one line per
test task:

```
[yoriwake] :test: fetch-copied: copied the map of /work/app, captured at 6aa07c0f3b21
```

The copy is a map like any other from then on, and the other worktree's stays as it is. A worktree
on another branch may supply it: what differs between the commit it was captured at and this
worktree is part of the change. So is each local file git does not track that differs, is new or is
missing here. The command names up to five. One that coverage cannot place, such as
`local.properties`, runs every test: create such files in the new worktree too (some tools copy
those a `.worktreeinclude` file lists), or set [`testWrittenPathsUnread`](#files-the-tests-write-and-never-read) for those no test reads. Do
not copy `.gradle/yoriwake` or `.yoriwake` that way: a copy made while the other worktree records can
hold halves of two maps.

A map is copied only when everything it says of its worktree is known to hold here. Otherwise
nothing is installed, the line says why, and the next run records as it would have:

| Outcome | Why nothing was copied |
|---|---|
| `fetch-local-kept` | The task ran here before. Only what that run left tells which tests failed here. |
| `fetch-no-worktree-map` | No other worktree has a map of this task, of this map version and of the same user. |
| `fetch-worktree-writing` | A build runs those tests in the other worktree, or was stopped before its map was whole. |
| `fetch-environment-differs` | The [environment](#the-environment-fingerprint) differs, or the machine's time zone, locale, `os.version`, `user.name` or `user.home`: a container over the same clone is another place. |
| `fetch-environment-unknown` | The map does not say where it was recorded, as one from before this release (record again there), or [withholds it](#secrets-in-a-map); or how the task starts its test JVM could not be read here. |
| `fetch-checkout-differs` | git hides a difference, or a test may ask for one: see below. |
| `fetch-tests-in-build` | The same build runs the tests. It was configured without the map, so they all run and record. |
| `fetch-in-ci` | `CI`, or another variable a CI system sets, is set: there another worktree can be a pull request's. |
| `fetch-failed` | git or a file could not be read, or the captured commit is gone. |

`fetch-checkout-differs` is any of these:

- the build's classes could not all be searched for a path that is another one here;
- a path marked skip-worktree (a sparse checkout) or assume-unchanged in either worktree, or
  `core.fileMode` off outside Windows;
- a submodule checked out in either;
- a Git LFS file, or another one git writes otherwise than it keeps it (`ident`), whose bytes here are
  not known to be those the tests saw: they differ, or the other worktree edited the file or checked it
  out again since. The same for the line endings of a file a test may have read, where git converts any.
  On Windows git does so by default: such a file, written with `\n` alone in the worktree that holds the
  map, keeps the map from being copied until you check the file out again there and record once more;
- a test that read a file under `.git`, or a tool's file this worktree does not hold alike
  (`.vscode/settings.json`);
- a class of the build that names `.git` (a linked worktree's is a file, not a directory), or a path
  that leads out of the worktree (`../shared.txt`) where the two do not lie in one directory;
- a build below the top of its repository.

**What it cannot check**, as no map records it, and copies all the same. A test that would fail here
only for one of these is left out until something else selects it:

- a variable the tests read and the build does not compare. The command names them; list them in
  `environmentInclude`, or set [`environmentReadsStrict`](#closing-the-known-gaps);
- the worktree's own path: a space in it, its length, a library that looks for a directory named
  `.git`;
- what a test JVM opened after it loaded native code or started a process, and a path joined from
  parts;
- files outside the repository, services, and build output a test reads by path
  ([Other limits](#other-limits)).

With `fullRunEveryBuilds` each copy counts on from the other worktree's count, so many short-lived
worktrees can share one old map for longer; `fullRunEveryDays` travels with the copy. With
[`trustedMaps`](#who-can-write-the-map-you-restore) the copy is not the listed map and runs every
test. A detached worktree at a commit of a branch `fullRunBranches` lists runs every test, whatever
map it has, until its first commit.

Two worktrees never write one map. A linked worktree whose `--project-cache-dir` lies outside it
keeps its maps below `yoriwake-worktrees/` there; the main checkout's stay where they are.
Give each worktree a cache directory of its own where the configuration cache is on: Gradle keeps its
entries there too, and one that another worktree stored runs that worktree's tests, not these.
`git worktree remove` leaves the maps: delete that directory too, or a later worktree at the same path
takes the old map for its own.

## Optimistic mode

`-Pyoriwake.mode=optimistic` beside `-Pyoriwake.select` usually runs fewer tests than the safe rule, and
only because that invocation asked for it. It drops the two windows a change opens in a shared test
JVM (`shares-jvm-changed-class` and `shares-jvm-changed-bytes`): a test that ran after the changed
class or its recompiled bytes first reached its JVM, and that reaches the change by no other rule,
is left out. Every other rule still runs its test: coverage of the change, a test the map has never
seen or does not record as passing, a pin, the unobserved and unpositioned windows. Every full run
and refusal stays.

The mode adds one full run of its own. Where tests loaded a changed class and none executed it (a
nested interface, a class that only holds constants), or where the change touches code that ran as the
test JVM started, only the dropped windows could say which tests to run. The mode then runs every
test, even where the safe rule would leave some out. An edited file counts with all its classes, so
one such nested class is enough.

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

What it misses, measured at 0.14.0 (`a27686a`): replayed offline, with the release's own selector
over the maps and per-test records kept of 384 narrowed generated edits in 39 open-source projects,
it would have missed 40 of the 4,045 failures the two windows put at risk (0.99%), 25 of them in one
Spring Boot application, realworld-springboot-java (of its 88). The other 9 of the 4,054 failures in
the table [there](#what-each-setting-buys-measured) were in tests neither window had selected. That
application, dubbo, kafka and opentelemetry-java are the four suites over 5%: suites not to use it
on. How far it narrows: on 44 of the edits it ran the whole suite. Over all 384 it ran 328,829 tests
where the safe rule ran 659,968 (50.2% fewer). On the 242 of them in single-JVM suites the median
ran 44.3 percentage points less of the suite, but the answer is per suite: 63 to 94 points on
grpc-java, spring-test, spring-boot, dubbo, spring-security, moshi, realworld-springboot-java,
mockito, camel and spring-framework; at most 6 on kestra, micronaut-core, jsoup, conductor, armeria,
iceberg, junit5, kotlinx-serialization, spring-boot-webmvc-test and spring-petclinic. Shares of
tests, not of time. On the 28 real commits measured, 2 failures were at risk and the mode would have
run both tests, which says little: few real commits break a test. [What each setting
buys](#what-each-setting-buys-measured) sets it beside the other settings.

**It decides as at 0.13.0** ([its figures](history.md#what-each-setting-bought-at-0130)): on the 374
edits measured at both, 2 run more tests now, both of spring-petclinic, and none fewer.

One thing the records leave open: some JUnit 4 and TestNG runners cannot leave out a single test of
a class. Of the 331,139 tests the mode left out, up to 67,201 are such tests, and may run after all
beside another test of their class.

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
build extension: one entry turns it on, in the POM every module inherits its build from, usually the
root POM (in a build whose root only aggregates, the shared parent). JaCoCo need not be in the POM
([JaCoCo on Maven](#jacoco-on-maven)). It needs Maven 3.9.0 or newer and
Surefire or Failsafe 3.0.0 or newer on the JUnit Platform or plain JUnit 4. The
plugin is on Maven Central from 0.4.0, signed with the same key as the Gradle plugin.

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
  `-Dyoriwake.narrowLineOnlyChanges`, `-Dyoriwake.testWrittenPathsUnread`,
  `-Dyoriwake.looseSourcesUnread`, `-Dyoriwake.failFastOrder`, `-Dyoriwake.namedTestsHint`,
  `-Dyoriwake.maxUncoveredChangedLines`, `-Dyoriwake.carryCoverage`, `-Dyoriwake.reportDeselected`,
  `-Dyoriwake.narrowPlainRunners`, the audit's
  `-Dyoriwake.audit.measureToll` with its two timings, and `-Dyoriwake.alwaysRun=<glob>[,<glob>…]`
  for one run, annotation entries (`@com.acme.Slow`) included. The off switch is
  `-Dyoriwake.enabled=false`; Gradle's `yoriwake.disabled` is not read here.
- **Settings** go in the plugin's `<configuration>`, read from the first module of the build that
  declares the plugin, usually the root POM: `<enabled>`, `<fullRunBranches>` (one `<branch>`
  each), `largeChangeThreshold`, `fullRunEveryBuilds`, `fullRunEveryDays`. `<alwaysRun>` (one
  `<pattern>` each, `@` and an annotation's full name pinning every test class carrying it) is read
  per module, beside `-Dyoriwake.alwaysRun`; a pattern that pins every test fails the build, as on
  Gradle. `<environmentInclude>`, `<systemPropertyIgnore>` and `<secretNames>` (one name
  per child element, `<variable>DB_MODE</variable>`, `<property>build.*</property>`,
  `<name>gpg.passphrase</name>`) and
  `<recordSequentially>`, `<narrowDependencies>`, `<narrowLineOnlyChanges>`,
  `<testWrittenPathsUnread>`, `<looseSourcesUnread>` and `<narrowPlainRunners>` are read per module too, a module with no
  plugin entry of its own taking the root's; the `-D` of the same name overrides each of the last
  six. So are `<namedTestsHint>`, `<maxUncoveredChangedLines>`, `<carryCoverage>` and `<reportDeselected>`, which their `-D`
  overrides, and `<failFastOrder>`, whose `false` the `-D` does not override. So are the settings that
  [close a known gap](#closing-the-known-gaps), `<loadedClassesStrict>`, `<nativeReviewedStrict>`,
  `<editedTestClassStrict>`, `<otherModulesStrict>`, `<ideStateStrict>`, `<lineEndingsStrict>`,
  `<javaAgentStrict>`, `<nestedLauncherStrict>`, `<buildOutputStrict>`, `<aliasReadsStrict>`,
  `<jvmArgumentsStrict>`, `<zoneAndLocaleStrict>`, `<environmentReadsStrict>`,
  `<complementStampStrict>`, `<attributeReadsStrict>`,
  `<jdkInternalsStrict>` and `<strict>`, each overridden by its `-D`.
  `<pathIgnore>`, `<pathIgnoreDefaults>`, `<pathIgnoreNodeStrict>`, `<stampedFiles>`,
  `<stampedConstants>`, the deprecated `<notReadByTests>` (one `<path>` each) and `<dependsOn>`
  (one `<entry>` each, `default-test=/docker/**`: a Surefire or Failsafe execution's id for
  Gradle's `Test` task, optionally followed by `{pattern,...}`, the tests a matching change runs
  instead of the whole execution, when nothing else in the change runs everything: a fixture file
  still does unless `<pathIgnore>` leaves it out) are read the same way, with no `-D` form ([on Maven](#on-maven)). An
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
  (`tests-named`), as `--tests` does on Gradle. A `<test>` the POM spells out is the execution's
  own scope, as `<includes>` is: its runs record and select among those tests. One that a profile or
  another property gives names tests for that build alone, as `-Dtest` does.
- **`<argLine>`**: `prepare-agent` puts JaCoCo's agent in the `argLine` property, which a module's own
  `<argLine>` replaces. Start it with that property, or nothing is recorded there
  (`no-jacoco-plugin`): `<argLine>@{argLine} -Xmx1g</argLine>`. Where yoriwake adds the agent, give
  the POM an empty `<argLine></argLine>` property too: a build without the agent (`-Dyoriwake.enabled=false`,
  an IDE) would otherwise hand the JVM the literal `@{argLine}`, which fails it.
- **`runLastFailed`** (Surefire and Failsafe 3.7.0) holds only the tests that failed last time, so
  a recording run under it leaves the map as it was, like one with `-Dtest` or
  `skipAfterFailureCount`. Where no earlier run left a report or was interrupted, such as after
  `mvn clean`, every test runs and the map is recorded. A selecting or complement run under it runs
  only those of its tests that failed last time, and says so.
- **`-DskipTests` and Failsafe 3.6.0 or newer**: the property no longer skips integration tests, so
  they run, and yoriwake selects and records them as in any run. `-DskipITs` skips them.
- **`failIfNoTests`**: a selecting or complement run that may leave out every test of an execution
  turns it off for that execution, and for the Failsafe `verify` that reads its summary. Where the
  selection or the complement was refused, or there was no map to select from, every test runs and
  both keep it.
- **Recording a parallel suite**: under `recordSequentially`, a recording run turns Jupiter's and
  Vintage's parallel switches off through `<properties><configurationParameters>`, which outrank
  every other route, and each test JVM confirms it before recording. Any other run (selecting,
  observing or complement) keeps the suite's scheduling, decides as usual and records nothing, so
  only a recording run refreshes that map; the build's JaCoCo agent stays on, so it still pays the
  toll.
- **Plain JUnit 4** on Surefire's or Failsafe's JUnit 4 providers (3.0.0 to 3.5.x; from 3.6.0
  they run JUnit 4 on the Vintage engine) is captured per test, as on Gradle. With
  `narrowPlainRunners`, a selecting run on the `surefire-junit4` provider leaves out whole classes
  ([Narrowing plain JUnit 4 by class](#narrowing-plain-junit-4-by-class)); without it, or on the
  `surefire-junit47` provider (named in the POM, or picked for `parallel`, `groups` or
  `excludedGroups` with JUnit 4.7 or later), every test runs. Surefire's `parallel` on plain JUnit
  4 runs tests concurrently in one JVM, which declines (`in-jvm-parallelism`). Surefire 3.6.1
  runs JUnit 4 classes one after another, each as a run of its own in the same JVM; every version
  does so on any engine with `forkCount` above 1 and `reuseForks`, its default. Such a JVM is read as
  one: an edit runs the tests at or after the first touch of what changed. When a setup or a teardown
  touched it first, the class whose tests ran just before that runs too.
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
  headers to some with `format`, and Apache RAT up to 0.16 fails its `check` unless the root's own
  `.gitignore` holds `.yoriwake/`, with the slash. Add `<exclude>.yoriwake/**</exclude>` to the
  plugin's `<excludes>`; until then each build, `yoriwake:doctor` too, prints a warning naming it.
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
- **CI**: on GitHub Actions, yoriwake-action does this. Elsewhere, cache `.yoriwake/` as the [recipe](#without-the-action) caches `.gradle/yoriwake`, leaving
  out `.yoriwake/yoriwake/*/raw`, `.yoriwake/yoriwake/*/selection.tsv` and `.yoriwake/yoriwake-runs`,
  the runs kept for [a report](#what-selection-left-out).
- **Other modules**: an execution reaches a reactor module its build names anywhere: a dependency
  of any scope, an annotation processor path, a plugin, extension or plugin dependency, coordinates
  in any plugin's configuration, or a path into it, or above it, among what the fork is handed: its
  `argLine`, added classpath, classes directories, working directory, system properties, the
  provider's `<properties>` (JUnit Platform's `configurationParameters` among them) and
  environment, the argument files these name, and the invocation's `-D` properties (on its own, or
  in a list, a map, a URL or a text as on Gradle, and by a symbolic link too; there a directory above the root, or a relative path to it, does not
  count), or a source or resource root of its own or of
  a module it reaches (build-helper's, the compiler's `compileSourceRoots`, `<sourceDirectory>`,
  `<resources>`) that lies in it or above it. A `<resources>` or `<testResources>` root of the
  model that lies above it reaches it only when one of its `<includes>` can select a file in it:
  one without includes, or with a `%regex[...]` include, reaches every module under it; excludes are
  not read. Edits to the others' sources are left out as on Gradle. An expression there that the build's properties cannot resolve leaves them in. Their POMs
  and other files under `src/` are left out too when no class or resource of the execution names
  them (a resource no test read does not count, as on Gradle), no path the fork is handed as above, any value of the module's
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
- **Goals**: `mvn yoriwake:audit` is `yoriwakeAuditTest`, `mvn yoriwake:savings` is `yoriwakeSavingsTest`, `mvn package -DskipTests yoriwake:explain`
  is `yoriwakeExplain`, `mvn package -DskipTests yoriwake:doctor` is
  [`yoriwakeDoctor`](#checking-a-build-before-its-first-run), `mvn package -DskipTests yoriwake:query`
  and `mvn yoriwake:mcp-setup` are `yoriwakeQuery` and `yoriwakeMcpSetup`
  ([For coding agents](../llms.txt)), `mvn package -DskipTests yoriwake:related` is
  [`yoriwakeRelated`](#before-a-commit-or-a-push), `mvn yoriwake:changed-coverage` is `yoriwakeChangedCoverage`
  ([Changed code no recorded test executes](#changed-code-no-recorded-test-executes)), and `mvn yoriwake:replay` is `yoriwakeReplay`
  ([Replaying on Maven](#replaying-on-maven)). `mvn yoriwake:survey` and `mvn yoriwake:rank` are the
  [reports of the map](#test-suite-survey). They resolve, to the version the build declares, also in
  modules that do not inherit the plugin's entry; with `-pl` or `-f`, one of the modules built must
  declare or inherit it, or yoriwake is not loaded. `package` gives `explain`, `query` and `doctor` the
  classpath `mvn verify` has, with the sibling modules' jars on it: before it, `explain` can answer
  that everything would run where the selecting run narrows, or Maven finds no jar to resolve, and
  the build warns. With `-DskipTests` (or `-Dmaven.test.skip.exec=true`) such a command runs and
  records no test, even where the POM's own `<skipTests>` is `false`, and the switch is no part of
  the answer. A map recorded with it still narrows only with it, which `explain` says. Where the POM
  ties something else to `skipTests`, such as `jacoco.skip` or a profile, use
  `-Dmaven.test.skip.exec=true`: the answer is for the build as the switch left it.
  `-Dyoriwake.execution=<id>` picks one execution. `explain` compares the
  environment as the selecting run would, so pass it the same `-D` values, and names the variables
  the tests read that are not compared. These goals judge a POM edit by its path alone, so they answer that
  every test runs, and `explain` says so, where the selecting run may accept the edit by
  [what it changes](#build-file-edits) and narrow.
- **Declined**: such an execution runs every test, captures nothing, and names its token on the
  console:
  - the whole build, on Maven below 3.9.0 or a pre-release (`maven-version`);
  - a module packaged `apk`, `aar` or `apklib`, the android-maven-plugin's: Android is supported
    on Gradle only ([Android and Robolectric](#android-and-robolectric))
    (`maven-android-packaging`);
  - Surefire or Failsafe below 3.0.0 (`surefire-version`), a POM that gives it the junit3 or
    testng provider, or the junit4 or junit47 provider beside the JUnit Platform on the test
    classpath (`surefire-legacy-provider`), or `forkCount=0`
    (`surefire-in-process`);
  - a JaCoCo of the module's own without an agent execution for its goal, or
    [an agent yoriwake could not add](#jacoco-on-maven), or an `argLine` that drops the agent while neither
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

### JaCoCo on Maven

yoriwake selects from per-test coverage, which it records through JaCoCo's agent (new in 0.14.0:
before, the POM had to bring it).

- **A module without JaCoCo gets the agent from yoriwake**: `jacoco-maven-plugin` 0.8.15's
  `prepare-agent`, in every build that runs the module's tests. The build
  prints one line naming those modules. No `target/jacoco.exec` is written, and no report or check is
  added. The test JVMs run with one more Java agent, and a recording run takes longer, as with a JaCoCo
  of the module's own.
- **It is left out where it buys nothing**: a build that runs no test (`mvn compile`,
  `mvn install -DskipTests`), a module whose test execution is [declined](#maven) or whose own
  `<argLine>` leaves the agent out, which is then declined too (`no-jacoco-plugin`), and the test JVMs of
  an execution that records nothing: one declined as it starts (tests that run concurrently in one JVM,
  TestNG off the JUnit Platform, a test JVM older than Java 11 or whose version cannot be told), and a selecting
  run that narrows.
- **A module with a JaCoCo of its own keeps it as configured, and gets no second agent**:
  `jacoco-maven-plugin` among its build plugins, with whatever goals; a JaCoCo goal on the command line
  (`mvn org.jacoco:jacoco-maven-plugin:prepare-agent verify`); a dependency on `org.jacoco` or
  named for JaCoCo, such as `io.quarkus:quarkus-jacoco`; or an agent named in the test plugin's `<argLine>`,
  `JAVA_TOOL_OPTIONS` or `JDK_JAVA_OPTIONS`. To record there, the plugin needs its `prepare-agent` goal
  (`prepare-agent-integration` for Failsafe, whose JVMs otherwise take `prepare-agent`'s agent); without
  it the module is declined (`no-jacoco-plugin`). An entry in `<pluginManagement>` alone is no JaCoCo of its own.
- **Another version**: the one `<pluginManagement>` gives `jacoco-maven-plugin`. The configuration it
  gives the plugin holds too (`<excludes>`, `<skip>`), except where the agent writes. A module whose
  compiler is set to a Java newer than that JaCoCo [officially supports](#new-jdks), or whose managed
  version is older than 0.8.3, gets no agent and is declined.
- **Turning it off**: `<jacoco.skip>true</jacoco.skip>` in a module's `<properties>`, for tests that
  cannot run under JaCoCo, such as one that lists a class's fields by reflection and finds JaCoCo's
  `$jacocoData`: they run in full, and nothing is recorded (`jacoco-disabled`).
- **Where the plugin cannot be resolved** (offline, or a mirror without it), the module is declined with
  the cause, every test runs and the build does not fail. `dependency:go-offline` does not fetch it: run
  the tests once online, or resolve `org.jacoco:jacoco-maven-plugin` there.
- **Taking JaCoCo out of a POM** keeps the map. That edit runs every test, as a change to what runs
  before the tests does, until the next recording run.

## What each setting buys, measured

Measured at 0.14.0 (`a27686a`) on two samples, on GitHub's shared runners. Generated edits: 512
single-file changes, 234 of which broke a test, in 42 open-source Gradle and Maven projects, the
same 42 as at 0.13.0, each selected against a map recorded with each setting. Real commits: 28
commits of 22 projects, chosen by [kind of change](#real-commits-per-project), each selected against
its parent's map and checked against its own full run. Rows of one sample, not rates;
[0.13.0's](history.md#what-each-setting-bought-at-0130).

The release differs from that commit in one place: on Maven, a query also names the commit its map
was recorded at. No run that records or selects executes it.

| Setting | Projects | Changes | Failures missed | Tests selected per change (median) | Share of suite (median) | Recording time vs default | Real commits: test executions of full | Real commits: missed of at risk |
|---|--:|--:|--:|--:|--:|---|--:|--:|
| Default (shared recording) | 42 | 512 (384 narrowed) | 0 of 5,333 | 1,480 | 100.0% | 1x | 81.4% | 0 of 2 |
| Isolated recording (`isolatedCapture`), forks 2, 4 | 36 | 441 (385 narrowed) | 10 of 4,929 | 507 | 51.7% | 3.48x (median of 36 projects) | not measured | not measured |
| &nbsp;&nbsp;default on the same rows |  | 441 (349 narrowed) | 0 of 4,929 | 1,292 | 100.0% |  |  |  |
| Isolated-capture budget (`isolatedCaptureBudget`), 2x; the build's own number of JVMs, 1 to 4, fourth recording | 32 | 400 (360 narrowed) | 1 of 4,796 | 1,108 | 86.2% | 1.17x (median of 32 projects) | not measured | not measured |
| &nbsp;&nbsp;default on the same rows |  | 400 (334 narrowed) | 0 of 4,796 | 1,221 | 100.0% |  |  |  |
| Isolated-capture budget (`isolatedCaptureBudget`), 2x, **at 0.13.0**; 4 JVMs, first recording | 32 | 403 (369 narrowed) | 1 of 4,770 | 1,011 | 76.9% | 1.65x (median of 32 projects) | not measured | not measured |
| Optimistic mode (`mode=optimistic`) | 39 | 384 (384 narrowed) | 40 of 4,054 | 282 | 39.6% | same as default (records nothing of its own) | 70.6% | 0 of 2 |
| &nbsp;&nbsp;default on the same rows |  | 384 (384 narrowed) | 0 of 4,054 | 1,168 | 100.0% |  |  |  |

- **Failures missed:** the induced failures a setting's selection did not run, of those induced on
  the same changes; only a change that narrowed could miss one. A test that failed in the full run
  and passes alone on the same change still counts as missed.
- **The default missed 0,** as at 0.13.0. In each release one more test failed that the default had
  left out, and the sweep does not count it, as the test also failed in only some of its repeats
  alone: at 0.14.0 duckduckgo-android's
  `ShowOnAppLaunchViewModelTest.whenTimeoutRowClickedThenEmitsShowTimeoutDialogCommand`, which waits
  up to a limit and passed on the retry in the same run (for isolated recording the same test is
  counted, below); at 0.13.0 micrometer's `JettyClientMetricsWithObservationTest.activeTimer`, which
  these pages did not say then.
- **Where a miss was possible:** over the whole run, seven test set-ups of this project's included,
  the default's selections left out tests on 92 changes that broke tests. 883 failures were induced
  there and none was missed; 2 could not be judged, since two tests share the failing test's name.
  At 0.13.0: 93 changes, 838 failures, none missed, 2 not judged.
- **The default runs as much as at 0.13.0:** 164 of the 512 changes ran less than the whole suite
  (169 of 515 then), and the median of those ran 92.7% of it (92.5%). Of the 501 changes measured at
  both, 6 run more tests now and 5 fewer, in duckduckgo-android, micrometer, spring-framework and
  spring-petclinic. In duckduckgo-android the generated classes differ from the recording's on some
  runs and not on others, so an edit then runs every test; the others were not looked into one by
  one.
- **The isolated recording missed 10 and the budget 1.** None is a test yoriwake should have picked
  and did not:
  - mockk, 3 of `TimeoutTest`: they were picked, but the build hung before them and **failed** at the
    project's own limit of 10 minutes. Another of mockk's tests shuts coroutines down for the whole
    JVM, and the next one that uses them waits forever. These two classes run in that order hang
    without yoriwake too, on the unchanged code, 9 of 9 times; Gradle had put the class first
    because it failed in the build before.
  - spring-framework,
    `ConstructorResolverAotTests.beanDefinitionWithClassArrayConstructorArgAndStringValueType` on 3
    changes: it takes `getDeclaredConstructors()[0]`, and [JaCoCo's agent changes that
    order](#other-limits). With JaCoCo alone, without yoriwake and without a change, it failed in 7
    of 8 builds, without JaCoCo in none.
  - kafka, `ApplicationEventHandlerTest.testAddThrowsWhenBackgroundThreadDead`: a thread it starts has
    50 ms to answer. Another test of the class was missed at 0.12.0 and 0.13.0 for the same limit.
    We did not see it fail on the unchanged code.
  - kafka-core, `SslProducerSendTest.testSendNonCompressedMessageWithCreateTime`: its broker read a
    temporary trust store that was still empty.
  - kestra, `FlowServiceTest.update`, with the isolated recording and with the budget: it waits for an
    event up to a limit.
  - duckduckgo-android, the test named above.
  The tests of kafka, kafka-core and kestra passed in other runs of the same sweep with the same
  change in place; duckduckgo-android's passed on its retry, and in 5 of 6 repeats alone. All 11
  still count as missed.
- **Optimistic mode's 40 misses** are the cost it is chosen for; 25 are in one Spring Boot
  application, and the default missed none of them. It is replayed offline from each change the
  default narrowed: the release's own selector decides again over the kept map and record. [More on
  its figures](#optimistic-mode).
- **Real commits:** 2 failures were at risk on the 28, in jsoup and micrometer, each on a commit
  that ran every test, so "0 missed" there says next to nothing; the generated edits stay the figure
  for what a setting misses. The set is new: its total does not compare with 0.13.0's 79.2%. On the
  12 commits measured at both, each ran as many tests as then. The isolated recording was not
  measured on them.
- **Each setting is compared on the changes both it and the default measured**, with the default's
  figures on those changes beneath it. Isolated recording and the budget are Gradle-only here:
  camel, dubbo, jsoup and spring-petclinic-maven are Maven projects.
- **Asked, not run:** since this sweep a change that broke no test under the default is only asked
  about with the other recordings, as nothing could be missed on it: 171 of the 441 with the
  isolated recording, 162 of the 400 with the budget. So tests and shares of these two rows count
  what the selection decided. Counted so, 0.13.0's rows were 51.9% and 78.3%.
- **No result for isolated recording:** bitwarden-android, whose test classes, each in a JVM of its
  own, need more time than the job has; and kotest, one of whose tests hangs in a JVM of its own.
  Neither was tried. micrometer is measured again; at 0.13.0 it was not.
- **No result for the budget:** anki-android, duckduckgo-android and iceberg, for want of time in
  the job; kafka-core, not tried; kotest and okhttp.
- **The budget's two rows are not a trend.** At 0.14.0 it recorded with as many JVMs at once as the
  build allows, 1 in most builds, and four times per project; the row is the fourth recording. At
  0.13.0 it was the first one, with 4 JVMs. With fewer JVMs fewer classes fit into the time; how
  much of the difference that explains was not measured.
- **Tests and shares count tests, not time.** The default's median share is 100% because most
  changes still ran the whole suite. A narrowed run also keeps its fixed costs (configuration,
  compilation, JVM start).
- **Recording time** is each project's recording with the setting over its shared recording in the
  same job, the median of those ratios. On the 35 projects measured at both, the isolated
  recording's went from 3.71x to 3.47x (3.48x over all 36). The budget's stayed under twice the
  shared one on all 32 projects; of the first recordings, two test tasks took more than three times
  as long (mockito-junit4 3.36x, a variant of mockito's build, and micronaut-core 3.16x).

### Real commits, per project

The default setting's real-commit figures above, by kind of change and per project, at 0.14.0
(`a27686a`): commits picked from the projects' histories for the kind of change each makes, each
selected against its parent's map and checked against its own full run. Fewer executions is the
share of test executions the selection did not run, pooled; at risk is the tests that fail at a
commit and passed at its parent. One run each, and one to four commits per kind: a row says what
happened on those commits, not what a kind of change usually does.

**The set is new.** 28 commits of 22 projects, where 0.11.0 to 0.13.0 had 17 of 6, 13 of them built
with Maven. So the totals do not compare with
[0.13.0's](history.md#real-commits-at-0130-by-kind-of-change). 12 commits are in both: on each as
many tests ran as at 0.13.0, 23.7% fewer executions over the 12, 0 of 1 missed.

| Kind of change | Commits measured | Narrowed | Test executions selected / full | Fewer executions | Missed of at risk |
|---|--:|--:|--:|--:|--:|
| leaf body | 4 | 1 | 15,084 / 15,239 | 1.0% | 0 of 1 |
| central class | 4 | 0 | 4,531 / 4,531 | 0.0% | 0 of 1 |
| constant or interface | 4 | 1 | 13,116 / 14,632 | 10.4% | none at risk |
| kotlin move | 1 | 0 | 1,253 / 1,253 | 0.0% | none at risk |
| resource | 3 | 0 | 6,688 / 6,688 | 0.0% | none at risk |
| build script | 3 | 1 | 406 / 1,038 | 60.9% | none at risk |
| dependency bump | 3 | 1 | 6,908 / 8,172 | 15.5% | none at risk |
| docs only | 3 | 3 | 445 / 4,787 | 90.7% | none at risk |
| test only | 3 | 1 | 14,892 / 21,435 | 30.5% | none at risk |
| All kinds | 28 | 8 | 63,323 / 77,775 | 18.6% | 0 of 2 |

| Project | Commits measured | Test executions selected / full | Fewer executions | Missed of at risk |
|---|--:|--:|--:|--:|
| armeria | 1 | 845 / 845 | 0.0% | none at risk |
| commons-io | 2 | 12,218 / 12,218 | 0.0% | none at risk |
| duckduckgo-android | 1 | 7,645 / 7,645 | 0.0% | none at risk |
| fineract | 1 | 3,297 / 3,297 | 0.0% | none at risk |
| glide | 1 | 1,538 / 1,538 | 0.0% | none at risk |
| grails-core | 1 | 0 / 632 | 100.0% | none at risk |
| grpc-java | 1 | 0 / 1,516 | 100.0% | none at risk |
| jsoup | 4 | 3,437 / 7,123 | 51.7% | 0 of 1 |
| junit5 | 1 | 3,277 / 3,277 | 0.0% | none at risk |
| kestra | 1 | 4,558 / 4,713 | 3.3% | none at risk |
| kotest | 1 | 3,631 / 3,631 | 0.0% | none at risk |
| kotlinx-serialization | 1 | 79 / 79 | 0.0% | none at risk |
| micrometer | 1 | 1,115 / 1,115 | 0.0% | 0 of 1 |
| mockk | 1 | 445 / 1,101 | 59.6% | none at risk |
| moshi | 2 | 1,253 / 2,517 | 50.2% | none at risk |
| opentelemetry-java | 1 | 327 / 327 | 0.0% | none at risk |
| resilience4j | 1 | 249 / 249 | 0.0% | none at risk |
| rxjava | 1 | 7,250 / 13,793 | 47.4% | none at risk |
| shenyu | 2 | 5,988 / 5,988 | 0.0% | none at risk |
| spring-framework | 1 | 2,419 / 2,419 | 0.0% | none at risk |
| spring-petclinic | 1 | 71 / 71 | 0.0% | none at risk |
| spring-security | 1 | 3,681 / 3,681 | 0.0% | none at risk |

No commit was left out. 20 of the 28 commits ran every test: 7 for a changed file yoriwake can tie
to no class, such as a resource or a POM; 4 for an edit of the build or of annotations it could not
judge; 4 as the JVMs had been shared with changed classes; 3 for a changed class the recording could
not tie to a test; and commons-io's two, where JaCoCo's agent did not reach the test JVM. The two
failures at risk, in jsoup and micrometer, were in tests the commits left alone, on commits that ran
every test. Isolated recording was not measured on these commits.

Two more commits were walked because each broke tests it left unchanged; they are in no row above.
commons-io `6c9f737d` narrowed and missed 0 of 179 failures at risk. resilience4j `a8a33164` ran
every test, on the isolated map too, so its one failure could not be missed.

## Before a commit or a push

`yoriwakeRelated` lists the tests that the change since `HEAD` reaches, and names the command that runs
them and [the changed classes no recorded test executes](#changed-code-in-the-list). It runs no test, and writes a file only when asked for one (`--output-dir`, `--html`):

```bash
./gradlew -q yoriwakeRelated
mvn package -DskipTests yoriwake:related
```

```
[yoriwake] :test: 2 of 9 known tests related
[yoriwake]     com.acme.OrderTest: 2 (reaches-change)
[yoriwake]     may run more: changed test classes may hold tests the map has never seen: com.acme.OrderTest
[yoriwake] run: ./gradlew :test -Pyoriwake.select -Pyoriwake.base=HEAD
```

The answer is [`yoriwakeQuery`](../llms.txt)'s, for the same change: `--file`, `--class`, `--patch` and
`--test-task` (`-Dyoriwake.query.files`, `classes`, `patch` and `-Dyoriwake.execution`) work alike. Only what
it is compared with differs: `HEAD`, unless `yoriwake.base` says otherwise. Every commit since the map was
recorded still counts as changed, as in any selecting run. Always use the command it names, never `--tests`
with the listed classes, which would leave out what only the run can find. It names the test tasks of projects
without the plugin too, which run in full. Where no test can be reached, the list ends in `no test to run`. It also
says which tasks the command leaves out (those that start no JVM tests, and on Maven an execution `mvn verify`
does not come to), and of which a failing test would not fail the build (`ignoreFailures`, `testFailureIgnore`).

### Changed code in the list

The list also names each changed class that no recorded test executes, before the command that runs the tests:

```
[yoriwake] changed classes no recorded test executes (map at 3f2a91c07be4): 1
[yoriwake]     com.acme.Discount in src/main/java/com/acme/Discount.java
[yoriwake]     not known of 1 more: class-loaded (1)
[yoriwake]     which lines: ./gradlew yoriwakeChangedCoverage -Pyoriwake.base=HEAD
```

No test ran any code of `Discount` when the map was recorded. This is about whole classes, and an edit to a
comment counts as a change. A class that is not named may have run without the lines you changed. The command in the
last line writes [the report](#changed-code-no-recorded-test-executes) that tells them apart; on Maven it is
`mvn package -DskipTests yoriwake:changed-coverage`. `not known of` counts the changed classes the maps cannot
judge, by the report's `reason`.

A class is named when one test task's map says that no test ran it, and no other task's map says otherwise. The
list names none at all when:

- a test task that has tests has no usable map, as one that only ever runs in CI, or yoriwake does not watch it;
- not every test task was asked: `--test-task`, `-Dyoriwake.execution`, `-pl`, or a build started in one module;
- you added or edited a test since the recording, in any module: it may run the class now (`tests-changed`);
- a task's `pathIgnore` or `notReadByTests` leaves out a changed class source.

It also leaves out a class when another task's map was recorded at another commit and that task's answer does not
mention the class (`maps of other commits`). Each task's own answer is `changedCode` in
[`query.json`](../llms.txt), which says more where the list says nothing.

### Git hooks

The sample builds hold two hooks: [`pre-commit`](../samples/demo/hooks/pre-commit) and
[`pre-push`](../samples/demo/hooks/pre-push). Maven has its own
[`pre-commit`](../samples/demo-maven/hooks/pre-commit) and [`pre-push`](../samples/demo-maven/hooks/pre-push). Copy one into
`.git/hooks` and make it executable, or commit them to a `hooks` directory and run
`git config core.hooksPath hooks` in each clone. They expect the build at the top of the repository. Committed
hooks need the line `hooks/* text eol=lf` in `.gitattributes`: with the line endings git gives text on Windows, a shell
cannot read them.

| Hook | The change | Compared with |
|---|---|---|
| `pre-commit` | What the commit holds | `HEAD` |
| `pre-push` | Every commit the push adds | What the remote branch has; for a new branch, where it left the remote's default branch; for several, the commit all of them have. Where git does not know it, the commit the map was recorded at |

Each lists the tests and lets git go on. With `YORIWAKE_HOOK=run` in the environment it also runs them, and a
failing test refuses the commit or push. Either way a build that fails, as one that does not compile, refuses it.

**They change no file and no git state,** so one that is interrupted or killed leaves your edits as they
were. A build tests the files it finds, though, not the commit. So the run form stops before it builds, and names
the files, where an edited or untracked one is not in the commit or push, one is marked `assume-unchanged` or
`skip-worktree` (a sparse checkout), or a submodule is not checked out. `git stash -u` or a `.gitignore` entry
clears the way for the first two. The list form says that it counts them.

The run form refuses, too, when files or the commit changed while the tests ran, and when the build ignores
test failures. It does not see what git ignores, a file edited and put back while the tests ran, nor, on a file
system that ignores case, a file renamed by its case alone.

`pre-push` tests only what is checked out. It names any other branch of the push, and a deleted one, as not tested.
No hook filters by file type: a build script or a resource can make every test run. `git commit --no-verify` and
`git push --no-verify` pass them by, and git runs no `pre-commit` hook for a merge without conflicts, so leave the
last word to CI.

With [pre-commit](https://pre-commit.com) (tried with 4.7.0). It puts unstaged edits aside itself while its hooks run, and back
afterwards; that is its doing, not that of the hook here, which then sees the commit alone:

```yaml
repos:
  - repo: local
    hooks:
      - id: yoriwake
        name: yoriwake
        entry: hooks/pre-commit
        language: script
        pass_filenames: false
        always_run: true
        verbose: true
```

For a push, install the hook itself: pre-commit does not hand its own push hooks the refs git names, and without
them this one tests nothing, and says so. With lint-staged (tried with 17.7.1), a function, so that the build runs once for all files:

```js
export default { '*': () => 'sh hooks/pre-commit' }
```

#### The `pre-commit` hook

```sh
#!/bin/sh
# Lists the tests this commit's change reaches, or runs them with YORIWAKE_HOOK=run.
# Copy it to .git/hooks/pre-commit and make it executable. It changes no file and no git state.
list='./gradlew -q --console=plain --no-watch-fs yoriwakeRelated'
# Gradle's alone: while it watches the files it can miss an edit made just before, on a Mac.
run_flag=--no-watch-fs

text() { printf '%s\n' "$1"; }
say() { text "[yoriwake] $(basename "$0"): $1"; }
# What the build would find otherwise than in the commit: edited, untracked, or hidden from git's own checks.
beside() {
    state=$(GIT_OPTIONAL_LOCKS=0 git status --porcelain --untracked-files=normal --ignore-submodules=none) &&
        hidden=$(git ls-files -v) || { text "(git could not say)"; return; }
    text "$state" | LC_ALL=C sed -n 's/^.[^ ] //p'
    text "$hidden" | LC_ALL=C sed -n 's/^[a-zS] //p'
    # Only where the index holds a submodule, as this command alone starts a dozen processes.
    case $(git ls-files -s) in
    *'160000 '*) git submodule status 2> /dev/null | LC_ALL=C sed -n 's/^-[0-9a-f]* //p' ;;
    esac
}
# The build asks git about this directory, not about the index of `git commit <file>`.
build() (unset $(git rev-parse --local-env-vars); sh -c "$1")
# The index, which git reads again once the hook has ended.
committed() { git ls-files -s | git hash-object --stdin; }

cd "$(git rev-parse --show-toplevel)" || exit 1
commit=$(committed) || exit 1

case $YORIWAKE_HOOK in
run | '') ;;
*) say "YORIWAKE_HOOK is run or not set"; exit 1 ;;
esac
other=$(beside)
if [ -n "$other" ]; then
    say "these files are not as the commit has them, or git is told not to look at them:"
    text "$other" | LC_ALL=C sed -e 's/^/    /' -e 10q
    if [ "$YORIWAKE_HOOK" = run ]; then
        say "no test was run. Add, ignore or stash them (git stash -u), or pass --no-verify"
        exit 1
    fi
    say "the list below counts them too"
fi

answer=$(build "$list" 2>&1) || { text "$answer"; say "the build failed"; exit 1; }
# By bytes, as the output may hold some that are no text in this locale.
told() { text "$answer" | LC_ALL=C tr -d '\r' | LC_ALL=C sed -n "$1"; }
told 's/^.*\[yoriwake\] /[yoriwake] /p'
[ "$YORIWAKE_HOOK" = run ] || exit 0
if [ -n "$(told '/\[yoriwake\] .*a failing test does not fail this build$/p')" ]; then
    say "no test was run, as the build would not say that one failed"
    exit 1
fi
if [ -n "$(told 's/^.*\[yoriwake\] run: //p')" ]; then
    told 's/^.*\[yoriwake\] run: //p' | while read -r run || [ -n "$run" ]; do
        build "$run $run_flag" < /dev/null || exit 1
    done || exit 1
elif [ -z "$(told '/\[yoriwake\] .*no test to run$/p')" ]; then
    say "the build gave no answer"
    exit 1
fi
# What came meanwhile is in the commit or in the build, but not in both.
other=$(beside)
if [ -n "$other" ] || [ "$(committed)" != "$commit" ]; then
    say "files or the commit changed while the tests ran: $other"
    exit 1
fi
```

#### The `pre-push` hook

```sh
#!/bin/sh
# Lists the tests the commits about to be pushed reach, or runs them with YORIWAKE_HOOK=run.
# Copy it to .git/hooks/pre-push and make it executable. It changes no file and no git state.
list='./gradlew -q --console=plain --no-watch-fs yoriwakeRelated'
base_flag=-Pyoriwake.base
# Gradle's alone: while it watches the files it can miss an edit made just before, on a Mac.
run_flag=--no-watch-fs

text() { printf '%s\n' "$1"; }
say() { text "[yoriwake] $(basename "$0"): $1"; }
# What the build would find otherwise than in the commit: edited, untracked, or hidden from git's own checks.
beside() {
    state=$(GIT_OPTIONAL_LOCKS=0 git status --porcelain --untracked-files=normal --ignore-submodules=none) &&
        hidden=$(git ls-files -v) || { text "(git could not say)"; return; }
    text "$state" | LC_ALL=C sed -n 's/^.. //p'
    text "$hidden" | LC_ALL=C sed -n 's/^[a-zS] //p'
    # Only where the index holds a submodule, as this command alone starts a dozen processes.
    case $(git ls-files -s) in
    *'160000 '*) git submodule status 2> /dev/null | LC_ALL=C sed -n 's/^-[0-9a-f]* //p' ;;
    esac
}
build() (unset $(git rev-parse --local-env-vars); sh -c "$1")
committed() { git rev-parse HEAD; }

cd "$(git rev-parse --show-toplevel)" || exit 1
commit=$(committed) || exit 1
none=$(git hash-object --stdin < /dev/null | tr '0-9a-f' 0)
bases=
last=
while read -r ref sha to remote_sha; do
    # The build tests the files that are checked out, so it can speak for one commit only.
    if [ "$sha" = "$none" ]; then
        say "$to not tested: it is deleted"
    elif [ "$(git rev-parse -q --verify "$sha^{commit}")" != "$commit" ]; then
        say "$ref not tested: it is not checked out"
    # What the remote has already; a new branch is compared with the remote's default branch.
    elif [ "$remote_sha" != "$none" ] && git cat-file -e "$remote_sha^{commit}" 2> /dev/null; then
        bases="$bases $remote_sha"
    else
        bases="$bases refs/remotes/$1/HEAD"
    fi
    last=$to
done
[ -n "$last" ] || say "nothing tested: no ref to push was named"
[ -n "$bases" ] || exit 0
# The commit every one of them has.
base=$(git merge-base --octopus HEAD $bases 2> /dev/null)
if [ -n "$base" ]; then
    list="$list $base_flag=$base"
else
    say "what the remote has is not known here, so this compares with the commit the map was recorded at"
fi

case $YORIWAKE_HOOK in
run | '') ;;
*) say "YORIWAKE_HOOK is run or not set"; exit 1 ;;
esac
other=$(beside)
if [ -n "$other" ]; then
    say "these files are not as the pushed commit has them, or git is told not to look at them:"
    text "$other" | LC_ALL=C sed -e 's/^/    /' -e 10q
    if [ "$YORIWAKE_HOOK" = run ]; then
        say "no test was run. Commit, ignore or stash them (git stash -u), or pass --no-verify"
        exit 1
    fi
    say "the list below counts them too"
fi

answer=$(build "$list" 2>&1) || { text "$answer"; say "the build failed"; exit 1; }
# By bytes, as the output may hold some that are no text in this locale.
told() { text "$answer" | LC_ALL=C tr -d '\r' | LC_ALL=C sed -n "$1"; }
told 's/^.*\[yoriwake\] /[yoriwake] /p'
[ "$YORIWAKE_HOOK" = run ] || exit 0
if [ -n "$(told '/\[yoriwake\] .*a failing test does not fail this build$/p')" ]; then
    say "no test was run, as the build would not say that one failed"
    exit 1
fi
if [ -n "$(told 's/^.*\[yoriwake\] run: //p')" ]; then
    told 's/^.*\[yoriwake\] run: //p' | while read -r run || [ -n "$run" ]; do
        build "$run $run_flag" < /dev/null || exit 1
    done || exit 1
elif [ -z "$(told '/\[yoriwake\] .*no test to run$/p')" ]; then
    say "the build gave no answer"
    exit 1
fi
# What came meanwhile is in the pushed commit or in the build, but not in both.
other=$(beside)
if [ -n "$other" ] || [ "$(committed)" != "$commit" ]; then
    say "files or the pushed commit changed while the tests ran: $other"
    exit 1
fi
```

## For coding agents

The query, its `query.json` and the MCP server are documented in [`llms.txt`](../llms.txt), the
one self-contained page for coding agents. So is `yoriwake_tests_for`, which finds the recorded
tests of a class to read, from the map and without a build; it never says which tests a change needs.
[Integrations](../integrations/README.md) holds a plugin and recipes that bring these tools, and the rules
for using them, to the agents most in use.

### The answer as a page

For a person, the same answer can be written as a page to open in a browser:

```bash
./gradlew yoriwakeQuery --html
mvn package -DskipTests yoriwake:query -Dyoriwake.query.html
```

Each project (on Maven, each module) writes `reports/yoriwake/query/index.html` below its build directory
and prints where it is. With `--output-dir` (`-Dyoriwake.query.outputDir`) the page goes there instead, as
`project-<name>.html`. It is one file without a script, which loads nothing.

Each test task has a section that begins with its outcome:

| It begins with | Meaning |
|---|---|
| `Narrowed: N of M known tests` | A selecting run would leave tests out. The section lists each changed class with the selected tests that ran it, each selected test with its verdict and rules, and what only a real run can add |
| `Full run: every test runs` | It would not, for the reason below it. No test is listed |
| `Declined: every test runs` | yoriwake does not select for this task, for the reason below it |
| `Not answered` | The build made no answer for the task, as with `-x` on Gradle, so take it that every test runs |

`in optimistic mode` or `then filtered` after the outcome says that the run leaves out more than the safe rule does.
Below the outcomes the page names the test tasks it has no answer of: those `--test-task` (`-Dyoriwake.execution`)
left out, and those yoriwake does not watch.

What a changed class did to the run:

| State | Meaning |
|---|---|
| `reached` | The recorded coverage of the selected tests listed with it holds it |
| `own-test-class` | It is a test class of this task, whose known tests run |
| `line-only` | Only its line numbers changed ([line-only changes](#line-only-changes)) |
| `inlined` | It holds only inline functions; the classes that copied them stand in for it |
| `test-output` | It is of this task's test output, a helper for one, and no selected test's own coverage holds it. A test it declares that the map does not know runs |
| `untested` | No recorded test used it, as far as the build and the map can tell |
| `not-covered` | No selected test's own coverage holds it. A test that shared a JVM with it runs by a `shares-jvm-…` rule |
| `runs-everything` | Every test runs. Where this class is a reason for it, that is said |

**The page is a snapshot.** It names `HEAD`, the commit the change was compared with, the map's commit and when it
was written; after another edit or commit, ask again. It says what a run *would* do: which tests ran
and passed is in the run's own report. It lists at most 50 tests for each changed class.

### The done check

`java -jar .gradle/yoriwake-mcp/yoriwake-mcp.jar done-check` (`.yoriwake/yoriwake-mcp/` on Maven; the
MCP tool `yoriwake_done_check`) answers whether somebody who changed the code may say that the tests
pass. `yoriwakeMcpSetup` or `yoriwake:mcp-setup` puts the jar there. It

1. asks the build for its test tasks, as `yoriwakeQuery` does,
2. runs the safe selection in all of them, and in full the JVM test tasks yoriwake does not watch (of a
   project without the plugin, or registered once every project is evaluated): on Gradle `--continue`
   with each test task's name and `--rerun`, on Maven `--fail-at-end verify` with Apache's build cache off, both offline,
   on Gradle with configure on demand off, under which yoriwake declines, and without watching the file system, so
   that [Gradle looks at the files itself](#when-gradle-misses-an-edit) (steps 1 and 2 alike), and
3. compares the project's files before and after that run, and reads what each task of that very run
   [says of itself](#what-a-run-says-of-itself).

`done` is true only when the build succeeded, no file changed meanwhile, and every test task yoriwake
watches says that it passed under the safe selection or a full run, that it holds no test, or that the
build itself skips it, as with `skipITs` in the POM. So it is false after a run in optimistic mode, with a
filter, `-DskipTests` or `-DskipITs` in `.mvn/maven.config`, and where no test ran though there may be some.

| Exit code | `done` | `ran` | Meaning |
|---|---|---|---|
| 0 | true | true | Every test the change needs, of what the build runs, ran, and none failed |
| 1 | false | true | They did not, or nothing says so; `reasons` holds each reason. A build that does not compile is one |
| 2 | false | false | It could not judge: no build or no git, another check running in this build, a jar of another version than the plugin, a run stopped after 88 minutes, a project the build around it does not hold, an unknown argument |

`--json` prints the tool's `structuredContent` instead of text, and `--project <dir>` names another
place to start from than the working directory.

`statement` is the one sentence to pass on. On a yes it also names what the check does not vouch for:

- a test task yoriwake declines or does not watch, which ran in full: the build's exit code alone speaks for it. Where the
  build ignores its failures (`ignoreFailures`, `testFailureIgnore`, `-fn`, or Failsafe without its
  `verify` goal, read as the task ends) or nothing says whether it does, Develocity runs or picks its
  tests, a filter narrows this one run, or nothing says that the task ran or that the build skipped it, that is a no;
- a test task the build itself skips, and a Maven execution `mvn verify` does not come to;
- a module only a Maven profile that is off adds. The project leaves it out of its own `mvn verify`, and
  two profiles may exclude each other, so its presence alone is no reason for a no. [A change in it
  is](#a-module-whose-maven-profile-is-off);
- tests of included builds and of `buildSrc`, and Kotlin Multiplatform's test tasks for JavaScript, Native
  and Wasm, which did not run. Where nothing else ran either, that is a no;
- selected tests that did not execute, tests an assumption ended, and tests a retry passed.

It cannot see a test that was deleted, disabled or left out by the build's own files, tests started by
anything but a Gradle test task, Surefire or Failsafe (Android's instrumented tests, a `JavaExec` task,
another Maven plugin), an execution of a Maven profile that is off, a build in the same
repository that this one does not include, a file edited and put back as it was during the run, one
outside the git repository or in another worktree of it, nor what [recorded coverage does not show](#what-coverage-does-not-record).
Untracked files under the build directories are no change to it, nor is what git ignores. Where the tests
write another file on each run, every check is a no until git ignores it.

What the build and its tests print, and the names of failed tests, stand apart in a block whose marks
carry a token drawn for each answer, so that no test can write itself into the statement. While one check
runs, a second in the same build starts nothing; one that is ended takes its build with it, unless it is
killed outright (`kill -9`). The check costs a configured build for the question,
then the selected tests; the same tree checked again runs them again.

A check that could judge, with a yes or a no, leaves `last-done-check.json` beside the jar: the commit, a
digest of the files as its run left them, `done`, and `moved` where files changed under it. The
[integrations](../integrations/README.md)' opt-in stop hook compares the files with it, so that an agent does
not stop on an edit that no check has seen. The file is no proof of a pass: nothing reads `done` from it, and
anybody can write it.

#### A module whose Maven profile is off

The check runs none of its tests, so a change in it is a no: one not yet committed, one since a map was
recorded, and one since the branch left the default branch of a remote (`refs/remotes/<remote>/HEAD`, which
`git clone` sets). With neither a map nor such a branch nothing tells whether it changed, and that is a no too.
A map tells it by its commit, unless yoriwake declines the execution or `mvn verify` does not come to it; a
commit git does not have counts as a change.

To have its tests run, name the profile in `.mvn/maven.config` or `MAVEN_ARGS` and check again. Once that check
says yes, the profile can be off again until the module has files no check has tested. It needs a no before it:
where the first check has the profile on, the next one with it off is a no over a change all the same. A `mvn
verify` with the profile does not do: the maps do not tell it from one without.

Until then the no stays, whatever is recorded, committed or pushed meanwhile, unless the change is undone and
that is committed. The check keeps a digest of each such module's files in `unbuilt-modules.json` beside the jar.
Where it cannot read that file, or not write it before the tests run, it does not judge.

What it does not notice, though the yes names the module as not built:

- a change that reached the remote's default branch before a check saw the module with exactly those files, once
  every map is newer than it or there is none: it may be anybody's, as after a pull;
- where git knows no default branch of a remote: a change that got a map before a check saw it, by a `mvn verify`
  after the commit or [fetched from another worktree](#several-worktrees-of-one-clone);
- a module that only the POM of such a module names, outside its directory, and one outside the git repository;
- sources beside a second POM in the directory of a module that is built: of that one the POM alone is compared.

## Properties and tasks

Every property, the `yoriwake { }` extension and the registered tasks are listed in
[Commands and properties](commands.md#properties-and-tasks).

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
that died partway, which the next run of the whole task replaces, and a directory with neither predates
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

### From 0.10.0 to 0.11.0

- **Your map is left alone,** but for the next two points. The format stays at 7, and the files a
  trusted-map digest covers are unchanged.
- **JaCoCo `includes` that are more than package prefixes** (`*`, or a wildcard before the end, as in
  `*.core.*`), **other than a `*` alone:** 0.10.0 did not keep what tests read of the classes only such a
  pattern matches, and could leave out a test that reads one without loading it. A map recorded that
  way is refused (`map-records-incomplete`): the first selecting run runs every test and records it
  again, one recorded with a test JVM per class at its next recording. The new map keeps every class
  the test JVMs load, a library's too, so it is larger. Prefixes (`com.acme.core.*`) avoid that.
- **A suite with a test that expects a `StackOverflowError`:** 0.10.0 could stop recording what later
  tests on that test's thread read, when the recursion calls `Class.forName` or reads a stack trace at
  every level, and could then leave one of them out. Nothing in the map shows it, so record the map
  again: run all tests once without `-Pyoriwake.select`, on Gradle with `--rerun`.
- **What waits for the next recording:** a map recorded on Java 24 or later with Spring 7 keeps
  counting the scan's reads as uses, and tests an engine yoriwake does not know runs through a
  `@Suite` (Cucumber) keep the narrower test-class rule, and tests after a load of a native
  library reviewed since 0.10.0 keep running on every change, until each is recorded again. A budgeted
  recording picks its classes anew once.
- **More tests run on the vintage engine and in a `@Suite`,** where 0.10.0 could lose one. A class
  whose runner is not on [the list](#the-vintage-engine) runs whole when one of its tests is to run;
  your own subclass of `BlockJUnit4ClassRunner`, of Spring's or of Robolectric's runner is not on it,
  nor is `DataProviderRunner`. A `@ParameterizedClass` in a JUnit Platform `@Suite` always runs. What
  you do: nothing, or move the class to a runner on the list to run single tests of it.
- **A Gradle build that restores its map in a task, or in the test task's `doFirst`,** now runs
  every test each time (`change-set-stale`): the change set was computed before that map was there.
  What you do: restore the map before the build starts, as a cache step does.
- **A submodule `pathIgnore` lists that holds a build file** (its own `pom.xml` or `build.gradle`
  counts) now runs every test on each bump of it, since git does not say which of its files
  changed. A submodule that holds only data stays ignored.
- **What runs changes without a new flag:** an untracked `.kotlin/` session file no longer forces a
  full run. An edit to a module's own `gradle.properties`, a version bump that renames a sibling
  project's jar, and a build edit where the Develocity plugin is applied are judged by their effect
  on the test task; see [Build file edits](#build-file-edits).
- **Maven:** plain JUnit 4 on Surefire's JUnit 4 providers records a map from its first run. A
  module packaged `apk`, `aar` or `apklib` is declined (`maven-android-packaging`) and runs every
  test.
- **A script that reads `doctor.json`:** its `version` is 2. Run the doctor again before its wizard,
  which refuses a file 0.10.0 wrote.
- **A hand-written CI recipe:** set `YORIWAKE_VERSION` to `0.11.0`, one ordinary cache miss.

### From 0.11.0 to 0.12.0

- **Your map is left alone.** The format stays at 7. A task's first selecting run on 0.12.0 runs
  every test once where its classpath holds a jar an artifact transform wrote, as every Android unit
  test's does, or a jar from outside the build that holds entries for its directories and is read by
  its content, such as an included build's, a `files(...)` one or one in `mavenLocal()`. The first
  bump of a library runs more tests than later ones: every test where they run on the module path,
  elsewhere also those that looked for a name the library's jar did not hold.
- **Record the map once on 0.12.0:** run all tests without `-Pyoriwake.select`, on Gradle with
  `--rerun`; a default branch that records on every push does it by itself. Until then the map lacks
  what 0.11.0 did not record:
  - a project file a test read through a link made where it had read before: a change to that file
    can still leave the test out;
  - which directories of your own jars have an entry of their own: a jar that gains or loses them can
    still leave out a test that asks for one;
  - what the test JVMs listed, so a [new class](#a-new-class) runs every test;
  - on Maven, what each class touched in a test JVM that runs JUnit 4 on Surefire 3.6.1, or is
    reused: most classes run on any change.
- **Pull requests with a [trusted-map list](#who-can-write-the-map-you-restore), yoriwake-action's
  included,** run everything until the default branch has recorded on 0.12.0, as the map's digest
  covers one more file. What you do: merge the upgrade and let the default branch run. Do not purge
  the cache.
- **A build that sets `strict`** runs every test once: this release's new settings are in it.
- **Secrets in the tests' environment:** a map still holds the digests 0.11.0 wrote until you name
  the secrets and record again; see [Secrets in a map](#secrets-in-a-map). On Gradle, a selecting run
  on 0.11.0 also stored the environment's values in the configuration cache. Gradle deletes an entry
  nobody uses for seven days, so there is nothing to do on your machine; delete a CI cache or an
  artifact that holds `.gradle/configuration-cache`.
- **A hand-written CI recipe:** set `YORIWAKE_VERSION` to `0.12.0`, one ordinary cache miss.
- **What runs changes without a new flag (Gradle):** a jar an artifact transform wrote counts by its
  content, not by where Gradle keeps it; see
  [Generated files on the test classpath](#generated-files-on-the-test-classpath).
- **What runs changes without a new flag:** where the tests run on the module path, a library bump
  runs every test when the new version's module descriptor declares something else or it adds a
  package; see [Dependency bumps](#dependency-bumps).

### From 0.12.0 to 0.13.0

Your map is left alone: the format stays at 7, and a map recorded on 0.12.0 keeps narrowing. Pull requests with a
[trusted-map list](#who-can-write-the-map-you-restore), yoriwake-action's included, narrow from it too, so do not
purge the cache. In these cases there is something to do or to know:

- **JaCoCo `includes` written with slashes (`org/acme/**`):** run all tests once without `select`. Until then
  every test runs.
- **Tests that open a generated SQLite database:** record the map once more. A map from 0.12.0 does not know
  which tests opened it, so they can be left out when only that file changes.
- **A script that reads `doctor.json`:** its `version` is 3. Run the doctor again before its wizard, which
  refuses a file an earlier release wrote.
- **`buildOutputStrict` with `secretNames`:** where you listed a file after the recording, a complement
  run runs every test until the map is recorded again.
- **Maven, `jvmArgumentsStrict` with a relative `<workingDirectory>`:** the first selecting run of such a
  module runs every test once more; it narrows once the map is recorded again.
- **Maven, `failIfNoTests`:** a selecting run that is refused, or has no map yet, fails again when no test
  runs, as the build does without yoriwake.
- **Two builds that recorded one checkout at the same time on 0.12.0:** record the map once more. Its tests
  may be held against the environment of the other build.
- **Gradle, the first edit of a build script after the upgrade** can run every test, once, as 0.13.0 compares
  what more tasks write. Nothing to do.
- **Gradle, CI with a build cache, is slower on some pushes.** A push that edits a source file the branch had already
  changed now starts the test tasks of unrelated modules too. When selecting, each starts a test JVM and skips every
  test; when observing, their tests run. Up to 0.12.0 they came from the cache then; a branch's first push, and a push
  that changes a further file, already started them. On 100 small generated modules such a push took 18.5 s when
  selecting, 2.7 s on 0.12.0 (medians of 4 pushes on one Mac). In a checkout you keep between builds nothing changes
  for these modules. The reason: a second edit of a source that a test reads as text now runs that test, and a clean
  checkout cannot tell which modules left the source out before.
- **Gradle, a test task type of your own, or of a plugin,** that overrides a method of `Test`, but for Android's, Kotlin's
  and the IntelliJ Platform's usual ones: a build edit now runs every test of the task ([Build file edits](#build-file-edits)). To narrow such edits, set what the tests need on the
  task and give it the plain `Test` type; record the map once more before you do.
- **Gradle, with the configuration cache on:** `yoriwakeQuery`, `yoriwakeExplain<Task>` and `yoriwakeDoctor` on 0.12.0
  stored the values of the environment in its entry. Gradle deletes an entry nobody uses for seven days; delete a
  CI cache or an artifact that holds `.gradle/configuration-cache` if you ran them there.
- **yoriwake-action:** use `v0.13.0`. The job summary of a pull request then opens with its failing tests, and says
  which of them ran code the pull request changed.
- **A hand-written CI recipe:** set `YORIWAKE_VERSION` to `0.13.0`, one ordinary cache miss.
- **What you added for a limitation of 0.12.0 that is fixed** can go, such as an `alwaysRun` entry for a test other
  TestNG tests depend on, unless your build [retries failed tests](#retrying-failed-tests). The changelog lists [what is still open](../CHANGELOG.md#known-limitations-of-0130).

### From 0.13.0 to 0.14.0

Your map is left alone: the format stays at 7, and a map recorded on 0.13.0 keeps narrowing. Pull requests with a
[trusted-map list](#who-can-write-the-map-you-restore), yoriwake-action's included, narrow from it too, so do not
purge the cache. In these cases there is something to do or to know:

- **Gradle, `org.gradle.configureondemand=true` or `--configure-on-demand`:** every run is a full run now, as it says. Give
  the runs that record or select `-Dorg.gradle.configureondemand=false`.
- **Maven, a module without JaCoCo** now runs its tests with JaCoCo's agent and records a map
  ([JaCoCo on Maven](#jacoco-on-maven)). Where its tests do not stand an agent, set `jacoco.skip` in the module. A CI
  that builds offline needs the plugin once; without it the module stays declined.
- **yoriwake-action `v0.14.0` selects in a merge queue.** To keep every test running there, add `gh-readonly-queue/*` to
  `fullRunBranches` before you upgrade the action ([Merge queues](#merge-queues)).
- **`isolatedCaptureBudget`, Gradle 8.14 and 9.0 to 9.9:** the results of the picked classes are among the test task's own.
  A CI step that collects those of `<task>YoriwakeIsolated` finds none.
- **A linked git worktree with a `--project-cache-dir` outside it** keeps its maps in a directory of its own there
  ([where](#several-worktrees-of-one-clone)). It records once more, and a CI cache of the old path misses.
- **A sparse checkout, or a clone without its submodules,** that uses the map of a full one runs every test until it
  records its own. So does a clone with submodules that uses the map of one without, such as CI's.
- **A branch still on 0.13.0** that restores a map from 0.14.0 runs every test until it takes the upgrade, as 0.13.0
  does not know what the map says of its machine.
- **A hand-written CI recipe:** set `YORIWAKE_VERSION` to `0.14.0`, one ordinary cache miss.

## Prior art

Feature by feature, with sources: [How yoriwake compares](comparison.md).

- **[Develocity Predictive Test Selection](https://docs.develocity.ai/predictive-test-selection/)**
  (Gradle and Maven, commercial). Learns from build history which tests are likely to fail; falls back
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
