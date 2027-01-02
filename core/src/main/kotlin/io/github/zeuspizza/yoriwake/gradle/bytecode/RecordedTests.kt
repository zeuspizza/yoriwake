package io.github.zeuspizza.yoriwake.gradle.bytecode

import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import java.io.File

/** The tests a map knows, all of them Jupiter's: by the class each runs as, its method and the parameter types. */
internal class RecordedTests private constructor(private val methods: Map<String, Set<String>>) {

    /** Whether the class [runsAs] (`a.b$C`) has a row of the method [signature] (`name(int, java.lang.String)`). */
    fun has(runsAs: String, signature: String): Boolean = methods[runsAs]?.contains(signature) == true

    companion object {
        private const val JUPITER = "[engine:junit-jupiter]/"
        private val METHODS = setOf("method", "test-template", "test-factory")
        private val DESCRIPTORS = setOf("module-info.class", "package-info.class")

        /**
         * Of [ids]; null when one is of another engine, or of a class template: which tests either finds, or
         * runs whatever a filter answers, only the test JVM tells.
         */
        fun of(ids: Collection<String>): RecordedTests? {
            val methods = HashMap<String, MutableSet<String>>()
            // The map keeps rows of its own too, which are no tests.
            for (id in ids.filter { it.startsWith("[engine:") }) {
                if (!id.startsWith(JUPITER) || "class-template" in id) return null
                val method = FilterRule.segments(id).firstOrNull { it[0] in METHODS }?.get(1) ?: continue
                methods.getOrPut(QueryAnswer.classOf(id) ?: return null, ::HashSet) += method
            }
            return RecordedTests(methods)
        }

        /** The first class of [testOutputs] that may hold a test [ids] lack a row of; null when none does. */
        fun unrecorded(testOutputs: Collection<File>, holders: TestHolders, ids: Collection<String>): String? {
            val recorded = of(ids) ?: return "a test whose engine or template finds its tests as it runs"
            for (output in testOutputs.filter(File::exists)) {
                if (!output.isDirectory || File(output, "module-info.class").exists()) return output.name
                output.walkTopDown().filter { it.isFile && it.name.endsWith(".class") && it.name !in DESCRIPTORS }.forEach { file ->
                    val name = file.relativeTo(output).invariantSeparatorsPath.removeSuffix(".class").replace('/', '.')
                    if (!holders.allRecorded(name, file.readBytes(), recorded)) return name
                }
            }
            return null
        }
    }
}
