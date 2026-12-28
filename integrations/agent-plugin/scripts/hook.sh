#!/bin/sh
# Called as a session starts (session-start) and as the agent stops (stop), with the hook's JSON on
# standard input. Does nothing unless the user switched requireDoneCheck on. Always exits 0 and prints
# one JSON object or nothing, so that nothing which goes wrong here holds the agent.
[ "$CLAUDE_PLUGIN_OPTION_REQUIREDONECHECK" = true ] || exit 0
[ -n "$CLAUDE_PLUGIN_DATA" ] && [ -n "$CLAUDE_PROJECT_DIR" ] || exit 0

# Which repository a file is in is asked of its directory, whoever started the agent.
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE

say() {
  printf '{"systemMessage":"yoriwake: %s"}\n' "$1"
  exit 0
}

# The build at or above the session's directory, no higher than the top of its repository.
dir=$CLAUDE_PROJECT_DIR
while :; do
  for jars in "$dir/.gradle/yoriwake-mcp" "$dir/.yoriwake/yoriwake-mcp"; do
    [ -f "$jars/yoriwake-mcp.jar" ] && break 2
  done
  # It keeps its maps there, so the build has the plugin and only the jar is missing.
  if [ -d "$dir/.gradle/yoriwake" ] || [ -d "$dir/.yoriwake/yoriwake" ]; then
    [ "$1" = session-start ] || exit 0
    say "requireDoneCheck is on, but its jar is not set up here: run ./gradlew yoriwakeMcpSetup or mvn yoriwake:mcp-setup"
  fi
  [ -e "$dir/.git" ] && exit 0
  parent=$(dirname "$dir")
  [ "$parent" = "$dir" ] && exit 0
  dir=$parent
done

# The build writes the jar, and git does not know it. One that came with the repository is anybody's
# program, so it runs only where git says for certain that it is no file of the repository: exit 1, which is
# neither yes nor a failure. The repository is the nearest above the jar itself, so a submodule or a link on
# the way there hides nothing, and the letter case does not count, as some file systems open it in any. A
# directory with a HEAD on the way could pass for a repository, with an index that says what its author likes.
untracked() {
  [ ! -L "$jars/yoriwake-mcp.jar" ] || return 1
  real=$(cd -P "$jars" 2>/dev/null && pwd -P) || return 1
  top=$real
  while [ ! -e "$top/.git" ]; do
    [ ! -e "$top/HEAD" ] && [ "$top" != / ] || return 1
    top=$(dirname "$top")
  done
  git -C "$top" ls-files --error-unmatch ":(icase,literal)${real#"$top"/}/yoriwake-mcp.jar" >/dev/null 2>&1
  [ $? -eq 1 ]
}
if ! untracked; then
  [ "$1" = session-start ] || exit 0
  say "requireDoneCheck does nothing here: only a jar that the build wrote into a git checkout is run, and git does not say that of this one"
fi

if out=$(java -jar "$jars/yoriwake-mcp.jar" hook "$1" --jar "$jars/yoriwake-mcp.jar" --project "$CLAUDE_PROJECT_DIR" --data "$CLAUDE_PLUGIN_DATA" 2>/dev/null); then
  # On Windows Java ends its line with a carriage return, which the shell leaves on.
  out=${out%"$(printf '\r')"}
  case $out in
    '{'*'}') printf '%s\n' "$out" ;;
  esac
  exit 0
fi
[ "$1" = stop ] || exit 0
say "cannot tell whether a done check ran on the last edit: java did not start, or the jar is older than the plugin (run yoriwakeMcpSetup or yoriwake:mcp-setup again)"
