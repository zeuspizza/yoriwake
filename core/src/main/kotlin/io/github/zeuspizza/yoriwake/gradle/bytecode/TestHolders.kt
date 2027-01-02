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
    private val opened: List<File>
    private val engines: List<String>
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
            this.opened = seen.toList()
            engines = entries.flatMap { entry ->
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

    /**
     * Whether the class [name], handed over as [bytes], shows no test, or none but Jupiter's own methods that
     * each have their row in [ids]; false for anything else, and for what cannot be read.
     *
     * Every method any type above the class marks as a test needs its row, also one the class overrides or
     * disables: which of them the engine runs is its own rule, and a row that is not there costs no more than a
     * test JVM. The classes nested in it are asked with it.
     */
    fun allRecorded(name: String, bytes: ByteArray, ids: RecordedTests): Boolean = try {
        val internal = name.replace('.', '/')
        val own = Shape.of(bytes)
        when {
            engines.toSet() != JUPITER_ALONE || own.name != internal || !lookUp(internal).contentEquals(bytes) -> false
            else -> {
                shapes[internal] = own
                // Reached through the class around it, or by no engine at all.
                !readsAnEnumOfItsOwn(own) && (own.inner || recorded(name, own, ids, depth = 0))
            }
        }
    } catch (_: Exception) {
        false
    }

    private fun recorded(runsAs: String, own: Shape, ids: RecordedTests, depth: Int): Boolean {
        if (depth > MOST_NESTED) return false
        if (own.abstract) return true
        val tests = HashMap<String, Boolean>()
        val seen = hashSetOf(own.name)
        val open = ArrayDeque(seen)
        while (open.isNotEmpty()) {
            val type = open.removeFirst()
            if (type == JUNIT3_TEST_CASE) return false
            if (isJdk(type)) continue
            val shape = shape(type) ?: return false
            if (shape.suite || shape.classAnnotations.any { isTestable(it) || carries(it, CLASS_TEMPLATE) }) return false
            val marked = shape.methods.filter { it.annotations.any(::isTestable) }
            // A mark on a field is another engine's.
            if (shape.annotations.any { mark -> isTestable(mark) && marked.none { mark in it.annotations } }) return false
            for (method in marked) {
                val shared = method.access and (Opcodes.ACC_PUBLIC or Opcodes.ACC_PROTECTED) != 0
                // Two of one name and package-private may be two tests, where one row would stand for both.
                if (tests.put(method.signature, shared)?.let { !it || !shared } == true) return false
            }
            for (member in shape.members) {
                val nested = shape(member) ?: return false
                if (nested.classAnnotations.none { carries(it, NESTED) }) continue
                if (!nested.inner) return false
                if (!recorded("$runsAs$" + member.substringAfterLast('$'), nested, ids, depth + 1)) return false
            }
            shape.supertypes.filterTo(open, seen::add)
        }
        return tests.keys.all { ids.has(runsAs, it) }
    }

    /** The files of the class path, those a jar's manifest names included. */
    val files: List<File> get() = opened

    /** Why the tests here are not Jupiter's alone, of a JUnit whose rules were checked; null when they are. */
    fun isNoKnownJUnit(): String? = engines.firstOrNull { it !in JUPITER_ALONE }?.let { "$it finds tests by its own rules" }
        ?: JUnitTypes.unknown(entries.filterIsInstance<Jar>().mapNotNull(Jar::ofJUnit))

    /**
     * What the class path holds that JUnit, or the JVM, may run though no test and no container starts, but for
     * yoriwake's own and the classes [QueryScan.declared] looks at; null for nothing. [junits] are the entries it found a
     * class of JUnit's packages in: one that does not say which JUnit it is may be any, or the build's own code.
     */
    fun runsUnstarted(junits: Set<File>): String? = (JUnitTypes.REFUSED_SERVICES + JUnitTypes.REFUSED_JDK_SERVICES).firstNotNullOfOrNull { service ->
        entries.firstNotNullOfOrNull { entry -> providers(entry, service).firstOrNull { !JUnitTypes.isInItsPackages(it) } }
            ?.let { "$it runs as a $service" }
    } ?: entries.filterIsInstance<Jar>().firstOrNull { it.unscanned }?.let { "${it.name} is an archive whose classes were not looked at" }
        ?: entries.firstOrNull { it.file in junits && (it as? Jar)?.ofJUnit() == null }
            ?.let { "${it.file.name} holds classes in JUnit's packages and does not say which JUnit it is" }

    /**
     * Whether an annotation on [own], a type above it or a class in either, or on a method of these, holds or defaults
     * to an enum's constant of the build's own. JUnit reads them to tell a test class from any other, and as a constant
     * is read its enum is initialised: code of the build's that no event tells of.
     */
    private fun readsAnEnumOfItsOwn(own: Shape): Boolean {
        val types = hashSetOf(own.name)
        val around = ArrayDeque(listOf(own))
        val seen = HashSet<String>()
        val open = ArrayDeque<String>()
        val enums = HashSet<String>()
        while (around.isNotEmpty()) {
            val shape = around.removeFirst()
            enums += shape.values.enums
            (shape.classAnnotations + shape.methods.flatMap { it.annotations } + shape.values.held).filterTo(open, seen::add)
            (shape.supertypes + shape.members).filter { types.add(it) && !isJdk(it) }.mapNotNullTo(around, ::shape)
        }
        while (open.isNotEmpty()) {
            val next = open.removeFirst()
            if (next == JUNITS_OWN_LABEL || JUnitTypes.isInItsPackages(next) || isJdk(next)) continue
            // Java leaves out an annotation whose class is not there.
            val annotation = shape(next) ?: continue
            enums += annotation.values.enums + annotation.defaults.enums
            (annotation.classAnnotations + annotation.values.held + annotation.defaults.held).filterTo(open, seen::add)
        }
        return enums.any { enum -> entries.firstOrNull { it.read("$enum.class") != null }?.builtHere == true }
    }

    private fun providers(entry: Entry, service: String): List<String> =
        entry.read("META-INF/services/$service")?.decodeToString().orEmpty().lineSequence()
            .map { it.substringBefore('#').trim() }.filter(String::isNotEmpty).toList()

    /** Whether [annotation] is [wanted] or carries it; true when that cannot be read. */
    private fun carries(annotation: String, wanted: String): Boolean {
        val seen = hashSetOf(annotation)
        val open = ArrayDeque(seen)
        while (open.isNotEmpty()) {
            val next = open.removeFirst()
            if (next == wanted) return true
            if (next == JUNITS_OWN_LABEL || isJdk(next)) continue
            val shape = shape(next) ?: return true
            shape.annotations.filterTo(open, seen::add)
        }
        return false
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
        val file: File
        fun read(path: String): ByteArray?

        /** Whether the build itself, or one beside it, may make it: a directory, or a jar Gradle did not download. */
        val builtHere: Boolean
    }

    private class Directory(override val file: File) : Entry {
        override fun read(path: String) = File(file, path).takeIf(File::isFile)?.readBytes()
        override val builtHere get() = true
        override fun close() {}
    }

    private class Jar(private val jar: JarFile, override val file: File) : Entry {
        val name: String get() = file.name

        /** Whether [QueryScan] passes it over by its name, where a JVM reads it all the same. */
        val unscanned: Boolean get() = !name.endsWith(".jar") && !name.endsWith(".zip")

        override val builtHere get() = jar.name.replace(File.separatorChar, '/').let { "/modules-2/files-2.1/" !in it }

        /** The name and version of JUnit's own jar, as its manifest tells; null for any other. */
        fun ofJUnit(): Pair<String, String>? {
            val main = jar.manifest?.mainAttributes ?: return null
            if (main.getValue("Implementation-Vendor") != "junit.org") return null
            return main.getValue("Implementation-Title").orEmpty() to main.getValue("Implementation-Version").orEmpty()
        }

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
        Jar(JarFile(file, false, ZipFile.OPEN_READ, Runtime.version()), file)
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
        /** Those of [annotations] on the class itself. */
        val classAnnotations: Set<String>,
        val methods: List<Method>,
        /** What the annotations of the class and its methods hold. */
        val values: Values,
        /** What an annotation's own methods default to, which is read where it is used. */
        val defaults: Values,
    ) {
        /** The enums whose constants an annotation holds, and the annotations it holds in turn. */
        class Values : AnnotationVisitor(Opcodes.ASM9) {
            val enums = HashSet<String>()
            val held = HashSet<String>()

            override fun visitEnum(name: String?, descriptor: String, value: String) {
                enums += Type.getType(descriptor).internalName
            }

            override fun visitArray(name: String?) = this

            override fun visitAnnotation(name: String?, descriptor: String): AnnotationVisitor {
                held += Type.getType(descriptor).internalName
                return this
            }
        }

        /** [signature] is its name and parameter types, as Jupiter writes them in a test's id. */
        class Method(val signature: String, val access: Int, val annotations: Set<String>)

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
            private val classAnnotations = HashSet<String>()
            private val methods = ArrayList<Method>()
            private val values = Values()
            private val defaults = Values()
            private var suite = false
            private var enclosed = false
            private var staticMember = false

            fun shape() = Shape(
                name, access and Opcodes.ACC_ABSTRACT != 0, enclosed && !staticMember, supertypes, members, annotations, suite,
                classAnnotations, methods, values, defaults,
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

            override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                if (visible) classAnnotations += Type.getType(descriptor).internalName
                seen(descriptor, visible)
                return values.takeIf { visible }
            }

            override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?) =
                object : FieldVisitor(Opcodes.ASM9) {
                    override fun visitAnnotation(descriptor: String, visible: Boolean) = seen(descriptor, visible)
                }

            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?): MethodVisitor {
                if (name == "suite" && descriptor.startsWith("()")) suite = true
                val own = HashSet<String>()
                methods += Method(name + Type.getArgumentTypes(descriptor).joinToString(", ", "(", ")", transform = ::nameOf), access, own)
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                        if (visible) own += Type.getType(descriptor).internalName
                        seen(descriptor, visible)
                        return values.takeIf { visible }
                    }

                    override fun visitAnnotationDefault() = defaults
                }
            }
        }
    }

    private companion object {
        /** On JUnit's own types, an extension's interface included; its jar is not on a test's class path. */
        const val JUNITS_OWN_LABEL = "org/apiguardian/api/API"
        /** As `Class.getName` gives it, an array by its descriptor. */
        fun nameOf(type: Type): String = if (type.sort == Type.ARRAY) type.descriptor.replace('/', '.') else type.className

        const val NESTED = "org/junit/jupiter/api/Nested"
        const val CLASS_TEMPLATE = "org/junit/jupiter/api/ClassTemplate"

        /** Past it a nested class extends the one around it, which Jupiter refuses. */
        const val MOST_NESTED = 20
        const val JUNIT3_TEST_CASE = "junit/framework/TestCase"

        /** The engines whose way of finding tests [reachesATest] covers. */
        val ENGINES_FOLLOWED = setOf(
            "org.junit.jupiter.engine.JupiterTestEngine",
            "org.junit.vintage.engine.VintageTestEngine",
            "org.junit.platform.suite.engine.SuiteTestEngine",
        )

        /** The one engine whose tests [allRecorded] tells by their classes. */
        val JUPITER_ALONE = setOf("org.junit.jupiter.engine.JupiterTestEngine")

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
