"""Checks for prepare.py, which readies the repository's Markdown for the docs site and checks the
built site.

Cases return a count of failed checks rather than asserting, as in .github/test_ci.py; one `test_*`
entry point asserts.

    python3 .github/pages/test_prepare.py
"""

import contextlib
import io
import os
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import prepare  # noqa: E402

BLOB = "https://github.com/zeuspizza/yoriwake/blob/main/"


def expect(name, actual, expected):
    if actual == expected:
        return 0
    print(f"FAIL {name}:\n  expected {expected!r}\n  actual   {actual!r}")
    return 1


def case_a_liquid_span_survives_as_text():
    text = "# Title\n\n    key: yoriwake-${{ runner.os }}-{% if x %}\n"
    out = prepare.prepare_text(text, "docs/reference.md")
    failed = expect(
        "only the line is wrapped, so the heading stays the page's title",
        out,
        "# Title\n\n{% raw %}    key: yoriwake-${{ runner.os }}-{% if x %}{% endraw %}\n",
    )
    try:
        prepare.prepare_text("{{ x }} endraw\n", "README.md")
        failed += expect("a line raw cannot wrap is refused", "no error", "ValueError")
    except ValueError:
        pass
    return failed + expect(
        "a file without Liquid is left alone", prepare.prepare_text("plain\n", "README.md"), "plain\n"
    )


def case_a_link_to_an_unpublished_file_points_at_github():
    failed = expect(
        "Markdown link",
        prepare.prepare_text("See [it](CONTRIBUTING.md#coverage).\n", "README.md"),
        f"See [it]({BLOB}CONTRIBUTING.md#coverage).\n",
    )
    failed += expect(
        "from docs/",
        prepare.prepare_text("[s](../scripts/measure-toll.sh)\n", "docs/reference.md"),
        f"[s]({BLOB}scripts/measure-toll.sh)\n",
    )
    return failed + expect(
        "raw href",
        prepare.prepare_text('<a href="LICENSE"><img src="x.svg"></a>\n', "README.md"),
        f'<a href="{BLOB}LICENSE"><img src="x.svg"></a>\n',
    )


def case_a_link_to_a_published_page_points_at_its_html():
    failed = expect(
        "raw href",
        prepare.prepare_text('<a href="docs/reference.md#supported-matrix">', "README.md"),
        '<a href="docs/reference.html#supported-matrix">',
    )
    failed += expect(
        "link text wrapping a line",
        prepare.prepare_text("[what it cannot\nshow](docs/benchmarks.md).\n", "README.md"),
        "[what it cannot\nshow](docs/benchmarks.html).\n",
    )
    return failed + expect(
        "the README from docs/",
        prepare.prepare_text("[README](../README.md)\n", "docs/reference.md"),
        "[README](../index.html)\n",
    )


def case_external_links_anchors_and_code_are_left_alone():
    text = (
        "[a](https://example.com/x.md) [b](#ci) [c](mailto:x@example.com) [d](docs/images/logo.svg)\n"
        "[f](../outside.md)\n"
        "```markdown\n[e](CONTRIBUTING.md)\n```\n"
    )
    return expect("unchanged", prepare.prepare_text(text, "README.md"), text)


def case_a_code_block_inside_an_html_element_is_refused():
    block = "```sh\ngit commit <file>\n```\n"
    failed = expect("after one that is closed", prepare.prepare_text(f"<p>\n</p>\n\n`<details>`\n\n{block}", "a.md")[-len(block):], block)
    try:
        prepare.prepare_text(f"<details><summary>s</summary>\n\n{block}\n</details>\n", "a.md")
        return failed + expect("inside", "no error", "ValueError")
    except ValueError as refused:
        return failed + expect("inside", str(refused).split(" a code")[0], "a.md:3:")


def case_every_page_of_this_repository_can_be_prepared():
    checkout = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..")
    refused = []
    for page in prepare.markdown_pages(checkout):
        with open(os.path.join(checkout, page), encoding="utf-8") as f:
            try:
                prepare.prepare_text(f.read(), page)
            except ValueError as problem:
                refused.append(str(problem))
    return expect("pages the site cannot show", refused, [])


def write(root, path, text):
    os.makedirs(os.path.dirname(os.path.join(root, path)), exist_ok=True)
    with open(os.path.join(root, path), "w", encoding="utf-8") as f:
        f.write(text)


def problems(files, llms):
    with tempfile.TemporaryDirectory() as checkout:
        site = os.path.join(checkout, "_site")
        for path, text in files.items():
            write(site, path, text)
        write(checkout, "llms.txt", llms)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            prepare.check(checkout, site)
        return sorted(out.getvalue().splitlines())


SITE = {
    "index.html": '<h1 id="top">y</h1><a href="docs/reference.html#ci">r</a><a href="/yoriwake/docs/reference.html">r</a>'
    '<a href="https://example.com/">e</a><a href="#top">t</a>',
    "docs/reference.html": '<h2 id="ci">CI</h2><a href="../index.html">home</a>',
}
LLMS = "- [Reference](https://zeuspizza.github.io/yoriwake/docs/reference.html): r\n"


def case_a_complete_site_passes_the_check():
    return expect("no problems", problems(SITE, LLMS), [])


def case_the_check_reports_what_the_site_lacks():
    broken = dict(SITE)
    broken["index.html"] += '<a href="docs/reference.html#gone">g</a><a href="/other/">o</a><img src="x.svg">'
    broken["index.html"] += '<source srcset="docs/dark.svg 1x, docs/dark2.svg 2x">'
    broken["CHANGELOG.html"] = ""
    broken["docs/contract.md"] = ""
    llms = LLMS + "- [Gone](https://zeuspizza.github.io/yoriwake/docs/gone.html): g\n"
    return expect(
        "problems",
        problems(broken, llms),
        sorted([
            "CHANGELOG.html: not something the site publishes",
            "docs/contract.md: a source file",
            "index.html: docs/reference.html#gone is not in the site",
            "index.html: /other/ is not in the site",
            "index.html: x.svg is not in the site",
            "index.html: docs/dark.svg is not in the site",
            "index.html: docs/dark2.svg is not in the site",
            "llms.txt: https://zeuspizza.github.io/yoriwake/docs/gone.html is not a page of the site",
        ]),
    )


def case_llms_txt_may_name_a_file_on_github_that_the_site_leaves_out():
    kept = LLMS + f"- [Notes]({prepare.GITHUB}notes/README.md): n\n"
    gone = f"{prepare.GITHUB}notes/GONE.md"
    page = f"{prepare.GITHUB}docs/reference.md"
    with tempfile.TemporaryDirectory() as checkout:
        site = os.path.join(checkout, "_site")
        for path, text in SITE.items():
            write(site, path, text)
        write(checkout, "notes/README.md", "")
        write(checkout, "docs/reference.md", "")
        write(checkout, "llms.txt", kept + f"[g]({gone}) [p]({page})\n")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            prepare.check(checkout, site)
    return expect(
        "links to GitHub",
        out.getvalue().splitlines(),
        [f"llms.txt: {url} is not a file that only the repository has" for url in (gone, page)],
    )


CASES = (
    case_a_liquid_span_survives_as_text,
    case_a_link_to_an_unpublished_file_points_at_github,
    case_a_link_to_a_published_page_points_at_its_html,
    case_external_links_anchors_and_code_are_left_alone,
    case_a_code_block_inside_an_html_element_is_refused,
    case_every_page_of_this_repository_can_be_prepared,
    case_a_complete_site_passes_the_check,
    case_the_check_reports_what_the_site_lacks,
    case_llms_txt_may_name_a_file_on_github_that_the_site_leaves_out,
)


def failures():
    return sum(case() for case in CASES)


def test_prepare():
    assert failures() == 0


if __name__ == "__main__":
    failed = failures()
    print(f"{len(CASES)} cases, {failed} failed checks")
    sys.exit(1 if failed else 0)
