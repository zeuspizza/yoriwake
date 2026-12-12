package io.github.zeuspizza.yoriwake.mcp.replay;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * A launcher's request to stop: one {@code stop} line on standard input. On Windows a launcher
 * cannot signal the replay, and a replay killed outright never writes the step it was in as
 * unresolved; asked this way, it shuts down as Ctrl-C would. The end of the input asks nothing.
 */
final class StopRequest {

    static final String LINE = "stop";

    private StopRequest() {
    }

    /** Runs {@code stop} once {@code in} gives a {@code stop} line; reads on a daemon thread. */
    static Thread listen(InputStream in, Runnable stop) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                    if (LINE.equals(line.trim())) {
                        stop.run();
                        return;
                    }
                }
            } catch (IOException ignored) {
                // No input to read: nothing can ask for a stop this way.
            }
        }, "yoriwake-replay-stop-request");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }
}
