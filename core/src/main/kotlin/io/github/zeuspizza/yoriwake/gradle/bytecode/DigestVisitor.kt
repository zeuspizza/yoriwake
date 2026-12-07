package io.github.zeuspizza.yoriwake.gradle.bytecode

import java.security.MessageDigest
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.Attribute
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ConstantDynamic
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.Handle
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.RecordComponentVisitor
import org.objectweb.asm.TypePath
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LookupSwitchInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TableSwitchInsnNode

/**
 * Feeds one class file into a [MessageDigest], visit by visit. Constructed only by `Recordability`'s
 * digests, which document what belongs in each, and by itself for each method of the unordered one.
 *
 * Every callback the reader emits is fed or explicitly suppressed with a reason: one not
 * overridden contributes nothing, silently, and two different classes digest the same.
 * `visitFrame` is absent because the reader is given `SKIP_FRAMES`.
 *
 * Labels are fed by first-seen order, never by identity, whose `toString` names a heap address.
 *
 * With [lines], the line digest: the class digest's content plus every local variable, minus the
 * SMAP, Kotlin's copy of it, `DebugMetadata`'s line elements, and every label no instruction,
 * handler or local variable range refers to. An attribute ASM does not know refuses the class.
 *
 * With [mask], the masked class digest (`Recordability.maskedDigest`): every field's
 * `ConstantValue`, and each `ldc` of a value [mask] names, feed a placeholder instead of the value;
 * a String constant a declared value was folded into feeds its pieces, the value named by its field.
 *
 * With [unordered], the unordered class digest (`Recordability.unorderedDigest`): the class digest's
 * content, each method digested alone with its own label numbering, and every synthetic method no
 * other method of the class shares a name with fed after the others, in digest order instead of
 * its place in the class file.
 */
internal class DigestVisitor(
    private val sink: MessageDigest,
    /** Whether this is the line digest. */
    private val lines: Boolean = false,
    private val mask: Recordability.ConstantMask? = null,
    private val unordered: Boolean = false,
) : ClassVisitor(Opcodes.ASM9) {

    init {
        require(!unordered || (!lines && mask == null)) { "the unordered digest is the class digest's only" }
    }

    /** With [unordered], each method in class-file order: its name, whether synthetic, its own digest's sink. */
    private val methods = mutableListOf<Triple<String?, Boolean, MessageDigest>>()

    private val labels = HashMap<Label, Int>()

    /**
     * One record: every part length-prefixed, then a record separator. No separator character is
     * safe, since a String constant can contain any of them.
     */
    private fun feed(vararg parts: Any?) {
        for (part in parts) {
            val bytes = describe(part).toByteArray(Charsets.UTF_8)
            // One reused buffer, because this runs per instruction. Safe: `MessageDigest` reads it
            // synchronously, and one visitor digests one class on one thread.
            length[0] = (bytes.size ushr 24).toByte()
            length[1] = (bytes.size ushr 16).toByte()
            length[2] = (bytes.size ushr 8).toByte()
            length[3] = bytes.size.toByte()
            sink.update(length)
            sink.update(bytes)
        }
        sink.update(RECORD)
    }

    /** See [feed]. Not shared between instances: one visitor digests one class. */
    private val length = ByteArray(4)

    /** The order this label was first mentioned in, assigned on first sight. */
    private fun id(label: Label?): String =
        if (label == null) "null" else "L" + labels.getOrPut(label) { labels.size }

    private fun ids(labels: Array<out Label>?): String =
        labels?.joinToString(",") { id(it) } ?: "null"

    private fun describe(value: Any?): String = when (value) {
        null -> "null"
        // The type is part of the description: boxed `int 1`, `long 1` and "1" otherwise render
        // alike, and a change of declared type recompiles every consumer.
        is Array<*> -> value.joinToString(",") { describe(it) }
        // An annotation's array of primitives arrives as one primitive array, whose own `toString`
        // names its address, not its elements. `IntArray` stays without a type prefix: every Kotlin
        // class carries one in `@Metadata`, so a prefix would move every recorded digest.
        is IntArray -> value.joinToString(",")
        is BooleanArray -> value.joinToString(",", "Z[", "]")
        is ByteArray -> value.joinToString(",", "B[", "]")
        is CharArray -> value.joinToString(",", "C[", "]") { it.code.toString() }
        is ShortArray -> value.joinToString(",", "S[", "]")
        is LongArray -> value.joinToString(",", "J[", "]")
        is FloatArray -> value.joinToString(",", "F[", "]")
        is DoubleArray -> value.joinToString(",", "D[", "]")
        is Handle -> "H(${value.tag},${value.owner},${value.name},${value.desc},${value.isInterface})"
        is ConstantDynamic -> "CD(${value.name},${value.descriptor}," +
            "${describe(value.bootstrapMethod)}," +
            (0 until value.bootstrapMethodArgumentCount)
                .joinToString(",") { describe(value.getBootstrapMethodArgument(it)) } + ")"
        is TypePath -> value.toString()
        else -> "${value.javaClass.name}:$value"
    }

    override fun visit(
        version: Int,
        access: Int,
        name: String,
        signature: String?,
        superName: String?,
        interfaces: Array<out String>?,
    ) = feed("class", version, access, name, signature, superName, interfaces)

    /**
     * `debug` is the SMAP, the only place a copied Kotlin `inline` body shows up, which is why the
     * reader does not set `SKIP_DEBUG`.
     */
    override fun visitSource(source: String?, debug: String?) =
        if (!lines) feed("source", source, debug) else feed("source", source)

    override fun visitOuterClass(owner: String?, name: String?, descriptor: String?) =
        feed("outer", owner, name, descriptor)

    override fun visitNestHost(nestHost: String?) = feed("nesthost", nestHost)

    override fun visitNestMember(nestMember: String?) = feed("nestmember", nestMember)

    override fun visitPermittedSubclass(permittedSubclass: String?) =
        feed("permits", permittedSubclass)

    override fun visitInnerClass(name: String?, outerName: String?, innerName: String?, access: Int) =
        feed("inner", name, outerName, innerName, access)

    override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor? {
        // Kotlin's copy of the SMAP, which the line digest leaves out with the SMAP itself.
        if (lines && descriptor == KOTLIN_SOURCE_DEBUG) return null
        feed("annotation", descriptor, visible)
        return if (lines && descriptor == DEBUG_METADATA) Values(LINE_ELEMENTS) else Values()
    }

    override fun visitTypeAnnotation(
        typeRef: Int,
        typePath: TypePath?,
        descriptor: String?,
        visible: Boolean,
    ): AnnotationVisitor {
        feed("typeannotation", typeRef, typePath, descriptor, visible)
        return Values()
    }

    /** An unknown attribute, by name only: ASM does not expose its content to a visitor. */
    override fun visitAttribute(attribute: Attribute?) = unknown("attribute", attribute)

    /**
     * An attribute's name is all the class digest can see of it. The line digest says a class
     * matches, which a content it cannot see could make untrue, so it refuses instead.
     */
    private fun unknown(where: String, attribute: Attribute?) {
        if (lines) throw UnknownAttribute(attribute?.type)
        feed(where, attribute?.type)
    }

    override fun visitRecordComponent(
        name: String?,
        descriptor: String?,
        signature: String?,
    ): RecordComponentVisitor {
        feed("record", name, descriptor, signature)
        return Component()
    }

    override fun visitField(
        access: Int,
        name: String?,
        descriptor: String?,
        signature: String?,
        value: Any?,
    ): FieldVisitor {
        feed("field", access, name, descriptor, signature, if (mask != null && value != null) Masked("constant") else value)
        return Field()
    }

    override fun visitMethod(
        access: Int,
        name: String?,
        descriptor: String?,
        signature: String?,
        exceptions: Array<out String>?,
    ): MethodVisitor {
        if (unordered) {
            val own = MessageDigest.getInstance(sink.algorithm)
            methods += Triple(name, access and Opcodes.ACC_SYNTHETIC != 0, own)
            return DigestVisitor(own).visitMethod(access, name, descriptor, signature, exceptions)
        }
        feed("method", access, name, descriptor, signature, exceptions)
        if (!lines) return Code(null)
        // Buffered, so which labels anything but a line entry refers to is known before any is fed.
        return object : MethodNode(Opcodes.ASM9, access, name, descriptor, signature, exceptions) {
            override fun visitEnd() {
                val referenced = HashSet<Label>()
                fun mark(node: LabelNode?) { node?.let { referenced += it.label } }
                for (instruction in instructions) {
                    when (instruction) {
                        is JumpInsnNode -> mark(instruction.label)
                        is TableSwitchInsnNode -> { mark(instruction.dflt); instruction.labels.forEach(::mark) }
                        is LookupSwitchInsnNode -> { mark(instruction.dflt); instruction.labels.forEach(::mark) }
                    }
                }
                tryCatchBlocks.orEmpty().forEach { mark(it.start); mark(it.end); mark(it.handler) }
                localVariables.orEmpty().forEach { mark(it.start); mark(it.end) }
                (visibleLocalVariableAnnotations.orEmpty() + invisibleLocalVariableAnnotations.orEmpty()).forEach { annotation ->
                    annotation.start.forEach(::mark)
                    annotation.end.forEach(::mark)
                }
                accept(Code(referenced))
            }
        }
    }

    /**
     * Methods are the last members a reader visits, so feeding them here keeps every other record
     * where the class digest has it. A synthetic method that shares its name keeps its place:
     * HotSpot returns same-named methods to reflection in class-file order, and methods with
     * distinct names in the order it first met each name, which the constant pool decides.
     */
    override fun visitEnd() {
        if (!unordered) return
        val named = methods.groupingBy { it.first }.eachCount()
        val moved = mutableListOf<String>()
        for ((name, synthetic, own) in methods) {
            val digest = own.digest().joinToString("") { "%02x".format(it) }
            if (synthetic && named[name] == 1) moved += digest else feed("method", digest)
        }
        moved.sorted().forEach { feed("synthetic", it) }
    }

    /** A `module-info` header only; the descriptor declares no code a test outcome depends on. */
    override fun visitModule(name: String?, access: Int, version: String?): org.objectweb.asm.ModuleVisitor? {
        feed("module", name, access, version)
        return null
    }

    /** [skipped] names the top-level elements left out, and is empty below the top level. */
    private inner class Values(private val skipped: Set<String> = emptySet()) : AnnotationVisitor(Opcodes.ASM9) {
        override fun visit(name: String?, value: Any?) {
            if (name in skipped) return
            feed("value", name, value)
        }

        override fun visitEnum(name: String?, descriptor: String?, value: String?) =
            feed("enum", name, descriptor, value)

        override fun visitAnnotation(name: String?, descriptor: String?): AnnotationVisitor {
            feed("nested", name, descriptor)
            return if (skipped.isEmpty()) this else Values()
        }

        override fun visitArray(name: String?): AnnotationVisitor? {
            if (name in skipped) return null
            feed("array", name)
            return if (skipped.isEmpty()) this else Values()
        }
    }

    private inner class Field : FieldVisitor(Opcodes.ASM9) {
        override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor {
            feed("field.annotation", descriptor, visible)
            return Values()
        }

        override fun visitTypeAnnotation(
            typeRef: Int,
            typePath: TypePath?,
            descriptor: String?,
            visible: Boolean,
        ): AnnotationVisitor {
            feed("field.typeannotation", typeRef, typePath, descriptor, visible)
            return Values()
        }

        override fun visitAttribute(attribute: Attribute?) = unknown("field.attribute", attribute)
    }

    private inner class Component : RecordComponentVisitor(Opcodes.ASM9) {
        override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor {
            feed("record.annotation", descriptor, visible)
            return Values()
        }

        override fun visitTypeAnnotation(
            typeRef: Int,
            typePath: TypePath?,
            descriptor: String?,
            visible: Boolean,
        ): AnnotationVisitor {
            feed("record.typeannotation", typeRef, typePath, descriptor, visible)
            return Values()
        }

        override fun visitAttribute(attribute: Attribute?) = unknown("record.attribute", attribute)
    }

    /** [referenced] is null for the class digest, which feeds every label. */
    private inner class Code(private val referenced: Set<Label>?) : MethodVisitor(Opcodes.ASM9) {
        override fun visitParameter(name: String?, access: Int) = feed("parameter", name, access)

        override fun visitAnnotationDefault(): AnnotationVisitor {
            feed("default")
            return Values()
        }

        override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor {
            feed("method.annotation", descriptor, visible)
            return Values()
        }

        override fun visitTypeAnnotation(
            typeRef: Int,
            typePath: TypePath?,
            descriptor: String?,
            visible: Boolean,
        ): AnnotationVisitor {
            feed("method.typeannotation", typeRef, typePath, descriptor, visible)
            return Values()
        }

        override fun visitAnnotableParameterCount(parameterCount: Int, visible: Boolean) =
            feed("paramcount", parameterCount, visible)

        override fun visitParameterAnnotation(
            parameter: Int,
            descriptor: String?,
            visible: Boolean,
        ): AnnotationVisitor {
            feed("param.annotation", parameter, descriptor, visible)
            return Values()
        }

        override fun visitAttribute(attribute: Attribute?) = unknown("method.attribute", attribute)

        override fun visitCode() = feed("code")

        override fun visitInsn(opcode: Int) = feed("insn", opcode)

        override fun visitIntInsn(opcode: Int, operand: Int) = feed("int", opcode, operand)

        override fun visitVarInsn(opcode: Int, varIndex: Int) = feed("var", opcode, varIndex)

        override fun visitTypeInsn(opcode: Int, type: String?) = feed("type", opcode, type)

        override fun visitFieldInsn(opcode: Int, owner: String?, name: String?, descriptor: String?) =
            feed("fieldinsn", opcode, owner, name, descriptor)

        override fun visitMethodInsn(
            opcode: Int,
            owner: String?,
            name: String?,
            descriptor: String?,
            isInterface: Boolean,
        ) = feed("methodinsn", opcode, owner, name, descriptor, isInterface)

        override fun visitInvokeDynamicInsn(
            name: String?,
            descriptor: String?,
            bootstrapMethodHandle: Handle?,
            vararg bootstrapMethodArguments: Any?,
        ) = feed("indy", name, descriptor, bootstrapMethodHandle, *bootstrapMethodArguments.map(::unfolded).toTypedArray())

        override fun visitJumpInsn(opcode: Int, label: Label?) = feed("jump", opcode, id(label))

        override fun visitLabel(label: Label?) {
            // A label only a line entry marks marks no behaviour: joining two statements on one
            // line removes one, and changes nothing else.
            if (referenced != null && label !in referenced) return
            feed("label", id(label))
        }

        override fun visitLdcInsn(value: Any?) = feed("ldc", mask?.fieldOf(value)?.let(::Masked) ?: unfolded(value))

        override fun visitIincInsn(varIndex: Int, increment: Int) = feed("iinc", varIndex, increment)

        override fun visitTableSwitchInsn(min: Int, max: Int, dflt: Label?, vararg labels: Label?) =
            feed("tableswitch", min, max, id(dflt),
                 labels.joinToString(",") { id(it) })

        override fun visitLookupSwitchInsn(dflt: Label?, keys: IntArray?, labels: Array<out Label>?) =
            feed("lookupswitch", id(dflt), keys, ids(labels))

        override fun visitMultiANewArrayInsn(descriptor: String?, numDimensions: Int) =
            feed("multianewarray", descriptor, numDimensions)

        override fun visitInsnAnnotation(
            typeRef: Int,
            typePath: TypePath?,
            descriptor: String?,
            visible: Boolean,
        ): AnnotationVisitor {
            feed("insn.annotation", typeRef, typePath, descriptor, visible)
            return Values()
        }

        override fun visitTryCatchBlock(
            start: Label?,
            end: Label?,
            handler: Label?,
            type: String?,
        ) = feed("trycatch", id(start), id(end), id(handler), type)

        override fun visitTryCatchAnnotation(
            typeRef: Int,
            typePath: TypePath?,
            descriptor: String?,
            visible: Boolean,
        ): AnnotationVisitor {
            feed("trycatch.annotation", typeRef, typePath, descriptor, visible)
            return Values()
        }

        override fun visitMaxs(maxStack: Int, maxLocals: Int) = feed("maxs", maxStack, maxLocals)

        /** Suppressed: a comment-only edit shifts lines and changes nothing a consumer observes. */
        override fun visitLineNumber(line: Int, start: Label?) = Unit

        /**
         * Suppressed from the class digest: renaming a local changes no caller. Fed to the line
         * digest: frameworks read parameter names from this table when a class is compiled
         * without `-parameters`, and a comment edit leaves it as it was.
         */
        override fun visitLocalVariable(
            name: String?,
            descriptor: String?,
            signature: String?,
            start: Label?,
            end: Label?,
            index: Int,
        ) {
            if (lines) feed("local", name, descriptor, signature, id(start), id(end), index)
        }

        /** Suppressed from the class digest with the local variable ranges it addresses. */
        override fun visitLocalVariableAnnotation(
            typeRef: Int,
            typePath: TypePath?,
            start: Array<out Label>?,
            end: Array<out Label>?,
            index: IntArray?,
            descriptor: String?,
            visible: Boolean,
        ): AnnotationVisitor? {
            if (!lines) return null
            feed("local.annotation", typeRef, typePath, ids(start), ids(end), index, descriptor, visible)
            return Values()
        }
    }

    /** What a masked value feeds: no literal renders as this type's name. */
    private data class Masked(val field: String)

    /**
     * What a String constant holding a declared value feeds: its literal pieces and the fields
     * folded between them, each length-prefixed, so no two cuttings render alike.
     */
    private class Folded(val parts: List<String>) {
        override fun toString() = parts.joinToString("") { "${it.length}:$it" }
    }

    /** [value], or its [Folded] form when [mask] finds a declared value folded into it. */
    private fun unfolded(value: Any?): Any? =
        (value as? String)?.let { mask?.foldedIn(it) }?.let(::Folded) ?: value

    /** Thrown by the line digest at an attribute ASM cannot show it. */
    class UnknownAttribute(type: String?) : RuntimeException("it carries an attribute ASM does not know: $type")

    private companion object {
        /** Closes a record, so a record ending in an empty part is still a distinct record. */
        val RECORD = byteArrayOf(0x1e)

        /** Kotlin's annotation copy of the SMAP, on classes that inline a function. */
        const val KOTLIN_SOURCE_DEBUG = "Lkotlin/jvm/internal/SourceDebugExtension;"

        /** On every coroutine continuation class. */
        const val DEBUG_METADATA = "Lkotlin/coroutines/jvm/internal/DebugMetadata;"

        /**
         * Its elements that hold line numbers: `l`, each suspension point's line, and `nl`, the
         * line after it. Read only to build a `StackTraceElement` and by a debugger; see the
         * reference's line-only section.
         */
        val LINE_ELEMENTS = setOf("l", "nl")
    }
}
