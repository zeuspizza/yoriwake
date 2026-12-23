package io.github.zeuspizza.yoriwake.capturescript;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Locale;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/**
 * One test for each way code is let into the JDK's class-loading internals, and for each call beside them
 * that is not. {@code java.lang}, {@code java.lang.invoke}, {@code java.security} and {@code
 * jdk.internal.loader} are open to it.
 */
final class Internals {

    private Internals() {}

    /** Loaded by the loader below, whose superclass no other code here loads. */
    static final class OfRareSuperclass extends java.util.concurrent.Phaser {}

    static final class Kept implements Serializable {
        private static final long serialVersionUID = 1L;
    }

    static void run() throws Exception {
        PremainScript.listing("native-lookup", () -> forName0().setAccessible(true));
        PremainScript.listing("protected-load", () -> trySet(ClassLoader.class.getDeclaredMethod("loadClass", String.class, boolean.class)));
        PremainScript.listing("array", () -> AccessibleObject.setAccessible(
                new AccessibleObject[] {ClassLoader.class.getDeclaredMethod("findClass", String.class)}, true));
        PremainScript.listing("library", 
                () -> Runtime.class.getDeclaredMethod("loadLibrary0", Class.class, String.class).setAccessible(true));
        PremainScript.listing("loader-package", () -> Class.forName("jdk.internal.loader.BootLoader")
                .getMethod("loadClassOrNull", String.class).setAccessible(true));
        PremainScript.listing("trusted-lookup", () -> MethodHandles.Lookup.class.getDeclaredField("IMPL_LOOKUP").setAccessible(true));
        PremainScript.listing("private-lookup", () -> MethodHandles.privateLookupIn(ClassLoader.class, MethodHandles.lookup()));
        PremainScript.listing("package-lookup", () -> MethodHandles.privateLookupIn(Object.class, MethodHandles.lookup()));
        MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(Object.class, MethodHandles.lookup());
        PremainScript.listing("defined-by-lookup", () -> lookup.defineClass(empty("java/lang/YoriwakeByLookup")));
        MethodHandle bound = MethodHandles.publicLookup().bind(lookup, "defineClass", MethodType.methodType(Class.class, byte[].class));
        @SuppressWarnings("unchecked")
        java.util.function.Function<byte[], Object> proxied =
                java.lang.invoke.MethodHandleProxies.asInterfaceInstance(java.util.function.Function.class, bound);
        PremainScript.listing("defined-by-proxy", () -> java.util.Optional.of(empty("java/lang/YoriwakeByProxy")).map(proxied));
        MethodHandle define = lookup.findVirtual(ClassLoader.class, "defineClass",
                MethodType.methodType(Class.class, String.class, byte[].class, int.class, int.class));
        byte[] byLoader = empty("jdk/internal/util/YoriwakeByLoader");
        PremainScript.listing("defined-by-platform", () -> {
            try {
                define.invokeWithArguments(ClassLoader.getPlatformClassLoader(), null, byLoader, 0, byLoader.length);
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        });
        byte[] byBoth = empty("jdk/internal/util/YoriwakeByBoth");
        @SuppressWarnings("unchecked")
        java.util.function.Function<byte[], Object> platform = java.lang.invoke.MethodHandleProxies.asInterfaceInstance(
                java.util.function.Function.class, MethodHandles.insertArguments(MethodHandles.insertArguments(define, 3, 0, byBoth.length)
                        .bindTo(ClassLoader.getPlatformClassLoader()), 0, (String) null));
        PremainScript.listing("defined-by-platform-proxy", () -> java.util.Optional.of(byBoth).map(platform));
        MethodHandle secure = MethodHandles.privateLookupIn(java.security.SecureClassLoader.class, MethodHandles.lookup()).findVirtual(
                java.security.SecureClassLoader.class, "defineClass", MethodType.methodType(Class.class, String.class, byte[].class,
                        int.class, int.class, java.security.CodeSource.class));
        byte[] bySecure = empty("jdk/internal/util/YoriwakeBySecure");
        PremainScript.listing("defined-by-secure", () -> {
            try {
                secure.invokeWithArguments(ClassLoader.getPlatformClassLoader(), null, bySecure, 0, bySecure.length, null);
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        });

        PremainScript.listing("none-define", () -> ClassLoader.class.getDeclaredMethod(
                "defineClass", String.class, byte[].class, int.class, int.class).setAccessible(true));
        PremainScript.listing("none-parallel", () -> ClassLoader.class.getDeclaredMethod("registerAsParallelCapable").setAccessible(true));
        PremainScript.listing("none-public", () -> Class.class.getMethod("getName").setAccessible(true));
        PremainScript.listing("none-other", () -> String.class.getDeclaredField("value").setAccessible(true));
        PremainScript.listing("none-off", () -> forName0().setAccessible(false));
        PremainScript.listing("none-denied", () -> trySet(Class.forName("sun.nio.ch.Net").getDeclaredMethod("checkAddress", java.net.SocketAddress.class)));
        PremainScript.listing("none-own-lookup", () -> MethodHandles.privateLookupIn(Kept.class, MethodHandles.lookup()));
        PremainScript.listing("none-lazy", () -> new java.util.concurrent.Exchanger<String>());
        PremainScript.listing("none-platform", () -> new java.sql.Timestamp(0L).toString());
        PremainScript.listing("none-locale", () -> String.format(Locale.GERMANY, "%tA %,d", new java.util.Date(0L), 12345));
        PremainScript.listing("none-proxy", () -> ((Runnable) Proxy.newProxyInstance(Internals.class.getClassLoader(),
                new Class<?>[] {Runnable.class}, (proxy, method, args) -> null)).run());
        PremainScript.listing("none-serial", Internals::deserialize);
        PremainScript.listing("none-reflection", Internals::reflect);
        PremainScript.listing("none-species", Internals::bind);
        PremainScript.listing("none-superclass", () -> new Defining().define(
                "io.github.zeuspizza.yoriwake.capturescript.Internals$OfRareSuperclass"));
    }

    private static Method forName0() throws NoSuchMethodException {
        for (Method method : Class.class.getDeclaredMethods()) {
            if (method.getName().equals("forName0")) {
                return method;
            }
        }
        throw new NoSuchMethodException("forName0");
    }

    /** Java 11's {@code trySetAccessible}, which answers a denial instead of throwing it. */
    private static void trySet(AccessibleObject member) {
        System.out.println(member + (member.trySetAccessible() ? " granted" : " denied"));
    }

    /** The JDK builds the constructor it calls here. */
    private static void deserialize() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(new Kept());
        }
        try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
            in.readObject();
        }
    }

    /** Often enough that a JDK which generates accessors for reflection does. */
    private static void reflect() throws Exception {
        Method method = String.class.getMethod("length");
        for (int i = 0; i < 40; i++) {
            method.invoke("");
        }
    }

    /** A shape of bound method handle the JDK ships no class for. */
    private static void bind() throws Exception {
        MethodHandle handle = MethodHandles.lookup().findStatic(Internals.class, "many",
                MethodType.methodType(void.class, long.class, double.class, float.class, int.class, long.class, double.class, float.class));
        MethodHandles.insertArguments(handle, 0, 1L, 2D, 3F, 4, 5L, 6D, 7F);
    }

    static void many(long a, double b, float c, int d, long e, double f, float g) {}

    /** A loader of the project's own, straight on {@code ClassLoader}. */
    private static final class Defining extends ClassLoader {
        void define(String name) throws IOException {
            byte[] bytes;
            try (java.io.InputStream in = Internals.class.getResourceAsStream(name.substring(name.lastIndexOf('.') + 1) + ".class")) {
                bytes = in.readAllBytes();
            }
            defineClass(name, bytes, 0, bytes.length);
        }
    }

    private static byte[] empty(String name) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
        writer.visitEnd();
        return writer.toByteArray();
    }
}
