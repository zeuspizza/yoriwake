pluginManagement {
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
rootProject.name = "jar-rewriting"
include("app", "lib")
