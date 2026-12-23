// A plain JVM module under the Android one, whose test classpath takes this jar through AGP's
// artifact transforms. A plugin that lists that classpath before the jar is built fails a clean build
// of `library`, and only a build with such a module can show it.
plugins { `java-library` }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
