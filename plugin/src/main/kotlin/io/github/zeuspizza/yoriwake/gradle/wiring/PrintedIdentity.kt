package io.github.zeuspizza.yoriwake.gradle.wiring

import org.gradle.api.DomainObjectCollection
import org.gradle.internal.snapshot.impl.ImplementationValue
import java.io.File
import java.net.URI
import java.net.URL
import java.nio.file.Path

/** [contentOf] a value that has none of its own. */
internal val NO_CONTENT = Any()

/** What follows a type's name in `Type@1a2b3c`. A host, as in `git@abcdef.example.com`, goes on after it. */
private val HASH = Regex("""@([0-9a-f]{1,8})(?![.-]?\w)""")

/** What Gradle wraps a nested input in, such as a test task's `options`; its text is `(Type) Type@1a2b3c`. */
private const val NESTED_INPUT = "org.gradle.internal.snapshot.impl.ImplementationValue"

/**
 * What a build edit is compared by in [value], an input of a test task, or [NO_CONTENT]. An object that prints
 * as `Type@1a2b3c`, with its identity hash, prints otherwise in every build with nothing changed, so it is left
 * out, of a collection too. An array prints like one and has content: its elements.
 *
 * The object itself is asked first, since its hash prints with one digit as well as with eight, and a short one
 * in a text may be a value of the build's, such as `user@1a`.
 */
internal fun contentOf(value: Any?, identityHash: (Any) -> Int = System::identityHashCode): Any? {
    fun printsIdentity(it: Any, text: String) = text == "${it.javaClass.name}@${Integer.toHexString(identityHash(it))}"
    fun within(held: Any?) = if (held === value) held else contentOf(held, identityHash)
    return when {
        value == null || value is File || value is Path || value is URI || value is URL -> value
        value.javaClass.isArray -> List(java.lang.reflect.Array.getLength(value)) { within(java.lang.reflect.Array.get(value, it)) }.withContent()
        // By name first: a Gradle without the class must not fail here.
        value.javaClass.name == NESTED_INPUT -> {
            val nested = (value as ImplementationValue).value
            within(nested).let { if (it === nested) value else it }
        }
        // Not Gradle's own containers: going through one creates what the build declared lazily.
        value is Collection<*> && value !is DomainObjectCollection<*> -> {
            val given = value.toList()
            val held = given.map(::within)
            when {
                held.indices.all { held[it] === given[it] } && !printsIdentity(value, value.toString()) -> value
                // Its order may come from the identity hashes themselves.
                value is Set<*> -> held.withContent().sortedBy { it.toString() }
                else -> held.withContent()
            }
        }
        value is Map<*, *> -> {
            val given = value.entries.map { it.key to it.value }
            val held = given.map { (key, of) -> within(key) to within(of) }
            if (held.indices.all { held[it].first === given[it].first && held[it].second === given[it].second } && !printsIdentity(value, value.toString())) value
            else held.filter { it.first !== NO_CONTENT && it.second !== NO_CONTENT }.map { (key, of) -> "$key=$of" }.sorted()
        }
        // One text, asked for once: a Groovy string may compute it anew each time.
        value is CharSequence -> value.toString().let { if (namesObject(it, bareName = false)) NO_CONTENT else it }
        else -> value.toString().let { if (printsIdentity(value, it) || namesObject(it, bareName = true)) NO_CONTENT else value }
    }
}

private fun List<Any?>.withContent() = filter { it !== NO_CONTENT }

/**
 * Whether [text] holds `Type@1a2b3c`, where only what stands before the `@` tells it from a value such as
 * `user@1a2b3c`: a class name with its package, a nested or generated class, or an array. The name of a class
 * without a package counts only with [bareName]: in a string of the build's, `Admin@12345` may be a password.
 * A class of Gradle's own making is told at any length, any other from five digits.
 */
private fun namesObject(text: String, bareName: Boolean): Boolean = HASH.findAll(text).any { hash ->
    val end = hash.range.first
    var start = end
    while (start > 0 && text[start - 1].let { it.isLetterOrDigit() || it in "_$/.;" }) start--
    val type = text.substring(start, end)
    val named = '/' !in type && type.substringAfterLast('.').firstOrNull()?.isUpperCase() == true
    // `[I`, `[LType;`.
    val array = text.getOrNull(start - 1) == '[' && (type.length == 1 || type.endsWith(";"))
    type.endsWith("_Decorated") || hash.groupValues[1].length >= 5 &&
        ('$' in type || named && (bareName || '.' in type || array))
}
