### Changed

- Gradle: another module's build-script edit is judged by its effect, like the tested module's; `narrowDependencies` narrows its bump again. Map: left alone.

### Fixed

- Gradle: a build edit runs every test when the test task depends on a task with actions but no outputs. Map: left alone.
