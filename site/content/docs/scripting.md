---
title: Scripting
weight: 45
description: The exit statuses, what --format edn and json print, and the MCP tools, which stay as they are from 1.0 on.
---

Scripts, editors and agents go by what a command exits with and by what it
prints with `--format edn` or `--format json`. This page says what that is
for every command. From 1.0 on it's a promise: an exit status keeps its
meaning, a key keeps its name and its type, and the MCP tools keep their
names and arguments. New commands, new keys and new statuses for things that
go wrong can still show up, so a script should ignore the keys it doesn't
know. The text the commands print without `--format` is for people, and
changes when it can read better.

## Exit statuses

| Status | Meaning |
|---|---|
| 0 | It worked |
| 1 | It didn't: an evaluation threw, a test didn't pass, a lookup found nothing |
| 2 | The command line is wrong: an unknown option, a missing argument, a file to evaluate that isn't there |
| 3 | There's no server to talk to, or the connection to it dropped |
| 124 | It timed out, like `timeout(1)` |
| 130 | Ctrl-C ended it |
| 143 | SIGTERM ended it |

`neorepl ports` exits with 3 when none of the servers it lists answers.

## Results

With `--format edn` or `--format json` a command prints one map on standard
output, whatever happens, and nothing else there. Its `status` is `ok`
exactly when the exit status is 0. The other statuses come with a `message`
saying what's wrong, the one the text format prints on standard error,
unless the map's other keys say it already, as `err` does for code that
threw and `failures` for tests that didn't pass.

There are a few exceptions. `--help` prints the help, whatever the format.
`test --watch` has no map, as it only prints text, and it doesn't end by
itself. `server` prints its map once the server is up, and exits later, with what
ended it. And with `check --fix -` the repaired code goes to standard output
and the map to standard error.

| `status` | Exit status | Meaning |
|---|---|---|
| `ok` | 0 | It worked |
| `eval-error` | 1 | The code threw. `err` has the error, `ex` and `root-ex` the names of the classes, when the server says, which nbb and Basilisp don't |
| `interrupted` | 1 | Something interrupted the evaluation |
| `failed` | 1 | It ran and the answer is no: a test didn't pass, a delimiter doesn't balance, a function can't be traced |
| `not-found` | 1 | There's nothing to show: no such var, no completions, no error yet |
| `no-session` | 1 | There's no session by that name |
| `idle` | 1 | `interrupt` found nothing running |
| `error` | 1 | Anything else that went wrong, like a server without the op it takes |
| `usage` | 2 | The command line is wrong |
| `no-server` | 3 | No server answers |
| `disconnected` | 3 | The connection dropped |
| `timeout` | 124 | It took too long |

edn and JSON have the same keys, keywords in edn. Clojure values come as the
text the server printed, so `values` is a list of strings, and so are
`arglists`. A key there's no value for is left out, rather than `nil` or
`null`.

## What each command prints

These are the keys next to `status` when a command works, and for the
evaluating ones when it doesn't.

| Command | Keys |
|---|---|
| `eval`, `load` | `values`, `out`, `err`, `ns` the session ends up in, for `eval` that gives a value, `ex` and `root-ex` for an error, `suggestions` for a name that isn't there, `truncated` when `--max-output` cut something, `message` when it didn't run to the end |
| `test`, `retest` | `out`, `err`, `summary` and `failures`, see below, `elapsed-ms` when the server says, `truncated`, and `message` when the tests didn't run |
| `inspect` | `text`, the inspector's view, and for code what `eval` has but the `values` |
| `doc` | `ns`, `name`, `arglists`, `doc`, `file`, `line`, `column`, `macro` for a macro, `special-form` and its `forms` for a special form, `class` for a Java class or member |
| `source` | `source` |
| `examples` | `ns`, `name`, `examples`, a list of strings, and the `url` of their page |
| `where` | `file`, `line`, `column` |
| `macroexpand` | `expansion` |
| `complete` | `completions`: maps with `candidate`, `type` and `ns` |
| `apropos` | `vars`: maps with `name`, `type` and `doc` |
| `refs` | `refs`: maps with `name`, `file`, `line` and `column` |
| `pst` | `causes`, see below |
| `reload` | `count` and `reloaded`, the namespaces, when the server says how many and which, and the `output` loading them printed |
| `trace`, `untrace`, `profile`, `unprofile` with names | `results`: maps with a `status` of their own and the `var`, the `ns`, or the `name` nothing goes by |
| `trace` without names | `nses` and `vars` |
| `untrace` without names | `untraced`, a count |
| `profile` without names | `summary`: a map for each function with its `name`, `n` and the times |
| `profile --clear` | `cleared` |
| `interrupt`, `sessions close` | nothing more |
| `sessions` | `sessions`: maps with `name` and `id` |
| `ports` | `ports`: maps with `file`, `port`, `dir`, `live` and the server's `versions` |
| `check` | `problems`: maps with `file` and `message`, `line` and `column` unless it's the file that can't be read, and `fixed` for the ones `--fix` repaired |
| `server` | `url`, `host`, `port`, `pid`, `dir` and `tool`, once it's up |

A `file` is a path when it's on this machine, and a `jar:` URL when it's in
a jar, except in a stack frame, see below. Lines and columns start at 1.

The `summary` of a test run counts the namespaces as `ns`, the tests as
`var`, the assertions as `test`, and how many of those `pass`, `fail` and
`error`. Each of the `failures` has its `type`, `fail` or `error`, the `ns`
and `var` of the test, the `file` and `line`, the `context` and `message`,
what was `expected`, and the `actual` value of a failure or the `error` and
its `causes` for an error.

`causes` are an error's causes, the outermost first: maps with the `class`,
the `message`, ex-data as `data`, the `phase` for one from the compiler, and
the `stacktrace`. A frame has a `name`, the `file` and `line`, the `var` of a
Clojure function, the full `path` of the file when the server knows it, and
`flags` like `project`, `tooling`, `java` and `dup`, which say what kind of
frame it is.

Each of the `suggestions` is something to try: one with `run` has code to
evaluate first, a require or an import, and one with `replace` and
`in-place-of` a name to use instead. Both have the `input` that does it.

## MCP

`neorepl mcp` has these tools, with these arguments:

| Tool | Needs | Takes |
|---|---|---|
| `eval` | `code` | `ns`, `reload`, `timeout`, `session`, `port` |
| `load` | `file` | `timeout`, `session`, `port` |
| `doc`, `source`, `examples`, `where` | `symbol` | `ns`, `session`, `port` |
| `refs` | `symbol` | `deps`, `ns`, `session`, `port` |
| `apropos` | `regex` | `port` |
| `macroexpand` | `form` | `all`, `ns`, `session`, `port` |
| `reload` | | `namespaces`, `all`, `timeout`, `port` |
| `test` | | `names`, `timeout`, `session`, `port` |
| `retest` | | `timeout`, `session`, `port` |
| `pst`, `interrupt` | | `session`, `port` |
| `check` | `files` | `fix` |
| `ports` | | |

A tool's result has text for the model and, as its structured content, the
map the command by the same name prints with `--format json`, when it works
and when it has an answer like a test that doesn't pass or a lookup that
finds nothing. When the tool can't do its job, as with arguments that don't
fit, no server or a session that isn't there, the result is an error, as
MCP has it, and the map has the `message` and the `status` the command has
for it: `usage` for the arguments, `no-server`, `no-session` and so on.
Some are more forgiving: a lookup in a session that isn't there looks
in `user`, and `ports` finding no server is an answer, not an error.
