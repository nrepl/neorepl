---
title: What works where
weight: 70
description: What takes cider-nrepl, what works in ClojureScript, and how neorepl compares to other terminal REPLs.
---

neorepl follows CIDER, so it does the most with cider-nrepl on the server,
which jack-in adds. Without it, a good part still works through nREPL's
built-in ops and evaluating code, and in ClojureScript, about what CIDER
does there:

| | With cider-nrepl | nREPL alone | In ClojureScript |
|---|---|---|---|
| Completion, arglists as you type | yes | yes, with nREPL 0.8 or later | yes |
| Symbols colored by what they name | yes | yes | no |
| `,doc`, `,source`, `,where` | yes | yes | yes |
| `,apropos` | yes | yes | Clojure's vars only |
| `,macroexpand` | yes | yes | yes |
| Errors, `,pst`, `,stacktrace` | yes | yes | yes, from the JavaScript stack |
| `,fix` and what an error says past its message | yes, requires and imports with 0.64 or later | typos only | no, ClojureScript only warns |
| `,inspect` | yes | no | the value, read back as data |
| `,test` | yes | the namespaces you name | yes |
| `,retest` | yes | no | yes |
| `,reload` | yes, and what changed, keeping what `defonce` defined | the namespaces you name | Clojure's only |
| `,autoreload` | yes | no | no |
| `,break`, `,break-at`, `,debug` | yes | no | no |
| `,trace`, `,profile` | yes | no | no |
| `,examples` | yes | no | yes, the Clojure var's |
| `,refs`, `,deps` | yes | no | no |
| `,ns` and its browser | yes | yes | yes |
| `,spec` | yes | yes | Clojure's specs only |
| `,tap` | yes, 0.64 or later | no | no |

The ClojureScript column is with cider-nrepl, through piggieback or
shadow-cljs. babashka's server, 1.13.230 or later, does everything in the
first column but `,refs`, `,deps`, reloading what changed and `,tap`. Checked
in December 2026, with cider-nrepl 0.65.0, nREPL 1.8.0, babashka 1.13.230
and ClojureScript 1.12.134 through piggieback 0.8.0.

## How does it compare?

neorepl isn't the only terminal REPL that talks nREPL these days. The
Clojure team's [clojure-cli.repl](https://github.com/clojure/clojure-cli.repl)
and babashka's `bb repl --connect` are both nREPL clients too, but they're
after different things. neorepl's goals are a CIDER-like REPL in the
terminal, a CLI that serves coding agents as well as people, and working
with any nREPL server out there. Here's how the three stack up in practice
(as of November 2026):

| | neorepl | clojure-cli.repl | `bb repl --connect` |
|---|---|---|---|
| Runs on | JVM or babashka | JVM | babashka |
| Servers | any nREPL server, tested with nREPL, babashka, shadow-cljs, piggieback, nbb and Basilisp | its own; other servers only evaluate and complete | any nREPL server |
| Starts a server for you | Leiningen, deps.edn, bb and shadow-cljs projects, with cider-nrepl | deps.edn projects | no |
| Completion, arglists as you type | yes | completion | yes |
| Docs | yes, and source, apropos, macroexpansion | yes, with Java docs | yes |
| Eval at the cursor | yes | yes | no |
| Structural editing | moving and killing by form, slurp, barf, splice, raise, wrap, split, join and transpose, and pairs that close themselves | yes | no |
| Inspector | yes | yes | no |
| Test runner | yes | no | no |
| Browsing namespaces and specs, cross-references | yes | no | no |
| Reloading, tracing, profiling | yes, and reloading what changed before each evaluation | no | no |
| Debugger | yes, CIDER's, with its keys | no | no |
| Beside an editor | evaluates from Neovim, Emacs and Helix without a plugin | shows what the editor evaluates | no |
| ClojureScript | shadow-cljs, piggieback, figwheel-main | no | evaluation only |
| CLI for scripts and agents | yes: eval, docs, tests and more, with JSON output | no | no |

In short, clojure-cli.repl is the one to try if you live in deps.edn and want
the fanciest line editing, and `bb repl --connect` is a lightweight way to
play with a running server. neorepl follows CIDER: it sends the ops CIDER
sends, so it gets the most out of a server with cider-nrepl (or babashka's
take on it) and falls back to nREPL's built-in ops and plain evaluation
without one. It doesn't add middleware of its own.
