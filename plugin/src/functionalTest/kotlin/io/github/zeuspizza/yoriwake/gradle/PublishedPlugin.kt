package io.github.zeuspizza.yoriwake.gradle

import org.gradle.tooling.GradleConnector
import java.io.File

/**
 * The plugin as this build publishes it, for a build driven through the Tooling API, which TestKit's
 * plugin classpath does not reach.
 */
internal object PublishedPlugin {

    private val repository = File(
        requireNotNull(System.getProperty("yoriwake.localRepository")) {
            "the build did not say where it published the plugin; run this through Gradle"
        },
    )

    private val version = requireNotNull(System.getProperty("yoriwake.pluginVersion")) {
        "the build did not say which version it published; run this through Gradle"
    }

    /** A settings script that resolves the plugin from that repository, and from nowhere else. */
    val settings = """
        pluginManagement {
            repositories {
                exclusiveContent {
                    forRepository { maven { url = uri("${repository.toURI()}") } }
                    filter {
                        includeGroup("io.github.zeuspizza")
                        includeGroup("io.github.zeuspizza.yoriwake")
                    }
                }
                mavenCentral()
            }
        }
        rootProject.name = "sample"
    """.trimIndent()

    /** [buildScript], which applies the plugin by its id alone, with the version it was published as. */
    fun versioned(buildScript: String): String = buildScript.replace(
        "id(\"io.github.zeuspizza.yoriwake\")", "id(\"io.github.zeuspizza.yoriwake\") version \"$version\"",
    )

    /** A connector to [dir] on the Gradle version and in the home of this task's Tooling API builds. */
    fun connector(dir: File): GradleConnector = GradleConnector.newConnector()
        .forProjectDirectory(dir)
        .useGradleVersion(FunctionalGradle.version)
        .useGradleUserHomeDir(FunctionalGradle.toolingApiDir())
}
