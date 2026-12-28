"""
A done check as its users run one, on whatever system this runs on: the wrapper or the `mvn` that is
there, the jar the build sets up, and the coding agents' hook under the shell that is on the path.
The functional suites cannot do it on Windows, where their stand-ins for a wrapper, shell scripts,
do not start; on the sample builds nothing has to stand in.

    python3 .github/try_done_check.py gradle    # samples/demo, with the plugin from ~/.m2
    python3 .github/try_done_check.py maven     # samples/demo-maven, the same way

Each answer once: a yes over an edit whose tests pass, a no over one that breaks them, and no judgement
where the build does not start.
"""

import json
import os
import shutil
import subprocess
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
WINDOWS = os.name == "nt"


class Build:
    def __init__(self, tool, directory):
        self.gradle = tool == "gradle"
        self.root = os.path.join(directory, "a project")
        shutil.copytree(os.path.join(ROOT, "samples", "demo" if self.gradle else "demo-maven"), self.root,
                        ignore=shutil.ignore_patterns("build", ".gradle", "target", ".yoriwake"))
        if self.gradle:
            for name in ("gradlew", "gradlew.bat"):
                shutil.copy(os.path.join(ROOT, name), self.root)
            shutil.copytree(os.path.join(ROOT, "gradle", "wrapper"), os.path.join(self.root, "gradle", "wrapper"))
        self.write(".gitignore", "build/\n.gradle/\ntarget/\n.yoriwake/\n")
        self.git("init", "-q")
        self.git("add", ".")
        self.git("commit", "-q", "-m", "the sample")
        self.start = os.path.join(self.root, "gradlew.bat" if WINDOWS else "gradlew") if self.gradle else shutil.which("mvn")
        self.jar = os.path.join(".gradle" if self.gradle else ".yoriwake", "yoriwake-mcp", "yoriwake-mcp.jar")
        self.source, self.passes, self.breaks = (
            ("src/main/java/dev/demo/Alpha.java", "return ", "return -") if self.gradle
            else ("lib/src/main/java/dev/demo/lib/Counter.java", "return ", "return -"))
        with open(os.path.join(self.root, self.source), encoding="utf-8") as handle:
            self.before = handle.read()

    def write(self, path, text):
        with open(os.path.join(self.root, path), "w", encoding="utf-8", newline="\n") as handle:
            handle.write(text)

    def git(self, *arguments):
        subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@example.org", "-c", "commit.gpgsign=false", *arguments],
                       cwd=self.root, check=True)

    def run(self, *arguments):
        subprocess.run([self.start, *arguments], cwd=self.root, check=True)

    def record(self):
        if self.gradle:
            self.run("test", "yoriwakeMcpSetup", "--console=plain")
            return
        self.run("-B", "-q", "verify")
        # The check asks offline what a first build has not needed yet.
        self.run("-B", "-q", "package", "-Dmaven.test.skip.exec=true", "yoriwake:query")
        self.run("-B", "-q", "yoriwake:mcp-setup")

    def check(self):
        done = subprocess.run([_java(), "-jar", self.jar, "done-check"], cwd=self.root, stdin=subprocess.DEVNULL,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=600)
        return done.returncode, done.stdout.decode("utf-8", "replace")

    def hook(self, event, data):
        """What the plugin's script says, started as the agent starts it."""
        environment = dict(os.environ, CLAUDE_PLUGIN_OPTION_REQUIREDONECHECK="true", CLAUDE_PROJECT_DIR=self.root, CLAUDE_PLUGIN_DATA=data)
        done = subprocess.run([_shell(), os.path.join(ROOT, "integrations", "agent-plugin", "scripts", "hook.sh"), event], cwd=self.root,
                              input=json.dumps({"session_id": "s", "prompt_id": "p"}).encode(), stdout=subprocess.PIPE, env=environment, timeout=60)
        return done.returncode, json.loads(done.stdout) if done.stdout.strip() else {}


def _java():
    return os.path.join(os.environ["JAVA_HOME"], "bin", "java") if os.environ.get("JAVA_HOME") else "java"


def _shell():
    # By its full path: Windows looks in its own directories first, where a `bash` of WSL lies.
    return shutil.which("sh") or sys.exit("no sh on the path")


def expect(what, got, wanted):
    if wanted(got):
        print(f"ok: {what}", flush=True)
        return 0
    print(f"FAIL: {what}: {got}", flush=True)
    return 1


def attempt(tool):
    failed = 0
    with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as directory:
        build, data = Build(tool, os.path.realpath(directory)), os.path.join(directory, "plugin data")
        build.record()
        failed += expect("the hook takes note of a session's start", build.hook("session-start", data), lambda got: got == (0, {}))

        build.write(build.source, build.before.replace(build.passes, "return 0 + ", 1))
        failed += expect("the hook sends an agent back for an edit no check has seen", build.hook("stop", data),
                         lambda got: got[0] == 0 and got[1].get("decision") == "block")
        failed += expect("a yes", build.check(), lambda got: got[0] == 0 and "Done check passed: " in got[1])
        failed += expect("the hook lets it stop then", build.hook("stop", data), lambda got: got == (0, {}))

        build.write(build.source, build.before.replace(build.passes, build.breaks, 1))
        failed += expect("a no", build.check(), lambda got: got[0] == 1 and "do not report that the tests pass" in got[1] and "failure" in got[1])

        if build.gradle:
            os.rename(build.start, build.start + ".away")
        elif WINDOWS:
            os.environ["PATH"] = os.pathsep.join(
                each for each in os.environ["PATH"].split(os.pathsep) if not os.path.isfile(os.path.join(each, "mvn.cmd")))
        else:
            build.write("mvnw", "a wrapper nobody may execute\n")
        failed += expect("no judgement where the build does not start", build.check(),
                         lambda got: got[0] == 2 and "could not judge" in got[1])
    return failed


if __name__ == "__main__":
    if len(sys.argv) != 2 or sys.argv[1] not in ("gradle", "maven"):
        sys.exit(__doc__)
    sys.exit(1 if attempt(sys.argv[1]) else 0)
