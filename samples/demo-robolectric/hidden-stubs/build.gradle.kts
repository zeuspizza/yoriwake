// A framework type the SDK's android.jar hides. Test code compiles against it, and at run time only
// Robolectric's sandbox has it (from android-all): outside the sandbox, where the JUnit Platform
// discovers tests, it does not exist.
plugins { `java-library` }
java { toolchain { languageVersion = JavaLanguageVersion.of(17) } }
