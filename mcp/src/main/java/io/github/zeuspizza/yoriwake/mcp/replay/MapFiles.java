package io.github.zeuspizza.yoriwake.mcp.replay;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * What the replay reads from a test task's map, as the plugin-agent contract documents it: where
 * the map is, the commit it was captured at, and the tests whose recorded outcome is a failure.
 */
final class MapFiles {

    static final String MAP_ROOT_DIR = "yoriwake";
    private static final String CAPTURE_COMMIT_FILE = "capture-commit";
    private static final String COVERAGE_FILE = "coverage.tsv";
    /** Beside the map: each test the trial's last run of the task reported, with its result. */
    static final String TRIAL_TESTS_FILE = "trial-tests";

    private MapFiles() {
    }

    /** The task's map directory under {@code projectCacheDir}, named as the plugin names it. */
    static File forTask(File projectCacheDir, String taskPath) {
        return new File(new File(projectCacheDir, MAP_ROOT_DIR), sanitize(taskPath));
    }

    /** The plugin's directory name for a task path: readable, plus a hash so no two paths collide. */
    static String sanitize(String taskPath) {
        String readable = taskPath.replaceAll("^:+|:+$", "").replace(':', '-').replaceAll("[^A-Za-z0-9._-]", "_");
        if (readable.isEmpty()) {
            readable = "root";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(taskPath.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return readable + "-" + hex;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The commit the map was last captured at, or null when the map names none. */
    static String captureCommit(File mapDir) {
        File file = new File(mapDir, CAPTURE_COMMIT_FILE);
        try {
            return file.isFile() ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim() : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** Deletes the capture commit of every map under {@code mapRoot}, so the next recording run records anew. */
    static void dropCaptureCommits(File mapRoot) {
        File[] maps = mapRoot.listFiles(File::isDirectory);
        for (File map : maps == null ? new File[0] : maps) {
            new File(map, CAPTURE_COMMIT_FILE).delete();
        }
    }

    /** Every test id the map records as failed, in file order; an aborted test (a skipped assumption) is no failure. */
    static Set<String> failures(File mapDir) throws IOException {
        Set<String> failed = new LinkedHashSet<>();
        File file = new File(mapDir, COVERAGE_FILE);
        if (!file.isFile()) {
            return failed;
        }
        for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
            String[] fields = line.split("\t", -1);
            if (fields.length < 4) {
                continue;
            }
            String outcome = fields[0];
            String id = unescape(fields[fields.length - 1]);
            if (outcome.equals("FAILED") && id.startsWith("[engine:")) {
                failed.add(id);
            }
        }
        return failed;
    }

    /** Lines of {@code result \t class \t name} the trial wrote for the task's last run; empty when none. */
    static List<String> trialTests(File mapDir) throws IOException {
        File file = new File(mapDir, TRIAL_TESTS_FILE);
        return file.isFile() ? Files.readAllLines(file.toPath(), StandardCharsets.UTF_8) : List.of();
    }

    /** The contract's field escaping undone: backslash, tab, carriage return and newline. */
    static String unescape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\' || i + 1 >= value.length()) {
                out.append(c);
                continue;
            }
            char next = value.charAt(++i);
            switch (next) {
                case 't': out.append('\t'); break;
                case 'r': out.append('\r'); break;
                case 'n': out.append('\n'); break;
                case '\\': out.append('\\'); break;
                default: out.append('\\').append(next); break;
            }
        }
        return out.toString();
    }
}
