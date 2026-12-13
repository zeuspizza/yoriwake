package io.github.zeuspizza.yoriwake.gradle

/**
 * A project's or a module's settings, asked by catalog entry: what the wiring, the explain and
 * doctor tasks and the Maven goals take in place of a parameter per setting, so a new setting is
 * declared in [SettingsCatalog], given a reader on each host and used, with no signature between
 * them changed.
 */
internal interface SettingValues {
    /** [entry]'s value, or its declared default where the host has no form of it. */
    operator fun <T> get(entry: SettingsCatalog.Entry<T>): T
}

/**
 * Reads each entry through its reader the first time it is asked and keeps the answer, so a
 * setting is read, validated and warned about where the host first asks for it, and once; an entry
 * never asked is never read.
 */
internal class ReadOnFirstAsk(private val readers: Map<SettingsCatalog.Entry<*>, () -> Any?>) : SettingValues {
    private val read = HashMap<String, Any?>()

    @Suppress("UNCHECKED_CAST")
    override fun <T> get(entry: SettingsCatalog.Entry<T>): T = synchronized(this) {
        if (entry.name !in read) {
            read[entry.name] = readers[entry]?.let { checked(entry, it()) } ?: entry.default
        }
        read[entry.name] as T
    }

    private fun checked(entry: SettingsCatalog.Entry<*>, value: Any?): Any? {
        val fits = when (entry.type) {
            SettingsCatalog.Type.Flag -> value is Boolean
            SettingsCatalog.Type.Count -> value is Int
            SettingsCatalog.Type.Text -> value is String
            SettingsCatalog.Type.Names -> value is List<*> && value.all { it is String }
        } || (value == null && entry.default == null)
        check(fits) { "[yoriwake] ${entry.name} was read as ${value?.javaClass?.name}, not ${entry.type.kotlinName}" }
        return value
    }
}

/**
 * The values of a set of entries, copied when a task is configured: what a task holds instead of a
 * property per setting, serializable and equal by value. An entry it does not hold answers its
 * default.
 */
internal data class SettingSnapshot(val values: Map<String, Any?>) : SettingValues, java.io.Serializable {

    @Suppress("UNCHECKED_CAST")
    override fun <T> get(entry: SettingsCatalog.Entry<T>): T =
        if (entry.name in values) values[entry.name] as T else entry.default

    companion object {
        private const val serialVersionUID = 1L

        /** Every entry at its default: for a task registered where no setting was read. */
        val DEFAULTS = SettingSnapshot(emptyMap())

        /** [entries] as [source] answers them, each asked now. */
        fun of(source: SettingValues, entries: Iterable<SettingsCatalog.Entry<*>>): SettingSnapshot =
            SettingSnapshot(entries.associate { entry -> entry.name to source[entry].let { if (it is List<*>) it.toList() else it } })
    }
}
