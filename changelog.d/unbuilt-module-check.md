### Fixed

- Maven: a done check without a map said yes over a change committed in a module whose profile is off; now a no. Map: left alone.
- Gradle: a done check said yes over an edit made just before, which Gradle's file watching had not reported yet; its builds no longer rely on it. Map: left alone.
