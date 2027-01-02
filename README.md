<p align="center">
  <picture><source media="(prefers-color-scheme: dark)" srcset="docs/images/logo.gif">
    <img src="docs/images/logo.svg" alt="yoriwake" width="160"></picture>
</p>

<h1 align="center">yoriwake</h1>

<p align="center">
  <a href="#how-it-works"><picture><source media="(prefers-color-scheme: dark)" srcset="docs/images/card-coverage-dark.svg">
    <img alt="Per-test coverage, recorded with JaCoCo" src="docs/images/card-coverage.svg"></picture></a>
  <a href="#ci"><picture><source media="(prefers-color-scheme: dark)" srcset="docs/images/card-builds-dark.svg">
    <img alt="Gradle and Maven, and a GitHub Action" src="docs/images/card-builds.svg"></picture></a>
  <a href="#local"><picture><source media="(prefers-color-scheme: dark)" srcset="docs/images/card-local-dark.svg">
    <img alt="Local only: no server, no account" src="docs/images/card-local.svg"></picture></a>
  <a href="docs/results.md#failures-missed"><picture><source media="(prefers-color-scheme: dark)" srcset="docs/images/card-missed-dark.svg">
    <img alt="0 of 883 failing tests missed on 92 generated edits, with the default settings" src="docs/images/card-missed.svg"></picture></a>
  <a href="docs/results.md#tests-skipped-with-each-test-class-in-its-own-jvm"><picture><source media="(prefers-color-scheme: dark)" srcset="docs/images/card-skipped-dark.svg">
    <img alt="Up to 94% of tests skipped: the median edit in detekt, recorded with isolatedCapture" src="docs/images/card-skipped.svg"></picture></a>
</p>

<p align="center">
  <a href="https://github.com/zeuspizza/yoriwake/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/zeuspizza/yoriwake?label=release"></a>
  <a href="https://github.com/zeuspizza/yoriwake/actions/workflows/verify.yml"><img alt="CI" src="https://github.com/zeuspizza/yoriwake/actions/workflows/verify.yml/badge.svg"></a>
  <a href="https://github.com/zeuspizza/yoriwake/actions/workflows/codeql.yml"><img alt="CodeQL" src="https://github.com/zeuspizza/yoriwake/actions/workflows/codeql.yml/badge.svg"></a>
  <a href="CONTRIBUTING.md#coverage"><img alt="Line coverage, as the build gates it" src="https://img.shields.io/badge/line%20coverage%20%28gated%29-plugin%20%E2%89%A5%2094%25%20%C2%B7%20agent%20%E2%89%A5%2089%25-brightgreen"></a>
  <a href="SECURITY.md#verifying-a-release"><img alt="SLSA Build Level 2" src="https://slsa.dev/images/gh-badge-level2.svg"></a>
  <a href="LICENSE"><img alt="Licence: Apache-2.0" src="https://img.shields.io/badge/licence-Apache--2.0-blue"></a>
  <a href="docs/reference.md#supported-matrix"><img alt="Gradle 8.14+, Maven 3.9+" src="https://img.shields.io/badge/builds-gradle%208.14%2B%20%C2%B7%20maven%203.9%2B-informational"></a>
  <a href="docs/reference.md#supported-matrix"><img alt="JDK 21+ for the build, 11+ for tests" src="https://img.shields.io/badge/jdk-21%2B%20build%20%C2%B7%2011%2B%20tests-informational"></a>
</p>

**Stop running every test after every change.** A plugin for Gradle and Maven.

yoriwake records which code each test runs. After an edit it runs the tests that edit can affect and
skips the rest. If it cannot tell, it runs the whole suite and says why.

| After an edit in | Tests | Skipped |
|---|--:|--:|
| detekt | 1,898 | **94%** |
| Apache Fineract | 1,766 | **93%** |
| grpc-java | 1,536 | **88%** |
| Spring Boot | 3,834 | **87%** |

<sub>Median of 6 to 16 generated edits in one module, recorded with the opt-in `isolatedCapture`. These
four are among the best of 36 projects; over all of them it was about half. [See all 36](docs/results.md).</sub>

**With the default settings it missed none of 883 failing tests**, on the 92 edits where it had skipped
others ([how we checked](docs/results.md#failures-missed)). After most edits, though, the default runs every test.

## Quick start

First see whether it works on your build, without editing it ([on Gradle](docs/reference.md#try-it-without-editing-your-build), one script):

```bash
mvn io.github.zeuspizza:yoriwake-maven-plugin:0.14.0:trial
```

### Gradle

Add the plugin, commit that edit, record once, then select:

```kotlin
plugins {
    java
    jacoco
    id("io.github.zeuspizza.yoriwake") version "0.14.0"
}
```

```bash
./gradlew test --rerun -Pyoriwake.isolatedCapture   # once: runs every test and records it
./gradlew test -Pyoriwake.select                    # after an edit: runs only the tests it can affect
```

- **What it costs.** `isolatedCapture` gives each test class its own JVM, and recording took 3.5 times as
  long (median, up to 4 JVMs at once; one at a time takes longer).
- **When to record this way.** In one job, not in every build and not on pull requests: the other builds use
  its map. [On each push to the default branch, or nightly](docs/reference.md#when-to-record-in-isolation),
  and with the flag each time: a full run without it replaces the recording.
- **What it can miss.** With `isolatedCapture` it missed 10 of 4,929 failing tests
  ([why](docs/results.md#failures-missed)). Keep a full run after merging.
- <a id="local"></a>**Free and local.** Apache-2.0; no server, no account.

### Maven

In the build plugins of the POM your modules inherit from, usually the root POM:

```xml
<plugin>
  <groupId>io.github.zeuspizza</groupId>
  <artifactId>yoriwake-maven-plugin</artifactId>
  <version>0.14.0</version>
  <extensions>true</extensions>
</plugin>
```

Commit that edit, then `mvn verify -Dyoriwake.isolatedCapture` once, and `mvn verify -Dyoriwake.select` after an edit.

<a id="requirements"></a>**You need** `git`, tests on JDK 11+, and Gradle 8.14+ on JDK 21+ or Maven 3.9.0+ with
Surefire or Failsafe 3.0.0+. [Android and Kotlin Multiplatform](docs/reference.md#supported-hosts) have limits.

<a id="more"></a>**Check it first:** `yoriwake.observe` in place of `select`, with `isolatedCapture` kept on, runs
every test and reports what it would have skipped or missed: [step by step](docs/getting-started.md).

## Results

<a id="generated-edits"></a>Generated one-file edits in open-source projects, at 0.14.0, each setting on its own set of
edits, both `isolatedCapture` rows on Gradle only. The table counts tests, not minutes.

| Setting | Tests run, median edit | Failures missed | Recording time |
|---|--:|--:|--:|
| Default | 100% | 0 of 5,333 | 1x |
| `isolatedCaptureBudget=2x`: the same for some classes, Gradle only | 86% | 1 of 4,796 | 1.17x |
| `isolatedCapture`: each test class recorded in its own JVM | 52% | 10 of 4,929 | 3.48x |
| `mode=optimistic`: skips more and misses more, before a full run | 40% | 40 of 4,054 | 1x |

- **Time:** with the default settings, one change to micrometer took 98 seconds to test instead of 135.
  Of [seven projects](docs/results.md#test-time-on-seven-changes) five showed no difference, and one with a
  suite of two seconds got slower.
- <a id="real-commits"></a>**Real commits:** with the default settings, 28 commits skipped 18.6% of the
  test runs, and 20 of them ran every test ([by project](docs/reference.md#real-commits-per-project)).

## Most of my tests still run

Test classes usually share a JVM, and what one of them loads stays there for the next. So when that code
changes, yoriwake runs them all. Recording each class in its own JVM helps:
[which setting to choose](docs/reference.md#which-setting-to-choose).

## What you get

- <a id="features"></a>**For coding agents:** the agent asks which tests an edit needs, and whether they all passed.
  [Claude Code, Codex, Copilot and others](integrations/README.md).
- <a id="reading-what-it-decided"></a>**A reason for every test,** run or skipped:
  [what it prints](docs/reference.md#what-it-prints).
- **Mutation testing of a change:** PIT mutates [what the branch changed](docs/reference.md#mutation-testing-with-pit),
  with only the tests that can reach it.
- **Your own rules:** new tests always run, and you can [pin others](docs/commands.md#properties-and-tasks).

## How it works

<a id="why"></a>A full run records with JaCoCo which classes each test executed. A selecting run compares
your files with the recorded commit and skips a test only when the change cannot reach it: a rule you can
check, not a prediction from past builds. [In detail](docs/reference.md#how-it-works), and
[beside five other tools](docs/comparison.md).

## Limits

- **It sees only the test JVM.** A test that a change reaches through a database or another process can be
  skipped by mistake: pin such tests, and keep a full run after merging or every night.
  Was one left out? [Report it](https://github.com/zeuspizza/yoriwake/issues/new?template=missed-test.yml).
- **It does not always pay.** Compiling and starting JVMs take as long as before, so a suite of a few
  minutes or less can get slower.
- **Some tests always run:** plain TestNG, Kotest, plain JUnit 4, and tests run in parallel inside one
  JVM. [Settings change the last two](docs/reference.md#what-is-not-supported), where all limits are listed.

## CI

On GitHub, [the Action](https://github.com/zeuspizza/yoriwake-action) records on your main branch and selects
on pull requests. There are [recipes](docs/ci.md) for GitLab CI, Jenkins, Azure Pipelines and CircleCI, and
[one for any other](docs/reference.md#without-the-action).

## Documentation

- [Getting started](docs/getting-started.md), [commands and settings](docs/commands.md), [reference](docs/reference.md)
- [Results by project](docs/results.md), [benchmarks](docs/benchmarks.md), [earlier releases](docs/history.md)
- [Changelog](CHANGELOG.md), [contributing](CONTRIBUTING.md), [security](SECURITY.md), [contract](docs/contract.md)
- Published on the [Gradle Plugin Portal](https://plugins.gradle.org/plugin/io.github.zeuspizza.yoriwake), [Maven Central](https://central.sonatype.com/artifact/io.github.zeuspizza/yoriwake-maven-plugin) and as a [GitHub Action](https://github.com/zeuspizza/yoriwake-action)

<a id="licence"></a>Licence: Apache-2.0, see [LICENSE](LICENSE); [NOTICE](NOTICE) lists what is shaded into the jars.
