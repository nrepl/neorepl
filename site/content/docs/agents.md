---
title: Coding agents
weight: 60
description: The skill, the AGENTS.md snippet and the MCP server.
---

Agents can drive the CLI like anyone else: every command takes `--format
json`, and named sessions keep `*ns*`, `*1` and `*e` from one call to the
next. [`skills/neorepl/SKILL.md`](https://github.com/nrepl/neorepl/blob/main/skills/neorepl/SKILL.md) is a skill that
teaches them the workflow: check an edited file's parens, load it, run its
tests, look at the stack trace when something fails. Agents that read
skills load it when they work on Clojure code.
[`doc/agents.md`](https://github.com/nrepl/neorepl/blob/main/doc/agents.md) says where to put it for Claude Code,
Codex, Gemini CLI, Cursor and VS Code, and how to set up `neorepl mcp` with
each.

{{< cast "cli" >}}

For an agent without skills, a few lines in the project's `AGENTS.md` (or
`CLAUDE.md`, `GEMINI.md`) cover the essentials:

```markdown
This project has an nREPL server you can reach with `neorepl`. After
editing a Clojure file, run `neorepl check --fix FILE`, then
`neorepl load -s agent FILE`, then `neorepl test -s agent NS`. Try code
with `neorepl eval -s agent 'CODE'` and read errors with
`neorepl pst -s agent`. `neorepl COMMAND --help` has the details.
```

## The MCP server

For agents that speak MCP, `neorepl mcp` serves the same features as
MCP tools over standard input and output, through the server it finds the
way the other commands do. With Claude Code:

```shell
claude mcp add neorepl -- neorepl mcp
```

Its tools are `eval`, `load`, `doc`, `source`, `examples`, `where`, `refs`,
`apropos`, `macroexpand`, `reload`, `test`, `retest`, `pst`, `interrupt`, `check` and
`ports`, with `check` taking a `fix` argument for `--fix` and `refs` a `deps`
one for `--deps`, and they share the CLI's sessions, the one called `agent`
unless a call names another, so `neorepl eval --session agent` and the `eval`
tool see the same state. That's fewer tools than the CLI has commands on
purpose: an agent pays for every tool's description in its context on every
turn, whether it uses it or not, while a command costs nothing until it runs.
So completion, which is for people typing, and the inspector, which pages
through a value a round trip at a time, are left out, as is managing sessions
and servers, which is the job of whatever starts `neorepl mcp`. Evaluations
get cut at 10,000 characters and interrupted after 60 seconds, unless
`--max-output` and `--timeout` say otherwise, so a stray `(range)` or an
endless loop can't take over the agent's context or the session.
