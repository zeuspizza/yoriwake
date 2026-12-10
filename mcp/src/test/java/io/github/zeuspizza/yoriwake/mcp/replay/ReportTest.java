package io.github.zeuspizza.yoriwake.mcp.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.zeuspizza.yoriwake.mcp.Json;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReportTest {

    private static final String ALPHA = "[engine:junit-jupiter]/[class:com.acme.AlphaTest]/[method:adds()]";
    private static final String BETA = "[engine:junit-jupiter]/[class:com.acme.BetaTest]/[method:b()]";

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }

    private static Map<String, Object> failure(String id, Classify.Kind kind, boolean selected) {
        return map("id", id, "class", kind.token(), "selected", selected, "why", "its recorded coverage reached no changed class");
    }

    private static Map<String, Object> judged(int step, String commit, Map<String, Object> task) {
        return map("step", (long) step, "commit", commit, "base", "c" + (step - 1), "state", "judged", "tasks", List.of(task));
    }

    private static Map<String, Object> task(String state, long selected, long known, List<Object> failures) {
        return map("task", ":test", "state", state, "fullRunKind", "forced".equals(state) ? "build-file" : null,
                "selected", selected, "known", known, "failures", failures);
    }

    private static Report report(List<Map<String, Object>> rows) {
        return new Report(map("chainFirst", "c0"), map("JDK", "21"), rows);
    }

    @Test
    void aMissIsNamedFirstWithWhySelectionSkippedIt() {
        String md = report(List.of(judged(1, "c1", task("judged", 1, 4, List.of(failure(ALPHA, Classify.Kind.INDUCED, false)))))).markdown();
        int missed = md.indexOf("## Missed failures");
        assertTrue(missed >= 0 && missed < md.indexOf("## Recall"), md);
        assertTrue(md.contains("`c1` `:test` `" + ALPHA + "`: not selected; its recorded coverage reached no changed class"), md);
        assertTrue(md.contains("Failures the commits caused: 1; selected: 0 of 1."), md);
    }

    @Test
    void withNoMissTheFirstSectionSaysSoOverTheJudgedCommits() {
        String md = report(List.of(judged(1, "c1", task("judged", 1, 4, List.of())))).markdown();
        assertTrue(md.contains("## Missed failures\n\nNone among 1 judged commits."), md);
    }

    @Test
    void aHistoryThatBrokeNothingHasNoRecallFigure() {
        String md = report(List.of(judged(1, "c1", task("judged", 1, 4, List.of())))).markdown();
        assertTrue(md.contains("0 commits broke a test; recall is not measurable on this history."), md);
        assertFalse(md.contains("100.0%\n"), md);
    }

    @Test
    void aForcedCommitCountsAsTheWholeSuiteInTheMedian() {
        Report report = report(List.of(
                judged(1, "c1", task("judged", 1, 4, List.of())),
                judged(2, "c2", task("forced", 0, 4, List.of())),
                judged(3, "c3", task("judged", 2, 4, List.of()))));
        Map<String, Object> share = (Map<String, Object>) report.json().get("selectedShare");
        assertEquals(0.5, share.get("median"));
        assertEquals(1.0, share.get("highest"));
        assertTrue(report.markdown().contains("| build-file | 1 |"));
    }

    @Test
    void anOrderDependentFailureSelectionSkippedIsAPossibleMissBesideTheMisses() {
        String md = report(List.of(judged(1, "c1", task("judged", 1, 4,
                List.of(failure(BETA, Classify.Kind.ORDER_DEPENDENT, false)))))).markdown();
        int possible = md.indexOf("### Possible misses");
        assertTrue(possible > 0 && possible < md.indexOf("## Recall"), md);
        assertTrue(md.substring(possible, md.indexOf("## Recall")).contains(BETA), md);
    }

    @Test
    void undecidedFailuresAndTasksAreListedNeverCountedAsCaught() {
        Map<String, Object> undetermined = map("task", ":test", "state", "undetermined", "reason", "guest-selection");
        String md = report(List.of(
                judged(1, "c1", task("judged", 1, 4, List.of(failure(BETA, Classify.Kind.IDENTITY, true),
                        failure(ALPHA, Classify.Kind.PRE_EXISTING, false)))),
                judged(2, "c2", undetermined),
                map("step", 3L, "commit", "c3", "state", "unbuildable", "error", "Compilation failed"))).markdown();
        assertTrue(md.contains(BETA + "`: undetermined: identity, selected"), md);
        assertTrue(md.contains("`c2` `:test`: guest-selection"), md);
        assertTrue(md.contains("`c3`: Compilation failed"), md);
        assertTrue(md.contains("Failures already there before the commit: 1"), md);
        assertTrue(md.contains("0 commits broke a test"), md);
    }

    @Test
    void noPercentOutsideTheShareTableAndTheConditionsSayWhatAShareIsNot() {
        String md = report(List.of(judged(1, "c1", task("judged", 1, 4, List.of(failure(ALPHA, Classify.Kind.INDUCED, true)))))).markdown();
        String outside = md.substring(0, md.indexOf("## Selected share")) + md.substring(md.indexOf("## Not judged"));
        assertFalse(outside.contains("%"), outside);
        assertTrue(md.contains(Report.ONE_REPOSITORY) && md.contains(Report.NOT_A_SPEED), md);
        assertFalse(md.toLowerCase().contains("faster") || md.toLowerCase().contains("saved"), md);
    }

    @Test
    void theReportReadsTheSameFromItsRowsWrittenAndReadBack() {
        List<Map<String, Object>> rows = List.of(judged(1, "c1", task("judged", 1, 4, List.of(failure(ALPHA, Classify.Kind.INDUCED, false)))));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> readBack = (List<Map<String, Object>>) Json.parse(Json.write(rows));
        assertEquals(report(rows).markdown(), report(readBack).markdown());
        assertEquals(Json.write(report(rows).json()), Json.write(report(readBack).json()));
    }
}
