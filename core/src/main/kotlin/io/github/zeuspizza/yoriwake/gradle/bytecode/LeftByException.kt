package io.github.zeuspizza.yoriwake.gradle.bytecode

import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.LookupSwitchInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.MultiANewArrayInsnNode
import org.objectweb.asm.tree.TableSwitchInsnNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * The lines JaCoCo reports as not run that a test may have run all the same. JaCoCo notes code as run
 * where control leaves a block at its end. A line whose call throws is left before that, and reads as
 * a line nothing reached. So a line counts as unexecuted only where control cannot have come to it,
 * or where nothing on the way to the next note could throw.
 */
internal object LeftByException {

    /** Of each method, by name and descriptor, the lines nothing can be said of; [ran] holds those JaCoCo saw run. */
    fun lines(bytes: ByteArray, ran: Set<Int>): Map<String, Set<Int>> {
        val node = ClassNode()
        ClassReader(bytes).accept(node, ClassReader.SKIP_FRAMES)
        return node.methods.associate { it.name + it.desc to Method(node.name, it, ran).lines() }
    }

    private class Method(val owner: String, method: MethodNode, private val ran: Set<Int>) {
        val isStatic = method.access and Opcodes.ACC_STATIC != 0
        private val nodes = method.instructions.toArray()
        private val code = nodes.filter { it.opcode >= 0 }
        private val at = code.withIndex().associate { (index, node) -> node to index }
        private val lineOf = IntArray(code.size) { -1 }

        private val target = HashSet<LabelNode>()
        private val successor = HashSet<LabelNode>()
        private val severalWays = HashSet<LabelNode>()
        private val startsCall = HashSet<LabelNode>()
        private val handlers = method.tryCatchBlocks.mapNotNull { codeAfter(it.handler) }

        /** Where control goes from each instruction, without the ways on which JaCoCo notes that it ran. */
        private val unseen = Array(code.size) { mutableListOf<Int>() }
        private val every = Array(code.size) { mutableListOf<Int>() }

        init {
            method.tryCatchBlocks.forEach { jumpedTo(it.start); jumpedTo(it.handler) }
            labels()
            ways()
        }

        fun lines(): Set<Int> {
            fun missed(index: Int) = lineOf[index] !in ran
            val reached = LinkedHashSet<Int>()
            val open = ArrayDeque<Int>()
            fun reach(index: Int) { if (missed(index) && reached.add(index)) open += index }
            if (code.isNotEmpty()) reach(0)
            handlers.forEach(::reach)
            code.indices.filterNot(::missed).forEach { every[it].forEach(::reach) }
            while (open.isNotEmpty()) unseen[open.removeFirst()].forEach(::reach)
            val from = HashMap<Int, MutableList<Int>>()
            reached.forEach { index -> unseen[index].filter { it in reached }.forEach { from.getOrPut(it) { mutableListOf() } += index } }
            val left = LinkedHashSet<Int>()
            open += reached.filter { mayThrow(code[it]) }
            while (open.isNotEmpty()) open.removeFirst().let { if (left.add(it)) open += from[it].orEmpty() }
            return left.mapTo(sortedSetOf()) { lineOf[it] }.apply { remove(-1) }
        }

        /** As JaCoCo's own analysis of a method marks its labels. */
        private fun labels() {
            var first = true
            var falls = false
            var line = -1
            var lineStart: LabelNode? = null
            for (node in nodes) {
                when (node) {
                    is LabelNode -> {
                        if (first) jumpedTo(node)
                        if (falls) {
                            successor += node
                            if (node in target) severalWays += node
                        }
                    }
                    is LineNumberNode -> { line = node.line; lineStart = node.start }
                    else -> if (node.opcode >= 0) {
                        first = false
                        lineOf[at.getValue(node)] = line
                        targets(node).distinct().forEach(::jumpedTo)
                        if (node is MethodInsnNode || node is InvokeDynamicInsnNode) lineStart?.let { startsCall += it }
                        falls = fallsThrough(node)
                    }
                }
            }
        }

        private fun jumpedTo(label: LabelNode) {
            if (label in target || label in successor) severalWays += label else target += label
        }

        private fun ways() {
            for ((index, node) in code.withIndex()) {
                if (fallsThrough(node) && index + 1 < code.size) {
                    val passed = generateSequence(node.next) { it.next }.takeWhile { it !== code[index + 1] }.filterIsInstance<LabelNode>()
                    way(index, index + 1, passed.any { it in successor && (it in severalWays || it in startsCall) })
                }
                for (label in targets(node)) codeAfter(label)?.let { way(index, it, label in severalWays) }
            }
        }

        private fun way(from: Int, to: Int, noted: Boolean) {
            every[from] += to
            if (!noted) unseen[from] += to
        }

        private fun codeAfter(label: LabelNode): Int? = generateSequence<AbstractInsnNode>(label) { it.next }.firstOrNull { it.opcode >= 0 }?.let(at::get)

        private fun targets(node: AbstractInsnNode): List<LabelNode> = when (node) {
            is JumpInsnNode -> listOf(node.label)
            is TableSwitchInsnNode -> node.labels + node.dflt
            is LookupSwitchInsnNode -> node.labels + node.dflt
            else -> emptyList()
        }

        private fun fallsThrough(node: AbstractInsnNode) = when (node.opcode) {
            Opcodes.GOTO, Opcodes.ATHROW, Opcodes.TABLESWITCH, Opcodes.LOOKUPSWITCH, in Opcodes.IRETURN..Opcodes.RETURN -> false
            else -> true
        }
    }

    /**
     * Whether an exception can leave [node]. Not `throw` itself, which JaCoCo notes before it runs. What
     * is left out can throw only for want of memory or stack.
     */
    private fun Method.mayThrow(node: AbstractInsnNode): Boolean = when (node) {
        is MethodInsnNode -> !isHarmless(node)
        is InvokeDynamicInsnNode -> when (node.bsm.owner) {
            "java/lang/invoke/LambdaMetafactory" -> false
            // It asks each object for its text, which runs that object's code.
            "java/lang/invoke/StringConcatFactory" -> Type.getArgumentTypes(node.desc).any(::runsCodeAsText)
            else -> true
        }
        is FieldInsnNode -> when (node.opcode) {
            Opcodes.GETFIELD -> !isThis(node.previous)
            Opcodes.PUTFIELD -> !(isPush(node.previous) && isThis(node.previous?.previous))
            // The first use of a class runs its initializer, which can fail; one of the JDK's does not.
            else -> node.owner != owner && !node.owner.startsWith("java/")
        }
        is TypeInsnNode -> when (node.opcode) {
            Opcodes.INSTANCEOF -> false
            Opcodes.NEW -> node.desc != owner && !node.desc.startsWith("java/")
            else -> true
        }
        is MultiANewArrayInsnNode -> true
        else -> when (node.opcode) {
            Opcodes.IDIV, Opcodes.LDIV, Opcodes.IREM, Opcodes.LREM, Opcodes.ARRAYLENGTH, Opcodes.NEWARRAY, Opcodes.MONITORENTER,
            in Opcodes.IALOAD..Opcodes.SALOAD, in Opcodes.IASTORE..Opcodes.SASTORE,
            -> true
            else -> false
        }
    }

    private fun Method.isThis(node: AbstractInsnNode?) = !isStatic && node is VarInsnNode && node.opcode == Opcodes.ALOAD && node.`var` == 0

    private fun isPush(node: AbstractInsnNode?) = node != null && (node.opcode in Opcodes.ACONST_NULL..Opcodes.LDC || node.opcode in Opcodes.ILOAD..Opcodes.ALOAD)

    /** What a compiler adds around the code that was written: building a text or one of the JDK's exceptions, boxing. */
    private fun isHarmless(call: MethodInsnNode): Boolean = when {
        call.owner == "java/lang/StringBuilder" -> when (call.name) {
            "<init>" -> call.desc == "()V"
            "append" -> Type.getArgumentTypes(call.desc).let { it.size == 1 && !runsCodeAsText(it.single()) }
            else -> call.name == "toString"
        }
        call.name == "<init>" -> call.owner == "java/lang/Object" ||
            call.owner.startsWith("java/") && (call.owner.endsWith("Exception") || call.owner.endsWith("Error"))
        else -> call.name == "valueOf" && call.owner in BOXES && !call.desc.startsWith("(L")
    }

    private fun runsCodeAsText(type: Type) = type.sort >= Type.ARRAY && type.internalName != "java/lang/String" && type.internalName !in BOXES

    private val BOXES = listOf("Boolean", "Byte", "Character", "Short", "Integer", "Long", "Float", "Double").mapTo(HashSet()) { "java/lang/$it" }
}
