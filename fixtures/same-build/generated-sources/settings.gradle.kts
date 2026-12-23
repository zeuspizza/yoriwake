pluginManagement {
    includeBuild("build-logic")
    repositories {
        // yoriwake's repository goes here
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}
rootProject.name = "generated-sources"
include("app", "lib")
