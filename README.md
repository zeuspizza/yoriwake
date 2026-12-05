<p align="center">
  <img src="docs/images/logo.svg" alt="yoriwake" width="160">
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
  <a href="#how-well-it-works"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/card-local-dark.svg">
    <img alt="Local only: no server, no account" src="docs/images/card-local.svg">
  </picture></a>
  <a href="docs/reference.md#real-commits-per-project"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/card-missed-dark.svg">
    <img alt="0 of 370 failures missed on 930 real commits" src="docs/images/card-missed.svg">
  </picture></a>
  <a href="docs/reference.md#real-commits-per-project"><picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/card-skipped-dark.svg">
    <img alt="23.2% of test executions skipped on 930 real commits" src="docs/images/card-skipped.svg">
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
  Run only the tests your change can affect.
</p>

**yoriwake** (選り分け, *yo-ri-wa-ke*, Japanese for sorting out) is a Gradle plugin and a Maven build
extension that records which code each test executes, then on later runs skips the tests your
change does not affect. When it cannot prove that skipping is safe, it runs the whole suite and
tells you why. It runs locally, inside your build: no service, no account.

## Results

What 0.7.0 measured on eight open-source projects, each replayed over its own consecutive commits:
every commit selected against its parent's map and checked against its own full run.

| Project | Commits | Tests skipped % | Missed of at risk |
|---|--:|--:|--:|
| commons-io | 174 of 197 | 40.5% | 0 of 181 |
| grails-core | 50 | 8.0% | 0 of 0 |
| grpc-java | 50 | 58.0% (63.6% isolated) | 0 of 0 |
| httpcomponents-client | 166 of 200 | 14.0% | 0 of 0 |
| jsoup | 200 | 15.3% | 0 of 6 |
| moshi | 50 | 14.0% | 0 of 0 |
| resilience4j | 50 | 53.9% | 0 of 1 |
| shenyu | 190 of 200 | 0.0% | 0 of 182 |
| All eight | 930 | 23.2% | 0 of 370 |

Tests skipped counts test executions, not time: a narrowed run keeps its configuration,
compilation and JVM start. At risk are the tests that fail at a commit and passed at its parent;
"isolated" is [isolated recording](docs/reference.md#recording-each-test-class-in-its-own-jvm).
shenyu's commits never narrowed, so its 182 could not be missed; most of the rest are commons-io's.
On edits generated to break tests, in 41 projects, 2 of 1,007 failures were missed where a miss
was possible, both order-dependent tests that pass alone and fail only in the narrowed order.

On most projects, most changes still run the whole suite.
[Per project](docs/reference.md#real-commits-per-project),
[each setting](docs/reference.md#what-each-setting-buys-measured), and [what the sample cannot show](docs/benchmarks.md).

## Why

Gradle reruns a test task whenever any of its inputs changed, and then it runs all of it. On a
suite that takes minutes, most of those tests have nothing to do with the line you just edited.
yoriwake adds test selection inside the task, decided from recorded per-test coverage rather than
from build history, so the answer is a rule you can check, not a prediction, unlike predictive test
selection.

It is meant for:

- the edit-test loop, a developer's or an AI agent's, on a suite that takes more than a couple of
  minutes;
- pull-request CI, with the full suite still running after merge, nightly or before a release.

## Features

- **Opt-in.** Without `-Pyoriwake.select` nothing is ever skipped; runs only record.
- **Refuses rather than guesses.** A change coverage cannot see, such as a build script or a
  resource, runs everything, and the run says which.
- **New tests always run.** A test the map has never seen, or never saw pass, is never skipped.
- **Explains every decision.** A console summary per run, and a file with one row per test giving
  its verdict and the rule that decided it.
- **Tells you up front whether it will help.** `yoriwakeAuditTest` reads the map, runs no tests,
  and reports how much of the suite a change reaches and what blocks narrowing, each blocker with
  its remedy or a plain "no remedy".
- **Pin what must always run.** `@Tag("yoriwake-always-run")` or `yoriwake { alwaysRun.add(...) }`.
- **Declare what coverage cannot see.** `@Tag("yoriwake-depends-on:<glob>")` selects a test, and
  `dependsOn` runs a task in full, when such a path changes; `pathIgnore` lists paths no test reads.
- **An old map costs speed, never safety.** Selection widens the diff back to the commit the map
  was recorded at.
- **Java, Kotlin and Android unit tests** on the JUnit Platform.
- **[GitHub Action](https://github.com/zeuspizza/yoriwake-action)** that caches the map and picks
  the flags per event.

## Quick start

Apply the plugin next to `jacoco`, which it requires and scopes:

```kotlin
plugins {
    java
    jacoco
    id("io.github.zeuspizza.yoriwake") version "0.8.0"
}
```

Then:

```bash
./gradlew test                      # runs everything and records a coverage map
./gradlew yoriwakeAuditTest         # what selection could do on this suite, before trusting it
./gradlew test -Pyoriwake.select    # runs only the tests the change reaches
```

On Maven (from 0.4.0, on Maven Central), it is a build extension in the root POM, beside JaCoCo's
`prepare-agent`. The selection flags are `-D` properties of the same names, the off switch is
`-Dyoriwake.enabled=false`, and some Gradle settings do not exist there:
[Maven](docs/reference.md#maven).

```xml
<plugin>
  <groupId>io.github.zeuspizza</groupId>
  <artifactId>yoriwake-maven-plugin</artifactId>
  <version>0.8.0</version>
  <extensions>true</extensions>
</plugin>
```

```bash
mvn verify                          # runs everything and records a coverage map
mvn yoriwake:audit                  # what selection could do on this suite, before trusting it
mvn verify -Dyoriwake.select        # runs only the tests the change reaches
```

Run the audit first. Most of its answers are refusals rather than low numbers: it is built to tell
you not to bother when selection would not pay on your suite.

A selecting run says what it decided:

```
[yoriwake] :test selecting against 6aa07c0 (merge base with the branch upstream): 1 changed classes, 0 paths coverage cannot see
[yoriwake] of 593 tests discovered: reaches-change=47 not-known-to-pass=5 skipped=541
```

`.gradle/yoriwake/<task>-<hash>/decisions.tsv` (on Maven, under `.yoriwake/yoriwake/`) holds one
row per test with its verdict and rule. `yoriwakeExplainTest` (`mvn test-compile yoriwake:explain`)
tells you, for the change in front of you, what would run and which class forces a full run if one
does.

## How it works

```mermaid
flowchart LR
    A["full run<br>(JaCoCo, one record per test)"] --> M[(".gradle/yoriwake<br>coverage map")]
    D["git diff against the base,<br>widened to the map's commit"] --> S{"select"}
    M --> S
    S -->|"change reaches test,<br>or cannot be proven not to"| R["runs"]
    S -->|"recorded coverage cannot reach the change"| K["skipped"]
    S -->|"build script, resource, unknown class"| F["full run, which re-records"]
```

1. **Record.** A run of the whole suite records which classes each test executed, plus what its
   test JVM loaded, read or initialised once for every later test. Plain text, outside `build/`.
2. **Diff.** With `-Pyoriwake.select`, the change set is the diff against the merge base, widened
   back to the commit the map was recorded at.
3. **Select.** A JUnit Platform filter skips each test whose record cannot reach the change.
4. **Refuse.** Anything coverage cannot see runs everything and says why.
   [The full list](docs/reference.md#when-it-refuses-to-select).

## Limits

yoriwake sees only what happens inside the test JVM. A test that depends on a change through
something else, such as a database, another process or a file kept between test JVMs, can be
skipped when it should have failed, so keep a full run after merge or nightly. Order-dependent
tests need pinning.

It also does not pay everywhere. Recording costs extra time, Gradle configuration and JVM start do
not shrink, and on short suites it is usually slower, not faster. To weigh the recording cost on
your build, run `./gradlew yoriwakeAuditTest -Pyoriwake.audit.measureToll` (or
`mvn yoriwake:audit -Dyoriwake.audit.measureToll`) with the two timings
[`scripts/measure-toll.sh`](scripts/measure-toll.sh) takes.

Not supported or declined: Gradle Isolated Projects, TestNG in-JVM parallelism, and Gradle below
8.14. A JUnit suite that runs tests in parallel inside one JVM is declined unless it opts in with
`-Pyoriwake.recordSequentially` (off by default): recording runs then run its tests one at a time,
which takes longer, and selecting runs keep its parallel scheduling. A failure that shows only when
tests run in parallel is outside what such a map sees;
[recording a parallel suite](docs/reference.md#recording-a-parallel-suite-one-test-at-a-time). Linux, macOS and Windows are supported; [on Windows](docs/reference.md#windows), paths over
260 characters need `core.longpaths`. A map is per operating system. Plain TestNG is recorded but always runs in full; plain JUnit 4
narrows by whole class with `narrowPlainRunners`, or by test through the vintage engine. A suite whose tests share setup in one JVM narrows
less; [recording each class in its own JVM](docs/reference.md#recording-each-test-class-in-its-own-jvm)
helps, at several times the recording cost. Every case:
[what is not supported](docs/reference.md#what-is-not-supported).

## Requirements

The Gradle versions, JDKs, operating systems and test engines each release is tested on are in the
[supported matrix](docs/reference.md#supported-matrix). It also needs `git` on `PATH` and a project
applying `java`, an Android plugin, or Kotlin Multiplatform with a JVM target
([the shapes tested](docs/reference.md#supported-hosts)). On Maven: 3.9.0 or newer, Surefire or
Failsafe 3.0.0 or newer on the JUnit Platform, and JaCoCo's `prepare-agent`
(`prepare-agent-integration` for Failsafe).

## CI

On GitHub Actions, use [yoriwake-action](https://github.com/zeuspizza/yoriwake-action): it caches
the map, fetches the history selection needs, records on the default branch and selects on pull
requests; it runs Gradle only. Elsewhere, cache `.gradle/yoriwake` (on Maven, `.yoriwake/`) and
fetch enough history to reach the diff base: [the CI recipe](docs/reference.md#ci). Measured entries
for one test task were 0.07 to 2.76 MB:
[how much cache it takes](docs/reference.md#how-much-cache-it-takes).

## How well it works

It is measured on open-source projects by generating edits that break tests and checking whether
a selecting run misses the failures they cause. On most projects measured, most changes still ran
the whole suite, either because a change reached nearly every test or because the plugin could not
prove a narrower run safe. [The results, the method, and what that sample cannot
show](docs/benchmarks.md).

Each setting at 0.7.0, on 469 generated edits that break tests in 39 open-source projects (each
row on the edits it and the default both measured; shares count tests, not time):

| Setting | Tests run (median share of the suite) | Failures missed | Recording time vs default |
|---|--:|--:|--:|
| Default | 100.0% | 2 of 5,124 | 1x |
| `-Pyoriwake.isolatedCapture` | 80.2% | 6 of 4,301 | 4.35x |
| `-Pyoriwake.isolatedCaptureBudget=2x` | 83.2% | 1 of 4,569 | 1.38x |
| `-Pyoriwake.mode=optimistic` | 50.4% | 86 of 3,800 | 1x |

Every miss but optimistic mode's is an order-dependent test, which no setting protects.
[The full table](docs/reference.md#what-each-setting-buys-measured), with real commits and what
each row leaves out.

yoriwake is not a better version of Develocity Predictive Test Selection, a hosted service that
learns from build history. It is local and free, and it would rather run everything than guess.
[Prior art](docs/reference.md#prior-art).

## Documentation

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
