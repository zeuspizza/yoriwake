# How yoriwake compares

Six tools that pick which tests a change needs, side by side: yoriwake, Blastradius, Develocity
Predictive Test Selection, CloudBees Smart Tests (formerly Launchable), and two open-source
coverage-based tools, Tia and SAP Smart Test Picker. Every cell is taken from the tool's own public
pages, cited by a key listed under [Sources](#sources) with the date it was read. A cell with no
source says "not stated". The table describes what each tool says it does; it does not compare how
many tests they skip, because each tool measures that on its own projects and commits, and those
figures do not add up to a comparison.

yoriwake's own figures are on the page of [results](results.md), those of every setting in the
[reference](reference.md#what-each-setting-buys-measured).

## Why yoriwake

Gradle reruns a test task whenever any of its inputs changed, and Maven's Surefire runs on every
build; either way the whole suite runs, and on a suite that takes minutes most of those tests have
nothing to do with the line you just edited. yoriwake selects inside the test run, by recorded
per-test coverage and not by build history, so its answer is a rule you can check.

It is meant for the edit-test loop, a developer's or [an AI agent's](../integrations/README.md), on a suite
that takes more than a couple of minutes, and for pull-request CI with the full suite still running
after merge, nightly or before a release. It is not a better version of Develocity Predictive Test
Selection, a commercial service that learns from build history: it is local and free, and it would
rather run everything than guess.

## How tests are chosen

| Tool | How | Source |
|---|---|---|
| yoriwake | A full run records, per test, the classes it executed (JaCoCo) and what its test JVM loaded and read; a change runs the tests whose record reaches it, plus every test it cannot place. | [Y1](reference.md#how-it-works) |
| Blastradius | A Java agent records the classes each test loads on the base branch; a change runs tests whose classes changed, new or modified tests, and tests whose executed classes reach a changed class through one or two recorded static calls. | [B1] |
| Develocity PTS | A model trained on your Build Scan data (code changes and test outcomes) predicts which tests give useful feedback; new, changed, recently failed and flaky tests are always selected. | [D1] |
| CloudBees Smart Tests | Large language models compare the changed files with the test files; tests are ranked by similarity and the top of the list runs, sized by the optimization target. It does not use code coverage. | [C1], [C2] |
| Tia | Test-to-source mappings from JaCoCo coverage, against the changes since the last stored commit; previously failed tests run again. | [T1] |
| SAP Smart Test Picker | Runtime coverage of the classes and methods each test exercises, joined with a Git diff; new, changed and unmapped tests are included. | [S1] |

## Safety promise

| Tool | Promise | Source |
|---|---|---|
| yoriwake | When it cannot show that skipping a test is safe, it runs every test and names the reason. Only the test JVM is seen, so it recommends a full run after merge or nightly. | [Y1](reference.md#how-it-works), [Y2](../README.md#limits) |
| Blastradius | "Sound by default, not by absolute guarantee"; recommends a daily full run. Lists reflection, generated calls and static paths deeper than two calls as known gaps. | [B1] |
| Develocity PTS | No guarantee; calibrated to catch over 99% of non-flaky test task failures. Recommends periodic full runs. | [D1] |
| CloudBees Smart Tests | No guarantee stated; recommends running the full suite later in the pipeline. | [C3] |
| Tia | No guarantee stated; lists inherited `@Nested` classes as not yet handled. | [T1] |
| SAP Smart Test Picker | "Runtime coverage describes the observed executions, not every possible path." | [S1] |

## Cold start

| Tool | Before the first selection | Source |
|---|---|---|
| yoriwake | One full run records the map. Without a map, or on a CI cache miss, every test runs. | [Y1](reference.md#how-it-works), [Y3](reference.md#ci) |
| Blastradius | One full run on the base branch builds the index; without a usable index every test runs. | [B2] |
| Develocity PTS | Up to 3 days of processing after enabling; no prediction before 14 days of changes and 50 executions of the tests. Until then every test runs, except tests that already passed for identical inputs. | [D1] |
| CloudBees Smart Tests | Docs: not stated. Vendor blog: selection from the first run, no training period. | [C4] |
| Tia | A first seed run with no stored mapping runs everything. | [T1] |
| SAP Smart Test Picker | An inventory, a mapping run and a joined coverage map come first. | [S1] |

## Explainability

| Tool | What it shows | Source |
|---|---|---|
| yoriwake | A console summary per run, one row per test with its verdict and the rule that decided it, and an explain task that answers without running tests. | [Y4](reference.md#what-it-prints) |
| Blastradius | Per-test decisions with `-Dblastradius.explain=true`; a JSON and an HTML report per build. | [B2] |
| Develocity PTS | The Build Scan shows which tests were selected and why; a simulator shows what would have happened. | [D1] |
| CloudBees Smart Tests | Selection docs: not stated. | [C2] |
| Tia | Selected tests listed by cause (changed source, changed test, new test, earlier failure); text and HTML reports. | [T1] |
| SAP Smart Test Picker | A decision file; per-test reasons not stated. | [S1] |

## Where it runs

| Tool | Where | Source |
|---|---|---|
| yoriwake | Inside the build, locally; no server, no account. The map is a directory a CI cache keeps; a GitHub Action caches it and selects on pull requests. | [Y1](reference.md#how-it-works), [Y3](reference.md#ci) |
| Blastradius | Inside the build (Maven and Gradle plugins); no server. The index stays in the workspace for a CI cache, or in an S3-compatible bucket. | [B1] |
| Develocity PTS | The build asks the Develocity server for a prediction; when it cannot reach it, every test runs. | [D1] |
| CloudBees Smart Tests | A hosted service, called by a CLI. Commit metadata, test results and source content are sent to it. | [C5] |
| Tia | Inside the build (Maven and Gradle plugins); the mapping lives in a database. | [T1] |
| SAP Smart Test Picker | Gradle and Maven commands and a command-line tool. | [S1] |

## Build tools and test engines

| Tool | Supported | Source |
|---|---|---|
| yoriwake | Gradle 8.14+ and Maven 3.9+ (Surefire or Failsafe 3.0.0+). Narrows JUnit Jupiter, JUnit 4 on the vintage engine and Spock; plain TestNG and Kotest are recorded and run in full. JDK 21+ for a Gradle build, 11+ for tests. Java, Kotlin, Groovy. | [Y5](reference.md#supported-matrix) |
| Blastradius | Maven and Gradle plugins; JUnit 5; Java and conventional Kotlin sources. JDK 21+ for the build; the test JVM's floor is not stated. | [B1] |
| Develocity PTS | Gradle 5.4+ and Maven (Surefire or Failsafe 2.22.2+); JUnit Platform engines including JUnit 3 and 4, Spock, Kotest, TestNG; Java, Kotlin, Groovy, Scala. | [D1] |
| CloudBees Smart Tests | Any language; Ant, Bazel, Gradle and Maven for Java, and runners of other languages. | [C6] |
| Tia | Maven 3.8.1+ and Gradle 6.1+; JUnit 5, JUnit 6, Spock; Git or Perforce. | [T1] |
| SAP Smart Test Picker | Gradle 8.0 to below 10 and Maven 3.9; JUnit Platform; Java 17+. In-JVM parallel tests not supported. | [S1] |

## Non-source changes

| Tool | A resource, build file or dependency change | Source |
|---|---|---|
| yoriwake | An edited resource runs everything, one the build generates runs the tests that read it; a build file is judged by what it changes in the test task; a dependency bump runs the tests that reached the moved jar; paths no test reads can be listed and ignored. What it cannot place runs everything. | [Y1](reference.md#how-it-works), [Y6](reference.md#build-file-edits), [Y10](reference.md#dependency-bumps), [Y7](reference.md#paths-no-test-reads) |
| Blastradius | A non-source change runs every test. | [B1] |
| Develocity PTS | Extra file inputs must be declared on the test task; dependency changes count toward its history. | [D1] |
| CloudBees Smart Tests | Not stated. | [C2] |
| Tia | Static rules map path patterns to test suites, or to all tests. | [T1] |
| SAP Smart Test Picker | Not stated. | [S1] |

## License and cost

| Tool | License, cost | Source |
|---|---|---|
| yoriwake | Apache-2.0, free. | [Y8](../LICENSE) |
| Blastradius | Apache-2.0, free. | [B1] |
| Develocity PTS | Commercial; an extension that may not be enabled for an installation. Price not stated. | [D2] |
| CloudBees Smart Tests | Commercial, hosted. Price not stated. | [C1] |
| Tia | Apache-2.0, free. | [T1] |
| SAP Smart Test Picker | Apache-2.0; no public release yet (development version 0.3.0-SNAPSHOT). | [S1] |

## Extras

| Tool | Beyond selection | Source |
|---|---|---|
| yoriwake | A replay of your own history, a pre-flight audit, an opt-in optimistic mode, one test JVM per class when recording, pins and declared dependencies, a query and an MCP server for coding agents. | [Y9](commands.md) |
| Blastradius | A validator that replays a project's commits in shadow mode, test timings and metrics files. | [B1], [B2] |
| Develocity PTS | Conservative, standard and fast profiles; a mode that runs the remaining tests; must-run patterns; a simulator. | [D1] |
| CloudBees Smart Tests | Test suite trends, unhealthy test detection, reports, parallelization, notifications. | [C1] |
| Tia | Distributed runs sharing one database. | [T1] |
| SAP Smart Test Picker | A documented map format. | [S1] |

## When to pick something else

- **You already run Develocity**, on Gradle or Maven: its predictive selection learns from the Build
  Scan data you already send. It predicts which tests give useful feedback and makes no guarantee
  ([D1]).
- **Your tests are not on the JVM, or span languages:** CloudBees Smart Tests works with any
  language, if sending source content to a hosted service is acceptable ([C5], [C6]).
- **A short suite:** recording costs time and JVM start does not shrink, so a suite of a couple
  of minutes usually gets slower with yoriwake ([Y2](../README.md#limits)).
- **Most of your tests share one JVM and setup:** yoriwake narrows less there unless each test
  class is recorded in its own JVM, at several times the recording cost
  ([which setting to choose](reference.md#which-setting-to-choose)).
- **Plain TestNG or Kotest:** yoriwake records them but runs them in full ([Y5](reference.md#supported-matrix)).

## Sources

yoriwake's rows describe the pages they link to, as published with this page. The other pages
were read on the date given.

| Key | Page | Read on |
|---|---|---|
| Y1 | [Reference: how it works](reference.md#how-it-works) | current |
| Y2 | [README: limits](../README.md#limits) | current |
| Y3 | [Reference: CI](reference.md#ci) | current |
| Y4 | [Reference: what it prints](reference.md#what-it-prints) | current |
| Y5 | [Reference: supported matrix](reference.md#supported-matrix), [Maven](reference.md#maven) | current |
| Y6 | [Reference: build file edits](reference.md#build-file-edits) | current |
| Y7 | [Reference: paths no test reads](reference.md#paths-no-test-reads) | current |
| Y8 | [LICENSE](../LICENSE) | current |
| Y9 | [Commands and properties](commands.md), [llms.txt](../llms.txt) | current |
| Y10 | [Reference: dependency bumps](reference.md#dependency-bumps) | current |
| B1 | [Blastradius README](https://gitlab.com/khangbao/blastradius), release 0.4.1 | 2026-12-20 |
| B2 | [Blastradius configuration](https://khangbao.gitlab.io/blastradius/configuration.html) | 2026-12-16 |
| D1 | [Develocity Predictive Test Selection](https://docs.develocity.ai/predictive-test-selection/) | 2026-12-16 |
| D2 | [Develocity 2026.4: Predictive Test Selection](https://docs.develocity.ai/2026.4/using-develocity/predictive-test-selection/) | 2026-12-16 |
| C1 | [CloudBees Smart Tests overview](https://docs.cloudbees.com/docs/cloudbees-smart-tests/latest/) | 2026-12-16 |
| C2 | [How we select tests](https://docs.cloudbees.com/docs/cloudbees-smart-tests/latest/features/predictive-test-selection/how-we-select-tests) | 2026-12-16 |
| C3 | [Use cases for predictive test selection](https://docs.cloudbees.com/docs/cloudbees-smart-tests/latest/features/predictive-test-selection/use-cases-for-predictive-test-selection) | 2026-12-16 |
| C4 | [How CloudBees Smart Tests works](https://www.cloudbees.com/blog/how-cloudbees-smart-tests-works) (vendor blog) | 2026-12-16 |
| C5 | [Data privacy and protection](https://docs.cloudbees.com/docs/cloudbees-smart-tests/latest/administration/data-privacy-and-protection) | 2026-12-16 |
| C6 | [Supported languages](https://docs.cloudbees.com/docs/cloudbees-smart-tests/latest/references/supported-languages) | 2026-12-16 |
| T1 | [Tia README](https://github.com/mtgleeson/tiatesting) | 2026-12-16 |
| S1 | [SAP Smart Test Picker README](https://github.com/SAP/smart-test-picker) | 2026-12-16 |

[B1]: https://gitlab.com/khangbao/blastradius
[B2]: https://khangbao.gitlab.io/blastradius/configuration.html
[D1]: https://docs.develocity.ai/predictive-test-selection/
[D2]: https://docs.develocity.ai/2026.4/using-develocity/predictive-test-selection/
[C1]: https://docs.cloudbees.com/docs/cloudbees-smart-tests/latest/
[C2]: https://docs.cloudbees.com/docs/cloudbees-smart-tests/latest/features/predictive-test-selection/how-we-select-tests
[C3]: https://docs.cloudbees.com/docs/cloudbees-smart-tests/latest/features/predictive-test-selection/use-cases-for-predictive-test-selection
[C4]: https://www.cloudbees.com/blog/how-cloudbees-smart-tests-works
[C5]: https://docs.cloudbees.com/docs/cloudbees-smart-tests/latest/administration/data-privacy-and-protection
[C6]: https://docs.cloudbees.com/docs/cloudbees-smart-tests/latest/references/supported-languages
[T1]: https://github.com/mtgleeson/tiatesting
[S1]: https://github.com/SAP/smart-test-picker
