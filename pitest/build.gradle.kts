// Mutation testing with PIT, narrowed by yoriwake's answer: one jar that is a PIT plugin and the
// Gradle plugin that puts it on PIT's classpath. Maven needs the PIT plugin alone; its wiring is in
// the yoriwake Maven plugin. PIT and Gradle supply their own APIs, so the jar brings no dependency.
plugins {
    `java-gradle-plugin`
    `maven-publish`
    kotlin("jvm")
}

group = "io.github.zeuspizza"
version = findProperty("releaseVersion") ?: "0.1.0-SNAPSHOT"
base.archivesName = "yoriwake-pitest"

repositories {
    mavenCentral()
}

// The oldest PIT this supports, and the API compiled against.
val pitFloor = "1.15.0"

// The JSON reader, shared with the command-line entries.
val mcpClasses = project(":mcp").tasks.named<JavaCompile>("compileJava").flatMap { it.destinationDirectory }

dependencies {
    // Alone: nothing here touches what PIT itself depends on.
    compileOnly("org.pitest:pitest-entry:$pitFloor") { isTransitive = false }
    compileOnly("org.pitest:pitest:$pitFloor") { isTransitive = false }
    compileOnly(files(mcpClasses))
    testImplementation("org.pitest:pitest-entry:$pitFloor") { isTransitive = false }
    testImplementation("org.pitest:pitest:$pitFloor") { isTransitive = false }
    testImplementation(files(mcpClasses))
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation(kotlin("test"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
    withSourcesJar()
    withJavadocJar()
}

// PIT runs on the project's own Java, and yoriwake supports 11.
tasks.compileJava {
    options.release = 11
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-options", "-Xlint:-processing", "-Werror"))
}

// Its API is a plugin id and a PIT feature, which docs/reference.md documents.
tasks.javadoc { (options as StandardJavadocDocletOptions).addStringOption("Xdoclint:none", "-quiet") }

tasks.jar {
    from(mcpClasses) { include("io/github/zeuspizza/yoriwake/mcp/Json*.class") }
    from(files(rootProject.file("LICENSE"), rootProject.file("NOTICE"))) { into("META-INF") }
}

tasks.processResources {
    val stamped = version.toString()
    inputs.property("version", stamped)
    filesMatching("yoriwake-pitest-version") { expand("version" to stamped) }
}

gradlePlugin {
    website = "https://zeuspizza.github.io/yoriwake/"
    vcsUrl = "https://github.com/zeuspizza/yoriwake.git"
    plugins {
        create("yoriwakePitest") {
            id = "io.github.zeuspizza.yoriwake-pitest"
            implementationClass = "io.github.zeuspizza.yoriwake.pitest.gradle.YoriwakePitestPlugin"
            displayName = "yoriwake for PIT"
            description = "Mutation testing of what a change touches: PIT mutates the changed classes and covers them with the tests yoriwake finds can reach them."
            tags = listOf("testing", "mutation-testing", "pitest", "test-impact-analysis")
        }
    }
}

val localRepository = layout.buildDirectory.dir("local-repository")
val cleanLocalRepository by tasks.registering(Delete::class) { delete(localRepository) }
tasks.withType<PublishToMavenRepository>().configureEach { dependsOn(cleanLocalRepository) }

publishing {
    publications.withType<MavenPublication>().configureEach {
        if (name == "pluginMaven") artifactId = "yoriwake-pitest"
        pom {
            name = "yoriwake for PIT"
            description = "Mutation testing of what a change touches, with PIT and yoriwake."
            url = "https://zeuspizza.github.io/yoriwake/"
            licenses {
                license {
                    name = "The Apache License, Version 2.0"
                    url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                }
            }
            scm {
                url = "https://github.com/zeuspizza/yoriwake"
                connection = "scm:git:https://github.com/zeuspizza/yoriwake.git"
            }
            developers {
                developer {
                    id = "zeuspizza"
                    name = "The yoriwake authors"
                }
            }
        }
    }
    repositories {
        maven {
            name = "buildLocal"
            url = uri(localRepository)
        }
    }
}

kotlin { jvmToolchain(21) }

tasks.test { useJUnitPlatform() }

// Real builds over the samples: the plugins as they are published, each run on the oldest and the
// newest supported Gradle, gradle-pitest-plugin and PIT.
testing {
    suites {
        register<JvmTestSuite>("functionalTest") {
            useJUnitJupiter("5.11.4")
            dependencies {
                implementation(gradleTestKit())
                implementation("org.jetbrains.kotlin:kotlin-test")
            }
            targets.all {
                testTask.configure {
                    maxHeapSize = "1g"
                    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                    dependsOn("publishAllPublicationsToBuildLocalRepository", ":plugin:publishAllPublicationsToBuildLocalRepository")
                    val published = listOf(localRepository, project(":plugin").layout.buildDirectory.dir("local-repository"))
                    published.forEachIndexed { i, it -> inputs.dir(it).withPropertyName("published$i") }
                    systemProperty("yoriwake.repositories", published.joinToString(",") { it.get().asFile.absolutePath })
                    systemProperty("yoriwake.pluginVersion", project.version.toString())
                    val samples = rootProject.layout.projectDirectory.dir("samples")
                    inputs.files(fileTree(samples) { include("demo/src/**", "demo-kotlin/src/**") }).withPropertyName("samples")
                        .withPathSensitivity(PathSensitivity.RELATIVE)
                    systemProperty("yoriwake.samples", samples.asFile.absolutePath)
                    providers.environmentVariable("YORIWAKE_GRADLE_RO_DEP_CACHE").orNull
                        ?.takeIf { file(it).isDirectory }
                        ?.let { environment("GRADLE_RO_DEP_CACHE", it) }
                }
            }
        }
    }
}

tasks.check { dependsOn("functionalTest") }
