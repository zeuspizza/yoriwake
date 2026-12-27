package io.github.zeuspizza.yoriwake.mcp;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

/**
 * The project's files at one moment: the commit, and the content of each file that is not as the commit
 * has it. Without what git ignores, and without what the build tool, Kotlin and yoriwake write for
 * themselves, which is no change to a test either.
 */
final class TreeState {

    /** Directories of the build tools' own state, wherever they are; tracked files in them count. */
    private static final Set<String> OWN_STATE = Set.of(".gradle", ".yoriwake", ".kotlin", ".intellijPlatform");

    private static final long GIT_SECONDS = 120;

    private final String commit;
    /** By path from the repository's top level. */
    private final Map<String, String> digests;

    private TreeState(String commit, Map<String, String> digests) {
        this.commit = commit;
        this.digests = digests;
    }

    /**
     * The repository that holds {@code root}. {@code buildOutput} are directories below {@code root}
     * whose untracked files are no change, whether git ignores them or not.
     */
    static TreeState of(File root, Collection<String> buildOutput) throws IOException {
        File top = new File(line(root, "rev-parse", "--show-toplevel"));
        // Where the build is in it: `service/`, or nothing at the top.
        String prefix = line(root, "rev-parse", "--show-prefix");
        List<String> output = new ArrayList<>();
        for (String directory : buildOutput) {
            output.add(prefix + directory + "/");
        }
        return read(top, output);
    }

    private static TreeState read(File top, List<String> output) throws IOException {
        // None yet in a repository without a commit, where every file is untracked or added.
        byte[] head = git(top, true, "rev-parse", "--verify", "--quiet", "HEAD");
        String commit = head == null ? "" : new String(head, StandardCharsets.UTF_8).trim();
        TreeSet<String> paths = new TreeSet<>(commit.isEmpty() ? names(top, "ls-files", "-z")
                : names(top, "diff", "--name-only", "-z", "--no-renames", "--no-ext-diff", "--ignore-submodules=none", "HEAD"));
        for (String tagged : names(top, "ls-files", "-v", "-z")) {
            // Files git was told to take as unchanged, or to leave out of the checkout: its diff names neither.
            if (Character.isLowerCase(tagged.charAt(0)) || tagged.charAt(0) == 'S') {
                paths.add(tagged.substring(2));
            }
        }
        for (String path : names(top, "ls-files", "-z", "--others", "--exclude-standard")) {
            if (Arrays.stream(path.split("/")).noneMatch(OWN_STATE::contains) && output.stream().noneMatch(path::startsWith)) {
                paths.add(path);
            }
        }
        Map<String, String> digests = new TreeMap<>();
        for (String path : paths) {
            digests.put(path, digest(new File(top, path)));
        }
        return new TreeState(commit, digests);
    }

    /** The paths that are not the same in {@code other}; {@code HEAD} among them when the commit is not. */
    Set<String> movedSince(TreeState other) {
        Set<String> moved = new TreeSet<>();
        if (!commit.equals(other.commit)) {
            moved.add("HEAD");
        }
        Set<String> paths = new TreeSet<>(digests.keySet());
        paths.addAll(other.digests.keySet());
        for (String path : paths) {
            if (!String.valueOf(digests.get(path)).equals(other.digests.get(path))) {
                moved.add(path);
            }
        }
        return moved;
    }

    /**
     * Those of {@code directories}, below {@code root}, that hold a change: against this state's commit, or
     * against one of {@code commits}. All of them where git does not know such a commit.
     */
    Set<String> changedIn(File root, Collection<String> directories, Collection<String> commits) throws IOException {
        if (directories.isEmpty()) {
            return Set.of();
        }
        File top = new File(line(root, "rev-parse", "--show-toplevel"));
        Set<String> changed = new TreeSet<>(digests.keySet());
        for (String other : commits) {
            byte[] names = other.matches("[0-9a-f]+") ? git(top, true, "diff", "--name-only", "-z", "--no-renames", "--no-ext-diff", other, "--") : null;
            if (names == null) {
                return new TreeSet<>(directories);
            }
            changed.addAll(Arrays.asList(new String(names, StandardCharsets.UTF_8).split("\0")));
        }
        Set<String> holding = new TreeSet<>();
        for (String directory : directories) {
            Path module = new File(root, directory).getCanonicalFile().toPath();
            for (String path : changed) {
                if (!path.isEmpty() && new File(top.getCanonicalFile(), path).toPath().startsWith(module)) {
                    holding.add(directory);
                }
            }
        }
        return holding;
    }

    private static String digest(File file) throws IOException {
        Path path = file.toPath();
        if (Files.isSymbolicLink(path)) {
            return "link " + Files.readSymbolicLink(path);
        }
        if (Files.isDirectory(path)) {
            // A submodule, or a repository inside this one, of which git names the directory alone.
            if (!new File(file, ".git").exists()) {
                return "directory";
            }
            TreeState inside = read(file, List.of());
            return inside.commit + inside.digests;
        }
        if (!Files.isRegularFile(path)) {
            return "none";
        }
        try (InputStream in = Files.newInputStream(path)) {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1 << 16];
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                sha.update(buffer, 0, read);
            }
            StringBuilder hex = new StringBuilder(Files.isExecutable(path) ? "x" : "-");
            for (byte b : sha.digest()) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String line(File directory, String... command) throws IOException {
        // The newline that ends it alone: a path may end in a space.
        return new String(git(directory, false, command), StandardCharsets.UTF_8).replaceFirst("\\r?\\n$", "");
    }

    private static List<String> names(File directory, String... command) throws IOException {
        List<String> names = new ArrayList<>();
        for (String name : new String(git(directory, false, command), StandardCharsets.UTF_8).split("\0")) {
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        return names;
    }

    /** What git prints, or null when it fails and {@code mayFail}. */
    private static byte[] git(File directory, boolean mayFail, String... arguments) throws IOException {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(Arrays.asList(arguments));
        Process process = new ProcessBuilder(command).directory(directory).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        process.getOutputStream().close();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Thread drain = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                in.transferTo(out);
            } catch (IOException ignored) {
                // Its exit says so.
            }
        }, "yoriwake-git");
        drain.setDaemon(true);
        drain.start();
        try {
            if (!process.waitFor(GIT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("git " + arguments[0] + " did not end within " + GIT_SECONDS + " seconds");
            }
            drain.join();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("git was interrupted");
        }
        if (process.exitValue() != 0) {
            if (mayFail) {
                return null;
            }
            throw new IOException("git " + String.join(" ", arguments) + " failed (exit " + process.exitValue() + ")");
        }
        return out.toByteArray();
    }
}
