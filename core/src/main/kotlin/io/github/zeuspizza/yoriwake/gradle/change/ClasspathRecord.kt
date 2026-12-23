package io.github.zeuspizza.yoriwake.gradle.change

import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * A test task's resolved runtime classpath, in order, with which entries are library modules: what a
 * dependency bump is judged against. A dating capture writes it beside the map ([FILE] and
 * [DIRS_FILE]); a selecting run computes it again and compares.
 *
 * Each entry is keyed as [ClasspathFiles.table] keys it, so another checkout or machine names it
 * alike. A module is named by its identity (`group:name`, plus classifier and extension when not a
 * plain jar), wherever its jar lies: a file repository inside the checkout holds modules too. For
 * each module jar, every directory's entry names are digested, so a name a new version adds is seen
 * without the old jar.
 */
internal object ClasspathRecord {

    const val FILE = "classpath.tsv"
    const val DIRS_FILE = "classpath-dirs.tsv"

    /** Where a capturing run hands the record to the decode, as the classpath files are. */
    fun pending(mapDir: File) = File(mapDir, "$FILE.pending")

    fun pendingDirs(mapDir: File) = File(mapDir, "$DIRS_FILE.pending")

    /**
     * The module jars of the classpath the test JVM starts with, `path \t identity`, for the agent to
     * tell their reads apart and the decode to name them.
     */
    const val MODULES_FILE = "jar-modules.tsv"

    const val MODULE = "module"
    const val PROJECT = "project"
    const val OTHER = "file"

    /** What a module whose path names its content records as its digest. */
    const val NAMED = "named"

    data class Entry(
        val kind: String,
        /** A module's identity; any other entry's key. */
        val identity: String,
        val key: String,
        /** A module's content, [NAMED] when [key] names it; `-` for any other entry. */
        val digest: String,
        /** Where it is on this machine; never written. */
        val file: File? = null,
    )

    data class Record(
        val entries: List<Entry>,
        /**
         * Module identity to [directories]' rows: each directory (`a/b/`, `/` for the jar's root) to
         * the digest of its entry names. Only a key ending in `/` is a directory; [names] gives those.
         */
        val dirs: Map<String, Map<String, String>>,
    ) {
        val modules: List<Entry> get() = entries.filter { it.kind == MODULE }
    }

    /**
     * The record of [classpath], whose module files [modules] names with their identities. A module
     * jar that cannot be listed digests every directory as unreadable, which never equals anything.
     */
    fun of(
        classpath: Collection<File>,
        modules: Map<File, String>,
        buildDirs: Collection<String>,
        rootDir: File,
        homes: Map<String, File>,
        digests: DigestMemo? = null,
    ): Record {
        val identities = modules.mapKeys { it.key.absoluteFile }
        val transforms = TransformedEntries(digests ?: DigestMemo()).apply { readAhead(modules.keys) }
        val entries = ClasspathFiles.keys(classpath, buildDirs, rootDir, homes).map { (file, key, read, transformed) ->
            val identity = identities[file]
            // Gradle may write a transformed jar again with other entry timestamps.
            val digest = {
                if (transformed != null) transforms.digest(transformed) else if (read == ClasspathFiles.Read.NAMED) NAMED else sha256(file)
            }
            when {
                identity != null -> Entry(MODULE, identity, key, digest(), file)
                read == ClasspathFiles.Read.BUILT -> Entry(PROJECT, key, key, "-", file)
                else -> Entry(OTHER, key, key, "-", file)
            }
        }
        val dirs = entries.filter { it.kind == MODULE }.associate { it.identity to directories(it.file!!) }
        return Record(entries, dirs)
    }

    /**
     * The key under which [directories] digests what the JDK's class loader takes from the jar's
     * manifest when it opens the jar: its `Class-Path` and `Multi-Release`. Never a directory.
     */
    const val MANIFEST = "#manifest"

    /**
     * The key under which [directories] digests what the JDK's boot layer takes from a jar on the
     * module path: its module descriptors or, for a jar without one, the name it gets and the
     * services its files declare. A record without it is an older yoriwake's. Never a directory.
     */
    const val DESCRIPTOR = "#descriptor"

    /** The key a jar has when it names its module itself, with how: [DECLARED], [DECLARED_FOR_SOME] or [IN_MANIFEST]. Never a directory. */
    private const val NAMES_MODULE = "#names-module"

    /** By a descriptor every JDK with a module path finds. */
    private const val DECLARED = "declared"

    /** By a descriptor only a JDK from some version after 9 on finds: an older one takes the jar for an automatic module. */
    private const val DECLARED_FOR_SOME = "declared-for-some"
    private const val IN_MANIFEST = "manifest"

    /**
     * Before a directory whose name could be a package's, with the lowest JDK version that finds a
     * class directly in it and the lowest that finds any file there, `-` for none, 0 for every JDK.
     * Left out where both are 0. Never a directory.
     */
    private const val FOUND_FROM = "#found-from:"

    /** Before a directory that holds files and has no entry of its own. Never a directory. */
    private const val NO_ENTRY = "#no-entry:"

    /** Before a directory that has an entry and holds no file. Never a directory. */
    private const val ENTRY_ONLY = "#entry-only:"

    /**
     * Each directory of the jar at [file] with the digest of the names directly in it, its
     * subdirectories' names (`b/`) included, so a lookup of `a/b` or a scan of `a/` sees a new
     * subdirectory; [MANIFEST] and [DESCRIPTOR]; and what [addedPackage] and [directoryEntries] read.
     * In a multi-release jar, a file under `META-INF/versions/<n>/` counts in its plain directory too,
     * the one a test looks it up in, with the lowest version that has it: a JDK finds it there or not
     * by that alone, so a versioned copy of a file the base holds changes nothing. A file that is not
     * a readable jar digests as unreadable.
     */
    fun directories(file: File): Map<String, String> {
        if (!file.isFile) return mapOf("/" to ClasspathFiles.UNREADABLE)
        return runCatching { java.util.jar.JarFile(file, false).use { jar -> directories(jar, file) } }
            .getOrElse { mapOf("/" to ClasspathFiles.UNREADABLE) }
    }

    private fun directories(jar: java.util.jar.JarFile, file: File): Map<String, String> {
        val attributes = jar.manifest?.mainAttributes
        val multiRelease = isMultiRelease(attributes)
        val (entries, files) = jar.entries().asSequence().map { it.name }.toList().partition { it.endsWith("/") }
        // Each file by the name a class loader finds it by, with the version from which a JDK does.
        val names = lowestVersions(files, multiRelease)
        val listed = sortedMapOf<String, MutableSet<String>>()
        for ((name, version) in names) {
            var child = name
            var parent = parentOf(name)
            listed.getOrPut(parent) { sortedSetOf() }.add(child.substringAfterLast('/') + if (version == 0) "" else "@$version")
            // Each directory above names the one below it.
            while (parent != "/") {
                child = parent
                parent = parentOf(parent.removeSuffix("/"))
                listed.getOrPut(parent) { sortedSetOf() }.add(child.removeSuffix("/").substringAfterLast('/') + "/")
            }
        }
        val rows = listed.mapValuesTo(sortedMapOf()) { (_, inDir) -> digest(inDir.joinToString("\n")).take(16) }
        rows[MANIFEST] = digest(listOf("Class-Path", "Multi-Release").joinToString("\n") { "$it=${attributes?.getValue(it).orEmpty()}" }).take(16)
        rows[DESCRIPTOR] = digest(moduleOf(jar, file, files, multiRelease).joinToString("\n")).take(16)
        when {
            declaresItsModule(files, multiRelease) -> rows[NAMES_MODULE] = DECLARED
            files.any { it.substringAfterLast('/') == MODULE_INFO } -> rows[NAMES_MODULE] = DECLARED_FOR_SOME
            attributes?.getValue(MODULE_NAME) != null -> rows[NAMES_MODULE] = IN_MANIFEST
        }
        val classFrom = hashMapOf<String, Int>()
        val fileFrom = hashMapOf<String, Int>()
        for ((name, version) in names) {
            fileFrom.merge(parentOf(name), version, ::minOf)
            if (name.endsWith(".class")) classFrom.merge(parentOf(name), version, ::minOf)
        }
        listed.keys.filter { namesAPackage(it) && (classFrom[it] != 0 || fileFrom[it] != 0) }
            .forEach { rows[FOUND_FROM + it.removeSuffix("/")] = "${classFrom[it] ?: "-"},${fileFrom[it] ?: "-"}" }
        val own = entries.toHashSet()
        (listed.keys - own - "/").forEach { rows[NO_ENTRY + it.removeSuffix("/")] = "-" }
        (own - listed.keys).forEach { rows[ENTRY_ONLY + it.removeSuffix("/")] = "-" }
        return rows
    }

    /** The directories of [directories]' rows, without what else it records. */
    fun names(rows: Map<String, String>): Set<String> = rows.keys.filterTo(linkedSetOf()) { it.endsWith("/") }

    /** Whether the jar of [rows] names its module itself; true for an older yoriwake's record, which does not say. */
    fun namesItsModule(rows: Map<String, String>): Boolean = NAMES_MODULE in rows || DESCRIPTOR !in rows

    /**
     * A directory that some JDK takes for a package of the [new] jar's module on the module path and did
     * not for the [old] one's, or null. The JDK takes any file for its package's where the jar declares
     * its module, and a class alone where it does not; both count where that depends on the JDK.
     */
    fun addedPackage(old: Map<String, String>, new: Map<String, String>): String? {
        val classes = { rows: Map<String, String> -> packagesFrom(rows, 0) }
        val anyFile = { rows: Map<String, String> -> packagesFrom(rows, 1) }
        val taken = when (new[NAMES_MODULE]) {
            DECLARED -> listOf(anyFile)
            DECLARED_FOR_SOME -> listOf(classes, anyFile)
            else -> listOf(classes)
        }
        return taken.firstNotNullOfOrNull { packages ->
            val before = packages(old)
            packages(new).entries.firstOrNull { (directory, from) -> before[directory].let { it == null || from < it } }?.key
        }
    }

    /** Each directory with the lowest JDK version that finds a class in it, or with [part] 1 any file ([FOUND_FROM]). */
    private fun packagesFrom(rows: Map<String, String>, part: Int): Map<String, Int> =
        names(rows).filter(::namesAPackage).mapNotNull { directory ->
            val from = rows[FOUND_FROM + directory.removeSuffix("/")]?.split(',')?.get(part) ?: "0"
            from.toIntOrNull()?.let { directory to it }
        }.toMap()

    /**
     * The directories the jar has an entry for, each with the lowest JDK version that finds it by that
     * name; none when an older yoriwake recorded [rows], which does not say.
     */
    fun directoryEntries(rows: Map<String, String>): Map<String, Int> {
        if (DESCRIPTOR !in rows) return emptyMap()
        val entries = names(rows).filter { it != "/" && NO_ENTRY + it.removeSuffix("/") !in rows } +
            rows.keys.filter { it.startsWith(ENTRY_ONLY) }.map { it.removePrefix(ENTRY_ONLY) + "/" }
        return lowestVersions(entries, multiRelease = true)
    }

    /**
     * [entries] by their own names, 0 for every JDK, and with [multiRelease] those under
     * `META-INF/versions/` by their plain names too, each with the lowest version that has it.
     */
    private fun lowestVersions(entries: List<String>, multiRelease: Boolean): Map<String, Int> {
        val versions = entries.associateWithTo(linkedMapOf()) { 0 }
        if (multiRelease) for (entry in entries) plainName(entry)?.let { versions.merge(it, versionOf(entry), ::minOf) }
        return versions
    }

    /** Whether the JDK's module system takes [directory] for a package: `META-INF/` and `a-b/` it does not. */
    private fun namesAPackage(directory: String) = directory != "/" && directory.removeSuffix("/").split('/').all { part ->
        part.isNotEmpty() && Character.isJavaIdentifierStart(part[0]) && part.all(Character::isJavaIdentifierPart)
    }

    fun isMultiRelease(attributes: java.util.jar.Attributes?) = attributes?.getValue("Multi-Release")?.trim().equals("true", ignoreCase = true)

    /** The name a class loader finds a multi-release jar's entry [name] by; null when that is [name] itself, or none. */
    fun plainName(name: String): String? = VERSIONED.matchEntire(name)?.groupValues?.get(2)
        ?.takeUnless { it.startsWith("META-INF/") || it == MODULE_INFO }

    private fun versionOf(name: String): Int = VERSIONED.matchEntire(name)!!.groupValues[1].toInt()

    /** The JDK reads no version below 9. */
    private val VERSIONED = Regex("META-INF/versions/(9|[1-9][0-9]{1,5})/(.+)")
    private const val MODULE_INFO = "module-info.class"
    private const val MODULE_NAME = "Automatic-Module-Name"
    private const val SERVICES = "META-INF/services/"

    /**
     * What the JDK's boot layer reads of [jar] on the module path: its own descriptor alone where it
     * [declaresItsModule], else the name and services an automatic module gets from its manifest, its
     * file name and its service files.
     */
    private fun moduleOf(jar: java.util.jar.JarFile, file: File, files: List<String>, multiRelease: Boolean): List<String> {
        fun bytes(name: String) = jar.getInputStream(jar.getEntry(name)).use { it.readBytes() }
        val descriptors = files.filter { it.substringAfterLast('/') == MODULE_INFO }.sorted().map { "$it=" + descriptorOf(bytes(it)) }
        val manifestName = jar.manifest?.mainAttributes?.getValue(MODULE_NAME)
        // Gradle before 9.5 reads the manifest only at the start of the jar, and without it finds neither
        // a name nor a versioned descriptor: the same jar with its manifest elsewhere stays on the class path.
        // The line also tells a name of the jar's own, which can put it on the module path, from the same
        // one its file name gives it, which does not.
        val described = if (MODULE_INFO in files || descriptors.isEmpty() && manifestName == null) descriptors else descriptors +
            "manifest first=${file.inputStream().buffered().use { java.util.jar.JarInputStream(it).manifest != null }}"
        if (declaresItsModule(files, multiRelease)) return described
        val name = manifestName ?: automaticName(file.name)
        val services = files.filter { it.startsWith(SERVICES) && '/' !in it.removePrefix(SERVICES) }.sorted().map { service ->
            // In their order, the one ServiceLoader finds them in, without comments.
            "$service=" + bytes(service).decodeToString().lines().map { it.substringBefore('#').trim() }.filter(String::isNotEmpty)
        }
        return described + "$MODULE_NAME=$name" + services
    }

    /** Whether every JDK with a module path finds a descriptor in a jar of [files]; any other is an automatic module on some. */
    private fun declaresItsModule(files: List<String>, multiRelease: Boolean) =
        MODULE_INFO in files || multiRelease && "META-INF/versions/9/$MODULE_INFO" in files

    /** The module name the JDK derives from a jar's file name, its version left out. */
    private fun automaticName(fileName: String): String {
        val name = fileName.removeSuffix(".jar")
        val unversioned = VERSION.find(name)?.let { name.substring(0, it.range.first) } ?: name
        return unversioned.replace(Regex("[^A-Za-z0-9]+"), ".").trim('.')
    }

    private val VERSION = Regex("-[0-9]+(\\.|$)")

    /**
     * What a module descriptor declares, without the versions the compiler writes into it: those move
     * with every release and decide nothing. The bytes themselves where they do not parse.
     */
    private fun descriptorOf(bytes: ByteArray): String = runCatching {
        // Read as a Java 9 class file: the JDK refuses one newer than itself, and a descriptor's format has not moved since.
        val readable = bytes.copyOf().also { it[6] = 0; it[7] = 53 }
        val module = java.lang.module.ModuleDescriptor.read(java.nio.ByteBuffer.wrap(readable))
        fun Collection<Any>.text() = map { it.toString() }.sorted().toString()
        listOf(
            module.name(), module.modifiers().text(),
            module.requires().map { "${it.modifiers().text()} ${it.name()}" }.text(),
            module.exports().map { "${it.modifiers().text()} ${it.source()} ${it.targets().text()}" }.text(),
            module.opens().map { "${it.modifiers().text()} ${it.source()} ${it.targets().text()}" }.text(),
            module.uses().text(),
            // Their order is the one ServiceLoader finds them in.
            module.provides().map { "${it.service()} ${it.providers()}" }.text(),
        ).joinToString(" ")
    }.getOrElse { MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) } }

    /** The directory holding [name], `a/b/` or `/` for the jar's root. */
    fun parentOf(name: String) = name.substringBeforeLast('/', "").let { if (it.isEmpty()) "/" else "$it/" }

    fun write(entriesFile: File, dirsFile: File, record: Record) {
        writeAtomically(entriesFile, record.entries.joinToString("") { Tsv.join(it.kind, it.identity, it.key, it.digest) + "\n" })
        writeAtomically(
            dirsFile,
            record.dirs.entries.sortedBy { it.key }.flatMap { (identity, dirs) ->
                dirs.map { (dir, digest) -> Tsv.join(identity, dir, digest) + "\n" }
            }.joinToString(""),
        )
    }

    /** The record [write] wrote, or null when either file is missing, torn or malformed. */
    fun read(entriesFile: File, dirsFile: File): Record? = runCatching {
        if (!entriesFile.isFile || !dirsFile.isFile) return null
        val entryText = entriesFile.readText()
        val dirText = dirsFile.readText()
        if ((entryText.isNotEmpty() && !entryText.endsWith("\n")) || (dirText.isNotEmpty() && !dirText.endsWith("\n"))) return null
        val entries = entryText.lines().filter(String::isNotEmpty).map { line ->
            val parts = Tsv.split(line)
            if (parts.size != 4) return null
            Entry(parts[0], parts[1], parts[2], parts[3])
        }
        val dirs = LinkedHashMap<String, MutableMap<String, String>>()
        for (line in dirText.lines().filter(String::isNotEmpty)) {
            val parts = Tsv.split(line)
            if (parts.size != 3) return null
            dirs.getOrPut(parts[0]) { sortedMapOf() }[parts[1]] = parts[2]
        }
        Record(entries, dirs)
    }.getOrNull()

    fun readMap(mapDir: File): Record? = read(File(mapDir, FILE), File(mapDir, DIRS_FILE))

    /** Writes [MODULES_FILE] for the agent and the decode. */
    fun writeModules(file: File, record: Record) {
        writeAtomically(file, record.modules.joinToString("") { Tsv.join(it.file!!.absolutePath, it.identity) + "\n" })
    }

    /** [MODULES_FILE] as absolute path to identity; null when it cannot be read. */
    fun readModules(file: File): Map<String, String>? = runCatching {
        if (!file.isFile) return null
        file.readLines().filter(String::isNotEmpty).associate { line ->
            val parts = Tsv.split(line)
            if (parts.size != 2) return null
            parts[0] to parts[1]
        }
    }.getOrNull()

    private fun sha256(file: File): String = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrDefault(ClasspathFiles.UNREADABLE)

    private fun digest(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
