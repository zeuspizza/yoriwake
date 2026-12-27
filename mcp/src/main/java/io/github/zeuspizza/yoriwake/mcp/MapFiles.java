package io.github.zeuspizza.yoriwake.mcp;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * What this jar reads from a test task's map, as the plugin-agent contract documents it: where the
 * map is, the commit it was captured at, its records, and the tests whose recorded outcome is a
 * failure. The names and the format version repeat the contract's, since the jar carries no class
 * of the agent; a test of the plugin compares the two.
 */
public final class MapFiles {

    public static final String MAP_ROOT_DIR = "yoriwake";
    public static final int SCHEMA_VERSION = 7;
    public static final String SCHEMA_VERSION_FILE = "schema-version";
    public static final String CAPTURE_COMMIT_FILE = "capture-commit";
    public static final String COVERAGE_FILE = "coverage.tsv";
    public static final String SCOPE_FILE = "scope";
    public static final String LOADED_FILE = "loaded.txt";
    public static final String FIRST_TOUCH_FILE = "first-touch.tsv";
    public static final String RAW_DIR = "raw";
    public static final String FIRST_TOUCH_ANY = "*";
    public static final String CLASS_SCOPED_RECORD_PREFIX = "[yoriwake:class]";
    public static final String UNATTRIBUTED_RECORD_ID = "[yoriwake:unattributed]";
    public static final String OUTCOME_SUCCESSFUL = "SUCCESSFUL";
    public static final String OUTCOME_SKIPPED = "SKIPPED";
    public static final String OUTCOME_FLAKY = "FLAKY";
    static final String TEST_ID_PREFIX = "[engine:";
    /** Beside the map: each test the trial's last run of the task reported, with its result. */
    public static final String TRIAL_TESTS_FILE = "trial-tests";

    private MapFiles() {
    }

    /** The task's map directory under {@code projectCacheDir}, named as the plugin names it. */
    public static File forTask(File projectCacheDir, String taskPath) {
        return new File(new File(projectCacheDir, MAP_ROOT_DIR), sanitize(taskPath));
    }

    /** The plugin's directory name for a task path: readable, plus a hash so no two paths collide. */
    public static String sanitize(String taskPath) {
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
    public static String captureCommit(File mapDir) {
        File file = new File(mapDir, CAPTURE_COMMIT_FILE);
        try {
            return file.isFile() ? new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim() : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** Deletes the capture commit of every map under {@code mapRoot}, so the next recording run records anew. */
    public static void dropCaptureCommits(File mapRoot) {
        File[] maps = mapRoot.listFiles(File::isDirectory);
        for (File map : maps == null ? new File[0] : maps) {
            new File(map, CAPTURE_COMMIT_FILE).delete();
        }
    }

    /** One record of {@code coverage.tsv}; {@code classes} is the comma-separated field as written. */
    static final class Row {
        final String outcome;
        final long nanos;
        final String classes;
        final String id;

        Row(String outcome, long nanos, String classes, String id) {
            this.outcome = outcome;
            this.nanos = nanos;
            this.classes = classes;
            this.id = id;
        }
    }

    /** A line that is no record: the file is torn or not a map's, so nothing of it is used. */
    static final class Malformed extends IOException {
        Malformed(int line) {
            this("a malformed entry at line " + line);
        }

        Malformed(String what) {
            super(COVERAGE_FILE + " has " + what);
        }
    }

    /** Hands each record of {@code coverage} to {@code each}, one line in memory at a time: the file can pass 100 MB. */
    static void eachRow(File coverage, Consumer<Row> each) throws IOException {
        try (BufferedReader reader = Files.newBufferedReader(coverage.toPath(), StandardCharsets.UTF_8)) {
            int number = 0;
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                number++;
                if (line.isEmpty()) {
                    continue;
                }
                int first = line.indexOf('\t');
                int second = first < 0 ? -1 : line.indexOf('\t', first + 1);
                int third = second < 0 ? -1 : line.indexOf('\t', second + 1);
                if (third < 0 || line.indexOf('\t', third + 1) >= 0) {
                    throw new Malformed(number);
                }
                long nanos;
                try {
                    nanos = Long.parseLong(line.substring(first + 1, second));
                } catch (NumberFormatException e) {
                    throw new Malformed(number);
                }
                each.accept(new Row(line.substring(0, first), nanos, line.substring(second + 1, third), unescape(line.substring(third + 1))));
            }
        }
    }

    /** Every test id the map records as failed, in file order; an aborted test (a skipped assumption) is no failure. */
    public static Set<String> failures(File mapDir) throws IOException {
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
            if (outcome.equals("FAILED") && id.startsWith(TEST_ID_PREFIX)) {
                failed.add(id);
            }
        }
        return failed;
    }

    /** Lines of {@code result \t class \t name} the trial wrote for the task's last run; empty when none. */
    public static List<String> trialTests(File mapDir) throws IOException {
        File file = new File(mapDir, TRIAL_TESTS_FILE);
        return file.isFile() ? Files.readAllLines(file.toPath(), StandardCharsets.UTF_8) : List.of();
    }

    /** The contract's field escaping undone: backslash, tab, carriage return and newline. */
    static String unescape(String value) {
        if (value.indexOf('\\') < 0) {
            return value;
        }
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
