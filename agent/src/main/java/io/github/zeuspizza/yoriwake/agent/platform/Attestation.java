package io.github.zeuspizza.yoriwake.agent.platform;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.host.HostBuild;
import io.github.zeuspizza.yoriwake.agent.select.HandOver;
import io.github.zeuspizza.yoriwake.agent.select.SelectionRun;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * What this JVM says of itself where the build expects it to run no test: what its selection was handed,
 * whether anything below an engine started, and whether a changed path was asked for. Only a result every
 * test JVM says so of may stand in for another change's.
 *
 * <p>Written as a test plan ends, and only then: a JVM that says nothing has shown nothing.
 */
public final class Attestation {

    /** This JVM's; not final for its tests alone. */
    static volatile Attestation current = new Attestation();

    private final List<SelectionRun> runs = new CopyOnWriteArrayList<>();
    // Skipped and added ones too, whose conditions, or whose class's code, have run as well.
    private volatile boolean started;
    private volatile boolean askedForAPath;

    /** Tells of a filter's run: whatever one of them was handed counts. */
    static void servedBy(SelectionRun run) {
        current.runs.add(run);
    }

    /** Tells of a test or container below an engine that started, was skipped or was added: code of its class may have run. */
    public static void sawBelowAnEngine() {
        current.started = true;
    }

    /** Tells that what runs was asked of the changed paths, whatever the answer. */
    public static void askedForAPath() {
        current.askedForAPath = true;
    }

    /** Writes what this JVM has to say, over what it said of an earlier plan. */
    public static void planFinished() {
        try {
            String directory = HostBuild.current().property(AgentContract.ATTESTATION_DIR_PROPERTY);
            if (directory != null && !directory.isEmpty()) {
                File file = new File(directory, HostBuild.current().workerId());
                Files.write(file.toPath(), current.said().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable unsaid) {
            // The build takes silence for a test that ran.
        }
    }

    String said() {
        Set<String> handed = new TreeSet<>();
        for (SelectionRun run : runs) {
            handed.add(HandOver.digest(run.inputs()));
        }
        return text(String.join(",", handed), started, askedForAPath);
    }

    /** What a file holds of a JVM handed {@code digest} that ran nothing: the one text that lets a result stand. */
    public static String ofNoTest(String digest) {
        return text(digest, false, false);
    }

    static String text(String handed, boolean started, boolean askedForAPath) {
        return "handed " + handed + "\nstarted " + started + "\nasked-for-a-path " + askedForAPath + "\n";
    }
}
