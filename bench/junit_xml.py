"""The tests `reportDeselected` adds to a build's JUnit XML: no reader here may take one for a test
that ran, so every one of them asks this module."""

NOT_SELECTED = "not selected: "


def left_out(case):
    """Whether yoriwake added this `testcase` element for a test the run left out."""
    skipped = case.find("skipped")
    return skipped is not None and (skipped.get("message") or "").startswith(NOT_SELECTED)


def count_left_out(path):
    """How many such tests the report at `path` holds. What a test printed cannot pass for one: a
    report keeps it in CDATA, and the tag counted here is matched at the start of its own line, after
    the indentation yoriwake writes."""
    try:
        with open(path, encoding="utf-8", errors="replace") as handle:
            return sum(line.startswith(f'    <skipped message="{NOT_SELECTED}') for line in handle)
    except OSError:
        return 0
