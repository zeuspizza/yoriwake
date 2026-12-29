package io.github.zeuspizza.yoriwake.gradle.capture

import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * Hands [read] what [packed] holds, and closes [packed] whatever happens. The gzip stream's constructor reads the header and
 * throws for a file that is no gzip, before anybody could close it: Windows then deletes the file only once the daemon ends.
 */
internal inline fun <T> readGzip(packed: InputStream, read: (InputStream) -> T): T =
    packed.use { source -> GZIPInputStream(source.buffered()).use(read) }
