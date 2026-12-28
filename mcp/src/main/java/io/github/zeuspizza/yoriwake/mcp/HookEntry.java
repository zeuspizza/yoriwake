package io.github.zeuspizza.yoriwake.mcp;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * {@code hook}: what the plugin for a coding agent calls as a session starts and as the agent stops, with
 * the agent's own JSON on its input. Prints one JSON object or nothing, and exits 0 whatever happens but a
 * wrong argument: a hook that fails must not hold anybody.
 */
final class HookEntry implements Entry {

    /** Below the ten seconds the plugin's hooks.json allows, after which the agent's program drops the answer. */
    static final long TIMEOUT_MILLIS = 8_000;

    private final InputStream in;
    private final long timeoutMillis;

    HookEntry() {
        this(System.in, TIMEOUT_MILLIS);
    }

    HookEntry(InputStream in, long timeoutMillis) {
        this.in = in;
        this.timeoutMillis = timeoutMillis;
    }

    @Override
    public String name() {
        return "hook";
    }

    @Override
    public String summary() {
        return "Called by the coding agents' plugin: session-start or stop, --jar <file> --project <dir> --data <dir>.";
    }

    @Override
    public int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length != 7 || !(args[0].equals("stop") || args[0].equals("session-start"))
                || !args[1].equals("--jar") || !args[3].equals("--project") || !args[5].equals("--data")) {
            err.println("Usage: hook <session-start|stop> --jar <file> --project <dir> --data <dir>");
            return 2;
        }
        boolean stop = args[0].equals("stop");
        FutureTask<Map<String, Object>> answer = new FutureTask<>(() -> answer(stop, new File(args[2]), new File(args[4]), new File(args[6])));
        Thread thread = new Thread(answer, "yoriwake-hook");
        thread.setDaemon(true);
        thread.start();
        Map<String, Object> said;
        try {
            said = answer.get(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException slow) {
            ProcessHandle.current().descendants().forEach(ProcessHandle::destroyForcibly);
            said = failure("it took longer than " + timeoutMillis / 1000 + " seconds");
        } catch (ExecutionException failed) {
            said = failure(failed.getCause() instanceof IOException ? failed.getCause().getMessage() : String.valueOf(failed.getCause()));
        } catch (InterruptedException e) {
            said = failure("it was interrupted");
        }
        // The session's start holds nobody, and the stop after it says what is wrong.
        if (said != null && stop) {
            out.println(Json.write(said));
        }
        return 0;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> answer(boolean stop, File jar, File project, File data) throws IOException {
        Object input = Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        if (!(input instanceof Map)) {
            throw new IOException("the hook's input is no object");
        }
        StopHook hook = new StopHook(jar, project, (Map<String, Object>) input, data);
        if (stop) {
            return hook.stop();
        }
        hook.sessionStart();
        return null;
    }

    private static Map<String, Object> failure(String why) {
        return StopHook.line("yoriwake: cannot tell whether a done check ran on the last edit, so the agent was not held: " + why);
    }
}
