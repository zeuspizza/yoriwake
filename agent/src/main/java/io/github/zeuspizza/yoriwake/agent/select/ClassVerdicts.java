package io.github.zeuspizza.yoriwake.agent.select;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Whether a selecting run may leave a whole test class out, for a framework that can only run or
 * skip a class: from the tests the class holds now, a verdict for each and one answer for the class.
 *
 * <p>The class is left out only when it holds at least one test and every one is {@link
 * Verdict#SKIPPED} or {@link Verdict#LOOSENED}. Otherwise it runs whole, and a test that would have
 * been left out on its own is recorded {@link Verdict#CLASS_GRANULARITY}. A class with no test runs, so whatever its runner
 * does with it is not hidden.
 */
public final class ClassVerdicts {

    private final boolean leaveOut;
    private final Map<String, Verdict> verdicts;

    private ClassVerdicts(boolean leaveOut, Map<String, Verdict> verdicts) {
        this.leaveOut = leaveOut;
        this.verdicts = Collections.unmodifiableMap(verdicts);
    }

    /** Whether the class is left out. */
    public boolean leaveOut() {
        return leaveOut;
    }

    /** Each test's verdict, in the order the ids were given. */
    public Map<String, Verdict> verdicts() {
        return verdicts;
    }

    /**
     * Judges the class whose tests are {@code ids}. {@code pinned} says whether a test is always
     * run; {@code keepReason}, when not null, is why the caller already knows the class runs whole,
     * and its tests are then recorded {@link Verdict#CLASS_RUNS_WHOLE}.
     */
    public static ClassVerdicts of(UnaryOperator<String> inputs, Selector.Decision decision,
            Predicate<String> pinned, List<String> ids, String keepReason) {
        return of(inputs, decision, pinned, id -> false, id -> false, ids, keepReason);
    }

    /**
     * As {@link #of(UnaryOperator, Selector.Decision, Predicate, List, String)}, with {@code
     * declared} saying whether a test declares a dependency on a changed path, which selects it
     * after a pin and before the map, and {@code failedEarlier} whether it failed in an earlier test
     * JVM of the run, which no class may be left out with.
     */
    public static ClassVerdicts of(UnaryOperator<String> inputs, Selector.Decision decision, Predicate<String> pinned,
            Predicate<String> declared, Predicate<String> failedEarlier, List<String> ids, String keepReason) {
        Map<String, Verdict> verdicts = new LinkedHashMap<>();
        boolean allSkipped = !ids.isEmpty();
        for (String id : ids) {
            Verdict verdict = verdictFor(inputs, decision, pinned, declared, failedEarlier, id, keepReason);
            verdicts.put(id, verdict);
            allSkipped &= verdict == Verdict.SKIPPED || verdict == Verdict.LOOSENED;
        }
        if (allSkipped && keepReason == null) {
            return new ClassVerdicts(true, verdicts);
        }
        // Rounding up to the class only ever includes, so it cannot lose a failure.
        for (Map.Entry<String, Verdict> entry : verdicts.entrySet()) {
            if (entry.getValue() == Verdict.SKIPPED || entry.getValue() == Verdict.LOOSENED) {
                entry.setValue(Verdict.CLASS_GRANULARITY);
            }
        }
        return new ClassVerdicts(false, verdicts);
    }

    /**
     * In the Platform filter's order: the whole run's state, then pins, then declared dependencies,
     * then the selector.
     */
    private static Verdict verdictFor(UnaryOperator<String> inputs, Selector.Decision decision,
            Predicate<String> pinned, Predicate<String> declared,
            Predicate<String> failedEarlier, String id, String keepReason) {
        Verdict verdict = FilterRule.verdictFor(inputs, decision, id, true);
        if (verdict == Verdict.DAEMON_REFUSED || verdict == Verdict.SELECTION_NOT_REQUESTED) {
            return verdict;
        }
        if (pinned.test(id)) {
            return Verdict.ALWAYS_RUN;
        }
        if (declared.test(id)) {
            return Verdict.DECLARES_CHANGED_PATH;
        }
        if (verdict == Verdict.FULL_RUN) {
            return verdict;
        }
        if (keepReason != null) {
            return Verdict.CLASS_RUNS_WHOLE;
        }
        return !verdict.included() && failedEarlier.test(id) ? Verdict.NOT_KNOWN_TO_PASS : verdict;
    }
}
