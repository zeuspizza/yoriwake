package io.github.zeuspizza.yoriwake.mcp;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * {@code serve}: a Model Context Protocol server over stdio with three tools: one answers which tests a
 * change needs by running the build's own {@code yoriwakeQuery}, one which recorded tests ran a
 * class by reading the maps, one runs the tests the change needs and says whether they pass. One JSON-RPC message per line;
 * nothing but protocol messages on stdout, the build's output and diagnostics on stderr. Ends at the
 * end of its input.
 *
 * <p>Serves both protocol eras, per request: a request carrying a protocol version in its
 * {@code _meta} is served on its own under that revision, and one without it in the handshake era
 * ({@code server/discover} always in the current one); {@code initialize} answers the handshake
 * era's version and changes nothing for later requests.
 */
final class ServeEntry implements Entry {

    static final String CURRENT = "2026-07-28";
    static final String LEGACY = "2025-11-25";
    static final List<String> VERSIONS = Arrays.asList(CURRENT, LEGACY);
    static final String VERSION_META = "io.modelcontextprotocol/protocolVersion";
    static final String SERVER_INFO_META = "io.modelcontextprotocol/serverInfo";
    static final String TOOL = "yoriwake_select_tests";
    static final String DONE_TOOL = "yoriwake_done_check";
    static final String LOOKUP_TOOL = "yoriwake_tests_for";
    static final int UNSUPPORTED_VERSION = -32022;
    static final long DEFAULT_TIMEOUT_MILLIS = 300_000;
    static final int DEFAULT_LIMIT = 500;

    private final InputStream in;
    private final long timeoutMillis;

    ServeEntry() {
        this(System.in, DEFAULT_TIMEOUT_MILLIS);
    }

    ServeEntry(InputStream in, long timeoutMillis) {
        this.in = in;
        this.timeoutMillis = timeoutMillis;
    }

    @Override
    public String name() {
        return "serve";
    }

    @Override
    public String summary() {
        return "Serves the MCP tools that answer which tests a change needs, which ran a class, and whether they pass [--project <dir>].";
    }

    @Override
    public int run(String[] args, PrintStream out, PrintStream err) {
        File start = new File(".");
        for (int i = 0; i < args.length; i++) {
            if ("--project".equals(args[i]) && i + 1 < args.length) {
                start = new File(args[++i]);
            } else if (args[i].startsWith("--project=")) {
                start = new File(args[i].substring("--project=".length()));
            } else {
                err.println("Unknown argument: " + args[i]);
                return 2;
            }
        }
        BuildQuery build = BuildQuery.find(start, timeoutMillis, err);
        if (build == null) {
            err.println("[yoriwake] no Gradle or Maven build at or above " + start.getAbsolutePath() + "; every call will fail.");
        }
        new Session(build, out, err, timeoutMillis).serve(in);
        return 0;
    }

    /** One connection: the call running now and the calls cancelled. */
    static final class Session {
        private final BuildQuery build;
        private final PrintStream out;
        private final PrintStream err;
        private final ExecutorService calls = oneThread("yoriwake-call");
        /** Lookups start no build, so they never wait behind a call that holds {@link #calls} for minutes. */
        private final ExecutorService lookups = oneThread("yoriwake-lookup");
        private volatile Object runningId;
        /** Calls cancelled before or while they ran. */
        private final java.util.Set<Object> cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet();
        /** How long a call's build may run; the last call gets it once the input ends. */
        private final long timeoutMillis;

        Session(BuildQuery build, PrintStream out, PrintStream err, long timeoutMillis) {
            this.build = build;
            this.out = out;
            this.err = err;
            this.timeoutMillis = timeoutMillis;
        }

        private static ExecutorService oneThread(String name) {
            return Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, name);
                thread.setDaemon(true);
                return thread;
            });
        }

        void serve(InputStream input) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                    if (!line.trim().isEmpty()) {
                        handle(line);
                    }
                }
            } catch (IOException e) {
                err.println("[yoriwake] could not read input: " + e);
            }
            calls.shutdown();
            lookups.shutdown();
            try {
                if (!calls.awaitTermination(timeoutMillis + 10_000, java.util.concurrent.TimeUnit.MILLISECONDS) && build != null) {
                    // A done check: nobody is left to hear it, and it would keep the next one out.
                    build.cancel();
                    calls.awaitTermination(10_000, java.util.concurrent.TimeUnit.MILLISECONDS);
                }
                lookups.awaitTermination(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @SuppressWarnings("unchecked")
        void handle(String line) {
            Object parsed;
            try {
                parsed = Json.parse(line);
            } catch (Json.ParseException e) {
                send(error(null, -32700, "Parse error: " + e.getMessage(), null));
                return;
            }
            if (!(parsed instanceof Map)) {
                send(error(null, -32600, "Invalid Request: not an object", null));
                return;
            }
            Map<String, Object> message = (Map<String, Object>) parsed;
            Object id = message.get("id");
            Object method = message.get("method");
            if (!(method instanceof String)) {
                // A response to nothing this server asked, or garbage: answered only when it has an id.
                if (id != null) {
                    send(error(id, -32600, "Invalid Request: no method", null));
                }
                return;
            }
            Map<String, Object> params = message.get("params") instanceof Map ? (Map<String, Object>) message.get("params") : new LinkedHashMap<>();
            if (!message.containsKey("id")) {
                notification((String) method, params);
                return;
            }
            String version = requestedVersion(params);
            if (version != null && !VERSIONS.contains(version)) {
                send(error(id, UNSUPPORTED_VERSION, "Unsupported protocol version " + version,
                        BuildQuery.map("supported", new ArrayList<>(VERSIONS), "requested", version)));
                return;
            }
            boolean current = version != null && !"initialize".equals(method);
            switch ((String) method) {
                case "initialize":
                    send(result(id, initialize(params), false));
                    return;
                case "server/discover":
                    send(result(id, discover(), true));
                    return;
                case "ping":
                    send(result(id, new LinkedHashMap<>(), current));
                    return;
                case "tools/list":
                    send(result(id, toolsList(current), current));
                    return;
                case "tools/call":
                    if (LOOKUP_TOOL.equals(params.get("name"))) {
                        lookups.submit(() -> lookup(id, params, current));
                        return;
                    }
                    calls.submit(() -> {
                        if (build != null) {
                            build.clearCancel();
                        }
                        runningId = id;
                        try {
                            // Cancelled while it waited behind another call: it never starts a build.
                            if (cancelled.remove(id)) {
                                send(result(id, SelectTestsTool.toolError("the call was cancelled", null), current));
                                return;
                            }
                            send(result(id, call(params), current));
                        } catch (RuntimeException e) {
                            send(error(id, -32603, "Internal error: " + e, null));
                        } finally {
                            runningId = null;
                            cancelled.remove(id);
                        }
                    });
                    return;
                default:
                    send(error(id, -32601, "Method not found: " + method, null));
            }
        }

        /** Leaves {@link #runningId} and the build's cancel alone: both belong to the call that may run beside it. */
        private void lookup(Object id, Map<String, Object> params, boolean current) {
            try {
                send(result(id, cancelled.contains(id) ? SelectTestsTool.toolError("the call was cancelled", null)
                        : LookupTool.call(build, arguments(params)), current));
            } catch (RuntimeException | VirtualMachineError e) {
                // An error too: a client waits for an answer the executor would drop.
                send(error(id, -32603, "Internal error: " + e, null));
            } finally {
                cancelled.remove(id);
            }
        }

        private static Object arguments(Map<String, Object> params) {
            Object arguments = params.get("arguments");
            return arguments == null ? new LinkedHashMap<>() : arguments;
        }

        @SuppressWarnings("unchecked")
        private static String requestedVersion(Map<String, Object> params) {
            Object meta = params.get("_meta");
            if (meta instanceof Map) {
                Object version = ((Map<String, Object>) meta).get(VERSION_META);
                if (version instanceof String) {
                    return (String) version;
                }
            }
            return null;
        }

        private void notification(String method, Map<String, Object> params) {
            if ("notifications/cancelled".equals(method) && params.get("requestId") != null) {
                cancelled.add(params.get("requestId"));
                if (build != null && Objects.equals(params.get("requestId"), runningId)) {
                    build.cancel();
                }
            }
        }

        private Map<String, Object> initialize(Map<String, Object> params) {
            Object asked = params.get("protocolVersion");
            String version = asked instanceof String && VERSIONS.contains(asked) && !CURRENT.equals(asked) ? (String) asked : LEGACY;
            return BuildQuery.map(
                    "protocolVersion", version,
                    "capabilities", BuildQuery.map("tools", BuildQuery.map("listChanged", false)),
                    "serverInfo", serverInfo(),
                    "instructions", INSTRUCTIONS);
        }

        private Map<String, Object> discover() {
            return BuildQuery.map(
                    "supportedVersions", new ArrayList<>(VERSIONS),
                    "capabilities", BuildQuery.map("tools", BuildQuery.map("listChanged", false)),
                    "serverInfo", serverInfo(),
                    "instructions", INSTRUCTIONS);
        }

        private Map<String, Object> toolsList(boolean current) {
            Map<String, Object> result = BuildQuery.map("tools", List.of(SelectTestsTool.definition(), LookupTool.definition(), DoneCheckTool.definition()));
            if (current) {
                result.put("ttlMs", 3_600_000L);
                result.put("cacheScope", "private");
            }
            return result;
        }

        private Map<String, Object> call(Map<String, Object> params) {
            if (DONE_TOOL.equals(params.get("name"))) {
                return DoneCheckTool.call(build, arguments(params));
            }
            if (!TOOL.equals(params.get("name"))) {
                return SelectTestsTool.toolError("Unknown tool: " + params.get("name"), null);
            }
            return SelectTestsTool.call(build, arguments(params));
        }

        private Map<String, Object> result(Object id, Map<String, Object> result, boolean current) {
            if (current) {
                result.put("resultType", "complete");
                result.put("_meta", BuildQuery.map(SERVER_INFO_META, serverInfo()));
            }
            return BuildQuery.map("jsonrpc", "2.0", "id", id, "result", result);
        }

        private static Map<String, Object> error(Object id, int code, String message, Object data) {
            Map<String, Object> error = BuildQuery.map("code", (long) code, "message", message);
            if (data != null) {
                error.put("data", data);
            }
            return BuildQuery.map("jsonrpc", "2.0", "id", id, "error", error);
        }

        private synchronized void send(Map<String, Object> message) {
            out.print(Json.write(message));
            out.print('\n');
            out.flush();
        }
    }

    static Map<String, Object> serverInfo() {
        return BuildQuery.map("name", "yoriwake", "version", SelectTestsTool.ownVersion());
    }

    private static final String INSTRUCTIONS =
            "Call yoriwake_select_tests before and after editing to learn which tests the change needs and why. "
                    + "Run the answer's runCommand to execute them; never turn the list into --tests filters, "
                    + "which miss tests the map has never seen. To find the tests of a class to read before editing it, or "
                    + "the classes a test runs, call yoriwake_tests_for: it reads the recorded map and starts no build, "
                    + "and it never says which tests a change needs. When the work is finished, call yoriwake_done_check "
                    + "before you report that the tests pass, and relay its statement: a run of some of the tests is no pass.";
}
