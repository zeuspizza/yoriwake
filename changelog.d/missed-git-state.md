### Fixed

- Missed test, since 0.1.0: it reads a submodule checked out when recording and not now, or the reverse. Map: left
  alone; a clone without its submodules runs every test until it records again.
- Missed test, since 0.1.0: it reads an `--assume-unchanged` or `--skip-worktree` file whose edit git hides. Map: left
  alone.
