# Commands and properties

One entry per thing you run, in the order a build meets them: what it answers, when to use it, the
Gradle and Maven forms, and what it prints. Every rule behind an entry is in the
[reference](reference.md); [getting started](getting-started.md) walks them in order. The full
property, extension and task tables are [at the end](#properties-and-tasks).

Nothing is skipped unless a run carries the select flag.

## Doctor

- **Answers:** what yoriwake will make of this build, before any test runs.
- **Use it:** after adding the plugin, and again after the first recording, when it adds what the
  map shows.
- **Gradle:** `./gradlew yoriwakeDoctor` (one task: `yoriwakeDoctor<Task>`);
  `./gradlew yoriwakeDoctor --replay` adds the settings measured on your last commits.
- **Maven:** `mvn package -DskipTests yoriwake:doctor`.

One block per test task, each finding `ok`, `widens`, `narrows` or `BLOCKS`, with what to do next:

```
[yoriwake] :test
[yoriwake]   BLOCKS  in-JVM parallel execution is enabled via src/test/resources/junit-platform.properties, and the plugin refuses to capture under it
[yoriwake]           -> Parallel FORKS (maxParallelForks) are unaffected and remain safe. Or an opt-in lifts this at a cost; see "Opt-ins that run fewer tests"
```

It runs no test and writes `doctor.json` beside the map. Once there is a map it ends with
[what each setting would change](reference.md#what-each-setting-would-change).
[Checking a build before its first run](reference.md#checking-a-build-before-its-first-run).

## Audit

- **Answers:** how far a change to one class reaches on this suite, and what stops selection from
  narrowing it. Most answers are refusals, not low numbers.
- **Use it:** after the first recording, before trusting selection.
- **Gradle:** `./gradlew yoriwakeAuditTest`. **Maven:** `mvn yoriwake:audit`.

It reads the map, runs no test and counts tests, not seconds: whether recording repays its cost it
answers only from two timings you supply (`yoriwake.audit.measureToll`, see the
[properties](#properties-and-tasks)). It writes `audit.json` beside the map.
[What widens selection](reference.md#what-widens-selection).

## Survey

- **Answers:** where the suite has room to tidy up: which tests share every class they run, which have
  no coverage recorded, and which classes one test, or only slow tests, ran.
- **Use it:** when you look after the suite, not on every build.
- **Gradle:** `./gradlew yoriwakeSurveyTest`. **Maven:** `mvn yoriwake:survey`.

It reads the map, runs no test, and writes Markdown and JSON under `build/reports/yoriwake/survey/`
(`target/` on Maven). It says what each list cannot see, and never what a test is worth.
[Test suite survey](reference.md#test-suite-survey).

## Rank

- **Answers:** which tests and test classes take longest, and which tests failed.
- **Use it:** to pick what to speed up or fix.
- **Gradle:** `./gradlew yoriwakeRankTest`. **Maven:** `mvn yoriwake:rank`.

It reads the map and the last run's failures, runs no test, and writes Markdown and JSON under
`build/reports/yoriwake/rank/` (`target/` on Maven). It reads each test's latest outcome alone, so it
does not say how often a test failed. [Slowest and failed tests](reference.md#slowest-and-failed-tests).

## Savings

- **Answers:** what selecting runs left out over the last weeks, which failures another run found in
  it, and about how much test time that is.
- **Use it:** to show what selection does for a team, and to see what it may have missed.
- **Gradle:** `./gradlew yoriwakeSavingsTest`. **Maven:** `mvn yoriwake:savings`.

It reads what yoriwake kept of each run, runs no test, and writes Markdown and JSON under
`build/reports/yoriwake/savings/` (`target/` on Maven), failures first. The time is an estimate, not
how much sooner a build ended. A selecting run prints the time of the tests it left out itself and names
this command. [What selection left out](reference.md#what-selection-left-out).

## Changed coverage

- **Answers:** which changed lines no recorded test executes, and which recorded tests run each changed class.
- **Use it:** on a pull request, after a run that records it.
- **Gradle:** `./gradlew yoriwakeChangedCoverage`. **Maven:** `mvn yoriwake:changed-coverage`, after `mvn verify`.

It reads the maps, runs no test, and writes `changed-coverage.md` and `.json` under
`build/reports/yoriwake/` of the root project (`target/` on Maven). It can
[fail a build](reference.md#failing-a-build) when asked.
[Changed code no recorded test executes](reference.md#changed-code-no-recorded-test-executes).

## Before a commit or a push

- **Answers:** which tests the change since `HEAD` reaches, the command that runs them, and which changed
  classes no recorded test executes.
- **Use it:** by hand, or from the git hooks it comes with.
- **Gradle:** `./gradlew -q yoriwakeRelated`. **Maven:** `mvn package -DskipTests yoriwake:related`.

It runs no test, and writes a file only when asked for one.
[Before a commit or a push](reference.md#before-a-commit-or-a-push).

## Start a new git worktree from another one's map

- **Does:** copies the map another worktree of the clone recorded, so that a new worktree's first
  selecting run selects; or says why it copied none.
- **Use it:** in a new worktree, before its first test run and in a build of its own.
- **Gradle:** `./gradlew yoriwakeFetchMaps`. **Maven:** `mvn package -DskipTests yoriwake:fetch-map`.

[Several worktrees of one clone](reference.md#several-worktrees-of-one-clone).

## Observe

- **Answers:** what selection would have skipped on this change, and any failure it would have
  missed, while every test still runs.
- **Use it:** for the next few changes after recording, until it shows no would-be miss.
- **Gradle:** `./gradlew test -Pyoriwake.observe`. **Maven:** `mvn verify -Dyoriwake.observe`.

One console line per run, and `observation.json` beside the map:

```
[yoriwake] :test observed: selection would have narrowed; 2 tests failed, 1 of them kept; 1 would-be miss; 41 tests would have been skipped, ...
```

[Observing before you select](reference.md#observing-before-you-select).

## Select

- **Answers:** runs only the tests the change reaches; anything it cannot prove safe to skip runs.
- **Use it:** once observing shows no would-be miss.
- **Gradle:** `./gradlew test -Pyoriwake.select`. **Maven:** `mvn verify -Dyoriwake.select`.
- **On every save:** `./gradlew -t test -Pyoriwake.select`; on Maven, a file watcher
  ([Continuous builds](reference.md#continuous-builds)).

It prints what it decided; `decisions.tsv` beside the map holds one row per test with its verdict
and rule. `yoriwakeExplainTest` (`mvn package -DskipTests yoriwake:explain`) says what would run
for the change in front of you, and which class forces a full run if one does.

```
[yoriwake] :test selecting against 6aa07c0 (merge base with the branch upstream): 1 changed classes, 0 paths coverage cannot see
[yoriwake] :test of 593 tests discovered: reaches-change=47 not-known-to-pass=5 skipped=541
```

[What it prints](reference.md#what-it-prints),
[when it refuses to select](reference.md#when-it-refuses-to-select).

## Replay

- **Answers:** for each of your last commits, which tests a selecting run would have run, and
  whether any test the commit broke would have been skipped.
- **Use it:** to judge selection on your own history before adopting it.
- **Gradle:** `./gradlew -I yoriwake.init.gradle.kts yoriwakeReplay --commits 10` (the init script
  is the release's, fetched as in the trial below). **Maven:** `mvn yoriwake:replay
  -Dyoriwake.replay.commits=10`.

It works in a temporary git worktree, so your checkout, map and daemons are left alone, and costs
one full run per commit. Misses are counted only when the commit caused the failure; what the
re-runs cannot settle is listed as undetermined, never as caught.
[Replay your own history](reference.md#replay-your-own-history).

## Trial

- **Answers:** does yoriwake apply to this build and record every test task, without editing
  the build.
- **Use it:** before adding the plugin.
- **Gradle:** the release's `yoriwake.init.gradle.kts`, its checksum verified, with
  `-Pyoriwake.trial yoriwakeTrial`, as
  [Try it without editing your build](reference.md#try-it-without-editing-your-build) gives it.
  **Maven:** `mvn io.github.zeuspizza:yoriwake-maven-plugin:<version>:trial`, which builds `HEAD`
  in a worktree and writes `target/yoriwake-trial/`.

It runs every test task once in full, leaves your working tree as it was, writes
`build/yoriwake-trial/trial.json` and `trial.md`, prints one line per task and ends with
`TRIAL: PASS` or `TRIAL: FAIL (<reason>)`. Each task is `recorded`, `declined`, `not-recorded` or
`no-tests`. Above that it prints [what each setting would change](reference.md#what-each-setting-would-change);
it never says what yoriwake would save.

## Running what a selection skipped

- **Answers:** runs exactly the tests the selecting run at this commit left out, so the two
  together run every test once, for less than running everything a second time.
- **Use it:** later in the same pipeline as a pull request's selecting run, such as after merge.
- **Gradle:** `./gradlew test -Pyoriwake.select`, then `./gradlew test -Pyoriwake.complement`
  (`-Pyoriwake.complement=<dir>` reads the record from another job's saved map).
  **Maven:** `mvn verify -Dyoriwake.select`, then `mvn verify -Dyoriwake.complement`.

A complement run uses the record only when it ran on the same code, classpath and configuration;
otherwise it runs everything and names why (`complement-no-record`,
`complement-record-mismatch`). [Running what a selection skipped](reference.md#running-what-a-selection-skipped).

## The off switch

- **Answers:** nothing; it leaves the build entirely alone: nothing scoped, injected, captured or
  selected.
- **Use it:** to rule yoriwake out when a build misbehaves, or to time the uninstrumented build.
- **Gradle:** `-Pyoriwake.disabled`, or `enabled = false` in the `yoriwake { }` block.
  **Maven:** `-Dyoriwake.enabled=false`.

To run the whole suite once while keeping the map, use `-Pyoriwake.fullRun` instead
([Forcing a full run](reference.md#forcing-a-full-run)).

## Properties and tasks

Every property is a Gradle project property: `-P<name>` on the command line or in
`gradle.properties`, except `yoriwake.mode`, which only the command line may set. A switch is on when bare (`-Pyoriwake.select`) or `true`, off when absent or
`false`; any other value fails the build.

| Property | Meaning |
|---|---|
| `yoriwake.select` | Select. Without it nothing is ever skipped; a run only captures. |
| `yoriwake.fullRun` | On a selecting run, run every test and record the map instead. See [Forcing a full run](reference.md#forcing-a-full-run). |
| `yoriwake.observe` | Run every test, record the map, and report what selection would have left out. Not with `yoriwake.select`. See [Observing before you select](reference.md#observing-before-you-select). |
| `yoriwake.complement[=<dir>]` | Run every test but those the selecting run at this commit ran, from this build's record or from a saved `.gradle/yoriwake` in `<dir>`. Not a switch: bare or `true` reads this build's own record, `false` is off, any other value is a directory. Not with `yoriwake.select` or `yoriwake.observe`. See [Running what a selection skipped](reference.md#running-what-a-selection-skipped). |
| `yoriwake.mode=safe\|optimistic` | On a selecting run, `optimistic` drops the shared-JVM windows the change opens and usually runs fewer tests than the safe rule. Command line only. See [Optimistic mode](reference.md#optimistic-mode). |
| `yoriwake.base=<ref>` | What to diff against. Defaults to the merge base with the branch upstream, widened to the map's age. Must be a single commit, not a range. |
| `yoriwake.alwaysRun=<glob>[,<glob>…]` | Tests that may never be skipped, for this run: as `alwaysRun`'s entries. |
| `yoriwake.trustedMaps=<file>` | Narrow only from a map whose digest the file lists. See [Who can write the map you restore](reference.md#who-can-write-the-map-you-restore). |
| `yoriwake.disabled` | Leave the build entirely alone: nothing scoped, injected, captured or selected. |
| `yoriwake.trial` | Through the init script: run every test task in full, recording, and report whether each recorded. See [Try it without editing your build](reference.md#try-it-without-editing-your-build). Refuses `yoriwake.select` and `yoriwake.observe`. |
| `yoriwake.narrowPlainRunners` | Let a selecting run of a plain JUnit 4 task leave out whole test classes. Overrides the build's `narrowPlainRunners`; `=false` turns it off. See [Narrowing plain JUnit 4 by class](reference.md#narrowing-plain-junit-4-by-class). |
| `yoriwake.narrowDependencies` | Judge a changed build file by its text when the map records no test inputs. Overrides the build's `narrowDependencies`; `=false` turns it off. See [Dependency bumps](reference.md#dependency-bumps). |
| `yoriwake.narrowLineOnlyChanges` | Let a selecting run narrow an edit that changes only comments, blank lines or line breaks. Overrides the build's `narrowLineOnlyChanges`; `=false` turns it off. See [Line-only changes](reference.md#line-only-changes). |
| `yoriwake.testWrittenPathsUnread` | Let a selecting run leave out an untracked file the recording saw and no test read, such as a log the tests write into the source tree. Overrides the build's `testWrittenPathsUnread`; `=false` turns it off. See [Files the tests write and never read](reference.md#files-the-tests-write-and-never-read). |
| `yoriwake.looseSourcesUnread` | Let a selecting run leave out a tracked source file in no source set, such as a `.jbang/` script, that no class or build script names. Overrides the build's `looseSourcesUnread`; `=false` turns it off. See [Source files in no source set](reference.md#source-files-in-no-source-set). |
| `yoriwake.failFastOrder` | Have a selecting run start with the JUnit Jupiter tests that reach the change, the shortest first; the same tests run. A build that sets `failFastOrder = false` is not overridden. See [Fail-fast order](reference.md#fail-fast-order). |
| `yoriwake.namedTestsHint` | `=false` leaves out the line that says, after a run of tests named with `--tests`, that other recorded tests ran the changed classes too. Overrides the build's `namedTestsHint`. `-D` on Maven. See [After a run of tests you named](reference.md#after-a-run-of-tests-you-named). |
| `yoriwake.maxUncoveredChangedLines` | `=<n>` fails `yoriwakeChangedCoverage` when a module has more changed lines than this that a recording of the checked-out commit shows no test executes. Overrides the build's `maxUncoveredChangedLines`. `-D` on Maven. See [Failing a build](reference.md#failing-a-build). |
| `yoriwake.carryCoverage` | Gives the build's own JaCoCo report, on a run that leaves tests out, what those tests covered when the map was recorded, in a file and a JaCoCo session of its own. On the recording run too. Overrides the build's `carryCoverage`. `-D` on Maven. See [The coverage of left-out tests](reference.md#the-coverage-of-left-out-tests). |
| `yoriwake.reportDeselected` | Adds the tests a selecting run leaves out to the build's own JUnit XML report, as skipped tests under the names they have when they run. Overrides the build's `reportDeselected`. `-D` on Maven. See [Left-out tests in the JUnit XML report](reference.md#left-out-tests-in-the-junit-xml-report). |
| `yoriwake.isolatedCapture` | Record the map with a fresh test JVM per test class. Slower to record, narrower to select; a selecting run is unchanged. See [Recording each test class in its own JVM](reference.md#recording-each-test-class-in-its-own-jvm). For one job, not every build: [when to record in isolation](reference.md#when-to-record-in-isolation). |
| `yoriwake.isolatedCaptureForks=<N>` | With `yoriwake.isolatedCapture`: run up to `<N>` test JVMs at a time, or the machine's processors for `cores`, while recording in isolation; never fewer than the build's own. With `yoriwake.isolatedCaptureBudget`: on how many the picked classes run, 4 by default. Off by default, and does nothing without one of the two. See [Recording each test class in its own JVM](reference.md#recording-each-test-class-in-its-own-jvm). |
| `yoriwake.isolatedCaptureBudget=<n>x` | Let a recording run take up to n times a shared recording, wall clock, and record the test classes the previous map ranks widest each in its own JVM. `1x` (the default) is off; `isolatedCapture` wins. See [Isolating only the widest classes, within a budget](reference.md#isolating-only-the-widest-classes-within-a-budget). |
| `yoriwake.recordSequentially` | Record a suite that runs tests in parallel inside one JVM by running them one at a time; selecting runs keep its parallel scheduling. Overrides the extension's `recordSequentially`. |
| `yoriwake.loadedClassesStrict` | Record no list of the classes the test JVMs loaded, so a change to a class no test executes runs every test. Overrides the build's `loadedClassesStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.normalizationStrict` | Count a change to what the build's runtime classpath normalization ignores. Overrides the build's `normalizationStrict`; `=false` turns it off. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.nativeReviewedStrict` | Judge every native library load as unreviewed, so each selects every later test in its JVM. Overrides the build's `nativeReviewedStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.editedTestClassStrict` | Let an edit to a test class run every test of its JVM. Overrides the build's `editedTestClassStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.otherModulesStrict` | Count every other module's changed file as a change, even one the task can neither load nor name. Overrides the build's `otherModulesStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.secondEditStrict` | Run a test task again on each further edit of another module's source, where a test of it ran last time. Overrides the build's `secondEditStrict`; `=false` turns it off. Gradle only. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.ideStateStrict` | Count a change to a tracked IDE file (under `.idea`, `.vscode` or `.fleet`, or a `*.iml` file) as any other file's. Overrides the build's `ideStateStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.lineEndingsStrict` | Compare every classpath file, and every tracked file a test opens by its path, by its bytes, one git checks out with `\r\n` too. Overrides the build's `lineEndingsStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.javaAgentStrict` | Run every test of a selecting run whose test JVM starts with a Java agent besides yoriwake's, JaCoCo's and the [reviewed ones](reference.md#reviewed-java-agents). Overrides the build's `javaAgentStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.nestedLauncherStrict` | Never filter a JUnit launcher started while another discovers tests, and run every test when the build switches JUnit Platform listeners off. Overrides the build's `nestedLauncherStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.wrappedActionsStrict` | Run every test of a selecting run whose build wraps the test task's actions. Overrides the build's `wrappedActionsStrict`; `=false` turns it off. Gradle only. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.buildOutputStrict` | Count by content each file under a build directory that the recording saw a test open by its path. Overrides the build's `buildOutputStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.aliasReadsStrict` | Record a read through a mount or drive alias of a directory inside the project under the file's own path. Overrides the build's `aliasReadsStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.jvmArgumentsStrict` | Compare every option of the test JVM (`-Xmx`, `--add-opens`), not only its system properties, and `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` and `_JAVA_OPTIONS`. Overrides the build's `jvmArgumentsStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.zoneAndLocaleStrict` | Compare the machine's own time zone, and on Maven its locale, where the build sets none for the test JVM. Overrides the build's `zoneAndLocaleStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.environmentReadsStrict` | Compare every environment variable the recording's tests read by name, listed in `environmentInclude` or not. Overrides the build's `environmentReadsStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.doFirstEnvironmentStrict` | Compare the test JVM's environment again once the build's own `doFirst` actions of the test task have run. Overrides the build's `doFirstEnvironmentStrict`; `=false` turns it off. Gradle only. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.complementStampStrict` | Have a complement run compare the working directory, the variables the tests read by name and the untracked files they read by path with the selecting run's; set it on both. Overrides the build's `complementStampStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.attributeReadsStrict` | Count a test's query of a file's size, time, type, access or existence as a read of the file. Overrides the build's `attributeReadsStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.jdkInternalsStrict` | Let code that reaches into the JDK's class- or library-loading internals count as having touched every class from there. Overrides the build's `jdkInternalsStrict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.strict` | Turn on every setting that closes a known gap and needs no input; a setting the build sets keeps its value. Overrides the build's `strict`; `=false` turns it off. `-D` on Maven. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `yoriwake.audit.measureToll` | With the audit: answer the payback question from two supplied timings. `-D` on Maven. |
| `yoriwake.audit.instrumentedSeconds=<s>` | With `measureToll`: a full instrumented run's duration. `-D` on Maven. |
| `yoriwake.audit.uninstrumentedSeconds=<s>` | With `measureToll`: the same run with `yoriwake.disabled` (`-Dyoriwake.enabled=false` on Maven). |
| `yoriwake.replay=<dir>` | Where `yoriwakeDoctor` reads a replay's table; default `build/yoriwake-replay`. See [Settings measured on your history](reference.md#settings-measured-on-your-history). |

`yoriwake.internal.*` properties exist for this project's own measurements and are unsupported:
they may change or disappear in any release. One of them, `yoriwake.internal.select.classGranularity`,
runs the whole class of each selected test on the JUnit Platform, a parameterized test or a test
factory included. The class of a test of the vintage engine is not rounded up.

[`scripts/measure-toll.sh`](../scripts/measure-toll.sh) `<dir> <task>` runs both timed builds and
then the audit with them. It runs your suite twice. On a Maven build (a `pom.xml` and no Gradle
wrapper) it takes a goal, `<dir> verify -pl <module>`, runs `./mvnw` or `mvn`, and calls
`mvn yoriwake:audit`; the timings are the whole invocation's, so the audit answers only when it
audits one execution (`-pl`, `-Dyoriwake.execution=<id>`). Both runs keep the build's JaCoCo
agent, so the toll leaves JaCoCo's own cost out; where yoriwake adds the agent, only one run has it
and the toll holds its cost.

The extension, `yoriwake { }` in the build script of each project that applies the plugin:

| Property | Type | Default | Meaning |
|---|---|---|---|
| `enabled` | `Boolean` | `true` | `false` leaves the build entirely alone, as `-Pyoriwake.disabled` does. |
| `alwaysRun` | `List<String>` | empty | Tests that may never be skipped: a class, a method (`Class.method`), a glob, or `@` and an annotation's full name for every test class carrying it. |
| `fullRunBranches` | `List<String>` | empty | Branches on which a selecting run runs every test and records the map instead. See [When to refresh](reference.md#when-to-refresh). |
| `fullRunEveryBuilds` | `Int` | unset | Run every test on a task's Nth build since its last full run, N being this value. |
| `fullRunEveryDays` | `Int` | unset | Run every test once this many days have passed since a task's last full run; with both set, whichever comes first. |
| `notReadByTests` | `List<String>` | empty | Deprecated: use `pathIgnore`. Globs of files no test or build reads: a changed one is no change. |
| `pathIgnore` | `List<String>` | empty | Ant-style globs of paths no test reads: a changed one leaves the change set, unless protected. Matched before the defaults. See [Paths no test reads](reference.md#paths-no-test-reads). |
| `pathIgnoreDefaults` | `Boolean` | `true` | Ignore README, Markdown, AsciiDoc and release-notes files, docs-site sources, API dumps, `docs/`, `.github/`, builds this one does not include and Node projects beside the build without listing them. See [The defaults](reference.md#the-defaults). |
| `pathIgnoreNodeStrict` | `Boolean` | `false` | Keep a Node project's files, which the defaults leave out, whenever a compiled test class names `node`. See [The defaults](reference.md#the-defaults). |
| `stampedFiles` | `List<String>` | empty | Globs of build output on the test classpath stamped on every build that no test depends on: a changed one is no change. A generated `git.properties` is one; the [doctor](reference.md#checking-a-build-before-its-first-run) offers the line where it applies. See [Generated files on the test classpath](reference.md#generated-files-on-the-test-classpath). |
| `stampedConstants` | `List<String>` | empty | `<class>#<field>` compile-time constants stamped on every build that no test depends on: a class whose only change is their values is no change. See [Constants stamped on every build](reference.md#constants-stamped-on-every-build). |
| `environmentInclude` | `List<String>` | empty | Environment variables compared besides `TZ`, `LANG` and `LC_ALL`. See [The environment fingerprint](reference.md#the-environment-fingerprint). |
| `systemPropertyIgnore` | `List<String>` | empty | System properties left out of that comparison. The `git.*` ones git-commit-id-maven-plugin sets are a case; the [doctor](reference.md#checking-a-build-before-its-first-run) offers the line where it applies. Does not keep a secret out of the map: see [Secrets in a map](reference.md#secrets-in-a-map). |
| `secretNames` | `List<String>` | empty | Variables, properties, options and files whose values the map keeps no guessable digest of: under `YORIWAKE_FINGERPRINT_KEY` when it is set, else only whether each is set. See [Secrets in a map](reference.md#secrets-in-a-map). |
| `dependsOn` | `List<String>` | empty | `task=glob` entries: paths a `Test` task's tests depend on where coverage cannot see; a changed one runs that task in full, or with `task=glob{pattern,...}` only the tests the patterns name. |
| `largeChangeThreshold` | `Int` | `5000` | Above this many changed paths, run every test without analysing the change. |
| `narrowPlainRunners` | `Boolean` | `false` | Let a selecting run of a plain JUnit 4 task (`useJUnit()`) leave out whole test classes. |
| `recordSequentially` | `Boolean` | `false` | Record in-JVM parallel suites one test at a time, so they can be selected on. |
| `narrowDependencies` | `Boolean` | `false` | Judge a changed build file by its text when the map records no test inputs. See [Dependency bumps](reference.md#dependency-bumps). |
| `narrowLineOnlyChanges` | `Boolean` | `false` | Let a selecting run narrow an edit that changes only line information. See [Line-only changes](reference.md#line-only-changes). |
| `testWrittenPathsUnread` | `Boolean` | `false` | Let a selecting run leave out an untracked file the recording saw and no test read. See [Files the tests write and never read](reference.md#files-the-tests-write-and-never-read). |
| `looseSourcesUnread` | `Boolean` | `false` | Let a selecting run leave out a tracked source file in no source set that no class or build script names. See [Source files in no source set](reference.md#source-files-in-no-source-set). |
| `failFastOrder` | `Boolean` | unset | Have a selecting run start with the JUnit Jupiter tests that reach the change; the same tests run. `false` holds against the command line. See [Fail-fast order](reference.md#fail-fast-order). |
| `namedTestsHint` | `Boolean` | `true` | Say, after a run of tests named with `--tests`, that other recorded tests ran the changed classes too. It changes nothing else. See [After a run of tests you named](reference.md#after-a-run-of-tests-you-named). |
| `maxUncoveredChangedLines` | `Int` | unset | Fail `yoriwakeChangedCoverage` above this many changed lines of the project that no recorded test executes. See [Failing a build](reference.md#failing-a-build). |
| `carryCoverage` | `Boolean` | `false` | On a run that leaves tests out, give the build's own JaCoCo report what those tests covered when the map was recorded. JaCoCo then stays on in such a run. See [The coverage of left-out tests](reference.md#the-coverage-of-left-out-tests). |
| `reportDeselected` | `Boolean` | `false` | Add the tests a selecting run leaves out to the build's own JUnit XML report, as skipped tests. It raises the report's `tests` and `skipped` counts. See [Left-out tests in the JUnit XML report](reference.md#left-out-tests-in-the-junit-xml-report). |
| `loadedClassesStrict` | `Boolean` | `false` | Record no list of the classes the test JVMs loaded, for a class only a process outside them loads. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `normalizationStrict` | `Boolean` | `false` | Count a change to what the build's runtime classpath normalization ignores, for a test that reads it. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `nativeReviewedStrict` | `Boolean` | `false` | Judge every native library load as unreviewed, for a reviewed library handed a class file, a jar or a generated file as data. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `editedTestClassStrict` | `Boolean` | `false` | Let an edit to a test class run every test of its JVM, for a test class a dependency's code is handed. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `otherModulesStrict` | `Boolean` | `false` | Count every other module's changed file as a change, for a test that reaches one without naming its path. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `secondEditStrict` | `Boolean` | `false` | Run the test task again on each further edit of another module's source, for a test that reads one without naming its path. Gradle only. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `ideStateStrict` | `Boolean` | `false` | Count a change to a tracked IDE file as any other file's, for a test that reads a committed one. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `lineEndingsStrict` | `Boolean` | `false` | Compare every classpath file, and every tracked file a test opens by its path, by its bytes, for a test that asserts a text file's exact bytes. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `javaAgentStrict` | `Boolean` | `false` | Run every test when the test JVM starts with a Java agent besides yoriwake's, JaCoCo's and the [reviewed ones](reference.md#reviewed-java-agents), which can rewrite JDK methods unseen. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `nestedLauncherStrict` | `Boolean` | `false` | Never filter a JUnit launcher started while another discovers tests, and run every test when the build switches JUnit Platform listeners off. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `wrappedActionsStrict` | `Boolean` | `false` | Run every test when the build wraps the test task's actions, which hides what runs after yoriwake's last look. Gradle only. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `buildOutputStrict` | `Boolean` | `false` | Count by content each file under a build directory that a test opens by its path, for a test that reads a generated fixture there. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `aliasReadsStrict` | `Boolean` | `false` | Record a read through a mount or drive alias of a directory inside the project under the file's own path, for a test that reaches generated classpath files that way. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `jvmArgumentsStrict` | `Boolean` | `false` | Compare every option of the test JVM (`-Xmx`, `--add-opens`), not only its system properties, and `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` and `_JAVA_OPTIONS`. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `zoneAndLocaleStrict` | `Boolean` | `false` | Compare the machine's own time zone, and on Maven its locale, where the build sets none for the test JVM. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `environmentReadsStrict` | `Boolean` | `false` | Compare every environment variable the recording's tests read by name, listed in `environmentInclude` or not. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `doFirstEnvironmentStrict` | `Boolean` | `false` | Compare the test JVM's environment again once the build's own `doFirst` actions of the test task have run. Gradle only. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `complementStampStrict` | `Boolean` | `false` | Have a complement run compare the working directory, the variables the tests read by name and the untracked files they read by path with the selecting run's; set it on both. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `attributeReadsStrict` | `Boolean` | `false` | Count a test's query of a file's size, time, type, access or existence as a read of the file, for a test that checks one without opening it. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `jdkInternalsStrict` | `Boolean` | `false` | Let code that reaches into the JDK's class- or library-loading internals count as having touched every class from there. See [Closing the known gaps](reference.md#closing-the-known-gaps). |
| `strict` | `Boolean` | `false` | Turn on every setting that closes a known gap and needs no input, in this project; one the build sets keeps its value. See [Closing the known gaps](reference.md#closing-the-known-gaps). |

For example:

```kotlin
yoriwake {
    enabled = false                        // same as -Pyoriwake.disabled
    alwaysRun.add("com.acme.FlakyTest")    // a class, a method (Class.method), or a glob
    alwaysRun.add("@org.testcontainers.junit.jupiter.Testcontainers") // every class carrying it
    fullRunBranches.add("main")            // a selecting run here runs everything; see CI
    fullRunEveryBuilds = 20                // every 20th build of a task runs everything; off by default
    fullRunEveryDays = 7                   // or a week after the last full run, whichever first
    notReadByTests.addAll("docs/*", "*.md") // changed files no test or build reads: no change
    pathIgnore.addAll("docs/**", "**/*.md") // paths no test reads, protected and logged
    environmentInclude.add("DB_MODE")      // a variable compared besides TZ, LANG and LC_ALL
    systemPropertyIgnore.add("build.number") // a property left out of that comparison
    dependsOn("integrationTest", "/docker/**") // a changed compose file runs integrationTest in full
    dependsOn("test", "src/main/**", "*ContainerIT") // a changed class also runs those tests
    largeChangeThreshold = 20000           // more changed paths than this run everything
}
```

On Maven the settings are elements of the plugin's `<configuration>`, and each list takes one child
element per entry, whatever that element is called ([Maven](reference.md#maven)):

```xml
<configuration>
  <pathIgnore><path>docs/**</path><path>**/*.md</path></pathIgnore>
  <alwaysRun><pattern>com.acme.FlakyTest</pattern></alwaysRun>
  <dependsOn><entry>default-test=/docker/**</entry></dependsOn>
</configuration>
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
globs; see [Files written into the source tree](reference.md#files-written-into-the-source-tree). A listed glob
also covers files added under it later, and a listed directory of generated sources no longer
forces a run when they change, nor gets the checks a changed source gets (annotations, constants):
list one only if no test depends on what is generated in it.

`pathIgnore` does the same job with guards; see [Paths no test reads](reference.md#paths-no-test-reads).

`alwaysRun` also takes `@` and an annotation's full name,
`alwaysRun.add("@org.testcontainers.junit.jupiter.Testcontainers")` (on Maven
`<pattern>@org.testcontainers.junit.jupiter.Testcontainers</pattern>`, on the command line
`-Pyoriwake.alwaysRun=@...`): it pins every test class that carries the annotation, on the class
itself, on a superclass, interface or enclosing class whatever `@Inherited` says, or as a
meta-annotation of one of those. A nested annotation is written `@com.acme.Outer$Slow` or
`@com.acme.Outer.Slow`; a `*` fails the build. The annotations are read from the class files, so
no class is loaded for it. A test class whose class file, or a supertype's, cannot be read is
pinned while such an entry is set, and the pins line counts it. An annotation most tests carry,
such as `@SpringBootTest` in a Spring Boot suite, pins most of the suite; the pins line says how
many tests were pinned. An entry that pins nothing is reported as a pattern is. A test method's own
annotations do not count.

`dependsOn` declares what coverage cannot see a test depend on: a compose file handed to a
container, migrations a database runs, fixtures another process reads. Each entry is a `Test` task
of the project and an Ant-style glob, relative to the project or, with a leading `/`, to the root
project: `*` and `?` within a directory, `**` as a whole segment for any number of directories. A
changed path an entry matches runs that task in full, whatever else the change holds; a single test
or class declares the same with `@Tag("yoriwake-depends-on:<glob>")`, which selects it when such a
path changes; such a test is left out of the console's `of N tests discovered` count, and
`decisions.tsv` gives it the reason `DECLARES_CHANGED_PATH`. An entry can name those tests from the
build instead, without a tag in each: `dependsOn("test", "src/main/**", "*ContainerIT")` adds
`test=src/main/**{*ContainerIT}`, and a changed path
its glob matches runs the tests whose names a pattern matches (a class, `Class.method`, or a glob
over names, as `alwaysRun` takes them; not an annotation), with the same reason, while the rest of
the task is selected as usual. That reaches generated, third-party and plain JUnit 4 tests, which
carry no tag. A pattern that names no test of the task is named after a selecting run, once
however many test JVMs ran it; an empty pattern or one naming every test fails the build. Maven's
`<dependsOn>` takes the same form by execution id,
`<entry>default-test=src/main/**{*ContainerIT}</entry>`. It narrows only a change that would not run
everything anyway: a path no class is compiled from (a fixture, a migration) still runs every test
unless `pathIgnore` leaves it out. A declaration can
only cause more tests to run. An entry that matches every path, or names no `Test` task of its
project, fails the build. One or a tag whose glob matches no file the repository tracks or holds untracked (and not
ignored, nor below a module's build directory) protects nothing, so a selecting run and `yoriwakeExplain<Task>` (`yoriwake:explain` on
Maven) warn about it, naming the
entry and its task, or the tag, a test class carrying it and how many do; they never fail the
build. Tags are seen only by the test JVM, so explain reports them as the last test run saw them.

`environmentInclude`, `systemPropertyIgnore` and `secretNames` take names, `*` matching any characters; an empty
entry or one of only `*` fails the build. See [The environment
fingerprint](reference.md#the-environment-fingerprint).

A test's own source can pin it with `@Tag("yoriwake-always-run")`, with nothing on the compile
classpath.

A JUnit Platform `@Suite` class can carry this tag or `yoriwake-depends-on:<glob>`, and an `alwaysRun`
or scoped `dependsOn` pattern can name it: each holds for every test the suite runs, those of a suite
inside it included, and so does a wildcard that matches the suite's name. One on a member holds for
that member alone. The suite's tags are read from its class file; when that, or a supertype's, cannot
be read, its tests run.

Tasks, registered per `Test` task (`<Task>` is its capitalised name, e.g. `yoriwakeAuditTest`):

| Task | Meaning |
|---|---|
| `yoriwakeDoctor<Task>` | What yoriwake will make of this task, and what to change, [before its first run](reference.md#checking-a-build-before-its-first-run) and after. Runs no tests. Registered even on a task the plugin declined; `yoriwakeDoctor` runs it for every test task of the project. |
| `yoriwakeAudit<Task>` | The suite's shape from its map, and every blocker with its remedy. Runs no tests. Registered even on a task the plugin declined. With several in one build, the last adds what the whole build's audits say of the payback. |
| `yoriwakeSurvey<Task>` | Which tests share every class they run, which have no coverage recorded, and which classes one test or only slow tests ran, [from the map](reference.md#test-suite-survey). Runs no tests; `--top` sets the rows of each list. Registered even on a task the plugin declined. |
| `yoriwakeRank<Task>` | The slowest tests and test classes by recorded duration, and the tests that failed, [from the map](reference.md#slowest-and-failed-tests). Runs no tests; `--top` as above. Registered even on a task the plugin declined. |
| `yoriwakeSavings<Task>` | What selecting runs left out, the failures other runs found in it and an estimate of its test time, [from the runs yoriwake kept](reference.md#what-selection-left-out). Runs no tests; `--days` sets how far back it looks, `--runs` adds the runs of other checkouts. Registered even on a task the plugin declined. |
| `yoriwakeExplain<Task>` | What selection would do about the current change, and which class forces a full run if one does. Compiles what the test task compiles, and runs no tests. |
| `yoriwakeFetchMap<Task>` | Copies the map another git worktree of the clone holds for this task, for [a new worktree's first selecting run](reference.md#several-worktrees-of-one-clone). Compiles what the test task compiles, runs no tests and never fails the build; `yoriwakeFetchMaps` runs it for every test task of the project. |
| `yoriwakeDecode<Task>` | Decodes a run's records into the map. A finalizer of the test task; you do not call it. |
| `<task>YoriwakeIsolated` | With `-Pyoriwake.isolatedCaptureBudget`: runs the test classes the budget picked, each in its own JVM, where the test task cannot run them itself; skipped elsewhere. A finalizer of the test task; you do not call it. |

Per project: `yoriwakeQuery`, which answers for every test task of the project through each one's
`yoriwakeQuery<Task>` (see [For coding agents](../llms.txt)), with `--html` also
as [a page](reference.md#the-answer-as-a-page), and `yoriwakeRelated`, which lists that answer for
[a commit or a push](reference.md#before-a-commit-or-a-push); on the root project,
`yoriwakeMcpSetup` and `yoriwakeChangedCoverage` (see
[Changed code no recorded test executes](reference.md#changed-code-no-recorded-test-executes)); through the init script, `yoriwakeReplay` (see [Replay your own history](reference.md#replay-your-own-history)),
and with `-Pyoriwake.trial` also `yoriwakeTrial` and `yoriwakeTrialReport` on the root project. One task per project rather than per test task, so `./gradlew yoriwakeQuery
--file x` reaches every project without naming its test tasks.
