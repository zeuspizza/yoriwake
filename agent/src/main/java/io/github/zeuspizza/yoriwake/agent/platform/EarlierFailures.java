package io.github.zeuspizza.yoriwake.agent.platform;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.contract.Tsv;
import io.github.zeuspizza.yoriwake.agent.host.HostBuild;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.NavigableSet;
import java.util.TreeSet;

/**
 * What failed in this task run's test JVMs before this one, as their {@link OutcomeJournal}s listed it.
 *
 * <p>A retry's round hands a new test JVM the failed tests alone. One that ran only because of a test
 * that is not there now would be left out, and Gradle's own retry takes a round in which nothing failed
 * for a pass.
 */
public final class EarlierFailures {

    private final NavigableSet<String> ids;
    /** Why any test may have failed, or null when {@link #ids} are all that did. */
    private final String unknown;

    private EarlierFailures(NavigableSet<String> ids, String unknown) {
        this.ids = ids;
        this.unknown = unknown;
    }

    /** Those of the run that records into {@code mapDir}, null for none; read as this test JVM starts its tests. */
    public static EarlierFailures in(File mapDir) {
        NavigableSet<String> ids = new TreeSet<>();
        if (mapDir == null) {
            return new EarlierFailures(ids, null);
        }
        if (OutcomeJournal.unwritable()) {
            return new EarlierFailures(ids, "this test JVM's journal cannot be written");
        }
        try {
            File directory = new File(new File(mapDir, AgentContract.RAW_DIR), AgentContract.OUTCOMES_DIR);
            String[] names = directory.list();
            if (names == null) {
                return new EarlierFailures(ids, directory.exists() ? directory + " cannot be listed" : null);
            }
            String build = HostBuild.current().property(AgentContract.BUILD_PROPERTY);
            for (String name : names) {
                if (OutcomeJournal.isOwn(name)) {
                    continue;
                }
                if (name.endsWith(AgentContract.JOURNAL_LOST_SUFFIX)) {
                    return new EarlierFailures(ids, name + " may lack a failure");
                }
                if (!name.endsWith(AgentContract.FAILURES_SUFFIX)) {
                    continue;
                }
                // One that ran no failing test yet, or ended without an orderly exit.
                String text = new String(Files.readAllBytes(new File(directory, name).toPath()), StandardCharsets.UTF_8);
                if (text.isEmpty()) {
                    continue;
                }
                for (String line : text.split("\n")) {
                    String[] fields = Tsv.split(line);
                    if (fields.length != 2) {
                        return new EarlierFailures(ids, name + " was cut short");
                    }
                    // Another build running this task at once has failures of its own.
                    if (fields[0].equals(build == null ? "" : build)) {
                        ids.add(fields[1]);
                    }
                }
            }
            return new EarlierFailures(ids, null);
        } catch (Throwable unreadable) {
            return new EarlierFailures(ids, "what failed earlier in this run cannot be read (" + unreadable + ")");
        }
    }

    /** Why no test may be left out, or null when that is known test by test. */
    public String unknown() {
        return unknown;
    }

    /**
     * Whether {@code id} failed, or a class or another container it is in, or an invocation of it: a
     * class whose set-up failed is handed over whole, and a parameterized test for one of its rows.
     */
    public boolean covers(String id) {
        if (unknown != null) {
            return true;
        }
        if (ids.isEmpty()) {
            return false;
        }
        for (int end = id.length(); end > 0; end = id.lastIndexOf('/', end - 1)) {
            if (ids.contains(id.substring(0, end))) {
                return true;
            }
        }
        String below = ids.ceiling(id + "/");
        return below != null && below.startsWith(id + "/");
    }
}
