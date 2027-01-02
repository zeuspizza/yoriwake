package io.github.zeuspizza.yoriwake.mcp;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * One value for the files of a module, by path and content, so that it stays the same whatever is committed,
 * amended or rebased. Each repository's files are listed once, however many modules are asked about.
 */
final class ModuleFiles {

    private static final class Listed {
        final NavigableSet<String> tracked;
        final NavigableSet<String> untracked;

        Listed(File top) throws IOException {
            tracked = new TreeSet<>(TreeState.names(top, null, "ls-files", "-z"));
            untracked = new TreeSet<>(TreeState.untracked(top, null, List.of()));
        }
    }

    private final File root;
    private final File top;
    private final Map<File, Listed> repositories = new HashMap<>();

    ModuleFiles(File root) throws IOException {
        this.root = root;
        this.top = TreeState.topOf(root).getCanonicalFile();
    }

    /**
     * {@code module} is a directory or one file below the root; untracked files below the directories
     * {@code buildOutput} names are none of it.
     */
    String digest(String module, Collection<String> buildOutput) throws IOException {
        File at = new File(root, module).getCanonicalFile();
        List<String> output = new ArrayList<>();
        for (String directory : buildOutput) {
            output.add(slashed(new File(root, directory).getCanonicalFile()) + "/");
        }
        Map<String, String> digests = new TreeMap<>();
        if (at.isFile()) {
            digests.put(at.getName(), TreeState.digest(at.getParentFile(), at.getName(), List.of()));
        } else {
            // Of a submodule around it git lists nothing in the outer repository.
            File repository = at;
            while (repository != null && !repository.equals(top) && !new File(repository, ".git").exists()) {
                repository = repository.getParentFile();
            }
            if (repository != null) {
                add(repository, at, "", output, digests);
            }
        }
        return TreeState.fingerprint(digests);
    }

    private void add(File repository, File below, String as, List<String> output, Map<String, String> digests) throws IOException {
        Listed listed = repositories.get(repository);
        if (listed == null) {
            listed = new Listed(repository);
            repositories.put(repository, listed);
        }
        String top = slashed(repository) + "/";
        String prefix = below.equals(repository) ? "" : slashed(below).substring(top.length()) + "/";
        for (String path : below(listed.tracked, prefix)) {
            add(repository, prefix, path, as, output, digests);
        }
        for (String path : below(listed.untracked, prefix)) {
            if (output.stream().noneMatch((top + path)::startsWith)) {
                add(repository, prefix, path, as, output, digests);
            }
        }
    }

    private void add(File repository, String prefix, String path, String as, List<String> output, Map<String, String> digests) throws IOException {
        File file = new File(repository, path);
        String name = as + path.substring(prefix.length());
        if (new File(file, ".git").exists() && !Files.isSymbolicLink(file.toPath())) {
            add(file.getCanonicalFile(), file.getCanonicalFile(), name.endsWith("/") ? name : name + "/", output, digests);
            return;
        }
        String digest = TreeState.digest(repository, path, output);
        // Deleted, which git goes on naming until that is committed.
        if (!digest.equals("none")) {
            digests.put(name, digest);
        }
    }

    private static Collection<String> below(NavigableSet<String> paths, String prefix) {
        return prefix.isEmpty() ? paths : paths.subSet(prefix, true, prefix + Character.MAX_VALUE, true);
    }

    private static String slashed(File file) {
        return file.getPath().replace(File.separatorChar, '/');
    }
}
