### Fixed

- Maven: a done check without a map said yes over a change committed in a module whose profile is off; now a no. Map: left alone.
- Gradle: a done check said yes over an edit made just before, seen on a busy Mac; its builds no longer rely on file watching, the likely cause. Map: left alone.
