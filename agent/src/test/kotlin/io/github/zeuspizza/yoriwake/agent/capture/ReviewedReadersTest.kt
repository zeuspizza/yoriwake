package io.github.zeuspizza.yoriwake.agent.capture

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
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
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import javax.tools.ToolProvider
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

    /**
     * spring-core 7's ClassFile reader loads only on Java 24 and later, so these tests read through
     * stand-ins of the two readers: classes of the reviewed names, compiled into a copy of the test's
     * spring-core jar whose manifest names the release under test, so the real resources come from the
     * reader's own jar. Each stand-in's constructor calls the named read method, which opens the
     * resource as the real reader does.
     */
    private fun standIn(version: String, dir: Path): URLClassLoader {
        val sources = dir.resolve("src/org/springframework/core/type/classreading").also(Files::createDirectories)
        val spring = File(UrlResource::class.java.protectionDomain.codeSource.location.toURI())
        val jcl = File(Class.forName("org.apache.commons.logging.LogFactory").protectionDomain.codeSource.location.toURI())
        // A resource of the project's, packed into the same jar so only its class tells it apart.
        Files.writeString(sources.resolve("OwnResource.java"), """
            package org.springframework.core.type.classreading;

            import java.io.IOException;
            import java.io.InputStream;
            import java.net.URL;
            import org.springframework.core.io.UrlResource;

            public class OwnResource extends UrlResource {
                public OwnResource(URL url) { super(url); }

                @Override
                public InputStream getInputStream() throws IOException { return super.getInputStream(); }
            }
        """.trimIndent())
        listOf("ClassFileMetadataReader", "SimpleMetadataReader").forEach { name ->
            Files.writeString(sources.resolve("$name.java"), """
                package org.springframework.core.type.classreading;

                import java.io.IOException;
                import java.io.InputStream;
                import org.springframework.core.io.Resource;

                public final class $name {
                    public $name(Resource resource, String read) throws IOException {
                        if (read.equals("parseClassModel")) parseClassModel(resource);
                        else if (read.equals("direct")) parseClassModel(resource.getURL());
                        else getClassReader(resource);
                    }

                    private static void parseClassModel(java.net.URL url) throws IOException {
                        try (InputStream in = url.openStream()) { in.readAllBytes(); }
                    }

                    public static void elsewhere(Resource resource) throws IOException {
                        parseClassModel(resource);
                    }

                    private static void parseClassModel(Resource resource) throws IOException {
                        try (InputStream in = resource.getInputStream()) { in.readAllBytes(); }
                    }

                    private static void getClassReader(Resource resource) throws IOException {
                        try (InputStream in = resource.getInputStream()) { in.readAllBytes(); }
                    }
                }
            """.trimIndent())
        }
        val classes = dir.resolve("classes")
        val compiled = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "the tests need a JDK" }.run(null, null, null,
            "--release", "17", "-cp", spring.path, "-d", classes.toString(),
            *Files.list(sources).use { files -> files.map(Path::toString).toList().toTypedArray() })
        assertEquals(0, compiled)
        val jar = dir.resolve("spring-core-$version.jar")
        val manifest = Manifest().apply {
            mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
            mainAttributes[Attributes.Name.IMPLEMENTATION_TITLE] = "spring-core"
            mainAttributes[Attributes.Name.IMPLEMENTATION_VERSION] = version
        }
        val replaced = Files.walk(classes).use { files ->
            files.filter(Files::isRegularFile).toList().associateBy { classes.relativize(it).toString().replace(File.separatorChar, '/') }
        }
        JarOutputStream(Files.newOutputStream(jar), manifest).use { out ->
            JarFile(spring).use { original ->
                original.entries().asSequence()
                    .filter { !it.isDirectory && it.name !in replaced && !it.name.startsWith("META-INF/") }
                    .forEach { entry ->
                        out.putNextEntry(ZipEntry(entry.name))
                        original.getInputStream(entry).use { it.copyTo(out) }
                        out.closeEntry()
                    }
            }
            replaced.forEach { (name, file) ->
                out.putNextEntry(ZipEntry(name))
                Files.copy(file, out)
                out.closeEntry()
            }
        }
        return URLClassLoader(arrayOf(jar.toUri().toURL(), jcl.toURI().toURL()), ClassLoader.getPlatformClassLoader())
    }

    /** Reads the probe through [reader]'s constructor with its [read] method, in [loader], over a [resource] class. */
    private fun readThrough(
        loader: ClassLoader,
        reader: String,
        read: String,
        probe: Probe,
        resource: String = "org.springframework.core.io.UrlResource",
    ) {
        val opened = loader.loadClass(resource)
            .getConstructor(URL::class.java).newInstance(probe.url())
        loader.loadClass("org.springframework.core.type.classreading.$reader")
            .getConstructor(loader.loadClass("org.springframework.core.io.Resource"), String::class.java)
            .newInstance(opened, read)
    }

    @Test
    fun `the ClassFile reader at a reviewed release reading through a URL resource is a metadata read`(@TempDir dir: Path) {
        val probe = Probe()

        standIn("7.0.10", dir).use { readThrough(it, "ClassFileMetadataReader", "parseClassModel", probe) }

        assertEquals(listOf(true), probe.verdicts)
    }

    @Test
    fun `the ClassFile reader from a release outside the review is a touch`(@TempDir dir: Path) {
        val probe = Probe()

        standIn("7.9.0", dir).use { readThrough(it, "ClassFileMetadataReader", "parseClassModel", probe) }

        assertEquals(listOf(false), probe.verdicts)
    }

    @Test
    fun `each reader is held to its own reviewed releases`(@TempDir dir: Path) {
        val probe = Probe()

        // 7.1.1 was reviewed for the ClassFile reader only, 6.2.19 for the ASM reader only.
        standIn("7.1.1", dir.resolve("a")).use { loader ->
            readThrough(loader, "ClassFileMetadataReader", "parseClassModel", probe)
            readThrough(loader, "SimpleMetadataReader", "getClassReader", probe)
        }
        standIn("6.2.19", dir.resolve("b")).use { loader ->
            readThrough(loader, "ClassFileMetadataReader", "parseClassModel", probe)
            readThrough(loader, "SimpleMetadataReader", "getClassReader", probe)
        }

        assertEquals(listOf(true, false, false, true), probe.verdicts)
    }

    @Test
    fun `a reader of the reviewed name that opens the file without a resource is a touch`(@TempDir dir: Path) {
        val probe = Probe()

        // As a project's own copy of the class would, earlier on the class path.
        standIn("7.0.10", dir).use { readThrough(it, "ClassFileMetadataReader", "direct", probe) }

        assertEquals(listOf(false), probe.verdicts)
    }

    @Test
    fun `a resource of the project's between the ClassFile reader and the file is a touch`(@TempDir dir: Path) {
        val probe = Probe()

        standIn("7.0.10", dir).use { loader ->
            readThrough(loader, "ClassFileMetadataReader", "parseClassModel", probe,
                "org.springframework.core.type.classreading.OwnResource")
        }

        assertEquals(listOf(false), probe.verdicts)
    }

    @Test
    fun `the ClassFile reader's read called from anywhere but its constructor is a touch`(@TempDir dir: Path) {
        val probe = Probe()

        standIn("7.0.10", dir).use { loader ->
            val resource = loader.loadClass("org.springframework.core.io.UrlResource")
                .getConstructor(URL::class.java).newInstance(probe.url())
            loader.loadClass("org.springframework.core.type.classreading.ClassFileMetadataReader")
                .getMethod("elsewhere", loader.loadClass("org.springframework.core.io.Resource"))
                .invoke(null, resource)
        }

        assertEquals(listOf(false), probe.verdicts)
    }

    @Test
    fun `each reader's read method is reviewed for that reader only`(@TempDir dir: Path) {
        val probe = Probe()

        standIn("7.0.10", dir).use { loader ->
            readThrough(loader, "ClassFileMetadataReader", "getClassReader", probe)
            readThrough(loader, "SimpleMetadataReader", "parseClassModel", probe)
            readThrough(loader, "SimpleMetadataReader", "getClassReader", probe)
        }

        assertEquals(listOf(false, false, true), probe.verdicts)
    }
}
