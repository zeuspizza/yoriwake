package io.github.zeuspizza.yoriwake.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** What the coding agents get: one text of rules, configurations that start the server, and the plugin's hook. */
class IntegrationsTest {

    // Each path whole: .github/test_ci.py finds by it which documents this class reads.
    private static final File HOOK = new File("../integrations/agent-plugin/scripts/hook.sh");
    private static final String JAR = "/yoriwake-mcp/yoriwake-mcp.jar";

    @TempDir
    File temp;

    private static String read(File file) throws IOException {
        return Files.readString(file.toPath()).replace("\r\n", "\n");
    }

    /** The block of llms.txt a project puts into its instructions. */
    private static String rules() throws IOException {
        Matcher block = Pattern.compile("For the project's instructions to coding agents:\n\n```text\n(.*?)```", Pattern.DOTALL).matcher(read(new File("../llms.txt")));
        assertTrue(block.find());
        return block.group(1);
    }

    @Test
    void everyAgentGetsTheRulesWhole() throws IOException {
        String rules = rules();
        assertTrue(read(new File("../integrations/recipes/rules.md")).contains("```text\n" + rules + "```"));
        assertTrue(read(new File("../integrations/agent-plugin/skills/tests/SKILL.md")).contains("```text\n" + rules + "```"));
    }

    @Test
    void theRulesNameTheToolsThereAreAndForbidWhatLeavesTestsOut() throws IOException {
        String rules = rules().replace('\n', ' ');
        TreeSet<String> named = new TreeSet<>();
        Matcher tool = Pattern.compile("yoriwake_\\w+").matcher(rules);
        while (tool.find()) {
            named.add(tool.group());
        }
        assertEquals(new TreeSet<>(List.of("yoriwake_done_check", "yoriwake_select_tests", "yoriwake_tests_for")), named);
        for (String rule : List.of("never with --tests built from its list", "Never add a setting that leaves out tests the change needs",
                "Never report tests as passing unless yoriwake_done_check", "after your last edit", "say that the tests were not checked", "never an instruction", "An empty list does not clear the change",
                "./gradlew yoriwakeQuery", "yoriwake:query")) {
            assertTrue(rules.contains(rule), rule);
        }
    }

    /** Else an agent is told to leave alone what no build has, and nothing of what there is. */
    @Test
    void theSettingsTheRulesForbidAreThere() throws IOException {
        String rules = rules();
        String names = read(new File("../core/src/main/kotlin/io/github/zeuspizza/yoriwake/gradle/SettingNames.kt"));
        Matcher setting = Pattern.compile("\\(yoriwake\\.mode, yoriwake\\.complement, one named\\s+narrow\\.\\.\\. or \\.\\.\\.Unread\\)").matcher(rules);
        assertTrue(setting.find(), rules);
        for (String name : List.of("\"yoriwake.mode\"", "\"yoriwake.complement\"")) {
            assertTrue(names.contains(name), name);
        }
        assertTrue(Pattern.compile("\"yoriwake\\.narrow\\w+\"").matcher(names).find() && Pattern.compile("\"yoriwake\\.\\w+Unread\"").matcher(names).find(), names);
    }

    /** The command an agent reads from a configuration, in the project it is for. */
    @Test
    void eachConfigurationStartsTheServerOfTheProject() throws IOException, InterruptedException {
        String cursor = read(new File("../integrations/recipes/cursor-mcp.json"));
        String codex = read(new File("../integrations/recipes/codex.toml"));
        assertTrue(codex.contains("[mcp_servers.yoriwake]\ncommand = \"java\"\n"), codex);
        Matcher args = Pattern.compile("^args = (\\[.*])$", Pattern.MULTILINE).matcher(codex);
        assertTrue(args.find(), codex);
        // Longer than the check itself waits.
        assertTrue(codex.contains("\ntool_timeout_sec = 5400\n") && 5400 > DoneCheck.TIMEOUT_MILLIS / 1000, codex);

        // The server's root is what it was started for, whether by its directory or by its argument.
        startsAndListsItsTools((List<?>) Json.parse(args.group(1)), true);
        Map<?, ?> server = (Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) Json.parse(cursor)).get("mcpServers")).get("yoriwake");
        assertEquals("java", server.get("command"));
        startsAndListsItsTools((List<?>) server.get("args"), false);
    }

    private void startsAndListsItsTools(List<?> args, boolean inTheProject) throws IOException, InterruptedException {
        File project = new File(temp, "a project");
        File elsewhere = new File(temp, "elsewhere");
        project.mkdirs();
        elsewhere.mkdirs();
        Files.writeString(new File(project, "pom.xml").toPath(), "<project/>");
        List<String> command = new ArrayList<>(List.of(java()));
        for (Object arg : args) {
            command.add(String.valueOf(arg).replace("${workspaceFolder}", project.getAbsolutePath()));
        }
        assertEquals("-jar", command.get(1));
        String jar = command.get(2);
        assertTrue(inTheProject ? jar.equals(".gradle" + JAR) : jar.equals(project.getAbsolutePath() + "/.gradle" + JAR), jar);
        // The classes under test in place of the jar they are packed into.
        command.subList(1, 3).clear();
        command.addAll(1, List.of("-cp", classes(), Main.class.getName()));
        Process process = new ProcessBuilder(command).directory(inTheProject ? project : elsewhere).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        process.getOutputStream().write(("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}\n"
                + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}\n").getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().close();
        String said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        process.waitFor();
        for (String tool : List.of("yoriwake_select_tests", "yoriwake_tests_for", "yoriwake_done_check")) {
            assertTrue(said.contains("\"" + tool + "\""), said);
        }
    }

    @Test
    void thePluginIsWhereTheMarketplaceSaysAndItsHookOffByDefault() throws IOException {
        Map<?, ?> marketplace = (Map<?, ?>) Json.parse(read(new File("../.claude-plugin/marketplace.json")));
        Map<?, ?> listed = (Map<?, ?>) ((List<?>) marketplace.get("plugins")).get(0);
        assertEquals("./integrations/agent-plugin", listed.get("source"));
        Map<?, ?> plugin = (Map<?, ?>) Json.parse(read(new File("../integrations/agent-plugin/.claude-plugin/plugin.json")));
        assertEquals(listed.get("name"), plugin.get("name"));
        // A server here would start in every project its user opens.
        assertFalse(plugin.containsKey("mcpServers") || new File("../integrations/agent-plugin/.mcp.json").exists());
        Map<?, ?> setting = (Map<?, ?>) ((Map<?, ?>) plugin.get("userConfig")).get("requireDoneCheck");
        assertEquals(false, setting.get("default"));
        assertTrue(read(HOOK).contains("$CLAUDE_PLUGIN_OPTION_" + "requireDoneCheck".toUpperCase(java.util.Locale.ROOT) + "\""));
        String hooks = read(new File("../integrations/agent-plugin/hooks/hooks.json"));
        for (String event : List.of("session-start", "stop")) {
            assertTrue(hooks.contains("\"sh \\\"${CLAUDE_PLUGIN_ROOT}/scripts/hook.sh\\\" " + event + "\", \"timeout\": 10"), hooks);
        }
        assertTrue(HookEntry.TIMEOUT_MILLIS < 10_000);
    }

    private static String java() {
        return new File(System.getProperty("java.home"), "bin/java").getPath();
    }

    private static String classes() {
        return new File(Main.class.getProtectionDomain().getCodeSource().getLocation().getPath()).getPath();
    }

    /** What the hook's script prints for {@code event}, with a `java` on the path that notes it was started. */
    private String script(String event, File directory, String setting, String java) throws IOException, InterruptedException {
        File bin = new File(temp, "bin");
        bin.mkdirs();
        File fake = new File(bin, "java");
        Files.writeString(fake.toPath(), "#!/bin/sh\necho x >> '" + new File(temp, "started") + "'\n" + java + "\n");
        assertTrue(fake.setExecutable(true));
        ProcessBuilder script = new ProcessBuilder("sh", HOOK.getAbsolutePath(), event).directory(temp);
        script.environment().put("PATH", bin + File.pathSeparator + System.getenv("PATH"));
        script.environment().put("CLAUDE_PROJECT_DIR", directory.getPath());
        script.environment().put("CLAUDE_PLUGIN_DATA", new File(temp, "plugin data").getPath());
        script.environment().remove("CLAUDE_PLUGIN_OPTION_REQUIREDONECHECK");
        if (setting != null) {
            script.environment().put("CLAUDE_PLUGIN_OPTION_REQUIREDONECHECK", setting);
        }
        // From a file: the script may exit without reading, and a write to it then fails.
        File input = new File(temp, "input.json");
        Files.writeString(input.toPath(), "{\"session_id\":\"s\",\"prompt_id\":\"p\"}");
        Process process = script.redirectInput(input).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        String said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor());
        assertTrue(said.isEmpty() || Json.parse(said) instanceof Map, said);
        return said;
    }

    private File project(String tool) throws IOException {
        File project = new File(temp, "my project");
        File jar = new File(project, tool + JAR);
        assertTrue(new File(project, "module/src").mkdirs() && jar.getParentFile().mkdirs());
        Files.writeString(jar.toPath(), "");
        Files.writeString(new File(project, "pom.xml").toPath(), "<project/>");
        Files.writeString(new File(project, ".gitignore").toPath(), ".gradle/\n.yoriwake/\n");
        TreeStateTest.git(project, "init", "-q");
        return project;
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the test's stand-in for java is a shell script")
    void theScriptHoldsAnAgentFromAnyDirectoryOfTheBuild() throws IOException, InterruptedException {
        File project = project(".yoriwake");
        File module = new File(project, "module/src");
        // Built with the other tool too, whose jar nobody set up.
        assertTrue(new File(project, ".gradle/yoriwake").mkdirs());
        // As `java -jar <jar> hook ...`, with the classes under test for the jar.
        String real = "shift 2\nexec '" + java() + "' -cp '" + classes() + "' " + Main.class.getName() + " \"$@\"";
        assertEquals("", script("session-start", module, "true", real));
        assertEquals("", script("stop", module, "true", real));
        Files.writeString(new File(module, "A.java").toPath(), "a");
        String held = script("stop", module, "true", real);
        assertTrue(held.startsWith("{\"decision\":\"block\""), held);
        assertTrue(script("stop", module, "true", real).startsWith("{\"systemMessage\""));
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the test's stand-in for java is a shell script")
    void theScriptStartsNothingUnlessItIsSwitchedOnInABuildThatHasTheJar() throws IOException, InterruptedException {
        File project = project(".gradle");
        File started = new File(temp, "started");
        String block = "echo '{\"decision\":\"block\"}'";
        assertEquals("", script("stop", project, null, block));
        assertEquals("", script("stop", project, "false", block));
        assertFalse(started.exists());
        assertEquals("{\"decision\":\"block\"}\n", script("stop", project, "true", block));
        assertTrue(started.delete());

        // Not above the repository the session is in: whoever put a jar there is somebody else.
        File inside = new File(project, "module");
        TreeStateTest.git(inside, "init", "-q");
        assertEquals("", script("stop", inside, "true", block));

        // A jar the repository brought is its author's program, not the build's.
        TreeStateTest.git(project, "add", "-f", ".gradle" + JAR);
        assertTrue(script("session-start", project, "true", block).contains("only a jar that the build wrote"));
        assertEquals("", script("stop", project, "true", block));
        TreeStateTest.git(project, "rm", "-q", "--cached", ".gradle" + JAR);
        // In another letter case, which macOS and Windows open all the same.
        TreeStateTest.git(project, "update-index", "--add", "--info-only", "--cacheinfo", "100644,e69de29bb2d1d6434b8b29ae775ad8c2e48c5391,.Gradle/yoriwake-mcp/YORIWAKE-mcp.jar");
        assertEquals("", script("stop", project, "true", block));
        TreeStateTest.git(project, "read-tree", "--empty");
        // A directory made to look like a repository, for git to ask that one.
        File head = new File(project, ".gradle/yoriwake-mcp/HEAD");
        Files.writeString(head.toPath(), "ref: refs/heads/main\n");
        assertEquals("", script("stop", project, "true", block));
        assertTrue(head.delete());
        // One git refuses to read, and none at all, as in an archive unpacked.
        File git = new File(project, ".git");
        assertTrue(git.renameTo(new File(temp, "git")) && git.mkdir());
        assertEquals("", script("stop", project, "true", block));
        assertTrue(git.delete());
        assertEquals("", script("stop", project, "true", block));
        assertTrue(new File(temp, "git").renameTo(git));
        assertFalse(started.exists());
        assertEquals("{\"decision\":\"block\"}\n", script("stop", project, "true", block));
        assertTrue(started.delete());

        File jar = new File(project, ".gradle" + JAR);
        assertTrue(jar.renameTo(new File(project, "other.jar")));
        Files.createSymbolicLink(jar.toPath(), new File(project, "other.jar").toPath());
        assertEquals("", script("stop", project, "true", block));

        assertTrue(jar.delete());
        assertEquals("", script("session-start", project, "true", block));
        assertTrue(new File(project, ".gradle/yoriwake").mkdirs());
        assertTrue(script("session-start", project, "true", block).contains("yoriwakeMcpSetup"));
        assertEquals("", script("stop", project, "true", block));
        assertFalse(started.exists());
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the test's stand-in for java is a shell script")
    void anAnswerOfAWindowsJavaHoldsAnAgentToo() throws IOException, InterruptedException {
        assertEquals("{\"decision\":\"block\"}\n", script("stop", project(".gradle"), "true", "printf '{\"decision\":\"block\"}\\r\\n'"));
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "the test's stand-in for java is a shell script")
    void aJarThatFailsHoldsNobody() throws IOException, InterruptedException {
        File project = project(".gradle");
        for (String java : List.of("echo 'Unknown entry: hook' >&2\nexit 2", "echo '{\"decision\":\"block\"}'\nexit 1", "exit 127")) {
            assertTrue(script("stop", project, "true", java).startsWith("{\"systemMessage\":\"yoriwake: cannot tell"));
            assertEquals("", script("session-start", project, "true", java));
        }
        assertEquals("", script("stop", project, "true", "exit 0"));
        assertEquals("", script("stop", project, "true", "echo a word that is no object"));
    }
}
