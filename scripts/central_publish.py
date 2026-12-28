"""
Reads what Maven Central says of a deployment, so that a re-run of a release's upload waits for the
one already under way instead of uploading the same version again.

    python3 scripts/central_publish.py lookup <id file>   # writes in-flight=true|false to $GITHUB_OUTPUT
    python3 scripts/central_publish.py wait <id file>     # until Central published it, or refused it
    python3 scripts/central_publish.py mark <id file>     # says beside it that an upload starts

Central finds a deployment by its id alone, never by its version, so the upload keeps the id in a file.
The first two read CENTRAL_USERNAME and CENTRAL_PASSWORD, a user token of the Central Portal.
"""

import base64
import http.client
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request

STATUS = "https://central.sonatype.com/api/v1/publisher/status?id="
ID = re.compile(r"[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
ARTIFACT = "central-deployment"
# Beside the id, and an artifact of its own: replacing one deletes it first, so a fault while the id is
# kept must not take with it that an upload started. It names the id the upload is to replace, which a
# lost answer leaves standing.
MARK, STARTED, NONE = "started", "upload started after ", "none"

WAIT, DONE, FAILED, UNKNOWN = "wait", "done", "failed", "unknown"
LOOKUP_READS, LOOKUP_PAUSE = 3, 10
WAIT_READS, WAIT_PAUSE = 120, 30


class Unreadable(Exception):
    """Central gave no answer that says how the deployment stands."""


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    """The token goes to Central's own address and nowhere it might point to."""

    def redirect_request(self, *_):
        return None


def scrub(text, token):
    """`text` with the token, and the user name and password it holds, replaced by `***`: Central's words
    and a fault's are printed, and the log is the one place they must not give the credentials away."""
    try:
        user, _, password = base64.b64decode(token).decode().partition(":")
    except ValueError:
        user = password = ""
    for secret in sorted({token, user, password} - {""}, key=len, reverse=True):
        text = str(text).replace(secret, "***")
    return str(text)


def post(url, token):
    """`(HTTP status, body)` of Central's answer; raises, naming no more than the kind of fault, where
    there is none: the request's own words carry the Authorization header."""
    request = urllib.request.Request(url, data=b"", method="POST",
                                     headers={"Authorization": f"Bearer {token}"})
    try:
        with urllib.request.build_opener(_NoRedirect).open(request, timeout=60) as response:
            return response.status, response.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode("utf-8", "replace")
    except (OSError, http.client.HTTPException) as error:
        raise OSError(type(error).__name__) from None


def decide(status, body):
    """What one answer says: published, refused, no such deployment, or still under way, which a state
    this script does not know is too, so that one Central adds never causes a second upload."""
    if status == 404:
        return UNKNOWN, "NOT FOUND"  # a missing deployment, or a fault in front of Central: read again
    if status != 200:
        raise Unreadable(f"HTTP {status}")
    try:
        state = json.loads(body)["deploymentState"]
    except (ValueError, KeyError, TypeError):
        raise Unreadable("an answer without a deploymentState") from None
    if not isinstance(state, str):
        raise Unreadable("an answer without a deploymentState")
    return {"PUBLISHED": DONE, "FAILED": FAILED}.get(state, WAIT), state


def read(deployment, token, ask=post):
    """`(verdict, state, body)` of one status read."""
    try:
        status, body = ask(STATUS + deployment, token)
    except (OSError, http.client.HTTPException) as error:
        raise Unreadable(f"no answer ({scrub(str(error) or type(error).__name__, token)})") from None
    return (*decide(status, body), body)


def content(path):
    try:
        with open(path, encoding="utf-8") as handle:
            return handle.read().strip()
    except FileNotFoundError:
        return None


def mark(path):
    """Says beside the id file that an upload starts, and which id it still holds."""
    os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
    with open(os.path.join(os.path.dirname(path), MARK), "w", encoding="utf-8") as handle:
        handle.write(f"{STARTED}{content(path) or NONE}\n")
    return 0


def kept_id(path):
    """The id the last upload kept, or None where none started."""
    text, started = content(path), content(os.path.join(os.path.dirname(path), MARK))
    if started is not None and (text is None or started == STARTED + text):
        raise SystemExit(f"an earlier attempt's upload ended before Central's answer was kept, so a deployment "
                         f"may be under way: nothing is uploaded. Look at the Portal's deployments. Once none of "
                         f"this version is there, or it was dropped, delete this run's {ARTIFACT} and {ARTIFACT}-{MARK} artifacts and re-run")
    if text is None:
        return None
    if not ID.fullmatch(text):
        raise SystemExit(f"{path} holds no deployment id: {text[:80]!r}")
    return text


def lookup(path, token, ask=post, sleep=time.sleep):
    """Whether the deployment an earlier attempt uploaded still counts: `(exit status, in flight)`."""
    deployment = kept_id(path)
    if deployment is None:
        print("no deployment recorded by an earlier attempt: uploading")
        return 0, False
    missing = 0
    for attempt in range(LOOKUP_READS):
        if attempt:
            sleep(LOOKUP_PAUSE)
        try:
            verdict, state, body = read(deployment, token, ask)
        except Unreadable as reason:
            print(f"deployment {deployment}: {reason}")
            continue
        print(f"deployment {deployment}: {scrub(state, token)}")
        if verdict == UNKNOWN:
            missing += 1
            continue
        if verdict == FAILED:
            print(scrub(body, token))
            print("uploading again")
        return 0, verdict != FAILED
    if missing == LOOKUP_READS:
        print("uploading again")
        return 0, False
    print(f"Central does not say how deployment {deployment} stands, so nothing is uploaded: re-run once it "
          f"answers. If the Portal no longer lists it, delete this run's {ARTIFACT} and {ARTIFACT}-{MARK} artifacts first.")
    return 1, None


def wait(path, token, ask=post, sleep=time.sleep):
    """0 once Central published the deployment, 1 once it refused it or after an hour."""
    deployment = kept_id(path)
    if deployment is None:
        print(f"no deployment id in {path}")
        return 1
    print(f"deployment {deployment}")
    for attempt in range(WAIT_READS):
        if attempt:
            sleep(WAIT_PAUSE)
        try:
            verdict, state, body = read(deployment, token, ask)
        except Unreadable as reason:
            print(f"unreadable, reading again: {reason}")
            continue
        print(scrub(state, token))
        if verdict == DONE:
            return 0
        if verdict == FAILED:
            print(scrub(body, token))
            return 1
    print(f"Central did not publish deployment {deployment} within an hour")
    return 1


def main(argv, ask=post, sleep=time.sleep):
    if len(argv) != 2 or argv[0] not in ("lookup", "wait", "mark"):
        print(__doc__)
        return 2
    if argv[0] == "mark":
        return mark(argv[1])
    user, password = os.environ.get("CENTRAL_USERNAME"), os.environ.get("CENTRAL_PASSWORD")
    if not user or not password:
        print("the release environment has no CENTRAL_USERNAME and CENTRAL_PASSWORD")
        return 1
    token = base64.b64encode(f"{user}:{password}".encode()).decode()
    if argv[0] == "wait":
        return wait(argv[1], token, ask, sleep)
    code, in_flight = lookup(argv[1], token, ask, sleep)
    if in_flight is not None:
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as handle:
            handle.write(f"in-flight={str(in_flight).lower()}\n")
    return code


if __name__ == "__main__":
    # A runner shows each state as it is read, not all of them at the end.
    sys.stdout.reconfigure(line_buffering=True)
    sys.exit(main(sys.argv[1:]))
