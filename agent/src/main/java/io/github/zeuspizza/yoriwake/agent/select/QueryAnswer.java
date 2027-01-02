package io.github.zeuspizza.yoriwake.agent.select;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * What a selecting run handed these inputs would run among the tests the map knows, decided without a
 * test JVM through the functions the test JVM's filter calls. Lists tests at the level the filter
 * decides them: a recorded invocation (a template's, a factory's dynamic test, a Spock iteration) is
 * listed as the template or factory, judged as the filter judges a leaf container.
 *
 * <p>What only discovery can decide is not here: tests the map never recorded, pins by tag or
 * annotation, dependencies declared by tag or by an entry scoped to tests, class rounding. The
 * caller names those as what the run may add.
 */
public final class QueryAnswer {

    /** Segment types the Platform gives a test that exists only once its container runs. */
    private static final Set<String> INVOCATION_SEGMENTS = Set.of(
            "test-template-invocation", "dynamic-test", "dynamic-container", "iteration");

    /** A class in a package: no name a person would give a suite. */
    private static final Pattern BINARY_NAME = Pattern.compile("(?:\\p{javaJavaIdentifierPart}+\\.)+\\p{javaJavaIdentifierPart}+");

    /** One test the run includes, with the row {@code decisions.tsv} would carry for it. */
    public static final class Test {
        public final String id;
        public final String className;
        public final Verdict verdict;
        public final String rules;

        public Test(String id, String className, Verdict verdict, String rules) {
            this.id = id;
            this.className = className;
            this.verdict = verdict;
            this.rules = rules;
        }
    }

    /** Whether the run runs every test, by a refusal or by the decision; {@link #tests} is then empty. */
    public final boolean fullRun;
    /** Why, when {@link #fullRun}. */
    public final String reason;
    /** The decision's full-run kind token, or null. */
    public final String fullRunKind;
    /** The daemon's refusal kind token, or null. */
    public final String refusalKind;
    /** The tests the run includes, by id; empty on a full run. */
    public final List<Test> tests;
    /** How many tests the map knows, at the level they are listed. */
    public final int known;
    /** Every class a map id names. */
    public final Set<String> knownClasses;

    private QueryAnswer(boolean fullRun, String reason, String fullRunKind, String refusalKind,
                        List<Test> tests, int known, Set<String> knownClasses) {
        this.fullRun = fullRun;
        this.reason = reason;
        this.fullRunKind = fullRunKind;
        this.refusalKind = refusalKind;
        this.tests = tests;
        this.known = known;
        this.knownClasses = knownClasses;
    }

    /**
     * Decides every id of {@code mapIds} as a selecting run would from {@code inputs}, the properties the daemon
     * handed the test JVM, and {@code decision}, made from them.
     */
    public static QueryAnswer of(UnaryOperator<String> inputs, Selector.Decision decision, Collection<String> mapIds) {
        Set<String> classes = new TreeSet<>();
        TreeMap<String, Boolean> listed = new TreeMap<>();
        for (String id : mapIds) {
            // Only tests: the map also keeps rows of its own (class-level and unattributed work).
            if (!id.startsWith("[engine:")) {
                continue;
            }
            String className = classOf(id);
            if (className != null) {
                classes.add(className);
            }
            if (id.contains("/[fq-nested-class:")) {
                // The subclass may hold no test of its own, and its file names none of these.
                String subclass = classOf(id.substring(0, id.indexOf("/[fq-nested-class:")));
                if (subclass != null) {
                    classes.add(subclass);
                }
            }
            String lifted = discoveryLevel(id);
            // A test, unless it was lifted to a container. Spock's data-driven feature is both, and
            // the filter judges it as a test.
            boolean test = lifted.equals(id) || id.startsWith(lifted + "/[iteration:");
            listed.merge(lifted, test, Boolean::logicalAnd);
        }
        String refusal = FilterRule.refusalFrom(inputs);
        if (refusal != null) {
            return new QueryAnswer(true, refusal, Selector.Decision.FullRunKind.DAEMON_REFUSED.token(),
                    inputs.apply(AgentContract.REFUSED_KIND_PROPERTY), Collections.<Test>emptyList(), listed.size(), classes);
        }
        if (decision.isFullRun()) {
            return new QueryAnswer(true, decision.fullRunReason(), kindOf(decision), null,
                    Collections.<Test>emptyList(), listed.size(), classes);
        }
        // Asked as a selecting run: the select flag is the run's command line, which a query does not have.
        UnaryOperator<String> selecting = name -> AgentContract.SELECT_PROPERTY.equals(name) ? "true" : inputs.apply(name);
        AlwaysRun alwaysRun = AlwaysRun.from(inputs.apply(AgentContract.ALWAYS_RUN_PROPERTY));
        List<Test> tests = new ArrayList<>();
        for (java.util.Map.Entry<String, Boolean> entry : listed.entrySet()) {
            String id = entry.getKey();
            Verdict verdict = pinned(alwaysRun, id) ? Verdict.ALWAYS_RUN
                    : FilterRule.verdictFor(selecting, decision, id, entry.getValue());
            if (verdict.included()) {
                tests.add(new Test(id, classOf(id), verdict, decision.rules().tokensFor(id, verdict)));
            }
        }
        return new QueryAnswer(false, null, null, null, Collections.unmodifiableList(tests), listed.size(), classes);
    }

    /**
     * Why a selecting run of {@code inputs} and {@code decision} runs a test of {@code mapIds}, every row of the map;
     * null when it runs none of them. What {@link #of} answers with no test, in a time that grows with their number and
     * not with its square: nothing but the selection itself is a reason to run a test the map knows, beside what runs
     * whatever changed.
     */
    public static String runsOne(UnaryOperator<String> inputs, Selector.Decision decision, Collection<String> mapIds) {
        String refusal = FilterRule.refusalFrom(inputs);
        if (refusal != null) {
            return refusal;
        }
        if (decision.isFullRun()) {
            return "every test runs: " + decision.fullRunReason();
        }
        if (decision.selectedCount() > 0) {
            return "the change selects " + decision.selectedCount() + " test(s) of the map";
        }
        if (decision.safe() != null) {
            return "optimistic mode decides twice";
        }
        String pinned = pinned(inputs, decision, mapIds);
        if (pinned != null) {
            return pinned + " runs whatever changed";
        }
        return mapIds.stream().anyMatch(id -> id.startsWith("[engine:")) ? null : "the map knows no test";
    }

    /** The first test of {@code mapIds} that runs whatever changed for another reason than its row in the map; null for none. */
    public static String pinned(UnaryOperator<String> inputs, Selector.Decision decision, Collection<String> mapIds) {
        AlwaysRun alwaysRun = AlwaysRun.from(inputs.apply(AgentContract.ALWAYS_RUN_PROPERTY));
        for (String id : mapIds) {
            if (!id.startsWith("[engine:")) {
                continue;
            }
            String test = discoveryLevel(id);
            if (pinned(alwaysRun, test) || FilterRule.engineRunsEverything(test) || decision.reportsAtRunTime(test)) {
                return test;
            }
        }
        return null;
    }

    private static String kindOf(Selector.Decision decision) {
        Selector.Decision.FullRunKind kind = decision.fullRunKind();
        return kind == null ? null : kind.token();
    }

    /** By pattern, on the names the filter matches; a tag is the caller's to name. */
    private static boolean pinned(AlwaysRun alwaysRun, String id) {
        if (alwaysRun.size() == 0) {
            return false;
        }
        boolean pinned = alwaysRun.matches(FilterRule.nameOf(id)) | alwaysRun.matches(inheritedNameOf(id));
        for (String suite : suitesOf(id)) {
            pinned |= alwaysRun.matches(suite) | alwaysRun.matches(suite.replace('$', '.'));
        }
        for (String declared : declaredNamesOf(id)) {
            pinned |= alwaysRun.matches(declared) | alwaysRun.matches(declared.replace('$', '.'));
        }
        String className = classOf(id);
        if (className != null) {
            String method = methodOf(id);
            String sourced = vintageSourced(id);
            if (sourced == null) {
                sourced = method == null ? className : className + "." + method;
            }
            pinned |= alwaysRun.matches(sourced);
            pinned |= alwaysRun.matches(sourced.replace('$', '.'));
            String ran = ranAs(id);
            if (ran != null) {
                pinned |= alwaysRun.matches(ran);
                pinned |= alwaysRun.matches(ran.replace('$', '.'));
            }
        }
        return pinned;
    }

    /**
     * The classes of the suites {@code id} runs under, {@code @Suite} or vintage: a pin on one holds for
     * its tests. Vintage names a member of a suite, itself perhaps one, by its class alone, numbered
     * when it is listed twice, and any other container by whatever text its runner chose.
     */
    private static List<String> suitesOf(String id) {
        List<String> found = new ArrayList<>();
        List<String[]> segments = FilterRule.segments(id);
        boolean vintage = false;
        // The last segment is the test itself.
        for (String[] segment : segments.subList(0, Math.max(0, segments.size() - 1))) {
            if ("engine".equals(segment[0])) {
                vintage = "junit-vintage".equals(segment[1]);
            } else if ("suite".equals(segment[0])) {
                found.add(segment[1]);
            } else if (vintage && "test".equals(segment[0])) {
                String name = segment[1].replaceFirst("\\[\\d+]$", "");
                if (BINARY_NAME.matcher(name).matches()) {
                    found.add(name);
                }
            }
        }
        return found;
    }

    /** {@code id} cut before its first invocation segment: the container the filter decides at discovery. */
    public static String discoveryLevel(String id) {
        int at = 0;
        while (true) {
            int next = id.indexOf("]/[", at);
            if (next < 0) {
                return id;
            }
            int segment = next + 3;
            int colon = id.indexOf(':', segment);
            if (colon > 0 && INVOCATION_SEGMENTS.contains(id.substring(segment, colon))) {
                return id.substring(0, next + 1);
            }
            at = segment;
        }
    }

    /**
     * The binary name of the class {@code id} belongs to ({@code com.acme.Outer$Inner}), or null for an id
     * that names none.
     */
    public static String classOf(String id) {
        String found = null;
        for (String[] segment : FilterRule.segments(id)) {
            String kind = segment[0];
            if ("class".equals(kind) || "runner".equals(kind) || "spec".equals(kind)) {
                found = segment[1];
            } else if ("nested-class".equals(kind) && found != null) {
                found = found + "$" + segment[1];
            } else if ("fq-nested-class".equals(kind) && found != null) {
                // How JUnit 5.14.5 and 6.2 write a nested class declared in a supertype of the class
                // above it: by the declaring class's binary name, which the test does not run under.
                // The id does not say where a simple name holding a $ starts: its last part is taken.
                found = found + "$" + segment[1].substring(segment[1].lastIndexOf('$') + 1);
            }
        }
        return found;
    }

    /**
     * {@code com.acme.Sub$Inner.method}, from the classes {@code id} runs a nested class's test under;
     * or the class of the vintage runner a test runs under; null for any other test, whose source
     * names its class. A {@code @Nested} class inherited from a supertype is declared there, so its
     * test's source names the supertype, and only its id the class that runs it. A vintage test's
     * source names its own class, never the suite that holds it.
     */
    public static String ranAs(String id) {
        if (id.contains("[engine:junit-vintage]/[runner:")) {
            return classOf(id);
        }
        String className = id.contains("nested-class:") ? classOf(id) : null;
        String method = className == null ? null : methodOf(id);
        return method == null ? className : className + "." + method;
    }

    /**
     * {@link FilterRule#nameOf} of {@code id} as JUnit wrote it before 5.14.5, {@code Inner.method}
     * for a nested class declared in a supertype; null for an id that names none. Beside the name of
     * the id itself, never in its place: a pattern may name either.
     */
    public static String inheritedNameOf(String id) {
        return !id.contains("/[fq-nested-class:") ? null
                : FilterRule.nameOf(id.replaceAll("/\\[fq-nested-class:(?:[^\\]]*\\$)?", "/[nested-class:"));
    }

    /**
     * What the sources of a Jupiter test and of the classes it runs under name, which the filter reads at
     * discovery: each class where it is declared, {@code com.acme.Base$Inner} for a nested one a supertype
     * declares, and the last with the test's method. An id JUnit wrote before 5.14.5 does not say that a
     * nested class is inherited, so it is named there as the subclass's own.
     */
    private static List<String> declaredNamesOf(String id) {
        List<String> found = new ArrayList<>();
        String declared = null;
        for (String[] segment : FilterRule.segments(id)) {
            String kind = segment[0].endsWith("class-template") ? segment[0].replaceFirst("-template$", "") : segment[0];
            if ("class".equals(kind) || "fq-nested-class".equals(kind)) {
                declared = segment[1];
            } else if ("nested-class".equals(kind) && declared != null) {
                declared = declared + "$" + segment[1];
            } else {
                continue;
            }
            found.add(declared);
        }
        String method = declared == null ? null : methodOf(id);
        if (method != null) {
            found.add(declared + "." + method);
        }
        return found;
    }

    /**
     * {@code Class.name} for a vintage test, {@code [test:name(Class)]}, as its engine's method source
     * names it: the class in the parentheses, not the runner's, which under a suite is the suite's.
     */
    private static String vintageSourced(String id) {
        // At any depth: a Platform @Suite puts its own engine and class before the vintage engine.
        if (!id.contains("[engine:junit-vintage]")) {
            return null;
        }
        String found = null;
        for (String[] segment : FilterRule.segments(id)) {
            int open = segment[1].lastIndexOf('(');
            if ("test".equals(segment[0]) && open > 0 && segment[1].endsWith(")")) {
                String method = segment[1].substring(0, open);
                // A Parameterized test's name carries its parameters, [0]; its method source does not.
                int bracket = method.indexOf('[');
                if (bracket > 0 && method.endsWith("]")) {
                    method = method.substring(0, bracket);
                }
                found = segment[1].substring(open + 1, segment[1].length() - 1) + "." + method;
            }
        }
        return found;
    }

    /**
     * A method segment's value without the class Jupiter puts before it, as {@code com.other.Base#}, when
     * a class of another package inherits a package-private method. A {@code #} of the method's own name,
     * as Kotlin allows, stays.
     */
    public static String undeclared(String method) {
        int hash = method.indexOf('#');
        return hash > 0 && BINARY_NAME.matcher(method.substring(0, hash)).matches() ? method.substring(hash + 1) : method;
    }

    private static String methodOf(String id) {
        String found = null;
        for (String[] segment : FilterRule.segments(id)) {
            if ("method".equals(segment[0]) || "test-template".equals(segment[0]) || "test-factory".equals(segment[0])) {
                int paren = segment[1].indexOf('(');
                found = paren < 0 ? segment[1] : segment[1].substring(0, paren);
                found = undeclared(found);
            }
        }
        return found;
    }
}
