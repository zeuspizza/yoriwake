package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.report.DeselectedXml
import org.apache.maven.artifact.versioning.ComparableVersion
import org.codehaus.plexus.util.xml.Xpp3Dom

/**
 * The names Surefire or Failsafe [version] gives a test in its XML report, whose `reportNameSuffix` is
 * [suffix], with the reporter it has by default.
 */
internal class SurefireXmlNames(version: String?, private val suffix: String?) {

    /** These name a class by its title, and leave the suffix off it. */
    private val byTitle = version != null && ComparableVersion(version).let { it >= TITLES_FROM && it < TITLES_UNTIL }

    fun caseOf(test: DeselectedXml.Names): DeselectedXml.Case? {
        if (test.engine !in KNOWN) return null
        // Jupiter alone has a reporting name of `method(types)`, whose empty parentheses Surefire drops.
        val name = if (test.engine == JUPITER) test.legacyName.removeSuffix("()") else test.legacyName
        // One report holds a class and those nested in it.
        val suite = (if (test.engine == JUPITER) test.segment("class") else null) ?: test.className
        return DeselectedXml.Case(
            suffixed(suite), if (suffix == null) suite else "$suite-$suffix", if (byTitle) test.classTitle else suffixed(test.className), name,
            suiteIsClass = true, classNameIsClass = !byTitle || test.classTitle == test.className,
        )
    }

    private fun suffixed(name: String) = if (suffix == null) name else "$name($suffix)"

    companion object {
        private const val JUPITER = "junit-jupiter"

        /** ArchUnit is not among them: what Surefire names its rules after differs from version to version. */
        private val KNOWN = setOf(JUPITER, "junit-vintage", "junit4", "spock", "testng")
        private val TITLES_FROM = ComparableVersion("3.5.4")
        private val TITLES_UNTIL = ComparableVersion("3.6.0")

        /** Why a report of an execution with [configuration] is none to add tests to; null when it is. */
        fun unfit(configuration: Xpp3Dom, directoryKnown: Boolean, written: Boolean, resolve: (String?) -> String?): String? = when {
            !directoryKnown -> "its directory cannot be told here"
            !written -> "the report is switched off"
            configuration.getChild("statelessTestsetReporter")?.children.orEmpty()
                .any { it.name.startsWith("usePhrased") && resolve(it.value)?.trim().toBoolean() } ->
                "its reporter is set to name tests by their display names"
            else -> null
        }
    }
}
