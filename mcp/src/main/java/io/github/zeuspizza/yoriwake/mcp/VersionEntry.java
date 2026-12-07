package io.github.zeuspizza.yoriwake.mcp;

import java.io.PrintStream;

/** Prints the version of the plugin this jar was bundled with. */
final class VersionEntry implements Entry {

    @Override
    public String name() {
        return "version";
    }

    @Override
    public String summary() {
        return "Prints the version of the plugin this jar came with.";
    }

    @Override
    public int run(String[] args, PrintStream out, PrintStream err) {
        String version = Main.class.getPackage().getImplementationVersion();
        // Run from classes rather than the jar, there is no manifest to read it from.
        out.println(version == null ? "unknown" : version);
        return 0;
    }
}
