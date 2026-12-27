package io.github.zeuspizza.yoriwake.agent.platform;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.contract.Tsv;
import io.github.zeuspizza.yoriwake.agent.host.HostBuild;
import java.io.File;
import java.io.IOException;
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
            return new EarlierFailures(ids, "this test JVM can write no journal or no list of its failures");
        }
        try {
            // A test JVM that could not even mark its list as lost marked its journal so.
            String lost = lostIn(new File(new File(mapDir, AgentContract.RAW_DIR), AgentContract.OUTCOMES_DIR));
            String build = HostBuild.current().property(AgentContract.BUILD_PROPERTY);
            File directory = OutcomeJournal.failuresOf(mapDir, build);
            if (lost == null) {
                lost = lostIn(directory);
            }
            if (lost != null) {
                return new EarlierFailures(ids, lost);
            }
            for (String name : names(directory)) {
                if (OutcomeJournal.isOwn(name) || !name.endsWith(AgentContract.FAILURES_SUFFIX)) {
                    continue;
                }
                String text = new String(Files.readAllBytes(new File(directory, name).toPath()), StandardCharsets.UTF_8);
                // One that ran no failing test yet, or ended without an orderly exit.
                if (text.isEmpty()) {
                    continue;
                }
                if (!text.endsWith("\n")) {
                    return new EarlierFailures(ids, name + " was cut short");
                }
                for (String line : text.split("\n")) {
                    String[] fields = Tsv.split(line);
                    // A write that ended half way, and the next one behind it, make one line of three.
                    if (fields.length != 2) {
                        return new EarlierFailures(ids, name + " was cut short");
                    }
                    ids.add(fields[1]);
                }
            }
            return new EarlierFailures(ids, null);
        } catch (Throwable unreadable) {
            return new EarlierFailures(ids, "what failed earlier in this run cannot be read (" + unreadable + ")");
        }
    }

    /** The files in {@code directory}, none where there is no such directory; throws where they cannot be told. */
    private static String[] names(File directory) throws IOException {
        String[] names = directory.list();
        if (names == null && directory.exists()) {
            throw new IOException(directory + " cannot be listed");
        }
        return names == null ? new String[0] : names;
    }

    private static String lostIn(File directory) throws IOException {
        for (String name : names(directory)) {
            if (name.endsWith(AgentContract.JOURNAL_LOST_SUFFIX) && !OutcomeJournal.isOwn(name)) {
                return name + " may lack a failure";
            }
        }
        return null;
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
