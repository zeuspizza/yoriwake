package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import java.io.File
import java.security.MessageDigest

/**
 * Whether a map's content is one a trusted run vouched for. A pull request can restore a map from a
 * cache scope it wrote itself, which no reviewer sees; on a run given a trusted-map list, a map
 * narrows only when the list names its exact digest. Without a list nothing is checked.
 */
internal object MapProvenance {

    /**
     * Every map file a selecting run or the test JVM reads to decide what runs: the files the decode
     * writes. The digest and the check read this one list, so they cannot drift apart.
     */
    val DIGESTED: List<String> = listOf(
        AgentContract.COVERAGE_FILE,
        AgentContract.POSITIONS_FILE,
        AgentContract.FIRST_TOUCH_FILE,
        AgentContract.NAMED_TOUCH_FILE,
        AgentContract.RESOURCE_TOUCH_FILE,
        AgentContract.JVM_MODE_FILE,
        AgentContract.ENVIRONMENT_FILE,
        AgentContract.ENVIRONMENT_FINGERPRINTS_FILE,
        EnvironmentFingerprint.SALT_FILE,
        TestInputs.FILE,
        TestInputs.BLOCKS_FILE,
        AgentContract.SCOPE_FILE,
        AgentContract.EFFECTIVE_SCOPE_FILE,
        AgentContract.LOADED_FILE,
        AgentContract.LOADED_PROVENANCE_FILE,
        AgentContract.LOADED_SCOPE_FILE,
        CoverageDecoder.CONSTANTS_FILE,
        CoverageDecoder.CLASS_DIGESTS_FILE,
        CoverageDecoder.ANNOTATION_DIGESTS_FILE,
        CoverageDecoder.METADATA_DIGESTS_FILE,
        AgentContract.METADATA_FIRST_TOUCH_FILE,
        AgentContract.METADATA_NAMED_TOUCH_FILE,
        CoverageDecoder.RESOURCE_DIGESTS_FILE,
        CoverageDecoder.CAPTURE_COMMIT_FILE,
        WorkingTree.SNAPSHOT_FILE,
        AgentContract.MAP_SCHEMA_VERSION_FILE,
        AgentContract.JAR_TOUCH_FILE,
        AgentContract.MISS_TOUCH_FILE,
        AgentContract.LISTING_TOUCH_FILE,
        AgentContract.DEBUG_TOUCH_FILE,
        AgentContract.ENV_READS_FILE,
        CoverageDecoder.LINE_DIGESTS_FILE,
        CoverageDecoder.CONSTANT_FIELDS_FILE,
        CoverageDecoder.MASKED_DIGESTS_FILE,
        CoverageDecoder.UNORDERED_DIGESTS_FILE,
        io.github.zeuspizza.yoriwake.gradle.change.ClasspathRecord.FILE,
        io.github.zeuspizza.yoriwake.gradle.change.ClasspathRecord.DIRS_FILE,
        CoverageDecoder.JACOCO_VERSION_FILE,
    ).sorted()

    /**
     * The file lists earlier releases digested, frozen as they were released: a release that adds a
     * map file changes every digest, so a trusted-map list its predecessor wrote names none of this
     * version's. Recognising one changes only the refusal's reason, never the verdict: an earlier
     * list covers none of the files this version added, so it vouches for none of them. Names are
     * literals, so renaming a constant later cannot move a frozen list.
     */
    class EarlierScheme(val releases: String, files: List<String>) {
        val files: List<String> = files.sorted()
    }

    val EARLIER: List<EarlierScheme> = listOf(
        EarlierScheme(
            "0.2.0",
            listOf(
                "coverage.tsv", "positions.tsv", "first-touch.tsv", "named-touch.tsv", "jvm-mode.tsv",
                "scope", "effective-scope", "loaded.txt", "loaded-provenance", "loaded-scope", "constants",
                "class-digests", "annotation-digests", "resource-digests", "capture-commit",
                "worktree-snapshot", "schema-version",
            ),
        ),
        EarlierScheme(
            "0.3.0 to 0.5.0",
            listOf(
                "coverage.tsv", "positions.tsv", "first-touch.tsv", "named-touch.tsv", "resource-touch.tsv",
                "jvm-mode.tsv", "environment.tsv", "environment-fingerprints.tsv", "fingerprint-salt", "scope",
                "effective-scope", "loaded.txt", "loaded-provenance", "loaded-scope", "constants", "class-digests",
                "annotation-digests", "resource-digests", "capture-commit", "worktree-snapshot", "schema-version",
            ),
        ),
        EarlierScheme(
            "0.6.0",
            listOf(
                "coverage.tsv", "positions.tsv", "first-touch.tsv", "named-touch.tsv", "resource-touch.tsv",
                "jvm-mode.tsv", "environment.tsv", "environment-fingerprints.tsv", "fingerprint-salt", "scope",
                "effective-scope", "loaded.txt", "loaded-provenance", "loaded-scope", "constants", "class-digests",
                "annotation-digests", "resource-digests", "capture-commit", "worktree-snapshot", "schema-version",
                "jar-touch.tsv", "miss-touch.tsv", "debug-touch.tsv", "line-digests", "classpath.tsv",
                "classpath-dirs.tsv",
            ),
        ),
        EarlierScheme(
            "0.7.0",
            listOf(
                "coverage.tsv", "positions.tsv", "first-touch.tsv", "named-touch.tsv", "resource-touch.tsv",
                "jvm-mode.tsv", "environment.tsv", "environment-fingerprints.tsv", "fingerprint-salt", "scope",
                "effective-scope", "loaded.txt", "loaded-provenance", "loaded-scope", "constants", "class-digests",
                "annotation-digests", "resource-digests", "capture-commit", "worktree-snapshot", "schema-version",
                "jar-touch.tsv", "miss-touch.tsv", "debug-touch.tsv", "line-digests", "constant-fields",
                "class-digests-masked", "classpath.tsv", "classpath-dirs.tsv", "jacoco-version",
            ),
        ),
        EarlierScheme(
            "0.8.0 to 0.9.0",
            listOf(
                "coverage.tsv", "positions.tsv", "first-touch.tsv", "named-touch.tsv", "resource-touch.tsv",
                "jvm-mode.tsv", "environment.tsv", "environment-fingerprints.tsv", "fingerprint-salt",
                "test-inputs.tsv", "test-inputs-blocks.tsv", "scope", "effective-scope", "loaded.txt",
                "loaded-provenance", "loaded-scope", "constants", "class-digests", "annotation-digests",
                "resource-digests", "capture-commit", "worktree-snapshot", "schema-version", "jar-touch.tsv",
                "miss-touch.tsv", "debug-touch.tsv", "line-digests", "constant-fields", "class-digests-masked",
                "class-digests-unordered", "classpath.tsv", "classpath-dirs.tsv", "jacoco-version",
            ),
        ),
        EarlierScheme(
            "0.10.0 to 0.11.0",
            listOf(
                "coverage.tsv", "positions.tsv", "first-touch.tsv", "named-touch.tsv", "resource-touch.tsv",
                "jvm-mode.tsv", "environment.tsv", "environment-fingerprints.tsv", "fingerprint-salt",
                "test-inputs.tsv", "test-inputs-blocks.tsv", "scope", "effective-scope", "loaded.txt",
                "loaded-provenance", "loaded-scope", "constants", "class-digests", "annotation-digests",
                "metadata-digests", "metadata-first-touch.tsv", "metadata-named-touch.tsv", "resource-digests",
                "capture-commit", "worktree-snapshot", "schema-version", "jar-touch.tsv", "miss-touch.tsv",
                "debug-touch.tsv", "line-digests", "constant-fields", "class-digests-masked",
                "class-digests-unordered", "classpath.tsv", "classpath-dirs.tsv", "jacoco-version",
            ),
        ),
    )

    /**
     * What a report reads, or `carryCoverage` puts into one, and no run selects by: part of the digest only
     * where the map has it, so that a map without one keeps the digest it always had, and a list that names
     * it stays good. One left behind by another recording, as by a version that does not know the file, is
     * read by nothing and so counts as none.
     */
    private val WHERE_PRESENT = listOf(LineTable.TABLE_FILE, ProbeStore.FILE)

    private fun digestedIn(mapDir: File) = DIGESTED + WHERE_PRESENT.filter { File(mapDir, it).exists() && isCurrent(mapDir, it) }

    private fun isCurrent(mapDir: File, name: String): Boolean = CoverageDecoder.recordsStamp(mapDir).let { stamp ->
        if (name == ProbeStore.FILE) ProbeStore.isCurrent(mapDir, stamp) else LineTable.isCurrent(mapDir, stamp)
    }

    /** Each file's name, length and bytes in a fixed order; an absent file contributes its name and `-`. */
    fun digest(mapDir: File, files: List<String> = digestedIn(mapDir)): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        files.forEach { name ->
            digest.update(name.toByteArray(Charsets.UTF_8))
            digest.update(0)
            val file = File(mapDir, name)
            if (!file.isFile) {
                digest.update('-'.code.toByte())
                return@forEach
            }
            digest.update(file.length().toString().toByteArray(Charsets.UTF_8))
            digest.update(0)
            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Written after every decode that writes a digested file, for a caller to list the map by. */
    fun writeDigest(mapDir: File): String = digest(mapDir).also { writeAtomically(File(mapDir, AgentContract.MAP_DIGEST_FILE), "sha256 $it\n") }

    /** Beside the map a recording of this clone wrote: its digest under the clone's secret, which no cache takes along. */
    const val RECORDED_HERE_FILE = "map-recorded-here"

    /** Notes that this clone recorded the map in [mapDir] as it now is, of [digest]. Nothing in a directory that is no clone's. */
    fun noteRecordedHere(rootDir: File, mapDir: File, digest: String = digest(mapDir)) {
        val file = File(mapDir, RECORDED_HERE_FILE)
        val note = CloneSecret.readOrCreate(rootDir)?.let { ValueDigests.hmac(it, RECORDED_HERE_FILE, "${mapDir.name}\n$digest") }
        if (note == null) file.delete() else writeAtomically(file, "$note\n")
    }

    /** Whether the map in [mapDir] is, to the byte, one [noteRecordedHere] was told of in this clone. */
    fun isRecordedHere(rootDir: File, mapDir: File): Boolean = runCatching {
        val secret = CloneSecret.read(rootDir) ?: return false
        File(mapDir, RECORDED_HERE_FILE).readText().trim() == ValueDigests.hmac(secret, RECORDED_HERE_FILE, "${mapDir.name}\n${digest(mapDir)}")
    }.getOrDefault(false)

    /** Whether the map in [mapDir] is the one the trusted-map list names by [listed], or this clone's own. */
    fun isVouchedFor(rootDir: File, mapDir: File, listed: String?): Boolean =
        listed != null && verify(mapDir, listed).refusal == null || isRecordedHere(rootDir, mapDir)

    private val HEX = Regex("[0-9a-f]{64}")

    /**
     * `yoriwake.trustedMaps`'s lines, `<map directory name>\t<sha256 hex>`, as a map. A malformed
     * line is the caller's mistake and fails the build; a map it does not name is not an error.
     */
    fun parseTrustedList(text: String, origin: String): Map<String, String> =
        text.lines().filter(String::isNotBlank).associate { line ->
            val fields = line.trim().split('\t')
            require(fields.size == 2 && fields[0].isNotEmpty() && HEX.matches(fields[1])) {
                "[yoriwake] $origin: \"$line\" is not a `<map directory name><tab><sha256 hex>` line."
            }
            fields[0] to fields[1]
        }

    sealed interface Verdict {
        /** The refusal a run makes on this verdict, as its kind and reason; null when trusted. */
        val refusal: Pair<RefusalKind, String>?

        data class Trusted(val digest: String) : Verdict {
            override val refusal: Pair<RefusalKind, String>? get() = null
        }

        data class Unverified(val reason: String) : Verdict {
            override val refusal get() = RefusalKind.MAP_UNVERIFIED to reason
        }

        data class Untrusted(val reason: String) : Verdict {
            override val refusal get() = RefusalKind.MAP_UNTRUSTED to reason
        }
    }

    /** [listed] is the digest the trusted list names for this map directory, or null when it names none. */
    fun verify(mapDir: File, listed: String?): Verdict {
        val digest = runCatching { digest(mapDir) }.getOrElse {
            return Verdict.Unverified("the map's files could not be read to check them ($it)")
        }
        if (listed == null) {
            return Verdict.Unverified(
                "the trusted-map list does not name the map ${mapDir.name}, so no trusted run vouched for it"
            )
        }
        if (listed != digest) {
            val earlier = EARLIER.firstOrNull { runCatching { digest(mapDir, it.files) }.getOrNull() == listed }
            if (earlier != null) {
                return Verdict.Untrusted(
                    "the trusted-map list was written by yoriwake ${earlier.releases}, whose digest covers a " +
                        "different set of files than this version checks (digest $digest, listed $listed); " +
                        "the default branch's next run on this version lists the map anew and restores narrowing"
                )
            }
            return Verdict.Untrusted(
                "the map is not what the trusted-map list vouches for (digest $digest, listed $listed)"
            )
        }
        return Verdict.Trusted(digest)
    }

    /** Removes an untrusted map, so the capture that follows holds only what it observes. */
    fun clear(mapDir: File) {
        (DIGESTED + AgentContract.MAP_DIGEST_FILE).forEach { File(mapDir, it).delete() }
        (WHERE_PRESENT + RECORDED_HERE_FILE).forEach { File(mapDir, it).delete() }
    }
}
