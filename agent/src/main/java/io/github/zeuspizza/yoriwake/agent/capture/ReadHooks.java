package io.github.zeuspizza.yoriwake.agent.capture;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.module.Configuration;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.lang.module.ModuleReader;
import java.lang.module.ModuleReference;
import java.net.URI;
import java.nio.ByteBuffer;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.FileSystems;
import java.nio.file.spi.FileSystemProvider;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Reports every open of a file or jar entry, and every lookup of a class by its name, by rewriting
 * the JDK's entry points for both to call a sink first. A class-file reader (ArchUnit, ClassGraph,
 * a test parsing bytes) never loads what it reads, so loading alone cannot see it; a lookup by
 * name is how code reaches a class it holds no reference to.
 *
 * <p>The JDK's own classes can only call a class its bootstrap loader defined. The sink holder is
 * therefore defined into {@code java.lang} through a lookup, which needs {@code java.lang} opened.
 * It is opened to a one-class module of this agent's own and to nothing else: opening it to the
 * class path's unnamed module would change what the host's own code may reflect on. The class path
 * is never appended to the bootstrap loader, which switches class-data sharing off, and nothing
 * travels through system properties, which host code may serialise.
 *
 * <p>Four more kinds of call reach a class, or everything, around those: a class defined from
 * bytes as a hidden or anonymous class, which no transformer is shown; a child process, which no
 * agent follows; a native library load; and native code reached through the foreign-function API
 * rather than a library load. Each has a sink of its own.
 *
 * <p>Reads of the environment have one too. They reach no class: what they record is which
 * variables the tests read, by name only, so a build can see the ones its environment fingerprint
 * does not compare. Reads of system properties are recorded the same way, by name only.
 *
 * <p>Listings have one as well: a directory or an archive listed, and a class file asked for as a
 * resource, can come across a class that does not exist yet, which no read or lookup names.
 *
 * <p>The injected call is guarded by a null check and the sink never throws, so an open behaves
 * exactly as before.
 */
final class ReadHooks {

    static final String HOLDER = "java/lang/YoriwakeReadSink";
    private static final String BRIDGE_MODULE = "io.github.zeuspizza.yoriwake.readbridge";
    private static final String BRIDGE_PACKAGE = "io/github/zeuspizza/yoriwake/readbridge";
    private static final String DEFINER = BRIDGE_PACKAGE + "/Definer";
    private static final String CONSUMER = "java/util/function/Consumer";
    /** The holder's method the return hooks call. */
    static final String LOADED = "loaded";

    /** The holder's method the grant hooks call. */
    static final String GRANTED = "granted";

    /** The holder's method the entry hooks call. */
    static final String ENTRY = "entry";

    /** The holder's method the stack return hooks call. */
    static final String STACK = "stack";

    /**
     * Owner, method, descriptor, and what to pass: an argument slot, -1 for {this, argument 1}, -2
     * for null, or -3 for {argument 1, argument 2}. These open files without the file-system provider.
     */
    static final String[][] READS = {
        {"java/io/FileInputStream", "<init>", "(Ljava/io/File;)V", "1"},
        {"java/io/RandomAccessFile", "<init>", "(Ljava/io/File;Ljava/lang/String;)V", "1"},
        {"java/util/zip/ZipFile", "getInputStream",
            "(Ljava/util/zip/ZipEntry;)Ljava/io/InputStream;", "-1"},
    };

    /**
     * Method, descriptor and slot of every way the default file-system provider opens, copies or
     * links a file, hooked on whichever of its classes implements each: {@code Files},
     * {@code FileChannel} and a direct provider call all end there. {@code newByteChannel} must be
     * found; the others are hooked where the provider implements them, since the inherited
     * defaults delegate to it or throw.
     */
    static final String[][] PROVIDER_READS = {
        {"newByteChannel", "(Ljava/nio/file/Path;Ljava/util/Set;[Ljava/nio/file/attribute/FileAttribute;)"
            + "Ljava/nio/channels/SeekableByteChannel;", "1"},
        {"newFileChannel", "(Ljava/nio/file/Path;Ljava/util/Set;[Ljava/nio/file/attribute/FileAttribute;)"
            + "Ljava/nio/channels/FileChannel;", "1"},
        {"newAsynchronousFileChannel", "(Ljava/nio/file/Path;Ljava/util/Set;Ljava/util/concurrent/ExecutorService;"
            + "[Ljava/nio/file/attribute/FileAttribute;)Ljava/nio/channels/AsynchronousFileChannel;", "1"},
        {"newInputStream", "(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/InputStream;", "1"},
        {"copy", "(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)V", "1"},
        {"move", "(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)V", "1"},
        // A link gives a class file a name that no longer says so; its target is what gets read.
        {"createSymbolicLink",
            "(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/attribute/FileAttribute;)V", "2"},
        {"createLink", "(Ljava/nio/file/Path;Ljava/nio/file/Path;)V", "2"},
    };

    /**
     * Every way {@code File} and {@code Files} tell a file's size, time, type, access or existence
     * without opening it, hooked only when the host asks for them. Their sink judges the caller, so
     * that what the JDK asks for itself, a class loader above all, is no one's read.
     */
    static final String[][] ATTRIBUTES = {
        {"java/io/File", "exists", "()Z", "0"},
        {"java/io/File", "length", "()J", "0"},
        {"java/io/File", "lastModified", "()J", "0"},
        {"java/io/File", "isFile", "()Z", "0"},
        {"java/io/File", "isDirectory", "()Z", "0"},
        {"java/io/File", "isHidden", "()Z", "0"},
        {"java/io/File", "canRead", "()Z", "0"},
        {"java/io/File", "canWrite", "()Z", "0"},
        {"java/io/File", "canExecute", "()Z", "0"},
        {"java/nio/file/Files", "size", "(Ljava/nio/file/Path;)J", "0"},
        {"java/nio/file/Files", "exists", "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z", "0"},
        {"java/nio/file/Files", "notExists", "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z", "0"},
        {"java/nio/file/Files", "isRegularFile", "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z", "0"},
        {"java/nio/file/Files", "isDirectory", "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z", "0"},
        {"java/nio/file/Files", "isSymbolicLink", "(Ljava/nio/file/Path;)Z", "0"},
        {"java/nio/file/Files", "isHidden", "(Ljava/nio/file/Path;)Z", "0"},
        {"java/nio/file/Files", "isReadable", "(Ljava/nio/file/Path;)Z", "0"},
        {"java/nio/file/Files", "isWritable", "(Ljava/nio/file/Path;)Z", "0"},
        {"java/nio/file/Files", "isExecutable", "(Ljava/nio/file/Path;)Z", "0"},
        {"java/nio/file/Files", "getLastModifiedTime",
            "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Ljava/nio/file/attribute/FileTime;", "0"},
        {"java/nio/file/Files", "getOwner",
            "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Ljava/nio/file/attribute/UserPrincipal;", "0"},
        {"java/nio/file/Files", "getPosixFilePermissions",
            "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Ljava/util/Set;", "0"},
        {"java/nio/file/Files", "getAttribute",
            "(Ljava/nio/file/Path;Ljava/lang/String;[Ljava/nio/file/LinkOption;)Ljava/lang/Object;", "0"},
        {"java/nio/file/Files", "readAttributes",
            "(Ljava/nio/file/Path;Ljava/lang/String;[Ljava/nio/file/LinkOption;)Ljava/util/Map;", "0"},
        {"java/nio/file/Files", "readAttributes", "(Ljava/nio/file/Path;Ljava/lang/Class;[Ljava/nio/file/LinkOption;)"
            + "Ljava/nio/file/attribute/BasicFileAttributes;", "0"},
        {"java/nio/file/Files", "getFileAttributeView", "(Ljava/nio/file/Path;Ljava/lang/Class;[Ljava/nio/file/LinkOption;)"
            + "Ljava/nio/file/attribute/FileAttributeView;", "0"},
    };

    /** The same asked of the default file-system provider directly; hooked where its classes implement each. */
    static final String[][] PROVIDER_ATTRIBUTES = {
        {"checkAccess", "(Ljava/nio/file/Path;[Ljava/nio/file/AccessMode;)V", "1"},
        {"isHidden", "(Ljava/nio/file/Path;)Z", "1"},
        {"readAttributes", "(Ljava/nio/file/Path;Ljava/lang/Class;[Ljava/nio/file/LinkOption;)"
            + "Ljava/nio/file/attribute/BasicFileAttributes;", "1"},
        {"readAttributes", "(Ljava/nio/file/Path;Ljava/lang/String;[Ljava/nio/file/LinkOption;)Ljava/util/Map;", "1"},
        {"getFileAttributeView", "(Ljava/nio/file/Path;Ljava/lang/Class;[Ljava/nio/file/LinkOption;)"
            + "Ljava/nio/file/attribute/FileAttributeView;", "1"},
        // JDK 20 and later.
        {"exists", "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z", "1"},
        {"readAttributesIfExists", "(Ljava/nio/file/Path;Ljava/lang/Class;[Ljava/nio/file/LinkOption;)"
            + "Ljava/nio/file/attribute/BasicFileAttributes;", "1"},
    };

    /**
     * Defining a class no transformer is shown: a hidden class, and on older JDKs an anonymous one.
     * The sink gets the bytes. Each is hooked where this JDK has it.
     */
    static final String[][] DEFINES = {
        {"java/lang/invoke/MethodHandles$Lookup", "defineHiddenClass",
            "([BZ[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;", "1"},
        {"java/lang/invoke/MethodHandles$Lookup", "defineHiddenClassWithClassData",
            "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)"
                + "Ljava/lang/invoke/MethodHandles$Lookup;", "1"},
        {"sun/misc/Unsafe", "defineAnonymousClass", "(Ljava/lang/Class;[B[Ljava/lang/Object;)Ljava/lang/Class;", "2"},
    };

    /** Where every child process starts, {@code ProcessBuilder} and {@code Runtime.exec} alike; the sink gets the command. */
    static final String[][] PROCESSES = {
        {"java/lang/ProcessImpl", "start", "([Ljava/lang/String;Ljava/util/Map;Ljava/lang/String;"
            + "[Ljava/lang/ProcessBuilder$Redirect;Z)Ljava/lang/Process;", "0"},
    };

    /**
     * The foreign-function API's ways into native code: the linker every downcall needs, and a
     * library loaded without {@code Runtime}. Hooked where this JDK has the API.
     */
    static final String[][] NATIVES = {
        {"java/lang/foreign/Linker", "nativeLinker", "()Ljava/lang/foreign/Linker;", "-2"},
        {"java/lang/foreign/SymbolLookup", "libraryLookup",
            "(Ljava/lang/String;Ljava/lang/foreign/Arena;)Ljava/lang/foreign/SymbolLookup;", "-2"},
        {"java/lang/foreign/SymbolLookup", "libraryLookup",
            "(Ljava/nio/file/Path;Ljava/lang/foreign/Arena;)Ljava/lang/foreign/SymbolLookup;", "-2"},
    };

    /**
     * Every way a class is found by its name, and the one way code reaches classes it never names:
     * the whole set of loaded classes. Same columns as {@link #READS}; the sink gets the name, or
     * for the last a value that stands for "anything".
     */
    static final String[][] LOOKUPS = {
        {"java/lang/Class", "forName", "(Ljava/lang/String;)Ljava/lang/Class;", "0"},
        {"java/lang/Class", "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;", "0"},
        {"java/lang/Class", "forName", "(Ljava/lang/Module;Ljava/lang/String;)Ljava/lang/Class;", "1"},
        {"java/lang/ClassLoader", "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;", "1"},
        {"java/lang/ClassLoader", "findLoadedClass", "(Ljava/lang/String;)Ljava/lang/Class;", "1"},
        {"java/lang/invoke/MethodHandles$Lookup", "findClass", "(Ljava/lang/String;)Ljava/lang/Class;", "1"},
        {"sun/instrument/InstrumentationImpl", "getAllLoadedClasses", "()[Ljava/lang/Class;", "0"},
    };

    /**
     * Where every native library load through {@code System} or {@code Runtime} starts. The sink
     * gets {caller, file or library name}.
     */
    static final String[][] LIBRARIES = {
        {"java/lang/Runtime", "load0", "(Ljava/lang/Class;Ljava/lang/String;)V", "-3"},
        {"java/lang/Runtime", "loadLibrary0", "(Ljava/lang/Class;Ljava/lang/String;)V", "-3"},
    };

    /**
     * Where the JDK has decided which file a native library load opens, and whether it did: the
     * resolved path's first Java receiver, judged as it returns, a library ({@code true} or non-null)
     * or none. On macOS 11+ no existence check runs first, so only the return tells a by-name
     * attempt that found nothing from a load. The slots are the caller's and the path's.
     */
    static final String[][] RESOLUTIONS = {
        // JDK 11.
        {"java/lang/ClassLoader$NativeLibrary", "loadLibrary", "(Ljava/lang/Class;Ljava/lang/String;Z)Z", "r0,1"},
        // JDK 17 and later.
        {"jdk/internal/loader/NativeLibraries", "loadLibrary",
            "(Ljava/lang/Class;Ljava/lang/String;Z)Ljdk/internal/loader/NativeLibrary;", "r1,2"},
    };

    /**
     * The two ways code reads an environment variable: by name, where the sink gets the name, and
     * the whole environment at once, where it gets null. Only names are ever passed on, never a
     * value.
     */
    static final String[][] ENVIRONMENT = {
        {"java/lang/System", "getenv", "(Ljava/lang/String;)Ljava/lang/String;", "0"},
        {"java/lang/System", "getenv", "()Ljava/util/Map;", "-2"},
    };

    /**
     * The two ways code reads system properties from {@code System}: by name, where the sink gets the
     * name, and the whole table, where it gets null. The JDK calls them for itself too, so their sink
     * judges the caller. Only names are ever passed on, never a value.
     */
    static final String[][] PROPERTIES = {
        {"java/lang/System", "getProperty", "(Ljava/lang/String;)Ljava/lang/String;", "0"},
        {"java/lang/System", "getProperty", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", "0"},
        {"java/lang/System", "getProperties", "()Ljava/util/Properties;", "-2"},
    };

    /**
     * The JDK's methods that read a system property for their caller and parse it. They reach
     * {@code System.getProperty} from a JDK class, which that hook takes for the JDK's own read, so
     * each is hooked itself, every overload, and its sink gets the name.
     */
    static final String[][] PARSED_PROPERTIES = {
        {"java/lang/Integer", "getInteger", "(Ljava/lang/String;)Ljava/lang/Integer;", "0"},
        {"java/lang/Integer", "getInteger", "(Ljava/lang/String;I)Ljava/lang/Integer;", "0"},
        {"java/lang/Integer", "getInteger", "(Ljava/lang/String;Ljava/lang/Integer;)Ljava/lang/Integer;", "0"},
        {"java/lang/Long", "getLong", "(Ljava/lang/String;)Ljava/lang/Long;", "0"},
        {"java/lang/Long", "getLong", "(Ljava/lang/String;J)Ljava/lang/Long;", "0"},
        {"java/lang/Long", "getLong", "(Ljava/lang/String;Ljava/lang/Long;)Ljava/lang/Long;", "0"},
        {"java/lang/Boolean", "getBoolean", "(Ljava/lang/String;)Z", "0"},
    };

    /**
     * Where every lookup of a jar entry by name ends, the JDK's class path and module path included:
     * the sink gets {zip, name, entry or null} as the method returns, so a lookup that found nothing
     * is told from one that did. The second is JDK 11's, where {@code JarFile} reaches it directly.
     */
    static final String[][] ENTRIES = {
        {"java/util/zip/ZipFile", "getEntry", "(Ljava/lang/String;)Ljava/util/zip/ZipEntry;", "e"},
        {"java/util/zip/ZipFile", "getEntry", "(Ljava/lang/String;Ljava/util/function/Function;)Ljava/util/zip/ZipEntry;", "e"},
    };

    /**
     * Where code lists a jar's entries rather than asking for one by name, as a classpath scanner
     * does: the sink gets the zip. Each is hooked where this JDK declares it.
     */
    static final String[][] ENUMERATIONS = {
        {"java/util/zip/ZipFile", "entries", "()Ljava/util/Enumeration;", "0"},
        {"java/util/zip/ZipFile", "stream", "()Ljava/util/stream/Stream;", "0"},
        {"java/util/jar/JarFile", "entries", "()Ljava/util/Enumeration;", "0"},
        {"java/util/jar/JarFile", "stream", "()Ljava/util/stream/Stream;", "0"},
        {"java/util/jar/JarFile", "versionedStream", "()Ljava/util/stream/Stream;", "0"},
    };

    /**
     * Every way a stack trace element reaches Java code with a line number in it, the sink getting
     * the element, the elements or the declaring class's name: as each of these returns ({@code s}),
     * or from an argument slot. The JDK builds most elements natively and fills them in, so a
     * constructor sees only the ones code builds by hand; the rest are taken where the JDK hands
     * them out. {@link #REQUIRED_STACKS} must all be found; the others are hooked where this JDK
     * has them, and the per-JDK scan checks the two lists against every method and field of the
     * JDK whose descriptor names {@code StackTraceElement}.
     */
    static final String[][] STACKS = {
        // A throwable's trace, however it is read: getStackTrace, printStackTrace, serialisation.
        {"java/lang/Throwable", "getOurStackTrace", "()[Ljava/lang/StackTraceElement;", "s"},
        {"java/lang/Thread", "getStackTrace", "()[Ljava/lang/StackTraceElement;", "s"},
        {"java/lang/Thread", "getAllStackTraces", "()Ljava/util/Map;", "s"},
        // Built by hand: Kotlin's coroutine frames, a test's own, a management bean's decoding.
        {"java/lang/StackTraceElement", "<init>",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)V", "1"},
        {"java/lang/StackTraceElement", "<init>",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;"
                + "Ljava/lang/String;I)V", "4"},
        // A stack walker's frame: its line number and file name are read through this.
        {"java/lang/StackFrameInfo", "toStackTraceElement", "()Ljava/lang/StackTraceElement;", "s"},
        {"java/lang/ClassFrameInfo", "toStackTraceElement", "()Ljava/lang/StackTraceElement;", "s"},
        {"java/lang/Thread", "asyncGetStackTrace", "()[Ljava/lang/StackTraceElement;", "s"},
        {"java/lang/VirtualThread", "asyncGetStackTrace", "()[Ljava/lang/StackTraceElement;", "s"},
        {"java/lang/VirtualThread", "tryGetStackTrace", "()[Ljava/lang/StackTraceElement;", "s"},
        {"jdk/internal/vm/ThreadSnapshot", "stackTrace", "()[Ljava/lang/StackTraceElement;", "s"},
        // A thread dump: the JVM builds these elements natively and calls these constructors, and
        // ThreadInfo.toString and MonitorInfo.getLockedStackFrame reach them without a getter.
        {"java/lang/management/MonitorInfo", "<init>", "(Ljava/lang/String;IILjava/lang/StackTraceElement;)V", "4"},
        {"java/lang/management/ThreadInfo", "<init>",
            "(Ljava/lang/Thread;ILjava/lang/Object;Ljava/lang/Thread;JJJJ[Ljava/lang/StackTraceElement;)V", "13"},
        {"java/lang/management/ThreadInfo", "<init>",
            "(Ljava/lang/Thread;ILjava/lang/Object;Ljava/lang/Thread;JJJJ[Ljava/lang/StackTraceElement;"
                + "[Ljava/lang/Object;[I[Ljava/lang/Object;)V", "13"},
        // A recording's frame hands out a line number with no element at all: the frame itself,
        // which the sink takes as every class.
        {"jdk/jfr/consumer/RecordedFrame", "getLineNumber", "()I", "0"},
    };

    /** The {@link #STACKS} every supported JDK has; one missing records no stack touch as complete. */
    static final Set<String> REQUIRED_STACKS = new HashSet<>(Arrays.asList(
            "java/lang/Throwable.getOurStackTrace()[Ljava/lang/StackTraceElement;",
            "java/lang/Thread.getStackTrace()[Ljava/lang/StackTraceElement;",
            "java/lang/Thread.getAllStackTraces()Ljava/util/Map;",
            "java/lang/StackTraceElement.<init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)V",
            "java/lang/StackTraceElement.<init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;"
                    + "Ljava/lang/String;Ljava/lang/String;I)V",
            "java/lang/management/MonitorInfo.<init>(Ljava/lang/String;IILjava/lang/StackTraceElement;)V"));

    /**
     * Every way code comes across a file it has no name for, or asks for a class file as a resource: a
     * directory listed through {@code File}, a jar's entries counted, and each lookup of a resource by
     * the JDK's class loaders and module readers. The sink gets the directory, the zip or the name as
     * the call starts, so one that finds nothing is seen too. The default provider's own listing is
     * added per provider ({@link #LIST_PROVIDER}). The per-JDK scan checks these against every caller of
     * the JDK's native directory calls, every class loader and every module reader.
     */
    static final String[][] LISTINGS = {
        // Under every overload of list and listFiles, and a file: URL's listing of a directory.
        {"java/io/File", "normalizedList", "()[Ljava/lang/String;", "0"},
        // Lists nothing, but can change where a directory listed before leads, as PROVIDER_RELOCATIONS can.
        {"java/io/File", "renameTo", "(Ljava/io/File;)Z", "-1"},
        {"java/util/zip/ZipFile", "size", "()I", "0"},
        {"java/lang/ClassLoader", "getResource", "(Ljava/lang/String;)Ljava/net/URL;", "1"},
        {"java/lang/ClassLoader", "getResources", "(Ljava/lang/String;)Ljava/util/Enumeration;", "1"},
        {"java/lang/ClassLoader", "findResource", "(Ljava/lang/String;Ljava/lang/String;)Ljava/net/URL;", "2"},
        // A child-first loader asks these of itself, around getResource.
        {"java/net/URLClassLoader", "findResource", "(Ljava/lang/String;)Ljava/net/URL;", "1"},
        {"java/net/URLClassLoader", "findResources", "(Ljava/lang/String;)Ljava/util/Enumeration;", "1"},
        // What Class.getResource and getResourceAsStream call in a named module.
        {"jdk/internal/loader/BuiltinClassLoader", "findResource",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/net/URL;", "2"},
        {"jdk/internal/loader/BuiltinClassLoader", "findResourceAsStream",
            "(Ljava/lang/String;Ljava/lang/String;)Ljava/io/InputStream;", "2"},
        // A module read from a directory. One read from a jar looks its entries up through ZipFile.
        {"jdk/internal/module/ModuleReferences$ExplodedModuleReader", "find", "(Ljava/lang/String;)Ljava/util/Optional;", "1"},
        {"jdk/internal/module/ModuleReferences$ExplodedModuleReader", "open", "(Ljava/lang/String;)Ljava/util/Optional;", "1"},
        {"jdk/internal/module/ModuleReferences$ExplodedModuleReader", "read", "(Ljava/lang/String;)Ljava/util/Optional;", "1"},
    };

    /** A file opened by its name in a directory held open, past the provider, hooked where this platform has it. */
    static final String[][] HANDLE_READS = {
        {"sun/nio/fs/UnixSecureDirectoryStream", "newByteChannel",
            "(Ljava/nio/file/Path;Ljava/util/Set;[Ljava/nio/file/attribute/FileAttribute;)Ljava/nio/channels/SeekableByteChannel;", "-1"},
    };

    /** A directory listed relative to an open handle, hooked where this platform has it. */
    static final String[][] HANDLE_LISTINGS = {
        {"sun/nio/fs/UnixSecureDirectoryStream", "newDirectoryStream",
            "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Ljava/nio/file/SecureDirectoryStream;", "-1"},
        {"sun/nio/fs/UnixSecureDirectoryStream", "move",
            "(Ljava/nio/file/Path;Ljava/nio/file/SecureDirectoryStream;Ljava/nio/file/Path;)V", "-3"},
    };

    /**
     * The default provider's ways to make a link or to put a directory elsewhere, each hooked as a read
     * too ({@link #PROVIDER_READS}). The sink gets both paths, in the method's
     * order: the source or the link first, the target second.
     */
    static final String[][] PROVIDER_RELOCATIONS = {
        {"copy", "(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)V", "-3"},
        {"move", "(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)V", "-3"},
        {"createSymbolicLink",
            "(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/attribute/FileAttribute;)V", "-3"},
    };

    /** The default file-system provider's listing, under every way {@code Files} lists or walks. */
    static final String[] LIST_PROVIDER = {"newDirectoryStream",
        "(Ljava/nio/file/Path;Ljava/nio/file/DirectoryStream$Filter;)Ljava/nio/file/DirectoryStream;", "1"};

    /**
     * Where the JDK lets code into members it would not otherwise reach, judged as each returns, a yes or a
     * lookup: every {@code setAccessible} and {@code trySetAccessible} ends in the first. The slots are the
     * three values the sink gets, {member, caller, declaring class} or {class, lookup, null}; and {lookup,
     * bytes, null} for a class such a lookup defined, which the load observer is not asked to judge.
     */
    static final String[][] GRANTS = {
        {"java/lang/reflect/AccessibleObject", "checkCanSetAccessible", "(Ljava/lang/Class;Ljava/lang/Class;Z)Z", "g0,1,2"},
        {"java/lang/invoke/MethodHandles", "privateLookupIn",
            "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandles$Lookup;)Ljava/lang/invoke/MethodHandles$Lookup;", "g0,1"},
        {"java/lang/invoke/MethodHandles$Lookup", "defineClass", "([B)Ljava/lang/Class;", "g0,1"},
    };

    private ReadHooks() {}

    /** Why the hooks are not all in place, per kind; null when they are. */
    static final class Installed {
        final String reads;
        final String lookups;
        /** The environment hooks report apart: missing them only leaves the variables read unnamed. */
        final String environment;
        /**
         * Whether native loads are judged by the file the JDK resolved; otherwise by every attempt
         * at {@link #LIBRARIES}, which counts a by-name attempt that found nothing as a load.
         */
        final boolean resolving;
        /** The entry hooks report apart: missing them only leaves which library jars were reached unknown. */
        final String entries;
        /** The stack hooks report apart: missing them only leaves which classes' lines were seen unknown. */
        final String stacks;
        /** The property hooks report apart: missing them only leaves the properties read unnamed. */
        final String properties;
        /** The listing hooks report apart: missing them only leaves what the JVM listed unknown. */
        final String listings;
        /** The grant hooks report apart: missing them, whether the JDK's internals were reached is unknown. */
        final String grants;

        Installed(String reads, String lookups, String environment) {
            this(reads, lookups, environment, false, reads, reads, reads, reads, reads);
        }

        Installed(String reads, String lookups, String environment, boolean resolving, String entries, String stacks,
                String properties, String listings, String grants) {
            this.reads = reads;
            this.lookups = lookups;
            this.environment = environment;
            this.resolving = resolving;
            this.entries = entries;
            this.stacks = stacks;
            this.properties = properties;
            this.listings = listings;
            this.grants = grants;
        }
    }

    /**
     * Installs every hook. Reads, definitions, child processes and native code report under
     * {@code reads}, since a miss in any of them hides a class from every rule; lookups under
     * {@code lookups}; reads of the environment under {@code environment}, and of system properties
     * under {@code properties}; directory and archive listings and resource lookups under {@code
     * listings}. Each is null when all of its hooks are in place, or says why not. {@code attributes}
     * is null when queries of a file's attributes are not to be hooked; they report under {@code reads}.
     */
    static Installed install(Instrumentation instrumentation, Consumer<Object> reads, Consumer<Object> lookups,
            Consumer<Object> defines, Consumer<Object> processes, Consumer<Object> natives,
            Consumer<Object> libraries, Consumer<Object> resolved, Consumer<Object> environment,
            Consumer<Object> entries, Consumer<Object> enumerations, Consumer<Object> stacks,
            Consumer<Object> properties, Consumer<Object> parsedProperties, Consumer<Object> listings,
            Consumer<Object> attributes, Consumer<Object> grants) {
        if (!instrumentation.isRetransformClassesSupported()) {
            String why = "this JVM cannot retransform classes";
            return new Installed(why, why, why);
        }
        List<String[]> readHooks = new ArrayList<>();
        List<String[]> lookupHooks = new ArrayList<>();
        List<String[]> defineHooks = new ArrayList<>();
        List<String[]> processHooks = new ArrayList<>();
        List<String[]> nativeHooks = new ArrayList<>();
        List<String[]> libraryHooks = new ArrayList<>();
        List<String[]> resolutionHooks = new ArrayList<>();
        List<String[]> environmentHooks = new ArrayList<>();
        List<String[]> entryHooks = new ArrayList<>();
        List<String[]> stackHooks = new ArrayList<>();
        List<String[]> propertyHooks = new ArrayList<>();
        List<String[]> listingHooks = new ArrayList<>();
        List<String[]> grantHooks = new ArrayList<>();
        String stacksWhy = null;
        Injector injector;
        String providerWhy;
        try {
            Class<?> holder = defineHolder(instrumentation);
            // Loads everything each sink needs before any hook can reach it.
            reads.accept(new java.io.File("yoriwake-warm-up"));
            lookups.accept("yoriwake.WarmUp");
            holder.getField("SINK").set(null, reads);
            holder.getField("LOOKUP").set(null, lookups);
            holder.getField("DEFINE").set(null, defines);
            holder.getField("PROCESS").set(null, processes);
            holder.getField("NATIVE").set(null, natives);
            holder.getField("LIBRARY").set(null, libraries);
            holder.getField("RESOLVED").set(null, resolved);
            // A value of no kind the sink records: it loads what the sink needs and records nothing.
            environment.accept(Boolean.TRUE);
            holder.getField("ENV").set(null, environment);
            holder.getField("ENTRY").set(null, entries);
            holder.getField("ENUM").set(null, enumerations);
            // An empty trace loads what the sink needs and records nothing.
            stacks.accept(new StackTraceElement[0]);
            holder.getField("STACK").set(null, stacks);
            properties.accept(Boolean.TRUE);
            parsedProperties.accept(Boolean.TRUE);
            holder.getField("PROP").set(null, properties);
            holder.getField("PARSED").set(null, parsedProperties);
            holder.getField("LIST").set(null, listings);
            holder.getField("GRANT").set(null, grants);
            addAll(readHooks, READS, "SINK", false);
            addAll(readHooks, HANDLE_READS, "SINK", true);
            providerWhy = addProviderHooks(readHooks);
            if (attributes != null) {
                // The file system's root: a directory, which records nothing.
                attributes.accept(new java.io.File(java.io.File.separator));
                holder.getField("ATTR").set(null, attributes);
                addAll(readHooks, ATTRIBUTES, "ATTR", false);
                addProviderAttributes(readHooks);
            }
            addAll(lookupHooks, LOOKUPS, "LOOKUP", false);
            addAll(defineHooks, DEFINES, "DEFINE", true);
            addAll(processHooks, PROCESSES, "PROCESS", false);
            addAll(libraryHooks, LIBRARIES, "LIBRARY", false);
            addAll(resolutionHooks, RESOLUTIONS, "RESOLVED", true);
            addAll(environmentHooks, ENVIRONMENT, "ENV", false);
            addAll(entryHooks, ENTRIES, "ENTRY", true);
            addAll(entryHooks, ENUMERATIONS, "ENUM", true);
            addAll(propertyHooks, PROPERTIES, "PROP", false);
            addAll(propertyHooks, PARSED_PROPERTIES, "PARSED", false);
            addAll(listingHooks, LISTINGS, "LIST", false);
            addAll(listingHooks, HANDLE_LISTINGS, "LIST", true);
            addProviderListing(listingHooks);
            addAll(grantHooks, GRANTS, "GRANT", false);
            for (String[] hook : STACKS) {
                String key = hook[0] + '.' + hook[1] + hook[2];
                if (declares(load(hook[0]), hook[1], hook[2])) {
                    stackHooks.add(withField(hook, "STACK"));
                } else if (REQUIRED_STACKS.contains(key) && stacksWhy == null) {
                    stacksWhy = "this JDK has no " + key.replace('/', '.') + " to hook";
                }
            }
            for (String[] hook : NATIVES) {
                // The API is absent before it existed; where its class exists every hook must hold.
                if (load(hook[0]) != null) {
                    nativeHooks.add(withField(hook, "NATIVE"));
                }
            }
            List<String[]> all = new ArrayList<>();
            for (List<String[]> hooks : Arrays.asList(readHooks, lookupHooks, defineHooks, processHooks, nativeHooks,
                    libraryHooks, resolutionHooks, environmentHooks, entryHooks, stackHooks, propertyHooks,
                    listingHooks, grantHooks)) {
                all.addAll(hooks);
            }
            injector = new Injector(all);
            instrumentation.addTransformer(injector, true);
        } catch (Throwable t) {
            String why = "the hooks could not be installed: " + t;
            return new Installed(why, why, why);
        }
        Map<String, String> failed = new HashMap<>();
        for (String owner : injector.wanted.keySet()) {
            try {
                Class<?> target = load(owner);
                if (target == null) {
                    failed.put(owner, "not found");
                } else {
                    instrumentation.retransformClasses(target);
                }
            } catch (Throwable t) {
                failed.put(owner, t.toString());
            }
        }
        String readsWhy = firstNonNull(providerWhy, installed("read", readHooks, injector, failed),
                installed("definition", defineHooks, injector, failed),
                installed("child-process", processHooks, injector, failed),
                installed("native-library", libraryHooks, injector, failed),
                installed("native-code", nativeHooks, injector, failed));
        String lookupsWhy = installed("lookup", lookupHooks, injector, failed);
        String environmentWhy = installed("environment", environmentHooks, injector, failed);
        // Missing, loads are judged at every attempt instead: wider, never narrower.
        boolean resolving = !resolutionHooks.isEmpty() && installed("resolution", resolutionHooks, injector, failed) == null;
        String entriesWhy = entryHooks.isEmpty() ? "this JDK's ZipFile has no getEntry to hook"
                : installed("entry", entryHooks, injector, failed);
        String stackWhy = stacksWhy != null ? stacksWhy : installed("stack", stackHooks, injector, failed);
        String propertiesWhy = installed("property", propertyHooks, injector, failed);
        String listingsWhy = installed("listing", listingHooks, injector, failed);
        String grantsWhy = installed("grant", grantHooks, injector, failed);
        return new Installed(readsWhy, lookupsWhy, environmentWhy, resolving, entriesWhy, stackWhy, propertiesWhy,
                listingsWhy, grantsWhy);
    }

    /** Each hook with the holder field its sink sits in; when {@code ifPresent}, only where this JDK has it. */
    private static void addAll(List<String[]> into, String[][] hooks, String field, boolean ifPresent) {
        for (String[] hook : hooks) {
            if (!ifPresent || declares(load(hook[0]), hook[1], hook[2])) {
                into.add(withField(hook, field));
            }
        }
    }

    private static String[] withField(String[] hook, String field) {
        return new String[] {hook[0], hook[1], hook[2], hook[3], field};
    }

    /**
     * Adds {@link #PROVIDER_READS} for every class of the default provider that implements one;
     * returns why the provider cannot be trusted to see every open, or null.
     */
    private static String addProviderHooks(List<String[]> into) {
        Class<?> provider = FileSystems.getDefault().provider().getClass();
        if (provider.getClassLoader() != null) {
            // A provider of the host's own may delegate to the JDK's, which is then reachable unhooked.
            return "the default file-system provider is not the JDK's own: " + provider.getName();
        }
        boolean channel = false;
        for (Class<?> k = provider; k != null && k != FileSystemProvider.class; k = k.getSuperclass()) {
            for (String[] read : PROVIDER_READS) {
                if (declares(k, read[0], read[1])) {
                    into.add(new String[] {Type.getInternalName(k), read[0], read[1], read[2], "SINK"});
                    channel |= "newByteChannel".equals(read[0]);
                }
            }
        }
        return channel ? null : "the default file-system provider " + provider.getName() + " has no newByteChannel";
    }

    /** Adds {@link #PROVIDER_ATTRIBUTES} for every class of the default provider that implements one. */
    private static void addProviderAttributes(List<String[]> into) {
        for (Class<?> k = FileSystems.getDefault().provider().getClass(); k != null && k != FileSystemProvider.class;
                k = k.getSuperclass()) {
            for (String[] hook : PROVIDER_ATTRIBUTES) {
                if (declares(k, hook[0], hook[1])) {
                    into.add(new String[] {Type.getInternalName(k), hook[0], hook[1], hook[2], "ATTR"});
                }
            }
        }
    }

    /**
     * Adds {@link #LIST_PROVIDER} for the class of the default provider that implements it; when none
     * does, the hook is found nowhere and the listings are not recorded. A provider of the host's own
     * makes every read unobserved, listings with them ({@link #addProviderHooks}).
     */
    private static void addProviderListing(List<String[]> into) {
        Class<?> declaring = FileSystems.getDefault().provider().getClass();
        while (!declares(declaring, LIST_PROVIDER[0], LIST_PROVIDER[1]) && declaring.getSuperclass() != FileSystemProvider.class
                && declaring.getSuperclass() != null) {
            declaring = declaring.getSuperclass();
        }
        into.add(new String[] {Type.getInternalName(declaring), LIST_PROVIDER[0], LIST_PROVIDER[1], LIST_PROVIDER[2], "LIST"});
        for (Class<?> k = FileSystems.getDefault().provider().getClass(); k != null && k != FileSystemProvider.class;
                k = k.getSuperclass()) {
            for (String[] hook : PROVIDER_RELOCATIONS) {
                if (declares(k, hook[0], hook[1])) {
                    into.add(new String[] {Type.getInternalName(k), hook[0], hook[1], hook[2], "LIST"});
                }
            }
        }
    }

    /** Whether {@code owner} itself declares a method or constructor with this name and descriptor, with a body. */
    private static boolean declares(Class<?> owner, String name, String descriptor) {
        if (owner == null) {
            return false;
        }
        if ("<init>".equals(name)) {
            for (java.lang.reflect.Constructor<?> constructor : owner.getDeclaredConstructors()) {
                if (Type.getConstructorDescriptor(constructor).equals(descriptor)) {
                    return true;
                }
            }
            return false;
        }
        for (Method method : owner.getDeclaredMethods()) {
            if (method.getName().equals(name) && !Modifier.isAbstract(method.getModifiers())
                    && !Modifier.isNative(method.getModifiers())
                    && Type.getMethodDescriptor(method).equals(descriptor)) {
                return true;
            }
        }
        return false;
    }

    /** A JDK class by internal name, not initialised; null when this JDK has none. */
    private static Class<?> load(String internalName) {
        try {
            return Class.forName(internalName.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
        } catch (Throwable absent) {
            return null;
        }
    }

    /** Null when every hook of one kind was injected; otherwise why not. */
    private static String installed(String kind, List<String[]> hooks, Injector injector, Map<String, String> failed) {
        int injected = 0;
        for (String[] hook : hooks) {
            if (failed.containsKey(hook[0])) {
                return "could not retransform " + hook[0].replace('/', '.') + " for the " + kind + " hooks: "
                        + failed.get(hook[0]);
            }
            if (injector.found.contains(hook[0] + '.' + hook[1] + hook[2])) {
                injected++;
            }
        }
        return injected == hooks.size() ? null
                : "only " + injected + " of " + hooks.size() + " " + kind + " hooks were installed";
    }

    private static String firstNonNull(String... reasons) {
        for (String reason : reasons) {
            if (reason != null) {
                return reason;
            }
        }
        return null;
    }

    private static Class<?> defineHolder(Instrumentation instrumentation) throws Exception {
        try {
            return Class.forName(HOLDER.replace('/', '.'), false, null);
        } catch (ClassNotFoundException notYet) {
            // Defined below.
        }
        ModuleLayer layer = bridgeLayer();
        Module bridge = layer.findModule(BRIDGE_MODULE).orElseThrow(IllegalStateException::new);
        instrumentation.redefineModule(Object.class.getModule(), Collections.<Module>emptySet(),
                Collections.<String, Set<Module>>emptyMap(),
                Collections.singletonMap("java.lang", Collections.singleton(bridge)),
                Collections.<Class<?>>emptySet(), Collections.<Class<?>, java.util.List<Class<?>>>emptyMap());
        Class<?> definer = layer.findLoader(BRIDGE_MODULE).loadClass(DEFINER.replace('/', '.'));
        return (Class<?>) definer.getMethod("define", byte[].class).invoke(null, (Object) holderBytes());
    }

    /** A module of one class whose only method defines a class into {@code java.lang}. */
    private static ModuleLayer bridgeLayer() {
        ModuleDescriptor descriptor = ModuleDescriptor.newModule(BRIDGE_MODULE)
                .exports(BRIDGE_PACKAGE.replace('/', '.'))
                .build();
        byte[] definer = definerBytes();
        ModuleReference reference = new ModuleReference(descriptor, null) {
            @Override
            public ModuleReader open() {
                return new ModuleReader() {
                    @Override
                    public Optional<URI> find(String name) {
                        return Optional.empty();
                    }

                    @Override
                    public Optional<InputStream> open(String name) {
                        return (DEFINER + ".class").equals(name)
                                ? Optional.<InputStream>of(new ByteArrayInputStream(definer))
                                : Optional.<InputStream>empty();
                    }

                    @Override
                    public Optional<ByteBuffer> read(String name) {
                        return (DEFINER + ".class").equals(name)
                                ? Optional.of(ByteBuffer.wrap(definer))
                                : Optional.<ByteBuffer>empty();
                    }

                    @Override
                    public Stream<String> list() {
                        return Stream.of(DEFINER + ".class");
                    }

                    @Override
                    public void close() {}
                };
            }
        };
        ModuleFinder finder = new ModuleFinder() {
            @Override
            public Optional<ModuleReference> find(String name) {
                return BRIDGE_MODULE.equals(name) ? Optional.of(reference) : Optional.<ModuleReference>empty();
            }

            @Override
            public Set<ModuleReference> findAll() {
                return Collections.singleton(reference);
            }
        };
        ModuleLayer boot = ModuleLayer.boot();
        Configuration configuration = boot.configuration()
                .resolve(finder, ModuleFinder.of(), Collections.singleton(BRIDGE_MODULE));
        return boot.defineModulesWithOneLoader(configuration, ReadHooks.class.getClassLoader());
    }

    /** {@code public static Class<?> define(byte[] b)}: a private lookup in Object, then defineClass. */
    private static byte[] definerBytes() {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V11, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER, DEFINER,
                null, "java/lang/Object", null);
        MethodVisitor define = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "define",
                "([B)Ljava/lang/Class;", null, new String[] {"java/lang/Throwable"});
        define.visitCode();
        define.visitLdcInsn(Type.getObjectType("java/lang/Object"));
        define.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodHandles", "lookup",
                "()Ljava/lang/invoke/MethodHandles$Lookup;", false);
        define.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodHandles", "privateLookupIn",
                "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandles$Lookup;)Ljava/lang/invoke/MethodHandles$Lookup;",
                false);
        define.visitVarInsn(Opcodes.ALOAD, 0);
        define.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/MethodHandles$Lookup", "defineClass",
                "([B)Ljava/lang/Class;", false);
        define.visitInsn(Opcodes.ARETURN);
        define.visitMaxs(2, 1);
        define.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    /**
     * {@code public final class java.lang.YoriwakeReadSink} with one {@code public static volatile
     * Consumer} per sink: {@code SINK, LOOKUP, DEFINE, PROCESS, NATIVE, LIBRARY, RESOLVED, ENV, ENTRY,
     * ENUM, STACK, PROP, PARSED, LIST, ATTR, GRANT}, and
     * {@code GUARD}, which {@link GuardHooks} sets; and the static {@code loaded} method that feeds
     * {@code RESOLVED}.
     */
    private static byte[] holderBytes() {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V11, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_SUPER,
                HOLDER, null, "java/lang/Object", null);
        for (String field : new String[] {"SINK", "LOOKUP", "DEFINE", "PROCESS", "NATIVE", "LIBRARY", "RESOLVED", "ENV",
                "GUARD", "ENTRY", "ENUM", "STACK", "PROP", "PARSED", "LIST", "ATTR", "GRANT"}) {
            writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_VOLATILE, field,
                    "L" + CONSUMER + ";", null, null).visitEnd();
        }
        writeLoaded(writer);
        writeEntry(writer);
        writeStack(writer);
        writeGranted(writer);
        writer.visitEnd();
        return writer.toByteArray();
    }

    /**
     * {@code static void loaded(Object result, Object caller, Object name)}: {@code RESOLVED} gets
     * {caller, name} when {@code result} is a library, neither null nor {@code Boolean.FALSE}. The
     * return hooks call it, so the JDK method itself gains no branch and no frame.
     */
    private static void writeLoaded(ClassWriter writer) {
        MethodVisitor body = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, LOADED,
                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", null, null);
        body.visitCode();
        Label done = new Label();
        body.visitVarInsn(Opcodes.ALOAD, 0);
        body.visitJumpInsn(Opcodes.IFNULL, done);
        body.visitVarInsn(Opcodes.ALOAD, 0);
        body.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", "FALSE", "Ljava/lang/Boolean;");
        body.visitJumpInsn(Opcodes.IF_ACMPEQ, done);
        body.visitFieldInsn(Opcodes.GETSTATIC, HOLDER, "RESOLVED", "L" + CONSUMER + ";");
        body.visitVarInsn(Opcodes.ASTORE, 3);
        body.visitVarInsn(Opcodes.ALOAD, 3);
        body.visitJumpInsn(Opcodes.IFNULL, done);
        body.visitVarInsn(Opcodes.ALOAD, 3);
        body.visitInsn(Opcodes.ICONST_2);
        body.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        body.visitInsn(Opcodes.DUP);
        body.visitInsn(Opcodes.ICONST_0);
        body.visitVarInsn(Opcodes.ALOAD, 1);
        body.visitInsn(Opcodes.AASTORE);
        body.visitInsn(Opcodes.DUP);
        body.visitInsn(Opcodes.ICONST_1);
        body.visitVarInsn(Opcodes.ALOAD, 2);
        body.visitInsn(Opcodes.AASTORE);
        body.visitMethodInsn(Opcodes.INVOKEINTERFACE, CONSUMER, "accept", "(Ljava/lang/Object;)V", true);
        body.visitLabel(done);
        body.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        body.visitInsn(Opcodes.RETURN);
        body.visitMaxs(5, 4);
        body.visitEnd();
    }

    /**
     * {@code static void entry(Object result, Object zip, Object name)}: {@code ENTRY} gets {zip,
     * name, result}. The entry hooks call it, so the JDK method itself gains no branch and no frame.
     */
    private static void writeEntry(ClassWriter writer) {
        MethodVisitor body = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, ENTRY,
                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", null, null);
        body.visitCode();
        Label done = new Label();
        body.visitFieldInsn(Opcodes.GETSTATIC, HOLDER, "ENTRY", "L" + CONSUMER + ";");
        body.visitVarInsn(Opcodes.ASTORE, 3);
        body.visitVarInsn(Opcodes.ALOAD, 3);
        body.visitJumpInsn(Opcodes.IFNULL, done);
        body.visitVarInsn(Opcodes.ALOAD, 3);
        body.visitInsn(Opcodes.ICONST_3);
        body.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        body.visitInsn(Opcodes.DUP);
        body.visitInsn(Opcodes.ICONST_0);
        body.visitVarInsn(Opcodes.ALOAD, 1);
        body.visitInsn(Opcodes.AASTORE);
        body.visitInsn(Opcodes.DUP);
        body.visitInsn(Opcodes.ICONST_1);
        body.visitVarInsn(Opcodes.ALOAD, 2);
        body.visitInsn(Opcodes.AASTORE);
        body.visitInsn(Opcodes.DUP);
        body.visitInsn(Opcodes.ICONST_2);
        body.visitVarInsn(Opcodes.ALOAD, 0);
        body.visitInsn(Opcodes.AASTORE);
        body.visitMethodInsn(Opcodes.INVOKEINTERFACE, CONSUMER, "accept", "(Ljava/lang/Object;)V", true);
        body.visitLabel(done);
        body.visitFrame(Opcodes.F_APPEND, 1, new Object[] {CONSUMER}, 0, null);
        body.visitInsn(Opcodes.RETURN);
        body.visitMaxs(5, 4);
        body.visitEnd();
    }

    /**
     * {@code static void stack(Object value)}: {@code STACK} gets {@code value}. The stack return
     * hooks call it, so the JDK method itself gains no branch and no frame.
     */
    private static void writeStack(ClassWriter writer) {
        MethodVisitor body = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, STACK,
                "(Ljava/lang/Object;)V", null, null);
        body.visitCode();
        Label done = new Label();
        body.visitFieldInsn(Opcodes.GETSTATIC, HOLDER, "STACK", "L" + CONSUMER + ";");
        body.visitVarInsn(Opcodes.ASTORE, 1);
        body.visitVarInsn(Opcodes.ALOAD, 1);
        body.visitJumpInsn(Opcodes.IFNULL, done);
        body.visitVarInsn(Opcodes.ALOAD, 1);
        body.visitVarInsn(Opcodes.ALOAD, 0);
        body.visitMethodInsn(Opcodes.INVOKEINTERFACE, CONSUMER, "accept", "(Ljava/lang/Object;)V", true);
        body.visitLabel(done);
        body.visitFrame(Opcodes.F_APPEND, 1, new Object[] {CONSUMER}, 0, null);
        body.visitInsn(Opcodes.RETURN);
        body.visitMaxs(2, 2);
        body.visitEnd();
    }

    /**
     * {@code static void granted(Object result, Object a, Object b, Object c)}: {@code GRANT} gets {a, b, c}
     * when {@code result} is neither null nor {@code Boolean.FALSE}. The grant hooks call it, so the JDK
     * method itself gains no branch and no frame.
     */
    private static void writeGranted(ClassWriter writer) {
        MethodVisitor body = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, GRANTED,
                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", null, null);
        body.visitCode();
        Label denied = new Label();
        body.visitVarInsn(Opcodes.ALOAD, 0);
        body.visitJumpInsn(Opcodes.IFNULL, denied);
        body.visitVarInsn(Opcodes.ALOAD, 0);
        body.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", "FALSE", "Ljava/lang/Boolean;");
        body.visitJumpInsn(Opcodes.IF_ACMPEQ, denied);
        body.visitFieldInsn(Opcodes.GETSTATIC, HOLDER, "GRANT", "L" + CONSUMER + ";");
        body.visitVarInsn(Opcodes.ASTORE, 4);
        body.visitVarInsn(Opcodes.ALOAD, 4);
        body.visitJumpInsn(Opcodes.IFNULL, denied);
        body.visitVarInsn(Opcodes.ALOAD, 4);
        body.visitInsn(Opcodes.ICONST_3);
        body.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        for (int i = 0; i < 3; i++) {
            body.visitInsn(Opcodes.DUP);
            body.visitInsn(Opcodes.ICONST_0 + i);
            body.visitVarInsn(Opcodes.ALOAD, i + 1);
            body.visitInsn(Opcodes.AASTORE);
        }
        body.visitMethodInsn(Opcodes.INVOKEINTERFACE, CONSUMER, "accept", "(Ljava/lang/Object;)V", true);
        body.visitLabel(denied);
        body.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        body.visitInsn(Opcodes.RETURN);
        body.visitMaxs(5, 5);
        body.visitEnd();
    }

    /** Prepends the sink call to each hooked method, and records which it found. */
    private static final class Injector implements ClassFileTransformer {
        final Set<String> found = java.util.concurrent.ConcurrentHashMap.newKeySet();
        /** Owner, then name plus descriptor, to each hook's {slot, holder field}. */
        final Map<String, Map<String, List<String[]>>> wanted = new HashMap<>();

        Injector(List<String[]> hooks) {
            for (String[] hook : hooks) {
                wanted.computeIfAbsent(hook[0], owner -> new HashMap<>())
                        .computeIfAbsent(hook[1] + hook[2], method -> new ArrayList<>())
                        .add(new String[] {hook[3], hook[4]});
            }
        }

        private static MethodVisitor calling(String[] hook, MethodVisitor visitor) {
            if (hook[0].equals("e")) {
                return new EntryCall(visitor);
            }
            if (hook[0].equals("s")) {
                return new StackCall(visitor);
            }
            if (hook[0].startsWith("g")) {
                return new GrantCall(visitor, hook[0].substring(1).split(","));
            }
            if (hook[0].startsWith("r")) {
                String[] slots = hook[0].substring(1).split(",");
                return new ReturnCall(visitor, Integer.parseInt(slots[0]), Integer.parseInt(slots[1]));
            }
            return new SinkCall(visitor, Integer.parseInt(hook[0]), hook[1]);
        }

        @Override
        public byte[] transform(ClassLoader loader, String className, Class<?> redefined,
                ProtectionDomain domain, byte[] bytes) {
            Map<String, List<String[]>> methods = redefined == null ? null : wanted.get(className);
            if (methods == null) {
                return null;
            }
            try {
                ClassReader reader = new ClassReader(bytes);
                // No COMPUTE_FRAMES: that would load classes from inside a transformer. The two
                // frames the injected code needs are written by hand.
                ClassWriter writer = new ClassWriter(reader, 0);
                Set<String> here = new HashSet<>();
                reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                    @Override
                    public MethodVisitor visitMethod(int access, String name, String descriptor,
                            String signature, String[] exceptions) {
                        MethodVisitor visitor = super.visitMethod(access, name, descriptor, signature, exceptions);
                        List<String[]> hooks = methods.get(name + descriptor);
                        if (hooks != null && (access & (Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT)) == 0) {
                            here.add(className + '.' + name + descriptor);
                            for (String[] hook : hooks) {
                                visitor = calling(hook, visitor);
                            }
                        }
                        return visitor;
                    }
                }, 0);
                byte[] rewritten = writer.toByteArray();
                found.addAll(here);
                return rewritten;
            } catch (Throwable t) {
                return null;
            }
        }
    }

    /**
     * {@code Consumer s = SINK; if (s != null) s.accept(arg);} at the top of the method. In a
     * constructor this runs before {@code super()}, which is legal because it never uses
     * {@code this}.
     */
    private static final class SinkCall extends MethodVisitor {
        private final int slot;
        private final String field;

        SinkCall(MethodVisitor visitor, int slot, String field) {
            super(Opcodes.ASM9, visitor);
            this.slot = slot;
            this.field = field;
        }

        @Override
        public void visitCode() {
            super.visitCode();
            Label call = new Label();
            Label done = new Label();
            super.visitFieldInsn(Opcodes.GETSTATIC, HOLDER, field, "L" + CONSUMER + ";");
            super.visitInsn(Opcodes.DUP);
            super.visitJumpInsn(Opcodes.IFNONNULL, call);
            super.visitInsn(Opcodes.POP);
            super.visitJumpInsn(Opcodes.GOTO, done);
            super.visitLabel(call);
            super.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[] {CONSUMER});
            if (slot >= 0) {
                super.visitVarInsn(Opcodes.ALOAD, slot);
            } else if (slot == -2) {
                super.visitInsn(Opcodes.ACONST_NULL);
            } else {
                int first = slot == -3 ? 1 : 0;
                super.visitInsn(Opcodes.ICONST_2);
                super.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
                super.visitInsn(Opcodes.DUP);
                super.visitInsn(Opcodes.ICONST_0);
                super.visitVarInsn(Opcodes.ALOAD, first);
                super.visitInsn(Opcodes.AASTORE);
                super.visitInsn(Opcodes.DUP);
                super.visitInsn(Opcodes.ICONST_1);
                super.visitVarInsn(Opcodes.ALOAD, first + 1);
                super.visitInsn(Opcodes.AASTORE);
            }
            super.visitMethodInsn(Opcodes.INVOKEINTERFACE, CONSUMER, "accept", "(Ljava/lang/Object;)V", true);
            super.visitLabel(done);
            super.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            super.visitMaxs(maxStack + 5, maxLocals);
        }
    }

    /**
     * Before each normal return of a jar entry lookup, {@code entry(result, this, name)} with the
     * entry about to be returned, null when there is none. A throw finds nothing and reaches no return.
     */
    private static final class EntryCall extends MethodVisitor {
        EntryCall(MethodVisitor visitor) {
            super(Opcodes.ASM9, visitor);
        }

        @Override
        public void visitInsn(int opcode) {
            if (opcode == Opcodes.ARETURN) {
                super.visitInsn(Opcodes.DUP);
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitVarInsn(Opcodes.ALOAD, 1);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOLDER, ENTRY,
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", false);
            }
            super.visitInsn(opcode);
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            super.visitMaxs(maxStack + 3, maxLocals);
        }
    }

    /**
     * Before each normal return, {@code stack(result)} with the trace, element or map of traces about
     * to be returned. A throw hands out no line number and reaches no return.
     */
    private static final class StackCall extends MethodVisitor {
        StackCall(MethodVisitor visitor) {
            super(Opcodes.ASM9, visitor);
        }

        @Override
        public void visitInsn(int opcode) {
            if (opcode == Opcodes.ARETURN) {
                super.visitInsn(Opcodes.DUP);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOLDER, STACK, "(Ljava/lang/Object;)V", false);
            }
            super.visitInsn(opcode);
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            super.visitMaxs(maxStack + 1, maxLocals);
        }
    }

    /**
     * Before each normal return, {@code loaded(result, caller, name)} with the value about to be
     * returned, boxed when it is a {@code boolean}. A throw is no load and reaches no return.
     */
    private static final class ReturnCall extends MethodVisitor {
        private final int caller;
        private final int name;

        ReturnCall(MethodVisitor visitor, int caller, int name) {
            super(Opcodes.ASM9, visitor);
            this.caller = caller;
            this.name = name;
        }

        @Override
        public void visitInsn(int opcode) {
            if (opcode == Opcodes.IRETURN || opcode == Opcodes.ARETURN) {
                super.visitInsn(Opcodes.DUP);
                if (opcode == Opcodes.IRETURN) {
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;",
                            false);
                }
                super.visitVarInsn(Opcodes.ALOAD, caller);
                super.visitVarInsn(Opcodes.ALOAD, name);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOLDER, LOADED,
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", false);
            }
            super.visitInsn(opcode);
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            super.visitMaxs(maxStack + 4, maxLocals);
        }
    }

    /**
     * Before each normal return, {@code granted(result, slot, slot, slot)} with the value about to be
     * returned, boxed when it is a {@code boolean}, and null for a slot not given. A denial throws or
     * returns {@code false}, and is no grant.
     */
    private static final class GrantCall extends MethodVisitor {
        private final String[] slots;

        GrantCall(MethodVisitor visitor, String[] slots) {
            super(Opcodes.ASM9, visitor);
            this.slots = slots;
        }

        @Override
        public void visitInsn(int opcode) {
            if (opcode == Opcodes.IRETURN || opcode == Opcodes.ARETURN) {
                super.visitInsn(Opcodes.DUP);
                if (opcode == Opcodes.IRETURN) {
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;",
                            false);
                }
                for (int i = 0; i < 3; i++) {
                    if (i < slots.length) {
                        super.visitVarInsn(Opcodes.ALOAD, Integer.parseInt(slots[i]));
                    } else {
                        super.visitInsn(Opcodes.ACONST_NULL);
                    }
                }
                super.visitMethodInsn(Opcodes.INVOKESTATIC, HOLDER, GRANTED,
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", false);
            }
            super.visitInsn(opcode);
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            super.visitMaxs(maxStack + 5, maxLocals);
        }
    }
}
