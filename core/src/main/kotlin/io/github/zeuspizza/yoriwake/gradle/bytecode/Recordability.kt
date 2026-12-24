package io.github.zeuspizza.yoriwake.gradle.bytecode

import io.github.zeuspizza.yoriwake.agent.select.AbsenceCheck
import java.security.MessageDigest
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * Whether a probe would have fired had a test depended on a class, decided from its bytecode.
 * No for classes without code, with compile-time constants (JLS 13.1), in Kotlin (`inline` bodies
 * are copied into call sites), or that cannot be read.
 */
internal object Recordability {

    /** Why a class cannot support reasoning from absence, as prose and by the check that says so; null when it can. */
    data class Verdict(val recordable: Boolean, val reason: String?, val check: AbsenceCheck? = null) {
        companion object {
            val YES = Verdict(true, null)
            fun no(check: AbsenceCheck, reason: String) = Verdict(false, reason, check)
        }
    }

    private const val KOTLIN_METADATA = "Lkotlin/Metadata;"

    /**
     * Reads one compiled class; any failure is a "no". [inlinesAccountedFor] waives the Kotlin
     * refusal, for a class whose inlined copies the caller has already accounted for.
     * [constantsAccountedFor] waives the constant refusal, except in Kotlin, for a class whose
     * constants the caller has already accounted for.
     */
    fun of(
        classBytes: ByteArray,
        inlinesAccountedFor: Boolean = false,
        constantsAccountedFor: Boolean = false,
    ): Verdict = runCatching {
        val visitor = Inspector()
        ClassReader(classBytes).accept(visitor, ClassReader.SKIP_FRAMES)
        when {
            visitor.kotlin && !inlinesAccountedFor -> Verdict.no(AbsenceCheck.KOTLIN, "it is Kotlin, whose inline members are copied into their call sites")
            visitor.constants && (visitor.kotlin || !constantsAccountedFor) -> Verdict.no(
                AbsenceCheck.CONSTANT, "it declares a compile-time constant, whose value another class or object could hold",
            )
            !visitor.executable -> Verdict.no(AbsenceCheck.NO_PROBE, "it carries no executable bytecode, so it has no probe to fire")
            else -> Verdict.YES
        }
    }.getOrElse { Verdict.no(AbsenceCheck.UNREADABLE, "its bytecode could not be read: $it") }

    /**
     * Whether this class declares a `ConstantValue`. Separate from [of]: a holder with records
     * would otherwise narrow to them, missing consumers that baked its value in.
     */
    fun declaresConstant(classBytes: ByteArray): Boolean = runCatching {
        val visitor = Inspector()
        ClassReader(classBytes).accept(visitor, ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES)
        visitor.constants
    }.getOrElse { false }

    /**
     * Whether a constant could reach a consumer the change set does not cover: it is not private,
     * or its value is written into a field a cached object can carry out. `serialVersionUID` is
     * exempt by name. A value match, since javac folds constants inside their own class too.
     * Not sound: blind to a value folded into arithmetic or returned rather than stored.
     *
     * The instruction walk answers true on failure, so code that could not be walked forces.
     */
    fun declaresEscapableConstant(classBytes: ByteArray): Boolean {
        val declared = runCatching {
            val visitor = Inspector()
            ClassReader(classBytes).accept(visitor, ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES)
            visitor.declared.toList()
        }.getOrElse { return false }

        if (declared.any { !it.private }) {
            return true
        }
        // An empty set means there is nothing to look for, so the code walk is skipped.
        val carriable = declared.filterNot { it.isSerialVersionUid }.mapTo(mutableSetOf()) { it.value }
        if (carriable.isEmpty()) {
            return false
        }
        return runCatching {
            val writes = FieldWrites(carriable)
            ClassReader(classBytes).accept(writes, ClassReader.SKIP_FRAMES)
            writes.escaped
        }.getOrElse { true }
    }

    /** A stable digest of this class's constants, or null when it declares none. */
    fun constantDigest(classBytes: ByteArray): String? = runCatching {
        val visitor = Inspector()
        ClassReader(classBytes).accept(visitor, ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES)
        if (!visitor.constants) null else hash(visitor.constantValues.sorted().joinToString(";"))
    }.getOrNull()

    /** A compile-time constant field this class declares: its name, descriptor and `ConstantValue`. */
    data class ConstantField(val name: String, val descriptor: String, val value: Any) {
        /** A digest of the value with its type, as `constant-fields` records it. */
        val valueDigest: String get() = hash("$descriptor=$value")
    }

    /**
     * The values a masked class digest leaves out ([maskedDigest]): for each own class's constant
     * fields, by `<class>#<field>`, a value an `ldc` loads, so only a `String`, `long`, `float`,
     * `double`, or an `int` outside the range a push instruction carries (a smaller `int`, `boolean`
     * or `char` is pushed like any literal). A value two fields share names no field and is not masked.
     *
     * The String values of the [declared] fields (`<class>#<field>`, the build's `stampedConstants`)
     * are also left out wherever the compiler folded them into a longer String constant: a literal,
     * or a string concatenation's recipe or constant argument. Only declared ones: an undeclared
     * short value (`"1"`, `"id"`) would otherwise be blanked out of every literal, and a real edit
     * copied into an unchanged class with it.
     */
    class ConstantMask(fields: Map<String, List<ConstantField>>, declared: Collection<String> = emptyList()) {
        private val byValue: Map<Any, String> = fields
            .flatMap { (owner, held) -> held.filter { loadedByLdc(it.value) }.map { it.value to "$owner#${it.name}" } }
            .groupBy({ it.first }, { it.second })
            .filterValues { it.size == 1 }
            .mapValues { it.value.single() }

        /**
         * Each declared String value with the field it names, the longest first, so a value
         * holding another is masked whole.
         */
        private val folded: List<Pair<String, String>> = declared
            .mapNotNull { entry ->
                val value = fields[entry.substringBefore('#')]?.firstOrNull { it.name == entry.substringAfter('#', "") }?.value
                (value as? String)?.takeIf { it.isNotEmpty() }?.let { it to entry }
            }
            .groupBy({ it.first }, { it.second })
            .map { (value, entries) -> value to entries.min() }
            .sortedWith(compareByDescending<Pair<String, String>> { it.first.length }.thenBy { it.first })

        /** The field an `ldc` of [value] loads a copy of, or null when it names none. */
        fun fieldOf(value: Any?): String? = value?.let(byValue::get)

        /**
         * [text] cut into its literal pieces and the declared values folded into it, each named by
         * its field, alternately (a literal piece first, possibly empty); null when it holds none.
         */
        fun foldedIn(text: String): List<String>? {
            if (folded.isEmpty()) return null
            val parts = mutableListOf<String>()
            val piece = StringBuilder()
            var at = 0
            while (at < text.length) {
                val hit = folded.firstOrNull { text.startsWith(it.first, at) }
                if (hit == null) {
                    piece.append(text[at++])
                    continue
                }
                parts += piece.toString()
                parts += hit.second
                piece.setLength(0)
                at += hit.first.length
            }
            if (parts.isEmpty()) return null
            parts += piece.toString()
            return parts
        }

        private fun loadedByLdc(value: Any): Boolean = when (value) {
            is String, is Long, is Float, is Double -> true
            is Int -> value !in Short.MIN_VALUE..Short.MAX_VALUE
            else -> false
        }
    }

    /** Each compile-time constant field this class declares, in declaration order; null when it cannot be read. */
    fun constantFields(classBytes: ByteArray): List<ConstantField>? = runCatching {
        val visitor = Inspector()
        ClassReader(classBytes).accept(visitor, ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES)
        visitor.declared.map { ConstantField(it.name, it.descriptor, it.value) }
    }.getOrNull()

    /** The source file a class names (`SourceFile`), or null when it names none or cannot be read. */
    fun sourceFile(classBytes: ByteArray): String? = runCatching {
        var source: String? = null
        ClassReader(classBytes).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitSource(file: String?, debug: String?) {
                    source = file
                }
            },
            ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES,
        )
        source
    }.getOrNull()

    /**
     * [classDigest] with every field's `ConstantValue`, each copy of a constant [mask] names, and each
     * declared value folded into a String constant, fed as a placeholder naming no value: two
     * builds of a class whose only difference is the values of constants, theirs or those they
     * inlined, digest alike. The caller decides when that difference may be ignored; masked alone,
     * it says nothing.
     */
    fun maskedDigest(classBytes: ByteArray, mask: ConstantMask): Digest = runCatching {
        val sink = MessageDigest.getInstance(ALGORITHM)
        ClassReader(classBytes).accept(DigestVisitor(sink, mask = mask), ClassReader.SKIP_FRAMES)
        Digest.of(hex(sink.digest()))
    }.getOrElse { Digest.refused("its bytecode could not be read: $it") }

    /**
     * [classDigest] blind to the order of synthetic methods whose name no other method of the class
     * carries: two builds whose only difference is where such methods sit (the AspectJ weaver writes
     * its accessors in a different order on each build) digest alike. A different order of any
     * other method, field or member, or any change inside a method, still differs. The caller
     * decides when that difference may be ignored.
     */
    fun unorderedDigest(classBytes: ByteArray): Digest = runCatching {
        val sink = MessageDigest.getInstance(ALGORITHM)
        ClassReader(classBytes).accept(DigestVisitor(sink, unordered = true), ClassReader.SKIP_FRAMES)
        Digest.of(hex(sink.digest()))
    }.getOrElse { Digest.refused("its bytecode could not be read: $it") }

    /** A class's digest, or why it has none. Exactly one of the two is non-null. */
    data class Digest(val value: String?, val reason: String?) {
        companion object {
            fun of(value: String) = Digest(value, null)

            /** Never a zero or empty digest: two unreadable classes would then compare equal. */
            fun refused(reason: String) = Digest(null, reason)
        }
    }

    /**
     * A digest of the class file minus line numbers and local variables, so a map can record
     * bytecode changes `git diff` of a consumer cannot see. Never a `ClassWriter` round trip: ASM
     * drops unknown attributes, which could make two different classes collide.
     */
    fun classDigest(classBytes: ByteArray): Digest = runCatching {
        val sink = MessageDigest.getInstance(ALGORITHM)
        // Not SKIP_DEBUG: it would suppress `visitSource` and take the SMAP with it.
        ClassReader(classBytes).accept(DigestVisitor(sink), ClassReader.SKIP_FRAMES)
        Digest.of(hex(sink.digest()))
    }.getOrElse { Digest.refused("its bytecode could not be read: $it") }

    /**
     * The class digest with line information left out and nothing else, so a comment-only edit
     * leaves it as it was: everything [classDigest] feeds, minus the SMAP (and Kotlin's annotation
     * copy of it) and the line elements of a coroutine's `DebugMetadata`, plus the local variable
     * tables. A label only a line entry refers to is left out too, so joining two statements on one
     * line changes nothing. A class carrying an attribute ASM does not know is refused: its content
     * could differ where this cannot see.
     */
    fun lineDigest(classBytes: ByteArray): Digest = runCatching {
        val sink = MessageDigest.getInstance(ALGORITHM)
        ClassReader(classBytes).accept(DigestVisitor(sink, lines = true), ClassReader.SKIP_FRAMES)
        Digest.of(hex(sink.digest()))
    }.getOrElse { failure ->
        Digest.refused(
            if (failure is DigestVisitor.UnknownAttribute) failure.message.orEmpty()
            else "its bytecode could not be read: $failure"
        )
    }

    /**
     * A digest of every annotation the class declares, with its values, and nothing else: what a
     * framework's scan or reflective read can see without executing the class. A body-only edit
     * leaves it alone.
     */
    fun annotationDigest(classBytes: ByteArray): Digest = runCatching {
        val visitor = AnnotationDigestVisitor()
        ClassReader(classBytes).accept(visitor, ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES)
        Digest.of(hash(visitor.canonical()))
    }.getOrElse { Digest.refused("its bytecode could not be read: $it") }

    /**
     * A digest of what a metadata reader can see of the class without its code: its declarations
     * (header, enclosing and member classes, method signatures in order) and its annotations. A
     * body-only edit leaves it alone; a method added, moved or re-annotated moves it.
     */
    fun metadataDigest(classBytes: ByteArray): Digest = runCatching {
        val visitor = MetadataDigestVisitor()
        ClassReader(classBytes).accept(visitor, ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES)
        Digest.of(hash(visitor.canonical()))
    }.getOrElse { Digest.refused("its bytecode could not be read: $it") }

    /**
     * The descriptors of the annotations on the class itself: runtime-visible or not, declaration
     * or type use. Null when the bytes cannot be read. The declaration annotations of the closed
     * list kotlinc writes unasked ([COMPILER_WRITTEN_ANNOTATIONS]: `kotlin.Metadata` on every class,
     * `DebugMetadata` on every coroutine lambda) are left out, wherever they were written: no framework registers a class from them, and counting them
     * would refuse Kotlin on a second rule beside the one in [of]. With [runtimeOnly], only those a
     * program can read by reflection, as the compiler marked them in this class.
     */
    fun classAnnotations(classBytes: ByteArray, runtimeOnly: Boolean = false): List<String>? = runCatching {
        val found = mutableListOf<String>()
        ClassReader(classBytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitAnnotation(
                descriptor: String,
                visible: Boolean,
            ): org.objectweb.asm.AnnotationVisitor? {
                if (runtimeOnly && !visible) return null
                if (descriptor !in COMPILER_WRITTEN_ANNOTATIONS) found += descriptor
                return null
            }

            override fun visitTypeAnnotation(
                typeRef: Int,
                typePath: org.objectweb.asm.TypePath?,
                descriptor: String,
                visible: Boolean,
            ): org.objectweb.asm.AnnotationVisitor? {
                if (!runtimeOnly || visible) found += descriptor
                return null
            }
        }, ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES)
        found.toList()
    }.getOrNull()

    /**
     * Whether every annotation this class carries, on itself or on a field, method, parameter,
     * record component or type use, is one kotlinc writes of its own accord
     * ([COMPILER_WRITTEN_ANNOTATIONS]); true for a class that carries none. An annotation
     * interface's default value counts as an annotation that is not. Null when the bytes cannot be
     * read.
     *
     * What it licenses: a class the map never saw is found by a framework's scan only through an
     * annotation someone wrote, and these are never written by anyone.
     */
    fun carriesOnlyCompilerWrittenAnnotations(classBytes: ByteArray): Boolean? =
        carriesOnlyCompilerWrittenAnnotations(classBytes, invisibleToo = true)

    private fun carriesOnlyCompilerWrittenAnnotations(classBytes: ByteArray, invisibleToo: Boolean): Boolean? = runCatching {
        var other = false
        fun see(descriptor: String?, visible: Boolean): org.objectweb.asm.AnnotationVisitor? {
            if ((visible || invisibleToo) && descriptor !in COMPILER_WRITTEN_ANNOTATIONS) other = true
            return null
        }
        ClassReader(classBytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitAnnotation(descriptor: String?, visible: Boolean) = see(descriptor, visible)

            override fun visitTypeAnnotation(
                typeRef: Int,
                typePath: org.objectweb.asm.TypePath?,
                descriptor: String?,
                visible: Boolean,
            ) = see(descriptor, visible)

            override fun visitRecordComponent(
                name: String?,
                descriptor: String?,
                signature: String?,
            ) = object : org.objectweb.asm.RecordComponentVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String?, visible: Boolean) = see(descriptor, visible)

                override fun visitTypeAnnotation(
                    typeRef: Int,
                    typePath: org.objectweb.asm.TypePath?,
                    descriptor: String?,
                    visible: Boolean,
                ) = see(descriptor, visible)
            }

            override fun visitField(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                value: Any?,
            ) = object : org.objectweb.asm.FieldVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String?, visible: Boolean) = see(descriptor, visible)

                override fun visitTypeAnnotation(
                    typeRef: Int,
                    typePath: org.objectweb.asm.TypePath?,
                    descriptor: String?,
                    visible: Boolean,
                ) = see(descriptor, visible)
            }

            override fun visitMethod(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                exceptions: Array<out String>?,
            ) = object : MethodVisitor(Opcodes.ASM9) {
                override fun visitAnnotationDefault(): org.objectweb.asm.AnnotationVisitor? = see(null, visible = true)

                override fun visitAnnotation(descriptor: String?, visible: Boolean) = see(descriptor, visible)

                override fun visitTypeAnnotation(
                    typeRef: Int,
                    typePath: org.objectweb.asm.TypePath?,
                    descriptor: String?,
                    visible: Boolean,
                ) = see(descriptor, visible)

                override fun visitParameterAnnotation(parameter: Int, descriptor: String?, visible: Boolean) =
                    see(descriptor, visible)
            }
        }, ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES)
        !other
    }.getOrNull()

    /** Whether this class is a Groovy closure (its superclass is `groovy.lang.Closure`). */
    fun isGroovyClosure(classBytes: ByteArray): Boolean =
        runCatching { ClassReader(classBytes).superName == "groovy/lang/Closure" }.getOrElse { false }

    /**
     * The internal names of every class an annotation of this class names as a `Class` value, on
     * the class itself, a field, a method or a parameter, nested annotations and arrays included.
     * Spock's `@IgnoreIf` and `@Requires` name their condition closure so. Null when the bytes
     * cannot be read.
     */
    fun annotationClassValues(classBytes: ByteArray): Set<String>? = runCatching {
        val found = mutableSetOf<String>()
        val values = object : org.objectweb.asm.AnnotationVisitor(Opcodes.ASM9) {
            override fun visit(name: String?, value: Any?) {
                if (value is org.objectweb.asm.Type && value.sort == org.objectweb.asm.Type.OBJECT) {
                    found += value.internalName
                }
            }

            override fun visitAnnotation(name: String?, descriptor: String?) = this

            override fun visitArray(name: String?) = this
        }
        ClassReader(classBytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitAnnotation(descriptor: String?, visible: Boolean) = values

            override fun visitField(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                value: Any?,
            ) = object : FieldVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String?, visible: Boolean) = values
            }

            override fun visitMethod(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                exceptions: Array<out String>?,
            ) = object : MethodVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String?, visible: Boolean) = values

                override fun visitParameterAnnotation(parameter: Int, descriptor: String?, visible: Boolean) =
                    values
            }
        }, ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES)
        found
    }.getOrNull()

    /**
     * The annotations kotlinc writes on a class, lambda, continuation or declaration without being
     * asked. A framework reads them only through a loaded class (kotlin-reflect, coroutine stack
     * traces), never to decide which classes a scan picks. A closed list: adding to it takes
     * evidence that a compiler writes the annotation unasked.
     */
    private val COMPILER_WRITTEN_ANNOTATIONS = setOf(
        KOTLIN_METADATA,
        "Lkotlin/coroutines/jvm/internal/DebugMetadata;",
        AnnotationDigestVisitor.KOTLIN_SMAP,
        "Lorg/jetbrains/annotations/NotNull;",
        "Lorg/jetbrains/annotations/Nullable;",
    )

    /**
     * Whether this class carries an annotation a running program can read, in any position, but the
     * ones kotlinc writes of its own accord; an annotation interface's default value counts as one.
     * Null when the bytes cannot be read. One kept only in the class file (`RetentionPolicy.CLASS`) is
     * seen by no reflection and no framework's scan, only by what opens the file itself.
     */
    fun carriesRuntimeAnnotation(classBytes: ByteArray): Boolean? =
        carriesOnlyCompilerWrittenAnnotations(classBytes, invisibleToo = false)?.not()

    /**
     * Whether this class declares a method a JUnit, TestNG or Spock engine runs as a test. Only the
     * engines' own annotations count: a meta-annotation, another engine or unreadable bytes answer
     * false.
     */
    fun declaresTestMethod(classBytes: ByteArray): Boolean = runCatching {
        var found = false
        ClassReader(classBytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor = object : MethodVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(
                    descriptor: String,
                    visible: Boolean,
                ): org.objectweb.asm.AnnotationVisitor? {
                    if (descriptor in TEST_ANNOTATIONS) found = true
                    return null
                }
            }
        }, ClassReader.SKIP_CODE or ClassReader.SKIP_FRAMES)
        found
    }.getOrElse { false }

    private val TEST_ANNOTATIONS = setOf(
        "Lorg/junit/jupiter/api/Test;",
        "Lorg/junit/jupiter/api/RepeatedTest;",
        "Lorg/junit/jupiter/api/TestFactory;",
        "Lorg/junit/jupiter/api/TestTemplate;",
        "Lorg/junit/jupiter/params/ParameterizedTest;",
        "Lorg/junit/Test;",
        "Lorg/testng/annotations/Test;",
        // Spock's compiler writes it on every feature method of a specification.
        "Lorg/spockframework/runtime/model/FeatureMetadata;",
    )

    /** [annotationDigest] of a class that declares no annotation anywhere. */
    val NO_ANNOTATIONS: String by lazy { hash("") }

    private const val ALGORITHM = "SHA-256"

    /**
     * One digest for a class whose bytes come in several multi-release variants, each digest keyed
     * by its release (0 for the base): a change to any variant changes it.
     */
    fun variantsDigest(byRelease: Map<Int, String>): String =
        hash(byRelease.toSortedMap().entries.joinToString("\n") { (release, digest) -> "$release:$digest" })

    /** Hex SHA-256, so a digest can contain neither a separator nor a line break. */
    private fun hash(joined: String): String =
        hex(MessageDigest.getInstance(ALGORITHM).digest(joined.toByteArray(Charsets.UTF_8)))

    /** The one hex encoding, so [hash] and [classDigest] cannot drift into two digest formats. */
    private fun hex(digest: ByteArray): String = digest.joinToString("") { "%02x".format(it) }

    /** One declared compile-time constant; [value] is never null (it is the `ConstantValue`). */
    private data class Constant(
        val name: String,
        val descriptor: String,
        val value: Any,
        val private: Boolean,
        val static: Boolean,
        val final: Boolean,
    ) {
        /** Matched in full so the carve-out stays narrow. */
        val isSerialVersionUid: Boolean
            get() = private && static && final &&
                name == SERIAL_VERSION_UID && descriptor == LONG_DESCRIPTOR
    }

    private const val SERIAL_VERSION_UID = "serialVersionUID"
    private const val LONG_DESCRIPTOR = "J"

    /**
     * Whether any method writes one of these values into a field. Every constant-load family is
     * tracked, not just `LDC`; boxed values also match on type (`int` 1 is not `long` 1).
     */
    private class FieldWrites(private val values: Set<Any>) : ClassVisitor(Opcodes.ASM9) {
        var escaped = false

        override fun visitMethod(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            exceptions: Array<out String>?,
        ): MethodVisitor = object : MethodVisitor(Opcodes.ASM9) {
            private var pushed: Any? = null

            override fun visitLdcInsn(value: Any?) {
                pushed = value
            }

            override fun visitIntInsn(opcode: Int, operand: Int) {
                pushed = if (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) operand else null
            }

            override fun visitInsn(opcode: Int) {
                pushed = when (opcode) {
                    Opcodes.ICONST_M1 -> -1
                    Opcodes.ICONST_0, Opcodes.ICONST_1, Opcodes.ICONST_2,
                    Opcodes.ICONST_3, Opcodes.ICONST_4, Opcodes.ICONST_5 -> opcode - Opcodes.ICONST_0
                    Opcodes.LCONST_0, Opcodes.LCONST_1 -> (opcode - Opcodes.LCONST_0).toLong()
                    Opcodes.FCONST_0, Opcodes.FCONST_1, Opcodes.FCONST_2 ->
                        (opcode - Opcodes.FCONST_0).toFloat()
                    Opcodes.DCONST_0, Opcodes.DCONST_1 -> (opcode - Opcodes.DCONST_0).toDouble()
                    else -> null
                }
            }

            override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                // PUTSTATIC too: a static field outlives everything and is just as reachable.
                if ((opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC) && pushed in values) {
                    escaped = true
                }
                pushed = null
            }

            override fun visitVarInsn(opcode: Int, varIndex: Int) {
                pushed = null
            }

            override fun visitTypeInsn(opcode: Int, type: String) {
                pushed = null
            }

            // A call hands the value somewhere rather than losing it: autoboxing, a constructor
            // argument or a factory all pass through here.
            override fun visitMethodInsn(
                opcode: Int,
                owner: String,
                name: String,
                descriptor: String,
                isInterface: Boolean,
            ) {
                // Deliberately NOT cleared.
            }

            override fun visitInvokeDynamicInsn(
                name: String,
                descriptor: String,
                handle: org.objectweb.asm.Handle,
                vararg arguments: Any?,
            ) {
                pushed = null
            }

            // Nor does control flow: `flag ? LIMIT : 0` is `sipush; goto; label; putfield`.
            override fun visitJumpInsn(opcode: Int, label: org.objectweb.asm.Label) {
                // Deliberately NOT cleared.
            }

            override fun visitLabel(label: org.objectweb.asm.Label) {
                // Deliberately NOT cleared.
            }

            override fun visitIincInsn(varIndex: Int, increment: Int) {
                pushed = null
            }

            override fun visitTableSwitchInsn(
                min: Int,
                max: Int,
                dflt: org.objectweb.asm.Label,
                vararg labels: org.objectweb.asm.Label,
            ) {
                pushed = null
            }

            override fun visitLookupSwitchInsn(
                dflt: org.objectweb.asm.Label,
                keys: IntArray,
                labels: Array<out org.objectweb.asm.Label>,
            ) {
                pushed = null
            }

            override fun visitMultiANewArrayInsn(descriptor: String, numDimensions: Int) {
                pushed = null
            }
        }
    }

    private class Inspector : ClassVisitor(Opcodes.ASM9) {
        var executable = false
        var constants = false

        val declared = mutableListOf<Constant>()
        var kotlin = false
        val constantValues = mutableListOf<String>()

        override fun visitAnnotation(descriptor: String, visible: Boolean): org.objectweb.asm.AnnotationVisitor? {
            if (descriptor == KOTLIN_METADATA) {
                kotlin = true
            }
            return null
        }

        /** A non-null `value` is the `ConstantValue` attribute, which is what inlining runs on. */
        override fun visitField(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            value: Any?,
        ): FieldVisitor? {
            if (value != null) {
                constants = true
                // Collected, not judged: this SKIP_CODE read cannot see instructions.
                declared += Constant(
                    name = name,
                    descriptor = descriptor,
                    value = value,
                    private = access and Opcodes.ACC_PRIVATE != 0,
                    static = access and Opcodes.ACC_STATIC != 0,
                    final = access and Opcodes.ACC_FINAL != 0,
                )
                // The descriptor too: `int 1`, `long 1` and "1" all render as `1`.
                constantValues += "$name:$descriptor=$value"
            }
            return null
        }

        /** Any method with a body, constructors and `<clinit>` included. */
        override fun visitMethod(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            exceptions: Array<out String>?,
        ): MethodVisitor? {
            val bodyless = access and (Opcodes.ACC_ABSTRACT or Opcodes.ACC_NATIVE) != 0
            if (!bodyless) {
                executable = true
            }
            return null
        }
    }
}
