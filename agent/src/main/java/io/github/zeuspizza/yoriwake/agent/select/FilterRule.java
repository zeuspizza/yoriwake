package io.github.zeuspizza.yoriwake.agent.select;

import io.github.zeuspizza.yoriwake.agent.capture.ClassFileSupport;
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * The test-JVM selection rule, apart from the JUnit Platform it runs inside.
 *
 * <p>{@link SelectionFilter} applies it to each discovered descriptor, and offline tooling can apply
 * it to recorded runs, so both run the shipped rule rather than a copy. It lives outside the filter
 * because the filter cannot load without the JUnit Platform, which the agent jar does not carry.
 */
public final class FilterRule {

    private FilterRule() {
    }

    /**
     * Every property the decision reads, recorded into the decision record as {@code input.<name>},
     * except the test-only {@link AgentContract#AGENT_ASM_CEILING_PROPERTY}.
     *
     * <p>With these and the map it read, a recorded decision can be recomputed offline.
     */
    public static final String[] INPUTS = {
            AgentContract.SELECT_PROPERTY,
            AgentContract.CHANGED_CLASSES_PROPERTY,
            AgentContract.UNMAPPABLE_PATHS_PROPERTY,
            AgentContract.CHANGED_PATHS_PROPERTY,
            AgentContract.PROJECT_DIR_PROPERTY,
            AgentContract.ACCOUNTED_PROPERTY,
            AgentContract.ABSENCE_PROVABLE_PROPERTY,
            AgentContract.ABSENCE_REFUSED_PROPERTY,
            AgentContract.OWN_TEST_CLASSES_PROPERTY,
            AgentContract.EXEMPT_TEST_CLASSES_PROPERTY,
            AgentContract.CHANGED_BYTES_PROPERTY,
            AgentContract.METADATA_UNCHANGED_PROPERTY,
            AgentContract.METADATA_ABSENCE_PROVABLE_PROPERTY,
            AgentContract.MOVED_FILES_PROPERTY,
            AgentContract.CHANGED_JARS_PROPERTY,
            AgentContract.MISS_DIRECTORIES_PROPERTY,
            AgentContract.LINES_ONLY_PROPERTY,
            AgentContract.IGNORED_PATHS_PROPERTY,
            AgentContract.IGNORES_CASE_PROPERTY,
            AgentContract.REFUSED_PROPERTY,
            AgentContract.REFUSED_KIND_PROPERTY,
            AgentContract.CLASS_GRANULARITY_PROPERTY,
            AgentContract.ALWAYS_RUN_PROPERTY,
            AgentContract.DEPENDS_ON_TESTS_PROPERTY,
            AgentContract.NARROW_PLAIN_RUNNERS_PROPERTY,
            AgentContract.MODE_PROPERTY,
            AgentContract.UNION_FILTER_PROPERTY,
    };

    /**
     * The inputs that can grow with the change set, which the daemon hands over in {@link
     * AgentContract#CHANGE_SET_FILE} rather than as properties.
     */
    public static final Set<String> CHANGE_SET_INPUTS = Collections.unmodifiableSet(new HashSet<>(
            Arrays.asList(
                    AgentContract.CHANGED_CLASSES_PROPERTY,
                    AgentContract.UNMAPPABLE_PATHS_PROPERTY,
                    AgentContract.CHANGED_PATHS_PROPERTY,
                    AgentContract.ABSENCE_PROVABLE_PROPERTY,
                    AgentContract.ABSENCE_REFUSED_PROPERTY,
                    AgentContract.OWN_TEST_CLASSES_PROPERTY,
                    AgentContract.EXEMPT_TEST_CLASSES_PROPERTY,
                    AgentContract.CHANGED_BYTES_PROPERTY,
                    AgentContract.METADATA_UNCHANGED_PROPERTY,
                    AgentContract.METADATA_ABSENCE_PROVABLE_PROPERTY,
                    AgentContract.MOVED_FILES_PROPERTY,
                    AgentContract.CHANGED_JARS_PROPERTY,
                    AgentContract.MISS_DIRECTORIES_PROPERTY,
                    AgentContract.LINES_ONLY_PROPERTY,
                    AgentContract.IGNORES_CASE_PROPERTY,
                    AgentContract.IGNORED_PATHS_PROPERTY,
                    AgentContract.BASE_FLAG_PROPERTY)));

    /**
     * The decision's inputs as the daemon meant them: {@code system}, with every name in {@link
     * #CHANGE_SET_INPUTS} answered from the file {@link AgentContract#CHANGE_SET_FILE_PROPERTY}
     * names, when it is set.
     *
     * <p>A named file that cannot be read whole is a refusal, so the run executes everything: its
     * change set is unknown, and an empty one would narrow.
     */
    public static UnaryOperator<String> resolveInputs(UnaryOperator<String> system) {
        String path = system.apply(AgentContract.CHANGE_SET_FILE_PROPERTY);
        if (path == null || path.isEmpty()) {
            return system;
        }
        Properties read = null;
        String failure;
        try {
            read = changeSetProperties(new File(path));
            failure = read == null ? "it was cut short" : null;
        } catch (Exception e) {
            failure = e.toString();
        }
        if (failure == null) {
            Properties file = read;
            return name -> CHANGE_SET_INPUTS.contains(name) ? file.getProperty(name) : system.apply(name);
        }
        String refusal = "the change set in " + path + " could not be read (" + failure + ")";
        return name -> {
            if (CHANGE_SET_INPUTS.contains(name)) {
                return null;
            }
            String own = system.apply(AgentContract.REFUSED_PROPERTY);
            // A refusal the daemon already made keeps its own reason and kind.
            if (own != null && !own.isEmpty()) {
                return system.apply(name);
            }
            if (AgentContract.REFUSED_PROPERTY.equals(name)) {
                return refusal;
            }
            if (AgentContract.REFUSED_KIND_PROPERTY.equals(name)) {
                return AgentContract.CHANGE_SET_UNREADABLE_KIND;
            }
            return system.apply(name);
        };
    }

    /** Everything a change-set file holds, the lists only the decode reads included; null when it was cut short. */
    public static Properties changeSetProperties(File file) throws IOException {
        String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        if (!text.endsWith(AgentContract.CHANGE_SET_END + "\n")) {
            return null;
        }
        Properties read = new Properties();
        read.load(new StringReader(text));
        return read;
    }

    /**
     * Which map {@code mapDir} holds: its capture commit, schema version and digest, each {@code -}
     * when absent. A recording removes the last two before it writes anything else, so a map being
     * rewritten has another identity too.
     */
    public static String mapIdentity(File mapDir) {
        List<String> parts = new ArrayList<>();
        for (String name : Arrays.asList(AgentContract.CAPTURE_COMMIT_FILE,
                AgentContract.MAP_SCHEMA_VERSION_FILE, AgentContract.MAP_DIGEST_FILE)) {
            String part = "-";
            try {
                part = new String(Files.readAllBytes(new File(mapDir, name).toPath()), StandardCharsets.UTF_8)
                        .trim().replaceAll("\\s+", ":");
            } catch (Exception absent) {
                // Absent or unreadable: a map that has it differs.
            }
            parts.add(part);
        }
        return String.join(",", parts);
    }

    /**
     * {@code inputs} refusing when {@code mapDir} no longer holds the map its change set was computed
     * for, as after another build recorded one there; else {@code inputs} itself. Asked after the map
     * was read, so a map replaced before or during that read is seen.
     */
    public static UnaryOperator<String> refuseAnotherMap(UnaryOperator<String> inputs, File mapDir) {
        String expected = orEmpty(inputs, AgentContract.CHANGE_SET_MAP_PROPERTY);
        if (expected.isEmpty() || refusalFrom(inputs) != null
                || (mapDir != null && expected.equals(mapIdentity(mapDir)))) {
            return inputs;
        }
        return name -> AgentContract.REFUSED_PROPERTY.equals(name)
                ? "the map changed after the change set was computed for it"
                : AgentContract.REFUSED_KIND_PROPERTY.equals(name)
                        ? AgentContract.CHANGE_SET_STALE_KIND
                        : inputs.apply(name);
    }

    /**
     * Engines that run nothing once any test they discovered is excluded, so selection never
     * excludes one of their tests. Kotest 5 executes its own list of the specs it discovered, not
     * the filtered plan: with one spec left out the task runs no test at all and still passes.
     * JUnit Jupiter, Vintage, the Platform Suite, the TestNG engine, Spock, jqwik and ArchUnit each
     * ran the rest when one class was left out, so they are not here.
     */
    private static final Set<String> ENGINES_THAT_RUN_EVERYTHING = Set.of("kotest");

    /** Whether this test runs on one of {@link #ENGINES_THAT_RUN_EVERYTHING}, at any depth. */
    public static boolean engineRunsEverything(String id) {
        for (String engine : ENGINES_THAT_RUN_EVERYTHING) {
            if (id.contains("[engine:" + engine + "]")) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code com.acme.FlakyTest} or {@code com.acme.FlakyTest.method}, the name an always-run pattern
     * is matched against, from a unique id: the source is absent for dynamic tests and the display
     * name is not something to match against. Null for an id that names no class. One parser for the
     * filter and for a query that decides pins without a descriptor.
     */
    public static String nameOf(String uniqueId) {
        String type = null;
        String method = null;
        for (String[] segment : segments(uniqueId)) {
            String kind = segment[0];
            if ("class".equals(kind) || "nested-class".equals(kind)) {
                type = segment[1];
            } else if ("method".equals(kind) || "test-template".equals(kind)) {
                // `foo(java.lang.String)` -- the parameter list is not something a user would write.
                String value = segment[1];
                int paren = value.indexOf('(');
                method = paren < 0 ? value : value.substring(0, paren);
            }
        }
        if (type == null) {
            return null;
        }
        return method == null ? type : type + "." + method;
    }

    /**
     * A unique id's segments as {@code [type, value]}, from the form the Platform prints:
     * {@code [type:value]} joined by {@code /}, each value percent-encoded where it holds one of
     * those characters, and decoded here.
     */
    public static List<String[]> segments(String uniqueId) {
        List<String[]> found = new ArrayList<>();
        if (!uniqueId.startsWith("[") || !uniqueId.endsWith("]")) {
            return found;
        }
        for (String body : uniqueId.substring(1, uniqueId.length() - 1).split("]/\\[", -1)) {
            int colon = body.indexOf(':');
            found.add(colon < 0 ? new String[] {body, ""}
                    : new String[] {body.substring(0, colon), decode(body.substring(colon + 1))});
        }
        return found;
    }

    private static String decode(String value) {
        if (value.indexOf('%') < 0) {
            return value;
        }
        try {
            return java.net.URLDecoder.decode(value.replace("+", "%2B"), "UTF-8");
        } catch (Exception malformed) {
            return value;
        }
    }

    /** The {@code <class>=<check>} entries of {@link AgentContract#ABSENCE_REFUSED_PROPERTY}, by class. */
    private static Map<String, String> absenceRefused(UnaryOperator<String> property) {
        Map<String, String> refused = new HashMap<>();
        for (String entry : splitProperty(property, AgentContract.ABSENCE_REFUSED_PROPERTY)) {
            int at = entry.lastIndexOf('=');
            if (at > 0) {
                refused.put(entry.substring(0, at), entry.substring(at + 1));
            }
        }
        return refused;
    }

    /** The decision a test JVM makes from these properties and this map. */
    public static Selector.Decision decisionFrom(UnaryOperator<String> property, File mapDir) {
        return decisionFrom(property, mapDir, System.getProperty("java.specification.version"));
    }

    /** The change set these properties hold, judged for {@code testJvmSpecification}, null for none. */
    public static ChangeSet changeSetFrom(UnaryOperator<String> property, String testJvmSpecification) {
        return ChangeSet.of(
                        splitProperty(property, AgentContract.CHANGED_CLASSES_PROPERTY),
                        splitProperty(property, AgentContract.UNMAPPABLE_PATHS_PROPERTY))
                .withAccountedFor(Boolean.parseBoolean(orEmpty(property, AgentContract.ACCOUNTED_PROPERTY)))
                .withAbsenceProvable(splitProperty(property, AgentContract.ABSENCE_PROVABLE_PROPERTY))
                .withAbsenceRefused(absenceRefused(property))
                .withOwnTestClasses(splitProperty(property, AgentContract.OWN_TEST_CLASSES_PROPERTY))
                .withExemptTestClasses(splitProperty(property, AgentContract.EXEMPT_TEST_CLASSES_PROPERTY))
                .withChangedBytes(splitProperty(property, AgentContract.CHANGED_BYTES_PROPERTY))
                .withMetadata(splitProperty(property, AgentContract.METADATA_UNCHANGED_PROPERTY),
                        splitProperty(property, AgentContract.METADATA_ABSENCE_PROVABLE_PROPERTY))
                .withMovedFiles(movedFiles(property))
                .withChangedJars(escapedList(property, AgentContract.CHANGED_JARS_PROPERTY),
                        escapedList(property, AgentContract.MISS_DIRECTORIES_PROPERTY))
                .withLinesOnly(splitProperty(property, AgentContract.LINES_ONLY_PROPERTY))
                .withIgnoredPaths(ignoredPaths(orEmpty(property, AgentContract.IGNORED_PATHS_PROPERTY)))
                .withLetterCase(Boolean.parseBoolean(orEmpty(property, AgentContract.IGNORES_CASE_PROPERTY))
                        ? LetterCase.IGNORED : LetterCase.TOLD_APART)
                .withBaseFlag(property.apply(AgentContract.BASE_FLAG_PROPERTY))
                // Answers before the map or change set is consulted, so a refused run cannot be
                // narrowed by a later rule.
                .withDaemonRefusal(refusalFrom(property))
                .withTestJvmUnsupported(ClassFileSupport.testJvmUnsupported(
                        testJvmSpecification,
                        property.apply(AgentContract.AGENT_ASM_CEILING_PROPERTY)));
    }

    /**
     * The same decision, judging {@code testJvmSpecification} as the test JVM's Java version; null
     * judges none, for a caller that is not the test JVM and cannot know it.
     */
    public static Selector.Decision decisionFrom(
            UnaryOperator<String> property, File mapDir, String testJvmSpecification) {
        ChangeSet change = changeSetFrom(property, testJvmSpecification);
        MapReader.Result map = MapReader.read(mapDir, property.apply(AgentContract.UNION_FILTER_PROPERTY));
        Strictness strictness = Strictness.of(property.apply(AgentContract.MODE_PROPERTY));
        Selector.Decision decision = Selector.decide(map, change, Collections.<String>emptyList(), strictness);
        if (strictness != Strictness.SAFE && !decision.isFullRun()) {
            // The map is already read, so the second decision costs no parse.
            decision.attachSafe(Selector.decide(map, change, Collections.<String>emptyList(), Strictness.SAFE));
        }
        // After the decision and apart from it, so recording every rule cannot change what runs.
        try {
            // Unset, not empty: a daemon that refused before it had a change set sets no classes.
            boolean changeKnown = property.apply(AgentContract.CHANGED_CLASSES_PROPERTY) != null;
            decision.attach(Selector.rules(map, change, changeKnown));
        } catch (Throwable failure) {
            decision.attach(Rules.notComputed(AgentContract.RULES_FAILED,
                    Collections.<Selector.Decision.FullRunKind>emptyList()));
        }
        // After the decision too, and never read by it: the order cannot change what runs.
        if (Boolean.parseBoolean(orEmpty(property, AgentContract.FAIL_FAST_ORDER_PROPERTY))) {
            try {
                decision.attach(FailFastRank.of(map, decision));
            } catch (Throwable failure) {
                // No rank: the tests keep the order they had.
            }
        }
        return decision;
    }

    /**
     * One test's verdict, as {@link SelectionFilter} records it. Covers the run-wide state, the
     * selector's own reasons and what optimistic mode left out; pins, declared dependencies, class rounding, whole-class runners and
     * complement runs need the descriptor, so the caller decides them.
     */
    public static Verdict verdictFor(UnaryOperator<String> property, Selector.Decision decision,
                                     String id, boolean isTest) {
        if (refusalFrom(property) != null) {
            return Verdict.DAEMON_REFUSED;
        }
        if (!Boolean.parseBoolean(orEmpty(property, AgentContract.SELECT_PROPERTY))) {
            return Verdict.SELECTION_NOT_REQUESTED;
        }
        if (decision.isFullRun()) {
            return Verdict.FULL_RUN;
        }
        if (engineRunsEverything(id)) {
            return Verdict.ENGINE_RUNS_EVERYTHING;
        }
        Selector.Decision.Reason reason = reasonOf(decision, id, isTest);
        // Leaving out every listed test of a vintage runner prunes it, and with it the tests it
        // reports only while it runs.
        if (reason == Selector.Decision.Reason.SKIPPED && decision.reportsAtRunTime(id)) {
            return Verdict.CLASS_RUNS_WHOLE;
        }
        Selector.Decision safe = decision.safe();
        if (reason == Selector.Decision.Reason.SKIPPED && safe != null
                && reasonOf(safe, id, isTest) != Selector.Decision.Reason.SKIPPED) {
            return Verdict.LOOSENED;
        }
        return Verdict.of(reason);
    }

    // `reasonForTest`, not `reasonFor`: Spock reports a data-driven feature as a test, and its own
    // record describes none of the work its iterations did.
    public static Selector.Decision.Reason reasonOf(
            Selector.Decision decision, String id, boolean isTest) {
        return isTest ? decision.reasonForTest(id) : decision.subtreeReason(id);
    }

    /** The reason {@code verdict} was reached for: the selector's, unless the test failed earlier in this run. */
    public static Selector.Decision.Reason reasonOf(
            Selector.Decision decision, String id, boolean isTest, Verdict verdict) {
        return verdict == Verdict.NOT_KNOWN_TO_PASS ? Selector.Decision.Reason.NOT_KNOWN_TO_PASS
                : reasonOf(decision, id, isTest);
    }

    public static String refusalFrom(UnaryOperator<String> property) {
        String reason = orEmpty(property, AgentContract.REFUSED_PROPERTY);
        return reason.isEmpty() ? null : reason;
    }

    private static String orEmpty(UnaryOperator<String> property, String name) {
        String value = property.apply(name);
        return value == null ? "" : value;
    }

    /** The paths of an {@link AgentContract#IGNORED_PATHS_PROPERTY} value, without their entries. */
    public static List<String> ignoredPaths(String raw) {
        List<String> paths = new ArrayList<>();
        for (String item : raw.split(",")) {
            int tab = item.lastIndexOf('\t');
            String path = tab < 0 ? item : item.substring(0, tab);
            if (!path.isEmpty()) {
                paths.add(unescape(path));
            }
        }
        return paths;
    }

    /** One change-set list item as the daemon meant it: {@code %2C} and {@code %25} back to {@code ,} and {@code %}. */
    public static String unescape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            if (value.startsWith("%2C", index)) {
                out.append(',');
                index += 2;
            } else if (value.startsWith("%25", index)) {
                out.append('%');
                index += 2;
            } else {
                out.append(value.charAt(index));
            }
        }
        return out.toString();
    }

    /**
     * The {@link AgentContract#MOVED_FILES_PROPERTY} files as the daemon named them: untrimmed, since
     * a name may start or end with a space and the daemon writes none around the commas.
     */
    public static List<String> movedFiles(UnaryOperator<String> property) {
        return escapedList(property, AgentContract.MOVED_FILES_PROPERTY);
    }

    /** A comma-separated property whose items the daemon escaped, as written, untrimmed. */
    public static List<String> escapedList(UnaryOperator<String> property, String name) {
        List<String> values = new ArrayList<>();
        for (String item : orEmpty(property, name).split(",")) {
            if (!item.isEmpty()) {
                values.add(unescape(item));
            }
        }
        return values;
    }

    private static List<String> splitProperty(UnaryOperator<String> property, String name) {
        String raw = orEmpty(property, name);
        List<String> values = new ArrayList<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                values.add(trimmed);
            }
        }
        return values;
    }
}
