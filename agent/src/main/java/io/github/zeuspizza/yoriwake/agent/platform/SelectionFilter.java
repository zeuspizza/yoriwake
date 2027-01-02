package io.github.zeuspizza.yoriwake.agent.platform;

import io.github.zeuspizza.yoriwake.agent.capture.ClassAnnotations;
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.contract.TestClassIds;
import io.github.zeuspizza.yoriwake.agent.engines.PlatformEvents;
import io.github.zeuspizza.yoriwake.agent.host.AttachedLoader;
import io.github.zeuspizza.yoriwake.agent.order.FailFastOrder;
import io.github.zeuspizza.yoriwake.agent.select.AlwaysRun;
import io.github.zeuspizza.yoriwake.agent.select.DependsOn;
import io.github.zeuspizza.yoriwake.agent.select.FilterRule;
import io.github.zeuspizza.yoriwake.agent.select.PathGlob;
import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer;
import io.github.zeuspizza.yoriwake.agent.select.SelectionRun;
import io.github.zeuspizza.yoriwake.agent.select.Selector;
import io.github.zeuspizza.yoriwake.agent.select.Verdict;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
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

    private static final String UNREACHED = "not reachable from the change";

    // Created while a test runs, or under nestedLauncherStrict while another launcher discovers
    // tests, so it serves a launcher that test or that discovery started. What that launcher runs
    // is part of the running test, which the map describes whole: it includes everything and
    // records nothing, like a copy.
    private final boolean nested;

    // The run's inputs, decision, tally and record; null for a nested launcher, which records nothing.
    private final SelectionRun run;

    /** Where the tests left out are listed for GraalVM's native test image, or null when none is made. */
    private final NativeTestIds nativeTestIds;

    /** Whether the record names the tests left out as a report would. Read before any test runs, which may replace the properties. */
    private final boolean namesLeftOut;

    // Under nestedLauncherStrict, where this launcher stands each time the filter applies; null without it.
    private final Supplier<PlatformEvents.Place> place;

    // Under nestedLauncherStrict, what switches yoriwake's listener off, or null. Read as the launcher
    // is made, where the Platform reads it: a test's code may change it later.
    private final String listenerOff;

    /** Each {@code glob \t class} already noted, so a class tag reaching every method notes once. */
    private final java.util.Set<String> notedTags = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Memo for {@link #anySiblingSelects}: outermost class id -> does anything in it select. */
    private final Map<String, Boolean> classSelects = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * What each id was first answered. A host may discover a test more than once in one JVM, as
     * Surefire does to find the classes it runs: a later pass gets the same answer, and the test is
     * recorded and counted once.
     */
    private final Map<String, FilterResult> judged = new java.util.concurrent.ConcurrentHashMap<>();

    /** Which vintage tests their runner runs whatever this filter answers. */
    private final VintageRunners vintageRunners = new VintageRunners();

    /** Which TestNG tests run because another depends on them. */
    private final TestNgTests testNgTests = new TestNgTests();

    /** The tests of the runner {@link #noneOfItsRunnerRuns} last judged, and whether one of them runs. */
    private List<TestDescriptor> judgedRunner;
    private boolean judgedRunnerRuns;

    /** Required by {@link java.util.ServiceLoader}: JUnit instantiates filters with no arguments. */
    public SelectionFilter() {
        this(PlatformEvents.planExecuting() || PlatformEvents.nestedInDiscovery(), PlatformEvents::place);
    }

    SelectionFilter(boolean nested) {
        this(nested, nested ? null : NativeTestIds.ofThisJvm());
    }

    SelectionFilter(boolean nested, NativeTestIds nativeTestIds) {
        this(nested, nativeTestIds, () -> PlatformEvents.Place.OUTER);
    }

    SelectionFilter(boolean nested, Supplier<PlatformEvents.Place> place) {
        this(nested, nested ? null : NativeTestIds.ofThisJvm(), place);
    }

    private SelectionFilter(boolean nested, NativeTestIds nativeTestIds, Supplier<PlatformEvents.Place> place) {
        this.nested = nested;
        boolean strict = !nested && PlatformEvents.nestedLauncherStrict();
        this.place = strict ? place : null;
        this.listenerOff = strict ? ListenerSwitch.here() : null;
        // Not counted as a writer: the writer note says how many records describe this task. Its
        // record hook is installed at construction: a run that discovers no tests never calls
        // apply(), and a refused run that discovered nothing must still record why.
        this.run = nested ? null : new SelectionRun();
        if (run != null && (run.selectionRequested() || run.complementing()) && ListenerSwitch.here() != null) {
            OutcomeJournal.failuresUnheard();
        }
        this.nativeTestIds = nativeTestIds;
        this.namesLeftOut = run != null && LeftOutName.asked();
        if (run != null) {
            run.decisions().writeWith(nativeTestIds);
            if (ATTACHED) {
                Attestation.servedBy(run);
                FailFastOrder.serves(run);
            }
        }
    }

    @Override
    public FilterResult apply(TestDescriptor descriptor) {
        // Read first: a suite's runner is off the tree once it is left out.
        TestDescriptor parent = descriptor.getParent().orElse(null);
        FilterResult answer = answerFor(descriptor);
        // One the build leaves out too counts: a retry's round keeps only what failed, and a suite left
        // with none of it fails for finding no test.
        if (answer.excluded()) {
            RequestFilters.narrowed(PlatformSuites.around(parent));
        }
        // In every discovery pass, since each builds a new tree. The launcher ignores the exclusion
        // of a descriptor with children, so such a test still runs.
        if (answer.excluded() && descriptor.getChildren().isEmpty()) {
            PlatformSuites.removeEmptied(parent, this::isLeftOut);
        }
        return answer;
    }

    /**
     * Whether this filter left {@code descriptor} out. What another filter leaves out, the build's or a
     * library's, is off the tree once each was asked: {@link RequestFilters#launcherDiscoveryFinished}.
     */
    private boolean isLeftOut(TestDescriptor descriptor) {
        FilterResult answer = judged.get(descriptor.getUniqueId().toString());
        return answer != null && answer.excluded();
    }

    private FilterResult answerFor(TestDescriptor descriptor) {
        // A filter that throws aborts discovery for the whole run. A failure here must cost
        // selectivity, never the ability to run tests.
        String id = null;
        try {
            if (!ATTACHED) {
                return FilterResult.included("a copy of the agent in another class loader does not select");
            }
            if (nested) {
                return FilterResult.included("a launcher started by a running test or another's discovery does not select");
            }
            if (place != null) {
                PlatformEvents.Place now = place.get();
                if (now == PlatformEvents.Place.NESTED) {
                    // Built before anything told it nested, so it holds a record it must not write.
                    run.standDown();
                    return FilterResult.included("a launcher started by a running test or another's discovery does not select");
                }
                refuseWithoutListeners(now);
            }
            // The constructor already installed it, but the Platform swallows exceptions there.
            run.installRecordHook();
            id = descriptor.getUniqueId().toString();
            FilterResult earlier = judged.get(id);
            if (earlier != null && (earlier.included() || !judgedThroughChildren(descriptor))
                    && (earlier.included() || !isDependedOn(descriptor))
                    && !nowRunsWithItsClass(descriptor, earlier)) {
                return earlier;
            }
            noteDependsOnTags(descriptor);
            FilterResult answer = decideFor(descriptor);
            judged.put(id, answer);
            return answer;
        } catch (Throwable failure) {
            if (run != null) {
                run.reportOnce("selection failed, so everything runs: " + failure);
            }
            record(descriptor, Verdict.SELECTION_FAILED);
            FilterResult answer = FilterResult.included("selection failed");
            if (id != null) {
                judged.put(id, answer);
            }
            return answer;
        }
    }

    /**
     * Whether a vintage test left out in an earlier discovery now belongs to a class that runs: what
     * a class lists may change between two, and leaving out part of this one can lose the rest.
     */
    private boolean nowRunsWithItsClass(TestDescriptor descriptor, FilterResult earlier) {
        if (earlier.included() || run.complementing()) {
            return false;
        }
        Selector.Decision current = run.decide();
        return vintageRunners.runsWhole(descriptor) && !noneOfItsRunnerRuns(descriptor, current)
                || anyRuns(vintageRunners.twins(descriptor), current);
    }

    /**
     * Excluding a container would drop its tests undecided; a vintage runner goes only once each of
     * its tests is ({@link #leavesOutSuite}). A leaf container (template or dynamic
     * factory) is judged itself, since its children appear only at execution.
     */
    private static boolean judgedThroughChildren(TestDescriptor descriptor) {
        return !descriptor.getChildren().isEmpty() && !descriptor.isTest();
    }

    /**
     * Under nestedLauncherStrict, refuses a run that would leave tests out while a listener that tells
     * a nested launcher apart is missing: such a launcher would build a filter like this one.
     */
    private void refuseWithoutListeners(PlatformEvents.Place now) {
        String missing = listenerOff != null
                ? "yoriwake's JUnit Platform listener is switched off (" + listenerOff + ")"
                : now == PlatformEvents.Place.UNKNOWN
                        ? "the JUnit Platform loaded no discovery listener of yoriwake's (it does from 1.8 on)"
                        : null;
        if (missing != null && (run.selectionRequested() || run.complementing()) && run.daemonRefusal() == null) {
            run.refuse(AgentContract.LISTENERS_DEACTIVATED_KIND, missing
                    + ", so a launcher a test starts cannot be told from the one that runs the task's tests");
        }
    }

    /**
     * Whether a {@code yoriwake-depends-on:} tag of the test, or of a container it runs under, matches
     * a changed path. A tag that cannot be evaluated selects the test: it only ever adds, so doubt runs
     * it.
     */
    private boolean declaresChangedPath(TestDescriptor descriptor) {
        for (TestDescriptor at = descriptor; at != null; at = at.getParent().orElse(null)) {
            Set<String> tags = tagsOf(at);
            if (tags == null || anyMatchesAChangedPath(tags)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The tags {@code descriptor} has, or null when they cannot be read. The suite engine gives a
     * {@code @Suite} none, so its class file is asked.
     */
    private static Set<String> tagsOf(TestDescriptor descriptor) {
        Set<String> tags = new LinkedHashSet<>();
        for (TestTag tag : descriptor.getTags()) {
            tags.add(tag.getName());
        }
        if (PlatformSuites.isSuite(descriptor.getUniqueId())) {
            Set<String> onTheClass = ClassAnnotations.JVM.tagsOf(suiteClassOf(descriptor));
            if (onTheClass == null) {
                return null;
            }
            tags.addAll(onTheClass);
        }
        return tags;
    }

    /** The class of a {@code @Suite}: the suite engine writes its binary name in the id. */
    private static String suiteClassOf(TestDescriptor suite) {
        return suite.getUniqueId().getLastSegment().getValue();
    }

    private boolean anyMatchesAChangedPath(Set<String> tags) {
        for (String tag : tags) {
            String glob = DependsOn.globOf(tag);
            if (glob == null) {
                continue;
            }
            Attestation.askedForAPath();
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

    /**
     * Whether a build-declared {@code dependsOn} entry scoped to tests selects this one, by its name or
     * by that of a container it runs under.
     */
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
        String inherited = QueryAnswer.inheritedNameOf(id);
        if (inherited != null) {
            names.add(inherited);
        }
        names.addAll(containerNamesOf(descriptor));
        for (Class<?> suite : vintageRunners.suitesHeldBy(descriptor)) {
            names.add(suite.getName());
            names.add(suite.getName().replace('$', '.'));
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
            Set<String> tags = tagsOf(descriptor);
            if (tags == null) {
                return;
            }
            for (String tag : tags) {
                String glob = DependsOn.globOf(tag);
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
        return isPinnedByName(descriptor) | isPinnedByAnnotation(descriptor) | isPinnedByAContainer(descriptor);
    }

    /**
     * Whether a pin names a JUnit 3 suite the test's vintage runner holds. As a member of a {@code Suite}
     * such a class is in no test's id or source, which show only the name its {@code TestSuite} was
     * given, often that of the one class in it. Which of the runner's tests are its own cannot be told,
     * so the pin holds for all of them.
     */
    private boolean isPinnedByAHeldSuite(TestDescriptor descriptor) {
        AlwaysRun alwaysRun = run.alwaysRun();
        boolean pinned = false;
        for (Class<?> suite : vintageRunners.suitesHeldBy(descriptor)) {
            String name = suite.getName();
            // Every entry is asked, so each that matches counts as matched.
            pinned |= alwaysRun.matches(name) | alwaysRun.matches(name.replace('$', '.'))
                    | (alwaysRun.hasAnnotations() && alwaysRun.matchesClass(name, ClassAnnotations.JVM::of));
        }
        return pinned;
    }

    /**
     * Whether a container the test runs under is pinned, by tag or by name, or a JUnit 3 suite its
     * runner holds: a pin on one holds for every test in it, and the test's own tags and name need not
     * say so, as under a {@code @Suite}. One that cannot be evaluated pins the test: it only ever adds,
     * so doubt runs it.
     */
    private boolean isPinnedByAContainer(TestDescriptor descriptor) {
        try {
            AlwaysRun alwaysRun = run.alwaysRun();
            // Every container is asked, not only until one is pinned, so each entry that matches counts.
            boolean pinned = false;
            for (TestDescriptor at = descriptor.getParent().orElse(null); at != null; at = at.getParent().orElse(null)) {
                Set<String> tags = tagsOf(at);
                if (tags == null) {
                    alwaysRun.countUnreadable(suiteClassOf(at));
                    pinned = true;
                } else {
                    pinned |= tags.contains(AlwaysRun.TAG);
                }
            }
            for (String name : containerNamesOf(descriptor)) {
                pinned |= alwaysRun.matches(name);
            }
            pinned |= isPinnedByAHeldSuite(descriptor);
            return pinned;
        } catch (Throwable unreadable) {
            return true;
        }
    }

    /** The names of the classes the containers above {@code descriptor} are, each as a pattern may write it. */
    private static Set<String> containerNamesOf(TestDescriptor descriptor) {
        Set<String> names = new LinkedHashSet<>();
        for (TestDescriptor at = descriptor.getParent().orElse(null); at != null; at = at.getParent().orElse(null)) {
            String name = sourcedNameOf(at);
            if (name != null) {
                names.add(name);
                names.add(name.replace('$', '.'));
            }
        }
        return names;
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
            pinned |= alwaysRun.matches(QueryAnswer.inheritedNameOf(id));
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

    /** Null when it cannot be read, which leaves the test without a name and never changes what runs. */
    private static String[] leftOutNameOf(TestDescriptor descriptor) {
        try {
            return LeftOutName.of(descriptor);
        } catch (Throwable unreadable) {
            return null;
        }
    }

    private void nameLeftOut(String id, String[] names) {
        if (names != null) {
            run.decisions().nameLeftOut(id, names);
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
        if (namesLeftOut && selected.excluded() && !judgedThroughChildren(descriptor)) {
            nameLeftOut(descriptor.getUniqueId().toString(), leftOutNameOf(descriptor));
        }
        // An engine is no test: JUnit asks about one that found none. Nor is a node with children left
        // out by this answer: JUnit asks about each of them, and the build's filters may keep it for them.
        if (selected.excluded() && !run.leftOutOfTheBuild() && descriptor.getChildren().isEmpty()
                && !descriptor.isRoot() && RequestFilters.keep(descriptor)) {
            run.noteLeftOutOfTheBuild();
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
        if (run.classGranularity()) {
            settleItsClass(descriptor);
        }
        if (judgedThroughChildren(descriptor)) {
            if (leavesOutSuite(descriptor)) {
                return FilterResult.excluded(UNREACHED);
            }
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
        Verdict verdict = verdictOn(descriptor, current);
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
        if (!verdict.included() && isDependedOn(descriptor)) {
            run.countDependedOn();
            record(descriptor, Verdict.DEPENDED_ON);
            return FilterResult.included("a TestNG test that runs depends on it");
        }
        run.count(FilterRule.reasonOf(current, id, descriptor.isTest(), verdict));

        if (current.isFullRun()) {
            run.reportFullRun(current);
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
            return FilterResult.excluded(UNREACHED);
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
                    || vintageRunners.runsAnyway(test) || verdictOn(test, current).included()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a test of the Platform's TestNG engine must run though nothing selects it, because one that
     * runs depends on it.
     */
    private boolean isDependedOn(TestDescriptor descriptor) {
        boolean dependedOn = testNgTests.needed(
                descriptor, run.complementing() ? this::complementRuns : this::runsItself);
        if (dependedOn && testNgTests.unknown()) {
            run.reportOnce("what TestNG's tests depend on could not be read, so all of them run");
        }
        return dependedOn;
    }

    /** Whether a selecting run runs {@code test} whatever depends on it. */
    private boolean runsItself(TestDescriptor test) {
        FilterResult earlier = judged.get(test.getUniqueId().toString());
        if (earlier != null && earlier.included()) {
            return true;
        }
        Selector.Decision current = run.decide();
        return anyRuns(Collections.singletonList(test), current)
                || run.classGranularity() && anySiblingSelects(test, current);
    }

    /** Whether a complement run has {@code test} to run: its record does not list it, or it is no single test. */
    private boolean complementRuns(TestDescriptor test) {
        String id = test.getUniqueId().toString();
        return test.getType() != TestDescriptor.Type.TEST
                || !run.complementRecord().ran.containsKey(id) || run.failedEarlier(id);
    }

    /** The selector's, but for a test that failed in an earlier test JVM of this run: a retry runs that again. */
    private Verdict verdictOn(TestDescriptor test, Selector.Decision current) {
        String id = test.getUniqueId().toString();
        Verdict verdict = FilterRule.verdictFor(run.inputs(), current, id, test.isTest());
        return !verdict.included() && run.failedEarlier(id) ? Verdict.NOT_KNOWN_TO_PASS : verdict;
    }

    /**
     * Leaves out the class of a JUnit 3 suite, with every test in it, when none is to run. Vintage
     * drops none of them one at a time, and ignores an excluded container that has children, but
     * does let its runner be removed. Each test is recorded and counted here, since none is visited
     * afterwards. An observing run leaves the tree alone, and the tests find their answers.
     */
    private boolean leavesOutSuite(TestDescriptor runner) {
        List<TestDescriptor> tests = vintageRunners.underSuiteRunner(runner);
        if (tests.isEmpty()) {
            return false;
        }
        Selector.Decision current = run.decide();
        List<Verdict> verdicts = new ArrayList<>();
        for (TestDescriptor test : tests) {
            Verdict verdict = verdictOn(test, current);
            if (verdict.included() || declaredSelects(test) || declaresChangedPath(test) || isPinned(test)
                    || vintageRunners.mayHideAnAbort(test)) {
                return false;
            }
            verdicts.add(verdict);
        }
        // Asked before the runner leaves the tree: a test off it has lost the tags the class above gave it.
        // A library's filter is not: asked here, one that shares tests out by a count would lose its place.
        boolean theBuildRunsOne = tests.stream()
                .anyMatch(test -> RequestFilters.keep(test) || vintageRunners.runsExcluded(test));
        List<TestDescriptor> forTheImage = Collections.emptyList();
        if (nativeTestIds != null && !run.observing()) {
            forTheImage = VintageRunners.runWithoutSelection(runner, tests);
        }
        // On the tree too: its class is above it.
        List<String[]> names = new ArrayList<>();
        if (namesLeftOut && !run.observing()) {
            for (TestDescriptor test : tests) {
                names.add(leftOutNameOf(test));
            }
        }
        // Before any row: a suite that cannot be removed runs, and its tests are judged one by one.
        if (!run.observing() && !removed(runner)) {
            return false;
        }
        FilterResult answer = run.observing()
                ? FilterResult.included("the run observes selection") : FilterResult.excluded(UNREACHED);
        for (int index = 0; index < tests.size(); index++) {
            if (judged.putIfAbsent(tests.get(index).getUniqueId().toString(), answer) == null) {
                // The one reason a test is left out for; optimistic mode only words its row.
                run.count(Selector.Decision.Reason.SKIPPED);
                record(tests.get(index), verdicts.get(index));
                if (!names.isEmpty()) {
                    nameLeftOut(tests.get(index).getUniqueId().toString(), names.get(index));
                }
            }
        }
        if (theBuildRunsOne && !run.observing()) {
            run.noteLeftOutOfTheBuild();
        }
        if (nativeTestIds != null) {
            nativeTestIds.leaveOut(forTheImage);
        }
        return true;
    }

    private static boolean removed(TestDescriptor runner) {
        try {
            runner.removeFromHierarchy();
        } catch (Throwable unremovable) {
            // Its place in the tree tells. Vintage may have taken it off already, for the native image's list.
        }
        return !runner.getParent().isPresent();
    }

    /** Whether the selecting run left out a test vintage cannot tell from this one. */
    private boolean aTwinHasNotRun(TestDescriptor descriptor, Map<String, ?> ran) {
        for (TestDescriptor twin : vintageRunners.twins(descriptor)) {
            String id = twin.getUniqueId().toString();
            if (!ran.containsKey(id) || run.failedEarlier(id)) {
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
        // JUnit 5.14.5 and 6.2 start the type of a nested class declared in a supertype with fq-.
        String type = segments.get(segments.size() - 1).getType().replaceFirst("^fq-", "");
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
        if (descriptor.getType() == TestDescriptor.Type.TEST && read.ran.containsKey(id) && !run.failedEarlier(id)) {
            if (aTwinHasNotRun(descriptor, read.ran)) {
                run.countComplementRan();
                record(descriptor, Verdict.NOT_ALREADY_RAN);
                return FilterResult.included("the selecting run did not run a test equal to it");
            }
            if (isDependedOn(descriptor)) {
                run.countComplementRan();
                record(descriptor, Verdict.DEPENDED_ON);
                return FilterResult.included("a TestNG test that runs depends on it");
            }
            run.countLeftOut();
            record(descriptor, Verdict.ALREADY_RAN);
            return FilterResult.excluded("the selecting run ran it");
        }
        run.countComplementRan();
        record(descriptor, Verdict.NOT_ALREADY_RAN);
        return FilterResult.included("the selecting run did not run it");
    }

    /**
     * Answers {@link #anySiblingSelects} for the class while the tree holds all of it: a retry's filter
     * keeps only the failed test, and JUnit removes each other one as it is visited. From the class
     * itself on, which JUnit visits first: another filter may drop a test before this one is asked.
     */
    private void settleItsClass(TestDescriptor descriptor) {
        try {
            anySiblingSelects(descriptor, run.decide());
        } catch (Throwable undecided) {
            // The first test that needs the decision reports it; a pinned one runs without.
        }
    }

    // Outermost, not innermost: a @Nested class shares static state with its enclosing class.
    // Memoised per class, so every test gets the answer the whole class gave; each sibling still pays
    // a full reasonForTest scan of the recorded ids.
    private boolean anySiblingSelects(TestDescriptor descriptor, Selector.Decision current) {
        TestDescriptor outermost = outermostClass(descriptor);
        if (outermost == null) {
            return false;
        }
        return classSelects.computeIfAbsent(
                outermost.getUniqueId().toString(), key -> subtreeSelects(outermost, current));
    }

    /** The highest class the descriptor is or lies in, or null when there is none. */
    private TestDescriptor outermostClass(TestDescriptor descriptor) {
        TestDescriptor found = null;
        for (TestDescriptor at = descriptor; at != null; at = at.getParent().orElse(null)) {
            if (TestClassIds.scopeOf(at.getUniqueId().toString()) != null) {
                found = at;
            }
        }
        return found;
    }

    /**
     * Whether anything in this subtree is other than SKIPPED: a test, or a leaf container such as a
     * parameterized test or a test factory, whose tests appear only at execution.
     */
    private boolean subtreeSelects(TestDescriptor at, Selector.Decision current) {
        if ((at.isTest() || at.getChildren().isEmpty())
                && FilterRule.reasonOf(current, at.getUniqueId().toString(), at.isTest())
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
