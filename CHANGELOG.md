# Changelog

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

Every release entry states what it does to a coverage map you already have, as one of:

- **left alone**: the map keeps working unchanged;
- **repaired on the next build**: the first build selects wider than usual and re-records what it
  needs, the second is normal;
- **discarded**: the format version was bumped, the map is refused, and the next full run rebuilds
  it.

See [Upgrading and your map](docs/reference.md#upgrading-and-your-map).

## [Unreleased]

## [0.14.0] - 2026-12-29

**0.13.0 can leave out a test that should run,** with the build green, in the cases of the first section below. Upgrade, or run without `-Pyoriwake.select` (Maven: `-Dyoriwake.select`) until you do.

**Your map:** left alone, unless an entry says otherwise; the format stays at 7.

### Fixed: tests 0.13.0 can leave out

- Missed test, since 0.1.0: it starts an ignored or untracked script whose executable bit changed. Map: left alone; seen
  once recorded again.
- Missed test, Gradle, since 0.5.0: it reads what a `mustRunAfter` task makes without declaring outputs. Map: left
  alone.
- Missed test, since 0.1.0: it reads a submodule checked out when recording and not now, or the reverse. Map: left
  alone; a clone without its submodules runs every test until it records again.
- Missed test, since 0.1.0: it reads an `--assume-unchanged` or `--skip-worktree` file whose edit git hides. Map: left
  alone.
- Missed test, Gradle, new in 0.13.0: a library's filter shards by count and a JUnit 3 `suite()` is left out. Map: left
  alone.
- macOS: a test that only asks whether `straße.md` exists runs when you add `STRASSE.md`. Map: left alone.
- Gradle: a file read from a task that runs before by `mustRunAfter` or `finalizedBy` alone runs its tests. Map: left
  alone.
- git state an earlier build left in a clone (replace refs, `core.fsmonitor`) hides no change. Map: left alone.

### Added

- A Claude Code plugin, and recipes for Codex, GitHub Copilot and Grok Build, in `integrations/`. Map: left alone.
- Opt-in `requireDoneCheck` for that plugin: an agent that stops on an unchecked edit is sent back once. Map: left
  alone.
- `done-check` on the bundled jar, and MCP's `yoriwake_done_check`: runs what a change needs, says if it passed. Map:
  left alone.
- MCP's `yoriwake_tests_for`, and `lookup` on its jar: which recorded tests ran a class, without a build. Map: left
  alone.
- `last-run.json` and `query.json` carry a `status`: whether a run verified the change, and what it left out. Map: left
  alone.
- After a passed `--tests` or `-Dtest` run, the build says at least how many more tests ran the changed classes. Map:
  left alone.
- `yoriwakeFetchMaps` (`yoriwake:fetch-map`) copies another git worktree's map into a new one. Map: left alone; one from
  before is not copied.
- Opt-in `failFastOrder`: a selecting run starts with the JUnit Jupiter tests that reach the change. Map: left alone.
- Maven: a module without JaCoCo gets its agent from yoriwake (`jacoco.skip` turns it off). Map: left alone.
- Gradle: the doctor offers `otherModulesStrict` where a task before the tests gets late (`doFirst`) what it reads. Map:
  left alone.
- CI recipes for GitLab CI, Jenkins, Azure Pipelines and CircleCI, not yet run there. Map: left alone.
- Reference: which base and map a merge queue run needs, and how to keep it a full run. Map: left alone.
- yoriwake-action `v0.14.0` selects on `merge_group`, unless `fullRunBranches` has `gh-readonly-queue/*`. Map: left
  alone.

### Changed

- `isolatedCaptureBudget`: the picked classes run in your test task, or still in a second one on some builds. Map: left
  alone.
- A linked git worktree with a `--project-cache-dir` outside it keeps its own maps there. Map: recorded anew in such a
  worktree.

### Fixed: runs that were wider than they had to be

- Gradle 9: `mustRunAfter` on another module's task runs no unrelated tests any more. Map: left alone.
- `isolatedCapture`: a class with only disabled tests no longer makes an unrelated edit run every test. Map: left alone.
- Gradle: a jar that takes `LICENSE` from the root no longer runs every test for an unrelated module. Map: left alone.
- Gradle: build output that git does not ignore no longer runs every test. Map: left alone.
- Maven: build output that git does not ignore no longer runs every test. Map: left alone.

### Fixed

- Gradle: a build configured on demand is declined; it no longer fails on Gradle 9. Map: left alone.
- The doctor no longer says that an untracked file of an unrelated module runs every test. Map: left alone.
- A test retry always runs a failed test again, Gradle 9.10's own included (tried on its previews). Map: left alone.
- Gradle 9.1, 9.2 and 9.6: with `isolatedCapture`, classes without a test share a JVM. Map: left alone.
- Gradle: with `isolatedCapture`, a test retry no longer starts a JVM for every test class again. Map: left alone.
- Maven: `jacoco.exclClassLoaders` set as a property has no effect, and the build now says what to set. Map: left alone.
- Maven: a declined Failsafe keeps its own JaCoCo scope beside Surefire's. Map: left alone.
- Gradle 9: the doctor no longer hangs where the tests depend on another project's task by its path. Map: left alone.
- Maven no longer warns that a setting in the plugin's `<configuration>` is unknown. Map: left alone.
- A query lists an inherited `@Nested` class's tests a pin of its declaring class keeps (JUnit 5.14.5, 6.2). Map: left
  alone.
- Maven: tests on Java 8 to 10 are declined, as the agent needs 11, instead of their JVM failing to start. Map: left
  alone.
- Maven: a build that names no goal (`<defaultGoal>`) records a map that narrows. Map: replaced by the next such
  recording.
- A test retry runs a failed test again though another build of the same test task began meanwhile. Map: left alone.
- A Platform `@Suite` emptied by selection and a library's JUnit filter no longer fails the build. Map: left alone.
- `javaAgentStrict`: an argument file that cannot be read as the test JVM starts counts as a Java agent. Map: left
  alone; one recorded while a file could not be read runs every test until recorded again.
- `doFirstEnvironmentStrict`: a build edit runs every test of a Gradle task with a listener of its own. Map: left alone.
- Gradle: an observing run runs again after a second edit of another module's class source. Map: left alone.
- A sparse checkout runs every test with a full checkout's map until it records its own. Map: left alone.

## [0.13.0] - 2026-12-26

**0.12.0 can leave out a test that should run,** with the build green, in the cases of the first section below. Upgrade, or run without `-Pyoriwake.select` (Maven: `-Dyoriwake.select`) until you do.

**Your map:** left alone, unless an entry says otherwise; the format stays at 7. Only a build with JaCoCo `includes` written with slashes (`org/acme/**`) runs every test until all tests are recorded once ([From 0.12.0 to 0.13.0](docs/reference.md#from-0120-to-0130)). What is still open: [Known limitations](#known-limitations-of-0130).

### Fixed: tests 0.12.0 can leave out

On default settings, on Gradle and Maven:

- Your build hands the tests a path into another module, and the path stands in a list or after a `|`, or your checkout's
  own path holds a comma. On Gradle also after a `;`; on Maven also as a `file:` URL, in an argument file, or where the
  checkout's path holds a space. A change to a file there now runs the tests.
- A symbolic link leads into another module, and a test finds a file there by listing the folder or by a name it puts together.
- Two builds run the same tests in one checkout at once, also from two machines: two recordings in different environments,
  or both with `yoriwake.complement`; on Gradle also both with `isolatedCaptureBudget` and different values, or where the
  test task's `doFirst` writes a file onto the test classpath or sets other system properties in each. A run beside another
  now keeps no coverage. Map: record once more if two recordings overlapped on 0.12.0.
- A test that lists classes or sources runs when one is moved, deleted or split out of its file, and when a copy or jar
  of the test classes gains one.
- A generated database runs the tests that open it with SQLite JDBC. Map: record once more; an older one does not know them.
- macOS and Windows: the build names another module's folder in other upper and lower case letters than the disk
  (`../Lib` for `lib`), and the tests get to it only that way.
- macOS and Windows: a file a test looked for in vain is added in other upper and lower case letters.

On default settings, on Gradle:

- TestNG on the JUnit Platform: a selected test keeps the tests it depends on, by method or group. Without them TestNG ran no
  test; the build failed or, with the `org.gradle.test-retry` plugin, could end green over a broken test. On Maven the run
  failed; it no longer does.
- A `doFirst` of the test task hands the tests a path into another module. A change there runs every test (`path-handed-late`).
- A second edit of another module's source runs the tests that read it as text again; the task was `UP-TO-DATE`.
- A build edit changes only what a test task type of your own, or of a plugin, hands the tests in a method of `Test` it
  overrides, such as `executeTests`. A build edit now runs every test of such a task, but for Android's and Kotlin's types.
- A build edit changes what a task writes, another task with an action stands between it and the test task, and a test
  lists the folder, asks the file's size, or reads it outside the project. Map: the first build edit can run every test.
- A build edit changes only an input of the test task that is an array, or a text such as `user@1a2b3c`.
- With the configuration cache on, a copy names a file in another module's build directory that appears only later.

With a setting you turned on:

- A pin (`alwaysRun`, a scoped `dependsOn`, yoriwake's tags) on a JUnit Platform `@Suite` keeps the suite's tests.
- A pin on a JUnit 3 `suite()` class that only a JUnit 4 `Suite` runs keeps its tests, `new TestSuite(X.class)` included.
- `isolatedCaptureBudget`: a build that switches the isolated task off fails instead of passing without its classes.
- Gradle, `doFirstEnvironmentStrict`: a task type that overrides `executeTests` runs every test, as nothing compares what it sets.

### Faster

- Gradle: a recording with `isolatedCapture` starts no test JVM of its own for a class without a test, such as a helper or
  a nested class, on the JUnit Platform and [the Gradle versions listed](docs/reference.md#recording-each-test-class-in-its-own-jvm).
- Gradle: a selecting run configures faster where the tasks before the tests read whole directories, as in many builds of
  several modules.
- Gradle, with the configuration cache on: an edit to a source reuses the entry, unless it moves a package or, in a
  selecting run, changes which files or types count as changed.

### Added

- The first recording, and the doctor, end with a table of the settings: tests run, what each can miss, what it costs.
  `doctor.json` is version 3.
- `raw/last-run.json` says after each run which tests failed, which changed classes each ran, and how it ended when the map
  was recorded; for plain JUnit 4 and TestNG too. yoriwake-action shows it on a pull request.
- A run whose tests ran mostly for sharing a test JVM with the change says so, and names the setting that can narrow it.
- A recording in which a class fails in a test JVM of its own prints how to check whether it needs the tests before it.
- A full run for a changed class with no coverage names the check that refused to leave it out.
- Gradle: a build edit refused for an unnamed `doFirst` names the script, plugin or class it came from.
- The doctor offers `systemPropertyIgnore` and `stampedFiles` where a build hands its tests the commit id.
- `looseSourcesUnread` (opt-in): a changed source file in no source set, such as a `.jbang/` script, no longer runs every test.

### Changed

- An edited class no test loaded no longer runs every test for an annotation kept only in the class file (`@Contract`).
- Maven: a new or never loaded class in a package only generated sources declare no longer runs every test. Map: from the
  next recording on.
- **More tests run** when a class is renamed, moved or deleted: also those after a test that lists the project's classes, a
  Spring scan for example. In a suite in one test JVM that can be every test.
- **Slower:** Gradle, CI with a build cache. A push that edits a source file the branch had already changed now starts the
  test tasks of unrelated modules too: selecting, each starts a test JVM and skips every test; observing, their tests run.
  Up to 0.12.0 they came from the cache then ([why](docs/reference.md#from-0120-to-0130)).

### Fixed

A run that failed, or passed, where it should not:

- Gradle: a selecting run fails as a full one does where a library's JUnit filter leaves out every JUnit 3 suite test.
- Maven: a selecting run that is refused, or has no map, fails on no test under `failIfNoTests`, as without yoriwake.
- Maven on Windows: under `-T`, modules no longer fail to record over the agent's jar.
- Maven: `mvn yoriwake:doctor` and the other goals resolve where a module does not inherit the plugin's entry.

Tests that ran without need:

- JaCoCo `includes` and `excludes` written with slashes (`org/acme/**`) count as JaCoCo reads them; every change ran every
  test. Map: run all tests once to record it again.
- Gradle: a build edit no longer runs every test when an input prints as `Type@1a2b3c`.
- Maven, `jvmArgumentsStrict`: a relative argument file is found in a module's relative `<workingDirectory>`. Map: the next
  recording lets such a module narrow.
- Plain TestNG: a test that skips itself is no longer recorded as failed. Map: from the next recording on.

Recording:

- `isolatedCaptureBudget`: the chosen classes end 10% under the budget, so the next recording stays within it; a test retry
  no longer empties the choice.
- `isolatedCaptureBudget` with a requested full run (`fullRunBranches`) records again over its own map.
- Maven: `isolatedCapture` no longer starts a JVM per test class on a selecting run, nor when that run has to record: record
  once without `select`.
- Maven: a recording test JVM's status lines no longer land in Surefire's result files.

The rest:

- GraalVM, vintage: a narrowed run's test image holds every JUnit 3 suite test a full run's does.
- Gradle: a file a `taskGraph.whenReady` action writes counts as read by a task before the tests, whichever test task asked first.
- Gradle, `nestedLauncherStrict`: explain and query read a relative options file from the tests' working directory.
- Gradle 8.14: `-Pyoriwake.disabled` leaves no configuration cache report, and no `build/`, at the root.
- The doctor no longer offers a setting that is on, or blames a file your settings ignore.
- `observe` says in plain words why selection would have skipped no test.
- `yoriwake.internal.select.classGranularity`: a selected parameterized test or test factory keeps its whole class, and a
  retry runs a failed test again though a selected test of its class comes first.
- Contributors: the offline replays count a change on which optimistic mode runs every test as a full run, and decide one
  whose tests have a line break in their names.

### Security

- Gradle: explain, query and doctor no longer store inherited variables' values in the configuration cache, and keep their
  entry when one changes, unless the build sets variables on the test task. Delete a CI cache that holds
  `.gradle/configuration-cache` if you ran them there.
- `buildOutputStrict`: a file listed in `secretNames` after the recording leaves no digest in `selection.tsv`; a complement
  then runs every test.

### Known limitations of 0.13.0

Not fixed in this release; 0.12.0 has them too, unless an entry says otherwise ([What is not supported](https://github.com/zeuspizza/yoriwake/blob/v0.13.0/docs/reference.md#what-is-not-supported)).

Can leave out a test, on default settings:

- Gradle: a listener in the build script (`beforeSuite`, `beforeTest`, `afterTest`, `addTestListener`, `addTestOutputListener`,
  `gradle.addListener`) writes a file a test reads, below a build directory or outside the project. An edit of the script that
  changes only what it writes can leave that test out. Below a build directory `buildOutputStrict` closes it; else pin the
  test with `alwaysRun`.
- Gradle: a build edit changes what a task writes, only tasks yoriwake does not follow stand between it and the test task
  (compiling, copying resources, jars, Javadoc, Kotlin's and Android's), and a test only lists the folder, asks the file's
  size, or reads it outside the project. Let the test task depend on the writing task directly.
- New in 0.13.0. Gradle, vintage engine: a library's JUnit filter shares the tests out over shards by a count that all its
  instances share, and selection leaves out a JUnit 3 `suite()` class. A test the change reaches can then run in no shard.
  Share the tests out by name.
- New in 0.13.0. Previews of Gradle 9.10 (seen on 9.10.0-milestone-3; not released, not a tested version), with Gradle's own
  test retry on: a broken TestNG test that ran only because a test of another class depends on it can end in a green build.
  Leave `maxRetries` at 0 in the runs that select, or add the test others depend on to `alwaysRun`.
- A file the build generates onto the test classpath is opened only by a reviewed native library: a RocksDB database, one
  Robolectric's own SQLite opens, a certificate handed to netty-tcnative. Pin the test with `alwaysRun`.
- Another module's file is named only by a resource that is compressed, or in an encoding that does not keep ASCII bytes as
  they are (other than UTF-16). Since 0.6.0. Pin the test with `alwaysRun`.
- macOS and Windows: a resource, or a file a test reads, names a path or class in other upper and lower case letters than git
  has. Write it as git does. On macOS also a test that only asks whether `straße.md` exists when you add `STRASSE.md`.
- A path into another module stands right behind other letters (`-I/repo/lib`), or a symbolic link into it lies in a git
  submodule, or is one git ignores and the build does not hand over. Pin the test with `alwaysRun`.

Can leave out a test, only with a setting you turned on:

- The settings the doctor recommends from a replay do not count possible (order-dependent) misses. Read them in the replay's
  `settings.md` first.

Costs time, or leaves out nothing:

- Gradle, with the configuration cache on: some edits still store a new entry where Gradle alone reuses the one it has.
- Gradle, `org.gradle.test-retry` plugin (tried on 8.14 and 9.9.4): a TestNG test that ran only because a test of another
  class depends on it is not run again when it fails. The build fails with "could not be retried", also where the test
  would have passed the second time. Add the test others depend on to `alwaysRun`.
- Gradle: after a second edit of another module's source an observing run can be `UP-TO-DATE`. Run it with `--rerun`; a
  selecting run after it is not affected. Found by reading the code.

## [0.12.0] - 2026-12-24

**0.11.0 can leave out a test that should run,** with the build green, in the cases the first 15 entries under Fixed name. Upgrade, or run without `-Pyoriwake.select` (Maven: `-Dyoriwake.select`) until you do. Two of them were seen in the code and not on 0.11.0 itself: a jar the build makes that gains or loses its directories' entries, and a read through a `SecureDirectoryStream`.

**On Maven, 0.11.0 can let your coverage rule pass unchecked:** where one `<execution>` holds JaCoCo's `prepare-agent` and `check`, a run that records the map passes any rule. If your POM is like that, run the check once on 0.12.0. Earlier versions with Maven support set the same scope and were not tried.

**Your map:** left alone; the format stays at 7. The first selecting run runs every test, once, where the test classpath holds a jar an artifact transform wrote, as on Android, and in a build that sets `strict`. With yoriwake-action or a trusted-map list, pull requests run every test until the default branch has recorded on 0.12.0; do not purge the cache. Record the map once on 0.12.0: until then a new class runs every test, and a read through a link made where the test had read before can still leave that test out ([From 0.11.0 to 0.12.0](docs/reference.md#from-0110-to-0120)).

### Known limitations

Not fixed in this release ([What is not supported](https://github.com/zeuspizza/yoriwake/blob/v0.12.0/docs/reference.md#what-is-not-supported)). 0.11.0 has them too, but for the first Gradle one, which was not tried there.

Can leave out a test, on default settings:

- A database file the build generates onto the test classpath, opened only through a reviewed native driver such as SQLite's. Pin the test with `alwaysRun`.
- On macOS and Windows: a missing file added in another letter case than a test asked for it in. Pin the test with `alwaysRun`.
- A test that lists your classes or sources, in five rarer cases found by reading the code, such as a test class rewritten in Kotlin. Pin it with `alwaysRun`.
- Since 0.6.0: another module's file named only by a resource that is compressed, or in an encoding that does not keep ASCII bytes as they are (other than UTF-16). Pin the test with `alwaysRun`.
- Gradle, with the configuration cache on: the tests take a file from another module's build directory that no task makes and that appears only after the entry was stored; an uncommitted edit in that module can leave them out. Delete `.gradle/configuration-cache` once the file is there.
- Two builds run the same tests in the same folder at the same time, on Gradle or Maven, also from two machines that share the folder. Each can take what the other left for its own, and a test can be left out. Seen where a Gradle test task's own `doFirst` writes a file onto the test classpath; where two recordings overlap in different environments (a variable the tests read, such as the database); where both builds use `yoriwake.complement`; where, on Gradle, both record with `yoriwake.isolatedCaptureBudget` and different values of it (a class can run in neither); and where two Gradle builds select, the test task's own `doFirst` sets other system properties in each, and a complement run uses the record they leave. Found after the release; fixed in 0.13. Run one build of a checkout at a time, and record once more if two recordings overlapped. Earlier versions were not tried.
- macOS and Windows: the build names another module's folder in other upper and lower case letters than the disk has (`../Lib` for `lib`), and the tests get to it only that way: an input or a system property of the test task, the test classpath, a copy task (from that folder or one above it), or a file the test project's script reads. A change in that module can leave them out. A module depended on as usual (`project(":lib")`, a Maven dependency) is not affected. Found after the release; fixed in 0.13. Write the name as it is on disk. Earlier versions were not tried.
- Gradle: a `doFirst` of the test task hands your tests a path into another module (a system property, for example). A change to a file under `src/` there can leave the tests out: to a Java or Kotlin source whatever your build scripts say; to any other file where the tested module's own build script does not name that module, as when a convention plugin (`buildSrc`) or the module's own script adds the `doFirst`, or your script loops over all projects. The same holds for a path into another build or a Node project beside yours, where a process the test starts reads the file (seen in the code, not tried). Set the path outside `doFirst`. Found after the release; fixed in 0.13. Earlier versions were not tried.
- The build hands your tests a path into another module (a system property, a variable, an argument), and the test gets to that module only that way. A changed source or data file there can leave the test out when the path stands in one of these forms. Gradle and Maven: the first or only path of a list written `[...]`, such as a system property set to a list of files; a path after a `|`; a checkout, or a directory of that module, whose own path holds a comma. Gradle on macOS and Linux: a path after a `;`. Maven: a checkout, or a directory of that module, whose own path holds a space (`C:\Users\First Last\project`); a `file:` URL, such as one made from `${project.baseUri}`; a path in a file of arguments the `argLine` names (`@file`; seen in the code, not tried). Found after the release; fixed in 0.13. Hand each path over in a property of its own, as a plain path and not a URL; where the checkout's path holds the space or the comma, as a relative one (`../lib/src/fixtures`); where the module's own directory does, rename that directory. Earlier versions were not tried.
- A symbolic link in your project leads from one module to another module's folder (`app/src/test/data` to `lib/src/fixtures`, for example), and a test reads files through it by listing the folder or by a name it puts together. A changed or new file there can leave the test out. A test that opens the file by a fixed name runs. On Maven, the same holds where a `<module>` is itself reached through a link and its path is handed to the tests. Add such tests to `alwaysRun`. Found after the release (2026-12-26); fixed in 0.13. We did not try earlier versions.
- Gradle: your tests read another module's Java or Kotlin sources as text, by a path the build hands them or a test class holds. The first edit of such a source runs the tests; a second edit before you commit, where the tests do not use that module's classes or the edit does not change them (a comment, for example), leaves the test task `UP-TO-DATE`, and they do not run. Found after the release (2026-12-26); fixed in 0.13. Add `dependsOn("test", "/beta/src/**")` to the `yoriwake` block, or run with `--rerun`; `alwaysRun` does not help. Earlier versions were not tried.
- Gradle: a build edit that changes only an input property of the test task whose value is an array, or holds `@` and five to eight characters `0-9a-f`. Hand an array over as a list; after an edit to the other kind, run once without `-Pyoriwake.select`.
- Gradle: your tests run in a test task type of your own, or of a plugin, that overrides a method of Gradle's `Test` to hand the tests something (what an input object of your own class holds, for example). An edit of the build that changes only that can leave the tests out. Run once without selection after such an edit. Android's, Kotlin Multiplatform's and the IntelliJ plugin's usual test tasks are not affected. Found after the release (2026-12-25); fixed in 0.13. We did not try earlier versions.
- Gradle: a listener in the build script (`beforeSuite`, `beforeTest`, `afterTest`, `addTestListener`, `addTestOutputListener`, `gradle.addListener`) writes a file that a test reads, below a build directory or outside the project. An edit of the script that changes only what the listener writes can leave that test out. Below a build directory, `buildOutputStrict` closes it; else pin the test with `alwaysRun`, or run once without selection after such an edit. Found after the release (2026-12-26). Earlier versions were not tried.
- Gradle: an edit of a build script changes what a task writes, another task with an action of its own stands between it and the test task, and a test only lists the folder it writes to, asks a file's size, or reads a file it writes outside the project. The edit can leave that test out. Let the test task depend on the writing task directly. Found after the release (2026-12-26). We did not try earlier versions.

Can leave out a test, only with a setting you turned on:

- A pin on a JUnit Platform `@Suite` class (a tag, `alwaysRun` or a scoped `dependsOn`) does not keep the suite's tests. Name or tag the test classes in it.
- A pin (`alwaysRun` or a scoped `dependsOn`) on a class with a JUnit 3 `suite()` method does not keep its tests where that method returns a `TestSuite` made from a test class (`new TestSuite(OrderTest.class)`) and the build runs the class only as a member of a JUnit 4 `Suite`. Found after the release; fixed in 0.13. Pin the test class (`OrderTest`) or the `Suite` class the build itself runs instead. Earlier versions were not tried.
- The settings the doctor recommends from a replay do not count possible (order-dependent) misses. Read them in the replay's `settings.md` first.

Can fail a build; no test is lost:

- TestNG on the JUnit Platform, on Gradle, and on Maven with Surefire 3.6.1: TestNG stops when a kept test's `dependsOnMethods` or `dependsOnGroups` test was left out. Name the tests others depend on in `alwaysRun`.

Costs time, or concerns native images and secrets:

- Gradle, with the configuration cache on: a change to a main source stores a new entry where Gradle alone reuses the one it has.
- GraalVM: a JUnit 3 `TestSetup` class in a JUnit 4 `@Suite`, every test of it left out by the build's filter, can be missing from an image made after a selecting run. Make the image from a run without selection.
- Gradle, with the configuration cache on: `yoriwakeQuery`, `yoriwakeExplain` and `yoriwakeDoctor` still store the values of the environment in its entry.

### Added

- `aliasReadsStrict` records a read through a mount or drive alias of a directory inside the project;
  the doctor offers it, `strict` turns it on. Map: one recorded without it runs every test once under it.
- `attributeReadsStrict` counts a query of a file's size, time or existence as a read of it; the
  doctor offers it, `strict` turns it on. Map: set, one recorded without it runs every test once.
- `buildOutputStrict` counts a file under a build directory a test opens by path; the doctor offers it,
  `strict` turns it on. Map: one recorded without it runs every test once under it.
- `complementStampStrict` has a complement run compare the working directory, the variables tests read
  and the untracked files they read; the doctor offers it, `strict` turns it on. Map: left alone.
- `jvmArgumentsStrict`, `zoneAndLocaleStrict` and `environmentReadsStrict` compare the test JVM's options,
  the machine's time zone and locale, and every variable the tests read by name; the doctor offers each,
  `strict` turns them on. Map: one recorded without one of them runs every test once under it.
- `doFirstEnvironmentStrict` (Gradle) compares what the test task's `doFirst` actions set; the doctor
  offers it, `strict` turns it on. Map: one recorded without it runs every test once under it.
- `ideStateStrict` counts a change to a committed IDE file; the doctor offers it, `strict` turns it
  on. Map: left alone.
- `javaAgentStrict` runs every test when an unknown Java agent is attached (not Mockito's, Byte
  Buddy's or Kover's); `strict` turns it on. Map: one recorded without it runs every test once.
- `jdkInternalsStrict` runs the tests let into the JDK's class-loading internals; the doctor offers
  it, `strict` turns it on. Map: set, one recorded without it runs every test once.
- `lineEndingsStrict` compares by their bytes tracked text resources, and tracked files a test opens by
  their source path; the doctor offers it, `strict` turns it on. Map: one recorded without it runs every
  test once under it.
- `nestedLauncherStrict` never filters a JUnit launcher started during discovery; the doctor offers
  it, `strict` turns it on. Map: one recorded without it runs every test once under it.
- `testWrittenPathsUnread` (opt-in): files the tests write into the source tree and no test read no
  longer run every test. Map: left alone.
- `wrappedActionsStrict` (Gradle) runs every test when the build wraps the test task's actions; the
  doctor offers it, `strict` turns it on. Map: one recorded without it runs every test once under it.

### Changed

- The audit's headline names a native library that makes 10% or more of the tests run on any change.
  Map: left alone.
- Gradle: configuring a build of many modules takes less time. Map: left alone.
- `yoriwakeDoctor --gap-history` gives the real reason `normalizationStrict` is not checked per
  commit. Map: left alone.
- A build edit no longer runs every test just because GraalVM's native plugin (1.1.4+) is applied. Map: left alone.
- JavaFX's software natives count as reviewed: headless tests narrow (Linux: until a font). Map: left alone.
- A run forced by a tracked file coverage cannot see names it, and the `pathIgnore` entry that would
  leave it out. Map: left alone.
- A new class no test could have found runs only the affected tests. Map: record again to get it.
- A changed Scala source runs the tests its compiled classes reach, not every test. Map: left alone.
- Another project's Groovy or Scala source the task cannot reach is no change. Map: left alone.
- Vintage: a JUnit 3 `suite()` class none of whose tests is reached no longer runs. Map: left alone.
- Vintage: a pin or scoped `dependsOn` naming a suite class the build runs keeps its tests. Map: left alone.
- A jar a Gradle artifact transform wrote counts by its content, not its cache path. Map: left alone;
  one full run where the classpath holds one.
- With a trusted-map list, yoriwake-action's included, pull requests run every test until the default
  branch has recorded on 0.12.0. Map: left alone.
- Gradle: a file outside `src/` of a project the task cannot reach is no change. Map: left alone.
- Gradle: a settings helper such as `includeWithFlags ':x'` only declares its project. Map: left alone.

### Fixed

- A new test class, and a deleted or moved class source, also run the tests that listed its
  directory; 0.11.0 could leave them out. Map: until recorded again, each runs every test.
- Gradle: a selecting run is no longer up to date, or from the build cache, when `TZ`, `LANG`, `LC_ALL`
  or a variable in `environmentInclude` changed. Since 0.3.0. Map: left alone.
- Every test runs when a jar the build makes gains or loses its directories' entries. Map: left alone.
- A library jar that gains or loses its directories' entries counts as changed, and so does a jar the
  `doFirst` of a Gradle complement run writes. Map: left alone.
- Tests on the module path all run when a bumped library changes its module or adds a package. Map: left alone.
- Gradle: a clean build of an Android module on a JVM module no longer fails, and tests no longer run
  on a sibling project's old jar where a transform rewrites it. Since 0.8.0. Map: left alone.
- Gradle: a test task that takes a sibling's transformed jar as an input off its classpath runs its
  tests when a module behind that jar changes. Map: left alone.
- A teardown that is first in its JVM to read a moved classpath file or an ignored path, or to use a
  changed jar, reruns its class, also as the JVM's last. Map: left alone.
- Gradle: a second edit of a file that forces, or that a tag names, runs its tests again. Map: left alone.
- A project file read through a link the test made where it had read before is recorded, so a change to it
  runs that test. Map: left alone; the next recording has the read.
- A file a test opens through a `SecureDirectoryStream`, by its name in a directory held open, counts
  as read. Map: left alone; the reads count once it is recorded again.
- Two builds running one test task at once no longer share its change set. Map: left alone.
- Gradle: a narrowing setting turned off, or a new `dependsOn` entry, runs the tests left out before. Map: left alone.
- A pin or `dependsOn` naming an inherited `@Nested` class (`SubTest$Inner`) reaches it on JUnit 5.14.5 and later. Map: left alone.
- A space around a Gradle `dependsOn` glob no longer makes it match nothing. Map: left alone.
- Gradle and Maven: a GraalVM native test image holds the tests a narrowed `test` run left out.
  Map: left alone.
- Maven: `report` is no longer empty, and `check` no longer passes any rule, in one `<execution>`
  with `prepare-agent`. Map: left alone.
- Gradle, configuration cache off: a run yoriwake does not instrument no longer leaves an earlier
  run's JaCoCo execution file for the report and the verification to read. Map: left alone.
- Gradle: a fresh checkout's second identical build no longer runs its tests again. Map: left alone.
- Gradle: a recording with no map in place runs its tests; the build cache does not answer it. Map: left alone.
- Gradle: `pathIgnore`'s defaults also apply beside Kover and yoriwake's bundled JaCoCo agent. Map:
  left alone.
- Observe: a test an assumption skips on plain JUnit 4 or for its whole class is no failure. Map: left alone; the next recording applies it.
- Maven: `decisions.tsv` lists and counts each test once, not once per discovery pass. Map: left alone.
- Android on Gradle 8.14: a build that reuses its configuration-cache entry no longer fails. Map: left alone.
- A JUnit Platform `@Suite` whose tests are all left out, by selection alone or with the build's own
  tags, no longer fails the build: it does not run. Map: left alone.
- `yoriwakeExplain` in the same build as its test task no longer fails on a file the tests are writing.
  Map: left alone.
- Gradle: a selecting run that leaves out every test a build script's `filter` matches no longer fails. Map: left alone.
- Gradle, several test JVMs: `decisions.tsv` and the summary line cover the whole task. Map: left alone.
- Gradle: generated packages count in the JaCoCo report from the first recording on. Map: left alone.
- Gradle: the build after a clean one no longer reruns every test of generated sources. Map: left alone.
- A build edit narrows when the same JDK is installed under another path. Map: left alone; its first build edit runs all.
- Maven: `-Dmaven.test.failure.ignore` and Surefire's other failure and report switches no longer
  make a selecting run run every test. Map: left alone.
- Maven: a package only generated sources declare counts in the build's JaCoCo reports and checks on
  a recording run. Map: left alone.
- Maven: `mvn package -DskipTests yoriwake:<doctor|explain|query>` answers as the selecting build
  would, but for a POM edit; the MCP server's query runs `package` too. Map: left alone.
- Maven: a recording run no longer empties `jacoco.exec`, so `jacoco:check` and the reports read
  what ran. Map: left alone.
- Maven's replay no longer runs everything at each commit for its own extensions file. Map: left
  alone.
- Maven: a recording run under Surefire's `runLastFailed` no longer shrinks the map. Map: left alone.
- Maven: Failsafe 3.6 selects and records under `-DskipTests`, which its tests run under. Map: left
  alone.
- Maven: a failure switch in a POM's properties runs no extra test. Map: left alone.
- A new test class with a private constant no longer runs every test, a refused one says why, and
  an edited one no longer runs its whole JVM. Map: left alone.
- Doctor, audit and console say what to do, once, and that a task has no tests. Map: left alone.
- Maven: a selecting run prints its summary; a `<test>` in the POM records and selects. Map: left alone.
- Gradle 8: a selecting run that leaves out a task's every test passes under `--warning-mode=fail`. Map: left alone.
- `narrowPlainRunners`: a retry runs a failed JUnit 4 test again; it was left out, failing the build. Map: left alone.
- The query lists the tests `-Pyoriwake.alwaysRun` pins, and on Maven those of `<alwaysRun>` and
  `-Dyoriwake.alwaysRun`, as the run includes them. Map: left alone.
- Maven: the build names the exclude Apache RAT up to 0.16 needs for `.yoriwake/`. Map: left alone.
- A replay or cancelled Maven trial leaves no `submodule.*` keys in `.git/config`. Map: left alone.
- Maven: JUnit 4 on Surefire 3.6.1, and reused forks, no longer run most classes on any change.
  Map: left alone; narrows once re-recorded.
- Maven's trial and replay name a licence check that refuses the files they add. Map: left alone.

### Security

- A killed `isolatedCaptureBudget` recording no longer leaves the test JVM's arguments, passwords
  included, beside the map, and the next one runs every test. Map: left alone; an old file is deleted.
- `secretNames` and `YORIWAKE_FINGERPRINT_KEY` keep guessable digests of secrets out of the map;
  `systemPropertyIgnore` alone did not. Map: left alone.
- Gradle: a selecting run no longer stores the values of the environment in the configuration cache.
  Delete a CI cache that holds `.gradle/configuration-cache`. Map: left alone.

## [0.11.0] - 2026-12-23

**Known problem in this release,** on Gradle: an Android module that depends on a plain JVM module fails every clean build without the configuration cache, on Gradle 8.14 any Android module fails when a build reuses a configuration cache entry, and, rarely, tests can run on an old jar. See the first of the known limitations below for what to do.

**0.10.0 can leave out a test that should run,** with the build green, in the cases the first ten entries under Fixed name. Upgrade, or run without `-Pyoriwake.select` until you do. Two cases on Gradle need `--rerun` instead: a second edit of a file a `dependsOn` entry names, and the build after a recording with `isolatedCaptureBudget` in which a test JVM died.

**0.6.0 to 0.10.0 can print or store a secret you pass to a test JVM in the same argument as an agent or a jar.** If you do, replace it, and delete old caches, artifacts and logs. A secret in an argument of its own is not affected.
- With `-agentpath:` or `-agentlib:`, a recording run writes the whole argument to `raw/` in yoriwake's directory, on Gradle and Maven. yoriwake-action and the reference's CI recipe leave `raw/` out of the cache; a cache of all of `.gradle/yoriwake` or `.yoriwake/` holds it.
- With a jar's name, such as `-javaagent:x-1.2.jar=token=...`, a selecting run, explain or query can print the whole argument after a dependency update changes that library's version on the test classpath, on Gradle and Maven (0.6.0 and 0.7.0 only with `narrowDependencies`). It is then in the build log, in `decisions.tsv`, `explain.json` and `query.json`, and on Maven in `run.properties`. The line to look for says `is named in the test JVM's arguments`.

**Your map:** repaired on the next build, where it was recorded with JaCoCo `includes` that have a wildcard before their end, such as `*.core.*`: the first selecting run runs every test (`map-records-incomplete`) and records it again; one recorded with a test JVM per class waits for its next recording run. Every other map is left alone. If your suite has a test that expects a `StackOverflowError`, record the map again yourself (one run of all tests without `-Pyoriwake.select`, on Gradle with `--rerun`): yoriwake cannot tell from the map that reads are missing. Some narrowing starts only once the map is recorded again: Spring 7 scans on Java 24 or later, and the native libraries reviewed in this release ([From 0.10.0 to 0.11.0](docs/reference.md#from-0100-to-0110)).

### Known limitations

Not fixed in this release ([What is not supported](https://github.com/zeuspizza/yoriwake/blob/v0.11.0/docs/reference.md#what-is-not-supported)).

Fails a build, or runs tests on old code, on default settings. On Gradle, in every mode. Ordinary Java and Kotlin multi-module builds are not affected. 0.10.0 does all of this too; clean builds have failed this way since 0.8.0.

- Android, without the configuration cache: an app or library module that depends on a plain JVM module (`java-library`) fails every clean build, so every CI run from a fresh checkout: `Could not resolve all files for configuration ':app:debugUnitTestRuntimeClasspath'`, `Failed to transform jvm.jar (project :jvm)`. A module that depends only on Android modules is fine.
- Android on Gradle 8.14 (Android Gradle plugin 8.13.2), with the configuration cache: every build that reuses an entry fails with ``Could not load the value of field `capturedArgs` ``, in any Android module. With 9.5.2 on Gradle 9.8.0 the cache works.
- Rare, and silent, without the configuration cache: where a plugin (seen with `org.gradlex.extra-java-module-info` 1.9) or your own build rewrites another project's jar for the tests, a clean build fails the same way, and a build over an earlier build's output can test the old jar and stay green.
- Until this is fixed: on Android with Gradle 8.14, run without the configuration cache, and before a clean build make the JVM modules' jars in a build of their own (`./gradlew :jvm:jar`), then run the tests. In the other cases, run with `--configuration-cache`. Or turn yoriwake off with `-Pyoriwake.disabled`.

Can leave out a test, on default settings:

- You update or replace a library jar, and the new one (tests on the module path) declares something else in its own `module-info` or adds a package, or gains entries for its folders. A test that notices without using a class of it (`ServiceLoader`, `Class.forName`, Spring's classpath scan, `getResource("templates/")`) can be left out. Until this is fixed, run every test on such a change: `-Pyoriwake.fullRun`, on Maven `-Dyoriwake.fullRun`. 0.10.0 does the same.
- A teardown (`@AfterAll`, `@AfterClass`) that is the first code of its JVM to read a changed file or use a changed jar. Pin its class with `alwaysRun`.
- Gradle: a second edit of a file the test task has no input for, or that only a `yoriwake-depends-on:` tag names, leaves the task up to date. Name the file in `dependsOn`. 0.10.0 does the same.
- GraalVM's `nativeTest`, or Maven's native `test` goal, after a narrowed `test`: the image holds only the tests that ran. Build it in a run without selection.
- Since 0.6.0: another module's file named only by a resource that is compressed, or in an encoding that does not keep ASCII bytes as they are (other than UTF-16). Pin the test with `alwaysRun`.
- A test that opens a path that does not exist yet, creates a link there to a project file and reads through it: a later change to that file leaves the test out, when `pathIgnore` leaves the file out by default, such as documentation. Name the file with `dependsOn` for that test. 0.10.0 does the same.

Can leave out a test, only with a setting you turned on:

- An `alwaysRun` or scoped `dependsOn` entry that names a nested class through the subclass that inherits it (`ASubTest$Inner`) matches nothing on JUnit 5.14.5 and 6.2.0-M1. Name the subclass (`ASubTest`). 0.10.0 does the same, on 5.14.4 too.
- Gradle: `narrowDependencies` or `narrowLineOnlyChanges` turned off again over the same change keeps the narrower result. Run the test task once with `--rerun --no-build-cache`. 0.10.0 does the same.
- Gradle, with `yoriwake.complement`: when the test task's `doFirst` writes a jar outside the build differently than in the selecting run, that run's tests do not run again with the new jar. Write the jar in a task of its own before the tests, or do not use the complement there. 0.10.0 does the same.
- The settings the doctor recommends from a replay do not count possible (order-dependent) misses. Read them in the replay's `settings.md` first. 0.10.0 does the same.

Can fail a build; no test is lost:

- Maven: a build that records fails the project's own `jacoco:check`; run the check in a build with `-Dyoriwake.enabled=false`. 0.10.0 does the same. The new trial fails on it too, and on a licence check (Apache RAT): turn that check off for the trial.
- Maven: Apache RAT 0.13 to 0.16 refuses yoriwake's files in `.yoriwake/`, so a recording build fails its `check`. Add `<exclude>.yoriwake/**</exclude>` to its `<excludes>`. 0.10.0 does the same.
- A JUnit Platform `@Suite` whose tests are all left out. `@Suite(failIfNoTests = false)` avoids it.
- Gradle: a test retry plugin together with `narrowPlainRunners`. Leave `narrowPlainRunners` off where you retry.

Answers wrongly; no test is lost:

- Maven: `yoriwake:replay` reports every replayed commit as running the whole suite, because the `.mvn/extensions.xml` it adds counts as a changed path. It says nothing about what you would save; use `-Dyoriwake.observe` for that, or do both: add `/.mvn/extensions.xml` to `.git/info/exclude` and run `mvn yoriwake:replay -Dmaven.test.failure.ignore=true` (a module that uses a changed sibling's jar still reads as running everything). Ordinary selecting builds are not affected. 0.10.0 does the same.

Can leave a secret on disk:

- Gradle, with the configuration cache on: a run with `-Pyoriwake.select` stores the values of the build's environment variables in its entry under `.gradle/configuration-cache`. Gradle encrypts entries by default, so it matters only with that encryption off, or where the directory is shared together with the Gradle user home, which holds the key. Keep it out of such a cache or artifact, and delete it where it was shared. 0.10.0 does the same.
- Gradle, with `isolatedCaptureBudget`, since 0.7.0: a build killed between the two steps of a recording leaves `isolated-pick.jvm-args` in the map directory, with every test JVM argument and its value. Delete that file after such a kill, before the directory is cached or uploaded.

### Added

- `alwaysRun` takes an annotation (`@com.acme.Slow`) and pins every test class carrying it. Map:
  left alone.
- A comparison page sets yoriwake beside five other test-selection tools, every cell sourced. Map:
  left alone.
- The doctor recommends the settings that close a known test-selection gap, with the evidence
  (`doctor.json` version 2). Map: left alone.
- The doctor names the repository features that will make selection run more, with the share of
  recent commits each touches. Map: left alone.
- `yoriwakeDoctor --gap-history` shows how often each offered gap's case came up in recent commits
  and what closing it would have cost. Map: left alone.
- `editedTestClassStrict` lets an edit to a test class run every test of its JVM; the doctor offers
  it, `strict` turns it on. Map: left alone.
- A getting-started page walks through adding, checking, recording, observing and selecting on
  Gradle and Maven, and reading what was skipped. Map: left alone.
- Kotlin Multiplatform modules on `com.android.kotlin.multiplatform.library` are attached, without
  `jvm()` too. Map: left alone.
- `loadedClassesStrict` trusts and keeps no loaded-class list, so a class only an outside process
  loads runs every test; the doctor offers it, `strict` turns it on. Map: its list is left unused.
- Maven: plain JUnit 4 on Surefire 3.0-3.5 is recorded, and `narrowPlainRunners` leaves out whole
  classes on its `surefire-junit4` provider. Map: none existed; the first run records one.
- Maven reads `<dependsOn>` entries scoped to tests (`id=glob{pattern,...}`), as Gradle does. Map: left alone.
- Maven: `mvn io.github.zeuspizza:yoriwake-maven-plugin:<version>:trial` tries yoriwake without
  editing the build, on `HEAD` in a worktree. Map: left alone.
- `nativeReviewedStrict` judges every native library load as unreviewed; the doctor offers it,
  `strict` turns it on. Map: wider from the next recording.
- `normalizationStrict` counts a change the build's runtime classpath normalization ignores; the
  doctor offers it, `strict` turns it on. Map: left alone.
- `otherModulesStrict` counts every other module's changed file for a task's tests; the doctor
  offers it, `strict` turns it on. Map: left alone.
- `dependsOn(task, glob, tests...)` runs the named tests, not the whole task, when the glob matches a
  change that does not run everything anyway. Map: left alone.
- `strict` turns on every setting that closes a known test-selection gap; a setting given
  explicitly wins. Map: as each setting it turns on.
- Contributors: a benchmark sweep compares what `yoriwakeDoctor` says of each project with its recording.
  Map: left alone.

### Changed

- Maven: a module packaged `apk`, `aar` or `apklib` is declined as `maven-android-packaging` and
  runs every test; Android is supported on Gradle only. Map: left alone.
- Native libraries re-reviewed: Netty io_uring up to 4.2.22.Final, netty-tcnative BoringSSL up to 2.0.86.Final and SQLite JDBC 3.54.1.0 and 3.55.0.0 count as reviewed. Map: one recorded with them keeps the wide rule until recorded again.
- A version bump that renames a sibling project's jar, and a module's own `gradle.properties` edit,
  are judged by their effect on the test task. Map: left alone.
- Benchmark: the merged commit-replay file keeps each commit's outcome, cause and capped reason.
  Map: left alone.
- Internal: each test task reads its settings once; no change to how a build behaves. Map: left alone.
- Internal: every setting is declared once; no change to how a build behaves. Map: left alone.
- On Java 24 and later, a Spring 7 scan's reads no longer count as uses, so a method-body change
  runs only the tests whose context loads the class. Map: one recorded on Java 24+ with Spring 7
  keeps counting its scan reads as uses until recorded again.
- netty-tcnative BoringSSL 2.0.87.Final re-reviewed and counts as reviewed. Map: one recorded with it keeps the wide rule until recorded again.
- Recording a large suite takes less test heap: about 40 MB less on a suite of 400 test classes. Map: left alone.
- The reference says the trial and the replay judge the root build's test tasks only. Map: left alone.
- A build edit in a build that applies the Develocity plugin can narrow. Map: left alone.
- The run says which check kept another module's changed test class in the change set. Map: left alone.

### Fixed

- A reached JUnit 3 `suite()` test inside a Platform `@Suite`, or run by JUnit's `SuiteMethod`,
  could be left unrun, when the `suite()` returns an unnamed suite and the change reaches only some
  of its tests. 0.10.0 loses it on the vintage engine outside a `@Suite` too. Map: left alone.
- Vintage: a reached test could be left unrun, in 0.10.0 too, under a runner that filters its own way,
  or when a `Suite` lists a class twice: a custom runner that builds an unnamed suite or overrides
  `filter` or `getDescription`, `DataProviderRunner` 1.x, Cucumber 1.x with a `Background`, some
  PowerMock shapes. A class whose runner is not on the reference's list (one of your own,
  `DataProviderRunner`, `cucumber.api.junit.Cucumber`) now runs whole when one of its tests is to
  run, and is still left out when none is. Map: left alone.
- A test of a `@ParameterizedClass` inside a JUnit Platform `@Suite`, pinned by tag or method name,
  could be left unrun, in 0.10.0 too: such a class now always runs. Map: left alone.
- `pathIgnore` keeps a changed submodule that is or holds a build file, a module or a source directory,
  so each bump of one holding any build file runs every test. An ignored submodule's readers run after
  each change to it. Map: left alone. 0.10.0 ignored such a bump, and on Gradle loses a test when the
  submodule's build logic changes a value it sets only as the test task starts (`doFirst`); a changed
  class or resource was still noticed.
- A map replaced after its change set was computed no longer leaves tests out. A Gradle build that
  restores its map in a task or `doFirst` runs every test: restore it before the build starts.
  0.10.0 loses a test that only a change committed after that map was recorded reaches. Map: left alone.
- A class's `alwaysRun` or scoped `dependsOn` entry reaches the `@Nested` tests it inherits. Map: left alone.
  0.10.0 leaves them out when `alwaysRun` names the class, the `@Nested` class is declared in its superclass
  and the change does not reach them.
- A second edit of a path `dependsOn`, `otherModulesStrict` or `strict` watches runs the test task again, not from up to date or the build cache. Map: left alone.
  0.10.0 leaves the task up to date, so no test runs, on a second edit of a `dependsOn` path after a run
  that passed with the first.
- Gradle: when a test JVM of a recording with `isolatedCaptureBudget` died, the build was red once and
  the next ones were green without running that class, since 0.7.0. Such a recording now always runs
  again. Map: left alone.
- JaCoCo `includes` such as `*.core.*` no longer leave out a test that only reads a class they match
  (Gradle and Maven). 0.10.0 loses such a test on default settings, when the `includes` mix a package
  prefix (`com.acme.app.*`) with a pattern that has a wildcard elsewhere, and the test reads the class
  as a file, as ArchUnit does. Map: one recorded with them runs every test once and is recorded again.
- A test that expects a `StackOverflowError` no longer stops the recording of what later tests on its
  thread read. 0.10.0 loses a later test that way on default settings, when the recursion calls
  `Class.forName` or reads a stack trace at every level; plain recursion, parsers and regular expressions
  did not do it. Map: left alone; record again if your suite has such a test.
- Maven: tests on the module path start with yoriwake applied. Map: left alone.
- A budgeted recording's isolated task runs only the picked classes, one JVM per test class. Map:
  left alone; an older pick is re-made.
- Benchmark: `yoriwakeExplain` reads the test task with the settings the test run gets. Map: left alone.
- The reference no longer says `systemPropertyIgnore` keeps a secret out of the map, and says what
  does. Map: left alone.
- JaCoCo 0.8.16 (Gradle 9.10's default) is known as reaching Java 27, with no warning. Map: left alone.
- The init script no longer fails storing the configuration cache on a Kotlin Multiplatform module
  with `androidTarget()` on Gradle 8. Map: left alone.
- A Kotlin build no longer loses its configuration-cache entry once the Kotlin plugin writes its
  `.kotlin` state. Map: left alone.
- A Kotlin build whose `.gitignore` does not list `.kotlin/` keeps its configuration-cache entry
  too. Map: left alone.
- Maven's doctor offers `narrowPlainRunners` where Surefire's JUnit 4 provider can use it. Map: left alone.
- Maven: `yoriwake:query`, and the line `yoriwake:explain` prints, answer a plain JUnit 4 execution as its run selects. Map: left alone.
- Contributors: the benchmark builds with `--no-watch-fs`, so a source edit is never missed on macOS.
  Map: left alone.
- `observation.json` states no outcome for an observing run that observed nothing; a parallel
  suite's line names explain instead. Map: left alone.
- `yoriwakeObserve` no longer counts a test its own failed assumption skipped as failed or as a
  would-be miss. Map: left alone.
- The first budgeted recording after an upgrade keeps the classes the older pick ran alone. Map: left alone.
- An untracked .kotlin/ session file no longer stops a selecting run from writing its record. Map: left alone.
- An untracked `.kotlin/` session file no longer forces a full run or fails the trial. Map: left alone.
- Projects that each load the plugin in a class loader of their own configure again. Map: left alone.
- An engine Yoriwake does not know, run through a `@Suite` (Cucumber), gets the wider test-class
  rule. Map: applies from the next recording.
- Vintage tests a JUnit 3 `suite()` runs anyway are counted `class-runs-whole`, not skipped. Map:
  left alone.

### Security

- The refusal for a bumped jar named in the test JVM's arguments (`dependency-in-jvm-arguments`) no
  longer prints or records the argument's value, only its name. Map: left alone.
- The raw records name a native agent (`-agentpath:`, `-agentlib:`) without its options. Map: left alone.

## [0.10.0] - 2026-12-13

**Your map:** repaired on the next build. Where a test `-D` value carries the OS version, one full run on another kernel; an Android module with instrumented classes keeps forcing build edits until its next capture; a trusted-map list written by 0.9.0 vouches for no map until the default branch records and lists it again. Every other change leaves the map alone ([From 0.9.0 to 0.10.0](docs/reference.md#from-090-to-0100)).

### Known limitations

Not fixed in this release ([What is not supported](https://github.com/zeuspizza/yoriwake/blob/v0.10.0/docs/reference.md#what-is-not-supported)).

- Kotlin's live daemon session file, `.kotlin/sessions/*.salive`, untracked where `.gitignore` does not cover `.kotlin/`, makes a selecting run run every test and fails the trial. Add `.kotlin/` to `.gitignore`.
- The settings the doctor recommends from a replay do not count possible (order-dependent) misses; read them in the replay's `settings.md` first.
- Known since 0.6.0: another module's file named only by a resource of the tested module written in an encoding that does not keep ASCII bytes as they are (other than UTF-16), or compressed, is not kept.

### Added

- `yoriwakeQuery` / `yoriwake:query` list the tests a change needs and why; an MCP server serves it. Map: left alone.
- `yoriwakeDoctor --replay` replays your last commits and recommends the settings measured there; `doctor --interactive` asks its open questions. Map: left alone.
- `yoriwakeDoctor` reports what yoriwake will make of a build before its first run, and what to change. Map: left alone.
- Gradle and Maven plugins: carry `yoriwake-mcp.jar`, a small command-line jar later commands run in. Map: left alone.
- `decisions.tsv` and `explain.json` name the changed classes behind each test coverage selected. Map: left alone.
- A `dependsOn` entry or `yoriwake-depends-on:` tag that matches no file is warned about by selecting runs and explain. Map: left alone.
- A recording run's `map updated` line ends with the map's size on disk, as a CI cache keeps it. Map: left alone.
- `mvn test-compile yoriwake:doctor` reports what yoriwake will make of each execution. Map: left alone.
- Maven: `mvn yoriwake:replay` and `mvn yoriwake:doctor -Dyoriwake.replay` replay your own history and recommend a configuration. Map: left alone.
- `yoriwakeReplay`: replay your last commits and see what selection would have run and missed. Map: left alone.
- `yoriwakeReplay --per-setting` tables each opt-in setting's runs and misses on your history. Map: left alone.
- The reference states what Robolectric suites get: captured, and narrowed through the vintage engine. Map: left alone.
- `yoriwakeTrial`: try yoriwake on a Gradle build without editing it, through the release's init script. Map: left alone.
- `yoriwakeAudit` / `yoriwake:audit` list the classes that widen selection most, and why. Map: left alone; causes and discovery marks appear after its next recording.

### Changed

- Contributors: the break suites gain attempts on 24 more rules, among them a first one for source-file mapping. Map: left alone.
- `stampedConstants` also leaves out a declared value folded into a longer string. Map: left alone; the next capture enables it.
- The reference names a limit of the doctor: its measured set does not count possible misses. Map: left alone.
- `pathIgnore`'s defaults leave out Node projects beside the build, docs-site sources and API dumps. Map: left alone.
- `pathIgnoreNodeStrict` keeps a Node project's files whenever a test class names `node`. Map: left alone.
- README: the Gradle and Maven quick start comes first; results are shorter, by real commits and generated edits. Map: left alone.
- A Spring scan's read of a class dates it only when the scan's view changed. Map: left alone.
- The map digest covers three new files, so an older trusted-map list vouches for none. Map: kept; untrusted until re-recorded and listed again.
- A change to another module's tests no longer runs a module's whole suite when those tests' classes were never built. Map: left alone.
- A sibling's file named only in a build resource no test read no longer forces. Map: left alone.

### Fixed

- A test input outside the root or a `-javaagent` jar named `yoriwake-agent.jar` is compared on a build edit, not left out by its name. Map: left alone.
- Explain says every test runs where the run declines (in-JVM parallelism, no agent). Map: left alone.
- A build edit on an Android module whose classes are instrumented (Hilt) is judged by its effect, not refused as unrecorded. Map: one captured before keeps forcing build edits until the next capture.
- `yoriwakeDoctor` no longer fails where yoriwake attaches its bundled JaCoCo agent. Map: left alone.
- `yoriwakeExplain` no longer fails where yoriwake attaches its bundled JaCoCo agent. Map: left alone.
- Maven 4: a complement run after a selecting run that created `.mvn/target` narrows. Map: left alone.
- Maven 4: a sibling's POM edit no longer runs tests of modules that do not reach it. Map: left alone.
- A test `-D` value carrying the OS version (a User-Agent string) no longer runs every test on another kernel. Map: one full run where such a value exists; others left alone.
- `yoriwake:query` off the JUnit Platform answers that every test runs; vintage method pins are listed. Map: left alone.
- `yoriwakeDoctor --replay` with a refused `--commits` recommends nothing; the MCP server writes UTF-8. Map: left alone.
- yoriwakeReplay no longer re-runs assumption-skipped tests as failures. Map: left alone.
- The init script leaves a build that applies yoriwake itself to its own copy instead of failing. Map: left alone.
- `yoriwakeReplay` stops a hung build at a deadline and judges a commit only under its own release. Map: left alone.
- `yoriwakeQuery` off the JUnit Platform answers that every test runs, as the run does. Map: left alone.
- The trial and the replay run on a build with an included build or `buildSrc`. Map: left alone.
- A build edit in a build applying `org.gradle.test-retry` is judged by its effect, not refused. Map: left alone.
- Contributors: the benchmark's line-only and paired explains no longer read a fresh answer as missing when the filesystem's clock lags. Map: left alone.

## [0.9.0] - 2026-12-07

**Your map:** repaired on the next build. A class with a `META-INF/versions` variant reads as changed once; on Maven, a map recorded on Maven 4, or under an argLine with quoted values, runs every test once. Every other change leaves the map alone ([From 0.8.0 to 0.9.0](docs/reference.md#from-080-to-090)).

### Known limitations

Known since 0.6.0 and not fixed in this release; it can leave out a test that should run ([What is not supported](https://github.com/zeuspizza/yoriwake/blob/v0.9.0/docs/reference.md#what-is-not-supported)).

- Another module's file named only by a resource of the tested module written in an encoding that does not keep ASCII bytes as they are (other than UTF-16), or compressed, is not kept.

### Added

- The docs are a site, https://zeuspizza.github.io/yoriwake/, with an `llms.txt` for coding agents. Map: left alone.
- Maven reads `<dependsOn>` and the deprecated `<notReadByTests>` from the plugin's configuration. A `<dependsOn>` or `<notReadByTests>` already in a POM now applies. Map: left alone.

### Changed

- The reference says what selects a test that drives a server or container built from the project, and what to declare. Map: left alone.
- A JUnit 4 class's `@AfterClass` before a JUnit Jupiter class in the same JVM is no longer filed under the Jupiter class. Map: left alone; the next capture applies it.
- Maven 4: a selecting run on a project without `.mvn` no longer runs every test after the first build. Map: repaired on the next build; one recorded on Maven 4 runs every test once (`environment-changed`).
- Maven: a path into a sibling module in Surefire's `<properties>` now keeps that module's edits. Map: left alone.
- A sibling module's file listed by path in a UTF-16 resource of the tested module now selects its test. Map: left alone.
- Robolectric on SDK 36: loading its native runtime no longer runs every later test of that JVM on every change. Map: left alone.
- CI: builds resolve Central's artifacts from its mirror alone, the release's publish jobs included. Map: left alone.
- Contributors: a pull request's changelog entry goes into its own file in `changelog.d/`, joined into this changelog at release. Map: left alone.
- Contributors: the changelog check refuses lines added under Unreleased; use `changelog.d/`. Map: left alone.
- CI: a pull request that changes only the reference, the agent contract or SECURITY.md runs the build alone, not the functional suites. Map: left alone.
- CI: long jobs print counted progress lines and name their phases as steps. Map: left alone.
- A run whose Anvil-merged DI components changed with no source change says why and where to record the map. Map: left alone.
- Docs: stale known-issue entries removed. Map: left alone.
- Benchmark: the history page counts failures in tests a commit left unchanged. Map: left alone.
- Benchmark: history runs replay listed red commits, each alone. Map: left alone.
- On Maven, a change under a multi-release overlay root (`src/main/java11`) selects its tests instead of running all. Map: left alone.
- A class in `META-INF/versions/<n>/` of your own output counts as the class it overlays, on Maven and Gradle. Map: repaired on the next build; a class with a `META-INF/versions` variant reads as changed and runs its tests once.
- Docs: on Maven 3, `-pl` does not change which module a changed file belongs to; a run from one module's POM leaves other modules out. Map: left alone.
- Release: a tag reuses a rehearsal differing only in docs; `tested-by.json` names the testing run. Map: left alone.
- On Maven, a parent resource root copying only root files (NOTICE) no longer keeps other modules' edits. Map: left alone.
- Gradle: another module's build-script edit is judged by its effect, like the tested module's; `narrowDependencies` narrows its bump again. Map: left alone.
- A closure added to a Spock feature runs that specification, not every test, unless its file
  holds an `@IgnoreIf` or `@Requires` condition. Map: left alone.
- Maven: Failsafe no longer prints "keeps no loaded-class union" merely for being Failsafe. Map: left alone.

### Fixed

- A complement run reads a jar of your own named `yoriwake-agent.jar` under the project's `.gradle` by its content. Map: left alone.
- A jar of your own named `yoriwake-agent.jar` on the test classpath is a dependency; replacing it runs every test. Map: left alone.
- Maven: a JaCoCo agent whose options quote a value with a space (`destfile="a b"`) keeps the options after it. Map: one recorded under an argLine with quotes runs every test once; one under `JDK_JAVA_OPTIONS` keeps its scope until recorded again.
- On Maven, a plain JUnit 4 execution is told it is not captured and to add the vintage engine. Map: left alone.
- On Maven 4, POMs the build hard-links no longer force every selecting run. Map: left alone.
- Gradle: a build edit runs every test when the test task depends on a task with actions but no outputs. Map: left alone.

## [0.8.0] - 2026-12-04

**Your map:** left alone; the next capture adds what the test task runs its tests with and, on Maven, the loaded-class union. A changed build file is judged by its effect only after that capture; until then it runs every test. A trusted-map list names no 0.8.0 map until the default branch's next run writes one ([From 0.7.0 to 0.8.0](docs/reference.md#from-070-to-080)).

### Known limitations

Known since 0.6.0 and not fixed in this release; each can leave out a test that should run ([What is not supported](https://github.com/zeuspizza/yoriwake/blob/v0.8.0/docs/reference.md#what-is-not-supported)).

- A complement run misses a change to a jar of your own under the project's `.gradle` named `yoriwake-agent.jar`.
- A JUnit 4 class's `@AfterClass`, when a JUnit Jupiter class runs next in its JVM, is credited to that class: a change only the teardown reaches misses the JUnit 4 class.
- Maven: a test that loads another module's classes from a path in Surefire's `configurationParameters` misses that module's edits.
- Another module's file named only by a UTF-16 (or other non-ASCII-compatible) resource of the tested module is not kept.

### Changed

- Contributors: the changed-dependencies functional tests take their fixture library only from the fixture's own repository, never Maven Central. Map: left alone.
- Maven: a POM edit to a plugin run before the tests, or to Surefire's or Failsafe's plugin dependencies, runs every test. Map: left alone.
- Contributors: the Gradle break attempts reach the rules they aim at again, and two fixtures compile. Map: left alone.
- On Windows, another build below the root is left out too: a test JVM argument with a colon kept it. Map: left alone.
- A selecting run with no changed build file no longer reads the change set twice; run and explain share one definition of which build files are judged by their effect. Map: left alone.
- Contributors: the benchmark builds a Maven guest whose wrapper (3.1.1) drops the mirror's path from `MVNW_REPOURL`; Maven comes from Central. Map: left alone.
- Contributors: the synthetic-method-order test's fixture reads JDK 25 class files. Map: left alone.
- Contributors: the dependency-bump functional tests take their fixture libraries only from the fixture's own repository, never Maven Central. Map: left alone.
- Contributors: the benchmark builds spring-boot without its buildSrc tests, which fail where Maven Central refuses the machine. Map: left alone.
- The reference and contributor docs match 0.8's code: build-file edits, the test-inputs record, `narrowDependencies`, guards CI; upgrading from 0.7.0 has its note. Map: left alone.
- `isolatedCaptureBudget`: repeated recordings settle on one set of classes within the budget. Map: left alone.
- Contributors: the benchmark can record the budget map several times in a row and keep each pick, to check the pick holds. Map: left alone.
- Contributors: the commit replay no longer reads a fresh explanation as missing when the filesystem's clock lags. Map: left alone.
- Contributors: the benchmark's isolated recording runs until its job's time is up and past a guest's test timeout, fails without a map, and keeps its logs. Map: left alone.
- Benchmark reports count order-dependent misses apart from the others, and name tests that fail on unrelated changes; nothing is subtracted from the missed count. Map: left alone.
- A changed class no test of a task can load, such as another module's test class, no longer runs that task's whole suite. Map: left alone.
- A new constant, or one the map never recorded, no longer runs every test when the compiled classes were compared; a selecting run with no map names the missing map, not a table of it. Map: left alone.
- Maven: a build that compiles its tests with a `testCompile` goal bound to the compile phase is captured and selected; it ran every test with "did not compile". Map: left alone.
- A changed build file that leaves what the test task runs its tests with as recorded no longer runs every test; the classpath and class bytes decide. Map: left alone; the next capture records the test task's inputs.
- The defaults leave out AsciiDoc and release-notes files, documentation under `src/<name>/` that is no source set, and another build below the root that this one does not include. Map: left alone.
- Robolectric's native runtime (SDK 34 and lower) is a reviewed native library: its load no longer runs every later test of its JVM. Map: left alone.
- Mocking inline inside Robolectric's sandbox no longer runs every later test of its JVM: Byte Buddy's attacher is reviewed there too. Map: left alone.
- Contributors: CI skips the Central mirror for builds with dependency verification, and mvnw downloads Maven through it. Map: left alone.
- Contributors: the script classpath failure capture skips daemon PIDs Windows reused for another process. Map: left alone.
- A capture records which system properties each test JVM's tests read, by name only; nothing selects by it yet. Map: left alone; the next capture adds the properties tests read.
- Maven: a changed class no test executed, loaded or names selects nothing by default, as on Gradle. Map: left alone; the next capture adds the union.
- Contributors: Maven 3.8 builds in the functional and break suites read CI's dependency seed; guards that fail only on a dependency fetch run once more. Map: left alone.
- Contributors: code scanning leaves out one rule on the release-check matrix, which no workflow check can satisfy. Map: left alone.
- A complement run accepts a dependency from a read-only cache at another place (`GRADLE_RO_DEP_CACHE`, Maven's tail repository). Map: left alone.
- Contributors: a change to the shipped sources proves only the guards it can affect, per test class; every guard runs daily on `main`. Map: left alone.
- A class whose synthetic methods only moved (the AspectJ weaver's accessors) runs no test for it. Map: one file added.
- Contributors: sweep and history runs name every arm that measured nothing, with its cause, and end red. Map: left alone.
- Gradle: a declined task's or project's console line names its kind (`declined, <kind>:`), as Maven's does. Map: left alone.
- Optimistic mode no longer fails in builds whose buildSrc or included build also apply the plugin. Map: left alone.
- Contributors: history names a Maven project the plugin declines before its shards run, and why a row or an optimistic ask measured nothing; shenyu runs on Maven 3.9 and Surefire 3.5. Map: left alone.

## [0.7.0] - 2026-11-29

**Your map:** left alone; where a test JVM is newer than Gradle's default JaCoCo supports, a map an older JaCoCo recorded runs every test until the next recording. A trusted-map list names no 0.7.0 map until the default branch's next run writes one.

### Known limitations

Known since 0.6.0 and not fixed in this release; each can leave out a test that should run ([What is not supported](https://github.com/zeuspizza/yoriwake/blob/v0.7.0/docs/reference.md#what-is-not-supported)).

- A complement run misses a change to a jar of your own under the project's `.gradle` named `yoriwake-agent.jar`.
- A JUnit 4 class's `@AfterClass`, when a JUnit Jupiter class runs next in its JVM, is credited to that class: a change only the teardown reaches misses the JUnit 4 class.
- Maven: a test that loads another module's classes from a path in Surefire's `configurationParameters` misses that module's edits.
- Another module's file named only by a UTF-16 (or other non-ASCII-compatible) resource of the tested module is not kept.

### Added

- A test JVM newer than Gradle's default JaCoCo supports gets the plugin's bundled JaCoCo agent, instead of running every test. Map: kept; one an older JaCoCo recorded runs every test until the next recording, on Maven too.
- `stampedFiles`, on Gradle and Maven: build output stamped on every build (a manifest, a build-info file) that no test depends on is no change, named on every run. Map: left alone.
- `stampedConstants`: a class whose only change is a declared constant's value (`BuildConfig`) is no change. Map: left alone.
- What Gradle's runtime classpath `normalization` ignores is no change to a selecting run. Map: left alone.
- Maven reads `<pathIgnore>`, with Gradle's defaults: a change to only README, Markdown, `docs/` or `.github/` runs nothing extra. Map: left alone.
- Benchmarks: a history replay counts the tests run and missed over consecutive real commits (`history.yml`). Map: left alone.
- `-Pyoriwake.isolatedCaptureBudget=<n>x` records the test classes the map ranks widest each in its own JVM, within n times a shared recording. Map: left alone; narrower from the next budgeted recording.
- `isolatedCaptureBudget`: successive budgeted recordings settle on about the same classes within the budget. Map: left alone.

### Changed

- A trusted-map list written before this version names no map now; the default branch's next run writes one. Map: left alone.
- README and reference: what each setting runs and misses, measured at 0.7.0, and optimistic mode's cost again. Map: left alone.
- `isolatedCaptureBudget` records on a build that reads its test tasks' Java launcher as it configures them. Map: left alone.
- A map table an older yoriwake left behind is ignored, not believed. Map: left alone; the next recording stamps it.
- A map captured one test class per JVM no longer runs the test JVM out of heap, failing every test. Map: left alone.
- A JDK rebuild or patch of the same release (21.0.13 -> 21.0.13.1) keeps the map. Map: left alone.
- A Kotlin file moved, edited or not, runs the tests of the file it moved from, not every test. Map: left alone.
- `pathIgnore` may name a file under `src` that no source set or Maven module declares as a root, such as `src/changes/changes.xml`, so a broad existing entry (`**/*.json`) now reaches such files too; the defaults never do. Map: left alone.
- Files the IntelliJ Platform Gradle Plugin writes under `.intellijPlatform/` during a build are build state, not a change. Map: left alone.
- A change to code a test JVM ran outside any test after its first test runs that JVM's tests, not every test. Map: left alone.
- A changed class tests loaded but never executed runs the tests from its first load or read on in each JVM, not every test. Map: left alone.
- A changed class a JVM first loaded between two tests, in a teardown, runs the class before it too, not every test. Map: left alone.
- A changed Kotlin class no test loaded, such as an inline function's lambda, runs the tests of its callers, not every test. Map: left alone.
- Contributors: a Maven functional build asks Central again for an artifact it once did not serve; a guard compile retries any missing dependency once. Map: left alone.
- A test that mocks inline with Mockito no longer runs every later test in its JVM: Byte Buddy's attacher is reviewed. Map: left alone.
- A change to a file with nested or local classes, typealiases or a moved path no longer runs every test for names no class carries. Map: left alone.
- A changed interface or annotation of constants is judged by the class it compiled to instead of running every test. Map: left alone.
- Contributors: benchmark jobs reuse each project's downloaded dependencies; a rate-limited build reruns after five minutes. Map: left alone.
- Contributors: CI runs the jobs a change's paths can reach, cancels superseded runs and stops a hung job at 35 minutes. Map: left alone.
- Contributors: the Maven suites read dependencies earlier CI runs downloaded; a guard run names or retries a Central failure. Map: left alone.
- Contributors: CI's builds reuse compiled outputs from earlier runs on `main`; every test still runs. Map: left alone.
- Contributors: CI's Gradle and Maven builds ask Google's mirror of Maven Central first, Central only for what it lacks. Map: left alone.
- Contributors: pull requests no longer run the functional suites on Windows; each release's matrix does. Map: left alone.
- Contributors: a merge whose tree its pull request's run passed runs only the jobs that run skipped. Map: left alone.
- Contributors: the offline decision replay reads a record whose empty inputs were left out, as 0.6.0 writes them. Map: left alone.
- Contributors: the real-commit replay stops at its budget mid-commit, applies CRLF and non-UTF-8 patches, and reads a `path` project's history. Map: left alone.
- Contributors: the history replay's optimistic ask answers on Maven projects too. Map: left alone.
- Contributors: benchmark builds recompile in full what they compile, as a fresh checkout does, so a row no longer sees bytes an earlier incremental compile left. Map: left alone.
- Reference: names the projects where recording in isolation paid back within ten selecting runs. Map: left alone.
- A capture under a test filter the build sets (Gradle build script; Maven groups, tags, engines, suite files), or with a default-package source, keeps its loaded-class union; one that keeps none says why; a Failsafe execution keeps none. Map: left alone; a union appears at the next full capture.

## [0.6.0] - 2026-11-16

**Your map:** repaired on the next build where a manifest `Class-Path` names a file `java.net.URI` rejects; otherwise left alone. A trusted-map list names no 0.6.0 map until the default branch's next run writes one.

### Known limitations

Each can leave out a test that should run; each is fixed in the next release ([What is not supported](https://github.com/zeuspizza/yoriwake/blob/v0.6.0/docs/reference.md#what-is-not-supported)).

- A complement run misses a change to a jar of your own under the project's `.gradle` named `yoriwake-agent.jar`.
- A JUnit 4 class's `@AfterClass`, when a JUnit Jupiter class runs next in its JVM, is credited to that class: a change only the teardown reaches misses the JUnit 4 class.
- Maven: a test that loads another module's classes from a path in Surefire's `configurationParameters` misses that module's edits.
- Another module's file named only by a UTF-16 (or other non-ASCII-compatible) resource of the tested module is not kept.

### Added

- `narrowDependencies` lets a commit that only bumps library versions run the tests that reached the moved jars. Map: left alone.
- `narrowDependencies` also accepts a version held in a build-script value only notations read; a test that read an accepted build file runs. Map: left alone.
- `narrowLineOnlyChanges` lets a comment-only edit run only the tests that could see a line number. Map: two files added.
- A trusted-map list written before this version names no map now; the default branch's next run writes one. Map: left alone.
- `-Pyoriwake.mode=optimistic` (`-D` on Maven) selects without the shared-JVM change windows, loudly. Map: left alone.
- `yoriwake.isolatedCaptureForks` raises an isolated recording run's parallel test JVMs. Map: left alone.
- Maven records the loaded-class union under `-Dyoriwake.internal.loaded`. Map: left alone.
- Contributors: `-Pyoriwake.functional.forks=<n>` runs a functional suite in `<n>` test JVMs at once. Map: left alone.
- The reference says an observing or complement run of a parallel suite under `recordSequentially` records nothing. Map: left alone.
- Maven: a licence plugin that would check `.yoriwake/` is named with the exclude to add. Map: left alone.

### Changed

- Kotlin Multiplatform: a change to a `Platform.jvm.kt`-style file, or to a file of only `inline` functions, narrows. Map: left alone.
- A Groovy source change narrows to the tests that ran it, instead of running everything. Map: left alone.
- A changed constant runs the tests of the classes compiled with it, instead of every test. Map: left alone.
- A changed annotation selects like any other change to its class instead of running every test. Map: left alone.
- Reference: a transform-cache entry written again after Gradle's cache cleanup also runs nothing. Map: left alone.
- Code that ran before a JVM's first test runs only the tests of the JVMs that loaded it, not everything. Map: left alone.
- A build script or resource of a module the tests neither load nor reach no longer runs every test. Map: left alone.
- Maven: a POM or resource of a module the tests neither load nor reach no longer runs every test. Map: left alone.
- Gradle: README, Markdown, `docs/` and `.github/` changes are ignored by default (`pathIgnoreDefaults`). Map: left alone.
- Gradle: a changed class no test executed or loaded, and no resource names, selects nothing by default.
  Map: left alone; the next capture of the whole task records the classes its test JVMs loaded.
- A full run over a differing system property names the others that differ and `systemPropertyIgnore`. Map: left alone.
- An edited Spock specification runs its own features and their neighbours, not everything. Map: left alone; narrows once re-recorded.

### Fixed

- Maven: the line saying a loaded-class union was discarded names every cause, not only a missing `-D`. Map: left alone.
- A top-level test class JaCoCo could not instrument that copied a changed constant runs its own tests instead of every test. Map: left alone.
- `yoriwakeExplain` gives the reason the selecting run gives, including a path `dependsOn` declares for the whole task. Map: left alone.
- A complement run compares a jar only a dependency's manifest `Class-Path` names too. Map: left alone.
- A manifest `Class-Path` name `java.net.URI` rejects, such as `lib/a[1].jar`, is compared, and a named directory
  counts against the file budget. Map: repaired on the next build, where a manifest names such a file.
- A classpath directory from outside the build counts against the 200,000-file budget. Map: left alone.
- A `Class-Path` name of a jar behind a symlink is followed from its real path too. Map: kept; one full run.
- Maven: a parallel switch in Surefire's `systemProperties` or `systemPropertiesFile` declines in-JVM parallelism. Map: left alone.
- Maven: a complement run under another `-D` value of a property `systemPropertyVariables` also sets runs every test. Map: left alone.
- `narrowDependencies`: a bump git cannot list the build's scripts for runs every test instead of narrowing. Map: left alone.
- A complement run budgets outside classpath directories; one holding an unlistable directory runs every test, in any run. Map: left alone.
- A class with a primitive-array annotation value (`@ValueSource(booleans = ...)`) no longer counts as changed on every run.
  Map: left alone; the fix shows from its next recording.
- Maven: a JaCoCo agent in `JDK_JAVA_OPTIONS` captures, as in `JAVA_TOOL_OPTIONS`; either may name it by a property. Map: left alone.
- A sibling's source edits are kept when a test reads its build directory set outside the module. Map: left alone.
- Maven: `yoriwake:explain` compares the environment as the selecting run does and names uncompared variables. Map: left alone.
- A complement run reads a jar the test classpath holds under the project's `.gradle`: changed since the selecting run, every test runs. Map: left alone.
- A run whose test task has an action inserted just before its tests runs every test (`late-task-action`). Map: left alone.
- A sibling's source edits are kept when the test task depends on a task of it or hands its test JVM a path into it. Map: left alone.
- A transformed jar of one of your own projects counts by its content. Map: kept; one full run where the classpath holds one.

## [0.5.0] - 2026-11-07

**Your map:** repaired on the next build, which runs every test once; on Maven, the first run of each execution runs everything.

### Added

- A code of conduct, an accessibility statement and a pull request template. Map: left alone.
- SECURITY.md shows how to rebuild a release from its tag and compare it, byte for byte. Map: left alone.
- A test that should have run and did not is reported through its own issue form. Map: left alone.
- Maven reads `environmentInclude`, `systemPropertyIgnore`, `recordSequentially`; its audit takes the measured toll. Map: left alone.

### Changed

- The reference measures what isolated capture costs to record and how far parallel forks win back. Map: left alone.
- A selecting run on an uncommitted tree skips its classpath digest; Maven asks git less per execution. Map: left alone.

### Fixed

- Maven keeps a sibling's edits when `<systemProperties>` or `systemPropertiesFile` hands its path to tests. Map: left alone.
- A selecting run an action turns fail-fast on just before its tests leaves no record. Map: left alone.
- A pull request from a fork may name the AI tool that assisted it, as CONTRIBUTING asks. Map: left alone.
- A file only a dependency jar's manifest `Class-Path` names is compared too. Map: repaired on the next build, where one is named.
- A file a `VENDOR.JAR` or other non-`.jar` manifest `Class-Path` names is compared too. Map: repaired on the next build, where one is named.
- A manifest-named path that only spells `caches/modules-2` is no longer taken for Gradle's cache. Map: repaired on the next build, where one is named.
- A dependency jar Gradle transforms again on a fresh machine no longer runs everything. Map: repaired on the next build, where one is used.
- Paths `notReadByTests` lists no longer count toward `largeChangeThreshold`, as in 0.3. Map: left alone.
- A released Maven jar, a generated Gradle API jar and a Gradle distribution's jar are compared by content. Map: repaired on the next build, which runs every test once.
- A jar the build keeps under the project's `.gradle` is compared by content. Map: repaired on the next build, where one is used.
- Maven compares the user properties the test JVM receives. Map: repaired on the next build, one full run per Maven execution.
- An edit to a module a test task does not reach leaves its tests out, on Maven too, whatever its package names. Map: left alone.
- A module whose sources another module compiles in by a source or resource root counts as reached. Map: left alone.
- A Maven capture records its JaCoCo scope. Map: left alone.
- An edit to a module under a directory named `src`, or with its own build directory, stays a change for a test holding its path. Map: left alone.
- A system property passed through `-XX:VMOptionsFile` is compared. Map: repaired on the next build, where one is used.
- Maven compares the system properties Surefire's `systemProperties` and `systemPropertiesFile` give the tests. Map: repaired on the next build, where a POM uses them.
- A vintage runner whose run-time test is filed under a suite of its class runs whole, not that suite alone. Map: left alone.

## [0.4.0] - 2026-10-29

**Your map:** repaired on the next build, which runs every test once and records the dependency jars.

### Added

- A Maven build extension on Maven Central: Surefire and Failsafe record, select, observe and complement, with `yoriwake:audit` and `yoriwake:explain`. Map: new, per execution.
- Published jars build reproducibly: the same commit gives the same bytes. Map: left alone.
- README: the SLSA Build Level 2 badge, linking to how to verify a release. Map: left alone.
- `narrowPlainRunners` lets a selecting run of a plain JUnit 4 task leave out whole test classes. Map: left alone.
- `recordSequentially` records an in-JVM parallel suite one test at a time, so it can be selected. Map: left alone.
- Kover's default agent is tested beside yoriwake; the reference says what its reports show on narrowed runs. Map: left alone.
- A test declares paths it depends on beyond coverage with `@Tag("yoriwake-depends-on:<glob>")`, a task with `dependsOn`. Map: left alone.
- `pathIgnore` lists paths no test reads: changing only those runs nothing extra, and each run names them. Map: left alone.
- `largeChangeThreshold` (5,000 paths): a larger change runs everything without analysing it. Map: left alone.

### Deprecated

- `notReadByTests` warns as deprecated: `pathIgnore` replaces it and protects what a build or test reads. Map: left alone.

### Changed

- A map crosses checkouts whose only difference is `core.autocrlf`. Map: repaired on the next build if captured with CRLF.
- A suite on netty-tcnative's BoringSSL build 2.0.84 narrows, told from its OpenSSL build by the library's bytes. Map: left alone.
- A suite on Netty's macOS DNS resolver or Amazon Corretto Crypto Provider narrows as on any reviewed library. Map: left alone.
- A suite on Gradle's native-platform and file events narrows unless it makes a link or changes directory through it. Map: left alone.
- A RocksDB suite narrows on hosts whose zlib, snappy, lz4 and zstd are at a version reviewed. Map: left alone.
- A native library load is judged by the file the JDK opened; an attempt that found no file no longer widens. Map: left alone.
- A native library or foreign-function call that widens a run names the class that made it. Map: left alone.
- A run forced by untracked files names their directories and how to list them in `pathIgnore`. Map: left alone.
- The release check's long CI jobs retry a dependency download that failed in transit. Map: left alone.
- The contract lists every published token, and the reference the extension's types and defaults. Map: left alone.
- A native library is proposed, and re-reviewed on a new major version, through an issue form. Map: left alone.
- A suite on SQLite JDBC 3.53.4.0 narrows as on any reviewed library, until a connection enables extension loading. Map: left alone.
- A suite on Netty's io_uring transport 4.2.18 or 4.2.19 narrows, until it submits an operation Netty does not. Map: left alone.

### Fixed

- A complement runs every test when the test task's own `doFirst` sets its configuration or fail-fast differently. Map: left alone.
- A capture records when a JaCoCo runtime on the test classpath (Android's `testCoverageEnabled`) hides the started agent. Map: left alone.
- A test JVM that finds parallelism the plugin missed records nothing. Map: left alone.
- A test the engine starts and never finishes runs every time and no longer discards the capture. Map: left alone.
- A trusted-map list written by an earlier yoriwake says so, rather than reading like a changed map. Map: left alone.
- A plain JUnit 4 class whose `@BeforeClass`, `@AfterClass` or class rule fails runs again on the next selecting run. Map: left alone.
- A vintage runner that reports tests at run time runs whole, so those tests are no longer left out. Map: left alone.
- A test runs when a declared link it read through moves, or a declared dependency's path has a comma. Map: left alone.
- A changed generated classpath file named with a leading or trailing space runs its readers; one with a comma no longer runs every test. Map: left alone.
- A dependency that resolves to another jar runs every test, whatever changed it. Map: repaired on the next build.
- Maven: Develocity's untracked workspace id no longer forces selecting or complement runs. Map: left alone.
- Maven: a forced run names `.gitignore`, not `pathIgnore`, as the remedy. Map: left alone.

## [0.3.0] - 2026-10-22

**Your map:** repaired on the next build, which runs every test once and records the environment.

### Added

- `fullRunEveryBuilds` and `fullRunEveryDays` run every test once a task has gone that long without a full run. Map: left alone; enabling a limit costs each task one full run.
- A map recorded on another JDK, OS, set of system properties or locale makes selection run everything.
  Map: repaired on the next build, which runs every test once and records the environment.
- A supported matrix in the reference: each row ran on every release's tagged commit. Map: left alone.
- Windows is supported: tested on every pull request and in the supported matrix. Map: left alone.
- Kotlin Multiplatform with a JVM target is tested; the reference lists which shapes narrow, run everything or are declined. Map: left alone.
- A test that fails just before its JVM is stopped (`--fail-fast`, or a killed worker) stays failing in the map, so it keeps running. Map: left alone.
- A class newer than the plugin or JaCoCo reads, or a test JVM newer than the agent reads, runs every test and names why (`class-file-unsupported`, `test-jvm-unsupported`). Map: left alone.
- Releases ship the files their tested build produced, signed, with provenance and an SBOM of what the jars bundle; SECURITY.md says how to check them. Map: left alone.

### Changed

- The CI reference leads with yoriwake-action; the contract lists `capture-commit`. Map: left alone.
- A build-produced classpath file that changed runs only the tests that read it, not every test. Map: repaired
  on the next build, which runs every test once where your own jars are on the test classpath.
- A read of a build-produced classpath file counts through a link, another letter case, a short name, or a mount
  or drive alias of the project. Map: left alone.
- The reference's CI recipe deletes `raw/` and `selection.tsv` before the save; its `!` paths kept nothing out. Map: left alone.
- Reference: what upgrading from 0.2.0 asks of you, in "Upgrading and your map". Map: left alone.
- Reference: how much cache the map takes per entry, and how many entries GitHub's limit holds. Map: left alone.
- Benchmarks: the 0.3.0 sweep, 0 missed of 361 induced failures. Map: left alone.

### Fixed

- A recording build hashes untracked and ignored files once, not once per test task. Map: left alone.
- A changed zip behind a launch script, an edit in a nested submodule and a `-D` in a JVM argument
  file run the tests they reach. Map: left alone; a task given a `-D` that way runs everything once.

## [0.2.0] - 2026-10-13

**Your map:** discarded; the first full run of each task rebuilds it.

### Added

- `-Pyoriwake.fullRun`, or a `yoriwake: full` line in a commit message, makes a selecting run run
  everything and record. Map: left alone.
- `yoriwake { fullRunBranches.add("main") }`: a selecting run on a listed branch runs everything and
  records, so CI can pass `-Pyoriwake.select` on every branch. Map: left alone.
- `-Pyoriwake.observe` runs every test and reports in `observation.json` what selection would have
  left out. Map: left alone.
- `-Pyoriwake.complement` runs only the tests a selecting run at the same commit left out, from the
  `selection.tsv` such a run now leaves. Map: left alone; a new file beside it.

### Changed

- A changed file nothing names (a README, a CI workflow, another module's resource) forces a full
  run unless `notReadByTests` lists it; IDE state is no change. Map: left alone.
- A run forced by an untracked file in the source tree names the file and where it came from, on
  the console and in `explain.json`. Map: left alone.
- A JUnit 4 or TestNG task off the JUnit Platform says on a selecting run that it runs every test.
  Map: left alone.
- A test that passed and failed in one capture, as a retried test can, is recorded `FLAKY` and keeps
  running. Map: left alone; a 0.1.0 audit counts `FLAKY` lines as malformed.
- The reference's GitHub workflow only records; pull requests select through yoriwake-action, which
  passes a trusted-map list. Map: left alone.

### Fixed

- A changed git submodule is in the change set even when its `ignore` setting hides it. Map: left alone.
- The audit's remedy for Kotlin classes with no SMAP no longer suggests dropping
  `-Xno-source-debug-extension`, which does not remove it. Map: left alone.
- A JUnit Platform task whose build script sets a test filter selects; its left-out tests leave the
  map. Map: such a task's is dated by its next full run; others left alone.
- Tests named with `--tests` all run on a selecting run, declined as `tests-named`. Map: left alone.
- Tests an IDE runs through Gradle all run on a selecting run, declined as `tests-named`, and no
  longer date the map under the configuration cache. Map: left alone.
- The test task's JaCoCo file holds what an instrumented run executed, so its report no longer reads
  near zero. Map: left alone.
- A generated file on the test classpath that changed since the capture runs everything, named.
  Map: repaired on the next build.
- A test task with Develocity Test Distribution or Predictive Test Selection enabled is declined,
  its map left as it was. Map: left alone.
- With `-Pyoriwake.trustedMaps=<file>`, a map narrows only when the file lists its digest. Map:
  left alone; gains `map-digest`.
- A filtered, fail-fast or interrupted run no longer updates the map, so a later revert cannot skip
  a test. Map: discarded; rebuilt by the first full run of each task.
- An edited test class JaCoCo could not instrument runs every test of it the map knows. Map: left
  alone.
- Native loads, class definitions and foreign calls by your own code on the boot class path are
  recorded. Map: discarded, with the same rebuild.
- An always-run pattern naming a class pins its nested-class tests too, and patterns now pin vintage
  tests, Spock features and test factories. Map: left alone.
- A class definition or foreign call made through an interface proxy that JDK code calls is
  recorded. Map: discarded, with the same rebuild.
- A class file your code reads while a class loader defines a class (a `getPermissions` override,
  say) dates the test by that class. Map: discarded, with the same rebuild.
- A complement run whose build generated a classpath file differently runs every test. Map: left
  alone.
- A class a test reads out of a zip, war, aar or nested jar with its own zip code selects it. Map:
  left alone; recorded from its next capture.
- An edited test class nothing names also runs every test after its own first one, and every test
  in its JVM when your code ran during discovery. Map: discarded, with the same rebuild.
- A classpath file the test task's own `doFirst` writes, or a jar only a manifest `Class-Path`
  names, is compared too, on selecting and complement runs. Map: left alone (one with such a jar
  forces once).

## [0.1.0] - 2026-10-04

First release. **Your map:** none exists yet; the first full run records one.

### Added

- Gradle plugin `io.github.zeuspizza.yoriwake`: records per-test coverage with JaCoCo and a Java
  agent, and with `-Pyoriwake.select` runs only the tests a change can reach. Selection works on the
  JUnit Platform (JUnit 5, JUnit 4 through the vintage engine, Spock 2); Kotest 5 specs always run,
  and plain JUnit 4 and TestNG are recorded but run in full.
- Java and Android modules, and Kotlin Multiplatform JVM targets (unverified)
  ([supported hosts](docs/reference.md#supported-hosts)); Gradle 8.14 and 9.x, a Gradle daemon on
  JDK 21+, test JVMs on JDK 11+.
- Runs everything whenever it cannot prove a narrower run is safe, and says why. The rules are in
  [the reference](docs/reference.md#when-it-refuses-to-select); the limits are in
  [what is not supported](docs/reference.md#what-is-not-supported).
- `yoriwakeAudit<Task>` and `yoriwakeExplain<Task>`, which run no tests; per-test decision records
  in `decisions.tsv`; `audit.json` and `explain.json`.
- Pinning with `@Tag("yoriwake-always-run")`, `yoriwake { alwaysRun }` and `-Pyoriwake.alwaysRun`.
- `-Pyoriwake.isolatedCapture`, which records the map with a fresh test JVM per test class.

[Unreleased]: https://github.com/zeuspizza/yoriwake/compare/v0.14.0...HEAD
[0.14.0]: https://github.com/zeuspizza/yoriwake/compare/v0.13.0...v0.14.0
[0.13.0]: https://github.com/zeuspizza/yoriwake/compare/v0.12.0...v0.13.0
[0.12.0]: https://github.com/zeuspizza/yoriwake/compare/v0.11.0...v0.12.0
[0.11.0]: https://github.com/zeuspizza/yoriwake/compare/v0.10.0...v0.11.0
[0.10.0]: https://github.com/zeuspizza/yoriwake/compare/v0.9.0...v0.10.0
[0.9.0]: https://github.com/zeuspizza/yoriwake/compare/v0.8.0...v0.9.0
[0.8.0]: https://github.com/zeuspizza/yoriwake/compare/v0.7.0...v0.8.0
[0.7.0]: https://github.com/zeuspizza/yoriwake/compare/v0.6.0...v0.7.0
[0.6.0]: https://github.com/zeuspizza/yoriwake/compare/v0.5.0...v0.6.0
[0.5.0]: https://github.com/zeuspizza/yoriwake/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/zeuspizza/yoriwake/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/zeuspizza/yoriwake/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/zeuspizza/yoriwake/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/zeuspizza/yoriwake/releases/tag/v0.1.0
