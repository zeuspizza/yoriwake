# Changelog fragments

A pull request with a user-visible change adds one file here, named for the change (`<branch name>.md`), instead of a line
in [CHANGELOG.md](../CHANGELOG.md), so two open at once never edit the same lines. It holds the
lines it would have added under `## [Unreleased]`: a `### Added`, `Changed`, `Deprecated`,
`Removed`, `Fixed` or `Security` heading, then `- ` entries, each saying what it does to an
existing map:

```markdown
### Fixed

- A recording build hashes ignored files once. Map: left alone.
```

CI checks each fragment a pull request adds or edits, and refuses a line it adds under
`## [Unreleased]` in CHANGELOG.md itself. At release, `python3 .github/ci.py
changelog-join` appends them under `## [Unreleased]` and deletes them ([RELEASING.md](../RELEASING.md),
step 7).
