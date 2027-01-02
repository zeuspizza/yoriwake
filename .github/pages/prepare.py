"""Prepares the checkout for the docs site build, and checks the built site.

The site is the repository's own Markdown, rendered by GitHub Pages' Jekyll. Two things in that
Markdown do not survive Jekyll as they read on GitHub, so `prepare` fixes them on the runner's
checkout, never in a commit:

- Liquid. `${{ runner.os }}` in a GitHub Actions example is a Liquid tag to Jekyll and renders
  empty; a line holding one is wrapped in `{% raw %}`.
- Links to files the site does not publish (CONTRIBUTING.md, LICENSE, scripts, sources) would be
  404s on the site; they point at the file on GitHub instead. A link to a published Markdown file
  points at its page: Jekyll rewrites neither a raw HTML `href` nor a link whose text wraps a line.

A code block inside an HTML element such as `<details>` is refused: Jekyll reads it as HTML, so a
`<file>` in it opens a tag that swallows the rest of the page.

`check` fails when a built page links to a file the site does not have, when a URL in llms.txt is
neither a built page nor the GitHub address of a file the site leaves out, or when the site holds
anything outside what it publishes.

    python3 .github/pages/prepare.py prepare <checkout>
    python3 .github/pages/prepare.py check <checkout> <site>
"""

import html.parser
import os
import posixpath
import re
import sys
import urllib.parse

GITHUB = "https://github.com/zeuspizza/yoriwake/blob/main/"
SITE = "https://zeuspizza.github.io/yoriwake/"
BASEURL = "/yoriwake/"

# What the site publishes, besides the theme's assets; everything else stays on GitHub.
PUBLISHED_ROOT = {"index.html", "docs", "llms.txt", "assets", "404.html"}

MARKDOWN_LINK = re.compile(r"(\]\()([^)\s]+)")
HTML_HREF = re.compile(r"""(\bhref=["'])([^"']+)""")
FENCE = re.compile(r"^\s*(```|~~~)")
HTML_BLOCK = re.compile(r"<(/?)(blockquote|details|div|p|table)\b", re.I)


def published(path):
    return path in ("README.md", "llms.txt") or path.startswith("docs/")


def external(target):
    return target.startswith(("#", "/")) or ":" in target.split("/", 1)[0]


def rewrite(target, page):
    """The link to use on the site for `target`, written in the repository file `page`."""
    if external(target):
        return target
    path, hash_, fragment = target.partition("#")
    resolved = posixpath.normpath(posixpath.join(posixpath.dirname(page), path))
    if resolved.startswith("../"):
        return target
    if not published(resolved):
        return GITHUB + resolved + hash_ + fragment
    if path.endswith(".md"):
        if resolved == "README.md":
            path = posixpath.relpath("index.html", posixpath.dirname(page) or ".")
        else:
            path = path[: -len(".md")] + ".html"
        return path + hash_ + fragment
    return target


def prepare_text(text, page):
    out = []
    fenced = False
    inside = 0
    for number, line in enumerate(text.splitlines(keepends=True), 1):
        if not fenced:
            # Not what inline code quotes.
            for close, _ in HTML_BLOCK.findall(re.sub(r"`[^`]*`", "", line)):
                inside = max(0, inside + (-1 if close else 1))
        if FENCE.match(line):
            if inside and not fenced:
                raise ValueError(f"{page}:{number}: a code block inside an HTML element, which the site reads as HTML")
            fenced = not fenced
        elif not fenced:
            line = MARKDOWN_LINK.sub(lambda m: m.group(1) + rewrite(m.group(2), page), line)
            line = HTML_HREF.sub(lambda m: m.group(1) + rewrite(m.group(2), page), line)
        # Line by line, not the whole file: a page whose first line is not its heading loses its
        # title on the site.
        if "{{" in line or "{%" in line:
            if "endraw" in line:
                raise ValueError(f"{page}: holds 'endraw', which a raw block cannot wrap")
            body = line.rstrip("\r\n")
            line = "{% raw %}" + body + "{% endraw %}" + line[len(body):]
        out.append(line)
    text = "".join(out)
    return text


def markdown_pages(checkout):
    yield "README.md"
    for root, _, files in os.walk(os.path.join(checkout, "docs")):
        for name in sorted(files):
            if name.endswith(".md"):
                yield os.path.relpath(os.path.join(root, name), checkout).replace(os.sep, "/")


def prepare(checkout):
    for page in markdown_pages(checkout):
        file = os.path.join(checkout, page)
        with open(file, encoding="utf-8") as f:
            text = f.read()
        with open(file, "w", encoding="utf-8") as f:
            f.write(prepare_text(text, page))


class Page(html.parser.HTMLParser):
    def __init__(self):
        super().__init__()
        self.links = []
        self.ids = set()

    def handle_starttag(self, tag, attrs):
        for name, value in attrs:
            if name in ("href", "src") and value:
                self.links.append(value)
            elif name == "srcset" and value:
                self.links += [candidate.split()[0] for candidate in value.split(",") if candidate.strip()]
            elif name in ("id", "name") and value:
                self.ids.add(value)


def site_path(page, link):
    """The path below the base URL that `link`, on site page `page`, points at; None if elsewhere."""
    split = urllib.parse.urlsplit(link)
    if split.scheme or split.netloc:
        return None
    path = urllib.parse.unquote(split.path)
    if not path:
        return page
    if path.startswith("/"):
        # A root-relative path outside the base URL is kept as is, so it is reported missing.
        return path[len(BASEURL):] if path.startswith(BASEURL) else path
    resolved = posixpath.normpath(posixpath.join(posixpath.dirname(page), path))
    return "" if resolved == "." else resolved + ("/" if path.endswith("/") else "")


def served(url_path):
    return url_path + "index.html" if url_path == "" or url_path.endswith("/") else url_path


def check(checkout, site):
    problems = []
    for entry in sorted(os.listdir(site)):
        if entry not in PUBLISHED_ROOT:
            problems.append(f"{entry}: not something the site publishes")
    files = set()
    pages = {}
    for root, _, names in os.walk(site):
        for name in names:
            file = os.path.relpath(os.path.join(root, name), site).replace(os.sep, "/")
            files.add(file)
            if name.endswith(".md"):
                problems.append(f"{file}: a source file")
            elif name.endswith(".html"):
                pages[file] = Page()
                with open(os.path.join(root, name), encoding="utf-8") as f:
                    pages[file].feed(f.read())

    def missing(page, link):
        path = site_path(page, link)
        if path is None:
            return False
        target = served(path)
        fragment = urllib.parse.unquote(urllib.parse.urlsplit(link).fragment)
        if target not in files:
            return True
        return bool(fragment) and target in pages and fragment not in pages[target].ids

    for page, parsed in sorted(pages.items()):
        for link in parsed.links:
            if missing(page, link):
                problems.append(f"{page}: {link} is not in the site")
    with open(os.path.join(checkout, "llms.txt"), encoding="utf-8") as f:
        for url in re.findall(r"\]\((\S+?)\)", f.read()):
            if url.startswith(GITHUB):
                path = url[len(GITHUB):].partition("#")[0]
                if published(path) or not os.path.exists(os.path.join(checkout, path)):
                    problems.append(f"llms.txt: {url} is not a file that only the repository has")
            elif not url.startswith(SITE) or missing("", url[len(SITE):] or "./"):
                problems.append(f"llms.txt: {url} is not a page of the site")
    for problem in problems:
        print(problem)
    return len(problems)


def main(argv):
    if len(argv) == 2 and argv[0] == "prepare":
        prepare(argv[1])
        return 0
    if len(argv) == 3 and argv[0] == "check":
        return 1 if check(argv[1], argv[2]) else 0
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
