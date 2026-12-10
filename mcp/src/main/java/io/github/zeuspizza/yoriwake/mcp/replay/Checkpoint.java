package io.github.zeuspizza.yoriwake.mcp.replay;

import io.github.zeuspizza.yoriwake.mcp.Json;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The replay's rows on disk, one JSON line per finished step after a first line holding the run's
 * key. A run that dies keeps every row it finished; a resume continues it only under the same key,
 * since two sets of conditions in one report would be two experiments read as one.
 */
final class Checkpoint implements AutoCloseable {

    static final String ROWS_FILE = "replay.jsonl";
    static final String LOCK_FILE = "replay.lock";

    /** A resume or second run refused, with why. */
    static final class Refused extends Exception {
        Refused(String message) {
            super(message);
        }
    }

    private final File rows;
    private final RandomAccessFile lockFile;
    private final FileLock lock;

    private Checkpoint(File rows, RandomAccessFile lockFile, FileLock lock) {
        this.rows = rows;
        this.lockFile = lockFile;
        this.lock = lock;
    }

    /**
     * Opens {@code output} for a run under {@code key}: a fresh run starts the file over, a resume
     * requires the same key. Holds the directory's lock until {@link #close}, so a second run, or a
     * resume of a run still going, is refused rather than interleaving rows.
     */
    static Checkpoint open(File output, Map<String, Object> key, boolean resume) throws IOException, Refused {
        if (!output.isDirectory() && !output.mkdirs()) {
            throw new IOException("could not create " + output);
        }
        File lockPath = new File(output, LOCK_FILE);
        RandomAccessFile lockFile = new RandomAccessFile(lockPath, "rw");
        FileLock lock;
        try {
            lock = lockFile.getChannel().tryLock();
        } catch (IOException | java.nio.channels.OverlappingFileLockException e) {
            // Held by this process already, or not lockable: either way, not this run's to write.
            lock = null;
        }
        if (lock == null) {
            String holder;
            try {
                holder = new String(Files.readAllBytes(lockPath.toPath()), StandardCharsets.UTF_8).trim();
            } catch (IOException e) {
                // Windows locks are mandatory: the holder's pid cannot be read while it holds the lock.
                holder = "";
            }
            lockFile.close();
            throw new Refused("another replay is writing to " + output + " (process " + (holder.isEmpty() ? "unknown" : holder) + ")");
        }
        FileChannel channel = lockFile.getChannel();
        channel.truncate(0);
        channel.write(java.nio.ByteBuffer.wrap(Long.toString(ProcessHandle.current().pid()).getBytes(StandardCharsets.UTF_8)));
        Checkpoint checkpoint = new Checkpoint(new File(output, ROWS_FILE), lockFile, lock);
        try {
            if (resume) {
                checkpoint.requireKey(key);
            } else {
                Map<String, Object> first = new LinkedHashMap<>();
                first.put("key", key);
                Files.write(checkpoint.rows.toPath(), (Json.write(first) + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException | Refused | RuntimeException e) {
            checkpoint.close();
            throw e;
        }
        return checkpoint;
    }

    @SuppressWarnings("unchecked")
    private void requireKey(Map<String, Object> key) throws IOException, Refused {
        if (!rows.isFile()) {
            throw new Refused("there is no replay to resume in " + rows.getParentFile());
        }
        List<String> lines = Files.readAllLines(rows.toPath(), StandardCharsets.UTF_8);
        Map<String, Object> stored = lines.isEmpty() ? null : (Map<String, Object>) ((Map<String, Object>) Json.parse(lines.get(0))).get("key");
        if (stored == null) {
            throw new Refused(rows + " has no key, so it cannot be resumed");
        }
        List<String> differs = new ArrayList<>();
        for (String name : key.keySet()) {
            if (!String.valueOf(key.get(name)).equals(String.valueOf(stored.get(name)))) {
                differs.add(name + " was " + stored.get(name) + ", is " + key.get(name));
            }
        }
        if (!differs.isEmpty()) {
            throw new Refused("the replay in " + rows.getParentFile() + " ran under other conditions, so resuming it would mix two experiments: "
                    + String.join("; ", differs) + ". Start it again without --resume.");
        }
    }

    /** Every row in step order; a later row for a step replaces an earlier one, as a resumed attempt does. */
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> rows() throws IOException {
        List<Map<String, Object>> finished = new ArrayList<>();
        List<String> lines = Files.readAllLines(rows.toPath(), StandardCharsets.UTF_8);
        for (String line : lines.subList(Math.min(1, lines.size()), lines.size())) {
            if (line.isBlank()) {
                continue;
            }
            Map<String, Object> row = (Map<String, Object>) Json.parse(line);
            finished.removeIf(r -> r.get("step").equals(row.get("step")));
            finished.add(row);
        }
        return finished;
    }

    /** Appends one row, flushed to disk before the next step starts. */
    void append(Map<String, Object> row) throws IOException {
        Files.write(rows.toPath(), (Json.write(row) + "\n").getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.APPEND, StandardOpenOption.SYNC);
    }

    @Override
    public void close() throws IOException {
        try {
            lock.release();
        } finally {
            lockFile.close();
        }
    }
}
