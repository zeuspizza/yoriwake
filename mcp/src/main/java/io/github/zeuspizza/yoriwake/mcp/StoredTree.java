package io.github.zeuspizza.yoriwake.mcp;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/** A {@link TreeState} kept in a file, to tell later whether the project's files are still those. */
final class StoredTree {

    final File root;
    private final List<String> buildOutput;
    private final String commit;
    final String fingerprint;

    private StoredTree(File root, Collection<String> buildOutput, String commit, String fingerprint) {
        this.root = root;
        this.buildOutput = new ArrayList<>(buildOutput);
        this.commit = commit;
        this.fingerprint = fingerprint;
    }

    StoredTree(File root, Collection<String> buildOutput, TreeState state) {
        this(root, buildOutput, state.commit(), state.fingerprint());
    }

    static StoredTree of(File root, Collection<String> buildOutput) throws IOException {
        return new StoredTree(root, buildOutput, TreeState.of(root, buildOutput));
    }

    /** The files as they are now, told as this one tells them; null when git no longer has its commit. */
    StoredTree now() throws IOException {
        TreeState state = TreeState.of(root, buildOutput, commit);
        return state == null ? null : new StoredTree(root, buildOutput, state);
    }

    /** The files as they are now, against the commit checked out now. */
    StoredTree fresh() throws IOException {
        return of(root, buildOutput);
    }

    Map<String, Object> structured() {
        return BuildQuery.map("root", root.getAbsolutePath(), "buildOutput", buildOutput, "commit", commit, "fingerprint", fingerprint);
    }

    /** Null when {@code value} is not what {@link #structured} gives. */
    static StoredTree read(Object value) {
        if (!(value instanceof Map)) {
            return null;
        }
        Map<?, ?> tree = (Map<?, ?>) value;
        if (!(tree.get("root") instanceof String && tree.get("buildOutput") instanceof List && tree.get("commit") instanceof String
                && tree.get("fingerprint") instanceof String)) {
            return null;
        }
        List<String> output = new ArrayList<>();
        ((List<?>) tree.get("buildOutput")).forEach(each -> output.add(String.valueOf(each)));
        return new StoredTree(new File((String) tree.get("root")), output, (String) tree.get("commit"), (String) tree.get("fingerprint"));
    }

    /** The object in {@code file}; null when there is none that can be read. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> readFile(File file) {
        try {
            Object value = Json.parse(Files.readString(file.toPath()));
            return value instanceof Map ? (Map<String, Object>) value : null;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /** Whole or not at all, so nobody reads half of it. */
    static void write(File file, Map<String, Object> value) throws IOException {
        Path directory = Files.createDirectories(file.getAbsoluteFile().getParentFile().toPath());
        Path part = Files.createTempFile(directory, file.getName(), ".part");
        try {
            Files.writeString(part, Json.write(value));
            Files.move(part, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(part);
        }
    }
}
