"""The tests `reportDeselected` adds to a build's JUnit XML: no reader here may take one for a test
that ran, so every one of them asks this module."""
import re

# The element's text goes with its message: a build's own `@Disabled("not selected: ...")` has none
# of it.
MESSAGE, TEXT = "not selected: ", "yoriwake left this test out"
ADDED = re.compile(f'    <skipped message="{MESSAGE}[A-Z_]+">{TEXT}')


def left_out(case):
    """Whether yoriwake added this `testcase` element for a test the run left out."""
    skipped = case.find("skipped")
    return skipped is not None and (skipped.get("message") or "").startswith(MESSAGE) \
        and (skipped.text or "").startswith(TEXT)


def count_left_out(path):
    """How many such tests the report at `path` holds, by the whole line yoriwake writes: a screen
    reads many large reports, and parses none."""
    try:
        with open(path, encoding="utf-8", errors="replace") as handle:
            return sum(ADDED.match(line) is not None for line in handle)
    except OSError:
        return 0
