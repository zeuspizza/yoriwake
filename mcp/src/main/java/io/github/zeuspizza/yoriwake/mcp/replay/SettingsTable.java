package io.github.zeuspizza.yoriwake.mcp.replay;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * `settings.md` and the `settings` of `replay.json`: what each setting would have run and missed on
 * this history, derived from the rows alone. Every setting is judged against the same full runs and
 * the same classified failures; a missed count always stands beside the failures it could have
 * missed, and a setting the replay did not judge is listed with why.
 */
final class SettingsTable {

    /** Where the walk's own maps decide, and where the default's map recorded once at the start does. */
    static final String WALK = "walk";
    static final String C0 = "c0";
    static final String C0_ROW = "default rules, map recorded once at c0";

    static final String NOT_MEASURABLE = "not measurable on this history";
    static final String LOWER_BOUND = "map recorded once at c0; misses a lower bound";
    static final String NO_RECORDING = "no recording of its own";
    static final String WALK_RECORDING = "the walk's own recording";
    static final String SAME_AS_DEFAULT = "selected as the default on every commit";
    static final String NOT_SHOWN_SAFE = "A setting with 0 missed failures on these commits has not been shown safe;"
            + " it missed none of the failures these commits caused.";

    private final List<Map<String, Object>> settings;
    private final List<Map<String, Object>> rows;
    private final long defaultRecording;
    private final Map<String, Map<String, Object>> recordings = new LinkedHashMap<>();

    /**
     * {@code settings} as the resume key holds them ({@code name}, {@code kind}, {@code reason} when not
     * measured); {@code rows} as {@code replay.jsonl} holds them, step 0 first.
     */
    @SuppressWarnings("unchecked")
    SettingsTable(List<Map<String, Object>> settings, List<Map<String, Object>> rows) {
        this.settings = settings;
        this.rows = rows;
        long millis = 0;
        for (Map<String, Object> row : rows) {
            if (Long.valueOf(0).equals(number(row.get("step"))) && "baseline".equals(row.get("state"))) {
                millis = number(row.get("recordingMillis"));
                Object recorded = row.get("recordings");
                if (recorded instanceof List) {
                    for (Map<String, Object> r : (List<Map<String, Object>>) recorded) {
                        recordings.put((String) r.get("setting"), r);
                    }
                }
            }
        }
        this.defaultRecording = millis;
    }

    /** One row of the table: a decision key's figures over the judged commits. */
    static final class Row {
        final String name;
        final String key;
        int atRisk;
        int missed;
        int possibleMisses;
        final List<Long> testsRun = new ArrayList<>();
        final List<Double> shares = new ArrayList<>();
        int forcedCommits;
        final Map<String, Integer> notJudged = new TreeMap<>();
        boolean sameAsDefault = true;
        String recordingCost = NO_RECORDING;
        final List<String> notes = new ArrayList<>();

        Row(String name, String key) {
            this.name = name;
            this.key = key;
        }

        boolean qualifies() {
            return atRisk > 0 && missed == 0;
        }

        long medianTestsRun() {
            List<Long> sorted = new ArrayList<>(testsRun);
            sorted.sort(null);
            int n = sorted.size();
            return n == 0 ? 0 : n % 2 == 1 ? sorted.get(n / 2) : Math.round((sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2.0);
        }

        double medianShare() {
            List<Double> sorted = new ArrayList<>(shares);
            sorted.sort(null);
            int n = sorted.size();
            return n == 0 ? 0 : n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
        }

        String missedText() {
            return atRisk == 0 ? NOT_MEASURABLE : missed + " of " + atRisk;
        }
    }

    /** The rows in the table's order: the default, each measured setting, the c0 comparator after the recording ones. */
    List<Row> rows() {
        List<Row> table = new ArrayList<>();
        Row byDefault = measure(Settings.DEFAULT, WALK + "/" + Settings.DEFAULT, null);
        byDefault.recordingCost = WALK_RECORDING;
        table.add(byDefault);
        boolean recordingRows = false;
        for (Map<String, Object> setting : settings) {
            if (setting.get("reason") != null) {
                continue;
            }
            String name = (String) setting.get("name");
            if (kind(setting) == Settings.Kind.SELECTION || kind(setting) == Settings.Kind.CLOSING) {
                Row row = measure(name, WALK + "/" + name, byDefault);
                if (row.sameAsDefault && !row.testsRun.isEmpty()) {
                    row.notes.add(SAME_AS_DEFAULT);
                }
                table.add(row);
            } else if (kind(setting) == Settings.Kind.RECORDING && recorded(name)) {
                Row row = measure(name, name + "/" + Settings.DEFAULT, null);
                row.recordingCost = cost(name);
                row.notes.add(LOWER_BOUND);
                if (row.forcedCommits > 0) {
                    row.notes.add(row.forcedCommits + " commits forced a full run");
                }
                table.add(row);
                recordingRows = true;
            }
        }
        if (recordingRows) {
            Row comparator = measure(C0_ROW, C0 + "/" + Settings.DEFAULT, null);
            comparator.notes.add("beside the rows recorded once at c0, on the same change sets");
            if (comparator.forcedCommits > 0) {
                comparator.notes.add(comparator.forcedCommits + " commits forced a full run");
            }
            table.add(comparator);
        }
        return table;
    }

    /** Settings the replay did not judge, each with its reason; a recording that failed among them. */
    List<Map<String, Object>> notJudged() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> setting : settings) {
            String name = (String) setting.get("name");
            if (setting.get("reason") != null) {
                list.add(entry("setting", name, "reason", setting.get("reason")));
            } else if (kind(setting) == Settings.Kind.RECORDING && !recorded(name)) {
                Map<String, Object> r = recordings.get(name);
                list.add(entry("setting", name, "reason", "its recording at c0 did not record"
                        + (r != null && r.get("error") != null ? ": " + r.get("error") : "")));
            }
        }
        return list;
    }

    /** A combined row: its settings and figures, or why it is absent. */
    static final class Combined {
        final String name;
        final List<String> settings;
        final Row row;
        final String absent;

        Combined(String name, List<String> settings, Row row, String absent) {
            this.name = name;
            this.settings = settings;
            this.row = row;
            this.absent = absent;
        }
    }

    /**
     * The combined rows: row A, every selection-time setting that missed none of m &gt; 0 failures,
     * together; row B, row A's settings with the recording-time setting that qualified and ran the
     * fewest tests. Each absent with its reason when nothing qualifies.
     */
    List<Combined> combined(List<Row> table) {
        List<Combined> combined = new ArrayList<>();
        Row byDefault = table.get(0);
        List<String> qualifying = new ArrayList<>();
        Row bestRecording = null;
        for (Map<String, Object> setting : settings) {
            String name = (String) setting.get("name");
            Row row = table.stream().filter(r -> r.name.equals(name)).findFirst().orElse(null);
            if (row == null || !row.qualifies()) {
                continue;
            }
            if (kind(setting) == Settings.Kind.SELECTION && !Settings.OPTIMISTIC.equals(name)) {
                qualifying.add(name);
            } else if (kind(setting) == Settings.Kind.RECORDING
                    && (bestRecording == null || row.medianTestsRun() < bestRecording.medianTestsRun())) {
                // On a tie the earlier wins: the catalog lists isolatedCapture before its budget.
                bestRecording = row;
            }
        }
        String absent = byDefault.atRisk == 0 ? NOT_MEASURABLE + ": no commit broke a test"
                : qualifying.isEmpty() ? "no selection-time setting missed none of the failures at risk" : null;
        String set = Settings.variant(qualifying);
        if (absent != null) {
            combined.add(new Combined("A", qualifying, null, absent));
            combined.add(new Combined("B", List.of(), null, "row A is absent"));
            return combined;
        }
        combined.add(new Combined("A", qualifying, measure("A: " + String.join(" + ", qualifying), WALK + "/" + set, null), null));
        if (bestRecording == null) {
            combined.add(new Combined("B", List.of(), null, "no recording-time setting missed none of the failures at risk"));
        } else {
            List<String> withRecording = new ArrayList<>(qualifying);
            withRecording.add(bestRecording.name);
            Row b = measure("B: " + String.join(" + ", withRecording), bestRecording.name + "/" + set, null);
            b.recordingCost = bestRecording.recordingCost;
            b.notes.add(LOWER_BOUND);
            combined.add(new Combined("B", withRecording, b, null));
        }
        return combined;
    }

    Map<String, Object> json() {
        List<Row> table = rows();
        Map<String, Object> json = new LinkedHashMap<>();
        List<Object> rowsJson = new ArrayList<>();
        table.forEach(r -> rowsJson.add(rowJson(r, r.name)));
        json.put("rows", rowsJson);
        List<Object> combinedJson = new ArrayList<>();
        for (Combined c : combined(table)) {
            Map<String, Object> one = c.row == null ? new LinkedHashMap<>() : rowJson(c.row, c.name);
            one.put("name", c.name);
            one.put("settings", c.settings);
            if (c.absent != null) {
                one.put("absent", c.absent);
            }
            combinedJson.add(one);
        }
        json.put("combined", combinedJson);
        json.put("notJudged", notJudged());
        json.put("statement", NOT_SHOWN_SAFE);
        return json;
    }

    String markdown(Map<String, Object> conditions) {
        List<Row> table = rows();
        StringBuilder md = new StringBuilder("# Settings on this repository's history\n\n");
        md.append("Each setting decided at every replayed commit, against the same full runs and the same failures,"
                + " re-run before any is called a miss.\n\n");
        header(md);
        table.forEach(r -> line(md, r));
        md.append("\n## Combined settings\n\n");
        List<Combined> combined = combined(table);
        if (combined.stream().anyMatch(c -> c.row != null)) {
            header(md);
            combined.stream().filter(c -> c.row != null).forEach(c -> line(md, c.row));
            md.append("\n");
        }
        combined.stream().filter(c -> c.absent != null)
                .forEach(c -> md.append("- Row ").append(c.name).append(" absent: ").append(c.absent).append(".\n"));
        md.append("\n## Settings not judged\n\n");
        List<Map<String, Object>> notJudged = notJudged();
        if (notJudged.isEmpty()) {
            md.append("None.\n");
        }
        notJudged.forEach(n -> md.append("- ").append(n.get("setting")).append(": ").append(n.get("reason")).append("\n"));
        md.append("\n## Conditions\n\n");
        conditions.forEach((name, value) -> md.append("- ").append(name).append(": ").append(value).append("\n"));
        md.append("\n").append(Report.ONE_REPOSITORY).append("\n\n").append(Report.NOT_A_SPEED).append("\n\n").append(NOT_SHOWN_SAFE).append("\n");
        return md.toString();
    }

    private static void header(StringBuilder md) {
        md.append("| Setting | Missed failures | Possible misses | Tests run, median per commit | Share of the suite, median"
                + " | Recording cost | Commits not judged | Notes |\n|---|---|---|---|---|---|---|---|\n");
    }

    private static void line(StringBuilder md, Row r) {
        md.append("| ").append(r.name).append(" | ").append(r.missedText()).append(" | ").append(r.possibleMisses)
                .append(" | ").append(r.testsRun.isEmpty() ? "-" : String.valueOf(r.medianTestsRun()))
                .append(" | ").append(r.shares.isEmpty() ? "-" : String.format(Locale.ROOT, "%.1f%%", r.medianShare() * 100))
                .append(" | ").append(r.recordingCost).append(" | ").append(notJudgedText(r)).append(" | ")
                .append(String.join("; ", r.notes)).append(" |\n");
    }

    private static String notJudgedText(Row r) {
        int total = r.notJudged.values().stream().mapToInt(Integer::intValue).sum();
        if (total == 0) {
            return "0";
        }
        List<String> parts = new ArrayList<>();
        r.notJudged.forEach((reason, n) -> parts.add(reason + " " + n));
        return total + " (" + String.join(", ", parts) + ")";
    }

    private static Map<String, Object> rowJson(Row r, String name) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("name", name);
        json.put("decision", r.key);
        json.put("missed", (long) r.missed);
        json.put("inducedAtRisk", (long) r.atRisk);
        json.put("possibleMisses", (long) r.possibleMisses);
        json.put("judgedCommits", (long) r.testsRun.size());
        json.put("testsRunMedian", r.testsRun.isEmpty() ? null : r.medianTestsRun());
        json.put("shareMedian", r.shares.isEmpty() ? null : r.medianShare());
        json.put("forcedCommits", (long) r.forcedCommits);
        json.put("recordingCost", r.recordingCost);
        Map<String, Object> notJudged = new LinkedHashMap<>();
        r.notJudged.forEach((reason, n) -> notJudged.put(reason, (long) n));
        json.put("notJudgedCommits", notJudged);
        json.put("notes", new ArrayList<>(r.notes));
        return json;
    }

    private boolean recorded(String name) {
        Map<String, Object> r = recordings.get(name);
        return r != null && "recorded".equals(r.get("state"));
    }

    private String cost(String name) {
        long millis = number(recordings.get(name).get("millis"));
        if (defaultRecording <= 0) {
            return "unmeasured";
        }
        return String.format(Locale.ROOT, "%.1fx the default's recording", (double) millis / defaultRecording);
    }

    /** One decision key over every judged commit; {@code byDefault} set to tell whether it ever differed. */
    @SuppressWarnings("unchecked")
    private Row measure(String name, String key, Row byDefault) {
        Row row = new Row(name, key);
        String defaultKey = WALK + "/" + Settings.DEFAULT;
        for (Map<String, Object> step : rows) {
            String state = (String) step.get("state");
            if ("baseline".equals(state)) {
                continue;
            }
            if (!"judged".equals(state)) {
                row.notJudged.merge(state, 1, Integer::sum);
                continue;
            }
            List<Map<String, Object>> tasks = ((List<Map<String, Object>>) step.get("tasks")).stream()
                    .filter(task -> !"undetermined".equals(task.get("state")))
                    .collect(Collectors.toList());
            if (tasks.isEmpty()) {
                row.notJudged.merge("every task undetermined", 1, Integer::sum);
                continue;
            }
            // A commit with one task this setting has no answer for is left out whole: counting the
            // others alone would understate its tests run and drop that task's failures.
            if (tasks.stream().anyMatch(task -> decisions(task).get(key) == null)) {
                row.notJudged.merge("no-prediction", 1, Integer::sum);
                continue;
            }
            long run = 0;
            long known = 0;
            boolean forced = false;
            for (Map<String, Object> task : tasks) {
                Map<String, Object> decisions = decisions(task);
                Map<String, Object> decision = (Map<String, Object>) decisions.get(key);
                boolean full = Boolean.TRUE.equals(decision.get("fullRun"));
                long taskKnown = number(decision.get("known"));
                forced |= full;
                run += full ? taskKnown : number(decision.get("selected"));
                known += taskKnown;
                if (byDefault != null) {
                    Map<String, Object> other = (Map<String, Object>) decisions.get(defaultKey);
                    row.sameAsDefault &= other != null && full == Boolean.TRUE.equals(other.get("fullRun"))
                            && number(decision.get("selected")) == number(other.get("selected"));
                }
                for (Map<String, Object> failure : (List<Map<String, Object>>) task.getOrDefault("failures", List.of())) {
                    Classify.Kind kind = Classify.Kind.of((String) failure.get("class"));
                    Map<String, Object> selectedBy = failure.get("selectedBy") instanceof Map
                            ? (Map<String, Object>) failure.get("selectedBy") : Map.of();
                    boolean selected = Boolean.TRUE.equals(selectedBy.get(key));
                    if (kind == Classify.Kind.INDUCED) {
                        row.atRisk++;
                        if (Classify.missed(kind, selected)) {
                            row.missed++;
                        }
                    } else if (Classify.possibleMiss(kind, selected)) {
                        row.possibleMisses++;
                    }
                }
            }
            row.testsRun.add(run);
            // A forced commit ran its whole suite under the setting too: counted as all of it.
            row.shares.add(known == 0 ? 1.0 : (double) run / known);
            if (forced) {
                row.forcedCommits++;
            }
        }
        return row;
    }

    private static Map<String, Object> decisions(Map<String, Object> task) {
        return task.get("decisions") instanceof Map ? (Map<String, Object>) task.get("decisions") : Map.of();
    }

    /** A setting's kind as the resume key spells it. */
    private static Settings.Kind kind(Map<String, Object> setting) {
        return Settings.Kind.valueOf(String.valueOf(setting.get("kind")).toUpperCase(Locale.ROOT));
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
