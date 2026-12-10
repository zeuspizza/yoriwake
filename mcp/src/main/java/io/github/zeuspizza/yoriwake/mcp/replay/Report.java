package io.github.zeuspizza.yoriwake.mcp.replay;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * `replay.md` and `replay.json`, derived from the rows alone so either can be rebuilt from
 * `replay.jsonl`. Missed failures come first, every figure carries its denominator, and nothing is
 * stated as a speed: a share of the tests is not a share of the build's time.
 */
final class Report {

    static final String ONE_REPOSITORY = "One repository, one machine: these figures are this repository's own, measured here.";
    static final String NOT_A_SPEED = "A selected share is not a speed: fixed build costs do not shrink.";

    private final Map<String, Object> key;
    private final Map<String, Object> conditions;
    private final List<Map<String, Object>> rows;

    private final List<Map<String, Object>> missed = new ArrayList<>();
    private final List<Map<String, Object>> possibleMisses = new ArrayList<>();
    private final List<Map<String, Object>> undeterminedFailures = new ArrayList<>();
    private final List<Map<String, Object>> preExisting = new ArrayList<>();
    private final List<Map<String, Object>> undeterminedTasks = new ArrayList<>();
    private final List<Map<String, Object>> unbuildable = new ArrayList<>();
    private final List<Map<String, Object>> unresolved = new ArrayList<>();
    private final Map<String, Long> forced = new TreeMap<>();
    private final List<Map<String, Object>> shares = new ArrayList<>();
    private Map<String, Object> settings;
    private int commitsBroke;
    private int commitsAllSelected;
    private int induced;
    private int inducedSelected;

    Report(Map<String, Object> key, Map<String, Object> conditions, List<Map<String, Object>> rows) {
        this.key = key;
        this.conditions = conditions;
        this.rows = rows;
        rows.forEach(this::add);
    }

    @SuppressWarnings("unchecked")
    private void add(Map<String, Object> row) {
        String state = (String) row.get("state");
        String commit = (String) row.get("commit");
        if ("unbuildable".equals(state)) {
            unbuildable.add(entry("commit", commit, "error", row.get("error")));
            return;
        }
        if ("unresolved".equals(state)) {
            unresolved.add(entry("commit", commit, "error", row.get("error")));
            return;
        }
        if (!"judged".equals(state)) {
            return;
        }
        long selected = 0;
        long known = 0;
        boolean anyJudged = false;
        int causedHere = 0;
        int caughtHere = 0;
        for (Map<String, Object> task : (List<Map<String, Object>>) row.get("tasks")) {
            String taskState = (String) task.get("state");
            String path = (String) task.get("task");
            if ("undetermined".equals(taskState)) {
                undeterminedTasks.add(entry("commit", commit, "task", path, "reason", task.get("reason")));
                continue;
            }
            anyJudged = true;
            long taskKnown = number(task.get("known"));
            if ("forced".equals(taskState)) {
                forced.merge(String.valueOf(task.get("fullRunKind")), 1L, Long::sum);
                selected += taskKnown;
            } else {
                selected += number(task.get("selected"));
            }
            known += taskKnown;
            for (Map<String, Object> failure : (List<Map<String, Object>>) task.get("failures")) {
                Classify.Kind kind = Classify.Kind.of((String) failure.get("class"));
                boolean wasSelected = Boolean.TRUE.equals(failure.get("selected"));
                Map<String, Object> named = entry("commit", commit, "task", path, "test", failure.get("id"),
                        "class", kind.token(), "selected", wasSelected, "why", failure.get("why"));
                if (kind == Classify.Kind.INDUCED) {
                    causedHere++;
                    if (Classify.missed(kind, wasSelected)) {
                        missed.add(named);
                    } else {
                        caughtHere++;
                    }
                } else if (!kind.keptInView()) {
                    preExisting.add(named);
                } else if (Classify.possibleMiss(kind, wasSelected)) {
                    possibleMisses.add(named);
                } else {
                    undeterminedFailures.add(named);
                }
            }
        }
        if (!anyJudged) {
            return;
        }
        induced += causedHere;
        inducedSelected += caughtHere;
        if (causedHere > 0) {
            commitsBroke++;
            if (caughtHere == causedHere) {
                commitsAllSelected++;
            }
        }
        // A forced task ran its whole suite under selection too: leaving it out would flatter the median.
        double share = known == 0 ? 1.0 : (double) selected / known;
        shares.add(entry("step", row.get("step"), "commit", commit, "base", row.get("base"),
                "selected", selected, "known", known, "share", share));
    }

    /** The per-setting table, which {@code replay.json} carries as {@code settings}. */
    void settings(Map<String, Object> table) {
        settings = table;
    }

    int judgedCommits() {
        return shares.size();
    }

    Map<String, Object> json() {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("version", 1L);
        json.put("key", key);
        json.put("judgedCommits", (long) judgedCommits());
        json.put("missed", missed);
        json.put("possibleMisses", possibleMisses);
        Map<String, Object> recall = new LinkedHashMap<>();
        recall.put("commitsThatBrokeATest", (long) commitsBroke);
        recall.put("commitsWhoseFailuresWereAllSelected", (long) commitsAllSelected);
        recall.put("inducedFailures", (long) induced);
        recall.put("inducedFailuresSelected", (long) inducedSelected);
        json.put("recall", recall);
        json.put("forced", new LinkedHashMap<>(forced));
        Map<String, Object> share = new LinkedHashMap<>();
        share.put("perCommit", shares);
        if (!shares.isEmpty()) {
            List<Double> sorted = sortedShares();
            share.put("median", median(sorted));
            share.put("lowest", sorted.get(0));
            share.put("highest", sorted.get(sorted.size() - 1));
        }
        json.put("selectedShare", share);
        Map<String, Object> notJudged = new LinkedHashMap<>();
        notJudged.put("undeterminedFailures", undeterminedFailures);
        notJudged.put("undeterminedTasks", undeterminedTasks);
        notJudged.put("unbuildable", unbuildable);
        notJudged.put("unresolved", unresolved);
        notJudged.put("preExisting", preExisting);
        json.put("notJudged", notJudged);
        if (settings != null) {
            json.put("settings", settings);
        }
        json.put("conditions", conditions);
        return json;
    }

    String markdown() {
        StringBuilder md = new StringBuilder("# Replay of this repository's history\n\n");
        md.append("## Missed failures\n\n");
        if (missed.isEmpty()) {
            md.append("None among ").append(judgedCommits()).append(" judged commits.\n");
        } else {
            missed.forEach(m -> md.append("- ").append(commitAndTest(m)).append(": not selected; ").append(m.get("why")).append("\n"));
        }
        md.append("\n### Possible misses\n\nFailures that showed only inside the suite, never alone, and that selection would have skipped.\n\n");
        if (possibleMisses.isEmpty()) {
            md.append("None.\n");
        } else {
            possibleMisses.forEach(m -> md.append("- ").append(commitAndTest(m)).append("\n"));
        }
        md.append("\n## Recall\n\n");
        if (commitsBroke == 0) {
            md.append("0 commits broke a test; recall is not measurable on this history.\n");
        } else {
            md.append("- Commits that broke a test: ").append(commitsBroke).append("; on ").append(commitsAllSelected)
                    .append(" of them every failure the commit caused was selected.\n");
            md.append("- Failures the commits caused: ").append(induced).append("; selected: ").append(inducedSelected)
                    .append(" of ").append(induced).append(".\n");
        }
        md.append("\n## Forced commits\n\n");
        if (forced.isEmpty()) {
            md.append("None: every judged commit selected.\n");
        } else {
            md.append("| Full-run kind | Task runs |\n|---|---|\n");
            forced.forEach((kind, count) -> md.append("| ").append(kind).append(" | ").append(count).append(" |\n"));
        }
        md.append("\n## Selected share\n\n");
        if (shares.isEmpty()) {
            md.append("No commit was judged.\n");
        } else {
            md.append("Forced runs count as the whole suite.\n\n| Commit | Selected | Known tests | Share |\n|---|---|---|---|\n");
            for (Map<String, Object> s : shares) {
                md.append("| `").append(abbreviated(s.get("commit"))).append("` | ").append(s.get("selected")).append(" | ")
                        .append(s.get("known")).append(" | ").append(percent((Double) s.get("share"))).append(" |\n");
            }
            List<Double> sorted = sortedShares();
            md.append("| Median of ").append(shares.size()).append(" | | | ").append(percent(median(sorted))).append(" |\n");
            md.append("| Lowest | | | ").append(percent(sorted.get(0))).append(" |\n");
            md.append("| Highest | | | ").append(percent(sorted.get(sorted.size() - 1))).append(" |\n");
        }
        md.append("\n## Not judged\n\n");
        list(md, "Failures the re-runs could not settle", undeterminedFailures, true);
        list(md, "Tasks not judged", undeterminedTasks, false);
        list(md, "Commits that did not build", unbuildable, false);
        list(md, "Steps that did not finish", unresolved, false);
        list(md, "Failures already there before the commit", preExisting, true);
        md.append("\n## Conditions\n\n");
        conditions.forEach((name, value) -> md.append("- ").append(name).append(": ").append(value).append("\n"));
        md.append("\n").append(ONE_REPOSITORY).append("\n\n").append(NOT_A_SPEED).append("\n");
        return md.toString();
    }

    private static void list(StringBuilder md, String title, List<Map<String, Object>> items, boolean failures) {
        md.append(title).append(": ");
        if (items.isEmpty()) {
            md.append("none.\n\n");
            return;
        }
        md.append(items.size()).append("\n\n");
        for (Map<String, Object> item : items) {
            md.append("- ");
            if (failures) {
                md.append(commitAndTest(item)).append(": ").append(item.get("class"))
                        .append(Boolean.TRUE.equals(item.get("selected")) ? ", selected" : ", not selected");
            } else {
                md.append('`').append(abbreviated(item.get("commit"))).append('`');
                if (item.get("task") != null) {
                    md.append(" `").append(item.get("task")).append('`');
                }
                Object why = item.containsKey("reason") ? item.get("reason") : item.get("error");
                if (why != null) {
                    md.append(": ").append(why);
                }
            }
            md.append("\n");
        }
        md.append("\n");
    }

    private static String commitAndTest(Map<String, Object> m) {
        return "`" + abbreviated(m.get("commit")) + "` `" + m.get("task") + "` `" + m.get("test") + "`";
    }

    private List<Double> sortedShares() {
        List<Double> sorted = new ArrayList<>();
        shares.forEach(s -> sorted.add((Double) s.get("share")));
        sorted.sort(null);
        return sorted;
    }

    private static double median(List<Double> sorted) {
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    private static String percent(double share) {
        return String.format(Locale.ROOT, "%.1f%%", share * 100);
    }

    private static String abbreviated(Object commit) {
        String text = String.valueOf(commit);
        return text.length() > 10 ? text.substring(0, 10) : text;
    }

    private static long number(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0;
    }

    private static Map<String, Object> entry(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }
}
