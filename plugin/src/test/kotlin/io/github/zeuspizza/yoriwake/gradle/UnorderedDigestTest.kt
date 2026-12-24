package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * The unordered digest: equal across builds that only move synthetic methods with a name of their
 * own, different across every other difference the class digest sees.
 */
class UnorderedDigestTest {

    /** One method of a test class: [returns] is what it returns, [branch] gives its body a label. */
    private data class M(
        val name: String,
        val synthetic: Boolean = false,
        val returns: Int = 1,
        val branch: Boolean = false,
        val descriptor: String = "()I",
    )

    private fun klass(methods: List<M>, fields: List<String> = emptyList()): ByteArray {
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "com/acme/Aspect", null, "java/lang/Object", null)
        for (field in fields) writer.visitField(Opcodes.ACC_PUBLIC, field, "I", null, null).visitEnd()
        for (m in methods) {
            val access = Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or (if (m.synthetic) Opcodes.ACC_SYNTHETIC else 0)
            val code = writer.visitMethod(access, m.name, m.descriptor, null, null)
            code.visitCode()
            if (m.branch) {
                val skip = Label()
                code.visitInsn(Opcodes.ICONST_0)
                code.visitJumpInsn(Opcodes.IFEQ, skip)
                code.visitLabel(skip)
            }
            code.visitLdcInsn(m.returns)
            code.visitInsn(Opcodes.IRETURN)
            code.visitMaxs(0, 0)
            code.visitEnd()
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    private fun unordered(bytes: ByteArray) = Recordability.unorderedDigest(bytes).value!!
    private fun ordered(bytes: ByteArray) = Recordability.classDigest(bytes).value!!

    private val perform = M("ajc\$inlineAccessMethod\$perform", synthetic = true, returns = 2)
    private val shouldSkip = M("ajc\$inlineAccessFieldGet\$shouldSkip", synthetic = true, returns = 3)
    private val count = M("count")

    @Test
    fun `two synthetic methods swapped digest alike, which the class digest does not`() {
        val built = klass(listOf(count, perform, shouldSkip))
        val rebuilt = klass(listOf(count, shouldSkip, perform))

        assertNotEquals(ordered(built), ordered(rebuilt))
        assertEquals(unordered(built), unordered(rebuilt))
    }

    @Test
    fun `labels are numbered per method, so moving a method with labels renumbers nothing`() {
        val first = perform.copy(branch = true)
        val second = shouldSkip.copy(branch = true)
        val between = count.copy(branch = true)

        assertEquals(
            unordered(klass(listOf(first, between, second))),
            unordered(klass(listOf(second, between, first))),
        )
    }

    @Test
    fun `two methods a person wrote, swapped, still differ`() {
        assertNotEquals(
            unordered(klass(listOf(count, M("total", returns = 4), perform))),
            unordered(klass(listOf(M("total", returns = 4), count, perform))),
        )
    }

    @Test
    fun `a synthetic method that shares its name keeps its place`() {
        // Reflection's order is not specified, so a same-named method keeps its place out of caution.
        val bridge = M("count", synthetic = true, descriptor = "()Ljava/lang/Object;", returns = 5)

        assertNotEquals(
            unordered(klass(listOf(count, bridge, perform))),
            unordered(klass(listOf(bridge, count, perform))),
        )
    }

    @Test
    fun `a change inside a synthetic method, or one more of them, differs`() {
        val built = unordered(klass(listOf(count, perform, shouldSkip)))

        assertNotEquals(built, unordered(klass(listOf(count, perform, shouldSkip.copy(returns = 9)))))
        assertNotEquals(built, unordered(klass(listOf(count, perform, shouldSkip.copy(synthetic = false)))))
        assertNotEquals(built, unordered(klass(listOf(count, perform))))
        assertNotEquals(built, unordered(klass(listOf(count, perform, shouldSkip, M("lambda\$0", synthetic = true)))))
    }

    @Test
    fun `fields swapped differ`() {
        assertNotEquals(
            unordered(klass(listOf(count), fields = listOf("a", "b"))),
            unordered(klass(listOf(count), fields = listOf("b", "a"))),
        )
    }
}
