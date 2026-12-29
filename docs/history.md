# History

Figures and notes of releases before 0.14.0, moved out of the [README](../README.md) and the
[reference](reference.md), which describe the current release and keep 0.13.0's headline figures
beside it. Nothing here is current: each
figure names the release that produced it, and rows of different releases do not compare.

## Real commits: headline rows

The README shows the release it ships with; the headline figures of the earlier ones are kept here.

| Measured | Projects | Commits | Tests skipped | Failures missed |
|---|--:|--:|--:|--:|
| 0.12.0 (`0bf933c`), commits chosen by kind of change | 6 | 17 | 20.8% pooled | 0 of 1 |
| 0.11.0 (`f469328`), commits chosen by kind of change | 6 | 17 | 20.8% pooled | 0 of 1 |
| 0.10.0 (`aaad2f9`), latest commits | 12 | 224 | 26.9% pooled, 20.7% median | 0 of 6 |
| 0.9.0 (`f924ecf`), latest commits | 34 | 634 | 15.7% pooled, 7.2% median | 0 of 21 |
| 0.7.0, consecutive commits | 8 | — | 23.2% pooled | 0 of 370 |

- **Most skipped at 0.10.0:** commons-io 83.4%, moshi 80.0%, grpc-java 65.3%, resilience4j 65.0%,
  jsoup 50.1%. Three of the 12 skipped none.
- **Most skipped at 0.9.0:** commons-io 82.0%, moshi 80.0%, grpc-java 60.0%, jsoup 50.1%,
  resilience4j 50.0%. Nine of the 34 skipped none. 0.10.0 measured 12 projects, five of them for the
  first time (camel, dubbo, duckduckgo-android, fineract and jsoup's Failsafe tests), so its shares
  do not compare with 0.9.0's 34.
- Real commits rarely break a test, so 0 of 21 says little alone; most of 0.7.0's 370 are in
  commons-io and in shenyu, which ran everything.
- Optimistic mode at 0.9.0 missed 54 of the failures it put at risk in its offline replay (55 in
  the generated-edit table), which left out 21 of glide's 31 edits; 0.10.0's covers them, so the two
  do not compare. Without glide, 17 were missed at 0.9.0 and 16 at 0.10.0. The replay
  did not know the edits on which the mode runs every test
  ([why](#what-each-setting-bought-at-0110)), so it may name a few misses too many.

## Real commits, per project

The default setting's real-commit figures, per project, at 0.10.0 (`aaad2f9`): the 20 latest
first-parent commits of each project's default branch, each selected against its parent's map and
checked against its own full run. Fewer executions is the share of test executions the selection
did not run, pooled over the project's commits; at risk is the tests that fail at a commit and
passed at its parent. One run each. This run measured 12 projects.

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

## What each setting bought at 0.13.0

Measured at 0.13.0 (`510b74f`) on two samples, on GitHub's shared runners. Generated edits: 515
single-file changes, 236 of which broke a test, in 42 open-source Gradle and Maven projects, the
same 42 as at 0.12.0, each selected against a map recorded with each setting. Real commits: 17
commits of 6 projects, chosen by [kind of change](#real-commits-at-0130-by-kind-of-change) and the same as at
0.12.0, each selected against its parent's map and checked against its own full run. Rows of one
sample, not rates; [0.12.0's](#what-each-setting-bought-at-0120).

That commit holds all the code of the release; only documentation changed after it.

| Setting | Projects | Changes | Failures missed | Tests selected per change (median) | Share of suite (median) | Recording time vs default | Real commits: test executions of full | Real commits: missed of at risk |
|---|--:|--:|--:|--:|--:|---|--:|--:|
| Default (shared recording) | 42 | 515 (388 narrowed) | 0 of 5,305 | 1,523 | 100.0% | 1x | 79.2% | 0 of 1 |
| Isolated recording (`isolatedCapture`), forks 2, 4 | 35 | 431 (375 narrowed) | 4 of 4,861 | 676 | 51.8% | 3.71x (median of 35 projects) | not measured | not measured |
| &nbsp;&nbsp;default on the same rows |  | 431 (341 narrowed) | 0 of 4,861 | 1,523 | 100.0% |  |  |  |
| Isolated-capture budget (`isolatedCaptureBudget`), 2x | 32 | 403 (369 narrowed) | 1 of 4,770 | 1,011 | 76.9% | 1.65x (median of 32 projects) | not measured | not measured |
| &nbsp;&nbsp;default on the same rows |  | 403 (339 narrowed) | 0 of 4,770 | 1,464 | 100.0% |  |  |  |
| Optimistic mode (`mode=optimistic`) | 39 | 388 (344 narrowed) | 41 of 4,028 | 293 | 38.5% | same as default (records nothing of its own) | 80.3% (15 of the 17) | 0 of 1 |
| &nbsp;&nbsp;default on the same rows |  | 388 (388 narrowed) | 0 of 4,028 | 1,220 | 100.0% |  |  |  |

- **Failures missed:** the induced failures a setting's selection did not run, of those induced on
  the same changes; only a change that narrowed could miss one. A test that failed in the full run
  and passes alone on the same change still counts as missed.
- **The default missed 0;** at 0.12.0 it missed 4 of 5,332. Those 4 were tests that failed for a
  reason of their own, such as a time limit ([each of
  them](#what-each-setting-bought-at-0120)). Nothing in 0.13.0 is about them, so do not
  read 4 and 0 as an improvement.
- **Where a miss was possible:** over the whole run, seven test set-ups of this project's included,
  the default's selections left out tests on 93 changes that broke tests. 838 failures were induced
  there and none was missed; 2 could not be judged, since two tests share the failing test's name.
  At 0.12.0: 101 changes, 1,029 failures, 4 missed, 2 not judged.
- **The default runs a little more than at 0.12.0:** 169 of the 515 changes ran less than the whole
  suite (176 of 513 then), and the median of those ran 92.5% of it, as then. Of the 503 changes
  measured at both, 5 run more tests now and none fewer. Two rename a class, which now also runs the
  tests that listed the project's classes ([a new class](reference.md#a-new-class)). Three are
  duckduckgo-android's: 197 generated classes came out of the build different from the recording's,
  with no source changed behind them, so every test ran. Why the generator did that was not looked
  into.
- **The isolated recording missed 4 and the budget 1.** They are flaky tests with timing races, not
  failures of the change: in all five the test cannot reach the changed code, and it passed alone 3
  of 3 times with the change in place. Two of them also failed on the unchanged code. The other
  three are explained from their code; we did not see them fail there:
  - kafka, `Tls12SelectorTest.testCloseOldestConnection`: it closes an idle connection while the TLS
    handshake may still be running. It failed on the unchanged code too.
  - kafka, `Tls12SelectorTest.testBytesBufferedChannelAfterMute`: it waits up to 2 seconds for a state
    that passes quickly.
  - kafka, `ApplicationEventHandlerTest.testRecordApplicationEventQueueSize`: a thread it starts has 50
    ms to answer. 0.12.0 missed it as well, on another change.
  - kestra, `PurgeKVTest.should_delete_every_keys_matching_pattern`: two entries have to expire within 1
    ms.
  - micrometer, with the budget, `GrpcCoroutinesTest`, "unary rpc should propagate observation": it
    reads a name that is set only when the server is done. It failed on the unchanged code too.
- **Optimistic mode's 41 misses** are the cost it is chosen for; 25 are in one Spring Boot
  application, and the default missed none of them. It is replayed offline from each change the
  default narrowed: the release's own selector decides again over the kept map and record. More on its figures below.
- **Real commits:** 0.13.0 changes nothing on these: each commit ran as many tests as at 0.12.0. 1
  failure was at risk on the 17, in jsoup, on a commit that ran every test, so "0 missed" there says
  next to nothing; the generated edits stay the figure for what a setting misses. The isolated
  recording was not measured on them. Optimistic mode's 80.3% is over 15 of the 17: on two commits
  of jsoup that edit its POM, what the mode would do could not be told. On those 15 it runs as many
  tests as at 0.12.0, whose 77.9% was over all 17.
- **Each setting is compared on the changes both it and the default measured**, with the default's
  figures on those changes beneath it. Isolated recording and the budget are Gradle-only here:
  camel, dubbo, jsoup and spring-petclinic-maven are Maven projects.
- **No result for isolated recording:** micrometer, whose recording our benchmark ended when a round
  of [test retries](reference.md#retrying-failed-tests) printed nothing for 10 minutes; bitwarden-android, whose
  test classes, each in a JVM of its own, need more time than the job has; and kotest, one of whose
  tests hangs in a JVM of its own. The last two were not tried. One of kafka's 21 parts is missing,
  in the budget too: its one change stalled.
- **No result for the budget:** anki-android, duckduckgo-android and iceberg, for want of time in
  the job; kafka-core, not tried; kotest and okhttp, where it picked no class to isolate. The budget
  row is the first budgeted recording after a shared one.
- **Tests and shares count tests, not time.** The default's median share is 100% because most
  changes still ran the whole suite. A narrowed run also keeps its fixed costs (configuration,
  compilation, JVM start).
- **Recording time** is each project's recording with the setting over its shared recording in the
  same job, the median of those ratios. The budget's took more than twice the shared one on 5 of 32
  projects, mockk the most at 3.18x.
- **Isolated recording costs less than at 0.12.0:** on the 35 projects measured at both, the median
  went from 5.15x to 3.71x. On Gradle, a class without a test no longer gets a JVM of its own
  ([more](reference.md#recording-each-test-class-in-its-own-jvm)). The published 5.44x was over 36 projects,
  micrometer included. The budget's median is 1.66x at both on the same 31.
- **The isolated recording's share did not get worse by 6.5 points:** 45.3% at 0.12.0 and 51.8% now
  come from different samples. On the 422 changes measured at both, the median was 51.9% then and is
  52.6% now; 11 of them run more tests now and 15 fewer.

What optimistic mode misses, measured at 0.13.0 (`510b74f`): replayed offline, with the release's own selector
over the maps and per-test records kept of 388 narrowed generated edits in 39 open-source projects,
it would have missed 41 of the 4,019 failures the two windows put at risk (1.02%), 25 of them in one
Spring Boot application, realworld-springboot-java (of its 88). With it, dubbo, kafka, micrometer
and opentelemetry-java are the suites over 5%: suites not to use it on. How far it narrows: on 44 of
the edits it ran the whole suite. Over all 388 it ran 338,442 tests where the safe rule ran 702,458
(51.8% fewer). On the 243 of them in single-JVM suites the median ran 44.3 percentage points less of
the suite, but the answer is per suite: 62 to 93 points on grpc-java, spring-test, spring-boot,
dubbo, spring-security, moshi, realworld-springboot-java, mockito, camel and spring-framework; at
most 6 on kestra, micronaut-core, jsoup, conductor, armeria, iceberg, junit5, kotlinx-serialization,
spring-boot-webmvc-test and spring-petclinic. Shares of tests, not of time. On 15 of the 17 real
commits measured, 1 failure was at risk and the mode would have run that test, which says little: few
real commits break a test.

**It skips less than at 0.12.0** ([its figures](#what-each-setting-bought-at-0120)): the
median edit ran 38.5% of the suite, 35.3% then. Part of that is the sample. On the 374 edits
measured at both, 7 run more tests now and none fewer. All 7 rename a class: since 0.13.0 a moved,
renamed or deleted class also runs the tests that listed the project's classes, and the mode keeps
that rule. Six of them are mockk's, where the mode ran a median 87.1 points less of the suite at
0.12.0 and 11.4 now.

One thing the records leave open: some JUnit 4 and TestNG runners cannot leave out a single test of
a class. Of the 370,587 tests the mode left out, up to 68,719 are such tests, and may run after all
beside another test of their class.

### Real commits at 0.13.0, by kind of change

The default setting's real-commit figures above, by kind of change and per project, at 0.13.0
(`510b74f`): commits picked from the projects' histories for the kind of change each makes, each
selected against its parent's map and checked against its own full run. Fewer executions is the
share of test executions the selection did not run, pooled; at risk is the tests that fail at a
commit and passed at its parent. One run each, and one or two commits per kind: a row says what
happened on those commits, not what a kind of change usually does.

**The set is small and one-sided.** 13 of the 17 commits are of projects built with Maven, and two
projects, jsoup and shenyu, give 11 of the 17. It shows whether a release changed what happens on
the same commits, not what you can expect on yours.

**0.13.0 changes nothing on these 23 commits.** They are the commits 0.11.0 and 0.12.0 were measured
on, and every figure below is the same as [then](#real-commits-at-0110-by-kind-of-change):
as many tests selected on each commit, for the same reason.

| Kind of change | Commits measured | Narrowed | Test executions selected / full | Fewer executions | Missed of at risk |
|---|--:|--:|--:|--:|--:|
| leaf body | 2 | 0 | 9,146 / 9,146 | 0.0% | none at risk |
| central class | 2 | 0 | 3,437 / 3,437 | 0.0% | 0 of 1 |
| constant or interface | 2 | 1 | 3,052 / 4,568 | 33.2% | none at risk |
| kotlin move | 1 | 0 | 1,253 / 1,253 | 0.0% | none at risk |
| resource | 2 | 0 | 5,873 / 5,873 | 0.0% | none at risk |
| build script | 2 | 2 | 0 / 2,328 | 100.0% | none at risk |
| dependency bump | 2 | 1 | 1,688 / 2,952 | 42.8% | none at risk |
| docs only | 2 | 2 | 0 / 3,686 | 100.0% | none at risk |
| test only | 2 | 0 | 9,034 / 9,034 | 0.0% | none at risk |
| All kinds | 17 | 6 | 33,483 / 42,277 | 20.8% | 0 of 1 |
| armeria's commits, added outside the pick | 6 | 0 | 5,070 / 5,070 | 0.0% | none at risk |

| Project | Commits measured | Narrowed | Test executions selected / full | Fewer executions | Missed of at risk |
|---|--:|--:|--:|--:|--:|
| armeria | 6 | 0 | 5,070 / 5,070 | 0.0% | none at risk |
| commons-io | 2 | 0 | 12,218 / 12,218 | 0.0% | none at risk |
| grails-core | 1 | 1 | 0 / 632 | 100.0% | none at risk |
| grpc-java | 1 | 1 | 0 / 1,516 | 100.0% | none at risk |
| jsoup | 6 | 3 | 5,125 / 10,507 | 51.2% | 0 of 1 |
| moshi | 2 | 1 | 1,253 / 2,517 | 50.2% | none at risk |
| shenyu | 5 | 0 | 14,887 / 14,887 | 0.0% | none at risk |

No commit was left out. The one failure at risk, on a jsoup commit, was in a test the commit left
alone; that commit ran every test. In the builds of commons-io's two commits JaCoCo's agent did not
reach the test JVM, so yoriwake declined them and every test ran; shenyu's five and armeria's six
ran every test too. Isolated recording was not measured on these commits.

Two more commits were walked because each broke tests it left unchanged; they are in no row above.
commons-io `6c9f737d` narrowed and missed 0 of 179 failures at risk. resilience4j `a8a33164` ran
every test, on the isolated map too, so its one failure could not be missed. At 0.12.0 it ran 234 of
252 on the isolated map.

## What each setting bought at 0.12.0

Measured at 0.12.0 (`1d12b54`) on two samples, on GitHub's shared runners. Generated edits: 513
single-file changes, 235 of which broke a test, in 42 open-source Gradle and Maven projects, the
same 42 as at 0.11.0, each selected against a map recorded with each setting. Real commits: 17
commits of 6 projects, chosen by kind of change and the same as at 0.11.0 ([by
kind](#real-commits-at-0110-by-kind-of-change), the same figures), measured with the release's own code (`0bf933c`), each selected
against its parent's map and checked against its own full run. Rows of one sample, not rates;
[0.11.0's](#what-each-setting-bought-at-0110).

The release holds one fix made after that commit, to how the plugin puts its agent's jar in place;
no rule that selects tests changed, and the edits were not measured again.

| Setting | Projects | Changes | Failures missed | Tests selected per change (median) | Share of suite (median) | Recording time vs default | Real commits: test executions of full | Real commits: missed of at risk |
|---|--:|--:|--:|--:|--:|---|--:|--:|
| Default (shared recording) | 42 | 513 (389 narrowed) | 4 of 5,332 (4 order-dependent) | 1,496 | 100.0% | 1x | 79.2% | 0 of 1 |
| Isolated recording (`isolatedCapture`), forks 2, 4 | 36 | 444 (395 narrowed) | 9 of 4,928 (9 order-dependent) | 649 | 45.3% | 5.44x (median of 36 projects) | not measured | not measured |
| &nbsp;&nbsp;default on the same rows |  | 444 (356 narrowed) | 4 of 4,928 (4 order-dependent) | 1,523 | 100.0% |  |  |  |
| Isolated-capture budget (`isolatedCaptureBudget`), 2x | 31 | 385 (349 narrowed) | 0 of 4,773 | 969 | 77.6% | 1.66x (median of 31 projects) | not measured | not measured |
| &nbsp;&nbsp;default on the same rows |  | 385 (322 narrowed) | 1 of 4,773 (1 order-dependent) | 1,292 | 100.0% |  |  |  |
| Optimistic mode (`mode=optimistic`) | 39 | 389 (346 narrowed) | 46 of 4,053 | 253 | 35.3% | same as default (records nothing of its own) | 77.9% | 0 of 1 |
| &nbsp;&nbsp;default on the same rows |  | 389 (389 narrowed) | 4 of 4,053 | 1,199 | 100.0% |  |  |  |

- **Failures missed:** the induced failures a setting's selection did not run, of those induced on
  the same changes; only a change that narrowed could miss one. A test that failed in the full run
  and passes alone on the same change is counted as missed, and as order-dependent.
- **The default missed 4;** at 0.11.0 it missed 0 of 5,320. All 4 pass alone on the changed code,
  and no recorded coverage links any of them to the change:
  - kafka, `ApplicationEventHandlerTest.testRecordApplicationEventQueueSize`: a thread it starts had
    not answered within the test's own limit of 50 ms.
  - kafka, `Tls12SelectorTest.testConnectionWithCustomKeyManager`: a wait of the test's own ran out
    after 2,000 ms.
  - kafka, `Tls13SslFactoryTest.testSslFactoryWithIncorrectProviderClassConfiguration`, later in the
    same JVM: it expects a security provider to be missing, and the test above, which removes
    that provider in its last lines, had failed before it got there.
  - micrometer, `JvmGcMetricsTest.gcMetricsAvailableAfterGc`: it fails now and then, on 5 of that
    project's 16 changes here and on 2 of 13 at 0.11.0.
- **The other settings:** the isolated recording's 9 misses are the default's 4 and 5 more that pass
  alone too: one test of spring-framework on three changes, one of kafka, and micrometer's test once
  more. The budget missed none, but has no result for kafka; on its changes the default missed 1. An
  [order-dependent test](reference.md#what-is-not-supported) is one no setting protects. Optimistic mode's 46
  hold the default's 4; the other 42 are the cost it is chosen for.
- **Each setting is compared on the changes both it and the default measured**, with the default's
  figures on those changes beneath it. Isolated recording and the budget are Gradle-only here:
  camel, dubbo, jsoup and spring-petclinic-maven are Maven projects. Isolated recording was not
  tried on bitwarden-android (its test classes, each in a JVM of its own, need more time than the
  job has) and kotest (one of its tests hangs in a JVM of its own), and one kafka change that
  stalled has no result. The budget has no result for anki-android, duckduckgo-android, iceberg and
  kafka, whose recordings ran out of the job's time, was not tried on kafka-core, and picked no
  class to isolate on kotest and okhttp. The budget row is the first budgeted recording after a
  shared one. Optimistic mode is replayed offline from each change the default narrowed: the
  release's own selector decides again over the kept map and record. Its row was corrected after the
  release, see below: it read 47 missed, 174 tests and 27.9%.
- **Tests and shares count tests, not time.** The default's median share is 100% because most
  changes still ran the whole suite: 176 of the 513 ran less, and the median of those ran 92.5% of
  it. A narrowed run also keeps its fixed costs (configuration, compilation, JVM start).
- **Recording time** is each project's recording with the setting over its shared recording in the
  same job, the median of those ratios. At 0.11.0 it was 4.20x for the isolated recording and 1.06x
  for the budget. The budget's first recording picked more classes than then on most projects and
  took more than twice the shared one on 7 of 31, mockk the most at 3.66x. The picking code did not
  change; why the ratios rose was not looked into.
- **Real commits:** 0.12.0 changes nothing on these: each commit ran as many tests as at 0.11.0,
  for the same reason. 1 failure was at risk on the 17, in jsoup, on a commit that ran every test,
  so "0 missed" there says next to nothing; the generated edits stay the figure for what a setting
  misses. The isolated recording was not measured on them, and optimistic mode's row counts all 17.
- **Where a miss was possible:** over the whole run, seven test set-ups of this project's included,
  the default's selections left out tests on 101 changes that broke tests. 1,029 failures were
  induced there and the 4 above were missed; 2 more could not be judged, since two tests share the
  failing test's name. At 0.11.0: 96 changes, 1,016 failures, 0 missed, 2 not judged.

What optimistic mode misses, measured at 0.12.0 (`1d12b54`): replayed offline, with the release's own selector over
the maps and per-test records kept of 389 narrowed generated edits in 39 open-source projects, it would
have missed 42 of the 4,044 failures the two windows put at risk (1.04%), 25 of them in one Spring Boot
application, realworld-springboot-java (of its 88). With it, dubbo, opentelemetry-java and
spring-framework are the suites over 5%: suites not to use it on. How far it narrows: on 43 of the
edits it ran the whole suite. Over all 389 it ran 319,707 tests where the safe rule ran 680,677 (53.0%
fewer). On the 254 of them in single-JVM suites the median ran 44.6 percentage points less of the
suite, but the answer is per suite: 63 to 93 points on grpc-java, spring-test, spring-boot, mockk,
dubbo, spring-security, moshi, realworld-springboot-java, mockito, camel and spring-framework; at most
6 on kestra, micronaut-core, jsoup, conductor, armeria, iceberg, junit5, kotlinx-serialization,
spring-boot-webmvc-test and spring-petclinic. Shares of tests, not of time. On the 17 real commits
measured, 1 failure was at risk and the mode would have run that test, which says little: few real
commits break a test.

**These figures were corrected after the release.** Those first published for 0.12.0 (62.3% fewer
tests, a median share of 27.9%, 52.7 points) were too good. The replay behind them read only the rules
recorded for each test and did not know the mode's own full runs, so it counted those 43 edits as
narrowed. The misses hardly change: 43 of 4,044 before. The shares published for 0.7.0 to 0.11.0 come
from the same replay and are too good for the same reason; they were not computed again.

One thing the records leave open: some JUnit 4 runners cannot leave out a single test of a class. Of
the 373,704 tests the mode left out, up to 19,295 may run after all for that reason, beside another
test of their class. If all of them did, the median share would be 44.5% instead of 35.3%.

Of the two commits walked apart at 0.12.0 because each broke tests it left unchanged, commons-io
`6c9f737d` narrowed and missed 0 of 179 failures at risk. resilience4j `a8a33164` ran every test
with the default setting; on the isolated map it ran 234 of 252 and missed 0 of 1.

## What each setting bought at 0.11.0

Measured at 0.11.0 (`2b528a8`) on two samples, on GitHub's shared runners. Generated edits: 502
single-file changes, 234 of which broke a test, in 42 open-source Gradle and Maven projects, each
selected against a map recorded with each setting. Real commits: 17 commits of 6 projects, chosen by
kind of change ([by kind](#real-commits-at-0110-by-kind-of-change)), each selected against its parent's map and
checked against its own full run; the real-commit columns do not compare with earlier releases'. Rows of one sample, not rates.

The release holds fixes made after that commit. With them (`9c20398`) a smaller sample was
measured, eight projects, one of them this project's own demo: selection could have missed a test
on 14 edits, which provoked 185 failures, and missed none. The table's other figures were not
measured again.

| Setting | Projects | Changes | Failures missed | Tests selected per change (median) | Share of suite (median) | Recording time vs default | Real commits: test executions of full | Real commits: missed of at risk |
|---|--:|--:|--:|--:|--:|---|--:|--:|
| Default (shared recording) | 42 | 502 (379 narrowed) | 0 of 5,320 | 1,464 | 100.0% | 1x | 79.2% | 0 of 1 |
| Isolated recording (`isolatedCapture`), forks 2, 4 | 36 | 431 (382 narrowed) | 6 of 4,915 (6 order-dependent) | 648 | 52.6% | 4.20x (median of 36 projects) | not measured | not measured |
| &nbsp;&nbsp;default on the same rows |  | 431 (346 narrowed) | 0 of 4,915 | 1,523 | 100.0% |  |  |  |
| Isolated-capture budget (`isolatedCaptureBudget`), 2x | 28 | 346 (316 narrowed) | 0 of 3,432 | 1,013 | 80.6% | 1.06x (median of 28 projects) | not measured | not measured |
| &nbsp;&nbsp;default on the same rows |  | 346 (293 narrowed) | 0 of 3,432 | 1,452 | 100.0% |  |  |  |
| Optimistic mode (`mode=optimistic`) | 39 | 379 (379 narrowed) | 40 of 4,050 | 172 (too low, see below) | 28.7% (too low, see below) | same as default (records nothing of its own) | 77.9% | 0 of 1 |
| &nbsp;&nbsp;default on the same rows |  | 379 (379 narrowed) | 0 of 4,050 | 1,137 | 100.0% |  |  |  |

- **Failures missed:** the induced failures a setting's selection did not run, of those induced on
  the same changes; only a change that narrowed could miss one. The default and the budget missed
  none. Every miss of the isolated recording is an [order-dependent test](reference.md#what-is-not-supported):
  it passes alone and fails only in the order the narrowed run put it in. Optimistic mode's misses
  are the cost it is chosen for.
- **Each setting is compared on the changes both it and the default measured**, with the default's
  figures on those changes beneath it. Isolated recording and the budget are Gradle-only here:
  camel, dubbo, jsoup and spring-petclinic-maven are Maven projects. Isolated recording was not
  tried on bitwarden-android (its test classes, each in a JVM of its own, need more time than the
  job has) and kotest (one of its tests hangs in a JVM of its own), and one kafka change that
  stalled has no result. The budget has no result for anki-android, duckduckgo-android, iceberg,
  kafka and kestra, whose recordings ran out of the job's time, was not tried on kafka-core, and
  picked no class to isolate on kotest, kotlinx-serialization, moshi and okhttp. The budget row is
  the first budgeted recording after a shared one. Optimistic mode is replayed offline from each
  narrowed change's decision record.
- **Tests and shares count tests, not time.** The default's median share is 100% because most
  changes still ran the whole suite; a narrowed run also keeps its fixed costs (configuration,
  compilation, JVM start).
- **Recording time** is each project's recording with the setting over its shared recording in the
  same job, the median of those ratios.
- **Real commits** rarely break a test: 1 failure was at risk on these 17, in jsoup, on a commit
  that ran every test. "0 missed" there says next to nothing; the generated edits stay the figure
  for what a setting misses. The isolated recording was not measured on them, and optimistic mode's
  row counts all 17.
- **Where a miss was possible:** over the 48 projects of the same run, the default's selections left
  out tests on 96 changes that broke tests; 1,016 failures were induced there and none was seen
  missed. 2 of them could not be judged, since two tests share the failing test's name.

**Optimistic mode's shares at 0.11.0 are too good:** the mode runs more tests than they say. The
replay behind them did not know that the mode runs every test when tests loaded a changed class and
none executed it, and counted such edits as narrowed. They were not computed again. At 0.12.0 the same
mistake gave a median share of 27.9%; the corrected one is 35.3% ([the
correction](#what-each-setting-bought-at-0120)). The misses changed by one there, from 47 to 46 of 4,053.

What optimistic mode misses, measured at 0.11.0 (`2b528a8`): replayed offline from the per-test
rules recorded on 379 narrowed generated edits in 39 open-source projects, it would have missed 40
of the 4,043 failures the two windows put at risk (0.99%), 25 of them in one Spring Boot
application, realworld-springboot-java (of its 88). With it, dubbo, kafka and opentelemetry-java are
the suites over 5%: suites not to use it on. How far it narrows: it ran 252,156 of the 640,562 tests
the safe rule ran on those edits (60.6% fewer, too good as said above); on the 242 of them in
single-JVM suites the median ran 52.7 percentage points less of the suite, but the answer is per
suite: 66 to 94 points on grpc-java, camel, spring-test, spring-boot, mockk, dubbo, spring-security,
moshi, realworld-springboot-java, mockito and spring-framework; at most 6 on kestra, micronaut-core,
conductor, armeria, iceberg, junit5, kotlinx-serialization, spring-boot-webmvc-test and
spring-petclinic. Shares of tests, not of time. On the 17 real commits measured, 1 failure was at
risk and the mode would have run that test, which says little: few real commits break a test.

### Real commits at 0.11.0, by kind of change

The default setting's real-commit figures above, by kind of change and per project, at 0.11.0
(`f469328`, the same plugin as `2b528a8`): commits picked from the projects' histories for the kind
of change each makes, each selected against its parent's map and checked against its own full run.
Fewer executions is the share of test executions the selection did not run, pooled; at risk is the
tests that fail at a commit and passed at its parent. One run each, and one or two commits per kind:
a row says what happened on those commits, not what a kind of change usually does.

At 0.10.0 (`aaad2f9`, released 2026-12-13), over the 20 latest commits of 12 projects, 224 of them
measured, selection skipped 26.9% of test executions and missed 0 of 6 failures at risk
([its table](#real-commits-per-project)). That figure and those below do not compare:
0.10.0 took the latest commits as they came, 0.11.0 a few chosen for the kind of change each makes.

| Kind of change | Commits measured | Narrowed | Test executions selected / full | Fewer executions | Missed of at risk |
|---|--:|--:|--:|--:|--:|
| leaf body | 2 | 0 | 9,146 / 9,146 | 0.0% | none at risk |
| central class | 2 | 0 | 3,437 / 3,437 | 0.0% | 0 of 1 |
| constant or interface | 2 | 1 | 3,052 / 4,568 | 33.2% | none at risk |
| kotlin move | 1 | 0 | 1,253 / 1,253 | 0.0% | none at risk |
| resource | 2 | 0 | 5,873 / 5,873 | 0.0% | none at risk |
| build script | 2 | 2 | 0 / 2,328 | 100.0% | none at risk |
| dependency bump | 2 | 1 | 1,688 / 2,952 | 42.8% | none at risk |
| docs only | 2 | 2 | 0 / 3,686 | 100.0% | none at risk |
| test only | 2 | 0 | 9,034 / 9,034 | 0.0% | none at risk |
| All kinds | 17 | 6 | 33,483 / 42,277 | 20.8% | 0 of 1 |
| armeria's commits, added outside the pick | 6 | 0 | 5,070 / 5,070 | 0.0% | none at risk |

| Project | Commits measured | Narrowed | Test executions selected / full | Fewer executions | Missed of at risk |
|---|--:|--:|--:|--:|--:|
| armeria | 6 | 0 | 5,070 / 5,070 | 0.0% | none at risk |
| commons-io | 2 | 0 | 12,218 / 12,218 | 0.0% | none at risk |
| grails-core | 1 | 1 | 0 / 632 | 100.0% | none at risk |
| grpc-java | 1 | 1 | 0 / 1,516 | 100.0% | none at risk |
| jsoup | 6 | 3 | 5,125 / 10,507 | 51.2% | 0 of 1 |
| moshi | 2 | 1 | 1,253 / 2,517 | 50.2% | none at risk |
| shenyu | 5 | 0 | 14,887 / 14,887 | 0.0% | none at risk |

No commit was left out. The one failure at risk, on a jsoup commit, was in a test the commit left
alone; that commit ran every test. In the builds of commons-io's two commits JaCoCo's agent did not
reach the test JVM, so yoriwake declined them and every test ran; shenyu's five and armeria's six
ran every test too. Isolated recording was not measured on these commits.

Two more commits were walked because each broke tests it left unchanged; they are in no row above.
commons-io `6c9f737d` narrowed and missed 0 of 179 failures at risk. resilience4j `a8a33164` ran every
test with the default setting; on the isolated map it ran 234 of 252 and missed 0 of 1. (The 0.11.0
reference said that it ran every test there too, which was wrong.)

## What each setting bought at 0.10.0

Measured at 0.10.0 (`aaad2f9`) on two samples, on GitHub's shared runners. Generated edits: 460
single-file changes that break tests, in 39 open-source Gradle and Maven projects, each selected
against a map recorded with each setting. Real commits: the 20 latest first-parent commits of 12
projects ([per project](#real-commits-per-project)), each selected against its parent's map and
checked against its own full run. Rows of one sample, not rates.

| Setting | Projects | Changes | Failures missed | Tests selected per change (median) | Share of suite (median) | Recording time vs default | Real commits: test executions of full | Real commits: missed of at risk |
|---|--:|--:|--:|--:|--:|---|--:|--:|
| Default (shared recording) | 39 | 460 (354 narrowed) | 0 of 5,064 | 1,523 | 100.0% | 1x | 73.1% | 0 of 6 |
| Isolated recording (`isolatedCapture`), forks 2, 4 | 34 | 407 (334 narrowed) | 9 of 4,736 (9 order-dependent) | 676 | 65.8% | 4.06x (median of 34 projects) | 28.8% | 0 of 1 |
| &nbsp;&nbsp;default on the same rows |  | 407 (321 narrowed) | 0 of 4,736 | 1,523 | 100.0% |  |  |  |
| Isolated-capture budget (`isolatedCaptureBudget`), 2x | 18 | 227 (212 narrowed) | 5 of 2,570 (5 order-dependent) | 797 | 83.4% | 1.27x (median of 18 projects) | not measured | not measured |
| &nbsp;&nbsp;default on the same rows |  | 227 (200 narrowed) | 0 of 2,570 | 1,013 | 100.0% |  |  |  |
| Optimistic mode (`mode=optimistic`) | 37 | 354 (354 narrowed) | 18 of 3,917 | 210 (too low, see below) | 31.8% (too low, see below) | same as default (records nothing of its own) | 69.5% | 0 of 6 |
| &nbsp;&nbsp;default on the same rows |  | 354 (354 narrowed) | 0 of 3,917 | 1,220 | 100.0% |  |  |  |

- **Failures missed:** the induced failures a setting's selection did not run, of those induced on
  the same changes; only a change that narrowed could miss one. The default missed none. Every miss
  of the isolated recording and the budget is an
  [order-dependent test](reference.md#what-is-not-supported): it passes alone and fails only in the order the narrowed run put it in. Optimistic mode's misses are
  the cost it is chosen for.
- **Each setting is compared on the changes both it and the default measured**, with the default's
  figures on those changes beneath it. Isolated recording and the budget are Gradle-only here:
  camel, dubbo and jsoup are Maven projects. Isolated recording has no result for
  bitwarden-android and kotest, the budget none for anki-android, detekt, duckduckgo-android,
  gradle, grpc-java, iceberg, junit5, kafka, Kafka's `core` module, kotest, kotlinx-serialization,
  ktlint, moshi, okhttp, spring-boot, spring-boot-webmvc-test, spring-framework and spring-test.
  mockito's two builds have none at all: every selecting run there ran all tests on Kotlin's live
  daemon session file, which 0.10.0 still counted as a change. The budget row is the
  first budgeted recording after a shared one. Optimistic mode is replayed offline from each
  narrowed change's decision record.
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

**The shares at 0.10.0 are too good too,** as are those back to 0.7.0, for the reason given [under
0.11.0](#what-each-setting-bought-at-0110). They were not computed again.

What optimistic mode misses, measured at 0.10.0 (`aaad2f9`): replayed offline from the per-test
rules recorded on 354 narrowed generated edits in 37 open-source projects, it would have missed 18
of the 3,910 failures its two shared-JVM windows put at risk (0.46%), with dubbo, kafka, micrometer
and opentelemetry-java the suites over 5%: suites not to use it on. How far it narrows: it ran
251,696 of the 650,157 tests the safe rule ran on those edits (61.3% fewer); on the 213 of them in
single-JVM suites the median ran 44.3 percentage points less of the suite, but the answer is per
suite: 67 to 94 points on grpc-java, camel, spring-test, spring-boot, dubbo, mockk, spring-security,
moshi and spring-framework; at most 6 on armeria, iceberg, junit5, kotlinx-serialization,
spring-boot-webmvc-test, spring-petclinic, conductor, micronaut-core and kestra. Shares of tests,
not of time. On the latest real commits of 12 projects it missed none of 6 failures at risk, a weak
figure on its own: few real commits break a test.

## The 0.13.0 sweep

The full arm on GitHub's runners, 2026-12-26, the plugin at
[`510b74f`](https://github.com/zeuspizza/yoriwake/commit/510b74f), beside 0.12.0's of 2026-12-23 and
24 at [`1d12b54`](https://github.com/zeuspizza/yoriwake/commit/1d12b54) ([its
page](#the-0120-sweep)): the same 42 projects, targets drawn as in 0.1.0's sweep, 503 of
the edits the same in both.

| | 0.13.0 | 0.12.0 |
|---|--:|--:|
| Edits in the 42 projects | 515 | 513 |
| Edits that broke a test | 236 | 235 |
| Edits that ran under 100% of the suite | 169 | 176 |
| Median share of those | 92.5% | 92.5% |
| Failures missed, all edits | 0 of 5,305 | 4 of 5,332 |
| Edits where a miss was possible, test set-ups included | 93 | 101 |
| Failures missed on those | 0 of 838 | 4 of 1,029 |
| Not judged, two tests of one name | 2 | 2 |

- **0 against 4 is no improvement:** 0.12.0's 4 were tests that failed for a reason of their own,
  and nothing in 0.13.0 is about them.
- **The two rows of failures overlap:** 786 of the 838 are among the 5,305; the other 52 come from
  seven test set-ups of this project's (its samples, and variants of detekt's and mockito's builds).
  The rest of the 5,305 were induced on edits that ran every test, where nothing can be missed.
- **5 of the 503 shared edits run more tests than at 0.12.0,** none fewer: [which and
  why](#what-each-setting-bought-at-0130).
- **Not in it:** the isolated recording of micrometer, which our benchmark ended when a round of
  test retries printed nothing for 10 minutes; the budgeted recording on anki-android,
  duckduckgo-android and iceberg, for want of time on the runner; and one of kafka's 21 parts in
  both, whose one change stalled.
- **With isolated recording 4 failures were missed, with the budget 1:** flaky tests, [each of them
  named](#what-each-setting-bought-at-0130).

## The 0.12.0 sweep

The full arm on GitHub's runners, 2026-12-23 and 24, the plugin at
[`1d12b54`](https://github.com/zeuspizza/yoriwake/commit/1d12b54), beside 0.11.0's of 2026-12-22 at
[`2b528a8`](https://github.com/zeuspizza/yoriwake/commit/2b528a8): the same 42 projects, targets
drawn as in 0.1.0's sweep, 495 of the edits the same in both.

| | 0.12.0 | 0.11.0 |
|---|--:|--:|
| Edits in the 42 projects | 513 | 502 |
| Edits that broke a test | 235 | 234 |
| Edits that ran under 100% of the suite | 176 | 170 |
| Median share of those | 92.5% | 92.1% |
| Failures missed, all edits | 4 of 5,332 | 0 of 5,320 |
| Edits where a miss was possible, test set-ups included | 101 | 96 |
| Failures missed on those | 4 of 1,029 | 0 of 1,016 |
| Not judged, two tests of one name | 2 | 2 |

- **The 4 misses** are tests whose failure is not the edit's: each passes alone on the edited code.
  They count as missed all the same, as in every sweep here. Three are kafka's: two waits that ran
  out (50 ms and 2,000 ms, on a runner that had run the whole suite at a load of 12) and one test
  that met a security provider the second of them had not removed. One is micrometer's
  `JvmGcMetricsTest.gcMetricsAvailableAfterGc`, a timing flake 0.1.0's sweep met as well
  ([Caveats](benchmarks.md#caveats)). [Each of them, and every
  setting](#what-each-setting-bought-at-0120).
- **The two rows of failures overlap:** 942 of the 1,029 are among the 5,332; the other 87 come from
  seven test set-ups of this project's (its samples, and variants of detekt's and mockito's builds).
  The rest of the 5,332 were induced on edits that ran every test, where nothing can be missed.
- **Not in it:** the budgeted recording on anki-android, duckduckgo-android, iceberg and kafka for
  want of time on the runner, and one of kafka's 21 isolated slices, whose one change stalled.

## Jar manifests before reads were recorded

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

## Cache entry sizes at 0.3.0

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

## Isolated recording measured at 0.6.0

Moved from the reference's isolated-recording section.

Measured on GitHub's 4-core `ubuntu-24.04`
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

## Isolated recording measured before 0.7.0

- **Measured on one machine**, with the plugin's development line before 0.7.0, on generated
  single-file changes; rows of one sample, not rates. Recording time is against a shared recording
  of the same task on the same machine; tests selected are against the same changes selected from
  a map recorded shared. grpc-java recorded in 1.72 times the shared recording, both tasks in one
  invocation, with 17 of 81 classes alone, and its 9 changes selected 7,506 tests instead of
  14,263. mockito recorded in 1.91 times and okio, where every class fits the budget, in 1.07
  times, each as two separate invocations without the companion task; their changes selected
  11,850 tests instead of 23,046 (12 changes) and 5,091 instead of 15,921 (4 changes). No failing
  test was missed because of it.
