package io.github.zeuspizza.yoriwake.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The server against a fake build that writes canned answers. What matters most: no failure ever
 * comes back as an answer with no tests, and no call value reaches the build as a switch of its own.
 */
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "the fake build is a shell script")
class ServeTest {

    @TempDir
    File root;

    private File canned;

    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private static final String CURRENT_META = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}";

    @BeforeEach
    void fakeBuild() throws IOException {
        Files.writeString(new File(root, "settings.gradle.kts").toPath(), "rootProject.name = \"demo\"\n");
        File gradlew = new File(root, "gradlew");
        Files.writeString(gradlew.toPath(), String.join("\n",
                "#!/bin/sh",
                "here=$(cd \"$(dirname \"$0\")\" && pwd)",
                "printf '%s\\n' \"$@\" > \"$here/args.txt\"",
                "for a in \"$@\"; do case \"$a\" in --request=*) req=\"${a#--request=}\";; esac; done",
                "cp \"$req\" \"$here/request.txt\"",
                "out=$(sed -n 's/^outputDir=//p' \"$req\")",
                "[ -f \"$here/hang\" ] && sleep 30",
                "echo 'compiling things' >&1",
                "[ -d \"$here/canned\" ] && cp \"$here\"/canned/* \"$out\"/ 2>/dev/null",
                "[ -f \"$here/exit-code\" ] && exit \"$(cat \"$here/exit-code\")\"",
                "exit 0",
                ""));
        assertTrue(gradlew.setExecutable(true));
        canned = new File(root, "canned");
        assertTrue(canned.mkdirs());
        SelectTestsTool.versionForTests = "1.2.3";
    }

    @AfterEach
    void resetVersion() {
        SelectTestsTool.versionForTests = null;
    }

    private void project(String path, List<String> projects, String... answers) throws IOException {
        StringBuilder map = new StringBuilder();
        for (int i = 0; i < answers.length; i += 2) {
            map.append(i == 0 ? "" : ",").append(Json.write(answers[i])).append(':').append(Json.write(answers[i + 1]));
        }
        write("project-" + path.replace(':', '_') + ".json",
                "{\"version\":1,\"project\":" + Json.write(path) + ",\"projects\":" + Json.write(projects) + ",\"answers\":{" + map + "}}");
    }

    private void write(String name, String json) throws IOException {
        Files.writeString(new File(canned, name).toPath(), json);
    }

    private static String narrowed(String task, String version, int tests, boolean complete) {
        StringBuilder list = new StringBuilder();
        for (int i = 0; i < tests; i++) {
            list.append(i == 0 ? "" : ",").append("{\"id\":\"[engine:junit-jupiter]/[class:dev.demo.AlphaTest]/[method:t").append(i)
                    .append("()]\",\"className\":\"dev.demo.AlphaTest\",\"verdict\":\"REACHES_CHANGE\",\"rules\":\"reaches-change\"}");
        }
        return "{\"version\":1,\"pluginVersion\":\"" + version + "\",\"task\":\"" + task + "\",\"fullRun\":false,\"run\":\"selected\","
                + "\"tests\":[" + list + "],\"inputs\":{\"unresolved\":[]},\"complete\":" + complete
                + ",\"incompleteReasons\":" + (complete ? "[]" : "[\"test output classes the map has never seen run as not in the map\"]") + "}";
    }

    private void oneTask(String answer) throws IOException {
        project(":", List.of(":"), ":test", "test.json");
        write("test.json", answer);
    }

    private static String judged(String task, String classes) {
        return narrowed(task, "1.2.3", 1, true).replaceFirst("\\{", "{\"base\":\"HEAD~1\",\"mapCommit\":\"0123456789abcdef\",\"changedCode\":[" + classes + "],");
    }

    private static String entry(String name, String state) {
        return "{\"class\":\"" + name + "\",\"state\":\"" + state + "\",\"reason\":null}";
    }

    @Test
    void theTextNamesTheChangedClassesNoTestOfTheBuildExecutes() throws IOException {
        project(":", List.of(":"), ":test", "test.json", ":it", "it.json");
        write("test.json", judged(":test", entry("a.A", "class-not-executed") + "," + entry("a.B", "class-not-executed")));
        write("it.json", judged(":it", entry("a.A", "class-not-executed") + "," + entry("a.B", "executed")));
        assertTrue(text(result(serve(call(1, "{}", true)).get(0))).contains("\nUNCOVERED: 1 changed class no recorded test executes (map at 0123456789ab): a.A."
                + " Which lines: ./gradlew yoriwakeChangedCoverage -Pyoriwake.base='HEAD~1' --no-watch-fs\n"));
        assertFalse(text(result(serve(call(1, "{\"testTask\":\"test\"}", true)).get(0))).contains("UNCOVERED"), "the tests of the other task are not asked");

        write("it.json", judged(":it", entry("a.A", "class-not-executed") + "," + entry("a.B", "class-not-executed") + "," + entry("a.C", "class-not-executed") + ","
                + entry("a.D", "class-not-executed")).replace("0123456789abcdef", "fedcba"));
        write("test.json", judged(":test", entry("a.A", "class-not-executed") + "," + entry("a.B", "class-not-executed") + "," + entry("a.C", "class-not-executed") + ","
                + entry("a.D", "class-not-executed")).replace("HEAD~1", "main"));
        assertTrue(text(result(serve(call(1, "{}", true)).get(0))).contains("\nUNCOVERED: 4 changed classes no recorded test executes (maps at 0123456789ab, fedcba):"
                + " a.A, a.B, a.C and 1 more, in changedCode. Which lines: ./gradlew yoriwakeChangedCoverage -Pyoriwake.base='HEAD~1' --no-watch-fs;"
                + " ./gradlew yoriwakeChangedCoverage -Pyoriwake.base=main --no-watch-fs\n"));

        project(":", List.of(":", ":plain"), ":test", "test.json", ":it", "it.json");
        assertFalse(text(result(serve(call(1, "{}", true)).get(0))).contains("UNCOVERED"), "a project without an answer may run it");
    }

    private List<Map<String, Object>> serve(long timeoutMillis, String... lines) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ServeEntry entry = new ServeEntry(new ByteArrayInputStream((String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8)), timeoutMillis);
        assertEquals(0, entry.run(new String[] {"--project", root.getPath()}, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)));
        List<Map<String, Object>> responses = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isEmpty()) {
                responses.add(cast(Json.parse(line)));
            }
        }
        return responses;
    }

    private List<Map<String, Object>> serve(String... lines) {
        return serve(20_000, lines);
    }

    private static String call(int id, String arguments, boolean current) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":\"yoriwake_select_tests\",\"arguments\":"
                + arguments + (current ? "," + CURRENT_META : "") + "}}";
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }

    private static Map<String, Object> result(Map<String, Object> response) {
        return cast(response.get("result"));
    }

    @SuppressWarnings("unchecked")
    private static String text(Map<String, Object> result) {
        return (String) cast(((List<Object>) result.get("content")).get(0)).get("text");
    }

    private List<String> buildArguments() throws IOException {
        File args = new File(root, "args.txt");
        return args.isFile() ? Files.readAllLines(args.toPath()) : null;
    }

    @Test
    @SuppressWarnings("unchecked")
    void discoversAndAnswersUnderTheCurrentRevision() throws IOException {
        oneTask(narrowed(":test", "1.2.3", 1, true));

        List<Map<String, Object>> responses = serve(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\",\"params\":{" + CURRENT_META + "}}",
                call(2, "{\"files\":[\"src/main/java/dev/demo/Alpha.java\"]}", true));

        Map<String, Object> discover = result(responses.get(0));
        assertEquals(Arrays.asList("2026-07-28", "2025-11-25"), discover.get("supportedVersions"));
        assertEquals("complete", discover.get("resultType"));
        Map<String, Object> called = result(responses.get(1));
        assertEquals(false, called.get("isError"));
        assertEquals("complete", called.get("resultType"));
        assertTrue(cast(called.get("_meta")).containsKey("io.modelcontextprotocol/serverInfo"));
        Map<String, Object> structured = cast(called.get("structuredContent"));
        Map<String, Object> task = cast(((List<Object>) structured.get("tasks")).get(0));
        assertEquals(1, ((List<Object>) task.get("tests")).size());
        assertEquals("./gradlew :test -Pyoriwake.select --no-watch-fs", structured.get("runCommand"));
        assertTrue(text(called).startsWith("Nothing has run yet. COMPLETE"), text(called));
        // The values travel in the request file, never on the command line.
        assertTrue(request().contains("files=src/main/java/dev/demo/Alpha.java"), request());
        assertTrue(buildArguments().contains("--offline"));
        assertEquals(1, buildArguments().stream().filter("--no-watch-fs"::equals).count(), buildArguments().toString());
        assertTrue(buildArguments().stream().noneMatch(a -> a.contains("Alpha")), String.valueOf(buildArguments()));
    }

    @Test
    void keepsShellCharactersOffTheCommandLine() throws IOException {
        oneTask(narrowed(":test", "1.2.3", 1, true));

        serve(call(1, "{\"files\":[\"a\\\"&calc&\\\"|b\"],\"classes\":[\"x^y\"]}", true));

        assertTrue(buildArguments().stream().noneMatch(a -> a.contains("calc") || a.contains("x^y")), String.valueOf(buildArguments()));
        assertTrue(request().contains("calc"), request());
    }

    @Test
    void refusesABaseThatIsNoRef() throws IOException {
        Map<String, Object> called = result(serve(call(1, "{\"base\":\"main&calc\"}", true)).get(0));

        assertEquals(true, called.get("isError"));
        assertNull(buildArguments());
    }

    private String request() throws IOException {
        return Files.readString(new File(root, "request.txt").toPath());
    }

    @Test
    void answersAfterTheLegacyHandshake() throws IOException {
        oneTask(narrowed(":test", "1.2.3", 1, true));

        List<Map<String, Object>> responses = serve(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{},"
                        + "\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}",
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
                call(2, "{}", false));

        assertEquals(2, responses.size(), responses.toString());
        assertEquals("2025-11-25", result(responses.get(0)).get("protocolVersion"));
        Map<String, Object> called = result(responses.get(1));
        assertEquals(false, called.get("isError"));
        assertNull(called.get("resultType"));
    }

    @Test
    void anUnsupportedVersionNamesTheSupportedOnes() {
        Map<String, Object> error = cast(serve(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"1999-01-01\"}}}")
                .get(0).get("error"));

        assertEquals(-32022L, error.get("code"));
        assertEquals(Arrays.asList("2026-07-28", "2025-11-25"), cast(error.get("data")).get("supported"));
    }

    @Test
    void aMalformedLineIsAParseErrorAndTheServerReadsOn() {
        List<Map<String, Object>> responses = serve("{not json", "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\"}");

        assertEquals(-32700L, cast(responses.get(0).get("error")).get("code"));
        assertEquals(7L, responses.get(1).get("id"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void onlyTheLookupIsReadOnlyAndNoToolTakesADirectory() {
        Map<String, Object> list = result(serve("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{" + CURRENT_META + "}}").get(0));

        Map<String, Object> tool = cast(((List<Object>) list.get("tools")).get(0));
        assertEquals(false, cast(tool.get("annotations")).get("readOnlyHint"));
        assertEquals(true, cast(tool.get("annotations")).get("openWorldHint"));
        Map<String, Object> lookup = cast(((List<Object>) list.get("tools")).get(1));
        assertEquals(3, ((List<Object>) list.get("tools")).size());
        Map<String, Object> done = cast(((List<Object>) list.get("tools")).get(2));
        assertEquals("yoriwake_done_check", done.get("name"));
        assertEquals(false, cast(done.get("annotations")).get("readOnlyHint"));
        assertEquals("yoriwake_tests_for", lookup.get("name"));
        assertEquals(true, cast(lookup.get("annotations")).get("readOnlyHint"));
        for (Map<String, Object> one : List.of(tool, lookup, done)) {
            assertFalse(cast(cast(one.get("inputSchema")).get("properties")).containsKey("project"));
            assertEquals(false, cast(one.get("inputSchema")).get("additionalProperties"));
        }
        assertEquals("private", list.get("cacheScope"));
        assertTrue(list.get("ttlMs") instanceof Long);
    }

    @Test
    void aFailedBuildIsAToolErrorWithItsLastLines() throws IOException {
        Files.writeString(new File(root, "exit-code").toPath(), "1");

        Map<String, Object> called = result(serve(call(1, "{}", true)).get(0));

        assertEquals(true, called.get("isError"));
        assertTrue(text(called).contains("exit 1") && text(called).contains("compiling things"), text(called));
        // Where the rules an agent was given say that a build's words are: in a block nothing in them can end.
        String text = text(called);
        int from = text.indexOf("<<<output ");
        int to = text.indexOf("<<<end of output ");
        assertTrue(from >= 0 && from < text.indexOf("compiling things") && text.indexOf("compiling things") < to, text);
    }

    @Test
    void aBuildThatWritesNoAnswerIsAToolError() {
        Map<String, Object> called = result(serve(call(1, "{}", true)).get(0));

        assertEquals(true, called.get("isError"));
        assertTrue(text(called).contains("no answer"), text(called));
    }

    @Test
    void aProjectFileWhoseAnswerIsMissingIsAToolError() throws IOException {
        project(":", List.of(":"), ":test", "test.json");

        Map<String, Object> called = result(serve(call(1, "{}", true)).get(0));

        assertEquals(true, called.get("isError"));
        assertTrue(text(called).contains(":test"), text(called));
    }

    @Test
    void aBuildThatHangsIsStoppedAndReported() throws IOException {
        Files.writeString(new File(root, "hang").toPath(), "");

        Map<String, Object> called = result(serve(1_000, call(1, "{}", true)).get(0));

        assertEquals(true, called.get("isError"));
        assertTrue(text(called).contains("did not answer"), text(called));
    }

    @Test
    void aPluginOfAnotherVersionNamesTheSetup() throws IOException {
        oneTask(narrowed(":test", "9.9.9", 1, true));

        Map<String, Object> called = result(serve(call(1, "{}", true)).get(0));

        assertEquals(true, called.get("isError"));
        assertTrue(text(called).contains("yoriwakeMcpSetup"), text(called));
    }

    @Test
    void aProjectWithoutAnAnswerIsNamedAndLeavesTheAnswerOpen() throws IOException {
        project(":", List.of(":", ":lib"), ":test", "test.json");
        write("test.json", narrowed(":test", "1.2.3", 1, true));

        Map<String, Object> structured = cast(result(serve(call(1, "{}", true)).get(0)).get("structuredContent"));

        assertEquals(List.of(":lib"), structured.get("unanswered"));
        assertEquals(false, structured.get("complete"));
    }

    @Test
    void theCommandTurnsConfigureOnDemandOffWhereTheBuildSaysSo() throws IOException {
        oneTask(narrowed(":test", "1.2.3", 1, true).replaceFirst("\\{", "{\"runCommand\":\"./gradlew :test -Pyoriwake.select " + BuildQuery.WHOLE_BUILD + "\","));

        Map<String, Object> structured = cast(result(serve(call(1, "{\"base\":\"HEAD\"}", true)).get(0)).get("structuredContent"));

        assertEquals("./gradlew :test -Pyoriwake.select -Pyoriwake.base=HEAD -Dorg.gradle.configureondemand=false --no-watch-fs", structured.get("runCommand"));
        assertEquals("./gradlew :test -Pyoriwake.select " + BuildQuery.WHOLE_BUILD + " --no-watch-fs",
                cast(((List<?>) structured.get("tasks")).get(0)).get("runCommand"), "an agent takes the task's own as soon");
    }

    @Test
    void theCommandIsOneAShellReadsWhereAProjectsNameHoldsASpace() throws IOException {
        project(":my app", List.of(":my app"), ":my app:test", "test.json");
        write("test.json", narrowed(":my app:test", "1.2.3", 1, true));

        Map<String, Object> structured = cast(result(serve(call(1, "{}", true)).get(0)).get("structuredContent"));

        assertEquals("./gradlew ':my app:test' -Pyoriwake.select --no-watch-fs", structured.get("runCommand"));
    }

    @Test
    void anOpenAnswerWithNoListedTestStillRunsItsTask() throws IOException {
        oneTask(narrowed(":test", "1.2.3", 0, false));

        Map<String, Object> structured = cast(result(serve(call(1, "{}", true)).get(0)).get("structuredContent"));

        assertEquals("./gradlew :test -Pyoriwake.select --no-watch-fs", structured.get("runCommand"));
    }

    @Test
    void nothingToRunNamesNoCommand() throws IOException {
        oneTask(narrowed(":test", "1.2.3", 0, true));

        Map<String, Object> called = result(serve(call(1, "{}", true)).get(0));

        assertNull(cast(called.get("structuredContent")).get("runCommand"));
        assertTrue(text(called).contains("Run: nothing"), text(called));
    }

    @Test
    void aTestTaskThatMatchesNothingIsAToolError() throws IOException {
        project(":", List.of(":"));

        Map<String, Object> called = result(serve(call(1, "{\"testTask\":\"nope\"}", true)).get(0));

        assertEquals(true, called.get("isError"));
        assertTrue(text(called).contains("nope"), text(called));
    }

    @Test
    void aCancelledCallStopsItsBuild() throws IOException {
        Files.writeString(new File(root, "hang").toPath(), "");
        long start = System.nanoTime();

        Map<String, Object> called = result(serve(call(1, "{}", true),
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}").get(0));

        assertEquals(true, called.get("isError"));
        assertTrue(System.nanoTime() - start < 15_000_000_000L, "the build ran on after the cancel");
    }

    private static String lookup(int id, String arguments) {
        return call(id, arguments, true).replace("yoriwake_select_tests", "yoriwake_tests_for");
    }

    private void map() throws IOException {
        File dir = new File(root, ".gradle/yoriwake/test-0123abcd");
        assertTrue(dir.mkdirs());
        Files.writeString(new File(dir, "coverage.tsv").toPath(),
                "SUCCESSFUL\t1\tdev.demo.Alpha\t[engine:junit-jupiter]/[class:dev.demo.AlphaTest]/[method:a()]\n");
        Files.writeString(new File(dir, "schema-version").toPath(), MapFiles.SCHEMA_VERSION + "\n");
    }

    @Test
    void aLookupStartsNoBuildAndIsAnsweredThoughTheInputEndsAtOnce() throws IOException {
        map();

        Map<String, Object> called = result(serve(lookup(1, "{\"classes\":[\"Alpha\"]}")).get(0));

        assertEquals(false, called.get("isError"));
        assertTrue(text(called).contains("dev.demo.AlphaTest"), text(called));
        assertTrue(cast(called.get("structuredContent")).containsKey("answers"));
        assertNull(buildArguments());
    }

    @Test
    void aLookupIsAnsweredWhileASelectCallRunsWhichCanStillBeCancelled() throws IOException {
        map();
        Files.writeString(new File(root, "hang").toPath(), "");
        PipedOutputStream client = new PipedOutputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ServeEntry entry = new ServeEntry(new PipedInputStream(client), 60_000);
        Thread server = new Thread(() -> entry.run(new String[] {"--project", root.getPath()},
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8)));
        server.start();

        send(client, call(1, "{}", true));
        await(() -> new File(root, "args.txt").isFile(), "the build never started");
        send(client, lookup(2, "{\"classes\":[\"Alpha\"]}"));
        await(() -> out.toString(StandardCharsets.UTF_8).contains("dev.demo.AlphaTest"), "the lookup waited behind the build");
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("\"id\":1"), out.toString(StandardCharsets.UTF_8));
        // The cancel reaches the build while a second lookup is still reading.
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        Lookup.afterCoverageForTests = () -> {
            reading.countDown();
            try {
                cancelled.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        send(client, lookup(3, "{\"classes\":[\"Alpha\"]}"));
        await(() -> reading.getCount() == 0, "the second lookup never read the map");
        send(client, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":1}}");
        try {
            await(() -> out.toString(StandardCharsets.UTF_8).contains("\"id\":1"), "the build ran on after the cancel");
        } finally {
            cancelled.countDown();
            Lookup.afterCoverageForTests = null;
        }
        client.close();
        try {
            server.join(30_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        assertFalse(server.isAlive(), "the server never ended");
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("\"id\":3"), out.toString(StandardCharsets.UTF_8));
    }

    private static void send(PipedOutputStream client, String line) throws IOException {
        client.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        client.flush();
    }

    private static void await(java.util.function.BooleanSupplier done, String otherwise) {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, otherwise);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Test
    void aLookupOfNothingOrOfSomethingElseIsAToolError() throws IOException {
        map();
        for (String arguments : List.of("{}", "{\"project\":\"/elsewhere\"}", "{\"classes\":\"Alpha\"}", "{\"classes\":[\"Alpha\"],\"limit\":0}",
                "{\"test\":\"\"}")) {
            assertEquals(true, result(serve(lookup(1, arguments)).get(0)).get("isError"), arguments);
        }
    }

    @Test
    void aMavenBuildGetsItsValuesThroughTheRequestFile(@TempDir File maven) throws IOException {
        Files.writeString(new File(maven, "pom.xml").toPath(), "<project/>\n");
        File mvnw = new File(maven, "mvnw");
        Files.writeString(mvnw.toPath(), String.join("\n",
                "#!/bin/sh",
                "here=$(cd \"$(dirname \"$0\")\" && pwd)",
                "printf '%s\\n' \"$@\" > \"$here/args.txt\"",
                "for a in \"$@\"; do case \"$a\" in -Dyoriwake.query.request=*) req=\"${a#-Dyoriwake.query.request=}\";; esac; done",
                "cp \"$req\" \"$here/request.txt\"",
                "out=$(sed -n 's/^outputDir=//p' \"$req\")",
                "cp \"$here\"/canned/* \"$out\"/",
                ""));
        assertTrue(mvnw.setExecutable(true));
        File answers = new File(maven, "canned");
        assertTrue(answers.mkdirs());
        Files.writeString(new File(answers, "project-lib.json").toPath(),
                "{\"version\":1,\"project\":\"dev:lib\",\"projects\":[\"dev:lib\"],\"answers\":{\"lib surefire\":\"lib.json\"}}");
        Files.writeString(new File(answers, "lib.json").toPath(), narrowed("lib surefire", "1.2.3", 1, true).replaceFirst("\\{", "{\"runCommand\":\"mvn verify\","));
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        new ServeEntry(new ByteArrayInputStream((call(1, "{\"files\":[\"a&b.java\"],\"testTask\":\"default-test\"}", true) + "\n")
                .getBytes(StandardCharsets.UTF_8)), 20_000)
                .run(new String[] {"--project", maven.getPath()}, new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8));

        Map<String, Object> structured = cast(result(cast(Json.parse(out.toString(StandardCharsets.UTF_8).trim()))).get("structuredContent"));
        assertEquals("mvn verify -Dyoriwake.select", structured.get("runCommand"));
        assertEquals("mvn verify", cast(((List<?>) structured.get("tasks")).get(0)).get("runCommand"), "Gradle's flag is none of Maven's");
        List<String> arguments = Files.readAllLines(new File(maven, "args.txt").toPath());
        assertTrue(arguments.containsAll(List.of("-o", "package", "-Dmaven.test.skip.exec=true", "yoriwake:query")), arguments.toString());
        assertTrue(arguments.stream().noneMatch(a -> a.contains("a&b") || a.equals("--no-watch-fs")), arguments.toString());
        String request = Files.readString(new File(maven, "request.txt").toPath());
        assertTrue(request.contains("a&b.java") && request.contains("execution=default-test"), request);
    }

    @Test
    void aFailedMavenBuildNamesTheDownloadOnlyWhenSomethingWasMissingOffline(@TempDir File maven) throws IOException {
        Files.writeString(new File(maven, "pom.xml").toPath(), "<project/>\n");
        File mvnw = new File(maven, "mvnw");
        for (Map.Entry<String, Boolean> failure : Map.of("COMPILATION ERROR", false,
                "Cannot access central in offline mode and the artifact has not been downloaded from it before", true).entrySet()) {
            Files.writeString(mvnw.toPath(), "#!/bin/sh\necho '[ERROR] " + failure.getKey() + "'\nexit 1\n");
            assertTrue(mvnw.setExecutable(true));
            ByteArrayOutputStream out = new ByteArrayOutputStream();

            new ServeEntry(new ByteArrayInputStream((call(1, "{}", true) + "\n").getBytes(StandardCharsets.UTF_8)), 20_000)
                    .run(new String[] {"--project", maven.getPath()}, new PrintStream(out, true, StandardCharsets.UTF_8),
                            new PrintStream(err, true, StandardCharsets.UTF_8));

            String answer = text(result(cast(Json.parse(out.toString(StandardCharsets.UTF_8).trim()))));
            assertTrue(answer.contains(failure.getKey()), answer);
            assertEquals(failure.getValue(), answer.contains("run mvn package -DskipTests once"), answer);
        }
    }

    @Test
    void aFullRunSaysSoFirst() throws IOException {
        oneTask("{\"version\":1,\"pluginVersion\":\"1.2.3\",\"task\":\":test\",\"fullRun\":true,\"run\":\"everything\","
                + "\"inputs\":{\"unresolved\":[]},\"complete\":true,\"incompleteReasons\":[]}");

        Map<String, Object> called = result(serve(call(1, "{}", true)).get(0));

        assertTrue(text(called).startsWith("Nothing has run yet. FULL RUN: every test of :test runs"), text(called));
    }

    @Test
    void anUnresolvedClassIsAToolErrorCarryingTheAnswer() throws IOException {
        oneTask(narrowed(":test", "1.2.3", 1, false).replace("\"unresolved\":[]", "\"unresolved\":[\"dev.demo.Nope\"]"));

        Map<String, Object> called = result(serve(call(1, "{\"classes\":[\"dev.demo.Nope\"]}", true)).get(0));

        assertEquals(true, called.get("isError"));
        assertTrue(text(called).contains("dev.demo.Nope"), text(called));
        assertTrue(called.containsKey("structuredContent"));
    }

    @Test
    void aValueThatCouldBeASwitchNeverStartsTheBuild() throws IOException {
        for (String arguments : Arrays.asList(
                "{\"files\":[\"-Pyoriwake.mode=optimistic\"]}",
                "{\"testTask\":\"--init-script=evil.gradle\"}",
                "{\"base\":\"main\\n-I\"}",
                "{\"classes\":[\"a\\u0000b\"]}",
                "{\"project\":\"/elsewhere\"}")) {
            Map<String, Object> called = result(serve(call(1, arguments, true)).get(0));

            assertEquals(true, called.get("isError"), arguments);
            assertNull(buildArguments(), "the build started for " + arguments);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void aCutListSavesTheFullAnswer() throws IOException {
        oneTask(narrowed(":test", "1.2.3", 600, true).replaceFirst("\\{", "{\"runCommand\":\"./gradlew :test -Pyoriwake.select\","));

        Map<String, Object> called = result(serve(call(1, "{\"limit\":500}", true)).get(0));

        Map<String, Object> structured = cast(called.get("structuredContent"));
        Map<String, Object> task = cast(((List<Object>) structured.get("tasks")).get(0));
        assertEquals(500, ((List<Object>) task.get("tests")).size());
        assertEquals(true, task.get("truncated"));
        assertEquals(false, structured.get("complete"));
        File full = new File((String) structured.get("fullAnswer"));
        assertEquals(new File(root, ".gradle/yoriwake-mcp/last-query.json").getCanonicalPath(), full.getCanonicalPath());
        Map<String, Object> saved = cast(Json.parse(Files.readString(full.toPath())));
        assertEquals(600, ((List<Object>) cast(((List<Object>) saved.get("tasks")).get(0)).get("tests")).size());
        assertEquals("./gradlew :test -Pyoriwake.select --no-watch-fs", cast(((List<?>) saved.get("tasks")).get(0)).get("runCommand"));
        assertTrue(text(called).contains(full.getAbsolutePath()), text(called));
    }

    @Test
    void theRootIsFoundAboveTheStartingDirectory() {
        File below = new File(root, "app/src");
        assertTrue(below.mkdirs());

        BuildQuery found = BuildQuery.find(below, 1000, new PrintStream(new ByteArrayOutputStream()));

        assertEquals(root.getAbsoluteFile(), found.root);
        assertEquals(BuildQuery.Host.GRADLE, found.host);
    }

    @Test
    void withNoBuildEveryCallFails(@TempDir File nowhere) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new ServeEntry(new ByteArrayInputStream((call(1, "{}", true) + "\n").getBytes(StandardCharsets.UTF_8)), 1000)
                .run(new String[] {"--project", nowhere.getPath()}, new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8));

        assertEquals(true, result(cast(Json.parse(out.toString(StandardCharsets.UTF_8).trim()))).get("isError"));
    }

    @Test
    void stdoutCarriesNothingButMessages() throws IOException {
        oneTask(narrowed(":test", "1.2.3", 1, true));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new ServeEntry(new ByteArrayInputStream((call(1, "{}", true) + "\n").getBytes(StandardCharsets.UTF_8)), 20_000)
                .run(new String[] {"--project", root.getPath()}, new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8));

        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            assertEquals("2.0", cast(Json.parse(line)).get("jsonrpc"), line);
        }
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("compiling things"));
    }
}
