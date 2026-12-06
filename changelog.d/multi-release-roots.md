### Changed

- On Maven, a change under a multi-release overlay root (`src/main/java11`) selects its tests instead of running all. Map: left alone.
- A class in `META-INF/versions/<n>/` of your own output counts as the class it overlays, on Maven and Gradle. Map: repaired on the next build; a class with a `META-INF/versions` variant reads as changed and runs its tests once.
