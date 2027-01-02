# Results, project by project

What yoriwake 0.14.0 skipped, missed and cost on open-source projects, good results and bad ones. The
[README](../README.md) quotes from this page. How the edits are made and judged:
[the method](benchmarks.md#method). Every other setting, side by side:
[what each setting buys](reference.md#what-each-setting-buys-measured).

- [Tests skipped](#tests-skipped-with-each-test-class-in-its-own-jvm): 36 projects, recorded with
  `isolatedCapture`.
- [Failures missed](#failures-missed): with the default settings and with `isolatedCapture`.
- [Test time](#test-time-on-seven-changes): seven projects, one change each.

## Tests skipped, with each test class in its own JVM

Recorded with [`isolatedCapture`](reference.md#recording-each-test-class-in-its-own-jvm), an opt-in
setting. For each project we generated edits to single source files of one module and looked at how
many of the tests yoriwake picked. A share counts tests, never time.

- **The median edit:** in 21 of the 36 projects half of the tests or fewer, in 15 of them a quarter or
  fewer, in 5 every test. Over all edits together: 51.7%.
- **With the default settings** the median of the same edits ran every test.

| Project | Module | Tests | Edits | Tests run, median edit | Lowest to highest | Edits that ran every test | Failures missed | Recording time |
|---|---|--:|--:|--:|---|--:|--:|--:|
| ktlint | `ktlint-ruleset-standard` | 1,976 | 4 | 2.2% | 1.6% to 39.2% | 0 | 0 of 150 | 6.58x |
| grails-core | `grails-core` | 664 | 16 | 2.7% | 0.5% to 100% | 1 | none at risk | 2.73x |
| okio | `okio` | 5,053 | 5 | 5.1% | 3.0% to 100% | 1 | 0 of 58 | 1.82x |
| detekt | `detekt-rules-style` | 1,898 | 6 | 6.1% | 1.7% to 50.1% | 0 | 0 of 35 | 3.62x |
| fineract | `fineract-provider` | 1,766 | 10 | 7.1% | 1.9% to 7.9% | 0 | 0 of 28 | 3.47x |
| micrometer | `micrometer-core` | 880 | 16 | 10.2% | 1.4% to 100% | 2 | 0 of 59 | 5.02x |
| kestra | `core` | 2,889 | 9 | 11.6% | 1.3% to 68.2% | 0 | 1 of 44 | 6.78x |
| grpc-java | `grpc-core` | 1,536 | 16 | 11.7% | 2.3% to 61.9% | 0 | 0 of 40 | 3.99x |
| spring-boot | `core:spring-boot` | 3,834 | 13 | 13.4% | 3.8% to 19.6% | 0 | 0 of 124 | 5.03x |
| mockito | `mockito-core` | 2,326 | 16 | 15.1% | 2.1% to 85.3% | 0 | 0 of 77 | 6.55x |
| gradle | `files` | 110 | 14 | 18.5% | 5.6% to 100% | 1 | 0 of 55 | 2.74x |
| micronaut-core | `micronaut-core` | 3,830 | 16 | 21.5% | 0.9% to 100% | 5 | 0 of 7 | 2.08x |
| spring-test | `spring-test` | 3,704 | 8 | 22.9% | 4.3% to 37.7% | 0 | 0 of 96 | 10.92x |
| spring-security | `spring-security-config` | 3,661 | 16 | 23.0% | 2.4% to 63.3% | 0 | 0 of 634 | 5.03x |
| conductor | `conductor-core` | 972 | 16 | 24.8% | 15.8% to 77.8% | 0 | 0 of 39 | 5.35x |
| rxjava | the root project | 14,221 | 10 | 26.2% | 6.9% to 84.4% | 0 | 0 of 9 | 7.44x |
| apache-groovy | `groovy-json` | 1,104 | 7 | 32.6% | 12.7% to 52.1% | 0 | 0 of 20 | 2.06x |
| kafka | `clients` | 9,551 | 10 | 35.7% | 0.5% to 62.7% | 0 | 1 of 12 | 1.65x |
| kafka-core | `core` | 3,038 | 4 | 37.6% | 31.8% to 72.0% | 0 | 1 of 59 | 1.12x |
| resilience4j | `resilience4j-circuitbreaker` | 234 | 8 | 39.7% | 18.5% to 93.6% | 0 | 0 of 14 | 2.86x |
| realworld-springboot-java | the root project | 136 | 16 | 45.3% | 16.7% to 79.4% | 0 | 0 of 88 | 4.86x |
| spring-framework | `spring-beans` | 2,026 | 8 | 51.2% | 10.2% to 100% | 1 | 3 of 22 | 4.54x |
| opentelemetry-java | `sdk:trace` | 272 | 11 | 52.6% | 1.1% to 87.5% | 0 | 0 of 9 | 1.64x |
| iceberg | `iceberg-core` | 4,127 | 16 | 60.7% | 51.9% to 100% | 2 | 0 of 86 | 1.08x |
| spring-petclinic | the root project | 81 | 16 | 77.2% | 16.0% to 98.8% | 0 | 0 of 77 | 2.28x |
| moshi | `moshi` | 1,292 | 27 | 78.6% | 5.9% to 98.5% | 0 | 0 of 1,279 | 3.49x |
| glide | `library:test` | 1,523 | 32 | 80.2% | 80.2% to 100% | 1 | 0 of 334 | 5.21x |
| spring-boot-webmvc-test | `module:spring-boot-webmvc-test` | 64 | 8 | 82.8% | 82.8% to 92.2% | 0 | none at risk | 2.11x |
| mockk | `modules:mockk` | 742 | 16 | 91.0% | 4.9% to 100% | 6 | 3 of 672 | 4.02x |
| armeria | `grpc` | 792 | 13 | 93.7% | 92.7% to 94.2% | 0 | 0 of 453 | 1.71x |
| okhttp | `okhttp-tls` | 112 | 5 | 94.6% | 25.9% to 100% | 1 | 0 of 88 | 0.93x |
| anki-android | `AnkiDroid` | 2,133 | 16 | 100% | 81.3% to 100% | 9 | 0 of 8 | 3.62x |
| arrow | `arrow-core` | 644 | 3 | 100% | 78.7% to 100% | 2 | none at risk | 2.71x |
| duckduckgo-android | `app` | 6,349 | 16 | 100% | 0.1% to 100% | 11 | 1 of 25 | 1.79x |
| junit5 | `jupiter-tests` | 2,630 | 16 | 100% | 100% | 15 | 0 of 208 | 6.50x |
| kotlinx-serialization | `kotlinx-serialization-hocon` | 80 | 2 | 100% | 100% | 2 | 0 of 20 | 2.05x |
| **36 projects** | | | **441** | **51.7%** | 0.1% to 100% | **60** | **10 of 4,929** | **3.48x** |

- **Where it comes from:** the plugin at [`a27686a`](https://github.com/zeuspizza/yoriwake/commit/a27686a),
  GitHub's runners, 2026-12-28. The same rows are the line "Isolated recording" in
  [what each setting buys](reference.md#what-each-setting-buys-measured).
- **Tests:** the tests the recording knows, in the median edit.
- **Tests run:** what yoriwake decided for the edit. An edit that broke no test was only asked about, not
  run, as nothing could be missed on it: 171 of the 441. One of junit5's edits has no count.
- **Failures missed:** of the tests the project's edits broke, those yoriwake did not run. Edits that
  ran every test are among them, and those cannot miss any.
- **Recording time:** the recording with `isolatedCapture` against the default one of the same job. It
  ran 4 test JVMs at a time, 2 on anki-android and fineract; one at a time takes longer.
- **Few edits:** most projects have 16 or fewer, arrow 3 and kotlinx-serialization 2. So a row
  shows what happened on those edits, not a rate.
- **It belongs to this release.** At 0.13.0 the median was 7.3% on detekt, 2.7% on fineract, 11.7% on
  grpc-java and 13.4% on spring-boot, each on as many edits.
- **Not in the table:** the Maven projects, where this was not measured; bitwarden-android, whose
  recording needs more time than the job has; kotest, one of whose tests hangs alone in a JVM.

## Failures missed

| Settings | Projects | Edits | Failures missed |
|---|--:|--:|--:|
| Default, only edits on which it left tests out and others failed | [see below](#the-883) | 92 | **0 of 883** |
| Default, every edit | 42 | 512 | 0 of 5,333 |
| `isolatedCapture`, every edit | 36 | 441 | 10 of 4,929 |

<a id="the-883"></a>

- **0 of 883.** On most edits the default runs every test and cannot miss one. So the first row counts only
  the 92 edits where it could. They come from the 42 projects and from seven test set-ups of
  our own (samples, and variants of two projects' builds); the other two rows leave those seven out. 2 more
  failures could not be judged, as two tests share a name.
- **One more test is not counted.** It failed on duckduckgo-android after the default had left it out. It
  waits up to a time limit and passed on the retry in the same run. With `isolatedCapture` the same
  test is counted.
- **The 10:** 3 are tests that a hanging build never reached, and that build failed. 3 fail by an
  order of constructors that Java does not promise, 3 by a time limit, and 1 read a file before it was
  written. In none did yoriwake leave out a test that the edit reached.
  [Each of them](reference.md#what-each-setting-buys-measured).

These are generated edits. On [28 real commits](reference.md#real-commits-per-project) only 2 failures were
at risk, too few to say anything.

## Test time on seven changes

One change per project, written by a coding agent as part of this measurement. Each command ran on the same
files: the module's whole test task without yoriwake, then a selecting run against a default recording and
against one with `isolatedCapture`.

| Project | Tests run: all, default, `isolatedCapture` | Seconds: all, default, `isolatedCapture` | Default | `isolatedCapture` |
|---|---|---|---|---|
| micrometer, `micrometer-core` | 1,041, 426, 8 | 135, 98, 95 | **27% less time** | **29% less time** |
| Apache ShenYu, `shenyu-common` (Maven) | 825, 529, 61 | 29, 33, 19 | no difference shown | **36% less time** |
| mockito, `mockito-core` | 2,326, 2,326, 49 | 46, 50, 9 | no difference shown | the build **failed**, see below |
| armeria, `grpc` | 681, 681, 631 | 256, 270, 270 | no difference shown | no difference shown |
| spring-petclinic | 83, 83, 83 | 35, 36, 32 | no difference shown | no difference shown |
| rxjava | 15,118, 15,118, no result | 173, 174, no result | no difference shown | no result, see below |
| moshi, `moshi` | 1,264, 1,264, 988 | 1.9, 3.6, 3.5 | **slower** | **slower** |

- **How:** yoriwake 0.14.0 on an Apple M1 Max with 64 GB, 2026-12-29 and 30. The seconds are the whole
  command, compilation included, without a build cache: the median of three timed rounds after one that is
  not counted. A difference is shown only where the medians are over 18% apart and all three rounds agree.
  micrometer, armeria, moshi and rxjava were done twice, with the same outcome; the first is in the table.
- **Tests skipped is not time saved.** On micrometer 8 tests took about as long as 426: one class, which the
  change needs, takes about 85 seconds of either run.
- **ShenYu's counts** include 24 tests of a module it depends on.
- **mockito's 9 seconds are no saving.** `AnswersWithDelayTest.should_delay` allows a wait of 500 ms to
  be 15 ms off, and failed in all four of the short runs. Alone it also fails without yoriwake, in 2 of 3 runs.
- **rxjava's recording with `isolatedCapture`** ran out of memory in Gradle's daemon as it wrote the map, with
  the 512 MB Gradle gives it by default. Since 0.15.0 it fits: recorded twice there, and a selecting run narrows.
- **moshi's suite** takes under two seconds. There is nothing to win.
- **The recording comes first** and is not in these seconds. With the default settings it took 138 s on
  micrometer; with `isolatedCapture` 396 s there and 176 s on ShenYu.
- **What this does not say:** how often a change gets faster, how long an agent's whole session takes, or
  what another machine measures. In no run was a failing test left out that failed again when repeated, but no
  change here had broken one.
