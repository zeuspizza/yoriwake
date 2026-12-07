package io.github.zeuspizza.yoriwake.gradle.breaking

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest

/**
 * Attempts on a restored map nobody vouched for. On a run given a trusted-map list, a map narrows
 * only when the list names its directory with its exact digest.
 */
class WhoWroteTheMapAttempts : BreakAttempt() {

    private fun source(path: String, body: String) = path to body.trimIndent()

    private val codec = source(
        "src/main/java/dev/sample/Codec.java",
        "package dev.sample;\npublic class Codec { public String encode(String s) { return new StringBuilder(s).reverse().toString(); } }",
    )

    private val other = source(
        "src/main/java/dev/sample/Other.java",
        "package dev.sample;\npublic class Other { public int one() { return 1; } }",
    )

    private val first = source(
        "src/test/java/dev/sample/A0UnrelatedTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A0UnrelatedTest { @Test void runsFirst() { assertEquals(1, new Other().one()); } }
        """,
    )

    private val codecTest = source(
        "src/test/java/dev/sample/A9CodecTest.java",
        """
        package dev.sample;
        import org.junit.jupiter.api.Test;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class A9CodecTest { @Test void reverses() { assertEquals("cba", new Codec().encode("abc")); } }
        """,
    )

    /** The list is given in the committed gradle.properties, since the selecting run's arguments are fixed. */
    private val suite = listOf(
        codec, other, first, codecTest, classOrderByName,
        "gradle.properties" to "yoriwake.trustedMaps=build/trusted.tsv\n",
    )

    private fun changeCodec(dir: File) {
        val file = File(dir, codec.first)
        file.writeText(file.readText().replace("reverse()", "reverse().append(\"!\")"))
    }

    private fun mapDir(dir: File): File =
        File(dir, ".gradle/yoriwake").listFiles().orEmpty().single(File::isDirectory)

    /** The digest the recording run wrote for the map, as a trusted run would have listed it. */
    private fun recordedDigest(mapDir: File): String =
        File(mapDir, AgentContract.MAP_DIGEST_FILE).readText().trim().removePrefix("sha256 ")

    private fun head(dir: File): String =
        ProcessBuilder("git", "rev-parse", "HEAD").directory(dir).start()
            .let { process -> process.inputStream.bufferedReader().readText().trim().also { process.waitFor() } }

    // Track: code reading. Boundary: MapProvenance.DIGESTED, the files the digest covers, against the
    // map files the selecting run reads. The most useful lie a restored map can tell is its capture
    // stamp: moved to HEAD, it switches off the widening that names a committed change. The list
    // vouches for the map as recorded, so the moved stamp must be caught by the digest.
    @Test
    fun `a map whose capture stamp was moved to HEAD is not the map the list vouches for`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("map-untrusted"), suite) {
            val map = mapDir(it)
            File(it, "build/trusted.tsv").writeText("${map.name}\t${recordedDigest(map)}\n")
            changeCodec(it)
            commit(it, "change Codec")
            File(map, "capture-commit").writeText(head(it) + "\n")
            File(it, "scratch.txt").writeText("scratch")
            git(it, "add", "scratch.txt")
            File(it, "scratch.txt").delete()
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: MapProvenance.verify looks the map up by its directory name.
    // A list naming the map's exact digest under another directory (another task's or build's
    // map) does not vouch for this one.
    @Test
    fun `a list that names the map's digest under another directory does not vouch for it`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("map-unverified"), suite) {
            val map = mapDir(it)
            File(it, "build/trusted.tsv").writeText("${map.name}-other\t${recordedDigest(map)}\n")
            changeCodec(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: MapProvenance.DIGESTED again, for the files this release added
    // beside the map: which classpath files each test JVM read, and the environment it ran in. Each
    // decides what runs, so a restored map that drops one must not pass for the map the list
    // vouches for. Here the record of classpath-file reads is removed, or emptied where it held any.
    @Test
    fun `a map whose record of classpath-file reads was removed is not the map the list vouches for`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("map-untrusted"), suite) {
            val map = mapDir(it)
            File(it, "build/trusted.tsv").writeText("${map.name}\t${recordedDigest(map)}\n")
            val reads = File(map, AgentContract.RESOURCE_TOUCH_FILE)
            check(reads.isFile) { "the capture wrote no ${reads.name}" }
            if (reads.length() > 0) reads.writeText("") else reads.delete()
            changeCodec(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: fixtures. Row: MP2. An empty list is valid, and names no map.
    @Test
    fun `an empty trusted list vouches for no map`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("map-unverified"), suite) {
            File(it, "build/trusted.tsv").writeText("")
            changeCodec(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    /** The files the digest covered from 0.3.0 to 0.5.0, as those releases wrote a trusted list. */
    private val earlierFiles = listOf(
        "coverage.tsv", "positions.tsv", "first-touch.tsv", "named-touch.tsv", "resource-touch.tsv",
        "jvm-mode.tsv", "environment.tsv", "environment-fingerprints.tsv", "fingerprint-salt", "scope",
        "effective-scope", "loaded.txt", "loaded-provenance", "loaded-scope", "constants", "class-digests",
        "annotation-digests", "resource-digests", "capture-commit", "worktree-snapshot", "schema-version",
    ).sorted()

    /** The map's digest over [files]: each name, its length and its bytes; an absent file its name and `-`. */
    private fun digestOver(mapDir: File, files: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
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
            digest.update(file.readBytes())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    // Track: code reading. Boundary: MapProvenance.verify recognises a list an earlier release wrote,
    // whose digest covers fewer files, and must still refuse it, since that list vouches for none of
    // the files added since. Here the list names the map by the 0.3.0 to 0.5.0 digest, and the
    // record of which jars each test JVM reached, a file this release added, is removed or emptied.
    @Test
    fun `a list an earlier release wrote does not vouch for the files this release added to the map`(@TempDir dir: File) {
        val result = attempt(dir, "dev.sample.A9CodecTest", Aim.Forced("map-untrusted"), suite) {
            val map = mapDir(it)
            val jars = File(map, AgentContract.JAR_TOUCH_FILE)
            check(jars.isFile) { "the capture wrote no ${jars.name}" }
            if (jars.length() > 0) jars.writeText("") else jars.delete()
            File(it, "build/trusted.tsv").writeText("${map.name}\t${digestOver(map, earlierFiles)}\n")
            changeCodec(it)
        }

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }

    // Track: code reading. Boundary: an optimistic run leaves a map no list vouches for in place
    // rather than clearing it, since it never captures; it must still run everything. Here the list
    // names no map and the selecting run asks for optimistic mode.
    @Test
    fun `a map the list does not name runs everything in optimistic mode, which leaves it in place`(@TempDir dir: File) {
        build(dir, "build.gradle.kts" to minimalBuild, *suite.toTypedArray())
        committed(dir)
        val target = "dev.sample.A9CodecTest"
        val results = File(dir, "build/test-results/test/TEST-$target.xml")
        runner(dir, "test").build()
        val captured = ranTests(dir)
        check(passedIn(results) == true) { "$target did not pass when the map was recorded; ran $captured" }

        File(dir, "build/test-results").deleteRecursively()
        File(dir, "build/trusted.tsv").writeText("")
        changeCodec(dir)
        val map = mapDir(dir)
        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.mode=optimistic").run()
        check(File(map, "schema-version").isFile) { "the optimistic run cleared the map" }
        val selected = ranTests(dir)
        val targetResult = passedIn(results)
        val (notes, rows) = decisions(File(dir, ".gradle/yoriwake"), target)

        File(dir, "build/test-results").deleteRecursively()
        runner(dir, "test", "--rerun", "-Pyoriwake.disabled").run()
        val failsUnderFullRun = passedIn(results) == false

        val result = classify(
            Observed(
                targetFailsUnderFullRun = failsUnderFullRun,
                targetRan = targetResult != null,
                targetFailed = targetResult == false,
                leftOut = captured - selected,
                forcedKinds = forcedKinds(notes),
                targetRows = rows,
            ),
            Aim.Forced("map-unverified"),
        )

        assertOutcome(Outcome.HELD_BY_FORCE, result)
    }
}
