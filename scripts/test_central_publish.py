"""
Unit tests for `central_publish.py`, which decides whether a re-run of the Maven Central upload waits
for the deployment already under way.

THE FAILURE THIS EXISTS TO PREVENT is a second upload of a version Central is still validating or
publishing: Central refuses it, and the release job ends red over a release that went out.

Run: `python scripts/test_central_publish.py`
"""

import contextlib
import http.client
import io
import json
import os
import sys
import tempfile
import threading
import unittest.mock
from http.server import BaseHTTPRequestHandler, HTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import central_publish as cp  # noqa: E402

DEPLOYMENT = "0cafc413-ee4f-4c39-9590-7ee5ddcfe8d9"


def answer(state, **more):
    """A status answer as Central's Publisher API documents it."""
    return 200, json.dumps({"deploymentId": DEPLOYMENT, "deploymentName": "yoriwake-maven-plugin-0.4.0",
                            "deploymentState": state,
                            "purls": ["pkg:maven/io.github.zeuspizza/yoriwake-maven-plugin@0.4.0"], **more})


REFUSED = answer("FAILED", errors={"common": ["Component with package url already exists"]})
NOT_FOUND = (404, "")


def fail(message):
    print(f"  FAIL: {message}")
    return 1


def run(command, answers, kept=DEPLOYMENT, started=None):
    """`(exit status, output, what the step hands on, URLs asked, pauses)` of a command over Central's
    `answers` in turn, the last repeated."""
    asked, pauses, left = [], [], list(answers)

    def ask(url, token):
        asked.append(url)
        given = left.pop(0) if len(left) > 1 else left[0]
        if isinstance(given, Exception):
            raise given
        return given

    with tempfile.TemporaryDirectory() as root:
        path, output = os.path.join(root, "id"), os.path.join(root, "output")
        if kept is not None:
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(kept + "\n")
        if started is not None:
            with open(os.path.join(root, "started"), "w", encoding="utf-8") as handle:
                handle.write(f"upload started after {started}\n")
        printed = io.StringIO()
        with contextlib.redirect_stdout(printed), contextlib.redirect_stderr(printed), unittest.mock.patch.dict(os.environ, {
                "CENTRAL_USERNAME": "user", "CENTRAL_PASSWORD": "word", "GITHUB_OUTPUT": output}):
            try:
                code = cp.main([command, path], ask, pauses.append)
            except SystemExit as error:
                print(error)
                code = 1
        handed = open(output, encoding="utf-8").read() if os.path.exists(output) else ""
    return code, printed.getvalue(), handed, asked, pauses


def case_a_deployment_under_way_or_published_is_not_uploaded_again():
    problems = 0
    for state in ("PENDING", "VALIDATING", "VALIDATED", "PUBLISHING", "PUBLISHED", "A_STATE_OF_LATER"):
        code, printed, handed, asked, _ = run("lookup", [answer(state)])
        if code or handed != "in-flight=true\n" or state not in printed or asked != [cp.STATUS + DEPLOYMENT]:
            problems += fail(f"{state}: exit {code}, handed on {handed!r}, asked {asked}, said {printed!r}")
    return problems


def case_a_refused_or_dropped_deployment_or_none_is_uploaded():
    problems = 0
    for what, answers in (("refused", [REFUSED]), ("dropped", [NOT_FOUND])):
        code, printed, handed, _, _ = run("lookup", answers)
        if code or handed != "in-flight=false\n" or DEPLOYMENT not in printed:
            problems += fail(f"a {what} deployment: exit {code}, handed on {handed!r}, said {printed!r}")
    # Once is not enough: a fault in front of Central answers so too.
    for answers, wanted in (([NOT_FOUND, answer("PUBLISHING")], (0, "in-flight=true\n")),
                            ([NOT_FOUND, (503, ""), NOT_FOUND], (1, ""))):
        code, printed, handed, _, _ = run("lookup", answers)
        if (code, handed) != wanted:
            problems += fail(f"{answers}: exit {code}, handed on {handed!r}, said {printed!r}")
    code, _, handed, asked, _ = run("lookup", [answer("PUBLISHING")], kept=None)
    if code or handed != "in-flight=false\n" or asked:
        problems += fail(f"no recorded deployment: exit {code}, handed on {handed!r}, asked {asked}")
    return problems


def case_an_unanswered_lookup_uploads_nothing():
    """Also a redirect, which is not followed, a refused token, and an answer that is no status."""
    problems = 0
    for unread in (OSError("reset"), http.client.IncompleteRead(b""), (500, "{}"), (401, ""), (302, ""), (200, "<html>"), (200, "[]"),
                   (200, '{"deploymentState": null}')):
        code, printed, handed, asked, pauses = run("lookup", [unread])
        if not code or handed or DEPLOYMENT not in printed or len(asked) != 3 or len(pauses) != 2:
            problems += fail(f"{unread}: exit {code}, handed on {handed!r}, asked {len(asked)} times, said {printed!r}")
    code, _, handed, asked, _ = run("lookup", [(503, ""), answer("PUBLISHING")])
    if code or handed != "in-flight=true\n" or len(asked) != 2:
        problems += fail(f"a read answered at the second try: exit {code}, handed on {handed!r}")
    code, printed, handed, asked, _ = run("lookup", [answer("PUBLISHING")], kept="x&id=" + DEPLOYMENT)
    if not code or handed or asked:
        problems += fail(f"a file that holds no id: exit {code}, handed on {handed!r}, asked {asked}")
    # An upload whose answer was never kept: a deployment may be under way, and its id is unknown.
    # The id may also have been lost as it replaced a refused one, or the refused one may still stand there.
    for command in ("lookup", "wait"):
        for kept, started in ((None, "none"), (DEPLOYMENT, DEPLOYMENT), (None, DEPLOYMENT)):
            code, printed, handed, asked, _ = run(command, [answer("PUBLISHING")], kept=kept, started=started)
            if not code or handed or asked or "Portal" not in printed:
                problems += fail(f"{command} after an upload cut off, {kept} kept: exit {code}, handed on {handed!r}, said {printed!r}")
    for started in ("none", DEPLOYMENT.replace("0", "1")):
        code, _, handed, _, _ = run("lookup", [answer("PUBLISHING")], started=started)
        if code or handed != "in-flight=true\n":
            problems += fail(f"an id kept since the mark: exit {code}, handed on {handed!r}")
    return problems


def case_the_mark_names_the_id_the_upload_replaces():
    problems = 0
    for kept, wanted in ((None, "upload started after none\n"), (DEPLOYMENT, f"upload started after {DEPLOYMENT}\n")):
        with tempfile.TemporaryDirectory() as root:
            path = os.path.join(root, "central-deployment", "id")
            if kept:
                os.makedirs(os.path.dirname(path))
                with open(path, "w", encoding="utf-8") as handle:
                    handle.write(kept + "\n")
            code = cp.main(["mark", path])
            with open(os.path.join(root, "central-deployment", "started"), encoding="utf-8") as handle:
                said = handle.read()
        if code or said != wanted:
            problems += fail(f"{kept} kept: exit {code}, the mark says {said!r}")
    return problems


def case_the_wait_ends_with_central_s_verdict_or_after_an_hour():
    problems = 0
    code, _, _, asked, pauses = run("wait", [answer("PUBLISHING"), OSError("reset"), answer("PUBLISHING"),
                                             answer("PUBLISHED")])
    if code or len(asked) != 4 or pauses != [30] * 3:
        problems += fail(f"published at the fourth read: exit {code}, {len(asked)} reads, pauses {pauses}")
    code, printed, _, asked, _ = run("wait", [answer("VALIDATING"), REFUSED])
    if not code or len(asked) != 2 or "already exists" not in printed:
        problems += fail(f"refused: exit {code}, {len(asked)} reads, said {printed!r}")
    # A deployment just uploaded may not be found yet; only the lookup takes that for an answer.
    code, printed, _, asked, _ = run("wait", [NOT_FOUND, answer("PUBLISHED")])
    if code or len(asked) != 2:
        problems += fail(f"not found, then published: exit {code}, {len(asked)} reads")
    code, printed, _, asked, _ = run("wait", [answer("PUBLISHING")])
    if not code or len(asked) != 120 or "within an hour" not in printed:
        problems += fail(f"never published: exit {code}, {len(asked)} reads, said {printed[-200:]!r}")
    code, _, _, asked, _ = run("wait", [answer("PUBLISHED")], kept=None)
    if not code or asked:
        problems += fail(f"a wait on no deployment: exit {code}, asked {asked}")
    return problems


def case_the_token_is_sent_as_a_header_that_follows_no_redirect():
    problems = 0
    seen = []

    class Central(BaseHTTPRequestHandler):
        def do_POST(self):
            seen.append((self.path, self.headers.get("Authorization")))
            if self.path.startswith("/moved"):
                self.send_response(302)
                self.send_header("Location", "/elsewhere")
            else:
                self.send_response(404 if self.path.startswith("/none") else 200)
            self.send_header("Content-Length", "2")
            self.end_headers()
            self.wfile.write(b"{}")

        do_GET = do_POST

        def log_message(self, *_):
            pass

    server = HTTPServer(("127.0.0.1", 0), Central)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_port}"
    got = [cp.post(base + path, "dXNlcg==") for path in ("/status", "/moved", "/none")]
    server.shutdown()
    server.server_close()
    if got != [(200, "{}"), (302, "{}"), (404, "{}")]:
        problems += fail(f"the answers read as {got}")
    if seen != [(path, "Bearer dXNlcg==") for path in ("/status", "/moved", "/none")]:
        problems += fail(f"Central was asked {seen}")
    if not cp.STATUS.startswith("https://central.sonatype.com/"):
        problems += fail(f"the token goes to {cp.STATUS}")
    return problems


def case_the_credentials_are_never_printed():
    problems = 0
    token = "dXNlcjp3b3Jk"  # base64 of user:word, what main() derives from the environment
    echoing = (200, json.dumps({"deploymentState": f"FAILED {token}", "errors": f"Bearer {token} user word"}))
    refused = (200, json.dumps({"deploymentState": "FAILED", "errors": f"Bearer {token} user word"}))
    for command, answers in (("lookup", [echoing]), ("wait", [echoing]),
                             ("lookup", [refused]), ("wait", [refused]),
                             ("lookup", [(401, f"Bearer {token}")] * 3),
                             ("lookup", [OSError(f"Authorization: Bearer {token} word")] * 3),
                             ("wait", [OSError(f"Authorization: Bearer {token} word")] * 120)):
        _, printed, handed, _, _ = run(command, answers)
        # Which one, and never the text: a failure must not print what it found.
        found = {"the token": token in printed + handed, "the password": "word" in printed + handed,
                 "the user name": "user" in printed + handed, "an add-mask line": "add-mask" in printed + handed}
        for name in [name for name, there in found.items() if there]:
            problems += fail(f"{command} printed {name}")
    _, printed, _, _, _ = run("lookup", [OSError("TimeoutError")] * 3)
    if "TimeoutError" not in printed:
        problems += fail("the fault's kind is not printed")
    if cp.scrub(f"{token} user word", token) != "*** *** ***":
        problems += fail("scrub leaves a credential")
    # The request's own fault names no header.
    with unittest.mock.patch("urllib.request.OpenerDirector.open", side_effect=OSError("Bearer dXNlcjp3b3Jk")):
        try:
            cp.post("https://central.sonatype.com/x", token)
        except OSError as error:
            if token in str(error) or error.__cause__ is not None or error.__context__ is not None and not error.__suppress_context__:
                problems += fail(f"a fault of type {type(error).__name__} carries the header")
    return problems


CASES = (
    case_a_deployment_under_way_or_published_is_not_uploaded_again,
    case_a_refused_or_dropped_deployment_or_none_is_uploaded,
    case_an_unanswered_lookup_uploads_nothing,
    case_the_mark_names_the_id_the_upload_replaces,
    case_the_wait_ends_with_central_s_verdict_or_after_an_hour,
    case_the_token_is_sent_as_a_header_that_follows_no_redirect,
    case_the_credentials_are_never_printed,
)


def main():
    problems = 0
    for case in CASES:
        print(case.__name__)
        problems += case()
    print(f"\n{problems} failed check(s)" if problems else f"\n{len(CASES)} cases, all green")
    return 1 if problems else 0


def test_central_publish():
    assert main() == 0


if __name__ == "__main__":
    sys.exit(main())
