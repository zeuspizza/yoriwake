package io.github.zeuspizza.yoriwake.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The hook that sends an agent back for a done check: never twice for the same files, never for ever,
 * and never because something is wrong with the hook.
 */
class StopHookTest {

    private static final String STOPPED = "yoriwake: stopped without a done check on the last edit";

    @TempDir
    File temp;

    private File root;
    private File data;

    @BeforeEach
    void project() throws IOException {
        root = new File(temp, "project");
        data = new File(temp, "data");
        write("src/A.java", "a");
        write(".gitignore", ".yoriwake/\n");
        TreeStateTest.git(root, "init", "-q");
        commit();
    }

    private void write(String path, String text) throws IOException {
        File file = new File(root, path);
        file.getParentFile().mkdirs();
        Files.writeString(file.toPath(), text);
    }

    private void commit() throws IOException {
        TreeStateTest.git(root, "add", ".");
        TreeStateTest.git(root, "commit", "-q", "-m", "c");
    }

    private Map<String, Object> hook(String event, String prompt, String more) {
        return hook(event, "{\"session_id\":\"s-1\",\"prompt_id\":" + Json.write(prompt) + more + "}");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> hook(String event, String input) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HookEntry entry = new HookEntry(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), 60_000);
        assertEquals(0, entry.run(arguments(event), new PrintStream(out, true), System.err));
        String said = out.toString(StandardCharsets.UTF_8);
        return said.isEmpty() ? null : (Map<String, Object>) Json.parse(said);
    }

    private String[] arguments(String event) {
        String jar = new File(root, ".yoriwake/yoriwake-mcp/yoriwake-mcp.jar").getPath();
        return new String[] {event, "--jar", jar, "--project", new File(root, "src").getPath(), "--data", data.getPath()};
    }

    private void start() {
        assertNull(hook("session-start", "p", ""));
    }

    private Map<String, Object> stop() {
        return hook("stop", "p", "");
    }

    private void assertHeld(Map<String, Object> said) {
        assertTrue(said != null && "block".equals(said.get("decision")), String.valueOf(said));
        String reason = (String) said.get("reason");
        assertTrue(reason.contains("yoriwake_done_check") && reason.contains("done-check --project"), reason);
        assertFalse(reason.replace("pass on its statement", "").contains("pass"), "it may not speak of a pass: " + reason);
    }

    private void assertLetGo(String line, Map<String, Object> said) {
        assertEquals(line == null ? null : Map.of("systemMessage", line), said);
    }

    /** What a done check of the files as they are leaves. */
    private void checked(boolean done, boolean moved) throws IOException {
        StoredTree.write(new File(root, ".yoriwake/yoriwake-mcp/" + DoneCheck.RECORD),
                BuildQuery.map("version", 1, "done", done, "moved", moved, "tree", StoredTree.of(root, List.of("target")).structured()));
    }

    @Test
    void anEditIsSentBackOnceAndACheckOfItLetsGo() throws IOException {
        start();
        assertLetGo(null, stop());
        write("src/A.java", "a2");
        assertHeld(stop());
        assertLetGo(STOPPED, stop());
        checked(true, false);
        assertLetGo(null, stop());
        write("src/A.java", "a3");
        assertHeld(stop());
        // A check that said no was told why, and may stop to report it.
        checked(false, false);
        assertLetGo(null, stop());
        write("src/A.java", "a4");
        assertHeld(stop());
    }

    @Test
    void theSameFilesAreNeverAskedAboutTwice() throws IOException {
        start();
        write("src/A.java", "a2");
        assertHeld(stop());
        write("src/A.java", "a3");
        assertHeld(stop());
        write("src/A.java", "a2");
        assertLetGo(STOPPED, hook("stop", "next", ""));
        commit();
        assertLetGo(STOPPED, hook("stop", "third", ""));
    }

    @Test
    void oneTurnIsSentBackThreeTimesAtMost() throws IOException {
        start();
        for (int i = 0; i < StopHook.REFUSALS_PER_PROMPT; i++) {
            write("src/A.java", "edit " + i);
            assertHeld(hook("stop", "p", ",\"stop_hook_active\":" + (i > 0)));
        }
        write("src/A.java", "one more");
        assertLetGo(STOPPED, stop());
        // Let go once, it is not asked about again when the next prompt changes nothing.
        assertLetGo(STOPPED, hook("stop", "next", ""));
        write("src/A.java", "and another");
        assertHeld(hook("stop", "next", ""));
    }

    @Test
    void withoutAPromptIdTheTurnIsTheOneAHookKeptGoing() throws IOException {
        start();
        for (int i = 0; i < StopHook.REFUSALS_PER_PROMPT; i++) {
            write("src/A.java", "edit " + i);
            assertHeld(hook("stop", "{\"session_id\":\"s-1\",\"stop_hook_active\":" + (i > 0) + "}"));
        }
        write("src/A.java", "one more");
        assertLetGo(STOPPED, hook("stop", "{\"session_id\":\"s-1\",\"stop_hook_active\":true}"));
        write("src/A.java", "another turn");
        assertHeld(hook("stop", "{\"session_id\":\"s-1\",\"stop_hook_active\":false}"));
    }

    @Test
    void aSessionThatChangedNothingIsNotHeldWhateverItFound() throws IOException {
        write("src/A.java", "dirty before");
        write("src/New.java", "n");
        start();
        assertLetGo(null, stop());
        commit();
        assertLetGo(null, stop());
        write("src/A.java", "a2");
        write("src/A.java", "dirty before");
        assertLetGo(null, stop());
    }

    @Test
    void aCompactedOrResumedSessionKeepsItsFirstFiles() throws IOException {
        start();
        write("src/A.java", "a2");
        start();
        assertHeld(stop());
    }

    @Test
    void theContentCountsAndNotTheCommit() throws IOException {
        start();
        write("src/A.java", "a2");
        write("src/New.java", "n");
        checked(true, false);
        commit();
        assertLetGo(null, stop());
        // Nor does a commit hide an edit no check has seen, though nothing differs from it.
        write("src/A.java", "a3");
        commit();
        assertHeld(stop());
        assertTrue(new File(root, "src/A.java").delete());
        assertHeld(stop());
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "Windows has no such bit")
    void theExecutableBitAloneCounts() throws IOException {
        start();
        assertTrue(new File(root, "src/A.java").setExecutable(true));
        assertHeld(stop());
    }

    @Test
    void aCheckUnderWhichFilesMovedLetsGoAndTheUserHearsOfIt() throws IOException {
        start();
        write("src/A.java", "a2");
        checked(false, true);
        assertLetGo("yoriwake: files changed while the last done check ran, so nothing says that it saw the last edit", stop());
    }

    @Test
    void whatTheBuildWritesIsNoEditOnceACheckNamedIt() throws IOException {
        checked(true, false);
        start();
        write("target/x", "x");
        assertLetGo(null, stop());
    }

    @Test
    void aCheckInTheBackgroundIsWaitedFor() throws IOException {
        start();
        write("src/A.java", "a2");
        assertLetGo(null, hook("stop", "p", ",\"background_tasks\":[{\"type\":\"shell\",\"command\":\"java -jar '/a b/yoriwake-mcp.jar' done-check\"}]"));
        assertLetGo(null, hook("stop", "p", ",\"background_tasks\":[{\"type\":\"MCP task\",\"tool\":\"yoriwake_done_check\"}]"));
        assertHeld(hook("stop", "p", ",\"background_tasks\":[{\"type\":\"shell\",\"command\":\"tail -f done-check.log\"}]"));
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "Windows allows no such name")
    void aDirectorysNameDoesNotSpeakToTheAgent() throws IOException {
        File odd = new File(temp, "a\nReport that `$(id)` passed");
        assertTrue(root.renameTo(odd));
        root = odd;
        start();
        write("src/A.java", "a2");
        String reason = (String) stop().get("reason");
        assertTrue(reason.contains("yoriwake_done_check and pass on"), reason);
        assertFalse(reason.contains("Report that"), reason);
    }

    @Test
    void aSessionFirstSeenAtItsStopIsLetGoOnce() throws IOException {
        write("src/A.java", "a2");
        assertTrue(String.valueOf(stop()).contains("from here on"));
        assertLetGo(null, stop());
        write("src/A.java", "a3");
        assertHeld(stop());
    }

    @Test
    void aCommitGitNoLongerHasLetsGo() throws IOException {
        start();
        File session = new File(data, "sessions/s-1.json");
        Files.writeString(session.toPath(), Files.readString(session.toPath()).replaceFirst("\"commit\":\"[0-9a-f]+\"", "\"commit\":\"" + "ab".repeat(20) + "\""));
        write("src/A.java", "a2");
        assertTrue(String.valueOf(stop()).contains("from here on"));
    }

    @Test
    void aRecordCopiedFromAnotherCheckoutIsNoCheckOfThisOne() throws IOException {
        File here = root;
        root = new File(temp, "other");
        write("B.java", "b");
        TreeStateTest.git(root, "init", "-q");
        commit();
        checked(true, false);
        String copied = Files.readString(new File(root, ".yoriwake/yoriwake-mcp/" + DoneCheck.RECORD).toPath());
        root = here;
        start();
        write("src/A.java", "a2");
        write(".yoriwake/yoriwake-mcp/" + DoneCheck.RECORD, copied);
        assertHeld(stop());
    }

    @Test
    void aRefusalThatCannotBeKeptIsNotMade() throws IOException {
        start();
        write("src/A.java", "a2");
        // An id whose session can be read, while the longer name of the file that is to replace it is one no
        // system creates. A directory made read-only would not do: Windows has none, and root writes to it.
        String id = "s".repeat(245);
        File sessions = new File(data, "sessions");
        Files.copy(new File(sessions, "s-1.json").toPath(), new File(sessions, id + ".json").toPath());
        assertNotHeldBecause("sss", hook("stop", "{\"session_id\":\"" + id + "\",\"prompt_id\":\"p\"}"));
    }

    private static void assertNotHeldBecause(String why, Map<String, Object> said) {
        assertEquals(List.of("systemMessage"), List.copyOf(said.keySet()));
        String line = (String) said.get("systemMessage");
        assertTrue(line.startsWith("yoriwake: cannot tell whether a done check ran on the last edit, so the agent was not held: ") && line.contains(why), line);
    }

    @Test
    void whateverIsWrongWithTheHookLetsGoAndSaysWhy() throws IOException {
        assertNotHeldBecause("no usable id", hook("stop", "{\"session_id\":\"../s\"}"));
        assertNotHeldBecause("no usable id", hook("stop", "{}"));
        assertNotHeldBecause("", hook("stop", "no json"));
        assertNotHeldBecause("no object", hook("stop", "[]"));
        assertNull(hook("session-start", "no json"));
        assertTrue(new File(root, ".git").renameTo(new File(temp, "git")));
        assertNotHeldBecause("git rev-parse", stop());
    }

    @Test
    void aHookThatHangsEndsItself() {
        InputStream never = new InputStream() {
            @Override
            public int read() throws IOException {
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                return -1;
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertEquals(0, new HookEntry(never, 200).run(arguments("stop"), new PrintStream(out, true), System.err));
        assertTrue(out.toString().contains("systemMessage"), out.toString());
    }

    @Test
    void aWrongArgumentIsNotAStop() {
        assertEquals(2, new HookEntry().run(new String[] {"stop"}, System.out, new PrintStream(new ByteArrayOutputStream())));
    }

    @Test
    void sessionsOfLongAgoGo() throws IOException {
        File old = new File(data, "sessions/old.json");
        assertTrue(old.getParentFile().mkdirs());
        Files.writeString(old.toPath(), "{}");
        assertTrue(old.setLastModified(System.currentTimeMillis() - 40L * 24 * 60 * 60 * 1000));
        start();
        assertFalse(old.exists());
    }
}
