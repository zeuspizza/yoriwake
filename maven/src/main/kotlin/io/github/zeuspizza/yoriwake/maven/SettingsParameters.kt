package io.github.zeuspizza.yoriwake.maven

import org.apache.maven.plugin.AbstractMojo
import org.apache.maven.plugins.annotations.Parameter
import org.codehaus.plexus.configuration.PlexusConfiguration

/**
 * Every setting a POM can write in the plugin's `<configuration>`, declared so that Maven knows it:
 * Maven warns that an element is unknown unless some goal of the plugin has it as a parameter. Never
 * read here, as [Settings] reads the POM itself; typed as raw configuration, so Maven converts no
 * value and refuses none.
 */
@Suppress("unused")
abstract class SettingsParameters : AbstractMojo() {

    @Parameter
    private var enabled: PlexusConfiguration? = null

    @Parameter
    private var alwaysRun: PlexusConfiguration? = null

    @Parameter
    private var recordSequentially: PlexusConfiguration? = null

    @Parameter
    private var narrowPlainRunners: PlexusConfiguration? = null

    @Parameter
    private var narrowDependencies: PlexusConfiguration? = null

    @Parameter
    private var narrowLineOnlyChanges: PlexusConfiguration? = null

    @Parameter
    private var testWrittenPathsUnread: PlexusConfiguration? = null

    @Parameter
    private var looseSourcesUnread: PlexusConfiguration? = null

    @Parameter
    private var failFastOrder: PlexusConfiguration? = null

    @Parameter
    private var namedTestsHint: PlexusConfiguration? = null

    @Parameter
    private var maxUncoveredChangedLines: PlexusConfiguration? = null

    @Parameter
    private var carryCoverage: PlexusConfiguration? = null

    @Parameter
    private var reportDeselected: PlexusConfiguration? = null

    @Parameter
    private var fullRunBranches: PlexusConfiguration? = null

    @Parameter
    private var fullRunEveryBuilds: PlexusConfiguration? = null

    @Parameter
    private var fullRunEveryDays: PlexusConfiguration? = null

    @Parameter
    private var largeChangeThreshold: PlexusConfiguration? = null

    @Parameter
    private var pathIgnore: PlexusConfiguration? = null

    @Parameter
    private var pathIgnoreDefaults: PlexusConfiguration? = null

    @Parameter
    private var pathIgnoreNodeStrict: PlexusConfiguration? = null

    @Parameter
    private var stampedFiles: PlexusConfiguration? = null

    @Parameter
    private var stampedConstants: PlexusConfiguration? = null

    @Parameter
    private var notReadByTests: PlexusConfiguration? = null

    @Parameter
    private var dependsOn: PlexusConfiguration? = null

    @Parameter
    private var environmentInclude: PlexusConfiguration? = null

    @Parameter
    private var systemPropertyIgnore: PlexusConfiguration? = null

    @Parameter
    private var secretNames: PlexusConfiguration? = null

    @Parameter
    private var loadedClassesStrict: PlexusConfiguration? = null

    @Parameter
    private var nativeReviewedStrict: PlexusConfiguration? = null

    @Parameter
    private var editedTestClassStrict: PlexusConfiguration? = null

    @Parameter
    private var otherModulesStrict: PlexusConfiguration? = null

    @Parameter
    private var ideStateStrict: PlexusConfiguration? = null

    @Parameter
    private var lineEndingsStrict: PlexusConfiguration? = null

    @Parameter
    private var javaAgentStrict: PlexusConfiguration? = null

    @Parameter
    private var nestedLauncherStrict: PlexusConfiguration? = null

    @Parameter
    private var buildOutputStrict: PlexusConfiguration? = null

    @Parameter
    private var aliasReadsStrict: PlexusConfiguration? = null

    @Parameter
    private var jvmArgumentsStrict: PlexusConfiguration? = null

    @Parameter
    private var zoneAndLocaleStrict: PlexusConfiguration? = null

    @Parameter
    private var environmentReadsStrict: PlexusConfiguration? = null

    @Parameter
    private var complementStampStrict: PlexusConfiguration? = null

    @Parameter
    private var attributeReadsStrict: PlexusConfiguration? = null

    @Parameter
    private var jdkInternalsStrict: PlexusConfiguration? = null

    @Parameter
    private var strict: PlexusConfiguration? = null
}
