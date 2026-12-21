### Fixed

- `pathIgnore` keeps a changed submodule that is or holds a build file, a module or a source directory,
  so each bump of one holding any build file runs every test; an ignored one's readers run after each change
  to it. Map: left alone.
