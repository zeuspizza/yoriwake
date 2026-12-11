package io.github.zeuspizza.yoriwake.mcp.replay;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * What the walk asks of the build tool at one checkout of the replay's worktree, and nothing else:
 * a query, a full recording run, a filtered re-run and what each left. The walk's rules are the
 * same whichever tool builds; only how a build is started and where it leaves its files differ.
 */
interface Build {

    /** What one build did: its exit code, the last lines it printed and how long it took. */
    final class Result {
        final int exit;
        final List<String> lines;
        final long millis;
        /** The deadline it ran past, when the replay stopped it for that; 0 otherwise. */
        final long timedOutAfter;
        /** The first line the build tool gives as its error, found in {@link #lines}. */
        private final ErrorLine errorLine;

        Result(int exit, List<String> lines, long millis, long timedOutAfter, ErrorLine errorLine) {
            this.exit = exit;
            this.lines = lines;
            this.millis = millis;
            this.timedOutAfter = timedOutAfter;
            this.errorLine = errorLine;
        }

        boolean failed() {
            return exit != 0 || timedOut();
        }

        boolean timedOut() {
            return timedOutAfter > 0;
        }

        /** The build tool's own first error line, or the last line printed; a stopped build says why. */
        String firstError() {
            if (timedOut()) {
                return timedOutMessage(timedOutAfter);
            }
            String found = errorLine.find(lines);
            if (found != null) {
                return found;
            }
            return lines.isEmpty() ? "the build printed nothing" : lines.get(lines.size() - 1).trim();
        }

        boolean printed(String text) {
            return lines.stream().anyMatch(l -> l.contains(text));
        }
    }

    /** How a build tool marks the line that says why it failed. */
    interface ErrorLine {
        String find(List<String> lines);
    }

    static String timedOutMessage(long millis) {
        return "the build ran past the replay's deadline of " + Math.max(1, Math.round(millis / 60000.0))
                + " min and was stopped (--build-timeout sets it)";
    }

    /** Where this build's maps live, one directory per test task or execution; the walk copies it whole. */
    File mapRoot();

    /** The directory of {@code task}'s map under {@link #mapRoot()}. */
    File mapDir(String task);

    /** Stops each later build that runs longer than {@code millis}; 0 lets it run. */
    void deadline(long millis);

    /** Stops the running build and everything it started; no build starts after it. */
    void stop();

    /**
     * The projects of the last build that applied their own copy of the plugin, each with that
     * copy's release; empty when none did.
     */
    Map<String, String> ownCopies() throws IOException;

    /** As a query of the commit judged from {@code base}, each answer also deciding {@code variants}. */
    Map<String, Map<String, Object>> query(String base, File out, List<String> variants) throws IOException;

    /**
     * A full, recording run of every test task in trial mode, whatever its tests do, with a
     * setting's {@code flags} on, written as Gradle properties ({@code -Pyoriwake.x=v}); a build
     * tool that takes them otherwise translates them.
     */
    Result trial(List<String> flags) throws IOException;

    /** The trial's verdict the last {@link #trial} wrote, or null when it wrote none. */
    Map<String, Object> trialJson() throws IOException;

    /** What a filtered re-run left: its build, and the per-test lines it reported. */
    final class Rerun {
        final Result result;
        /** {@code result \t class \t name} per test; null when no test ran at all, empty when its filters matched none. */
        final List<String> lines;

        Rerun(Result result, List<String> lines) {
            this.result = result;
            this.lines = lines;
        }
    }

    /**
     * The task alone, running only the tests {@code ids} name (each has a class, as
     * {@link Step#filter} needs), in trial mode so it runs and reports each test.
     */
    Rerun rerun(String task, List<String> ids) throws IOException;

    /** Called after each checkout of the worktree: what the build adds there to run. */
    void checkedOut() throws IOException;

    /** Called before each checkout of the worktree: what {@link #checkedOut} added is taken away. */
    void beforeCheckout() throws IOException;

    /** Adds the build tool and its version to the resume key. */
    void key(Map<String, Object> key, File top);

    /** The report's conditions line for the build tool, from the key {@link #key} filled. */
    void conditions(Map<String, Object> conditions, Map<String, Object> key);
}
