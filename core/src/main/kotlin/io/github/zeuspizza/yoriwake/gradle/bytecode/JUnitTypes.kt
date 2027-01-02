package io.github.zeuspizza.yoriwake.gradle.bytecode

/**
 * What JUnit lets a build extend and calls though no test and no container starts: what such code does, no
 * event tells of. Shown complete for the [RELEASES] alone, by a test that walks every type of theirs.
 */
internal object JUnitTypes {

    /** What JUnit names tests, orders them and shares them out with, from any class it is given. */
    val REFUSED = listOf(
        "org/junit/jupiter/api/DisplayNameGenerator",
        "org/junit/jupiter/api/ClassOrderer",
        "org/junit/jupiter/api/MethodOrderer",
        "org/junit/jupiter/api/parallel/ResourceLocksProvider",
        "org/junit/platform/engine/support/hierarchical/ParallelExecutionConfigurationStrategy",
    )

    /** What JUnit loads through `META-INF/services`. */
    val REFUSED_SERVICES = listOf(
        "org.junit.platform.launcher.LauncherSessionListener",
        "org.junit.platform.launcher.LauncherDiscoveryListener",
        "org.junit.platform.launcher.LauncherInterceptor",
        "org.junit.platform.launcher.PostDiscoveryFilter",
        "org.junit.platform.launcher.TestExecutionListener",
        "org.junit.platform.engine.TestEngine",
        "org.junit.platform.engine.discovery.DiscoverySelectorIdentifierParser",
        "org.junit.platform.commons.support.scanning.ClasspathScanner",
        "org.junit.jupiter.api.extension.Extension",
    )

    /** What the JDK loads the same way as a JVM starts, connects to its build or logs. */
    val REFUSED_JDK_SERVICES = listOf(
        "java.lang.System\$LoggerFinder", "java.net.ContentHandlerFactory", "java.net.spi.InetAddressResolverProvider",
        "java.net.spi.URLStreamHandlerProvider", "java.nio.channels.spi.AsynchronousChannelProvider",
        "java.nio.channels.spi.SelectorProvider", "java.nio.charset.spi.CharsetProvider",
        "java.nio.file.spi.FileSystemProvider", "java.time.zone.ZoneRulesProvider",
    )

    /** JUnit's releases this was shown for: the version of Jupiter to that of the Platform. */
    val RELEASES = mapOf(
        "5.11.4" to "1.11.4", "5.12.2" to "1.12.2", "5.13.4" to "1.13.4", "5.14.5" to "1.14.5", "6.0.3" to "6.0.3", "6.1.3" to "6.1.3",
    )

    /** The packages of JUnit's own code. What lies in one is JUnit's only where its jar says so: see [TestHolders.runsUnstarted]. */
    private val PACKAGES = listOf("org/junit/jupiter/", "org/junit/platform/", "org/junit/vintage/")

    /** Whether the class [name] (`a/b`, or `a.b`) is in one of JUnit's packages; another under `org.junit` is anyone's. */
    fun isInItsPackages(name: String): Boolean = name.replace('.', '/').let { PACKAGES.any(it::startsWith) }

    private val PLATFORM = setOf("junit-platform-launcher", "junit-platform-engine", "junit-platform-commons")
    private val JUPITER = setOf("junit-jupiter-api", "junit-jupiter-engine")

    /** Why [jars], a class path's jars of JUnit's by name and version, are not all of one of [RELEASES]; null when they are. */
    fun unknown(jars: Collection<Pair<String, String>>): String? {
        (PLATFORM + JUPITER).firstOrNull { name -> jars.none { it.first == name } }?.let { return "no $it on its classpath says its version" }
        val release = jars.first { it.first == "junit-jupiter-engine" }.second
        val platform = RELEASES[release] ?: return "JUnit $release is not one its rules were checked on"
        return jars.firstOrNull { (name, version) -> version != if (name.startsWith("junit-platform-")) platform else release }
            ?.let { (name, version) -> "$name $version stands beside JUnit $release" }
    }
}
