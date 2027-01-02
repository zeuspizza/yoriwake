package io.github.zeuspizza.yoriwake.mcp;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Which recorded tests ran a class, and which classes a test ran, read from the maps on disk with
 * no process started. It finds tests to read; it never says which tests a change needs, and an
 * answer without tests always names why, since a test may depend on a class it never executes.
 */
final class Lookup {

    static final String NOTE = "For finding and reading tests. Which tests a change needs: yoriwake_select_tests.";
    static final String FILE_NOTE = "Other classes declared in this file are not covered; ask for them by class.";
    static final int DEFAULT_LIMIT = 10;
    /** What a test ran is one name a line, so its default is longer than the list of test classes. */
    static final int DEFAULT_CLASSES = 100;
    private static final int MAX_NAMES = 20;
    private static final int MAX_LENGTH = 300;

    /** What a call asks; {@code limit} is null for each list's own default. */
    static final class Request {
        final List<String> classes;
        final List<String> files;
        final String test;
        final Integer limit;

        Request(List<String> classes, List<String> files, String test, Integer limit) {
            this.classes = classes;
            this.files = files;
            this.test = test;
            this.limit = limit;
        }
    }

    /** The answer as data and as text; {@code failed} when no map could be read at all. */
    static final class Answer {
        final Map<String, Object> structured;
        final String text;
        final boolean failed;

        Answer(Map<String, Object> structured, String text, boolean failed) {
            this.structured = structured;
            this.text = text;
            this.failed = failed;
        }
    }

    /** Stands in for a recording that ends while its map is read. */
    static volatile Runnable afterCoverageForTests;

    private final BuildQuery build;
    private final Request request;
    private final List<Asked> asked = new ArrayList<>();
    private final AskedTest askedTest;
    private final List<TaskMap> maps = new ArrayList<>();

    private Lookup(BuildQuery build, Request request) {
        this.build = build;
        this.request = request;
        for (String name : request.classes) {
            asked.add(new AskedClass(name));
        }
        for (String path : request.files) {
            asked.add(new AskedFile(path));
        }
        askedTest = request.test == null ? null : new AskedTest(request.test);
    }

    static Answer answer(BuildQuery build, Request request) {
        return new Lookup(build, request).answer();
    }

    private Answer answer() {
        List<File> places = Arrays.asList(new File(build.root, ".gradle/" + MapFiles.MAP_ROOT_DIR),
                new File(build.root, ".yoriwake/" + MapFiles.MAP_ROOT_DIR));
        for (File place : places) {
            File[] dirs = place.listFiles(File::isDirectory);
            if (dirs == null) {
                continue;
            }
            Arrays.sort(dirs);
            for (File dir : dirs) {
                TaskMap map = new TaskMap(dir);
                maps.add(map);
            }
        }
        if (maps.stream().noneMatch(TaskMap::exists)) {
            String none = "no map in " + places.get(0) + " or " + places.get(1) + ", so nothing is known about any test; record one with "
                    + recordCommand() + ". A map under another --project-cache-dir is not looked for.";
            return new Answer(BuildQuery.map("error", none, "note", NOTE), none + "\n" + NOTE + "\n", true);
        }
        Set<String> names = new HashSet<>();
        for (TaskMap map : maps) {
            if (!names.add(map.name)) {
                // Two paths may share the readable part; the hash tells them apart.
                maps.stream().filter(other -> other.name.equals(map.name)).forEach(other -> other.shown = other.dir.getName());
            }
            map.read();
        }
        return render();
    }

    private String recordCommand() {
        return build.host == BuildQuery.Host.GRADLE ? "./gradlew test " + BuildQuery.NO_WATCHING : "mvn verify";
    }

    // ---------------------------------------------------------------- what is asked

    /** One class or file asked about, and every recorded class name that may be it. */
    private abstract static class Asked {
        /** How a recorded class name stands to what was asked. */
        enum Match { NONE, RELATED, ASKED }

        final String text;
        /** Substrings one of which every matching class name holds, so most lines are never split. */
        final List<String> needles = new ArrayList<>();
        private final Map<String, Match> judged = new HashMap<>();
        /** The names that match in some map, before {@link #settle} keeps the best of them. */
        final Set<String> matched = new TreeSet<>();
        /** Names that are not the class asked for but that its reader has to hear of. */
        final Set<String> related = new TreeSet<>();

        Asked(String text) {
            this.text = text;
        }

        abstract Match match(String className);

        /** Keeps the closest of the matching names, once every map was read. */
        abstract Set<String> settle();

        /** The {@link #related} names that belong to {@code wanted} without being counted for it. */
        abstract Set<String> inside(Set<String> wanted);

        /** Sorts {@code className} in and says whether it matters; remembered, since the same names come on every line. */
        final boolean offer(String className) {
            Match known = judged.get(className);
            if (known == null) {
                known = match(className);
                judged.put(className, known);
                if (known != Match.NONE) {
                    (known == Match.ASKED ? matched : related).add(className);
                }
            }
            return known != Match.NONE;
        }
    }

    /** A Scala object's class ends in a {@code $} its source does not have. */
    private static String plain(String className) {
        return className.length() > 1 && className.endsWith("$") ? className.substring(0, className.length() - 1) : className;
    }

    /** The top-level class {@code className} is nested in, or itself. */
    private static String topLevel(String className) {
        int nested = className.indexOf('$', className.lastIndexOf('.') + 2);
        return nested < 0 ? className : className.substring(0, nested);
    }

    /** Nested classes with a dot, so {@code Outer.Inner} finds {@code Outer$Inner}. */
    static String dotted(String className) {
        return className.replace('$', '.');
    }

    /** Whether {@code name} is {@code asked}, or ends in it after a package or an outer class. */
    static boolean endsWithName(String name, String asked) {
        return name.endsWith(asked) && (name.length() == asked.length() || name.charAt(name.length() - asked.length() - 1) == '.');
    }

    private static final class AskedClass extends Asked {
        private final String name;

        AskedClass(String text) {
            super(text);
            name = plain(text.replace('/', '.'));
            String last = name;
            for (String part : name.split("[.$]")) {
                if (!part.isEmpty()) {
                    last = part;
                }
            }
            // No class name holds a comma, which parts them in the map.
            if (last.indexOf(',') < 0) {
                needles.add(last);
            }
        }

        @Override
        Match match(String className) {
            if (is(className)) {
                return Match.ASKED;
            }
            return owner(className) == null ? Match.NONE : Match.RELATED;
        }

        private boolean is(String className) {
            return endsWithName(dotted(plain(className)), dotted(name));
        }

        /** The asked class {@code className} is nested in, or whose file's top-level functions it holds; null when neither. */
        private String owner(String className) {
            String top = topLevel(className);
            if (top.endsWith("Kt") && is(top.substring(0, top.length() - 2))) {
                return top.substring(0, top.length() - 2);
            }
            for (int end = top.length(); end >= 0 && end < className.length(); end = className.indexOf('$', end + 1)) {
                if (is(className.substring(0, end))) {
                    return className.substring(0, end);
                }
            }
            return null;
        }

        /**
         * A full name is that class alone. A shorter one is every class that ends in it, a nested
         * class only when no top-level one does.
         */
        @Override
        Set<String> settle() {
            Set<String> full = new TreeSet<>();
            Set<String> asWritten = new TreeSet<>();
            for (String match : matched) {
                if (name.indexOf('.') >= 0 && plain(match).equals(name)) {
                    full.add(match);
                }
                if (endsWithName(plain(match), name)) {
                    asWritten.add(match);
                }
            }
            return !full.isEmpty() ? full : !asWritten.isEmpty() ? asWritten : matched;
        }

        @Override
        Set<String> inside(Set<String> wanted) {
            Set<String> owners = new HashSet<>();
            wanted.forEach(one -> owners.add(plain(one)));
            Set<String> inside = new TreeSet<>();
            for (String one : related) {
                if (wanted.isEmpty() || owners.contains(plain(owner(one)))) {
                    inside.add(one);
                }
            }
            return inside;
        }
    }

    private static final class AskedFile extends Asked {
        private final boolean source;
        private final String path;
        private final String facade;
        private final String simple;
        AskedFile(String text) {
            super(text);
            String slashed = text.replace('\\', '/');
            String file = slashed.substring(slashed.lastIndexOf('/') + 1);
            int dot = file.lastIndexOf('.');
            String extension = dot < 0 ? "" : file.substring(dot + 1);
            source = dot > 0 && Arrays.asList("java", "kt", "groovy", "scala").contains(extension);
            simple = dot < 0 ? file : file.substring(0, dot);
            String directory = slashed.substring(0, slashed.length() - file.length()).replace('/', '.');
            path = directory + simple;
            String functions = source && extension.equals("kt") ? facadeOf(simple) : null;
            facade = functions == null ? null : directory + functions;
            if (source) {
                needles.add(simple);
                if (functions != null && !functions.startsWith(simple)) {
                    needles.add(functions);
                }
            }
        }

        /** The class Kotlin puts a file's top-level functions in: {@code date-utils.kt} is {@code Date_utilsKt}. */
        private static String facadeOf(String simple) {
            StringBuilder name = new StringBuilder();
            for (char c : simple.toCharArray()) {
                name.append(Character.isJavaIdentifierPart(c) ? c : '_');
            }
            if (!Character.isJavaIdentifierStart(name.charAt(0))) {
                name.insert(0, '_');
            }
            name.setCharAt(0, Character.toUpperCase(name.charAt(0)));
            return name.append("Kt").toString();
        }

        /** Beside the file's own classes, one of its name in another package than its path says is worth a hint. */
        @Override
        Match match(String className) {
            String top = topLevel(className);
            if (endsWithName(path, top) || facade != null && endsWithName(facade, top)) {
                return Match.ASKED;
            }
            return top.equals(className) && endsWithName(top, simple) ? Match.RELATED : Match.NONE;
        }

        @Override
        Set<String> inside(Set<String> wanted) {
            return Collections.emptySet();
        }

        /** The longest name the path ends in: {@code com/acme/Foo.java} is {@code acme.Foo} only where no {@code com.acme.Foo} is. */
        @Override
        Set<String> settle() {
            int longest = matched.stream().mapToInt(AskedFile::depth).max().orElse(0);
            Set<String> kept = new TreeSet<>();
            for (String match : matched) {
                if (depth(match) == longest) {
                    kept.add(match);
                }
            }
            return kept;
        }

        private static int depth(String className) {
            return (int) topLevel(className).chars().filter(c -> c == '.').count();
        }
    }

    /** The test asked for: an id, a name this answer printed, a test class, or a class and a method. */
    private static final class AskedTest {
        /** The ways the text can be read, the surest first; one that finds a test in any map is the only one used. */
        static final int WHOLE = 0;
        static final int CLASS = 1;
        static final int METHOD = 2;
        /** The text's class exists, its method does not. */
        static final int NO_SUCH_METHOD = 3;
        static final int READINGS = 4;

        private final String text;
        private final String asClass;
        /** Each place the text may be parted into a class and a method: a method's own name can hold a dot. */
        private final List<String[]> parts = new ArrayList<>();

        AskedTest(String text) {
            this.text = text;
            asClass = dotted(text);
            for (int i = 1; i < text.length() - 1 && " (>[".indexOf(text.charAt(i)) < 0; i++) {
                if (text.charAt(i) == '.' || text.charAt(i) == '#') {
                    parts.add(new String[] {dotted(text.substring(0, i)), text.substring(i + 1)});
                }
            }
        }

        /** Adds, per reading that fits, the class of {@code test} it names. */
        void read(String id, TestId test, String[] into) {
            into[WHOLE] = text.equals(id) || text.equals(test.display()) ? test.declaring : null;
            into[CLASS] = test.enclosing(asClass);
            into[METHOD] = null;
            into[NO_SUCH_METHOD] = null;
            for (String[] part : parts) {
                String owner = test.enclosing(part[0]);
                if (owner != null) {
                    into[test.hasName(part[1]) ? METHOD : NO_SUCH_METHOD] = owner;
                }
            }
        }
    }

    // ---------------------------------------------------------------- one task's map

    /** One test, over every round of it the map holds. */
    private static final class Recorded {
        final String id;
        int rows;
        int classes;
        long nanos;
        String outcome;
        final Set<String> hits = new HashSet<>();
        private TestId name;

        Recorded(String id) {
            this.id = id;
        }

        TestId name() {
            if (name == null) {
                name = TestId.of(id);
            }
            return name;
        }

        void round(MapFiles.Row row) {
            rows++;
            nanos = Math.max(nanos, row.nanos);
            // One round that did not pass is what a reader has to know; a flaky test says so itself.
            if (outcome == null || outcome.equals(MapFiles.OUTCOME_SUCCESSFUL) || row.outcome.equals(MapFiles.OUTCOME_FLAKY)) {
                outcome = row.outcome;
            }
        }

        boolean passed() {
            return MapFiles.OUTCOME_SUCCESSFUL.equals(outcome);
        }

        boolean ran(Set<String> wanted) {
            return !Collections.disjoint(hits, wanted);
        }

        static final Comparator<Recorded> CLOSEST = Comparator.comparing((Recorded test) -> !test.passed())
                .thenComparingInt(test -> test.classes).thenComparingLong(test -> test.nanos).thenComparing(test -> test.id);
    }

    /** What the tests of one class the asked test names ran. */
    private static final class Ran {
        /** Ids that ran, none when the recording skipped them all. */
        final Set<String> tests = new HashSet<>();
        /** Of {@link #tests}, those whose coverage may stop short: not passed, or none seen. */
        final Set<String> unsure = new HashSet<>();
        final Set<String> classes = new TreeSet<>();
        /** The outermost test classes, whose set-up records are these tests' too. */
        final Set<String> testClasses = new TreeSet<>();
    }

    /** A record of no single test that ran an asked class. */
    private static final class SetUp {
        final List<String> testClasses;
        final Set<String> hits;

        SetUp(List<String> testClasses, Set<String> hits) {
            this.testClasses = testClasses;
            this.hits = hits;
        }
    }

    private final class TaskMap {
        final File dir;
        final String name;
        String shown;
        /** Why nothing of the map is used, or null. */
        String state;
        String message;
        String commit;
        final List<String> scope = new ArrayList<>();
        /** A JVM of the recording whose class loads are not all known. */
        boolean unobserved;
        private boolean anyRow;
        final Map<String, Recorded> tests = new LinkedHashMap<>();
        final List<SetUp> setUps = new ArrayList<>();
        final Set<String> atJvmStart = new HashSet<>();
        /** Every asked name the map holds anywhere. */
        final Set<String> seen = new HashSet<>();
        /** Per reading of the asked test, what each class it names ran. */
        final List<Map<String, Ran>> readings = new ArrayList<>();
        /** The classes field of every set-up record, by test class; kept only when a test is asked about. */
        final Map<String, List<String>> setUpClasses = new HashMap<>();

        TaskMap(File dir) {
            this.dir = dir;
            name = dir.getName().replaceFirst("-[0-9a-f]{8}$", "");
            shown = name;
            for (int i = 0; i < AskedTest.READINGS; i++) {
                readings.add(new TreeMap<>());
            }
        }

        boolean exists() {
            return new File(dir, MapFiles.SCHEMA_VERSION_FILE).exists() || new File(dir, MapFiles.COVERAGE_FILE).exists()
                    || new File(dir, MapFiles.RAW_DIR).isDirectory();
        }

        void read() {
            String before = null;
            try {
                if (!exists()) {
                    refuse("no-map", "no map here: its tests were never recorded, or it has none, so nothing is known about them");
                    return;
                }
                before = stamp();
                if (before == null) {
                    unfinished();
                    return;
                }
                String version = text(MapFiles.SCHEMA_VERSION_FILE);
                if (!version.equals(Integer.toString(MapFiles.SCHEMA_VERSION))) {
                    refuse("other-format", "this map is of format " + quoted(version) + " and this jar reads format " + MapFiles.SCHEMA_VERSION
                            + "; record it again with " + recordCommand() + ", or, if the build's plugin is newer than this jar, run " + build.setupCommand());
                    return;
                }
                commit = commit();
                eachLine(MapFiles.SCOPE_FILE, scope::add);
                eachLine(MapFiles.LOADED_FILE, this::offer);
                eachLine(MapFiles.FIRST_TOUCH_FILE, touch -> {
                    String touched = touch.substring(touch.lastIndexOf('\t') + 1);
                    unobserved |= touched.equals(MapFiles.FIRST_TOUCH_ANY);
                    offer(touched);
                });
                File coverage = file(MapFiles.COVERAGE_FILE);
                if (!endsItsLastLine(coverage)) {
                    throw new MapFiles.Malformed("a last line that is cut off");
                }
                MapFiles.eachRow(coverage, this::row);
                if (afterCoverageForTests != null) {
                    afterCoverageForTests.run();
                }
                countOverRounds(coverage);
                if (!before.equals(stamp())) {
                    unfinished();
                } else if (!anyRow) {
                    refuse("unreadable", "this map is empty; record it with " + recordCommand());
                }
            } catch (OutsideRoot e) {
                refuse("unreadable", e.getMessage() + ", so nothing of it is read");
            } catch (IOException e) {
                // A recording that ends meanwhile replaces the files one by one.
                if (before == null || !before.equals(stampOrNull())) {
                    unfinished();
                } else {
                    refuse("unreadable", "this map cannot be read (" + (e instanceof MapFiles.Malformed ? e.getMessage() : e)
                            + "), so nothing of it is used; record it again with " + recordCommand());
                }
            }
        }

        private void unfinished() {
            refuse("being-written", "this map is being written, or its last recording was interrupted; ask again, and if it stays so, record it with "
                    + recordCommand());
        }

        private void refuse(String state, String message) {
            this.state = state;
            this.message = message;
            tests.clear();
        }

        private void row(MapFiles.Row row) {
            anyRow = true;
            if (row.id.startsWith(MapFiles.TEST_ID_PREFIX)) {
                boolean skipped = row.outcome.equals(MapFiles.OUTCOME_SKIPPED);
                if (askedTest != null) {
                    ran(row, skipped);
                }
                if (skipped) {
                    return;
                }
                Recorded test = tests.computeIfAbsent(row.id, Recorded::new);
                test.round(row);
                test.classes = Math.max(test.classes, count(row.classes));
                hits(row.classes, test.hits);
                return;
            }
            Set<String> hits = new HashSet<>();
            hits(row.classes, hits);
            if (row.id.equals(MapFiles.UNATTRIBUTED_RECORD_ID)) {
                atJvmStart.addAll(hits);
            } else if (row.id.startsWith(MapFiles.CLASS_SCOPED_RECORD_PREFIX) && (askedTest != null || !hits.isEmpty())) {
                List<String> testClasses = TestId.setUpClasses(row.id);
                if (!hits.isEmpty()) {
                    setUps.add(new SetUp(testClasses, hits));
                }
                if (askedTest != null) {
                    testClasses.forEach(testClass -> setUpClasses.computeIfAbsent(testClass, key -> new ArrayList<>()).add(row.classes));
                }
            }
        }

        private void ran(MapFiles.Row row, boolean skipped) {
            TestId test = TestId.of(row.id);
            String[] named = new String[AskedTest.READINGS];
            askedTest.read(row.id, test, named);
            for (int i = 0; i < named.length; i++) {
                if (named[i] == null) {
                    continue;
                }
                Ran ran = readings.get(i).computeIfAbsent(named[i], key -> new Ran());
                if (!skipped) {
                    ran.tests.add(row.id);
                    ran.testClasses.add(test.testClass);
                    ran.classes.addAll(split(row.classes));
                    if (!row.outcome.equals(MapFiles.OUTCOME_SUCCESSFUL)) {
                        ran.unsure.add(row.id);
                    }
                }
            }
        }

        /** A test recorded in several rounds touched what any of them did; one round's count is exact already. */
        private void countOverRounds(File coverage) throws IOException {
            Map<String, Set<String>> rounds = new HashMap<>();
            for (Recorded test : tests.values()) {
                if (test.rows > 1 && !test.hits.isEmpty()) {
                    rounds.put(test.id, new HashSet<>());
                }
            }
            if (rounds.isEmpty()) {
                return;
            }
            MapFiles.eachRow(coverage, row -> {
                Set<String> classes = rounds.get(row.id);
                if (classes != null && !row.outcome.equals(MapFiles.OUTCOME_SKIPPED)) {
                    classes.addAll(split(row.classes));
                }
            });
            rounds.forEach((id, classes) -> tests.get(id).classes = classes.size());
        }

        /** Adds to {@code into} each class of the field that something asked for may be. */
        private void hits(String classes, Set<String> into) {
            for (Asked one : asked) {
                for (String needle : one.needles) {
                    for (int at = classes.indexOf(needle); at >= 0;) {
                        int start = classes.lastIndexOf(',', at) + 1;
                        int comma = classes.indexOf(',', at);
                        int end = comma < 0 ? classes.length() : comma;
                        String className = classes.substring(start, end);
                        if (one.offer(className)) {
                            into.add(className);
                            seen.add(className);
                        }
                        at = classes.indexOf(needle, Math.max(end, at + 1));
                    }
                }
            }
        }

        /** Offers a name a JVM loaded; a hidden class's, with its {@code /}, is no source's. */
        private void offer(String className) {
            if (className.indexOf('/') >= 0) {
                return;
            }
            for (Asked one : asked) {
                if (one.needles.stream().anyMatch(className::contains) && one.offer(className)) {
                    seen.add(className);
                }
            }
        }

        boolean inScope(String className) {
            return scope.isEmpty() || scope.stream().anyMatch(prefix -> className.equals(prefix) || className.startsWith(prefix + "."));
        }

        /**
         * What identifies this writing of the map, or null while there is none. A recording removes
         * the version first and writes it last; a restored cache may only replace the records.
         */
        private String stamp() throws IOException {
            File version = new File(dir, MapFiles.SCHEMA_VERSION_FILE);
            if (!version.isFile()) {
                return null;
            }
            File coverage = new File(dir, MapFiles.COVERAGE_FILE);
            return identity(version) + " " + text(MapFiles.SCHEMA_VERSION_FILE) + (coverage.isFile() ? " " + identity(coverage) : "");
        }

        private String identity(File file) throws IOException {
            BasicFileAttributes attributes = Files.readAttributes(file.toPath(), BasicFileAttributes.class);
            return attributes.lastModifiedTime() + " " + attributes.size() + " " + attributes.fileKey();
        }

        /** Every record ends its line; without that the last one may be cut anywhere, inside a name too. */
        private boolean endsItsLastLine(File file) throws IOException {
            try (SeekableByteChannel channel = Files.newByteChannel(file.toPath())) {
                ByteBuffer last = ByteBuffer.allocate(1);
                return channel.size() == 0 || channel.position(channel.size() - 1).read(last) == 1 && last.get(0) == '\n';
            }
        }

        private String stampOrNull() {
            try {
                return stamp();
            } catch (IOException e) {
                return null;
            }
        }

        private String commit() throws IOException {
            String commit = new File(dir, MapFiles.CAPTURE_COMMIT_FILE).isFile() ? text(MapFiles.CAPTURE_COMMIT_FILE) : "";
            return commit.isEmpty() ? null : commit;
        }

        private String text(String file) throws IOException {
            return new String(Files.readAllBytes(file(file).toPath()), StandardCharsets.UTF_8).trim();
        }

        /** Hands each line of a file the map may lack to {@code each}, trimmed, the blank ones left out. */
        private void eachLine(String file, Consumer<String> each) throws IOException {
            if (!new File(dir, file).isFile()) {
                return;
            }
            // Not a FileReader: on Windows that would keep a recording from replacing the file meanwhile.
            try (BufferedReader reader = Files.newBufferedReader(file(file).toPath(), StandardCharsets.UTF_8)) {
                for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                    if (!line.trim().isEmpty()) {
                        each.accept(line.trim());
                    }
                }
            }
        }

        /** The file, refused when a link leads out of the build: the server reads nothing but the build it was started in. */
        private File file(String name) throws IOException {
            File file = new File(dir, name);
            Path real = file.toPath().toRealPath();
            if (!real.startsWith(build.root.toPath().toRealPath())) {
                throw new OutsideRoot(file + " leads outside the build's root");
            }
            return file;
        }
    }

    private static final class OutsideRoot extends IOException {
        OutsideRoot(String message) {
            super(message);
        }
    }

    private static int count(String classes) {
        return classes.isEmpty() ? 0 : 1 + (int) classes.chars().filter(c -> c == ',').count();
    }

    private static List<String> split(String classes) {
        return classes.isEmpty() ? Collections.emptyList() : Arrays.asList(classes.split(","));
    }

    // ---------------------------------------------------------------- the answer

    private Answer render() {
        StringBuilder text = new StringBuilder("Maps of the build in ").append(build.root).append('\n');
        List<TaskMap> read = new ArrayList<>();
        List<Object> listed = new ArrayList<>();
        Map<List<String>, List<String>> unread = new LinkedHashMap<>();
        for (TaskMap map : maps) {
            if (map.state == null) {
                read.add(map);
                listed.add(BuildQuery.map("map", map.shown, "recordedAt", map.commit, "recordedTests", map.tests.size()));
            } else {
                unread.computeIfAbsent(Arrays.asList(map.state, map.message), key -> new ArrayList<>()).add(map.shown);
            }
        }
        List<Object> notRead = new ArrayList<>();
        unread.forEach((why, names) -> notRead.add(withoutTests(why, names, text)));
        Map<String, List<String>> byCommit = new LinkedHashMap<>();
        for (TaskMap map : read) {
            byCommit.computeIfAbsent(map.commit == null ? "an unknown commit" : line(map.commit), key -> new ArrayList<>())
                    .add(map.shown + " (" + plural(map.tests.size(), "test", "tests") + ")");
        }
        byCommit.forEach((commit, names) -> text.append("Recorded at ").append(commit).append(": ").append(String.join(", ", names)).append('\n'));
        List<Object> answers = new ArrayList<>();
        if (!read.isEmpty()) {
            for (Asked one : asked) {
                answers.add(testsOf(one, read, text));
            }
            if (askedTest != null) {
                answers.add(classesOf(read, text));
            }
        }
        text.append(NOTE).append('\n');
        return new Answer(BuildQuery.map("build", build.root.getPath(), "maps", listed, "notRead", notRead, "answers", answers, "note", NOTE), text.toString(), read.isEmpty());
    }

    private Map<String, Object> testsOf(Asked one, List<TaskMap> read, StringBuilder text) {
        boolean file = one instanceof AskedFile;
        Map<String, Object> answer = BuildQuery.map("asked", one.text);
        text.append(quoted(one.text));
        if (file && !((AskedFile) one).source) {
            String message = "not a Java, Kotlin, Groovy or Scala source, so no class is known for it";
            answer.put("state", "not-a-source");
            answer.put("message", message);
            text.append(": ").append(message).append('\n');
            return answer;
        }
        Set<String> wanted = one.settle();
        Set<String> inside = one.inside(wanted);
        if (!wanted.isEmpty()) {
            cut(answer, "classes", wanted, MAX_NAMES);
            if (!wanted.equals(Collections.singleton(one.text))) {
                text.append(" is ").append(some(wanted));
            }
        }
        if (file && !wanted.isEmpty()) {
            answer.put("fileNote", FILE_NOTE);
            text.append(". ").append(FILE_NOTE);
        } else if (wanted.stream().map(Lookup::plain).distinct().count() > 1) {
            String several = "Several classes have this name and are counted together; ask by the full name for one.";
            answer.put("classesNote", several);
            text.append(". ").append(several);
        }
        text.append('\n');
        List<Object> found = new ArrayList<>();
        Map<List<String>, List<String>> without = new LinkedHashMap<>();
        for (TaskMap map : read) {
            Map<String, Object> ran = ran(map, wanted, inside, text);
            if (ran != null) {
                found.add(ran);
            } else {
                without.computeIfAbsent(none(one, map, wanted, inside), key -> new ArrayList<>()).add(map.shown);
            }
        }
        answer.put("ranIn", found);
        List<Object> others = new ArrayList<>();
        without.forEach((why, names) -> others.add(withoutTests(why, names, text)));
        answer.put("notRunIn", others);
        return answer;
    }

    /** The tests of {@code map} that ran one of {@code wanted}, or null when nothing of the map did. */
    private Map<String, Object> ran(TaskMap map, Set<String> wanted, Set<String> inside, StringBuilder text) {
        Map<String, List<Recorded>> byTestClass = new HashMap<>();
        int ran = 0;
        int insideOnly = 0;
        Set<String> testClasses = new HashSet<>();
        for (Recorded test : map.tests.values()) {
            String testClass = test.name().testClass;
            testClasses.add(testClass);
            if (test.ran(wanted)) {
                ran++;
                byTestClass.computeIfAbsent(testClass, key -> new ArrayList<>()).add(test);
            } else if (test.ran(inside)) {
                insideOnly++;
            }
        }
        Set<String> setUpOf = new TreeSet<>();
        for (SetUp setUp : map.setUps) {
            if (!Collections.disjoint(setUp.hits, wanted)) {
                setUpOf.addAll(setUp.testClasses);
            }
        }
        Set<String> alsoSetUpOf = new HashSet<>(setUpOf);
        setUpOf.removeAll(byTestClass.keySet());
        boolean atJvmStart = !Collections.disjoint(map.atJvmStart, wanted);
        if (ran == 0 && setUpOf.isEmpty() && !atJvmStart) {
            return null;
        }
        Map<String, Object> answer = BuildQuery.map("map", map.shown, "recordedAt", map.commit,
                "tests", ran, "ofRecordedTests", map.tests.size(), "inTestClasses", byTestClass.size(), "ofTestClasses", testClasses.size());
        text.append("  ").append(map.shown).append(": ");
        List<Object> listed = new ArrayList<>();
        if (ran == 0) {
            String message = "no recorded test ran it by itself, only what runs around tests did, so a test may still depend on it";
            answer.put("message", message);
            text.append(message).append('\n');
        } else {
            text.append(ran).append(" of ").append(plural(map.tests.size(), "recorded test", "recorded tests")).append(" ran it, in ")
                    .append(byTestClass.size()).append(" of ").append(plural(testClasses.size(), "test class", "test classes")).append("; closest first\n");
            List<Map.Entry<String, List<Recorded>>> order = new ArrayList<>(byTestClass.entrySet());
            order.forEach(entry -> entry.getValue().sort(Recorded.CLOSEST));
            order.sort(Comparator.comparing(entry -> entry.getValue().get(0), Recorded.CLOSEST));
            int limit = limit(DEFAULT_LIMIT);
            for (Map.Entry<String, List<Recorded>> entry : order.subList(0, Math.min(limit, order.size()))) {
                Recorded closest = entry.getValue().get(0);
                String shown = closest.name().display();
                boolean inSetUp = alsoSetUpOf.contains(entry.getKey());
                listed.add(BuildQuery.map("testClass", entry.getKey(), "tests", entry.getValue().size(), "closestTest", shown, "closestTestId", closest.id,
                        "classesTouched", closest.classes, "durationMillis", closest.nanos / 1000 / 1000.0, "outcome", closest.outcome, "usedInItsSetUp", inSetUp));
                text.append("    ").append(line(entry.getKey())).append(": ").append(plural(entry.getValue().size(), "test", "tests")).append(", closest ")
                        .append(line(shown)).append(" (").append(plural(closest.classes, "class", "classes")).append(" touched, ").append(seconds(closest.nanos))
                        .append(closest.passed() ? "" : ", recorded as " + line(closest.outcome) + ", so it may have stopped early").append(')')
                        .append(inSetUp ? "; also used in the set-up or clean-up around it, so by its other tests too" : "").append('\n');
            }
            if (order.size() > limit) {
                answer.put("testClassesLeftOut", order.size() - limit);
                text.append("    and ").append(plural(order.size() - limit, "more test class", "more test classes")).append("; raise the limit to list them\n");
            }
        }
        answer.put("testClasses", listed);
        if (!setUpOf.isEmpty()) {
            cut(answer, "usedInSetUpOf", setUpOf, limit(DEFAULT_LIMIT));
            text.append("    used in the set-up or clean-up of ").append(some(setUpOf)).append('\n');
        }
        if (atJvmStart) {
            answer.put("ranAtJvmStart", true);
            text.append("    ran at JVM start, for no one test\n");
        }
        if (insideOnly > 0) {
            String message = plural(insideOnly, "more test", "more tests") + " ran only " + some(inside) + ", not counted here; ask for those by class";
            answer.put("notCounted", BuildQuery.map("tests", insideOnly, "message", message));
            cut(answer, "notCountedClasses", inside, MAX_NAMES);
            text.append("    ").append(message).append('\n');
        }
        return answer;
    }

    /** Why {@code map} holds no test that ran the class: its state and its sentence. */
    private List<String> none(Asked one, TaskMap map, Set<String> wanted, Set<String> inside) {
        if (wanted.isEmpty() && one instanceof AskedFile) {
            return Arrays.asList("no-class-of-this-path", "the path names no recorded class; ask by class"
                    + (one.related.isEmpty() ? "" : " (recorded in another package: " + some(one.related) + ")"));
        }
        boolean seen = !Collections.disjoint(map.seen, wanted);
        Set<String> parts = new TreeSet<>(inside);
        parts.retainAll(map.seen);
        String byParts = "";
        if (!parts.isEmpty()) {
            long tests = map.tests.values().stream().filter(test -> test.ran(parts)).count();
            byParts = some(parts) + ", which " + (tests == 0 ? "no recorded test" : plural((int) tests, "recorded test", "recorded tests")) + " ran; ask for those by class";
            if (!seen) {
                return Arrays.asList("named-by-parts", "the map does not name it itself, only " + byParts);
            }
        }
        String full = wanted.isEmpty() ? one.text.replace('/', '.') : wanted.iterator().next();
        if (!map.inScope(full) && (wanted.isEmpty() ? full.indexOf('.') >= 0 : wanted.stream().noneMatch(map::inScope))) {
            return Arrays.asList("outside-scope", "outside the recorded scope (" + some(map.scope) + "), so the map says nothing about it"
                    + (wanted.isEmpty() ? "; if this is not the full name, ask by the full name" : ""));
        }
        if (seen) {
            return Arrays.asList("not-executed", "no recorded test executed it, but a test JVM loaded it or read its file, so a test may still depend on it"
                    + (byParts.isEmpty() ? "" : ". The map also names " + byParts));
        }
        if (map.unobserved) {
            return Arrays.asList("not-observed", "the map does not name it, but not every class its test JVMs loaded was observed, so a test may still depend on it");
        }
        return Arrays.asList("never-seen", "the map has never seen it, so it says nothing about which tests depend on it: check the name, or it was not used when the map was recorded"
                + (map.scope.isEmpty() || full.indexOf('.') >= 0 ? "" : ", or it is outside the recorded scope (" + some(map.scope) + ")"));
    }

    private Map<String, Object> classesOf(List<TaskMap> read, StringBuilder text) {
        Map<String, Object> answer = BuildQuery.map("asked", request.test);
        text.append(quoted(request.test)).append('\n');
        // The surest reading that finds a test in any map, so no other map reads the text another way.
        int reading = AskedTest.WHOLE;
        while (reading < AskedTest.NO_SUCH_METHOD && matchedNowhere(read, reading)) {
            reading++;
        }
        List<Object> found = new ArrayList<>();
        Map<List<String>, List<String>> without = new LinkedHashMap<>();
        for (TaskMap map : read) {
            Map<String, Ran> matched = map.readings.get(reading);
            if (reading == AskedTest.NO_SUCH_METHOD && !matched.isEmpty()) {
                without.computeIfAbsent(Arrays.asList("no-such-method", "the map holds tests of " + some(matched.keySet())
                        + ", but none of this name; some engines, Spock among them, record a name of their own, so ask by the class"), key -> new ArrayList<>()).add(map.shown);
            } else if (matched.isEmpty()) {
                without.computeIfAbsent(Arrays.asList("no-such-test", "the map holds no test of this name: check it, or it was not there when the map was recorded"),
                        key -> new ArrayList<>()).add(map.shown);
            } else {
                // A full name is that class alone, as for a class asked about.
                Ran exact = request.test.indexOf('.') < 0 ? null : matched.get(request.test);
                (exact == null ? matched : Collections.singletonMap(request.test, exact)).forEach((testClass, ran) -> found.add(classesOf(map, testClass, ran, text)));
            }
        }
        answer.put("ran", found);
        List<Object> others = new ArrayList<>();
        without.forEach((why, names) -> others.add(withoutTests(why, names, text)));
        answer.put("notIn", others);
        return answer;
    }

    private static boolean matchedNowhere(List<TaskMap> read, int reading) {
        return read.stream().allMatch(map -> map.readings.get(reading).isEmpty());
    }

    private static Map<String, Object> withoutTests(List<String> why, List<String> names, StringBuilder text) {
        text.append("  ").append(String.join(", ", names)).append(": ").append(why.get(1)).append('\n');
        return BuildQuery.map("maps", names, "state", why.get(0), "message", why.get(1));
    }

    private Map<String, Object> classesOf(TaskMap map, String testClass, Ran ran, StringBuilder text) {
        Map<String, Object> answer = BuildQuery.map("map", map.shown, "recordedAt", map.commit, "testClass", testClass, "tests", ran.tests.size());
        text.append("  ").append(map.shown).append(", ").append(line(testClass)).append(": ");
        if (ran.tests.isEmpty()) {
            String message = "the recording skipped it, so what it runs is unknown";
            answer.put("message", message);
            text.append(message).append('\n');
            return answer;
        }
        String limits = map.scope.isEmpty() ? "Only classes the recording instrumented are listed." : "Only classes of the recorded scope (" + some(map.scope) + ") are listed.";
        int limit = limit(DEFAULT_CLASSES);
        answer.put("classCount", ran.classes.size());
        cut(answer, "classes", ran.classes, limit);
        answer.put("scopeNote", limits);
        text.append(plural(ran.tests.size(), "test", "tests")).append(" ran ").append(plural(ran.classes.size(), "class", "classes")).append(". ").append(limits).append('\n');
        if (!ran.unsure.isEmpty()) {
            String message = plural(ran.unsure.size(), "test", "tests") + " did not pass or left no coverage, so the list may be short";
            answer.put("incomplete", message);
            text.append("    ").append(message).append('\n');
        }
        names(text, ran.classes, limit);
        Set<String> around = new TreeSet<>();
        for (String outer : ran.testClasses) {
            map.setUpClasses.getOrDefault(outer, Collections.emptyList()).forEach(classes -> around.addAll(split(classes)));
        }
        around.removeAll(ran.classes);
        if (!around.isEmpty()) {
            cut(answer, "alsoInSetUp", around, limit);
            text.append("    and, in the set-up or clean-up of its test class or of the one beside it:\n");
            names(text, around, limit);
        }
        return answer;
    }

    private static void names(StringBuilder text, Collection<String> names, int limit) {
        names.stream().limit(limit).forEach(name -> text.append("    ").append(line(name)).append('\n'));
        if (names.size() > limit) {
            text.append("    and ").append(names.size() - limit).append(" more; raise the limit to list them\n");
        }
    }

    private int limit(int byDefault) {
        return request.limit == null ? byDefault : request.limit;
    }

    /** Puts at most {@code limit} of {@code names}, and how many are left out. */
    private static void cut(Map<String, Object> into, String key, Collection<String> names, int limit) {
        List<String> kept = new ArrayList<>(names);
        into.put(key, new ArrayList<>(kept.subList(0, Math.min(limit, kept.size()))));
        if (kept.size() > limit) {
            into.put(key + "LeftOut", kept.size() - limit);
        }
    }

    private static String some(Collection<String> names) {
        String shown = names.stream().limit(DEFAULT_LIMIT).map(Lookup::line).collect(Collectors.joining(", "));
        return names.size() > DEFAULT_LIMIT ? shown + " and " + (names.size() - DEFAULT_LIMIT) + " more" : shown;
    }

    private static String plural(int count, String one, String many) {
        return count + " " + (count == 1 ? one : many);
    }

    private static String seconds(long nanos) {
        return String.format(java.util.Locale.ROOT, "%.3f s", nanos / 1e9);
    }

    private static String quoted(String value) {
        return "'" + line(value) + "'";
    }

    /** A recorded name on one line and of a readable length, whatever a test was called. */
    private static String line(String value) {
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < Math.min(value.length(), MAX_LENGTH); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c) || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR) {
                line.append(String.format("\\u%04x", (int) c));
            } else {
                line.append(c);
            }
        }
        return value.length() > MAX_LENGTH ? line.append("...").toString() : line.toString();
    }
}
