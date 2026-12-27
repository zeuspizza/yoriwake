package io.github.zeuspizza.yoriwake.mcp.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.zeuspizza.yoriwake.mcp.MapFiles;
import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StepTest {

    private static final List<String> CHAIN = List.of("c0", "c1", "c2", "c3", "c4", "c5");
    private static final String ALPHA = "[engine:junit-jupiter]/[class:com.acme.AlphaTest]/[method:adds()]";

    @Test
    void aMapCapturedAtThePreviousCommitJudgesFromIt() {
        assertEquals(4, Step.datedBase("c4", CHAIN, 5, step -> false));
    }

    @Test
    void aMapLeftCurrentByAnUnbuildableCommitJudgesFromTheCommitBeforeIt() {
        assertEquals(3, Step.datedBase("c3", CHAIN, 5, step -> step == 4));
    }

    @Test
    void aMapOlderThanAStepThatShouldHaveDatedItIsNotDated() {
        assertEquals(-1, Step.datedBase("c3", CHAIN, 5, step -> false));
    }

    @Test
    void aMapCapturedOffTheChainOrNotAtAllIsNotDated() {
        assertEquals(-1, Step.datedBase("elsewhere", CHAIN, 5, step -> true));
        assertEquals(-1, Step.datedBase(null, CHAIN, 5, step -> true));
        assertEquals(-1, Step.datedBase("c5", CHAIN, 5, step -> true));
    }

    @Test
    void aTaskThePluginDeclinedIsNeverJudgedEvenWithAPrediction() {
        Map<String, Object> answer = Map.of("fullRun", false);
        assertEquals("guest-selection", Step.notJudged(Map.of("state", "declined", "tests", 3L), 4, answer, null));
    }

    @Test
    void aTaskWhoseTestsDidNotRunOrWhoseMapWasNotDatedIsNotJudged() {
        Map<String, Object> answer = Map.of("fullRun", false);
        java.util.HashMap<String, Object> notRun = new java.util.HashMap<>(Map.of("state", "not-recorded"));
        notRun.put("tests", null);
        assertEquals("not-executed", Step.notJudged(notRun, 4, answer, null));
        assertEquals("map-not-dated", Step.notJudged(Map.of("state", "recorded", "tests", 3L), -1, answer, null));
        assertEquals("no-prediction: it broke", Step.notJudged(Map.of("state", "recorded", "tests", 3L), 4, null, "it broke"));
        assertEquals(null, Step.notJudged(Map.of("state", "recorded", "tests", 3L), 4, answer, null));
    }

    @Test
    void aFullRunAnswerSelectsEveryTest() {
        assertTrue(Step.selected(Map.of("fullRun", true), ALPHA));
    }

    @Test
    void aListedTestIsSelectedAndAnUnlistedOneIsNot() {
        Map<String, Object> answer = Map.of("fullRun", false, "tests", List.of(Map.of("id", ALPHA)));
        assertTrue(Step.selected(answer, ALPHA));
        assertFalse(Step.selected(answer, ALPHA.replace("adds", "subtracts")));
    }

    @Test
    void aVariantListsItsTestsByIdAlone() {
        Map<String, Object> variant = Map.of("fullRun", false, "tests", List.of(ALPHA));
        assertTrue(Step.selected(variant, ALPHA));
        assertFalse(Step.selected(variant, ALPHA.replace("adds", "subtracts")));
    }

    @Test
    void aClassOnlyTheRunCanAddCountsAsRun() {
        Map<String, Object> answer = Map.of("fullRun", false, "tests", List.of(),
                "alsoRuns", Map.of("notInMapClasses", List.of(), "changedTestClasses", List.of("com.acme.AlphaTest")));
        assertTrue(Step.selected(answer, ALPHA));
        assertTrue(Step.selected(answer, "[engine:junit-jupiter]/[class:com.acme.AlphaTest]/[nested-class:Inner]/[method:a()]"));
        assertFalse(Step.selected(answer, "[engine:junit-jupiter]/[class:com.acme.BetaTest]/[method:a()]"));
    }

    @Test
    void anIdNamesItsClassMethodAndFilter() {
        String nested = "[engine:junit-jupiter]/[class:com.acme.AlphaTest]/[nested-class:Inner]/[method:a(int)]";
        assertEquals("com.acme.AlphaTest$Inner", Step.className(nested));
        assertEquals("a(int)", Step.method(nested));
        assertEquals("com.acme.AlphaTest$Inner.a", Step.filter(nested));
        assertEquals("com.acme.AlphaTest.adds", Step.filter(ALPHA));
        String inherited = "[engine:junit-jupiter]/[class:com.acme.AlphaTest]/[fq-nested-class:com.acme.Base$Inner]/[nested-class:Deep]/[method:a()]";
        assertEquals("com.acme.AlphaTest$Inner$Deep", Step.className(inherited));
        assertEquals("com.acme.AlphaTest.a", Step.filter(inherited));
    }

    @Test
    void anInheritedNestedTestHasNoResultSinceALineDoesNotNameItsSubclass() {
        String inherited = "[engine:junit-jupiter]/[class:com.acme.AlphaTest]/[fq-nested-class:com.acme.Base$Inner]/[method:a()]";
        List<String> lines = List.of("FAILURE\tcom.acme.Base$Inner\ta()", "SUCCESS\tcom.acme.AlphaTest\ta()");
        assertEquals(Classify.Outcome.NO_RESULT, Step.outcome(lines, inherited));
    }

    @Test
    void aReRunsResultIsReadFromItsOwnLinesForThatTestOnly() {
        List<String> lines = List.of("SUCCESS\tcom.acme.AlphaTest\tadds()", "FAILURE\tcom.acme.AlphaTest\tsubtracts()");
        assertEquals(Classify.Outcome.PASSED, Step.outcome(lines, ALPHA));
        assertEquals(Classify.Outcome.FAILED, Step.outcome(lines, ALPHA.replace("adds", "subtracts")));
        assertEquals(Classify.Outcome.NO_RESULT, Step.outcome(lines, ALPHA.replace("adds", "divides")));
    }

    @Test
    void aTestWithParametersIsMatchedByItsMethodNameAndFailsWhenAnyInvocationFails() {
        String typed = "[engine:junit-jupiter]/[class:com.acme.AlphaTest]/[method:greets(java.lang.String)]";
        String template = "[engine:junit-jupiter]/[class:com.acme.AlphaTest]/[test-template:adds(int, int)]";
        List<String> lines = List.of(
                "SUCCESS\tcom.acme.AlphaTest\tgreets(String)",
                "SUCCESS\tcom.acme.AlphaTest\tadds(int, int)[1]",
                "FAILURE\tcom.acme.AlphaTest\tadds(int, int)[2]",
                "FAILURE\tcom.acme.AlphaTest\taddsMore(int)[1]");
        assertEquals(Classify.Outcome.PASSED, Step.outcome(lines, typed));
        assertEquals(Classify.Outcome.FAILED, Step.outcome(lines, template));
        assertEquals(Classify.Outcome.NO_RESULT, Step.outcome(lines.subList(0, 1), template));
    }

    @Test
    void theMapsFailedRecordNeverStandsInForAReRunThatPassed(@TempDir File dir) throws Exception {
        // A filtered run leaves the full run's failure in the map; only the run's own lines tell the pass.
        Files.write(new File(dir, "coverage.tsv").toPath(), List.of("FAILED\t1\tcom.acme.Alpha\t" + ALPHA));
        Files.write(new File(dir, MapFiles.TRIAL_TESTS_FILE).toPath(), List.of("SUCCESS\tcom.acme.AlphaTest\tadds()"));
        assertEquals(Set.of(ALPHA), MapFiles.failures(dir));
        assertEquals(Classify.Outcome.PASSED, Step.outcome(MapFiles.trialTests(dir), ALPHA));
    }

    @Test
    void theMapReadsFailedTestsAndSkipsAbortedOnesAndRecordsThatAreNotTests(@TempDir File dir) throws Exception {
        Files.write(new File(dir, "coverage.tsv").toPath(), List.of(
                "SUCCESSFUL\t1\tcom.acme.Alpha\t" + ALPHA.replace("adds", "ok"),
                "FAILED\t1\tcom.acme.Alpha\t" + ALPHA,
                "ABORTED\t1\tcom.acme.Alpha\t" + ALPHA.replace("adds", "aborts"),
                "NONE\t1\tcom.acme.Alpha\t[yoriwake:unattributed]",
                "FAILED\t1\tcom.acme.Alpha\t" + "[engine:junit-jupiter]/[class:a.B]/[method:tab\\tin()]"));
        assertEquals(Set.of(ALPHA, "[engine:junit-jupiter]/[class:a.B]/[method:tab\tin()]"),
                MapFiles.failures(dir));
    }

    @Test
    void aTaskPathMapsToThePluginsDirectoryName() {
        assertEquals("app-test-1b5d0cae", MapFiles.sanitize(":app:test"));
        assertEquals("test-7f007aca", MapFiles.sanitize(":test"));
    }
}
