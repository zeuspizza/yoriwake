package io.github.zeuspizza.yoriwake.agent.capture

import org.junit.jupiter.api.Test
import org.springframework.core.io.Resource
import org.springframework.core.io.UrlResource
import org.springframework.core.type.classreading.SimpleMetadataReaderFactory
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.URL
import java.net.URLClassLoader
import java.net.URLConnection
import java.net.URLStreamHandler
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Which class-file reads are a reviewed metadata reader's, judged from the real frames of
 * spring-core reading a class: each read asks the judgment at the moment its stream is opened, as
 * the read hooks do.
 */
class ReviewedReadersTest {

    /** Serves a real class's bytes, and records the judgment of each open. */
    private class Probe : URLStreamHandler() {
        val verdicts = mutableListOf<Boolean>()
        private val bytes = ReviewedReadersTest::class.java.getResourceAsStream("ReviewedReadersTest.class")!!.readBytes()

        override fun openConnection(url: URL): URLConnection = object : URLConnection(url) {
            override fun connect() {}

            override fun getInputStream(): InputStream {
                verdicts += ReviewedReaders.metadataRead()
                return ByteArrayInputStream(bytes)
            }
        }

        fun url(): URL = URL.of(java.net.URI("probe:/com/acme/Foo.class"), this)
    }

    @Test
    fun `the reviewed reader reading through a URL resource is a metadata read`() {
        val probe = Probe()

        val reader = SimpleMetadataReaderFactory().getMetadataReader(UrlResource(probe.url()))

        assertEquals(ReviewedReadersTest::class.java.name, reader.classMetadata.className)
        assertEquals(listOf(true), probe.verdicts)
    }

    @Test
    fun `a resource of the project's between the reader and the file is a touch`() {
        val probe = Probe()
        val own = object : UrlResource(probe.url()) {
            // Could hand the reader any bytes it likes.
            override fun getInputStream(): InputStream = super.getInputStream()
        }

        SimpleMetadataReaderFactory().getMetadataReader(own)

        assertEquals(listOf(false), probe.verdicts)
    }

    @Test
    fun `code that opens the resource itself, a type filter say, is a touch`() {
        val probe = Probe()
        val resource: Resource = UrlResource(probe.url())

        resource.inputStream.close()

        assertEquals(listOf(false), probe.verdicts)
    }

    @Test
    fun `the same reader from a release outside the review is a touch`() {
        val probe = Probe()
        val jars = System.getProperty("yoriwake.test.unreviewedSpring").split(File.pathSeparator)
            .map { File(it).toURI().toURL() }.toTypedArray()

        URLClassLoader(jars, ClassLoader.getPlatformClassLoader()).use { loader ->
            val resource = loader.loadClass("org.springframework.core.io.UrlResource")
                .getConstructor(URL::class.java).newInstance(probe.url())
            val factory = loader.loadClass("org.springframework.core.type.classreading.SimpleMetadataReaderFactory")
                .getConstructor().newInstance()
            factory.javaClass.getMethod("getMetadataReader", loader.loadClass("org.springframework.core.io.Resource"))
                .invoke(factory, resource)
        }

        assertEquals(listOf(false), probe.verdicts)
    }

    @Test
    fun `a read with no reader below it is a touch`() {
        assertFalse(ReviewedReaders.metadataRead())
    }
}
