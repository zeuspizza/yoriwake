package io.github.zeuspizza.yoriwake.agent.select;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The console lines saying what selection decided: one test JVM's, or a whole task's when the build
 * adds up what each of its test JVMs noted. One wording, so the two cannot drift.
 */
public final class SelectionSummary {

    private SelectionSummary() {}

    /** Every key of the tally, in the order the line lists them. */
    private static final Set<String> KEYS = keys();

    private static Set<String> keys() {
        Set<String> keys = new LinkedHashSet<>();
        for (Selector.Decision.Reason reason : Selector.Decision.Reason.values()) {
            keys.add(reason.token());
        }
        keys.add(AgentContract.RULE_ENGINE_RUNS_EVERYTHING);
        keys.add(AgentContract.RULE_CLASS_RUNS_WHOLE);
        keys.add(AgentContract.RULE_DEPENDED_ON);
        return keys;
    }

    /**
     * The {@code of N tests discovered} line over {@code counts}, each test under one key; null when
     * there are none. {@code task} is the task path, or empty; {@code testJvms} is named when
     * several decided.
     */
    public static String tally(String task, int testJvms, Map<String, Integer> counts) {
        int total = 0;
        Set<String> keys = new LinkedHashSet<>(KEYS);
        keys.addAll(counts.keySet());
        StringBuilder each = new StringBuilder();
        for (String key : keys) {
            Integer count = counts.get(key);
            if (count != null && count > 0) {
                total += count;
                each.append(' ').append(key).append('=').append(count);
            }
        }
        if (total == 0) {
            return null;
        }
        return prefix(task) + "of " + total
                + (testJvms > 1 ? " tests discovered in " + testJvms + " test JVMs:" : " tests discovered:") + each;
    }

    /** How many plain JUnit 4 classes were left out, and how many ran whole per token, naming the first. */
    public static String plain(String task, int leftOut, Map<String, Integer> whole, Map<String, String> first) {
        StringBuilder line = new StringBuilder(prefix(task)).append("plain JUnit 4 selects whole classes: ")
                .append(leftOut).append(" left out");
        whole.forEach((token, count) -> line.append("; ").append(count).append(" ran whole (")
                .append(token).append(", first ").append(first.get(token)).append(')'));
        return line.toString();
    }

    /** How many tests a pin kept, {@code firstUnreadable} naming one class of {@code unreadable}. */
    public static String pinned(String task, int pinned, int patterns, int unreadable, String firstUnreadable) {
        return prefix(task) + pinned + " tests always-run by configuration, not by "
                + "selection (" + patterns + " patterns plus @Tag(\"" + AlwaysRun.TAG + "\"))"
                + (unreadable == 0 ? "" : "; " + unreadable + " test classes pinned because their "
                        + "annotations could not be read, first " + firstUnreadable);
    }

    /** A pattern with a typo matches nothing and stays green, so unmatched patterns are named. */
    public static String unmatchedPins(String task, Collection<String> patterns) {
        return prefix(task) + "WARNING: these always-run patterns matched NO test, so they "
                + "are protecting nothing: " + patterns + ". A pattern that matches nothing looks "
                + "exactly like a suite where nothing needed pinning.";
    }

    /**
     * The changed classes that ran every test for want of coverage, {@code <class>=<check>} each as
     * {@link io.github.zeuspizza.yoriwake.agent.contract.AgentContract#UNCOVERED_NOTE} joins them, with what
     * kept each from being left out; the first {@value #NAMED} by name.
     */
    public static String uncovered(String task, String noted) {
        String[] entries = noted.split(",");
        StringBuilder line = new StringBuilder(prefix(task)).append("every test ran: the map has no coverage for ");
        for (int i = 0; i < Math.min(entries.length, NAMED); i++) {
            int at = entries[i].lastIndexOf('=');
            line.append(i == 0 ? "" : ", ").append(at < 0 ? entries[i] : entries[i].substring(0, at))
                    .append(" (").append(AbsenceCheck.of(entries[i].substring(at + 1)).phrase()).append(')');
        }
        return entries.length <= NAMED ? line.toString() : line.append(" and ").append(entries.length - NAMED).append(" more").toString();
    }

    /**
     * What came of {@code failFastOrder}, from the values of {@link
     * io.github.zeuspizza.yoriwake.agent.contract.AgentContract#ORDER_NOTE} the test JVMs noted: ordered
     * where one of them was, since another may only have had no Jupiter test.
     */
    public static String order(String task, String noted) {
        List<String> values = Arrays.asList(noted.split(","));
        if (values.contains(AgentContract.ORDER_FAIL_FAST)) {
            return prefix(task) + "fail-fast order: the JUnit Jupiter tests that reach the change ran first, the shortest first";
        }
        // A test JVM without a Jupiter test says nothing of the others.
        String told = values.stream().filter(value -> !AgentContract.ORDER_OFF_NO_JUPITER.equals(value)).sorted()
                .findFirst().orElse(AgentContract.ORDER_OFF_NO_JUPITER);
        return prefix(task) + "fail-fast order off: " + whyNot(told);
    }

    private static String whyNot(String value) {
        switch (value) {
            case AgentContract.ORDER_OFF_RECORDING:
                return "this run records, and a map holds the order the suite has by itself";
            case AgentContract.ORDER_OFF_RUNS_EVERYTHING:
                return "this run does not narrow";
            case AgentContract.ORDER_OFF_BUILD_ORDER:
                return "the build or the suite sets JUnit Jupiter's default order itself";
            case AgentContract.ORDER_OFF_NESTED_STRICT:
                return "it does not work with nestedLauncherStrict";
            case AgentContract.ORDER_OFF_LISTENERS_OFF:
                return "yoriwake's JUnit Platform listener is switched off";
            case AgentContract.ORDER_OFF_NO_JUPITER:
                return "JUnit Jupiter ordered no test by it (it takes Jupiter 5.8 or later, and an order the build "
                        + "gives the launcher wins; other engines keep their order)";
            default:
                return "the order could not be worked out, so the tests ran in the suite's own";
        }
    }

    private static final int NAMED = 5;

    private static String prefix(String task) {
        return "[yoriwake] " + (task.isEmpty() ? "" : task + " ");
    }
}
