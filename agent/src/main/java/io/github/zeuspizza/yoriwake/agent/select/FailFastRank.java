package io.github.zeuspizza.yoriwake.agent.select;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * How early each JUnit Jupiter class and method should run for the first failure to come soon: those
 * whose recorded coverage reaches the change first, among them the ones the map holds as failed, then
 * the shortest. Everything else is level, so a stable sort leaves it in the order it had.
 *
 * <p>Read from a decision already made, and by the orderers alone: {@link Selector#decide} never
 * sees it, so what runs cannot depend on it.
 */
public final class FailFastRank {

    /** The rules by which a test itself reaches the change, apart from what its JVM ran before it. */
    private static final Set<Rule> REACHES = EnumSet.of(
            Rule.REACHES_CHANGE, Rule.OWN_CLASS_CHANGED, Rule.CHANGED_BYTES, Rule.CLASS_SETUP);

    /** Where a test or a class of tests stands. */
    public static final class Place implements Comparable<Place> {
        // What the map does not hold may be new, so it runs early.
        static final Place UNKNOWN = new Place(true);

        private boolean reaches;
        private boolean failed;
        private long nanos;

        private Place(boolean reaches) {
            this.reaches = reaches;
        }

        private void add(boolean testReaches, boolean testFailed, long testNanos) {
            reaches |= testReaches;
            failed |= testFailed;
            nanos += testNanos;
        }

        @Override
        public int compareTo(Place other) {
            if (reaches != other.reaches) {
                return reaches ? -1 : 1;
            }
            if (!reaches) {
                return 0;
            }
            if (failed != other.failed) {
                return failed ? -1 : 1;
            }
            return Long.compare(nanos, other.nanos);
        }
    }

    private final Map<String, Place> classes = new HashMap<>();
    private final Map<String, Place> methods = new HashMap<>();
    private final Set<String> nested = new HashSet<>();

    private FailFastRank() {
    }

    /** The rank of the tests {@code map} holds under {@code decision}; null when nothing says which reach the change. */
    static FailFastRank of(MapReader.Result map, Selector.Decision decision) {
        Rules rules = decision.rules();
        if (decision.isFullRun() || rules == null || !rules.computed()) {
            return null;
        }
        FailFastRank rank = new FailFastRank();
        for (MapReader.Entry entry : map.entries()) {
            String id = entry.testId();
            if (id.contains("[engine:junit-jupiter]")) {
                rank.add(entry, decision, rules);
            }
        }
        return rank;
    }

    private void add(MapReader.Entry entry, Selector.Decision decision, Rules rules) {
        List<String> path = new ArrayList<>();
        String method = null;
        for (String[] segment : FilterRule.segments(entry.testId())) {
            // JUnit 5.14.5 and 6.2 start the kind of one a supertype declares with fq-, and name it in full.
            boolean inherited = segment[0].startsWith("fq-");
            String kind = inherited ? segment[0].substring(3) : segment[0];
            if ("class".equals(kind) || "class-template".equals(kind)) {
                path.clear();
                path.add(segment[1]);
            } else if (("nested-class".equals(kind) || "nested-class-template".equals(kind)) && !path.isEmpty()) {
                path.add(inherited ? segment[1] : path.get(path.size() - 1) + "$" + segment[1]);
            } else if ("method".equals(kind) || "test-template".equals(kind) || "test-factory".equals(kind)) {
                // Jupiter puts the declaring class, and a #, before a method a class in another package inherits.
                int parameters = segment[1].indexOf('(');
                method = segment[1].substring(segment[1].lastIndexOf('#', parameters < 0 ? segment[1].length() : parameters) + 1);
                break;
            }
        }
        if (path.isEmpty() || method == null) {
            return;
        }
        // By its own id, not `reasonForTest`: that scans every known id for a test left out.
        boolean runs = decision.reasonFor(entry.testId()) != Selector.Decision.Reason.SKIPPED;
        boolean reaches = false;
        if (runs) {
            for (Rule rule : rules.rulesFor(entry.testId(), null)) {
                reaches |= REACHES.contains(rule);
            }
        }
        boolean failed = runs && "FAILED".equals(entry.outcome());
        long nanos = runs ? entry.durationNanos() : 0;
        for (String type : path) {
            classes.computeIfAbsent(type, name -> new Place(false)).add(reaches, failed, nanos);
        }
        for (String type : path.subList(1, path.size())) {
            nested.add(type.substring(Math.max(0, type.lastIndexOf('$'))));
        }
        methods.computeIfAbsent(key(path.get(path.size() - 1), method), name -> new Place(false))
                .add(reaches, failed, nanos);
    }

    /**
     * Where a class stands, by its binary name. A nested class a test class inherits is in the map's ids
     * under the class that ran it and here under the one that declares it: which it is cannot be told, so
     * it does not move.
     */
    public Place ofClass(String name) {
        Place known = classes.get(name);
        if (known != null) {
            return known;
        }
        int dollar = name.lastIndexOf('$');
        return dollar >= 0 && nested.contains(name.substring(dollar)) ? new Place(false) : Place.UNKNOWN;
    }

    /** Where a method of a test class stands, by the class's binary name and the method as Jupiter's ids write it. */
    public Place ofMethod(String type, String method) {
        return methods.getOrDefault(key(type, method), Place.UNKNOWN);
    }

    private static String key(String type, String method) {
        return type + "#" + method;
    }
}
