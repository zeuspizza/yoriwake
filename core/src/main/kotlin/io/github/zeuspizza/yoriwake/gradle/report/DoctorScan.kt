package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.capture.ReviewedLibraries
import java.io.File
import java.util.zip.ZipFile

/**
 * What a test runtime classpath holds that decides how a run treats it, read from each jar's
 * central directory and each directory's listing: the JUnit Platform engines it registers and the
 * native libraries it ships. No class is loaded; only a service file and a version file are read,
 * each a few lines.
 */
internal object DoctorScan {

    /** A native library file, the jar or directory holding it, and how it stands. */
    data class Native(val fileName: String, val holder: String, val verdict: ReviewedLibraries.Verdict)

    /**
     * [engines] by implementation class; [unread] names the entries the budget or an I/O error left
     * unread, so an empty list of natives is a finding only when it is empty too.
     */
    data class Result(val engines: List<String>, val natives: List<Native>, val unread: List<String>)

    /** About a large classpath's worth of entries; reaching it says so rather than answering "none". */
    const val ENTRY_BUDGET = 2_000_000
    const val TIME_BUDGET_MILLIS = 30_000L

    private const val ENGINE_SERVICE = "META-INF/services/org.junit.platform.engine.TestEngine"
    private val NATIVE = Regex(".*\\.(so(\\.[0-9.]+)?|dylib|jnilib|dll)")

    fun scan(
        classpath: Collection<File>,
        entryBudget: Int = ENTRY_BUDGET,
        timeBudgetMillis: Long = TIME_BUDGET_MILLIS,
        clock: () -> Long = System::currentTimeMillis,
    ): Result {
        val asked = ReviewedLibraries.resourcesAsked()
        val present = mutableSetOf<String>()
        val texts = mutableMapOf<String, String>()
        val engines = linkedSetOf<String>()
        val found = mutableListOf<Pair<String, String>>()
        val unread = mutableListOf<String>()
        val started = clock()
        var entries = 0
        for (file in classpath) {
            if (entries >= entryBudget || clock() - started > timeBudgetMillis) {
                unread += file.name
                continue
            }
            runCatching {
                when {
                    file.isDirectory -> file.walkTopDown().filter(File::isFile).forEach { child ->
                        entries++
                        val name = child.relativeTo(file).invariantSeparatorsPath
                        visit(name, { child.readText() }, asked, present, texts, engines, found, file.name)
                    }
                    file.isFile -> ZipFile(file).use { zip ->
                        val all = zip.entries()
                        while (all.hasMoreElements()) {
                            val entry = all.nextElement()
                            if (entry.isDirectory) continue
                            entries++
                            visit(
                                entry.name, { zip.getInputStream(entry).use { it.readBytes().decodeToString() } },
                                asked, present, texts, engines, found, file.name,
                            )
                        }
                    }
                }
            }.onFailure { unread += file.name }
        }
        val natives = found.map { (name, holder) ->
            Native(name.substringAfterLast('/'), holder, ReviewedLibraries.onClasspath(name.substringAfterLast('/'), present::contains, texts::get))
        }
        return Result(engines.toList(), natives, unread)
    }

    private fun visit(
        name: String,
        read: () -> String,
        asked: Set<String>,
        present: MutableSet<String>,
        texts: MutableMap<String, String>,
        engines: MutableSet<String>,
        found: MutableList<Pair<String, String>>,
        holder: String,
    ) {
        if (name in asked) {
            present += name
            if (!name.endsWith(".class")) texts.putIfAbsent(name, read())
        }
        if (name == ENGINE_SERVICE) {
            read().lineSequence().map { it.substringBefore('#').trim() }.filter(String::isNotEmpty).forEach(engines::add)
        }
        if (NATIVE.matches(name.substringAfterLast('/'))) found += name to holder
    }
}
