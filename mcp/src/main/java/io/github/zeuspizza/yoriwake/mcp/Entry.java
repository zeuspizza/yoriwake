package io.github.zeuspizza.yoriwake.mcp;

import java.io.PrintStream;

/** One command the jar runs, chosen by its name as the first argument. */
public interface Entry {

    /** The first argument that selects this entry. */
    String name();

    /** One line, shown when the jar is run without an entry. */
    String summary();

    /**
     * Runs the entry with the arguments after its name and returns the process's exit code. Its
     * output is its own; diagnostics go to {@code err}.
     */
    int run(String[] args, PrintStream out, PrintStream err);
}
