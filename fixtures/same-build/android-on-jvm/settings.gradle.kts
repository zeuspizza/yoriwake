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
rootProject.name = "android-on-jvm"
include("app", "library", "jvm")
