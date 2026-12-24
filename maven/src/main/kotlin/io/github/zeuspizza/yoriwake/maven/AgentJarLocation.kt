package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.wiring.AgentJar
import java.io.File
import java.security.MessageDigest

/** Where the Maven extension extracts the agent jar it bundles, beside the maps. */
internal object AgentJarLocation {

    /**
     * The agent of the given digest. The file name stays the same in every version: Surefire puts
     * the agent on the module path of a modular test suite, and the JDK derives the automatic module
     * `yoriwake.agent` from it, where a digest in the name could derive none and stop the test JVM.
     */
    fun of(home: File, digest: String) = File(File(File(home, "agent"), digest), "yoriwake-agent.jar")

    /**
     * Puts [bytes], the agent, at its place under [home] and returns it. The modules of a parallel build do
     * so side by side, and another build of the checkout may.
     */
    fun extractTo(home: File, bytes: ByteArray): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).take(8).joinToString("") { "%02x".format(it) }
        return AgentJar.extractTo(of(home, digest).parentFile, bytes)
    }

    /** A classpath entry that is yoriwake's own agent, of this version or an earlier one. */
    fun isOwnAgent(home: File, entry: String) =
        File(entry).absoluteFile.normalize().startsWith(File(home, "agent").absoluteFile.normalize())
}
