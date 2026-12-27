package io.github.zeuspizza.yoriwake.agent.order;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.engines.PlatformEvents;
import io.github.zeuspizza.yoriwake.agent.host.HostBuild;
import io.github.zeuspizza.yoriwake.agent.platform.ListenerSwitch;
import io.github.zeuspizza.yoriwake.agent.select.FailFastRank;
import io.github.zeuspizza.yoriwake.agent.select.SelectionRun;
import io.github.zeuspizza.yoriwake.agent.select.Selector;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.net.URL;
import java.net.URLConnection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.function.Function;

/**
 * {@code failFastOrder} in one test JVM: whether JUnit Jupiter's classes and methods are put in {@link
 * FailFastRank}'s order here, and why not. Loads no Jupiter class, so it can be asked before the tests
 * and where there is no Jupiter.
 *
 * <p>Order only: it reads the decision the run makes in any case, and gives every list back whole.
 */
public final class FailFastOrder {

    static final String CLASS_KEY = "junit.jupiter.testclass.order.default";
    static final String METHOD_KEY = "junit.jupiter.testmethod.order.default";

    private static final String CLASS_ORDERER = FailFastOrder.class.getPackage().getName() + ".FailFastClassOrderer";
    private static final String METHOD_ORDERER = FailFastOrder.class.getPackage().getName() + ".FailFastMethodOrderer";

    /** Where Jupiter reads its defaults when neither the launcher nor a system property sets them. */
    private static final String PROPERTIES_FILE = "junit-platform.properties";

    private static volatile SelectionRun run;
    // What the last discovery came to, and what the plans run so far did: a host may discover the tests
    // more than once, as Surefire does to find the classes it runs, and run only the last.
    private static volatile String discovered = AgentContract.ORDER_OFF_NO_JUPITER;
    private static volatile String settled;

    // Read once per discovery, not for every class.
    private static volatile Suite suite;

    /** What {@code loader}'s {@code junit-platform.properties} and the listener switch say. */
    private static final class Suite {
        private final ClassLoader loader;
        private final Properties properties = new Properties();
        private final boolean listenersOff;

        private Suite(ClassLoader loader) throws IOException {
            this.loader = loader;
            URL file = loader.getResource(PROPERTIES_FILE);
            if (file != null) {
                URLConnection opened = file.openConnection();
                opened.setUseCaches(false);
                try (InputStream in = opened.getInputStream()) {
                    properties.load(in);
                }
            }
            this.listenersOff = ListenerSwitch.here() != null;
        }

        private static Suite current() throws IOException {
            // As the JUnit Platform chooses the loader it reads that file and loads those classes with.
            ClassLoader context = Thread.currentThread().getContextClassLoader();
            ClassLoader loader = context != null ? context : ClassLoader.getSystemClassLoader();
            Suite known = suite;
            if (known == null || known.loader != loader) {
                known = new Suite(loader);
                suite = known;
            }
            return known;
        }
    }

    private FailFastOrder() {
    }

    /**
     * Has Jupiter use the orderers in this JVM, where the run asks for it, records nothing and sets no
     * order of its own. Before the host sets its own system properties, which then replace these. Never
     * throws, and loads no JUnit class: a test JVM without the JUnit Platform starts here too.
     */
    public static void install() {
        if (!requested()) {
            return;
        }
        String off;
        try {
            off = standsDown();
            // Without the type the orderers implement here, a Jupiter that a test starts in a loader of its
            // own would find an orderer it cannot load, and discover nothing.
            if (off == null && ClassLoader.getSystemResource("org/junit/jupiter/api/ClassOrderer.class") == null) {
                off = AgentContract.ORDER_OFF_NO_JUPITER;
            }
            // The suite's file too, though the orderers would yield to it: Jupiter takes an annotation such
            // as @Order for a mistake where the orderer it asks is not the one that reads it.
            if (off == null && (System.getProperty(CLASS_KEY) != null || System.getProperty(METHOD_KEY) != null
                    || suiteProperty(CLASS_KEY) != null || suiteProperty(METHOD_KEY) != null)) {
                off = AgentContract.ORDER_OFF_BUILD_ORDER;
            }
        } catch (Throwable failure) {
            off = AgentContract.ORDER_OFF_FAILED;
        }
        if (off != null) {
            settled = off;
            return;
        }
        System.setProperty(CLASS_KEY, CLASS_ORDERER);
        System.setProperty(METHOD_KEY, METHOD_ORDERER);
    }

    /** Names the run whose decision the order is read from: the one of the launcher about to discover tests. */
    public static void serves(SelectionRun current) {
        run = current;
        notedIn(current);
    }

    /** Has the record of {@code current} say what came of the order, where the run asked for it. */
    public static void notedIn(SelectionRun current) {
        if (requested()) {
            current.noteOrder(FailFastOrder::state);
        }
    }

    /** The task's launcher starts to discover tests: what an earlier discovery came to is not this one's. */
    public static void discoveryStarted() {
        discovered = AgentContract.ORDER_OFF_NO_JUPITER;
        suite = null;
    }

    /** The tests the last discovery found start to run. One plan in fail-fast order says so for the JVM. */
    public static void planStarted() {
        settled = settle(settled, discovered);
    }

    /** What {@code earlier} plans of this JVM, null for none, and one that came to {@code now} say together. */
    static String settle(String earlier, String now) {
        // A plan without Jupiter tests says nothing of the others.
        boolean stands = earlier != null
                && (AgentContract.ORDER_FAIL_FAST.equals(earlier) || AgentContract.ORDER_OFF_NO_JUPITER.equals(now));
        return stands ? earlier : now;
    }

    /** What this JVM did about the order, for the decision record; null when it was not asked. */
    public static String state() {
        return !requested() ? null : settled != null ? settled : discovered;
    }

    private static boolean requested() {
        return Boolean.parseBoolean(HostBuild.current().property(AgentContract.FAIL_FAST_ORDER_PROPERTY));
    }

    /**
     * Why this JVM keeps its order whoever asks, or null. A JVM that records comes first: the tests that
     * share a JVM with a change are told by the order the map was recorded in, so a recording in another
     * order could leave out a test that fails.
     */
    private static String standsDown() {
        if (isSet(AgentContract.RECORDS_DIR_PROPERTY)) {
            return AgentContract.ORDER_OFF_RECORDING;
        }
        if (!Boolean.parseBoolean(HostBuild.current().property(AgentContract.SELECT_PROPERTY))
                || Boolean.parseBoolean(HostBuild.current().property(AgentContract.OBSERVE_PROPERTY))
                || isSet(AgentContract.COMPLEMENT_RECORD_PROPERTY)) {
            return AgentContract.ORDER_OFF_RUNS_EVERYTHING;
        }
        // The filter may still refuse the run there, which it must do before a decision is made.
        return "true".equals(HostBuild.current().property(AgentContract.NESTED_LAUNCHER_STRICT_PROPERTY))
                ? AgentContract.ORDER_OFF_NESTED_STRICT : null;
    }

    private static boolean isSet(String property) {
        String value = HostBuild.current().property(property);
        return value != null && !value.isEmpty();
    }

    /**
     * The orderer {@code key} names in the suite's {@code junit-platform.properties}, made anew, or null
     * when it names none: these orderers are system properties, which that file cannot override.
     */
    static <T> T ofTheSuite(String key, Class<T> type) throws Exception {
        String named = suiteProperty(key);
        if (named == null) {
            return null;
        }
        Constructor<?> made = Class.forName(named, true, Suite.current().loader).getDeclaredConstructor();
        made.setAccessible(true);
        return type.cast(made.newInstance());
    }

    private static String suiteProperty(String key) throws IOException {
        String value = Suite.current().properties.getProperty(key, "").trim();
        // One that names these is no order of the suite's own, and would call itself without end.
        return value.isEmpty() || value.equals(CLASS_ORDERER) || value.equals(METHOD_ORDERER) ? null : value;
    }

    /**
     * Sorts {@code descriptors} by where {@code placed} says each stands, or leaves them as they are.
     * {@code configured} answers Jupiter's own configuration for the launcher asking.
     */
    static <D> void sort(List<? extends D> descriptors, Function<String, Optional<String>> configured,
                         Function<FailFastRank, Function<D, FailFastRank.Place>> placed) throws IOException {
        // Before anything is noted: a launcher that a test starts says nothing about the task's order.
        if (nested() || run == null) {
            return;
        }
        String off = standsDown();
        // Without its listeners yoriwake cannot tell a launcher that a test starts from the task's own.
        if (off == null && Suite.current().listenersOff) {
            off = AgentContract.ORDER_OFF_LISTENERS_OFF;
        }
        if (off == null && (setByTheBuild(configured, CLASS_KEY, CLASS_ORDERER)
                || setByTheBuild(configured, METHOD_KEY, METHOD_ORDERER))) {
            off = AgentContract.ORDER_OFF_BUILD_ORDER;
        }
        if (off != null) {
            discovered = off;
            return;
        }
        Selector.Decision decision = run.decideEarly();
        FailFastRank rank = decision == null ? null : decision.failFastRank();
        if (rank == null) {
            // Without a decision the map was replaced since, for which every test runs.
            discovered = decision == null || decision.isFullRun()
                    ? AgentContract.ORDER_OFF_RUNS_EVERYTHING : AgentContract.ORDER_OFF_FAILED;
            return;
        }
        Comparator<D> earliest = Comparator.comparing(placed.apply(rank));
        descriptors.sort(earliest);
        discovered = AgentContract.ORDER_FAIL_FAST;
    }

    /** Whether the launcher asking was started by a running test, or by another's discovery. */
    private static boolean nested() {
        return PlatformEvents.place() != PlatformEvents.Place.OUTER;
    }

    private static boolean setByTheBuild(Function<String, Optional<String>> configured, String key, String ours)
            throws IOException {
        return !ours.equals(configured.apply(key).orElse(null)) || suiteProperty(key) != null;
    }

    /** Notes that the suite's own orderer ran. */
    static void left() {
        if (!nested()) {
            discovered = AgentContract.ORDER_OFF_BUILD_ORDER;
        }
    }

    /** Notes that ranking failed, so the tests keep the order Jupiter had. */
    static void failed() {
        if (!nested()) {
            discovered = AgentContract.ORDER_OFF_FAILED;
        }
    }
}
