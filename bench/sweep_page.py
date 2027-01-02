"""Writes a sweep's run page: one section per merged project, from the merged results.

The guest builds write nothing to the run page (each measuring step runs them with
`GITHUB_STEP_SUMMARY` unset), so this is all a reader sees there: what measured nothing and
why, where the results are, and per project the record's figures, one line per row with each arm's
tests, failures and seconds, and the tests that already fail on the unmutated tree, named once.

Every figure is a recorded field of the merged results (docs/sweep-data-dictionary.md); a field an
older file lacks is an empty cell. The already-failing tests by name are not in the results file,
so they are read from the record job's `baseline-cache.json` in its unpacked state.

With `--commit-replay`, the page opens with the share of real commits that narrowed
(`commit_replay.py --merge`): the figure, why the rest ran everything, and each project's counts.
A run that only replayed commits has no `sweep.json`, and its page is that section alone.

Where the run measured a paired isolated or budget arm, the page has one table per arm of it and
the shared arm over the rows both measured (rows narrowed, median share selected, tests run,
selected seconds, recording seconds), names each project whose arm did not run or did not finish, with the reason, and counts
the projects whose budget picked no class to isolate (by design, left out of the budget figure).

Under the results line, the shared arm's recall over every merged project with its missed count
split into order-dependent and other misses (`sweep.json`'s `recall`); each project's missed counts
carry their order-dependent part and the tests a timed-out build did not reach, and a project with tests `sweep.json` flags `unstable` names them.

"Not measured" lists each project and arm that measured nothing, with its cause
(`sweep.json`'s `not_measured`), an expected one with its project file's reason; skips by design are left
to the file. Below it, each project whose budget recording is there although its file says it may not be.

"Clean first builds" names each project whose first build with yoriwake did not pass, those that
fail only with it before the others, and last each known failure with its reason (`sweep.json`'s
`first_builds`).

With `--doctor-check`, a section compares what `yoriwakeDoctor` said of each project with what its
recording saw (`doctor_check.py --merge`): every disagreement in full, then a line per project
with each check's verdict and the doctor's seconds, and the seconds of all against their budget.

It reports and never judges: it exits 0, and a file it cannot read is a line on the page.

    python3 bench/sweep_page.py merged unpacked >> "$GITHUB_STEP_SUMMARY"

`merged/` is `merge.py --out`, with `sweep.json` at its top or under one shape-set folder;
`unpacked/<project>/` is the record job's state, as the merge step unpacks it.
"""

import argparse
import glob
import json
import os
import sys
from collections import Counter

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import first_build  # noqa: E402
import merge  # noqa: E402  (one split of a row's missed tests)
import run as run_names  # noqa: E402  (the runs of the unmodified suite, named once)

# The induced failures the selected arm did not catch, or that count as neither caught nor missed.
# One test can sit in two of them (a test failing unmutated is also one that ran but passed).
NOT_CAUGHT = ("missed", "ran_but_passed", "undetermined", "nondeterministic", "container_failed",
              "fails_unmutated", "shared_key", "not_reached")

SKIPPED_NOTE = ("† full arm skipped: the complement's classes and seconds when it ran, else the "
                "selected arm stood as the full run, as it forced or left out no test.")
# What a record job's own runs with yoriwake are called in `baseline_removed`.
WITH_YORIWAKE = {run_names.FIRST_BUILD, run_names.RECORDING}


def find_sweep(merged_dir):
    """The one `sweep.json` under `merged_dir`, or None."""
    found = sorted(os.path.join(root, "sweep.json") for root, _, names in os.walk(merged_dir)
                   if "sweep.json" in names)
    return found[0] if found else None


def _cell(value):
    return "" if value is None else str(value)


def _seconds(value):
    return "" if not isinstance(value, (int, float)) else f"{value:.0f}"


def _percent(value):
    return "" if not isinstance(value, (int, float)) else f"{100 * value:.1f}%"


def _code(text):
    """Inline code a table cell can hold."""
    return "`" + str(text).replace("`", "'").replace("|", "\\|") + "`"


def short_target(target):
    """A row's target as file and member: the path's last segment, then the rest unchanged."""
    if not target:
        return ""
    path, sep, member = str(target).partition("::")
    return os.path.basename(path) + sep + member


def caught(row):
    """Induced failures the selected arm ran and saw fail; None when the row has no full figure."""
    induced = row.get("full_failures")
    if not isinstance(induced, int):
        return None
    lost = {test for field in NOT_CAUGHT for test in row.get(field) or []}
    return max(induced - len(lost), 0)


def _missed(count, order_dependent, not_reached=0):
    """A missed count with its order-dependent part beside it, when it has one, and what a build that
    ended at the project's own time limit did not reach: selected, so not among the missed."""
    return (f"{count} ({order_dependent} order-dependent)" if order_dependent else str(count)) \
        + (f", {not_reached} not reached" if not_reached else "")


def recall_line(recall):
    """The shared arm's recall over every merged project, split; nothing when the merge wrote no
    split (a sweep merged before it)."""
    if not isinstance(recall, dict):
        return []
    return [f"Recall: {recall.get('missed')} missed ({recall.get('order_dependent')} "
            f"order-dependent, {recall.get('other')} other) of {recall.get('induced')} failures "
            f"induced across {recall.get('changes')} changes where a miss was possible, fixture "
            f"projects included; {recall.get('undetermined')} undetermined"
            + (f", {recall['not_reached']} selected but not reached by a build that ended at the "
               f"project's own time limit" if recall.get("not_reached") else "") + ".", ""]


def row_line(position, row):
    skipped = bool(row.get("full_arm_skipped"))
    if skipped and row.get("complement_classes") is not None:
        full_tests = f"{row['complement_classes']} classes †"
        full_seconds = _seconds(row.get("complement_seconds"))
    else:
        full_tests = _cell(row.get("full_distinct")) + (" †" if skipped else "")
        full_seconds = _seconds(row.get("full_seconds"))
    induced, already = row.get("full_failures"), row.get("already_failing")
    failed = "" if induced is None else str(induced) if already is None else f"{induced} + {already}"
    missed = row.get("missed")
    cells = [str(position), _code(short_target(row.get("target"))),
             _cell(row.get("decision_outcome") or row.get("status")),
             _cell(row.get("selected_distinct")), _cell(caught(row)),
             _seconds(row.get("selected_seconds")), full_tests, failed, full_seconds,
             "" if not isinstance(missed, list)
             else _missed(len(missed), len(merge.order_dependent_misses(row)),
                          len(row.get("not_reached") or []))]
    return "| " + " | ".join(cells) + " |"


def record_line(data):
    parts = []
    if isinstance(data.get("capture_seconds"), (int, float)):
        parts.append(f"capture {_seconds(data['capture_seconds'])} s")
    if isinstance(data.get("baseline_seconds"), (int, float)):
        repeats = data.get("baseline_repeats")
        parts.append(f"baseline {_seconds(data['baseline_seconds'])} s"
                     + (f" ({repeats} unmodified runs asked for)" if repeats is not None else ""))
    preflight = data.get("preflight")
    if isinstance(preflight, dict) and isinstance(preflight.get("seconds"), (int, float)):
        parts.append(f"preflight {_seconds(preflight['seconds'])} s")
    if data.get("rows_past_target") is not None:
        parts.append(f"{data['rows_past_target']} rows past the target")
    return "Record: " + (", ".join(parts) if parts else "no figures recorded") + "."


def already_failing(unpacked_dir, name, data):
    """Lines naming the project's already-failing tests once, or saying where its set came from."""
    caches = sorted(glob.glob(os.path.join(unpacked_dir, name, "logs", "**", "baseline-cache.json"),
                              recursive=True))
    if not caches:
        if data.get("paired_with"):
            return [f"Already failing: from the paired file {_code(data['paired_with'])}, whose "
                    f"set this arm's rows share."]
        return ["Already failing: no baseline cache in this run's record state (a project an "
                "earlier run measured keeps its set in that run's artifacts)."]
    names = set()
    for path in caches:
        try:
            with open(path, encoding="utf-8") as handle:
                cached = json.load(handle)
            keys = cached.get("already_failing_methods")
            if keys is None:
                keys = cached.get("already_failing") or []
            names.update(f"{test[0]}::{test[1]}" for test in keys)
        except (OSError, ValueError, TypeError, IndexError, AttributeError) as error:
            return [f"Already failing: {_code(os.path.relpath(path, unpacked_dir))} could not be "
                    f"read ({type(error).__name__})."]
    if not names:
        return ["Already failing on the unmutated tree: none."]
    return [f"Already failing on the unmutated tree ({len(names)}):", ""] + [
        f"- {_code(test)}" for test in sorted(names)]


def failed_only_with_yoriwake(data):
    """A line naming the tests that failed in a run of the unmodified suite with yoriwake, the first
    build or the recording, and in no run without it: flaky, or broken by the plugin."""
    names = sorted(test for test, runs in (data.get("baseline_removed") or {}).items()
                   if runs and set(runs) <= WITH_YORIWAKE)
    if not names:
        return []
    said = [f"{_code(test)} ({', '.join(data['baseline_removed'][test])})" for test in names]
    return ["", f"**Failed on the unmodified tree with yoriwake and in no run without it "
            f"({len(names)}):** {', '.join(said)}."]


def project_section(name, path, unpacked_dir, unstable=()):
    try:
        with open(path, encoding="utf-8") as handle:
            data = json.load(handle)
        rows = data.get("mutations") or []
        if not isinstance(rows, list) or not all(isinstance(row, dict) for row in rows):
            raise ValueError("its rows are not a list of objects")
    except (OSError, ValueError) as error:
        return [f"- **{name}**: {_code(os.path.basename(path))} could not be read "
                f"({type(error).__name__}).", ""]
    narrowed = sum(1 for row in rows if row.get("decision_outcome") == "narrowed")
    missed = sum(len(row.get("missed") or []) for row in rows)
    alone = sum(len(merge.order_dependent_misses(row)) for row in rows)
    missed = f"{missed} missed" + (f" ({alone} order-dependent)" if alone else "")
    unreached = merge.not_reached(rows)
    missed += f", {unreached} not reached" if unreached else ""
    lines = ["<details>",
             f"<summary>{name}: {len(rows)} rows, {narrowed} narrowed, {missed}</summary>",
             "", record_line(data), "",
             "| # | target | outcome | selected tests | caught | selected s | full tests "
             "| failed (induced + already) | full s | missed |",
             "|---|---|---|---|---|---|---|---|---|---|"]
    lines += [row_line(position, row) for position, row in enumerate(rows, start=1)]
    lines.append("")
    if any(row.get("full_arm_skipped") for row in rows):
        lines += [SKIPPED_NOTE, ""]
    if unstable:
        # Failed on changes to 3 or more files and passed once in the selected arm: still counted.
        lines += [f"Unstable: {', '.join(_code(test) for test in unstable)}.", ""]
    lines += already_failing(unpacked_dir, name, data)
    lines += failed_only_with_yoriwake(data)
    lines += ["", "</details>", ""]
    return lines


def cause_section(folder, projects):
    """Per project, how many measured rows did not narrow for each cause (`narrowing_cause`); a
    row written before causes were recorded counts as `unrecorded`. A file that cannot be read is left
    to its project's section to name."""
    lines = []
    for name in projects:
        try:
            with open(os.path.join(folder, f"{name}.json"), encoding="utf-8") as handle:
                rows = json.load(handle).get("mutations") or []
            # Only rows whose selecting arm ran and was read: a row set apart (invalid, stalled,
            # build-failed) has no decision fields and is not a run that failed to narrow.
            causes = Counter(row.get("narrowing_cause") or "unrecorded" for row in rows
                             if "decision_outcome" in row)
        except (OSError, ValueError, TypeError, AttributeError):
            continue
        causes.pop("narrowed", None)
        lines += [f"| {name} | {_code(cause)} | {count} |"
                  for cause, count in sorted(causes.items(), key=lambda e: (-e[1], e[0]))]
    if not lines:
        return []
    return ["### Why rows did not narrow", "", "| Project | Cause | Rows |", "|---|---|---:|",
            *lines, ""]


ARM_TITLES = {
    "isolated": ("Isolated capture", "a map recorded with a fresh test JVM per class"),
    "budget": ("Isolated-capture budget 2x",
               "a map recorded within a 2x isolated-capture budget over the shared one, its picked "
               "classes in as many JVMs at once as the build's own test forks"),
}


def isolated_section(states, arm="isolated", empty_picks=()):
    """Both arms side by side per project, from `sweep.json`'s `isolated` (or `budget`) entry, over
    the rows both arms measured; a project whose arm did not run or finish is a line with its
    reason, except those in `empty_picks`, whose budget picked no class: one line counts them."""
    if not isinstance(states, dict) or not states:
        return []
    ran = {name: state for name, state in sorted(states.items())
           if isinstance(state, dict) and state.get("status") == "ran"
           and isinstance(state.get("shared"), dict) and isinstance(state.get(arm), dict)}
    title, recorded = ARM_TITLES[arm]
    lines = [f"### {title}, paired ({len(ran)} of {len(states)} projects)", ""]
    if ran:
        lines += [f"Each row's change measured a second time against {recorded}, shared arm → "
                  f"{arm} arm, over the rows both measured. A change that broke no test cannot show a "
                  f"miss, so the {arm} arm only asked what it would select (*asked*): the median "
                  f"share is counted from every row's decision, the tests run and the seconds over the "
                  f"rows both arms ran. The seconds are single untimed runs.",
                  "",
                  "| Project | Rows | Narrowed | Median share | Tests run | Selected s | Recording s "
                  "| Missed |",
                  "|---|---:|---:|---:|---:|---:|---:|---:|"]
        for name, state in ran.items():
            shared, isolated = state["shared"], state[arm]
            pair = lambda field, show=_cell: (  # noqa: E731
                f"{show(shared.get(field))} → {show(isolated.get(field))}")
            rows = _cell(state.get("paired_rows"))
            if state.get("asked_rows"):
                rows += f", {state['asked_rows']} asked"
            if state.get("slices_measured") != state.get("slices"):
                # Fewer slices than the shared arm's: say so where the figures are read.
                rows += (f" ({_cell(state.get('slices_measured'))} of "
                         f"{_cell(state.get('slices'))} slices)")
            missed = lambda side: ("" if side.get("missed") is None  # noqa: E731
                                   else _missed(side["missed"], side.get("order_dependent"),
                                                side.get("not_reached")))
            lines.append(f"| {name} | {rows} | {pair('narrowed')} | "
                         f"{pair('share_median', _percent)} | {pair('tests_run')} | {pair('selected_seconds', _seconds)} | "
                         f"{pair('recording_seconds', _seconds)} | "
                         f"{missed(shared)} → {missed(isolated)} |")
        lines.append("")
    lines += [f"- **{name}**: {arm} arm {_cell((state or {}).get('status')) or 'unknown'}"
              f"{': ' + str(state['reason']) if (state or {}).get('reason') else ''}"
              for name, state in sorted(states.items())
              if name not in ran and name not in empty_picks
              and isinstance(state, (dict, type(None)))]
    empty = sorted(name for name in empty_picks if name in states and name not in ran)
    if empty:
        # By design: such a map is the shared one, and its rows would repeat the shared arm's.
        lines.append(f"- {len(empty)} project(s) picked no test class within the budget, so their "
                     f"map is the shared one and they are left out: {', '.join(empty)}")
    return lines + [""]


def ordered_section(figure):
    """How much sooner a run in fail-fast order showed its first failure, from `sweep.json`'s `ordered`,
    and every edit whose failures the order changed, by name."""
    if not isinstance(figure, dict):
        return []
    sec = lambda value: "n/a" if value is None else f"{value:.2f} s"  # noqa: E731
    ratio = figure.get("ratio_median")
    lines = [f"### Fail-fast order ({figure['timed_rows']} of {figure['rows']} edits timed, "
             f"{figure['timed_projects']} projects)", "",
             "Each narrowed edit that broke a test ran its selected tests once more with "
             "`-Pyoriwake.failFastOrder`, after its other runs. From the start of a run's first test class to the end of its "
             f"first failure: median {sec(figure.get('default_seconds_median'))} in the suite's order, "
             f"{sec(figure.get('ordered_seconds_median'))} in this one"
             + (f", median ratio {ratio:.2f}" if ratio is not None else "")
             + f"; sooner on {figure['sooner']}, later on {figure['later']}. One run each, the ordered "
               "one always later, on a warmer machine; the start of the build and of its first test JVM is in "
               "neither. Neither starts from Gradle's list of the classes that failed last.", ""]
    said = {name: count for name, count in (figure.get("orders") or {}).items() if name != "fail-fast"}
    lines += [f"- not ordered, {name}: {count}" for name, count in said.items()]
    lines += [f"- not run, {name}: {count}" for name, count in (figure.get("not_run") or {}).items()]
    timed_out = figure.get("timed_out") or {}
    if timed_out:
        lines.append(f"- ended at the project's own time limit, so compared with nothing: "
                     f"{sum(timed_out.values())} ("
                     + ", ".join(f"{name} {count}" for name, count in timed_out.items()) + ")")
    for field, text, shown in (("not_shown", "failed in the suite's order only", 5),
                               ("shown_only_ordered", "failed in fail-fast order only", 5),
                               ("failed_only_ordered", "failed in fail-fast order only, and not by the edit: "
                                                       "a test that depends on its order, or flaky", None)):
        for project, rows in (figure.get(field) or {}).items():
            lines += [f"- **{project}** {_code(target)}: {text}: {', '.join(map(_code, tests[:shown]))}"
                      + (f" and {len(tests) - shown} more" if shown and len(tests) > shown else "")
                      for target, tests in rows]
    for project, targets in (figure.get("ran_other_tests") or {}).items():
        lines.append(f"- **{project}**: the two runs held other tests on {len(targets)} edit(s): "
                     f"{', '.join(map(_code, targets[:5]))}")
    return lines + [""]


def short_list_lines(short):
    """A line naming the projects whose shortened list ended before enough edits counted."""
    if not isinstance(short, dict) or not short:
        return []
    named = ", ".join(f"{name} ({drawn} of {limit} edits)" for name, (drawn, limit) in sorted(short.items()))
    return [f"Ended a shortened list without reaching the narrowed target, so an edit where a miss could "
            f"show may not have been drawn: {named}.", ""]


def not_measured_section(sweep, missing):
    """One line per project and arm that measured nothing, with its cause, skips by design left
    off; a `sweep.json` written before `not_measured` names its missing projects instead."""
    entries = sweep.get("not_measured")
    if not isinstance(entries, list):
        lines = [f"- **{name}**: {reason}" for name, reason in sorted(missing.items())]
    else:
        lines = []
        for entry in entries:
            if not isinstance(entry, dict) or entry.get("status") == "by-design":
                continue
            where = f" {entry['slice']}" if entry.get("slice") else ""
            detail = f": {entry['cause_detail']}" if entry.get("cause_detail") else ""
            known = (f"; expected: {entry.get('expected_because')}"
                     if entry.get("status") == merge.EXPECTED else "")
            lines.append(f"- **{entry.get('project')}** {entry.get('arm')}{where}: "
                         f"{_code(entry.get('cause'))}{detail}{known}")
    if not lines:
        return []
    return [f"### Not measured ({len(lines)})", "", *lines, ""]


def recorded_all_the_same(names):
    """A line per project whose budget recording is there although its file says it may lack one."""
    if not isinstance(names, list) or not names:
        return []
    return [*(f"**{name}** has a budget recording: remove `{merge.MAY_LACK}` from "
              f"`bench/projects/{name}.toml`." for name in names), ""]


def first_build_section(builds):
    """Each project whose clean first build with yoriwake did not pass, whose failure it is and what
    went wrong, those of yoriwake's own first; and what these builds took."""
    if not isinstance(builds, dict) or not builds:
        return []
    odd = sorted(((record.get("status") != first_build.OWN, name, record)
                  for name, record in builds.items()
                  if record.get("status") not in (first_build.OK, first_build.KNOWN)),
                 key=lambda entry: entry[:2])
    known = {name: record for name, record in sorted(builds.items())
             if record.get("status") == first_build.KNOWN}
    own = sum(1 for other, _, _ in odd if not other)
    seconds = sum(took or 0 for record in builds.values()
                  for took in (record.get("seconds") or {}).values())
    title = f": {own} fail{'s' if own == 1 else ''} only with yoriwake" if own else ""
    return [f"### Clean first builds with yoriwake ({len(builds)}){title}", "",
            *[f"- **{name}**: {_code(record.get('status'))}, {record.get('phase')}: "
              f"{record.get('cause')}" for _, name, record in odd],
            *[f"- **{name}**: {_code(record['status'])}, {_code(cls)}: {why}"
              for name, record in known.items() for cls, why in record["known_because"].items()],
            *([""] if odd or known else []),
            f"{len(builds) - len(odd) - len(known)} of {len(builds)} passed; {seconds / 60:.1f} runner minutes.",
            ""]


def page(merged_dir, unpacked_dir, run=None):
    sweep_path = find_sweep(merged_dir)
    if sweep_path is None:
        return f"## Sweep\n\nNo `sweep.json` under `{merged_dir}`: nothing was merged.\n"
    try:
        with open(sweep_path, encoding="utf-8") as handle:
            sweep = json.load(handle)
        projects, missing = list(sweep.get("projects") or []), dict(sweep.get("missing") or {})
    except (OSError, ValueError, TypeError, AttributeError) as error:
        return f"## Sweep\n\n`{sweep_path}` could not be read ({type(error).__name__}).\n"
    arm = sweep.get("arm") or "unknown"
    lines = [f"## Sweep run {run}, {arm} arm" if run else f"## Sweep, {arm} arm", ""]
    try:
        lines += first_build_section(sweep.get("first_builds"))
    except Exception as error:  # noqa: BLE001 -- an odd entry must not cost the page its rows
        lines += [f"The first builds could not be shown ({type(error).__name__}).", ""]
    lines += not_measured_section(sweep, missing)
    lines += recorded_all_the_same(sweep.get("budget_recorded"))
    where = "the `sweep-results` artifact of this run holds the merged results"
    if run:
        # Named, not checked: the merge step may have stopped before it created the release.
        where += (f"; the draft release `sweep-{run}`, once the merge step has created it, holds them "
                  f"with the maps and decision records")
    lines += [f"Results: {where}.", ""]
    lines += recall_line(sweep.get("recall"))
    lines += short_list_lines(sweep.get("short_lists"))
    empty_picks = {entry.get("project") for entry in sweep.get("not_measured") or []
                   if isinstance(entry, dict) and entry.get("status") == "by-design"
                   and entry.get("cause") == "empty-pick"}
    for paired in ARM_TITLES:
        try:
            lines += isolated_section(sweep.get(paired), paired,
                                      empty_picks if paired == "budget" else ())
        except Exception as error:  # noqa: BLE001 -- an odd entry must not cost the page its rows
            lines += [f"The {paired} arm's figures could not be shown ({type(error).__name__}).",
                      ""]
    try:
        lines += ordered_section(sweep.get("ordered"))
    except Exception as error:  # noqa: BLE001 -- an odd entry must not cost the page its rows
        lines += [f"The fail-fast order's figure could not be shown ({type(error).__name__}).", ""]
    folder = os.path.dirname(sweep_path)
    lines += cause_section(folder, projects)
    lines += [f"### Projects ({len(projects)})", ""]
    for name in projects:
        path = os.path.join(folder, f"{name}.json")
        try:
            lines += project_section(name, path, unpacked_dir,
                                     (sweep.get("unstable") or {}).get(name) or ())
        except Exception as error:  # noqa: BLE001 -- one odd file must not cost the others their sections
            lines += [f"- **{name}**: {_code(os.path.basename(path))} could not be shown "
                      f"({type(error).__name__}).", ""]
    return "\n".join(lines)


def _share(part, whole):
    return f"{100 * part / whole:.1f}%" if whole else "n/a"


def _count_table(header, counts, whole, of):
    lines = [f"| {header} | Commits | Share of {of} |", "|---|---:|---:|"]
    lines += [f"| {_code(name)} | {count} | {_share(count, whole)} |"
              for name, count in counts.items()]
    return lines + [""]


def narrow_dependencies_lines(block):
    """The paired ask's block of the real-commit figure, or nothing when the merge has none."""
    if not block:
        return []
    replayed, asked = block["replayed"], block["asked"]
    median = block.get("median_share")
    lines = ["### Version-only commits with `-Pyoriwake.narrowDependencies`", "",
             f"{replayed} version-only commits replayed, as the harness classifies them, over "
             f"{block.get('projects')} projects, {asked} asked a second time with the flag. "
             f"**{block['narrowed']} narrowed ({_share(block['narrowed'], asked)} of those "
             f"asked)**, {block['per_jar']} of them forced "
             f"without it, so by the per-jar rule"
             f"{f'; median share of the tests {100 * median:.1f}%' if median is not None else ''}. "
             f"{block['forced']} ran everything with the flag for a named cause, "
             f"{block['unrecorded']} for none recorded, {sum(block['not_asked'].values())} were not "
             f"asked a second time. The share above stays the answer without the flag.", ""]
    if not block.get("sums"):
        lines += ["**THE COUNTS DO NOT ADD UP. Do not quote this block.**", ""]
    if block.get("causes"):
        lines += _count_table("Cause with the flag", block["causes"], asked, "asked twice")
    if block.get("not_asked"):
        lines += _count_table("Not asked with the flag", block["not_asked"], replayed,
                              "version-only")
    return lines


def replay_section(path):
    """The real-commit figure of `commit_replay.py --merge`: the share that narrowed and the
    causes are over the commits replayed, the reasons a commit was not asked over those drawn."""
    title = "## Real commits replayed"
    try:
        with open(path, encoding="utf-8") as handle:
            merged = json.load(handle)
        figure, projects = merged["figure"], dict(merged.get("projects") or {})
        replayed, narrowed = figure["replayed"], figure["narrowed"]
        lines = [title, "",
                 f"**{narrowed} of {replayed} real commits narrowed "
                 f"({_share(narrowed, replayed)})**, over {len(projects)} projects; "
                 f"{figure['selected_fewer']} of them selected fewer tests than the map knows. "
                 f"{figure['forced']} ran everything for a named cause, {figure['unrecorded']} "
                 f"for none recorded. {figure['drawn']} commits were drawn and "
                 f"{figure['drawn'] - replayed} not asked.", "",
                 f"Window: {merged.get('window')}; commits per project: "
                 f"{', '.join(merged.get('commits') or []) or 'not recorded'}. Plugin commit: "
                 f"{', '.join(_code(c) for c in merged.get('plugin_commits') or []) or 'not recorded'}.",
                 ""]
        if not figure.get("sums"):
            lines += ["**THE COUNTS DO NOT ADD UP: a row carries an outcome this page does not "
                      "know. Do not quote the figure.**", ""]
        if figure.get("causes"):
            lines += ["### Why the rest ran everything", ""]
            causes = dict(figure["causes"])
            if figure["unrecorded"]:
                causes["no kind recorded"] = figure["unrecorded"]
            lines += _count_table("Cause", causes, replayed, "replayed")
        if figure.get("not_asked"):
            lines += ["### Not asked", ""]
            lines += _count_table("Reason", figure["not_asked"], figure["drawn"], "drawn")
        lines += narrow_dependencies_lines(merged.get("narrow_dependencies"))
        for label, names in (("No file from its record job", merged.get("missing")),
                             ("Stopped by the time budget", merged.get("cut_short")),
                             ("Tree not put back to the pin", sorted(
                                 name for name, entry in projects.items()
                                 if entry.get("tree_restored") is False))):
            if names:
                lines += [f"{label} ({len(names)}): {', '.join(names)}.", ""]
        skipped = merged.get("not_replayed") or {}
        if skipped:
            lines += [f"Not replayed ({len(skipped)}): "
                      + "; ".join(f"{name} ({reason})" for name, reason in sorted(skipped.items()))
                      + ".", ""]
        lines += ["### Per project", "",
                  "| Project | Drawn | Replayed | Narrowed | Forced | No kind | Not asked | "
                  "Leading cause |", "|---|---:|---:|---:|---:|---:|---:|---|"]
        for name, entry in sorted(projects.items()):
            counts = entry["distribution"]
            leading = next(iter(counts.get("causes") or {}), "")
            lines.append(f"| {name} | {counts['drawn']} | {counts['replayed']} | "
                         f"{counts['narrowed']} | {counts['forced']} | {counts['unrecorded']} | "
                         f"{counts['drawn'] - counts['replayed']} | {_code(leading) if leading else ''} |")
        lines += [""] + [f"- {caveat}" for caveat in merged.get("caveats") or []] + [""]
        return "\n".join(lines)
    except (OSError, ValueError, TypeError, KeyError, AttributeError) as error:
        return f"{title}\n\n`{path}` could not be read ({type(error).__name__}).\n"


def doctor_section(path):
    """What the doctor said against what the recordings saw, of `doctor_check.py --merge`."""
    title = "## Doctor against the recordings"
    try:
        with open(path, encoding="utf-8") as handle:
            merged = json.load(handle)
        def cell(text):
            return _cell(text).replace("|", "\\|")

        projects, missing = dict(merged["projects"]), list(merged.get("missing") or [])
        disagreeing = list(merged["disagreeing"])
        lines = [title, "",
                 f"`yoriwakeDoctor` compared with the recording of the same task on "
                 f"{merged['checked']} of {len(projects) + len(missing)} projects: "
                 f"**{len(disagreeing)} disagree**. Its builds took {merged['seconds'] / 60:.1f} "
                 f"runner minutes, of a budget of {merged['budget_runner_hours'] * 60:.0f}.", ""]
        if disagreeing:
            lines += ["### Disagreements", ""]
            lines += [f"- **{name}**, {check}: {_cell(projects[name]['checks'][check]['why'])}"
                      for name in disagreeing for check in projects[name]["disagreements"]] + [""]
        notes = [(name, note) for name, entry in projects.items() for note in entry.get("notes") or []]
        if notes:
            lines += ["### Loaded libraries the doctor lists under no such name", ""]
            lines += [f"- **{name}**: {_cell(note)}" for name, note in notes] + [""]
        checks = list(merged["verdicts"])
        lines += ["### Per project", "", f"| Project | {' | '.join(checks)} | Doctor s |",
                  "|---|" + "---|" * len(checks) + "---:|"]
        for name, entry in sorted(projects.items()):
            if entry["status"] == "ran":
                found = [entry["checks"][check] for check in checks]
                cells = [f"not compared: {cell(one['why'])}" if one["verdict"] == "not-compared"
                         else f"**{one['verdict']}**" if one["verdict"] == "disagree"
                         else one["verdict"] for one in found]
            else:
                cells = [f"{entry['status']}: {cell(entry.get('cause'))}"] + [""] * (len(checks) - 1)
            lines.append(f"| {name} | {' | '.join(cells)} | {_seconds(entry.get('seconds'))} |")
        if missing:
            lines += ["", f"No file from its record job ({len(missing)}): {', '.join(missing)}."]
        return "\n".join(lines + [""])
    except (OSError, ValueError, TypeError, KeyError, AttributeError) as error:
        return f"{title}\n\n`{path}` could not be read ({type(error).__name__}).\n"


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("merged", help="the merge's output directory")
    parser.add_argument("unpacked", help="the record jobs' unpacked state, one directory per project")
    parser.add_argument("--commit-replay", metavar="FILE",
                        help="the merged real-commit figure, shown first when the file exists")
    parser.add_argument("--doctor-check", metavar="FILE",
                        help="the doctor's findings against the recordings, shown when the file exists")
    args = parser.parse_args(argv)
    replayed = args.commit_replay and os.path.isfile(args.commit_replay)
    if replayed:
        print(replay_section(args.commit_replay))
    # A run that only replayed commits merged no rows, and says so nowhere.
    if not replayed or find_sweep(args.merged) is not None:
        print(page(args.merged, args.unpacked, os.environ.get("GITHUB_RUN_ID")))
    if args.doctor_check and os.path.isfile(args.doctor_check):
        print(doctor_section(args.doctor_check))
    return 0


if __name__ == "__main__":
    sys.exit(main())
