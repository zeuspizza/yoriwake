package io.github.zeuspizza.yoriwake.agent.capture;

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract;
import java.io.File;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipFile;

/**
 * Where a {@link TouchRecorder}'s JVM could have come across a class it holds no reference to: the
 * directories it listed beneath the root project, the archives whose entries it listed, and the class
 * and source files it asked for as resources. Each is recorded whether or not anything was found, since
 * what is missing now is what a later change can add.
 *
 * <p>A failure marks only this record: what else the JVM observed stands.
 */
final class Listings {

    private final TouchRecorder recorder;
    private final JarReaches jars;
    private final ResourceReads reads;
    /** Resource names recorded so far, so a name asked for again costs no lock. */
    private final Set<String> names = ConcurrentHashMap.newKeySet();
    /** The names of the classes looked up so far. */
    private final Set<String> lookedUp = ConcurrentHashMap.newKeySet();
    /** Whether each archive seen so far counts, by its path as opened. */
    private final Map<String, Boolean> counted = new ConcurrentHashMap<>();
    /** Off until {@link #record}: what feeds this before then is not all in place. */
    private volatile boolean recording;
    /** Set when a listing could not be recorded; every later drain says so. */
    private volatile boolean lost;

    Listings(TouchRecorder recorder, JarReaches jars, ResourceReads reads) {
        this.recorder = recorder;
        this.jars = jars;
        this.reads = reads;
    }

    /** Records from here on. Only once every hook that feeds this is in place: a listing unseen would read as none. */
    void record() {
        recording = true;
        recorder.touch(AgentContract.TOUCH_LISTINGS_RECORDED, "");
    }

    /** Whether linking, copying or moving {@code from} can change where a path leads: anything but a plain file can. */
    private static boolean movesPaths(Object from) {
        Path path = from instanceof File ? ((File) from).toPath() : (Path) from;
        return path != null && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    /** Loads what the sinks need before any hook can reach them, recording nothing. */
    void warmUp() {
        try {
            reads.directoryRecordedAs("");
        } catch (Throwable t) {
            lost = true;
        }
    }

    /** Whether a listing went unrecorded. */
    boolean lost() {
        return lost;
    }

    /**
     * The listing hooks' sink: the {@link File} or {@link Path} of a directory about to be listed,
     * {@code {handle, path}} for one opened relative to a directory handle, {@code {from, to}} for a file
     * about to be linked, copied, moved or renamed, the {@link ZipFile} whose
     * entries are about to be counted, or the name of a resource about to be looked for. A null is the
     * host's mistake, which the JDK is about to report. An archive whose entries are listed, and an
     * entry looked for in one, come through {@link JarReaches}, whose hooks see them.
     */
    void listed(Object what) {
        if (!recording || what == null) {
            return;
        }
        if (what instanceof String && !isNew((String) what)) {
            return;
        }
        if (recorder.inside.get() != null) {
            return;
        }
        boolean[] mine = recorder.inside.enter();
        try {
            if (what instanceof String) {
                name((String) what);
            } else if (what instanceof ZipFile) {
                archive(((ZipFile) what).getName());
            } else if (what instanceof Object[]) {
                Object[] pair = (Object[]) what;
                if (!(pair[0] instanceof DirectoryStream)) {
                    if (movesPaths(pair[0])) {
                        reads.relocated();
                    }
                    return;
                }
                Path path = (Path) pair[1];
                if (path == null) {
                    return;
                }
                if (path.isAbsolute()) {
                    directory(path.toString());
                } else {
                    // Which directory the handle is of cannot be asked, so it is every one.
                    recorder.touch(AgentContract.TOUCH_LISTED, AgentContract.FIRST_TOUCH_ANY);
                }
            } else {
                // Not a File's toString, which a subclass may override to say something else.
                directory(what instanceof File ? ((File) what).getPath() : what.toString());
            }
        } catch (Throwable t) {
            lost = true;
        } finally {
            mine[0] = false;
        }
    }

    /** An archive's entries were listed. Called with the recorder's {@code inside} set. */
    void archive(String path) {
        try {
            if (recording && counts(path)) {
                List<String> forms = reads.recordedAs(new File(path).getAbsolutePath());
                if (forms.isEmpty()) {
                    recorder.touch(AgentContract.TOUCH_LISTED_ARCHIVE, new File(path).getAbsolutePath());
                }
                for (String form : forms) {
                    recorder.touch(AgentContract.TOUCH_LISTED_ARCHIVE, form);
                }
            }
        } catch (Throwable t) {
            lost = true;
        }
    }

    /**
     * A class is about to be looked up by its name, which dates it without this: the search asks each
     * archive of the class path for its file, and those names are not kept a second time.
     */
    void lookedUp(String className) {
        if (recording) {
            lookedUp.add(className);
        }
    }

    /** An entry was looked for by name in the archive at {@code path}. Called with {@code inside} set. */
    void entry(String path, String name) {
        try {
            if (recording && counts(path) && isNew(name) && !ofLookup(name)) {
                name(name);
            }
        } catch (Throwable t) {
            lost = true;
        }
    }

    private boolean ofLookup(String name) {
        return name.endsWith(".class") && lookedUp.contains(name.substring(0, name.length() - 6).replace('/', '.'));
    }

    private boolean isNew(String name) {
        return ResourceReads.isClassOrSource(name) && !names.contains(name);
    }

    private void name(String name) {
        // Touched first: a name marked recorded is never tried again.
        recorder.touch(AgentContract.TOUCH_RESOURCE_NAME, name);
        names.add(name);
    }

    private void directory(String path) {
        for (String form : reads.directoryRecordedAs(path)) {
            recorder.touch(AgentContract.TOUCH_LISTED, form);
        }
    }

    /**
     * Whether a class of the build could be added to the archive at {@code path}: any but a library jar
     * from outside the build. One beneath the root counts even when it is named as a module's, since
     * Maven names the build's own modules so.
     */
    private boolean counts(String path) {
        Boolean known = counted.get(path);
        if (known == null) {
            known = jars.modulePath(path) == null || !reads.recordedAs(new File(path).getAbsolutePath()).isEmpty();
            counted.put(path, known);
        }
        return known;
    }
}
