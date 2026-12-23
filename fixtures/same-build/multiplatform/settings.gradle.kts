pluginManagement {
    repositories {
        // yoriwake's repository goes here
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "multiplatform"
include("app", "lib")
