package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests.Match

/**
 * A component's text in a record, and the secrets in it: each is a component of its own, and the
 * digest of the rest holds only its name where it stood.
 */
internal object SecretParts {

    /** The name of such a component starts with it, then the component the secret was in, `/` and the secret's name. */
    const val PREFIX = "secret:"

    /** The component [secret], one of these, was in. */
    fun ownerOf(secret: String): String = secret.removePrefix(PREFIX).substringBeforeLast('/')

    /** A [file]'s name is its path; in any other name a `/` is written so that [ownerOf] still finds the last one. */
    fun nameOf(component: String, name: String, file: Boolean = false) =
        "$PREFIX$component/" + if (file) name else name.replace("/", "%2F")

    /** The parts of one name in a text, in order. */
    private class Part(val file: Boolean) {
        val values = mutableListOf<String>()
        var openEnded = false
        val value get() = values.joinToString("\u0000")
    }

    private fun split(
        component: String,
        text: NamedText,
        normalize: (String) -> String,
        secret: (NamedText.Span) -> String?,
        left: (NamedText.Span) -> Boolean = { false },
    ): Pair<String, Map<String, Part>> {
        val parts = sortedMapOf<String, Part>()
        val rest = NamedText.mask(text.text, text.spans, secret, left) { span, name, value ->
            // A file's path outside the root holds the user's home.
            val normalized = normalize(name)
            val part = parts.getOrPut(nameOf(component, normalized, span.file)) { Part(span.file) }
            part.values += if (span.file) value else normalize(value)
            part.openEnded = part.openEnded || span.openEnded
            // Named, so that two secrets that change places are a change.
            "\u0001$normalized\u0001"
        }
        return normalize(rest) to parts
    }

    /**
     * What a record holds of [text] as [component], and of the secrets [protection] keeps apart from it.
     * [told] when the whole is already reported as guessable: a name found inside may be a piece of it.
     * [known] when a run compares the component with no setting on; see [ValueDigests.Protection.secretName].
     */
    fun record(
        component: String, text: NamedText, salt: ByteArray, protection: ValueDigests.Protection, told: Boolean = false,
        known: Boolean = true, normalize: (String) -> String,
    ): Map<String, String> {
        val (rest, parts) = split(
            component, text, normalize, { protection.hide(it.names, it.file, known) }, { !told && protection.left(it.names, it.file) },
        )
        return parts.mapValues { (name, part) ->
            if (part.file) protection.fileForm(salt, name, part.value) else protection.form(salt, name, part.value, part.openEnded)
        } + (component to EnvironmentFingerprint.digest(salt, component, rest))
    }

    /**
     * How [text] and the secrets in it compare with [recorded]. The text leaves out the secrets the
     * record holds apart from it, and no other, so one recorded whole is compared whole.
     */
    fun compare(
        component: String, text: NamedText, recorded: Map<String, String>, salt: ByteArray, key: String?, normalize: (String) -> String,
    ): Map<String, Match> {
        val (rest, parts) = split(component, text, normalize, { span ->
            span.names.firstOrNull { nameOf(component, normalize(it), span.file) in recorded }
        })
        return parts.mapValues { (name, part) ->
            val form = recorded.getValue(name)
            when {
                part.file -> ValueDigests.compareFile(form, salt, key, name, part.value)
                // Recorded as set alone, and now with text after it that may not be the secret's.
                part.openEnded && ValueDigests.isWithheld(form) && part.value.isNotEmpty() -> Match.UNTOLD
                else -> ValueDigests.compare(form, salt, key, name, part.value)
            }
        } + (component to (recorded[component]?.let { ValueDigests.compare(it, salt, key, component, rest) } ?: Match.DIFFERENT))
    }
}
