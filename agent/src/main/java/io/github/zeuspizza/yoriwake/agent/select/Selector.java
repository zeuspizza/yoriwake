package io.github.zeuspizza.yoriwake.agent.select;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.contract.TestClassIds;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Decides which tests a change can reach. Every rule that forces a full run is evaluated before
 * any rule that narrows, except one case of startup coverage: a change to startup coverage the
 * touches date forces only once the narrowing rules have selected every known test. Plain Java
 * with no dependencies, because it runs in the host's test JVM.
 */
public final class Selector {

    private Selector() {}

    /** What the selector decided, and why. */
    public static final class Decision {
        private final Set<String> selectedTestIds;
        private final String fullRunReason;
        private final FullRunKind fullRunKind;
        private final Set<String> knownTestIds;
        private final Set<String> runTimeReporters;
        private Set<String> notKnownToPass = Collections.emptySet();
        private Set<String> sharedJvmOnly = Collections.emptySet();
        private Map<String, AbsenceCheck> uncovered = Collections.emptyMap();
        private volatile Rules rules;
        private volatile Decision safe;
        private volatile FailFastRank failFastRank;

        private Decision(Set<String> selectedTestIds, String fullRunReason, FullRunKind fullRunKind,
                Set<String> knownTestIds) {
            this.selectedTestIds = selectedTestIds;
            this.fullRunReason = fullRunReason;
            this.fullRunKind = fullRunKind;
            this.knownTestIds = knownTestIds;
            this.runTimeReporters = runTimeReporters(knownTestIds);
        }

        /**
         * The runners the map recorded reporting a test at run time, as vintage names one. Vintage
         * files such a test under the suite its runner lists for the test's own class when there is
         * one, which need not hold the listed test that reports it, so the whole runner counts.
         */
        private static Set<String> runTimeReporters(Set<String> knownTestIds) {
            Set<String> reporters = new HashSet<>();
            for (String id : knownTestIds) {
                int dynamic = id.indexOf("/[dynamic:");
                if (dynamic > 0) {
                    int runner = id.indexOf("/[runner:");
                    int runnerEnd = runner < 0 ? -1 : id.indexOf("]/[", runner);
                    reporters.add(runnerEnd >= 0 && runnerEnd < dynamic
                            ? id.substring(0, runnerEnd + 1)
                            : id.substring(0, dynamic));
                }
            }
            return reporters;
        }

        /**
         * Whether this id, or a container above it, is one the map recorded reporting a test at run
         * time. No descriptor carries such a test at discovery, so only keeping its container's
         * listed tests runs it, even one the map has never seen.
         */
        public boolean reportsAtRunTime(String id) {
            if (runTimeReporters.isEmpty()) {
                return false;
            }
            if (runTimeReporters.contains(id)) {
                return true;
            }
            for (int end = id.indexOf("]/["); end >= 0; end = id.indexOf("]/[", end + 1)) {
                if (runTimeReporters.contains(id.substring(0, end + 1))) {
                    return true;
                }
            }
            return false;
        }

        static Decision fullRun(String reason, FullRunKind kind, Set<String> knownTestIds) {
            return new Decision(null, reason, kind, knownTestIds);
        }

        /** Runs everything for changed classes the map has no coverage for, each with the check that refused it. */
        static Decision uncovered(TreeMap<String, AbsenceCheck> classes, Set<String> knownTestIds) {
            StringBuilder named = new StringBuilder();
            for (Map.Entry<String, AbsenceCheck> entry : classes.entrySet()) {
                named.append(named.length() == 0 ? "" : ", ")
                        .append(entry.getKey()).append(" (").append(entry.getValue().phrase()).append(')');
            }
            Decision decision = fullRun(
                    "the map has no coverage for " + named + "; uncovered and unrecorded are indistinguishable",
                    FullRunKind.NO_COVERAGE_FOR_CHANGED, knownTestIds);
            decision.uncovered = Collections.unmodifiableMap(classes);
            return decision;
        }

        static Decision selecting(Set<String> ids, Set<String> knownTestIds, Set<String> notKnownToPass,
                Set<String> sharedJvmOnly) {
            Decision decision = new Decision(Collections.unmodifiableSet(ids), null, null, knownTestIds);
            decision.notKnownToPass = Collections.unmodifiableSet(notKnownToPass);
            decision.sharedJvmOnly = Collections.unmodifiableSet(sharedJvmOnly);
            return decision;
        }

        /** True when nothing may be skipped. Distinct from "every test happened to be selected". */
        public boolean isFullRun() {
            return fullRunReason != null;
        }

        /** Never null when {@link #isFullRun()}. */
        public String fullRunReason() {
            return fullRunReason;
        }

        /** {@link #fullRunReason()} as a token, so tools need not parse prose. */
        public FullRunKind fullRunKind() {
            return fullRunKind;
        }

        /**
         * The changed classes behind {@link FullRunKind#NO_COVERAGE_FOR_CHANGED}, sorted, each with the
         * first check that kept it from being left out; empty for any other decision.
         */
        public Map<String, AbsenceCheck> uncovered() {
            return uncovered;
        }

        public int knownTests() {
            return knownTestIds.size();
        }

        /** Every rule behind each test, for the decision record; null unless the test JVM computed it. */
        public Rules rules() {
            return rules;
        }

        void attach(Rules computed) {
            this.rules = computed;
        }

        /**
         * What {@link Strictness#SAFE} decides for the same run, when this decision loosened a rule
         * and narrowed; null otherwise. A test it runs and this one leaves out is {@link
         * Verdict#LOOSENED}.
         */
        public Decision safe() {
            return safe;
        }

        /** Where each test stands in {@code failFastOrder}; null unless the test JVM was asked for it and narrows. */
        public FailFastRank failFastRank() {
            return failFastRank;
        }

        void attach(FailFastRank computed) {
            this.failFastRank = computed;
        }

        void attachSafe(Decision decided) {
            this.safe = decided;
        }

        /** Why nothing may be skipped, as one of a closed set; each value has a different remedy. */
        public enum FullRunKind {
            /** There is no usable map: absent, unreadable, or written by another schema version. */
            MAP_UNUSABLE("map-unusable"),

            /** The daemon side already refused; its own cause is {@code refusalKind} in explain.json. */
            DAEMON_REFUSED("daemon-refused"),

            /** Changed paths no compiled class can be derived from: resources, scripts, generated input. */
            UNMAPPABLE_PATHS("unmappable-paths"),

            /** The change set is empty, which cannot be told apart from not having one. */
            EMPTY_CHANGE_SET("empty-change-set"),

            /** The change touches coverage recorded before any test owned it. */
            STARTUP_COVERAGE("startup-coverage"),

            /**
             * The map has no coverage for a changed class and no capturing JVM's first touches date
             * it; uncovered and unrecorded look the same.
             */
            NO_COVERAGE_FOR_CHANGED("no-coverage-for-changed"),

            /** A class's compiled bytes changed with no source change, and no test recorded it. */
            NO_COVERAGE_FOR_CHANGED_BYTES("no-coverage-for-changed-bytes"),

            /** The test JVM is newer than the agent's ASM reads, so what its tests read is unseen. */
            TEST_JVM_UNSUPPORTED(AgentContract.TEST_JVM_UNSUPPORTED_KIND);

            private final String token;

            FullRunKind(String token) {
                this.token = token;
            }

            /** The stable spelling, for anything that writes or reads this without a JVM. */
            public String token() {
                return token;
            }
        }

        /** Why a test runs, so a report can say which rule is doing the work. */
        public enum Reason {
            /** Nothing may be skipped; see {@link Decision#fullRunReason()}. */
            FULL_RUN("full-run"),
            /** The test's recorded coverage intersects the change, or its own test class changed. */
            REACHES_CHANGE("reaches-change"),
            /**
             * The test ran at or after its JVM first loaded a changed class or read its file, a moved
             * classpath file or an ignored path, reached a bumped module's jar (or missed a name in
             * it), or first saw the lines of a class that changed in line information only, so it
             * may depend on what that JVM did with it once without recording anything.
             */
            SHARES_JVM_WITH_CHANGE("shares-jvm-with-change"),
            /** The map does not record this test as having passed. */
            NOT_KNOWN_TO_PASS("not-known-to-pass"),
            /** The map has never seen this test, so no change could intersect it. */
            NOT_IN_MAP("not-in-map"),
            /** Nothing selected it. */
            SKIPPED("skipped");

            private final String token;

            Reason(String token) {
                this.token = token;
            }

            /** The spelling in the console tally; {@code decisions.tsv} rows carry a {@link Verdict}. */
            public String token() {
                return token;
            }
        }

        /** Which rule decided this test, in the order {@link #includes} applies them. */
        public Reason reasonFor(String testId) {
            if (isFullRun()) {
                return Reason.FULL_RUN;
            }
            if (!knownToMapAtClassGranularity(testId)) {
                return Reason.NOT_IN_MAP;
            }
            if (!selectedTestIds.contains(testId)) {
                return Reason.SKIPPED;
            }
            return reasonForSelected(testId);
        }

        private Reason reasonForSelected(String testId) {
            if (notKnownToPass.contains(testId)) {
                return Reason.NOT_KNOWN_TO_PASS;
            }
            return sharedJvmOnly.contains(testId) ? Reason.SHARES_JVM_WITH_CHANGE : Reason.REACHES_CHANGE;
        }

        /**
         * The decision for a descriptor that reports itself as a test, which is not always one.
         *
         * <p>Spock reports a data-driven feature as a test, but its own record holds only framework
         * machinery while its iterations hold the coverage. So SKIPPED falls back to the subtree;
         * this can only include.
         */
        public Reason reasonForTest(String testId) {
            Reason exact = reasonFor(testId);
            if (exact != Reason.SKIPPED) {
                return exact;
            }
            // Exact, not an approximation: without recorded children the subtree answer is SKIPPED
            // too, and this keeps two linear scans per descriptor off the discovery path.
            if (!hasRecordedChildren(knownTestIds, testId)) {
                return exact;
            }
            return subtreeReason(testId);
        }

        /** Which rule decided a leaf container. */
        public Reason subtreeReason(String containerId) {
            if (isFullRun()) {
                return Reason.FULL_RUN;
            }
            String prefix = containerId + "/";
            boolean knownToMap = false;
            for (String known : knownTestIds) {
                if (known.equals(containerId) || known.startsWith(prefix)) {
                    knownToMap = true;
                    break;
                }
            }
            if (!knownToMap) {
                return Reason.NOT_IN_MAP;
            }
            Reason found = Reason.SKIPPED;
            for (String selected : selectedTestIds) {
                if (selected.equals(containerId) || selected.startsWith(prefix)) {
                    Reason reason = reasonForSelected(selected);
                    if (reason == Reason.REACHES_CHANGE) {
                        return reason;
                    }
                    if (found != Reason.SHARES_JVM_WITH_CHANGE) {
                        found = reason;
                    }
                }
            }
            return found;
        }

        /** Whether this test runs; delegates so it cannot drift from the rule the filter applies. */
        public boolean includes(String testId) {
            return reasonForTest(testId) != Reason.SKIPPED;
        }

        /** Capture records parameterised tests per invocation while discovery yields the template. */
        private boolean knownToMapAtClassGranularity(String testId) {
            if (knownTestIds.contains(testId)) {
                return true;
            }
            // Only a template counts as known through its children. Matching any test in the same
            // class would read a newly added method as known, and it would never run.
            return hasRecordedChildren(knownTestIds, testId);
        }

        /** How many tests the selection names. Absent tests are added by {@link #includes}. */
        public int selectedCount() {
            return isFullRun() ? knownTestIds.size() : selectedTestIds.size();
        }
    }

    /**
     * Decides what to run.
     *
     * @param map the decoded coverage map, or an unusable result
     * @param change what the daemon established about the change
     * @param discoveredTestIds every test that exists in this run
     */
    public static Decision decide(
            MapReader.Result map, ChangeSet change, Collection<String> discoveredTestIds) {
        return decide(map, change, discoveredTestIds, Strictness.SAFE);
    }

    /**
     * Decides what to run, leaving out the windows {@code strictness} loosens. Every other rule,
     * every full run and every refusal decide as under {@link Strictness#SAFE}, and a change only a
     * loosened window could select from (startup coverage, a changed class only its first touches
     * date) runs every test instead.
     */
    public static Decision decide(MapReader.Result map, ChangeSet change, Collection<String> discoveredTestIds,
            Strictness strictness) {
        Set<Rule> loosened = strictness.loosened();
        Collection<String> linesOnly = linesOnlyOf(map, change);
        Collection<String> changedClassPrefixes = changedWithUnjudgedLines(map, change);
        Collection<String> unmappablePaths = change.unmappablePaths();
        Collection<String> ownTestClasses = change.ownTestClasses();
        boolean changeWasFullyAccountedFor = change.accountedFor();
        String daemonRefusal = change.daemonRefusal();

        if (!map.isUsable()) {
            // No map to name tests from; every discovered test is unknown and runs anyway.
            return Decision.fullRun(map.unusableReason(), Decision.FullRunKind.MAP_UNUSABLE,
                    Collections.<String>emptySet());
        }
        map = withoutUnchangedMetadataReads(map, change, changedClassPrefixes);
        // As recorded, for a touch that stands in for a full run: there it must name the class exactly.
        MapReader.Result exact = map;
        map = asChanged(map, change, changedClassPrefixes);

        List<MapReader.Entry> tests = new ArrayList<>();
        List<MapReader.Entry> classScoped = new ArrayList<>();
        List<MapReader.Entry> global = new ArrayList<>();
        for (MapReader.Entry entry : map.entries()) {
            if (AgentContract.UNATTRIBUTED_RECORD_ID.equals(entry.testId())) {
                global.add(entry);
            } else if (entry.testId().startsWith(AgentContract.CLASS_SCOPED_RECORD_PREFIX)) {
                classScoped.add(entry);
            } else {
                tests.add(entry);
            }
        }

        Set<String> knownTestIds = new HashSet<>();
        for (MapReader.Entry test : tests) {
            knownTestIds.add(test.testId());
        }

        if (daemonRefusal != null) {
            return Decision.fullRun(daemonRefusal, Decision.FullRunKind.DAEMON_REFUSED, knownTestIds);
        }

        // The daemon could not judge this JVM (no launcher it could read), so the JVM judges itself.
        String reason = change.testJvmUnsupported();
        if (reason != null) {
            return Decision.fullRun(reason, Decision.FullRunKind.TEST_JVM_UNSUPPORTED, knownTestIds);
        }

        if (!unmappablePaths.isEmpty()) {
            // Coverage says nothing about build scripts, resources or generated sources, so
            // nothing can be ruled out.
            return Decision.fullRun(
                    "changed paths the coverage map cannot see: " + join(unmappablePaths),
                    Decision.FullRunKind.UNMAPPABLE_PATHS, knownTestIds);
        }

        if (changedClassPrefixes.isEmpty() && !changeWasFullyAccountedFor) {
            // The default base is HEAD, so committing and then testing yields an empty diff; that
            // is absence of information, not proof that nothing needs to run.
            return Decision.fullRun(
                    "the change set is empty, which cannot be told apart from not having one;"
                            + " pass " + (change.baseFlag() == null ? "-Pyoriwake.base" : change.baseFlag())
                            + "=<ref> to select against a specific base",
                    Decision.FullRunKind.EMPTY_CHANGE_SET, knownTestIds);
        }

        // Never merged into the change set, which also anchors isNestedUnder.
        Set<String> changedBytes = bytesOnly(change.changedBytes(), changedClassPrefixes);

        // Startup work is a first touch of each JVM that ran it, so every test of those JVMs runs.
        // The force stays where they cannot stand in: a class no JVM's touches name, a loosened
        // window, or a selection of every test, which would run the whole suite without recording.
        boolean startupTouched = touchesStartup(global, changedClassPrefixes, changedBytes);
        if (startupTouched) {
            String undated = undatedStartup(exact, global, changedClassPrefixes, changedBytes, knownTestIds,
                    change.exemptTestClasses());
            if (undated != null) {
                return Decision.fullRun(
                        "the change touches startup coverage of " + undated
                                + ", which no JVM's first touches name",
                        Decision.FullRunKind.STARTUP_COVERAGE, knownTestIds);
            }
            if (!loosened.isEmpty()) {
                return Decision.fullRun(
                        "the change touches startup coverage, which only the shared-JVM windows this"
                                + " mode drops would select from",
                        Decision.FullRunKind.STARTUP_COVERAGE, knownTestIds);
            }
        }

        // A changed class the map has never seen forces: "uncovered" looks the same as "never
        // loaded", "outside the scope" or "from another module". A first touch tells them apart, and
        // refusingAbsence() may narrow the rest. Optimistic mode drops the window a first touch opens.
        boolean datesByTouch = !loosened.contains(Rule.SHARES_JVM_CHANGED_CLASS);
        TreeMap<String, AbsenceCheck> unknown = new TreeMap<>();
        for (String prefix : changedClassPrefixes) {
            if (knownToMap(map.entries(), prefix, changedClassPrefixes)) {
                continue;
            }
            if (ownTestClasses.contains(prefix)) {
                // Discovery runs it whether the map knows it or not.
                continue;
            }
            if (datesByTouch && datedByTouch(exact, tests, prefix, changedClassPrefixes, change.exemptTestClasses())) {
                // Its shared-JVM window selects every test that ran from its first touch on.
                continue;
            }
            AbsenceCheck refusing = refusingAbsence(map, prefix, change, changedClassPrefixes);
            if (refusing == null) {
                continue;
            }
            unknown.put(prefix, refusing);
        }
        if (!unknown.isEmpty()) {
            return Decision.uncovered(unknown, knownTestIds);
        }

        // No absence rule here: bytes that changed where no test looked are as unknown as a
        // changed class the map never saw. An own test class is the exception, as above: its
        // tests are known, and a constant it copied moves its bytes with no source change.
        List<String> unrecorded = new ArrayList<>();
        for (String name : changedBytes) {
            if (!recordedByAny(map.entries(), name) && !ownTestClasses.contains(name)) {
                if (!onlyMetadataRead(map, name, change)) {
                    unrecorded.add(name);
                }
            }
        }
        if (!unrecorded.isEmpty()) {
            return Decision.fullRun(
                    "no test recorded " + join(unrecorded) + ", whose compiled bytes changed with"
                            + " no source change behind them",
                    Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED_BYTES, knownTestIds);
        }

        Set<String> selected = alwaysRun(tests, discoveredTestIds);

        for (MapReader.Entry test : tests) {
            if (intersects(test, changedClassPrefixes) || recordsAny(test, changedBytes)) {
                selected.add(test.testId());
            }
        }

        // Setup coverage belongs to its classes: running any test in a class re-executes that
        // class's @BeforeAll and @AfterAll, so selecting those tests is enough.
        for (MapReader.Entry entry : classScoped) {
            if (!intersects(entry, changedClassPrefixes) && !recordsAny(entry, changedBytes)) {
                continue;
            }
            for (String scope : classScopesOf(entry)) {
                for (MapReader.Entry test : tests) {
                    if (test.testId().startsWith(scope)) {
                        selected.add(test.testId());
                    }
                }
            }
        }

        // Not left to the class's coverage of itself, which JaCoCo records none of for a class it
        // could not instrument.
        for (MapReader.Entry test : tests) {
            if (ofChangedOwnClass(test.testId(), ownTestClasses, changedClassPrefixes)
                    || ofChangedOwnClass(test.testId(), ownTestClasses, changedBytes)) {
                selected.add(test.testId());
            }
        }

        Set<String> sharedJvmOnly = new HashSet<>();
        if (!changedClassPrefixes.isEmpty() || !changedBytes.isEmpty()) {
            Set<String> exempt = exemptKnownToMap(change.exemptTestClasses(), changedClassPrefixes, knownTestIds);
            for (String id : ranAfterFirstTouch(map, tests, changedClassPrefixes, changedBytes, exempt, loosened)) {
                if (selected.add(id)) {
                    sharedJvmOnly.add(id);
                }
            }
        }
        if (!change.movedFiles().isEmpty()) {
            List<MapReader.FirstTouch> opening = new ArrayList<>();
            Map<String, Integer> opens = movedFileWindows(map, tests, change.movedFiles(), opening);
            Set<String> owners = teardownOwners(map, tests, opening);
            for (MapReader.Entry test : tests) {
                if ((ranInWindow(map, test, opens) || owners.contains(test.testId())) && selected.add(test.testId())) {
                    sharedJvmOnly.add(test.testId());
                }
            }
        }
        if (!change.ignoredPaths().isEmpty()) {
            List<MapReader.FirstTouch> opening = new ArrayList<>();
            Map<String, Integer> opens = ignoredPathWindows(map, change.ignoredPaths(), opening);
            Set<String> owners = teardownOwners(map, tests, opening);
            for (MapReader.Entry test : tests) {
                if ((ranInOpenedWindow(map, test, opens) || owners.contains(test.testId())) && selected.add(test.testId())) {
                    sharedJvmOnly.add(test.testId());
                }
            }
        }
        if (!change.changedJars().isEmpty() || !change.missDirectories().isEmpty()) {
            List<MapReader.FirstTouch> opening = new ArrayList<>();
            Map<String, Integer> opens = changedJarWindows(map, tests, change.changedJars(), change.missDirectories(), opening);
            Set<String> owners = teardownOwners(map, tests, opening);
            for (MapReader.Entry test : tests) {
                if ((ranInWindow(map, test, opens) || owners.contains(test.testId())) && selected.add(test.testId())) {
                    sharedJvmOnly.add(test.testId());
                }
            }
        }
        if (!linesOnly.isEmpty()) {
            for (String id : linesObserved(map, tests, linesOnly, change, knownTestIds, loosened)) {
                if (selected.add(id)) {
                    sharedJvmOnly.add(id);
                }
            }
        }
        Set<String> startupExempt = Collections.emptySet();
        if (startupTouched) {
            startupExempt = exemptKnownToMap(change.exemptTestClasses(), changedClassPrefixes, knownTestIds);
            Set<String> jvms = new HashSet<>();
            for (Set<String> byRule : startupJvms(map, global, changedClassPrefixes, changedBytes, startupExempt)
                    .values()) {
                jvms.addAll(byRule);
            }
            for (MapReader.Entry test : tests) {
                if (ranInAny(map, test, jvms) && selected.add(test.testId())) {
                    sharedJvmOnly.add(test.testId());
                }
            }
        }

        if (startupTouched && selected.containsAll(knownTestIds)) {
            String late = startupNotAtStart(map, tests, global, changedClassPrefixes, changedBytes, startupExempt);
            return Decision.fullRun(late == null
                            ? "the change touches startup coverage that every test depends on"
                            : "the change touches startup coverage of " + late
                                    + ", and the shared-JVM windows select every test",
                    Decision.FullRunKind.STARTUP_COVERAGE, knownTestIds);
        }

        return Decision.selecting(selected, knownTestIds, notKnownToPass(tests), sharedJvmOnly);
    }

    /**
     * Every rule that would run each test under this change, each evaluated on its own rather than
     * stopping at the first, and every full-run kind whose condition holds. Beneath a refusal or a
     * full run too, where the inputs allow. Mirrors {@link #decide} rule for rule and feeds nothing
     * back into it.
     *
     * @param changeKnown false when the daemon refused before it had a change set to hand over
     */
    public static Rules rules(MapReader.Result map, ChangeSet change, boolean changeKnown) {
        List<Decision.FullRunKind> forcing = new ArrayList<>();
        if (!map.isUsable()) {
            forcing.add(Decision.FullRunKind.MAP_UNUSABLE);
            return Rules.notComputed(AgentContract.RULES_NO_MAP, forcing);
        }
        String basis = AgentContract.RULES_COMPLETE;
        if (change.daemonRefusal() != null) {
            forcing.add(Decision.FullRunKind.DAEMON_REFUSED);
            if (!changeKnown) {
                return Rules.notComputed(AgentContract.RULES_NO_CHANGE_SET, forcing);
            }
            basis = AgentContract.RULES_FROM_REFUSED_INPUTS;
        }
        if (change.testJvmUnsupported() != null) {
            forcing.add(Decision.FullRunKind.TEST_JVM_UNSUPPORTED);
        }
        Collection<String> changed = changedWithUnjudgedLines(map, change);
        Collection<String> linesOnly = linesOnlyOf(map, change);
        map = withoutUnchangedMetadataReads(map, change, changed);
        MapReader.Result exact = map;
        map = asChanged(map, change, changed);
        List<MapReader.Entry> entries = map.entries();

        List<MapReader.Entry> tests = new ArrayList<>();
        List<MapReader.Entry> classScoped = new ArrayList<>();
        List<MapReader.Entry> global = new ArrayList<>();
        for (MapReader.Entry entry : entries) {
            if (AgentContract.UNATTRIBUTED_RECORD_ID.equals(entry.testId())) {
                global.add(entry);
            } else if (entry.testId().startsWith(AgentContract.CLASS_SCOPED_RECORD_PREFIX)) {
                classScoped.add(entry);
            } else {
                tests.add(entry);
            }
        }
        Set<String> knownTestIds = new HashSet<>();
        for (MapReader.Entry test : tests) {
            knownTestIds.add(test.testId());
        }

        if (!change.unmappablePaths().isEmpty()) {
            forcing.add(Decision.FullRunKind.UNMAPPABLE_PATHS);
        }
        if (changed.isEmpty() && !change.accountedFor()) {
            forcing.add(Decision.FullRunKind.EMPTY_CHANGE_SET);
        }
        Set<String> bytes = bytesOnly(change.changedBytes(), changed);
        boolean startupTouched = touchesStartup(global, changed, bytes);
        boolean startupUndated = startupTouched
                && undatedStartup(exact, global, changed, bytes, knownTestIds, change.exemptTestClasses()) != null;
        if (startupUndated) {
            forcing.add(Decision.FullRunKind.STARTUP_COVERAGE);
        }
        for (String prefix : changed) {
            if (!knownToMap(entries, prefix, changed)
                    && !change.ownTestClasses().contains(prefix)
                    && !datedByTouch(exact, tests, prefix, changed, change.exemptTestClasses())
                    && refusingAbsence(map, prefix, change, changed) != null) {
                forcing.add(Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED);
                break;
            }
        }
        for (String name : bytes) {
            if (!recordedByAny(entries, name) && !change.ownTestClasses().contains(name)
                    && !onlyMetadataRead(map, name, change)) {
                forcing.add(Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED_BYTES);
                break;
            }
        }

        Map<String, EnumSet<Rule>> byTest = new HashMap<>();
        for (MapReader.Entry test : tests) {
            if (!AgentContract.OUTCOME_SUCCESSFUL.equals(test.outcome())) {
                add(byTest, test.testId(), Rule.NOT_KNOWN_TO_PASS);
            }
            if (intersects(test, changed)) {
                add(byTest, test.testId(), Rule.REACHES_CHANGE);
            }
            if (ofChangedOwnClass(test.testId(), change.ownTestClasses(), changed)
                    || ofChangedOwnClass(test.testId(), change.ownTestClasses(), bytes)) {
                add(byTest, test.testId(), Rule.OWN_CLASS_CHANGED);
            }
            if (recordsAny(test, bytes)) {
                add(byTest, test.testId(), Rule.CHANGED_BYTES);
            }
        }
        for (MapReader.Entry entry : classScoped) {
            if (!intersects(entry, changed) && !recordsAny(entry, bytes)) {
                continue;
            }
            for (String scope : classScopesOf(entry)) {
                for (MapReader.Entry test : tests) {
                    if (test.testId().startsWith(scope)) {
                        add(byTest, test.testId(), Rule.CLASS_SETUP);
                    }
                }
            }
        }
        if (!changed.isEmpty() || !bytes.isEmpty() || !change.movedFiles().isEmpty()
                || !change.ignoredPaths().isEmpty() || !change.changedJars().isEmpty()
                || !change.missDirectories().isEmpty()) {
            Set<String> exempt = exemptKnownToMap(change.exemptTestClasses(), changed, knownTestIds);
            sharesJvm(map, tests, changed, bytes, change.movedFiles(), change.ignoredPaths(), exempt, byTest,
                    change.changedJars(), change.missDirectories());
        }
        if (!linesOnly.isEmpty()) {
            for (String id : linesObserved(map, tests, linesOnly, change, knownTestIds, EnumSet.noneOf(Rule.class))) {
                add(byTest, id, map.positionsOf(id).isEmpty() ? Rule.SHARES_JVM_UNPOSITIONED : Rule.SHARES_JVM_LINES_OBSERVED);
            }
        }
        if (startupTouched) {
            Set<String> exempt = exemptKnownToMap(change.exemptTestClasses(), changed, knownTestIds);
            for (Map.Entry<Rule, Set<String>> jvms : startupJvms(map, global, changed, bytes, exempt).entrySet()) {
                for (MapReader.Entry test : tests) {
                    if (ranInAny(map, test, jvms.getValue())) {
                        add(byTest, test.testId(), jvms.getKey());
                    }
                }
            }
        }
        if (startupTouched && !startupUndated && byTest.keySet().containsAll(knownTestIds)) {
            forcing.add(Decision.FullRunKind.STARTUP_COVERAGE);
        }
        Map<String, Set<String>> reachedBy;
        try {
            reachedBy = reachedBy(tests, classScoped, byTest, changed, bytes, change.ownTestClasses());
        } catch (RuntimeException failed) {
            // Naming is only a record: a failure costs the names, never the rules beside them.
            reachedBy = new HashMap<>();
        }
        return new Rules(basis, forcing, byTest, knownTestIds, reachedBy);
    }

    /**
     * The changed classes behind each test's coverage rules, as the strings those rules matched:
     * a change-set prefix, an exact compiled name from the changed bytes, or the changed own test
     * class. Looked up only for a test whose rules {@link #rules} already found, so a test no
     * coverage rule runs costs nothing and names nothing.
     */
    private static Map<String, Set<String>> reachedBy(List<MapReader.Entry> tests, List<MapReader.Entry> classScoped,
            Map<String, EnumSet<Rule>> byTest, Collection<String> changed, Set<String> bytes,
            Collection<String> ownTestClasses) {
        Map<String, Set<String>> names = new HashMap<>();
        for (MapReader.Entry test : tests) {
            EnumSet<Rule> rules = byTest.get(test.testId());
            if (rules == null) {
                continue;
            }
            if (rules.contains(Rule.REACHES_CHANGE)) {
                addAll(names, test.testId(), prefixesCovered(test, changed));
            }
            if (rules.contains(Rule.CHANGED_BYTES)) {
                addAll(names, test.testId(), bytesCovered(test, bytes));
            }
            if (rules.contains(Rule.OWN_CLASS_CHANGED)) {
                addAll(names, test.testId(), changedOwnClasses(test.testId(), ownTestClasses, changed));
                addAll(names, test.testId(), changedOwnClasses(test.testId(), ownTestClasses, bytes));
            }
        }
        for (MapReader.Entry entry : classScoped) {
            Set<String> held = new HashSet<>(prefixesCovered(entry, changed));
            held.addAll(bytesCovered(entry, bytes));
            if (held.isEmpty()) {
                continue;
            }
            for (String scope : classScopesOf(entry)) {
                for (MapReader.Entry test : tests) {
                    if (test.testId().startsWith(scope)) {
                        addAll(names, test.testId(), held);
                    }
                }
            }
        }
        return names;
    }

    private static void addAll(Map<String, Set<String>> names, String testId, Collection<String> found) {
        if (!found.isEmpty()) {
            names.computeIfAbsent(testId, key -> new HashSet<>()).addAll(found);
        }
    }

    /** Every prefix {@link #intersects} would match against this entry's coverage. */
    private static List<String> prefixesCovered(MapReader.Entry entry, Collection<String> prefixes) {
        List<String> found = new ArrayList<>();
        for (String prefix : prefixes) {
            for (String covered : entry.coveredClasses()) {
                if (matchesSourceFile(covered, prefix, prefixes)) {
                    found.add(prefix);
                    break;
                }
            }
        }
        return found;
    }

    /** Every name {@link #recordsAny} would match in this entry's coverage. */
    private static List<String> bytesCovered(MapReader.Entry entry, Set<String> names) {
        List<String> found = new ArrayList<>();
        for (String covered : entry.coveredClasses()) {
            if (names.contains(covered)) {
                found.add(covered);
            }
        }
        return found;
    }

    /** Every changed own test class {@link #ofChangedOwnClass} would find for this test. */
    private static List<String> changedOwnClasses(
            String testId, Collection<String> ownTestClasses, Collection<String> changedClassPrefixes) {
        List<String> found = new ArrayList<>();
        String name = testClassOf(testId);
        if (name == null) {
            return found;
        }
        for (String prefix : changedClassPrefixes) {
            if (ownTestClasses.contains(prefix) && (name.equals(prefix) || name.startsWith(prefix + "$"))) {
                found.add(prefix);
            }
        }
        return found;
    }

    /** The map as the file system this run selects on tells names apart; see {@link MapReader.Result#comparedIn}. */
    private static MapReader.Result asChanged(MapReader.Result map, ChangeSet change, Collection<String> changedClassPrefixes) {
        Set<String> changed = new HashSet<>(changedClassPrefixes);
        changed.addAll(change.changedBytes());
        changed.addAll(change.linesOnly());
        return map.comparedIn(change.letterCase(), changed);
    }

    /**
     * The map with the metadata reads of each class whose scan-visible declarations did not change
     * no longer dating it: what the reader handed on is what it handed on at capture. A changed
     * class no test recorded keeps its metadata reads, which date it as before, so a class only a
     * scan read never forces where it did not before.
     */
    private static MapReader.Result withoutUnchangedMetadataReads(MapReader.Result map, ChangeSet change,
            Collection<String> changedClassPrefixes) {
        if (change.metadataUnchanged().isEmpty()) {
            return map;
        }
        Set<String> unchanged = new HashSet<>(change.metadataUnchanged());
        for (String prefix : changedClassPrefixes) {
            if (knownToMap(map.entries(), prefix, changedClassPrefixes) || change.ownTestClasses().contains(prefix)) {
                continue;
            }
            unchanged.removeIf(name -> matchesSourceFile(name, prefix, changedClassPrefixes));
        }
        return map.withoutMetadataReadsOf(unchanged);
    }

    /**
     * Whether a class of changed bytes no test recorded was seen by nothing but a metadata reader
     * that saw it as the capture did: the daemon proved its absence but for its class-level
     * annotation, which that reader read unchanged; a trustworthy loaded-class union speaks for it
     * and lacks it; and no capturing JVM touched it otherwise. {@code map} is already without the
     * metadata reads of unchanged classes. A JVM that touched every class ({@code *}) does not
     * count: its window still runs every test from that touch on.
     */
    private static boolean onlyMetadataRead(MapReader.Result map, String name, ChangeSet change) {
        if (!change.metadataAbsenceProvable().contains(name) || !change.metadataUnchanged().contains(name)) {
            return false;
        }
        // A class nothing read is no scan-only class: its bytes force as any unrecorded class's.
        if (!map.metadataRead(name)) {
            return false;
        }
        Set<String> loaded = map.loadedClasses();
        if (loaded == null || !map.unionSpeaksFor(name) || loaded.contains(name)) {
            return false;
        }
        for (MapReader.FirstTouch touch : map.firstTouches()) {
            if (name.equals(touch.className())) {
                return false;
            }
        }
        for (MapReader.FirstTouch touch : map.namedTouches()) {
            if (name.equals(touch.className())) {
                return false;
            }
        }
        return true;
    }

    private static boolean touchesStartup(List<MapReader.Entry> global, Collection<String> changedClassPrefixes,
            Set<String> changedBytes) {
        for (MapReader.Entry entry : global) {
            if (intersects(entry, changedClassPrefixes) || recordsAny(entry, changedBytes)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A changed class or changed-bytes class in startup coverage that no touch names, by the table
     * its window opens from, nor any touch of every class; null when each is named. Startup records
     * outlive the touches a later full run replaced, so one no JVM names may come from a JVM the map
     * no longer describes.
     */
    private static String undatedStartup(MapReader.Result map, List<MapReader.Entry> global,
            Collection<String> changedClassPrefixes, Set<String> changedBytes, Set<String> knownTestIds,
            Collection<String> exemptTestClasses) {
        Set<String> exempt = exemptKnownToMap(exemptTestClasses, changedClassPrefixes, knownTestIds);
        for (String prefix : changedClassPrefixes) {
            if (!knownToMap(global, prefix, changedClassPrefixes)) {
                continue;
            }
            // An exempt test class is dated by named touches, which hold every class a startup window ran.
            List<MapReader.FirstTouch> dating = exempt.contains(prefix) ? map.namedTouches() : map.firstTouches();
            if (!namedByAny(dating, name -> touchMatches(name, prefix, changedClassPrefixes))) {
                return prefix;
            }
        }
        for (String name : changedBytes) {
            if (recordedByAny(global, name) && !namedByAny(map.firstTouches(), name::equals)) {
                return name;
            }
        }
        return null;
    }

    private static boolean namedByAny(List<MapReader.FirstTouch> touches, Predicate<String> namesClass) {
        for (MapReader.FirstTouch touch : touches) {
            if (AgentContract.FIRST_TOUCH_ANY.equals(touch.className()) || namesClass.test(touch.className())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The JVMs whose touches name a changed class or changed-bytes class in startup coverage, or
     * every class, by the window each opens. Every test of them runs, those before the touch too:
     * the record no test owns also holds windows taken after tests (a teardown between classes, a
     * shutdown tail), so a class first touched after a JVM's first test may have run there for a
     * class whose tests came before it. A JVM no touch names never ran the class.
     */
    private static Map<Rule, Set<String>> startupJvms(MapReader.Result map, List<MapReader.Entry> global,
            Collection<String> changedClassPrefixes, Set<String> changedBytes, Set<String> exempt) {
        Map<Rule, Set<String>> jvms = new EnumMap<>(Rule.class);
        for (String prefix : changedClassPrefixes) {
            if (!knownToMap(global, prefix, changedClassPrefixes)) {
                continue;
            }
            List<MapReader.FirstTouch> dating = exempt.contains(prefix) ? map.namedTouches() : map.firstTouches();
            for (MapReader.FirstTouch touch : dating) {
                if (AgentContract.FIRST_TOUCH_ANY.equals(touch.className())) {
                    jvms.computeIfAbsent(Rule.SHARES_JVM_UNOBSERVED, key -> new HashSet<>()).add(touch.jvm());
                } else if (touchMatches(touch.className(), prefix, changedClassPrefixes)) {
                    jvms.computeIfAbsent(Rule.SHARES_JVM_CHANGED_CLASS, key -> new HashSet<>()).add(touch.jvm());
                }
            }
        }
        for (String name : changedBytes) {
            if (!recordedByAny(global, name)) {
                continue;
            }
            for (MapReader.FirstTouch byteTouch : map.firstTouches()) {
                if (AgentContract.FIRST_TOUCH_ANY.equals(byteTouch.className())) {
                    jvms.computeIfAbsent(Rule.SHARES_JVM_UNOBSERVED, key -> new HashSet<>()).add(byteTouch.jvm());
                } else if (name.equals(byteTouch.className())) {
                    jvms.computeIfAbsent(Rule.SHARES_JVM_CHANGED_BYTES, key -> new HashSet<>()).add(byteTouch.jvm());
                }
            }
        }
        return jvms;
    }

    /**
     * The first changed class or changed-bytes class in startup coverage, when none was run by every
     * JVM that ran a test at or before its first test; null when one was, so every test depends on
     * it. Only a touch naming the class dates it: one of every class says the JVM's touches are
     * incomplete, not that it ran the class.
     */
    private static String startupNotAtStart(MapReader.Result map, List<MapReader.Entry> tests,
            List<MapReader.Entry> global, Collection<String> changedClassPrefixes, Set<String> changedBytes,
            Set<String> exempt) {
        Map<String, Integer> firstTests = new HashMap<>();
        for (MapReader.Entry test : tests) {
            for (MapReader.Position position : map.positionsOf(test.testId())) {
                firstTests.merge(position.jvm(), position.sequence(), Math::min);
            }
        }
        String first = null;
        for (String prefix : changedClassPrefixes) {
            if (!knownToMap(global, prefix, changedClassPrefixes)) {
                continue;
            }
            List<MapReader.FirstTouch> dating = exempt.contains(prefix) ? map.namedTouches() : map.firstTouches();
            if (everyJvmAtStart(dating, firstTests, name -> touchMatches(name, prefix, changedClassPrefixes))) {
                return null;
            }
            first = first == null ? prefix : first;
        }
        for (String name : changedBytes) {
            if (!recordedByAny(global, name)) {
                continue;
            }
            if (everyJvmAtStart(map.firstTouches(), firstTests, name::equals)) {
                return null;
            }
            first = first == null ? name : first;
        }
        return first;
    }

    /** Whether every JVM that ran a test has a touch naming the class no later than its first test. */
    private static boolean everyJvmAtStart(List<MapReader.FirstTouch> touches, Map<String, Integer> firstTests,
            Predicate<String> namesClass) {
        Set<String> atStart = new HashSet<>();
        for (MapReader.FirstTouch touch : touches) {
            Integer firstTest = firstTests.get(touch.jvm());
            if (firstTest != null && touch.sequence() <= firstTest
                    && !AgentContract.FIRST_TOUCH_ANY.equals(touch.className())
                    && namesClass.test(touch.className())) {
                atStart.add(touch.jvm());
            }
        }
        return atStart.containsAll(firstTests.keySet());
    }

    /** {@link #ranAfterFirstTouch}, with each window kept apart by what opened it. */
    private static void sharesJvm(MapReader.Result map, List<MapReader.Entry> tests,
            Collection<String> changed, Set<String> bytes, Collection<String> moved, Collection<String> ignored,
            Set<String> exempt, Map<String, EnumSet<Rule>> byTest, Collection<String> jars,
            Collection<String> missDirectories) {
        List<String> dated = new ArrayList<>();
        for (String prefix : changed) {
            if (!exempt.contains(prefix)) {
                dated.add(prefix);
            }
        }
        Map<Rule, Map<String, Integer>> opened = new EnumMap<>(Rule.class);
        Map<Rule, List<MapReader.FirstTouch>> openers = new EnumMap<>(Rule.class);
        for (MapReader.FirstTouch touch : map.firstTouches()) {
            String name = touch.className();
            if (AgentContract.FIRST_TOUCH_ANY.equals(name)) {
                open(opened, openers, Rule.SHARES_JVM_UNOBSERVED, touch);
            }
            if (bytes.contains(name)) {
                open(opened, openers, Rule.SHARES_JVM_CHANGED_BYTES, touch);
            }
            if (touchesChange(name, dated, changed)
                    && !AgentContract.FIRST_TOUCH_ANY.equals(name)) {
                open(opened, openers, Rule.SHARES_JVM_CHANGED_CLASS, touch);
            }
        }
        if (!exempt.isEmpty()) {
            for (MapReader.FirstTouch named : map.namedTouches()) {
                String name = named.className();
                if (AgentContract.FIRST_TOUCH_ANY.equals(name)) {
                    open(opened, openers, Rule.SHARES_JVM_UNOBSERVED, named);
                } else if (touchesChange(name, exempt, changed)) {
                    open(opened, openers, Rule.SHARES_JVM_CHANGED_CLASS, named);
                }
            }
            for (Map.Entry<String, Integer> first : ownFirstTests(map, tests, exempt).entrySet()) {
                opened.computeIfAbsent(Rule.SHARES_JVM_CHANGED_CLASS, key -> new HashMap<>())
                        .merge(first.getKey(), first.getValue(), Math::min);
            }
        }
        if (!moved.isEmpty()) {
            List<MapReader.FirstTouch> opening = new ArrayList<>();
            opened.put(Rule.SHARES_JVM_MOVED_CLASSPATH_FILE, movedFileWindows(map, tests, moved, opening));
            openers.put(Rule.SHARES_JVM_MOVED_CLASSPATH_FILE, opening);
        }
        boolean jarsChanged = !jars.isEmpty() || !missDirectories.isEmpty();
        if (jarsChanged) {
            List<MapReader.FirstTouch> opening = new ArrayList<>();
            opened.put(Rule.SHARES_JVM_CHANGED_JAR, changedJarWindows(map, tests, jars, missDirectories, opening));
            openers.put(Rule.SHARES_JVM_CHANGED_JAR, opening);
        }
        boolean unpositionedRun = !changed.isEmpty() || !bytes.isEmpty() || !moved.isEmpty() || jarsChanged;
        // An ignored path alone opens only its own window: the unobserved one belongs to the others.
        if (!unpositionedRun) {
            opened.remove(Rule.SHARES_JVM_UNOBSERVED);
            openers.remove(Rule.SHARES_JVM_UNOBSERVED);
        }
        if (!ignored.isEmpty()) {
            List<MapReader.FirstTouch> opening = new ArrayList<>();
            Map<String, Integer> windows = ignoredPathWindows(map, ignored, opening);
            opened.put(Rule.SHARES_JVM_IGNORED_PATH, windows);
            openers.put(Rule.SHARES_JVM_IGNORED_PATH, opening);
            unpositionedRun = unpositionedRun || !windows.isEmpty();
        }
        for (MapReader.Entry test : tests) {
            List<MapReader.Position> positions = map.positionsOf(test.testId());
            if (positions.isEmpty()) {
                if (unpositionedRun) {
                    add(byTest, test.testId(), Rule.SHARES_JVM_UNPOSITIONED);
                }
                continue;
            }
            for (Map.Entry<Rule, Map<String, Integer>> window : opened.entrySet()) {
                for (MapReader.Position position : positions) {
                    Integer opensAt = window.getValue().get(position.jvm());
                    if (opensAt != null && position.sequence() >= opensAt) {
                        add(byTest, test.testId(), window.getKey());
                        break;
                    }
                }
            }
        }
        for (Map.Entry<Rule, List<MapReader.FirstTouch>> touches : openers.entrySet()) {
            for (String id : teardownOwners(map, tests, touches.getValue())) {
                add(byTest, id, touches.getKey());
            }
        }
    }

    private static void open(Map<Rule, Map<String, Integer>> opened, Map<Rule, List<MapReader.FirstTouch>> openers,
            Rule rule, MapReader.FirstTouch touch) {
        opened.computeIfAbsent(rule, key -> new HashMap<>()).merge(touch.jvm(), touch.sequence(), Math::min);
        openers.computeIfAbsent(rule, key -> new ArrayList<>()).add(touch);
    }

    /**
     * The tests of each class whose teardown took one of the touches: a touch between two tests of
     * its JVM ran after the test before it, in the teardown of that test's class or the setup of
     * the next one, and running any test of the class runs its teardown again. The next class's
     * tests run from the touch on already. A touch after the JVM's last test is its last class's; a
     * shutdown hook's looks the same, and then runs that class for nothing.
     */
    private static Set<String> teardownOwners(MapReader.Result map, List<MapReader.Entry> tests,
            Collection<MapReader.FirstTouch> touches) {
        Set<String> owners = new HashSet<>();
        if (touches.isEmpty()) {
            return owners;
        }
        Map<String, TreeMap<Integer, MapReader.Entry>> ran = testsBySequence(map, tests);
        Set<String> scopes = new HashSet<>();
        for (MapReader.FirstTouch touch : touches) {
            scopes.addAll(teardownScopes(ran, touch));
        }
        for (MapReader.Entry test : tests) {
            if (scopes.contains(rerunScope(test.testId()))) {
                owners.add(test.testId());
            }
        }
        return owners;
    }

    /** Each JVM's tests by the sequence they ran at. */
    private static Map<String, TreeMap<Integer, MapReader.Entry>> testsBySequence(MapReader.Result map,
            List<MapReader.Entry> tests) {
        Map<String, TreeMap<Integer, MapReader.Entry>> ran = new HashMap<>();
        for (MapReader.Entry test : tests) {
            for (MapReader.Position position : map.positionsOf(test.testId())) {
                ran.computeIfAbsent(position.jvm(), jvm -> new TreeMap<>()).put(position.sequence(), test);
            }
        }
        return ran;
    }

    /**
     * The {@link #rerunScope}s of the tests before a touch taken outside every test of its JVM, back
     * to the last one that passed. A skipped test, or one its container failed, is recorded without
     * running and may stand between a class's last test and its teardown; one that did not pass may
     * have run no test code either. When one of them names no class and no runner, every test of the
     * JVM before the touch, since nothing says where its teardown starts. Empty for a touch during a
     * test or before the JVM's first.
     */
    private static Set<String> teardownScopes(Map<String, TreeMap<Integer, MapReader.Entry>> ran,
            MapReader.FirstTouch touch) {
        TreeMap<Integer, MapReader.Entry> inJvm = ran.get(touch.jvm());
        if (inJvm == null || inJvm.containsKey(touch.sequence())) {
            return Collections.emptySet();
        }
        Set<String> scopes = new HashSet<>();
        Collection<MapReader.Entry> earlier = inJvm.headMap(touch.sequence(), false).descendingMap().values();
        for (MapReader.Entry before : earlier) {
            String scope = rerunScope(before.testId());
            if (scope.equals(before.testId())) {
                for (MapReader.Entry each : earlier) {
                    scopes.add(rerunScope(each.testId()));
                }
                return scopes;
            }
            scopes.add(scope);
            if (AgentContract.OUTCOME_SUCCESSFUL.equals(before.outcome())) {
                break;
            }
        }
        return scopes;
    }

    /**
     * What runs a test's teardown again: its outermost class, or the runner a vintage id names in
     * place of one; the test alone when its id names neither.
     */
    private static String rerunScope(String testId) {
        String scope = TestClassIds.scopeOf(testId);
        if (scope == null) {
            scope = TestClassIds.runnerScopeOf(testId);
        }
        return scope == null ? testId : scope;
    }

    /** Whether every test a touch may be the teardown of names its class. */
    private static boolean tornDownByClasses(Set<String> scopes) {
        for (String scope : scopes) {
            if (TestClassIds.scopeOf(scope) == null) {
                return false;
            }
        }
        return true;
    }

    private static void add(Map<String, EnumSet<Rule>> byTest, String testId, Rule rule) {
        byTest.computeIfAbsent(testId, key -> EnumSet.noneOf(Rule.class)).add(rule);
    }

    /**
     * Every test that ran at or after its JVM first loaded, executed or read the file of a changed
     * class. Coverage credits code a JVM runs once (a static initialiser, a context built and
     * cached) to the first test that triggers it, and a test that only reflects on a class or reads
     * its class file executes none of it; either way the dependent test records nothing. Nothing
     * about a class can reach a test before the class arrived in that test's JVM, so the tests
     * before that point are the only ones this rule lets go, except the tests of a class whose
     * teardown took the touch ({@link #teardownOwners}).
     *
     * <p>A touch of the changed bytes, or of every class where the JVM could not tell which, counts as
     * one of a changed class; {@code loosened} names the kinds of touch that do not count.
     *
     * <p>A test the map holds no position for runs: nothing says it ran before anything.
     */
    private static Set<String> ranAfterFirstTouch(MapReader.Result map, List<MapReader.Entry> tests,
            Collection<String> changedClassPrefixes, Set<String> changedBytes, Set<String> exempt,
            Set<Rule> loosened) {
        List<MapReader.FirstTouch> opening = new ArrayList<>();
        Map<String, Integer> firstTouchByJvm = firstTouchWindows(map, tests, changedClassPrefixes, changedBytes, exempt,
                loosened, opening);
        Set<String> after = teardownOwners(map, tests, opening);
        for (MapReader.Entry test : tests) {
            List<MapReader.Position> positions = map.positionsOf(test.testId());
            if (positions.isEmpty()) {
                after.add(test.testId());
                continue;
            }
            for (MapReader.Position position : positions) {
                Integer first = firstTouchByJvm.get(position.jvm());
                if (first != null && position.sequence() >= first) {
                    after.add(test.testId());
                    break;
                }
            }
        }
        return after;
    }

    /**
     * Where {@link #ranAfterFirstTouch}'s window opens in each JVM; a JVM it does not name has none.
     * Every touch that opens it is added to {@code opening}.
     */
    private static Map<String, Integer> firstTouchWindows(MapReader.Result map, List<MapReader.Entry> tests,
            Collection<String> changedClassPrefixes, Set<String> changedBytes, Set<String> exempt,
            Set<Rule> loosened, List<MapReader.FirstTouch> opening) {
        Map<String, Integer> firstTouchByJvm = new HashMap<>();
        List<String> dated = new ArrayList<>();
        for (String prefix : changedClassPrefixes) {
            if (!exempt.contains(prefix)) {
                dated.add(prefix);
            }
        }
        // Each touch opens the window Rules names it by; a loosened one opens none.
        boolean unobserved = !loosened.contains(Rule.SHARES_JVM_UNOBSERVED);
        boolean bytes = !loosened.contains(Rule.SHARES_JVM_CHANGED_BYTES);
        boolean classes = !loosened.contains(Rule.SHARES_JVM_CHANGED_CLASS);
        Set<String> openingBytes = bytes ? changedBytes : Collections.<String>emptySet();
        for (MapReader.FirstTouch touch : map.firstTouches()) {
            String name = touch.className();
            boolean opens = AgentContract.FIRST_TOUCH_ANY.equals(name)
                    ? unobserved
                    : openingBytes.contains(name)
                            || classes && touchesChange(name, dated, changedClassPrefixes);
            if (opens) {
                firstTouchByJvm.merge(touch.jvm(), touch.sequence(), Math::min);
                opening.add(touch);
            }
        }
        // An exempt test class is dated by what can reach it from outside its own tests, and by
        // its own first test.
        if (!exempt.isEmpty()) {
            for (MapReader.FirstTouch touch : map.namedTouches()) {
                String name = touch.className();
                boolean opens = AgentContract.FIRST_TOUCH_ANY.equals(name)
                        ? unobserved
                        : classes && touchesChange(name, exempt, changedClassPrefixes);
                if (opens) {
                    firstTouchByJvm.merge(touch.jvm(), touch.sequence(), Math::min);
                    opening.add(touch);
                }
            }
            if (classes) {
                for (Map.Entry<String, Integer> first : ownFirstTests(map, tests, exempt).entrySet()) {
                    firstTouchByJvm.merge(first.getKey(), first.getValue(), Math::min);
                }
            }
        }
        return firstTouchByJvm;
    }

    /**
     * The classes {@link ChangeSet#linesOnly} names, when the map records when each JVM first could
     * have seen their lines; empty otherwise, when {@link #changedWithUnjudgedLines} takes them.
     */
    private static Collection<String> linesOnlyOf(MapReader.Result map, ChangeSet change) {
        return map.debugTouches() == null ? Collections.<String>emptyList() : change.linesOnly();
    }

    /**
     * The changed classes, with the line-only ones among them when the map records no debug touches:
     * the daemon judged against a map that had them, and nothing here can tell when a line was seen.
     */
    private static Collection<String> changedWithUnjudgedLines(MapReader.Result map, ChangeSet change) {
        if (map.debugTouches() != null || change.linesOnly().isEmpty()) {
            return change.changedClasses();
        }
        List<String> merged = new ArrayList<>(change.changedClasses());
        for (String prefix : change.linesOnly()) {
            if (!merged.contains(prefix)) {
                merged.add(prefix);
            }
        }
        return merged;
    }

    /**
     * The tests a class that changed in line information only runs: those at or after their JVM's
     * first debug touch of it ({@link AgentContract#DEBUG_TOUCH_FILE}), or of every class. Never one
     * the changed class itself would not run: the window opens no earlier than the one a changed
     * class opens, since nothing shows a class's lines before it arrived. In a JVM whose stack traces
     * were not recorded, a test runs as for a changed class: by that window, its coverage or its own
     * class. Where the window opens in a teardown, that class's tests run ({@link #teardownOwners}). A
     * test the map holds no position for runs. The arrival window is loosened as a changed
     * class's is, so it never opens where that one would not.
     */
    private static Set<String> linesObserved(MapReader.Result map, List<MapReader.Entry> tests,
            Collection<String> lines, ChangeSet change, Set<String> knownTestIds, Set<Rule> loosened) {
        MapReader.JarTouches debug = map.debugTouches();
        Set<String> exempt = exemptKnownToMap(change.exemptTestClasses(), lines, knownTestIds);
        Map<String, Integer> arrived = firstTouchWindows(map, tests, lines, Collections.<String>emptySet(), exempt,
                loosened, new ArrayList<MapReader.FirstTouch>());
        Map<String, Integer> seen = new HashMap<>();
        UnaryOperator<String> spelled = map.letterCase().spelledAs(lines);
        for (MapReader.FirstTouch touch : debug.touches()) {
            String name = spelled.apply(touch.className());
            if (AgentContract.FIRST_TOUCH_ANY.equals(name) || touchesChange(name, lines, lines)) {
                seen.merge(touch.jvm(), touch.sequence(), Math::min);
            }
        }
        List<MapReader.FirstTouch> opening = new ArrayList<>();
        for (Map.Entry<String, Integer> arrival : arrived.entrySet()) {
            Integer first = seen.get(arrival.getKey());
            if (!debug.recorded(arrival.getKey())) {
                first = 0;
            }
            if (first != null) {
                opening.add(new MapReader.FirstTouch(arrival.getKey(), Math.max(first, arrival.getValue()),
                        AgentContract.FIRST_TOUCH_ANY));
            }
        }
        Set<String> selected = teardownOwners(map, tests, opening);
        for (MapReader.Entry test : tests) {
            List<MapReader.Position> positions = map.positionsOf(test.testId());
            if (positions.isEmpty()) {
                selected.add(test.testId());
                continue;
            }
            boolean unrecorded = false;
            for (MapReader.Position position : positions) {
                boolean recorded = debug.recorded(position.jvm());
                unrecorded |= !recorded;
                Integer opens = arrived.get(position.jvm());
                if (opens == null || position.sequence() < opens) {
                    continue;
                }
                Integer first = seen.get(position.jvm());
                if (!recorded || first != null && position.sequence() >= first) {
                    selected.add(test.testId());
                    break;
                }
            }
            if (unrecorded && (intersects(test, lines)
                    || ofChangedOwnClass(test.testId(), change.ownTestClasses(), lines))) {
                selected.add(test.testId());
            }
        }
        return selected;
    }

    /**
     * Where each JVM's window for the moved classpath files opens: at its first read of one of them,
     * of an archive holding one, or of every file; at its first record when its reads were not
     * recorded, or the map records no reads at all. A file that moved no JVM read opens none. A
     * directory, which ends in a {@code /}, or an archive, which ends in {@code !/}, opens one likewise
     * where the JVM first listed it, and a file name, which starts with one, where it first asked for a
     * resource so named; at its first record when its listings were not recorded, or in every JVM when
     * the change lies outside the root project. Every read or listing that opens one is added to
     * {@code opening}.
     */
    private static Map<String, Integer> movedFileWindows(MapReader.Result map, List<MapReader.Entry> tests,
            Collection<String> movedFiles, List<MapReader.FirstTouch> opening) {
        LetterCase letterCase = map.letterCase();
        Collection<String> moved = letterCase.fold(movedFiles);
        Map<String, Integer> opens = new HashMap<>();
        MapReader.ResourceReads reads = map.resourceReads();
        MapReader.Listings listings = map.listings();
        boolean directories = false;
        for (String file : moved) {
            directories |= file.endsWith("/") || file.startsWith("/");
        }
        // Outside the root project no listing leaves a row, so any JVM may have made one.
        boolean anywhere = moved.contains(AgentContract.FIRST_TOUCH_ANY + "/");
        for (MapReader.Entry test : tests) {
            for (MapReader.Position position : map.positionsOf(test.testId())) {
                if (reads == null || !reads.recorded(position.jvm())) {
                    opens.put(position.jvm(), 0);
                }
                if (directories && (anywhere || listings == null || !listings.recorded(position.jvm()))) {
                    opens.put(position.jvm(), 0);
                }
            }
        }
        if (reads != null) {
            List<String> folded = map.foldedReads();
            int next = 0;
            for (MapReader.FirstTouch read : reads.reads()) {
                if (readsMoved(folded == null ? read.className() : folded.get(next++), moved)) {
                    opens.merge(read.jvm(), read.sequence(), Math::min);
                    opening.add(read);
                }
            }
        }
        if (directories && listings != null) {
            for (MapReader.FirstTouch listing : listings.directories()) {
                if (AgentContract.FIRST_TOUCH_ANY.equals(listing.className())
                        || moved.contains(letterCase.fold(listing.className()) + "/")) {
                    opens.merge(listing.jvm(), listing.sequence(), Math::min);
                    opening.add(listing);
                }
            }
            for (MapReader.FirstTouch listing : listings.archives()) {
                if (AgentContract.FIRST_TOUCH_ANY.equals(listing.className())
                        || moved.contains(letterCase.fold(listing.className()) + "!/")) {
                    opens.merge(listing.jvm(), listing.sequence(), Math::min);
                    opening.add(listing);
                }
            }
            Set<String> files = new HashSet<>();
            for (String file : movedFiles) {
                if (file.startsWith("/")) {
                    files.add(file.toLowerCase(java.util.Locale.ROOT));
                }
            }
            for (MapReader.FirstTouch asked : listings.names()) {
                String name = asked.className().substring(asked.className().lastIndexOf('/') + 1);
                if (files.contains("/" + name.toLowerCase(java.util.Locale.ROOT))) {
                    opens.merge(asked.jvm(), asked.sequence(), Math::min);
                    opening.add(asked);
                } else if (moved.contains(letterCase.fold("/" + name))) {
                    // One the file system takes for the same though it differs by more than case, such as an accent's form.
                    opens.merge(asked.jvm(), asked.sequence(), Math::min);
                    opening.add(asked);
                }
            }
        }
        return opens;
    }

    /**
     * Where each JVM's window for the library modules a dependency bump moved opens: at its first
     * touch of one of their jars, at its first lookup of an absent name in a changed directory, or
     * at the first touch of every jar or of every name; at its first record when its touches were not
     * recorded, or the map records none. A module or directory no JVM touched opens none. Every touch
     * that opens one is added to {@code opening}.
     */
    private static Map<String, Integer> changedJarWindows(MapReader.Result map, List<MapReader.Entry> tests,
            Collection<String> jars, Collection<String> missDirectories, List<MapReader.FirstTouch> opening) {
        Map<String, Integer> opens = new HashMap<>();
        MapReader.JarTouches touched = map.jarTouches();
        MapReader.JarTouches missed = map.missTouches();
        boolean directories = !missDirectories.isEmpty();
        for (MapReader.Entry test : tests) {
            for (MapReader.Position position : map.positionsOf(test.testId())) {
                if (touched == null || !touched.recorded(position.jvm())
                        || (directories && (missed == null || !missed.recorded(position.jvm())))) {
                    opens.put(position.jvm(), 0);
                }
            }
        }
        if (touched != null) {
            for (MapReader.FirstTouch touch : touched.touches()) {
                if (AgentContract.FIRST_TOUCH_ANY.equals(touch.className()) || jars.contains(touch.className())) {
                    opens.merge(touch.jvm(), touch.sequence(), Math::min);
                    opening.add(touch);
                }
            }
        }
        if (missed != null && directories) {
            for (MapReader.FirstTouch touch : missed.touches()) {
                if (AgentContract.FIRST_TOUCH_ANY.equals(touch.className()) || missDirectories.contains(touch.className())) {
                    opens.merge(touch.jvm(), touch.sequence(), Math::min);
                    opening.add(touch);
                }
            }
        }
        return opens;
    }

    /**
     * Whether reading {@code path} reads a moved file: the file itself, an archive holding it, an
     * entry of it, or every file. An entry counts because a file read as a zip when it was recorded
     * can have stopped being one, and a changed file changes what each of its entries reads.
     */
    private static boolean readsMoved(String path, Collection<String> moved) {
        if (AgentContract.FIRST_TOUCH_ANY.equals(path)) {
            return true;
        }
        for (String file : moved) {
            if (file.equals(path) || file.startsWith(path + "!/") || path.startsWith(file + "!/")) {
                return true;
            }
        }
        return false;
    }

    /**
     * How many of the map's tests the windows of the moved classpath files {@code moved} would run:
     * what a run that declares them stamped leaves out, for its own report. -1 when the map records
     * no reads, so it cannot say.
     */
    public static int movedFileReaders(MapReader.Result map, Collection<String> moved) {
        if (map.resourceReads() == null) {
            return -1;
        }
        List<MapReader.Entry> tests = new ArrayList<>();
        for (MapReader.Entry entry : map.entries()) {
            if (!AgentContract.UNATTRIBUTED_RECORD_ID.equals(entry.testId())
                    && !entry.testId().startsWith(AgentContract.CLASS_SCOPED_RECORD_PREFIX)) {
                tests.add(entry);
            }
        }
        List<MapReader.FirstTouch> opening = new ArrayList<>();
        Map<String, Integer> opens = movedFileWindows(map, tests, moved, opening);
        Set<String> readers = teardownOwners(map, tests, opening);
        for (MapReader.Entry test : tests) {
            if (ranInWindow(map, test, opens)) {
                readers.add(test.testId());
            }
        }
        return readers.size();
    }

    /**
     * Where each JVM's window for the ignored paths opens: at its first read of one of them, of a
     * directory above one, of a file below one that is a link to a directory, of an entry of one that
     * is an archive, or of every file ({@link #readsIgnored}). Only a JVM
     * whose reads the map recorded opens one: for any other, and for a map that records no reads,
     * the declaration stands as the build made it. Source files are the exception: a JVM whose
     * record does not include the ones it opened (a map recorded before it did) opens at its first
     * record.
     */
    public static Map<String, Integer> ignoredPathWindows(MapReader.Result map, Collection<String> ignored) {
        return ignoredPathWindows(map, ignored, new ArrayList<MapReader.FirstTouch>());
    }

    /** {@link #ignoredPathWindows}, with every read that opens one added to {@code opening}. */
    private static Map<String, Integer> ignoredPathWindows(MapReader.Result map, Collection<String> ignored,
            List<MapReader.FirstTouch> opening) {
        Map<String, Integer> opens = new HashMap<>();
        MapReader.ResourceReads reads = map.resourceReads();
        if (anySource(ignored)) {
            for (MapReader.Entry entry : map.entries()) {
                for (MapReader.Position position : map.positionsOf(entry.testId())) {
                    if (reads == null || !reads.recordedSources(position.jvm())) {
                        opens.put(position.jvm(), 0);
                    }
                }
            }
        }
        if (reads == null) {
            return opens;
        }
        Collection<String> paths = map.letterCase().fold(ignored);
        List<String> folded = map.foldedReads();
        int next = 0;
        for (MapReader.FirstTouch read : reads.reads()) {
            String path = folded == null ? read.className() : folded.get(next++);
            if (reads.recorded(read.jvm()) && readsIgnored(path, paths)) {
                opens.merge(read.jvm(), read.sequence(), Math::min);
                opening.add(read);
            }
        }
        return opens;
    }

    private static boolean anySource(Collection<String> paths) {
        for (String path : paths) {
            if (path.endsWith(".java") || path.endsWith(".kt") || path.endsWith(".groovy") || path.endsWith(".scala")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether reading {@code path} reads an ignored path: that path itself, a directory above it, a
     * file below it (the ignored path is then a link to a directory), an entry of it when it is an
     * archive, or every file.
     */
    public static boolean readsIgnored(String path, Collection<String> ignored) {
        if (AgentContract.FIRST_TOUCH_ANY.equals(path)) {
            return true;
        }
        for (String listed : ignored) {
            // git lists an untracked clone as its directory with a trailing slash.
            String file = listed.endsWith("/") ? listed.substring(0, listed.length() - 1) : listed;
            if (file.equals(path) || file.startsWith(path + "/")) {
                return true;
            }
            if (path.startsWith(file + "/")) {
                return true;
            }
            if (path.startsWith(file + "!/")) {
                return true;
            }
        }
        return false;
    }

    /** Whether the test ran in one of the JVMs; a test the map holds no position for did not. */
    private static boolean ranInAny(MapReader.Result map, MapReader.Entry test, Set<String> jvms) {
        for (MapReader.Position position : map.positionsOf(test.testId())) {
            if (jvms.contains(position.jvm())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the test ran at or after its JVM's window opened. One with no position may have run
     * in any JVM, so it runs once any window opened, and not when none did.
     */
    private static boolean ranInOpenedWindow(MapReader.Result map, MapReader.Entry test, Map<String, Integer> opens) {
        List<MapReader.Position> positions = map.positionsOf(test.testId());
        if (positions.isEmpty()) {
            return !opens.isEmpty();
        }
        for (MapReader.Position position : positions) {
            Integer opensAt = opens.get(position.jvm());
            if (opensAt != null && position.sequence() >= opensAt) {
                return true;
            }
        }
        return false;
    }

    /** Whether the test ran at or after its JVM's window opened; one with no position always did. */
    private static boolean ranInWindow(MapReader.Result map, MapReader.Entry test, Map<String, Integer> opens) {
        List<MapReader.Position> positions = map.positionsOf(test.testId());
        if (positions.isEmpty()) {
            return true;
        }
        for (MapReader.Position position : positions) {
            Integer opensAt = opens.get(position.jvm());
            if (opensAt != null && position.sequence() >= opensAt) {
                return true;
            }
        }
        return false;
    }

    /**
     * Where each JVM first ran a test of an exempt class. From there the class's own code may have
     * handed its {@code Class} to anything that runs later (a static list, an extension), and
     * reflection on it is not observed, so a later test may depend on it with no touch recorded.
     * A capture also records this as a named touch, which outlives a recapture of the class's tests
     * in another JVM; the positions answer for what the map holds now.
     */
    private static Map<String, Integer> ownFirstTests(MapReader.Result map, List<MapReader.Entry> tests,
            Set<String> exempt) {
        Map<String, Integer> firstByJvm = new HashMap<>();
        for (MapReader.Entry test : tests) {
            if (ofChangedOwnClass(test.testId(), exempt, exempt)) {
                for (MapReader.Position position : map.positionsOf(test.testId())) {
                    firstByJvm.merge(position.jvm(), position.sequence(), Math::min);
                }
            }
        }
        return firstByJvm;
    }

    /**
     * @param prefixes the changed prefixes to match against
     * @param changeSet every prefix of this change, the anchor set of the nested-class rule
     */
    private static boolean touchesChange(String className, Collection<String> prefixes, Collection<String> changeSet) {
        for (String prefix : prefixes) {
            if (touchMatches(className, prefix, changeSet)) {
                return true;
            }
        }
        return false;
    }

    /**
     * As {@link #matchesSourceFile(String, String, Collection)}, plus the name a read of the
     * source file records: a Kotlin file's dotted name ({@code dev.jvm.Platform.jvm}) where the
     * change set names it as Kotlin names its class ({@code dev.jvm.Platform_jvm}). A real
     * {@code Foo_bar.kt} then also answers to a read of {@code Foo.bar}, which only selects more.
     */
    private static boolean touchMatches(String className, String prefix, Collection<String> changeSet) {
        if (matchesSourceFile(className, prefix, changeSet)) {
            return true;
        }
        int fileStart = prefix.lastIndexOf('.') + 1;
        // The file name's dots read as `_`, so a `Foo_bar.jvm.kt` read matches `Foo_bar_jvm` too.
        return prefix.indexOf('_', fileStart) >= 0
                && className.length() > fileStart
                && className.regionMatches(0, prefix, 0, fileStart)
                && className.substring(fileStart).replace('.', '_').equals(prefix.substring(fileStart));
    }

    /**
     * The changed exempt test classes the map holds tests of. One it holds none of cannot be the class its
     * own tests ran from, so it is dated like any other class.
     */
    private static Set<String> exemptKnownToMap(
            Collection<String> exempt, Collection<String> changedClassPrefixes, Set<String> knownTestIds) {
        Set<String> known = new HashSet<>();
        for (String prefix : exempt) {
            if (!changedClassPrefixes.contains(prefix)) {
                continue;
            }
            for (String id : knownTestIds) {
                if (prefix.equals(testClassOf(id))) {
                    known.add(prefix);
                    break;
                }
            }
        }
        return known;
    }

    /**
     * Whether the test is one of a changed own test class's, as {@link #testClassOf} names it. A
     * static nested class is discovered on its own, so its id names {@code Outer$Inner}.
     */
    private static boolean ofChangedOwnClass(
            String testId, Collection<String> ownTestClasses, Collection<String> changedClassPrefixes) {
        String name = testClassOf(testId);
        if (name == null) {
            return false;
        }
        for (String prefix : changedClassPrefixes) {
            if (ownTestClasses.contains(prefix) && (name.equals(prefix) || name.startsWith(prefix + "$"))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The class an id's first class segment names, which for a nested class's test is the outer
     * class; null for an id with no class segment.
     */
    private static String testClassOf(String testId) {
        return TestClassIds.nameOf(TestClassIds.scopeOf(testId));
    }

    private static Set<String> notKnownToPass(List<MapReader.Entry> tests) {
        Set<String> failing = new HashSet<>();
        for (MapReader.Entry test : tests) {
            // Phrased as "not successful" so an unrecorded or unrecognised outcome resolves toward
            // running the test.
            if (!AgentContract.OUTCOME_SUCCESSFUL.equals(test.outcome())) {
                failing.add(test.testId());
            }
        }
        return failing;
    }

    private static Set<String> alwaysRun(List<MapReader.Entry> tests, Collection<String> discovered) {
        Set<String> always = new HashSet<>(notKnownToPass(tests));
        Map<String, MapReader.Entry> byId = new HashMap<>();
        for (MapReader.Entry test : tests) {
            byId.put(test.testId(), test);
        }
        for (String discoveredId : discovered) {
            // A test added since the map was built has no record, so no change could select it.
            // A template counts as recorded when the map holds its invocations (children of its id).
            if (!byId.containsKey(discoveredId)
                    && !hasRecordedChildren(byId.keySet(), discoveredId)) {
                always.add(discoveredId);
            }
        }
        return always;
    }

    /** Whether the map holds ids beneath this one, which is how a parameterised test appears. */
    private static boolean hasRecordedChildren(Set<String> knownIds, String id) {
        String childPrefix = id + "/";
        for (String known : knownIds) {
            if (known.startsWith(childPrefix)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> classScopesOf(MapReader.Entry entry) {
        String raw = entry.testId().substring(AgentContract.CLASS_SCOPED_RECORD_PREFIX.length());
        List<String> scopes = new ArrayList<>();
        for (String scope : raw.split("\\|")) {
            if (!scope.isEmpty()) {
                scopes.add(scope);
            }
        }
        return scopes;
    }

    /**
     * Null when a changed class is proven untested rather than merely unrecorded, else the first check
     * that does not hold.
     *
     * <p>The riskiest rule here: it narrows on the <em>absence</em> of coverage. It fires only when
     * all of the following hold, and forces the moment any of them cannot be established:
     *
     * <ul>
     *   <li>the daemon proved it was in the effective instrumentation scope, carries probes,
     *       declares no compile-time constant, is not Kotlin unless the inline scan and the bytes
     *       comparison both answered, which put every class carrying its code in the change,
     *       carries no class-level annotation but the compiler's own and those kept only in the
     *       class file, where no test could have learned of them, and no read resource names it;
     *   <li>the map's recorded scope is the scope in force now;
     *   <li>no capturing JVM loaded it or read its class or source file;
     *   <li>the class is absent from a trustworthy loaded-class union.
     * </ul>
     *
     * <p>Coverage proves only that nothing <em>executed</em> the class; reflection can still
     * <em>load</em> and inspect it. Absence from the union is never a rule on its own.
     */
    private static AbsenceCheck refusingAbsence(
            MapReader.Result map,
            String prefix,
            ChangeSet change,
            Collection<String> changedClassPrefixes) {
        if (!change.absenceProvable().contains(prefix)) {
            return AbsenceCheck.of(change.absenceRefused().get(prefix));
        }
        if (touched(map, prefix, changedClassPrefixes)) {
            return AbsenceCheck.LOADED_OR_READ;
        }
        Set<String> loaded = map.loadedClasses();
        if (loaded == null) {
            // No full recording run has ever produced a union, so nothing is known about loading.
            return AbsenceCheck.LOADED_CLASSES_UNRECORDED;
        }
        if (!map.unionSpeaksFor(prefix)) {
            // Outside a filtered union, absence only means nobody was looking.
            return AbsenceCheck.LOADED_CLASSES_SILENT;
        }
        for (String name : loaded) {
            // The three-argument form: presence must be matched at least as broadly as coverage,
            // or evidence of loading (e.g. a nested `Outer$Inner`) becomes permission to skip.
            if (matchesSourceFile(name, prefix, changedClassPrefixes)) {
                return AbsenceCheck.LOADED;
            }
        }
        return null;
    }

    /**
     * Whether a changed class left no trace in the map a test could depend on: no record covers
     * it, no capturing JVM touched it, and a loaded-class union that speaks for it does not hold
     * it. Unlike {@link #refusingAbsence}, no union is required: the daemon asks this only of a file of
     * nothing but {@code inline} functions whose inlining classes it found, which stand in for
     * every use of it but a run of its own class, and it has proved such a run would have fired a
     * probe. False for an unusable map.
     */
    public static boolean leftNoTrace(
            MapReader.Result map, String prefix, Collection<String> changedClassPrefixes) {
        if (!map.isUsable() || knownToMap(map.entries(), prefix, changedClassPrefixes)
                || touched(map, prefix, changedClassPrefixes)) {
            return false;
        }
        Set<String> loaded = map.loadedClasses();
        if (loaded != null && map.unionSpeaksFor(prefix)) {
            for (String name : loaded) {
                if (matchesSourceFile(name, prefix, changedClassPrefixes)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Whether a capturing JVM named the class in its first touches, on a map one capture wrote, so
     * that its shared-JVM window stands in for the coverage the map lacks. A capture records a touch
     * of every class its scope accepts in each JVM whose loads it observed, and a JVM it did not
     * fully observe carries a {@code *} touch instead; one capture is one scope, so a JVM with no
     * touch of the class never loaded or read it. A map merged from two captures may hold a JVM
     * recorded under a scope that left the class out.
     *
     * <p>Each touch must fall in a test's own window, before its JVM's first test, or between two
     * tests, where {@link #teardownOwners} adds the tests of the class whose teardown it ran in. One
     * after the JVM's last test may be a shutdown hook's, which no test runs again. In a JVM where
     * no test ran such a touch is passed over: it dates nothing, and leaves the class to the JVMs
     * that ran one. None of its tests is known to pass, so all of them run on every selecting run,
     * and the setup and teardown around them again. The name must match as coverage does: the wider
     * match a Kotlin file's read allows only selects more where it opens a window, but here it would
     * stand in for a force.
     */
    private static boolean datedByTouch(MapReader.Result map, List<MapReader.Entry> tests, String prefix,
            Collection<String> changedClassPrefixes, Collection<String> exempt) {
        if (exempt.contains(prefix)) {
            return false;
        }
        Map<String, TreeMap<Integer, MapReader.Entry>> ran = testsBySequence(map, tests);
        Set<String> ranATest = null;
        boolean named = false;
        for (MapReader.FirstTouch touch : map.firstTouches()) {
            if (AgentContract.FIRST_TOUCH_ANY.equals(touch.className())
                    || !matchesSourceFile(touch.className(), prefix, changedClassPrefixes)) {
                continue;
            }
            TreeMap<Integer, MapReader.Entry> inJvm = ran.get(touch.jvm());
            if (inJvm != null && touch.sequence() > inJvm.firstKey() && !inJvm.containsKey(touch.sequence())
                    && (inJvm.higherKey(touch.sequence()) == null || !tornDownByClasses(teardownScopes(ran, touch)))) {
                if (ranATest == null) {
                    ranATest = jvmsThatRanATest(map, tests);
                }
                if (ranATest.contains(touch.jvm())) {
                    return false;
                }
                continue;
            }
            named = true;
        }
        return named && oneCapture(map);
    }

    /**
     * The JVMs in which at least one test ran. A test that did not run (disabled, or under a
     * container that failed or was skipped by an assumption) is recorded without a pass, with no
     * duration and no class; anything else counts as run, and so does each JVM of a test the map
     * holds several records of when one of them ran.
     */
    private static Set<String> jvmsThatRanATest(MapReader.Result map, List<MapReader.Entry> tests) {
        Set<String> jvms = new HashSet<>();
        for (MapReader.Entry test : tests) {
            if (AgentContract.OUTCOME_SUCCESSFUL.equals(test.outcome()) || test.durationNanos() != 0
                    || !test.coveredClasses().isEmpty()) {
                for (MapReader.Position position : map.positionsOf(test.testId())) {
                    jvms.add(position.jvm());
                }
            }
        }
        return jvms;
    }

    /** Whether every JVM the map holds a position or a first touch of was decoded from one capture. */
    private static boolean oneCapture(MapReader.Result map) {
        Set<String> runs = new HashSet<>();
        for (MapReader.Entry entry : map.entries()) {
            for (MapReader.Position position : map.positionsOf(entry.testId())) {
                runs.add(runOf(position.jvm()));
            }
        }
        for (MapReader.FirstTouch touch : map.firstTouches()) {
            runs.add(runOf(touch.jvm()));
        }
        return runs.size() <= 1;
    }

    /** The capture a JVM id was decoded from: what precedes its worker in {@code <run>/<worker>}. */
    private static String runOf(String jvm) {
        int slash = jvm.indexOf('/');
        return slash < 0 ? jvm : jvm.substring(0, slash);
    }

    /** Whether a capturing JVM loaded the class, or read its class or source file. */
    private static boolean touched(
            MapReader.Result map, String prefix, Collection<String> changedClassPrefixes) {
        for (MapReader.FirstTouch touch : map.firstTouches()) {
            // Read as a class file without being loaded is still read: a reader depends on it.
            if (AgentContract.FIRST_TOUCH_ANY.equals(touch.className())
                    || touchMatches(touch.className(), prefix, changedClassPrefixes)) {
                return true;
            }
        }
        return false;
    }

    private static boolean knownToMap(
            List<MapReader.Entry> entries, String prefix, Collection<String> changeSet) {
        for (MapReader.Entry entry : entries) {
            for (String covered : entry.coveredClasses()) {
                if (matchesSourceFile(covered, prefix, changeSet)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The classes of {@code changedBytes} that no prefix of {@code changeSet} compiles to, by the
     * match reaches-change uses. The rest are the change set's to judge: a recompiled source moves
     * its own bytes too.
     */
    public static Set<String> bytesOnly(Collection<String> changedBytes, Collection<String> changeSet) {
        Set<String> only = new HashSet<>();
        for (String name : changedBytes) {
            boolean fromChangedSource = false;
            for (String prefix : changeSet) {
                if (matchesSourceFile(name, prefix, changeSet)) {
                    fromChangedSource = true;
                    break;
                }
            }
            if (!fromChangedSource) {
                only.add(name);
            }
        }
        return only;
    }

    /** By exact name: a test recorded these bytes only if it executed that very class. */
    private static boolean recordsAny(MapReader.Entry entry, Set<String> names) {
        if (names.isEmpty()) {
            return false;
        }
        for (String covered : entry.coveredClasses()) {
            if (names.contains(covered)) {
                return true;
            }
        }
        return false;
    }

    private static boolean recordedByAny(List<MapReader.Entry> entries, String name) {
        for (MapReader.Entry entry : entries) {
            if (entry.coveredClasses().contains(name)) {
                return true;
            }
        }
        return false;
    }

    private static boolean intersects(MapReader.Entry entry, Collection<String> prefixes) {
        for (String covered : entry.coveredClasses()) {
            for (String prefix : prefixes) {
                if (matchesSourceFile(covered, prefix, prefixes)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether the compiled class {@code className} is of the change {@code changeSet} names, as a covered class is judged. */
    public static boolean isChanged(String className, Collection<String> changeSet) {
        for (String prefix : changeSet) {
            if (matchesSourceFile(className, prefix, changeSet)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a compiled class name came from the source file this prefix denotes.
     *
     * <p>Includes {@code UtilsKt}, where Kotlin puts the top-level declarations of {@code Utils.kt}.
     */
    static boolean matchesSourceFile(String covered, String prefix) {
        String fileClass = prefix + "Kt";
        return covered.equals(prefix)
                || covered.equals(fileClass)
                || covered.startsWith(prefix + "$")
                || covered.startsWith(fileClass + "$");
    }

    /**
     * As {@link #matchesSourceFile(String, String)}, plus nested types the change set itself names.
     *
     * @param changeSet every prefix derived from this change, needed to anchor the nested rule
     */
    static boolean matchesSourceFile(String covered, String prefix, Collection<String> changeSet) {
        return matchesSourceFile(covered, prefix) || isNestedUnder(covered, prefix, changeSet);
    }

    /**
     * Whether the covered class is a nested type of a class <em>this same change</em> names.
     *
     * <p>The declaration scan cannot see nesting, so {@code Comment} nested in {@code Forbidden}
     * yields prefix {@code pkg.Comment} for class {@code pkg.Forbidden$Comment}. The outer class
     * must be in the change set, or an unrelated {@code pkg.Other$Comment} could certify it.
     *
     * <p>Here the change set is also the anchor set, so widening it is not automatically safe: an
     * added name can certify a prefix nothing covers. Widen the selection set and this one
     * separately, or not at all.
     */
    private static boolean isNestedUnder(String covered, String prefix, Collection<String> changeSet) {
        int packageEnd = prefix.lastIndexOf('.');
        // Whole packages, not prefixes of them: dev.acme must not answer for dev.acmecorp.
        if (packageEnd < 0 || packageEnd != covered.lastIndexOf('.')) {
            return false;
        }
        if (!covered.regionMatches(0, prefix, 0, packageEnd + 1)) {
            return false;
        }
        int nameStart = packageEnd + 1;
        // An empty simple name would otherwise match the empty segment of a trailing '$'.
        if (nameStart >= prefix.length()) {
            return false;
        }
        int firstDollar = covered.indexOf('$', nameStart);
        if (firstDollar < 0) {
            return false; // Top-level; the strict match above already had its chance.
        }
        // The outermost class must be one this change names, or the coverage is somebody else's.
        if (!changeSet.contains(covered.substring(0, firstDollar))) {
            return false;
        }
        // No split(): this is hot, and split compiles a Pattern and allocates on each call.
        int nameLength = prefix.length() - nameStart;
        for (int start = nameStart; start <= covered.length(); ) {
            int end = covered.indexOf('$', start);
            if (end < 0) {
                end = covered.length();
            }
            if (end - start == nameLength && covered.regionMatches(start, prefix, nameStart, nameLength)) {
                return true;
            }
            start = end + 1;
        }
        return false;
    }

    private static String join(Collection<String> values) {
        List<String> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        return String.join(", ", sorted);
    }
}
