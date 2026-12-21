package io.github.zeuspizza.yoriwake.mcp.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.zeuspizza.yoriwake.mcp.Json;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SettingsTableTest {

    private static final String BROKEN = "[engine:junit-jupiter]/[class:com.acme.AlphaTest]/[method:adds()]";

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }

    private static Map<String, Object> decision(long selected, long known) {
        return map("fullRun", false, "fullRunKind", null, "selected", selected, "known", known);
    }

    private static final List<Map<String, Object>> SETTINGS = List.of(
            map("name", "optimistic", "kind", "selection", "reason", null),
            map("name", "isolatedCapture", "kind", "recording", "reason", null),
            map("name", "narrowPlainRunners", "kind", "selection", "reason", "no test task runs plain JUnit 4, so it cannot change which tests run"),
            map("name", "narrowDependencies", "kind", "selection", "reason", null),
            map("name", "narrowLineOnlyChanges", "kind", "selection", "reason", null));

    private static Map<String, Object> baseline() {
        return map("step", 0L, "commit", "c0", "base", null, "state", "baseline", "recordingMillis", 1000L,
                "recordings", List.of(map("setting", "isolatedCapture", "millis", 2000L, "state", "recorded")));
    }

    /** c1 breaks AlphaTest, which optimistic mode alone leaves out; c2 changes a comment, which narrowLineOnlyChanges skips. */
    private static List<Map<String, Object>> history(boolean broke) {
        Map<String, Object> decisions1 = map(
                "walk/default", decision(2, 4), "walk/optimistic", decision(1, 4), "walk/narrowDependencies", decision(2, 4),
                "walk/narrowLineOnlyChanges", decision(2, 4), "walk/narrowDependencies+narrowLineOnlyChanges", decision(2, 4),
                "isolatedCapture/default", decision(1, 4), "isolatedCapture/narrowLineOnlyChanges", decision(1, 4),
                "isolatedCapture/narrowDependencies+narrowLineOnlyChanges", decision(1, 4), "c0/default", decision(2, 4));
        List<Object> failures = new ArrayList<>();
        if (broke) {
            Map<String, Object> selectedBy = new LinkedHashMap<>();
            decisions1.keySet().forEach(k -> selectedBy.put(k, !k.equals("walk/optimistic")));
            failures.add(map("id", BROKEN, "class", "induced", "selected", true, "selectedBy", selectedBy));
        }
        Map<String, Object> step1 = map("step", 1L, "commit", "c1", "base", "c0", "state", "judged",
                "tasks", List.of(map("task", ":test", "state", "judged", "failures", failures, "decisions", decisions1)));
        Map<String, Object> decisions2 = map(
                "walk/default", decision(1, 4), "walk/optimistic", decision(1, 4), "walk/narrowDependencies", decision(1, 4),
                "walk/narrowLineOnlyChanges", decision(0, 4), "walk/narrowDependencies+narrowLineOnlyChanges", decision(0, 4),
                "isolatedCapture/default", decision(3, 4), "isolatedCapture/narrowDependencies+narrowLineOnlyChanges", decision(3, 4),
                "c0/default", map("fullRun", true, "fullRunKind", "unmappable-paths", "selected", 4L, "known", 4L));
        Map<String, Object> step2 = map("step", 2L, "commit", "c2", "base", "c1", "state", "judged",
                "tasks", List.of(map("task", ":test", "state", "judged", "failures", List.of(), "decisions", decisions2)));
        Map<String, Object> step3 = map("step", 3L, "commit", "c3", "base", "c2", "state", "unbuildable", "error", "x");
        return List.of(baseline(), step1, step2, step3);
    }

    private static SettingsTable.Row row(List<SettingsTable.Row> rows, String name) {
        return rows.stream().filter(r -> r.name.equals(name)).findFirst().orElseThrow();
    }

    @Test
    void eachSettingsMissesStandBesideTheFailuresItCouldHaveMissed() {
        List<SettingsTable.Row> rows = new SettingsTable(SETTINGS, history(true)).rows();

        assertEquals("default", rows.get(0).name);
        assertEquals("0 of 1", row(rows, "default").missedText());
        assertEquals("1 of 1", row(rows, "optimistic").missedText());
        assertEquals("0 of 1", row(rows, "narrowLineOnlyChanges").missedText());
        assertEquals(1L, row(rows, "narrowLineOnlyChanges").medianTestsRun());
        assertEquals(SettingsTable.NO_RECORDING, row(rows, "optimistic").recordingCost);
        assertEquals(2, row(rows, "default").testsRun.size());
        assertEquals(Map.of("unbuildable", 1), row(rows, "default").notJudged);
    }

    @Test
    void aSettingRecordedOnceSaysSoAndStandsBesideTheDefaultRulesOnTheSameMap() {
        String md = new SettingsTable(SETTINGS, history(true)).markdown(map("JDK", "21"));

        assertTrue(md.contains("| isolatedCapture | 0 of 1 | 0 | 2 | 50.0% | 2.0x the default's recording | 1 (unbuildable 1) | "
                + SettingsTable.LOWER_BOUND + " |"), md);
        assertTrue(md.contains("| " + SettingsTable.C0_ROW + " | 0 of 1 |"), md);
        assertTrue(md.contains("1 commits forced a full run"), md);
        assertTrue(md.contains("- narrowPlainRunners: no test task runs plain JUnit 4, so it cannot change which tests run"), md);
        assertTrue(md.contains(SettingsTable.NOT_SHOWN_SAFE), md);
        assertTrue(md.contains(Report.NOT_A_SPEED), md);
    }

    @Test
    void aSettingThatNeverNarrowedIsReportedAsTheDefault() {
        List<SettingsTable.Row> rows = new SettingsTable(SETTINGS, history(true)).rows();

        assertTrue(row(rows, "narrowDependencies").notes.contains(SettingsTable.SAME_AS_DEFAULT));
        assertFalse(row(rows, "narrowLineOnlyChanges").notes.contains(SettingsTable.SAME_AS_DEFAULT));
    }

    @Test
    void theCombinedRowsAreTheQualifyingSettingsTogetherDecidedAsOneSet() {
        SettingsTable table = new SettingsTable(SETTINGS, history(true));
        List<SettingsTable.Combined> combined = table.combined(table.rows());

        SettingsTable.Combined a = combined.get(0);
        assertEquals(List.of("narrowDependencies", "narrowLineOnlyChanges"), a.settings);
        assertEquals("walk/narrowDependencies+narrowLineOnlyChanges", a.row.key);
        assertEquals("0 of 1", a.row.missedText());
        SettingsTable.Combined b = combined.get(1);
        assertEquals(List.of("narrowDependencies", "narrowLineOnlyChanges", "isolatedCapture"), b.settings);
        assertEquals("isolatedCapture/narrowDependencies+narrowLineOnlyChanges", b.row.key);
    }

    @Test
    void aHistoryThatBrokeNothingMeasuresNoMissAndHasNoCombinedRow() {
        SettingsTable table = new SettingsTable(SETTINGS, history(false));
        String md = table.markdown(map());

        table.rows().forEach(r -> assertEquals(SettingsTable.NOT_MEASURABLE, r.missedText(), r.name));
        assertFalse(md.contains("| 0 of 0 |"), md);
        assertTrue(md.contains("- Row A absent: " + SettingsTable.NOT_MEASURABLE + ": no commit broke a test."), md);
        assertTrue(md.contains("- Row B absent: row A is absent."), md);
    }

    @Test
    void aRecordingThatFailedIsListedNotJudged() {
        List<Map<String, Object>> rows = new ArrayList<>(history(true));
        rows.set(0, map("step", 0L, "commit", "c0", "state", "baseline", "recordingMillis", 1000L,
                "recordings", List.of(map("setting", "isolatedCapture", "millis", 5L, "state", "failed", "error", "boom"))));
        SettingsTable table = new SettingsTable(SETTINGS, rows);

        assertFalse(table.rows().stream().anyMatch(r -> r.name.equals("isolatedCapture")));
        assertTrue(table.notJudged().contains(map("setting", "isolatedCapture", "reason", "its recording at c0 did not record: boom")));
    }

    @SuppressWarnings("unchecked")
    @Test
    void aCommitWithATaskTheSettingHasNoAnswerForIsLeftOutWhole() {
        List<Map<String, Object>> rows = new ArrayList<>(history(true));
        Map<String, Object> step1 = new LinkedHashMap<>(rows.get(1));
        List<Map<String, Object>> tasks = new ArrayList<>((List<Map<String, Object>>) step1.get("tasks"));
        tasks.add(map("task", ":other", "state", "judged", "failures", List.of(), "decisions", map("walk/default", decision(1, 2))));
        tasks.add(map("task", ":flaky", "state", "undetermined"));
        step1.put("tasks", tasks);
        rows.set(1, step1);
        List<SettingsTable.Row> table = new SettingsTable(SETTINGS, rows).rows();

        assertEquals(Map.of("no-prediction", 1, "unbuildable", 1), row(table, "optimistic").notJudged);
        assertEquals(SettingsTable.NOT_MEASURABLE, row(table, "optimistic").missedText());
        assertEquals(List.of(1L), row(table, "optimistic").testsRun);
        assertEquals("0 of 1", row(table, "default").missedText());
        assertEquals(List.of(3L, 1L), row(table, "default").testsRun);
    }

    @Test
    void aCommitWhoseTasksAreAllUndeterminedIsNotJudged() {
        List<Map<String, Object>> rows = new ArrayList<>(history(true));
        rows.set(1, map("step", 1L, "commit", "c1", "base", "c0", "state", "judged",
                "tasks", List.of(map("task", ":test", "state", "undetermined"))));

        assertEquals(Map.of("every task undetermined", 1, "unbuildable", 1),
                row(new SettingsTable(SETTINGS, rows).rows(), "default").notJudged);
    }

    @SuppressWarnings("unchecked")
    @Test
    void theTableIsRederivedFromTheRowsAsWritten() {
        String written = Json.write(new SettingsTable(SETTINGS, history(true)).json());
        List<Map<String, Object>> reread = new ArrayList<>();
        history(true).forEach(r -> reread.add((Map<String, Object>) Json.parse(Json.write(r))));
        List<Map<String, Object>> settings = (List<Map<String, Object>>) Json.parse(Json.write(SETTINGS));

        assertEquals(written, Json.write(new SettingsTable(settings, reread).json()));
    }

    @Test
    void aClosingSettingIsARowOfItsOwnAndNeverInACombinedRow() {
        List<Map<String, Object>> settings = new ArrayList<>(SETTINGS);
        settings.add(map("name", "pathIgnoreNodeStrict", "kind", "closing", "reason", null));
        List<Map<String, Object>> rows = history(true);
        for (Map<String, Object> step : rows.subList(1, 3)) {
            @SuppressWarnings("unchecked")
            Map<String, Object> task = ((List<Map<String, Object>>) step.get("tasks")).get(0);
            @SuppressWarnings("unchecked")
            Map<String, Object> decisions = (Map<String, Object>) task.get("decisions");
            decisions.put("walk/pathIgnoreNodeStrict", decision(4, 4));
        }
        SettingsTable with = new SettingsTable(settings, rows);
        SettingsTable without = new SettingsTable(SETTINGS, history(true));

        assertEquals(4L, row(with.rows(), "pathIgnoreNodeStrict").medianTestsRun());
        List<SettingsTable.Combined> combined = with.combined(with.rows());
        List<SettingsTable.Combined> before = without.combined(without.rows());
        assertEquals(before.get(0).settings, combined.get(0).settings);
        assertEquals(before.get(1).settings, combined.get(1).settings);
        assertEquals(without.rows().size() + 1, with.rows().size());
    }
}
