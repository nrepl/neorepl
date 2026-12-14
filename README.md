# neorepl

[![CI](https://github.com/nrepl/neorepl/actions/workflows/ci.yml/badge.svg)](https://github.com/nrepl/neorepl/actions/workflows/ci.yml)

A terminal REPL for Clojure (and friends) built on nREPL. It's meant as a
successor to [REPLy](https://github.com/trptcolin/reply), with a proper line
editor, the core of CIDER's tooling and a CLI that works just as well for
scripts and coding agents as it does for people.

![The neorepl REPL: defining a function, completion, arglists and a pretty printed value](doc/images/overview.gif)

It's not at 1.0 yet, but most of what's planned for it is already there: the
REPL, jack-in, CIDER's inspector, test runner and debugger, and a command
line for scripts and agents. [PLAN.md](PLAN.md) has the details on where
this is going.

## Installation

[bbin](https://github.com/babashka/bbin) installs the latest release as a
`neorepl` command, which runs on [babashka](https://babashka.org) 1.13.227
or newer:

```shell
bbin install io.github.nrepl/neorepl
```

[Homebrew](https://brew.sh) installs it as well, as a jar that runs on the
JVM:

```shell
brew install nrepl/tap/neorepl
```

From 0.6.0 on, it installs on the JVM as a Clojure CLI tool too, and then
`clojure -Tneorepl repl` starts the REPL:

```shell
clojure -Ttools install-latest :lib io.github.nrepl/neorepl :as neorepl
```

The tool takes about a second to start on the JVM and the jar a third of
one, against a fraction of that on babashka. It's on Clojars too, as
`org.nrepl/neorepl`. The [installation
docs](https://nrepl.github.io/neorepl/docs/installation/) have the details,
including an alias that runs the usual command line on the JVM.

## Usage

Run `neorepl` in a project. It connects to the nREPL server whose
`.nrepl-port` file is in the current directory or one of its parents. With
no server around it starts one for the project (through Leiningen, the
Clojure CLI, babashka or shadow-cljs) with cider-nrepl, the way CIDER's
jack-in does, and stops it when the REPL ends.

In the REPL, TAB completes, Ctrl-C interrupts an evaluation and Ctrl-D
exits. Commands start with a comma, the CIDER way, and `,help` lists them:

```
user=> ,doc map
user=> ,test my.app-test
user=> ,inspect (System/getProperties)
user=> ,break my.app/handler
```

Most of what the REPL does is a `neorepl` command too, for scripts, editors
and coding agents, and `neorepl --help` lists those:

```shell
neorepl eval '(+ 1 2)'
neorepl test my.app-test
neorepl doc map
neorepl check --fix src/my/app.clj
```

`neorepl server` starts a server that stays up until you stop it, for
editors, agents and `neorepl eval` to share.

## Documentation

The docs live on [neorepl's site](https://nrepl.github.io/neorepl/), next to
recordings of it in action:

- [The REPL](https://nrepl.github.io/neorepl/docs/repl/): the keys, the
  commands, what errors show and how to fix them, the line editor and the
  settings
- [Servers](https://nrepl.github.io/neorepl/docs/servers/): connecting to
  one, starting one, and ClojureScript through shadow-cljs, piggieback and
  figwheel-main
- [The command line](https://nrepl.github.io/neorepl/docs/command-line/):
  evaluating code, looking things up, running tests and checking delimiters
- [Inspecting and
  debugging](https://nrepl.github.io/neorepl/docs/debugging/): the inspector,
  stack traces, tracing, the debugger and the profiler
- [Coding agents](https://nrepl.github.io/neorepl/docs/agents/): the skill
  and the MCP server
- [What works where](https://nrepl.github.io/neorepl/docs/compatibility/):
  what takes cider-nrepl, what works in ClojureScript, and how neorepl
  compares to clojure-cli.repl and `bb repl --connect`

[doc/editors.md](doc/editors.md) has setups for evaluating from Neovim,
Emacs and Helix without a plugin, and [doc/agents.md](doc/agents.md) says
how to set neorepl up for Claude Code, Codex, Gemini CLI, Cursor and VS
Code.

## Coding agents

Agents can drive the CLI like anyone else: every command takes `--format
json`, and named sessions keep `*ns*`, `*1` and `*e` from one call to the
next. [`skills/neorepl/SKILL.md`](skills/neorepl/SKILL.md) is a skill that
teaches them the workflow, and for agents that speak MCP, `neorepl mcp`
serves the same features as MCP tools. With Claude Code:

```shell
claude mcp add neorepl -- neorepl mcp
```

## Development

neorepl runs from the same source on the JVM (Java 17+, Clojure 1.10+) and on
[babashka](https://babashka.org) (1.13.227+). The tests run on both:

```shell
bb test             # on babashka
bb test:jvm         # on the JVM, with the default Clojure version
bb test:jvm :1.10   # ... or with an older one (:1.10, :1.11)
bb test:integration # against real servers, on babashka
```

The integration tests start real servers (nREPL, babashka, shadow-cljs,
piggieback, nbb and Basilisp), so they need the Clojure CLI, Leiningen, Node,
npm and Python 3. [AGENTS.md](AGENTS.md) covers where things are in the
source and the rules the code keeps to. It's useful for people as well, not
only for agents.

## License

Copyright © 2026 Bozhidar Batsov and contributors.

Distributed under the Eclipse Public License 1.0, the same as Clojure.
