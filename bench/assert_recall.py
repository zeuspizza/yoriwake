"""Turns a sweep's results into a pass or a fail.

The sweep itself reports and exits zero, because a harness that stops at the first bad mutation
measures less than one that finishes. This is the part that has an opinion, so CI can gate on it.

Exits non-zero when:

  - any mutation missed a failure -- a test that failed in the full run was never selected. This is
    the failure this whole project exists to prevent, and there is no acceptable count of it above
    zero.
  - nothing was actually asked. A sweep where every mutation broke no test reports "0 missed" while
    having tested nothing, and a green tick for that is worse than no tick: it is the silent-skip
    shape, one level up.

Also reports, and never fails on, the narrowing rate: how often selection ran less than everything,
and by how much. That is the number that decides whether the tool is worth its capture cost, and
until now nothing computed it -- every recall sweep had the data in its results file and threw it
away. It is reported rather than gated because narrowing is economics, not safety: a sweep that
narrows nothing is disappointing, while a sweep that misses a failure is broken.

Reports but does not fail on:

  - tests that gave different answers to identical isolated re-runs. Neither missed nor clean: the
    tree was held still and the test contradicted itself, so nothing it did in either arm is
    evidence about selection. A sweep where EVERY answered row was one of these still fails, for
    the same reason a sweep that asked nothing does.
  - failures that ran but stopped failing. The test was selected and executed, so selection did its
    job; it passed because something it depends on did not run before it, or because it is flaky.
    Both are real problems, neither is a skip, and failing the build on flakiness would train people
    to ignore this job.
"""

import json
import os
import statistics
import sys

# The capture openers come from `run.py` rather than being spelled again here. This project has been
# bitten more than once by one contract living in two files, only one of which gets updated --
# `ModuleContractTest` exists for that reason -- and this particular contract is already the subject
# of the defect the function below documents.
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import run  # noqa: E402



# Refusal kinds a user asks for (`RefusalKind.requested` in the plugin): a full run requested on the
# command line, by a branch the build lists in `fullRunBranches`, or in a commit message, and tests
# named with `--tests`.
REQUESTED_DECLINES = {"full-run-requested", "full-run-branch", "full-run-commit", "full-run-scheduled", "tests-named"}

def declined_to_narrow(finding):
    """Whether the SELECTOR refused to narrow on this row, whatever the two arms' counts say.

    Comparing counts alone reported kestra as "1 of 4 narrowed, ran 99.8% of the suite" for a forced
    full run whose two arms happened to execute one different test -- and that invented figure was
    published as evidence that kestra's coverage is too dense to discriminate. It is not: its median
    class selects 2.1% of the suite.

    **AND THE OPPOSITE DEFECT SHIPPED HERE FOR LONGER.** The test used to be "does this row carry ANY
    `full_run_reason`", on the reasoning that only a declining run records one. That stopped being
    true the moment `fa84407` made the field populate: `run.py`'s scrape was missing one of the
    plugin's three CAPTURE openers, so *"narrowing, so nothing is instrumented and the map is left
    alone"* landed in the field on rows that had narrowed. Over one corpus run, **136 of 167
    genuinely-narrowed rows, 81%, read as full runs**, and thirteen of seventeen projects reported
    that nothing narrowed.

    So the TOKEN is asked when the row has one, and where it does not the counts decide and the
    caller says so. Guessing from prose is what produced the 81%.
    """
    outcome = finding.get("decision_outcome")
    if outcome is not None:
        # `not-decided` means discovery never asked, which is not a refusal and must not read as one.
        return outcome == "full-run"
    # No token: this row predates the selector recording its outcome. Fall back to the prose, but
    # only after the lines that are not refusals have been taken out of it.
    return run.is_force_reason(finding.get("full_run_reason"))


def narrowed_at_all(finding):
    """Whether selection ran less than everything on this row.

    MODULE-LEVEL, AND THAT IS THE POINT. `corpus_state.py` needs exactly this question to decide
    whether a row is one where a miss was POSSIBLE, and a second copy of it there would be one
    contract living in two files with only one of them updated -- which is the shape of most of the
    defects this harness has found in itself. Returns False on a row carrying neither count.
    """
    if not isinstance(finding.get("selected_distinct"), int):
        return False
    if not isinstance(finding.get("full_distinct"), int) or not finding["full_distinct"]:
        return False
    return (not declined_to_narrow(finding)
            and finding["selected_distinct"] < finding["full_distinct"])


def forcing_row_narrowed(finding):
    """Whether a `forcing/v1` row escaped the rule that forces it: selection ran less than
    everything, or the selector recorded that it narrowed even where its pick was every test."""
    return narrowed_at_all(finding) or finding.get("decision_outcome") == "narrowed"


# A row whose selecting arm answered: it narrowed or forced. Any other status asked nothing.
MEASURED_STATUSES = ("checked", "no-effect")


def forcing_summary(findings, flag_on=False):
    """`forcing/v1`'s figure, per family: the rows, the forced rows that ran everything, and the
    kinds they forced on (`full_run_kind`, with the refusal kind where the daemon refused).

    `flag_on` adds how the rest narrowed: `narrowed` rows, each one's share of the tests
    (`selected_distinct / full_distinct`, under `shares` and summarised by `share`), `per_jar`
    narrowed rows whose rules hold the per-jar rule, `not_measured` rows by status (a row whose
    selecting arm answered nothing, as a test task Gradle took from its cache), and `sums`,
    whether narrowed, forced and not measured make the rows.

    A line-only family's measured rows add `line_only`: the rows the flag-on explain selected
    fewer tests on than the flag-off one (`fewer`), each such ratio, the paths the flag kept
    changed by reason, and the rows where a miss was possible with the failures missed.
    """
    families = {}
    for row in findings:
        entry = families.setdefault(row.get("kind"), {"rows": 0, "forced": 0, "kinds": {}})
        entry["rows"] += 1
        if flag_on and row.get("kind") in run.forcing_mutations.NARROW_LINE_ONLY_FAMILIES \
                and row.get("status") in MEASURED_STATUSES:
            add_line_only(entry.setdefault("line_only", empty_line_only()), row)
        if flag_on:
            entry.setdefault("narrowed", 0)
            entry.setdefault("shares", [])
            entry.setdefault("per_jar", 0)
            entry.setdefault("not_measured", {})
            if row.get("status") not in MEASURED_STATUSES:
                status = row.get("status") or "unstated"
                entry["not_measured"][status] = entry["not_measured"].get(status, 0) + 1
                continue
        if declined_to_narrow(row):
            entry["forced"] += 1
            kind = row.get("full_run_kind") or "unknown"
            if row.get("refusal_kind"):
                kind = f"{kind}/{row['refusal_kind']}"
            entry["kinds"][kind] = entry["kinds"].get(kind, 0) + 1
        elif flag_on and forcing_row_narrowed(row):
            entry["narrowed"] += 1
            if run.SHARES_JVM_CHANGED_JAR_RULE in (row.get("rule_counts") or {}):
                entry["per_jar"] += 1
            if isinstance(row.get("selected_distinct"), int) \
                    and isinstance(row.get("full_distinct"), int) and row["full_distinct"]:
                entry["shares"].append(round(row["selected_distinct"] / row["full_distinct"], 4))
    if flag_on:
        for entry in families.values():
            close_narrowing(entry)
    return dict(sorted(families.items(), key=lambda item: str(item[0])))


def empty_line_only():
    return {"explained": 0, "unexplained": 0, "fewer": 0, "more": 0, "ratios": [], "kept": {},
            "miss_possible": 0, "missed": 0}


def add_line_only(line_only, row):
    """Adds one measured line-only row to a family's `line_only` counts."""
    on, off = row.get("flag_on_explained"), row.get("flag_off_selected")
    if isinstance(on, int) and isinstance(off, int):
        line_only["explained"] += 1
        if on < off:
            line_only["fewer"] += 1
            line_only["ratios"].append(round(on / off, 4))
        # The flag only removes paths from the change set: more tests with it is a finding.
        elif on > off:
            line_only["more"] += 1
    else:
        line_only["unexplained"] += 1
    for reason, count in (row.get("line_only_kept") or {}).items():
        line_only["kept"][reason] = line_only["kept"].get(reason, 0) + count
    if row.get("full_failures"):
        line_only["miss_possible"] += 1
        line_only["missed"] += len(row.get("missed") or [])


def sum_line_only(entries):
    """One `line_only` block over several, with the ratios' median and range."""
    total = empty_line_only()
    for entry in entries:
        for key in ("explained", "unexplained", "fewer", "more", "miss_possible", "missed"):
            total[key] += entry.get(key) or 0
        total["ratios"] += entry.get("ratios") or []
        for reason, count in (entry.get("kept") or {}).items():
            total["kept"][reason] = total["kept"].get(reason, 0) + count
    ratios = total["ratios"] = sorted(total["ratios"])
    total["ratio"] = ({"median": round(statistics.median(ratios), 4), "min": ratios[0],
                       "max": ratios[-1]} if ratios else None)
    total["kept"] = dict(sorted(total["kept"].items()))
    return total


def line_only_line(line_only):
    """A `line_only` block as a line."""
    ratio = line_only.get("ratio")
    ratios = (f", the flag-on selection {100 * ratio['median']:.1f}% of the flag-off one at the "
              f"median ({100 * ratio['min']:.1f}%-{100 * ratio['max']:.1f}%)" if ratio else "")
    more, unexplained = line_only.get("more") or 0, line_only.get("unexplained") or 0
    odd = (f"{f', {more} more' if more else ''}"
           f"{f', {unexplained} unexplained' if unexplained else ''}")
    return (f"line-only: {line_only['fewer']} of {line_only['explained']} explained row(s) "
            f"selected fewer tests with the flag{ratios}{odd}; kept changed "
            f"{line_only['kept'] or 'none'}; {line_only['missed']} failure(s) missed over "
            f"{line_only['miss_possible']} row(s) where a miss was possible")


def close_narrowing(entry):
    """Adds `share` (median, minimum, maximum of `shares`) and `sums` to a flag-on family entry."""
    if "line_only" in entry:
        entry["line_only"] = sum_line_only([entry["line_only"]])
    shares = entry["shares"] = sorted(entry["shares"])
    entry["share"] = ({"median": round(statistics.median(shares), 4), "min": shares[0],
                       "max": shares[-1]} if shares else None)
    entry["sums"] = (entry["narrowed"] + entry["forced"] + sum(entry["not_measured"].values())
                     == entry["rows"])
    return entry


def narrowing_line(family, entry):
    """One flag-on family's figure as a line."""
    share = entry.get("share")
    shares = (f", ran {100 * share['median']:.1f}% of the tests at the median "
              f"({100 * share['min']:.1f}%-{100 * share['max']:.1f}%)" if share else "")
    unmeasured = entry["not_measured"]
    line_only = f"; {line_only_line(entry['line_only'])}" if entry.get("line_only") else ""
    per_jar = "" if line_only else f", {entry['per_jar']} of them by the per-jar rule"
    return (f"{family}: {entry['rows']} row(s), {entry['narrowed']} narrowed{shares}"
            f"{per_jar}; {entry['forced']} forced "
            f"({', '.join(f'{k} {v}' for k, v in entry['kinds'].items()) or '-'})"
            f"{f'; {sum(unmeasured.values())} not measured ({unmeasured})' if unmeasured else ''}"
            f"{line_only}")


def narrowing_total(summaries):
    """The flag-on forcing figure summed over projects' `sweep_corpus.summarise` entries, per
    family, and the eligible commits and rejected reverts beside it."""
    families, eligible, rejected = {}, 0, {}
    for summary in summaries:
        for family, entry in (summary.get("forcing") or {}).items():
            total = families.setdefault(family, {"rows": 0, "forced": 0, "kinds": {},
                                                 "narrowed": 0, "shares": [], "per_jar": 0,
                                                 "not_measured": {}})
            for key in ("rows", "forced", "narrowed", "per_jar"):
                total[key] += entry.get(key) or 0
            total["shares"] += entry.get("shares") or []
            for field in ("kinds", "not_measured"):
                for name, count in (entry.get(field) or {}).items():
                    total[field][name] = total[field].get(name, 0) + count
            if entry.get("line_only"):
                total["line_only"] = sum_line_only([total.get("line_only") or {},
                                                    entry["line_only"]])
        reverts = summary.get("dependency_reverts") or {}
        eligible += reverts.get("eligible") or 0
        for reason, count in (reverts.get("rejected") or {}).items():
            rejected[reason] = rejected.get(reason, 0) + count
    return ({family: close_narrowing(entry)
             for family, entry in sorted(families.items(), key=lambda item: str(item[0]))},
            {"eligible": eligible, "rejected": dict(sorted(rejected.items()))})


def dependency_reverts(stamp):
    """A `forcing` stamp's dependency reverts: the window, the eligible commits, the not-eligible
    ones by reason, and the rejected reverts by reason; None when it records none."""
    reverts = (stamp or {}).get("dependency_reverts")
    if not reverts:
        return None
    rejected = {}
    for _, reason in (stamp.get("rejections") or []):
        rejected[reason] = rejected.get(reason, 0) + 1
    return {"window": reverts.get("window"), "eligible": reverts.get("eligible"),
            "not_eligible": reverts.get("not_eligible") or {}, "rejected": dict(sorted(rejected.items()))}


def dependency_reverts_line(stamp):
    """`dependency_reverts` as a line, or None."""
    reverts = dependency_reverts(stamp)
    if reverts is None:
        return None
    return (f"dependency reverts: {reverts['eligible']} eligible in the last {reverts['window']} "
            f"commits, not eligible {reverts['not_eligible'] or 'none'}, "
            f"rejected {reverts['rejected'] or 'none'}")


# THE `forcing/v1` FAMILIES A RUN WITHOUT A NARROWING FLAG MAY NARROW.
JUDGED_BY_EFFECT = ("dependency-revert",)


def established_nothing(finding):
    """Whether a checked row answered no recall question at all.

    Any `undetermined`, `nondeterministic` or `shared_key` test makes a row a "neither", as the
    first two always have. So does a row whose every induced failure was set aside -- a container
    that never started, a test that fails with the change reverted, or one a timed-out build did not
    reach -- because `full_failures`
    counts those too, and a row whose only failures were set aside broke nothing selection could
    have skipped. Module-level for the same reason as `narrowed_at_all`: `corpus_state.py` asks the
    same question.
    """
    if finding.get("undetermined") or finding.get("nondeterministic") or finding.get("shared_key"):
        return True
    return answered_failures(finding) == 0


def answered_failures(finding):
    """How many of a row's induced failures were neither set aside nor undecidable."""
    set_aside = set()
    for key in ("undetermined", "nondeterministic", "container_failed", "fails_unmutated",
                "shared_key", "not_reached"):
        set_aside.update(finding.get(key) or [])
    return max(0, (finding.get("full_failures") or 0) - len(set_aside))


def report_narrowing(findings):
    """Prints how often selection narrowed, and by how much.

    Every finding counts, not only the ones that broke something: whether selection narrows is a
    property of the change, not of whether the mutation happened to fail a test. A finding with no
    counts is skipped rather than assumed to have narrowed -- an absent number must never read as a
    saving, which is the same rule the recall gate applies to a missing "missed" key.
    """
    measured = [
        f for f in findings
        if isinstance(f.get("selected_distinct"), int)
        and isinstance(f.get("full_distinct"), int)
        and f["full_distinct"] > 0
    ]
    if not measured:
        print("  narrowing: no finding carried both counts, so nothing can be said")
        return {"measured": 0, "narrowed": 0, "reasons": {}}

    # A run that DECLINED to narrow is a full run whatever the counts say. Comparing counts alone
    # reported kestra as "1 of 4 narrowed, ran 99.8% of the suite" for a forced full run whose two
    # arms happened to execute one different test -- and that invented figure was then published as
    # evidence that kestra's coverage is too dense to discriminate. It is not: its median class
    # selects 2.1% of the suite. A metric that turns a full run into a saving is the same defect as a
    # selector that does.
    #
    # **AND THE OPPOSITE DEFECT SHIPPED HERE FOR LONGER.** The test above used to be "does this row
    # carry ANY `full_run_reason`", on the reasoning that only a declining run records one. That was
    # true while the field was null on every row, and stopped being true the moment `fa84407` made it
    # populate: `run.py`'s scrape was missing one of the plugin's three CAPTURE openers, so the
    # sentence *"narrowing, so nothing is instrumented and the map is left alone"* landed in the
    # field -- on rows that had narrowed. Every one of those was then classified as a full run.
    #
    # Measured over one corpus run: **136 of 167 genuinely-narrowed rows, 81%, read as full
    # runs**, and thirteen of seventeen projects reported that NOTHING narrowed. spring-boot narrowed
    # on 13 rows at a median of 5.7% of its suite and this function scored it 0.
    #
    # The prose cannot be repaired by excluding the capture openers, and that was tried first. The
    # scrape matches `[yoriwake] <task>: <anything>`, and the run path prints at least four kinds of line
    # through that prefix: the three capture decisions, the inline-widening notice ("3 class(es)
    # inlined the changed sources"), the experimental-class-selection warning -- which is every one
    # of glide's fourteen narrowed rows -- and, occasionally, an actual refusal. Only 21 of the
    # corpus's 87 forced rows carry a real reason at all.
    #
    # So the token is asked when the row has one, and where it does not, the COUNTS decide and the
    # output says so. The alternative -- guessing from prose -- is what produced the 81%.
    # Rows with no token are classified from the counts plus whatever prose survives the filter, and
    # that is weaker than a token in both directions: a refusal the plugin has since reworded would
    # be read as a saving, and a forced run whose two arms happen to execute one different test still
    # reads as a 99.8% "narrowing". Said out loud rather than folded in silently, because a reader
    # who knows which rows those are can look at `max_percent` and see it.
    untokened = [f for f in measured if f.get("decision_outcome") is None]
    if untokened:
        print(f"  narrowing: {len(untokened)} of {len(measured)} rows predate the selector recording "
              f"its own outcome, and are classified from counts and scraped prose rather than from "
              f"a token")

    narrowed = [f for f in measured if narrowed_at_all(f)]
    fractions = sorted(100.0 * f["selected_distinct"] / f["full_distinct"] for f in narrowed)
    summary = {"measured": len(measured), "narrowed": len(narrowed), "reasons": {}}
    print(f"  narrowing: {len(narrowed)} of {len(measured)} changes ran less than everything", end="")
    if fractions:
        # statistics.median, not fractions[len // 2]: the latter is the upper of the two middle
        # values on an even-length list, which quietly overstates the typical narrowing.
        summary.update(
            min_percent=fractions[0],
            max_percent=fractions[-1],
            median_percent=statistics.median(fractions),
        )
        print(f"; when it did, it ran {fractions[0]:.1f}% to {fractions[-1]:.1f}% of the suite "
              f"(median {summary['median_percent']:.1f}%)")
    else:
        print("")

    # Grouped, because the same reason repeated is one finding rather than N. A full run whose
    # reason was never recorded is called out: it is the case that cannot be investigated later,
    # which is exactly what the per-target reason was added to prevent.
    reasons = {}
    for f in measured:
        if narrowed_at_all(f):
            continue
        # The TOKEN first, and the prose only where there is no token. `full_run_reason` is scraped
        # from a log line the selecting arm does not print on a forced run, so it read "no reason
        # recorded" on 47 of the 87 forced rows of one corpus run while the selector knew the
        # answer perfectly well. A row swept since carries `full_run_kind`.
        kind = f.get("full_run_kind")
        reason = kind or f.get("full_run_reason") or "no reason recorded"
        # .get, not [...]: this runs over every finding rather than only the well-formed ones the
        # recall gate filters, and a schema-drifted entry must not raise before the gate reports.
        reasons.setdefault(reason, []).append(f.get("target", "<unnamed>"))
    for reason, targets in sorted(reasons.items(), key=lambda kv: -len(kv[1])):
        print(f"    x{len(targets)} full run: {reason}")
    summary["reasons"] = {reason: len(targets) for reason, targets in reasons.items()}
    return summary


def ground_truth_mix(rows):
    """`{full, complement, complement+full: rows}` over answered rows: where each row's
    ground truth came from. A row written before the field ran its own full arm, so it is `full`."""
    mix = {run.FULL_TRUTH: 0, run.COMPLEMENT_TRUTH: 0, run.CHECKED_TRUTH: 0}
    for row in rows:
        if row.get("status") in ("checked", "no-effect"):
            mix[row.get("ground_truth") or run.FULL_TRUTH] += 1
    return mix


def ground_truth_line(mix):
    """The sentence every recall figure prints beside itself, so complement and full-arm truth are
    never pooled without saying so."""
    return ("  ground truth: " + ", ".join(f"{count} {name}" for name, count in mix.items())
            + " row(s)" + ("" if not mix.get(run.COMPLEMENT_TRUTH) else
                           "; complement rows ran only the dropped tests' classes, and their "
                           "`ran_but_passed` is not measured"))


def recall_outcome(row):
    """What a row says about recall: whether it induced a failure, and which failures it missed."""
    return row.get("status"), tuple(sorted(row.get("missed") or ()))


def reset_paths(data):
    """Every untracked or ignored path the sweep's reset removed, before a row or the preflight."""
    removed = set((data.get("preflight") or {}).get("untracked_reset") or ())
    for row in data.get("mutations") or []:
        removed.update(row.get("untracked_reset") or ())
    return removed


def compare_recall(previous, current):
    """Every mutation both files measured whose recall outcome differs, each with its cause.

    Read on full-arm truth only: a `complement+full` row's verdicts are its full arm's,
    and a `complement` row is refused, by raising, since no full arm stands behind it. A difference
    is the reset's when the earlier row forced on a path this sweep's reset removed -- a file an
    earlier test run wrote, which a clean checkout does not have; any other is `unexplained`.
    """
    rows = [r for r in current.get("mutations") or []
            if r.get("status") in ("checked", "no-effect")]
    complement = [r["target"] for r in rows if r.get("ground_truth") == run.COMPLEMENT_TRUTH]
    if complement:
        raise ValueError(f"{len(complement)} row(s) have only complement truth, which no 0.1 "
                         f"full-arm verdict may be compared with: {', '.join(complement[:3])}")
    before = {run.row_key(r): r for r in previous.get("mutations") or []
              if r.get("status") in ("checked", "no-effect")}
    removed = reset_paths(current)
    differences = []
    for row in rows:
        old = before.get(run.row_key(row))
        if old is None or recall_outcome(old) == recall_outcome(row):
            continue
        reason = old.get("decision_reason") or ""
        cause = ("reset" if old.get("full_run_kind") == "unmappable-paths"
                 and any(path in reason for path in removed) else "unexplained")
        differences.append({"target": row["target"], "before": recall_outcome(old),
                            "after": recall_outcome(row), "cause": cause})
    return differences


def main(path, summary_path=None):
    with open(path, encoding="utf-8") as handle:
        results = json.load(handle)

    findings = results.get("mutations", [])
    # ONE POPULATION A FILE. A history replay's rows count toward no recall figure; mixed into a
    # file of mutation rows they would be counted as if they did.
    if len({f.get("kind") == "history" for f in findings}) > 1:
        print(f"FAIL: {results.get('project')}: the file mixes history-replay rows with mutation "
              f"rows, and a replay's rows count toward no recall figure")
        return 1
    # `pool/v1`'s ceiling is per family, and a family above it is refused on its own: its rows count
    # toward no figure and toward no gate that a figure stands on. A MISSED among them still fails
    # below, because a test that should have run and did not is a defect whatever shaped the sample.
    refused = (run.refused_families(results.get("rejected_mutations"), findings)
               if results.get("target_shapes") == run.POOL_SHAPES else {})
    # OPTIMISTIC ROWS, by their own record: they leave out tests the safe rule runs on request, so
    # a miss there is that mode's cost, and they count toward no recall figure and no gate on one.
    optimistic = [f for f in findings if run.optimistic_row(f)]
    if optimistic:
        print(f"{results.get('project')}: {len(optimistic)} optimistic-mode row(s) left out of recall")
    findings = [f for f in findings if not run.optimistic_row(f)]
    counted = [f for f in findings if f.get("kind") not in refused]
    forcing = results.get("target_shapes") == run.FORCING_SET
    checked = [f for f in findings if f.get("status") == "checked"]
    counted_checked = [f for f in counted if f.get("status") == "checked"]
    # Required, not defaulted. `f.get("missed")` answers None for an entry that never carried the
    # key, which reads as "nothing was missed" -- a schema drift in the harness would turn this gate
    # green while telling it nothing. A checked mutation without the key is a broken result file.
    malformed = [f["target"] for f in checked if "missed" not in f]
    missed = [(f["target"], f["missed"]) for f in checked if f.get("missed")]
    passed_anyway = [(f["target"], f["ran_but_passed"]) for f in checked if f.get("ran_but_passed")]
    # NEITHER MISSED NOR CLEAN, and it needs a reader here or it stops being written and nobody
    # notices. A test whose display name carries an identity hash is named differently by the two
    # arms, so no comparison between them is possible -- and a sweep full of those would otherwise
    # print "0 missed" while having established nothing at all about the rows they came from.
    undetermined = [(f["target"], f["undetermined"]) for f in checked if f.get("undetermined")]
    # A SECOND KIND OF NEITHER, with its own cause. The line printed under `undetermined` names one
    # cause -- an identity hash in the display name -- and that sentence is false of a test whose
    # isolated re-runs disagreed with each other. Folding the two together would print the wrong
    # reason for half the rows, which is why `SCAN_THREW` was split out of `SCAN_EXHAUSTED`.
    nondeterministic = [
        (f["target"], f["nondeterministic"]) for f in checked if f.get("nondeterministic")
    ]
    # A THIRD "NEITHER", with its own cause and therefore its own reader. A container that never
    # started is not a test: no test method ran, so neither arm says anything about whether
    # selection would have chosen one. Reported and never gated -- the harness cannot decide it,
    # and failing the build on what the harness cannot decide teaches people to ignore this job.
    container_failed = [
        (f["target"], f["container_failed"]) for f in checked if f.get("container_failed")
    ]
    # A FOURTH "NEITHER", with its own cause: the selected arm ran the failure's key, but that key
    # may stand for a test other than the one that failed. Not folded into `undetermined`, whose
    # printed cause is the identity hash.
    shared_key = [(f["target"], f["shared_key"]) for f in checked if f.get("shared_key")]
    # A FIFTH, and its cause is the build's end, not the test's name: the record says it was selected,
    # and the selecting build stopped at the project's own time limit before it.
    not_reached = [(f["target"], f["not_reached"]) for f in checked if f.get("not_reached")]
    failures = sum(f.get("full_failures", 0) for f in counted_checked)

    print(f"{results.get('project')}: {len(checked)} mutations asked a recall question, "
          f"{failures} genuine failures, {len(missed)} missed, "
          f"{sum(len(t) for _, t in undetermined)} undetermined, "
          f"{sum(len(t) for _, t in nondeterministic)} nondeterministic, "
          f"{sum(len(t) for _, t in shared_key)} on a shared key, "
          f"{sum(len(t) for _, t in not_reached)} not reached")
    print(ground_truth_line(ground_truth_mix(findings)))

    if refused:
        print(f"  {len(findings) - len(counted)} row(s) of refused families "
              f"({', '.join(refused)}) are set aside from the counts and the narrowing figure")
    narrowing = report_narrowing(counted)

    for target, tests in passed_anyway:
        print(f"  ran but did not fail: {target}")
        for test in tests:
            print(f"      {test}")
    if passed_anyway:
        print("  ^ selected and executed, so not a skip. Order-dependence or flakiness; "
              "see the known limits in README.md.")

    for target, tests in undetermined:
        print(f"  UNDETERMINED, neither missed nor clean: {target}")
        for test in tests:
            print(f"      {test}")
    if undetermined:
        print("  ^ the two runs name these tests differently -- an identity hash in the display "
              "name -- so no comparison between them was possible. Not counted as missed and NOT "
              "counted as clean.")

    for target, tests in shared_key:
        print(f"  SHARED KEY, neither missed nor clean: {target}")
        for test in tests:
            print(f"      {test}")
    if shared_key:
        print("  ^ the selected arm ran these failures' keys, but each key may stand for a test "
              "other than the one that failed -- method-less display names shared across a "
              "class's methods, read where per-method outcomes were missing -- so nothing says "
              "the failing test ran. Not counted as missed and NOT counted as clean.")

    for target, tests in not_reached:
        print(f"  NOT REACHED, neither missed nor clean: {target}")
        for test in tests:
            print(f"      {test}")
    if not_reached:
        print("  ^ selected, by the run's own record, in a build that ended at the project's own time "
              "limit before they ran. A test the record left out stays missed. Not counted as missed "
              "and NOT counted as clean.")

    for target, tests in container_failed:
        print(f"  CONTAINER FAILED, neither missed nor clean: {target}")
        for test in tests:
            print(f"      {test}")
    if container_failed:
        print("  ^ these are classes, not tests -- one that never started, or whose @AfterAll or "
              "extension failed -- so no test method ran under the name for "
              "selection to have chosen or skipped. Both verification arms run a class alone, "
              "which is a far lighter load than the full suite, so neither can reproduce a "
              "container that only fails under one. Not counted as missed and NOT counted as "
              "clean. This names what this harness cannot decide, not a property of the guest.")

    for target, tests in nondeterministic:
        print(f"  NONDETERMINISTIC, neither missed nor clean: {target}")
        for test in tests:
            print(f"      {test}")
    if nondeterministic:
        print("  ^ these gave DIFFERENT answers to identical isolated re-runs against the same "
              "tree, so neither arm is evidence about selection and the ground truth that named "
              "them failures is not trustworthy about them. Not counted as missed and NOT counted "
              "as clean. A nondeterministic test is a real problem -- every recall claim here "
              "rests on ground truth -- and it is not this problem.")

    # A sweep whose every answered row established nothing asked the question and got no answer,
    # which is the same shape as "no row asked a recall question" one layer in: the rows exist, they
    # induced failures, and nothing was established about any of them. Both kinds of "neither" count
    # here -- a gate that fired on unmatched names and not on unrepeatable ones would go green on a
    # sweep whose whole finding was that its tests cannot repeat themselves.
    if counted_checked and all(established_nothing(f) for f in counted_checked):
        print(f"FAIL: all {len(counted_checked)} answered mutations were UNDETERMINED, "
              f"NONDETERMINISTIC, or failed only in tests set aside as containers, as failing "
              f"unmutated or as not reached. No usable comparison between the two runs was available, so this "
              f"sweep establishes nothing about recall.")
        return 1

    if malformed:
        for target in malformed:
            print(f"  MALFORMED (no 'missed' key): {target}")
        print(f"FAIL: {len(malformed)} checked mutations carry no 'missed' key. The harness and this "
              f"gate disagree about the result format, so a missed failure could not be seen.")
        return 1

    # A selecting run that never reached the tests because the BUILD died is the worst outcome
    # available: the tool broke a host build. It is gated here rather than reported, and separately
    # from missed failures, because until this existed it was filed as a cache hit and a sweep went
    # green while hiding it.
    broken = [f["target"] for f in findings if f.get("status") == "build-failed"]
    if broken:
        for target in broken:
            print(f"  BUILD FAILED before the tests ran: {target}")
        print(f"FAIL: {len(broken)} runs died before reaching the tests. Selection must never break "
              f"the build it is a guest in.")
        return 1

    # A rejected mutation costs no row and fails nothing on its own -- that is the whole point
    # of the gate, and a sweep whose only defect was a handful of rejections is a good sweep. What
    # is NOT a statistic is a rate: every one of the six grammar defects so far was found
    # because it cost rows or whole sweeps, and the gate converts exactly that signal into a silent
    # discard. Above the ceiling the sample has been shaped by the generator rather than by the
    # project, so this refuses instead of reporting a number drawn from what survived.
    rejected = results.get("mutations_rejected")
    if rejected:
        offered = rejected + len(findings)
        print(f"  {rejected} of {offered} mutations were rejected by the compile gate "
              f"({100.0 * rejected / offered:.1f}%) and consumed no row")
        for target in results.get("rejected_targets") or []:
            print(f"      {target}")
        # `pool/v1`'s ceiling is per family: a family above it is refused on its own, and the
        # other families' rows still stand. See `run.refused_families`. Reverts have no shared
        # ceiling: a real commit the gate rejects is counted by reason.
        if results.get("target_shapes") == run.POOL_SHAPES:
            for family, (count, offered) in refused.items():
                print(f"  REFUSED family {family}: {count} of {offered} rejected, above the "
                      f"{100.0 * run.MUTATION_REJECTION_CEILING:.0f}% ceiling. Its sample was shaped "
                      f"by the grammar: fix the generator before this family's rows are read.")
        elif results.get("target_shapes") not in (run.REVERT_SET, run.FORCING_SET) \
                and run.rejection_rate_refuses(rejected, len(findings)):
            print(f"FAIL: the generator wrote source this project would not compile on "
                  f"{100.0 * rejected / offered:.1f}% of its targets, above the "
                  f"{100.0 * run.MUTATION_REJECTION_CEILING:.0f}% ceiling. The sample was shaped by "
                  f"the grammar rather than by the project, so no figure drawn from what survived "
                  f"is a figure about this project. Fix the generator, do not read the rows.")
            return 1

    if missed:
        for target, tests in missed:
            print(f"  MISSED: {target}")
            for test in tests:
                print(f"      {test}")
        print(f"FAIL: {sum(len(t) for _, t in missed)} failing tests were never selected.")
        return 1

    # `forcing/v1` HAS NO RECALL DENOMINATOR: each row asks whether a change whose path forces
    # still runs everything, so the nothing-broke gate below does not apply. With the narrowing
    # flags off, a row that ran less than everything is the finding this set exists for. With one
    # on, narrowing is what the flag is for, and the rows are a population of their own.
    if forcing:
        population = run.forcing_mutations.population(results.get("flags"))
        flag_on = population == "flag-on"
        summary = forcing_summary(findings, flag_on)
        print(f"  {run.FORCING_SET}, {population}:")
        for family, entry in summary.items():
            if flag_on:
                print(f"    {narrowing_line(family, entry)}")
                continue
            print(f"    {family}: {entry['rows']} row(s), {entry['forced']} forced and ran "
                  f"everything ({', '.join(f'{k} {v}' for k, v in entry['kinds'].items()) or '-'})")
        reverts = dependency_reverts_line(results.get("forcing")) if flag_on else None
        if reverts:
            print(f"    {reverts}")
        # A LINE-ONLY ROW THE TWO EXPLAINS DID NOT BOTH ANSWER says nothing of the flag, and one
        # the flag widened contradicts what the flag does: either is a harness or selector finding.
        odd = [family for family, entry in summary.items()
               if (entry.get("line_only") or {}).get("unexplained")
               or (entry.get("line_only") or {}).get("more")]
        if odd:
            print(f"FAIL: {', '.join(map(str, odd))}: line-only rows the explains did not both "
                  f"answer, or that selected more tests with the flag; do not quote the figure.")
            return 1
        # A ROW THAT IS NEITHER NARROWED NOR FORCED is one this figure cannot attribute.
        unsummed = [family for family, entry in summary.items() if flag_on and not entry["sums"]]
        if unsummed:
            print(f"FAIL: {', '.join(map(str, unsummed))}: narrowed, forced and not-measured rows "
                  f"do not make the rows; a measured row carries neither outcome. Do not quote "
                  f"the figure.")
            return 1
        # A DEPENDENCY REVERT MAY NARROW WITHOUT A FLAG: a build file's edit is judged by its effect
        # on the test task, and the moved jars decide. It is counted, never failed; a miss still is.
        effect = [f for f in findings if forcing_row_narrowed(f) and f.get("kind") in JUDGED_BY_EFFECT]
        if effect and population == "flag-off":
            print(f"    {len(effect)} {'/'.join(JUDGED_BY_EFFECT)} row(s) narrowed, judged by their effect")
        narrowed = [f for f in findings if forcing_row_narrowed(f) and f not in effect]
        if narrowed and population == "flag-off":
            for f in narrowed:
                print(f"  NARROWED with the narrowing flags off: {f['target']} ({f.get('kind')}): "
                      f"ran {f.get('selected_distinct')} of {f.get('full_distinct')} tests")
            print(f"FAIL: {len(narrowed)} forcing row(s) narrowed with no narrowing flag in "
                  f"`flags`. A change of this kind forces today; one that narrowed is a selector "
                  f"finding, not a figure.")
            return 1
        if population == "flag-on":
            print(f"  flag-on: a narrowing flag is in `flags` ({', '.join(results.get('flags'))}), "
                  f"so these rows are their own population and are never pooled with flag-off "
                  f"rows")
        print("OK")
        if summary_path:
            with open(summary_path, "w", encoding="utf-8") as handle:
                json.dump({"project": results.get("project"), "population": population,
                           "forcing": summary}, handle, indent=1)
        return 0

    # Keyed on genuine failures rather than on the count of "checked" mutations, because the two
    # have disagreed: older result files label every mutation checked, including the ones that broke
    # nothing. What makes a sweep meaningful is that something actually failed for selection to
    # have had the chance to miss.
    if failures == 0:
        # A replay is exempt, and only a replay. A mutation corpus exists to induce failures, so a
        # sweep of it that broke nothing measured nothing and must not report a pass. Real commits
        # are not engineered to break anything and mostly do not; requiring failures there would fail
        # every honest replay, and the answer it is being asked for -- how often selection narrows on
        # real changes -- does not depend on anything failing. Recall is still gated: a missed
        # failure above returns 1 whatever the corpus.
        if findings and all(f.get("kind") == "history" for f in findings):
            print("  (replay: real commits are not expected to break tests, so the "
                  "nothing-broke gate does not apply; a missed failure would still fail this job)")
        else:
            print("FAIL: no mutation broke anything, so recall was never actually tested. "
                  "The corpus needs targets whose behaviour the suite observes.")
            return 1

    print("OK")
    if summary_path:
        # Written as data as well as printed. The narrowing rate is the number that decides whether
        # the tool is worth its capture cost, and a CI job that wants to watch it for regressions
        # should not have to parse the sentence above.
        with open(summary_path, "w", encoding="utf-8") as handle:
            json.dump({"project": results.get("project"), "narrowing": narrowing}, handle, indent=1)
    return 0


def main_against(previous_path, current_path):
    """`--against`: the recall comparison with an earlier file; non-zero on any unexplained
    difference, or on complement-only rows."""
    with open(previous_path, encoding="utf-8") as handle:
        previous = json.load(handle)
    with open(current_path, encoding="utf-8") as handle:
        current = json.load(handle)
    try:
        differences = compare_recall(previous, current)
    except ValueError as refused:
        print(f"REFUSED: {refused}")
        return 1
    for difference in differences:
        print(f"  {difference['cause'].upper()}: {difference['target']} "
              f"{difference['before']} -> {difference['after']}")
    unexplained = [d for d in differences if d["cause"] == "unexplained"]
    print(f"{current.get('project')}: {len(differences)} recall outcome(s) differ from "
          f"{os.path.basename(previous_path)}, {len(unexplained)} unexplained")
    return 1 if unexplained else 0


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "--against":
        raise SystemExit(main_against(sys.argv[2], sys.argv[3]))
    if len(sys.argv) not in (2, 3):
        print("usage: assert_recall.py <results.json> [narrowing-summary.json]\n"
              "       assert_recall.py --against <earlier results.json> <results.json>",
              file=sys.stderr)
        raise SystemExit(2)
    raise SystemExit(main(sys.argv[1], sys.argv[2] if len(sys.argv) == 3 else None))
