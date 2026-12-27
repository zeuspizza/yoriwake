# yoriwake for coding agents

The agent asks which tests an edit needs, runs those, and checks before it says that the work is done.
What the tools answer is in [`llms.txt`](../llms.txt).

First, once per checkout, let the build put the server where the agent finds it:

```bash
./gradlew yoriwakeMcpSetup      # or: mvn yoriwake:mcp-setup
```

It prints the entry for a `.mcp.json` at the build's root. On Maven, write `.yoriwake/` where this page and the
recipes say `.gradle/`.

## Claude Code

Add the printed entry to `.mcp.json`, then install the plugin:

```text
/plugin marketplace add zeuspizza/yoriwake
/plugin install yoriwake@yoriwake
```

It adds a skill, `/yoriwake:tests`, with the [rules](recipes/rules.md). It starts no server and no build of
its own.

### Requiring the done check

Switch on `requireDoneCheck` in the plugin's settings (`/config`), and an agent that stops with edits that no
done check has run on is sent back to run it. It is off unless you switch it on, for all your projects at
once; a repository cannot switch it.

- It compares the files with those the session began with and those the last done check ran on. A commit
  changes nothing, and an edit of yours, a pull or a change of branch counts as well as the agent's edits.
- It asks once for each state of the files, and three times at most for one prompt. An agent that stops all
  the same is let go, and you see `yoriwake: stopped without a done check on the last edit`.
- A done check that said no lets the agent stop too: it has the reasons to report.
- It starts no build. Each stop costs a short Java process and a few git calls, ten seconds at the most.
  When something is wrong with it, the agent is let go and you see why, unless that alone takes over ten
  seconds.
- It guards against forgetting, not against deceit: an agent with a shell can write the same record.
- It does not see what git ignores. Before the first done check it does not know the build's output
  directories either, so have git ignore them.
- It does nothing where the jar is not set up between the directory the session started in and the top of the
  repository. It asks nothing of a subagent that stops, only of the agent you talk to, and does not follow an
  agent that enters another worktree in the middle of a session. After `/clear` a new session begins with the
  files as they are.
- It needs a git checkout, `git`, `java` on the `PATH`, and on Windows Git Bash.

It runs the jar your build wrote into a git checkout, never one that came with the repository.

## Codex, GitHub Copilot, Grok Build (formerly Cursor)

Put [`recipes/rules.md`](recipes/rules.md) into the project's `AGENTS.md`, and the server where the agent
looks for it:

| Agent | Server |
|---|---|
| Codex | [`recipes/codex.toml`](recipes/codex.toml) into `.codex/config.toml`, which Codex reads in trusted projects only. Start Codex at the build's root |
| GitHub Copilot, in VS Code and as Copilot CLI | the printed entry in `.mcp.json` |
| Grok Build, in the editor | [`recipes/cursor-mcp.json`](recipes/cursor-mcp.json) as `.cursor/mcp.json` |
| Grok Build, in the terminal | the printed entry in `.mcp.json` |

`codex exec` cannot ask you, so it cancels a call that needs your approval. There, and in any script, use the
command line:

```bash
java -jar .gradle/yoriwake-mcp/yoriwake-mcp.jar done-check
```

## What was tried

- **Claude Code** 2.1.358, December 2026, on the Gradle sample in this repository: the plugin installed from
  the marketplace file, and four short sessions with `requireDoneCheck` on. Each agent that stopped after its
  edit was sent back once. Two ran the check and passed on its yes, one reported its failures, and one that
  had been told to run nothing said that the tests were not checked and was let go. On Maven the
  hook ran in tests only, with no agent.
- **Codex, GitHub Copilot and Grok Build**: not tried with the agent. The recipes follow their documentation
  of December 2026, and a test starts the server from each file.
