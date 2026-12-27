package io.github.zeuspizza.yoriwake.gradle.capture

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom

/**
 * 32 random bytes every worktree of a clone shares and no map holds: a file in the clone's own git directory,
 * which no commit, cache of maps or artifact takes along. What a map says of the machine and its user is
 * digested under it, so that another worktree can compare it and whoever else reads the map cannot test a guess.
 */
internal object CloneSecret {

    const val FILE = "yoriwake-clone-secret"

    private val HEX = Regex("[0-9a-f]{64}")

    /** The secret of the clone [rootDir] lies in; null in none, or when it has none that can be read. */
    fun read(rootDir: File): ByteArray? = fileOf(rootDir)?.let(::readFrom)

    /** [read], made first when there is none; null when it cannot be. */
    fun readOrCreate(rootDir: File): ByteArray? {
        val file = fileOf(rootDir) ?: return null
        readFrom(file)?.let { return it }
        // Whole or not there, and for this user alone where the file system can say so.
        runCatching {
            val made = Files.createTempFile(file.parentFile.toPath(), FILE, null)
            try {
                Files.writeString(made, EnvironmentFingerprint.hex(ByteArray(32).also(SecureRandom()::nextBytes)) + "\n")
                Files.move(made, file.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(made)
            }
        }
        // Of two recordings that made one at once the last stands; a map of the other compares as another place's.
        return readFrom(file)
    }

    private fun fileOf(rootDir: File) = MapLocation.commonGitDirectory(rootDir)?.let { File(it, FILE) }

    private fun readFrom(file: File): ByteArray? = runCatching {
        file.readText().trim().takeIf(HEX::matches)?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()
    }.getOrNull()
}
