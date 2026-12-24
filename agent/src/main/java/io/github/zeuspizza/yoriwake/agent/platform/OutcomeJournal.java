package io.github.zeuspizza.yoriwake.agent.platform;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.contract.Tsv;
import io.github.zeuspizza.yoriwake.agent.host.HostBuild;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

/**
 * What this test JVM's tests and containers did, one line per event, written as it happens: a JVM
 * that is killed leaves what it did until then. The decode reads it for {@code last-run.json}.
 *
 * <p>Holds ids, statuses and the class of each throwable, never a message, a stack or a display
 * name: a test can put a secret into any of those. Never throws, so a test ends as it did without
 * it; a write that fails is said once and ends the journal.
 */
public final class OutcomeJournal {

    // This JVM's own, opened by the agent as the JVM starts; null when the host named no map directory.
    private static volatile OutcomeJournal current;

    private final File file;
    private final Map<String, Integer> numbers = new HashMap<>();
    private int last;
    // Unbuffered, and no channel: an interrupted test thread would close one.
    private FileOutputStream out;

    OutcomeJournal(File file) {
        this.file = file;
        try {
            Files.createDirectories(file.getParentFile().toPath());
            out = new FileOutputStream(file, true);
        } catch (IOException | RuntimeException e) {
            lost(e);
        }
        String build = HostBuild.current().property(AgentContract.BUILD_PROPERTY);
        write(AgentContract.JOURNAL_JVM, String.valueOf(System.currentTimeMillis()), build == null ? "" : build);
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

    /** Whether a test JVM started this one, with its own arguments: what runs here is part of that test. */
    private static boolean startedByATest(ProcessHandle self, File directory) {
        long parent = self.parent().map(ProcessHandle::pid).orElse(-1L);
        String[] journals = directory.list((dir, name) -> name.startsWith(parent + "-"));
        return journals != null && journals.length > 0;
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

    // Synchronized, since tests may run in parallel: whole lines, and each number given once.

    synchronized void planStart() {
        write(AgentContract.JOURNAL_PLAN_START);
    }

    synchronized void start(String id, boolean test) {
        numbers.put(id, ++last);
        write(AgentContract.JOURNAL_START, String.valueOf(last),
                test ? AgentContract.JOURNAL_TEST : AgentContract.JOURNAL_CONTAINER, id);
    }

    synchronized void end(String id, String status, Throwable throwable) {
        Integer number = numbers.remove(id);
        if (number == null) {
            return;
        }
        if ("FAILED".equals(status)) {
            write(AgentContract.JOURNAL_FAILURE, number.toString(), throwable == null ? "" : throwable.getClass().getName());
        }
        write(AgentContract.JOURNAL_END, number.toString(), status);
    }

    synchronized void planEnd() {
        numbers.clear();
        write(AgentContract.JOURNAL_PLAN_END);
    }

    synchronized void exit() {
        write(AgentContract.JOURNAL_EXIT, String.valueOf(System.currentTimeMillis()));
    }

    /** Gives the file up, which Windows lets nobody delete while it is open. A test JVM's own stays open until the JVM ends. */
    synchronized void close() throws IOException {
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
        System.out.println("[yoriwake] could not write " + file + ", so " + AgentContract.LAST_RUN_FILE
                + " may miss failures of this test JVM: " + e);
        try {
            if (open != null) {
                open.close();
                // A full disk still takes a new name. Without it the test running now would read as cut off.
                file.renameTo(new File(file.getPath() + AgentContract.JOURNAL_LOST_SUFFIX));
            }
        } catch (IOException ignored) {
            // Said already.
        }
    }
}
