package io.github.zeuspizza.yoriwake.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Lookups in maps written by hand. What matters most: an answer without tests always says why, and
 * nothing of a map that is torn, replaced meanwhile or of another format is ever shown.
 */
class LookupTest {

    private static final String JUPITER = "[engine:junit-jupiter]/[class:";

    @TempDir
    File root;

    @BeforeEach
    void build() throws IOException {
        Files.writeString(new File(root, "settings.gradle.kts").toPath(), "");
        Files.writeString(new File(root, "gradlew").toPath(), "exit 1\n");
    }

    private File map(String name, String... rows) throws IOException {
        return mapIn(".gradle/yoriwake/" + name + "-0123abcd", rows);
    }

    private File mapIn(String place, String... rows) throws IOException {
        File dir = new File(root, place);
        assertTrue(dir.mkdirs());
        write(dir, "coverage.tsv", String.join("\n", rows) + "\n");
        write(dir, "scope", "com.acme\n");
        write(dir, "capture-commit", "abc123\n");
        write(dir, "schema-version", MapFiles.SCHEMA_VERSION + "\n");
        return dir;
    }

    private static void write(File dir, String name, String text) throws IOException {
        Files.writeString(new File(dir, name).toPath(), text);
    }

    private static String passed(long nanos, String classes, String id) {
        return "SUCCESSFUL\t" + nanos + "\t" + classes + "\t" + id;
    }

    private static String jupiter(String testClass, String method) {
        return JUPITER + testClass + "]/[method:" + method + "]";
    }

    private Lookup.Answer ask(List<String> classes, List<String> files, String test, Integer limit) {
        BuildQuery build = BuildQuery.find(root, 0, new PrintStream(new ByteArrayOutputStream()));
        return Lookup.answer(build, new Lookup.Request(classes, files, test, limit));
    }

    private Map<String, Object> askClass(String name) {
        return only(ask(List.of(name), List.of(), null, null));
    }

    private Map<String, Object> askFile(String path) {
        return only(ask(List.of(), List.of(path), null, null));
    }

    private Map<String, Object> askTest(String test) {
        return only(ask(List.of(), List.of(), test, null));
    }

    private static Map<String, Object> only(Lookup.Answer answer) {
        assertFalse(answer.failed, answer.text);
        List<Map<String, Object>> answers = list(answer.structured, "answers");
        assertEquals(1, answers.size());
        return answers.get(0);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> from, String key) {
        return (List<Map<String, Object>>) from.get(key);
    }

    private static Map<String, Object> ran(Map<String, Object> answer) {
        assertEquals(1, list(answer, "ranIn").size(), answer.toString());
        return list(answer, "ranIn").get(0);
    }

    private static List<Object> testClasses(Map<String, Object> answer) {
        return list(ran(answer), "testClasses").stream().map(one -> one.get("testClass")).collect(Collectors.toList());
    }

    /** The one state a class no test ran is in. */
    private static String state(Map<String, Object> answer) {
        assertEquals(List.of(), answer.get("ranIn"));
        assertEquals(1, list(answer, "notRunIn").size(), answer.toString());
        return (String) list(answer, "notRunIn").get(0).get("state");
    }

    @Test
    void theTestThatTouchesFewestClassesComesFirstThenTheShortestThenTheId() throws IOException {
        map("test",
                passed(1, "com.acme.Foo,com.acme.A,com.acme.B", jupiter("com.acme.WideTest", "a()")),
                passed(900, "com.acme.Foo,com.acme.SlowTest", jupiter("com.acme.SlowTest", "a()")),
                passed(5, "com.acme.Foo,com.acme.ZTest", jupiter("com.acme.ZTest", "a()")),
                passed(5, "com.acme.Foo,com.acme.CTest", jupiter("com.acme.CTest", "a()")),
                passed(1, "com.acme.Foo,com.acme.A,com.acme.B,com.acme.C", jupiter("com.acme.CTest", "b()")),
                passed(1, "com.acme.Food", jupiter("com.acme.OtherTest", "a()")));

        Map<String, Object> answer = askClass("com.acme.Foo");

        assertEquals(List.of("com.acme.CTest", "com.acme.ZTest", "com.acme.SlowTest", "com.acme.WideTest"), testClasses(answer));
        Map<String, Object> ran = ran(answer);
        assertEquals(5, ran.get("tests"));
        assertEquals(6, ran.get("ofRecordedTests"));
        assertEquals(4, ran.get("inTestClasses"));
        assertEquals("abc123", ran.get("recordedAt"));
        Map<String, Object> closest = list(ran, "testClasses").get(0);
        assertEquals("com.acme.CTest.a()", closest.get("closestTest"));
        assertEquals(2, closest.get("tests"));
        assertEquals(2, closest.get("classesTouched"));
    }

    @Test
    void tenTestClassesAreListedUnlessTheLimitSaysMore() throws IOException {
        List<String> rows = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            rows.add(passed(i, "com.acme.Foo", jupiter("com.acme.T" + i, "a()")));
        }
        map("test", rows.toArray(new String[0]));

        assertEquals(10, testClasses(askClass("Foo")).size());
        assertEquals(2, ran(askClass("Foo")).get("testClassesLeftOut"));
        Map<String, Object> all = only(ask(List.of("Foo"), List.of(), null, 12));
        assertEquals(12, testClasses(all).size());
        assertNull(ran(all).get("testClassesLeftOut"));
    }

    @Test
    void aTestThatDidNotPassComesAfterThoseThatDid() throws IOException {
        map("test",
                "FAILED\t1\tcom.acme.Foo\t" + jupiter("com.acme.BrokenTest", "a()"),
                passed(9, "com.acme.Foo,com.acme.A,com.acme.B", jupiter("com.acme.WideTest", "a()")),
                "FAILED\t1\t\t" + jupiter("com.acme.BrokenTest", "dies()"),
                "SKIPPED\t0\tcom.acme.Foo\t" + jupiter("com.acme.OffTest", "a()"));

        Lookup.Answer answer = ask(List.of("Foo"), List.of(), null, null);

        assertEquals(List.of("com.acme.WideTest", "com.acme.BrokenTest"), testClasses(only(answer)));
        assertEquals(3, ran(only(answer)).get("ofRecordedTests"));
        assertTrue(answer.text.contains("recorded as FAILED, so it may have stopped early"), answer.text);
    }

    @Test
    void theRoundsOfAFlakyTestCountOnceWithEveryClassAndTheLongestTime() throws IOException {
        String flaky = jupiter("com.acme.FlakyTest", "a()");
        map("test",
                "FLAKY\t1000\tcom.acme.Foo,com.acme.A\t" + flaky,
                "FLAKY\t3000\tcom.acme.A,com.acme.B,com.acme.C\t" + flaky,
                "UNKNOWN\t2000\t\t" + flaky);

        Map<String, Object> ran = ran(askClass("Foo"));

        assertEquals(1, ran.get("tests"));
        assertEquals(1, ran.get("ofRecordedTests"));
        Map<String, Object> closest = list(ran, "testClasses").get(0);
        assertEquals(4, closest.get("classesTouched"));
        assertEquals(0.003, closest.get("durationMillis"));
        assertEquals("FLAKY", closest.get("outcome"));
    }

    @Test
    void aClassOnlyTheSetUpRanNamesItsTestClasses() throws IOException {
        map("test",
                passed(1, "com.acme.ATest", jupiter("com.acme.ATest", "a()")),
                "NONE\t0\tcom.acme.Foo\t[yoriwake:class]" + JUPITER + "com.acme.ATest]|" + JUPITER + "com.acme.BTest]",
                "NONE\t0\tcom.acme.Start\t[yoriwake:unattributed]");

        Map<String, Object> setUp = ran(askClass("com.acme.Foo"));
        assertEquals(0, setUp.get("tests"));
        assertEquals(List.of("com.acme.ATest", "com.acme.BTest"), setUp.get("usedInSetUpOf"));
        assertTrue(((String) setUp.get("message")).contains("may still depend on it"));

        Lookup.Answer start = ask(List.of("com.acme.Start"), List.of(), null, null);
        assertEquals(true, ran(only(start)).get("ranAtJvmStart"));
        assertTrue(start.text.contains("ran at JVM start, for no one test"), start.text);
    }

    @Test
    void aSetUpIsNamedBesideTheTestsOfOtherClassesOnly() throws IOException {
        map("test",
                passed(1, "com.acme.Foo", jupiter("com.acme.ATest", "a()")),
                "NONE\t0\tcom.acme.Foo\t[yoriwake:class]" + JUPITER + "com.acme.ATest]|" + JUPITER + "com.acme.BTest]");

        Map<String, Object> ran = ran(askClass("Foo"));
        assertEquals(List.of("com.acme.BTest"), ran.get("usedInSetUpOf"));
        assertEquals(true, list(ran, "testClasses").get(0).get("usedInItsSetUp"));
    }

    @Test
    void anAnswerWithoutTestsSaysWhy() throws IOException {
        File dir = map("test", passed(1, "com.acme.ATest", jupiter("com.acme.ATest", "a()")));
        write(dir, "loaded.txt", "com.acme.Loaded\n");
        write(dir, "first-touch.tsv", "w1\t3\tcom.acme.Read\n");

        assertEquals("not-executed", state(askClass("com.acme.Loaded")));
        assertEquals("not-executed", state(askClass("com.acme.Read")));
        assertEquals("never-seen", state(askClass("com.acme.Laoded")));
        assertEquals("never-seen", state(askClass("Laoded")));
        assertEquals("outside-scope", state(askClass("org.other.Foo")));
        assertEquals("no-class-of-this-path", state(askFile("src/main/java/com/acme/New.java")));
        assertEquals("not-a-source", askFile("build.gradle.kts").get("state"));
        for (String odd : List.of("README", "src/.kt", ".java", "src/")) {
            assertEquals("not-a-source", askFile(odd).get("state"), odd);
        }
    }

    @Test
    void aClassIsNeverCalledUnseenWhereAJvmsLoadsAreUnknown() throws IOException {
        File dir = map("test", passed(1, "com.acme.ATest", jupiter("com.acme.ATest", "a()")));
        write(dir, "first-touch.tsv", "w1\t0\t*\n");

        assertEquals("not-observed", state(askClass("com.acme.Foo")));
    }

    @Test
    void everyAnswerCarriesTheNoteAndTheCommit() throws IOException {
        File dir = map("test", passed(1, "com.acme.Foo", jupiter("com.acme.ATest", "a()")));
        assertTrue(new File(dir, "capture-commit").delete());

        for (Lookup.Answer answer : List.of(ask(List.of("Foo"), List.of(), null, null), ask(List.of("Nope"), List.of(), null, null),
                ask(List.of(), List.of(), "ATest", null))) {
            assertEquals("For finding and reading tests. Which tests a change needs: yoriwake_select_tests.", answer.structured.get("note"));
            assertTrue(answer.text.endsWith(Lookup.NOTE + "\n"), answer.text);
            assertTrue(answer.text.contains("Recorded at an unknown commit: test (1 test)"), answer.text);
            assertTrue(list(answer.structured, "maps").get(0).containsKey("recordedAt"));
            assertNull(list(answer.structured, "maps").get(0).get("recordedAt"));
        }
    }

    @Test
    void withNoMapTheAnswerNamesWhereItLookedAndHowToRecordOne() throws IOException {
        assertTrue(new File(root, ".gradle/yoriwake/test-0123abcd").mkdirs());

        Lookup.Answer answer = ask(List.of("Foo"), List.of(), null, null);

        assertTrue(answer.failed);
        assertTrue(answer.text.contains(new File(root, ".gradle/yoriwake").getPath()) && answer.text.contains("./gradlew test --no-watch-fs"), answer.text);
    }

    @Test
    void aMapThatCannotBeUsedShowsNothingOfItself() throws IOException {
        String row = passed(1, "com.acme.Foo", jupiter("com.acme.ATest", "a()"));
        write(map("newer", row), "schema-version", "99\n");
        assertTrue(new File(map("writing", row), "schema-version").delete());
        write(map("torn", row), "coverage.tsv", row + "\nSUCCESSFUL\t1\n");
        write(map("cut", row, row), "coverage.tsv", row + "\n" + row.substring(0, row.length() - 20));
        write(map("empty", row), "coverage.tsv", "\n");
        assertTrue(new File(root, ".gradle/yoriwake/first-0123abcd/raw").mkdirs());

        Lookup.Answer answer = ask(List.of("Foo"), List.of(), null, null);

        assertTrue(answer.failed);
        assertEquals(List.of(), answer.structured.get("answers"));
        assertFalse(answer.text.contains("ATest"), answer.text);
        Map<Object, Object> states = list(answer.structured, "notRead").stream().collect(Collectors.toMap(one -> one.get("maps"), one -> one.get("state")));
        assertEquals(Map.of(List.of("newer"), "other-format", List.of("first", "writing"), "being-written", List.of("torn"), "unreadable",
                List.of("cut"), "unreadable", List.of("empty"), "unreadable"), states);
        assertTrue(answer.text.contains("format '99'") && answer.text.contains("this map is being written, or its last recording was interrupted; ask again"),
                answer.text);
    }

    @Test
    void aMapWrittenAnewWhileItIsReadIsNotUsed() throws IOException {
        File dir = map("test", passed(1, "com.acme.Foo", jupiter("com.acme.ATest", "a()")));

        File version = new File(dir, "schema-version");
        File coverage = new File(dir, "coverage.tsv");
        for (Runnable meanwhile : List.<Runnable>of(
                () -> assertTrue(version.setLastModified(version.lastModified() + 5_000)),
                () -> assertTrue(coverage.setLastModified(coverage.lastModified() + 5_000)),
                () -> assertTrue(version.delete()))) {
            Lookup.afterCoverageForTests = meanwhile;
            try {
                Lookup.Answer answer = ask(List.of("Foo"), List.of(), null, null);
                assertEquals("being-written", list(answer.structured, "notRead").get(0).get("state"));
                assertFalse(answer.text.contains("ATest"), answer.text);
            } finally {
                Lookup.afterCoverageForTests = null;
            }
        }
    }

    @Test
    void anotherMapStillAnswersBesideOneThatCannot() throws IOException {
        String row = passed(1, "com.acme.Foo", jupiter("com.acme.ATest", "a()"));
        map("app-test", row);
        assertTrue(new File(map("lib-test", row), "schema-version").delete());

        Lookup.Answer answer = ask(List.of("Foo"), List.of(), null, null);

        assertEquals("app-test", ran(only(answer)).get("map"));
        assertTrue(answer.text.contains("lib-test: this map is being written"), answer.text);
    }

    @Test
    void aTaskWithoutAMapIsNamedBesideOneThatHasIt() throws IOException {
        map("app-test", passed(1, "com.acme.Foo", jupiter("com.acme.ATest", "a()")));
        assertTrue(new File(root, ".gradle/yoriwake/lib-test-0123abcd").mkdirs());

        Lookup.Answer answer = ask(List.of("Foo"), List.of(), null, null);

        assertEquals("no-map", list(answer.structured, "notRead").get(0).get("state"));
        assertTrue(answer.text.contains("lib-test: no map here"), answer.text);
    }

    @Test
    void aClassNamesItsNestedAndFileLevelOnesThatAreNotCounted() throws IOException {
        map("test",
                passed(1, "com.acme.Outer", jupiter("com.acme.ATest", "a()")),
                passed(1, "com.acme.Outer$Inner", jupiter("com.acme.BTest", "a()")),
                passed(1, "com.acme.OuterKt", jupiter("com.acme.BTest", "b()")),
                passed(1, "com.acme.Only$Nested", jupiter("com.acme.CTest", "a()")),
                passed(1, "com.acme.Obj$", jupiter("com.acme.DTest", "a()")));

        Map<String, Object> outer = ran(askClass("com.acme.Outer"));
        assertEquals(1, outer.get("tests"));
        assertEquals(List.of("com.acme.Outer$Inner", "com.acme.OuterKt"), outer.get("notCountedClasses"));
        assertTrue(outer.get("notCounted").toString().contains("2 more tests ran only"), outer.toString());
        assertEquals("named-by-parts", state(askClass("com.acme.Only")));
        assertEquals("named-by-parts", state(askClass("Only")));
        assertEquals(List.of("com.acme.DTest"), testClasses(askClass("com.acme.Obj")));
    }

    @Test
    void theHiddenClassesAJvmLoadedAreNoneOfAFiles() throws IOException {
        write(map("test", passed(1, "com.acme.Foo", jupiter("com.acme.ATest", "a()"))), "loaded.txt", "com.acme.Foo$$Lambda/0x00007f\ncom.acme.Foo\n");

        assertEquals(List.of("com.acme.Foo"), askFile("src/com/acme/Foo.java").get("classes"));
    }

    @Test
    void aNamesControlCharactersAndLengthStayOutOfTheText() throws IOException {
        String odd = "x\u001b[2J\u2028" + "y".repeat(1000);
        map("test", passed(1, "com.acme.Foo", JUPITER + "com.acme.ATest]/[test-factory:a()]/[dynamic-test:" + odd + "]"));

        String text = ask(List.of("Foo"), List.of(), null, null).text;

        assertTrue(text.contains("x\\u001b") && text.contains("\\u2028"), text);
        assertFalse(text.contains("y".repeat(400)), text);
    }

    @Test
    void theMapsOfBothToolsAnswerTogetherAndTheSilentOnesInOneLine() throws IOException {
        String other = passed(1, "com.acme.B", jupiter("com.acme.BTest", "b()"));
        map("a-test", passed(1, "com.acme.Foo", jupiter("com.acme.ATest", "a()")));
        map("b-test", other);
        mapIn(".yoriwake/yoriwake/com.acme-c-maven-surefire-plugin-default-test-0123abcd", other);

        Map<String, Object> answer = askClass("com.acme.Foo");

        assertEquals("a-test", ran(answer).get("map"));
        assertEquals(List.of("b-test", "com.acme-c-maven-surefire-plugin-default-test"), list(answer, "notRunIn").get(0).get("maps"));
    }

    @Test
    void aFileIsTheClassItsPathNamesWithItsNestedAndTopLevelOnes() throws IOException {
        map("test", passed(1, "com.acme.Foo$Inner", jupiter("com.acme.ATest", "a()")),
                passed(1, "com.acme.FooKt", jupiter("com.acme.BTest", "a()")),
                passed(1, "com.acme.Date_utilsKt", jupiter("com.acme.CTest", "a()")),
                passed(1, "com.acme.FooBar,com.acme.other.Foo", jupiter("com.acme.DTest", "a()")));

        Map<String, Object> answer = askFile("app/src/main/kotlin/com/acme/Foo.kt");

        assertEquals(List.of("com.acme.Foo$Inner", "com.acme.FooKt"), answer.get("classes"));
        assertEquals(List.of("com.acme.ATest", "com.acme.BTest"), testClasses(answer));
        assertEquals("Other classes declared in this file are not covered; ask for them by class.", answer.get("fileNote"));
        assertEquals(List.of("com.acme.CTest"), testClasses(askFile("src\\com\\acme\\date-utils.kt")));
        assertEquals(List.of("com.acme.Foo$Inner"), askFile("src/com/acme/Foo.java").get("classes"));
    }

    @Test
    void theLongestNameThePathEndsInWinsOverEveryMap() throws IOException {
        map("a-test", passed(1, "Foo,acme.Foo", jupiter("com.acme.ATest", "a()")));
        map("b-test", passed(1, "com.acme.Foo", jupiter("com.acme.BTest", "a()")));

        Map<String, Object> answer = askFile("src/main/java/com/acme/Foo.java");

        assertEquals(List.of("com.acme.Foo"), answer.get("classes"));
        assertEquals("b-test", ran(answer).get("map"));
    }

    @Test
    void aFileOutsideItsPackagesDirectoryNamesTheClassesThatMayBeMeant() throws IOException {
        map("test", passed(1, "com.acme.deep.Foo", jupiter("com.acme.ATest", "a()")));

        String message = (String) list(askFile("src/main/kotlin/Foo.kt"), "notRunIn").get(0).get("message");

        assertEquals("the path names no recorded class; ask by class (recorded in another package: com.acme.deep.Foo)", message);
    }

    @Test
    void aShortNameIsEveryClassItEndsAndAFullOneOnlyItself() throws IOException {
        map("test", passed(1, "com.acme.a.Foo,com.acme.Box$Foo", jupiter("com.acme.ATest", "a()")),
                passed(1, "com.acme.b.Foo", jupiter("com.acme.BTest", "a()")),
                passed(1, "com.acme.Box$Lid", jupiter("com.acme.CTest", "a()")));

        Map<String, Object> shortName = askClass("Foo");
        assertEquals(List.of("com.acme.a.Foo", "com.acme.b.Foo"), shortName.get("classes"));
        assertTrue(shortName.containsKey("classesNote"));
        assertEquals(List.of("com.acme.BTest"), testClasses(askClass("com.acme.b.Foo")));
        assertEquals(List.of("com.acme.Box$Lid"), askClass("Box.Lid").get("classes"));
        assertEquals(List.of("com.acme.Box$Lid"), askClass("com/acme/Box$Lid").get("classes"));
        assertEquals(List.of("com.acme.Box$Lid"), askClass("Lid").get("classes"));
    }

    @Test
    void aNameNoClassCanHaveEndsTheSearch() throws IOException {
        map("test", passed(1, "com.acme.Foo,com.acme.B", jupiter("com.acme.ATest", "a()")));

        for (String odd : List.of(",", ".", "$", "$$", "Foo,com", ",com.acme.B", "a b")) {
            assertEquals(List.of(), askClass(odd).get("ranIn"), odd);
        }
    }

    @Test
    void eachEnginesIdGroupsUnderTheClassToRead() throws IOException {
        map("test",
                passed(1, "com.acme.Foo", "[engine:junit-vintage]/[runner:com.acme.VintageTest]/[test:adds(com.acme.VintageTest)]"),
                passed(2, "com.acme.Foo", "[engine:junit-vintage]/[runner:com.acme.AllTests]/[test:com.acme.MemberTest]/[test:adds(com.acme.MemberTest)]"),
                passed(3, "com.acme.Foo", JUPITER + "com.acme.OuterTest]/[nested-class:Inner]/[method:a()]"),
                passed(4, "com.acme.Foo", "[engine:spock]/[spec:com.acme.FooSpec]/[feature:$spock_feature_0_0]/[iteration:0]"),
                passed(5, "com.acme.Foo", "[engine:junit-platform-suite]/[suite:com.acme.Suite]/" + jupiter("com.acme.SuiteMemberTest", "a()")),
                passed(6, "com.acme.Foo", "[engine:cucumber]/[feature:classpath%3Afoo.feature]/[scenario:3]"));

        Map<String, Object> answer = askClass("Foo");

        assertEquals(List.of("com.acme.VintageTest", "com.acme.MemberTest", "com.acme.OuterTest", "com.acme.FooSpec", "com.acme.SuiteMemberTest",
                "classpath:foo.feature"), testClasses(answer));
        List<Object> shown = list(ran(answer), "testClasses").stream().map(one -> one.get("closestTest")).collect(Collectors.toList());
        assertEquals("com.acme.VintageTest.adds", shown.get(0));
        assertEquals("com.acme.MemberTest.adds", shown.get(1));
        assertEquals("com.acme.OuterTest$Inner.a()", shown.get(2));
    }

    @Test
    void anIdWithATabStaysOneRecordAndOneLine() throws IOException {
        String id = JUPITER + "com.acme.ATest]/[test-template:a(java.lang.String)]/[test-template-invocation:x\\ty]";
        map("test", passed(1, "com.acme.Foo", id));

        Lookup.Answer answer = ask(List.of("Foo"), List.of(), null, null);

        assertEquals(id.replace("\\t", "\t"), list(ran(only(answer)), "testClasses").get(0).get("closestTestId"));
        assertFalse(answer.text.contains("\t"), answer.text);
    }

    @Test
    void aTestNamesTheClassesItRanWithinTheScope() throws IOException {
        map("test",
                passed(1, "com.acme.ATest,com.acme.Foo", jupiter("com.acme.ATest", "a()")),
                passed(1, "com.acme.ATest,com.acme.Bar", JUPITER + "com.acme.ATest]/[nested-class:Inner]/[test-template:b(int)]/[test-template-invocation:#1]"),
                "NONE\t0\tcom.acme.Foo,com.acme.Db\t[yoriwake:class]" + JUPITER + "com.acme.ATest]",
                "SKIPPED\t0\t\t" + jupiter("com.acme.OffTest", "a()"),
                passed(1, "com.acme.Zed", jupiter("com.acme.BATest", "a()")));

        Map<String, Object> whole = list(askTest("ATest"), "ran").get(0);
        assertEquals(List.of("com.acme.ATest", "com.acme.Bar", "com.acme.Foo"), whole.get("classes"));
        assertEquals(List.of("com.acme.Db"), whole.get("alsoInSetUp"));
        assertEquals("Only classes of the recorded scope (com.acme) are listed.", whole.get("scopeNote"));
        for (String method : List.of("com.acme.ATest.a", "ATest#a", "ATest.a()", jupiter("com.acme.ATest", "a()"))) {
            assertEquals(List.of("com.acme.ATest", "com.acme.Foo"), list(askTest(method), "ran").get(0).get("classes"), method);
        }
        for (String nested : List.of("ATest.Inner", "com.acme.ATest$Inner", "ATest.Inner.b", "ATest.b(int)")) {
            assertEquals(List.of("com.acme.ATest", "com.acme.Bar"), list(askTest(nested), "ran").get(0).get("classes"), nested);
        }
        assertTrue(((String) list(askTest("OffTest"), "ran").get(0).get("message")).contains("skipped"));
        assertEquals(List.of("com.acme.Db", "com.acme.Foo"), list(askTest("ATest.b"), "ran").get(0).get("alsoInSetUp"));
        assertEquals("no-such-method", list(askTest("ATest.nope"), "notIn").get(0).get("state"));
        assertEquals("no-such-test", list(askTest("NopeTest"), "notIn").get(0).get("state"));
    }

    @Test
    void aTestThatDidNotPassSaysItsListMayBeShort() throws IOException {
        map("test", "FAILED\t1\t\t" + jupiter("com.acme.BadTest", "boom()"), "UNKNOWN\t1\t\t" + jupiter("com.acme.BadTest", "lost()"),
                passed(1, "com.acme.Foo", jupiter("com.acme.GoodTest", "a()")));

        assertEquals("2 tests did not pass or left no coverage, so the list may be short", list(askTest("BadTest"), "ran").get(0).get("incomplete"));
        assertNull(list(askTest("GoodTest"), "ran").get(0).get("incomplete"));
    }

    @Test
    void theNameAnAnswerPrintsFindsItsTestAgain() throws IOException {
        for (String id : List.of(
                JUPITER + "com.acme.PTest]/[test-template:adds(int)]/[test-template-invocation:#1]",
                "[engine:kotest]/[spec:com.acme.KSpec]/[test:adds 1.5 things]",
                JUPITER + "com.acme.SubTest]/[fq-nested-class:com.acme.BaseTest$Inner]/[method:a()]",
                "[engine:junit-vintage]/[runner:com.acme.VintageTest]/[test:adds[0](com.acme.VintageTest)]",
                "[engine:jqwik]/[class:com.acme.QTest]/[class:com.acme.QTest$Group]/[property:holds]")) {
            Files.deleteIfExists(new File(root, ".gradle/yoriwake/test-0123abcd/coverage.tsv").toPath());
            if (new File(root, ".gradle/yoriwake/test-0123abcd").isDirectory()) {
                write(new File(root, ".gradle/yoriwake/test-0123abcd"), "coverage.tsv", passed(1, "com.acme.Foo", id) + "\n");
            } else {
                map("test", passed(1, "com.acme.Foo", id));
            }
            String shown = (String) list(ran(askClass("Foo")), "testClasses").get(0).get("closestTest");
            assertEquals(List.of("com.acme.Foo"), list(askTest(shown), "ran").get(0).get("classes"), shown);
        }
        assertEquals("com.acme.QTest$Group", list(askTest("QTest.Group"), "ran").get(0).get("testClass"));
    }

    @Test
    void anOuterClassFindsAStaticNestedTestClassAndAnInheritedNestedOneItsMethod() throws IOException {
        map("test", passed(1, "com.acme.Foo", jupiter("com.acme.Outer$SnTest", "b()")),
                passed(1, "com.acme.Bar", JUPITER + "com.acme.SubTest]/[fq-nested-class:com.acme.BaseTest$Inner]/[method:a()]"));

        assertEquals(List.of("com.acme.Foo"), list(askTest("Outer"), "ran").get(0).get("classes"));
        assertEquals(List.of("com.acme.Bar"), list(askTest("SubTest.Inner.a"), "ran").get(0).get("classes"));
    }

    @Test
    void aVeryLongTestNameIsNoTrouble() throws IOException {
        map("test", passed(1, "com.acme.Foo", "[engine:junit-vintage]/[runner:com.acme.ATest]/[test:m(" + "a.".repeat(20_000) + "b c)]"));

        assertEquals(List.of("com.acme.ATest"), testClasses(askClass("Foo")));
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = "a symbolic link needs a privilege there")
    void aMapThatLeadsOutOfTheBuildIsNotRead(@TempDir File elsewhere) throws IOException {
        File dir = map("test", passed(1, "com.acme.Foo", jupiter("com.acme.ATest", "a()")));
        File coverage = new File(dir, "coverage.tsv");
        File moved = new File(elsewhere, "coverage.tsv");
        Files.move(coverage.toPath(), moved.toPath());
        Files.createSymbolicLink(coverage.toPath(), moved.toPath());

        Lookup.Answer answer = ask(List.of("Foo"), List.of(), null, null);

        assertTrue(answer.failed);
        assertTrue(answer.text.contains("leads outside the build's root"), answer.text);
    }

    private int run(ByteArrayOutputStream out, ByteArrayOutputStream err, String... args) {
        List<String> all = new ArrayList<>(List.of("lookup", "--project", root.getPath()));
        all.addAll(List.of(args));
        return Main.run(Main.ENTRIES, all.toArray(new String[0]), new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @Test
    @SuppressWarnings("unchecked")
    void theCommandLineGivesTheSameAnswer() throws IOException {
        map("test", passed(1, "com.acme.Foo", jupiter("com.acme.ATest", "a()")), passed(1, "com.acme.Foo", jupiter("com.acme.BTest", "a()")));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        assertEquals(0, run(out, err, "--class=Foo", "--limit", "1", "--json"));

        Lookup.Answer same = ask(List.of("Foo"), List.of(), null, 1);
        assertEquals(Json.write(same.structured), out.toString(StandardCharsets.UTF_8).trim());
        out.reset();
        assertEquals(0, run(out, err, "--file", "src/com/acme/Foo.java", "--test", "ATest"));
        assertEquals(ask(List.of(), List.of("src/com/acme/Foo.java"), "ATest", null).text, out.toString(StandardCharsets.UTF_8));
        assertEquals("", err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void theCommandLineRefusesWhatItCannotRead() {
        for (String[] args : new String[][] {{}, {"--class"}, {"--class="}, {"--limit", "0", "--class", "Foo"}, {"--clas", "Foo"}}) {
            assertEquals(2, run(new ByteArrayOutputStream(), new ByteArrayOutputStream(), args), String.join(" ", args));
        }
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertEquals(1, run(new ByteArrayOutputStream(), err, "--class", "Foo"));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("no map in"), err.toString(StandardCharsets.UTF_8));
    }
}
