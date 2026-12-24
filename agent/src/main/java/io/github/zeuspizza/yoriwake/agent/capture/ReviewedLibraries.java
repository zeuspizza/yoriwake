package io.github.zeuspizza.yoriwake.agent.capture;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Native libraries whose sources were reviewed and found to open no file that can be a class file
 * or a jar, other than a path a test passes as data. Native code can read any file without a call
 * the agent sees, so a library that code outside the JDK loads touches every class from its load,
 * unless it is one of these, loaded by the class that ships with it. {@code docs/reference.md}
 * lists each review and the version it covered.
 *
 * <p>An entry matches on the whole file name, as the library's own loader names its extracted copy
 * or as {@code System.loadLibrary} maps the library's name, and on the class that called
 * {@code System.load} or {@code System.loadLibrary}: the entry's class or a class nested in it. A
 * shaded or renamed copy, or the same file loaded by any other class, does not match.
 *
 * <p>A conditional entry was reviewed safe unless a call turns a feature on. It counts only while
 * {@link GuardHooks} wraps that call in the loader that loads the library, and only at the exact
 * versions reviewed, read from the version file beside the guard class: a release that adds
 * another way to turn the feature on is not covered by the review of one that had none.
 */
public final class ReviewedLibraries {

    /**
     * Loading class, then the file name; for a conditional entry, then the guard classes, the
     * version file beside the first, and the versions reviewed, each list comma-separated. For an
     * entry identified by its bytes, {@code identity:<group>}, the artifact, and the versions reviewed.
     * For an entry identified by its digest, {@code digest:} and the SHA-256 of each build reviewed,
     * the system properties naming the classes it registers natives for, and the classes reviewed.
     */
    private static final String[][] REVIEWED = {
        // Netty's loader defines this helper into the transport's class loader and loads through it.
        {"io.netty.util.internal.NativeLibraryUtil", "libnetty_transport_native_epoll(_[a-z0-9_]+)?[0-9]*\\.so"},
        {"io.netty.util.internal.NativeLibraryUtil",
            "libnetty_transport_native_kqueue(_[a-z0-9_]+)?[0-9]*\\.(so|dylib|jnilib)"},
        // Netty's own io_uring transport lets any caller submit an operation, an open among them:
        // reviewed safe for the operations Netty itself submits. Before the incubator's, whose
        // static-name fallback with digits this also matches, and which then has no guard class.
        {"io.netty.util.internal.NativeLibraryUtil", "libnetty_transport_native_io_uring42(_[a-z0-9_]+)?[0-9]*\\.so",
            "io/netty/channel/uring/SubmissionQueue",
            "META-INF/maven/io.netty/netty-transport-classes-io_uring/pom.properties",
            "4.2.18.Final,4.2.19.Final,4.2.20.Final,4.2.21.Final,4.2.22.Final"},
        // The incubator's transport.
        {"io.netty.util.internal.NativeLibraryUtil", "libnetty_transport_native_io_uring_[a-z0-9_]+\\.so"},
        // netty-tcnative's BoringSSL build only: its OpenSSL build ships files of the same names and
        // reads a configuration file and modules from paths the environment names. Told apart by the
        // loaded bytes against the resource of the jar that declares the artifact.
        {"io.netty.util.internal.NativeLibraryUtil", "libnetty_tcnative(_[a-z0-9_]+)?[0-9]*\\.(so|dylib|jnilib)",
            "identity:io.netty", "netty-tcnative-boringssl-static", "2.0.84.Final,2.0.85.Final,2.0.86.Final,2.0.87.Final"},
        {"io.netty.util.internal.NativeLibraryUtil",
            "libnetty_resolver_dns_native_macos(_(x86_64|aarch_64))?[0-9]*\\.(dylib|jnilib)"},
        {"org.conscrypt.NativeLibraryUtil", "libconscrypt_openjdk_jni(-[a-z]+-[a-z0-9_]+)?[0-9]*\\.(so|dylib|jnilib)"},
        // Amazon Corretto Crypto Provider: the random part of its extracted copy is in the directory.
        {"com.amazon.corretto.crypto.provider.Loader", "libamazonCorrettoCryptoProvider\\.(so|dylib)"},
        {"org.xerial.snappy.SnappyLoader",
            "(snappy-[0-9A-Za-z.]*-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}-)?"
                + "libsnappyjava\\.(so|dylib|jnilib)"},
        // The version runs straight into the random digits of the extracted copy.
        {"com.github.luben.zstd.util.Native", "libzstd-jni-[0-9]+\\.[0-9]+\\.[0-9]+-[0-9]+\\.(so|dylib)"},
        {"net.jpountz.util.Native", "liblz4-java(-[0-9]+)?\\.(so|dylib)"},
        {"org.rocksdb.NativeLibraryLoader", "librocksdbjni(-[a-z0-9_-]+)?[0-9]*\\.(so|dylib|jnilib)"},
        // The host's compression libraries RocksDB loads by name before its own, each at a version
        // reviewed, as the JDK resolves it: Ubuntu 22.04's and 24.04's, and Homebrew's. Any other
        // version, a name without one (macOS's own libz.dylib), and bzip2 run wide.
        {"org.rocksdb.RocksDB", "libz\\.so\\.1\\.(2\\.11|3)|libsnappy\\.so\\.1\\.1\\.(8|10)|liblz4\\.so\\.1\\.9\\.[34]"
            + "|libzstd\\.so\\.1\\.(4\\.8|5\\.5)"
            + "|libz\\.1\\.3\\.2\\.dylib|libsnappy\\.1\\.3\\.1\\.dylib|liblz4\\.1\\.10\\.0\\.dylib|libzstd\\.1\\.5\\.7\\.dylib"},
        // Safe unless a connection enables extension loading, which lets SQL load any library. The same
        // condition holds the calls that name a database's file, so each it opens is recorded.
        {"org.sqlite.SQLiteJDBCLoader",
            "(sqlite-([0-9.]+|unknown)-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}-)?"
                + "libsqlitejdbc\\.(so|dylib|jnilib)",
            "org/sqlite/core/NativeDB", "META-INF/maven/org.xerial/sqlite-jdbc/pom.properties",
            "3.53.4.0,3.54.1.0,3.55.0.0"},
        // Gradle's native-platform reads no file's content, but a link it makes and a working
        // directory it changes hide later reads: safe while both calls are guarded. Its jar has no
        // version file; the hash of its natives tells 0.22-milestone-29 and -30 apart from the rest.
        {"net.rubygrapefruit.platform.internal.NativeLibraryLoader", "libnative-platform\\.(so|dylib)",
            "net/rubygrapefruit/platform/internal/jni/PosixFileFunctions,"
                + "net/rubygrapefruit/platform/internal/jni/PosixProcessFunctions",
            "net/rubygrapefruit/platform/internal/jni/NativeVersion.class#VERSION",
            "660c5614fbf4a5f2a75b1949f50a0caf5cd603558e7d8a26e50b933a0cfb79d1,"
                + "6f2b8059d26491bb262815fb44547f418c8258d5d0a14091d1a14ff26d0373f0"},
        // Its file-watching library, which only watches directories it is given.
        {"org.gradle.fileevents.FileEvents", "libgradle-fileevents\\.(so|dylib)"},
        // JavaFX's software renderer, its CPU effects, its printing and Swing glue, and its JPEG decoder.
        {"com.sun.glass.utils.NativeLibLoader", "lib(prism_sw|decora_sse|prism_common|javafx_iio)\\.(so|dylib)"},
        // Its text library on macOS, which asks CoreText for fonts; its Linux build is left off.
        {"com.sun.glass.utils.NativeLibLoader", "libjavafx_font\\.dylib"},
        // Robolectric's native runtime up to SDK 34.
        {"org.robolectric.nativeruntime.DefaultNativeRuntimeLoader", "librobolectric-nativeruntime\\.(so|dylib)"},
        // From SDK 35 the android-all jar's libandroid_runtime: every SDK ships a different build of
        // that name, holding the natives of the whole framework, jar readers included. It registers
        // only those of the classes two properties name, so it counts for SDK 36's builds (Linux
        // x86_64, macOS aarch64 and x86_64) and for the classes Robolectric 4.16.1 names.
        {"org.robolectric.nativeruntime.DefaultNativeRuntimeLoader", "libandroid_runtime\\.(so|dylib)",
            "digest:adcb2ae1f7037a48651b1274ff27e95ade2d3f45786ddeed437dfd0ee886e4d5,"
                + "ad739c252c82fad64bca6a500e60b4c1fd8984f01f1a1d9bca4a5ebb2ba40de5,"
                + "1d78c972d20a529e927e4f7c2481c5f7ffb3f38147c2acbd9d013fcc1f17c89d",
            "core_native_classes,graphics_native_classes",
            "android.animation.PropertyValuesHolder,android.database.CursorWindow,"
                + "android.database.sqlite.SQLiteConnection,android.database.sqlite.SQLiteRawStatement,"
                + "android.media.ImageReader,android.os.SystemProperties,android.text.Hyphenator,"
                + "android.view.Surface,com.android.internal.util.VirtualRefBasePtr,"
                + "libcore.util.NativeAllocationRegistry,"
                + "android.graphics.Bitmap,android.graphics.BitmapFactory,android.graphics.ByteBufferStreamAdaptor,"
                + "android.graphics.Camera,android.graphics.Canvas,android.graphics.CanvasProperty,"
                + "android.graphics.Color,android.graphics.ColorFilter,android.graphics.ColorSpace,"
                + "android.graphics.CreateJavaOutputStreamAdaptor,android.graphics.DrawFilter,"
                + "android.graphics.FontFamily,android.graphics.Gainmap,android.graphics.Graphics,"
                + "android.graphics.HardwareRenderer,android.graphics.HardwareRendererObserver,"
                + "android.graphics.ImageDecoder,android.graphics.Interpolator,android.graphics.MaskFilter,"
                + "android.graphics.Matrix,android.graphics.NinePatch,android.graphics.Paint,android.graphics.Path,"
                + "android.graphics.PathEffect,android.graphics.PathIterator,android.graphics.PathMeasure,"
                + "android.graphics.Picture,android.graphics.RecordingCanvas,android.graphics.Region,"
                + "android.graphics.RenderEffect,android.graphics.RenderNode,android.graphics.Shader,"
                + "android.graphics.Typeface,android.graphics.YuvImage,"
                + "android.graphics.animation.NativeInterpolatorFactory,android.graphics.animation.RenderNodeAnimator,"
                + "android.graphics.drawable.AnimatedVectorDrawable,android.graphics.drawable.AnimatedImageDrawable,"
                + "android.graphics.drawable.VectorDrawable,android.graphics.fonts.Font,"
                + "android.graphics.fonts.FontFamily,android.graphics.text.LineBreaker,"
                + "android.graphics.text.MeasuredText,android.graphics.text.TextRunShaper,android.util.PathParser"},
    };

    private static final Pattern[] PATTERNS = new Pattern[REVIEWED.length];

    static {
        for (int i = 0; i < REVIEWED.length; i++) {
            PATTERNS[i] = Pattern.compile(REVIEWED[i][1]);
        }
    }

    /**
     * Native libraries the reference lists as reviewed and left off, by file name, each with what
     * its review found. Netty-tcnative's OpenSSL build, which ships files of the BoringSSL build's
     * names, is told apart by the artifact it lacks, in {@link #onClasspath}.
     */
    private static final String[][] LEFT_OFF = {
        {"(lib)?jnidispatch\\.(so|dylib|jnilib|dll)", "JNA: calls any native function a test names"},
        {"libjavafx_font(_pango)?\\.so",
            "JavaFX's text on Linux: fontconfig reads its configuration and fonts from paths the environment names"},
        {"libglass(gtk3)?\\.so",
            "JavaFX's windows on Linux: GTK loads modules from paths the environment names"},
        {"libglass\\.dylib",
            "JavaFX's windows on macOS: opens an icon file at a path the environment names"},
        {"osxkeychain[0-9]*\\.so",
            "jkeychain: opens the keychain files that a preferences file under the environment's HOME names"},
    };

    private static final Pattern[] LEFT_OFF_PATTERNS = new Pattern[LEFT_OFF.length];

    static {
        for (int i = 0; i < LEFT_OFF.length; i++) {
            LEFT_OFF_PATTERNS[i] = Pattern.compile(LEFT_OFF[i][0]);
        }
    }

    private ReviewedLibraries() {}

    /** What a native file found on a test classpath is, as far as the classpath alone can tell. */
    public enum Standing { REVIEWED, LEFT_OFF, UNCHECKED, UNREVIEWED }

    /** A {@link Standing} and the sentence that names why. */
    public static final class Verdict {
        public final Standing standing;
        public final String reason;

        public Verdict(Standing standing, String reason) {
            this.standing = standing;
            this.reason = reason;
        }
    }

    /**
     * The classpath resources {@link #onClasspath} may ask about: each entry's loading class and
     * guard classes as {@code .class} paths, and its version files. A scan collects these in one pass.
     */
    public static Set<String> resourcesAsked() {
        Set<String> asked = new LinkedHashSet<>();
        for (String[] entry : REVIEWED) {
            asked.add(entry[0].replace('.', '/') + ".class");
            if (entry.length > 2 && !entry[2].contains(":")) {
                for (String guard : entry[2].split(",")) {
                    asked.add(guard + ".class");
                }
                if (!entry[3].contains("#")) {
                    asked.add(entry[3]);
                }
            } else if (entry.length > 2 && entry[2].startsWith("identity:")) {
                asked.add(identityFile(entry));
            }
        }
        return asked;
    }

    /**
     * How a native file named {@code fileName}, found in a jar or directory of a test classpath,
     * stands against the reviewed list, read without loading it: the entry's loading class must be
     * on that classpath ({@code present}), and a conditional entry's guard classes and version
     * ({@code text} answers a version file's content, or null). An entry the review identifies by
     * the bytes it loads, or by a version compiled into a class, cannot be told from the classpath.
     */
    public static Verdict onClasspath(String fileName, Predicate<String> present, Function<String, String> text) {
        for (int i = 0; i < LEFT_OFF.length; i++) {
            if (LEFT_OFF_PATTERNS[i].matcher(fileName).matches()) {
                return new Verdict(Standing.LEFT_OFF, LEFT_OFF[i][1]);
            }
        }
        List<Verdict> found = new ArrayList<>();
        for (int i = 0; i < REVIEWED.length; i++) {
            String[] entry = REVIEWED[i];
            if (!PATTERNS[i].matcher(fileName).matches()) {
                continue;
            }
            if (!present.test(entry[0].replace('.', '/') + ".class")) {
                continue;
            }
            if (entry.length == 2) {
                return new Verdict(Standing.REVIEWED, "loaded by " + entry[0]);
            }
            if (entry[2].startsWith("digest:")) {
                found.add(new Verdict(Standing.UNCHECKED, "reviewed only for builds told apart by their bytes"));
            } else if (entry[2].startsWith("identity:")) {
                String version = version(text.apply(identityFile(entry)));
                if (version == null) {
                    found.add(new Verdict(Standing.LEFT_OFF,
                        "not the " + entry[3] + " build: reads a configuration file and modules from paths "
                            + "the environment names"));
                } else if (List.of(entry[4].split(",")).contains(version)) {
                    return new Verdict(Standing.REVIEWED, entry[3] + " " + version);
                } else {
                    found.add(new Verdict(Standing.UNREVIEWED, entry[3] + " " + version + " was not reviewed"));
                }
            } else if (entry[3].contains("#")) {
                found.add(new Verdict(Standing.UNCHECKED, "its reviewed versions are compiled into a class"));
            } else {
                boolean guarded = true;
                for (String guard : entry[2].split(",")) {
                    guarded &= present.test(guard + ".class");
                }
                String version = version(text.apply(entry[3]));
                if (guarded && version != null && List.of(entry[4].split(",")).contains(version)) {
                    return new Verdict(Standing.REVIEWED, "at reviewed version " + version);
                }
                found.add(new Verdict(Standing.UNREVIEWED,
                    version == null ? "its version could not be read" : "version " + version + " was not reviewed"));
            }
        }
        if (!found.isEmpty()) {
            return found.get(0);
        }
        return new Verdict(Standing.UNREVIEWED, "on no list of reviewed libraries");
    }

    private static String identityFile(String[] entry) {
        return "META-INF/maven/" + entry[2].substring("identity:".length()) + "/" + entry[3] + "/pom.properties";
    }

    /** The {@code version} of a {@code pom.properties} text, or null. */
    private static String version(String properties) {
        if (properties == null) {
            return null;
        }
        for (String line : properties.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("version=")) {
                return trimmed.substring("version=".length()).trim();
            }
        }
        return null;
    }

    /** Whether {@code loadingClass}, a binary name, loading a file named {@code fileName} is reviewed. */
    static boolean reviewed(String loadingClass, String fileName) {
        return entry(loadingClass, fileName) != null;
    }

    /** The entry {@code loadingClass} loading a file named {@code fileName} matches, or null. */
    static String[] entry(String loadingClass, String fileName) {
        for (int i = 0; i < REVIEWED.length; i++) {
            String owner = REVIEWED[i][0];
            boolean own = loadingClass.equals(owner) || loadingClass.startsWith(owner + "$");
            if (own && PATTERNS[i].matcher(fileName).matches()) {
                return REVIEWED[i];
            }
        }
        return null;
    }
}
