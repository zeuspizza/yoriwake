package io.github.zeuspizza.yoriwake.gradle.bytecode

import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * Collects what a metadata reader such as Spring's `SimpleMetadataReader` can hand on about a class
 * without its code: access flags, name, super class and interfaces, enclosing and member classes,
 * every declared method's access, name and descriptor in class-file order, and every annotation, as
 * [AnnotationDigestVisitor] collects them. Constructed only by `Recordability.metadataDigest`.
 *
 * Methods keep their class-file order: Spring registers `@Bean` methods in it, so moving one can
 * change what a context does. Inner-class entries are kept only for this class and the classes it
 * declares, which is all such a reader reports; the entries a body adds for every nested class it
 * merely mentions are left out.
 */
internal class MetadataDigestVisitor private constructor(
    private val annotations: AnnotationDigestVisitor,
) : ClassVisitor(Opcodes.ASM9, annotations) {

    constructor() : this(AnnotationDigestVisitor())

    private val out = StringBuilder()
    private var self: String? = null

    /** The canonical text: the declarations, then the annotations. */
    fun canonical(): String = out.toString() + frame(annotations.canonical())

    /** Length-prefixed, so no name can forge a boundary. */
    private fun frame(part: String?): String = (part ?: "null").let { "${it.length}:$it" }

    private fun record(vararg parts: Any?) {
        parts.forEach { out.append(frame(it?.toString())) }
    }

    override fun visit(
        version: Int,
        access: Int,
        name: String?,
        signature: String?,
        superName: String?,
        interfaces: Array<out String>?,
    ) {
        self = name
        record("class", access, name, superName, interfaces?.joinToString(","))
        super.visit(version, access, name, signature, superName, interfaces)
    }

    override fun visitOuterClass(owner: String?, name: String?, descriptor: String?) {
        record("outer", owner, name, descriptor)
        super.visitOuterClass(owner, name, descriptor)
    }

    override fun visitInnerClass(name: String?, outerName: String?, innerName: String?, access: Int) {
        if (name == self || outerName == self) record("inner", name, outerName, innerName, access)
        super.visitInnerClass(name, outerName, innerName, access)
    }

    override fun visitMethod(
        access: Int,
        name: String?,
        descriptor: String?,
        signature: String?,
        exceptions: Array<out String>?,
    ): MethodVisitor? {
        record("method", access, name, descriptor)
        return super.visitMethod(access, name, descriptor, signature, exceptions)
    }
}
