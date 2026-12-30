# Security policy

## Reporting

Report a vulnerability privately through GitHub's private vulnerability reporting for
`zeuspizza/yoriwake`: the repository's **Security** tab, then **Report a vulnerability**. Please do
not open a public issue.

## What happens next

yoriwake is an actively maintained free-time project. Reports are read and fixed as soon as the
maintainer can, a test that should have run and did not first of all, often within days; no
response time and no support window are promised. If a report shows a test being skipped that
should have run, whoever reported it is told what to do until the fix ships, and the release that
fixes it names the affected version, the exact condition and that step at the top of its notes. How
fixes are released is in [RELEASING.md](RELEASING.md).

For now reports are answered by the maintainer alone, with no backup. A second person with access
to private advisories is named before 1.0.

## Supported versions

The latest release. Fixes ship in the next release, patch or minor; upgrade to get them.

## Scope

- The agent, which runs as a `-javaagent` inside your test JVM.
- The Gradle plugin and the Maven build extension, which run inside your build.
- How the coverage map is read back, including a map restored from a CI cache that a pull request
  could have written.
- The GitHub Action, [zeuspizza/yoriwake-action](https://github.com/zeuspizza/yoriwake-action).

## Verifying a release

From 0.3.0, each release is built and tested once by `release.yml` on the version's tag, and those
same files are attested, signed and uploaded; from 0.4.0 they include the Maven plugin's, uploaded
to Maven Central. From 0.5.0 a tag run either tests its own files, or first rebuilds a rehearsal's
`0.0.0-rehearsal` files and checks each one byte for byte against an attestation by a green run of
`release.yml` at the same commit, then builds the release version without running the suites
again: those files differ from the tested ones only by the version string, and the checks that
read the shipped files run on them before anything publishes. From 0.9.0 that run may be a
rehearsal of an earlier commit whose difference from the tag is only documentation (top-level
Markdown, `llms.txt`, changelog fragments, Markdown and images under `docs/`, and from 0.15.0
Markdown under `integrations/`), and `tested-by.json`, attested with the files and attached to the
GitHub release, names the run whose tests passed on them (step 7). From 0.12.0 a rehearsal runs its
suites in parallel jobs: each builds the same commit again, on a runner that can neither attest nor
sign, and passes only if the files its tests read are byte for byte the ones the rehearsal attests,
which it does once every job passed. A job's result is as good as the code it runs, its tests and
their dependencies included; none of that code can reach the attested files.
From 0.12.0 the build also pins the SHA-256 of every library, plugin and POM it resolves
(`gradle/verification-metadata.xml`) and refuses other bytes, whichever repository or mirror serves
them, beside the signing key too. The small builds the functional tests run as fixtures are not
pinned: a rehearsal runs them apart from the attested files, a tag that tests in full on the runner
that built its files. In 0.12 such a tag lists its files after those builds; from 0.13.0 it lists and
uploads them before any test, and fails unless the files its tests read are the listed ones. From
0.13.0 the jobs that sign, upload and attach the files also hold them against the build job's own
list, as the attesting job does, and refuse a file it does not name.
You can check,
for a version `<version>`:

1. **The jar is the one the release built.** Download it from the Plugin Portal, and `SHA256SUMS`
   from the [GitHub release](https://github.com/zeuspizza/yoriwake/releases):

   ```bash
   v=<version>
   curl -fsSLO "https://plugins.gradle.org/m2/io/github/zeuspizza/yoriwake-gradle-plugin/$v/yoriwake-gradle-plugin-$v.jar"
   curl -fsSLO "https://github.com/zeuspizza/yoriwake/releases/download/v$v/SHA256SUMS"
   grep "/yoriwake-gradle-plugin-$v.jar\$" SHA256SUMS
   shasum -a 256 "yoriwake-gradle-plugin-$v.jar"
   ```

   The two digests are the same. For the Maven plugin, from 0.4.0, take the jar from Maven Central:

   ```bash
   curl -fsSLO "https://repo1.maven.org/maven2/io/github/zeuspizza/yoriwake-maven-plugin/$v/yoriwake-maven-plugin-$v.jar"
   grep "/yoriwake-maven-plugin-$v.jar\$" SHA256SUMS
   shasum -a 256 "yoriwake-maven-plugin-$v.jar"
   ```

2. **It was built by this repository's release workflow, from that tag** (GitHub CLI 2.49 or newer):

   ```bash
   gh attestation verify "yoriwake-gradle-plugin-$v.jar" -R zeuspizza/yoriwake \
     --signer-workflow zeuspizza/yoriwake/.github/workflows/release.yml \
     --source-ref "refs/tags/v$v" --deny-self-hosted-runners
   ```

   It prints `✓ Verification succeeded!` on a terminal; in a script it prints nothing and exits
   with status 0. Without `--signer-workflow` and `--source-ref` it would
   accept an attestation from any workflow of this repository, on any ref. The release workflow
   also attests the rehearsal it runs on each candidate, of version `0.0.0-rehearsal` and from a
   branch; `--source-ref "refs/tags/v$v"` rejects those. The same command, given
   `yoriwake-maven-plugin-$v.jar`, verifies the Maven plugin: the attestation covers every file
   `SHA256SUMS` lists.

3. **What it bundles.** The SBOM on the GitHub release lists every library in the Gradle plugin's
   jar, the agent nested in it, and the package each was relocated to; it does not describe the
   Maven plugin's jar. It is one of the files step 2's attestation covers, so check the copy you
   read against it:

   ```bash
   curl -fsSLO "https://github.com/zeuspizza/yoriwake/releases/download/v$v/yoriwake-gradle-plugin-$v.cdx.json"
   gh attestation verify "yoriwake-gradle-plugin-$v.cdx.json" -R zeuspizza/yoriwake \
     --signer-workflow zeuspizza/yoriwake/.github/workflows/release.yml \
     --source-ref "refs/tags/v$v" --deny-self-hosted-runners
   ```

   The same SBOM is also attested against the jar itself, as a CycloneDX predicate
   (`--predicate-type https://cyclonedx.org/bom` on the jar prints it).

4. **The agent your tests run.** It is inside the jar; step 2 for either plugin jar covers it, and
   the Gradle plugin's can be checked on its own:

   ```bash
   unzip -p "yoriwake-gradle-plugin-$v.jar" yoriwake-agent.jar > yoriwake-agent.jar
   grep ' yoriwake-agent.jar$' SHA256SUMS
   shasum -a 256 yoriwake-agent.jar
   ```

5. **It is signed by the project's release key**, fingerprint
   `81DB8AB88E9C8E4968B07F75EA16A721BE2F2196`, in [RELEASE-KEY.asc](RELEASE-KEY.asc) and on
   keys.openpgp.org and keyserver.ubuntu.com:

   ```bash
   curl -fsSLO "https://plugins.gradle.org/m2/io/github/zeuspizza/yoriwake-gradle-plugin/$v/yoriwake-gradle-plugin-$v.jar.asc"
   curl -fsSLO https://raw.githubusercontent.com/zeuspizza/yoriwake/main/RELEASE-KEY.asc
   gpg --import RELEASE-KEY.asc
   gpg --verify "yoriwake-gradle-plugin-$v.jar.asc" "yoriwake-gradle-plugin-$v.jar"
   ```

   `gpg` reports a good signature from `81DB8AB88E9C8E4968B07F75EA16A721BE2F2196` (a warning that
   the key is not certified with a trusted signature is expected). The Maven plugin's signature is
   `yoriwake-maven-plugin-$v.jar.asc`, beside its jar on Maven Central.

6. **It rebuilds from its tag, byte for byte** (from 0.4.0). Build the tag on JDK 21, as the
   release workflow does on Temurin 21, in the directory that holds step 1's `SHA256SUMS`:

   ```bash
   git clone --quiet --depth 1 --branch "v$v" https://github.com/zeuspizza/yoriwake.git "yoriwake-$v"
   (cd "yoriwake-$v" && ./gradlew --quiet --no-build-cache :plugin:assemble :maven:assemble -PreleaseVersion="$v")
   shasum -a 256 "yoriwake-$v/plugin/build/libs/plugin-$v.jar" "yoriwake-$v/maven/build/libs/yoriwake-maven-plugin-$v.jar"
   unzip -p "yoriwake-$v/plugin/build/libs/plugin-$v.jar" yoriwake-agent.jar | shasum -a 256
   grep -E "/yoriwake-(gradle|maven)-plugin-$v.jar\$| yoriwake-agent.jar\$" SHA256SUMS
   ```

   `git` warns about the tag and a detached HEAD; both are expected. The build names the Gradle
   plugin jar `plugin-$v.jar`; its digest, the agent's and the Maven plugin jar's are the three
   that `SHA256SUMS` lists. 0.4.0, built by the release workflow on Temurin 21.0.13 on Linux, gives
   the same bytes rebuilt on Temurin 21.0.12 on macOS; another JDK's compiler may not.

7. **Which run tested it** (from 0.9.0). `tested-by.json` names the run whose tests
   passed (`tested_by`), the commit it tested (`tested_commit`) and the tagged one (`built_commit`).
   It is one of the files step 2's attestation covers:

   ```bash
   curl -fsSLO "https://github.com/zeuspizza/yoriwake/releases/download/v$v/tested-by.json"
   gh attestation verify tested-by.json -R zeuspizza/yoriwake \
     --signer-workflow zeuspizza/yoriwake/.github/workflows/release.yml \
     --source-ref "refs/tags/v$v" --deny-self-hosted-runners
   ```

   When the two commits differ, the tag reused that run's rehearsal; `changed_since_tested` lists
   the paths between them, and `compared_0.0.0-rehearsal_files` the SHA-256 of each file the tag
   rebuilt at the rehearsal's version and found attested by that run. In step 6's clone, after
   `git fetch --quiet --unshallow`, with `c` the tested commit and each file named in the record:

   ```bash
   git merge-base --is-ancestor "$c" "v$v" && git diff --no-renames --name-only "$c" "v$v"
   ./gradlew --quiet --no-build-cache :plugin:publishAllPublicationsToBuildLocalRepository \
     :maven:publishMavenPluginPublicationToBuildLocalRepository :plugin:bundleAgent :plugin:mergeSbom \
     -PreleaseVersion=0.0.0-rehearsal
   gh attestation verify <file> -R zeuspizza/yoriwake \
     --signer-workflow zeuspizza/yoriwake/.github/workflows/release.yml \
     --source-digest "$c" --deny-self-hosted-runners --format json \
     --jq '.[].verificationResult.signature.certificate | .sourceRepositoryRef + " " + .runInvocationURI'
   ```

   The diff lists only documentation; the files land in `plugin/build/local-repository`,
   `maven/build/local-repository`, `plugin/build/bundled-agent` and `plugin/build/sbom`, and their
   SHA-256 are the record's; for each file, one line names `refs/heads/main` or a
   `refs/heads/release/` branch and the record's `tested_by` run (followed by `/attempts/<n>`). A
   line naming a tag is that release's own attestation of a file whose bytes do not carry the
   version, such as the agent jar, and is not the one to look for.

**In your build:** Gradle's [dependency verification](https://docs.gradle.org/current/userguide/dependency_verification.html)
checks the signature on every resolution when `gradle/verification-metadata.xml` trusts the key for
this group. Gradle looks keys up on keys.openpgp.org:

```xml
<trusted-keys>
   <trusted-key id="81DB8AB88E9C8E4968B07F75EA16A721BE2F2196" group="io.github.zeuspizza"/>
</trusted-keys>
```

The plugin marker (`io.github.zeuspizza.yoriwake.gradle.plugin`) is not signed on the Portal, for
any plugin; verification records it by checksum.
