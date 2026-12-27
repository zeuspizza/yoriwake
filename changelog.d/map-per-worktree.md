### Added

- `yoriwakeFetchMaps` (`yoriwake:fetch-map`) copies another git worktree's map into a new one. Map: left alone; one from before is not copied.

### Changed

- A linked git worktree with a `--project-cache-dir` outside it keeps its own maps there. Map: recorded anew in such a worktree.
