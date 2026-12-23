# demo-maven-junit4

`demo-maven`'s `lib` and `app` on plain JUnit 4, which Surefire runs on its `surefire-junit4`
provider, with `narrowPlainRunners` on: a selecting run leaves out whole test classes. `TaxTest`
has a runner of its own, so it always runs.

```bash
mvn verify
```
