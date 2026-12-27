package io.github.zeuspizza.yoriwake.mcp;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A git command that reads the commits and files that are there, whatever an earlier build left in the
 * clone. The plugin gives its own git commands the same settings, and a test holds the two lists together.
 */
public final class GitCommand {
    /** See {@code ChangeDetection.settings}, which says what each keeps from hiding a change. */
    public static final List<String> SETTINGS = List.of(
            "-c", "core.useReplaceRefs=false",
            "-c", "core.fsmonitor=false",
            "-c", "core.trustctime=true",
            "-c", "core.checkStat=default",
            "-c", "diff.relative=false",
            "-c", "status.showUntrackedFiles=all",
            // Else git advises against the graft file named below, among the output of each command that reads a commit.
            "-c", "advice.graftFileDeprecated=false");

    private GitCommand() {
    }

    public static ProcessBuilder in(File directory, String... arguments) {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(SETTINGS);
        command.addAll(Arrays.asList(arguments));
        ProcessBuilder git = new ProcessBuilder(command).directory(directory);
        // The file that gives commits other parents, which no setting turns off.
        git.environment().put("GIT_GRAFT_FILE", "/dev/null");
        return git;
    }
}
