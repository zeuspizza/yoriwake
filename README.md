<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/logo.gif">
    <img src="docs/images/logo.svg" alt="yoriwake" width="160">
  </picture>
</p>

<h1 align="center">yoriwake</h1>

<p align="center">
  <a href="https://plugins.gradle.org/plugin/io.github.zeuspizza.yoriwake"><img alt="Gradle Plugin Portal" src="https://img.shields.io/badge/gradle%20plugin-v0.10.0-orange"></a>
  <a href="https://central.sonatype.com/artifact/io.github.zeuspizza/yoriwake-maven-plugin"><img alt="Maven Central" src="https://img.shields.io/badge/maven%20plugin-v0.10.0-orange"></a>
  <a href="https://github.com/zeuspizza/yoriwake-action"><img alt="GitHub Action" src="https://img.shields.io/badge/action-v0.10.0-orange"></a>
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

Check the build with the doctor, record once with a full run, check with the audit whether
selection pays on your suite, watch what it would skip, then select. Nothing is skipped without the
select flag. [Getting started](docs/getting-started.md) walks through each step on Gradle and
Maven, what each prints, and where to read what was skipped and why.

To try it on a Gradle build before editing it, one downloaded init script records every test
task once and says per task whether it worked, leaving your tree as it was:
[Try it without editing your build](docs/reference.md#try-it-without-editing-your-build).
The same script replays your last commits, each against a full run of its suite, and names any
test a commit broke that selection would have skipped:
[Replay your own history](docs/reference.md#replay-your-own-history).

On GitHub Actions with Gradle, [yoriwake-action](https://github.com/zeuspizza/yoriwake-action) does
this for you: it records on the default branch and selects on pull requests ([CI](#ci)).

### Gradle

Needs Gradle 8.14+, JDK 21+ for the build (11+ for tests), `git` on `PATH`, and `java`, an
Android plugin or Kotlin Multiplatform with a JVM target
([supported matrix](docs/reference.md#supported-matrix),
[hosts](docs/reference.md#supported-hosts)). Apply the plugin next to `jacoco`, which
it requires and scopes:

```kotlin
plugins {
    java
    jacoco
    id("io.github.zeuspizza.yoriwake") version "0.10.0"
}
```

```bash
./gradlew yoriwakeDoctor            # what yoriwake will make of this build, before any test runs
./gradlew yoriwakeDoctor --replay   # optional: the settings measured on your last 10 commits
./gradlew test                      # runs everything and records a coverage map
./gradlew yoriwakeAuditTest         # what selection could do on this suite, before trusting it
./gradlew test -Pyoriwake.observe   # runs everything, reports what selection would have skipped
./gradlew test -Pyoriwake.select    # runs only the tests the change reaches
```

### Maven

Needs Maven 3.9.0+, Surefire or Failsafe 3.0.0+ on the JUnit Platform, and `git` on `PATH`. Add
the build extension to the root POM, beside JaCoCo's `prepare-agent` (`prepare-agent-integration`
for Failsafe):

```xml
<plugin>
  <groupId>io.github.zeuspizza</groupId>
  <artifactId>yoriwake-maven-plugin</artifactId>
  <version>0.10.0</version>
  <extensions>true</extensions>
</plugin>
```

```bash
mvn yoriwake:doctor                 # what yoriwake will make of this build, before any test runs
mvn verify                          # runs everything and records a coverage map
mvn yoriwake:audit                  # what selection could do on this suite, before trusting it
mvn verify -Dyoriwake.observe       # runs everything, reports what selection would have skipped
mvn verify -Dyoriwake.select        # runs only the tests the change reaches
```

The flags are `-D` properties with the Gradle names, the off switch is `-Dyoriwake.enabled=false`,
and some Gradle settings do not exist there: [Maven](docs/reference.md#maven).

### Reading what it decided

Most of the audit's answers are refusals rather than low numbers: it is built to tell you not to
bother when selection would not pay on your suite. An observing run writes what selection would
have skipped, and any failure it would have missed, to `observation.json` beside the map
([observing before you select](docs/reference.md#observing-before-you-select)). A selecting run
prints what it decided:

```
[yoriwake] :test selecting against 6aa07c0 (merge base with the branch upstream): 1 changed classes, 0 paths coverage cannot see
[yoriwake] of 593 tests discovered: reaches-change=47 not-known-to-pass=5 skipped=541
```

`.gradle/yoriwake/<task>-<hash>/decisions.tsv` (on Maven, under `.yoriwake/yoriwake/`) holds one
row per test with its verdict and rule. `yoriwakeExplainTest` (`mvn test-compile yoriwake:explain`)
tells you, for the change in front of you, what would run and which class forces a full run if one
does.

The map is local state, not source: keep `.gradle/yoriwake/` out of git (most projects already
ignore `.gradle/`); Maven's `.yoriwake/` carries its own `.gitignore`. In CI, cache it.

## Results

Measured on open-source projects. Shares count test executions, not time: a narrowed run keeps its
configuration, compilation and JVM start. On most projects, most changes still run the whole suite.

### Real commits

Each commit selected against its parent's map and checked against its own full run.

| Measured | Projects | Commits | Tests skipped | Failures missed |
|---|--:|--:|--:|--:|
| 0.10.0 (`aaad2f9`), latest commits | 12 | 224 | 26.9% pooled, 20.7% median | 0 of 6 |
| 0.9.0 (`f924ecf`), latest commits | 34 | 634 | 15.7% pooled, 7.2% median | 0 of 21 |
| 0.7.0, consecutive commits | 8 | — | 23.2% pooled | 0 of 370 |

- **0.10.0 measured 12 projects**, five of them for the first time (camel, dubbo,
  duckduckgo-android, fineract and jsoup's Failsafe tests), so its shares do not compare with
  0.9.0's 34. Most skipped: commons-io 83.4%, moshi 80.0%, grpc-java 65.3%, resilience4j 65.0%,
  jsoup 50.1%. Three of the 12 skipped none.
- **Most skipped at 0.9.0:** commons-io 82.0%, moshi 80.0%, grpc-java 60.0%, jsoup 50.1%,
  resilience4j 50.0%. Nine of the 34 skipped none.
- Real commits rarely break a test, so 0 of 6 or of 21 says little alone; most of 0.7.0's 370 are
  in commons-io and in shenyu, which ran everything.

### Generated edits that break tests

At 0.10.0 (`aaad2f9`), 460 edits in 39 projects, each row on the edits it and the default both
measured:

| Setting | Tests run (median share) | Failures missed | Recording time |
|---|--:|--:|--:|
| Default | 100.0% | 0 of 5,064 | 1x |
| `-Pyoriwake.isolatedCapture` | 65.8% | 9 of 4,736 | 4.06x |
| `-Pyoriwake.isolatedCaptureBudget=2x` | 83.4% | 5 of 2,570 | 1.27x |
| `-Pyoriwake.mode=optimistic` | 31.8% | 18 of 3,917 | 1x |

- The default missed none. Every miss of isolated recording and the budget is an order-dependent
  test, which no setting protects.
- Optimistic mode's misses are the cost it is chosen for. 0.9.0's figure left out most of glide's
  edits, which this run covers, so the two do not compare; without glide, 17 missed then, 16 now.

[Per project](docs/reference.md#real-commits-per-project),
[each setting](docs/reference.md#what-each-setting-buys-measured), and
[the method and what the sample cannot show](docs/benchmarks.md).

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

It is not a better version of Develocity Predictive Test Selection, a hosted service that learns
from build history. It is local and free, and it would rather run everything than guess.
[Prior art](docs/reference.md#prior-art).

## Features

- **Opt-in.** Without the select flag nothing is ever skipped; runs only record.
- **Refuses rather than guesses.** A change coverage cannot see, such as a build script or a
  resource, runs everything, and the run says which.
- **New tests always run.** A test the map has never seen, or never saw pass, is never skipped.
- **An old map costs speed, never safety.** Selection widens the diff back to the commit the map
  was recorded at.
- **Explains every decision.** A console summary per run, and one row per test with its verdict
  and the rule that decided it.
- **You can overrule it.** `@Tag("yoriwake-always-run")` pins a test;
  `@Tag("yoriwake-depends-on:<glob>")` and `dependsOn` declare paths coverage cannot see;
  `pathIgnore` lists paths no test reads.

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
requests; it runs Gradle only. On Maven, or outside GitHub Actions, cache `.gradle/yoriwake` (on
Maven, `.yoriwake/`) and fetch enough history to reach the diff base:
[the CI recipe](docs/reference.md#ci). Measured entries
for one test task were 0.07 to 2.76 MB:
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
