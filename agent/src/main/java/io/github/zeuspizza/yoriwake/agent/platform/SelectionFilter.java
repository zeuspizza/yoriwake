package io.github.zeuspizza.yoriwake.agent.platform;

import io.github.zeuspizza.yoriwake.agent.capture.ClassAnnotations;
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.contract.TestClassIds;
import io.github.zeuspizza.yoriwake.agent.engines.PlatformEvents;
import io.github.zeuspizza.yoriwake.agent.host.AttachedLoader;
import io.github.zeuspizza.yoriwake.agent.select.AlwaysRun;
import io.github.zeuspizza.yoriwake.agent.select.DependsOn;
import io.github.zeuspizza.yoriwake.agent.select.FilterRule;
import io.github.zeuspizza.yoriwake.agent.select.PathGlob;
import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer;
import io.github.zeuspizza.yoriwake.agent.select.SelectionRun;
import io.github.zeuspizza.yoriwake.agent.select.Selector;
import io.github.zeuspizza.yoriwake.agent.select.Verdict;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.platform.engine.FilterResult;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.TestTag;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.PostDiscoveryFilter;

/**
 * Deselects tests a change cannot reach, at discovery time.
 *
 * <p>A {@code PostDiscoveryFilter} rather than a Gradle test filter: Gradle matches name patterns,
 * not test ids, and this is the only place that sees the tests that exist right now, which "always
 * run a test the map has never seen" requires. Registered by {@code ServiceLoader}.
 *
 * <p>Opt-in per run: with no selection requested, everything is included and the run only builds
 * or refreshes the map. An observing run decides as a selecting one does, includes everything, and
 * records each verdict beside the row of what ran. A complement run leaves out only the tests a
 * selecting run's record lists as ran.
 */
public class SelectionFilter implements PostDiscoveryFilter {

    // A copy another class loader defined serves a nested launcher the map never described: it
    // includes everything and records nothing. See AttachedLoader.
    private static final boolean ATTACHED = AttachedLoader.attached(SelectionFilter.class);

    // Created while a test runs, so it serves a launcher that test started. What that launcher runs
    // is part of the running test, which the map describes whole: it includes everything and
    // records nothing, like a copy.
    private final boolean nested;

    // The run's inputs, decision, tally and record; null for a nested launcher, which records nothing.
    private final SelectionRun run;

    /** Where the tests left out are listed for GraalVM's native test image, or null when none is made. */
    private final NativeTestIds nativeTestIds;

    /** Each {@code glob \t class} already noted, so a class tag reaching every method notes once. */
    private final java.util.Set<String> notedTags = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Memo for {@link #anySiblingSelects}: outermost class id -> does anything in it select. */
    private final Map<String, Boolean> classSelects = new java.util.concurrent.ConcurrentHashMap<>();

    /** Which vintage tests their runner runs whatever this filter answers. */
    private final VintageRunners vintageRunners = new VintageRunners();

    /** The tests of the runner {@link #noneOfItsRunnerRuns} last judged, and whether one of them runs. */
    private List<TestDescriptor> judgedRunner;
    private boolean judgedRunnerRuns;

    /** Required by {@link java.util.ServiceLoader}: JUnit instantiates filters with no arguments. */
    public SelectionFilter() {
        this(PlatformEvents.planExecuting());
    }

    SelectionFilter(boolean nested) {
        this(nested, nested ? null : NativeTestIds.ofThisJvm());
    }

    SelectionFilter(boolean nested, NativeTestIds nativeTestIds) {
        this.nested = nested;
        // Not counted as a writer: the writer note says how many records describe this task. Its
        // record hook is installed at construction: a run that discovers no tests never calls
        // apply(), and a refused run that discovered nothing must still record why.
        this.run = nested ? null : new SelectionRun();
        this.nativeTestIds = nativeTestIds;
        if (run != null) {
            run.decisions().writeWith(nativeTestIds);
        }
    }

    @Override
    public FilterResult apply(TestDescriptor descriptor) {
        // A filter that throws aborts discovery for the whole run. A failure here must cost
        // selectivity, never the ability to run tests.
        try {
            if (!ATTACHED) {
                return FilterResult.included("a copy of the agent in another class loader does not select");
            }
            if (nested) {
                return FilterResult.included("a launcher started by a running test does not select");
            }
            // The constructor already installed it, but the Platform swallows exceptions there.
            run.installRecordHook();
            noteDependsOnTags(descriptor);
            return decideFor(descriptor);
        } catch (Throwable failure) {
            if (run != null) {
                run.reportOnce("selection failed, so everything runs: " + failure);
            }
            record(descriptor, Verdict.SELECTION_FAILED);
            return FilterResult.included("selection failed");
        }
    }

    /**
     * Whether a {@code yoriwake-depends-on:} tag of the test matches a changed path. A tag that
     * cannot be evaluated selects the test: it only ever adds, so doubt runs it.
     */
    private boolean declaresChangedPath(TestDescriptor descriptor) {
        for (TestTag tag : descriptor.getTags()) {
            String glob = DependsOn.globOf(tag.getName());
            if (glob == null) {
                continue;
            }
            try {
                String projectDir = run.inputs().apply(AgentContract.PROJECT_DIR_PROPERTY);
                String changed = run.inputs().apply(AgentContract.CHANGED_PATHS_PROPERTY);
                if (projectDir == null || changed == null || PathGlob.problem(glob) != null) {
                    return true;
                }
                String resolved = PathGlob.resolve(glob, projectDir);
                for (String path : changed.split(",")) {
                    if (!path.isEmpty() && PathGlob.matches(resolved, FilterRule.unescape(path))) {
                        return true;
                    }
                }
            } catch (Throwable unreadable) {
                return true;
            }
        }
        return false;
    }

    /** Whether a build-declared {@code dependsOn} entry scoped to tests selects this one. */
    private boolean declaredSelects(TestDescriptor descriptor) {
        String sourced = sourcedNameOf(descriptor);
        String id = descriptor.getUniqueId().toString();
        String named = FilterRule.nameOf(id);
        String ran = QueryAnswer.ranAs(id);
        List<String> names = new ArrayList<>();
        for (String name : new String[] {named, sourced, ran}) {
            if (name != null) {
                names.add(name);
                names.add(name.replace('$', '.'));
            }
        }
        return run.declaredSelects(names.toArray(new String[0]));
    }

    /**
     * Notes each {@code yoriwake-depends-on:} tag with the class carrying it, whatever selection
     * decides and in every run kind, so the build can say which tags match no file. Never throws: a
     * tag that cannot be noted costs its warning, not the run.
     */
    private void noteDependsOnTags(TestDescriptor descriptor) {
        try {
            for (TestTag tag : descriptor.getTags()) {
                String glob = DependsOn.globOf(tag.getName());
                if (glob == null) {
                    continue;
                }
                // A class tag reaches each method, so classes are counted, not descriptors.
                TestSource source = descriptor.getSource().orElse(null);
                String owner = source instanceof MethodSource ? ((MethodSource) source).getClassName()
                        : source instanceof ClassSource ? ((ClassSource) source).getClassName()
                        : descriptor.getUniqueId().toString();
                if (!notedTags.add(glob + "\t" + owner)) {
                    continue;
                }
                String projectDir = run.inputs().apply(AgentContract.PROJECT_DIR_PROPERTY);
                String resolved = projectDir == null || PathGlob.problem(glob) != null ? null
                        : PathGlob.resolve(glob, projectDir);
                run.decisions().noteFields(AgentContract.DEPENDS_ON_TAG_NOTE, glob, owner, resolved);
            }
        } catch (Throwable ignored) {
            // Only a report: selection goes on as if the tag had not been noted.
        }
    }

    // By @Tag, by pattern or by an annotation the host already has, so pinning needs nothing new on
    // the host's compile classpath.
    private boolean isPinned(TestDescriptor descriptor) {
        return isPinnedByName(descriptor) | isPinnedByAnnotation(descriptor);
    }

    /**
     * Whether a class the test runs under carries an annotation an entry names: its own, and every
     * one above it in the plan. A {@code @Nested} class inherited from a supertype is declared there,
     * so only the class above it leads to the annotation on the subclass; a {@code @Suite}'s members
     * run under the suite's. One that cannot be evaluated pins the test: an annotation entry only
     * ever adds, so doubt runs it.
     */
    private boolean isPinnedByAnnotation(TestDescriptor descriptor) {
        AlwaysRun alwaysRun = run.alwaysRun();
        if (!alwaysRun.hasAnnotations()) {
            return false;
        }
        try {
            Set<String> classes = new LinkedHashSet<>();
            for (TestDescriptor at = descriptor; at != null; at = at.getParent().orElse(null)) {
                TestSource source = at.getSource().orElse(null);
                if (source instanceof MethodSource) {
                    classes.add(((MethodSource) source).getClassName());
                } else if (source instanceof ClassSource) {
                    classes.add(((ClassSource) source).getClassName());
                }
            }
            // Every class is asked, not only until one hits, so each entry that matches counts.
            boolean pinned = false;
            for (String className : classes) {
                pinned |= alwaysRun.matchesClass(className, ClassAnnotations.JVM::of);
            }
            return pinned;
        } catch (Throwable unreadable) {
            return true;
        }
    }

    private boolean isPinnedByName(TestDescriptor descriptor) {
        try {
            for (TestTag tag : descriptor.getTags()) {
                if (AlwaysRun.TAG.equals(tag.getName())) {
                    return true;
                }
            }
            AlwaysRun alwaysRun = run.alwaysRun();
            String id = descriptor.getUniqueId().toString();
            boolean pinned = alwaysRun.matches(FilterRule.nameOf(id));
            String ran = QueryAnswer.ranAs(id);
            if (ran != null) {
                pinned |= alwaysRun.matches(ran);
                pinned |= alwaysRun.matches(ran.replace('$', '.'));
            }
            // Every name is matched, not only until one hits, so each pattern that matches counts.
            String sourced = sourcedNameOf(descriptor);
            if (sourced != null) {
                pinned |= alwaysRun.matches(sourced);
                pinned |= alwaysRun.matches(sourced.replace('$', '.'));
            }
            return pinned;
        } catch (Throwable ignored) {
            // A pin that cannot be evaluated must not decide anything, and must not break the run.
            return false;
        }
    }

    /**
     * {@code com.acme.Outer$Inner.method}, from the class and method its engine names at discovery.
     * The unique id names a nested class by its simple name and carries no class at all for a vintage
     * test or a Spock feature, so a pattern naming the class would not reach them through it alone.
     */
    private static String sourcedNameOf(TestDescriptor descriptor) {
        TestSource source = descriptor.getSource().orElse(null);
        if (source instanceof MethodSource) {
            MethodSource method = (MethodSource) source;
            return method.getClassName() + "." + method.getMethodName();
        }
        if (source instanceof ClassSource) {
            return ((ClassSource) source).getClassName();
        }
        return null;
    }

    /**
     * Never throws: a row that cannot be recorded must not change what runs. On an observing run the
     * verdict is what a selecting run would have done, recorded beside the row of what ran.
     */
    private void record(TestDescriptor descriptor, Verdict verdict) {
        try {
            run.record(descriptor.getUniqueId().toString(), verdict);
        } catch (Throwable ignored) {
            // An id that cannot even be turned into a string is not worth failing a build over.
        }
    }

    private FilterResult decideFor(TestDescriptor descriptor) {
        FilterResult selected = select(descriptor);
        // Decided and recorded as a selecting run would, then everything runs: what it would have left
        // out is the observation, and a test it left out must still run to show its outcome.
        if (run.observing()) {
            return FilterResult.included("the run observes selection");
        }
        if (nativeTestIds != null && selected.excluded()) {
            nativeTestIds.leaveOut(descriptor);
        }
        return selected;
    }

    /** What a selecting run includes, each verdict recorded. */
    private FilterResult select(TestDescriptor descriptor) {
        // Before the select flag: a refusal alongside a selection request is a contradiction, and
        // the safe reading runs everything. Deliberately redundant with the refusal the decision
        // itself forces; this one also gives every row its own verdict in the record.
        if (run.daemonRefusal() != null) {
            run.decide();
            record(descriptor, Verdict.DAEMON_REFUSED);
            return FilterResult.included("the daemon refused this run");
        }
        if (run.complementing()) {
            return complement(descriptor);
        }
        if (!run.selectionRequested()) {
            record(descriptor, Verdict.SELECTION_NOT_REQUESTED);
            return FilterResult.included("selection not requested");
        }
        boolean leaf = descriptor.getChildren().isEmpty();
        if (!leaf && !descriptor.isTest()) {
            // Excluding a container would drop its tests undecided. A leaf container (template or
            // dynamic factory) is judged here, since its children appear only at execution.
            return FilterResult.included("a container whose children are judged individually");
        }

        // Before any verdict short-circuits it, so a pattern naming only a pinned test still counts
        // as naming a test.
        boolean declared = declaredSelects(descriptor);
        // After the container check (JUnit propagates a class @Tag to its methods), and before the
        // map is consulted: a pinned test must run even when the map is unusable.
        if (isPinned(descriptor)) {
            run.countPinned();
            record(descriptor, Verdict.ALWAYS_RUN);
            return FilterResult.included("always-run by configuration");
        }
        // Before the map too: a declared dependency is one coverage cannot see, so no rule below
        // could have selected the test for it, and a full run still records why it ran.
        if (declaresChangedPath(descriptor)) {
            record(descriptor, Verdict.DECLARES_CHANGED_PATH);
            return FilterResult.included("it declares a dependency on a changed path");
        }
        if (declared) {
            record(descriptor, Verdict.DECLARES_CHANGED_PATH);
            return FilterResult.included("the build declares it depends on a changed path");
        }

        Selector.Decision current = run.decide();
        String id = descriptor.getUniqueId().toString();
        Verdict verdict = FilterRule.verdictFor(run.inputs(), current, id, descriptor.isTest());
        // The decision itself can refuse: this test then belongs in no tally, as every later one.
        if (verdict == Verdict.DAEMON_REFUSED) {
            record(descriptor, verdict);
            return FilterResult.included("this test JVM refused the change set");
        }
        if (verdict == Verdict.ENGINE_RUNS_EVERYTHING) {
            run.countEngineRunsEverything();
            record(descriptor, verdict);
            return FilterResult.included("its engine runs nothing once one of its tests is left out");
        }
        // Its runner would run it anyway, so leaving it out would only make the record wrong.
        if (!verdict.included() && vintageRunners.runsWhole(descriptor)) {
            verdict = noneOfItsRunnerRuns(descriptor, current) ? verdict : Verdict.CLASS_RUNS_WHOLE;
        }
        if (!verdict.included() && anyRuns(vintageRunners.twins(descriptor), current)) {
            verdict = Verdict.CLASS_RUNS_WHOLE;
        }
        // One of its tests may be pinned or declare a changed path, and nothing here can tell.
        if (!verdict.included() && hidesTests(descriptor)) {
            verdict = Verdict.CLASS_RUNS_WHOLE;
        }
        if (verdict == Verdict.CLASS_RUNS_WHOLE) {
            run.countClassRunsWhole();
            record(descriptor, verdict);
            return FilterResult.included(verdict.reasonToken());
        }
        run.count(FilterRule.reasonOf(current, id, descriptor.isTest()));

        if (current.isFullRun()) {
            run.reportOnce("running everything: " + current.fullRunReason());
            record(descriptor, verdict);
            return FilterResult.included(current.fullRunReason());
        }
        if (!verdict.included()) {
            // Rounding up to the class only ever includes, so it cannot lose a failure.
            if (run.classGranularity() && anySiblingSelects(descriptor, current)) {
                record(descriptor, Verdict.CLASS_GRANULARITY);
                return FilterResult.included("another test in its class is selected");
            }
            record(descriptor, verdict);
            return FilterResult.excluded("not reachable from the change");
        }
        record(descriptor, verdict);
        return FilterResult.included(verdict.reasonToken());
    }


    /**
     * Whether the test's runner filters in a way that is not known, and every test it lists is one to
     * leave out: with none to run, none can be lost. Answered once per runner, before its first test
     * is left out.
     */
    private boolean noneOfItsRunnerRuns(TestDescriptor descriptor, Selector.Decision current) {
        List<TestDescriptor> listed = vintageRunners.underUnknownRunner(descriptor);
        if (listed.isEmpty()) {
            return false;
        }
        if (listed != judgedRunner) {
            judgedRunnerRuns = anyRuns(listed, current);
            judgedRunner = listed;
        }
        return !judgedRunnerRuns;
    }

    /** Whether one of these vintage tests is to run, or runs whatever this filter answers. */
    private boolean anyRuns(List<TestDescriptor> tests, Selector.Decision current) {
        for (TestDescriptor test : tests) {
            if (isPinned(test) || declaresChangedPath(test) || declaredSelects(test)
                    || vintageRunners.runsAnyway(test)
                    || FilterRule.verdictFor(run.inputs(), current, test.getUniqueId().toString(), test.isTest())
                            .included()) {
                return true;
            }
        }
        return false;
    }

    /** Whether the selecting run left out a test vintage cannot tell from this one. */
    private boolean aTwinHasNotRun(TestDescriptor descriptor, Map<String, ?> ran) {
        for (TestDescriptor twin : vintageRunners.twins(descriptor)) {
            if (!ran.containsKey(twin.getUniqueId().toString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether this is a class template, such as a {@code @ParameterizedClass}, that lists no test. A
     * Platform {@code @Suite} folds the tests into the class before any filter sees them.
     */
    private static boolean hidesTests(TestDescriptor descriptor) {
        List<UniqueId.Segment> segments = descriptor.getUniqueId().getSegments();
        String type = segments.get(segments.size() - 1).getType();
        return descriptor.getChildren().isEmpty()
                && ("class-template".equals(type) || "nested-class-template".equals(type));
    }

    /**
     * What a complement run includes: everything when the record was written on another test JVM or
     * cannot be read; else every test but those it lists as ran, matched by exact id. A container with
     * children is judged through them; a leaf container and a test of an engine that runs everything
     * always run, whatever the record lists. So does a leaf that is both container and test, such as a
     * Spock data-driven feature: a dry run reports it finished without running it; and a vintage test
     * whose runner would run it anyway.
     */
    private FilterResult complement(TestDescriptor descriptor) {
        SelectionRun.Complement read = run.complementRecord();
        if (read.mismatch != null) {
            run.reportOnce("running everything: " + read.mismatch);
            record(descriptor, Verdict.FULL_RUN);
            return FilterResult.included(read.mismatch);
        }
        if (!descriptor.getChildren().isEmpty()) {
            return FilterResult.included("a container whose children are judged individually");
        }
        String id = descriptor.getUniqueId().toString();
        if (FilterRule.engineRunsEverything(id)) {
            run.countComplementRan();
            record(descriptor, Verdict.ENGINE_RUNS_EVERYTHING);
            return FilterResult.included("its engine runs nothing once one of its tests is left out");
        }
        // Its runner runs it again whatever the record lists.
        if (vintageRunners.runsWhole(descriptor)) {
            run.countComplementRan();
            record(descriptor, Verdict.NOT_ALREADY_RAN);
            return FilterResult.included("its runner runs its class whole");
        }
        if (descriptor.getType() == TestDescriptor.Type.TEST && read.ran.containsKey(id)) {
            if (aTwinHasNotRun(descriptor, read.ran)) {
                run.countComplementRan();
                record(descriptor, Verdict.NOT_ALREADY_RAN);
                return FilterResult.included("the selecting run did not run a test equal to it");
            }
            run.countLeftOut();
            record(descriptor, Verdict.ALREADY_RAN);
            return FilterResult.excluded("the selecting run ran it");
        }
        run.countComplementRan();
        record(descriptor, Verdict.NOT_ALREADY_RAN);
        return FilterResult.included("the selecting run did not run it");
    }

    // Outermost, not innermost: a @Nested class shares static state with its enclosing class.
    // Memoised per class; each sibling still pays a full reasonForTest scan of the recorded ids.
    private boolean anySiblingSelects(TestDescriptor descriptor, Selector.Decision current) {
        TestDescriptor outermost = outermostClass(descriptor);
        if (outermost == null) {
            return false;
        }
        return classSelects.computeIfAbsent(
                outermost.getUniqueId().toString(), key -> subtreeSelects(outermost, current));
    }

    /** The highest ancestor that is still a class, or null when the descriptor is not in one. */
    private TestDescriptor outermostClass(TestDescriptor descriptor) {
        TestDescriptor found = null;
        for (TestDescriptor at = descriptor.getParent().orElse(null);
                at != null;
                at = at.getParent().orElse(null)) {
            if (TestClassIds.scopeOf(at.getUniqueId().toString()) != null) {
                found = at;
            }
        }
        return found;
    }

    /** Whether any test in this subtree is something other than SKIPPED. */
    private boolean subtreeSelects(TestDescriptor at, Selector.Decision current) {
        if (at.isTest()
                && current.reasonForTest(at.getUniqueId().toString())
                        != Selector.Decision.Reason.SKIPPED) {
            return true;
        }
        for (TestDescriptor child : at.getChildren()) {
            if (subtreeSelects(child, current)) {
                return true;
            }
        }
        return false;
    }
}
