#!/usr/bin/env python3
"""Writes `gradle/verification-metadata.xml`, the SHA-256 of every file this build resolves.

    python3 .github/pin_dependencies.py          after a dependency or a plugin changed version
    python3 .github/pin_dependencies.py --all    asks the repositories again for every file
    python3 .github/pin_dependencies.py --portal-copies    after reading a difference it refused, below

Gradle lists what the build resolves, downloading all of it into an empty Gradle home, and hashes
what it was served. A hash is pinned only when the repositories themselves agree with it: each file
is downloaded from Maven Central, from Google's mirror of Central and from the Gradle Plugin Portal,
and Central and its mirror must hold the same bytes. The Portal serves a copy of its own for some
files that are on Central: one with other bytes is refused too, until `--portal-copies` pins both. A
file only the Portal has is pinned as such, and its `origin` says so.

A file this script pinned before keeps its entry and is not downloaded again; one that Gradle or a
bot added is compared like a new one. The same version with other bytes is refused: a published file
does not change. When anything is refused, the old file stays.
"""

import argparse
import concurrent.futures
import hashlib
import http.client
import os
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ElementTree
from xml.sax.saxutils import quoteattr

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import ci  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
METADATA = os.path.join(ROOT, "gradle", "verification-metadata.xml")
NAMESPACE = "https://schema.gradle.org/dependency-verification"

CENTRAL = "https://repo.maven.apache.org/maven2/"
PORTAL = "https://plugins.gradle.org/m2/"
# Where the Portal sends a request for a file it does not hold itself.
CENTRAL_HOSTS = ("repo.maven.apache.org", "repo1.maven.org")

FROM_BOTH = "Maven Central and its mirror"
FROM_BOTH_AND_PORTAL = "Maven Central and its mirror; also-trust: the Gradle Plugin Portal's own copy"
FROM_PORTAL = "the Gradle Plugin Portal, its only source"
COMPARED = (FROM_BOTH, FROM_BOTH_AND_PORTAL, FROM_PORTAL)

# IDEs ask for sources and documentation, which no build reads: trusted by name, or importing the
# project would fail.
HEADER = """<?xml version="1.0" encoding="UTF-8"?>
<!-- Written by .github/pin_dependencies.py: run it after a dependency or a plugin changed version. -->
<verification-metadata xmlns="https://schema.gradle.org/dependency-verification" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:schemaLocation="https://schema.gradle.org/dependency-verification https://schema.gradle.org/dependency-verification/dependency-verification-1.3.xsd">
   <configuration>
      <verify-metadata>true</verify-metadata>
      <verify-signatures>false</verify-signatures>
      <trusted-artifacts>
         <trust file=".*-sources[.]jar" regex="true"/>
         <trust file=".*-javadoc[.]jar" regex="true"/>
         <trust group="gradle" name="gradle" file="gradle-.*-src[.]zip" regex="true"/>
      </trusted-artifacts>
   </configuration>
"""


def read(text):
    """{(group, name, version, file): (set of accepted SHA-256, origin)} of a metadata file."""
    pinned = {}
    for component in ElementTree.fromstring(text).iter(f"{{{NAMESPACE}}}component"):
        module = tuple(component.get(part) for part in ("group", "name", "version"))
        for artifact in component.iter(f"{{{NAMESPACE}}}artifact"):
            for checksum in artifact.iter(f"{{{NAMESPACE}}}sha256"):
                also = [other.get("value") for other in checksum.iter(f"{{{NAMESPACE}}}also-trust")]
                pinned[(*module, artifact.get("name"))] = ([checksum.get("value"), *also], checksum.get("origin") or "")
    return pinned


def write(pinned):
    """The metadata file for `pinned`, in a fixed order, so that a change shows as its own lines."""
    lines, module = [HEADER, "   <components>\n"], None
    for key in sorted(pinned):
        values, origin = pinned[key]
        if key[:3] != module:
            if module:
                lines.append("      </component>\n")
            module = key[:3]
            group, name, version = map(quoteattr, module)
            lines.append(f"      <component group={group} name={name} version={version}>\n")
        lines.append(f"         <artifact name={quoteattr(key[3])}>\n")
        opened = f"            <sha256 value={quoteattr(values[0])} origin={quoteattr(origin)}"
        if values[1:]:
            also = "".join(f"               <also-trust value={quoteattr(value)}/>\n" for value in values[1:])
            lines.append(f"{opened}>\n{also}            </sha256>\n")
        else:
            lines.append(f"{opened}/>\n")
        lines.append("         </artifact>\n")
    if module:
        lines.append("      </component>\n")
    return "".join([*lines, "   </components>\n", "</verification-metadata>\n"])


def served(base, path, elsewhere=(), opener=urllib.request.urlopen, sleep=time.sleep):
    """The SHA-256 of `path` as the repository at `base` serves it, or None when it has none: a 404,
    or a redirect to one of the hosts `elsewhere`. A refusal says how long to wait: the Portal takes
    about a hundred requests a minute."""
    for wait in (5, 15, 30, 60, 60, 60, 60, None):
        try:
            with opener(base + urllib.parse.quote(path), timeout=60) as response:
                if urllib.parse.urlsplit(response.url).hostname in elsewhere:
                    return None
                return hashlib.sha256(response.read()).hexdigest()
        except urllib.error.HTTPError as error:
            if error.code == 404:
                return None
            if wait is None or error.code < 429:
                raise
            asked = error.headers.get("Retry-After") or ""
            wait = min(int(asked) + 1, 120) if asked.isdigit() else wait
        except (OSError, http.client.HTTPException):
            if wait is None:
                raise
        sleep(wait)


def sources(key):
    """(Central's, the mirror's, the Portal's own) SHA-256 of a file, None where it has none."""
    group, name, version, file = key
    path = "/".join([group.replace(".", "/"), name, version, file])
    return served(CENTRAL, path), served(ci.CENTRAL_MIRROR, path), served(PORTAL, path, elsewhere=CENTRAL_HOSTS)


def judged(resolved, central, mirror, portal, portal_copies=False):
    """(the accepted SHA-256, their origin) for a file Gradle hashed as `resolved`; a ValueError says
    why it is not pinned."""
    if central != mirror:
        if mirror is None:
            raise ValueError("on Maven Central but not on its mirror yet, which CI asks: try again later")
        raise ValueError(f"Maven Central serves {central}, its mirror {mirror}")
    if central is None and portal is None:
        raise ValueError("no repository serves it")
    if central and portal and central != portal and not portal_copies:
        raise ValueError(f"Maven Central serves {central}, the Gradle Plugin Portal a copy of its own, {portal}: compare "
                         "the two, then run this again with --portal-copies")
    values = [value for value in dict.fromkeys([central, portal]) if value]
    unknown = sorted(set(resolved) - set(values))
    if unknown:
        raise ValueError(f"Gradle was served {', '.join(unknown)}, the repositories hold {', '.join(values)}")
    if central is None:
        return values, FROM_PORTAL
    return values, FROM_BOTH_AND_PORTAL if len(values) > 1 else FROM_BOTH


def pin(resolved, before, every=False, portal_copies=False, ask=None):
    """(what to pin, the refusals) for the files Gradle `resolved`, over what was pinned `before`."""
    pinned, refused, unknown = {}, [], []
    for key, (values, _) in resolved.items():
        if key in before and not set(values) <= set(before[key][0]):
            refused.append(f"{':'.join(key[:3])} {key[3]}: pinned as {', '.join(before[key][0])}, now served as "
                           f"{', '.join(values)}: a published file does not change")
        elif key in before and before[key][1] in COMPARED and not every:
            pinned[key] = before[key]
        else:
            unknown.append(key)
    if unknown:
        print(f"comparing {len(unknown)} files across the repositories, about {len(unknown) // 100 + 1} min", flush=True)
    pool = concurrent.futures.ThreadPoolExecutor(8)
    try:
        asked = {key: pool.submit(ask or sources, key) for key in unknown}
        for key in unknown:
            try:
                central, mirror, portal = asked[key].result()
                accepted = portal_copies or key in before and portal in before[key][0]
                pinned[key] = judged(resolved[key][0], central, mirror, portal, accepted)
            except (ValueError, OSError, http.client.HTTPException) as error:
                refused.append(f"{':'.join(key[:3])} {key[3]}: {error}")
    finally:
        # Interrupted, it ends now, not after every file still in the queue.
        pool.shutdown(wait=False, cancel_futures=True)
    return pinned, refused


def resolve():
    """What Gradle resolves for every configuration of every module, with the build's own plugins and
    the POMs behind the SBOM, as it was served.

    In a Gradle home of its own, empty: one in use remembers what it read in a POM or a BOM and does not
    open that file again, so Gradle would leave out files that a new machine needs."""
    with open(METADATA, "w", encoding="utf-8", newline="\n") as handle:
        handle.write(write({}))
    command = ["./gradlew", "-I", ci.DOWNLOAD_INIT, *(f":{module}:downloadDependencies" for module in ci.DOWNLOAD_SETS["all"]),
               "--write-verification-metadata", "sha256", "--no-daemon", "--console=plain"]
    home = tempfile.mkdtemp(prefix="pin-dependencies-")
    try:
        # A proxy, where the machine needs one.
        settings = os.path.join(ci.default_gradle_home(), "gradle.properties")
        if os.path.isfile(settings):
            shutil.copyfile(settings, os.path.join(home, "gradle.properties"))
        if subprocess.call(ci.runnable(command), cwd=ROOT, env={**os.environ, "GRADLE_USER_HOME": home}) != 0:
            raise RuntimeError("the build could not resolve its dependencies")
    finally:
        shutil.rmtree(home, ignore_errors=True)
    with open(METADATA, encoding="utf-8") as handle:
        return read(handle.read())


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--all", action="store_true", help="ask the repositories again for every file, pinned before or not")
    parser.add_argument("--portal-copies", action="store_true",
                        help="pin the Plugin Portal's own copy beside Central's where the bytes differ")
    args = parser.parse_args(argv)
    os.chdir(ROOT)
    old = None
    if os.path.exists(METADATA):
        with open(METADATA, encoding="utf-8", newline="") as handle:
            old = handle.read()
    before = read(old) if old else {}
    new = old
    try:
        resolved = resolve()
        pinned, refused = pin(resolved, before, args.all, args.portal_copies)
        for problem in refused:
            print(f"REFUSED: {problem}", file=sys.stderr)
        if not refused:
            new = write(pinned)
    except RuntimeError as error:
        refused = [str(error)]
        print(f"REFUSED: {error}", file=sys.stderr)
    finally:
        if new is None:
            os.remove(METADATA)
        else:
            with open(METADATA, "w", encoding="utf-8", newline="") as handle:
                handle.write(new)
    if refused:
        print("gradle/verification-metadata.xml is as it was", file=sys.stderr)
        return 1
    for key in sorted(pinned.keys() - before.keys()):
        print(f"added    {':'.join(key[:3])} {key[3]}  ({pinned[key][1]})")
    for key in sorted(before.keys() - pinned.keys()):
        print(f"removed  {':'.join(key[:3])} {key[3]}")
    print(f"{len(pinned)} files pinned in gradle/verification-metadata.xml")
    return 0


if __name__ == "__main__":
    sys.exit(main())
