package io.github.zeuspizza.yoriwake.agent.capture;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;

/**
 * Whether code that is not the JDK's was let into the JDK's class- or library-loading internals, where it
 * reaches a class by a call no hook sees: a member the JDK opened to it, a private lookup, or a class of
 * its own defined into the JDK. What is granted counts, not what is then done with it.
 */
final class JdkInternals {

    private static final String LOADER_PACKAGE = "jdk.internal.loader";

    /**
     * {@code ClassLoader}'s members that reach no class unseen: a definition is shown to the load
     * observer, {@code findLoadedClass} is hooked itself, and the others hand out no class.
     */
    private static final Set<String> SEEN = new HashSet<>(Arrays.asList("defineClass", "findLoadedClass", "resolveClass",
            "getClassLoadingLock", "getPackage", "getPackages", "getDefinedPackage", "getDefinedPackages", "definePackage",
            // Granted to any subclass without an open, as Mockito's own loader asks.
            "registerAsParallelCapable"));

    private JdkInternals() {}

    /**
     * What {@code granted} lets its caller into, or null when that is none of the internals or the caller
     * is the JDK or the agent. {@code {member, caller, declaring class}} for a member made accessible,
     * {@code {class, lookup, null}} for a private lookup, {@code {lookup, bytes, null}} for a class it defined.
     * An array, since the call injected into the JDK can name no class of the agent.
     */
    static String granted(Object[] granted) {
        if (granted[0] instanceof MethodHandles.Lookup) {
            // Beside a class of the JDK it is in that class's package, or takes the name of another of them.
            boolean[] throughAProxy = {false};
            Class<?> caller = TouchRecorder.callerOfHooked(throughAProxy);
            // Whoever called a proxy did not ask for the definition; whoever made it did.
            return JdkCode.isJdk(((MethodHandles.Lookup) granted[0]).lookupClass()) && (throughAProxy[0] || foreign(caller))
                    ? joining(TouchRecorder.nameIn(granted[1])) : null;
        }
        if (granted[0] instanceof Class) {
            Class<?> target = (Class<?>) granted[0];
            // Any class of java.lang shares its package with the loader's own members.
            if (target.getClassLoader() != null || !loads(target) && !"java.lang".equals(target.getPackageName())) {
                return null;
            }
            return foreign(((MethodHandles.Lookup) granted[1]).lookupClass()) ? "a private lookup in " + target.getName() : null;
        }
        Class<?> declaring = (Class<?>) granted[2];
        if (declaring.getClassLoader() != null || !loads(declaring) && declaring != MethodHandles.Lookup.class) {
            return null;
        }
        Member member = (Member) (AccessibleObject) granted[0];
        String name = member.getName();
        if (declaring == MethodHandles.Lookup.class
                // The lookup that may do anything. A constructor yields one no stronger than privateLookupIn's.
                ? !(member instanceof Field) || !"IMPL_LOOKUP".equals(name)
                // Public in an exported package, it needs no grant and its effect is hooked where it has one.
                : declaring.getPackageName().equals("java.lang") && Modifier.isPublic(member.getModifiers())
                        || declaring == ClassLoader.class && SEEN.contains(name)) {
            return null;
        }
        return foreign((Class<?>) granted[1]) ? declaring.getName() + "." + name : null;
    }

    /** Whether a class of the boot loader is one whose own members find classes or load libraries. */
    private static boolean loads(Class<?> type) {
        return type == ClassLoader.class || type == Class.class || type == Runtime.class || type == System.class
                || LOADER_PACKAGE.equals(type.getPackageName());
    }

    /**
     * Whether what {@code caller} is let into is a test's doing: not the JDK's own code, this agent's or
     * JaCoCo's, which defines the one class its probes report to and is attached to every recording. Native
     * code calling has no class, and is foreign.
     */
    private static boolean foreign(Class<?> caller) {
        return caller == null || !caller.getName().startsWith(TouchRecorder.AGENT_OWN_PACKAGE)
                && !caller.getName().startsWith("org.jacoco.agent.rt.internal_") && !JdkCode.isJdk(caller);
    }

    /**
     * The class {@code name}, about to be defined by the platform loader, when code that is not the JDK's
     * defines it into a package of the JDK; else null. Asked from the transformer, which must not walk the
     * stack for a class of the boot loader: the JDK's stack walker loads some of those as it walks.
     */
    static String definedByPlatform(String name) {
        boolean[] throughAProxy = {false};
        Class<?> definer = StackWalker.getInstance(EnumSet.of(StackWalker.Option.RETAIN_CLASS_REFERENCE,
                StackWalker.Option.SHOW_HIDDEN_FRAMES)).walk(frames -> frames
                .filter(frame -> {
                    throughAProxy[0] |= JdkCode.isProxy(frame.getDeclaringClass());
                    return !handsOn(frame.getClassName()) && !TouchRecorder.passesOver(frame.getDeclaringClass());
                })
                .findFirst().<Class<?>>map(StackWalker.StackFrame::getDeclaringClass).orElse(null));
        int end = name.lastIndexOf('/');
        String inPackage = end < 0 ? "" : name.substring(0, end).replace('/', '.');
        return (throughAProxy[0] || foreign(definer)) && ModuleLayer.boot().modules().stream()
                .anyMatch(module -> JdkCode.imageModule(module.getName()) && module.getPackages().contains(inPackage))
                ? joining(name) : null;
    }

    private static String joining(String name) {
        return "a class defined into the JDK, " + name.replace('/', '.');
    }

    /** The steps between a call that defines a class and the transformer: the agent's, instrumentation's and the loader's. */
    private static boolean handsOn(String owner) {
        return owner.startsWith(TouchRecorder.AGENT_OWN_PACKAGE) || owner.startsWith("sun.instrument.")
                || owner.startsWith("java.lang.instrument.") || owner.equals("java.lang.ClassLoader")
                || owner.equals("java.security.SecureClassLoader");
    }
}
