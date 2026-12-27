package io.github.zeuspizza.yoriwake.mcp;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Sends a coding agent back when it stops with edits no done check has seen: once for each state of the
 * files, and a few times at most for one prompt. It compares files and starts no build, and it says what
 * was not checked, never that anything passed. Whatever it cannot tell lets the agent stop.
 */
final class StopHook {

    /** An agent whose files change at every turn, as where its tests write some, still gets to stop. */
    static final int REFUSALS_PER_PROMPT = 3;

    private static final long KEPT_MILLIS = 30L * 24 * 60 * 60 * 1000;

    private static final Pattern CHECK = Pattern.compile("yoriwake-mcp\\.jar[\"']?\\s+done-check\\b");

    private static final String STOPPED = "yoriwake: stopped without a done check on the last edit";

    private final File jar;
    /** Where the agent works, for the command it is told. */
    private final File project;
    /** The build's root, whose files are compared: where the build put the jar. */
    private final File root;
    private final Map<String, Object> input;
    private final File sessions;
    private final File file;

    StopHook(File jar, File project, Map<String, Object> input, File data) throws IOException {
        Object session = input.get("session_id");
        if (!(session instanceof String) || !((String) session).matches("[A-Za-z0-9-]+")) {
            throw new IOException("the session has no usable id");
        }
        this.jar = jar.getAbsoluteFile();
        this.project = project.getAbsoluteFile();
        this.root = this.jar.getParentFile().getParentFile().getParentFile();
        this.input = input;
        this.sessions = new File(data, "sessions");
        this.file = new File(sessions, session + ".json");
    }

    /** Keeps the files as the session finds them; a session that goes on, compacted or resumed, keeps its first. */
    void sessionStart() throws IOException {
        File[] kept = sessions.listFiles();
        for (File each : kept == null ? new File[0] : kept) {
            if (!each.equals(file) && each.lastModified() < System.currentTimeMillis() - KEPT_MILLIS) {
                each.delete();
            }
        }
        if (first() == null) {
            begin();
        }
    }

    /** What the agent's program is to do about this stop; null for nothing. */
    Map<String, Object> stop() throws IOException {
        StoredTree first = first();
        StoredTree now = first == null ? null : first.now();
        Map<String, Object> check = checkOfTheseFiles();
        if (now == null) {
            begin();
            return check != null ? told(check) : line("yoriwake: watches this session's edits from here on; whether earlier ones were checked is not known");
        }
        if (now.fingerprint.equals(first.fingerprint)) {
            return null;
        }
        if (check != null) {
            return told(check);
        }
        if (checkRunsInBackground()) {
            return null;
        }
        Map<String, Object> session = StoredTree.readFile(file);
        List<Object> asked = session.get("asked") instanceof List ? new ArrayList<>((List<?>) session.get("asked")) : new ArrayList<>();
        if (asked.contains(now.fingerprint)) {
            return line(STOPPED);
        }
        // Without an id of the prompt, a stop that no hook held before is a new one's.
        Object prompt = input.get("prompt_id");
        boolean same = prompt == null ? Boolean.TRUE.equals(input.get("stop_hook_active")) : prompt.equals(session.get("prompt"));
        long times = same && session.get("times") instanceof Number ? ((Number) session.get("times")).longValue() : 0;
        boolean refuse = times < REFUSALS_PER_PROMPT;
        asked.add(now.fingerprint);
        session.put("asked", asked);
        session.put("prompt", prompt);
        session.put("times", refuse ? times + 1 : times);
        // First, since a refusal nobody remembers could be made again for ever.
        StoredTree.write(file, session);
        return refuse ? BuildQuery.map("decision", "block", "reason", reason()) : line(STOPPED);
    }

    /** A check of these files lets the agent stop whatever it said; one they moved under ran on others. */
    private static Map<String, Object> told(Map<String, Object> check) {
        return Boolean.TRUE.equals(check.get("moved")) ? line("yoriwake: files changed while the last done check ran, so nothing says that it saw the last edit") : null;
    }

    static Map<String, Object> line(String text) {
        return BuildQuery.map("systemMessage", text);
    }

    private String reason() {
        // Whoever named a directory may have put anything into the name, which here would be read as ours.
        boolean plain = (jar.getPath() + project.getPath()).chars().noneMatch(c -> c < ' ' || "\"'`$".indexOf(c) >= 0);
        return "Files changed in this session, and no done check has run on them as they are now. Run the tool yoriwake_done_check"
                + (plain ? ", or `java -jar '" + jar + "' done-check --project '" + project + "'`," : "") + " and pass on its statement."
                + " Where it cannot run, finish by saying that the tests were not checked. This is asked once for each state of the files.";
    }

    /** The files as the session found them; null where nobody kept them, or they were another build's. */
    private StoredTree first() {
        Map<String, Object> session = StoredTree.readFile(file);
        return session == null || !root.getPath().equals(session.get("root")) ? null : StoredTree.read(session.get("first"));
    }

    private void begin() throws IOException {
        Map<String, Object> check = lastCheck();
        StoredTree last = check == null ? null : StoredTree.read(check.get("tree"));
        // What the last check knew as build output is none of the agent's edits, ignored by git or not.
        StoredTree first = last == null ? StoredTree.of(root, List.of()) : last.fresh();
        StoredTree.write(file, BuildQuery.map("version", 1, "root", root.getPath(), "first", first.structured()));
    }

    /** What the last done check that could judge left, of this build's files; null when there is none. */
    private Map<String, Object> lastCheck() throws IOException {
        Map<String, Object> record = StoredTree.readFile(new File(jar.getParentFile(), DoneCheck.RECORD));
        StoredTree tree = record == null ? null : StoredTree.read(record.get("tree"));
        // One copied here with another checkout speaks of that one's files.
        return tree == null || !tree.root.getCanonicalFile().toPath().startsWith(root.getCanonicalFile().toPath()) ? null : record;
    }

    /** {@link #lastCheck}, where the files are still those it left. */
    private Map<String, Object> checkOfTheseFiles() throws IOException {
        Map<String, Object> record = lastCheck();
        StoredTree checked = record == null ? null : StoredTree.read(record.get("tree"));
        StoredTree now = checked == null ? null : checked.now();
        return now != null && now.fingerprint.equals(checked.fingerprint) ? record : null;
    }

    /** The agent waits for a check it left running, and stops again when that ended. */
    private boolean checkRunsInBackground() {
        Object tasks = input.get("background_tasks");
        for (Object task : tasks instanceof List ? (List<?>) tasks : List.of()) {
            if (task instanceof Map && (CHECK.matcher(String.valueOf(((Map<?, ?>) task).get("command"))).find()
                    || String.valueOf(((Map<?, ?>) task).get("tool")).endsWith("yoriwake_done_check"))) {
                return true;
            }
        }
        return false;
    }
}
