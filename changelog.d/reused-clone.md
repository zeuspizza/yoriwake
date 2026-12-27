### Fixed

- git state an earlier build left in a clone (replace refs, `core.fsmonitor`) hides no change. Map: left alone.
- Gradle: a build configured on demand is declined, and fails no more on Gradle 9. Map: left alone.
- Gradle 9: `mustRunAfter` on another module's task runs no unrelated tests any more. Map: left alone.
