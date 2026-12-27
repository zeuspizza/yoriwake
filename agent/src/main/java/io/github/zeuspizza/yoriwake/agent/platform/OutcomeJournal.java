package io.github.zeuspizza.yoriwake.agent.platform;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.contract.Tsv;
import io.github.zeuspizza.yoriwake.agent.host.HostBuild;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What this test JVM's tests and containers did, one line per event, written as it happens: a JVM
 * that is killed leaves what it did until then. The decode reads it for {@code last-run.json}.
 *
 * <p>Holds ids, statuses and the class of each throwable, never a message, a stack or a display
 * name: a test can put a secret into any of those. Never throws, so a test ends as it did without
 * it; a write that fails is said once and ends the journal.
 *
 * <p>One runner's run is the task's: the first to write owns the journal for the JVM's life, and what
 * another reports from inside it adds nothing. The Platform's TestNG engine reports to both listeners,
 * and a plain test may start a Platform launcher. Nothing here may load a JUnit Platform class.
 */
public final class OutcomeJournal {

    private static final String FAILED = "FAILED";
    private static final String PLATFORM = "";

    // This JVM's own, opened by the agent as the JVM starts; null when the host named no map directory.
    private static volatile OutcomeJournal current;

    private final File file;
    private final File failures;
    private FileOutputStream failuresOut;
    /** What failed and is yet to come in {@link #failures}, as after a write the full disk refused. */
    private final List<String> unwritten = new ArrayList<>();
    /** Whether a failure is not even in {@link #unwritten}. */
    private boolean missed;
    private final String build;
    private final Map<String, Integer> numbers = new HashMap<>();
    private int last;
    // Unbuffered, and no channel: an interrupted test thread would close one.
    private FileOutputStream out;

    /** The runner that owns the journal: {@link #PLATFORM} or a plain one's name; null until one writes. */
    private String owner;
    private boolean planOpen;
    private boolean unseen;
    /** What the build declares per test, until it is written; null on a run that was refused. */
    private String declared;
    /** A plain runner's tests in progress, in the order they started. */
    private final List<Open> open = new ArrayList<>();

    OutcomeJournal(File file) {
        this.file = file;
        HostBuild host = HostBuild.current();
        String build = host.property(AgentContract.BUILD_PROPERTY);
        this.build = build == null ? "" : build;
        this.failures = listFor(file, build);
        try {
            Files.createDirectories(file.getParentFile().toPath());
            out = new FileOutputStream(file, true);
        } catch (IOException | RuntimeException e) {
            lost(e);
        }
        if (host.property(AgentContract.REFUSED_PROPERTY) == null) {
            // Read before any test runs, which may replace the system properties.
            String entries = host.property(AgentContract.DEPENDS_ON_TESTS_PROPERTY);
            declared = entries == null ? "" : entries;
        }
        write(AgentContract.JOURNAL_JVM, String.valueOf(System.currentTimeMillis()), this.build);
        openFailures();
    }

    /** Where the test JVMs of {@code build}'s run list what failed. */
    static File failuresOf(File mapDir, String build) {
        return new File(mapDir, AgentContract.FAILURES_DIR + "-" + (build == null ? "" : build));
    }

    private static File listFor(File journal, String build) {
        String name = journal.getName();
        int suffix = name.lastIndexOf(AgentContract.JOURNAL_SUFFIX);
        String jvm = suffix < 0 ? name : name.substring(0, suffix);
        // Up from <map>/raw/outcomes/<journal>.
        File mapDir = journal.getParentFile().getParentFile().getParentFile();
        return new File(failuresOf(mapDir, build), jvm + AgentContract.FAILURES_SUFFIX);
    }

    /** Opens this JVM's journal, and has its shutdown close it. Called once, by the agent's premain. */
    public static void open() {
        try {
            String mapDir = HostBuild.current().property(AgentContract.MAP_DIR_PROPERTY);
            if (mapDir == null || mapDir.isEmpty()) {
                return;
            }
            File directory = new File(new File(mapDir, AgentContract.RAW_DIR), AgentContract.OUTCOMES_DIR);
            ProcessHandle self = ProcessHandle.current();
            if (startedByATest(self, directory)) {
                return;
            }
            // Not the process id alone: a system reuses one among the many test JVMs of one task.
            String jvm = self.pid() + "-" + self.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(0L);
            OutcomeJournal journal = new OutcomeJournal(new File(directory, jvm + AgentContract.JOURNAL_SUFFIX));
            Runtime.getRuntime().addShutdownHook(new Thread(journal::exit));
            current = journal;
        } catch (Throwable ignored) {
            // The run's own report then says what this file would have.
        }
    }

    /** More processes above a test JVM than any build has. */
    private static final int MAX_ANCESTORS = 32;

    /** When a process started; one that does not say counts as started last, and so as nobody's parent. */
    private static long startOf(ProcessHandle process) {
        return process.info().startInstant().map(java.time.Instant::toEpochMilli).orElse(Long.MAX_VALUE);
    }

    /**
     * Whether a test JVM started this one with its own arguments, itself or through a shell script: what
     * runs here is part of that test.
     */
    static boolean startedByATest(ProcessHandle self, File directory) {
        String[] journals = directory.list();
        if (journals == null || journals.length == 0) {
            return false;
        }
        ProcessHandle below = self;
        for (int depth = 0; depth < MAX_ANCESTORS; depth++) {
            ProcessHandle above = below.parent().orElse(null);
            // Windows keeps the pid of a parent that ended, which another process can have by now: one that
            // started later is no parent, and following it could go round in a circle.
            if (above == null || startOf(above) > startOf(below)) {
                return false;
            }
            below = above;
            String jvm = above.pid() + "-";
            for (String journal : journals) {
                if (journal.startsWith(jvm)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Writes this JVM's events to {@code journal} from here on, null for none; returns what they went to. */
    static OutcomeJournal use(OutcomeJournal journal) {
        OutcomeJournal before = current;
        current = journal;
        return before;
    }

    public static void planStarted() {
        OutcomeJournal journal = current;
        if (journal != null) {
            journal.planStart();
        }
    }

    public static void started(String id, boolean test) {
        OutcomeJournal journal = current;
        if (journal != null) {
            journal.start(id, test);
        }
    }

    /** {@code throwable} is what it failed with, or null; only its class is kept. */
    public static void finished(String id, String status, Throwable throwable) {
        OutcomeJournal journal = current;
        if (journal != null) {
            journal.end(id, status, throwable);
        }
    }

    public static void planFinished() {
        OutcomeJournal journal = current;
        if (journal != null) {
            journal.planEnd();
        }
    }

    // What a runner off the Platform reports, under its name. Its events come through statics, those
    // of a run a test starts too, and it may give neither the start of its run nor each test's.

    public static void testStarted(String runner, String id) {
        OutcomeJournal journal = current;
        if (journal != null) {
            journal.plainStart(runner, id);
        }
    }

    /** The open test {@code id} failed or was aborted, and has yet to finish; one not open ended with that. */
    public static void testNotPassed(String runner, String id, String status, Throwable throwable) {
        OutcomeJournal journal = current;
        if (journal != null) {
            journal.plainNotPassed(runner, id, status, throwable);
        }
    }

    /** {@code status} is null for a test that ended as {@link #testNotPassed} said, or else passed. */
    public static void testFinished(String runner, String id, String status, Throwable throwable) {
        OutcomeJournal journal = current;
        if (journal != null) {
            journal.plainEnd(runner, id, status, throwable);
        }
    }

    /** A class, or what stands for it, failed as a whole. No runner says when one starts. */
    public static void containerFailed(String runner, String id, Throwable throwable) {
        OutcomeJournal journal = current;
        if (journal != null) {
            journal.plainContainerFailed(runner, id, throwable);
        }
    }

    /** The runner said its run starts, before any set-up; not every one does. */
    public static void runStarted(String runner) {
        OutcomeJournal journal = current;
        if (journal != null) {
            journal.plainRunStart(runner);
        }
    }

    /** The runner said its run is over; a test it starts later takes that back. */
    public static void runFinished(String runner) {
        OutcomeJournal journal = current;
        if (journal != null) {
            journal.plainRunEnd(runner);
        }
    }

    /**
     * Whether this test JVM cannot write its journal or its list of failures, as one before it then could
     * not say what failed in it.
     */
    static boolean unwritable() {
        OutcomeJournal journal = current;
        return journal != null && journal.isLost();
    }

    /** Whether {@code name} is of a file this test JVM's journal wrote. */
    static boolean isOwn(String name) {
        OutcomeJournal journal = current;
        if (journal == null) {
            return false;
        }
        String own = journal.failures.getName();
        return name.startsWith(own.substring(0, own.length() - AgentContract.FAILURES_SUFFIX.length()) + ".");
    }

    /** What fails in this test JVM may reach no listener of yoriwake's, so no later one may leave a test out. */
    static void failuresUnheard() {
        OutcomeJournal journal = current;
        if (journal != null) {
            journal.loseFailures("a failure of this test JVM may go unheard");
        }
    }

    /** {@code runner} may run tests here that never reach the journal. */
    public static void unseen(String runner) {
        OutcomeJournal journal = current;
        if (journal != null) {
            if (AgentContract.RUNNER_JUNIT4.equals(runner)) {
                // Its classes may be left out by what they are, unlike plain TestNG's.
                journal.loseFailures("a failure of plain JUnit 4 may go unheard");
            }
            journal.markUnseen(runner);
        }
    }

    // Synchronized, since tests may run in parallel: whole lines, and each number given once.

    synchronized void planStart() {
        if (owns(PLATFORM)) {
            planOpen = true;
            write(AgentContract.JOURNAL_PLAN_START);
        }
    }

    synchronized void start(String id, boolean test) {
        if (platformRuns()) {
            numbers.put(id, begin(id, test));
        }
    }

    synchronized void end(String id, String status, Throwable throwable) {
        remember(id, status);
        Integer number = numbers.remove(id);
        if (number != null) {
            end(number, status, throwable);
        }
    }

    synchronized void planEnd() {
        if (platformRuns()) {
            numbers.clear();
            planOpen = false;
            write(AgentContract.JOURNAL_PLAN_END);
        }
    }

    private boolean platformRuns() {
        return owner == null || owner.equals(PLATFORM);
    }

    private int begin(String id, boolean test) {
        write(AgentContract.JOURNAL_START, String.valueOf(++last),
                test ? AgentContract.JOURNAL_TEST : AgentContract.JOURNAL_CONTAINER, id);
        return last;
    }

    private void end(int number, String status, Throwable throwable) {
        if (FAILED.equals(status) || AgentContract.JOURNAL_RETRIED.equals(status)) {
            write(AgentContract.JOURNAL_FAILURE, String.valueOf(number), throwable == null ? "" : throwable.getClass().getName());
        }
        write(AgentContract.JOURNAL_END, String.valueOf(number), status);
    }

    /**
     * Whether what {@code runner} reports is the task's. Another runner's reports come from inside the
     * owner's run while a plan of the Platform or a plain test is open; where neither is, nothing says
     * whose they are, and the journal says so.
     */
    private boolean owns(String runner) {
        if (owner == null) {
            owner = runner;
        }
        if (owner.equals(runner)) {
            return true;
        }
        if (owner.equals(PLATFORM) ? !planOpen : open.isEmpty()) {
            markUnseen(runner.equals(PLATFORM) ? "junit-platform" : runner);
        }
        return false;
    }

    synchronized void markUnseen(String runner) {
        if (!unseen) {
            unseen = true;
            write(AgentContract.JOURNAL_UNSEEN, runner);
        }
    }

    /** As {@link #owns}, and opens the run where it is over or was never said to start. */
    private boolean runs(String runner) {
        if (!owns(runner)) {
            return false;
        }
        if (!planOpen) {
            planOpen = true;
            write(AgentContract.JOURNAL_PLAN_START, runner);
            sayDeclared();
        }
        return true;
    }

    private void sayDeclared() {
        if (declared != null) {
            write(AgentContract.JOURNAL_DEPENDS_ON, declared);
            declared = null;
        }
    }

    synchronized void plainStart(String runner, String id) {
        if (!runs(runner)) {
            return;
        }
        Open around = openHere(null);
        if (around != null && around.id.equals(id)) {
            // One notifier handed it on to another, as JUnit 4's adapter for suite() does.
            around.again++;
            return;
        }
        // One that starts on the thread of an open test is of a run that test started.
        boolean nested = around != null;
        open.add(new Open(id, Thread.currentThread(), nested ? 0 : begin(id, true)));
    }

    synchronized void plainNotPassed(String runner, String id, String status, Throwable throwable) {
        remember(id, status);
        if (!runs(runner)) {
            return;
        }
        Open test = opened(id);
        if (test == null) {
            if (!nested(id)) {
                end(begin(id, true), status, throwable);
            }
        } else {
            test.notPassed(status, throwable);
        }
    }

    synchronized void plainEnd(String runner, String id, String status, Throwable throwable) {
        remember(id, status);
        if (!runs(runner)) {
            return;
        }
        Open test = opened(id);
        if (test == null) {
            if (status != null && !nested(id)) {
                end(begin(id, true), status, throwable);
            }
            return;
        }
        if (test.again > 0) {
            test.again--;
            if (status != null && !AgentContract.OUTCOME_SUCCESSFUL.equals(status)) {
                test.notPassed(status, throwable);
            }
            return;
        }
        open.remove(test);
        if (test.number == 0) {
            return;
        }
        // What its own run left open ended with it.
        open.removeIf(other -> other.number == 0 && other.thread == test.thread);
        if (status != null) {
            end(test.number, status, throwable);
        } else {
            end(test.number, test.status == null ? AgentContract.OUTCOME_SUCCESSFUL : test.status, test.throwable);
        }
    }

    synchronized void plainContainerFailed(String runner, String id, Throwable throwable) {
        remember(id, FAILED);
        if (runs(runner) && !nested(id)) {
            end(begin(id, false), FAILED, throwable);
        }
    }

    synchronized void plainRunStart(String runner) {
        runs(runner);
    }

    synchronized void plainRunEnd(String runner) {
        if (owner == null) {
            // Every class was left out: a run all the same, unlike that of a JVM that ended before its first test.
            runs(runner);
        }
        // With a test open it is the end of a run that test started, or not all of this one ended.
        if (planOpen && runner.equals(owner) && open.isEmpty()) {
            planOpen = false;
            write(AgentContract.JOURNAL_PLAN_END);
        }
    }

    /** The open test {@code id}: the innermost on this thread, else one another thread started. */
    private Open opened(String id) {
        Open here = openHere(id);
        if (here != null) {
            return here;
        }
        return open.stream().filter(test -> test.id.equals(id)).findFirst().orElse(null);
    }

    /** The innermost test open on this thread, of {@code id} where it is given. */
    private Open openHere(String id) {
        for (int i = open.size() - 1; i >= 0; i--) {
            Open test = open.get(i);
            if (test.thread == Thread.currentThread() && (id == null || test.id.equals(id))) {
                return test;
            }
        }
        return null;
    }

    /**
     * Whether {@code id}, which never started, is of a run that the test open on this thread started. A
     * failure of that test's own class, as of a method that runs after it, is not.
     */
    private boolean nested(String id) {
        Open test = openHere(null);
        return test != null && (test.number == 0 || !classOf(test.id).equals(classOf(id)));
    }

    private static String classOf(String id) {
        int method = id.indexOf("]/[method:");
        return method < 0 ? id : id.substring(0, method + 1);
    }

    synchronized void exit() {
        // Where the runner never says that its run ended, the host does: Gradle, of plain JUnit 4. Of the
        // Platform too, whose plans say it themselves.
        HostBuild host = HostBuild.current();
        if (host.runFinished() && Boolean.parseBoolean(host.property(AgentContract.JUNIT4_HOOK_PROPERTY))) {
            plainRunEnd(AgentContract.RUNNER_JUNIT4);
        }
        write(AgentContract.JOURNAL_EXIT, String.valueOf(System.currentTimeMillis()));
        endFailures();
    }

    /**
     * Lists {@code id} for the run's later test JVMs where it failed. Whoever reported it: one too many
     * only runs a test. An attempt its own framework runs again is no failure.
     */
    private void remember(String id, String status) {
        if (!FAILED.equals(status)) {
            return;
        }
        try {
            unwritten.add(id);
        } catch (Throwable outOfMemory) {
            missed = true;
        }
        writeFailures();
    }

    /** Whether the list was opened. Before any test, as one may install a security manager that refuses it. */
    private boolean openFailures() {
        if (failuresOut == null) {
            try {
                Files.createDirectories(failures.getParentFile().toPath());
                failuresOut = new FileOutputStream(failures, true);
            } catch (Throwable e) {
                return false;
            }
        }
        return true;
    }

    private boolean writeFailures() {
        if (!openFailures()) {
            return false;
        }
        try {
            StringBuilder lines = new StringBuilder();
            for (String id : unwritten) {
                lines.append(Tsv.join(build, id)).append('\n');
            }
            failuresOut.write(lines.toString().getBytes(StandardCharsets.UTF_8));
            unwritten.clear();
            return true;
        } catch (Throwable e) {
            // Out of memory or a full disk: tried again, last as the JVM ends.
            return false;
        }
    }

    /** Leaves the list to later test JVMs, none where nothing failed, or the mark that it lacks a failure. */
    private void endFailures() {
        boolean written = unwritten.isEmpty() || writeFailures();
        if (missed || !written) {
            loseFailures("could not write " + failures);
            return;
        }
        closeFailures();
        try {
            if (failures.length() == 0) {
                failures.delete();
            }
        } catch (Throwable refused) {
            // An empty list says the same.
        }
    }

    private void closeFailures() {
        FileOutputStream open = failuresOut;
        failuresOut = null;
        try {
            if (open != null) {
                open.close();
            }
        } catch (Throwable ignored) {
            // Each write was made at once.
        }
    }

    /** Leaves the mark under which no later test JVM of the run leaves a test out. */
    synchronized void loseFailures(String why) {
        // Windows renames no open file.
        closeFailures();
        File mark = new File(failures.getPath() + AgentContract.JOURNAL_LOST_SUFFIX);
        try {
            // A full disk still takes a new name.
            if (mark.exists() || failures.renameTo(mark)) {
                return;
            }
            new FileOutputStream(mark, true).close();
        } catch (Throwable e) {
            // The journal's own mark says the same, where it is not lost already.
            if (out != null) {
                lost(new IOException(why, e));
            }
        }
    }

    synchronized boolean isLost() {
        return out == null || !openFailures();
    }

    /** Gives the file up, which Windows lets nobody delete while it is open. A test JVM's own stays open until the JVM ends. */
    synchronized void close() throws IOException {
        closeFailures();
        FileOutputStream open = out;
        out = null;
        if (open != null) {
            open.close();
        }
    }

    private void write(String... fields) {
        if (out == null) {
            return;
        }
        try {
            out.write((Tsv.join(fields) + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Throwable e) {
            // An exhausted heap too: thrown on, it would end a test that had already ended.
            lost(e);
        }
    }

    private void lost(Throwable e) {
        FileOutputStream open = out;
        out = null;
        try {
            System.out.println("[yoriwake] could not write " + file + ", so " + AgentContract.LAST_RUN_FILE
                    + " may miss failures of this test JVM: " + e);
        } catch (Throwable ignored) {
            // As below.
        }
        try {
            if (open != null) {
                open.close();
                // A full disk still takes a new name. Without it the test running now would read as cut off.
                file.renameTo(new File(file.getPath() + AgentContract.JOURNAL_LOST_SUFFIX));
            }
        } catch (Throwable ignored) {
            // Out of memory again, or refused by a security manager: thrown on, it would reach the test.
        }
    }

    /** A plain runner's test in progress. */
    private static final class Open {
        final String id;
        final Thread thread;
        /** What its start gave; 0 for one of a run the test open on its thread started, never written. */
        final int number;
        /** How many further starts of it were heard, each of which gets an end of its own. */
        int again;
        String status;
        Throwable throwable;

        Open(String id, Thread thread, int number) {
            this.id = id;
            this.thread = thread;
            this.number = number;
        }

        /** The first failure stays, and only a failure takes an assumption's place. */
        void notPassed(String ended, Throwable thrown) {
            if (status == null || FAILED.equals(ended) && !FAILED.equals(status)) {
                status = ended;
                throwable = thrown;
            }
        }
    }
}
