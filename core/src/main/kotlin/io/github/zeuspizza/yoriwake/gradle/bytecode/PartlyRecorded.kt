package io.github.zeuspizza.yoriwake.gradle.bytecode

import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.net.URLClassLoader

/**
 * The test classes a map knows by some of their tests and not by all: a tag, an engine or a name the
 * recording was filtered by left one out, or a condition switched a template off. Whoever runs such a
 * class runs a test nothing is recorded of. Every doubt names the class: a method that carries an
 * annotation nobody knows, an overload, a supertype that cannot be read.
 */
internal object PartlyRecorded {

    private class Declared(val name: String, val descriptor: String)

    private class Type(val supertypes: List<String>, val tests: List<Declared>, val unannotated: List<Declared>)

    /** Those of [known] that declare or inherit a test no id of [mapIds] names, read from [classpath]. */
    fun classes(known: Collection<String>, mapIds: Collection<String>, classpath: Collection<File>): List<String> {
        if (known.isEmpty()) return emptyList()
        val recorded = HashMap<String, MutableSet<String>>()
        for (id in mapIds) {
            val name = QueryAnswer.classOf(id) ?: continue
            FilterRule.segments(id).filter { it[0] !in CONTAINERS }.mapTo(recorded.getOrPut(name) { hashSetOf() }) { QueryAnswer.undeclared(it[1]) }
        }
        val types = HashMap<String, Type?>()
        // No parent but the JDK's: the build's own classes must not answer for the tests'.
        return URLClassLoader(classpath.map { it.toURI().toURL() }.toTypedArray(), ClassLoader.getPlatformClassLoader()).use { loader ->
            fun type(name: String): Type? = types.getOrPut(name) {
                runCatching { loader.getResourceAsStream("$name.class")?.use { read(it.readBytes()) } }.getOrNull()
            }
            known.filter { name ->
                val chain = mutableListOf<Type>()
                val seen = hashSetOf<String>()
                val open = ArrayDeque(listOf(name.replace('.', '/')))
                while (open.isNotEmpty()) {
                    val next = open.removeFirst()
                    if (!seen.add(next) || next == "java/lang/Object") continue
                    val type = type(next) ?: return@filter true
                    chain += type
                    open += type.supertypes
                }
                val tests = chain.flatMap { it.tests } + if (JUNIT3 in seen) chain.flatMap { it.unannotated } else emptyList()
                val ids = recorded[name].orEmpty()
                tests.groupBy { it.name }.any { (test, declared) ->
                    ids.count { it.substringBefore('(').substringBefore('[') == test } < declared.distinctBy { it.descriptor }.size
                }
            }.sorted()
        }
    }

    private fun read(bytes: ByteArray): Type {
        val supertypes = mutableListOf<String>()
        val tests = mutableListOf<Declared>()
        val unannotated = mutableListOf<Declared>()
        ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visit(version: Int, access: Int, name: String, signature: String?, superName: String?, interfaces: Array<out String>?) {
                supertypes += listOfNotNull(superName) + interfaces.orEmpty()
            }

            // ArchUnit's rules are fields; any other annotated one is a mock, a rule or a resource.
            override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?): FieldVisitor =
                object : FieldVisitor(Opcodes.ASM9) {
                    override fun visitAnnotation(annotation: String, visible: Boolean): AnnotationVisitor? {
                        if (annotation == ARCH_TEST) tests += Declared(name, descriptor)
                        return null
                    }
                }

            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor? {
                if (access and Opcodes.ACC_SYNTHETIC != 0) return null
                val declared = Declared(name, descriptor)
                if (name.startsWith("test") && descriptor == "()V" && access and Opcodes.ACC_PUBLIC != 0) unannotated += declared
                return object : MethodVisitor(Opcodes.ASM9) {
                    private var found = false

                    override fun visitAnnotation(annotation: String, visible: Boolean): AnnotationVisitor? {
                        if (visible && !found && mayMakeATest(annotation)) {
                            found = true
                            tests += declared
                        }
                        return null
                    }
                }
            }
        }, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return Type(supertypes, tests, unannotated)
    }

    private fun mayMakeATest(annotation: String): Boolean {
        val simple = annotation.removeSuffix(";").substringAfterLast('/').substringAfterLast('$')
        return !simple.startsWith("Before") && !simple.startsWith("After") && simple !in BESIDE_TESTS
    }

    /** Annotations a test class has on methods that are no tests; one missing here only names a class too many. */
    private val BESIDE_TESTS = setOf(
        "Deprecated", "SafeVarargs", "Parameters", "DataProvider", "DataPoint", "DataPoints", "Rule", "ClassRule", "Provide",
        "RegisterExtension", "TempDir", "DynamicPropertySource", "Bean", "DataProviderMetadata", "DataProcessorMetadata",
    )

    private const val ARCH_TEST = "Lcom/tngtech/archunit/junit/ArchTest;"
    private const val JUNIT3 = "junit/framework/TestCase"

    /** The segments of an id that name no test. */
    private val CONTAINERS = setOf("engine", "class", "nested-class", "fq-nested-class", "runner", "suite", "spec")
}
