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
rootProject.name = "cached-parallel"
include("app", "lib")
