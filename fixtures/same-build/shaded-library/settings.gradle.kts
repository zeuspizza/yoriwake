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
rootProject.name = "shaded-library"
include("app", "lib")
