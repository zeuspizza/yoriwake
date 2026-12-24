package io.github.zeuspizza.yoriwake.agent.capture;

import static io.github.zeuspizza.yoriwake.agent.capture.TouchRecorder.AGENT_PACKAGE;
import static io.github.zeuspizza.yoriwake.agent.capture.TouchRecorder.MANIFEST;
import static io.github.zeuspizza.yoriwake.agent.capture.TouchRecorder.loaderReadingManifest;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The files a {@link TouchRecorder}'s JVM reads: class and source files by name, archives a scanner
 * reads with its own code, and any other file beneath the root project's directory by its path.
 *
 * <p>Fail-open as the recorder is: a failure is the recorder's {@link TouchRecorder#incomplete()}.
 */
final class ResourceReads {

    private final TouchRecorder recorder;
    private final JarReaches jars;
    /** Archives found to hold no class, source or archive, by path, with the length and time they had. */
    private final Map<String, String> classless = new HashMap<>();
    /**
     * The root project's directory, as given and as resolved, each ending in a separator; empty
     * when it was not given, and then no non-class file is recorded.
     */
    volatile List<String> roots = new ArrayList<>();
    /**
     * What each path read so far that names its own file, no link on the way, is recorded under, so it is
     * resolved once. Read and filled only while {@link #settled}.
     */
    private final Map<String, List<String>> rootChecked = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * What a directory listed again is recorded under, nothing for one outside the root: a suite can
     * list one directory many thousand times. Read and filled only while {@link #settled}.
     */
    private final Map<String, List<String>> directories = new java.util.concurrent.ConcurrentHashMap<>();
    /** Until the JVM makes a link or moves a directory, after which a path may lead elsewhere than it did. */
    private volatile boolean settled = true;
    /** How many directories are remembered at a time: enough for a loop over a few, not one per test. */
    private static final int DIRECTORIES_KEPT = 1000;
    /** The paths whose attributes were asked for since the plan started. Read and filled only while {@link #settled}. */
    private final java.util.Set<String> queriedPaths = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** How many of them are remembered: a suite can query a new temporary file in every test. */
    private static final int QUERIED_KEPT = 10_000;
    /**
     * The databases beneath the root SQLite opened, and the lock files beside them, by the names they are
     * recorded under: never looked into, see {@link #database}.
     */
    private final java.util.Set<String> databases = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Whether each directory checked so far is the root under another name. */
    private final Map<String, Boolean> rootAliases = new java.util.concurrent.ConcurrentHashMap<>();
    /** Under {@code aliasReadsStrict}, the project's directories a read may reach by another name; else null. */
    volatile InnerAliases inner;
    /** {@link Path#toRealPath}, replaceable since no test can make a file system refuse it. */
    interface RealPath {
        Path of(Path path) throws IOException;
    }

    RealPath realPaths = Path::toRealPath;
    /** Whether two paths name the same file: a bind mount or a drive alias of the root is one. */
    private final TouchRecorder.SameFile sameFile;

    ResourceReads(TouchRecorder recorder, JarReaches jars, TouchRecorder.SameFile sameFile) {
        this.recorder = recorder;
        this.jars = jars;
        this.sameFile = sameFile;
    }

    /**
     * The read hooks' sink: a {@link File}, a {@link Path}, a {@code {ZipFile, ZipEntry}} pair, or a
     * {@code {handle, path}} one for a file opened by its name in a directory held open.
     */
    void read(Object opened) {
        if (recorder.inside.get() != null) {
            return;
        }
        boolean[] mine = recorder.inside.enter();
        try {
            if (opened instanceof Object[] && ((Object[]) opened)[0] instanceof java.nio.file.DirectoryStream) {
                opened = ((Object[]) opened)[1];
                if (opened == null) {
                    return;
                }
                if (!((Path) opened).isAbsolute()) {
                    // Which directory the handle is of cannot be asked, so it may be any file, a class's too.
                    recorder.touch(AgentContract.TOUCH_ALL, "a file was opened by its name in a directory held open");
                    return;
                }
            }
            if (opened instanceof Object[]) {
                Object[] pair = (Object[]) opened;
                ZipFile zip = (ZipFile) pair[0];
                ZipEntry entry = (ZipEntry) pair[1];
                String module = jars.modulePath(zip.getName());
                if (module != null && !JarReaches.loaderOpening(entry.getName())) {
                    jars.reached(module);
                }
                if (isClassOrSource(entry.getName())) {
                    if (!definingAClass()) {
                        recorder.touchNamed(readKind(entry.getName()), entry.getName());
                    }
                } else {
                    String jar = new File(zip.getName()).getAbsolutePath();
                    if (entryHoldsAZip(zip, entry)) {
                        // An archive inside an archive: what reads it scans its entries with its own code.
                        recorder.touchNamed(AgentContract.TOUCH_JAR, jar);
                    }
                    List<String> forms = recordedAs(jar);
                    if (!forms.isEmpty()) {
                        String kind = MANIFEST.equals(entry.getName()) && loaderReadingManifest()
                                ? AgentContract.TOUCH_LOADER_MANIFEST : AgentContract.TOUCH_RESOURCE;
                        for (String form : forms) {
                            recorder.touchNamed(kind, form + "!/" + entry.getName());
                        }
                    }
                }
                return;
            }
            String path = opened instanceof File ? ((File) opened).getPath() : String.valueOf(opened);
            if (isClassOrSource(path)) {
                if (!definingAClass()) {
                    String kind = readKind(path);
                    recorder.touchNamed(kind, path);
                    touchLinked(kind, path);
                }
                // A source file a test opens is also a file it read, by its path: a snippet under
                // `docs/` is one, and its class name, if any, says nothing about where it lives.
                if (!path.endsWith(".class")) {
                    for (String form : recordedAs(new File(path).getAbsolutePath())) {
                        recorder.touchNamed(AgentContract.TOUCH_RESOURCE, form);
                    }
                }
                return;
            }
            File file = new File(path);
            String absolute = file.getAbsolutePath();
            boolean archive = path.endsWith(".jar") || ZipContent.holdsAZip(file);
            // The JDK's zip code opening an archive reads its entries through the entry hook.
            if (archive && openedByJdkZip()) {
                return;
            }
            if (archive && (path.endsWith(".jar") || mayHoldClasses(file))) {
                // A scanner reading an archive with its own zip code: every class in it may be read.
                // Known by content, not name: a war, an aar, or a zip of the classes is one too.
                recorder.touchNamed(AgentContract.TOUCH_JAR, absolute);
            }
            // An archive read whole is a read of every entry in it.
            touchForms(recordedAs(absolute), false);
        } catch (Throwable t) {
            recorder.incomplete = "a read could not be recorded: " + t;
        } finally {
            mine[0] = false;
        }
    }

    /**
     * A database SQLite opens at {@code path}, and the journal and the log it reads beside it, or beside
     * the file a link leads to, there or not. None of them is opened: closing one gives up the locks
     * SQLite holds on it in this process.
     */
    void database(String path) {
        String absolute = new File(path).getAbsolutePath();
        java.util.Set<String> places = new java.util.LinkedHashSet<>();
        places.add(absolute);
        try {
            Path given = Paths.get(absolute);
            // One SQLite is about to create is known by its directory.
            places.add((java.nio.file.Files.exists(given) ? realPath(given)
                    : realPath(given.getParent()).resolve(given.getFileName())).toString());
        } catch (IOException | RuntimeException unresolved) {
            // No such directory, or a name no Path takes: the name stands.
        }
        for (String place : places) {
            List<String> forms = recordedAs(place);
            if (!forms.isEmpty()) {
                databases.addAll(forms);
                databases.add(place);
                databases.add(place + "-shm");
            }
            for (String suffix : new String[] {"", "-journal", "-wal"}) {
                touchForms(recordedAs(place + suffix), false);
            }
        }
    }

    /** Whether {@code file}, recorded under {@code forms}, is a database SQLite opened or its lock file, by any name. */
    private boolean isDatabase(File file, List<String> forms) {
        if (databases.isEmpty()) {
            return false;
        }
        try {
            return !java.util.Collections.disjoint(databases, forms) || databases.contains(realPath(file.toPath()).toString());
        } catch (IOException | RuntimeException absent) {
            return false;
        }
    }

    /**
     * The attribute hooks' sink: the {@link File} or {@link Path} whose size, time, type, access or
     * existence is asked for. Counts as a read of the file, there or not: what is missing now is what a
     * change can add. A directory or an archive queried is none, since a host asks after every entry of
     * its class path, and neither is what the JDK or the agent asks for itself.
     */
    void attribute(Object queried) {
        if (queried == null || recorder.inside.get() != null) {
            return;
        }
        boolean[] mine = recorder.inside.enter();
        try {
            String path = queried instanceof File ? ((File) queried).getPath() : queried.toString();
            // Asked again and again in a loop: a path kept since the plan started costs no stack walk.
            boolean keeps = settled && recorder.planStarted;
            if (keeps && queriedPaths.contains(path)) {
                return;
            }
            boolean[] throughAProxy = {false};
            Class<?> caller = TouchRecorder.callerOfHooked(throughAProxy);
            if (caller != null && !throughAProxy[0]
                    && (caller.getName().startsWith(TouchRecorder.AGENT_OWN_PACKAGE) || JdkCode.isJdk(caller))) {
                return;
            }
            File file = new File(path);
            if (file.isDirectory()) {
                return;
            }
            boolean named = isClassOrSource(path);
            if (named) {
                recorder.touchNamed(AgentContract.TOUCH_READ, path);
                touchLinked(AgentContract.TOUCH_READ, path);
            }
            if (!path.endsWith(".class")) {
                List<String> forms = recordedAs(file.getAbsolutePath());
                if (!forms.isEmpty() && !isDatabase(file, forms)
                        && (path.endsWith(".jar") || ZipContent.holdsAZip(file))) {
                    return;
                }
                touchForms(forms, named);
            }
            if (keeps && queriedPaths.size() < QUERIED_KEPT) {
                queriedPaths.add(path);
            }
        } catch (Throwable t) {
            recorder.incomplete = "a query of a file's attributes could not be recorded: " + t;
        } finally {
            mine[0] = false;
        }
    }

    /** Touches a file's {@link #recordedAs} forms, and the class one of them names unless the path read was {@code named} for it. */
    private void touchForms(List<String> forms, boolean named) {
        for (String form : forms) {
            recorder.touchNamed(AgentContract.TOUCH_RESOURCE, form);
            if (!named && isClassOrSource(form)) {
                // Reached through a link whose own name does not say so.
                recorder.touchNamed(AgentContract.TOUCH_READ, form);
            }
        }
    }

    /** A reviewed reader's read of a class file is a metadata read; any other read is a touch. */
    private static String readKind(String path) {
        return path.endsWith(".class") && ReviewedReaders.metadataRead()
                ? AgentContract.TOUCH_METADATA_READ : AgentContract.TOUCH_READ;
    }

    /**
     * Whether this read is the JDK defining a class from its file, which the load observer already
     * records as a load. Only the JDK's own loaders count: anything else reading a class file is a
     * reader, and misreading a load as a read only opens a window earlier.
     *
     * Only the JDK's own frames may stand between the read and the definition: a definition calls
     * code it does not own (a loader's {@code getPermissions}, a transformer, a URL handler), and a
     * class file that code reads is its read. Hidden frames are shown, so a hidden class of the
     * project's cannot leave only the JDK's frames in view. Anything that cannot tell says no, the
     * side that records.
     */
    private static boolean definingAClass() {
        try {
            StackWalker walker = StackWalker.getInstance(java.util.EnumSet.of(
                    StackWalker.Option.RETAIN_CLASS_REFERENCE, StackWalker.Option.SHOW_HIDDEN_FRAMES));
            return walker.walk(frames -> {
                boolean pastAgent = false;
                for (java.util.Iterator<StackWalker.StackFrame> it = frames.limit(24).iterator(); it.hasNext(); ) {
                    StackWalker.StackFrame frame = it.next();
                    if (!pastAgent && frame.getClassName().startsWith(AGENT_PACKAGE)) {
                        continue;
                    }
                    pastAgent = true;
                    if (!JdkCode.isJdk(frame.getDeclaringClass())) {
                        return false;
                    }
                    if ("defineClass".equals(frame.getMethodName())
                            && (frame.getClassName().startsWith("jdk.internal.loader.")
                                    || frame.getClassName().equals("java.net.URLClassLoader")
                                    || frame.getClassName().equals("java.security.SecureClassLoader")
                                    || frame.getClassName().equals("java.lang.ClassLoader"))) {
                        return true;
                    }
                }
                return false;
            });
        } catch (Throwable t) {
            return false;
        }
    }

    /** Touches what a link in {@code path}, a class or source file's name, leads to beneath the root: as {@code kind} if that is one too. */
    private void touchLinked(String kind, String path) {
        String absolute = new File(path).getAbsolutePath();
        for (String form : recordedAs(absolute)) {
            if (!form.equals(absolute)) {
                recorder.touchNamed(isClassOrSource(form) ? kind : AgentContract.TOUCH_RESOURCE, form);
            }
        }
    }

    /** {@link #roots} for a root directory as the plugin gives it. */
    static List<String> rootsOf(String root) {
        List<String> found = new ArrayList<>();
        if (root == null || root.isEmpty()) {
            return found;
        }
        File dir = new File(root).getAbsoluteFile();
        found.add(dir.getPath() + File.separator);
        try {
            // Resolves links on every platform, which a canonical path does not on Windows.
            String resolved = dir.toPath().toRealPath().toString() + File.separator;
            if (!found.contains(resolved)) {
                found.add(resolved);
            }
            // Spells out a short (8.3) name the real path keeps on Windows.
            String canonical = dir.getCanonicalPath() + File.separator;
            if (!found.contains(canonical)) {
                found.add(canonical);
            }
        } catch (IOException | RuntimeException e) {
            // The path as given still matches what is opened by it.
        }
        return found;
    }

    /**
     * The paths a read of an absolute path is recorded under; none when it is not beneath the
     * root. The decoder keys each form to the file it names, so every name the read went by that
     * could match the walked file is kept:
     * <ul>
     * <li>the path as given, when it or its resolved form is beneath the root;</li>
     * <li>besides, the resolved form, when it names the file differently below the root (another
     * letter case, a short name, a link inside the root). Resolved now, while a link the test may
     * delete still exists;</li>
     * <li>for a path beneath the root under another name (a bind mount, a drive alias), the root
     * as given with the rest of the path;</li>
     * <li>the path as given when whether it is beneath the root cannot be told, which the decoder
     * counts as a read of every file;</li>
     * <li>besides, under {@code aliasReadsStrict}, the project's own path of a file reached through
     * another name of a directory inside the root, whether that name lies beneath the root or not.</li>
     * </ul>
     */
    List<String> recordedAs(String absolute) {
        List<String> prefixes = roots;
        if (prefixes.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        List<String> known = settled ? rootChecked.get(absolute) : null;
        if (known != null) {
            return known;
        }
        List<String> forms = forms(absolute, prefixes);
        List<String> all = withInnerPlace(absolute, forms, prefixes);
        if (all.size() > forms.size()) {
            // Not its only name after all: asked again, or a read of another kind would miss the second.
            rootChecked.remove(absolute);
        }
        return all;
    }

    /**
     * The paths a listing of the directory at {@code path} is recorded under, each beneath the root as it
     * was given; none when it is not the root or beneath it, and {@link AgentContract#FIRST_TOUCH_ANY} when that cannot be told. As {@link
     * #recordedAs}, and besides for a directory that does not exist: listing it finds nothing now, and a
     * later change can create it, so it is placed by the nearest directory above it that does.
     */
    List<String> directoryRecordedAs(String path) {
        if (roots.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        String absolute = new File(path).getAbsolutePath();
        List<String> known = settled ? directories.get(absolute) : null;
        return known != null ? known : placed(absolute, true);
    }

    /** {@link #directoryRecordedAs}'s answer, or that of any path there is nothing at, kept for a directory only. */
    private List<String> placed(String absolute, boolean directory) {
        Path given;
        try {
            given = Paths.get(absolute);
        } catch (java.nio.file.InvalidPathException unlistable) {
            // The JDK lists nothing by such a path either.
            return java.util.Collections.emptyList();
        }
        Path followed = throughDanglingLinks(given);
        Path existing = followed;
        Path real = null;
        while (real == null && existing != null) {
            try {
                real = realPath(existing);
            } catch (IOException missing) {
                existing = existing.getParent();
            }
        }
        String byName = position(given.normalize().toString());
        if (real == null) {
            // A file system that resolves nothing, as some Windows volumes: the name is all there is.
            return byName == null ? java.util.Collections.<String>emptyList() : java.util.Collections.singletonList(inRoot(byName));
        }
        Path located = existing.getNameCount() == followed.getNameCount() ? real
                : real.resolve(followed.subpath(existing.getNameCount(), followed.getNameCount())).normalize();
        String byPlace = position(located.toString());
        if (byPlace != null && byPlace.equals(byName) && real == located) {
            List<String> own = java.util.Collections.singletonList(inRoot(byPlace));
            return directory ? keep(absolute, own) : own;
        }
        java.util.Set<String> forms = new java.util.LinkedHashSet<>();
        if (byName != null) {
            forms.add(inRoot(byName));
        }
        if (byPlace != null && !byPlace.equals(byName)) {
            forms.add(inRoot(byPlace));
        }
        if (forms.isEmpty()) {
            try {
                String aliased = directoryThroughAlias(real, located);
                if (aliased != null) {
                    forms.add(aliased);
                }
            } catch (IOException unknown) {
                forms.add(AgentContract.FIRST_TOUCH_ANY);
            }
        }
        // One that is missing, or beneath the root behind a link, is asked about each time, and so is one
        // behind a link that leads nowhere yet.
        return directory && forms.isEmpty() && followed == given && existing == given ? keep(absolute, java.util.Collections.<String>emptyList())
                : new ArrayList<>(forms);
    }

    private List<String> keep(String absolute, List<String> forms) {
        if (settled && directories.size() < DIRECTORIES_KEPT) {
            directories.put(absolute, forms);
        }
        return forms;
    }

    /**
     * The JVM is about to make a link, or to move a directory or a link, or its doing so cannot be seen: where
     * a path led before is not remembered from here on.
     */
    void relocated() {
        settled = false;
    }

    /**
     * {@code path} with each link in it that leads to nothing replaced by what it names, since creating
     * that is enough for the path to lead there; {@code path} itself when it has none.
     */
    private static Path throughDanglingLinks(Path path) {
        Path followed = path;
        for (int links = 0; links < 40; links++) {
            Path dangling = followed;
            while (dangling != null && !java.nio.file.Files.exists(dangling) && !java.nio.file.Files.isSymbolicLink(dangling)) {
                dangling = dangling.getParent();
            }
            if (dangling == null || java.nio.file.Files.exists(dangling)) {
                return followed;
            }
            Path target;
            try {
                target = dangling.resolveSibling(java.nio.file.Files.readSymbolicLink(dangling));
            } catch (IOException gone) {
                return followed;
            }
            followed = dangling.getNameCount() == followed.getNameCount() ? target
                    : target.resolve(followed.subpath(dangling.getNameCount(), followed.getNameCount()));
        }
        return followed;
    }

    /** Where {@code path} is below the root, empty for the root itself; null when it is neither. */
    private String position(String path) {
        return roots.contains(path + File.separator) ? "" : below(path, roots);
    }

    /** The path at {@code position} below the root as it was given. */
    private String inRoot(String position) {
        String root = roots.get(0);
        return position.isEmpty() ? root.substring(0, root.length() - 1) : root + position;
    }

    /** The real path of what exists at {@code path}, a Windows short (8.3) name spelled out. */
    private Path realPath(Path path) throws IOException {
        Path real = realPaths.of(path);
        return File.separatorChar == '\\' && real.toString().indexOf('~') >= 0
                ? real.toFile().getCanonicalFile().toPath() : real;
    }

    /**
     * {@code located} rewritten onto the root when {@code real}, which it is or is below, is the root or
     * beneath it under another name; null when it is not.
     */
    private String directoryThroughAlias(Path real, Path located) throws IOException {
        Path root = Paths.get(roots.get(0));
        for (Path dir = real; dir != null; dir = dir.getParent()) {
            Boolean same = rootAliases.get(dir.toString());
            if (same == null) {
                try {
                    same = sameFile.test(dir, root);
                } catch (java.nio.file.NoSuchFileException gone) {
                    // Deleted since it was resolved, as a temporary directory is, so not the root.
                    same = false;
                }
                // The listed directory itself is not kept: a suite can list one temporary directory per test.
                if (dir != real) {
                    rootAliases.putIfAbsent(dir.toString(), same);
                }
            }
            if (same) {
                return root.resolve(dir.relativize(located)).toString();
            }
        }
        return null;
    }

    /** Where a file that is not there would be: in the places of its directory, which are remembered, unless it is a dangling link. */
    private List<String> missing(Path file) {
        Path directory = file.getParent();
        if (directory == null || java.nio.file.Files.isSymbolicLink(file)) {
            return placed(file.toString(), false);
        }
        List<String> places = new ArrayList<>();
        for (String place : directoryRecordedAs(directory.toString())) {
            if (!AgentContract.FIRST_TOUCH_ANY.equals(place)) {
                places.add(place + File.separator + file.getFileName());
            }
        }
        return places;
    }

    /** {@code absolute} without its {@code ..} steps, which may climb out of the root it starts beneath. */
    private static String climbed(String absolute) {
        try {
            return absolute.contains("..") ? Paths.get(absolute).normalize().toString() : absolute;
        } catch (java.nio.file.InvalidPathException kept) {
            return absolute;
        }
    }

    /** {@link #recordedAs}'s answer. */
    private List<String> forms(String absolute, List<String> prefixes) {
        String resolved;
        try {
            resolved = realPaths.of(new File(absolute).toPath()).toString();
        } catch (IOException | RuntimeException e) {
            resolved = null;
        }
        if (resolved != null && File.separatorChar == '\\' && resolved.indexOf('~') >= 0) {
            // Windows keeps a short (8.3) name in the real path; the canonical path spells it out.
            try {
                resolved = new File(resolved).getCanonicalPath();
            } catch (IOException | RuntimeException e) {
                // The real path still names the file.
            }
        }
        if (resolved == null) {
            java.util.Set<String> places = new java.util.LinkedHashSet<>();
            try {
                // Nothing is there yet: kept by where a link on the way leads too, since a change can create it there.
                places.addAll(missing(Paths.get(absolute)));
            } catch (RuntimeException unasked) {
                // A name no Path takes, or a place that may not be asked about: the name stands.
                if (below(climbed(absolute), prefixes) != null) {
                    places.add(absolute);
                }
            }
            places.remove(AgentContract.FIRST_TOUCH_ANY);
            return new ArrayList<>(places);
        }
        String below = below(climbed(absolute), prefixes);
        if (below != null) {
            String resolvedBelow = below(resolved, prefixes);
            // Only a file that is there under its own name: one that is missing, or a link out of the root,
            // is asked about each time, since a link to another file of the root may take its place.
            if (below.equals(resolvedBelow) && settled) {
                rootChecked.put(absolute, java.util.Collections.singletonList(absolute));
            }
            return resolvedBelow == null || resolvedBelow.equals(below)
                    ? java.util.Collections.singletonList(absolute)
                    : java.util.Arrays.asList(absolute, resolved);
        }
        if (below(resolved, prefixes) != null) {
            // Through a link to the root, or a short name above it: the resolved path is the one
            // the decoder can key, even once the link is gone.
            return java.util.Arrays.asList(absolute, resolved);
        }
        try {
            // From the resolved path, so a link outside the root into an alias of it is followed.
            String aliased = throughAlias(resolved, prefixes.get(0));
            return aliased == null ? java.util.Collections.<String>emptyList() : java.util.Collections.singletonList(aliased);
        } catch (IOException | RuntimeException e) {
            return java.util.Collections.singletonList(absolute);
        }
    }

    /** A path the decoder keys to no file beneath the root, and so counts as a read of every file. */
    private static final String UNPLACED = File.separator;

    /** {@code forms} with the path {@link #inner} gives the file, unless one of them names it already. */
    private List<String> withInnerPlace(String absolute, List<String> forms, List<String> prefixes) {
        InnerAliases aliases = inner;
        if (aliases == null) {
            return forms;
        }
        Path real;
        try {
            real = new File(absolute).toPath().toRealPath();
        } catch (IOException | RuntimeException unresolved) {
            // Nothing was read.
            return forms;
        }
        String own;
        try {
            own = aliases.place(real);
        } catch (IOException | RuntimeException unknown) {
            own = UNPLACED;
        }
        if (own == null) {
            return forms;
        }
        String place = below(own, prefixes);
        for (String form : forms) {
            if (place != null && place.equals(below(form, prefixes))) {
                return forms;
            }
        }
        List<String> all = new ArrayList<>(forms);
        all.add(own);
        return all;
    }

    /** What follows the first of {@code prefixes} that {@code path} starts with; null for none. */
    private static String below(String path, List<String> prefixes) {
        for (String prefix : prefixes) {
            if (path.startsWith(prefix)) {
                return path.substring(prefix.length());
            }
        }
        return null;
    }

    /**
     * The path rewritten onto {@code root} when one of its directories is the root under another
     * name; null when none is.
     */
    private String throughAlias(String absolute, String root) throws IOException {
        Path rootDir = Paths.get(root);
        Path path = Paths.get(absolute);
        for (Path dir = path.getParent(); dir != null; dir = dir.getParent()) {
            String key = dir.toString();
            Boolean same = rootAliases.get(key);
            if (same == null) {
                same = sameFile.test(dir, rootDir);
                rootAliases.putIfAbsent(key, same);
            }
            if (same) {
                return root + dir.relativize(path);
            }
        }
        return null;
    }

    static boolean isClassOrSource(String path) {
        return path.endsWith(".class") || path.endsWith(".java") || path.endsWith(".kt")
                || path.endsWith(".groovy") || path.endsWith(".scala");
    }

    /**
     * Whether an archive found by its content can hold a class: a class or source entry, an archive
     * entry, or no listing at all. One that holds none (a spreadsheet, a document, a zip of data)
     * names no class, and is not reported, so one gone by the time the records are read cannot
     * count as every class. Checked again when its length or time changes.
     */
    private boolean mayHoldClasses(File file) {
        String path = file.getAbsolutePath();
        String stamp = file.length() + "/" + file.lastModified();
        synchronized (recorder.lock) {
            if (stamp.equals(classless.get(path))) {
                return false;
            }
        }
        try (ZipFile zip = new ZipFile(file)) {
            for (Enumeration<? extends ZipEntry> entries = zip.entries(); entries.hasMoreElements(); ) {
                ZipEntry entry = entries.nextElement();
                if (isClassOrSource(entry.getName()) || holdsAZip(zip, entry)) {
                    return true;
                }
            }
        } catch (IOException | RuntimeException unlisted) {
            return true;
        }
        synchronized (recorder.lock) {
            classless.put(path, stamp);
        }
        return false;
    }

    /**
     * Whether an entry the JDK's zip code hands out holds a zip archive itself, such as a jar nested
     * in a war. Read through a zip of its own: calling back into the hooked one, a jar file, would
     * re-enter its signature verification.
     */
    private static boolean entryHoldsAZip(ZipFile hooked, ZipEntry entry) {
        long size = entry.getSize();
        if (entry.isDirectory() || (size >= 0 && size < ZipContent.END_RECORD)) {
            return false;
        }
        try (ZipFile own = new ZipFile(hooked.getName())) {
            ZipEntry same = own.getEntry(entry.getName());
            return same != null && holdsAZip(own, same);
        } catch (IOException | RuntimeException unreadable) {
            return false;
        }
    }

    /** Whether an entry of a zip this class opened itself holds a zip archive. */
    private static boolean holdsAZip(ZipFile zip, ZipEntry entry) throws IOException {
        long size = entry.getSize();
        if (entry.isDirectory() || (size >= 0 && size < ZipContent.END_RECORD)) {
            return false;
        }
        try (InputStream in = zip.getInputStream(entry)) {
            return in != null && ZipContent.startsAZip(in.readNBytes(4));
        }
    }

    /** The JDK's own zip code opens every jar it reads entries from; those entries are hooked. */
    private static boolean openedByJdkZip() {
        return StackWalker.getInstance().walk(frames -> frames.limit(12)
                .anyMatch(frame -> frame.getClassName().startsWith("java.util.zip.ZipFile")));
    }
}
