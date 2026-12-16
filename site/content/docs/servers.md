---
title: Servers
weight: 30
description: How neorepl finds a server, starts one for a project, and gets to ClojureScript.
---

Every command that talks to a server finds it the way the REPL does. It
looks for the nearest port file (`.nrepl-port`, or shadow-cljs's
`.shadow-cljs/nrepl.port`) in the current directory and its parents. You can
also point it at a server yourself with `--port` (plus `--host`, if it's on
another machine) or `--url`, which takes `nrepl://HOST:PORT` or
`nrepl+unix:PATH` for a Unix socket:

```shell
neorepl --port 7888
neorepl eval --url nrepl+unix:/tmp/nrepl.sock '(+ 1 2)'
```

## Starting a server

With no server to connect to, `neorepl` starts one for the project, the way
CIDER's jack-in does, and stops it when the REPL ends. The project's build
tool runs it, with cider-nrepl: Leiningen for a `project.clj`, the Clojure
CLI for a `deps.edn`, babashka, which has CIDER's essentials built in, for a
`bb.edn` and shadow-cljs for a `shadow-cljs.edn`. `--tool` picks another one
and `--aliases` adds deps.edn aliases or Leiningen profiles. In a Leiningen
project, `:init-ns` and `:init` in `:repl-options` work, `:prompt` and
`:welcome` don't, being for `lein repl`'s own client, and a cider-nrepl in
its `:plugins` or in `~/.lein/profiles.clj` takes the place of the one
jack-in adds, which the REPL says when it starts. On Windows the Clojure
CLI is the `clojure.exe` that
[clj-msi](https://github.com/casselc/clj-msi) installs, or without it the
PowerShell module, which jack-in runs through PowerShell. `neorepl server` starts
one that stays up until you stop it, for editors, coding agents and
`neorepl eval` to share:

```shell
neorepl --aliases :dev:test
neorepl server --port 7888
```

## ClojureScript

ClojureScript REPLs run inside a Clojure session on the server, through
shadow-cljs or piggieback, which jack-in adds to deps.edn and Leiningen
projects. The REPL follows the session into whichever runtime you start:

```clojure
;; shadow-cljs: the :app build's runtime, or a fresh Node one
(shadow/repl :app)
(shadow/node-repl)
;; figwheel-main: builds dev and connects to its runtime
(figwheel.main.api/start "dev")
;; ClojureScript alone: a Node runtime
(require 'cljs.repl.node)
(cider.piggieback/cljs-repl (cljs.repl.node/repl-env))
```

From then on evaluations are ClojureScript's, and so are completion, eldoc,
`,doc`, `,where` and `,macroexpand` when the server has cider-nrepl.
`:cljs/quit` switches back. Ctrl-C can't stop ClojureScript code that's
still running. With shadow-cljs a second Ctrl-C stops waiting for it, and
piggieback stops waiting on the first Ctrl-C, though the code keeps the
runtime busy.
