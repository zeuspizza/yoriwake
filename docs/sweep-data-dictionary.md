# Sweep data dictionary

What a corpus sweep records, per project, per row and per arm, where each field comes from, and
which chart or decision it serves. A sweep starts only when every field below is filled on a dry
run.

The plugin gains no telemetry: every field is read by the harness from files the plugin and agent
already write, from Gradle's build events, or from `ps`. `None` always means "could not be asked"
or "does not apply", never zero. Figures derived from these fields carry the caveats in [benchmarks.md](benchmarks.md#caveats).

## Arms

- **Shared** (`results/<project>.json`, scratch `logs/<project>/`): the host's own test layout,
  as in every 0.1 sweep.
- **Shared, lighter 0.1.0 rules** (`sweep_corpus.py --arm full`; the reduced arm keeps its own):
  - **rows that ran everything run once** outside `TIMING_SUBSET`: `run.py --recall-only` takes a
    selected arm as the ground truth when it forced or, from 0.14, when its record left out no test
    and it ran every test of the unmodified baseline (`run.own_full_arm`), so the row has
    `full_arm_skipped: true` and no `full_seconds` (absent, never invented). Every other narrowed row
    runs both arms;
  - **stopping rule** `--narrowed-target 4`: a project draws targets in the reach-stratified order
    until 4 rows narrowed and induced a failure (`status: checked`, `narrowed_at_all`), or until
    its cap (`sweep_limit`, else `--limit 16`). The rule reads only arm sizes, the selector's
    outcome token and the full arm's failures, never a missed or caught test, so it cannot choose
    rows by their recall outcome (`run.counts_toward_narrowed_target`). On Actions a project's list
    ends one target after the later of the points where its last two full sweeps stopped counting,
    when both did (`sweep_corpus.list_limit`): the rows past it were measured and dropped.
- **Isolated** (`results/<project>.isolated.json`, scratch `logs/<project>.isolated/`): the map is
  recorded with `-Pyoriwake.isolatedCapture` (a fresh test JVM per class) and **`maxParallelForks`
  raised to the machine's core count** for that recording only (`isolated-forks.init.gradle`,
  stamped `capture_max_parallel_forks`). Selecting arms carry the flag too, and run the host's
  forks, as the plugin guarantees. `sweep_corpus.py` runs it after a project's shared arm
  (`--no-isolated-arm` to skip) as `run.py --isolated-capture --pair-with results/<project>.json`,
  on the full arm **only for single-JVM suites and `ISOLATED_ALSO`** (below); every other project
  writes a summary line `isolated arm: not run (multi-JVM suite)` or `(test JVM count unknown)`:
  - the **same rows**: exactly the shared file's rows that asked a question (`checked`,
    `no-effect`);
  - the **same ground truth**: each row reuses the paired row's full arm (`induced`,
    `full_distinct`, `full_seconds`, `full_arm`), marked `ground_truth_from: "paired"`; no
    baseline or already-failing run of its own;
  - refused when the paired file's `selector_digest` differs.
- **Isolated, paired, on Actions** (`sweep.yml`, input `isolated`: `paired`, the default of a
  `full` run, or `off`): every Gradle project, whatever its test JVM count. The record job records
  the second map last (`run.py --isolated-capture --recapture --capture-only`), inside what its
  six hours have left, and each slice asks it about its own rows after their shared arms
  (`--isolated-capture --pair-with <its shared slice> --shard K/N`). Only the selected arm runs
  again, and only where it can differ: each row first asks `yoriwakeExplain<Task>`, and a change
  that forces every test is not run, the paired row's full arm standing in for its selected arm
  (`selected_arm_from: "paired"`, `paired_decision: "forced"`, `decision_source: "explain"`); a
  row that runs says `selected_arm_from: "own"` and `paired_decision` `narrowed` or
  `unanswered`. From 0.14 a row whose shared row broke no test is not run where the answer narrows:
  it cannot show a miss. It says `selected_arm_from: "asked"`, holds the answer's tests as
  `decision_included` of `decision_rows`, and has no `selected_distinct` nor `selected_seconds`. Two
  exceptions run: one edit per project and arm, and every edit of a project with tests only the test
  JVM keeps, which the answer does not count (`shard.py`, `paired_always_run` in the accepted
  list). `merge.py --isolated` writes
  `<project>.isolated.json` beside the shared file and, in `sweep.json`, `isolated.<project>`:
  `status` (`ran`, `did-not-finish`, `not run`) with a `reason`, or `slices_measured` of `slices`,
  `paired_rows` of `shared_rows`, `asked_rows` of them only asked, and for each arm over the rows both
  measured `rows`, `narrowed`, `share_median` (the median share selected, from each row's decision:
  `run.decided_share`), `tests_run` and `selected_seconds` (both over the rows both arms ran; null
  when a row has no seconds), `recording_seconds`, and `missed`
  with its `order_dependent` part (missed tests that are also in the row's `order_dependent`). Those
  seconds are single untimed runs on shared runners. `sweep.json`'s `isolated_arm` is the best of
  those states: `ran` once one project has its file. A recording or a slice's second pass that
  fails or runs out of time costs the shared arm nothing: the slices' shared rows are uploaded
  before the second pass starts. Not covered: the slices start when the record job ends, so they
  wait for the second recording, and a runner lost during it loses the project's slices, as one
  lost during the commit replay does. A Maven project has no isolated capture.
- **Budget, paired, on Actions** (`sweep.yml`, input `budget`: `off` by default, `paired` in the
  release check; `results/<project>.budget.json`, scratch `logs/<project>.budget/`): the record job
  records a third map with `-Pyoriwake.isolatedCaptureBudget=2x` over the shared one, before the
  isolated recording discards it (`run.py --isolated-budget 2x --capture-only`): the first budgeted
  recording after a shared one, the plugin picking from the shared map. A pick of no class is
  refused, as it would have recorded shared. Each slice then asks the budget map about its rows
  last (`--isolated-budget 2x --pair-with <its shared slice> --shard K/N`), as the isolated arm
  does; `merge.py --budget` writes `<project>.budget.json` and `budget.<project>` and `budget_arm`
  in `sweep.json`. The picked classes run in as many JVMs at once as the measured task's own
  `maxParallelForks`, read from the shared recording's log and passed as
  `-Pyoriwake.isolatedCaptureForks`; a sweep before 0.14 left that setting at its default of 4. The
  header stamps `capture_budget`, `capture_max_parallel_forks`, `capture_picked_classes` and
  `capture_picks`. Gradle only. With `budget_recordings` above 1 (`--budget-recordings N`) the
  budget map is recorded N times in a row on one commit, each over the last, under `replay_only`
  too; an empty pick is then kept rather than refused, and a slice refuses to measure rows on it.
- **Fail-fast order, on Actions** (`sweep.yml`, input `ordered`: `off` by default; `run.py --ordered`):
  each edit of the shared arm that narrowed and broke a test runs its selected tests once more with
  `-Pyoriwake.failFastOrder`, after its other runs, on the same edited tree and from the map the row
  started from. Since 0.15 every selecting run, this one included, starts without the task's binary results,
  from which Gradle takes the classes that failed last and runs them first; before, a row after a red one
  started with that one's, so test times are not comparable run by run across the two. What it finds is
  in the row's `ordered` alone, and `merge.py --ordered` sums it in
  `sweep.json`'s `ordered`; no recall figure reads either. Gradle only: a Maven report gives no
  test's time. Off, no build and no field is other than before the option existed. `sweep.json`'s
  `ordered`: `rows` that were for it; `not_run`, of those, by status and reason; `timed_out`, by project, those
  that ended at the project's own time limit, in `rows` and no other count; `orders`, the others by
  what the plugin said; `timed_rows` and `timed_projects`, those the plugin ordered, whose two runs
  held the same tests and both failed one the edit broke, which alone are in `default_seconds_median`,
  `ordered_seconds_median`, `ratio_median` (of each row's ordered time over its default one, where that
  is above 0), `sooner` and `later`; and by project `not_shown`, `shown_only_ordered` and `failed_only_ordered` (`[target,
  tests]`) and `ran_other_tests` (targets whose two runs held other tests).
- **What measured nothing** (`sweep.json`'s `not_measured`, from `merge.py`): one entry per
  planned project and arm (`shared`, `isolated`, `budget`, `replay`) that measured nothing, also
  per slice where the rest of the arm did: `project`, `arm`, `slice` (`k/n`, null for the whole
  arm), `status` (`not-measured`, or `by-design` for a skip that is no failure: a Maven project's
  isolated and budget arms, the isolated arm of a project whose file sets
  `isolated_capture_skipped`, the budget arm of a project whose file sets `budget_capture_skipped`
  or whose last budget pick named no class,
  once for the project, a replay of a project with no upstream history, a fixture or a Maven
  project), `cause` and `cause_detail` (at most 300 characters, or null). The cause is what the
  arm's job wrote where it wrote one (`record-failed`, `fails-only-with-yoriwake` where the first
  build failed so and the recording after it too, `recording-failed` with the exit and the
  last line `run.py` printed, `out-of-time`, `too-few-minutes`, `slice-failed`, `replay-failed`,
  `maven`, `skipped` with the file's reason, `empty-pick`, `no-paired-rows` for an isolated or
  budget slice whose shared slice gave no row a ground truth, with the paired rows' statuses),
  else what the merge reads: `no-outcome` (no file
  says how the arm ended; a project declared missing has its reason as the detail),
  `upload-failed` (the arm ran and its file did not arrive), `not-merged` (its files are under
  other stamps or cannot be read), `not-replayed` (`commit-replay.json`'s reason). A project declared missing has one entry per planned arm. A
  completion keeps the earlier sweep's entries for the projects it did not re-run, and for a
  merged project it re-ran (one with an isolated or budget entry `not-measured`) that failed again.
  Status `project-broken`: the project reaches its tests neither with yoriwake nor without, so none
  of its arms ran; the project is in `missing` too, the release is PARTIAL and the run is not red
  for it, but for a reduced arm, which is refused short of a member. Status `expected`, with the file's
  reason in `expected_because`: the budget recording (never a slice) of a project whose file sets
  `budget_recording_may_lack`, when its cause is `too-few-minutes` or `out-of-time`; the run warns, and a
  completion may re-run it as a `not-measured` one. `budget_recorded` lists the projects that set the key
  and whose budget recording is there, so the key can go. Any other entry than these
  and `by-design` makes the run red and its release PARTIAL; `missing` stays as it was. Absent
  from a sweep merged before the field existed.
- **Clean first builds** (`sweep.json`'s `first_builds`, from `merge.py`): each merged project's
  `first_build` header field, below. One `fails-only-with-yoriwake` makes the run red after its
  release is written; the project's rows stand. The merge gives `known-failures-with-yoriwake` instead, with
  `known_because` (`{class: reason}`), where each build with yoriwake ended through failing tests alone, all of them
  named in `failed_tests` and of a class, or nested in one, that the project's file lists in
  `first_build_known_failures`; the run then only warns. A run with `replay_only` does not report them.
  Absent from a sweep merged before the field existed.
- **Recall, split** (`sweep.json`'s `recall`, from `merge.py`): the shared arm over every merged
  project, fixtures included: `changes` where a miss was possible and the failures `induced` on
  them (`full_failures`), `missed` over every row, its `order_dependent` part (missed tests also in
  the row's `order_dependent`, each of which passed alone against the same mutated tree), `other`
  (`missed` less `order_dependent`), `undetermined` (`undetermined` plus `shared_key`), and `not_reached`,
  over every row and in neither `missed` nor `induced` (since 0.15; absent reads as 0). Nothing else
  is subtracted: `missed` is the whole count, the split names its parts. `readme_charts.py
  --headline` prints the same split over the projects it is given. A completion recomputes it over
  both runs' projects. Absent from a sweep merged before the field existed.
- **Short lists** (`sweep.json`'s `short_lists`, from `merge.py`): each project whose list ended before
  its own `sweep_limit` and without reaching the narrowed target, `[edits, limit]`; the run page names it.
- **Unstable tests** (`sweep.json`'s `unstable`, from `merge.py`): per project, the tests induced
  on changes to 3 or more distinct source files (the target before its first `::`) and run and
  passed by the selected arm on at least one of those rows (`ran_but_passed`), every row of the
  project counted, forced ones included; a project with none is left out. Within one sweep only.
  A report: such a test stays in `missed`, in the failures induced and in every figure; the run
  page lists it and the headline tags it.
- **Setup errors fail fast** (from 0.2): every row and the preflight start from the
  untracked and ignored files present when the checkout was prepared plus those the capture wrote
  (`logs/<project>/untracked-snapshot.json`); files a baseline or an earlier row wrote are removed,
  never anything under `.gradle/`, `.kotlin/`, `.git/` or a build directory beside a build script
  (`--no-untracked-reset` only reproduces a 0.1 row). A **preflight** then selects a behaviour-neutral
  edit (a comment on the `package` line of the first `body` target's source). If it, or three forced
  rows in a row, force as `unmappable-paths` or `map-unusable` with one reason naming nothing the
  change touched, the project stops: `project_outcome: setup-forced`, `run.py` exits 3, and
  `sweep_corpus.py`, `corpus_state.py` and `readme_charts.py` list it as failed and count none of
  its rows. A resumed setup-forced file starts fresh. A project whose tests or build write into
  its checkout during the capture is fixed in its project file's `flags`: a task left out, or
  `bench/guest-tests.init.gradle` with the test classes to leave out (`-Dyoriwake.harness.testClassExcludes`)
  or the test JVMs' system properties (`-Dyoriwake.harness.testSystemProperties`).
- **Timing cap** (from 0.2): a `TIMING_SUBSET` project runs `--timing-cap 8`: its first 8
  rows in the draw order run both arms whatever they decide (`timed: true`); later rows run as
  under `--recall-only`. Chart 2 draws timed rows only, states the cap in its title, and refuses
  to pool files timed under different caps (or none) unless `--pool-timing-caps` is passed.
- **Complement ground truth** (`run.py --ground-truth`, default `full`): on an untimed
  narrowed row the ground truth may come from the **complement**, every test class holding a test
  the selection dropped, run whole through the full arm's init script; the row's truth is then the
  selected arm's and the complement's outcomes together. `check` runs the full arm beside it on
  every such row and compares them; `auto` runs the complement alone except on a check row: the
  first 2 untimed narrowed rows, a dropped class that ran after a shared-JVM-kept class in one
  capture JVM, a project an earlier sweep or the baseline repeats flagged, a single-JVM suite (its
  isolated arm pairs), 1 in 8 by the target's hash, or a row whose failures are not keyed per
  method. A complement costing over half the unmutated suite's time
  (`logs/<project>/suite-profile.json`) runs the full arm. One disagreement under `auto` turns the
  complement off for the project and re-measures its complement rows with the full arm
  (`remeasured`). `auto` is enabled only after a replay of the complement over the 0.1 rows and
  `controls.py --ground-truth auto` both pass.
- **Cost** (`bench/cost.py`): `sweep_corpus.py` prints and appends to
  `sweep-summary.jsonl` a projection before the sweep (`cost_projection`: per project, from its
  last results file or its qualification run) and a report after it (`cost_report`, `cost_total`:
  hours per family and per row where a miss was possible, split by ground truth and timing).
  Neither moves a cap or stops a sweep; follow-up re-runs are in neither.
- **Reduced arm from 0.2**: its timing-subset member (grpc-java) runs `--timing-cap 8`,
  the others `--recall-only`, and all three `--ground-truth check`, so every untimed narrowed row
  carries both the complement and the full arm. `assert_recall.py --against <0.1 file> <file>`
  compares recall outcomes on full-arm truth, refuses `complement` rows, and names a difference
  whose 0.1 reason lists a path the reset removed as the reset's.
- **Planted-miss controls** (`bench/controls.py`): the plugin is built in a scratch clone with
  `controls.PLANTED_MISS` applied (a narrowed run drops every test it selected through coverage),
  and the fixtures `demo`, `demo-kotlin` and `order-dependent` are swept against it with `run.py
  --control` into `results/control/` (scratch `logs/<project>.control/`, its own map stamp and
  evidence). Every project must report a miss; `corpus_state.py` and `readme_charts.py` refuse a
  file holding a `control` row. `--set` runs a named set's control into `results/control/<set>/`:
  `pool/v1` (demo, demo-kotlin) and `revert/v1` (spring-framework's spring-beans) under the same
  plant, where every family must report a miss on some project (pool/v1's fixtures ask body and its
  own families but `groovy-body` and `scala-body`; `--corpus` asks those two, aliased, constant,
  renamed and schema on moshi, okhttp, grails-core and kafka-streams-scala, drawing only those with
  `run.py --families`). A family with no row that narrowed and induced a failure cannot show a miss:
  it passes as UNCONTROLLED, printed with its reason, only when `controls.UNCONTROLLED` declares it
  (`renamed`, `schema`), and fails otherwise; `forcing/v1` (demo, demo-kotlin; `--corpus`: ktlint
  for `dependency-revert`) under `planted_no_force()`, which reads every forcing family's paths as
  unread, and with `NO_FORCE_RULES` (the classpath-files and environment refusals that force those
  rows behind the path rule) off, where every family's row must narrow as the harness detects it, a
  family a test reads the file of (`READ_BY_A_TEST`) must report a miss, and the families only asked
  to narrow are printed, with any of their rows whose failing test coverage selected; and
  `neutral/v1` (every demo fixture, no plant), whose null change must be a full run of kind
  `empty-change-set` that ran tests and whose neutral edit (the preflight's comment) must induce no
  failure and report no miss. `run.py --shapes neutral/v1` runs only with `--control`, and
  `--control` runs on a corpus checkout only for `revert/v1`, `forcing/v1` and `pool/v1`, its map
  stamped `shared-control`. `--verdict` judges a leg's results files on disk without running it.
- Both arms write one map directory per task. `run.py` re-captures when the map on disk was
  recorded by the other arm (`jvm-mode.tsv`) or has another schema than the checkout's
  `AgentContract.MAP_SCHEMA_VERSION`.

### The subsets, fixed in `sweep_corpus.py`

Constants, not computed per run, so the sample cannot drift between sweeps.

**`TIMING_SUBSET`, paired times** (both arms on every row; from 0.2 on its first 8 rows): five projects spanning suite length,
each with rows that narrow, from the last results files' median `full_seconds`.

| project | median full arm | tests | rows narrowed | why |
|---|---|---|---|---|
| grpc-java | 6 s | 1,536 | 8 of 16 | short end |
| apache-groovy | 24 s | 1,102 | 10 of 11 | 15 test JVMs: the multi-JVM case |
| mockito | 48 s | 2,356 | 12 of 16 | |
| spring-boot | 85 s | 3,682 | 8 of 13 | the configuration-cost case |
| rxjava | 181 s | 13,921 | 14 of 16 | the largest suite |

iceberg (1,039 s) is the longer end and was left out on price: 17 minutes per forced row's second
arm. bitwarden-android (626 s, Android) was timed until 0.13 and left for the same reason: 6.5
runner-hours a sweep. **A time-saved figure is drawn from these five only.** A `recall_only: true` file still times
its narrowed rows, and a median over them leaves out every forced row; `bench/readme_charts.py`
skips those files in chart 2.

**Isolated arm.** Runs where the shared results file's `capture_facts.map_task_facts.workers` is 1
(one test JVM recorded the task's map: every test shares one JVM's state, and the shared-JVM rule
widens most), plus `ISOLATED_ALSO`: opentelemetry-java, spring-framework, spring-boot-webmvc-test
and micrometer (the four modules isolated capture was first measured on, so the figure reads against
that measurement) and spring-test (three engines in one JVM). From the last maps, the single-JVM suites
are armeria, demo-android, grpc-java, iceberg, junit5, kestra, kotlinx-serialization, micrometer,
micronaut-core, mockito, mockito-junit4, moshi, okio, opentelemetry-java, spring-boot,
spring-framework and spring-security (kotest and mockk too, unpriced); the sweep reads the count
from its own capture.

### The target

A project stops drawing once 4 of its rows narrowed and induced a failure. At 4 a sweep still keeps
almost every row where a miss was possible; counting narrowed rows whether or not they induced a
failure would save more hours and keep fewer of those rows.

## Results file header (one per project and arm)

| field | source | serves |
|---|---|---|
| `capture_mode` | the arm run.py was asked for | every per-arm comparison |
| `capture_budget`, `capture_picked_classes` | `--isolated-budget`, and the classes the plugin's pick (`isolated-pick` in the map) named; None on the other arms | the budget arm against the shared one |
| `capture_picks` | one entry per budgeted recording, in order: its picked `classes` (sorted), its pick's `isolated_wall_seconds` and `predicted_extra`, `in_test_task` (whether the test task ran the picked classes itself; false also where none was picked, and the recording's log says why where a second task ran them), `isolated_forks` (how many of their JVMs were allowed at once, as the recording's log says: the build's own count, or the machine's cores where fewer; a lower `org.gradle.workers.max` still holds, unrecorded; None where none was picked, and absent before 0.14), the `recording-wall` record after it (`shared_wall_seconds`, `budgeted_wall_seconds`, `wall_isolated_seconds`; the record's budgeted figures are the last recording's whose isolated task ran, so they belong to this one only when `wall_isolated_seconds` equals `isolated_wall_seconds`) and the invocation's `capture_seconds`; None on the other arms | whether the pick holds from recording to recording, and within its budget |
| `first_build` | the project's first build of the sweep: clean, with yoriwake applied, no arm chosen and the project's own configuration cache setting; also the discarded run that warms the daemon. `status` (`ok`; `fails-only-with-yoriwake`; `fails-without-yoriwake`; `passed-again`, a test that failed once in three builds; `undecided`, a dependency that did not resolve, a task the build lacks, or a build without yoriwake that was killed or ran no measured test), the `seconds` of each build made (`with`, `without`, `again`), and for any but `ok` the `phase` it failed in (`before-tests`, `tests`) and its `cause`. In phase `tests`, `failed_tests` names the tests that failed (`class::name`) in each build with yoriwake that did not pass, by the build's label; null where the build did not end through failing tests alone, or where the names read are not as many as Gradle counted, as always for Maven; absent before 0.15. Also in the scratch directory's `first-build.json`, for a run that stopped before its results. `capture_seconds` follows a build that loaded yoriwake into the daemon since this field exists, and one that did not before it: recording overhead is not comparable across the two. None on a paired or control arm, and before the field existed | whether a fresh checkout builds with yoriwake, which no later build of a sweep can show |
| `capture_max_parallel_forks` | the isolated arm: `--isolated-forks` (default: cores), never above `max_parallel_forks`; the budget arm: the measured task's own `maxParallelForks`, which its picked classes' JVMs are held to as well, None before 0.14, when up to 4 of them ran at once whatever the build's count; None on the shared arm | overhead shared vs isolated (the isolated figure is not the host's layout); which count a budget figure holds for |
| `max_parallel_forks` | the project file's cap on every build's test forks, both arms and every phase alike (`fork-cap.init.gradle`, which only lowers); None: the guest's own forks | which files ran fewer forks than the guest's CI would |
| `paired_with` | `--pair-with`; each row is matched to its paired row per mutation, `(target, kind, index)`, and a paired file holding one mutation twice is refused (files written before 2026-10-08 matched by label, so two declarations of one name could take each other's ground truth) | provenance of the isolated rows' ground truth |
| `rejected_mutations` | the compile gate's rejections as `[target, kind, index]`, beside the labels in `rejected_targets`; None before 2026-10-08 | resume: a rejected declaration does not skip its namesakes |
| `revert` | `revert/v1` only: the census window and classifier, eligible commits per stratum, not-eligible counts by reason, rejections as `[target, reason, variant, census labels]` and counted by reason and label, and per inverted label the rows, the miss-possible rows and whether the shape is reached | published beside a revert figure; no rejection ceiling applies |
| `forcing` | `forcing/v1` only: `population` (`flag-on` when a narrowing flag is in `flags`, else `flag-off`), `rows_per_family` (a number; under `--narrow-dependencies` `{"dependency-revert": 4}`, the one family drawn; under `--narrow-line-only` 4 for each line-only family), the dependency reverts' window, eligible count and not-eligible counts by reason, and rejections as `[target, reason]`; under `--narrow-line-only` also `line_only_reverts` (window, eligible, not eligible by reason), `line_shifts` (`targets`, `debug_touched`) and `jvms_seeing_everything_first` (`[JVMs whose first touch of every class precedes their first test, JVMs recorded]`, None without `debug-touch.tsv`) | a forcing figure; flag-on rows are never pooled with flag-off ones; no rejection ceiling applies |
| `narrowed_target` | `--narrowed-target` of the invocation that last wrote the file; None = no rule | sample definition (rows carry their own) |
| `recall_only` | `--recall-only` of that invocation | true: rows that ran everything ran once, no time-saved figure from this file |
| `ground_truth_mode` | `--ground-truth` of the invocation; None in older files | which rows could have taken a complement |
| `complement_switched_off` | `{at, disagreements}` when a check row disagreed under `auto`; None otherwise | the complement is off for this project |
| `control` | true on a planted-miss control run (`--control`); None in older files | every reader refuses it |
| `control_families` | the families a pool/v1 control drew from (`--families`); None is every family | a control's |
| `timing_cap` | `--timing-cap` of that invocation; None = every row of a timing sweep was timed, and every older file | which timing sample a paired-time figure pools |
| `capture_seconds` / `baseline_seconds` | wall clock of the capture and uninstrumented baseline builds (isolated: baseline copied from the pair) | recording overhead shared vs isolated; chart 2 x-axis (suite length) |
| `capture_arm`, `baseline_arm` | arm record (below) for those two builds | peak memory with agent recording vs without agent; test JVM count |
| `capture_facts` | map right after capture: `map_schema_version`, `map_capture_mode`, `map_jvm_modes`, `map_bytes`, `map_raw_bytes`, `map_task_facts` | map size on disk; forks and framework; which mode wrote the map |
| `capture_touch_all_reasons` | `raw/*/touches.tsv`: count of `all` lines by cause, plus `lookup *` | whether the native-library, child-process and class-loader rules fire in real suites (corpus coverage) |
| `capture_raw_bytes_kept`, `capture_raw_archive` | the capture's raw records, `.exec` included, archived once per capture | offline replay and later questions |
| `environment` | OS, release, arch, cores, memory, Python; Gradle from the wrapper properties beside the wrapper used; the project's `daemon_java_version` and `daemon_jvmargs`; the checkout's map schema | environment line of `docs/benchmarks.md` |
| `evidence` | `logs/evidence/<project>-<arm>.tar.gz`, path and bytes | raw evidence kept |
| `project_outcome` | `measured`, or `setup-forced` when the preflight or three forced rows stopped the project; None in older files | every reader: a setup-forced project is failed and in no figure |
| `setup_forced` | `{reason, at: preflight\|rows, rows}`: the decision's untruncated reason and the rows that showed it; None otherwise | the finding to file and fix |
| `preflight` | the preflight's `target`, `line`, `untracked_reset`, `decision_outcome`, `full_run_kind`, `decision_reason`, `seconds`, `setup_forced`, or `skipped` with why; absent on `--only-target` and `--pair-with` | whether the setup forces before any row is drawn |
| `untracked_reset` | false under `--no-untracked-reset`; None in older files | population boundary |
| `baseline_repeats`, `baseline_repeats_answered`, `baseline_removed` | how many runs of the unmodified suite were asked for (default 3 from 0.14, 2 before), how many beside the baseline answered, and each test one of them failed with the runs it failed in: `first-build`, `recording`, `baseline`, `repeat-<n>` (before 0.14 the repeats alone, as numbers). From 0.14 the first build and the recording count as two of them while they agree with the baseline; one that failed a test the baseline passed brings a repeat without yoriwake. Only `baseline` and the repeats decide the already-failing set | which tests no row asks about, and which failed with yoriwake alone: the run page names them |
| existing: `plugin_commit`, `selector_digest`, `commit`, seeds, grammar, `flags`, `staged_sources`, `targets_available`, `mutations_rejected`, `map_*`, `daemon_uptime_at_start` | unchanged | freshness, sample definition |

## Row (one per mutation; per replayed commit in files the retired `--replay` wrote)

| field | source | serves |
|---|---|---|
| `selected_distinct`, `full_distinct` | JUnit XML of each arm: distinct XML keys on every row, whatever its `result_keys` | **chart 1** share distribution; summary table "tests run per change" |
| `ci`, `full_ci` | on CI, the runner, run id, attempt and job that measured the row; `full_ci` only on a paired row, the job its borrowed full arm ran in; None off CI | which machine a ratio's two arms shared; a sharded sweep's rows come from several jobs |
| `selected_seconds`, `full_seconds` | wall clock per arm | **chart 2** time saved; summary table "time saved" |
| `selected_arm`, `full_arm` | arm record (below) | fixed overhead; peak memory selecting vs recording |
| `decision_outcome`, `full_run_kind`, `refusal_kind`, `selected_verdicts`, `decision_included`, `decision_matches_arm`, `decision_writer` | the agent's `decisions.tsv` parts | refusal kinds; classification gate |
| `narrowing_cause`, `narrowing_cause_detail` | the selected arm's decision record and the two arms' test counts (a complement row's full count is the suite's); on a paired forced row, the explain task's kinds; None in older files | why the row narrowed or not; the sweep page's "Why rows did not narrow" table. Tokens below the table |
| `rules_basis`, `forcing_kinds`, `rule_counts`, `coverage_only_included`, `coverage_only_digest` | the record's `#+` rule lines and notes | per-rule counts; selection beneath a refusal |
| `induced_rules` | every induced failure (`class::name`) -> union of rule tokens of the decided tests with that name (a per-method key through its first segment, the template, factory or feature); None = the record never saw it | **optimistic-mode per-rule analysis**: which failures a rule set without X would miss |
| `shares_jvm_included` | `selected_verdicts["included/SHARES_JVM_WITH_CHANGE"]` | how much the shared-JVM rule widens; shared vs isolated |
| `decision_write_failures` | count of the agent's `could not write decisions.tsv` lines in the selected arm's log; > 0 makes the record absent | item 2 below: a lost record never reads as the task's answer |
| `decision_rows`, `decision_covers_arm` | rows decided vs `selected_distinct`; False = the record describes fewer tests than ran | a silently overwritten record (the case the log line cannot see) |
| `missed`, `order_dependent`, `nondeterministic`, `undetermined`, `container_failed`, `fails_unmutated`, `ran_but_passed`, `induced` | existing recall pipeline; `class::name` on the row's `result_keys` scheme -- per method, `name` is the template, factory or feature above the test, then its display name, joined by ` > ` (escaped inside a name), and equals the XML key where nothing sits between class and test. An inherited nested test is named by the class that declares it, as in the XML, and its `name` starts with the class it ran under: `p.BaseTest$Inner::class p.SubTest$Inner > i` | **recall / missed failures with cause** |
| `shared_key` | induced failures the selected arm ran only under a key that may stand for another test (`run.shares_a_key`: no single method named, a class the record did not keep whole, a row that could have narrowed), or in a class the record excluded whole. The baseline, the re-runs and the control arm ask the same rule | neither missed nor clean, like `undetermined`; still in `full_failures` |
| `not_reached` | induced failures whose test the trusted record selected, where the selecting build ended at the project's own time limit (Gradle's `timeout` on the test task) before it ran: the record kept the test's class whole, or the name is exactly one plain method of the class and that one was selected. A method the record does not know, in a class of plain methods alone, is not settled by it. Every other failure of such a row that did not run stays in `missed`, one the record left out first; empty on every other row, absent before 0.15 | neither missed nor caught; still in `full_failures` |
| `result_keys`, `result_keys_fallback` | `per-method` when every comparison the row made (arms, baseline, re-runs, control arm) had both builds' complete per-method outcomes, else `xml`, with the first comparison that fell back and why; absent on rows before 2026-10-08, which matched XML keys without the shared-key rule | which population a recall row belongs to (published numbers 3d) |
| `collapsed_induced` | induced failures whose per-method key two tests with different own names produced in these builds; empty on `xml` rows; absent before 2026-10-08 | `--pair-with`: a paired per-method row passes its collapses to the isolated arm, which cannot see them from its own selected run; a per-method row without it is paired on XML keys |
| `unsettled_induced` | induced failures whose XML key the unmutated tree fails too, where several classes run the nested test that key names, so nothing says which failure is new: in `shared_key`, or in `missed` when none of them ran, never subtracted as failing before; only where the baseline or an arm lacks per-method outcomes; absent before 2026-12-22 | `--pair-with`: the isolated arm subtracts no baseline of its own, so it takes these from the paired row |
| `failure_names` | the scheme `induced` and the lists beside it are named on, `per-method` or `xml`; `result_keys` may say `xml` where only a later comparison fell back; absent before 2026-12-22, when a per-method name did not hold an inherited nested test's runner | `--pair-with` and the offline replays: how to read a failure's name |
| `unreported_nested` | the nested classes the decision record holds that neither arm's report names: inherited, and reported under the class that declares them; None without a trusted record; absent before 2026-12-22 | `--pair-with`: the isolated arm's reports hold only what it selected, so they cannot tell an inherited class from one left out |
| `decision_included_leaves` | `decision_included` without containers: included ids that prefix no other recorded id; absent before 2026-10-08 | `decision_vs_arm_gap` |
| `container_failed` | misses on a narrowed row named `initializationError` or `executionError` (a class that could not start, or whose `@AfterAll` or extension failed), with an optional `[target]` suffix; `executionError` from 2026-10-08 | neither missed nor clean: no test method ran under the name, and a re-run of the class cannot decide it |
| `change_files`, `change_modules`, `change_classes` | mutation: 1/1 and the agent's `input.yoriwake.change.classes` note; replay (the retired `--replay`): `git diff --name-only`, modules as the first path segment (a heuristic) | change shape |
| `widest_windows` | top 5 changed classes by tests at or after their first touch (`first-touch.tsv`, `positions.tsv`; `*` counts for every class) in the map the arm read | "what widens your selection" report decision |
| `map_schema_version`, `map_capture_mode`, `map_jvm_modes`, `map_bytes`, `map_task_facts` | the map snapshot the selecting arm read (a forced arm re-records it, in shared JVMs) | per-arm label; map size |
| `raw_bytes_kept` | raw records of the selecting arm, without `.exec` unless `--keep-exec`; None when the arm recorded nothing (a narrowed arm does not) | raw evidence |
| `ground_truth_from` | `own` or `paired` | isolated arm provenance |
| `narrowed_target` | `--narrowed-target`; None on a row drawn without the rule, and on the isolated arm, whose rows are the paired file's | sample definition |
| `full_arm_skipped` | true when `--recall-only` took a selected arm that ran everything as the ground truth; `full_seconds` is then None | which rows carry a paired time |
| `full_arm_rule` | why: `forced`, or `nothing-left-out` (narrowed, its record left out no test, and it ran every test of the unmodified baseline); `baseline-tests-not-run` or `disagreed-before` on a row whose record left nothing out and whose full arm ran all the same: its run lacked a test of the unmodified suite, or its two arms disagreed on a test in one of the last two sweeps; None otherwise, on a paired arm, and before 0.14 | where the ground truth comes from |
| `selected_arm_from`, `paired_decision`, `decision_source` | on a slice's paired arm: `own` (it ran), `paired` (forced: the shared row's full arm stands in) or `asked` (not run: its shared row broke no test); what the explain answer said; `explain` where the decision fields hold that answer | which rows of an arm ran: only those have `selected_distinct` |
| `ground_truth` | `full`, `complement` or `complement+full` (a check row: the full arm is the truth, the complement compared); a paired row carries the shared row's; None in older files, which reads as `full` | every recall figure states its mix (`assert_recall.ground_truth_line`) |
| `ground_truth_rules` | why the full arm ran beside or instead of the complement: `check-mode`, `first-rows`, `paired-arm`, `shares-jvm`, `order-dependent-project`, `sampled`, `keys`, `cost`, `unpriced`, `unnamed-class`, `nothing-dropped`, `switched-off`, `complement-failed`; empty when nothing chose | the controls' shared-JVM condition; the adoption review |
| `complement_classes`, `complement_seconds` | classes the complement ran, and its wall clock; None when none ran | cost report |
| `complement_disagreements` | each test the complement and the full arm judged differently (`induced` or `ran-but-passed`), both verdicts; None when nothing was compared | the switch-off |
| `remeasured` | true on a row measured again with the full arm after a switch-off | |
| `full_distinct` on a `complement` row | the unmutated suite's size from the suite profile | narrowing share |
| `ran_but_passed` on a `complement` row | None: not measured | |
| `control` | true on a planted-miss control row; None in older files | refused in every figure |
| `gate_seconds` | the compile gate since the last accepted row, rejected draws included; None in older files | cost projection and report |
| `ordered` | with `--ordered`, on a narrowed row of the shared arm whose edit broke a test: `status` (`ran`; `not-run` with `why`: a Maven project, the row's re-runs took its edit back, its selecting run ended at the project's own time limit, no time left in the job; `timed-out`, the ordered run ended at that limit, whatever results it left; `stalled`, `no-tests`, `no-times`, `failed` with the error as `why`), `order` (`fail-fast`, or the plugin's reason after `off: `; `this run does not narrow` where a tracked file the row's full run wrote counts as a change), the invocation's `seconds` (absent where none ended), `first_failure_seconds` of both runs (`default`, `ordered`: from the start of that run's first test class, its set-up included, to the end of the first test that failed of those the edit broke, over every test JVM, from Gradle's own test events; None when none failed), `ran_only_default` and `ran_only_ordered` (tests one run held and the other did not), `not_shown` and `shown_only_ordered` (the edit's failures only one order showed: never a missed test), `failed_only_ordered` (failures of the ordered run alone that are neither the edit's nor the unmodified suite's: a test that depends on its order, or flaky; absent before 0.15). Absent on every other row | how much sooner the order shows a failure, and what it hides |
| `followup_seconds` | the isolated re-runs a miss triggered; None in older files | left out of every cost figure |
| `revert_commit`, `census_labels`, `revert_labels`, `revert_stratum` | `revert/v1` (`revert_commit` and `census_labels` on `forcing/v1`'s `dependency-revert` rows too): the reverted commit, its census labels, the same labels as the revert makes them (an added member or file becomes a deleted one; labels of paths the row left in place are dropped) and its stratum (`single-file`, `several-files`, `several-modules`) | a revert figure per shape; "not reached by revert/v1" |
| `revert_variant`, `revert_scope` | `revert/v1` only: `main` (main code under the roots) or `full` (the measured module's tests too, after a test-compile failure); the commit's paths the row did not revert | what a revert row changed; `change_files` and `change_modules` count the reverted tree |
| `timed` | whether the row's two arms are a paired time: false under `--recall-only`, past the timing cap and on a paired arm; None in older files | chart 2's sample |
| `untracked_reset` | the untracked and ignored files removed before the row (often `[]`); false with the reset off; None in older files | a 0.1 row that forced on a file an earlier run wrote may narrow from 0.2 |
| existing: `replay`, `full_run_reason`, `map_capture_commit`, `map_records`, `map_attributable`, `*_conditions`, `reachability`, `sweep_limit` | unchanged | replay, freshness, machine load |

The cause tokens (`narrowing_cause` on a sweep row, `cause` on a history row), one per row:

- `narrowed`: the selected arm skipped at least 5 % of the full arm's tests.
- `refused:<refusal-kind>`, `forced:<full-run-kind>`: the record's refusal or forcing kind; the
  detail is its reason, up to 300 characters. For `forced:no-coverage-for-changed` it starts with
  the checks that refused to leave a changed class out (`constant, kotlin: the map has ...`).
- `wide:<rule>`: the record narrowed and the arm still skipped under 5 % of the tests; the rule is
  the `#+` rule the most included tests carry, else the included reason with the most tests; the
  detail `<n> of <included>` tests.
- `not-applied`: the record excluded tests and the build ran them all; the detail `<included> of
  <decided> included`.
- `not-requested`, `not-decided`, `complemented`: the record's outcome `selection-not-requested`,
  `not-decided`, `complemented`.
- `writers-disagree`: the record's parts named different outcomes; the detail lists them.
- `unknown`: a record with no outcome note.
- `no-record`: no fresh decision record after the selecting run, and no decline line in its log.
- `declined:<kind>` (history rows): no decision record because the plugin declined (it writes none
  then), `<kind>` the token of its console line: `maven-version` for a whole Maven build, else the
  kind most declined names carry; the detail is the build-wide line or the declined names. On a
  row that has records, each declined name joins `causes` instead.

The sweep page counts only rows that carry decision fields; a row set apart before its record was
read (`invalid`, `stalled`, a failed build) is not in its cause table.

## Arm record (`capture_arm`, `baseline_arm`, `selected_arm`, `full_arm`)

Written by `run.gradle` for every build, keyed by its log path.

| field | source | caveat |
|---|---|---|
| `test_jvms` | distinct `Gradle Test Executor` processes seen by `ps` | JVMs living under 0.5 s can be missed; read with `rss_samples` |
| `peak_test_jvm_rss_mb`, `peak_total_test_jvm_rss_mb` | max RSS of one test JVM, and of all at one sample | RSS, sampled at 2 Hz, a lower bound. **Peak memory with the agent**: selected and full arms, capture; **without**: baseline (no init script, no agent) |
| `test_java_version` | `release` file of the JDK the worker ran | |
| `tasks.test_task_seconds`, `tasks.decode_seconds`, `tasks.before_first_task_seconds`, `tasks.after_last_task_seconds`, `tasks.tasks_executed` | `task-times.init.gradle` build-event listener | **fixed overhead**: before-first-task is handshake plus configuration |
| `plugin.configure_millis`, `plugin.git_millis`, `plugin.git_calls` | `-Pyoriwake.internal.counters` on init-script arms | the plugin's own configuration and git cost; git None on a run that asked git nothing, and on a recording run, whose git calls are inside the reading of the working tree and not counted |
| `decision_write_failures` | log line count | |
| `network_retries` | 1 when the build failed on a dependency download alone and ran once more after a pause, else 0; the first attempt's log is kept as `<name>.network-1.log` | the record and its timings describe the rerun; a rerun usually falls in a module's first build, before the timed arms |

## Maven files (`build = "maven"`)

A Maven project's file has every field a Gradle one has. Where the Maven side cannot fill one, it
is null for the reason given here, never a figure borrowed from another meaning.

| field | source | serves |
|---|---|---|
| `build_tool` | `maven`; absent on a Gradle file, which every reader takes as `gradle` | `compare_results.py` refuses to compare two build tools |
| `maven_digest` | digest of `maven/src/main` and `maven/build.gradle.kts` at publish, beside `selector_digest` (which a Maven file carries too, unchanged in meaning) | freshness: the resume, `merge.py`'s one-digest-per-sweep check and `corpus_state.py` also check it; absent on a Gradle file |
| `staged_pom` | what the staging commit wired: `plugin added` or `plugin version`, `jacoco <goal> added`, `<execution> skipTests=false`, `target/ ignored` | the staged tree is reproducible from `commit` plus this list |
| `environment.maven_version` | `mvn --version` of the Maven the arms ran: the guest's `mvnw`, else the pinned one; `environment.gradle_version` is null | environment line |
| arm record `tasks`, `plugin` | null: both come from Gradle init scripts | |
| arm record `test_jvms` and the RSS fields | Surefire's and Failsafe's forked JVMs (`surefirebooter`); `test_java_version` is null when the fork starts through a shell | |
| row `result_keys` | always `xml`, `result_keys_fallback` naming `no listener on Maven`: no per-method listener exists for Surefire | which population a recall row belongs to |
| row `status: invalid` with `declined` | an arm in which the plugin declined the measured execution (`declined, <token>:`), or in which a test execution other than the measured one ran; the token is `declined` | a decline is never scored as a narrowed or clean row |
| row `status: not-run` | the measured execution was skipped or never reached in a build that did not fail; no build cache serves a Maven arm, so it is never `cache-hit` | answered nothing, as `stalled` |

A capture whose execution the plugin declined refuses the project, naming the token.

## Project summary (`sweep-summary.jsonl`, `sweep_corpus.summarise`)

New per arm: `capture_mode`, `capture_max_parallel_forks`, `paired_with`, `capture_seconds`,
`baseline_seconds`, `map_capture_modes`, `map_schema_versions`, `rows_with_rules`, `rules_basis`,
`forcing_kinds`, `rule_counts` (summed), `shares_jvm_included`, `coverage_only_included`,
`decision_included_total`, `induced_with_rules`, `induced_unseen_by_record`,
`induced_beyond_coverage` (failures no coverage-only rule selected), `induced_sole_rule` (failures
one rule alone selected, per rule), `decision_write_failure_rows`, `decision_short_rows`,
`peak_test_jvm_rss_mb` per arm, `test_jvms`, `map_bytes`, `map_raw_bytes`,
`capture_touch_all_reasons`, `evidence_bytes`, `environment`; `narrowed_target` (one value,
`mixed` or None), `narrowed_targets`, `rows_without_a_narrowed_target`, `narrowed_target_rows`
(rows that counted toward it), `recall_only`; `shared_key` (summed), `result_keys` (rows that
compared their arms, per scheme: `per-method`, `xml` and `unstamped`, never folding the third into
either), `result_keys_fallbacks` (each fallback cause, numbers blanked, with its row count). A
project whose isolated arm did not run gets an isolated line with
`status: "isolated arm: not run (...)"` and `map_workers`. Existing fields are unchanged.

`decision_vs_arm_gap` ([min, max] over rows of `decision_included_leaves - selected_distinct`, rows
without the leaf count left out) and `decision_mismatches` (rows where `decision_included` and
`selected_distinct` differ) compare two different units, so neither is a safety measure
:

- `decision_included` counts the distinct unique ids the test JVM recorded as included: one per
  test method, a parameterized template or test factory included, and, on a daemon-refused row
  only, the engine, class and runner containers too (positive).
- `selected_distinct` counts distinct `(classname, name)` keys in the selected arm's JUnit XML,
  skipped tests included: one per invocation display name. A parameterized method expands into
  several keys (negative); a class-level parameterization whose display name holds no method name
  (`formatVersion = 1`) collapses all its methods onto a few keys (positive). iceberg's +191 is
  that collapse, net of the expansion; its +499 adds the refused row's 308 containers.

The same collapsed key was what the miss check matched failures on, so on a narrowed row a failure
in an excluded method could be cleared by a selected method of the same class with the same display
name. No 0.1.0 row narrowed in such a class. Since 2026-10-08 failures are matched per method where
both builds' listener outcomes are complete, and a failure on a key that may stand for another test
is `shared_key` (Row, above); `bench/replay_shared_keys.py` applies that rule to the rows on
disk.

| chart or decision | fields |
|---|---|
| README chart 1, share distribution | rows' `selected_distinct / full_distinct`, per project |
| README chart 2, time saved vs suite length | rows' `1 - selected_seconds / full_seconds` median; header `baseline_seconds`; `TIMING_SUBSET` only (`recall_only` false) |
| summary table | `full_distinct`, median selected, median time saved, `asked`, `missed` |
| recall, missed failures with cause | `missed` and the neither-lists; `induced_rules` of each missed test |
| optimistic mode | `induced_rules`, `induced_beyond_coverage`, `induced_sole_rule`, `coverage_only_*` |
| overhead shared vs isolated | `capture_seconds` per arm over `baseline_seconds`; `capture_max_parallel_forks` |
| map and cache size | `capture_facts.map_bytes`, `map_raw_bytes`, `capture_raw_archive.bytes` |
| peak test-JVM memory with and without agent | `baseline_arm` vs `capture_arm`, `selected_arm`, `full_arm` |
| change shape, widest windows | `change_*`, `widest_windows` |
| environment | `environment`, `map_task_facts`, `test_jvms`, `capture_max_parallel_forks` |

`bench/readme_charts.py` renders both charts from the results files (a stub for the dry run;
`--sample` draws from synthetic rows and says so in the title).

## Flag-on forcing rows (`--narrow-dependencies`)

`run.py --shapes forcing/v1 --narrow-dependencies` (and `sweep_corpus.py --set forcing/v1
--narrow-dependencies`, which passes it to each project) adds `-Pyoriwake.narrowDependencies` to
every build of the run and to the `flags` it stamps, so the file reads `flag-on`, and writes
`results/forcing-v1-narrow-dependencies/<project>.json` with its own scratch: a flag-off forcing
file is neither restarted nor overwritten. It draws `dependency-revert` alone, up to four rows a
project. Refused with another set, `--pair-with`, a shard, and on Maven (and by
`sweep_corpus.py --print-commands`, whose plan shards every project); the sweep writes `isolated arm: not asked (--narrow-dependencies runs the shared arm only)` for each project.
`corpus_state.py --set forcing/v1 --narrow-dependencies` surveys that folder.

`assert_recall.py` on a flag-on forcing file adds, per family of its summary: `narrowed` (rows that
did not force), `shares` (each narrowed row's `selected_distinct / full_distinct`) and `share`
(their median, minimum and maximum), `per_jar` (narrowed rows whose `rule_counts` hold
`shares-jvm-changed-jar`), `not_measured` (rows whose status is neither `checked` nor `no-effect`,
such as a `cache-hit` test task, by status) and `sums` (narrowed, forced and not measured make the
rows; false fails the file),
and prints the stamp's eligible commits and rejected reverts beside them. A missed failure fails
the file first, as on any other. A flag-off file's output is unchanged.

`sweep_corpus.summarise` adds to a flag-on forcing summary that `forcing` figure and
`dependency_reverts` (`window`, `eligible`, `not_eligible`, `rejected` by reason); after the sweep
it prints the families summed over the projects (shares pooled) and appends them to
`sweep-summary.jsonl` as `narrow_dependencies` with the summed `dependency_reverts`. Eligible
commits are as the harness classifies them (`forcing_mutations._version_only`), not as the
plugin does.

## Flag-on forcing rows (`--narrow-line-only`)

`run.py --shapes forcing/v1 --narrow-line-only` (and `sweep_corpus.py --set forcing/v1
--narrow-line-only`, which runs it on `NARROW_LINE_ONLY_ARM`'s projects) adds
`-Pyoriwake.narrowLineOnlyChanges` as `--narrow-dependencies` adds its property, writes
`results/forcing-v1-narrow-line-only/<project>.json`, and is refused where that option is, and
beside it. It draws two families alone, up to four rows each a project:

- `line-only-revert`: a commit of the last 400 whose edits to the measured module's main `.java` and
  `.kt` sources are comment and blank lines only (`revert/v1`'s `comment-only`), those paths
  reverted at the pin; `revert_commit` names it. Line-only as the harness classifies it, not as the
  plugin does (which compares compiled classes).
- `line-shift`: one `// yoriwake-mutated` line as the first line of a source's first block-bodied
  method, drawn first from classes `debug-touch.tsv` names above sequence 0; `line_shift_tier` is
  `debug-touched` or `other`. Generated edits, not commits.

Each measured row adds, from two `yoriwakeExplain<Task>` asks of the compiled tree before its
selecting run, the map restored after each:

| Field | Meaning |
|---|---|
| `flag_on_explained`, `flag_on_full_run` | the explain's `selected` and `fullRun` with the property |
| `flag_off_selected`, `flag_off_full_run` | the same without it, the plugin's answer today |
| `lines_only_paths` | how many changed paths the flag took as line-only |
| `line_only_kept` | the paths it kept changed, counted by `keptChanged` reason |

`assert_recall.py` adds to each line-only family's summary `line_only`: `explained` (rows with both
counts), `fewer` (rows whose flag-on count is below the flag-off one), `ratios` and `ratio` (each
such row's `flag_on_explained / flag_off_selected`; median, minimum, maximum), `kept` by reason,
`miss_possible` (rows where the full suite failed) and `missed`. A missed failure fails the file.
`sweep_corpus.py --narrow-line-only` writes `narrow.json` beside the results: each project's
summary, each family summed, and both families summed as `line_only`; `--narrow-summary PATH`
writes it from the files already there, and `--narrow-plan` prints the arm's projects for
`sweep.yml`'s `narrow` tier.

## Real commits replayed (`commit-replay.json`)

`bench/commit_replay.py`: per project, its last `commits` first-parent commits up to and including
the pin, each reverted whole on the pinned tree (a merge as its diff against its first parent)
and the selector asked, by `yoriwakeExplain<Task>` with `-Pyoriwake.base=HEAD`, what a selecting
run would do. No test runs, so no field here says anything about recall or seconds saved.

One file per project, in its record job's own artifact for it (`replay-<project>/<project>/`):

| Field | Meaning |
|---|---|
| `schema` | `commit-replay/v1` |
| `project`, `pin`, `plugin_commit` | the project, its pinned commit, and the plugin commit its map was captured with (from the map's capture stamp) |
| `replayed` | false when the project was not replayed; `reason` says why (no upstream history, a Maven project, no map of this run at the pin, a checkout that is not clean at the pin) and `rows` is empty |
| `commits`, `window` | how many commits were asked for, and the rule that drew them |
| `budget_minutes`, `budget_reached` | the time budget, and whether it stopped the loop (the commits left are `not-asked: budget`) |
| `untracked_reset` | whether files written since the capture were removed before each commit, as before each sweep row |
| `tree_restored` | whether the checkout was back at the pin, with nothing changed or untracked, when the replay ended |
| `seconds` | the whole replay |
| `rows` | one per drawn commit, newest first |
| `distribution` | the counts over `rows`, below |

A row:

| Field | Meaning |
|---|---|
| `sha` | the commit |
| `outcome` | `narrowed`, `forced`, `unrecorded` (it would run everything and the explanation names no kind) or `not-asked` |
| `cause` | of a forced commit: `refusal:<kind>` from the explanation's `refusalKind`, else `full-run:<kind>` from its `fullRunKind` |
| `reason` | of a commit not asked: `duplicate` (the patch of a newer drawn commit), `empty-diff`, `does-not-apply`, `does-not-compile`, `build-stalled` (the compile was stopped for writing nothing), `unanswered` (the explain task wrote no explanation) or `budget` |
| `full_run_reason` | of a commit that ran everything: the explanation's reason, at most 500 characters |
| `detail` | of a build-edit or environment refusal: what that reason names, at most 500 characters; of a changed class with no coverage: the checks that refused to leave one out, sorted (`constant, kotlin`), absent in older files |
| `selected`, `known` | the explanation's counts: tests it would run, tests the map knows |
| `unmappable_paths`, `unmappable_sample` | how many changed paths no build input explains, and up to five of them |
| `version_only` | on a commit that got an answer: whether the harness classifies it version-only (a version catalog, or build-script lines that only move a version, `forcing_mutations._version_only`); absent in files written before the paired ask |
| `with_narrow_dependencies` | on a version-only commit: the same question asked again on the same compiled tree with `-Pyoriwake.narrowDependencies`, as `outcome` and `cause`, `reason`, `selected` and `known`; `not-asked: budget` when the budget ran out between the two asks |
| `seconds` | the revert, the compile and the explain (both explains on a version-only commit) |

A distribution (`distribution` per project, `figure` in the merged file):

| Field | Meaning |
|---|---|
| `drawn` | commits in the window |
| `replayed` | commits that got an answer: `narrowed` + `forced` + `unrecorded` |
| `narrowed`, `selected_fewer` | commits that narrowed, and those of them that selected fewer tests than the map knows |
| `forced`, `causes` | commits that ran everything for a named cause, and the count per cause |
| `unrecorded` | commits that ran everything with no kind recorded |
| `not_asked` | the count per reason; with `replayed` it makes up `drawn` |
| `sums` | whether those sums hold; false when a row carries an outcome or a reason outside this table, or a forced commit names no cause |

The merged file (`commit_replay.py --merge`; in a sweep's tarball beside `merged/`, as the
`commit-replay` artifact, and alone in the draft release of a `replay_only` run): `figure`, the
distributions summed; `projects`, each replayed project's `pin`, `plugin_commit`, `commits`,
`budget_reached`, `tree_restored`, `seconds`, `distribution` (counted again from its rows) and `rows`
(each row's `sha`, `outcome`, `cause`, `reason`, `full_run_reason`, `detail`, unmappable paths and `version_only`, and the
same of its second ask);
`missing`, planned projects with no readable file; `not_replayed`, project to reason; `cut_short`,
projects the budget stopped; `commits` and `plugin_commits`, the distinct values over the projects;
`caveats`, what the figure may claim. The share of real commits that narrowed is
`figure.narrowed / figure.replayed`: over the commits replayed, never those drawn. A missing or
not-replayed project is in neither.

`narrow_dependencies`, per project and summed at the top level, is the paired ask over the
version-only commits replayed: `replayed`, `asked` (a second time; the page's share narrowed is
over these), `narrowed` with the flag, `per_jar` (of those, the ones
forced without it, so by the per-jar rule alone), `shares` and `median_share` (`selected / known`
of the narrowed answers), `forced` and `causes` with the flag, `unrecorded`, `not_asked` by reason,
`sums`, and at the top `projects`. Absent (None at the top) when no file carries `version_only`,
never zero. The headline `figure` stays the answer without the flag.

## The doctor against the recordings (`doctor-check.json`)

`bench/doctor_check.py`: per project, the measured task's own `yoriwakeDoctor<Task>`, run in the
record job right after the shared recording, its findings compared with what that recording saw. No
test runs. Reported, never a reason for a sweep to fail. Not run under `replay_only`.

One file per project, `check.json` in its record job's `doctor-<project>` artifact beside the
doctor's `doctor.json` and the build's `doctor.log`, all three in the tarball under
`art/<project>/doctor/`: `schema` (`doctor-check/v1`), `project`, `task`, `seconds` (the doctor
build's wall time), `doctor` (its `doctor.json`), `recorded`, and `status` with its `cause`: `ran`,
`failed`, `out-of-time` (300 s) or `no-map`. `recorded`:

| Field | Meaning |
|---|---|
| `engines` | tests per engine id over the map's `positions.tsv`; a test a suite ran counts for the suite's engine and for the one below it |
| `task_facts` | the map's `task-facts` |
| `touch_all_reasons` | the recording's `capture_touch_all_reasons` |
| `native_loads` | the libraries whose load touched every class: `file` (each run of digits as `#`), `from` (the loading class) and `count`, from the archived raw records |

The merged file (`--merge`; in a sweep's tarball beside `merged/`, and a section of the run page):
`projects`, each with `status`, `cause`, `seconds`, `task`, `said` (what was read of the doctor's
lines), `recorded`, `checks`, `disagreements` (the checks that disagree) and `notes`; `missing`,
projects of the sweep with no file (one that cannot be read is in `projects`, `status` `unreadable`); `checked`, how many ran; `disagreeing`, their names;
`verdicts`, the count per check and verdict; `seconds`, summed, and `budget_runner_hours`. A
check's `verdict` is `agree`, `disagree` or `not-compared`, with `why`:

| Check | Disagrees when |
|---|---|
| `framework` | the framework line names another framework than the recorded engine ids: `junit4` and `testng` are the agent's own ids off the JUnit Platform |
| `engines` | an engine ran that the doctor does not name; one whose id the doctor does not know is taken for one it calls unknown, and `why` says so |
| `parallelism` | the in-JVM parallelism line and `task_facts.parallelism` differ; the map holds no other sign of it |
| `natives` | native code touched every class (a library's load, a guarded call of a reviewed one, the foreign-function API) and the doctor lists no native library |

A note names a loaded file that no listed library is named like; it is not a disagreement, since a
loader may extract its library under any name. A listed library that nothing loaded is neither.

## Consecutive real commits (`history.json`)

`bench/history_replay.py`, dispatched by `history.yml`: per project, a window of first-parent
commits walked commit by commit, each selected against the map recorded at its parent and checked
against its own recording full run. One file per shard (`history-<project>-<i>of<n>.json`), and the
merged `history.json` in the run's draft release `history-<run>` with its page `history.md`.
With `--carry-map` (`history.yml`'s `carry_map`) each shard instead carries the map recorded at its
first commit's parent through its commits, as a CI restoring a cached map does: each selecting run
reads the map as the previous one left it, with the map's capture commit as base (where the
plugin widens a parent base to on a CI), and each commit's full run,
its truth, runs with that map set aside and put back after; a commit without truth at its parent
still runs its selecting run and is excluded as before.

A shard's file: `schema` (`history-replay/v1`), `project`, `plugin_commit`, `scope` (`reactor`
or the measured module), `first` and `last` (its commits), `shard` and `of`, `budget_minutes`,
`isolated`, `map_mode` (`per-parent`, or `carried` with `--carry-map`; absent in older files,
which are `per-parent`), `seconds`, `initial` (the recording at its first commit's parent: `sha`, `status`,
`executions`, `seconds`), `rows` and `sums`. The file is rewritten after every commit, the commits not yet walked filed
`budget`, so a job stopped mid-shard leaves one whose sums hold.

A row:

| Field | Meaning |
|---|---|
| `sha`, `parent` | the commit and its first parent |
| `outcome` | `measured` or `excluded` |
| `reason` | of an excluded commit: `does-not-build`, `not-staged`, `parent-not-staged`, `parent-did-not-build`, `parent-timed-out`, `timed-out`, `select-failed`, `up-to-date` (Gradle found the selecting run's test task UP-TO-DATE, so it ran no test; `detail` names any decline) or `budget` |
| `selected_executions`, `full_executions` | test executions (JUnit XML `testcase` entries, skipped ones left out) of the selecting run and of the full run at the commit |
| `full_skipped` | skipped entries of the full run |
| `narrowed` | whether the selecting run ran fewer executions than the full run |
| `forced` | why the selecting run ran everything, per measured task or execution that did; null when none said so |
| `cause`, `cause_detail` | why the pair narrowed or not, a token of the sweep rows' `narrowing_cause` (above) from the selecting run's decision records and the two runs' executions; on a reactor, the cause whose maps hold the most included tests; absent in older files |
| `causes` | on a reactor with more than one map, each map's `{cause, detail}`, by map directory |
| `failed_at_parent`, `failed_at_commit`, `failed_at_commit_named` | failing tests of the two full runs, and up to 50 of the commit's named |
| `at_risk` | failing at the commit, passing or absent at the parent |
| `at_risk_unchanged` | at risk, in a test class whose source file (the top-level class, `.java`, `.kt`, `.groovy` or `.scala`) the commit neither changed nor added: the only failures selection could miss; absent in older files and when git could not list the commit's paths |
| `missed` | at risk and not run by the selecting run, flaky ones taken out |
| `flaky` | tests the selecting run missed that passed in one of three runs of their class alone, without the plugin |
| `failing_both` | tests failing at the parent and the commit, never at risk |
| `undetermined` | failures of a nested test several classes inherit, which the reports name by its declaring class alone, where the runs do not settle whether the failure is new or whether the failing one ran; neither at risk nor in `failing_both`; absent before 2026-12-22 |
| `optimistic` | the explain task's answer under `yoriwake.mode=optimistic`: `executions` (the selecting run's, less the tests it loosens; a pin, a declared dependency or a class that runs whole keeps its test in any mode), `loosened`, `missed`, `flaky` (re-run tests only this mode would have missed), `undetermined` (at risk, under a report name only some of whose runs this mode drops), `full_run` (true, else absent: the mode runs every test where the selecting run may not have, as for a changed class loaded and never executed, so `executions` is the full run's and nothing is missed; before this field such a pair kept the selecting run's figures); `{"unanswered": true, "cause", "cause_detail", "log"}` when no explanation came back: `explain-failed` (the build failed; the detail is the log's innermost cause line) or `no-explanation` (it passed and wrote none), `log` the ask's log, or, with no `log`, `partly-widened` (in a reactor, the mode runs every test of one module that the selecting run narrowed while another narrowed, and no report says which tests it adds), `map-unanswered` (a module the selecting run narrowed got no explanation), `no-record` (tests are loosened where the selecting run left no decision record, so it may have run whole), `whole-classes` (tests are loosened under `classGranularity`, where the record does not say which test keeps a class) or `explained-otherwise` (the explanation runs every test for a reason that is not the mode's, as for a POM edit it judges by its path, where the selecting run narrowed); absent when not asked |
| `query` | on a measured row, unless `--no-query`: the default-mode query, asked before the selecting run on the same map and base, against what that run included. `maps`, per map directory: `answer` (`selected`, `everything`, or `unanswered` when this map has no fresh `query.json`), then either `not_compared` (`no-decision-record`: the run left no record and the plugin declined neither the build nor a one-map walk's task; `outcome-unknown`: the record's outcome is neither `narrowed` nor `full-run`, as when its parts disagree) or `kinds`, each divergence found, empty when the two agree: `full-run` (`run`: `narrowed`, `full-run` or `declined`; one side ran everything and the other did not), `unannounced` (the run included a test the answer neither lists nor announces: a `NOT_IN_MAP` test whose class is in neither `notInMapClasses` nor `changedTestClasses`, an `ALWAYS_RUN` one with `alwaysRunPatterns` and `tags` empty, a `DECLARES_CHANGED_PATH` one with `tags` and `scopedDependsOn` empty, a whole-class one with no `incompleteReasons` line naming whole classes, or one included for any other reason; record rows naming no test class, such as an engine's own, are left out), `unannounced-tagged` (likewise for a pin or declared-dependency tag while `tagScanIncomplete` is set), `incomplete-unsaid` (the answer says `complete: true` and the run included a test outside its list; filed beside `unannounced`), `not-run` (the answer lists a test the run did not include), each with `count` and up to 20 `tests` (engine ids); and `not_discovered`, how many listed tests the run never decided (deleted or renamed at the commit), counted apart from any divergence. When the ask answered no map, also `cause` (`query-failed`: the build failed, `cause_detail` the log's innermost cause line; `no-answer`: it passed and wrote none) and `log` |
| `isolated` | with `--isolated`: the selecting run against the isolated map, `selected_executions`, `narrowed`, `missed`, `flaky`, `undetermined`, measured against the shared full run, and `recorded` (whether the isolated map was re-recorded here) |
| `map` | in a carried walk, on every row whose selecting run ran (measured, or excluded for any reason but `budget`, `not-staged` and the first recording's): per map directory, `capture` (the commit its `capture-commit` names after the selecting run, null when absent), `age` (commits of the shard's window since that capture, 0 when the selecting run refreshed it, null when the capture is no commit the shard staged) and `refreshed` (the selecting run changed the capture); absent in a per-parent walk |
| `base` | beside `map`: `capture` when the selecting run's base was the capture commit its maps share, `parent` (the parent as staged) when they name different ones or none |
| `age` | beside `map`: the age of the oldest map the selecting run read, before any refresh; null when any is unknown. A reactor selects only as narrowly as its oldest map allows |
| `seconds`, `seconds_by_run` | the pair, and its selecting and full runs |
| `kind` | in a `window=set` run, the kind of change the history set's entry is labelled with; absent in other runs |
| `outside_draw` | in a `window=set` run, true on an entry added outside the draw; its rows are summed in the per-kind table's own row, in no kind and not in the total; absent otherwise |

`sums`, per project counted again from its rows: `drawn`, `measured`, `narrowed`, `excluded` (by
reason), `selected_executions` and `full_executions` over the measured pairs, `skipped_share`
(1 - selected / full), `at_risk` and `missed` over all measured pairs and `at_risk_narrowed` and
`missed_narrowed` over the narrowed ones, `at_risk_unchanged` and `at_risk_unchanged_narrowed`
likewise (null when a measured row predates them), `flaky`, `failing_both`, `undetermined`, the
`optimistic` and `isolated`
blocks over the pairs that answered (`optimistic` also counts the pairs `asked`,
the `unanswered` ones by cause and the `full_runs`), `query` over the measured rows that asked it,
per map: `pairs`,
`compared`, `agreeing`, `kinds` (pairs per divergence kind), `unanswered`, `not_compared`, and
`asks_unanswered` (rows whose ask answered no map, by cause), `by_age` in a carried walk (the
measured pairs per row `age` bucket, `1`, `2-5`, `6-10`, `11+` and `unknown`, each with
`measured`, `selected_executions`, `full_executions`, `at_risk` and `missed`), and `sums` (measured and excluded
make up the drawn, and every reason is one of the table's).

The merged file: `map_mode`, its shards' (a merge of shards in both modes stops with an error;
red commits' shards are one-commit walks, the same in both modes, and are not compared);
`projects`, each with `scope`, `first`, `last`, `plugin_commits`, `shards`,
`initial` per shard, `sums`, `rows` and `blastradius` (its published window, pairs and full-suite
executions, for the four projects it measured); `red`, per project and commit, each commit its
file's `history_red` lists, walked alone (shard `red-<sha12>`, its file
`history-<project>-red-<sha12>of1.json`): `why`, `plugin_commit` and its `row`, never in `sums` nor
in the window's continuity; `missing`, a red commit with no readable file or not measured among them, planned shards with no readable file,
never counted as zero, and any row that does not follow the one before it (two shards that walked different windows); `not_measured`, in the sweep's shape (above), each arm that measured nothing: a missing shard (`shard-failed`, `slice` its `k/n`), a project with no measured commit (its most common exclusion), an isolated walk that measured no pair (the shared walk's cause, `select-<status>` or `map-not-recorded`), an optimistic ask that answered no pair (its most common unanswered cause), a commit excluded `up-to-date`, a red commit not measured (arm `red`, `shard-failed` or its exclusion reason) or no longer failing a test it left unchanged (`not-red`), a red commit's isolated or optimistic arm that measured nothing (`slice` `red <sha12>`), and a Maven project the preflight found declined (`declined:<kind>`, the plugin's line as detail), whose shards never ran and are not missing; any entry fails the merge and titles the release PARTIAL; `set`, in a `window=set` run, `versions`: the git blob ids of `bench/history-set.toml` its plan read (shards `set-<sha12>`, each one entry walked alone, its rows in the project's `rows` with their `kind` and outside the continuity check); `caveats`, what the table may claim.

`preflight.json`, the preflight job's artifact: per Maven project, `project`, `sha` (the commit its
walk starts from), `verdict` (`attached`, `declined`, or `undecided`, which takes nothing out),
`kind`, `detail`, `log` and `seconds`.

In a carried walk `history.md` opens with a line naming the mode and adds "By map age", per
project its measured pairs by bucket. `history.md` counts the measured pairs that did not narrow per project and `cause`, a row without
one as `unrecorded`, and lists `not_measured` under "Not measured (n)"; a file without the field
prints `missing` instead. With `history.yml`'s `against`, a set run's page also puts an earlier set
run beside it, over the drawn entries both measured: test executions and misses of each, the entries
whose selected number changed, and those left out because either run excluded them.

## Raw evidence

Per project and arm, `bench/logs/evidence/`:

- `<project>-<arm>-capture-raw.tar.gz`, once per capture: the capture's `raw/` including `.exec`.
- `<project>-<arm>.tar.gz`, rewritten at the end of every invocation from the whole scratch (so a
  resumed sweep's archive holds every leg): logs with their `.tasks.tsv` and `.counters.tsv`,
  `decisions-*.tsv` and `.parts/`, `replay-maps/`, each row's `raw/<row>/` (`index.tsv`,
  `touches.tsv`, `overhead.txt`, markers), the loaded-class union, the results file and the map
  as it stands. Harness backup copies (`map-before-*`, `map-after-*`) are left out.

Size, measured on spring-beans (39 MB map directory, 21 rows): the map with raw records compresses
to 4.4 MB (11%), the scratch logs to 0.33 MB, one row's raw records without `.exec` to 0.24 MB. So
about 5 MB of capture archive and 6-10 MB of scratch archive per arm for a spring-beans-sized
target. Corpus-wide: map directories hold 3.6 GiB today (about 0.4 GiB compressed per arm) plus
about 0.3 MB per row, so **about 1-1.5 GiB of archives for both arms**, more if isolated raw
records are much larger (demo's were 5x the shared ones: five JVMs against one).

## Machine

`python3 bench/sweep_preflight.py --commit <commit> -- python3 bench/sweep_corpus.py ...`
refuses on: free disk below 3x `bench/logs` plus 2x the corpus map directories plus
evidence; not on mains power (`pmset -g batt` / `power_supply`); the yoriwake checkout not clean
at the commit; any Gradle daemon, test worker, Kotlin daemon, `run.py` or `sweep_corpus.py`
alive. It then runs the sweep under `caffeinate -dims` (macOS) or
`systemd-inhibit` (Linux).

## Fixed product defect: lost `decisions.tsv` on spring modules

**Cause.** spring-core-test's `@CompileWithForkedClassLoader` (`CompileWithForkedClassLoaderClassLoader`)
re-defines classes from the test classpath and runs the test method in a nested JUnit launcher.
Its `ServiceLoader` finds the agent's `SelectionFilter` on the system classpath and the forked
loader defines a second copy of the agent (`-Xlog:class+load` shows `SelectionFilter`,
`DecisionRecord`, `PlatformEvents`, `CaptureClaim` and `JacocoAgent` each defined five more times
via `__JVM_DefineClass__` in one spring-beans worker). Each copy has its own `DecisionRecord.WRITERS`
counter, so every copy is writer 1, write 1, and all stage `decisions.tsv.<pid>.1.1.writing` and
publish `decisions.tsv.<pid>-1.part`.

**Records are lost.** Reproduced on `:spring-beans:test` at `72bf33b`: five `NoSuchFileException`
lines for `decisions.tsv` and one for the part; the shared file declared 3 rows and held 2,216 (a
blend of two writers' bytes, read as absent), and the surviving part was a nested launcher's
3-row `selection-not-requested` record, which the harness read as the whole task's answer.
Affected logs: spring-framework (28), spring-boot (22), spring-security (24), micrometer (27).
Capture looked intact in that run (one record per test in `index.tsv`, no duplicate sequences).

**Harness mitigation.** A logged lost write makes the row's record absent
(`decision_write_failures`); `decision_covers_arm` flags a record shorter than the arm. Rules and
outcomes on those projects are then missing, not wrong. **Fixed in the agent:** only the copy the
JVM attached selects, captures or writes a record (`AttachedLoader`).

## Corpus coverage of the new rules

Static evidence from the modules' sources; runtime
confirmation is `capture_touch_all_reasons` on the dry run.

| shape | projects | added |
|---|---|---|
| native libraries | kafka `clients` (zstd, snappy, lz4 tests), iceberg `core`; one mention each in grpc-java, micrometer, okio, spring-security. Netty native transport likely at runtime in armeria, grpc-java; SQLite: none | none |
| TestNG + Jupiter + Vintage in one JVM | rxjava (TestNG + Jupiter), armeria `grpc` (all three, few TestNG) | `spring-test` (3,860 tests, all three engines), borrowing spring-framework's checkout at `60e5abff7f` |
| heavy Spring context caching | spring-security `config` (22 context test files) | `spring-boot-webmvc-test` (`@WebMvcTest` slices), borrowing spring-boot's checkout at `93b23c40c28` |
| Kotlin `inline` | arrow-core, okio, anki-android, bitwarden-android, mockk, moshi, kotest, kotlinx-serialization | none |
| child processes | kafka `clients` (UtilsTest), kestra `core` (RunContextTest), okio (ZipBuilder runs `zip`), junit5 (TempDirectoryCleanupTests) | none |
| TestKit-style (`GradleRunner`) | none | proposed, not added: detekt `detekt-gradle-plugin` at `6aa07c067e`, same checkout; its suite has not been run locally and TestKit suites are long |

Both added project files are `QUALIFIED` in `bench/qualification.txt`.
