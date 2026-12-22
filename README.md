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
    <img alt="0 of 1,016 provoked failures missed on 96 generated edits" src="docs/images/card-missed.svg">
  </picture></a>
  <a href="docs/reference.md#real-commits-per-project"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/card-skipped-dark.svg">
    <img alt="20.8% of test executions skipped on 17 real commits" src="docs/images/card-skipped.svg">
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
2. **Record:** one plain test run, which records which code each test executes.
3. **Observe:** run the next few changes with `observe`: every test still runs, and it reports what
   selection would have skipped and any failure it would have missed.
4. **Select:** once observing shows no miss.

### Gradle

```kotlin
plugins {
    java
    jacoco
    id("io.github.zeuspizza.yoriwake") version "0.11.0"
}
```

```bash
./gradlew yoriwakeDoctor            # 1. doctor
./gradlew test                      # 2. record
./gradlew test -Pyoriwake.observe   # 3. observe
./gradlew test -Pyoriwake.select    # 4. select
```

### Maven

```xml
<plugin>
  <groupId>io.github.zeuspizza</groupId>
  <artifactId>yoriwake-maven-plugin</artifactId>
  <version>0.11.0</version>
  <extensions>true</extensions>
</plugin>
```

Beside JaCoCo's `prepare-agent` (`prepare-agent-integration` for Failsafe). The flags are `-D`
properties with the Gradle names ([Maven](docs/reference.md#maven)).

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
  the default branch and selects on pull requests ([CI](docs/reference.md#ci)).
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
| 0.11.0 (`f469328`), commits chosen by kind of change | 6 | 17 | 20.8% pooled | 0 of 1 |
| 0.10.0 (`aaad2f9`, 2026-12-13), each project's 20 latest commits | 12 | 224 | 26.9% pooled, 20.7% median | 0 of 6 |

- The two rows do not compare: 0.10.0 took each project's latest commits as they came, 0.11.0 a few
  commits chosen for the kind of change each makes, so that later releases can be compared on the
  same ones ([by kind](docs/reference.md#real-commits-per-project)).
- At 0.11.0, with one or two commits per kind: build script and documentation commits skipped every
  test, dependency bumps 42.8%, changes to a constant or an interface 33.2%; the other five kinds
  ran everything.
- Real commits rarely break a test, so neither 0 of 1 nor 0 of 6 says much alone.

### Generated edits

At 0.11.0 (`2b528a8`), 502 edits in 42 projects, 234 of which broke a test, each row on the edits it
and the default both measured:

| Setting | Tests run (median share) | Failures missed | Recording time |
|---|--:|--:|--:|
| Default | 100.0% | 0 of 5,320 | 1x |
| `-Pyoriwake.isolatedCapture` | 52.6% | 6 of 4,915 | 4.20x |
| `-Pyoriwake.isolatedCaptureBudget=2x` | 80.6% | 0 of 3,432 | 1.06x |
| `-Pyoriwake.mode=optimistic` | 28.7% | 40 of 4,050 | 1x |

- Selection could have missed a test on 96 edits of the whole run, which provoked 1,016 failures:
  none was seen missed, and 2 of them could not be judged, since two tests share a name.
- The default and the budget missed none. Every miss of isolated recording is an order-dependent test,
  which no setting protects.
- Optimistic mode's misses are the cost it is chosen for; 25 of the 40 are in one Spring Boot
  application.

[Per project](docs/reference.md#real-commits-per-project),
[each setting](docs/reference.md#what-each-setting-buys-measured), and
[the method and what the sample cannot show](docs/benchmarks.md). Earlier releases' figures:
[history](docs/history.md).

## Why

Gradle reruns a test task whenever any of its inputs changed, and Maven's Surefire runs on every
build; either way, the whole suite runs. On a suite that takes minutes, most of those tests have
nothing to do with the line you just edited. yoriwake adds test selection inside the test run, decided from recorded per-test coverage rather than
from build history, so the answer is a rule you can check, not a prediction, unlike predictive test
selection.

It is meant for:

- the edit-test loop, a developer's or an AI agent's, on a suite that takes more than a couple of
  minutes;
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

- **Known problem in 0.11.0, on Gradle.** An Android module that depends on a plain JVM module fails
  every clean build with `Failed to transform`; on Gradle 8.14 any Android module fails when a build
  reuses a configuration cache entry; rarely, where a plugin rewrites another project's jar, tests
  can run on the old one ([the cases, and what to do](https://github.com/zeuspizza/yoriwake/blob/be500ff3b62a5a7786f4a8ef255404e10b6ae5de/docs/reference.md#known-in-0110-not-fixed-yet)).
  Fixed in 0.12.0.
- **Only the test JVM is seen.** A test that depends on a change through a database, another
  process or a file kept between test JVMs can be skipped when it should have failed: keep a full
  run after merge or nightly. Order-dependent tests need pinning.
- **It does not pay everywhere.** Recording costs extra time, configuration and JVM start do not
  shrink, and short suites usually get slower. Weigh it on your build with
  `./gradlew yoriwakeAuditTest -Pyoriwake.audit.measureToll` (`mvn yoriwake:audit
  -Dyoriwake.audit.measureToll`) and the two timings
  [`scripts/measure-toll.sh`](scripts/measure-toll.sh) takes.
- **Shared setup narrows less.** A suite whose tests share setup in one JVM narrows less;
  [recording each class in its own JVM](docs/reference.md#recording-each-test-class-in-its-own-jvm)
  helps, at several times the recording cost.
- **Parallel JUnit** inside one JVM is declined unless it opts in with
  `-Pyoriwake.recordSequentially`: recording then runs its tests one at a time, selecting keeps its
  parallel scheduling, and a failure that shows only in parallel is outside what the map sees
  ([recording a parallel suite](docs/reference.md#recording-a-parallel-suite-one-test-at-a-time)).
- **TestNG and JUnit 4.** Plain TestNG is recorded but always runs in full; TestNG in-JVM
  parallelism is declined. Plain JUnit 4 narrows by whole class with `narrowPlainRunners`, or by
  test through the vintage engine.
- **Not supported:** Gradle Isolated Projects and Gradle below 8.14.
- **Per operating system.** Linux, macOS and Windows are supported, a map is per OS, and
  [on Windows](docs/reference.md#windows) paths over 260 characters need `core.longpaths`.

Every case: [what is not supported](docs/reference.md#what-is-not-supported).

## CI

On GitHub Actions, use [yoriwake-action](https://github.com/zeuspizza/yoriwake-action): it caches
the map, fetches the history selection needs, records on the default branch and selects on pull
requests, on Gradle or Maven. Outside GitHub Actions, delete each map's `raw/` and
`selection.tsv`, then cache `.gradle/yoriwake` (on Maven, `.yoriwake/`), and fetch enough history to
reach the diff base: [the CI recipe](docs/reference.md#without-the-action). Measured entries for one test task were 0.07 to 2.76 MB:
[how much cache it takes](docs/reference.md#how-much-cache-it-takes).

## Documentation

- [Getting started](docs/getting-started.md): from adding the plugin to reading what a selecting
  run skipped
- [Reference](docs/reference.md): how it works, every property and task, what is not supported,
  upgrading, prior art
- [Contract](docs/contract.md): the properties and files the plugin and the agent share
- [Benchmarks](docs/benchmarks.md): the projects, the method, and every published figure
- [Contributing](CONTRIBUTING.md): building, testing, what a change to selection must prove
- [Changelog](CHANGELOG.md): each release, and what it does to an existing map
- [Report a missed test](https://github.com/zeuspizza/yoriwake/issues/new?template=missed-test.yml):
  a test that should have run and did not
- [Security](SECURITY.md): reporting a vulnerability, and [verifying a release](SECURITY.md#verifying-a-release)

## Licence

Apache-2.0, see [LICENSE](LICENSE); [NOTICE](NOTICE) lists what is shaded into the jars.
