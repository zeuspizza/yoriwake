# The benchmark harness

Evidence that the tool is worth using, and, more importantly, that it never skips a test that
matters. The figures it produced are in [docs/benchmarks.md](../docs/benchmarks.md); the fields of
its results files are in [docs/sweep-data-dictionary.md](../docs/sweep-data-dictionary.md).

The headline metric is **missed failures**: tests that fail under a full run and were not selected.
It is the only one that can disqualify the tool, and the only one a green build cannot reveal. Speed
is reported alongside it, never instead of it.

## Running one

```bash
python3 bench/run.py bench/projects/demo.toml
```

The first run clones the project at its pinned commit into `bench/checkouts/` and captures a
coverage map, which costs one instrumented full test run. Every mutation after that costs a selected
run plus a full run for ground truth, so a sweep of a real project is measured in hours. It is
resumable: re-running skips mutations already recorded in the results file.

The plugin under test is built from this repository, or from wherever `YORIWAKE_CHECKOUT` points
(`checkout.py`). Every row is stamped with that commit, and a tree with uncommitted changes outside
`bench/` is refused. Run one measurement at a time on a machine doing nothing else: two at once
measure each other.

A mutation the suite cannot answer, because it hangs on it, gives no row and costs ten minutes every
sweep. Once it was stopped as stalled in two sweeps in a row, and its thread dumps show the project's own
code in the loop (or it hangs without yoriwake too), name it in the project file's
`[mutation_skipped]` with the reason; the draw takes the next one in its place. A hang no one has
explained stays in the draw: only a selecting run has met it, so the plugin may be its cause.

## What it does per mutation

1. Apply one mutation to one source file.
2. Run the suite **selected** (`-Pyoriwake.select`) and record what ran.
3. Run the suite **in full**, and record what genuinely failed. The plugin is applied but selects
   nothing, so both arms carry its cost, and the map is put back after the run.
4. Compare: every genuine failure must appear in the selected run.

Ground truth comes from step 3 and never from the coverage map, because the map is the artefact under
test.

## What counts as a result, and what does not

Three things are excluded rather than scored, because a measurement that did not happen must never
read as a pass:

- a mutation that does not compile;
- a build that never reached the test task;
- result files older than the run that claims to have produced them.

One thing that *is* scored: a run that reached the tests and selected **zero** of them. That is the
catastrophic case, real failures skipped, and filing it as a build error is how a harness hides the
exact defect it exists to find.

A project file with `sources = []` asks nothing: the mutation grammar finds zero targets and the
sweep would report 0 missed of 0 induced failures. The harness refuses it.

## Which targets a sweep draws

Sorted paths start with `Abstract*`, base classes that are hubs, and a mutation on a hub forces a
full run, which cannot miss anything. Drawn in path order, recall comes back perfect and narrowing
terrible. So targets are split into hub, mid and leaf by the map's own reach counts and taken
round-robin, ordered within a stratum by a seeded SHA-256 of the target. The seed and the ordering's
name are written into every results file (`target_seed`, `target_ordering`), so a sample can be
drawn again.

## What survives the machine

| artefact | what it keeps |
|---|---|
| `bench/results/<project>.json` | recall, narrowing, why each row decided as it did, which map it selected against, and the machine conditions of each arm |
| `bench/qualification.txt` | which projects qualify, regenerated whole by `write_qualification.py` |
| `bench/logs/<project>/decisions-*.tsv` | which tests were selected, one row each with the selector's reason; the results file keeps a digest of the set |
| `bench/logs/<project>/*.log` | the Gradle output of every arm, about a gigabyte per project |
| `bench/checkouts/` | nothing that cannot be re-cloned from the pinned commit |

`results/`, `logs/` and `checkouts/` are not committed. From a results file alone you can ask why a
row ran everything (`full_run_kind`, `decision_reason`), whether two rows selected the same tests
(`selected_digest`), which map they used (`map_capture_commit`, `map_records`) and what the machine
was doing at each arm (`selected_conditions`, `full_conditions`). Listing the selected tests or
reading a stack trace needs the logs of the machine that ran the sweep.

## The other instruments

- `first_build.py`: whose failure a project's first build of a sweep is. That build is a clean one
  with yoriwake applied; when it fails, the same build runs without yoriwake. One that fails only
  with yoriwake turns the sweep red, and the project's rows are still measured
  `demo-android`, an Android module on a plain JVM one, is in every full sweep for it; the reduced
  and narrow tiers do not run it
  ([fields](../docs/sweep-data-dictionary.md#results-file-header-one-per-project-and-arm)).
- `sweep_corpus.py`: `run.py` over every qualified project, one at a time, and what each answered.
  `--set forcing/v1 --narrow-dependencies` reverts recent version-only commits with
  `-Pyoriwake.narrowDependencies` on and reports how far each narrowed, into a results folder of
  its own ([fields](../docs/sweep-data-dictionary.md#flag-on-forcing-rows---narrow-dependencies)).
  `--set forcing/v1 --narrow-line-only` does the same for `-Pyoriwake.narrowLineOnlyChanges` on its
  own projects, with recent comment-only commits and generated line shifts, and says how many
  fewer tests the flag selected than the same tree without it
  ([fields](../docs/sweep-data-dictionary.md#flag-on-forcing-rows---narrow-line-only)); `sweep.yml`
  runs it as its `narrow` tier.
- `qualify.py <project.toml>`: does it build, run tests hermetically, attach the plugin, and would
  it narrow? `write_qualification.py` collates the answers into `qualification.txt`.
- `controls.py`: sweeps small fixtures against a plugin built to miss, and fails unless the harness
  reports the miss; `--set` does it per family of a named set, against a plugin built not to force
  for `forcing/v1`, and checks the null change and a neutral edit for `neutral/v1`.
- `revert.py --dry-run`: the compile gate alone over every commit `--shapes revert/v1` could
  revert, and how many survive it per census label.
- `replay_order.py [RESULTS_DIR ...]`: whether a learned order inside `pool/v1`'s families would
  have drawn more rows where a miss was possible than `reach-stratified/v1`, from results files.
- `replay_decisions.py`: asks the current selector every recall question a sweep already paid
  for, in seconds and offline.
- `commit_replay.py <project.toml> --commits N`: how often a commit people wrote narrows. A
  sweep's rows are generated edits of one source file; a real commit also touches a README, a
  workflow file, a build script. After `run.py` has captured the project's map, each of its last N
  first-parent commits up to the pin is reverted whole on the pinned tree, the test classes are
  compiled, and `yoriwakeExplain<Task>` is asked what a selecting run would do. No test runs. A
  commit narrowed, ran everything for a named cause, ran everything for none recorded, or was not
  asked (a duplicate or empty patch, a reverse that does not apply or compile, a stalled build,
  no answer, or the 30-minute budget). A version-only commit is asked a second time with
  `-Pyoriwake.narrowDependencies`, summed apart from the headline. `--merge` sums the projects' files into `commit-replay.json`; `sweep.yml` does both
  (`commits`, default 8; `replay_only` for that figure alone) and the run page opens with it. It
  is a share of commits, not of seconds, and a decision, not a run: it says nothing about recall.
  Fields: [`docs/sweep-data-dictionary.md`](../docs/sweep-data-dictionary.md#real-commits-replayed-commit-replayjson).
- `doctor_check.py <project.toml> --out DIR`: whether `yoriwakeDoctor` says of a project what its
  recording then saw. After `run.py` has recorded the project, it asks the measured task's doctor,
  which runs no test; `--merge` compares each project's framework, engine and parallelism lines and
  its native libraries with the recording and writes `doctor-check.json`. `sweep.yml` does both, and
  the run page lists every disagreement and the doctor's seconds; none fails a sweep. Fields:
  [`docs/sweep-data-dictionary.md`](../docs/sweep-data-dictionary.md#the-doctor-against-the-recordings-doctor-checkjson).
- `history_replay.py <project.toml>`: tests run and missed over consecutive real commits. Each
  first-parent commit of a window is checked out and staged, a selecting run asks against the map
  recorded at its parent, and a recording full run at the commit is its ground truth and its
  child's map. Counts test executions from the JUnit XML, and missed failures (failing at the
  commit, passing or absent at the parent, not run by the selecting run; re-run alone three times,
  flaky ones apart; a failure of a nested test several classes inherit is `undetermined` when the
  runs do not settle which of them failed). Optimistic mode is asked of the explain task on the same tree; `--isolated`
  walks a second, isolated map beside the shared one. `scope = "reactor"` in a Maven project file
  runs `mvn test` over the whole reactor. `plan`, `merge` and `page` drive `history.yml`, which
  shards each window into jobs; `page --against` compares two set runs over the entries both
  measured. Fields:
  [`docs/sweep-data-dictionary.md`](../docs/sweep-data-dictionary.md#consecutive-real-commits-historyjson).
- `history_set.py`: the history set, `history-set.toml`, a fixed list of real commits each
  labelled with its kind of change, which `history.yml`'s `window=set` walks one commit at a time
  so releases compare kind by kind. `check` validates the list; `pick` brings it up to the quotas its
  docstring states (so many of each kind, a cap per repository, named kinds of project, at most
  half Maven) from earlier runs' measured pairs, by a seeded draw that never reads how selection
  did on them; a commit added for another reason (`--add`) is
  marked `outside_draw` and reported in a row of its own. `history-set-reach/` holds the test reach each
  project's candidates were classified with, so `pick` reproduces the list.
- `ordered_run.py`: with `run.py --ordered`, how much sooner `failFastOrder` shows the first failure of an
  edit: its selected tests once more in that order, kept apart from every recall figure.
- `config_cost.py`: what applying the plugin costs a project before it runs a test.
- `last_sweeps.py`: fetches the last two full sweeps' results, which `sweep.yml` orders its projects,
  cuts its slices (`shard.py`) and ends its lists by (`sweep_corpus.py --last-sweeps`).
- `cost.py`: what a sweep will cost before it starts, and what it cost after, ordered runs included; `--isolated` adds
  what the paired isolated arm of `sweep.yml` would.
- `corpus_state.py`: per project, whether its recall evidence is clean, and if not, what it is.
- `readme_charts.py`: the benchmark charts, as SVG, from results files.

Each `test_*.py` beside them is that module's tests: `python3 bench/test_run.py`.

## Adding a project

Create `bench/projects/<name>.toml`:

```toml
name = "detekt"
url = "https://github.com/detekt/detekt.git"
commit = "6aa07c067e181a72700c90f893c02ae91ce56676"
module = "detekt-rules-style"
# Extra flags the project needs. detekt ships its own predictive test selection, which would thin
# the baseline and flatter the numbers.
flags = ["-PenablePTS=false"]
# Where mutations are drawn from, relative to the checkout. Never empty, and scoped to the module
# under measurement: a mutation outside it cannot break a test the measured task runs.
sources = ["detekt-rules-style/src/main/kotlin", "detekt-psi-utils/src/main/kotlin"]
```

A Maven project says so, and names the module directory `-pl` builds and, when it is not
Surefire's `default-test`, the execution measured:

```toml
build = "maven"
module = "dubbo-common"
# `surefire` (the default) or `failsafe`; `execution` defaults to `default-test`, or
# `default-integration-test` for Failsafe.
test_plugin = "surefire"
```

The harness wires the plugin under test, and JaCoCo where no POM declares its agent, into the POMs
(`stage_jacoco = false` leaves JaCoCo out, and the plugin adds its own agent) in a committed staging
change, and every arm runs `mvn -pl <module> -am` with the upstream modules'
tests skipped. The guest's `mvnw` is used when it has one, otherwise a pinned Maven. A Maven row
reads XML keys only, and has no task times or plugin timers; the isolated, class-granularity and
class-selection arms, complement ground truth and the revert set are refused. Real commits are
replayed by `history_replay.py`.

Then qualify it. Choose projects for shape rather than fame: a green suite and a red one, Java and
Kotlin, parameterised-heavy and plain. Anything needing network services is out: the sweep must run
unattended.
