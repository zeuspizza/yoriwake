package io.github.zeuspizza.yoriwake.maven

import java.io.File

/** Where the Maven extension extracts the agent jar it bundles, beside the maps. */
internal object AgentJarLocation {

    /**
     * The agent of the given digest. The file name stays the same in every version: Surefire puts
     * the agent on the module path of a modular test suite, and the JDK derives the automatic module
     * `yoriwake.agent` from it, where a digest in the name could derive none and stop the test JVM.
     */
    fun of(home: File, digest: String) = File(File(File(home, "agent"), digest), "yoriwake-agent.jar")

    /** A classpath entry that is yoriwake's own agent, of this version or an earlier one. */
    fun isOwnAgent(home: File, entry: String) =
        File(entry).absoluteFile.normalize().startsWith(File(home, "agent").absoluteFile.normalize())
}
