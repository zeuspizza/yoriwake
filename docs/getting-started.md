# Getting started

From no plugin to a run that skips the tests your change cannot affect, on Gradle or Maven, and
where to read what it skipped and why. Each step is a command and the line that tells you it
worked. Every rule behind a step is in the [reference](reference.md); this page links to it rather
than repeating it.

Nothing is skipped until step 6: before that, every run runs every test.

You can try it first without editing the build: one downloaded init script on Gradle, or the plugin's
`trial` goal on Maven, records every test task once and says per task whether it worked, leaving your
tree as it was ([Try it without editing your build](reference.md#try-it-without-editing-your-build)).

## 1. Add it

Gradle needs Gradle 8.14+, JDK 21+ for the build (11+ for tests) and `git` on `PATH`. Apply the
plugin next to `jacoco`, which it requires, in the build script of each project whose tests it
should select for:

```kotlin
plugins {
    java
    jacoco
    id("io.github.zeuspizza.yoriwake") version "0.11.0"
}
```

Where the test setup lives in a convention plugin of an included build, such as `build-logic/`,
apply `jacoco` and yoriwake in that convention plugin, and add the plugin to that build's
dependencies by its marker:
`implementation("io.github.zeuspizza.yoriwake:io.github.zeuspizza.yoriwake.gradle.plugin:0.11.0")`.

Maven needs Maven 3.9.0+, Surefire or Failsafe 3.0.0+ on the JUnit Platform or plain JUnit 4, and
`git` on `PATH`.
Add the build extension and JaCoCo's agent to the POM every module inherits its build from, usually
the root POM (in a build whose root only aggregates, the shared parent):

```xml
<plugin>
  <groupId>io.github.zeuspizza</groupId>
  <artifactId>yoriwake-maven-plugin</artifactId>
  <version>0.11.0</version>
  <extensions>true</extensions>
</plugin>
<plugin>
  <groupId>org.jacoco</groupId>
  <artifactId>jacoco-maven-plugin</artifactId>
  <version>0.8.15</version>
  <executions>
    <execution>
      <goals><goal>prepare-agent</goal></goals>
    </execution>
  </executions>
</plugin>
```

On Maven, also check:

- **Failsafe** needs JaCoCo's `prepare-agent-integration` goal as well.
- **A module that sets its own Surefire `<argLine>`** must keep `@{argLine}` in it, or JaCoCo's
  agent never reaches its test JVM: `<argLine>@{argLine} -Xmx1g</argLine>`.
- **Plain JUnit 4** is recorded, but a selecting run runs every test unless `narrowPlainRunners` lets
  it leave out whole classes. To select by test, add `org.junit.vintage:junit-vintage-engine` as a
  test dependency, at the version of your `junit-jupiter`
  ([JUnit 4 and the vintage engine](reference.md#junit-4-and-the-vintage-engine)).

Android and Kotlin Multiplatform builds have their own limits:
[supported hosts](reference.md#supported-hosts). Every version supported:
[supported matrix](reference.md#supported-matrix).

**Android, in 0.11.0,** there is a [known problem](https://github.com/zeuspizza/yoriwake/blob/be500ff3b62a5a7786f4a8ef255404e10b6ae5de/docs/reference.md#known-in-0110-not-fixed-yet),
fixed in 0.12.0:

- On Gradle 8.14, run every command below without the configuration cache. If an Android module depends
  on a plain JVM module, make that module's jar first, in a build of its own (`./gradlew :jvm:jar`),
  or a clean build fails with `Failed to transform`.
- On Gradle 9.8, if an Android module depends on a plain JVM module, add `--configuration-cache` to each
  Gradle command below.

**Commit the build edit before going on.** Until it is committed, the build-script or POM edit is
part of every change, and a changed build file can run every test
([Build file edits](reference.md#build-file-edits)).

## 2. Check the build

```bash
./gradlew yoriwakeDoctor
```

```bash
mvn test-compile yoriwake:doctor
```

The doctor says, before any test runs, what yoriwake will make of the build: one block per test
task, each finding `ok`, `widens`, `narrows` or `BLOCKS`, with what to do on the next line. It
compiles every module first, so on a large build its first run takes as long as a compile. On a
multi-module Maven build where a module's tests need a sibling module's jar, run it as
`mvn package -DskipTests yoriwake:doctor`. Fix each `BLOCKS` before recording; the settings it lists
under "Opt-ins that run fewer tests" are off by default and can wait
([Checking a build before its first run](reference.md#checking-a-build-before-its-first-run)).

A suite that runs tests in parallel inside one JVM (`junit-platform.properties`) is a `BLOCKS`.
To record it anyway, turn on `recordSequentially` in the build (`recordSequentially = true` in the
`yoriwake { }` block, `<recordSequentially>true</recordSequentially>` in the Maven plugin's
`<configuration>`) rather than on each command line. Only a recording run refreshes that suite's
map then, and an observing run of it records nothing: to see what selection would do for such a
suite, run explain (`./gradlew yoriwakeExplainTest`, `mvn test-compile yoriwake:explain`), which
runs no test and reads the map as of its last recording run
([Recording a parallel suite one test at a time](reference.md#recording-a-parallel-suite-one-test-at-a-time)).

## 3. Record

```bash
./gradlew test
```

```bash
mvn verify
```

The first run with the plugin runs every test, as before, and records which code each one
executed. The map line tells you it worked; on Gradle a configuring line comes first, which a bug
report should include:

```
[yoriwake] :test map=… scope=… includes=… agent=… forks=…
[yoriwake] :test map updated: 36 records captured, 28 known, 52.2 KiB on disk
```

On Maven the line names the module and execution:

```
[INFO] [yoriwake] lib surefire:test (default-test) map updated: 6 records captured, 6 known, 33.3 KiB on disk
```

`records captured` counts what this run recorded, `known` what the map holds after it. A run with
records no class could be matched to adds `, N of them unattributable`: those tests run on every
build, which costs speed, not safety, and a warning follows when they are most of the map.

The map is local state, not source: keep `.gradle/yoriwake/` out of git (most projects already
ignore `.gradle/`); Maven's `.yoriwake/` carries its own `.gitignore`. Run the doctor again now: it
adds what the map shows.

## 4. Will it pay here?

```bash
./gradlew yoriwakeAuditTest
```

```bash
mvn yoriwake:audit
```

The audit reads the map and says how far a change to one class reaches on this suite, and what
stops it from narrowing. Most of its answers are refusals rather than low numbers: it is built to
tell you not to bother when selection would not pay on your suite. It counts tests, not seconds:
whether recording repays its cost it answers only from two timings you measure
(`-Pyoriwake.audit.measureToll`, [Properties and tasks](commands.md#properties-and-tasks)). What
makes a change reach further: [what widens selection](reference.md#what-widens-selection).

## 5. Watch what it would skip

Make an edit to a production class, then:

```bash
./gradlew test -Pyoriwake.observe
```

```bash
mvn verify -Dyoriwake.observe
```

An observing run decides as a selecting run would, then runs every test anyway and records the map.
Its line says what selection would have left out, and whether any test that failed was among them:

```
[yoriwake] :test selecting against 4009feba7f93d17f7e6e001acedef92fca21e7fa (merge base with main): 1 changed classes, 0 paths coverage cannot see
[yoriwake] :test observed: selection would have narrowed; no test failed; 0 would-be misses; 9 tests would have been skipped, 0.0 s of recorded test time (instrumented, summed over forks; not a wall-clock saving). observation.json lists them.
```

`observation.json`, in the task's map directory, lists each test it would have skipped and each
would-be miss: a test that failed and that selection would not have run. Run it on a few real
changes before going on; what it cannot show is in
[Observing before you select](reference.md#observing-before-you-select).

## 6. Select

```bash
./gradlew test -Pyoriwake.select
```

```bash
mvn verify -Dyoriwake.select
```

With the select flag a run skips each test whose recorded coverage cannot reach the change, and
runs everything when it cannot prove that safe. On Gradle it prints what each rule decided:

```
[yoriwake] :test selecting against 4009feba7f93d17f7e6e001acedef92fca21e7fa (merge base with main): 1 changed classes, 0 paths coverage cannot see
[yoriwake] of 17 tests discovered: reaches-change=6 shares-jvm-with-change=2 skipped=9
```

The change is the diff against the merge base with the branch's upstream, uncommitted edits
included, widened back to the commit the map was recorded at. A selecting run that narrows leaves
the map as it was; a run that runs everything records again.

## 7. Read what it skipped and why

`decisions.tsv`, in each task's map directory (`.gradle/yoriwake/<task>-<hash>/`, on Maven
`.yoriwake/yoriwake/<module>-…-<execution>-<hash>/`), holds one row per test from the last run:
its id, `included` or `excluded`, and the rule that decided. To list what was skipped:

```bash
awk -F'\t' '$1 !~ /^#/ && $2 == "excluded"' .gradle/yoriwake/*/decisions.tsv
```

```bash
awk -F'\t' '$1 !~ /^#/ && $2 == "excluded"' .yoriwake/yoriwake/*/decisions.tsv
```

On Maven, which prints no `of N tests discovered` line, this file is the record of what each
execution ran. A task that runs more than one test JVM (`forkEvery` or `maxParallelForks` on Gradle,
`forkCount` on Maven) keeps one test JVM's rows in `decisions.tsv`, and on Gradle prints that line
once per test JVM. Each rule is explained in
[What it prints](reference.md#what-it-prints).

To ask before running anything what a selecting run would do with the change in front of you:

```bash
./gradlew yoriwakeExplainTest
```

```bash
mvn test-compile yoriwake:explain
```

It says how many tests would run, or why everything would. On a multi-module Maven build it can
answer that everything would run for a module whose selecting run narrows; `decisions.tsv` after the
run is what happened. A change coverage cannot see, such as an edited resource, names the path:

```
[yoriwake] :test would run everything: changed paths the coverage map cannot see: src/main/resources/demo.properties
```

Every reason, and what to do about it:
[When it refuses to select](reference.md#when-it-refuses-to-select). Changes to a build file:
[Build file edits](reference.md#build-file-edits).

## Next

- **CI.** On GitHub Actions, [yoriwake-action](https://github.com/zeuspizza/yoriwake-action)
  records on the default branch and selects on pull requests, on Gradle or Maven. Elsewhere:
  [the CI recipe](reference.md#ci). Keep a full run after merge or nightly: only the test JVM is
  seen ([what coverage does not record](reference.md#what-coverage-does-not-record)).
- **Pinning a test** whose dependencies the map cannot see, such as a database or a file another
  build step writes: `@Tag("yoriwake-always-run")` or `alwaysRun`, which also takes an
  annotation such as `@org.testcontainers.junit.jupiter.Testcontainers`
  ([Properties and tasks](commands.md#properties-and-tasks)).
- **Turning it off** for one run: `-Pyoriwake.disabled`, on Maven `-Dyoriwake.enabled=false`.
- **A test that should have run and did not:**
  [report a missed test](https://github.com/zeuspizza/yoriwake/issues/new?template=missed-test.yml).
- **Everything else:** the [reference](reference.md).
