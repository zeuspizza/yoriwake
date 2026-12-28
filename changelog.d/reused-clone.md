### Fixed

- git state an earlier build left in a clone (replace refs, `core.fsmonitor`) hides no change. Map: left alone.
- A sparse checkout runs every test with a full checkout's map until it records its own. Map: left alone.
