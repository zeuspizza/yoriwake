package io.github.zeuspizza.yoriwake.agent.capture;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import io.github.zeuspizza.yoriwake.agent.host.HostBuild;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;

/** Where a {@link ProbeResult} goes once the probe has run. */
public interface ProbeReporter {

    void report(ProbeResult result);

    /**
     * Prints a result that {@linkplain ProbeResult#isFailure() went wrong}, and writes every result to
     * a file when {@link #TARGET_PROPERTY} names one.
     *
     * <p>Only what went wrong, because the host puts what a test JVM prints into a test class's result
     * file. Where nothing is to be captured, an agent that is not there is no failure: the build may
     * have turned it off, as a Gradle run that leaves tests out does.
     *
     * <p>No default file: this runs in every test JVM of a host build, which must not gain a stray file.
     */
    final class ToFile implements ProbeReporter {

        static final String TARGET_PROPERTY = "yoriwake.internal.capture.probeFile";

        private final File target;
        private final boolean capturing;

        public ToFile() {
            this(configured(TARGET_PROPERTY), configured(AgentContract.RECORDS_DIR_PROPERTY) != null);
        }

        private static File configured(String property) {
            String configured = HostBuild.current().property(property);
            return configured == null || configured.isEmpty() ? null : new File(configured);
        }

        /** {@code capturing}: whether this test JVM is to record coverage. */
        public ToFile(File target, boolean capturing) {
            this.target = target;
            this.capturing = capturing;
        }

        @Override
        public void report(ProbeResult result) {
            String line = result.render();
            if (capturing && result.isFailure()) {
                System.out.println("[yoriwake] " + line);
            }
            if (target == null) {
                return;
            }
            try {
                File parent = target.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                }
                try (FileWriter writer = new FileWriter(target, true)) {
                    writer.write(line + System.lineSeparator());
                }
            } catch (IOException | RuntimeException e) {
                // Reporting must never break the host build.
                System.out.println("[yoriwake] could not write " + target + ": " + e);
            }
        }
    }
}
