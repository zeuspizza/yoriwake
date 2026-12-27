package io.github.zeuspizza.yoriwake.mcp;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Held while this jar runs a build's tests, so two of its processes never do at once in one checkout.
 * The system lets go of it with the process that holds it. A build somebody starts by hand neither
 * asks for it nor waits.
 */
final class RunLock implements AutoCloseable {

    static final String FILE = "run.lock";

    /** Those this process holds: to open such a file again and close it would let go of the system's lock. */
    private static final Set<File> HELD = ConcurrentHashMap.newKeySet();

    private final File file;
    private final FileChannel channel;

    private RunLock(File file, FileChannel channel) {
        this.file = file;
        this.channel = channel;
    }

    /** The lock in {@code directory}, or null when somebody holds it. */
    static RunLock take(File directory) throws IOException {
        directory.mkdirs();
        File file = new File(directory.getCanonicalFile(), FILE);
        if (!HELD.add(file)) {
            return null;
        }
        FileChannel channel = null;
        FileLock lock = null;
        try {
            channel = FileChannel.open(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            lock = channel.tryLock();
        } finally {
            if (lock == null) {
                HELD.remove(file);
                if (channel != null) {
                    channel.close();
                }
            }
        }
        return lock == null ? null : new RunLock(file, channel);
    }

    @Override
    public void close() throws IOException {
        try {
            channel.close();
        } finally {
            HELD.remove(file);
        }
    }
}
