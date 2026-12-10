package io.github.zeuspizza.yoriwake.mcp.replay;

import static io.github.zeuspizza.yoriwake.mcp.replay.Classify.Kind.IDENTITY;
import static io.github.zeuspizza.yoriwake.mcp.replay.Classify.Kind.INDUCED;
import static io.github.zeuspizza.yoriwake.mcp.replay.Classify.Kind.ORDER_DEPENDENT;
import static io.github.zeuspizza.yoriwake.mcp.replay.Classify.Kind.PRE_EXISTING;
import static io.github.zeuspizza.yoriwake.mcp.replay.Classify.Kind.RERUN_FAILED;
import static io.github.zeuspizza.yoriwake.mcp.replay.Classify.Kind.UNSTABLE;
import static io.github.zeuspizza.yoriwake.mcp.replay.Classify.Outcome.FAILED;
import static io.github.zeuspizza.yoriwake.mcp.replay.Classify.Outcome.NO_RESULT;
import static io.github.zeuspizza.yoriwake.mcp.replay.Classify.Outcome.PASSED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class ClassifyTest {

    private static final String ID = "[engine:junit-jupiter]/[class:com.acme.AlphaTest]/[method:adds()]";

    private static Classify.Kind at(List<Classify.Outcome> base, List<Classify.Outcome> commit) {
        return Classify.classify(ID, false, base, commit);
    }

    @Test
    void passingBeforeAndFailingAgainAfterIsInduced() {
        assertEquals(INDUCED, at(List.of(PASSED, PASSED, PASSED), List.of(FAILED, FAILED)));
    }

    @Test
    void aTestTheCommitMadeIntermittentIsInduced() {
        assertEquals(INDUCED, at(List.of(PASSED, PASSED, PASSED), List.of(PASSED, FAILED)));
    }

    @Test
    void passingAloneOnBothSidesIsOrderDependentNotClean() {
        assertEquals(ORDER_DEPENDENT, at(List.of(PASSED, PASSED, PASSED), List.of(PASSED, PASSED)));
    }

    @Test
    void failingTwiceOfThreeBeforeTheCommitIsPreExisting() {
        assertEquals(PRE_EXISTING, at(List.of(FAILED, PASSED, FAILED), List.of(FAILED, FAILED)));
    }

    @Test
    void failingOnceOfThreeBeforeTheCommitIsUnstable() {
        assertEquals(UNSTABLE, at(List.of(PASSED, FAILED, PASSED), List.of(FAILED, FAILED)));
    }

    @Test
    void aTestTheCommitAddedIsInduced() {
        assertEquals(INDUCED, Classify.classify(ID, true, List.of(), List.of(FAILED, FAILED)));
    }

    @Test
    void aReRunWithNoResultIsUndetermined() {
        assertEquals(RERUN_FAILED, at(List.of(PASSED, NO_RESULT, PASSED), List.of(FAILED, FAILED)));
        assertEquals(RERUN_FAILED, at(List.of(PASSED, PASSED, PASSED), List.of(NO_RESULT, FAILED)));
    }

    @Test
    void anIdWithAnIdentityHashIsUndeterminedWhateverTheReRunsSay() {
        String id = "[engine:junit-jupiter]/[class:com.acme.AlphaTest]/[test-template:of(Object)]/[test-template-invocation:#1 Item@1a2b3c4d]";
        assertEquals(IDENTITY, Classify.classify(id, false, List.of(PASSED, PASSED, PASSED), List.of(FAILED, FAILED)));
    }

    @Test
    void onlyAPreExistingFailureLeavesView() {
        for (Classify.Kind kind : Classify.Kind.values()) {
            assertEquals(kind == PRE_EXISTING, !kind.keptInView(), kind.token());
        }
    }

    @Test
    void onlyAnInducedFailureThatWasNotSelectedIsAMiss() {
        assertTrue(Classify.missed(INDUCED, false));
        assertFalse(Classify.missed(INDUCED, true));
        assertFalse(Classify.missed(ORDER_DEPENDENT, false));
        assertTrue(Classify.possibleMiss(ORDER_DEPENDENT, false));
        assertFalse(Classify.possibleMiss(ORDER_DEPENDENT, true));
        assertFalse(Classify.missed(IDENTITY, false));
    }
}
