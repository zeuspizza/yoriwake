package io.github.zeuspizza.yoriwake.gradle.wiring

import org.gradle.api.Describable
import org.gradle.api.tasks.testing.Test
import java.io.File

/**
 * Which plugin, script or class added a task's action, for the reason a build edit is refused with
 * and the doctor. Gradle gives every action added without a name the same one, so the name alone
 * says nothing. Read through Gradle's internal action wrappers; it changes no decision.
 */
internal object ActionOrigin {

    /** The names Gradle gives any action added without one, and the one that stands for none. */
    private val UNNAMED = setOf(UNNAMED_DO_FIRST, "Execute doLast {} action", "Execute unnamed action", NAMELESS_ACTION)

    private const val JACOCO_PLUGIN = "org.gradle.testing.jacoco."

    /**
     * [name], the action of [test] no rule trusts, with what added it when Gradle tells and [name] is
     * one it gives any action: `Execute doFirst {} action, from build file 'build.gradle'`, or
     * `..., from class Build_gradle`. Of several of one name, the first that is not [trusted].
     */
    fun named(test: Test, name: String, rootDir: File, trusted: (Any) -> Boolean): String {
        if (name !in UNNAMED) return name
        val candidates = test.actions.filter { ((it as? Describable)?.displayName ?: NAMELESS_ACTION) == name && !trusted(it) }
        // One unnamed `doFirst` is trusted by count alone, as JaCoCo's, so the one past the count can be
        // JaCoCo's while the build's was taken for it.
        val action = candidates.firstOrNull { !isJacocoAction(it) } ?: candidates.firstOrNull() ?: return name
        return of(action, rootDir)
    }

    /** [action]'s name, with what added it when Gradle tells and the name is one it gives any action. */
    fun of(action: Any, rootDir: File): String {
        val name = (action as? Describable)?.displayName ?: NAMELESS_ACTION
        return if (name !in UNNAMED) name else origin(action, rootDir)?.let { "$name, from $it" } ?: name
    }

    /** The name of the class that holds [action]'s code; null when it cannot be read. */
    fun codeOf(action: Any): String? = code(action)?.javaClass?.name

    private fun isJacocoAction(action: Any): Boolean = codeOf(action)?.startsWith(JACOCO_PLUGIN) == true

    /** `build file '...'`, `plugin '...'` or `class ...`; null when nothing can be read. */
    private fun origin(action: Any, rootDir: File): String? =
        source(action)?.let { withoutPlace(it, rootDir) }?.takeUnless { "://" in it } ?: code(action)?.let { "class " + classBehind(it.javaClass.name) }

    /** How Gradle names the script or plugin that was being applied, which it keeps for a Groovy closure only. */
    private fun source(action: Any): String? = runCatching {
        val application = action.field("application")
        val source = application.javaClass.getMethodOn("getSource").invoke(application)
        (source.javaClass.getMethodOn("getDisplayName").invoke(source) as Describable).displayName.takeIf(String::isNotBlank)
    }.getOrNull()

    /** The object holding the action's code: the closure, lambda or action Gradle wraps; the action itself unwrapped. */
    private fun code(action: Any): Any? =
        runCatching { action.field("closure") }.getOrNull()
            ?: runCatching { action.field("action") }.getOrNull()?.let { runCatching { it.field(GROOVY_CLOSURE) }.getOrNull() ?: it }
            ?: action.takeIf { it !is Describable }

    /** Where Gradle's own action around a closure keeps it, as for Groovy's `doFirst('name') {}`. */
    private const val GROOVY_CLOSURE = "configureClosure"

    private fun Any.field(name: String): Any =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    /** The public method [name], whose class need not be public. */
    private fun Class<*>.getMethodOn(name: String) = getMethod(name).apply { isAccessible = true }

    /**
     * The class a person wrote, of [name]: a lambda's, closure's or anonymous class's name begins
     * with it (`Build_gradle$3$1`, `com.acme.FooPlugin$$Lambda/0x1f`, `build_4x$_run_closure1`).
     */
    fun classBehind(name: String): String = name.removeSuffix("_Decorated").replace(GENERATED, "").ifEmpty { name }

    private val GENERATED = Regex("""\$+(?:Lambda|[a-z0-9_]).*""")

    /**
     * [display] with a script's place as the build knows it: relative to [rootDir], and the file's name
     * alone for one outside it or behind a URL, which can hold a user or a token.
     */
    fun withoutPlace(display: String, rootDir: File): String = QUOTED.replace(display) { "'" + place(it.groupValues[1], rootDir) + "'" }

    private val QUOTED = Regex("'(.*)'")
    private val URL = Regex("[A-Za-z][A-Za-z0-9+.-]+:.*")
    private val SCRIPT_NAME = Regex("""[\w.-]+\.gradle(?:\.kts)?""")

    private fun place(name: String, rootDir: File): String {
        // Any other part of a URL can be the secret, its last segment without a script's name included.
        if (URL.matches(name)) return name.split('?', '#', ';').first().substringAfterLast('/').takeIf(SCRIPT_NAME::matches) ?: "a URL"
        val root = rootDir.absoluteFile.normalize()
        // Gradle gives a script beside the build relative to it, by `..`.
        val script = (File(name).takeIf(File::isAbsolute) ?: File(root, name)).normalize()
        return if (script.startsWith(root)) script.relativeTo(root).invariantSeparatorsPath else script.name
    }
}
