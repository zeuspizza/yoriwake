package io.github.zeuspizza.yoriwake.agent.platform;

import io.github.zeuspizza.yoriwake.agent.host.HostBuild;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.DECISIONS_FILE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.DECISIONS_PART_SUFFIX;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.DECISIONS_VERSION;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FORCING_KINDS_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.JVM_IDENTITY_PROPERTIES;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.JVM_NOTE_PREFIX;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LEFT_OUT_NAME_LINE_PREFIX;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.NOTE_PREFIX;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.OBSERVATION_LINE_PREFIX;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RAN_LINE_PREFIX;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.REACHED_BY_LINE_PREFIX;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.ROWS_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RULES_LINE_PREFIX;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RULES_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RULE_UNKNOWN;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RUN_TOKEN_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RUN_TOKEN_PROPERTY;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.VERSION_NOTE;
import static io.github.zeuspizza.yoriwake.agent.contract.AgentContract.WRITER_NOTE;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.contract.Tsv;
import io.github.zeuspizza.yoriwake.agent.host.AttachedLoader;
import io.github.zeuspizza.yoriwake.agent.select.Rules;
import io.github.zeuspizza.yoriwake.agent.select.Verdict;
import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the selector decided about every test it saw, and why, as a file a script can read. JUnit
 * puts a filter's reason in no artifact, and result XML shows only what ran.
 *
 * <p>TSV because the agent carries no dependencies. An output only, never read back, so it cannot
 * become a stale cache. Write failures are swallowed: this must never fail a host's build.
 */
public final class DecisionRecord {

    // Only the attached copy writes. A copy another class loader defined counts its writers from 1
    // again, so it would stage and publish under the attached copy's names: writes collided and a
    // nested launcher's record could stand as the task's. See AttachedLoader.
    private static final boolean ATTACHED = AttachedLoader.attached(DecisionRecord.class);

    // Per instance: each Platform discovery request gets its own record, so names must differ.
    private static final java.util.concurrent.atomic.AtomicLong WRITERS =
            new java.util.concurrent.atomic.AtomicLong();

    private final long writerId = WRITERS.incrementAndGet();

    // Names this JVM's parts. Not the process id alone: a system reuses one among the many test JVMs
    // of one task, and the later part would replace the earlier.
    private static final String JVM = ProcessHandle.current().pid() + "-"
            + ProcessHandle.current().info().startInstant().map(java.time.Instant::toEpochMilli).orElse(0L);

    // A record can be written more than once, and two writes must not share a staging path.
    private final java.util.concurrent.atomic.AtomicLong writes =
            new java.util.concurrent.atomic.AtomicLong();

    private static final String HEADER = "# test\tverdict\treason";

    // A filter is not promised a single thread, and a lost row would be invisible.
    private final List<Row> rows = Collections.synchronizedList(new ArrayList<Row>());

    /** Kept apart until written, because a row's rule line is computed from its verdict at exit. */
    private static final class Row {
        final String testId;
        final Verdict verdict;
        /** What a selecting run would have given the test, on an observing run; null otherwise. */
        final Verdict observed;

        Row(String testId, Verdict verdict, Verdict observed) {
            this.testId = testId;
            this.verdict = verdict;
            this.observed = observed;
        }

        /** The verdict the rules are computed for: a selecting run's, observed or not. */
        Verdict selecting() {
            return observed == null ? verdict : observed;
        }
    }

    // Facts about the whole run, such as why it ran everything, which no per-test row can carry.
    private final List<String> notes = Collections.synchronizedList(new ArrayList<String>());

    // What a report calls each test left out, by id; empty unless the build asked for it.
    private final Map<String, String[]> leftOutNames = Collections.synchronizedMap(new LinkedHashMap<String, String[]>());

    // Where the tests left out are listed for GraalVM's native test image, or null when none is made.
    private volatile NativeTestIds nativeTestIds;

    /** Has {@code ids} written with this record, a failure noted in it; null writes none. */
    void writeWith(NativeTestIds ids) {
        nativeTestIds = ids;
    }

    /** Has the record say what a report calls a test it lists as left out; see {@link LeftOutName}. */
    public void nameLeftOut(String testId, String[] fields) {
        leftOutNames.put(testId, fields);
    }

    public void add(String testId, Verdict verdict) {
        rows.add(new Row(testId, verdict, null));
    }

    /**
     * Records a test an observing run includes whatever selection decided: its row says it ran, and
     * an observation line holds {@code wouldBe}, the verdict a selecting run would have given.
     */
    public void observe(String testId, Verdict wouldBe) {
        rows.add(new Row(testId, Verdict.OBSERVING, wouldBe));
    }

    /** As {@link #note}, with several tab-separated fields; trailing null or empty ones are dropped. */
    public void noteFields(String key, String... fields) {
        int kept = fields.length;
        while (kept > 0 && (fields[kept - 1] == null || fields[kept - 1].isEmpty())) {
            kept--;
        }
        if (key == null || key.isEmpty() || kept == 0) {
            return;
        }
        String[] row = new String[kept + 1];
        row[0] = key;
        for (int index = 0; index < kept; index++) {
            row[index + 1] = fields[index] == null ? "" : fields[index];
        }
        notes.add(NOTE_PREFIX + Tsv.join(row));
    }

    /**
     * Records one whole-run fact. A null or empty value is dropped rather than written as blank,
     * because absent and empty must not share a spelling.
     */
    public void note(String key, String value) {
        if (key == null || key.isEmpty() || value == null || value.isEmpty()) {
            return;
        }
        notes.add(NOTE_PREFIX + Tsv.join(key, value));
    }

    int size() {
        return rows.size();
    }

    /**
     * Replaces any previous run's file, and writes one even when nothing was decided, so a stale
     * file from an earlier run is never left in place.
     */
    void writeTo(File dir) {
        writeTo(dir, null);
    }

    /**
     * As {@link #writeTo(File)}, with every rule behind each row when {@code rules} knows them: its
     * notes, then one rule line per row after the rows.
     */
    // Synchronized so two writes of one record never interleave.
    public synchronized void writeTo(File dir, Rules rules) {
        // Before the notes are written, since a list that cannot be is one of them; and whether or not
        // the record has a directory, which a test that replaced the system properties took away.
        if (ATTACHED) {
            listLeftOut();
        }
        if (dir == null || !ATTACHED) {
            return;
        }
        // One snapshot for both the row count and the rows, or a late row makes the declared count
        // mismatch and the reader discards the file as truncated.
        List<Row> snapshot;
        synchronized (rows) {
            snapshot = new ArrayList<Row>(rows);
        }
        StringBuilder out = new StringBuilder(HEADER).append('\n');
        // First, so a file without it is known to come from an older jar.
        out.append(NOTE_PREFIX).append(VERSION_NOTE).append('\t').append(DECISIONS_VERSION).append('\n');
        // The row count, before the rows: a kill mid-write otherwise leaves a plausible prefix.
        out.append(NOTE_PREFIX).append(ROWS_NOTE).append('\t').append(snapshot.size()).append('\n');
        // The file is one discovery request's answer, which may cover fewer tests than the task.
        out.append(NOTE_PREFIX).append(WRITER_NOTE).append('\t')
                .append(writerId).append(" of ").append(WRITERS.get()).append('\n');
        // Which run wrote this, and on which runtime: a record of what ran is used only by a later run
        // that matches both.
        String token = HostBuild.current().property(RUN_TOKEN_PROPERTY);
        if (token != null && !token.isEmpty()) {
            out.append(NOTE_PREFIX).append(Tsv.join(RUN_TOKEN_NOTE, token)).append('\n');
            for (String property : JVM_IDENTITY_PROPERTIES.split(",")) {
                out.append(NOTE_PREFIX).append(Tsv.join(JVM_NOTE_PREFIX + property, System.getProperty(property, "")))
                        .append('\n');
            }
        }
        synchronized (notes) {
            for (String note : notes) {
                out.append(note).append('\n');
            }
        }
        if (rules != null) {
            out.append(NOTE_PREFIX).append(Tsv.join(RULES_NOTE, rules.basis())).append('\n');
            out.append(NOTE_PREFIX).append(Tsv.join(FORCING_KINDS_NOTE, rules.forcingKinds())).append('\n');
        }
        for (Row row : snapshot) {
            out.append(Tsv.join(row.testId, row.verdict.inclusionToken(), row.verdict.reasonToken())).append('\n');
        }
        if (rules != null && rules.computed()) {
            for (Row row : snapshot) {
                out.append(RULES_LINE_PREFIX).append(Tsv.join(row.testId, tokensFor(rules, row))).append('\n');
            }
            for (Map.Entry<String, List<String>> named : reachedBy(rules, snapshot).entrySet()) {
                out.append(REACHED_BY_LINE_PREFIX).append(Tsv.join(named.getKey(), String.join(",", named.getValue())))
                        .append('\n');
            }
        }
        for (Row row : snapshot) {
            if (row.observed != null) {
                out.append(OBSERVATION_LINE_PREFIX)
                        .append(Tsv.join(row.testId, row.observed.inclusionToken(), row.observed.reasonToken()))
                        .append('\n');
            }
        }
        for (Row row : snapshot) {
            String ran = row.verdict.included() ? RanTests.outcome(row.testId) : null;
            if (ran != null) {
                out.append(RAN_LINE_PREFIX).append(Tsv.join(row.testId, ran)).append('\n');
            }
        }
        for (Row row : snapshot) {
            String[] names = row.verdict.included() ? null : leftOutNames.get(row.testId);
            if (names != null) {
                out.append(LEFT_OUT_NAME_LINE_PREFIX).append(Tsv.join(row.testId)).append('\t')
                        .append(Tsv.join(names)).append('\n');
            }
        }
        long pid = ProcessHandle.current().pid();
        long write = writes.incrementAndGet();
        publish(dir, DECISIONS_FILE, out.toString(), pid, write);
        // One part per writer, not per write: the latest write of a record wins.
        publish(dir, DECISIONS_FILE + "." + JVM + "-" + writerId + DECISIONS_PART_SUFFIX, out.toString(), pid, write);
    }

    /**
     * Lists the tests left out for GraalVM's native test image. Never throws: a list that cannot be
     * written is noted, for the build to say the image would lack them.
     */
    private void listLeftOut() {
        NativeTestIds ids = nativeTestIds;
        if (ids == null) {
            return;
        }
        try {
            ids.write(JVM + "-" + writerId);
        } catch (Throwable failed) {
            noteFields(AgentContract.NATIVE_TEST_IDS_NOTE, ids.dir.getPath(), String.valueOf(failed));
        }
    }

    /** Never throws: a rule that cannot be computed for one row costs that row's rules, not the record. */
    private static String tokensFor(Rules rules, Row row) {
        try {
            return rules.tokensFor(row.testId, row.selecting());
        } catch (Throwable failed) {
            return RULE_UNKNOWN;
        }
    }

    /**
     * Each row's changed classes, widest first over the rows that ran. Never throws: names that
     * cannot be computed cost the reached-by lines, not the record.
     */
    private static Map<String, List<String>> reachedBy(Rules rules, List<Row> snapshot) {
        try {
            // Sets: a test the record holds twice reaches its classes once.
            Set<String> named = new LinkedHashSet<>();
            Set<String> included = new HashSet<>();
            for (Row row : snapshot) {
                named.add(row.testId);
                if (row.verdict.included()) {
                    included.add(row.testId);
                }
            }
            return rules.widestFirst(named, included);
        } catch (Throwable failed) {
            return Collections.emptyMap();
        }
    }

    /** Writes {@code content} to {@code name} in {@code dir} by staging it and moving it into place. */
    private void publish(File dir, String name, String content, long pid, long write) {
        // Staged and moved, so a reader never sees a prefix.
        File target = new File(dir, name);
        // Staging named per JVM, writer and write: forks share the directory, and one JVM holds
        // a record per discovery request whose hooks run together. The final name is still
        // last-writer-wins, but never a blend of two writers.
        File staging = new File(
                dir, name + "." + pid + "." + writerId + "." + write + ".writing");
        try {
            Files.createDirectories(dir.toPath());
            try (Writer writer = Files.newBufferedWriter(
                    staging.toPath(), StandardCharsets.UTF_8)) {
                writer.write(content);
            }
            replace(staging, target);
        } catch (IOException | RuntimeException swallowed) {
            // Never left behind: a staging file is no record, and nothing else would delete it.
            staging.delete();
            // One line, no stack trace: this runs at shutdown in someone else's build.
            System.out.println("[yoriwake] could not write " + name + " (writer " + writerId
                    + ", write " + write + "): " + swallowed);
        }
    }

    /** Moves {@code staging} over {@code target}, atomically where the file system can. */
    static void replace(File staging, File target) throws IOException {
        try {
            moveReplacing(staging, target);
        } catch (java.nio.file.AtomicMoveNotSupportedException notAtomic) {
            // Same directory, so unexpected; a non-atomic move still beats writing in place.
            // The message says which move failed, since the two have different causes.
            try {
                Files.move(staging.toPath(), target.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException fallbackFailed) {
                throw new IOException("the non-atomic fallback move failed: " + fallbackFailed,
                        fallbackFailed);
            }
        }
    }

    /**
     * Moves {@code staging} over {@code target} atomically. Windows refuses a replace while another
     * writer's replace of the same target is in flight (access denied), or while a virus scanner
     * holds either file (a sharing violation), which POSIX never does; so a refusal is retried
     * briefly, those holds lasting milliseconds. Bounded, because this runs at shutdown. A failure
     * that waiting cannot change is not retried. Only Windows reaches the retry: the six-writer
     * test lost two of six writes there without it.
     */
    private static void moveReplacing(File staging, File target) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(staging.toPath(), target.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (java.nio.file.FileSystemException refused) {
                if (attempt == MOVE_ATTEMPTS || permanent(refused)) {
                    throw refused;
                }
                try {
                    Thread.sleep(attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw refused;
                }
            }
        }
    }

    /** A move failure no wait resolves, including the one the caller falls back from. */
    private static boolean permanent(java.nio.file.FileSystemException failure) {
        return failure instanceof java.nio.file.AtomicMoveNotSupportedException
                || failure instanceof java.nio.file.NoSuchFileException
                || failure instanceof java.nio.file.DirectoryNotEmptyException
                || failure instanceof java.nio.file.FileAlreadyExistsException
                || failure instanceof java.nio.file.NotDirectoryException;
    }

    /** At most about a fifth of a second of waiting in all: 1 + 2 + ... + 19 ms. */
    private static final int MOVE_ATTEMPTS = 20;
}
