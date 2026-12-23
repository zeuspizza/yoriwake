package io.github.zeuspizza.yoriwake.agent.capture;

import io.github.zeuspizza.yoriwake.agent.contract.Tsv;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The project's own directories that a read can reach under another name, under {@code
 * aliasReadsStrict}: a bind mount or a drive alias of {@code build/resources/test} is no link, so the
 * real path of what is read through it does not name the project. The host lists the directories that
 * hold classpath files the build wrote, those above them below the root, and those below them.
 */
final class InnerAliases {

    /** {@link BasicFileAttributes#fileKey()}, replaceable where no test can mount a directory. */
    interface FileKey {
        /** What identifies the directory on this machine, or null where the platform does not say (Windows). */
        Object of(Path directory) throws IOException;
    }

    static final FileKey FILE_KEY = directory -> Files.readAttributes(directory, BasicFileAttributes.class).fileKey();

    private final List<Path> directories;
    private final TouchRecorder.SameFile sameFile;
    private final FileKey fileKey;
    /** The project's directory each directory checked so far is, or none. */
    private final Map<String, Optional<Path>> known = new ConcurrentHashMap<>();
    /** {@link #directories} by file key; read on the first directory to compare. */
    private volatile Map<Object, Path> byKey;

    InnerAliases(List<Path> directories, TouchRecorder.SameFile sameFile, FileKey fileKey) {
        this.directories = directories;
        this.sameFile = sameFile;
        this.fileKey = fileKey;
    }

    /** The directories the host lists in the file at {@code path}, one escaped path a line. */
    static List<Path> listed(String path) throws IOException {
        List<Path> directories = new ArrayList<>();
        for (String line : Files.readAllLines(Paths.get(path), StandardCharsets.UTF_8)) {
            if (!line.isEmpty()) {
                directories.add(Paths.get(Tsv.unescape(line)));
            }
        }
        return directories;
    }

    /** {@code path}, a real path, by the project's own name for it; null when no directory above it is one of the project's. */
    String place(Path path) throws IOException {
        for (Path dir = path.getParent(); dir != null; dir = dir.getParent()) {
            Path own = own(dir);
            if (own != null) {
                return own.resolve(dir.relativize(path)).toString();
            }
        }
        return null;
    }

    private Path own(Path dir) throws IOException {
        Optional<Path> found = known.get(dir.toString());
        if (found == null) {
            try {
                Object key = fileKey.of(dir);
                if (key != null) {
                    found = Optional.ofNullable(byKey().get(key));
                } else {
                    // Without keys each comparison opens both directories. An alias there is a drive or a
                    // share, so only the root of a path is compared; a mounted folder is a link, resolved already.
                    found = dir.getParent() == null ? compared(dir) : Optional.empty();
                }
            } catch (NoSuchFileException gone) {
                // Deleted since the read resolved it, as a test's temporary directory is.
                return null;
            }
            known.putIfAbsent(dir.toString(), found);
        }
        return found.orElse(null);
    }

    private Map<Object, Path> byKey() {
        Map<Object, Path> keys = byKey;
        if (keys == null) {
            keys = new HashMap<>();
            for (Path directory : directories) {
                try {
                    Object key = fileKey.of(directory);
                    if (key != null) {
                        keys.putIfAbsent(key, directory);
                    }
                } catch (IOException gone) {
                    // Deleted since the host listed it: nothing is read through it.
                }
            }
            byKey = keys;
        }
        return keys;
    }

    private Optional<Path> compared(Path dir) throws IOException {
        for (Path directory : directories) {
            try {
                if (sameFile.test(dir, directory)) {
                    return Optional.of(directory);
                }
            } catch (NoSuchFileException gone) {
                // As above.
            }
        }
        return Optional.empty();
    }
}
