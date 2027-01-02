# The plugin–agent contract

yoriwake is two programs. The plugin runs in the Gradle daemon, or as the Maven build extension in
Maven's own JVM; the agent runs inside every test JVM, shipped inside the plugin jar. They talk only
through JVM system properties and files in the map directory. This page lists every name they share.
It is for anyone reading a map with their own tooling or changing either side.

The names are defined once, in
[`AgentContract`](../agent/src/main/java/io/github/zeuspizza/yoriwake/agent/contract/AgentContract.java).
The plugin compiles against it, so the two sides cannot drift. A test checks every table of
constants below against that class, so this page cannot drift from it either. Names and
tokens not listed here are internal and can change in any release.

## System properties

All set by the plugin on the test task and read by the agent in the test JVM. Under Maven the test
JVM gets only `yoriwake.host` and `yoriwake.run.file` as system properties, and every other one
below from `RUN_FILE`. List values are comma-separated. The fifteen list-valued `yoriwake.change.*`
properties below and `yoriwake.change.baseFlag` are not passed as system properties: a change set
can name more paths than a command line carries, so the plugin writes them to `CHANGE_SET_FILE` and
sets `yoriwake.change.file`. The agent reads them from there, and a file it cannot read whole
refuses the run as `change-set-unreadable`.

| Constant | Property | Direction | Meaning |
|---|---|---|---|
| `MAP_DIR_PROPERTY` | `yoriwake.map.dir` | plugin → agent | The map directory to read |
| `RECORDS_DIR_PROPERTY` | `yoriwake.internal.capture.outputDir` | plugin → agent | Where to write raw records. Capture is off when unset or empty |
| `CAPTURE_ROOT_PROPERTY` | `yoriwake.internal.capture.root` | plugin → agent | The root project's directory. A capturing JVM records the non-class files it reads beneath it |
| `LOADED_DIR_PROPERTY` | `yoriwake.loaded.out` | plugin → agent | Where to write loaded-class lists. On Gradle, set on every run unless `-Pyoriwake.internal.loaded=false` or `loadedClassesStrict`, and blank on a run declined under Develocity; on Maven, in the run file, on every wired run unless `-Dyoriwake.internal.loaded=false` or `loadedClassesStrict`, and blank on a declined run |
| `JUNIT4_HOOK_PROPERTY` | `yoriwake.junit4.hook` | plugin → agent | `true` on a plain JUnit 4 (`useJUnit()`) task, or on Maven an execution on Surefire's JUnit 4 providers: capture through JUnit 4's `RunNotifier` |
| `SELECT_PROPERTY` | `yoriwake.select` | plugin → agent | `true` to narrow; anything else runs everything |
| `MODE_PROPERTY` | `yoriwake.mode` | plugin → agent | `optimistic` on a selecting run in optimistic mode, which drops the `shares-jvm-changed-class` and `shares-jvm-changed-bytes` windows; set only then. Absent or anything else is the safe rule |
| `FAIL_FAST_ORDER_PROPERTY` | `yoriwake.failFastOrder` | plugin → agent | `true` on a selecting run with `failFastOrder`: a test JVM that narrows and records nothing puts its JUnit Jupiter tests in [fail-fast order](reference.md#fail-fast-order). It changes no verdict |
| `OBSERVE_PROPERTY` | `yoriwake.observe` | plugin → agent | `true` on an observing run: every test runs, and each row's selecting verdict is recorded as an observation line. Set beside `yoriwake.select`, which still decides that verdict |
| `CLASS_GRANULARITY_PROPERTY` | `yoriwake.select.classGranularity` | plugin → agent | `true` rounds a selection up to whole classes |
| `NARROW_PLAIN_RUNNERS_PROPERTY` | `yoriwake.plainRunners.narrow` | plugin → agent | The framework outside the JUnit Platform whose test classes a selecting run may leave out whole; an observing run records what it would leave out. Unset, its tests all run |
| `NARROW_PLAIN_JUNIT4` | `junit4` | plugin → agent | `yoriwake.plainRunners.narrow`'s value for plain JUnit 4 |
| `NATIVE_REVIEWED_STRICT_PROPERTY` | `yoriwake.native.reviewedStrict` | plugin → agent | `true` when every native library load counts as unreviewed, the reviewed list not consulted. Unset, the list applies |
| `NESTED_LAUNCHER_STRICT_PROPERTY` | `yoriwake.launcher.nestedStrict` | plugin → agent | `true` when a launcher started while the outer one discovers tests is not filtered, and a run whose JUnit Platform listener is switched off runs every test (`listeners-deactivated`). Unset, neither is told apart |
| `ATTRIBUTE_READS_STRICT_PROPERTY` | `yoriwake.attribute.readsStrict` | plugin → agent | `true` when a query of a file's size, time, type, access or existence by anything but the JDK or the agent counts as a read of the file: a `read` of a class or source file, a `resource` of any other beneath the root project, there or not. A directory or an archive queried is none. Unset, no such query is hooked |
| `JDK_INTERNALS_STRICT_PROPERTY` | `yoriwake.jdk.internalsStrict` | plugin → agent | `true` when a `jdk-internals` touch also touches every class (an `all` beside it). Unset, it is evidence alone |
| `CHANGED_CLASSES_PROPERTY` | `yoriwake.change.classes` | plugin → agent | Changed classes |
| `UNMAPPABLE_PATHS_PROPERTY` | `yoriwake.change.unmappable` | plugin → agent | Changed paths no class was derived from; any one forces |
| `CHANGED_PATHS_PROPERTY` | `yoriwake.change.paths` | plugin → agent | Every changed path, before any is dropped, comma-separated with `%` and `,` written `%25` and `%2C`; matched only against tests' `yoriwake-depends-on:` tags and scoped `dependsOn` entries |
| `DEPENDS_ON_TESTS_PROPERTY` | `yoriwake.dependsOn.tests` | build → agent | The `dependsOn` entries scoped to tests, comma-separated, each its patterns (`;`-separated), `=` and its root-relative glob, `%` and `,` escaped as in `yoriwake.change.paths`; a changed path a glob matches selects the tests its patterns name |
| `PROJECT_DIR_PROPERTY` | `yoriwake.project.dir` | plugin → agent | The test task's project directory relative to the root project, against which a tag's glob resolves |
| `ACCOUNTED_PROPERTY` | `yoriwake.change.accountedFor` | plugin → agent | `true` when every changed path was accounted for, so an empty change set means "nothing changed" |
| `ABSENCE_PROVABLE_PROPERTY` | `yoriwake.change.absenceProvable` | plugin → agent | Changed classes whose absence from the map proves them untested |
| `ABSENCE_REFUSED_PROPERTY` | `yoriwake.change.absenceRefused` | plugin → agent | For each changed class the plugin could not prove that of, `<class>=<check>`: the check that refused it first, an uncovered-check [token](#published-tokens). It names the cause of a full run and changes no decision; unset when no class was refused. A class whose source file has a comma in its name reads `not-judged`, as commas join these lists |
| `OWN_TEST_CLASSES_PROPERTY` | `yoriwake.change.ownTestClasses` | plugin → agent | Changed classes that are this task's own tests, and test classes of it whose bytes alone moved (see `yoriwake.change.bytes`) |
| `EXEMPT_TEST_CLASSES_PROPERTY` | `yoriwake.change.exemptTestClasses` | plugin → agent | Of those, the ones that declare a test and that no other compiled class or resource names. Their loading at discovery opens no window; see [First touches](#first-touches) |
| `CHANGED_BYTES_PROPERTY` | `yoriwake.change.bytes` | plugin → agent | Classes whose compiled bytes changed with no changed source behind them. Tests that recorded one run; one no test recorded forces, unless it is one of `yoriwake.change.ownTestClasses` or `yoriwake.change.metadataAbsenceProvable` |
| `METADATA_UNCHANGED_PROPERTY` | `yoriwake.change.metadataUnchanged` | plugin → agent | Changed classes, and classes of `yoriwake.change.bytes`, whose metadata digest (header, annotations, method signatures) is the capture's. A metadata read of one dates nothing, unless it is a changed class no test recorded |
| `METADATA_ABSENCE_PROVABLE_PROPERTY` | `yoriwake.change.metadataAbsenceProvable` | plugin → agent | Of those, classes of `yoriwake.change.bytes` whose absence the plugin proved but for the class-level annotation. One no test recorded does not force when the loaded-class union speaks for it and lacks it and nothing but a metadata read touched it; ignored in a JVM with `spring.aot.enabled` set |
| `MOVED_FILES_PROPERTY` | `yoriwake.change.movedFiles` | plugin → agent | Build-produced non-class files on the classpath whose content differs from the capture's, and the build files a dependency bump accepted, by their `resource-touch.tsv` path, comma-separated, untrimmed, with `%` and `,` written `%25` and `%2C`. Each runs the tests from its first read on in every JVM that read it; a JVM whose reads were not recorded runs whole. One that ends in a `/` is a directory that answers otherwise since a class or a class source came, went or moved, by its `listing-touch.tsv` path, and one that ends in `!/` such an archive: each runs the tests from its first listing on in every JVM that listed it, and whole a JVM whose listings were not recorded. `*/` is a directory outside the root project, whose listings no JVM records. One that starts with a `/` is the name of such a class's class file or source file, and runs the tests from the first `name` row of that file on |
| `CHANGED_JARS_PROPERTY` | `yoriwake.change.jars` | plugin → agent | When a changed build file was accepted, by its effect or with `narrowDependencies` by its text, the library modules it moved or removed, by identity (`group:name`, then `:classifier` and `@extension` when not a plain jar), escaped as `MOVED_FILES_PROPERTY`'s. Each runs the tests from their JVM's first touch of its jar on (`jar-touch.tsv`) |
| `LINES_ONLY_PROPERTY` | `yoriwake.change.linesOnly` | plugin → agent | With `narrowLineOnlyChanges`, the changed classes whose compiled form moved in line information only, comma-separated: class prefixes, matched as `yoriwake.change.classes`' are. While the map records debug touches, each forces nothing and runs the tests from their JVM's first debug touch of it on (`debug-touch.tsv`), and in a JVM whose stack traces were not recorded, what a changed class runs there; a map without them judges each as a changed class. Set only with the flag on, empty when nothing was line-only; the agent copies the count into `decisions.tsv` as the `lines-only` note |
| `MISS_DIRECTORIES_PROPERTY` | `yoriwake.change.missDirs` | plugin → agent | With it, the directories (`a/b/`, `/` for a jar's root) whose entry names a bumped module changed, escaped alike. Each runs the tests from their JVM's first lookup of an absent name in it on (`miss-touch.tsv`) |
| `INNER_DIRECTORIES_PROPERTY` | `yoriwake.internal.capture.innerDirectories` | plugin → agent | Only under `aliasReadsStrict`: a file of the project's directories a read through another name of theirs is placed under, one absolute path per line, written before a capturing run's test JVM starts and removed by the decode. One that cannot be read leaves the JVM's reads unknown |
| `JAR_MODULES_PROPERTY` | `yoriwake.jars.modules` | plugin → agent | A file of the library module jars on the test JVM's classpath, `path \t identity` per row, written before a capturing run's test JVM starts. The agent records which it reaches and the absent names looked up in them |
| `IGNORED_PATHS_PROPERTY` | `yoriwake.change.ignored` | plugin → agent | Changed paths `pathIgnore` took out of the change set, comma-separated, each as `<path>` tab `<entry>` with `%` and `,` written `%25` and `%2C`; a default entry is written `default:<entry>`. Each runs the tests from its first read on in every JVM whose reads the map recorded; the agent copies the count into `decisions.tsv` as the `paths-ignored` note |
| `IGNORES_CASE_PROPERTY` | `yoriwake.change.ignoresCase` | plugin → agent | `true`, in the change-set file, when the file system the project lies on ignores letter case. A changed path or class is then the one a test JVM read, asked for in vain or listed under another letter case, an archive's entries aside. Unset, names are compared as written |
| `BASE_FLAG_PROPERTY` | `yoriwake.change.baseFlag` | plugin → agent | The base flag as the build's command line spells it (`-Dyoriwake.base` on Maven), in the change-set file, for the advice an empty change set gives. Unset, it is `-Pyoriwake.base` |
| `CHANGE_SOURCES_PROPERTY` | `yoriwake.change.sources` | plugin | In the change-set file, for the decode's [`last-run.json`](#the-run-journals) alone: each changed file that counts for the task, from the repository's top level, comma-separated. `<path>` tab `<class>` for each class of the change set it gave, `<path>` tab for one no test can be linked to, both with `%` and `,` written `%25` and `%2C`. No input of the decision |
| `CHANGE_LISTS_EMPTIED_PROPERTY` | `yoriwake.change.listsEmptied` | plugin | In the change-set file, for the decode alone: `true` when the run was refused while its change set was made, or runs everything over another change, so its lists leave out something that may link a test |
| `BUILD_PROPERTY` | `yoriwake.internal.build` | plugin → agent | The build process that started the test JVM. Its [journal](#the-run-journals) repeats it, so two builds sharing a map directory never read each other's |
| `UNION_FILTER_PROPERTY` | `yoriwake.change.unionFilter` | plugin → agent | The digest of the build script's own test filter on a selecting run under one, or `unvetted`, which no recording writes, under `loadedClassesStrict`; unset otherwise. The loaded-class union is trusted only when `loaded-provenance` names the same filter |
| `CHANGE_SET_FILE_PROPERTY` | `yoriwake.change.file` | plugin → agent | The file holding the list-valued change-set properties. Set means that file alone answers for them |
| `HOST_PROPERTY` | `yoriwake.host` | plugin → agent | Which build forked the test JVM: `maven`, or Gradle when absent. Read once when the agent starts |
| `HOST_MAVEN` | `maven` | plugin → agent | The value of `yoriwake.host` under Maven |
| `CHANGE_SET_MAP_PROPERTY` | `yoriwake.change.map` | plugin → agent | On a selecting run, the map the change set was computed for: its `capture-commit`, `schema-version` and `map-digest`, joined by commas, each `-` when absent. Also in the change-set file, for the decode. A test JVM that reads another map refuses as `change-set-stale` |
| `RUN_FILE_PROPERTY` | `yoriwake.run.file` | plugin → agent | Under Maven, the file holding every contract property; one that cannot be read whole refuses the run as `change-set-unreadable` |
| `REFUSED_PROPERTY` | `yoriwake.refused` | plugin → agent | Why the plugin refused to select, as prose. Present means run everything, whatever `yoriwake.select` says |
| `REFUSED_KIND_PROPERTY` | `yoriwake.refused.kind` | plugin → agent | Which refusal, as a token |
| `DECLINES_PROPERTY` | `yoriwake.declines` | plugin → agent | Every decline that held, as refusal tokens, comma-separated: `full-run-requested`, `full-run-branch`, `full-run-commit`, `full-run-scheduled`, `tests-named`, `decline-undetermined` |
| `PARALLELISM_OVERRIDE_PROPERTY` | `yoriwake.parallelism.override` | plugin → agent | The plugin asked for tests one at a time; capture waits for the test JVM to confirm it |
| `PARALLELISM_PROPERTY` | `yoriwake.parallelism` | plugin → agent | How the run treats in-JVM parallelism, one of the `PARALLELISM_` values; unset otherwise |
| `FINGERPRINT_IGNORED_PROPERTY` | `yoriwake.fingerprint.ignored` | plugin → agent | The system properties left out of a selecting run's environment comparison, by `systemPropertyIgnore` or, on Maven, as Surefire's own failure and report switches, comma-separated. Set only when it left one out; the agent copies it into `decisions.tsv` as the `fingerprint-ignored` note |
| `RUN_TOKEN_PROPERTY` | `yoriwake.run.token` | plugin → agent | A fresh value per selecting run of the task. Each decision record notes it, so the plugin merges only this run's |
| `ATTESTATION_DIR_PROPERTY` | `yoriwake.internal.attestationDir` | plugin → agent | On a run the plugin expects to run no test, the directory where each test JVM says, in a file named after its worker, what its selection was handed, whether anything started and whether a changed path was asked for. The plugin keeps the result for another change only when every one shows that nothing did |
| `TALLY_BY_DECODE_PROPERTY` | `yoriwake.tally.decode` | plugin → agent | `true` when the build prints the task's `of N tests discovered` line and its always-run lines, from every test JVM's notes. The test JVM then prints none of its own |
| `NATIVE_TEST_IDS_PROPERTY` | `yoriwake.internal.nativeTestIds` | plugin → agent | `true` on a selecting or complement run of a build with GraalVM's native plugin: each test JVM lists the tests it leaves out beside the ids JUnit lists of those that ran, as `<prefix>-yoriwake-<jvm>-<writer>.txt`. Unset, it lists nothing |
| `REPORT_DESELECTED_PROPERTY` | `yoriwake.internal.reportDeselected` | plugin → agent | `true` on a selecting run under `reportDeselected`: each decision record also names the tests it leaves out, in [`#~` lines](#names-of-left-out-tests). Unset, the record is as without it |
| `ALWAYS_RUN_PROPERTY` | `yoriwake.alwaysRun` | plugin → agent | Test-name globs, and `@` with an annotation's full name, whose tests are never skipped |
| `CHANGE_SET_UNREADABLE_KIND` | `change-set-unreadable` | plugin, agent | The refusal token of a run whose change-set file could not be written or read |
| `CHANGE_SET_STALE_KIND` | `change-set-stale` | plugin, agent | The refusal token of a run whose working tree or map changed after its change set was computed. The agent raises it when its test JVM reads another map |
| `COMPLEMENT_RECORD_PROPERTY` | `yoriwake.complement.record` | plugin → agent | On a complement run whose selection record's stamp matched: the path of its copy, `complement.record-<machine>-<pid>`. The agent leaves out each test it lists as ran, unless the record's `jvm.` notes differ from this JVM |
| `LISTENERS_DEACTIVATED_KIND` | `listeners-deactivated` | plugin, agent | The refusal token of a selecting or complement run under `nestedLauncherStrict` whose build switches yoriwake's JUnit Platform listener off, or whose Platform loaded no discovery listener. The agent writes it as `refusal-kind`; explain tells the first from the configuration |
| `COMPLEMENT_RECORD_MISMATCH_KIND` | `complement-record-mismatch` | plugin, agent | The refusal token of a complement run whose selection record does not match it. The agent writes it as `refusal-kind` when the record's test JVM is not this one |
| `TEST_JVM_UNSUPPORTED_KIND` | `test-jvm-unsupported` | plugin, agent | The token of a test JVM newer than the agent's ASM reads: the plugin's refusal kind when its launcher says so, the agent's full-run kind when only the test JVM can tell |
| `AGENT_ASM_CEILING_PROPERTY` | `yoriwake.internal.agentAsmCeiling` | plugin → agent | For tests only: a class-file major version below the agent's ASM ceiling to judge the test JVM against instead. Never raises it; the plugin honours it when the task sets it |

The agent also reads Gradle's `org.gradle.test.worker` to name its worker directory, and uses a few
`yoriwake.internal.capture.*` and `yoriwake.junit4.*` properties inside one JVM. Those are not part
of the contract.

## The map directory

One per test task, at `<project cache dir>/yoriwake/<task path>-<hash>/`: usually
`.gradle/yoriwake/…`, which survives `clean`. In a linked git worktree whose project cache dir lies
outside it, at `<project cache dir>/yoriwake-worktrees/<hash>/yoriwake/…`. Under Maven, one per Surefire or Failsafe execution,
at `<reactor root>/.yoriwake/yoriwake/<execution key>-<hash>/`, the key being
`<groupId>:<artifactId>:<plugin artifactId>:<execution id>` with each `:` written `-`. Plain text,
UTF-8, one entry per line unless stated.

Beside the directory that holds the maps, `yoriwake-runs/<the same name>/` keeps a file per run for the
[savings report](reference.md#what-selection-left-out). Its format is the plugin's own and may change with
any version; `savings/<task>.json` is what to read.

| Constant | Name | Written by | Read by | Format |
|---|---|---|---|---|
| `MAP_ROOT_DIR` | `yoriwake` | plugin | plugin | The directory under the project cache dir holding every task's map |
| `COVERAGE_FILE` | `coverage.tsv` | plugin | agent | `outcome \t durationNanos \t class,class \t record-id` |
| `MAP_SCHEMA_VERSION_FILE` | `schema-version` | plugin | agent, plugin | The map version, one integer. Written last |
| `MAP_DIGEST_FILE` | `map-digest` | plugin | callers | `sha256 <hex>`: the SHA-256 of the map's files, `line-coverage.tsv` and `test-probes.gz` among them where there are any, rewritten after every decode that writes them. A content hash for a caller to list; the plugin compares the recomputed digest with `-Pyoriwake.trustedMaps`, never with this file |
| `CAPTURE_COMMIT_FILE` | `capture-commit` | plugin | plugin, callers | The full hash of the commit the map was last captured at. Absent means unknown, never current. [yoriwake-action](https://github.com/zeuspizza/yoriwake-action) reads it to check that each restored map was captured on the pull request's base branch |
| `SCOPE_FILE` | `scope` | plugin | agent | One package prefix per line |
| `EFFECTIVE_SCOPE_FILE` | `effective-scope` | plugin | agent | The scope JaCoCo instrumented under, compared as opaque text |
| `LOADED_FILE` | `loaded.txt` | plugin | agent | One loaded class name per line |
| `LOADED_PROVENANCE_FILE` | `loaded-provenance` | plugin | agent | `full`, or `full filtered <digest>` for a union recorded under the build script's own test filter; anything else is not trusted |
| `LOADED_SCOPE_FILE` | `loaded-scope` | plugin | agent | The filter `loaded.txt` was recorded under |
| `POSITIONS_FILE` | `positions.tsv` | plugin | agent | `jvm \t sequence \t test-id`: where each test record ran. A test can appear more than once |
| `FIRST_TOUCH_FILE` | `first-touch.tsv` | plugin | agent | `jvm \t sequence \t class`: the first record at or before which that JVM loaded the class, executed it, or read its class or source file |
| `NAMED_TOUCH_FILE` | `named-touch.tsv` | plugin | agent | The same, counting only a lookup by name or a read after the plan started, and an execution in another class's window. What an exempt test class is dated by |
| `METADATA_FIRST_TOUCH_FILE` | `metadata-first-touch.tsv` | plugin | agent | `jvm \t sequence \t class`: each `first-touch.tsv` row a metadata read dated, with the sequence of the JVM's first other touch of the class, or `-` for none. A class whose metadata digest did not change is dated by it instead. Absent in an older map: every touch row then stands |
| `METADATA_NAMED_TOUCH_FILE` | `metadata-named-touch.tsv` | plugin | agent | The same for `named-touch.tsv` |
| `RESOURCE_TOUCH_FILE` | `resource-touch.tsv` | plugin | agent | `jvm \t sequence \t kind \t path`: the first record at or before which that JVM read the non-class file at `path`, relative to the root project as the classpath-file digests name it (a jar entry as `<jar>!/<entry>`, a whole archive by its own path). Kind `read` is a read by anything but the JDK's class loader, `loader` one by it; `*` as the path is every file. A JVM whose reads were recorded has a `recorded` row with sequence `0`, its path `sources` when the source files the JVM opened are among its reads (empty in a map recorded before they were); one without reads every file from its first record |
| `JAR_TOUCH_FILE` | `jar-touch.tsv` | plugin | agent | `jvm \t sequence \t module`: the first record at or before which that JVM reached the jar of the library module (a class defined from it, an entry found in it or read, the file opened by other zip code), by identity; `*` is every jar. A JVM whose touches were recorded has a `#recorded` row with sequence `0`; one without reached every jar from its first record |
| `MISS_TOUCH_FILE` | `miss-touch.tsv` | plugin | agent | `jvm \t sequence \t directory`: the first record at or before which that JVM looked up, in a library module jar, a name in that directory no jar held; rows as `jar-touch.tsv`'s. A class name some jar or definition answered in the same record window is no miss; a resource name always is |
| `LISTING_TOUCH_FILE` | `listing-touch.tsv` | plugin | plugin, agent | `jvm \t sequence \t kind \t value`: the first record at or before which that JVM could have come across a class file it held no reference to. Kind `directory` is a directory it listed, existing or not, relative to the root project (`.` is the root); `archive` an archive whose entries it listed or counted, or that other zip code opened, relative to the root or absolute outside it, library jars from outside the build left out; `name` a class or source file in scope it asked for as a resource, found or not. `*` is every one of its kind. A JVM whose listings were recorded has a `recorded` row with sequence `0` and no value; what one without it listed is unknown. A class the capture did not hold forces unless nothing here could have found it, or, in the task's own test output, runs the tests from each JVM's first listing that could show it (`MOVED_FILES_PROPERTY`); see [a new class](reference.md#a-new-class) |
| `LISTING_DIRECTORY` | `directory` | plugin | plugin, agent | A `listing-touch.tsv` kind: a directory was listed |
| `LISTING_ARCHIVE` | `archive` | plugin | plugin, agent | A `listing-touch.tsv` kind: an archive's entries were listed |
| `LISTING_NAME` | `name` | plugin | plugin, agent | A `listing-touch.tsv` kind: a class or source file was asked for as a resource |
| `LISTINGS_RECORDED` | `recorded` | plugin | plugin, agent | A `listing-touch.tsv` kind: the JVM's listings were recorded |
| `JARS_RECORDED` | `#recorded` | plugin | agent | The value of a `jar-touch.tsv` or `miss-touch.tsv` row whose JVM's touches were recorded |
| `DEBUG_TOUCH_FILE` | `debug-touch.tsv` | plugin | agent | `jvm \t sequence \t class`: the first record at or before which that JVM could have seen the class's line numbers or text: it built or was handed a stack trace element naming it, or read its class or source file; before the plan started, at sequence `0`. `*` is every class (a stack hook this JDK lacks, a native agent, a child process, unobserved native code, an observation that did not end). A JVM whose stack traces were recorded has a `#recorded` row with sequence `0`; one without is judged as if the file said nothing about it. The first line, `#stamp \t commit \t jvms`, names the capture commit and a digest of `positions.tsv`'s JVM ids; a file whose stamp no longer matches the map reads as absent |
| `DEBUG_RECORDED` | `#recorded` | plugin | agent | The value of a `debug-touch.tsv` row whose JVM's stack traces were recorded |
| `DEBUG_TOUCH_STAMP` | `#stamp` | plugin | plugin, agent | Starts `debug-touch.tsv`'s first line, and `line-digests`' |
| `JVM_MODE_FILE` | `jvm-mode.tsv` | plugin | plugin, people, tools | `jvm \t mode`: how that JVM was recorded, `isolated` or `shared` (see [Recording modes](#recording-modes)) |
| `ENVIRONMENT_FILE` | `environment.tsv` | plugin | plugin, people, tools | `jvm \t fingerprint-id`: the environment that JVM was recorded in. A JVM that ran a test and has no row makes a selecting run run everything, as `environment-unrecorded` |
| `ENVIRONMENT_FINGERPRINTS_FILE` | `environment-fingerprints.tsv` | plugin | plugin, people, tools | `fingerprint-id \t component \t value`, one block per environment: `jdk.version`, `jdk.vendor` (or `jdk.executable`, or `jdk.unavailable`), `os.name` and `os.arch` in plain text, and under Maven `maven.user-properties`, the plain marker `compared` (the user properties themselves are `sys:<name>` rows); `sys:<name>` and `env:<name>` as salted SHA-256 digests of their values, never the values, or for a [secret](reference.md#secrets-in-a-map) as `hmac:<key id>:<digest>`, or `set`, `empty` or `unset`; under the settings that [close a gap](reference.md#closing-the-known-gaps), `tz.zone` and `locale` in plain text, `jvm:arguments` as the values above, the plain markers `environment-reads` and `dofirst-environment` (`compared`), and for each component the test task's own `doFirst` actions changed, its value after them under `dofirst:<component>` (`removed`, or `not-known` for one the recording set itself); from every recording in a git clone, `place.zone`, `place.locale`, `place.os.version`, `place.user.name` and `place.user.home`, what the test JVMs took from the machine and its user, as `clone:<HMAC-SHA256>` under a secret in the clone's git directory that no map holds (for a listed name `hmac:<key id>:<digest>` or `set`; no `place.zone` or `place.locale` where the build sets it), compared only before the map is copied into [another worktree](reference.md#several-worktrees-of-one-clone); with a key or `secretNames`, `protection`, a digest of which key and names the record was made with, compared by nothing; and, only from a recording under that setting, `strict.<setting>` in plain text: what it found in how the test JVM starts (`none`, the Java agents' jar names, or `wrapped actions`; always `none` for a setting that records more, which the map then holds), and `strict.reviewedAgents` the jar names of the [reviewed agents](reference.md#reviewed-java-agents) it started with. See [the environment fingerprint](reference.md#the-environment-fingerprint) |
| `DECISIONS_FILE` | `decisions.tsv` | agent, then plugin | people, tools | `test \t verdict \t reason` rows after `#!key \t value` notes, then `#+` rule lines and `#>` reached-by lines (see [Decision rules](#decision-rules)). Each writer replaces it. The decode then writes it from every part, once the tests have run. See [A merged decision record](#a-merged-decision-record) |
| `DECISIONS_PART_SUFFIX` | `.part` | agent | people, tools | Ends `decisions.tsv.<pid>-<start>-<writer>.part`, one per writer, same format |
| `OBSERVATION_FILE` | `observation.json` | plugin | people, tools | After an observing run: the failing tests selection would have left out, and the recorded time of the tests it would have skipped. See [Observing before you select](reference.md#observing-before-you-select) |
| `SELECTION_FILE` | `selection.tsv` | plugin | plugin, agent | After a selecting run that narrowed, at a clean tree: the tests that ran to an outcome, stamped. Removed after any other selecting run. See [The selection record](#the-selection-record) |
| `COMPLEMENT_RECORD_FILE` | `complement.record` | plugin | agent | The start of the name: each build process writes its own `complement.record-<machine>-<pid>`, named like the change set. A complement run's copy of the selection record it validated. Removed by its decode |
| `CHANGE_SET_FILE` | `change-set` | plugin | agent | The start of the name: each build process writes its own `change-set-<machine>-<pid>`, so two builds at once never read each other's. The list-valued change-set properties of its last selecting run, in `java.util.Properties` format, ending with `CHANGE_SET_END` |
| `CHANGE_SET_END` | `#end` | plugin | agent | The last line of a whole `change-set`. Without it the file is refused |
| `RAW_DIR` | `raw` | agent | plugin, agent | Raw records, one directory per worker. Cleared before every run |
| `LAST_RUN_FILE` | `last-run.json` | plugin | people, tools | In `raw/`: what each failing test of the last executed run did, and what of its link to the change could not be judged. See [After a run with failing tests](reference.md#after-a-run-with-failing-tests) |
| `RUN_FILE` | `run.properties` | plugin (Maven) | agent | Each Maven process writes its own, `run-<machine>-<pid>.properties`. Every contract property for the execution's test JVMs, `java.util.Properties` form, ending with `RUN_FILE_END` |
| `RUN_FILE_END` | `#end` | plugin (Maven) | agent | The run file's last line |

The plugin keeps other files here for its own use. They are not part of the contract.

The bundled jar's `lookup` and its MCP tool `yoriwake_tests_for`
([For coding agents](../llms.txt)) read `schema-version`, `capture-commit`, `scope`, `loaded.txt`,
`first-touch.tsv` and `coverage.tsv` directly, and write nothing. A map whose `schema-version` is
missing or of another version, or whose files were replaced meanwhile, is named and not used.

Its `done-check` has a build leave each test task's answer in a directory of its own, named by the
property `yoriwake.internal.runAnswers` (`-P` on Gradle, `-D` on Maven): the task's `last-run.json`, or
an object with `ran: false` and `why`: `no-test-classes`, `skipped` (by the build itself),
`switched-off` (by a property of this run), `declined`, or `filtered` (declined, and narrowed for this
run). `by` holds the decline's token, or the property or filter, and `failuresIgnored` whether the build
ignored a declined task's failures as it ran. On Gradle `skipped.tsv` there lists each task Gradle
skipped, and `yoriwake.internal.doneCheck` has the test tasks yoriwake does not watch answer too, as
`declined` by `not-watched`. No map holds any of it.

Every field of `coverage.tsv`, `index.tsv` and `decisions.tsv` is escaped the same way: `\\`,
`\t`, `\r` and `\n` stand for a backslash, tab, carriage return and newline. A field without them
is written as it is.

### A worker's record directory

`raw/<worker dir>/`, one per test JVM.

| Constant | Name | Format |
|---|---|---|
| `WORKER_DIR_PREFIX` | `worker-` | Ends in the worker id: Gradle's, or under Maven `<pid>-<JVM start in epoch millis>` |
| `PLAN_DIR_SUFFIX` | `-p` | A JVM's second and later test plans record into `worker-<id>-p<n>`; the JVMs behind a run are its directory names without it. A touch is written once per JVM, so its directories are read together, in order |
| `INDEX_FILE` | `index.tsv` | `sequence \t durationNanos \t byteCount \t outcome \t record-id` |
| `EXEC_FILE_FORMAT` | `%06d.exec` | One JaCoCo execution-data blob per record, named by its sequence |
| `TOUCHES_FILE` | `touches.tsv` | `sequence \t kind \t value`: what the JVM loaded or read for the first time before the record with that sequence was taken. Ends with `#complete` when observation ended normally |
| `OVERHEAD_FILE` | `overhead.txt` | One line: what capture cost this JVM, and as `jvmMs=` how long the JVM had run, its start included |
| `ENV_READS_FILE` | `env-reads.tsv` | The environment variables the JVM read, one name per line, escaped as a field; never a value. Written when every read was observed. The decode writes the union of a capture's workers beside the map under the same name, only when every worker wrote one; `yoriwakeExplain<Task>` reads it and nothing selects by it |
| `PROPERTY_READS_FILE` | `property-reads.tsv` | The system properties the JVM's tests read through `System.getProperty`, `System.getProperties` (as `*`), `Integer.getInteger`, `Long.getLong` or `Boolean.getBoolean`, one name per line, escaped as a field; never a value. A read the JDK makes for itself through `System` is left out; one through the other three is kept. Written when every read was observed. The decode keeps `jvm \t name \t name …` beside the map under the same name, one row per JVM, the rows of the JVMs a partial capture keeps included; a JVM of the map without a row was not recorded. Nothing selects by it |
| `RAW_SCHEMA_VERSION_FILE` | `raw-schema-version` | The raw version, one integer. Written before the first record |
| `PARALLEL_UNCONFIRMED_FILE` | `parallel-unconfirmed` | Why the worker captured nothing: its tests may run concurrently. Any one leaves the map as it was |
| `PLAN_COMPLETE_FILE` | `plan-complete` | Empty. Written only when the worker's whole run ended normally |
| `OPEN_TESTS_FILE` | `open-tests` | The tests still open when the worker's run ended without finishing, one escaped id per line. Absent when none was |

### The run journals

`raw/outcomes/<pid>-<start>.journal`, one per test JVM on every run, recording or not. The agent
opens it as the JVM starts and writes one line per event as it happens, so a JVM that is killed
leaves what it did until then. Fields are tab-separated and escaped as above. It holds no assertion
message, stack or display name, any of which can hold a secret. Tests and
containers of the task's own test plans are in it, not those of a launcher or a JVM a test starts.
Plain JUnit 4 and TestNG say of a class only that it failed: its `start`, `failure` and `end` come
together. A run a test starts on another thread than its own is not told from the task's.

| Constant | Name | Format |
|---|---|---|
| `OUTCOMES_DIR` | `outcomes` | The directory, in `raw/` |
| `JOURNAL_SUFFIX` | `.journal` | Ends each journal's name |
| `JOURNAL_LOST_SUFFIX` | `.lost` | Follows the name of a journal, or of a list of failures, that could not be written to its end |
| `FAILURES_DIR` | `failures` | The start of the name of a directory beside the map: the test JVMs of each build process list what failed in its own `failures-<machine>-<pid>`, not in `raw/`, which another build of the same test task clears as it starts. The plugin deletes a build's own as its run starts and ends, and those of ended builds |
| `FAILURES_SUFFIX` | `.failures` | Ends the name of a file in it, `<pid>-<start>.failures` as the JVM's journal, one `<build> \t <id>` a line; a JVM in which nothing failed leaves none, or an empty one. A later test JVM of the run leaves out nothing it lists: a retry is handed a failed test without the others that made it run. Where the name ends in `.failures.lost`, a failure may be missing from the list, and a later test JVM leaves out no test at all |
| `JOURNAL_JVM` | `jvm` | `jvm \t <epoch ms> \t <build>`: the JVM started, for the build `yoriwake.internal.build` names. The first line |
| `JOURNAL_PLAN_START` | `plan-start` | A test plan started. A JVM may run several, one after the other. Off the JUnit Platform `plan-start \t <runner>`, as TestNG starts a run, and before JUnit 4's first test or failure, or as it ends a run that left every class out |
| `RUNNER_JUNIT4` | `junit4` | Plain JUnit 4 as a runner; its ids name it as their engine |
| `RUNNER_TESTNG` | `testng` | Plain TestNG, the same |
| `JOURNAL_DEPENDS_ON` | `depends-on` | `depends-on \t <entries>`: what the build declares per test, `yoriwake.dependsOn.tests` as the test JVM was handed it, empty without one. A plain runner's run alone writes it, after its first `plan-start`, and not on a run that was refused |
| `JOURNAL_UNSEEN` | `unseen` | `unseen \t <runner>`: that runner may have run tests here that the journal lacks |
| `JOURNAL_START` | `start` | `start \t <n> \t <type> \t <id>`: it started. The number names it from here on, and is not given again in this journal |
| `JOURNAL_TEST` | `test` | The type of a test |
| `JOURNAL_CONTAINER` | `container` | The type of a container |
| `JOURNAL_FAILURE` | `failure` | `failure \t <n> \t <class>`: the class of what it failed with, before its `end` |
| `JOURNAL_END` | `end` | `end \t <n> \t <status>`: `SUCCESSFUL`, `FAILED`, `ABORTED` or `RETRIED` |
| `JOURNAL_RETRIED` | `RETRIED` | How an attempt ended that failed and that TestNG's own retry analyzer runs again |
| `JOURNAL_PLAN_END` | `plan-end` | The test plan ended |
| `JOURNAL_EXIT` | `exit` | `exit \t <epoch ms>`: the JVM shut down in order. A halted or killed one writes none |

The decode reads the journals into `raw/last-run.json`, before it changes the map.

### First touches

A test JVM runs some code only once: a static initialiser, or a context built and cached. It
reads some metadata only once too. Coverage credits that work to the first test that triggers it,
so a later test can depend on a class and record nothing. A test that only reflects on a class,
or reads its class file, records nothing either. Nothing about a class can reach a test before
the class arrives in that test's JVM. So a change selects every test that ran at or after the
changed class's first touch in its JVM.

A test class that declares a test, and that nothing else names, is the exception. Its engine
instantiates it, so its loading and inspection at discovery open no window. It is dated by
`named-touch.tsv` instead, which also holds its own first test in each JVM: from there its code may
have handed its `Class` to anything after it. That holds only in a JVM whose every test ran on an engine
known to build tests from its own classes: Jupiter, Vintage, the suite engine, JUnit 4, TestNG,
Spock, Kotest, ArchUnit or jqwik. In any other JVM its named touches start at `*`. In a JVM where
project code ran during discovery (a class orderer, a filter, a listener), every class discovery
touched has a named touch at `0`: that code was handed every test class.

`jvm` is an opaque id the plugin gives one worker of one capture. `sequence` is the record's
number in `index.tsv`. A touch between two records counts toward the later one.

| Constant | Value | Meaning |
|---|---|---|
| `TOUCH_LOADED` | `loaded` | A class was defined. The value is its binary name |
| `TOUCH_DEFINED` | `defined` | A class was defined by a class loader other than the JDK's application and platform loaders, or as a hidden or anonymous class by code outside the JDK. The value is its binary name. Dates the class as a lookup of its name does, since such a definition can be a second copy of it |
| `TOUCH_READ` | `read` | A class or source file was opened, copied or moved. The value is its path, or its entry name in a jar |
| `TOUCH_METADATA_READ` | `metadata-read` | A class file was opened by a reviewed metadata reader (Spring's `SimpleMetadataReader`, or its `ClassFileMetadataReader` on Java 24 and later), which hands on only what the class declares. The value as `read`'s. Dates the class's first and named touches, and is kept apart in `metadata-first-touch.tsv` and `metadata-named-touch.tsv` |
| `TOUCH_LOOKUP` | `lookup` | A class was looked up by name: `Class.forName`, `ClassLoader.loadClass` or `findLoadedClass`, `Lookup.findClass`. The value is the name, or `*` for something that can reach any class: `Instrumentation.getAllLoadedClasses`, a reviewed native library loaded by its own class, a native agent, or lookup hooks that are not all installed |
| `TOUCH_PLAN_STARTED` | `plan-started` | No value. Everything before it happened during discovery |
| `TOUCH_JAR` | `jar` | A jar was opened by code other than the JDK's own zip classes. Every class in it counts as read |
| `TOUCH_JAR_REACHED` | `jar-reached` | A library module jar the plugin named (`yoriwake.jars.modules`) was reached: a class defined from it, an entry found in it, or an entry read from it. The value is its path as named |
| `TOUCH_MISSED` | `missed` | A name was looked up in a library module jar and no jar held it in the same record window (a class some jar or definition answered there is no miss). The value is its directory, `a/b/` or `/`; once per directory |
| `TOUCH_JARS_RECORDED` | `jars-recorded` | No value. The JVM records `jar-reached` and `missed`: it was told of the module jars and every entry lookup is hooked |
| `TOUCH_LISTED` | `listed` | A directory beneath the root project, or the root itself, was listed, whether or not it exists. The value is its absolute path, or `*` for one listed relative to an open directory handle; once per directory |
| `TOUCH_LISTED_ARCHIVE` | `listed-archive` | An archive's entries were listed or counted by the JDK's own zip code. The value is its absolute path. A library jar from outside the build is left out; an archive other zip code opened is a `jar` |
| `TOUCH_RESOURCE_NAME` | `resource-name` | A class or source file was asked for as a resource, or looked for by name in an archive `listed-archive` would name. The value is the name asked for, found or not |
| `TOUCH_LISTINGS_RECORDED` | `listings-recorded` | No value. The JVM records the three above: it was given the root project, and every hook that feeds them is in place, the jar entry hooks included |
| `TOUCH_LISTINGS_LOST` | `listings-lost` | A listing could not be recorded, so anything may have been listed by now. The value says why. It widens `listing-touch.tsv` alone |
| `TOUCH_JDK_INTERNALS` | `jdk-internals` | Code that is not the JDK's was let into the JDK's class- or library-loading internals: a member of theirs made accessible, a private lookup in `java.lang` or `jdk.internal.loader`, or a class of its own defined into a JDK package. The value names it. It dates nothing: the doctor reads it, and under `yoriwake.jdk.internalsStrict` an `all` comes with it |
| `TOUCH_STACK` | `stack` | A stack trace element naming a class was built or handed to Java code: a throwable's trace however it is read, a thread's, a stack walker frame's line or file, a thread dump's, or an element built by hand. The value is the class's binary name |
| `TOUCH_STACKS_RECORDED` | `stacks-recorded` | No value. The JVM records `stack` touches: every stack hook is in place and no native agent is attached |
| `TOUCH_STACK_ALL` | `stack-all` | From this record on, a line number may reach code unrecorded: a stack hook this JDK could not take, a native agent, a frame's line read with no element (a flight recording's). Only `debug-touch.tsv` reads it. The value says why |
| `TOUCH_RESOURCE` | `resource` | A file that is not a class or archive was opened beneath the root, a source file included, or an archive was read whole, or SQLite was asked to open a database there. The value is its absolute path, or `<jar>!/<entry>`; `*` is a file that could not be named, a read of every file |
| `TOUCH_LOADER_MANIFEST` | `loader-manifest` | As `resource`, for a jar's manifest read by the JDK's application or platform class loader to open the jar or define a package from it |
| `TOUCH_RESOURCES_RECORDED` | `resources-recorded` | The JVM records `resource` and `loader-manifest` touches beneath the root it names. Without it, which files the JVM read is unknown |
| `TOUCH_ALL` | `all` | From this record on, loads and reads were not all observed: a hook missing, a child process started, a file opened by its name in a directory held open (`SecureDirectoryStream`), a native library not on the reviewed list loaded from outside the JDK, a conditional one loaded without its condition met, or the call it guards turning its feature on, the foreign-function linker or a library lookup called from outside the JDK, or a class defined from bytes whose name could not be read. The value says why |
| `TOUCHES_COMPLETE` | `#complete` | The last line of a complete `touches.tsv` |
| `FIRST_TOUCH_ANY` | `*` | As a first-touch class: every class. Written for a JVM whose touches are missing, incomplete or unreadable, and never read as "none" |
| `NO_OTHER_TOUCH` | `-` | As a `metadata-first-touch.tsv` sequence: the JVM touched the class by nothing but a metadata read |
| `ENV_READ_WHOLE` | `*` | As a line of `env-reads.tsv`: a test read the whole environment |
| `PROPERTY_READ_WHOLE` | `*` | As a name in `property-reads.tsv`: a test read the whole property table |

How the value of an `all` touch reads when a native library is the cause. The audit finds the library
by these, in maps already recorded too, so their wording does not change:

| Constant | Value | Meaning |
|---|---|---|
| `CHILD_PROCESS_STARTED` | `a child process was started` | The value when a test started a process off the reviewed list: what it runs is recorded nowhere |
| `NATIVE_UNREVIEWED` | `a native library that is not on the reviewed list was loaded: ` | Opens the value for a library off the reviewed list. The file name follows |
| `NATIVE_UNDER_STRICT` | `a native library was loaded under nativeReviewedStrict: ` | Opens it for any library under `nativeReviewedStrict`. The file name follows |
| `NATIVE_WITHOUT_CONDITION` | `a reviewed native library was loaded without its condition: ` | Opens it for a reviewed library whose condition did not hold. The file name follows |
| `NATIVE_LOADED_BY` | ` from ` | Between the file name and the class that loaded the library, when it is known. Not written for a library whose condition did not hold |
| `NATIVE_CONDITION_UNMET` | `, since ` | Between the file name of a library whose condition did not hold and the reason |

The kinds of `resource-touch.tsv`:

| Constant | Value | Meaning |
|---|---|---|
| `RESOURCE_READ` | `read` | Read by anything but the JDK's class loader. A moved file it names runs the tests from that record on |
| `RESOURCE_LOADER` | `loader` | A manifest read by the JDK's class loader. Selection does not read it: the plugin compares what that loader takes from a manifest on its own, and forces when it moved |
| `RESOURCE_RECORDED` | `recorded` | The JVM's reads were recorded. Sequence `0`; the path is `sources` when the source files it opened are among them, empty in a map recorded before |
| `RESOURCE_RECORDED_SOURCES` | `sources` | The path of a `recorded` row whose JVM's reads include the source files it opened. Without it, a changed source file `pathIgnore` left out runs that JVM's tests from its first record |

### Recording modes

`jvm-mode.tsv` says how each JVM of the map was recorded. Selection does not read it: the first-touch
rule already stays inside a JVM, so a JVM that ran one test class dates only that class's tests. The
plugin reads it for one thing: a selecting run that falls back to a full run does not capture over a
map any JVM of which is `isolated`. It is also there for `yoriwakeExplain` and for anyone reading the
map.

| Constant | Value | Meaning |
|---|---|---|
| `MODE_ISOLATED` | `isolated` | Recorded with `-Pyoriwake.isolatedCapture` or `-Pyoriwake.isolatedCaptureBudget`, and the JVM ran tests of one class only |
| `MODE_SHARED` | `shared` | Any other JVM. A JVM with no row, or a map with no file, counts as this |

### The loaded-class directory

Wherever `yoriwake.loaded.out` points, one pair of files per worker.

| Constant | Name | Format |
|---|---|---|
| `LOADED_WORKER_PREFIX` | `loaded-` | Starts `loaded-<worker>.txt` and `loaded-<worker>.complete` |
| `LOADED_WORKER_SUFFIX` | `.txt` | One class name per line |
| `COMPLETE_SUFFIX` | `.complete` | Empty. Written only when the worker's test plan finished normally |

## Record ids and outcomes

The last column of `coverage.tsv` and `index.tsv`:

```
record-id    = test-id | unattributed | class-scoped
test-id      = a JUnit Platform unique id, e.g. [engine:junit-jupiter]/[class:com.acme.ATest]/[method:a()]
unattributed = "[yoriwake:unattributed]"
class-scoped = "[yoriwake:class]" class-uid [ "|" class-uid ]
class-uid    = a unique-id prefix ending at its outermost "[class:...]" segment
```

An unattributed record holds startup coverage no test or class owns. A class-scoped record holds the
window between two tests: the ending class's `@AfterAll`, the starting class's `@BeforeAll` and
construction. Several class-scoped records can share an id, and each one counts.

| Constant | Outcome | Meaning |
|---|---|---|
| `UNATTRIBUTED_RECORD_ID` | `[yoriwake:unattributed]` | The unattributed id |
| `CLASS_SCOPED_RECORD_PREFIX` | `[yoriwake:class]` | Starts every class-scoped id |
| `OUTCOME_SUCCESSFUL` | `SUCCESSFUL` | The test passed. Any other outcome makes the test run whatever changed |
| `OUTCOME_NOT_A_TEST` | `NONE` | An unattributed or class-scoped record |
| `OUTCOME_UNKNOWN` | `UNKNOWN` | No result was reported, or no in-scope class was covered |
| `OUTCOME_SKIPPED` | `SKIPPED` | The platform skipped the test |
| `OUTCOME_FLAKY` | `FLAKY` | The test both passed and failed in one capture, as a retried test can. Written on each of its passing and failing lines, whatever the order; a round that covered no in-scope class stays `UNKNOWN` |

A test can also carry `FAILED` or `ABORTED` (an assumption skipped it, or a test on plain TestNG skipped itself or lacks what it depends on), the JUnit Platform's own names,
which plain JUnit 4 is recorded with too.

## Decision record notes

Lines in `decisions.tsv` that start with `#!`. Values are escaped: `\\`, `\t`, `\r` and `\n`.

| Constant | Key or value | Meaning |
|---|---|---|
| `NOTE_PREFIX` | `#!` | Starts every note |
| `VERSION_NOTE` | `record-version` | The decision record version |
| `ROWS_NOTE` | `rows` | Rows the writer meant to write. Fewer rows means the tail was lost |
| `WRITER_NOTE` | `writer` | Which writer survived, `<n> of <m>`. Absent from a merged record |
| `JVMS_NOTE` | `jvms` | On a merged record: how many test JVMs wrote the parts it merges |
| `WRITERS_NOTE` | `writers` | On a merged record: how many parts it merges |
| `PARTIAL_NOTE` | `partial` | On a merged record that does not hold the whole task: why, as prose |
| `TALLY_NOTE` | `tally` | `<key>=<count>`, comma-separated: the tests this writer counted, by the console-tally tokens. Absent when it counted none |
| `PINS_NOTE` | `pins` | `pinned \t patterns \t unreadable [\t class]`: the tests an always-run entry or tag kept, the entries configured, and the test classes pinned because their annotations could not be read, with the first of them. Absent when none was kept |
| `ALWAYS_RUN_NOTE` | `always-run` | `entry \t 1\|0`: an always-run entry, and whether it matched a test here. One per entry, from a writer that counted or pinned a test |
| `OUTCOME_NOTE` | `outcome` | One of the five values below |
| `FULL_RUN_KIND_NOTE` | `full-run-kind` | Which side forced, as a token |
| `FULL_RUN_REASON_NOTE` | `full-run-reason` | Why, as prose: for a person to read, and worded anew in any release. The tokens of the notes beside it are what a tool may rely on |
| `UNCOVERED_NOTE` | `uncovered` | `<class>=<check>`, comma-separated and sorted by class: when the full-run kind is `no-coverage-for-changed`, each changed class behind it, with the first check that kept it from being left out as one no test depends on, an uncovered-check [token](#published-tokens). A later check may refuse the same class. On an observing run, what a selecting run would have noted. Absent for any other outcome |
| `MODE_NOTE` | `mode` | `optimistic` on a selecting run in optimistic mode; absent on a safe run. A test the safe rule runs and that run left out is a `LOOSENED` row |
| `ORDER_NOTE` | `order` | What the test JVMs did about `yoriwake.failFastOrder`, comma-separated where they differ: one of the `ORDER_` values below. Absent when it was not asked |
| `REFUSAL_KIND_NOTE` | `refusal-kind` | The plugin's refusal token, when it refused |
| `DECLINES_NOTE` | `declines` | Every decline that held, as `yoriwake.declines` carried it. Absent when none did |
| `FINGERPRINT_IGNORED_NOTE` | `fingerprint-ignored` | The system properties left out of the environment comparison, as `yoriwake.fingerprint.ignored` carried it. Absent when it left none out |
| `PARALLELISM_NOTE` | `parallelism` | How the run treated in-JVM parallelism, one of the three values below. Absent when the run did nothing about it |
| `PARALLELISM_RECORDED_SEQUENTIALLY` | `recorded-sequentially` | Parallelism: a recording run turned the engines' parallel switches off, and its test JVM confirmed it |
| `PARALLELISM_KEPT_NOT_CAPTURED` | `kept-not-captured` | Parallelism: a run not asked only to record (selecting, observing, complementing, or one of those declined into a full run) kept the suite's parallel scheduling and captured nothing |
| `PARALLELISM_OVERRIDE_UNCONFIRMED` | `override-unconfirmed` | Parallelism: the test JVM found its tests may run concurrently, so it captured nothing and the map was left as it was |
| `PATHS_IGNORED_NOTE` | `paths-ignored` | How many changed paths `pathIgnore` took out of the change set, as `yoriwake.change.ignored` carried them, whatever the outcome. Absent when it took out none |
| `LINES_ONLY_NOTE` | `lines-only` | How many changed classes changed in line information only, as `yoriwake.change.linesOnly` carried them, zero included, whatever the outcome. Absent when `narrowLineOnlyChanges` was off |
| `OBSERVED_OUTCOME_NOTE` | `observed-outcome` | On an observing run, the outcome a selecting run of the same inputs would have noted: `outcome`, then its `full-run-kind` and `refusal-kind` when it has them, tab-separated. `outcome` says what ran, `full-run` |
| `RUN_TOKEN_NOTE` | `run-token` | The run's `yoriwake.run.token`. Noted only when the run was given one |
| `JVM_NOTE_PREFIX` | `jvm.` | Starts `jvm.<property>`, beside `run-token`: each of the test JVM's identity properties below, with its value |
| `JVM_IDENTITY_PROPERTIES` | `java.version,java.vendor,java.vm.name,os.name,os.arch` | The system properties the `jvm.` notes carry |
| `INPUT_NOTE_PREFIX` | `input.` | Starts `input.<property>`: each property the decision read, for replay |
| `RUN_NARROWED` | `narrowed` | Outcome: some tests were skipped |
| `RUN_FULL` | `full-run` | Outcome: everything ran |
| `RUN_NOT_REQUESTED` | `selection-not-requested` | Outcome: the run did not ask to select |
| `RUN_NOT_DECIDED` | `not-decided` | Outcome: discovery never asked |
| `RUN_COMPLEMENTED` | `complemented` | Outcome: a complement run left out the tests the selection record lists as ran. Its rows read `ALREADY_RAN` (excluded) or `NOT_ALREADY_RAN` (included); a TestNG test run again for one that depends on it reads `DEPENDED_ON` |
| `COMPLEMENT_NOTE` | `complement` | On a complement run, `leftOut \t ran`: how many tests this writer left out as already run, and how many it ran |
| `PLAIN_FILTER_NOTE` | `plain-filter` | On a run that narrows a plain framework, whether its executor took the hook that leaves a class out: one of the three values below |
| `PLAIN_FILTER_HOOKED` | `hooked` | Plain filter: the executor took the hook |
| `PLAIN_FILTER_UNHOOKED` | `unhooked` | Plain filter: the executor's shape is not one the hook knows, so every class ran |
| `PLAIN_FILTER_UNSUPPORTED` | `unsupported` | Plain filter: a judgement threw, so at least the class it was judging ran; the other classes were still judged. A hook that could not load the judgement at all runs every class, and the note stays `hooked` |
| `CLASS_RUNS_WHOLE_NOTE` | `class-runs-whole` | `<token>=<count>`, comma-separated: how many classes ran whole because of a runner or shape selection does not judge, by the tokens below |
| `CLASS_RUNS_WHOLE_FIRST_NOTE` | `class-runs-whole-first` | `token \t class`: the first class `class-runs-whole` counts under that token |
| `LEFT_OUT_OF_THE_BUILD_NOTE` | `left-out-of-the-build` | `1` once this writer left out a test the build's own filters let through; absent when it left out none, or when that could not be told |
| `PLAIN_LEFT_OUT_NOTE` | `plain-left-out` | On a run that narrows a plain framework, how many classes this writer left out |
| `DEPENDS_ON_TAG_NOTE` | `depends-on-tag` | `glob \t class [\t resolved]`: a `yoriwake-depends-on:` tag's glob as written, one test class carrying it, and the glob over root-relative paths when the run was handed its project's directory. One per distinct glob and class, on every run that discovers tests; the build reports a tag that matches no file |
| `DEPENDS_ON_TESTS_NOTE` | `depends-on-tests` | `glob \t pattern \t 1\|0`: a scoped `dependsOn` entry's root-relative glob, one of its patterns, and whether it named a test this JVM discovered. One per pattern, from a JVM that judged tests against them; the build reports a pattern no JVM of the task matched |
| `NATIVE_TEST_IDS_NOTE` | `native-test-ids-not-listed` | `directory \t failure`: the tests this writer left out could not be listed there for GraalVM's native test image, so an image made from that directory lacks them. The build says so |
| `CLASS_RUNS_WHOLE_JUNIT4_RUNNER` | `junit4-runner` | Ran whole: a JUnit 4 class whose runner is not on the allow-list |
| `CLASS_RUNS_WHOLE_JUNIT4_SHAPE` | `junit4-shape` | Ran whole: a JUnit 4 class whose tests' descriptions name another class, no method, or none at all |
| `CLASS_RUNS_WHOLE_JUNIT4_NOT_FILTERABLE` | `junit4-not-filterable` | Ran whole: a JUnit 4 class whose runner cannot be filtered |
| `ORDER_FAIL_FAST` | `fail-fast` | Order: the JUnit Jupiter tests ran in fail-fast order |
| `ORDER_OFF_RECORDING` | `off:recording` | Order: the run records, and a map must hold the suite's own order |
| `ORDER_OFF_RUNS_EVERYTHING` | `off:runs-everything` | Order: the run leaves nothing out, or leaves out what another run ran |
| `ORDER_OFF_BUILD_ORDER` | `off:build-order` | Order: the build or the suite sets Jupiter's default order itself |
| `ORDER_OFF_NESTED_STRICT` | `off:nested-launcher-strict` | Order: the run is under `nestedLauncherStrict` |
| `ORDER_OFF_LISTENERS_OFF` | `off:listeners-off` | Order: yoriwake's JUnit Platform listener is switched off |
| `ORDER_OFF_NO_JUPITER` | `off:no-jupiter` | Order: Jupiter 5.8 or later ordered no class or method by it |
| `ORDER_OFF_FAILED` | `off:failed` | Order: the order could not be worked out |
| `RULES_NOTE` | `rules` | What the rule lines were computed from, one of the five values below. Absent when the run decided nothing |
| `FORCING_KINDS_NOTE` | `forcing-kinds` | Every full-run kind whose condition held, comma-separated in the order the selector checks them, or `none`. `full-run-kind` names only the first |
| `RULES_COMPLETE` | `complete` | Rules: from every input the selector reads |
| `RULES_FROM_REFUSED_INPUTS` | `from-refused-inputs` | Rules: the daemon refused after it had a change set, and they come from what it handed over. A refusal from the inline scan or the digest rule hands over the changed classes without inline consumers and without changed bytes |
| `RULES_NO_CHANGE_SET` | `no-change-set` | Rules: none, because the daemon refused before it had a change set |
| `RULES_NO_MAP` | `no-map` | Rules: none, because there was no usable map |
| `RULES_FAILED` | `failed` | Rules: none, because computing them threw. What ran is unaffected |

## A merged decision record

The decode writes `decisions.tsv` from every `.part` of the run, in the order their test
JVMs ended:

- Rows, `#+`, `#>`, `#?`, `#=` and `#~` lines are concatenated, an identical line written once. A part whose
  every test an earlier one decided is a retry round: it adds its `#=` lines and nothing else. Any
  other test two test JVMs decided differently keeps both rows. Each test has one `#>` line, ordered over the merged rows.
- `rows`, `jvms` and `writers` describe the merged file.
- `tally`, `complement`, `class-runs-whole` and `plain-left-out` are summed, as are the tests kept and the classes not
  read in `pins`, whose entries configured are the same in each part. `depends-on-tests` and
  `always-run` say `1` when any test JVM did. Every distinct `depends-on-tag` and
  `native-test-ids-not-listed` is kept.
- Any other note is written once; where the parts differ, each distinct value is listed,
  comma-separated. A test JVM that decided nothing (`not-decided`) does not count for `outcome` or
  `observed-outcome`.
- `partial` says why the record is not the whole task: a part that could not be read, was cut short
  or was not written by this run (each left out), parts that name different runs, tests two
  test JVMs decided outside a retry round, or, on a run that captured, a test JVM that left no part.

## Decision rules

Which verdict a row got names the one rule that decided it. A test is often run by several rules
at once, so `decisions.tsv` also names all of them, one line per row after the rows:

```
#+test \t rule,rule
```

Written only when `rules` is `complete` or `from-refused-inputs`, with one line per row. They are
recorded, never read back: the selector decides first and computes these apart from that decision.
Each rule is evaluated on its own, beneath a full run or a refusal too, so the line under a
full-run row says what the selection would have been without whatever forced it. The selection
coverage alone makes, with the known tests of an edited test class (`own-class-changed`), is every
row whose line names a rule outside the `shares-jvm-*` family, `class-granularity`,
`class-runs-whole` and `depended-on`.

| Constant | Rule | The test runs because |
|---|---|---|
| `RULES_LINE_PREFIX` | `#+` | Starts every rule line |
| `RULE_REACHES_CHANGE` | `reaches-change` | Its own coverage holds a changed class |
| `RULE_OWN_CLASS_CHANGED` | `own-class-changed` | Its own test class changed, in source or in bytes alone, and the map holds it as a test of that class |
| `RULE_CHANGED_BYTES` | `changed-bytes` | Its own coverage holds a class whose bytes changed with no changed source behind them |
| `RULE_CLASS_SETUP` | `class-setup` | A class-scoped record of its class reaches the change |
| `RULE_SHARES_JVM_CHANGED_CLASS` | `shares-jvm-changed-class` | It ran at or after its JVM first touched a changed class or its file |
| `RULE_SHARES_JVM_CHANGED_BYTES` | `shares-jvm-changed-bytes` | It ran at or after its JVM first touched a class whose bytes changed |
| `RULE_SHARES_JVM_MOVED_CLASSPATH_FILE` | `shares-jvm-moved-classpath-file` | It ran at or after its JVM first read a build-produced classpath file that moved since the capture, or first listed a directory or an archive that answers otherwise since a class or a class source came, went or moved, or first asked for such a file by name, or in a JVM whose reads or listings were not recorded |
| `RULE_SHARES_JVM_IGNORED_PATH` | `shares-jvm-ignored-path` | It ran at or after its JVM first read a changed path `pathIgnore` declares no test reads, a directory above it, or every file |
| `RULE_SHARES_JVM_CHANGED_JAR` | `shares-jvm-changed-jar` | It ran at or after its JVM first reached the jar of a library module a dependency bump moved or removed, or first looked up an absent name in a directory the bump changed, or in a JVM whose touches of library jars were not recorded |
| `RULE_SHARES_JVM_LINES_OBSERVED` | `shares-jvm-lines-observed` | It ran at or after its JVM first could have seen the line numbers or the text of a class that changed in line information only, or of every class, once the class had arrived there; or, in a JVM whose stack traces were not recorded, a changed class would have run it |
| `RULE_SHARES_JVM_UNOBSERVED` | `shares-jvm-unobserved` | It ran at or after its JVM's touches stopped being all observed (`*`): a child process, a native library off the reviewed list, a hook missing. The map does not say which; the worker's raw `touches.tsv` does |
| `RULE_SHARES_JVM_UNPOSITIONED` | `shares-jvm-unpositioned` | The map holds no position for it, so nothing says it ran before the change arrived |
| `RULE_NOT_KNOWN_TO_PASS` | `not-known-to-pass` | The map does not record it as having passed, or it failed in an earlier test JVM of this run |
| `RULE_NOT_IN_MAP` | `not-in-map` | The map has never seen it |
| `RULE_ALWAYS_RUN` | `always-run` | It is pinned by pattern or tag |
| `RULE_DECLARES_CHANGED_PATH` | `declares-changed-path` | Its `yoriwake-depends-on:` tag, or a scoped `dependsOn` entry that names it, matches a changed path |
| `RULE_ENGINE_RUNS_EVERYTHING` | `engine-runs-everything` | Its engine runs every test it discovered or none (Kotest), so selection never leaves it out |
| `RULE_CLASS_GRANULARITY` | `class-granularity` | Another test in its class is selected, and selection rounds up to classes |
| `RULE_CLASS_RUNS_WHOLE` | `class-runs-whole` | Its class uses a runner or construct selection does not leave out, so the whole class runs |
| `RULE_DEPENDED_ON` | `depended-on` | A TestNG test that runs depends on it, by `dependsOnMethods` or `dependsOnGroups`, directly or through others |
| `RULE_NONE` | `none` | Nothing would run it |
| `RULE_UNKNOWN` | `unknown` | Its rules could not be computed |

After the rule lines, one line per row a coverage rule (`reaches-change`, `changed-bytes`,
`own-class-changed`, `class-setup`) runs names the changed classes behind it:

```
#>test \t class,class
```

Each class is the string the rule matched: a prefix of `yoriwake.change.classes` (or of
`yoriwake.change.linesOnly`, when unjudged), an exact compiled name of `yoriwake.change.bytes`, or
the changed test class itself. All of them, the class reaching the most included rows of the
record first, ties by name. Written under the same condition as the rule lines, and recorded, never
read back. A row only another rule runs has no line.

| Constant | Prefix | Starts |
|---|---|---|
| `REACHED_BY_LINE_PREFIX` | `#>` | Every reached-by line |

A parameterised test or container carries the rules of the invocations recorded beneath it. The
whole-run forcing rules are `forcing-kinds`, and the daemon's own refusal is `refusal-kind`.

## Observation lines

On an observing run (`-Pyoriwake.observe`) every test runs, so every row's verdict is `included` and
its reason `OBSERVING`. What a selecting run of the same build, flags and map would have written for
that row follows the rows and the rule lines, one line per row:

```
#?test \t verdict \t reason
```

The rule lines then follow the verdict the observation line holds, as they would on a selecting run.

| Constant | Value | Meaning |
|---|---|---|
| `OBSERVATION_LINE_PREFIX` | `#?` | Starts every observation line |

## Ran lines

Each included row whose test finished `SUCCESSFUL` or `FAILED` in the test JVM's outermost test plan
follows the observation lines, one line per such row, whether or not the run captured:

```
#=test \t outcome
```

A test that aborted, was skipped, or never finished (a fork killed, `--fail-fast`) has none, and
neither has a test a launcher started inside another test ran.

| Constant | Value | Meaning |
|---|---|---|
| `RAN_LINE_PREFIX` | `#=` | Starts every ran line |

### Names of left-out tests

Under `reportDeselected`, an excluded row has a line after the ran lines, which says what a JUnit XML report
may call the test. One whose names could not be read has none, which means the same as `unnamed`:

```
#~test \t named \t class \t class display name \t class title \t display name \t legacy reporting name
#~test \t template
```

The class is the nearest container's with a class of its own, by binary name, and its title is its
`@DisplayName`, else its legacy reporting name. Any other kind has no names.

| Constant | Value | Meaning |
|---|---|---|
| `LEFT_OUT_NAME_LINE_PREFIX` | `#~` | Starts every such line |
| `LEFT_OUT_NAMED` | `named` | The names follow |
| `LEFT_OUT_TEMPLATE` | `template` | Its tests are named only as they run, such as a `@ParameterizedTest`'s invocations |
| `LEFT_OUT_UNNAMED` | `unnamed` | Nothing tells the class a report would file it under, or whether the build runs it at all |
| `LEFT_OUT_NOT_REPORTED` | `not-reported` | The build's own filters leave it out too, or it is no test |

## The selection record

`selection.tsv` holds `#!key \t value` notes, then one row per test that ran:

```
test \t outcome
```

`outcome` is `SUCCESSFUL` or `FAILED`. The plugin writes it only when every decision record the run
left carries its `run-token`, none was cut short, they agree on the test JVM, at least one narrowed
and none ran everything, and HEAD was the same, with a clean tree, where the run started and where
it ended. A test JVM that wrote no record (killed, halted) leaves its tests out of it. The notes are
`record-version`, the stamp below, each `jvm.<property>` the decision records carried, and `rows`.

| Constant | Note | Meaning |
|---|---|---|
| `STAMP_COMMIT_NOTE` | `commit` | HEAD where the run started and ended |
| `STAMP_TASK_NOTE` | `task` | The test task's path |
| `STAMP_BUILD_ROOT_NOTE` | `build-root` | The build's root directory relative to the repository's top level, empty at the top |
| `STAMP_BUILD_PATH_NOTE` | `build-path` | The project's path in the build tree, which names an included build |
| `STAMP_CLASSPATH_NOTE` | `classpath` | A SHA-256 of the test runtime classpath's files, in order, each relative to the build root or the Gradle user home when under one |
| `STAMP_CONFIGURATION_NOTE` | `configuration` | A SHA-256 of the task's system properties and JVM arguments other than yoriwake's, its include and exclude patterns and its framework's filters |
| `STAMP_LATE_CONFIGURATION_NOTE` | `configuration-late` | The same digest, read right before the test JVM started, after the task's own `doFirst` actions |
| `STAMP_READ_BY_PATH_NOTE` | `read-by-path` | Only under `buildOutputStrict`: a line `recorded`, then each file under a build directory the map's tests read by path with its digest as the tests started, tab separated: `absent` for one that is not there, `hidden` for one named as secret, which matches no run |
| `STAMP_EXTENDED_SALT_NOTE` | `extended-salt` | Under `complementStampStrict` only: the salt, in hex, of the digests below |
| `STAMP_EXTENDED_NOTE_PREFIX` | `extended:` | Under `complementStampStrict` only, one note per component: `workingDir`, `env:<variable>` (`secret:env:<variable>/<name>` for a secret in one), `file:<path>`, and `dir:<path>` for the names below a directory, each with a salted SHA-256, `hmac:` and a keyed one, or `set`, `empty` or `unset` for a withheld value. `env:*` or `file:*` says why the run could not tell them, and matches no run |

Under Maven the same notes stand for an execution: `task` is its map id, `build-root` the reactor
root, `build-path` the module's `groupId:artifactId:packaging:version`, `classpath` relative to the
reactor root or the local repository, and `configuration` covers the invocation's user properties
(which Surefire promotes to the test JVM), the execution's `systemPropertyVariables`, the host's own
`argLine` and its `includes`, `excludes`, `groups`, `excludedGroups`, `test`,
`additionalClasspathElements`, `classpathDependencyExcludes`, `classpathDependencyScopeExclude`,
and the system properties its `systemProperties` and `systemPropertiesFile` set.

A record of another version, or whose rows do not match `rows`, is unusable whole.

## Published tokens

Every token the plugin and the agent write for a script or a person to match on, by category. Each
is spelled exactly as listed, and a rename is a breaking change. The same spelling can mean
different things in two categories. A test checks this table against the code, both ways.

| Category | Tokens | Where they appear |
|---|---|---|
| audit-blocker | `class-file-unsupported`, `classes-absent-from-map`, `classpath-unresolved-here`, `configure-on-demand`, `decode-refused`, `develocity-test-distribution`, `develocity-test-selection`, `develocity-undetermined`, `framework-unknown`, `git-unavailable`, `gradle-too-old`, `in-jvm-parallelism`, `inline-scan-incomplete`, `isolated-projects`, `jacoco-disabled`, `kotlin-multiplatform`, `no-host-plugin`, `not-on-junit-platform`, `recorded-no-coverage`, `scope-not-applied`, `smap-absent`, `test-jvm-unsupported` | `audit.json` and the audit's console report: what stops the task narrowing |
| audit-state | `DO NOT ENABLE`, `NARROWING ONLY`, `NO CONCLUSION`, `NO TESTS`, `WORTH IT` | `audit.json` (`state`) and the audit's console report: the payback verdict, or that the task has no tests |
| capture-mode | `isolated`, `mixed`, `shared` | `jvm-mode.tsv` (`isolated`, `shared`); `yoriwakeExplain<Task>`, for the whole map |
| carry-left-out | `class-not-matched`, `class-partly-run`, `no-coverage-recorded`, `no-owner`, `not-decided`, `not-instrumented`, `not-recorded` | `carried.tsv`, as the reason a recorded test or class is not carried. [What each one says](reference.md#the-coverage-of-left-out-tests) |
| carry-refusal | `classes-unreadable`, `decisions-partial`, `earlier-coverage`, `filter-changed`, `forking-changed`, `jacoco-version-changed`, `no-recorded-coverage`, `not-measured`, `not-written`, `recorded-in-isolation`, `scope-unknown` | The console line of a run that carries no coverage under `carryCoverage` |
| class-runs-whole | `junit4-not-filterable`, `junit4-runner`, `junit4-shape` | `decisions.tsv` (`class-runs-whole`), as its keys |
| console-tally | `class-runs-whole`, `depended-on`, `engine-runs-everything`, `full-run`, `not-in-map`, `not-known-to-pass`, `reaches-change`, `shares-jvm-with-change`, `skipped` | the `of N tests discovered` console line, as its keys |
| decline-kind | `configure-on-demand`, `develocity-test-distribution`, `develocity-test-selection`, `develocity-undetermined`, `gradle-too-old`, `includes-rejected`, `isolated-projects`, `jacoco-disabled`, `kotlin-multiplatform`, `maven-android-packaging`, `maven-build-cache`, `maven-version`, `no-host-plugin`, `no-jacoco-extension`, `no-jacoco-plugin`, `no-packages-derived`, `surefire-in-process`, `surefire-legacy-provider`, `surefire-version` | the console line of a task the plugin declines |
| digest-silence | `digest-table-absent`, `digest-walk-budget-spent`, `digest-walk-nothing-to-scan`, `digest-walk-unaccounted-output`, `digest-walk-unreadable` | `explain.json` (`digestSilence`): why the compiled-bytes rule compared nothing |
| doctor-finding | `always-run`, `base`, `cache-size`, `cache-step`, `ci-no-cache`, `ci-recipe`, `closes-gap`, `commits-outside-classpath`, `engine`, `engine-runs-every-spec`, `engine-unknown`, `forcing-path`, `framework`, `git`, `gradle-version`, `maven-version`, `native-left-off`, `native-reviewed`, `native-scan-limits`, `native-unreviewed`, `no-base`, `no-map`, `no-tests`, `not-attached`, `not-checked`, `one-class-width`, `opt-in`, `outside-build-paths`, `parallelism`, `recorded-differs`, `replay-cannot-tell`, `replay-measured`, `replay-no-set`, `replay-none`, `replay-optimistic`, `replay-recording`, `replay-stale`, `secret-digested`, `shallow-clone`, `shared-jvms`, `supported`, `test-jvm-java`, `tracked-edits`, `untrusted-test-action`, `widening` | `doctor.json` (`findings`, `build`, `recommended`, `closes`, `buildCloses`, `optIns`, each entry's `token`; in the map root's, `replay`'s `findings`, `recommended` and each question's `token`, and `closes`, beside `strict`, null or the `line` that turns on `strict` and the settings it `covers`; with `--gap-history`, each `closes-gap` entry's last key `history`, whose `advice` is `enable`, `optional` or `cannot tell`, and `strict`'s `history` line): what `yoriwakeDoctor` checked. A finding that is an audit blocker carries the audit-blocker token instead, and a run's own decline its refusal-kind token |
| doctor-gap | `build-output-read-by-path`, `complement-unstamped`, `dofirst-environment`, `environment-reads`, `file-attribute-reads`, `ide-state-reads`, `inner-alias-reads`, `java-agent-unobserved`, `jdk-loader-internals`, `jvm-arguments`, `line-endings-converted`, `machine-zone-and-locale`, `native-reviewed-reads`, `nested-build-run`, `nested-launcher-unseen`, `node-script-reads`, `normalization-ignored`, `other-module-reads`, `outside-process-loads`, `restored-map-unvetted`, `test-class-handed-out`, `wrapped-task-actions` | `doctor.json` (each `closes-gap` entry's `gap`, beside the `setting` that closes it): a known case where the default skips a test that should run |
| doctor-severity | `blocks`, `info`, `narrows`, `widens` | `doctor.json` (each entry's `severity`) and the doctor's console report |
| doctor-source | `map`, `recorded`, `replay`, `static` | `doctor.json` (each entry's `source`): whether a finding comes from the build alone, the last run's facts, the map, or a replay's table |
| doctor-replay-state | `cannot-tell`, `no-set`, `no-table`, `not-checked`, `recommended`, `stale` | the map root's `doctor.json` (`replay.state`): what the doctor could recommend from a replay's table |
| settings-basis | `at-least`, `number`, `words` | the map root's `doctor.json` (`settingsTable.rows`): whether a setting's `share` is worked out, a lower end, or not given |
| settings-can-skip | `no`, `order-dependent`, `yes` | the same rows (`canSkip`): whether the setting can skip a test that would fail |
| line-only-kept | `asked`, `class-unmatched`, `class-vanished`, `debug-touch-absent`, `line-digests-absent`, `out-of-scope`, `output-file-changed`, `path-deleted`, `unobserved-jvms`, `walk-incomplete` | `explain.json` (`keptChanged`) and the console: why `narrowLineOnlyChanges` kept a changed source path changed |
| fetch-outcome | `fetch-checkout-differs`, `fetch-copied`, `fetch-environment-differs`, `fetch-environment-unknown`, `fetch-failed`, `fetch-in-ci`, `fetch-local-kept`, `fetch-no-worktree-map`, `fetch-tests-in-build`, `fetch-worktree-writing` | The console, and `<map directory>.fetch.json` (`outcome`) beside the map directory: how the last copy of [another worktree's map](reference.md#several-worktrees-of-one-clone) ended, with its `reason`, `worktree` and `captureCommit` |
| filter-verdict | `no`, `yes` | the configuring console line, as `unfiltered=` |
| forcing-path-origin | `generated-in-sources`, `untracked`, `written-during-capture` | `explain.json` (`forcingPathOrigins`) and the console |
| framework | `junit-platform` | `task-facts`, which the audit reads |
| full-run-kind | `daemon-refused`, `empty-change-set`, `map-unusable`, `no-coverage-for-changed`, `no-coverage-for-changed-bytes`, `startup-coverage`, `test-jvm-unsupported`, `unmappable-paths` | `decisions.tsv` (`full-run-kind`) and `explain.json` (`fullRunKind`) |
| left-out-name | `named`, `not-reported`, `template`, `unnamed` | `decisions.tsv`, as the kind of a `#~` line |
| map-outcome | `FLAKY`, `NONE`, `SKIPPED`, `SUCCESSFUL`, `UNKNOWN` | `coverage.tsv`, as a record's outcome |
| path-ignore-evidence | `no-read-evidence`, `not-read`, `read` | `explain.json` (`ignoredPaths`): what the map says about whether a test read a path `pathIgnore` left out |
| path-ignore-protection | `build-file`, `git-quoted`, `handed-to-tests`, `named-in-build`, `named-in-classes`, `no-read-evidence`, `outside-root`, `read-at-capture`, `source-set`, `task-input` | `explain.json` (`notIgnored`) and the console: why a path a `pathIgnore` entry matches stays in the change set |
| plain-filter | `hooked`, `unhooked`, `unsupported` | `decisions.tsv` (`plain-filter`) |
| refusal-kind | `annotations-changed`, `annotations-unrecorded`, `build-edit-dependency-outputs`, `build-edit-inputs-changed`, `build-edit-inputs-unrecorded`, `build-edit-task-actions`, `bytes-unrecorded`, `change-set-stale`, `change-set-unreadable`, `class-file-unsupported`, `classpath-files-changed`, `classpath-files-unrecorded`, `classpath-reordered`, `classpath-unrecorded`, `complement-no-record`, `complement-record-mismatch`, `constant-changed`, `constant-unrecorded`, `declared-path-changed`, `decline-undetermined`, `dependencies-changed`, `dependency-added`, `dependency-in-jvm-arguments`, `dependency-shadows`, `dependency-unlocated`, `develocity-test-distribution`, `develocity-test-selection`, `develocity-undetermined`, `environment-changed`, `environment-unrecorded`, `full-run-branch`, `full-run-commit`, `full-run-requested`, `full-run-scheduled`, `in-jvm-parallelism`, `java-agent`, `large-change`, `late-task-action`, `listeners-deactivated`, `map-records-incomplete`, `map-untrusted`, `map-unverified`, `no-change-set`, `path-handed-late`, `reactor-module-from-repository`, `scan-exhausted`, `scan-refused`, `scan-threw`, `smap-absent`, `snapshot-absent`, `stamp-absent`, `stamp-unrelatable`, `test-jvm-unsupported`, `tests-named`, `unnamed`, `wrapped-task-actions` | `decisions.tsv` (`refusal-kind`), `explain.json` (`refusalKind`) and the console |
| refusals-key | `(inline widening)` | `explain.json` (`refusals`) |
| row-reason | `ALREADY_RAN`, `ALWAYS_RUN`, `CLASS_GRANULARITY`, `CLASS_RUNS_WHOLE`, `DAEMON_REFUSED`, `DECLARES_CHANGED_PATH`, `DEPENDED_ON`, `ENGINE_RUNS_EVERYTHING`, `FULL_RUN`, `LOOSENED`, `NOT_ALREADY_RAN`, `NOT_IN_MAP`, `NOT_KNOWN_TO_PASS`, `OBSERVING`, `REACHES_CHANGE`, `SELECTION_FAILED`, `SELECTION_NOT_REQUESTED`, `SHARES_JVM_WITH_CHANGE`, `SKIPPED` | `decisions.tsv`, as a row's reason |
| row-rule | `always-run`, `changed-bytes`, `class-granularity`, `class-runs-whole`, `class-setup`, `declares-changed-path`, `depended-on`, `engine-runs-everything`, `none`, `not-in-map`, `not-known-to-pass`, `own-class-changed`, `reaches-change`, `shares-jvm-changed-bytes`, `shares-jvm-changed-class`, `shares-jvm-changed-jar`, `shares-jvm-ignored-path`, `shares-jvm-lines-observed`, `shares-jvm-moved-classpath-file`, `shares-jvm-unobserved`, `shares-jvm-unpositioned`, `unknown` | `decisions.tsv`, in its `#+` rule lines |
| row-verdict | `excluded`, `included` | `decisions.tsv`, as a row's verdict |
| rules-basis | `complete`, `failed`, `from-refused-inputs`, `no-change-set`, `no-map` | `decisions.tsv` (`rules`) |
| run-outcome | `complemented`, `full-run`, `narrowed`, `not-decided`, `selection-not-requested` | `decisions.tsv` (`outcome`) |
| run-status-kind | `bypass`, `complement`, `filtered`, `full-run`, `not-selectable`, `safe-selection` | `last-run.json` and `query.json` (`status.kind`); see [What a run says of itself](reference.md#what-a-run-says-of-itself) |
| run-status-reason | `already-ran-at-commit`, `loosened`, `no-change-reaches` | `last-run.json` (`status.notRun.byReason`) |
| trial-reason | `no-coverage`, `no-doctor`, `no-map`, `not-run`, `not-wired`, `stale-stamp` | `trial.json` (each task's `reason` when its `state` is `not-recorded`) and the trial's console table: the first piece of evidence the task lacks. A declined task's reason is the doctor's decline token or the Develocity refusal-kind token |
| trial-state | `declined`, `no-tests`, `not-recorded`, `recorded` | `trial.json` (each task's `state`), written by `yoriwakeTrialReport` under the root's `build/yoriwake-trial/` beside `trial.md`. Each task's counts are read from `trial-run` beside its map (`tests=N`, `failures=N`), written by the trial's own test-task listener, and from `trial-classes` beside it, the test class files the task's doctor counted. `trial-tests` beside the map holds the last trial run's result per test, `<SUCCESS|FAILURE|SKIPPED> \t <class> \t <name>` per line, which the replay reads for its re-runs. `trial.json` names its `host`, `gradle` or `maven`. Maven's trial goal writes it under the reactor root's `target/yoriwake-trial/`, each task key a Maven execution key (`group:artifact:plugin:execution`), read from what its worktree build left there: `executions.tsv` (a decline's token makes the task `declined`; an execution it does not list is `not-wired`), each execution's `.tests` (its tests and failures), and its map with `trial-classes`, the test class files the doctor counted |
| uncovered-check | `annotated`, `classes-unrecorded`, `constant`, `kotlin`, `loaded`, `loaded-classes-silent`, `loaded-classes-unrecorded`, `loaded-or-read`, `named-in-resource`, `new-class`, `no-compiled-class`, `no-probe`, `not-instrumented`, `not-judged`, `scope-unrecorded`, `unobserved-jvms`, `unreadable` | `decisions.tsv` (`uncovered`) and `explain.json` (`uncovered`): the first check that kept a changed class with no coverage from being left out. [What each one says](reference.md#why-a-class-with-no-coverage-runs-everything) |
| test-order | `fail-fast`, `off:build-order`, `off:failed`, `off:listeners-off`, `off:nested-launcher-strict`, `off:no-jupiter`, `off:recording`, `off:runs-everything` | `decisions.tsv` (`order`): whether the JUnit Jupiter tests ran in [fail-fast order](reference.md#fail-fast-order), and why not |

## The replay's files

`yoriwakeReplay` writes to `build/yoriwake-replay/` in the root project, or `--output`;
`mvn yoriwake:replay` to `target/yoriwake-replay/` of the reactor root, or
`-Dyoriwake.replay.output`. See
[Replay your own history](reference.md#replay-your-own-history).

`replay.jsonl`: one JSON object per line. The first is `{"key": {...}}`, the conditions a resume
must match: `rootCommit`, `chainFirst`, `chainLast`, `commits`, `pluginVersion`, `jdk`,
`gradleWrapper` (on Maven, `maven` and `mavenSettings` in its place), `settings` (with
`--per-setting`, each setting's `name`, `kind`: `selection`,
`recording`, `closing` (a setting that closes a known gap, a row of its own, never combined) or `listed`, and `reason` when it is not measured; else empty). Every later line is one step, written when it finishes; a later line for the same
`step` replaces an earlier one:

| Field | Value |
|---|---|
| `step` | 0 for the first full run, then 1 to N, oldest commit first |
| `commit` | The step's commit |
| `base` | The commit the query judged it from, the last one whose build recorded |
| `state` | `baseline` (step 0), `judged` (with `error` and `mapsKept` when the build's own copy of another release could not run the trial: every task is then `plugin-version`, the maps are as the step found them and the next step is judged from the commit before it), `unbuildable` (with `error`, Gradle's first error line, or the deadline a build ran past), `unresolved` (the replay stopped during it; a resume runs it again) |
| `pluginVersion`, `buildPluginVersions` | The release the replay applied, and by project path each project whose build applied its own copy, with that copy's release (`unknown` when it could not be read) |
| `tasks` | Per test task: `task`, `trialState` (the trial's state), `captureAfter` (the map's capture commit after the step), `pluginVersion` (the release that ran it), and for a judged step `state` (`judged`, `forced`, `undetermined` with `reason`: `plugin-version`, `guest-selection`, `not-executed`, `map-not-dated`, `no-prediction`), `fullRunKind`, `selected`, `known`, `failures` |
| `failures` | Per failing test: `id`, `class` (`induced`, `pre-existing`, `undetermined: order-dependent`, `undetermined: unstable`, `undetermined: identity`, `undetermined: rerun-failed`), `selected`, `atCommit` and `atBase` (each re-run's `passed`, `failed` or `no_result`), `rerunError` when a re-run was stopped at its deadline, and `why` when not selected. Step 0 lists the baseline's failing ids only |
| `recordingMillis`, `queryMillis`, `recordings` | Step 0: the default's recording time, one query's time; with `--per-setting`, each recording-time setting's recording at the first commit (`setting`, `millis`, `state`: `recorded` or `failed` with `error`, `forks` when passed) |
| `decisions`, `selectedBy` | With `--per-setting`, per judged task: each decision by `<map>/<variant>` (`fullRun`, `fullRunKind`, `selected`, `known`), where `<map>` is `walk` (the step's own map), `c0` (the default's map of the first commit) or a recording-time setting's name, and `<variant>` is a `query.json` variant name with its flags sorted. Each failure's `selectedBy` says per key whether that decision ran it |

`replay.json` is derived from the rows alone: `version` (1), `key`, `judgedCommits`, `missed`,
`possibleMisses`, `recall` (`commitsThatBrokeATest`, `commitsWhoseFailuresWereAllSelected`,
`inducedFailures`, `inducedFailuresSelected`), `forced` (task runs per full-run kind),
`selectedShare` (`perCommit` with `selected`, `known` and `share` from 0 to 1, forced runs as 1;
`median`, `lowest`, `highest`), `notJudged` (`undeterminedFailures`, `undeterminedTasks`,
`unbuildable`, `unresolved`, `preExisting`), `settings` with `--per-setting`, and `conditions`.
`replay.md` is the same in prose.

`settings` (and `settings.md`, the same in prose): `rows`, the default first, then each measured
setting and, after the recording-time ones, `default rules, map recorded once at c0`; each with
`name`, `decision` (its key), `missed` of `inducedAtRisk`, `possibleMisses`, `judgedCommits`,
`testsRunMedian`, `shareMedian` (0 to 1), `forcedCommits`, `recordingCost`, `notJudgedCommits` (by
reason) and `notes`. `combined`: rows `A` and `B` with their `settings`, as a row, or with `absent`
and why. `notJudged`: each setting not measured, with its `reason`. `statement`: what a row with no
miss does not show.
`replay.lock` is held while a replay runs and names its process.

## Versions

| Constant | Version | Of | Bumped when |
|---|---|---|---|
| `MAP_SCHEMA_VERSION` | `7` | the map | A record written before could still look like a passing one while being wrong |
| `RAW_SCHEMA_VERSION` | `3` | a worker's raw records | The index columns, the record-id shapes or the outcome values change |
| `SELECTION_VERSION` | `1` | `selection.tsv` | The meaning of a field or the stamp changes |
| `DECISIONS_VERSION` | `2` | `decisions.tsv` | The meaning of a field changes. Adding a field is not a bump |

`doctor.json` carries its own `version`, the doctor payload version: 3. It is bumped when a key is
added, removed or moved, or its meaning changes; the wizard refuses any other.

The plugin and the agent ship in one jar, so they always agree with each other. Versions exist for
files left on disk by another release. Each reader refuses any other version, and a missing stamp,
rather than reading part of it:

- A map in another version is discarded and rebuilt by the next full run. See
  [Upgrading and your map](reference.md#upgrading-and-your-map).
- A worker directory holding records in another raw version, or with no `raw-schema-version`, fails
  the decode and leaves the previous map as it was.

The map and the raw records have separate version files because they are separate formats.
