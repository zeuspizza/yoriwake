### Fixed

- git state an earlier build left in a clone (replace refs, `core.fsmonitor`) hides no change. A sparse checkout runs every test
  with a full checkout's map until it records its own. Map: left alone.
- Gradle: a build configured on demand is declined: it no longer fails on Gradle 9, and on 8.14 it runs every test where it
  narrowed with a map recorded without it. Map: left alone.
- Gradle 9: `mustRunAfter` on another module's task runs no unrelated tests any more. Map: left alone.
