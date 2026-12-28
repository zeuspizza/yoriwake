# GitLab CI, Jenkins, Azure Pipelines and CircleCI

On GitHub Actions, use [yoriwake-action](https://github.com/zeuspizza/yoriwake-action)
([CI](reference.md#ci)). On the four systems here, one shell script and one configuration do the
same: the default branch runs every test and hands over its map, and a pull request (on GitLab, a
merge request) runs only the tests its change can reach.

## What was tried

**None of the four configurations has run on its CI system.** Observe before you select
([First runs](#first-runs)), and [report](https://github.com/zeuspizza/yoriwake/issues) what does
not work.

What was checked, on a Mac:

- **[The script](#the-script), in git clones made for it:** complete and shallow clones, a fetch that fails, no
  map, a damaged one, one from another branch, an unknown target. In every doubtful case it asked for all tests.
- **The script with yoriwake 0.13.0,** on the two [samples](https://github.com/zeuspizza/yoriwake/tree/main/samples)
  `demo` (Gradle) and `demo-maven`: one clone recorded and packed, and a shallow clone with a changed class took
  the map. On Maven it ran 2 of 5 tests. On Gradle it selected too, but ran all 17, as they [share one
  JVM](reference.md#recording-each-test-class-in-its-own-jvm). With an altered map both ran every test.
- **The shell in the GitLab CI, Azure Pipelines and CircleCI files,** with stand-ins for `curl` and Gradle: with and
  without a map, from a fork, with failing tests, and with a wrong or missing signature.

Everything else was read against each system's documentation on 2026-12-27: the keywords, conditions,
permissions and downloads. The YAML parses. The Jenkinsfile was only read.

## What every recipe does

- **The default branch records.** Its build starts without a map, runs every test, and stores its maps
  in one file, `yoriwake-map.tgz`, only when they pass.
- **A pull request takes that file from a run of the default branch,** which the CI system picks, or
  whose signature it checks. It never takes a map from a cache that pull requests can write: a map
  decides which tests are skipped, and no reviewer sees it
  ([why](reference.md#who-can-write-the-map-you-restore)).
- **It checks the history.** The commit each map was recorded at must be part of the target branch's
  history in this clone. A shallow clone is completed first. If the clone still
  does not show that commit there, every test runs.
- **It passes three flags:** `yoriwake.select`, `yoriwake.base` with the target branch, and
  `yoriwake.trustedMaps` with the digests that same run recorded.
- **It needs a fresh machine for each build.** On a machine or in a working copy that many builds share,
  code of an earlier pull request can leave something that changes what git or Gradle does later, also
  when `main` records. No recipe here can see that
  ([what the check cannot cover](reference.md#who-can-write-the-map-you-restore)).
- **Anything missing runs every test:** no map yet, an expired one, a refused download, an unknown target
  branch. The build log says which, on a line that starts with `yoriwake:`.

Do not set `yoriwake.select` in `gradle.properties` or the POM: the script decides it. In the
recipes the default branch is `main`; change it where yours has another name.

## The script

Commit it as `ci/yoriwake.sh`. It needs `git`, `tar` and a POSIX shell, so a Linux or macOS
machine. The GitLab and CircleCI jobs also need `curl`, and CircleCI's `jq` and `openssl`.

```sh
#!/bin/sh
# Hands the map of the default branch to the builds of pull requests.
#   sh ci/yoriwake.sh clean            before anything else: forgets what an earlier build left
#   sh ci/yoriwake.sh pack             after the default branch's tests passed: its maps, in one file
#   sh ci/yoriwake.sh select <branch>  prints the flags of a pull request's run into <branch>
# Whatever `select` cannot establish makes the run execute every test, and it says why.
set -u
state=.gradle flag=-P             # on Maven: state=.yoriwake flag=-D
maps=$state/yoriwake
list=$state/yoriwake-trusted.tsv
pack=$state/yoriwake-map.tgz

everything() {
  echo "yoriwake: $1, so this run executes every test" >&2
  rm -rf "$maps" "$list"
  echo "${flag}yoriwake.select=false"
  exit 0
}

case ${1:-} in
clean)
  rm -rf "$maps" "$list" "$pack" && mkdir -p "$state"
  ;;
pack)
  mkdir -p "$maps" && : > "$list" || exit 1
  for map in "$maps"/*/; do
    digest=$(sed -n 's/^sha256 \([0-9a-f]\{64\}\)$/\1/p' "$map/map-digest" 2> /dev/null)
    [ -z "$digest" ] || printf '%s\t%s\n' "$(basename "$map")" "$digest" >> "$list"
  done
  tar -czf "$pack" --exclude=raw --exclude=selection.tsv -C "$state" yoriwake yoriwake-trusted.tsv
  ;;
select)
  target=${2:-}
  target=${target#refs/heads/}
  rm -rf "$maps" "$list"
  git check-ref-format "refs/heads/$target" || everything "the target branch is unknown"
  [ -f "$pack" ] || everything "no map of the default branch was found"
  tar -xzf "$pack" -C "$state" >&2 || everything "the map could not be unpacked"
  rm -f "$pack"
  [ -s "$list" ] || everything "the default branch's run recorded no map"

  # After the download: the branch has to hold the commit the map was recorded at.
  deepen=
  [ "$(git rev-parse --is-shallow-repository)" = false ] || deepen=--unshallow
  GIT_TERMINAL_PROMPT=0 git fetch --quiet --no-tags $deepen origin \
    "+refs/heads/$target:refs/remotes/origin/$target" >&2 ||
    echo "yoriwake: fetching $target failed; going on with what the clone holds" >&2
  for commit in "$maps"/*/capture-commit; do
    git merge-base --is-ancestor "$(cat "$commit")" "refs/remotes/origin/$target" >&2 ||
      everything "the clone does not show $(cat "$commit") as a commit of $target"
  done
  echo "${flag}yoriwake.select ${flag}yoriwake.base=origin/$target ${flag}yoriwake.trustedMaps=$list"
  ;;
*)
  echo "usage: sh ci/yoriwake.sh clean | pack | select <target branch>" >&2
  exit 2
  ;;
esac
```

- **On Maven,** set `state=.yoriwake flag=-D` in the script. In the configuration, write `.yoriwake` for
  every `.gradle` (artifact paths, `targetPath` and `cd` included), `-Dyoriwake` for `-Pyoriwake`, and
  `mvn verify` over the whole reactor for `./gradlew test`.
- **With several test jobs,** or a matrix, give each its own artifact name, so none restores another's
  maps. GitLab's recipe needs no change: it looks the file up by the job's name.
- **A pull request into another branch** than `main` selects once that branch holds the commit the
  map was recorded at. Until then it runs every test. CircleCI's recipe compares every pull request with
  `main`, which can only add tests.
- **A file your job leaves in the checkout counts as a change** and runs every test, ignored or not
  ([why](reference.md#files-written-into-the-source-tree)). Keep downloads and dependency caches
  outside it, or under `.gradle/`.

## GitLab CI

```yaml
workflow:
  rules:
    - if: $CI_PIPELINE_SOURCE == "merge_request_event"
    - if: $CI_COMMIT_BRANCH == $CI_DEFAULT_BRANCH

test:
  image: your-build-image      # a JDK, git and curl
  variables:
    GIT_STRATEGY: clone        # nothing an earlier job left in the working copy
    GIT_DEPTH: "0"             # the whole history: GitLab's default is the last 20 commits
  script:
    - sh ci/yoriwake.sh clean
    # On a merge request, ci/yoriwake.sh passes -Pyoriwake.trustedMaps.
    - |
      if [ "$CI_PIPELINE_SOURCE" != merge_request_event ]; then
        ./gradlew test -Pyoriwake.select=false
        sh ci/yoriwake.sh pack
      elif [ "$CI_PROJECT_ID" != "$CI_MERGE_REQUEST_PROJECT_ID" ]; then
        ./gradlew test -Pyoriwake.select=false
      else
        url="$CI_API_V4_URL/projects/$CI_PROJECT_ID/jobs/artifacts/$CI_DEFAULT_BRANCH"
        curl --fail --silent --show-error --location --header "JOB-TOKEN: $CI_JOB_TOKEN" \
          --get --data-urlencode "job=$CI_JOB_NAME" --output .gradle/yoriwake-map.tgz \
          "$url/raw/.gradle/yoriwake-map.tgz" \
          || rm -f .gradle/yoriwake-map.tgz
        ./gradlew test $(sh ci/yoriwake.sh select "$CI_MERGE_REQUEST_TARGET_BRANCH_NAME")
      fi
  artifacts:
    paths: [.gradle/yoriwake-map.tgz]
    expire_in: 30 days
```

- **Protect the default branch, and protect a tag of the same name.** GitLab looks the file up by
  "[branch or tag name][gl-artifacts]", in the latest successful pipeline. Only people who may push or
  merge to a protected branch can [run a pipeline on it][gl-protected]. But a tag named `main` answers to the
  same name, so add `main` under [protected tags][gl-tags]: without it, whoever can create a tag can
  supply the map.
- **The job token needs Premium or Ultimate** for [this download][gl-artifacts]. On Free, a public
  project whose artifacts are public can drop the `--header`. A private one needs a token with
  `read_api` (`PRIVATE-TOKEN: ...`) in a variable every branch's jobs can read, so weigh that
  first. Without either, merge requests run every test.
- **Forks run every test.** A fork's merge request pipeline [runs in the fork][gl-fork], whose default
  branch its owner controls, so the recipe takes no map from there. One that a project member
  starts in the parent project does select.
- **Why not `cache:`.** GitLab keeps the caches of protected and other branches apart as [a security
  feature][gl-cache]: a merge request cannot read the default branch's cache, or, with that
  switched off, can also write it.
- **Merge trains** select against the target branch, as [merge queues](reference.md#merge-queues) do.

[gl-artifacts]: https://docs.gitlab.com/api/job_artifacts/#download-a-single-artifact-file-by-reference-name
[gl-protected]: https://docs.gitlab.com/user/project/repository/branches/protected/#cicd-on-protected-branches
[gl-tags]: https://docs.gitlab.com/user/project/protected_tags/
[gl-fork]: https://docs.gitlab.com/ci/pipelines/merge_request_pipelines/#use-with-forked-projects
[gl-cache]: https://docs.gitlab.com/ci/caching/#cache-key-names

## Jenkins

A Multibranch Pipeline that discovers branches and pull requests, with the [Copy
Artifact][jk-copy] plugin:

```groovy
pipeline {
  agent any
  options {
    copyArtifactPermission('PR-*')   // the names your branch source gives pull request jobs
  }
  stages {
    stage('Every test') {
      when { not { changeRequest() } }
      steps {
        sh 'sh ci/yoriwake.sh clean'
        sh './gradlew test -Pyoriwake.select=false'
        sh 'sh ci/yoriwake.sh pack'
      }
    }
    stage('Hand over the map') {
      when { branch 'main' }
      steps {
        archiveArtifacts artifacts: '.gradle/yoriwake-map.tgz'
      }
    }
    stage('Tests the change reaches') {
      when { changeRequest() }
      steps {
        sh 'sh ci/yoriwake.sh clean'
        // A failure here leaves no map, and the run then executes every test.
        catchError(buildResult: 'SUCCESS', stageResult: 'SUCCESS') {
          copyArtifacts projectName: "/${env.JOB_NAME.substring(0, env.JOB_NAME.lastIndexOf('/'))}/main",
                        filter: '.gradle/yoriwake-map.tgz'
        }
        // ci/yoriwake.sh passes -Pyoriwake.trustedMaps.
        sh './gradlew test $(sh ci/yoriwake.sh select "$CHANGE_TARGET")'
      }
    }
  }
}
```

- **Where the map comes from.** Each branch and each pull request is a job of its own. The recipe names
  the job `main`, and without a selector Copy Artifact takes its [latest stable build][jk-copy].
  Who can change or replay that job can supply a map.
- **`copyArtifactPermission` takes effect once `main` has built with it.** In its default
  Production mode, Copy Artifact [checks that the reading job may copy][jk-copy].
- **History.** Do not turn on a shallow clone. The script's own `git fetch` has no credentials
  on a private repository, and then goes on with what the clone holds, so have the branch source fetch the target
  branch too (the "Specify ref specs" behaviour, `+refs/heads/*:refs/remotes/@{remote}/*`).
  Without that branch, every test runs.
- **Forks.** Set the branch source to trust forks from people with write permission at most: for the
  others Jenkins then reads the Jenkinsfile of the target branch.
- **Agents.** `agent any` may pick a machine that many builds share. Name one that is made new for each
  build ([why](#what-every-recipe-does)).

[jk-copy]: https://plugins.jenkins.io/copyartifact/

## Azure Pipelines

For Azure DevOps Services: the download task [is not supported on Azure DevOps Server][az-download].

```yaml
trigger: [main]
pr: [main]                     # GitHub and Bitbucket; on Azure Repos, a build validation policy

pool:
  vmImage: ubuntu-latest

steps:
  - checkout: self
    fetchDepth: 0              # the whole history: new pipelines may fetch one commit

  - script: sh ci/yoriwake.sh clean

  - script: ./gradlew test -Pyoriwake.select=false && sh ci/yoriwake.sh pack
    displayName: Every test
    condition: and(succeeded(), ne(variables['Build.Reason'], 'PullRequest'))

  - publish: .gradle/yoriwake-map.tgz
    artifact: yoriwake-map
    condition: and(succeeded(), eq(variables['Build.SourceBranch'], 'refs/heads/main'))

  - task: DownloadPipelineArtifact@2
    condition: and(succeeded(), eq(variables['Build.Reason'], 'PullRequest'))
    continueOnError: true      # without a map, the next step runs every test
    inputs:
      buildType: specific
      project: $(System.TeamProjectId)
      definition: $(System.DefinitionId)
      buildVersionToDownload: latestFromBranch
      branchName: refs/heads/main
      artifactName: yoriwake-map
      targetPath: $(Build.SourcesDirectory)/.gradle

  # ci/yoriwake.sh passes -Pyoriwake.trustedMaps. Backticks, as Azure reads $(...) as a variable.
  - script: ./gradlew test `sh ci/yoriwake.sh select "$SYSTEM_PULLREQUEST_TARGETBRANCH"`
    displayName: Tests the change reaches
    condition: and(succeeded(), eq(variables['Build.Reason'], 'PullRequest'))
```

- **Where the map comes from.** `latestFromBranch` filters this pipeline's runs [by their
  branch][az-download], and leaves out failed and partly succeeded ones by default. A pull request's
  run belongs to `refs/pull/<n>/merge`, never to `refs/heads/main`. Who can start a run on `main` by
  hand can supply a map, so limit the "Queue builds" permission.
- **Forks.** With GitHub, a fork's build gets [no secrets by default][az-forks]. If it cannot read the
  artifact, it runs every test.
- **History.** `fetchDepth: 0` [overrides the pipeline's "Shallow fetch" setting][az-checkout]. If the
  log says a commit is not shown and the repository is private, the script's fetch had no
  credentials: `persistCredentials: true` on the checkout gives them, and leaves the token where
  the tests can read it.
- **The first pull requests** show a warning on the download step until `main` has stored a map.

[az-download]: https://learn.microsoft.com/azure/devops/pipelines/tasks/reference/download-pipeline-artifact-v2
[az-forks]: https://learn.microsoft.com/azure/devops/pipelines/repos/github#contributions-from-forks
[az-checkout]: https://learn.microsoft.com/azure/devops/pipelines/yaml-schema/steps-checkout#shallow-fetch

## CircleCI

CircleCI has no lookup that proves a file came from the default branch, and its caches are shared by
every branch. So a job only `main` can run signs the map, and pull requests check the signature.

Set it up once:

1. Make a key pair. Commit `ci/yoriwake-map.pub`, and never the other file:

   ```sh
   openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out key.pem
   openssl pkey -in key.pem -pubout -out ci/yoriwake-map.pub
   openssl base64 -A -in key.pem      # the value of YORIWAKE_SIGNING_KEY
   rm key.pem
   ```

2. Create a context `yoriwake-map` holding `YORIWAKE_SIGNING_KEY`, for this repository only, with a
   project restriction and this [expression restriction][cc-contexts]:

   ```
   pipeline.git.branch == "main" and not job.ssh.enabled and not (pipeline.trigger.type starts-with "api")
   ```

3. Create a second context, `yoriwake-record`, with the same two restrictions and one variable of any
   value. It keeps a job somebody can log in to over SSH from recording a map that then gets signed.

4. Create a [project API token][cc-tokens] with the scope Read Only, as the project's environment
   variable `YORIWAKE_READ_TOKEN`.

```yaml
version: 2.1

jobs:
  record:
    docker: [{ image: "cimg/openjdk:21.0" }]
    steps:
      - checkout: { method: full }
      - run: sh ci/yoriwake.sh clean
      - run: ./gradlew test -Pyoriwake.select=false
      - run: sh ci/yoriwake.sh pack
      - persist_to_workspace: { root: ., paths: [.gradle/yoriwake-map.tgz] }

  test:
    docker: [{ image: "cimg/openjdk:21.0" }]
    steps:
      - checkout: { method: full }
      - run: sh ci/yoriwake.sh clean
      - run:
          name: Take the map main signed
          command: |
            cd .gradle
            api="https://circleci.com/api/v1.1/project/github/$CIRCLE_PROJECT_USERNAME/$CIRCLE_PROJECT_REPONAME"
            get() { curl --fail --silent --show-error --location --header "Circle-Token: $YORIWAKE_READ_TOKEN" "$@"; }
            {
              get --header "Accept: application/json" --output yoriwake-files.json \
                "$api/latest/artifacts?branch=main&filter=successful" &&
              for file in yoriwake-map.tgz yoriwake-map.sig; do
                get --output "$file" "$(jq -r --arg file "$file" \
                  '.[] | select(.path | endswith($file)) | .url' yoriwake-files.json)" || break
              done &&
              openssl dgst -sha256 -verify ../ci/yoriwake-map.pub -signature yoriwake-map.sig yoriwake-map.tgz
            } || rm -f yoriwake-map.tgz
      # ci/yoriwake.sh passes -Pyoriwake.trustedMaps.
      - run: ./gradlew test $(sh ci/yoriwake.sh select main)

  sign-map:
    docker: [{ image: "cimg/base:current" }]
    steps:
      - attach_workspace: { at: . }
      - run: |
          cd .gradle
          printf '%s' "$YORIWAKE_SIGNING_KEY" | openssl base64 -d -A > /tmp/key.pem
          openssl dgst -sha256 -sign /tmp/key.pem -out yoriwake-map.sig yoriwake-map.tgz
          rm /tmp/key.pem
      - store_artifacts: { path: .gradle/yoriwake-map.tgz, destination: yoriwake-map.tgz }
      - store_artifacts: { path: .gradle/yoriwake-map.sig, destination: yoriwake-map.sig }

workflows:
  test:
    jobs:
      - test:
          filters: { branches: { ignore: main } }
      - record:
          context: yoriwake-record
          filters: { branches: { only: main } }
      - sign-map:
          requires: [record]
          context: yoriwake-map
          filters: { branches: { only: main } }
```

- **Where the map comes from.** Only a pipeline the restriction admits gets the key, and [any other job
  that asks for it fails][cc-contexts]. The key never reaches a job that runs tests. A rerun of `record`
  with SSH fails too. A changed
  public key shows in the pull request's diff.
- **Keep "Pass secrets to builds from forked pull requests" [off][cc-forks],** its default. A fork's
  pull request then has no token and runs every test.
- **`sign-map` has to be the last job on `main`.** The lookup returns the files of the branch's [latest
  successful job][cc-api]. With another job after it, pull requests find no map and run every test.
- **For projects on CircleCI's GitHub OAuth app.** `CIRCLE_PROJECT_USERNAME` and `/project/github/` name
  such a project. The lookup is in version 1.1 of CircleCI's API, which it calls legacy, and is the
  one a [project token][cc-tokens] can read.
- **Not `save_cache`.** [Pull requests share a cache with the main branch][cc-cache], and restoring
  an entry writes whatever files its author put in it, before any signature can be checked.

[cc-contexts]: https://circleci.com/docs/guides/security/contexts/#expression-restrictions
[cc-tokens]: https://circleci.com/docs/guides/toolkit/managing-api-tokens/
[cc-forks]: https://circleci.com/docs/guides/integration/pull-request-build-settings/
[cc-api]: https://circleci.com/docs/api/v1/
[cc-cache]: https://circleci.com/docs/guides/optimize/caching/#caching-and-open-source

## First runs

1. Merge the script and the configuration. The run on `main` must print `map updated` for each test
   task, and store `yoriwake-map.tgz`.
2. In the script, on the line that prints `yoriwake.base`, write `yoriwake.observe` for
   `yoriwake.select`. Pull requests then run
   every test and report what selecting would have left out ([Observing before you
   select](reference.md#observing-before-you-select)).
3. After some weeks without a miss, put `yoriwake.select` back. A selecting run prints `selecting against`.

Keep running every test on `main` after each merge, as these recipes do. Whoever can download the map can
also read it: see [Secrets in a map](reference.md#secrets-in-a-map).
