### Fixed

- Recording a large suite with `isolatedCapture` no longer runs out of memory writing the map. Map: left alone.
- A recording that fails keeps the older map, marks the tests it saw fail there, and is named by the next run. Map: left alone.
