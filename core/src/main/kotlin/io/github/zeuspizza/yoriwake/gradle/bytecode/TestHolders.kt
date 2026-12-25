package io.github.zeuspizza.yoriwake.gradle.bytecode

import io.github.zeuspizza.yoriwake.gradle.report.DoctorScan
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.zip.ZipException
import java.util.zip.ZipFile
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.ModuleVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type

/**
 * Tells the class files that surely hold no test from those that may, for a JUnit Platform task
 * with this [classpath]. Only the first kind may share a JVM while a run records in isolation, so
 * whatever cannot be read, or runs on an engine whose rules are not known here, may hold a test.
 *
 * [recorded] are the class names the last map holds a test for: such a class may hold one again,
 * whatever its bytes show.
 */
internal class TestHolders(classpath: Iterable<File>, private val recorded: Set<String>) : Closeable {

    private val entries: List<Entry>
    private val knownEnginesOnly: Boolean
    private val shapes = HashMap<String, Shape?>()
    private val testable = HashMap<String, Boolean>()

    init {
        val opened = ArrayList<Entry>()
        try {
            val seen = HashSet<File>()
            fun open(file: File) {
                if (!seen.add(file)) return
                if (file.isDirectory) opened += Directory(file)
                else if (file.isFile) jar(file)?.let { jar ->
                    opened += jar
                    // A JVM's class path goes on with what a jar's manifest names.
                    jar.classPath(file).forEach(::open)
                }
            }
            classpath.forEach(::open)
            entries = opened
            val engines = entries.flatMap { entry ->
                entry.read(DoctorScan.ENGINE_SERVICE)?.decodeToString().orEmpty().lineSequence()
                    .map { it.substringBefore('#').trim() }.filter(String::isNotEmpty).toList() +
                    entry.read("module-info.class")?.let(::providedEngines).orEmpty()
            }
            knownEnginesOnly = engines.isNotEmpty() && ENGINES_FOLLOWED.containsAll(engines)
        } catch (e: Throwable) {
            opened.forEach { runCatching(it::close) }
            throw e
        }
    }

    /** Whether the class [name] (`a.b$C`), handed over as [bytes], may hold a test. */
    fun mayHoldTest(name: String, bytes: ByteArray): Boolean {
        if (name in recorded) return true
        return try {
            decide(name.replace('.', '/'), bytes)
        } catch (_: Exception) {
            true
        }
    }

    private fun decide(name: String, bytes: ByteArray): Boolean {
        val own = Shape.of(bytes)
        if (own.name != name) return true
        // The test JVM loads by name: another class of that name is the one it would run.
        if (!lookUp(name).contentEquals(bytes)) return true
        shapes[name] = own
        // Gradle's own test JVM drops these before any engine sees them.
        if (own.inner) return false
        if (!knownEnginesOnly) return true
        // An interface and an annotation are abstract too, and no engine named here runs one.
        if (own.abstract) return false
        return reachesATest(name)
    }

    /** Whether [name], a supertype, or a member class of either shows a way to a test, or cannot be read. */
    private fun reachesATest(name: String): Boolean {
        val seen = hashSetOf(name)
        val open = ArrayDeque(seen)
        while (open.isNotEmpty()) {
            val next = open.removeFirst()
            if (next == JUNIT3_TEST_CASE) return true
            if (isJdk(next)) continue
            val shape = shape(next) ?: return true
            if (shape.suite || shape.annotations.any(::isTestable)) return true
            (shape.supertypes + shape.members).filterTo(open, seen::add)
        }
        return false
    }

    /** Whether [annotation] marks a test, by itself or through the annotations it carries, or cannot be read. */
    private fun isTestable(annotation: String): Boolean = testable.getOrPut(annotation) {
        val seen = hashSetOf(annotation)
        val open = ArrayDeque(seen)
        while (open.isNotEmpty()) {
            val next = open.removeFirst()
            if (next in MARKERS) return@getOrPut true
            if (next == JUNITS_OWN_LABEL || isJdk(next)) continue
            val shape = shape(next) ?: return@getOrPut true
            shape.annotations.filterTo(open, seen::add)
        }
        false
    }

    /** The class of exactly this name: a file system that ignores letter case may answer with another. */
    private fun shape(name: String): Shape? {
        if (name !in shapes) shapes[name] = lookUp(name)?.let(Shape::of)?.takeIf { it.name == name }
        return shapes[name]
    }

    private fun lookUp(name: String): ByteArray? = entries.firstNotNullOfOrNull { it.read("$name.class") }

    /** The JDK's own classes hold no test. One the class path has too is read there. */
    private fun isJdk(name: String): Boolean = name.startsWith("java/") ||
        shape(name) == null && ClassLoader.getPlatformClassLoader().getResource("$name.class") != null

    override fun close() = entries.forEach { runCatching(it::close) }

    private interface Entry : Closeable {
        fun read(path: String): ByteArray?
    }

    private class Directory(private val root: File) : Entry {
        override fun read(path: String) = File(root, path).takeIf(File::isFile)?.readBytes()
        override fun close() {}
    }

    private class Jar(private val jar: JarFile) : Entry {
        override fun read(path: String) = jar.getJarEntry(path)?.let { entry -> jar.getInputStream(entry).use { it.readBytes() } }
        override fun close() = jar.close()

        /** The files its manifest's `Class-Path` names, relative to [file], the jar itself. */
        fun classPath(file: File): List<File> = jar.manifest?.mainAttributes?.getValue(Attributes.Name.CLASS_PATH).orEmpty()
            .split(' ').filter(String::isNotBlank)
            .mapNotNull { name -> runCatching { File(file.absoluteFile.toURI().resolve(name)) }.getOrNull() }
    }

    /**
     * Null for a file that is no archive, a native library for one, in which a JVM finds no class either.
     * An archive this Java refuses fails: the test JVM's may read it, and find an engine there.
     */
    private fun jar(file: File): Jar? = try {
        // The test JVM's own version may read another variant of a multi-release jar's class: none adds a test.
        Jar(JarFile(file, false, ZipFile.OPEN_READ, Runtime.version()))
    } catch (e: ZipException) {
        if (endsAsArchive(file)) throw e
        null
    }

    /** Whether [file] holds the record every zip archive ends with, before a comment of at most 64 KB. */
    private fun endsAsArchive(file: File): Boolean = RandomAccessFile(file, "r").use { data ->
        val tail = ByteArray(minOf(data.length(), 65_557L).toInt())
        data.seek(data.length() - tail.size)
        data.readFully(tail)
        "PK\u0005\u0006" in tail.toString(Charsets.ISO_8859_1)
    }

    /** The test engines a module declares in its `module-info` alone. */
    private fun providedEngines(moduleInfo: ByteArray): List<String> {
        val engines = ArrayList<String>()
        ClassReader(moduleInfo).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitModule(name: String, access: Int, version: String?) = object : ModuleVisitor(Opcodes.ASM9) {
                override fun visitProvide(service: String, vararg providers: String) {
                    if (service == "org/junit/platform/engine/TestEngine") providers.mapTo(engines) { it.replace('/', '.') }
                }
            }
        }, 0)
        return engines
    }

    /** What of a class file bears on whether it holds a test. Names are internal ones (`a/b$C`). */
    private class Shape(
        val name: String,
        val abstract: Boolean,
        /** Declared in another class or method, and not static. */
        val inner: Boolean,
        val supertypes: List<String>,
        val members: List<String>,
        /** Those reflection sees: on the class, its methods and its fields. */
        val annotations: Set<String>,
        /** Has the `suite()` JUnit 3 and 4 call; one that is not static fails there. */
        val suite: Boolean,
    ) {
        companion object {
            fun of(bytes: ByteArray): Shape {
                val visitor = Reader()
                ClassReader(bytes).accept(visitor, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
                return visitor.shape()
            }
        }

        private class Reader : ClassVisitor(Opcodes.ASM9) {
            private var name = ""
            private var access = 0
            private val supertypes = ArrayList<String>()
            private val members = ArrayList<String>()
            private val annotations = HashSet<String>()
            private var suite = false
            private var enclosed = false
            private var staticMember = false

            fun shape() = Shape(
                name, access and Opcodes.ACC_ABSTRACT != 0, enclosed && !staticMember, supertypes, members, annotations, suite,
            )

            private fun seen(descriptor: String, visible: Boolean): AnnotationVisitor? {
                if (visible) annotations += Type.getType(descriptor).internalName
                return null
            }

            override fun visit(version: Int, access: Int, name: String, signature: String?, superName: String?, interfaces: Array<String>?) {
                this.name = name
                this.access = access
                superName?.let(supertypes::add)
                interfaces?.let(supertypes::addAll)
            }

            override fun visitOuterClass(owner: String, name: String?, descriptor: String?) {
                enclosed = true
            }

            override fun visitInnerClass(name: String, outerName: String?, innerName: String?, access: Int) {
                if (name == this.name) {
                    if (outerName != null) enclosed = true
                    staticMember = access and Opcodes.ACC_STATIC != 0
                } else if (outerName == this.name) members += name
            }

            override fun visitAnnotation(descriptor: String, visible: Boolean) = seen(descriptor, visible)

            override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?) =
                object : FieldVisitor(Opcodes.ASM9) {
                    override fun visitAnnotation(descriptor: String, visible: Boolean) = seen(descriptor, visible)
                }

            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?): MethodVisitor {
                if (name == "suite" && descriptor.startsWith("()")) suite = true
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitAnnotation(descriptor: String, visible: Boolean) = seen(descriptor, visible)
                }
            }
        }
    }

    private companion object {
        /** On JUnit's own types, an extension's interface included; its jar is not on a test's class path. */
        const val JUNITS_OWN_LABEL = "org/apiguardian/api/API"
        const val JUNIT3_TEST_CASE = "junit/framework/TestCase"

        /** The engines whose way of finding tests [reachesATest] covers. */
        val ENGINES_FOLLOWED = setOf(
            "org.junit.jupiter.engine.JupiterTestEngine",
            "org.junit.vintage.engine.VintageTestEngine",
            "org.junit.platform.suite.engine.SuiteTestEngine",
        )

        /** What marks a test, or a class the Vintage engine reports without one. */
        val MARKERS = setOf(
            "org/junit/platform/commons/annotation/Testable",
            "org/junit/Test",
            "org/junit/Ignore",
            "org/junit/runner/RunWith",
            "org/testng/annotations/Test",
        )
    }
}
