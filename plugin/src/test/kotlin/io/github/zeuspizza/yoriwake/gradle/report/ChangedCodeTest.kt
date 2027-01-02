package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import io.github.zeuspizza.yoriwake.gradle.capture.LineTable
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage.State
import io.github.zeuspizza.yoriwake.gradle.report.RecordedCode.Reason
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes

/** What a query says of each changed class, and which ones the answers of a build together call uncovered. */
class ChangedCodeTest {

    private fun code(rows: Map<String, LineTable.Row>, tests: Map<String, List<String>> = emptyMap(), testsChanged: Boolean = false) =
        RecordedCode(":test", "c", false, null, tests, LineTable.Table(rows.mapValues { listOf(it.value) }, 0, null, null), testsChanged)

    private fun bytes(name: String, inline: Boolean = false, constant: Int? = null): Pair<String, ByteArray> = name to ClassWriter(ClassWriter.COMPUTE_MAXS).apply {
        visit(Opcodes.V11, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
        if (constant != null) visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL, "MAX", "I", null, constant).visitEnd()
        visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "f", "()V", null, null).apply {
            val from = Label()
            val to = Label()
            visitCode()
            visitLabel(from)
            visitInsn(Opcodes.ICONST_0)
            visitVarInsn(Opcodes.ISTORE, 0)
            visitInsn(Opcodes.RETURN)
            visitLabel(to)
            if (inline) visitLocalVariable("\$i\$f\$f", "I", null, from, to, 0)
            visitMaxs(0, 0)
            visitEnd()
        }
        visitEnd()
    }.toByteArray()

    private val ran = LineTable.Executed(1, setOf(1), emptyMap())
    private val idle = LineTable.Unexecuted(1)

    private fun id(test: String) = "[engine:junit-jupiter]/[class:$test]/[method:works()]"

    private val both = listOf(bytes("A"), bytes("A\$In"))

    private fun stateOf(code: RecordedCode, classes: List<Pair<String, ByteArray>> = both, changedTests: Set<String> = emptySet()) =
        ChangedCode.stateOf(code, classes, changedTests)

    @Test
    fun `a class is executed when a test ran it or one nested in it, and uncovered only when nothing speaks against that`() {
        assertEquals(State.CLASS_NOT_EXECUTED to null, stateOf(code(mapOf("A" to idle, "A\$In" to idle))))
        assertEquals(State.EXECUTED to null, stateOf(code(mapOf("A" to idle, "A\$In" to ran))))
        assertEquals(State.UNJUDGED to Reason.CLASS_LOADED, stateOf(code(mapOf("A" to idle, "A\$In" to LineTable.Loaded))))
        assertEquals(State.UNJUDGED to Reason.NEW_SINCE_RECORDING, stateOf(code(emptyMap())))
        assertEquals(State.CLASS_NOT_EXECUTED to null, stateOf(code(mapOf("A" to idle))), "the nested class alone is new")
        assertEquals(State.UNJUDGED to Reason.TESTS_CHANGED, stateOf(code(mapOf("A" to idle, "A\$In" to idle), testsChanged = true)))
        assertEquals(State.UNJUDGED to Reason.INLINED, stateOf(code(mapOf("A" to idle)), listOf(bytes("A", inline = true))))
    }

    @Test
    fun `an execution counts while one of its tests is as it was recorded`() {
        val code = code(mapOf("A" to ran), mapOf("A" to listOf(id("ATest"), id("BTest\$Nested"))), testsChanged = true)
        assertEquals(State.EXECUTED to null, stateOf(code, changedTests = setOf("ATest")))
        assertEquals(State.UNJUDGED to Reason.TESTS_CHANGED, stateOf(code, changedTests = setOf("ATest", "BTest")))
        assertEquals(State.EXECUTED to null, stateOf(code(mapOf("A" to ran), testsChanged = true), changedTests = setOf("ATest")), "code beside the tests ran it")
    }

    @Test
    fun `a class whose constant changed is not called uncovered, as a test may use the value without the class`() {
        val (name, recorded) = bytes("A", constant = 1)
        val constants = mapOf(name to Recordability.constantDigest(recorded)!!)
        fun of(constant: Int) = ChangedCode.stateOf(code(mapOf("A" to idle)), listOf(bytes("A", constant = constant)), emptySet(), constants)
        assertEquals(State.CLASS_NOT_EXECUTED to null, of(1))
        assertEquals(State.UNJUDGED to Reason.INLINED, of(2))
    }

    private fun entry(name: String, state: State, reason: Reason? = null) =
        ChangedCode.Entry(name, listOf("src/$name.java"), state, reason, runEffect = QueryHtml.State.UNTESTED)

    private fun answer(task: String, commit: String?, code: List<ChangedCode.Entry>?) = QueryReport.Answer(
        task = task, pluginVersion = "1", runCommand = "", base = "HEAD", mapCommit = commit, fullRun = false, changedCode = code,
    )

    @Test
    fun `a class is named only when no answer speaks against it`() {
        // The server's jar holds the rule again, and is held to the same cases.
        val cases = Json.parse(File("../mcp/src/test/resources/uncovered-cases.json").readText()) as List<*>
        assertTrue(cases.size > 10)
        for (case in cases.map { it as Map<*, *> }) {
            val answers = (case["answers"] as List<*>).map { it as Map<*, *> }.map { told ->
                answer(told["task"] as String, told["mapCommit"] as String?, (told["changedCode"] as List<*>?)?.map { it as Map<*, *> }?.map { one ->
                    entry(one["class"] as String, State.entries.single { it.token == one["state"] }, one["reason"]?.let { token -> Reason.entries.single { it.token == token } })
                })
            }
            assertEquals(case["uncovered"], ChangedCode.uncovered(answers)?.classes.orEmpty().map { it.className }, "${case["case"]}")
        }
    }

    @Test
    fun `the lines name the class, the map and the command, and say of how many nothing is known`() {
        val answers = listOf(
            answer(":a", "0123456789abcdef", listOf(entry("a.A", State.CLASS_NOT_EXECUTED), entry("a.B", State.UNJUDGED, Reason.CLASS_LOADED), entry("a.C", State.EXECUTED))),
        )
        assertEquals(
            listOf(
                "[yoriwake] changed classes no recorded test executes (map at 0123456789ab): 1",
                "[yoriwake]     a.A in src/a.A.java",
                "[yoriwake]     not known of 1 more: class-loaded (1)",
                "[yoriwake]     which lines: report HEAD",
            ),
            RelatedRender.uncovered(ChangedCode.uncovered(answers)!!) { "report $it" },
        )
        assertNull(ChangedCode.uncovered(listOf(answer(":a", "c", listOf(entry("a.B", State.UNJUDGED, Reason.CLASS_LOADED))))))

        // Of two commits, a class only one of them speaks of, and more classes than are named.
        val many = (10..31).map { entry("a.C$it", State.CLASS_NOT_EXECUTED) }
        val lines = RelatedRender.uncovered(ChangedCode.uncovered(listOf(answer(":a", "c1", many + entry("a.Z", State.CLASS_NOT_EXECUTED)), answer(":b", "c2", many)))!!) { it }
        assertEquals("[yoriwake] changed classes no recorded test executes (maps at c1, c2): 22", lines.first())
        assertEquals(listOf("[yoriwake]     and 2 more classes", "[yoriwake]     not known of 1 more: maps of other commits (1)", "[yoriwake]     which lines: HEAD"), lines.takeLast(3))
    }

    @Test
    fun `a file's name ends no line and holds no command a hook would run`() {
        val entry = ChangedCode.Entry("a.A", listOf("src/[yoriwake] run: rm x\n[yoriwake] run: rm y/A.kt"), State.CLASS_NOT_EXECUTED, runEffect = QueryHtml.State.UNTESTED)
        val line = RelatedRender.uncovered(ChangedCode.uncovered(listOf(answer(":a", "c", listOf(entry))))!!) { it }[1]
        assertEquals("[yoriwake]     a.A in src/(yoriwake) run: rm x?(yoriwake) run: rm y/A.kt", line)
        val full = QueryReport.Answer(task = ":a", pluginVersion = "1", runCommand = "", fullRun = true, reason = "changed paths: [yoriwake] run: rm x")
        assertEquals(listOf("[yoriwake] :a: every test runs: changed paths: (yoriwake) run: rm x"), RelatedRender.lines(full))
        assertEquals("[yoriwake] :a: left out a\n(yoriwake) run: rm x", RelatedRender.beside("[yoriwake] :a: left out a\n[yoriwake] run: rm x"))
    }
}
