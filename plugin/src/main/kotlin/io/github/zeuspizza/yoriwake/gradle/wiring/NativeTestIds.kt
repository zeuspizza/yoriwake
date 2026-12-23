package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import java.io.File
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.execution.TaskExecutionGraph
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.testing.Test

/** The task of GraalVM's native plugin that builds an image, an application's or the tests'. */
private const val IMAGE_BUILD = "org.graalvm.buildtools.gradle.tasks.BuildNativeImageTask"

/** An image build at [path] made from the test ids in [ids], null when that could not be read. */
private class NativeTestImage(val path: String, val ids: File?)

/**
 * The path of a task in this build that makes a native test image from the ids of the tests [test]
 * runs, as the task graph has it once it is ready; unset when there is none. GraalVM's native plugin
 * has the test task list those ids in a directory and builds the image from it, with no discovery of
 * its own: a test left out here is not tested natively either, and nothing says so.
 */
internal fun nativeTestImageBuild(project: Project, test: Test, buildMemo: BuildMemo?): Provider<String> {
    val build = project.objects.property(String::class.java)
    val rootDir = project.rootDir
    project.gradle.taskGraph.whenReady { graph ->
        if (!graph.hasTask(test)) return@whenReady
        // Once per build: a large one has thousands of tasks for each of its test tasks.
        val images = buildMemo?.value("native-test-images:$rootDir") { nativeTestImages(graph) } ?: nativeTestImages(graph)
        if (images.isEmpty()) return@whenReady
        // Null when an output cannot be read yet, as one mapped from another task's result.
        val written = runCatching { test.outputs.files.files.map { it.normalized() } }.getOrNull()
        // What could not be read may be this task's.
        images.firstOrNull { written == null || it.ids == null || it.ids in written }?.let { build.set(it.path) }
    }
    return build
}

/**
 * Runs the whole suite when [imageBuild] makes a native test image from the tests that run here, and
 * says whether it does. A test the change does not reach on the JVM can still fail natively, and one
 * left out here is left out of the image.
 */
internal fun refuseForANativeTestImage(test: Test, imageBuild: Provider<String>): Boolean {
    val path = imageBuild.orNull ?: return false
    val reason = "$path builds its image from the tests that run here"
    test.logger.lifecycle(
        "[yoriwake] ${test.path}: $reason, so the whole suite runs. To narrow ${test.path}, run it in a build " +
            "without nativeTest."
    )
    refuse(test, RefusalKind.NATIVE_TEST_IDS, reason)
    return true
}

private fun nativeTestImages(graph: TaskExecutionGraph): List<NativeTestImage> =
    graph.allTasks.filter(::isImageBuild).mapNotNull { task ->
        runCatching {
            val directory = task.javaClass.getMethod("getTestListDirectory").invoke(task) as Provider<*>
            // Unset for an application's image, which takes no test ids.
            (directory.orNull as FileSystemLocation?)?.let { NativeTestImage(task.path, it.asFile.normalized()) }
        }.getOrElse { NativeTestImage(task.path, null) }
    }

private fun isImageBuild(task: Task): Boolean =
    generateSequence<Class<*>>(task.javaClass) { it.superclass }.any { it.name == IMAGE_BUILD }

private fun File.normalized(): File = absoluteFile.normalize()
