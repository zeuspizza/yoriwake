<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/logo.gif">
    <img src="docs/images/logo.svg" alt="yoriwake" width="160">
  </picture>
</p>

<h1 align="center">yoriwake</h1>

<p align="center">
  <a href="#how-it-works"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/card-coverage-dark.svg">
    <img alt="Per-test coverage, recorded with JaCoCo" src="docs/images/card-coverage.svg">
  </picture></a>
  <a href="#ci"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/card-builds-dark.svg">
    <img alt="Gradle and Maven, and a GitHub Action" src="docs/images/card-builds.svg">
  </picture></a>
  <a href="#why"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/card-local-dark.svg">
    <img alt="Local only: no server, no account" src="docs/images/card-local.svg">
  </picture></a>
  <a href="docs/reference.md#what-each-setting-buys-measured"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/card-missed-dark.svg">
    <img alt="0 of 883 provoked failures missed on 92 generated edits" src="docs/images/card-missed.svg">
  </picture></a>
  <a href="docs/reference.md#real-commits-per-project"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/card-skipped-dark.svg">
    <img alt="18.6% of test executions skipped on 28 real commits" src="docs/images/card-skipped.svg">
  </picture></a>
</p>

<p align="center">
  <a href="https://plugins.gradle.org/plugin/io.github.zeuspizza.yoriwake"><img alt="Gradle Plugin Portal" src="https://img.shields.io/gradle-plugin-portal/v/io.github.zeuspizza.yoriwake?label=gradle%20plugin"></a>
  <a href="https://central.sonatype.com/artifact/io.github.zeuspizza/yoriwake-maven-plugin"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/io.github.zeuspizza/yoriwake-maven-plugin?label=maven%20plugin"></a>
  <a href="https://github.com/zeuspizza/yoriwake-action"><img alt="GitHub Action" src="https://img.shields.io/github/v/release/zeuspizza/yoriwake-action?label=action"></a>
  <a href="docs/reference.md#supported-matrix"><img alt="Gradle 8.14+, Maven 3.9+" src="https://img.shields.io/badge/builds-gradle%208.14%2B%20%C2%B7%20maven%203.9%2B-informational"></a>
  <a href="docs/reference.md#supported-matrix"><img alt="JDK 21+ for the build, 11+ for tests" src="https://img.shields.io/badge/jdk-21%2B%20build%20%C2%B7%2011%2B%20tests-informational"></a>
  <a href="LICENSE"><img alt="Licence: Apache-2.0" src="https://img.shields.io/badge/licence-Apache--2.0-blue"></a>
  <a href="https://github.com/zeuspizza/yoriwake/actions/workflows/verify.yml"><img alt="CI" src="https://github.com/zeuspizza/yoriwake/actions/workflows/verify.yml/badge.svg"></a>
  <a href="https://github.com/zeuspizza/yoriwake/actions/workflows/codeql.yml"><img alt="CodeQL" src="https://github.com/zeuspizza/yoriwake/actions/workflows/codeql.yml/badge.svg"></a>
  <a href="CONTRIBUTING.md#coverage"><img alt="Line coverage, as the build gates it" src="https://img.shields.io/badge/line%20coverage%20%28gated%29-plugin%20%E2%89%A5%2094%25%20%C2%B7%20agent%20%E2%89%A5%2089%25-brightgreen"></a>
  <a href="SECURITY.md#verifying-a-release"><img alt="SLSA Build Level 2" src="https://slsa.dev/images/gh-badge-level2.svg"></a>
</p>

<p align="center">
  Run only the tests your change can affect.<br>
  <a href="https://zeuspizza.github.io/yoriwake/">zeuspizza.github.io/yoriwake</a>
</p>

**yoriwake** (選り分け, *yo-ri-wa-ke*, Japanese for sorting out) is a Gradle plugin and a Maven build
extension that records which code each test executes, then on later runs skips the tests your
change does not affect. When it cannot prove that skipping is safe, it runs the whole suite and
tells you why. It runs locally, inside your build: no service, no account.

## Quick start

Four steps; nothing is skipped until the last. [Getting started](docs/getting-started.md) walks
through each on Gradle and Maven, with what each prints.

1. **Doctor:** what yoriwake will make of this build, before any test runs.
2. **Record:** one plain test run, which records which code each test executes. The first ends with a
   table of what each setting would change on your project, what it can miss and what it costs.
3. **Observe:** run the next few changes with `observe`: every test still runs, and it reports what
   selection would have skipped and any failure it would have missed.
4. **Select:** once observing shows no miss.

### Gradle

```kotlin
plugins {
    java
    jacoco
    id("io.github.zeuspizza.yoriwake") version "0.14.0"
}
```

```bash
./gradlew yoriwakeDoctor            # 1. doctor
./gradlew test                      # 2. record
./gradlew test -Pyoriwake.observe   # 3. observe
./gradlew test -Pyoriwake.select    # 4. select
```

### Maven

In the build plugins of the POM every module inherits from, usually the root POM (in a build whose
root only aggregates, the shared parent):

```xml
<plugin>
  <groupId>io.github.zeuspizza</groupId>
  <artifactId>yoriwake-maven-plugin</artifactId>
  <version>0.14.0</version>
  <extensions>true</extensions>
</plugin>
```

From 0.14.0 it needs nothing else: a module without JaCoCo gets its agent from yoriwake, and one with a
JaCoCo of its own keeps it ([JaCoCo on Maven](docs/reference.md#jacoco-on-maven)). Before, the POM needs
JaCoCo's `prepare-agent` too (`prepare-agent-integration` for Failsafe). The flags are `-D` properties with the Gradle
names ([Maven](docs/reference.md#maven)).

```bash
mvn package -DskipTests yoriwake:doctor    # 1. doctor
mvn verify                                 # 2. record
mvn verify -Dyoriwake.observe              # 3. observe
mvn verify -Dyoriwake.select               # 4. select
```

### Requirements

- **Gradle:** 8.14+, JDK 21+ for the build (11+ for tests), `git` on `PATH`, and `java`, an Android
  plugin or Kotlin Multiplatform with a JVM target.
- **Maven:** 3.9.0+, Surefire or Failsafe 3.0.0+ on the JUnit Platform or plain JUnit 4, `git` on
  `PATH`.

Details: [supported matrix](docs/reference.md#supported-matrix),
[hosts](docs/reference.md#supported-hosts).

### More

- **Unsure it pays on your suite?** [Evaluate first](docs/getting-started.md): the audit, then
  [the replay of your history](docs/commands.md#replay).
- **Not ready to edit your build?**
  [Try it without editing](docs/reference.md#try-it-without-editing-your-build): Gradle through
  the release's init script, Maven with `mvn io.github.zeuspizza:yoriwake-maven-plugin:<version>:trial`.
- **On GitHub Actions:** [yoriwake-action](https://github.com/zeuspizza/yoriwake-action) records on
  the default branch and selects on pull requests and in merge queues ([CI](docs/reference.md#ci)).
- **Every command, with its Gradle and Maven form:** [docs/commands.md](docs/commands.md). **Every
  rule:** [docs/reference.md](docs/reference.md).

### Reading what it decided

A selecting run prints what it decided:

```
[yoriwake] :test selecting against 6aa07c0 (merge base with the branch upstream): 1 changed classes, 0 paths coverage cannot see
[yoriwake] :test of 593 tests discovered: reaches-change=47 not-known-to-pass=5 skipped=541
```

Per test and rule: [what it prints](docs/reference.md#what-it-prints). The map is local state, not
source: keep `.gradle/yoriwake/` (Maven: `.yoriwake/`) out of git, and
[cache it in CI without `raw/`](docs/reference.md#without-the-action).

## Results

Measured on open-source projects. Shares count test executions, not time: a narrowed run keeps its
configuration, compilation and JVM start. On most projects, most changes still run the whole suite.

### Real commits

Each commit selected against its parent's map and checked against its own full run.

| Measured | Projects | Commits | Tests skipped | Failures missed |
|---|--:|--:|--:|--:|
| 0.14.0 (`a27686a`), commits chosen by kind of change | 22 | 28 | 18.6% pooled | 0 of 2 |
| 0.13.0 (`510b74f`), commits chosen by kind of change | 6 | 17 | 20.8% pooled | 0 of 1 |

- The two rows are different sets of commits and do not compare. 12 commits are in both, and on each
  as many tests ran at 0.14.0 as at 0.13.0 ([by kind](docs/reference.md#real-commits-per-project)).
- With one to four commits per kind: documentation commits skipped 90.7% of the test executions,
  build scripts 60.9%, commits that change only tests 30.5%, dependency bumps 15.5%, a constant or
  an interface 10.4%; changes in the body of a class 1.0% or nothing. 20 of the 28 commits ran every
  test.
- Real commits rarely break a test: 2 failures were at risk, both on commits that ran every test, so
  0 of 2 says next to nothing.

### Generated edits

At 0.14.0 (`a27686a`), 512 edits in 42 projects, 234 of which broke a test, each row on the edits it
and the default both measured:

| Setting | Tests run (median share) | Failures missed | Recording time |
|---|--:|--:|--:|
| Default | 100.0% | 0 of 5,333 | 1x |
| `-Pyoriwake.isolatedCapture` | 51.7% | 10 of 4,929 | 3.48x |
| `-Pyoriwake.isolatedCaptureBudget=2x`, the build's own number of JVMs, fourth recording | 86.2% | 1 of 4,796 | 1.17x |
| The same at 0.13.0, 4 JVMs, first recording | 76.9% | 1 of 4,770 | 1.65x |
| `-Pyoriwake.mode=optimistic` | 39.6% | 40 of 4,054 | 1x |

- Selection could have missed a test on 92 edits of the whole run, which provoked 883 failures: none
  was missed, and 2 could not be judged, since two tests share a name. One more test failed that the
  default had left out; it is not counted, as it failed in only some of its repeats alone
  ([which](docs/reference.md#what-each-setting-buys-measured)).
- The misses of isolated recording and of the budget: 3 are tests a hanging build never reached, and
  that build failed; 3 fail by an order Java does not promise, 5 by a time limit or a file read too
  early ([each of them, with its cause](docs/reference.md#what-each-setting-buys-measured)). In none
  does yoriwake's selection leave out a test the change reaches. They still count as missed.
- The budget's two rows were recorded in different ways, with another number of JVMs at once and
  another count of recordings, so they are no trend.
- Optimistic mode's misses are the cost it is chosen for; 25 of the 40 are in one Spring Boot
  application.

[Per project](docs/reference.md#real-commits-per-project),
[each setting](docs/reference.md#what-each-setting-buys-measured), and
[the method and what the sample cannot show](docs/benchmarks.md). Earlier releases' figures:
[history](docs/history.md).

## Most of my tests still run

Starting a Java process takes time. So Gradle and Maven usually run many test classes in one process,
one after another. It is called a **shared test JVM**.

That makes it harder to skip tests. What one test class loads or sets up stays in the process for the
classes that run after it: a static field, a cache, a Spring application context. When you change a
class, every test that ran after that class was loaded could be affected, even one that never uses
it. yoriwake cannot rule that out, so it runs them. Its summary counts them as
`shares-jvm-with-change`. From 50 such tests on, when they are most of what ran and a quarter of the suite
or more, the run says so.

Spring applications are a typical case: the first test that starts the application loads many of its
classes, and every later test in that process shares them.

**What you can do:** give test classes a Java process of their own in the run that *records*. That is
the test run without `select`, often a nightly or main-branch job, in which yoriwake notes which
code each test uses. Only that run gets slower. On a run that skips tests, such as a pull request's,
these two settings do nothing. If `fullRunBranches` lets one command do both, add them to that one.

```bash
./gradlew test --rerun -Pyoriwake.isolatedCaptureBudget=2x    # Gradle: start here
mvn verify -Dyoriwake.isolatedCapture                         # Maven
```

`--rerun` makes Gradle run the tests even if nothing changed, so that they are recorded.

| Setting | What it does | What it costs | Works on | Use it when | Do not use it when |
|---|---|---|---|---|---|
| `isolatedCaptureBudget=2x` | Gives the test classes that gain most their own process, aiming at no more than twice the usual recording time | Recording took 1.17 times as long as a normal one with the build's own number of JVMs, 1.65 times with 4 at once (0.13.0) | Gradle. On Maven it changes nothing: use the next row | You use Gradle and want to try this | Your recording job is already close to its time limit. A test that passes only after other tests have run can fail in a process of its own: [what to do](docs/reference.md#when-a-test-fails-only-in-its-own-jvm) |
| `isolatedCapture` | Gives every test class its own process | Recording took 3.48 times as long, with 2 or 4 processes at a time; one at a time takes longer | Gradle and Maven | You use Maven, or a nightly job has the time | The run that records has to be quick. A test that passes only after other tests have run can fail in a process of its own: [what to do](docs/reference.md#when-a-test-fails-only-in-its-own-jvm) |
| `mode=optimistic` | Records nothing new. The run that selects usually skips most of these tests | No extra time, but **it can miss a failing test**: it missed 40 of 4,054 failures, the default none | Gradle and Maven | You want a quick answer while you work, and a full run still follows | It is the last check before a merge or a release |

- **How many tests still ran** after a typical edit: 86.2% of the suite with the budget (76.9% with
  4 JVMs at once, at 0.13.0), 51.7% with every class in its own process, 39.6% in optimistic mode.
  By default it was the whole suite.
- **Where the figures come from:** edits we generated in open-source projects, at 0.14.0 where
  nothing else is said ([Generated edits](#generated-edits)). Shares are the median edit, recording times the median project, and
  each setting has its own set of edits. The first two settings were measured on Gradle projects
  only. Your project can gain more, or nothing.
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
  setting it can compare. That is [more than ten full test runs](docs/reference.md#settings-measured-on-your-history).
- **Or change the code:** [the audit](docs/reference.md#what-widens-selection) names the classes that
  keep most tests running.
- If a test passes or fails depending on which tests ran before it, none of these settings protects it,
  and the first two can make it fail in the run that records.

How it works in detail:
[recording each test class in its own JVM](docs/reference.md#recording-each-test-class-in-its-own-jvm).

## Why

Gradle reruns a test task whenever any of its inputs changed, and Maven's Surefire runs on every
build; either way, the whole suite runs. On a suite that takes minutes, most of those tests have
nothing to do with the line you just edited. yoriwake adds test selection inside the test run, decided from recorded per-test coverage rather than
from build history, so the answer is a rule you can check, not a prediction, unlike predictive test
selection.

It is meant for:

- the edit-test loop, a developer's or [an AI agent's](integrations/README.md), on a suite that takes
  more than a couple of minutes;
- pull-request CI, with the full suite still running after merge, nightly or before a release.

It is not a better version of Develocity Predictive Test Selection, a commercial service that learns
from build history. It is local and free, and it would rather run everything than guess.
[Prior art](docs/reference.md#prior-art); [how it compares](docs/comparison.md), feature by
feature, with five other tools.

## Features

- **Opt-in.** Without the select flag nothing is ever skipped; runs only record.
- **Refuses rather than guesses.** A change coverage cannot see, such as an edited resource or the
  Gradle wrapper, runs everything, and the run says which.
- **New tests always run.** A test the map has never seen, or never saw pass, is never skipped.
- **An old map costs speed, never safety.** Selection widens the diff back to the commit the map
  was recorded at.
- **Explains every decision.** A console summary per run, and one row per test with its verdict
  and the rule that decided it.
- **You can overrule it.** `@Tag("yoriwake-always-run")` pins a test;
  `@Tag("yoriwake-depends-on:<glob>")` and `dependsOn`, for a task or the tests it names, declare
  paths coverage cannot see;
  `pathIgnore` lists paths no test reads.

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

1. **Record.** A run of the whole suite records which classes each test executed, plus what its
   test JVM loaded, read or initialised once for every later test. Plain text, outside `build/`.
2. **Diff.** With `-Pyoriwake.select`, the change set is the diff against the merge base, widened
   back to the commit the map was recorded at.
3. **Select.** A JUnit Platform filter skips each test whose record cannot reach the change.
4. **Refuse.** Anything coverage cannot see runs everything and says why.
   [The full list](docs/reference.md#when-it-refuses-to-select).

## Limits

- **Only the test JVM is seen.** A test that depends on a change through a database, another
  process or a file kept between test JVMs can be skipped when it should have failed: keep a full
  run after merge or nightly. Order-dependent tests need pinning.
- **It does not pay everywhere.** Recording costs extra time, configuration and JVM start do not
  shrink, and short suites usually get slower. Weigh it on your build with
  `./gradlew yoriwakeAuditTest -Pyoriwake.audit.measureToll` (`mvn yoriwake:audit
  -Dyoriwake.audit.measureToll`) and the two timings
  [`scripts/measure-toll.sh`](scripts/measure-toll.sh) takes.
- **Tests that share a JVM narrow less.** See
  [Most of my tests still run](#most-of-my-tests-still-run).
- **Parallel JUnit** inside one JVM is declined unless it opts in with
  `-Pyoriwake.recordSequentially`: recording then runs its tests one at a time, selecting keeps its
  parallel scheduling, and a failure that shows only in parallel is outside what the map sees
  ([recording a parallel suite](docs/reference.md#recording-a-parallel-suite-one-test-at-a-time)).
- **TestNG and JUnit 4.** Plain TestNG is recorded but always runs in full; TestNG in-JVM
  parallelism is declined. Plain JUnit 4 narrows by whole class with `narrowPlainRunners`, or by
  test through the vintage engine.
- **Not supported:** Gradle Isolated Projects, configure on demand, and Gradle below 8.14.
- **Per operating system.** Linux, macOS and Windows are supported, a map is per OS, and
  [on Windows](docs/reference.md#windows) paths over 260 characters need `core.longpaths`.

Every case: [what is not supported](docs/reference.md#what-is-not-supported).

## CI

On GitHub Actions, use [yoriwake-action](https://github.com/zeuspizza/yoriwake-action): it caches
the map, fetches the history selection needs, records on the default branch and selects on pull
requests, on Gradle or Maven. On GitLab CI, Jenkins, Azure Pipelines and CircleCI, use
[their recipes](docs/ci.md). Elsewhere, delete each map's `raw/` and
`selection.tsv`, then cache `.gradle/yoriwake` (on Maven, `.yoriwake/` without
`yoriwake-runs/`), and fetch enough history to reach the diff base: [the CI recipe](docs/reference.md#without-the-action). Measured entries for one test task were 0.07 to 2.76 MB:
[how much cache it takes](docs/reference.md#how-much-cache-it-takes).

## Documentation

- [Getting started](docs/getting-started.md): from adding the plugin to reading what a selecting
  run skipped
- [Reference](docs/reference.md): how it works, every property and task, what is not supported,
  upgrading, prior art
- [CI recipes](docs/ci.md): GitLab CI, Jenkins, Azure Pipelines and CircleCI, and what of them was tried
- [Contract](docs/contract.md): the properties and files the plugin and the agent share
- [Benchmarks](docs/benchmarks.md): the projects, the method, and every published figure
- [Contributing](CONTRIBUTING.md): building, testing, what a change to selection must prove
- [Changelog](CHANGELOG.md): each release, and what it does to an existing map
- [Report a missed test](https://github.com/zeuspizza/yoriwake/issues/new?template=missed-test.yml):
  a test that should have run and did not
- [Security](SECURITY.md): reporting a vulnerability, and [verifying a release](SECURITY.md#verifying-a-release)

## Licence

Apache-2.0, see [LICENSE](LICENSE); [NOTICE](NOTICE) lists what is shaded into the jars.
