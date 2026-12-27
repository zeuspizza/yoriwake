package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.ENVIRONMENT_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.ENVIRONMENT_FINGERPRINTS_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.ENV_READS_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.ENV_READ_WHOLE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.POSITIONS_FILE
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.PROPERTY_READS_FILE
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.Glob
import java.io.File
import java.io.Serializable
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The environment the test JVMs of a map were recorded in: the JDK, the OS and architecture, the
 * system properties the test task passes, and the time zone, the locale and the environment
 * variables a team lists. A map says which tests a change reaches under that environment; in
 * another one a test can take other paths, so a selecting run whose environment differs runs every
 * test and records the map again. Only ever adds full runs.
 *
 * Both sides are computed in the build's own JVM from the test task or Maven execution, before the
 * test JVM starts: whether a run captures is decided there, and a capture writes the fingerprint it
 * was compared against.
 * Values of system properties and variables are kept only as digests salted per map, those whose
 * name is secret as [ValueDigests] says.
 */
internal object EnvironmentFingerprint {

    /** Written by a capturing run before its test JVM starts, folded into the map by its decode. */
    const val PENDING_FILE = "environment.pending"

    /** 32 random bytes in hex, created by the first capture: the salt of every digest in the map. */
    const val SALT_FILE = "fingerprint-salt"

    /**
     * The variables every run compares: the JVM derives its default time zone and locale from them.
     * Unset, the machine's own settings decide, which only `zoneAndLocaleStrict` compares.
     */
    val FIXED_VARIABLES = listOf("LANG", "LC_ALL", "TZ")

    /**
     * Starts the component a recording under a strict setting writes for it, the setting's name after
     * it. A run without the setting does not compare it, and a map without it is no match for a run
     * with the setting: its recording did not look for what the setting looks for.
     */
    const val STRICT = "strict."

    /** A [STRICT] component's value when the setting found nothing. */
    const val NOTHING_FOUND = "none"

    /**
     * The reviewed Java agents a recording under `javaAgentStrict` started with. They are no gap, but
     * a test can depend on one being there, so a run under the setting compares them.
     */
    const val REVIEWED_AGENTS = STRICT + "reviewedAgents"

    private const val PROPERTY = "sys:"
    private const val VARIABLE = "env:"
    private const val JDK_VERSION = "jdk.version"
    private const val JDK_VENDOR = "jdk.vendor"
    private const val JDK_EXECUTABLE = "jdk.executable"
    private const val JDK_UNAVAILABLE = "jdk.unavailable"
    private const val OS_NAME = "os.name"
    private const val OS_ARCH = "os.arch"
    private const val ZONE = "tz.zone"
    private const val LOCALE = "locale"
    private const val JVM = "jvm:"

    /** Every argument of the test JVM that sets no system property, in order, under `jvmArgumentsStrict`. */
    const val JVM_ARGUMENTS = JVM + "arguments"

    /** Held by a record whose variables include those its tests read, under `environmentReadsStrict`. */
    private const val READS = "environment-reads"
    private const val COMPARED = "compared"

    /** Held by a record that was looked at again after the build's `doFirst` actions, under `doFirstEnvironmentStrict`. */
    private const val ACTIONS = "dofirst-environment"

    /** Before the name of a component those actions changed, with what they left: its value before them has no prefix. */
    const val AFTER_ACTIONS = "dofirst:"

    /** What stands for a component those actions took away. */
    private const val REMOVED = "removed"

    /** What stands for a property the recording set itself, so that what they made of it is not known. */
    private const val UNKNOWN = "not-known"

    /**
     * Starts a component every recording holds of where its test JVMs ran: what they take from the machine
     * and its user, whatever the build's settings are. No selecting run compares one, so another zone or
     * an operating system's update costs no full run; [checkPlace] does, before a map recorded in another
     * place is used. Each is kept under the clone's secret ([CloneSecret]), which the map does not hold: a
     * user's name is short, and the salt would let whoever reads the map confirm a guess.
     */
    private const val PLACE = "place."
    private const val PLACE_ZONE = PLACE + "zone"
    private const val PLACE_LOCALE = PLACE + "locale"

    /** Starts the form of a [PLACE] component only the clone's secret can recompute. */
    private const val OF_CLONE = "clone:"

    /** What a reason calls each [PLACE] component, and the names `secretNames` lists it by. */
    private val PLACES = linkedMapOf(
        PLACE_ZONE to Pair("the machine's time zone", listOf("user.timezone")),
        PLACE_LOCALE to Pair("the machine's locale", listOf("user.language", "user.country", "user.variant")),
    ) + listOf("os.version", "user.name", "user.home").associate { PLACE + it to Pair(it, listOf(it)) }

    /** The variables the JVM and its launcher take arguments from, compared under `jvmArgumentsStrict`. */
    val OPTION_VARIABLES = listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")

    /** Not secret, so stored and named as they are. */
    private val PLAIN = setOf(JDK_VERSION, JDK_VENDOR, JDK_EXECUTABLE, JDK_UNAVAILABLE, OS_NAME, OS_ARCH, ZONE, LOCALE)

    /** The components a setting adds to every recording made with it, so a map without one was made without it. */
    private val ADDED_BY = mapOf(JVM_ARGUMENTS to "jvmArgumentsStrict", READS to "environmentReadsStrict", ACTIONS to "doFirstEnvironmentStrict")

    /**
     * What the daemon sees of the test JVM before it starts: the launcher's runtime version and
     * vendor (null when it has no metadata), the executable the task names, the daemon's OS and
     * architecture, every argument the JVM starts with, and the task's environment. [plain] holds
     * components a host stores as they are, such as what its view compares that an older one did not.
     * [origins] says what a property's or variable's value was made from. [arguments] are the JVM's
     * without yoriwake's agent and JaCoCo's, which a selecting run starts with other options;
     * [argumentFiles] the files they name that are kept secret, by path, with a digest of their content;
     * [localeFrom] what decides the JVM's locale.
     */
    data class View(
        val jdkVersion: String?,
        val jdkVendor: String?,
        val executable: String?,
        val osName: String?,
        val osArch: String?,
        val jvmArgs: List<String>,
        val environment: Map<String, String>,
        val plain: Map<String, String> = emptyMap(),
        val origins: NamedText.Origins = NamedText.Origins.None,
        val arguments: List<String> = emptyList(),
        val argumentFiles: Map<String, String> = emptyMap(),
        val localeFrom: MachineDefaults.LocaleFrom = MachineDefaults.LocaleFrom.MACHINE,
    ) : Serializable {
        private companion object {
            private const val serialVersionUID = 1L
        }
    }

    /**
     * What a team configured, and the paths that differ between checkouts, runners and users; each
     * is replaced by a placeholder before a value is digested or stored. So is the build JVM's OS
     * version, which a value can carry (a User-Agent string, a banner): the fingerprint compares
     * the OS by name and architecture only, and runners of one pool differ in their kernel. A
     * version of two parts or fewer and only digits, such as `10.0`, stays as it is: it could as
     * well be a version of the build's own.
     */
    class Rules(
        private val systemPropertyIgnore: List<String>,
        private val environmentInclude: List<String>,
        val rootDir: String,
        gradleUserHome: String,
        userHome: String,
        osVersion: String? = System.getProperty("os.version"),
        val secretNames: List<String> = emptyList(),
        /** `jvmArgumentsStrict`. */
        val jvmArguments: Boolean = false,
        /** `zoneAndLocaleStrict`. */
        val zoneAndLocale: Boolean = false,
        /** `environmentReadsStrict`. */
        val environmentReads: Boolean = false,
        /** `doFirstEnvironmentStrict`. */
        val doFirstEnvironment: Boolean = false,
    ) : Serializable {
        // Longest first, so a checkout under the home directory is named as the checkout.
        private val placeholders: List<Pair<String, String>> = listOf(
            rootDir to "<root>", gradleUserHome to "<gradle-user-home>", userHome to "<home>",
        )
            .flatMap { (path, name) -> listOf(path, runCatching { File(path).canonicalPath }.getOrDefault(path)).map { it to name } }
            .filter { it.first.length > 1 }
            .distinct()
            .sortedByDescending { it.first.length }

        // A whole token only, so a longer version that starts with it is not cut in two; a period
        // that ends a sentence still ends the token.
        private val osVersionToken: Regex? = osVersion
            ?.takeIf { version -> version.any { !it.isDigit() && it != '.' } || version.count { it == '.' } >= 2 }
            ?.let { Regex("(?<![\\p{Alnum}._-])" + Regex.escape(it) + "(?![\\p{Alnum}_-]|\\.[\\p{Alnum}_-])") }

        fun normalize(value: String): String {
            val paths = placeholders.fold(value) { text, (path, name) -> text.replace(path, name) }
            return osVersionToken?.replace(paths, "<os-version>") ?: paths
        }

        /** How a recording stores each value. The key is read here, when it is used, and held by no task. */
        fun protection(key: String? = ValueDigests.key(), files: List<String> = secretNames) = ValueDigests.Protection(secretNames, key, files)

        /** Whether [name] is listed as secret or reads as one. */
        fun isSecret(name: String) = ValueDigests.looksSecret(name) || isListed(name)

        fun isListed(name: String) = secretNames.any { Glob.matches(it.trim(), name) }

        fun ignoresProperty(name: String) = systemPropertyIgnore.any { Glob.matches(it.trim(), name) }

        fun comparesVariable(name: String) = listsVariable(name) || jvmArguments && name in OPTION_VARIABLES

        /** Whether [name] is compared with no setting of its own on: every run compares it, or the build lists it. */
        fun listsVariable(name: String) = listsVariable(name, environmentInclude)

        /** The variables compared whether or not they are set: the fixed ones, those listed by name and, under `jvmArgumentsStrict`, those the JVM takes options from. */
        fun namedVariables(): Set<String> = (
            FIXED_VARIABLES + (if (jvmArguments) OPTION_VARIABLES else emptyList()) +
                environmentInclude.map(String::trim).filter { '*' !in it && it.isNotEmpty() && !ValueDigests.isKeyVariable(it) }
            ).toSortedSet()

        private companion object {
            private const val serialVersionUID = 1L
        }
    }

    /** Whether every run compares the variable [name] or [environmentInclude] lists it. */
    fun listsVariable(name: String, environmentInclude: List<String>) = !ValueDigests.isKeyVariable(name) &&
        (name in FIXED_VARIABLES || environmentInclude.any { Glob.matches(it.trim(), name) })

    /**
     * Why [names], listed under [property] by [owner], cannot be used, or null when each names
     * something and not everything: an empty entry or one of only `*` is refused.
     */
    fun invalidNames(names: List<String>, property: String, owner: String): String? {
        val entry = names.map(String::trim).firstOrNull { entry -> entry.isEmpty() || entry.all { it == '*' } } ?: return null
        val problem = if (entry.isEmpty()) "names nothing" else "matches every name"
        return "[yoriwake] $owner: $property holds '$entry', which $problem. List names, in which `*` matches any characters."
    }

    /** One fingerprint, and the property names an ignore entry left out of it. */
    class Computed(val components: Map<String, String>, val ignored: List<String>)

    sealed class Verdict {
        object Matches : Verdict() {
            override fun toString() = "Matches"
        }

        /** [component] is the first that differs; [reason] names it, and only plain values. */
        data class Changed(val component: String, val reason: String) : Verdict()

        data class Unrecorded(val reason: String) : Verdict()
    }

    class Check(val verdict: Verdict, val ignored: List<String> = emptyList())

    /** What [view] holds: [plain] components as they are stored, [values] as they are, null for a variable that is unset. */
    private class Seen(val plain: Map<String, String>, val values: Map<String, NamedText?>, val ignored: List<String>)

    private fun see(view: View, rules: Rules, machine: MachineDefaults): Seen {
        val components = sortedMapOf<String, String>(ORDER)
        val values = sortedMapOf<String, NamedText?>(ORDER)
        when {
            view.jdkVersion != null || view.jdkVendor != null -> {
                components[JDK_VERSION] = view.jdkVersion ?: "unknown"
                components[JDK_VENDOR] = view.jdkVendor ?: "unknown"
            }
            view.executable != null -> components[JDK_EXECUTABLE] = rules.normalize(view.executable)
            else -> components[JDK_UNAVAILABLE] = "-"
        }
        components[OS_NAME] = view.osName ?: "unknown"
        components[OS_ARCH] = view.osArch ?: "unknown"
        components.putAll(view.plain)
        if (rules.zoneAndLocale) {
            machine.zoneOf(view, rules::isListed)?.let { components[ZONE] = it }
            machine.localeOf(view, rules::isListed)?.let { components[LOCALE] = it }
        }
        val ignored = sortedSetOf<String>()
        // A name given more than once is compared by every value it is given. Which one a test sees
        // cannot be told from the order: Gradle lists the properties it sets first, ahead of
        // `jvmArgs` and their argument files, and sets them in the test JVM after it starts.
        val properties = LinkedHashMap<String, MutableList<String>>()
        view.jvmArgs.filter { it.startsWith("-D") }.map { it.removePrefix("-D") }.forEach { body ->
            val name = body.substringBefore('=')
            properties.getOrPut(name) { mutableListOf() } += if ('=' in body) body.substringAfter('=') else ""
        }
        properties.forEach { (name, given) ->
            when {
                name.isEmpty() || name.startsWith("yoriwake.") -> Unit
                rules.ignoresProperty(name) -> ignored += name
                // Each read alone: what one was made from, and where a secret in it ends, says nothing of the next.
                else -> values[PROPERTY + name] = NamedText.Builder().apply {
                    given.forEachIndexed { i, value ->
                        if (i > 0) append("\u0000")
                        append(NamedText.ofProperty(name, value, view.origins))
                    }
                }.build()
            }
        }
        if (rules.jvmArguments) {
            // A property is compared by its own name above, but for one only this list holds.
            val compared = view.jvmArgs.toSet()
            val kept = view.arguments.filter { argument ->
                val name = argument.takeIf { it.startsWith("-D") }?.removePrefix("-D")?.substringBefore('=') ?: return@filter true
                val leftOut = rules.ignoresProperty(name)
                if (leftOut) ignored += name
                !leftOut && argument !in compared && !name.startsWith("yoriwake.")
            }
            values[JVM_ARGUMENTS] = NamedText.Builder().append(NamedText.ofArguments(kept, view.origins)).apply {
                view.argumentFiles.toSortedMap().forEach { (path, content) -> append("\u0000@").named(listOf(path), file = true) { append(content) } }
            }.build()
        }
        (rules.namedVariables() + view.environment.keys.filter(rules::comparesVariable)).forEach { name ->
            values[VARIABLE + name] = view.environment[name]?.let { NamedText.read(it, view.origins, name) }
        }
        return Seen(components, values, ignored.toList())
    }

    /** The name [view]'s environment has the variable a test reads as [name] under: Windows finds one in any case. */
    private fun nameIn(view: View, name: String): String =
        if (name in view.environment || !view.osName.orEmpty().startsWith("Windows")) name
        else view.environment.keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: name

    /** The value a test that reads [name] gets, null when it is unset. */
    private fun readBy(view: View, name: String): NamedText? =
        nameIn(view, name).let { own -> view.environment[own]?.let { NamedText.read(it, view.origins, own) } }

    /**
     * What a recording under `environmentReadsStrict` holds in memory until its tests' reads are known:
     * the [view] its fingerprint was made from, and the one [after] the build's `doFirst` actions where
     * that is compared too.
     */
    class Handed(val view: View, val rules: Rules, val after: View? = null)

    /**
     * [pending] with every variable of [names], those the recording's tests read, set or not, as
     * [handed] says they were. A variable whose name only looks secret is withheld without a key, as no
     * run compared it before. Null when any part is unknown, so the next selecting run runs everything.
     */
    fun withReads(
        mapDir: File, pending: Map<String, String>?, names: Set<String>?, handed: Handed?, protection: ValueDigests.Protection,
    ): Map<String, String>? {
        if (pending == null || names == null || handed == null) return null
        val salt = saltOf(mapDir)
        val read = names.filter { it != ENV_READ_WHOLE && !ValueDigests.isKeyVariable(it) && VARIABLE + it !in pending }
        return sortedMapOf<String, String>(ORDER).apply {
            putAll(pending)
            put(READS, COMPARED)
            read.forEach { name ->
                val before = forms(VARIABLE + name, readBy(handed.view, name), salt, handed.rules, protection, own = nameIn(handed.view, name))
                putAll(before)
                handed.after?.let { view ->
                    val now = Seen(emptyMap(), mapOf(VARIABLE + name to readBy(view, name)), emptyList())
                    putAll(after(VARIABLE + name, before, salt, handed.rules, protection, now, nameIn(view, name)))
                }
            }
        }
    }

    /**
     * What a selection record holds of the variables [names] says tests read, and of those [rules]
     * compares: as [withReads] keeps them, but for a [salt] of the record's own. No record held one
     * before, so without a key a value whose name looks secret is withheld.
     */
    fun readForms(
        view: View, names: Collection<String>, salt: ByteArray, rules: Rules, protection: ValueDigests.Protection,
    ): Map<String, String> = sortedMapOf<String, String>(ORDER).apply {
        inRecord(view, names, rules).forEach { name ->
            putAll(forms(VARIABLE + name, readBy(view, name), salt, rules, protection, own = nameIn(view, name), known = false))
        }
    }

    /** How each component of [recorded], made by [readForms], and each variable [rules] compares is in [view]. */
    fun compareReads(view: View, recorded: Map<String, String>, salt: ByteArray, rules: Rules, key: String?): Map<String, ValueDigests.Match> {
        val matches = recorded.keys.associateWithTo(sortedMapOf<String, ValueDigests.Match>(ORDER)) { ValueDigests.Match.DIFFERENT }
        inRecord(view, recorded.keys.map(::variableOf), rules).forEach { name ->
            val component = VARIABLE + name
            val value = readBy(view, name)
            matches += if (value != null) SecretParts.compare(component, value, recorded, salt, key, rules::normalize)
            else mapOf(component to (recorded[component]?.let { ValueDigests.compare(it, salt, key, component, null) } ?: ValueDigests.Match.DIFFERENT))
        }
        return matches
    }

    private fun inRecord(view: View, names: Collection<String>, rules: Rules): Set<String> =
        (names + rules.namedVariables() + view.environment.keys.filter(rules::comparesVariable))
            .filterNot { it == ENV_READ_WHOLE || ValueDigests.isKeyVariable(it) }.toSortedSet()

    /** The variable [component], one of a variable or of a secret in one, is of. */
    fun variableOf(component: String): String = ownerOf(component).removePrefix(VARIABLE)

    /**
     * [view]'s fingerprint, each value normalized and, for properties and variables, digested with
     * [salt], or kept as [protection] says when its name is secret.
     */
    fun compute(
        view: View, salt: ByteArray, rules: Rules, protection: ValueDigests.Protection = rules.protection(), machine: MachineDefaults = MachineDefaults(),
    ): Computed {
        val seen = see(view, rules, machine)
        val components = sortedMapOf<String, String>(ORDER).apply { putAll(seen.plain) }
        seen.values.forEach { (component, value) -> components += forms(component, value, salt, rules, protection) }
        protection.marker(salt)?.let { components[ValueDigests.PROTECTION] = it }
        return Computed(components, seen.ignored)
    }

    /**
     * What is stored of [component]'s [value], null for a variable that is unset, and of the secrets in
     * it. One no run compared before a setting was turned on is not [known]: a value whose name only
     * looks secret is then withheld without a key, where a known one stays comparable. [own] is the name
     * the environment has a variable under, where a test read it by another.
     */
    private fun forms(
        component: String, value: NamedText?, salt: ByteArray, rules: Rules, protection: ValueDigests.Protection, own: String? = null,
        known: Boolean = component.startsWith(PROPERTY) || component.startsWith(VARIABLE) && rules.listsVariable(component.removePrefix(VARIABLE)),
    ): Map<String, String> {
        val name = listOfNotNull(own, component.removePrefix(PROPERTY).removePrefix(VARIABLE)).distinct()
        return when {
            protection.hide(name, comparedBefore = known) != null ->
                mapOf(component to protection.form(salt, component, value?.let { rules.normalize(it.text) }))
            value == null -> mapOf(component to digest(salt, component, null))
            else -> SecretParts.record(component, value, salt, protection, told = protection.left(name), known, rules::normalize)
        }
    }

    /**
     * Compares [view] with the fingerprint of every JVM of the map that ran a test. A JVM without
     * one, a table that cannot be read whole, or no salt is [Verdict.Unrecorded]. Components the
     * current [rules] would not compare are left out of the recorded side, so a name ignored or
     * dropped from the list since is not a change. A value recorded under a key this run does not
     * have is [Verdict.Unrecorded], unless another component differs.
     */
    fun check(
        mapDir: File, view: View, rules: Rules, key: String? = ValueDigests.key(), machine: MachineDefaults = MachineDefaults(),
        /** Whether [view] was taken once the build's own `doFirst` actions had run; see [writeAfterActions]. */
        afterActions: Boolean = false,
    ): Check {
        val jvms = runCatching { jvmsWithPositions(mapDir) }.getOrNull()
            ?: return Check(Verdict.Unrecorded("the map's test positions could not be read"))
        if (jvms.isEmpty()) return Check(Verdict.Matches)
        val salt = readSalt(mapDir)
            ?: return Check(Verdict.Unrecorded(UNRECORDED))
        val current = see(view, rules, machine)
        val recorded = readRecorded(mapDir, jvms)
            ?: return Check(Verdict.Unrecorded(UNRECORDED), current.ignored)
        var uncomparable: String? = null
        val plain = current.plain + listOfNotNull(
            (READS to COMPARED).takeIf { rules.environmentReads }, (ACTIONS to COMPARED).takeIf { rules.doFirstEnvironment },
        )
        for (whole in recorded) {
            // Of the last look alone: before the actions every component is known.
            val unknown = if (!afterActions) emptySet() else whole
                .filter { (name, value) -> name.startsWith(AFTER_ACTIONS) && value == UNKNOWN }.keys.mapTo(HashSet()) { it.removePrefix(AFTER_ACTIONS) }
            val fingerprint = recordedAt(whole, afterActions) - unknown
            // Of each record, the variables it holds that are not set now, or that only its own tests read.
            val values = current.values - unknown + fingerprint.keys.map(::ownerOf).filter { it.startsWith(VARIABLE) && it !in current.values }
                .map { it.removePrefix(VARIABLE) }
                .filter { rules.comparesVariable(it) || rules.environmentReads && !ValueDigests.isKeyVariable(it) }
                .associate { VARIABLE + it to readBy(view, it) }
            val compared = fingerprint.filterKeys { each ->
                val component = ownerOf(each)
                when {
                    component.startsWith(PROPERTY) -> !rules.ignoresProperty(component.removePrefix(PROPERTY))
                    component.startsWith(VARIABLE) -> component in values
                    component.startsWith(PLACE) -> false
                    component.startsWith(STRICT) -> component in current.plain
                    component == READS -> rules.environmentReads
                    component == ACTIONS -> rules.doFirstEnvironment
                    component == JVM_ARGUMENTS -> rules.jvmArguments
                    component == ZONE || component == LOCALE -> rules.zoneAndLocale
                    else -> component != ValueDigests.PROTECTION
                }
            }
            val matches = (compared.keys + plain.keys).associateWithTo(mutableMapOf()) { component ->
                val was = compared[component]
                val now = plain[component]
                if (was != null && (was == now || component == JDK_VERSION && sameRelease(was, now))) ValueDigests.Match.SAME
                else ValueDigests.Match.DIFFERENT
            }
            values.forEach { (component, value) ->
                val was = compared[component]
                matches += if (value != null) SecretParts.compare(component, value, compared, salt, key, rules::normalize)
                else mapOf(component to (was?.let { ValueDigests.compare(it, salt, key, component, null) } ?: ValueDigests.Match.DIFFERENT))
            }
            val ordered = matches.keys.sortedWith(ORDER)
            val differing = ordered.filter { matches[it] == ValueDigests.Match.DIFFERENT }
            if (differing.isEmpty()) {
                uncomparable = uncomparable ?: ordered.firstOrNull { matches[it] != ValueDigests.Match.SAME }
                    ?.let { ValueDigests.uncomparable(it, matches.getValue(it)) }
                continue
            }
            val first = differing.first()
            val others = if (ignorable(first)) differing.drop(1).filter(::ignorable) else emptyList()
            val now = plain[first] ?: first.takeIf { it in current.values || values[it] != null || it.startsWith(SecretParts.PREFIX) }
            val onlyRead = first.startsWith(VARIABLE) && !rules.comparesVariable(first.removePrefix(VARIABLE))
            return Check(Verdict.Changed(first, describe(first, compared[first], now, others) + if (onlyRead) READ_REMEDY else ""), current.ignored)
        }
        return Check(uncomparable?.let(Verdict::Unrecorded) ?: Verdict.Matches, current.ignored)
    }

    /**
     * Adds to the pending record what [view], taken once the build's own `doFirst` actions have run,
     * holds that differs from it, and that it was taken. What they made of the properties of [own] is not
     * known, as yoriwake set them over it. Answers false when there is no pending record: the run records nothing.
     */
    fun writeAfterActions(
        mapDir: File, view: View, rules: Rules, protection: ValueDigests.Protection = rules.protection(), own: Collection<String> = emptyList(),
        machine: MachineDefaults = MachineDefaults(),
    ): Boolean {
        val pending = readPending(mapDir) ?: return false
        val salt = saltOf(mapDir)
        val now = see(view, rules, machine)
        val components = now.plain.keys + now.values.keys + pending.keys.filter { it != ValueDigests.PROTECTION && !it.startsWith(PLACE) }.map(::ownerOf)
        val unknown = own.map { PROPERTY + it }.toSet()
        val changed = (components.toSet() - unknown).flatMap { component ->
            val before = pending.filterKeys { ownerOf(it) == component }
            after(component, before, salt, rules, protection, now).entries
        }.associate { it.key to it.value }
        records.writePending(mapDir, pending + changed + unknown.associate { AFTER_ACTIONS + it to UNKNOWN } + (ACTIONS to COMPARED))
        return true
    }

    /** What is stored of [component] beside its forms [before] the build's actions: nothing when [now] gives the same. */
    private fun after(
        component: String, before: Map<String, String>, salt: ByteArray, rules: Rules, protection: ValueDigests.Protection, now: Seen, own: String? = null,
    ): Map<String, String> {
        fun stored(form: (NamedText?) -> Map<String, String>): Map<String, String> = when (component) {
            in now.plain -> mapOf(component to now.plain.getValue(component))
            !in now.values -> emptyMap()
            else -> form(now.values[component])
        }
        // In the form the value before has, noted nowhere as it is only compared with that.
        if (stored { forms(component, it, salt, rules, protection.unnoted(), own) } == before) return emptyMap()
        // No run compared what an action leaves before.
        val left = stored { forms(component, it, salt, rules, protection, own, known = false) }
        return left.mapKeys { AFTER_ACTIONS + it.key } + (before.keys - left.keys).associate { AFTER_ACTIONS + it to REMOVED }
    }

    /** What [fingerprint] says of the environment before the build's `doFirst` actions, or [afterActions]. */
    private fun recordedAt(fingerprint: Map<String, String>, afterActions: Boolean): Map<String, String> {
        val before = fingerprint.filterKeys { !it.startsWith(AFTER_ACTIONS) }
        if (!afterActions) return before
        val changed = fingerprint.filterKeys { it.startsWith(AFTER_ACTIONS) }.mapKeys { it.key.removePrefix(AFTER_ACTIONS) }
        return (before + changed).filterValues { it != REMOVED }
    }

    /** The component [component] is, or is a secret of. */
    private fun ownerOf(component: String) = when {
        !component.startsWith(SecretParts.PREFIX) -> component
        // A file's path in it holds slashes of its own.
        component.startsWith("${SecretParts.PREFIX}$JVM_ARGUMENTS/") -> JVM_ARGUMENTS
        else -> SecretParts.ownerOf(component)
    }

    /** The variables the last capture's tests read, by name, `*` for the whole environment; null when they were not observed. */
    fun variableReads(mapDir: File): List<String>? =
        runCatching { File(mapDir, ENV_READS_FILE).takeIf(File::isFile)?.readLines() }.getOrNull()?.filter(String::isNotEmpty)?.map(Tsv::unescape)

    /**
     * What the explain output says of the variables the last capture's tests read and [rules] does
     * not compare: the names, a read of the whole environment, or that reads were not observed.
     */
    fun uncomparedReads(mapDir: File, rules: Rules): List<String> {
        val names = variableReads(mapDir)?.filterNot(ValueDigests::isKeyVariable)
            ?: return listOf("which environment variables the tests read was not observed")
        if (rules.environmentReads) {
            val withheld = names.filter { name -> recorded(mapDir).any { it[VARIABLE + name]?.let(ValueDigests::isWithheld) == true } }
            return listOfNotNull(
                withheld.takeIf { it.isNotEmpty() }?.let {
                    "read by the tests and compared only by whether they are set, secret by their names: ${it.joinToString(", ")}; " +
                        "set ${ValueDigests.KEY_VARIABLE} to compare them"
                },
                "a test read the whole environment; only the variables read by name are compared".takeIf { ENV_READ_WHOLE in names },
            )
        }
        val (secret, open) = names.filter { it != ENV_READ_WHOLE && !rules.comparesVariable(it) }.partition(rules::isSecret)
        return listOfNotNull(
            open.takeIf { it.isNotEmpty() }?.let {
                "read by the tests and not compared: ${it.joinToString(", ")}; list them in environmentInclude, or set environmentReadsStrict, to compare them"
            },
            secret.takeIf { it.isNotEmpty() }?.let {
                "read by the tests and not compared, secret by their names: ${it.joinToString(", ")}; to compare them under " +
                    "${ValueDigests.KEY_VARIABLE}, set it and list them in environmentInclude, otherwise leave them out"
            },
            if (ENV_READ_WHOLE in names) {
                "a test read the whole environment; only TZ, LANG, LC_ALL and the variables environmentInclude lists are compared"
            } else {
                null
            },
        )
    }

    /**
     * The system properties the map's tests read, by name, `*` for the whole table; or null when
     * they were not recorded: the map has no record, or one of its JVMs has no row. Never "no reads"
     * for a map that cannot show it.
     */
    fun propertyReads(mapDir: File): Set<String>? {
        val rows = runCatching { File(mapDir, PROPERTY_READS_FILE).takeIf(File::isFile)?.readLines() }.getOrNull()
            ?: return null
        val jvms = runCatching { File(mapDir, POSITIONS_FILE).readLines() }.getOrNull()
            ?.filter(String::isNotBlank)?.mapTo(HashSet()) { Tsv.split(it).first() }
        if (jvms.isNullOrEmpty()) return null
        val byJvm = rows.filter(String::isNotBlank).map(Tsv::split).associate { it.first() to it.drop(1) }
        if (!byJvm.keys.containsAll(jvms)) return null
        return byJvm.filterKeys { it in jvms }.values.flatten().toSortedSet()
    }

    /** Every system property some JVM of the map is known to have read, though another's reads may be unknown ([propertyReads]). */
    fun knownPropertyReads(mapDir: File): Set<String> =
        runCatching { File(mapDir, PROPERTY_READS_FILE).takeIf(File::isFile)?.readLines() }.getOrNull().orEmpty()
            .filter(String::isNotBlank).flatMapTo(HashSet()) { Tsv.split(it).drop(1) }

    /** Whether a JVM of the map ran with the system property [name]; false for a map that cannot be read. */
    fun recordsProperty(mapDir: File, name: String): Boolean = runCatching {
        readRecorded(mapDir, jvmsWithPositions(mapDir)).orEmpty().any { "$PROPERTY$name" in it }
    }.getOrDefault(false)

    /** Writes [view]'s fingerprint for the decode to fold in, creating the map's salt if it has none. */
    fun writePending(
        mapDir: File, view: View, rules: Rules, protection: ValueDigests.Protection = rules.protection(), machine: MachineDefaults = MachineDefaults(),
    ) {
        val salt = saltOf(mapDir)
        records.writePending(mapDir, compute(view, salt, rules, protection, machine).components + placeForms(view, salt, rules, protection, machine))
    }

    /**
     * What a recording keeps of its place: each value under the clone's secret, and one [protection] hides under
     * the key besides, or withheld without one. Nothing where the clone's secret cannot be had.
     */
    private fun placeForms(view: View, salt: ByteArray, rules: Rules, protection: ValueDigests.Protection, machine: MachineDefaults): Map<String, String> {
        val secret = machine.cloneSecret(File(rules.rootDir), true) ?: return emptyMap()
        return placeOf(view, rules, machine, salt, secret).mapValues { (name, value) ->
            if (protection.secretName(PLACES.getValue(name).second) == null) value else protection.form(salt, name, value)
        }
    }

    /**
     * Digested as they are: [Rules.normalize] puts one placeholder for every home directory and OS version.
     * A zone or locale the build sets itself is compared by what sets it, and has no component.
     */
    private fun placeOf(view: View, rules: Rules, machine: MachineDefaults, salt: ByteArray, secret: ByteArray): Map<String, String> {
        // A key of the map's own, so that two maps do not show that they are one user's.
        val key = ValueDigests.mac(secret, "yoriwake-place-1\u0000".toByteArray(Charsets.UTF_8) + salt)
        val values = mapOf(PLACE_ZONE to machine.zoneOf(view, rules::isListed), PLACE_LOCALE to machine.localeOf(view, rules::isListed)) +
            machine.facts().mapKeys { PLACE + it.key }
        return values.mapNotNull { (name, value) -> value?.let { name to OF_CLONE + ValueDigests.hmac(key, name, it) } }.toMap()
    }

    /**
     * Whether every test JVM of the map ran where [view]'s would: [Verdict.Matches] when each did, what
     * differs as [Verdict.Changed], or [Verdict.Unrecorded] where that cannot be told: a map recorded before
     * the place was, in another clone or where its secret could not be kept, or one that withholds a fact.
     */
    fun checkPlace(
        mapDir: File, view: View, rules: Rules, machine: MachineDefaults = MachineDefaults(), key: String? = ValueDigests.key(),
    ): Verdict {
        val salt = readSalt(mapDir) ?: return Verdict.Unrecorded(UNRECORDED)
        val recorded = runCatching { readRecorded(mapDir, jvmsWithPositions(mapDir)) }.getOrNull()
            ?: return Verdict.Unrecorded(UNRECORDED)
        val secret = machine.cloneSecret(File(rules.rootDir), false)
            ?: return Verdict.Unrecorded("this clone's git directory holds no secret of yoriwake's that can be read, so where the map was recorded cannot be told")
        val now = placeOf(view, rules, machine, salt, secret)
        var untold: String? = null
        for (fingerprint in recorded) {
            val then = fingerprint.filterKeys { it.startsWith(PLACE) }
            if (machine.facts().keys.any { PLACE + it !in then }) return Verdict.Unrecorded(
                "the map does not say in which time zone, locale and operating system version, and as which user, its tests ran, " +
                    "as one recorded by an earlier yoriwake or where the clone's git directory cannot be written"
            )
            for ((name, known) in PLACES) {
                val was = then[name]
                val form = now[name]
                val match = when {
                    was == null || form == null -> if (was == form) ValueDigests.Match.SAME else ValueDigests.Match.DIFFERENT
                    ValueDigests.isWithheld(was) -> { untold = untold ?: "secretNames lists ${known.first}, so the map withholds it"; continue }
                    ValueDigests.isKeyed(was) -> ValueDigests.compare(was, salt, key, name, form)
                    else -> if (was == form) ValueDigests.Match.SAME else ValueDigests.Match.DIFFERENT
                }
                if (match == ValueDigests.Match.DIFFERENT) return Verdict.Changed(name, "${known.first} is not what it was when the map was recorded")
                if (match != ValueDigests.Match.SAME) untold = untold ?: ValueDigests.uncomparable(known.first, match)
            }
        }
        return untold?.let(Verdict::Unrecorded) ?: Verdict.Matches
    }

    /**
     * Puts what the [STRICT] [components] found over the pending fingerprint's own, for what a
     * `doFirst` of the build changed since it was written. Finding nothing changes nothing, as another
     * task recording into the same map may have found something, and nothing pending stays nothing.
     */
    fun amendPending(mapDir: File, components: Map<String, String>) {
        val pending = readPending(mapDir) ?: return
        val found = components.filterValues { it != NOTHING_FOUND }
        if (found.any { (name, value) -> pending[name] != value }) records.writePending(mapDir, (pending + found).toSortedMap(ORDER))
    }

    /** Whether a recording under a strict setting found its gap for a JVM of this map. */
    fun strictFound(mapDir: File): Boolean = records.readBlocks(mapDir).orEmpty().values.any { components ->
        components.any { (name, value) -> name.startsWith(STRICT) && name != REVIEWED_AGENTS && value != NOTHING_FOUND }
    }

    /** Every fingerprint of the map, by id; empty when they cannot be read. */
    fun recorded(mapDir: File): Collection<Map<String, String>> = records.readBlocks(mapDir)?.values.orEmpty()

    /** The map's salt, created when it has none. */
    fun saltOf(mapDir: File): ByteArray {
        mapDir.mkdirs()
        return readSalt(mapDir) ?: ByteArray(32).also { bytes ->
            SecureRandom().nextBytes(bytes)
            writeAtomically(File(mapDir, SALT_FILE), hex(bytes) + "\n")
        }
    }

    /** The pending fingerprint, or null when there is none or it cannot be read whole. */
    fun readPending(mapDir: File): Map<String, String>? = records.readPending(mapDir)

    /**
     * Rewrites the map's two tables: the rows of the [retained] JVMs and the blocks they name, and a
     * row per JVM of this capture for [pending]. With no [pending], this capture's JVMs get no row,
     * and the next selecting run runs everything. Whether a retained row was dropped is returned; see
     * [JvmRecords.write].
     */
    fun write(mapDir: File, retained: Collection<String>, decodedJvms: List<String>, pending: Map<String, String>?) =
        records.write(mapDir, retained, decodedJvms, pending)

    private const val UNRECORDED =
        "the map holds no readable environment fingerprint for its test JVMs; a map recorded before " +
            "fingerprints were recorded looks like this"

    /** The JDK's version first, as what differs most often, then the rest of the JDK, the OS, properties and variables. */
    private val ORDER: Comparator<String> = compareBy<String> { component ->
        when {
            component == JDK_VERSION -> 0
            component.startsWith("jdk.") -> 1
            component.startsWith("os.") || component == ZONE || component == LOCALE -> 2
            component.startsWith(PROPERTY) -> 3
            component.startsWith(JVM) -> 4
            else -> 5
        }
    }.thenBy { it }

    /** Declared after [ORDER], which it holds. */
    private val records = JvmRecords(PENDING_FILE, ENVIRONMENT_FILE, ENVIRONMENT_FINGERPRINTS_FILE, ORDER)

    /**
     * A system property `systemPropertyIgnore` can leave out. Not a marker for an argument file that
     * could not be read (a name starting with `@`): ignoring one would hide a run that has to be full.
     */
    private fun ignorable(component: String) = component.startsWith(PROPERTY) && !component.startsWith("$PROPERTY@")

    /**
     * Why [component] differs; for a system property, also the [others] that differ and the setting
     * that leaves them out, so one run names the properties to ignore rather than one per run.
     */
    private fun describe(component: String, recorded: String?, now: String?, others: List<String> = emptyList()): String {
        if (component == REVIEWED_AGENTS && recorded != null) {
            return "the test JVM started with the reviewed Java agents $recorded when the map was recorded and $now now"
        }
        if (component.startsWith(STRICT)) {
            val setting = component.removePrefix(STRICT)
            return if (recorded == null) "the map was recorded without $setting, and a run under it trusts only one recorded with it"
            else "$setting found $recorded when the map was recorded and $now now"
        }
        val what = when {
            // Of the setting turned on since, or of a machine asked where the build set the value before.
            recorded == null && (component == ZONE || component == LOCALE) -> "zoneAndLocaleStrict compares $component, and the map holds none"
            recorded == null && component in ADDED_BY -> "${ADDED_BY[component]} is set now and was not when the map was recorded"
            recorded == null -> "$component is set now and was not when the map was recorded"
            now == null -> "$component was set when the map was recorded and is not now"
            component in PLAIN -> "$component was $recorded when the map was recorded and is $now now"
            else -> "$component has another value than when the map was recorded"
        }
        val remedy = if (!ignorable(component)) {
            ""
        } else {
            val named = others.take(OTHERS_NAMED).joinToString(", ") +
                if (others.size > OTHERS_NAMED) " and ${others.size - OTHERS_NAMED} more" else ""
            val also = if (others.isEmpty()) "" else "${others.size} other system ${if (others.size == 1) "property differs" else "properties differ"} too: $named; "
            " ($also$REMEDY)"
        }
        return "the test JVM's environment differs from the one the map was recorded in: $what$remedy"
    }

    /**
     * Whether two runtime versions are builds of one release: the same feature, interim and update
     * version, neither an early-access build. A vendor's rebuild or patch of a release (21.0.13+9 and
     * 21.0.13.1+2) keeps a map; an update does not. A string that does not parse as a runtime
     * version, such as Java 8's, is the same release only as the same string.
     */
    private fun sameRelease(recorded: String?, now: String?): Boolean {
        val a = recorded?.let { runCatching { Runtime.Version.parse(it) }.getOrNull() } ?: return false
        val b = now?.let { runCatching { Runtime.Version.parse(it) }.getOrNull() } ?: return false
        if (a.pre().isPresent || b.pre().isPresent) return false
        return a.feature() == b.feature() && a.interim() == b.interim() && a.update() == b.update()
    }

    private const val OTHERS_NAMED = 5
    private const val READ_REMEDY = " (compared as the tests read it, under environmentReadsStrict; where it differs between builds, turn " +
        "that off and list the variables that matter in environmentInclude)"
    private const val REMEDY = "systemPropertyIgnore leaves out a property that differs between builds or checkouts"

    internal fun digest(salt: ByteArray, component: String, value: String?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt)
        digest.update(component.toByteArray(Charsets.UTF_8))
        digest.update(0)
        if (value == null) {
            digest.update(1)
        } else {
            digest.update(2)
            digest.update(value.toByteArray(Charsets.UTF_8))
        }
        return hex(digest.digest())
    }

    internal fun idOf(components: Map<String, String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        components.inOrder().forEach {
            digest.update((Tsv.join(it.key, it.value) + "\n").toByteArray(Charsets.UTF_8))
        }
        return hex(digest.digest()).take(16)
    }

    /** The order every fingerprint is written and its id hashed in, so the two cannot disagree. */
    private fun Map<String, String>.inOrder() = entries.sortedWith(compareBy(ORDER) { it.key })

    internal fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private val SALT = Regex("[0-9a-f]{64}\n?")

    internal fun readSalt(mapDir: File): ByteArray? = runCatching {
        val text = File(mapDir, SALT_FILE).takeIf(File::isFile)?.readText() ?: return null
        if (!SALT.matches(text)) return null
        text.trim().chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }.getOrNull()

    internal fun jvmsWithPositions(mapDir: File): Set<String> {
        val file = File(mapDir, POSITIONS_FILE)
        if (!file.isFile) return emptySet()
        return file.readLines().filter(String::isNotBlank).mapTo(HashSet()) { Tsv.split(it).first() }
    }

    /** Every line split into exactly [fields] non-empty fields, or null for a torn or malformed file. */
    internal fun readTable(file: File, fields: Int): List<Array<String>>? = runCatching {
        if (!file.isFile) return null
        val text = file.readText()
        if (text.isEmpty()) return emptyList()
        if (!text.endsWith("\n")) return null
        text.trimEnd('\n').split('\n').map { line ->
            Tsv.split(line).takeIf { parts -> parts.size == fields && parts.all(String::isNotEmpty) } ?: return null
        }
    }.getOrNull()

    /** The distinct fingerprints of [jvms], or null when any has none or a table cannot be read. */
    private fun readRecorded(mapDir: File, jvms: Set<String>): List<Map<String, String>>? {
        val rows = records.readRows(mapDir) ?: return null
        val blocks = records.readBlocks(mapDir) ?: return null
        val ids = jvms.map { rows[it] ?: return null }.toSortedSet()
        return ids.map { id -> blocks[id]?.takeIf { idOf(it) == id } ?: return null }
    }
}
