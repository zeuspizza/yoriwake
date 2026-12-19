/*
 * Applies the plugin to a build that knows nothing about it, with `-I <this file>`, so the tool can
 * be tried on a real repository without editing its build.
 *
 * The copy attached to a release applies that release's plugin; this one, plugin version 0.1.0.
 * It resolves it from mavenLocal if present there and otherwise from the Gradle Plugin Portal. To apply another version, such as a snapshot published with
 * `:plugin:publishToMavenLocal`, pass it as a system property:
 *
 *     ./gradlew -I yoriwake.init.gradle.kts -Dyoriwake.initScriptVersion=0.1.0-SNAPSHOT test
 *
 * With `-Pyoriwake.trial` it also registers `yoriwakeTrial` on the root project: every test task
 * runs in full and records, and `yoriwakeTrialReport` says per task whether it did:
 *
 *     ./gradlew -I yoriwake.init.gradle.kts --continue --project-cache-dir <outside the tree> \
 *         -Pyoriwake.trial yoriwakeTrial
 */
initscript {
    repositories {
        mavenLocal()
        gradlePluginPortal()
        mavenCentral()
    }
    dependencies {
        classpath("io.github.zeuspizza:yoriwake-gradle-plugin:${System.getProperty("yoriwake.initScriptVersion") ?: "0.1.0"}")
    }
}

// Every plugin that brings JVM tests, not only `java` (Android applies `java-base` alone). Read from
// the plugin rather than copied, so the two lists cannot drift.
val jvmTestPlugins = io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.HOST_PLUGINS

// `allprojects { plugins.withId(...) }` is a cross-project read that fails configuration under
// Isolated Projects, so this script must decline before the plugin can. BuildFeatures is asked
// reflectively because it arrived in Gradle 8.5; an older Gradle cannot have the feature either.
val isolatedProjects = runCatching {
    val services = gradle.javaClass.getMethod("getServices").invoke(gradle)
    // ServiceRegistry has `get(Class)` and `get(Type)` and `getMethods()` order is unspecified, so
    // pick the Class overload explicitly.
    val get = services.javaClass.methods
        .filter { it.name == "get" && it.parameterCount == 1 }
        .minByOrNull { if (it.parameterTypes[0] == Class::class.java) 0 else 1 }!!
    val features = get.invoke(services, Class.forName("org.gradle.api.configuration.BuildFeatures"))
    val isolated = features.javaClass.methods.first { it.name == "getIsolatedProjects" }.invoke(features)
    val active = isolated.javaClass.methods.first { it.name == "getActive" }.invoke(isolated)
    active.javaClass.methods.first { it.name == "get" }.invoke(active) as? Boolean ?: false
}.getOrElse {
    // Logged, not swallowed: a wrong false here attaches to a build that cannot serve it.
    logger.info("[yoriwake] could not ask whether Isolated Projects is active: $it")
    false
}

val isolatedProjectsLine =
    "[yoriwake] Isolated Projects is enabled, so predictive test selection is not applied to this " +
        "build. Every way this tool has of seeing the whole build is a cross-project read that " +
        "Isolated Projects forbids. Your build is otherwise untouched and every run is a full " +
        "run. Turn Isolated Projects off for a build that should select."

if (isolatedProjects) {
    logger.warn(isolatedProjectsLine)
}

// Every `Test` task this script sees, with whether it applied the plugin to its project, and each
// project's build directory: the trial's report reads them, and no project reads another's.
val testTasksSeen = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
val buildDirs = java.util.concurrent.ConcurrentLinkedQueue<String>()
val appliedTo = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

// A build that applies the plugin itself keeps its own copy, whatever its release: a second copy
// would fail on the extension both create, and the build's own is what its users run. Each such
// project's version is written where the replay asks (`-Dyoriwake.replay.pluginVersions=<file>`),
// so a commit built with another release than the replay's is not judged as if it were the same.
val pluginId = "io.github.zeuspizza.yoriwake"
val ownCopies = java.util.concurrent.ConcurrentHashMap<String, String>()

/** A plugin copy's release: its bundled jar's manifest, else its jar's file name, else "unknown". */
fun releaseOf(plugin: Any): String {
    val loader = plugin.javaClass.classLoader
    val bundled = runCatching {
        loader.getResourceAsStream("yoriwake-mcp.jar")?.use { stream ->
            java.util.jar.JarInputStream(stream).use { it.manifest?.mainAttributes?.getValue("Implementation-Version") }
        }
    }.getOrNull()
    if (bundled != null) return bundled
    val location = runCatching { plugin.javaClass.protectionDomain.codeSource.location.path }.getOrNull().orEmpty()
    return Regex("yoriwake-gradle-plugin-(.+)\\.jar$").find(location)?.groupValues?.get(1) ?: "unknown"
}

// Once the whole build is configured, as the plugin wires its test tasks: a task a build registers
// in its own `afterEvaluate` is judged too. Registered before the trial's own callback, which reads
// the build directories.
if (!isolatedProjects) gradle.projectsEvaluated {
    rootProject.allprojects {
        tasks.withType(Test::class.java).names.forEach {
            testTasksSeen[if (path == ":") ":$it" else "$path:$it"] = path in appliedTo
        }
        buildDirs.add(layout.buildDirectory.get().asFile.absolutePath)
    }
    // The root build alone: an included build's projects are not the replay's to judge, and its
    // write would replace the root's.
    if (gradle.parent == null) System.getProperty("yoriwake.replay.pluginVersions")?.let { file ->
        java.io.File(file).writeText(ownCopies.toSortedMap().entries.joinToString("") { "${it.key}=${it.value}\n" })
    }
}

// The trial's entry points are newer than the release this copy loads by default, so they are
// looked up rather than called: the script must still compile against a release without them.
val yoriwake = io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.Companion
fun trialEntry(name: String) = yoriwake.javaClass.methods.firstOrNull { it.name == name }

gradle.rootProject {
    // The replay forks builds of other commits that apply the plugin through this same script.
    if (!isolatedProjects) trialEntry("registerReplay")?.invoke(yoriwake, this)
    val isTrial = trialEntry("isTrial")
    if (isTrial == null) {
        if (providers.gradleProperty("yoriwake.trial").isPresent) {
            throw GradleException(
                "[yoriwake] -Pyoriwake.trial needs a plugin release that has the trial, and this " +
                    "script loads an older one. Use the init script attached to the latest release."
            )
        }
        return@rootProject
    }
    if (isTrial.invoke(yoriwake, this) as Boolean) {
        if (isolatedProjects) {
            trialEntry("declineTrial")!!.invoke(yoriwake, this, "$isolatedProjectsLine The trial needs the same reads, so it cannot run either.")
        } else {
            val seen: () -> Map<String, Boolean> = { testTasksSeen.toMap() }
            val dirs: () -> List<String> = { buildDirs.toList() }
            trialEntry("registerTrial")!!.invoke(yoriwake, this, seen, dirs)
        }
    }
}

if (!isolatedProjects) allprojects {
    val configured = mutableSetOf<String>()
    fun keepOwnCopy() {
        appliedTo.add(path)
        ownCopies[path] = releaseOf(plugins.getPlugin(pluginId))
        logger.info("[yoriwake] $path applies yoriwake ${ownCopies[path]} itself; this script leaves it to that copy")
    }

    fun applyThisCopy(reason: String, jacocoOnceEvaluated: Boolean = false) {
        appliedTo.add(path)
        logger.info("[yoriwake] configuring $path via $reason")
        // The plugin reads JaCoCo but never attaches it, so a host without jacoco would get no map.
        // Not when disabled: a disabled run must not gain an unscoped JaCoCo agent it never asked
        // for. Asked of the plugin itself because `-P` does not reach `startParameter` on every
        // Gradle version.
        if (!io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.isDisabled(this)) {
            // Registered before the plugin is applied, so it runs before anything the plugin does
            // once the build script has run.
            if (jacocoOnceEvaluated) {
                afterEvaluate { apply(plugin = "jacoco") }
            } else {
                apply(plugin = "jacoco")
            }
        }
        apply<io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin>()
    }

    fun configureOnce(reason: String) {
        if (!configured.add("yoriwake")) return
        if (plugins.hasPlugin(pluginId)) {
            keepOwnCopy()
            return
        }
        // `java` listed before the plugin in a `plugins {}` block fires here before the plugin is
        // applied. Its classes are already on the build's classpath then, so the choice waits until
        // the build script has run; a build that only puts it there (`apply false`) gets this copy.
        val brought = runCatching {
            buildscript.classLoader.loadClass(io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin::class.java.name) !==
                io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin::class.java
        }.getOrDefault(false)
        if (brought && !state.executed) {
            afterEvaluate { if (plugins.hasPlugin(pluginId)) keepOwnCopy() else applyThisCopy(reason) }
        } else {
            // Kotlin Multiplatform listed first fires here before the build's other plugins are
            // applied, and on Gradle 8 the Android Gradle plugin 8 cannot store the configuration
            // cache once `jacoco` precedes it; once the build script has run, every one is.
            val multiplatform = reason == io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.KOTLIN_MULTIPLATFORM_PLUGIN
            applyThisCopy(reason, jacocoOnceEvaluated = multiplatform && !state.executed)
        }
    }

    jvmTestPlugins.forEach { id ->
        plugins.withId(id) { configureOnce(id) }
    }

    // Kotlin Multiplatform, on the plugin's own condition: a module this script skips never reaches
    // the plugin's gate. Read before `withId` fires so it sees this module, not the callback's
    // receiver.
    val canAttachMultiplatform = io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.canAttachMultiplatform(this)
    plugins.withId(io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.KOTLIN_MULTIPLATFORM_PLUGIN) {
        if (canAttachMultiplatform) configureOnce(io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.KOTLIN_MULTIPLATFORM_PLUGIN)
    }

    // Say so when declining: a tool that quietly does nothing looks like a working one. The message
    // must not suggest `withJava()`; applying it from an init script breaks multiplatform builds.
    afterEvaluate {
        val testNames = tasks.withType(Test::class.java).names
        if (configured.isEmpty() && testNames.isNotEmpty()) {
            logger.lifecycle(
                "[yoriwake] $path has Test tasks but applies none of $jvmTestPlugins, and is not a " +
                    "Kotlin Multiplatform module this plugin can both see tests in and scope, so " +
                    "predictive test selection is NOT configured here and nothing will be " +
                    "captured or selected. This is a limitation of the plugin, not a problem with " +
                    "your build, and the build is unaffected."
            )
        }
    }
}
