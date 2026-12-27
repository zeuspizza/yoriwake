package io.github.zeuspizza.yoriwake.mcp;

import java.io.File;
import java.io.OutputStream;
import java.io.PrintStream;

/**
 * {@code done-check}: the answer of {@link DoneCheck} on the command line. Exits 0 when the tests the
 * change needs ran and passed, 1 when not, and 2 when that could not be judged.
 */
final class DoneCheckEntry implements Entry {

    @Override
    public String name() {
        return "done-check";
    }

    @Override
    public String summary() {
        return "Runs the tests the change needs in every test task, and says whether they pass [--json] [--project <dir>].";
    }

    @Override
    public int run(String[] args, PrintStream out, PrintStream err) {
        File start = new File(".");
        boolean json = false;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--json")) {
                json = true;
            } else if (args[i].equals("--project") && i + 1 < args.length) {
                start = new File(args[++i]);
            } else if (args[i].startsWith("--project=")) {
                start = new File(args[i].substring("--project=".length()));
            } else {
                err.println("Unknown argument: " + args[i]);
                return 2;
            }
        }
        // The build's output is dropped here: the answer holds its last lines, marked as the build's.
        BuildQuery build = BuildQuery.find(start, DoneCheck.TIMEOUT_MILLIS, new PrintStream(OutputStream.nullOutputStream()));
        DoneCheck.Result result = DoneCheck.run(build);
        out.print(json ? Json.write(result.structured()) + "\n" : result.text());
        return result.exitCode();
    }
}
