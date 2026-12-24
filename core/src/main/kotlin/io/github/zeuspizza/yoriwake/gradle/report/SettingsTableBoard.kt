package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import java.io.File

/**
 * What the test tasks of one Gradle build tell the table of settings. A build can load the plugin
 * through several classloaders, whose copies share no object, and the table is one for the build: so
 * it is kept as text in system properties, by map root, and the copy that leaves last reads it.
 */
internal class SettingsTableBoard private constructor(private val path: String) {

    /** The tasks as the copies noted them, by map directory. */
    class Noted(
        val recorded: List<SettingsTable.Recorded>,
        /** Those that ran and have no map. */
        val without: List<SettingsTable.Task>,
        /** Those the doctor looked at. */
        val looked: List<SettingsTable.Task>,
        /** Whether the build's doctor, not a single task's, wrote the root `doctor.json`. */
        val aggregated: Boolean,
        /** Whether a replay it read measured the settings. */
        val measured: Boolean,
        /** Whether the table was printed before the end of the build. */
        val printed: Boolean,
    )

    fun recorded(task: SettingsTable.Task, first: Boolean) = add(if (first) FIRST else AGAIN, task)
    fun recordedNothing(task: SettingsTable.Task) = add(NOTHING, task)
    fun looked(task: SettingsTable.Task) = add(LOOKED, task)
    fun aggregated(measured: Boolean) = add(if (measured) MEASURED else AGGREGATED)
    fun printed() = add(PRINTED)

    private fun add(kind: String, task: SettingsTable.Task) = with(task) {
        add(kind, name, mapDir.path, on.settings.joinToString(","), "${on.isolatedCapture}", on.budget.orEmpty(), "${on.optimistic}")
    }

    private fun add(vararg fields: String): Unit = synchronized(path.intern()) {
        System.setProperty(ROWS + path, System.getProperty(ROWS + path).orEmpty() + Tsv.join(*fields) + "\n")
    }

    fun noted(): Noted = synchronized(path.intern()) {
        val rows = System.getProperty(ROWS + path).orEmpty().lines().filter(String::isNotEmpty).map(Tsv::split)
        fun tasks(vararg kinds: String) = rows.filter { it[0] in kinds && it.size >= 7 }.associateBy { it[2] }.values.map { row ->
            row[0] to SettingsTable.Task(
                row[1], File(row[2]),
                SettingsTable.On(row[3].split(',').filter(String::isNotEmpty).toSet(), row[4] == "true", row[5].ifEmpty { null }, row[6] == "true"),
            )
        }
        Noted(
            tasks(FIRST, AGAIN).map { (kind, task) -> SettingsTable.Recorded(task, kind == FIRST) },
            tasks(NOTHING).map { it.second }, tasks(LOOKED).map { it.second },
            rows.any { it[0] == AGGREGATED || it[0] == MEASURED }, rows.any { it[0] == MEASURED }, rows.any { it[0] == PRINTED },
        )
    }

    /** Ends this copy's part; [last] is called with what all noted when no other copy is left. */
    fun leave(last: (Noted) -> Unit): Unit = synchronized(path.intern()) {
        val left = (System.getProperty(HOLDERS + path)?.toIntOrNull() ?: 1) - 1
        if (left > 0) {
            System.setProperty(HOLDERS + path, "$left")
            return
        }
        try {
            last(noted())
        } finally {
            System.clearProperty(HOLDERS + path)
            System.clearProperty(ROWS + path)
        }
    }

    companion object {
        private const val ROWS = "yoriwake.settingsTable.rows:"
        private const val HOLDERS = "yoriwake.settingsTable.holders:"

        private const val FIRST = "first"
        private const val AGAIN = "again"
        private const val NOTHING = "nothing"
        private const val LOOKED = "looked"
        private const val AGGREGATED = "aggregated"
        private const val MEASURED = "measured"
        private const val PRINTED = "printed"

        /** Takes part in the build whose maps lie in [mapRoot]. */
        fun join(mapRoot: File): SettingsTableBoard {
            // One spelling per directory, as two copies may reach it differently.
            val path = runCatching { mapRoot.canonicalPath }.getOrElse { mapRoot.absolutePath }
            synchronized(path.intern()) {
                val holders = System.getProperty(HOLDERS + path)?.toIntOrNull() ?: 0
                if (holders == 0) System.clearProperty(ROWS + path)
                System.setProperty(HOLDERS + path, "${holders + 1}")
            }
            return SettingsTableBoard(path)
        }
    }
}
