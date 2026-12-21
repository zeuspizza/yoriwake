package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.capture.ReviewedLibraries
import java.io.File
import java.util.zip.ZipFile

/**
 * What a test runtime classpath holds that decides how a run treats it, read from each jar's
 * central directory and each directory's listing: the JUnit Platform engines it registers, the
 * native libraries it ships, Testcontainers and the code it hands JUnit's discovery. No class is
 * loaded; only service files, version files and `junit-platform.properties` are read, each a few
 * lines.
 */
internal object DoctorScan {

    /** A native library file, the jar or directory holding it, and how it stands. */
    data class Native(val fileName: String, val holder: String, val verdict: ReviewedLibraries.Verdict)

    /**
     * [engines] by implementation class; [unread] names the entries the budget or an I/O error left
     * unread, so an empty list of natives is a finding only when it is empty too. [testcontainers]
     * says whether Testcontainers is on the classpath. [discoveryHooks] names each JUnit Platform
     * launcher listener or filter a jar registers, and each class orderer a jar's
     * `junit-platform.properties` sets, with the jar: code handed every test class at discovery.
     */
    data class Result(
        val engines: List<String>,
        val natives: List<Native>,
        val unread: List<String>,
        val testcontainers: Boolean = false,
        val discoveryHooks: List<String> = emptyList(),
    )

    /** About a large classpath's worth of entries; reaching it says so rather than answering "none". */
    const val ENTRY_BUDGET = 2_000_000
    const val TIME_BUDGET_MILLIS = 30_000L

    private const val ENGINE_SERVICE = "META-INF/services/org.junit.platform.engine.TestEngine"
    private const val TESTCONTAINERS = "org/testcontainers/containers/GenericContainer.class"
    private val DISCOVERY_SERVICES = listOf(
        "org.junit.platform.launcher.LauncherSessionListener",
        "org.junit.platform.launcher.LauncherDiscoveryListener",
        "org.junit.platform.launcher.PostDiscoveryFilter",
    ).associateBy { "META-INF/services/$it" }
    private const val PLATFORM_PROPERTIES = "junit-platform.properties"
    private const val CLASS_ORDER = "junit.jupiter.testclass.order.default"
    private val NATIVE = Regex(".*\\.(so(\\.[0-9.]+)?|dylib|jnilib|dll)")

    fun scan(
        classpath: Collection<File>,
        entryBudget: Int = ENTRY_BUDGET,
        timeBudgetMillis: Long = TIME_BUDGET_MILLIS,
        clock: () -> Long = System::currentTimeMillis,
    ): Result {
        val asked = ReviewedLibraries.resourcesAsked()
        // Per classpath entry, so a copy of a library is judged by what its own jar holds.
        val present = mutableMapOf<File, MutableSet<String>>()
        val texts = mutableMapOf<File, MutableMap<String, String>>()
        val engines = linkedSetOf<String>()
        var testcontainers = false
        val discoveryHooks = linkedSetOf<String>()
        val found = mutableListOf<Pair<String, File>>()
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
                        if (name == TESTCONTAINERS) testcontainers = true
                        hooks(name, { child.readText() }, file.name).forEach(discoveryHooks::add)
                        visit(name, { child.readText() }, asked, present, texts, engines, found, file)
                    }
                    file.isFile -> ZipFile(file).use { zip ->
                        val all = zip.entries()
                        while (all.hasMoreElements()) {
                            val entry = all.nextElement()
                            if (entry.isDirectory) continue
                            entries++
                            if (entry.name == TESTCONTAINERS) testcontainers = true
                            hooks(entry.name, { zip.getInputStream(entry).use { it.readBytes().decodeToString() } }, file.name)
                                .forEach(discoveryHooks::add)
                            visit(
                                entry.name, { zip.getInputStream(entry).use { it.readBytes().decodeToString() } },
                                asked, present, texts, engines, found, file,
                            )
                        }
                    }
                }
            }.onFailure { unread += file.name }
        }
        val allPresent = present.values.flatten().toSet()
        val allTexts = texts.values.fold(mutableMapOf<String, String>()) { all, t -> t.forEach(all::putIfAbsent); all }
        val local = found.associateWith { (name, holder) ->
            ReviewedLibraries.onClasspath(
                name.substringAfterLast('/'), present[holder].orEmpty()::contains, { texts[holder]?.get(it) },
            )
        }
        val reviewedInOwnJar = local.filter { it.value.standing == ReviewedLibraries.Standing.REVIEWED }
            .keys.map { it.first.substringAfterLast('/') }.toSet()
        val natives = found.map { key ->
            val (name, holder) = key
            val fileName = name.substringAfterLast('/')
            val verdict = local.getValue(key).takeIf { it.standing == ReviewedLibraries.Standing.REVIEWED }
                ?: ReviewedLibraries.onClasspath(fileName, allPresent::contains, allTexts::get).let { global ->
                    // A loader in another jar is how some libraries ship (Netty's transports), but
                    // not when the same file sits beside its own loader elsewhere: then this is a copy.
                    if (global.standing == ReviewedLibraries.Standing.REVIEWED && fileName in reviewedInOwnJar) {
                        ReviewedLibraries.Verdict(
                            ReviewedLibraries.Standing.UNCHECKED,
                            "a copy of a reviewed library away from its own loader",
                        )
                    } else {
                        global
                    }
                }
            Native(fileName, holder.name, verdict)
        }
        return Result(engines.toList(), natives, unread, testcontainers, discoveryHooks.toList())
    }

    /**
     * The discovery hooks [name], an entry of the classpath entry [jar], registers: none for any other
     * entry, or yoriwake's own. A file it cannot parse names none, leaving the entry's other findings.
     */
    private fun hooks(name: String, read: () -> String, jar: String): List<String> = runCatching {
        val service = DISCOVERY_SERVICES[name]
        when {
            service != null -> read().lineSequence().map { it.substringBefore('#').trim() }
                .filter { it.isNotEmpty() && !it.startsWith("io.github.zeuspizza.yoriwake.") }
                .map { "$jar registers $it as a ${service.substringAfterLast('.')}" }.toList()
            name == PLATFORM_PROPERTIES -> java.util.Properties().apply { load(read().reader()) }.getProperty(CLASS_ORDER)
                ?.trim()?.takeIf { it.isNotEmpty() }?.let { listOf("$jar sets $it as the class orderer") }.orEmpty()
            else -> emptyList()
        }
    }.getOrDefault(emptyList())

    private fun visit(
        name: String,
        read: () -> String,
        asked: Set<String>,
        present: MutableMap<File, MutableSet<String>>,
        texts: MutableMap<File, MutableMap<String, String>>,
        engines: MutableSet<String>,
        found: MutableList<Pair<String, File>>,
        holder: File,
    ) {
        if (name in asked) {
            present.getOrPut(holder) { mutableSetOf() } += name
            if (!name.endsWith(".class")) texts.getOrPut(holder) { mutableMapOf() }.putIfAbsent(name, read())
        }
        if (name == ENGINE_SERVICE) {
            read().lineSequence().map { it.substringBefore('#').trim() }.filter(String::isNotEmpty).forEach(engines::add)
        }
        if (NATIVE.matches(name.substringAfterLast('/'))) found += name to holder
    }
}
