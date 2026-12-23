package io.github.zeuspizza.yoriwake.agent.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.AccessibleObject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * On this JDK, every hook on a file's attributes and on a grant into the JDK is found, and the one hooked
 * method decides every {@code setAccessible}.
 */
class JdkGrantScanTest {

    @Test
    @DisplayName("every hooked attribute query and grant is declared here")
    void declared() throws Exception {
        List<String> missing = new ArrayList<>();
        List<String[]> hooks = new ArrayList<>(Arrays.asList(ReadHooks.ATTRIBUTES));
        hooks.addAll(Arrays.asList(ReadHooks.GRANTS));
        for (String[] hook : hooks) {
            Class<?> owner = Class.forName(hook[0].replace('/', '.'));
            if (Arrays.stream(owner.getDeclaredMethods())
                    .noneMatch(m -> m.getName().equals(hook[1]) && Type.getMethodDescriptor(m).equals(hook[2]))) {
                missing.add(String.join(" ", hook));
            }
        }
        assertEquals(List.of(), missing);
    }

    @Test
    @DisplayName("a member is made accessible only once the hooked check said so")
    void oneCheck() throws Exception {
        Set<String> deciding = new TreeSet<>();
        Set<String> asking = new TreeSet<>();
        try (java.io.InputStream in = AccessibleObject.class.getResourceAsStream("AccessibleObject.class")) {
            new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String called, String calledDescriptor, boolean itf) {
                            if (called.equals("isSubclassOf")) {
                                deciding.add(name + descriptor);
                            }
                            if (called.equals("checkCanSetAccessible") && calledDescriptor.endsWith("Z)Z")) {
                                asking.add(name);
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG);
        }
        assertEquals(Set.of("checkCanSetAccessible(Ljava/lang/Class;Ljava/lang/Class;Z)Z"), deciding);
        assertTrue(asking.containsAll(Set.of("checkCanSetAccessible", "trySetAccessible")), asking.toString());
    }
}
