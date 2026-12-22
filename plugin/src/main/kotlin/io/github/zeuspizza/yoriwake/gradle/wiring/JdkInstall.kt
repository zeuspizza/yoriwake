package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.TestInputs
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.testing.Test
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.KeyStore
import java.security.MessageDigest
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap

/**
 * Which JDK an install directory holds, told by its files: the same archive unpacked under two paths
 * reads the same, and an install any of whose files differs reads as another.
 */
internal object JdkInstall {

    /**
     * One install as last read: what its files looked like without opening them, and the digest of
     * their content. An edit in place that keeps a file's size, time and inode is not seen.
     */
    private class Read(val state: String, val digest: String)

    /** Kept for the daemon's life, as a build may have many test tasks on one JDK of some hundred megabytes. */
    private val reads = ConcurrentHashMap<File, Read>()

    /**
     * A digest of the files beneath [home] by relative path, content and whether each may be run,
     * links followed; null when one cannot be read, a link loops, or [home] has no `release` file.
     */
    fun digestOf(home: File): String? = runCatching {
        if (!File(home, "release").isFile) return null
        reads.compute(home) { _, last ->
            val files = filesOf(home.toPath())
            val state = digest(files.map { (name, file) -> "$name\u0000${file.state}" })
            last?.takeIf { it.state == state }
                ?: Read(state, digest(files.map { (name, file) -> "$name\u0000${file.content()}" }))
        }?.digest
    }.getOrNull()

    private class Entry(val state: String, val content: () -> String)

    private fun filesOf(home: Path): Map<String, Entry> {
        val files = sortedMapOf<String, Entry>()
        Files.walkFileTree(home, EnumSet.of(FileVisitOption.FOLLOW_LINKS), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                val name = home.relativize(file).joinToString("/")
                if (emptyMarker(name, attributes)) return FileVisitResult.CONTINUE
                files[name] = when {
                    // A link to nothing, as a packaged JDK has to sources that are not installed.
                    attributes.isSymbolicLink -> "link ${Files.readSymbolicLink(file)}".let { Entry(it) { it } }
                    // Written by `java -Xshare:dump` from the classes, no two dumps alike. That there is
                    // one counts: without it `-Xshare:on` starts no JVM.
                    attributes.isRegularFile && attributes.size() > 0L && CLASS_DATA_ARCHIVE.matches(name) ->
                        "class data".let { Entry(it) { it } }
                    attributes.isRegularFile -> {
                        // A copy that lost it on lib/jspawnhelper starts, and can start no process.
                        val runs = Files.isExecutable(file)
                        Entry("$runs ${attributes.size()} ${attributes.lastModifiedTime()} ${attributes.fileKey()}") {
                            "$runs ${(if (name in TRUST_STORES) certificatesOf(file) else null) ?: contentOf(file)}"
                        }
                    }
                    else -> throw IOException("$file is no regular file")
                }
                return FileVisitResult.CONTINUE
            }
        })
        return files
    }

    /**
     * An empty file one install of a JDK has and another may not, which changes nothing a test sees:
     * Gradle leaves two in a JDK it provisioned, `java.util.prefs` two in one it may write to.
     */
    private fun emptyMarker(name: String, attributes: BasicFileAttributes): Boolean =
        attributes.isRegularFile && attributes.size() == 0L && name in MARKERS

    private val MARKERS = setOf("provisioned.ok", ".ready", ".systemPrefs/.systemRootModFile", ".systemPrefs/.system.lock")

    private val CLASS_DATA_ARCHIVE = Regex("""(jre/)?(lib|bin)/([^/]+/)?(server|client|minimal)/classes[^/]*\.jsa""")

    private val TRUST_STORES = setOf("lib/security/cacerts", "jre/lib/security/cacerts")

    /**
     * What the JKS trust store [file] holds, without the times its certificates were imported at,
     * which differ when a CI step imports the same one on every run. Null when [file] is of another
     * format, does not open with the JDK's stock password, or holds more than certificates.
     */
    private fun certificatesOf(file: Path): String? = runCatching {
        val bytes = Files.readAllBytes(file)
        if (!bytes.take(JKS_MAGIC.size).toByteArray().contentEquals(JKS_MAGIC)) return null
        val store = KeyStore.getInstance("JKS").apply { load(bytes.inputStream(), "changeit".toCharArray()) }
        val certificates = store.aliases().toList().sorted().map { alias ->
            if (!store.isCertificateEntry(alias)) return null
            alias + "\u0000" + EnvironmentFingerprint.hex(store.getCertificate(alias).encoded)
        }
        "certificates " + digest(certificates)
    }.getOrNull()

    private val JKS_MAGIC = byteArrayOf(0xFE.toByte(), 0xED.toByte(), 0xFE.toByte(), 0xED.toByte())

    private fun contentOf(file: Path): String = TestInputs.contentOf(file.toFile()).also {
        if (it == "absent" || it == "unreadable") throw IOException("$file is $it")
    }

    private fun digest(lines: List<String>): String =
        EnvironmentFingerprint.hex(MessageDigest.getInstance("SHA-256").apply { lines.forEach { update("$it\u0000".toByteArray()) } }.digest())
}

/**
 * [JdkInstall.digestOf] for a value read while configuring: a reused configuration-cache entry asks
 * again, and the JDK's files do not each become an input of the entry.
 */
internal abstract class JdkInstallSource : ValueSource<String, JdkInstallSource.Parameters> {

    interface Parameters : ValueSourceParameters {
        val home: Property<String>
    }

    override fun obtain(): String? = JdkInstall.digestOf(File(parameters.home.get()))
}

/** The input property of a test task whose text names the home of the JDK its tests run on. */
internal const val LAUNCHER_METADATA = "javaLauncher.metadata"

/**
 * [shown], the text of [test]'s [LAUNCHER_METADATA], with the JDK's home replaced by what [jdk] says
 * of its files, so the same JDK installed elsewhere reads the same. [shown] itself, which holds the
 * path, when they cannot be read.
 */
internal fun byJdkFiles(test: Test, shown: String, jdk: (File) -> String?): String {
    val home = runCatching { test.javaLauncher.get().metadata.installationPath.asFile }.getOrNull() ?: return shown
    if (home.path !in shown) return shown
    return shown.replace(home.path, "<jdk ${jdk(home) ?: return shown}>")
}
