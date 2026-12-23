package io.github.zeuspizza.yoriwake.gradle.bytecode

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File

/**
 * Which test classes look like they ask after a class or source file without opening it: they call one
 * of the JDK's attribute queries, or a file assertion that makes one, and hold a string that names a
 * class file, a classes directory or a source root. A guess, for the doctor alone.
 */
internal object AttributeQueries {

    private val FILE = setOf("exists", "length", "lastModified", "isFile", "isDirectory", "isHidden", "canRead", "canWrite", "canExecute")
    private val FILES = setOf(
        "size", "exists", "notExists", "isRegularFile", "isDirectory", "isSymbolicLink", "isHidden", "isReadable", "isWritable",
        "isExecutable", "getLastModifiedTime", "getOwner", "getPosixFilePermissions", "getAttribute", "readAttributes",
        "getFileAttributeView",
    )
    private val ASSERTIONS = listOf(
        "org/assertj/core/api/AbstractFileAssert", "org/assertj/core/api/FileAssert", "org/assertj/core/api/AbstractPathAssert",
        "org/assertj/core/api/PathAssert", "org/hamcrest/io/FileMatchers", "io/kotest/matchers/file/", "io/kotest/matchers/paths/",
    )

    /** Those classes among the class files below [dirs], by name; null when one cannot be read. */
    fun inClasses(dirs: Collection<File>): List<String>? = runCatching {
        dirs.filter(File::isDirectory).flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "class" } }
            .mapNotNull { asking(it.readBytes()) }.distinct().sorted()
    }.getOrNull()

    /** The name of the class [bytes] hold when it is one, else null. */
    fun asking(bytes: ByteArray): String? {
        var queries = false
        var names = false
        val reader = ClassReader(bytes)
        reader.accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitField(access: Int, name: String, descriptor: String, signature: String?, value: Any?) =
                    null.also { if (value is String && namesClasses(value)) names = true }

                override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?) =
                    object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitMethodInsn(opcode: Int, owner: String, method: String, descriptor: String, isInterface: Boolean) {
                            if (asks(owner, method)) queries = true
                        }

                        override fun visitLdcInsn(value: Any?) {
                            if (value is String && namesClasses(value)) names = true
                        }

                        override fun visitInvokeDynamicInsn(
                            name: String, descriptor: String, handle: org.objectweb.asm.Handle, vararg arguments: Any?,
                        ) {
                            arguments.forEach {
                                if (it is org.objectweb.asm.Handle && asks(it.owner, it.name)) queries = true
                                // The constant parts of a concatenated string.
                                if (it is String && namesClasses(it)) names = true
                            }
                        }
                    }
            },
            ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
        )
        return if (queries && names) reader.className.replace('/', '.') else null
    }

    private fun asks(owner: String, method: String) = when (owner) {
        "java/io/File" -> method in FILE
        "java/nio/file/Files" -> method in FILES
        else -> ASSERTIONS.any(owner::startsWith)
    }

    private fun namesClasses(text: String) = text.replace('\\', '/').let { path ->
        path.endsWith(".class") || path == "classes" || path.startsWith("classes/") || "/classes" in path || "src/main" in path
    }
}
