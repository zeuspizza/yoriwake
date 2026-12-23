package io.github.zeuspizza.yoriwake.agent.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Every way this JDK lists a directory or a zip, or looks a resource up by name, is hooked, or written down here with why it need not
 * be. Directories are found by the calls: every method of the image that calls the JDK's own native
 * directory reads. Zips by the public methods of {@code ZipFile} and {@code JarFile}. A JDK that adds
 * one fails this test until it is decided.
 */
class JdkListingScanTest {

    /** The JDK's own ways into the operating system's directory reads, by owner and name. */
    private static final Set<String> NATIVE_READS = new HashSet<>(Arrays.asList(
            "java/io/FileSystem.list",
            "java/io/DefaultFileSystem.list",
            "java/io/UnixFileSystem.list", "java/io/UnixFileSystem.list0",
            "java/io/WinNTFileSystem.list", "java/io/WinNTFileSystem.list0",
            "sun/nio/fs/UnixNativeDispatcher.opendir", "sun/nio/fs/UnixNativeDispatcher.opendir0",
            "sun/nio/fs/UnixNativeDispatcher.fdopendir",
            "sun/nio/fs/WindowsNativeDispatcher.FindFirstFile", "sun/nio/fs/WindowsNativeDispatcher.FindFirstFile0",
            "sun/nio/fs/WindowsNativeDispatcher.FindFirstFile1"));

    /** Why each caller that is not hooked hands no listing to Java code unhooked, by owner and name. */
    private static final Map<String, String> NOT_A_LISTING = new HashMap<>();

    static {
        String inside = "the JDK's own step below a hooked method";
        String oneName = "asks after one path, listing nothing";
        NOT_A_LISTING.put("java/io/UnixFileSystem.list", inside);
        NOT_A_LISTING.put("java/io/WinNTFileSystem.list", inside);
        NOT_A_LISTING.put("sun/nio/fs/UnixNativeDispatcher.opendir", inside);
        NOT_A_LISTING.put("sun/nio/fs/WindowsNativeDispatcher.FindFirstFile", inside);
        NOT_A_LISTING.put("sun/nio/fs/WindowsDirectoryStream.<init>", "built only by the provider's listing, hooked");
        NOT_A_LISTING.put("sun/nio/fs/WindowsLinkSupport.getRealPath", oneName);
        NOT_A_LISTING.put("sun/nio/fs/WindowsFileAttributes.get", oneName);
        String emptyTarget = "a replacing copy or move asks whether its target is empty";
        NOT_A_LISTING.put("sun/nio/fs/UnixCopyFile.ensureEmptyDir", emptyTarget);
        NOT_A_LISTING.put("sun/nio/fs/UnixFileSystem.ensureEmptyDir", emptyTarget);
        NOT_A_LISTING.put("sun/nio/fs/UnixPath.toRealPath", "on macOS, looks up how one name is spelled on disk");
        String oneEntry = "names, reads or describes the zip or one entry of it, listing none";
        for (String method : Arrays.asList("getName", "getComment", "close", "getManifest", "getInputStream",
                "isMultiRelease", "getVersion", "baseVersion", "runtimeVersion", "toString")) {
            NOT_A_LISTING.put("zip." + method, oneEntry);
        }
        NOT_A_LISTING.put("zip.getJarEntry", "reaches getEntry, hooked");
        String asksHooked = "asks a hooked method for the same name";
        String nothing = "finds nothing of its own, and is asked only by hooked methods";
        for (String method : Arrays.asList("resources", "getResourceAsStream")) {
            NOT_A_LISTING.put("java/lang/ClassLoader." + method, asksHooked);
        }
        NOT_A_LISTING.put("java/lang/ClassLoader.findResource(Ljava/lang/String;)Ljava/net/URL;", nothing);
        NOT_A_LISTING.put("java/lang/ClassLoader.findResources", nothing);
        NOT_A_LISTING.put("java/net/URLClassLoader.getResourceAsStream", asksHooked);
        // Asked by ClassLoader.getResource and getResources of the same loader.
        NOT_A_LISTING.put("jdk/internal/loader/BuiltinClassLoader.findResource(Ljava/lang/String;)Ljava/net/URL;", asksHooked);
        NOT_A_LISTING.put("jdk/internal/loader/BuiltinClassLoader.findResources", asksHooked);
        for (String method : Arrays.asList("findResource", "findResources", "getResource", "getResources")) {
            NOT_A_LISTING.put("jdk/internal/loader/Loader." + method, "asks its module readers, or its parent, both hooked");
        }
        String image = "reads the JDK's own modules, which no build adds a class to";
        String jar = "a jar's reader, whose lookups end in ZipFile.getEntry, hooked";
        for (String method : Arrays.asList("find", "open", "read", "implFind", "implOpen")) {
            NOT_A_LISTING.put("jdk/internal/module/SystemModuleFinders$SystemModuleReader." + method, image);
            NOT_A_LISTING.put("jdk/internal/module/ModuleReferences$SafeCloseModuleReader." + method, jar);
            NOT_A_LISTING.put("java/lang/module/ModuleReader." + method, "the default, over open or read");
            NOT_A_LISTING.put("jdk/internal/module/ModulePatcher$PatchedModuleReader." + method,
                    "asks the module's own reader for whatever no patch holds, so for every name that is missing");
            NOT_A_LISTING.put("jdk/internal/loader/BuiltinClassLoader$NullModuleReader." + method, "stands for no module");
            NOT_A_LISTING.put("jdk/internal/loader/Loader$NullModuleReader." + method, "stands for no module");
        }
    }

    @Test
    @DisplayName("every caller of the JDK's native directory reads is hooked or known to list nothing")
    void everyDirectoryListingIsHooked() throws IOException {
        Set<String> hooked = new HashSet<>();
        for (String[] hook : ReadHooks.LISTINGS) {
            hooked.add(hook[0] + "." + hook[1]);
        }
        for (String[] hook : ReadHooks.HANDLE_LISTINGS) {
            hooked.add(hook[0] + "." + hook[1]);
        }
        for (Class<?> k = FileSystems.getDefault().provider().getClass(); k != null; k = k.getSuperclass()) {
            hooked.add(Type.getInternalName(k) + "." + ReadHooks.LIST_PROVIDER[0]);
        }
        Set<String> callers = callers();
        assertFalse(callers.isEmpty(), "the scan found none of the JDK's directory reads: their names changed");
        Set<String> undecided = new TreeSet<>();
        for (String caller : callers) {
            if (!hooked.contains(caller) && !NOT_A_LISTING.containsKey(caller)) {
                undecided.add(caller);
            }
        }
        assertEquals(new TreeSet<String>(), undecided, "hook each, or write down why it lists nothing");
    }

    @Test
    @DisplayName("every public method of a zip that could list it is hooked")
    void everyZipListingIsHooked() {
        Set<String> hooked = new HashSet<>();
        for (String[][] table : Arrays.asList(ReadHooks.LISTINGS, ReadHooks.ENUMERATIONS, ReadHooks.ENTRIES)) {
            for (String[] hook : table) {
                hooked.add(hook[0] + "." + hook[1]);
            }
        }
        List<String> undecided = new ArrayList<>();
        for (Class<?> zip : Arrays.asList(ZipFile.class, JarFile.class)) {
            for (Method method : zip.getDeclaredMethods()) {
                String name = method.getName();
                if (Modifier.isPublic(method.getModifiers()) && !NOT_A_LISTING.containsKey("zip." + name)
                        && !hooked.contains(Type.getInternalName(zip) + "." + name)
                        // An override that only narrows the type and calls the hooked one.
                        && !(zip == JarFile.class && name.equals("getEntry"))) {
                    undecided.add(zip.getSimpleName() + "." + name + Type.getMethodDescriptor(method));
                }
            }
        }
        assertEquals(new ArrayList<String>(), undecided, "hook each, or write down why it lists nothing");
    }

    @Test
    @DisplayName("every resource lookup of a class loader or a module reader is hooked or reaches one that is")
    void everyResourceLookupIsHooked() throws IOException {
        Set<String> hooked = new HashSet<>();
        for (String[] hook : ReadHooks.LISTINGS) {
            hooked.add(hook[0] + "." + hook[1] + hook[2]);
        }
        Set<String> names = new HashSet<>(Arrays.asList("getResource", "getResources", "resources", "getResourceAsStream",
                "findResource", "findResources", "findResourceAsStream"));
        Set<String> readerNames = new HashSet<>(Arrays.asList("find", "open", "read"));
        Map<String, String> parents = new HashMap<>();
        Map<String, List<String>> methods = new HashMap<>();
        Set<String> readers = new HashSet<>(Arrays.asList("java/lang/module/ModuleReader"));
        visitBase(reader -> {
                parents.put(reader.getClassName(), String.valueOf(reader.getSuperName()));
                if (Arrays.asList(reader.getInterfaces()).contains("java/lang/module/ModuleReader")) {
                    readers.add(reader.getClassName());
                }
                reader.accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public MethodVisitor visitMethod(int access, String method, String descriptor, String signature,
                            String[] exceptions) {
                        if ((access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_SYNTHETIC)) == 0
                                && descriptor.startsWith("(Ljava/lang/String;")) {
                            methods.computeIfAbsent(reader.getClassName(), k -> new ArrayList<>()).add(method + descriptor);
                        }
                        return null;
                    }
                }, ClassReader.SKIP_CODE);
        });
        Set<String> undecided = new TreeSet<>();
        for (Map.Entry<String, List<String>> entry : methods.entrySet()) {
            String owner = entry.getKey();
            boolean loader = false;
            boolean reads = false;
            for (String k = owner; k != null; k = parents.get(k)) {
                loader |= "java/lang/ClassLoader".equals(k);
                reads |= readers.contains(k);
            }
            for (String method : entry.getValue()) {
                String name = method.substring(0, method.indexOf('('));
                boolean lookup = loader && names.contains(name) || reads && readerNames.contains(name);
                if (lookup && !hooked.contains(owner + "." + method) && !NOT_A_LISTING.containsKey(owner + "." + name)
                        && !NOT_A_LISTING.containsKey(owner + "." + method)) {
                    undecided.add(owner + "." + method);
                }
            }
        }
        assertFalse(methods.isEmpty(), "the scan read no class");
        assertEquals(new TreeSet<String>(), undecided, "hook each, or write down which hooked method it reaches");
    }

    /** Hands {@code each} every class of {@code java.base}. */
    private static void visitBase(Consumer<ClassReader> each) throws IOException {
        Path root = FileSystems.getFileSystem(URI.create("jrt:/")).getPath("/modules", "java.base");
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path file : (Iterable<Path>) walk.filter(f -> f.toString().endsWith(".class"))::iterator) {
                each.accept(new ClassReader(Files.readAllBytes(file)));
            }
        }
    }

    /** Every method of {@code java.base}, the only module that can call them, with a call to one of {@link #NATIVE_READS}. */
    private static Set<String> callers() throws IOException {
        Set<String> found = new TreeSet<>();
        visitBase(reader -> {
                reader.accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public MethodVisitor visitMethod(int access, String method, String descriptor, String signature,
                            String[] exceptions) {
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override
                            public void visitMethodInsn(int opcode, String target, String name, String type,
                                    boolean isInterface) {
                                if (NATIVE_READS.contains(target + "." + name)) {
                                    found.add(reader.getClassName() + "." + method);
                                }
                            }
                        };
                    }
                }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        });
        return found;
    }
}
