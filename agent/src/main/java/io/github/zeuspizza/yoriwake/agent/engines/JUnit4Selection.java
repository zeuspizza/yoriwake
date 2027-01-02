package io.github.zeuspizza.yoriwake.agent.engines;

import io.github.zeuspizza.yoriwake.agent.capture.ClassAnnotations;
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.host.HostBuild;
import io.github.zeuspizza.yoriwake.agent.order.FailFastOrder;
import io.github.zeuspizza.yoriwake.agent.select.AlwaysRun;
import io.github.zeuspizza.yoriwake.agent.select.ClassVerdicts;
import io.github.zeuspizza.yoriwake.agent.select.FilterRule;
import io.github.zeuspizza.yoriwake.agent.select.SelectionRun;
import io.github.zeuspizza.yoriwake.agent.select.SelectionSummary;
import io.github.zeuspizza.yoriwake.agent.select.Selector;
import io.github.zeuspizza.yoriwake.agent.select.Verdict;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Whether a selecting run leaves out a plain JUnit 4 test class, asked by the host's rewritten
 * executor (Gradle's, or Surefire's JUnit 4 provider; see {@link JUnit4Hook}) once its own filters
 * have run, with the class's runner.
 *
 * <p>Only a runner that runs exactly the class's own methods, one description each, may be left
 * out, and only when every test it describes now is one selection skips. Anything else runs, and
 * so does a class whose judgement fails: the executor runs a class unless told otherwise.
 *
 * <p>The executor reaches this class through the system class loader by name, and passes the runner
 * as {@code Object}: Gradle's loader filters the application classpath, Surefire's may isolate it,
 * and this agent cannot compile against JUnit.
 */
public final class JUnit4Selection {

    /**
     * Runners whose description is the class's own methods and nothing else: JUnit 4's default
     * runner, Mockito's, which only adds strictness around it, and JUnit 3's for a {@code TestCase}.
     */
    static final Set<String> ALLOWED_RUNNERS = new HashSet<>(Arrays.asList(
            "org.junit.runners.BlockJUnit4ClassRunner",
            "org.junit.runners.JUnit4",
            "org.mockito.junit.MockitoJUnitRunner",
            "org.mockito.junit.MockitoJUnitRunner$Silent",
            "org.mockito.junit.MockitoJUnitRunner$Strict",
            "org.mockito.junit.MockitoJUnitRunner$StrictStubs",
            "org.junit.internal.runners.JUnit38ClassRunner"));

    private static final String IGNORE = "org.junit.Ignore";
    private static final String TEST = "org.junit.Test";
    /** JUnit 3's runner, which runs a method whatever {@code @Ignore} it carries. */
    private static final String JUNIT3_RUNNER = "org.junit.internal.runners.JUnit38ClassRunner";
    private static final String FILTERABLE = "org.junit.runner.manipulation.Filterable";
    private static final java.util.regex.Pattern BINARY_NAME =
            java.util.regex.Pattern.compile("[\\p{L}_$][\\p{L}\\p{N}_$]*(\\.[\\p{L}_$][\\p{L}\\p{N}_$]*)*");

    /** Set at install, on a run that narrows plain JUnit 4; null elsewhere, which runs every class. */
    private static volatile JUnit4Selection active;

    private final SelectionRun run;
    /** Whether the record names the tests left out as a report would. Read before any test runs. */
    private final boolean namesLeftOut =
            Boolean.parseBoolean(HostBuild.current().property(AgentContract.REPORT_DESELECTED_PROPERTY));
    /** Whether the host's executor took the rewrite; null until an executor was seen. */
    private volatile String executor;
    private volatile boolean failed;
    /** Per token, how many classes ran whole, and the first such class, for the note and the console. */
    private final Map<String, Integer> wholeCounts = new LinkedHashMap<>();
    private final Map<String, String> wholeFirst = new LinkedHashMap<>();
    private int leftOut;
    /**
     * The classes already judged in this JVM. Surefire asks again for a class it reruns after a
     * failure, with a filter of its failed tests: that call runs it and records nothing, so a
     * rerun is never left out and its tests are not counted twice.
     */
    private final Set<String> judgedClasses = new HashSet<>();

    private JUnit4Selection() {
        this.run = new SelectionRun(this::noteAtExit);
        FailFastOrder.notedIn(run);
    }

    /** Starts judging for this JVM. Called once, from premain, when the run narrows plain JUnit 4. */
    static void activate() {
        if (active == null) {
            active = new JUnit4Selection();
        }
    }

    /** Called by the rewrite: whether an executor took it, {@code hooked} or {@code unhooked}. */
    static void executorRewritten(String outcome) {
        JUnit4Selection current = active;
        if (current != null && !AgentContract.PLAIN_FILTER_HOOKED.equals(current.executor)) {
            current.executor = outcome;
        }
    }

    /**
     * Called by the host's rewritten executor with a class's runner: true leaves the class out, as
     * the host leaves out a class its own filters emptied. Never throws.
     */
    public static boolean leaveOut(Object runner) {
        JUnit4Selection current = active;
        if (current == null) {
            return false;
        }
        try {
            return current.judge(runner);
        } catch (Throwable failure) {
            current.failed = true;
            current.run.reportOnce("plain JUnit 4 selection failed, so the class runs: " + failure);
            return false;
        }
    }

    private synchronized boolean judge(Object runner) throws Exception {
        // A complement run never reads the flag; this keeps a misdirected one from leaving anything out.
        if (run.complementing()) {
            return false;
        }
        Object description = runner.getClass().getMethod("getDescription").invoke(runner);
        List<Object> leaves = new ArrayList<>();
        leavesOf(description, leaves);
        String className = (String) invoke(description, "getClassName");
        if (className != null && !judgedClasses.add(className)) {
            return false;
        }
        String keepReason = keepReason(runner, className, leaves);
        List<String> ids = new ArrayList<>();
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, String> classes = new LinkedHashMap<>();
        for (Object leaf : leaves) {
            // An ignored test never runs and the capture never records it, so judging it would keep
            // its class on every run as never seen. JUnit 3 runs it anyway, so there it is judged.
            if (!JUNIT3_RUNNER.equals(runner.getClass().getName()) && ignored(leaf)) {
                // Still marked: a scoped pattern naming only ignored tests names tests that exist.
                String ignoredName = invoke(leaf, "getClassName") + "." + invoke(leaf, "getMethodName");
                run.declaredSelects(ignoredName, ignoredName.replace('$', '.'));
                continue;
            }
            String id = JUnit4Events.idOf(leaf);
            if (id != null) {
                ids.add(id);
                names.put(id, invoke(leaf, "getClassName") + "." + invoke(leaf, "getMethodName"));
                // A runner may name a leaf with no class at all ("Feature: login"): no class file to read.
                String leafClass = (String) invoke(leaf, "getClassName");
                classes.put(id, leafClass != null && BINARY_NAME.matcher(leafClass).matches() ? leafClass : null);
            }
        }
        // A retry's round holds only the tests to run again, in a new test JVM. Judged alone, one the
        // first round ran for its class's sake would be left out, and the retry plugin fails the build.
        // Their patterns are marked as an ignored test's are: they name tests that exist.
        Set<String> heldBack = new HashSet<>();
        if (keepReason == null && !ids.isEmpty()) {
            for (String method : heldBack(description, leaves, JUNIT3_RUNNER.equals(runner.getClass().getName()))) {
                String id = JUnit4Events.idOf(className, method);
                heldBack.add(id);
                ids.add(id);
                names.put(id, className + "." + method);
                classes.put(id, className);
            }
        }
        boolean counted = run.daemonRefusal() == null && run.selectionRequested();
        // As the Platform's filter: a run that did not ask to select reads no map.
        Selector.Decision decision = counted || run.daemonRefusal() != null ? run.decide() : null;
        // The decision itself can refuse: its tests then belong in no tally, as every later class's.
        counted = counted && run.daemonRefusal() == null;
        AlwaysRun pins = run.alwaysRun();
        // Every test, before a pin short-circuits it: a pattern naming only a pinned test still names one.
        Map<String, Boolean> declared = new LinkedHashMap<>();
        for (String id : ids) {
            declared.put(id, run.declaredSelects(names.get(id), names.get(id).replace('$', '.')));
        }
        ClassVerdicts judged = ClassVerdicts.of(run.inputs(), decision,
                id -> pins.matches(names.get(id)) | pins.matches(names.get(id).replace('$', '.'))
                        | pins.matchesClass(classes.get(id), ClassAnnotations.JVM::of),
                declared::get, run::failedEarlier, ids, keepReason);
        for (Map.Entry<String, Verdict> row : judged.verdicts().entrySet()) {
            if (heldBack.contains(row.getKey())) {
                continue;
            }
            if (row.getValue() == Verdict.ALWAYS_RUN) {
                run.countPinned();
            } else if (counted && row.getValue() != Verdict.DECLARES_CHANGED_PATH) {
                // As on the Platform, a declared test is left out of the map's tally.
                run.count(FilterRule.reasonOf(decision, row.getKey(), true, row.getValue()));
            }
            run.record(row.getKey(), row.getValue());
        }
        if (counted && decision.isFullRun()) {
            run.reportFullRun(decision);
        }
        if (keepReason != null) {
            wholeCounts.merge(keepReason, 1, Integer::sum);
            wholeFirst.putIfAbsent(keepReason, className);
        }
        // Decided and recorded as a selecting run would, then the class runs: what it would have left
        // out is the observation.
        if (run.observing() || !judged.leaveOut()) {
            return false;
        }
        leftOut++;
        if (namesLeftOut) {
            for (Object leaf : leaves) {
                String id = JUnit4Events.idOf(leaf);
                if (classes.containsKey(id)) {
                    String method = (String) invoke(leaf, "getMethodName");
                    String simple = className.substring(Math.max(className.lastIndexOf('.'), className.lastIndexOf('$')) + 1);
                    run.decisions().nameLeftOut(
                            id, new String[] {AgentContract.LEFT_OUT_NAMED, className, simple, className, method, method});
                }
            }
        }
        // The host's filters are done by now: what the runner still holds is what the build would run.
        run.noteLeftOutOfTheBuild();
        return true;
    }

    /** Why the class runs whole whatever selection says, or null when its runner and shape are judged. */
    static String keepReason(Object runner, String className, List<Object> leaves) throws Exception {
        if (!ALLOWED_RUNNERS.contains(runner.getClass().getName())) {
            return AgentContract.CLASS_RUNS_WHOLE_JUNIT4_RUNNER;
        }
        Class<?> filterable = Class.forName(FILTERABLE, false, runner.getClass().getClassLoader());
        if (!filterable.isInstance(runner)) {
            return AgentContract.CLASS_RUNS_WHOLE_JUNIT4_NOT_FILTERABLE;
        }
        if (leaves.isEmpty() || className == null) {
            return AgentContract.CLASS_RUNS_WHOLE_JUNIT4_SHAPE;
        }
        for (Object leaf : leaves) {
            if (!className.equals(invoke(leaf, "getClassName")) || invoke(leaf, "getMethodName") == null) {
                return AgentContract.CLASS_RUNS_WHOLE_JUNIT4_SHAPE;
            }
        }
        return null;
    }

    /**
     * The class's own tests the host's filters took out of its runner, by method name: those it
     * declares or inherits and {@code leaves} do not hold, but for ignored ones, which never run.
     */
    static Set<String> heldBack(Object description, List<Object> leaves, boolean junit3) throws Exception {
        Set<String> held = new HashSet<>();
        for (Object leaf : leaves) {
            held.add((String) invoke(leaf, "getMethodName"));
        }
        Set<String> heldBack = new LinkedHashSet<>();
        Set<String> seen = new HashSet<>();
        for (Class<?> at = (Class<?>) invoke(description, "getTestClass"); at != null; at = at.getSuperclass()) {
            for (Method method : at.getDeclaredMethods()) {
                boolean test = method.getParameterCount() == 0 && !method.isBridge() && (junit3
                        ? method.getName().startsWith("test") && method.getReturnType() == void.class
                                && Modifier.isPublic(method.getModifiers())
                        : carries(method, TEST));
                // As JUnit lists them: only a test hides the one it overrides, so an override without
                // `@Test` leaves the inherited test in place, and an ignored one takes it out.
                if (test && seen.add(method.getName()) && (junit3 || !carries(method, IGNORE))
                        && !held.contains(method.getName())) {
                    heldBack.add(method.getName());
                }
            }
        }
        // A TestCase may name its tests otherwise than its methods: which are missing is then unknown.
        return seen.containsAll(held) ? heldBack : Collections.<String>emptySet();
    }

    private static boolean carries(Method method, String annotation) {
        for (java.lang.annotation.Annotation each : method.getAnnotations()) {
            if (annotation.equals(each.annotationType().getName())) {
                return true;
            }
        }
        return false;
    }

    /** The descriptions beneath {@code description} that have no children, in order. */
    static void leavesOf(Object description, List<Object> leaves) throws Exception {
        Collection<?> children = (Collection<?>) invoke(description, "getChildren");
        if (children.isEmpty()) {
            leaves.add(description);
            return;
        }
        for (Object child : children) {
            leavesOf(child, leaves);
        }
    }

    private static boolean ignored(Object leaf) throws Exception {
        for (Object annotation : (Collection<?>) invoke(leaf, "getAnnotations")) {
            if (IGNORE.equals(((java.lang.annotation.Annotation) annotation).annotationType().getName())) {
                return true;
            }
        }
        return false;
    }

    private static Object invoke(Object target, String method) throws Exception {
        Method found = target.getClass().getMethod(method);
        return found.invoke(target);
    }

    /** The plain filter's notes, added as the record is written at exit. */
    private synchronized void noteAtExit() {
        String outcome = failed ? AgentContract.PLAIN_FILTER_UNSUPPORTED
                : executor == null ? AgentContract.PLAIN_FILTER_UNHOOKED : executor;
        run.decisions().note(AgentContract.PLAIN_FILTER_NOTE, outcome);
        if (!wholeCounts.isEmpty()) {
            List<String> counts = new ArrayList<>();
            for (Map.Entry<String, Integer> count : wholeCounts.entrySet()) {
                counts.add(count.getKey() + "=" + count.getValue());
            }
            run.decisions().note(AgentContract.CLASS_RUNS_WHOLE_NOTE, String.join(",", counts));
            wholeFirst.forEach((token, first) ->
                    run.decisions().noteFields(AgentContract.CLASS_RUNS_WHOLE_FIRST_NOTE, token, first));
        }
        if (run.observing()) {
            return;
        }
        run.decisions().note(AgentContract.PLAIN_LEFT_OUT_NOTE, String.valueOf(leftOut));
        if (!run.buildPrintsSummary()) {
            System.out.println(SelectionSummary.plain("", leftOut, wholeCounts, wholeFirst));
        }
    }
}
