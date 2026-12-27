import java.util.Collections
import java.util.jar.JarFile

// The command-line entries the plugins fork as a plain Java process, so a long run of another
// checkout never holds the user's Gradle daemon or Maven session. Both plugins nest this jar; it is
// never published on its own, so its version is always its plugin's.
plugins {
    java
}

version = findProperty("releaseVersion") ?: "0.1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

// The host's JVM runs it, and both plugins support Java 11. `release` rather than
// `targetCompatibility`, because only `release` also rejects calls to APIs newer than the floor.
tasks.compileJava {
    options.release = 11
}

tasks.jar {
    manifest {
        attributes(
            "Main-Class" to "io.github.zeuspizza.yoriwake.mcp.Main",
            // What the `version` entry prints, so an extracted jar names the plugin it came from.
            "Implementation-Version" to version,
        )
    }
}

tasks.test {
    useJUnitPlatform()
    // IntegrationsTest reads what the coding agents get, and the rules they are copies of.
    inputs.files(rootProject.file("llms.txt"), rootProject.file("integrations"), rootProject.file(".claude-plugin"))
        .withPropertyName("integrations")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

// `java -jar` takes nothing but this jar, so a class it needs from elsewhere fails only when the
// entry that needs it runs: the jar must carry its own classes and nothing else.
val verifyNoRuntimeDependencies by tasks.registering {
    description = "Fails if the entry jar needs anything beside itself or more than Java 11."
    // Declared as an input so the task depends on the jar; read only inside doLast, a stale jar
    // would be verified instead of the current one.
    val jar = tasks.jar.flatMap { it.archiveFile }
    inputs.file(jar)
    val runtime: FileCollection = configurations.runtimeClasspath.get()
    inputs.files(runtime).withPropertyName("runtimeClasspath")
    doLast {
        require(runtime.isEmpty) { "The entry jar must run on its own, but its runtime classpath holds ${runtime.files.map { it.name }}" }
        JarFile(jar.get().asFile).use { archive ->
            val attributes = archive.manifest?.mainAttributes
            require(attributes?.getValue("Main-Class") != null) { "The entry jar's manifest names no Main-Class" }
            require(attributes?.getValue("Class-Path") == null) { "The entry jar's manifest has a Class-Path" }
            val classes = Collections.list(archive.entries()).filter { it.name.endsWith(".class") }
            val foreign = classes.map { it.name }.filterNot { it.startsWith("io/github/zeuspizza/yoriwake/mcp/") }
            require(foreign.isEmpty()) { "The entry jar carries classes outside its own package, e.g. ${foreign.take(5)}" }
            val tooNew = classes.filter { entry ->
                // The major version, bytes 6 and 7 of a class file: 55 is Java 11.
                val header = archive.getInputStream(entry).use { it.readNBytes(8) }
                ((header[6].toInt() and 0xff) shl 8 or (header[7].toInt() and 0xff)) > 55
            }.map { it.name }
            require(tooNew.isEmpty()) { "The entry jar carries classes newer than Java 11, e.g. ${tooNew.take(5)}" }
        }
    }
}

tasks.check { dependsOn(verifyNoRuntimeDependencies) }
