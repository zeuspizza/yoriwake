package io.github.zeuspizza.yoriwake.mcp.replay;

import io.github.zeuspizza.yoriwake.mcp.Entry;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;

/**
 * `replay`: what selection would have done on the repository's own last commits, each judged
 * against a full run of the suite at that commit. Started by the Gradle plugin's `yoriwakeReplay`,
 * which passes the build's directory, its init scripts and the plugin version, or by the Maven
 * plugin's `replay` goal, which passes how it runs Maven and HEAD's plugin configuration. With
 * `--trial`, Maven's `trial` goal has it build HEAD once instead, and judges what that build left.
 */
public final class ReplayEntry implements Entry {

    @Override
    public String name() {
        return "replay";
    }

    @Override
    public String summary() {
        return "Replays the repository's last commits: what selection would have run, and what it would have missed.";
    }

    @Override
    public int run(String[] args, PrintStream out, PrintStream err) {
        Runner.Options options = new Runner.Options();
        try {
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--project": options.project = new File(value(args, ++i)); break;
                    case "--output": options.output = new File(value(args, ++i)); break;
                    case "--commits": options.commits = number("--commits", value(args, ++i)); break;
                    case "--build-timeout": options.buildTimeoutMinutes = number("--build-timeout", value(args, ++i)); break;
                    case "--all": options.all = true; break;
                    case "--resume": options.resume = true; break;
                    case "--keep": options.keep = true; break;
                    case "--trial": options.trial = true; break;
                    case "--yes": options.yes = true; break;
                    case "--init-script": options.initScripts.add(value(args, ++i)); break;
                    case "--plugin-version": options.pluginVersion = value(args, ++i); break;
                    case "--per-setting": options.perSetting = true; break;
                    case "--catalog": options.catalog = new File(value(args, ++i)); break;
                    case "--settings": options.settings = value(args, ++i); break;
                    case "--isolated-capture-forks": options.isolatedCaptureForks = value(args, ++i); break;
                    case "--maven": maven(options).mvn = value(args, ++i); break;
                    case "--maven-version": maven(options).mavenVersion = value(args, ++i); break;
                    case "--maven-settings": maven(options).settings = new File(value(args, ++i)); break;
                    case "--maven-arg": maven(options).args.add(value(args, ++i)); break;
                    default: throw new IllegalArgumentException("unknown argument " + args[i]);
                }
            }
            if (options.project == null || options.output == null) {
                throw new IllegalArgumentException("--project and --output are required");
            }
            if (options.trial && options.maven == null) {
                throw new IllegalArgumentException("--trial is Maven's: it needs --maven and --maven-settings");
            }
            if (options.maven != null && (options.maven.mvn == null || options.maven.settings == null)) {
                throw new IllegalArgumentException("a Maven replay needs --maven and --maven-settings");
            }
            if (options.buildTimeoutMinutes != null && options.buildTimeoutMinutes < 0) {
                throw new IllegalArgumentException("--build-timeout takes minutes, 0 for no limit");
            }
            if (options.perSetting && options.catalog == null) {
                throw new IllegalArgumentException("--per-setting needs the plugin's --catalog");
            }
            if (!options.perSetting && options.settings != null) {
                throw new IllegalArgumentException("--settings picks settings for --per-setting; add --per-setting");
            }
        } catch (IllegalArgumentException e) {
            err.println("[yoriwake] replay: " + e.getMessage());
            err.println("Usage: replay --project <dir> --output <dir> [--commits N | --all] [--resume] [--keep] [--yes] [--build-timeout <minutes>]"
                    + " [--init-script <file>]... [--plugin-version <version>]"
                    + " [--per-setting --catalog <file> [--settings <a,b,...>] [--isolated-capture-forks <n>]]"
                    + " [--maven <mvn> --maven-settings <file> [--maven-version <version>] [--maven-arg <arg>]... [--trial]]");
            return 2;
        }
        // Exiting runs the shutdown hook a signal would, which writes the step in progress as unresolved.
        StopRequest.listen(System.in, () -> System.exit(130));
        try {
            Runner runner = new Runner(options, out);
            return options.trial ? runner.trial() : runner.run();
        } catch (Runner.Stop e) {
            err.println("[yoriwake] replay: " + e.getMessage());
            return e.exit;
        } catch (IOException e) {
            err.println("[yoriwake] replay: could not go on: " + e.getMessage());
            return 1;
        }
    }

    private static MavenBuild.Launch maven(Runner.Options options) {
        if (options.maven == null) {
            options.maven = new MavenBuild.Launch();
        }
        return options.maven;
    }

    private static String value(String[] args, int at) {
        if (at >= args.length) {
            throw new IllegalArgumentException(args[at - 1] + " needs a value");
        }
        return args[at];
    }

    private static int number(String option, String text) {
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(option + " takes a whole number, not " + text);
        }
    }
}
