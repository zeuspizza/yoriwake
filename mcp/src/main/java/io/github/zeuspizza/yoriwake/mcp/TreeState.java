package io.github.zeuspizza.yoriwake.mcp;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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

    /** How many submodules are read at once. */
    private static final int SIDE_BY_SIDE = 8;

    private final String commit;
    /** By path from the repository's top level. */
    private final Map<String, String> digests;

    /** The submodules among them that are as the commit has them. */
    private final Set<String> unchanged;

    private TreeState(String commit, Map<String, String> digests, Set<String> unchanged) {
        this.commit = commit;
        this.digests = digests;
        this.unchanged = unchanged;
    }

    /**
     * The repository that holds {@code root}. {@code buildOutput} are directories below {@code root}
     * whose untracked files are no change, whether git ignores them or not.
     */
    static TreeState of(File root, Collection<String> buildOutput) throws IOException {
        return of(root, buildOutput, null);
    }

    /**
     * The files against {@code commit} instead of the one checked out, so that two states told against one
     * commit are the same exactly when the files are, whatever was committed between. Null when git no longer
     * has that commit.
     */
    static TreeState of(File root, Collection<String> buildOutput, String commit) throws IOException {
        File top = topOf(root);
        // Where the build is in it: `service/`, or nothing at the top.
        String prefix = line(root, "rev-parse", "--show-prefix");
        List<String> output = new ArrayList<>();
        for (String directory : buildOutput) {
            output.add(prefix + directory + "/");
        }
        return read(top, output, commit);
    }

    /** Where this branch left the default branches of the remotes. */
    static final class Bases {
        final Set<String> commits;
        /** Whether that is known of each remote that has one here. */
        final boolean complete;

        Bases(Set<String> commits, boolean complete) {
            this.commits = commits;
            this.complete = complete;
        }
    }

    static Bases basesOf(File root) throws IOException {
        Set<String> commits = new TreeSet<>();
        boolean complete = true;
        for (String remote : lines(git(root, false, "remote"))) {
            String head = "refs/remotes/" + remote + "/HEAD";
            // One at a time: of several, git answers for their merge, which hides an upstream behind its fork.
            byte[] of = git(root, true, "merge-base", "--all", "HEAD", head);
            if (of != null) {
                commits.addAll(lines(of));
            } else if (git(root, true, "symbolic-ref", "--quiet", head) != null) {
                // Its branch is gone, or shares no commit with this one, as in a shallow clone.
                complete = false;
            }
        }
        return new Bases(commits, complete);
    }

    private static List<String> lines(byte[] printed) {
        String text = new String(printed, StandardCharsets.UTF_8).trim();
        return text.isEmpty() ? List.of() : Arrays.asList(text.split("\\R"));
    }

    /** Whether a change of {@code path} is one of {@code module}: of a submodule around it git names that alone. */
    private static boolean belongs(Path path, Path module) {
        return path.startsWith(module) || module.startsWith(path);
    }

    /** Untracked files that are a part of the project. */
    static List<String> untracked(File top, File index, List<String> output) throws IOException {
        List<String> paths = new ArrayList<>();
        for (String path : names(top, index, "ls-files", "-z", "--others", "--exclude-standard")) {
            if (Arrays.stream(path.split("/")).noneMatch(OWN_STATE::contains) && output.stream().noneMatch(path::startsWith)
                    && !isWorktree(top, new File(top, path))) {
                paths.add(path);
            }
        }
        return paths;
    }

    /** Refused where a {@code core.worktree} left in the clone makes git answer for the files of another directory. */
    static File topOf(File directory) throws IOException {
        File top = new File(line(directory, "rev-parse", "--show-toplevel"));
        for (File each = directory.getCanonicalFile(); each != null; each = each.getParentFile()) {
            if (same(each, top)) {
                return top;
            }
        }
        throw elsewhere(directory);
    }

    private static boolean same(File directory, File top) throws IOException {
        return top.isDirectory() && Files.isSameFile(directory.toPath(), top.toPath());
    }

    private static IOException elsewhere(File directory) {
        return new IOException("git compares the files of another directory than " + directory + " (core.worktree)");
    }

    private static TreeState read(File top, List<String> output, String against) throws IOException {
        // git writes what it learnt of the files back into its index, under a lock that a user's own command
        // would run into, and that stays when git is stopped. So it gets a copy, with the time that says which
        // files it must look at again.
        String places = line(top, "rev-parse", "--show-toplevel", "--git-path", "index");
        // Two lines, but for a name with a line end in it. Another top where a submodule's own repository is
        // none, which git then passes over.
        int end = places.indexOf('\n');
        while (end >= 0 && !same(top, new File(places.substring(0, end)))) {
            end = places.indexOf('\n', end + 1);
        }
        if (end < 0) {
            throw elsewhere(top);
        }
        File index = new File(places.substring(end + 1));
        Path original = pathOf(index.isAbsolute() ? index : new File(top, index.getPath()));
        Path copy = Files.createTempDirectory("yoriwake-index").resolve("index");
        try {
            if (Files.isRegularFile(original)) {
                Files.copy(original, copy, StandardCopyOption.COPY_ATTRIBUTES);
            }
            return read(top, output, against, copy.toFile());
        } finally {
            BuildQuery.delete(copy.getParent().toFile());
        }
    }

    private static TreeState read(File top, List<String> output, String against, File index) throws IOException {
        String commit = against;
        if (commit == null) {
            // None yet in a repository without a commit, where every file is untracked or added.
            byte[] head = git(top, true, "rev-parse", "--verify", "--quiet", "HEAD");
            commit = head == null ? "" : new String(head, StandardCharsets.UTF_8).trim();
        } else if (!commit.isEmpty() && (!commit.matches("[0-9a-f]+") || git(top, true, "cat-file", "-e", commit + "^{commit}") == null)) {
            return null;
        }
        TreeSet<String> paths = new TreeSet<>(commit.isEmpty() ? names(top, index, "ls-files", "-z")
                : names(top, index, "diff", "--name-only", "-z", "--no-renames", "--no-ext-diff", "--ignore-submodules=none", commit, "--"));
        List<String> submodules = new ArrayList<>();
        // `<tag> <mode> <blob> <stage>\t<path>` each.
        for (String entry : names(top, index, "ls-files", "-v", "--stage", "-z")) {
            String path = entry.substring(entry.indexOf('\t') + 1);
            // Files git was told to take as unchanged, or to leave out of the checkout: its diff names neither.
            if (Character.isLowerCase(entry.charAt(0)) || entry.charAt(0) == 'S') {
                paths.add(path);
            }
            if (entry.startsWith("160000 ", 2) && Files.exists(pathOf(new File(top, path)).resolve(".git"))) {
                submodules.add(path);
            }
        }
        paths.addAll(untracked(top, index, output));
        Map<String, String> digests = new TreeMap<>();
        // Each submodule, whatever git says of it: an edit marked as none in it, or in one nested below a
        // `.gitmodules` that ignores it, is in no answer about this repository.
        Set<String> unchanged = new TreeSet<>();
        for (Map.Entry<String, TreeState> each : insides(top, submodules, output).entrySet()) {
            TreeState inside = each.getValue();
            digests.put(each.getKey(), inside.told());
            if (!paths.contains(each.getKey()) && inside.unchanged.containsAll(inside.digests.keySet())) {
                unchanged.add(each.getKey());
            }
        }
        for (String path : paths) {
            if (!digests.containsKey(path)) {
                digests.put(path, digest(top, path, output));
            }
        }
        return new TreeState(commit, digests, unchanged);
    }

    /** The repository checked out in {@code path}, whose build output is what {@code output} names below it. */
    private static TreeState inside(File top, String path, List<String> output) throws IOException {
        String prefix = path.endsWith("/") ? path : path + "/";
        List<String> below = new ArrayList<>();
        for (String directory : output) {
            if (directory.startsWith(prefix) && directory.length() > prefix.length()) {
                below.add(directory.substring(prefix.length()));
            }
        }
        return read(new File(top, path), below, null);
    }

    /** Side by side, as each takes a few git commands and an agent that stops waits for all of them. */
    private static Map<String, TreeState> insides(File top, List<String> submodules, List<String> output) throws IOException {
        Map<String, TreeState> found = new TreeMap<>();
        if (submodules.isEmpty()) {
            return found;
        }
        ExecutorService threads = Executors.newFixedThreadPool(Math.min(SIDE_BY_SIDE, submodules.size()), task -> {
            // One a late git holds must not keep the program from ending.
            Thread thread = new Thread(task, "yoriwake-submodule");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Map<String, Future<TreeState>> asked = new TreeMap<>();
            for (String path : submodules) {
                asked.put(path, threads.submit(() -> inside(top, path, output)));
            }
            for (Map.Entry<String, Future<TreeState>> each : asked.entrySet()) {
                found.put(each.getKey(), each.getValue().get());
            }
            return found;
        } catch (ExecutionException failed) {
            throw new IOException(failed.getCause().getMessage(), failed.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("git was interrupted");
        } finally {
            threads.shutdownNow();
        }
    }

    private String told() {
        return commit + digests;
    }

    /**
     * Another worktree of this same repository, as agents make them inside the first one: a checkout for
     * somebody else's work. One of another repository is a part of this project, as any directory.
     */
    private static boolean isWorktree(File top, File directory) throws IOException {
        return new File(directory, ".git").isFile() && commonDirectory(directory).equals(commonDirectory(top));
    }

    private static File commonDirectory(File directory) throws IOException {
        File common = new File(line(directory, "rev-parse", "--git-common-dir"));
        return (common.isAbsolute() ? common : new File(directory, common.getPath())).getCanonicalFile();
    }

    String commit() {
        return commit;
    }

    /** One value for all the files that differ from the commit, by path and content. */
    String fingerprint() {
        return fingerprint(digests);
    }

    static String fingerprint(Map<String, String> digests) {
        StringBuilder all = new StringBuilder();
        digests.forEach((path, digest) -> all.append(path).append('\0').append(digest).append('\0'));
        return hex(sha256().digest(all.toString().getBytes(StandardCharsets.UTF_8)));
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
        File top = topOf(root);
        Set<String> changed = new TreeSet<>(digests.keySet());
        changed.removeAll(unchanged);
        for (String other : commits) {
            // A submodule moved to another commit counts, whatever `.gitmodules` ignores; an edit in it is in `digests`.
            byte[] names = other.matches("[0-9a-f]+") ? git(top, true, "diff", "--name-only", "-z", "--no-renames", "--no-ext-diff", "--ignore-submodules=dirty", other, "--") : null;
            if (names == null) {
                return new TreeSet<>(directories);
            }
            changed.addAll(Arrays.asList(new String(names, StandardCharsets.UTF_8).split("\0")));
        }
        changed.remove("");
        File canonical = top.getCanonicalFile();
        List<Path> paths = new ArrayList<>();
        for (String path : changed) {
            paths.add(pathOf(new File(canonical, path)));
        }
        Set<String> holding = new TreeSet<>();
        for (String directory : directories) {
            Path module = pathOf(new File(root, directory).getCanonicalFile());
            if (paths.stream().anyMatch(path -> belongs(path, module))) {
                holding.add(directory);
            }
        }
        return holding;
    }

    static String digest(File top, String name, List<String> output) throws IOException {
        File file = new File(top, name);
        Path path = pathOf(file);
        if (Files.isSymbolicLink(path)) {
            return "link " + Files.readSymbolicLink(path);
        }
        if (Files.isDirectory(path)) {
            // A repository inside this one, of which git names the directory alone.
            return new File(file, ".git").exists() ? inside(top, name, output).told() : "directory";
        }
        if (!Files.isRegularFile(path)) {
            return "none";
        }
        try (InputStream in = Files.newInputStream(path)) {
            MessageDigest sha = sha256();
            byte[] buffer = new byte[1 << 16];
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                sha.update(buffer, 0, read);
            }
            return (Files.isExecutable(path) ? "x" : "-") + hex(sha.digest());
        }
    }

    /** Refused where Java cannot write the name, as under {@code LC_ALL=C} one with an umlaut: the file would pass for a missing one. */
    private static Path pathOf(File file) throws IOException {
        try {
            return file.toPath();
        } catch (InvalidPathException unwritable) {
            throw new IOException("Java cannot write the name of a file here (under the locale C or POSIX, set LC_ALL=C.UTF-8)", unwritable);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder hex = new StringBuilder();
        for (byte b : bytes) {
            hex.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return hex.toString();
    }

    private static String line(File directory, String... command) throws IOException {
        // The newline that ends it alone: a path may end in a space.
        return new String(git(directory, false, command), StandardCharsets.UTF_8).replaceFirst("\\r?\\n$", "");
    }

    static List<String> names(File directory, File index, String... command) throws IOException {
        List<String> names = new ArrayList<>();
        for (String name : new String(git(directory, index, false, command), StandardCharsets.UTF_8).split("\0")) {
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        return names;
    }

    /** What git prints, or null when it fails and {@code mayFail}. */
    private static byte[] git(File directory, boolean mayFail, String... arguments) throws IOException {
        return git(directory, null, mayFail, arguments);
    }

    private static byte[] git(File directory, File index, boolean mayFail, String... arguments) throws IOException {
        ProcessBuilder builder = GitCommand.in(directory, arguments).redirectError(ProcessBuilder.Redirect.DISCARD);
        // For the git this one starts in each submodule.
        builder.environment().put("GIT_OPTIONAL_LOCKS", "0");
        if (index != null) {
            builder.environment().put("GIT_INDEX_FILE", index.getPath());
        }
        Process process = builder.start();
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
