package io.github.zeuspizza.yoriwake.mcp.replay;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * What initialising submodules in the replay's or the trial's worktree writes to the repository's
 * config, which every checkout of the repository shares: each submodule's url, active switch and
 * update mode. Noted in a state file as it is written, so a later run can put it back when this one
 * is killed or keeps its worktree, and put back once the worktree is gone.
 */
final class SubmoduleKeys {

    private static final String REPOSITORY = "repository";
    private static final String WROTE = "wrote.";
    private static final String WAS = "was.";
    /** Set when the key's submodule was checked out before its value changed. */
    private static final String HELD = "held.";

    private final File top;
    private final Properties state;
    private final File file;

    /** {@code state} is what {@code file} holds; its notes of another repository are dropped. */
    SubmoduleKeys(File top, Properties state, File file) throws IOException {
        this.top = top;
        this.state = state;
        this.file = file;
        File shared = new File(Runner.git(top, "rev-parse", "--git-common-dir").trim());
        String repository = (shared.isAbsolute() ? shared : new File(top, shared.getPath())).getCanonicalPath();
        if (!repository.equals(state.getProperty(REPOSITORY))) {
            state.stringPropertyNames().stream().filter(n -> n.startsWith(WROTE) || n.startsWith(WAS) || n.startsWith(HELD))
                    .forEach(state::remove);
            state.setProperty(REPOSITORY, repository);
        }
    }

    /** What {@code file} holds; empty when there is none. */
    static Properties load(File file) throws IOException {
        Properties state = new Properties();
        if (file.isFile()) {
            try (InputStream in = new FileInputStream(file)) {
                state.load(in);
            }
        }
        return state;
    }

    /** Whole or not at all: a later run finds the worktree and these notes by it. */
    synchronized void save() throws IOException {
        File written = new File(file.getPath() + ".tmp");
        try (Writer writer = Files.newBufferedWriter(written.toPath(), StandardCharsets.UTF_8)) {
            state.store(writer, null);
        }
        Files.move(written.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Initialises the submodules of {@code worktree} without cloning them, so what that writes is
     * noted before anything that takes time. Synchronized: a stopped trial's {@link #restore} waits
     * for the note.
     */
    synchronized void initialise(File worktree) throws IOException {
        Map<String, String> before = config();
        try {
            Runner.git(worktree, "submodule", "init");
        } finally {
            boolean noted = false;
            for (Map.Entry<String, String> now : config().entrySet()) {
                String key = now.getKey();
                String was = before.get(key);
                if (now.getValue().equals(was)) {
                    continue;
                }
                // What the key held just before is the user's, whatever an earlier note says.
                forget(key);
                if (was != null) {
                    state.setProperty(WAS + key, was);
                    if (checkedOut(key)) {
                        state.setProperty(HELD + key, "");
                    }
                }
                state.setProperty(WROTE + key, now.getValue());
                noted = true;
            }
            if (noted) {
                save();
            }
        }
    }

    /**
     * Puts back what {@link #initialise} changed. A key that holds another value by now is the
     * user's, and so is one of a submodule that a checkout of the repository checked out since, which
     * needs it. Returns whether nothing is left to put back.
     */
    synchronized boolean restore(PrintStream out, String who) {
        Map<String, String> config = config();
        boolean settled = false;
        boolean all = true;
        for (String note : state.stringPropertyNames()) {
            if (!note.startsWith(WROTE)) {
                continue;
            }
            String key = note.substring(WROTE.length());
            String was = state.getProperty(WAS + key);
            try {
                if (state.getProperty(note).equals(config.get(key)) && (state.getProperty(HELD + key) != null || !checkedOut(key))) {
                    if (was != null) {
                        Runner.git(top, "config", "--local", key, was);
                    } else {
                        Runner.git(top, "config", "--local", "--unset-all", key);
                    }
                }
                forget(key);
                settled = true;
            } catch (IOException e) {
                all = false;
                out.println("[yoriwake] " + who + ": could not put " + key + " back in the repository's config: " + e.getMessage());
            }
        }
        try {
            if (settled) {
                save();
            }
        } catch (IOException e) {
            out.println("[yoriwake] " + who + ": could not write " + file + ": " + e.getMessage());
        }
        return all;
    }

    private void forget(String key) {
        state.remove(WROTE + key);
        state.remove(WAS + key);
        state.remove(HELD + key);
    }

    /** Whether any checkout of the repository holds the submodule of {@code key} checked out. */
    private boolean checkedOut(String key) throws IOException {
        String name = key.substring("submodule.".length(), key.lastIndexOf('.'));
        for (String line : Runner.git(top, "worktree", "list", "--porcelain").split("\n")) {
            File checkout = line.startsWith("worktree ") ? new File(line.substring("worktree ".length()).trim()) : null;
            if (checkout == null || !new File(checkout, ".gitmodules").isFile()) {
                continue;
            }
            try {
                String path = Runner.git(checkout, "config", "--file", ".gitmodules", "--get", "submodule." + name + ".path").trim();
                if (new File(new File(checkout, path), ".git").exists()) {
                    return true;
                }
            } catch (IOException e) {
                // git exits 1 when this checkout's .gitmodules does not name it.
            }
        }
        return false;
    }

    /** The keys initialising a submodule writes, as the repository's own config holds them now. */
    private Map<String, String> config() {
        Map<String, String> config = new LinkedHashMap<>();
        try {
            for (String entry : Runner.git(top, "config", "--local", "-z", "--get-regexp", "^submodule\\..*\\.(url|active|update)$").split("\0")) {
                int end = entry.indexOf('\n');
                if (!entry.isEmpty()) {
                    // A key without a value reads as true.
                    config.put(end < 0 ? entry : entry.substring(0, end), end < 0 ? "true" : entry.substring(end + 1));
                }
            }
        } catch (IOException e) {
            // git exits 1 when no key matches.
        }
        return config;
    }
}
