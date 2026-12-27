package io.github.zeuspizza.yoriwake.mcp;

import io.github.zeuspizza.yoriwake.mcp.doctor.Wizard;
import io.github.zeuspizza.yoriwake.mcp.replay.ReplayEntry;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * Runs the entry its first argument names. The plugins fork this jar as a plain Java process, so
 * a long-running entry holds no Gradle daemon or Maven session.
 */
public final class Main {

    /** Every entry the jar carries, in the order they are listed. */
    static final List<Entry> ENTRIES = List.of(new VersionEntry(), new ServeEntry(), new LookupEntry(), new DoneCheckEntry(), new HookEntry(), new ReplayEntry(), new Wizard());

    private Main() {
    }

    public static void main(String[] args) {
        System.exit(run(ENTRIES, args, utf8(new FileOutputStream(FileDescriptor.out)), utf8(new FileOutputStream(FileDescriptor.err))));
    }

    /**
     * UTF-8 whatever the platform's encoding: an MCP client reads the server's stdout as UTF-8, and
     * the plugins read a forked entry's output as UTF-8.
     */
    static PrintStream utf8(OutputStream stream) {
        return new PrintStream(stream, true, StandardCharsets.UTF_8);
    }

    /**
     * With no argument, lists the entries on {@code out} and returns 0; an unknown name lists them
     * on {@code err} and returns 2, so an entry that owns {@code out} never shares it with usage.
     */
    static int run(List<Entry> entries, String[] args, PrintStream out, PrintStream err) {
        if (args.length == 0) {
            usage(entries, out);
            return 0;
        }
        for (Entry entry : entries) {
            if (entry.name().equals(args[0])) {
                return entry.run(Arrays.copyOfRange(args, 1, args.length), out, err);
            }
        }
        err.println("Unknown entry: " + args[0]);
        usage(entries, err);
        return 2;
    }

    private static void usage(List<Entry> entries, PrintStream stream) {
        stream.println("Usage: java -jar yoriwake-mcp.jar <entry> [arguments]");
        stream.println();
        stream.println("Entries:");
        int width = entries.stream().mapToInt(e -> e.name().length()).max().orElse(0);
        for (Entry entry : entries) {
            stream.println("  " + entry.name() + " ".repeat(width - entry.name().length() + 2) + entry.summary());
        }
    }
}
