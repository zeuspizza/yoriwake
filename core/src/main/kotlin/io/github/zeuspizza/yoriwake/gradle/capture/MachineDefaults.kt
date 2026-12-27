package io.github.zeuspizza.yoriwake.gradle.capture

import java.io.File
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale

/**
 * The time zone and the locale a JVM started on this machine takes when nothing it is given sets
 * them. The build's own JVM can have been given either (Gradle's daemon arguments, `.mvn/jvm.config`)
 * without handing it on to the test JVM, so its defaults answer only where the machine cannot be asked.
 */
internal class MachineDefaults(
    val zone: () -> String = ::machineZone,
    val locale: ((String) -> Boolean) -> String = ::machineLocale,
    /** The system properties a JVM takes from the machine and its user, by name. */
    val facts: () -> Map<String, String> = ::machineFacts,
    /** What the place a map is recorded in is digested under, for the build at a root; made when asked to. */
    val cloneSecret: (rootDir: File, make: Boolean) -> ByteArray? = { root, make -> if (make) CloneSecret.readOrCreate(root) else CloneSecret.read(root) },
) {

    /** What decides the locale of a test JVM, where no option it takes from a variable or a file does. */
    enum class LocaleFrom {
        /** Its arguments, which name all of it and are compared: Gradle hands every test JVM the build's. */
        ARGUMENTS,

        /** The machine, as the build's own JVM found it. */
        MACHINE,

        /** Variables the build sets for the test JVM alone, on a system whose JVM reads them. */
        VARIABLES,
    }

    /**
     * The zone of a test JVM started as [view] says, null when what sets it is compared already: a
     * system property, which counts even once the JVM runs, or `TZ`. [secret] tells a listed name.
     */
    fun zoneOf(view: EnvironmentFingerprint.View, secret: (String) -> Boolean = { false }): String? = given(view, ZONE, secret) ?: when {
        view.jvmArgs.any { setsAny(it, ZONE) } || namesZone(view.environment["TZ"]) -> null
        else -> zone()
    }

    /**
     * The locale of a test JVM started as [view] says, null when its arguments name all of it. In any
     * other JVM an argument decides only the part it names, `user.language` not the country, and
     * `LANG` nothing on macOS and Windows: what the rest comes from is told whatever the build sets.
     */
    fun localeOf(view: EnvironmentFingerprint.View, secret: (String) -> Boolean = { false }): String? = listOfNotNull(
        given(view, LANGUAGE, secret),
        when (view.localeFrom) {
            LocaleFrom.ARGUMENTS -> null
            LocaleFrom.MACHINE -> locale(secret)
            LocaleFrom.VARIABLES -> variables(secret, view.environment::get)
        },
    ).joinToString(" ").ifEmpty { null }

    /** What a test JVM started as [view] says takes from the machine, in words. */
    fun taken(view: EnvironmentFingerprint.View): List<String> = listOfNotNull(
        "the time zone".takeIf { given(view, ZONE) { false } == null && zoneOf(view) != null },
        "the locale".takeIf {
            given(view, LANGUAGE) { false } == null && view.localeFrom == LocaleFrom.MACHINE &&
                // Compared all the same, but no gap: these two leave the machine nothing a test shows.
                !listOf("user.language", "user.country").all { name -> view.arguments.any { setsAny(it, listOf(name)) } }
        },
    )

    /** What sets [properties] where no comparison of its own shows it: a variable the JVM takes options from, or a file of arguments. */
    private fun given(view: EnvironmentFingerprint.View, properties: List<String>, secret: (String) -> Boolean): String? {
        fun told(arguments: List<String>) = arguments.filter { setsAny(it, properties) }.map { argument ->
            val name = argument.removePrefix("-D").substringBefore('=')
            name + "=" + shown(argument.substringAfter('='), secret(name))
        }
        val variables = EnvironmentFingerprint.OPTION_VARIABLES.flatMap { variable ->
            val set = told(JvmArgFiles.vmOptions(view.environment[variable].orEmpty()))
            if (set.isNotEmpty() && secret(variable)) listOf("set by $variable") else set
        }
        return (variables + told(view.arguments - view.jvmArgs.toSet())).joinToString(" ").ifEmpty { null }
    }

    private fun setsAny(argument: String, properties: List<String>) =
        properties.any { argument.startsWith("-D$it=") && argument.length > "-D$it=".length }

    /** `TZ=:/etc/localtime`, which spares each clock read a file access, is the machine's own zone. */
    private fun namesZone(tz: String?): Boolean =
        tz.orEmpty().removePrefix(":").let { it.isNotEmpty() && it != "localtime" && !it.startsWith("/") }

    companion object {
        private val ZONE = listOf("user.timezone")
        private val LANGUAGE = listOf("user.language", "user.country", "user.script", "user.variant")

        /** The variables a JVM on Linux takes its locale from. */
        val LOCALE_VARIABLES = listOf("LC_ALL", "LC_CTYPE", "LC_MESSAGES", "LANG")

        /** The name of a zone or a locale; anything else in its place may be something nobody meant to show. */
        private val NAME = Regex("[A-Za-z0-9_+:/.@-]{1,64}")

        /** [value] as it is stored and printed, unless it is [secret] or no name of a zone or a locale. */
        private fun shown(value: String, secret: Boolean) = if (secret) "(listed)" else if (NAME.matches(value)) value else "(no name)"

        private fun variables(secret: (String) -> Boolean, value: (String) -> String?): String =
            LOCALE_VARIABLES.joinToString(" ") { name -> name + "=" + value(name).orEmpty().let { if (it.isEmpty()) "" else shown(it, secret(name)) } }
        private const val ZONES = "zoneinfo/"

        private fun machineZone(): String = zoneOf(File("/etc/localtime"), File("/etc/timezone")) ?: java.util.TimeZone.getDefault().id

        /**
         * The zone [localtime], a system's own time zone file, holds: by the name it links to, as the
         * JDK reads it, else by its content; null when there is none, as on Windows. With what
         * [timezone] names, where that is another: Java 11 and older ask it first.
         */
        fun zoneOf(localtime: File, timezone: File): String? = runCatching {
            val target = localtime.toPath().takeIf(Files::isSymbolicLink)?.let { Files.readSymbolicLink(it).toString() }
            val zone = target?.substringAfter(ZONES, "")?.takeIf(String::isNotEmpty)
                ?: localtime.takeIf(File::isFile)?.let { file ->
                    "file " + EnvironmentFingerprint.hex(MessageDigest.getInstance("SHA-256").digest(file.readBytes())).take(16)
                }
            val named = timezone.takeIf(File::isFile)?.readText()?.trim().orEmpty()
            if (named.isEmpty() || named == zone) zone else listOfNotNull(zone, "$named in ${timezone.name}").joinToString(", ")
        }.getOrNull()

        /**
         * The build JVM's, for texts and, where another, for formats. Asked of the locale itself: Maven
         * sets the properties of its command line over those the JVM found. [arguments] are that JVM's:
         * given a language itself, it says nothing of the machine, and the variables that are left do, on
         * Linux.
         */
        fun localeOf(arguments: List<String>, secret: (String) -> Boolean = { false }): String {
            if (arguments.any { argument -> LANGUAGE.any { argument.startsWith("-D$it=") } }) return variables(secret, System::getenv)
            val (texts, formats) = listOf(Locale.Category.DISPLAY, Locale.Category.FORMAT).map { Locale.getDefault(it).toLanguageTag() }
            return if (texts == formats) texts else "$texts, formats $formats"
        }

        private fun machineFacts() = factsOf(buildArguments(), System::getenv)

        /** As [localeOf]: one of [arguments] that names the user or the home is the build JVM's own, so the [variables] answer. */
        fun factsOf(arguments: List<String>, variables: (String) -> String?): Map<String, String> {
            fun own(name: String, value: String?, vararg names: String) =
                name to (if (arguments.none { it.startsWith("-D$name=") }) value else names.firstNotNullOfOrNull(variables)).orEmpty()
            return mapOf(
                own("os.version", System.getProperty("os.version")),
                own("user.name", System.getProperty("user.name"), "USER", "USERNAME"),
                own("user.home", System.getProperty("user.home"), "HOME", "USERPROFILE"),
            )
        }

        private fun buildArguments() = runCatching { ManagementFactory.getRuntimeMXBean().inputArguments }.getOrNull().orEmpty()

        private fun machineLocale(secret: (String) -> Boolean): String =
            localeOf(buildArguments(), secret)
    }
}
