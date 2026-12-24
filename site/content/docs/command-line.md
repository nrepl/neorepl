---
title: The command line
weight: 40
description: Evaluating code, looking things up, running tests and checking delimiters from the shell.
---

Most of what the REPL does is a `neorepl` command too, for scripts, editors
and agents. The commands print text by default, and edn or JSON with
`--format`. They exit with 0 when they worked and 1 when they didn't (e.g. an
evaluation that throws, or a lookup that finds nothing), 2 on usage errors
and 3 when there's no server to talk to. `neorepl COMMAND --help` has each
command's options, and [Scripting]({{< relref "scripting" >}}) what each one
prints in edn and JSON.

## Evaluating code

`neorepl eval` evaluates code on the server:

```shell
neorepl eval '(+ 1 2)'
neorepl eval --format json -f script.clj
neorepl eval --ns my.app '(start)'
neorepl eval --reload '(my.app/handler {})'
echo '(range 3)' | neorepl eval -
```

`--ns` evaluates in a namespace, loading it first unless it's there, and
leaves the session in its own. `-f FILE --line N:COL` evaluates only the
top-level form at that spot of FILE, in the file's namespace, which is how an
editor without a plugin evaluates the form at the cursor:
[doc/editors.md](https://github.com/nrepl/neorepl/blob/main/doc/editors.md) has setups for Neovim, Emacs and Helix.
`--reload` first reloads the namespaces whose files changed, and the ones
that use them, so code edited anywhere is what runs, keeping what `defonce`
defined. That takes cider-nrepl. Before 0.65 its clj-reload notes what
changes from the first reload on, which neorepl does as soon as a server it
starts is up.

When the code names something that isn't there, `neorepl eval` follows the
error with the fixes to try, the REPL's, and `--format edn` and `json` have
them as `suggestions`, each with the code to evaluate for it, as the MCP
`eval` tool does.

Evaluations share a session, so `*ns*`, `*1` and `*e` carry over from one
call to the next. `--session NAME` keeps separate ones apart, `neorepl
sessions` lists them and `neorepl sessions close NAME` starts one over. In
the REPL, `,sessions NAME` steps into one, say to see what an agent left in
`*1` and `*e`, and `,sessions -` steps back out. Servers whose sessions end
with the connection, like Basilisp's and jank's, start each call from
scratch. `neorepl eval --help` has the rest.

`neorepl interrupt` stops the evaluation running in a session. It's for
evaluations nobody's waiting for anymore, like the one a killed `neorepl
eval` left behind.

`neorepl load` loads a file the way `load-file` does, which is how you get
your changes into the running program after editing it:

```shell
neorepl load src/my/app.clj
```

## Looking things up

`neorepl doc`, `neorepl source`, `neorepl apropos` and `neorepl pst` do what
their `clojure.repl` counterparts do, `neorepl macroexpand` expands macros,
`neorepl complete` lists completions, `neorepl where` says where something's
defined, `neorepl refs` which functions use it, or with `--deps`, which it
uses, all using cider-nrepl when the server has it, which `refs` takes. `neorepl apropos` leaves out the vars of
nREPL, cider-nrepl and its libraries, unless they're the project's or
`--tooling` keeps them. In the REPL, `refs` and `refs --deps` are `,refs` and
`,deps`. `--session NAME` looks things up as that session sees them: in its
language, ClojureScript included, and in its namespace, the Clojure one in
ClojureScript, which `--ns` can name otherwise:

```shell
neorepl doc map
neorepl source --ns my.app my.app/start
neorepl pst --format json
```

`neorepl examples` shows [ClojureDocs](https://clojuredocs.org)' examples of
a var, or a special form, with the address of their page at the end. It's
`,examples` in the REPL. ClojureDocs covers Clojure's own namespaces and a
few of its contrib libraries, like core.async, and in ClojureScript you get
the examples of the Clojure var, if the server has its namespace loaded in
Clojure too, which it may not for core.async. It takes cider-nrepl on the server, which
brings a copy of the examples, so it works offline. babashka's server
downloads one the first time you ask:

```shell
neorepl examples reduce-kv
```

## Reloading code

`neorepl reload` reloads the namespaces you name, as `require` does with
`:reload`, and without any, the ones whose files changed since the last
reload and the ones that use them, which takes cider-nrepl. It's `,reload`
in the REPL, with `--all` and `--clear`, and the `reload-tool` setting where
the command has `--with`:

```shell
neorepl reload
neorepl reload my.app my.app.db
neorepl reload --all
neorepl reload --with tools.namespace
```

What changed gets reloaded with [clj-reload](https://github.com/tonsky/clj-reload),
the same as `neorepl eval --reload` and the REPL's `,autoreload`, so they all
leave the code in the same state. cider-nrepl has an op for
[tools.namespace](https://github.com/clojure/tools.namespace) too, which
`--with tools.namespace` takes, or `,set reload-tool tools.namespace` in the
REPL. That's for `reload` alone: `eval --reload` and `,autoreload` stay with
clj-reload. They differ:

| | clj-reload | tools.namespace |
|---|---|---|
| What `defonce` defined | kept | defined again |
| Namespaces nothing loaded yet | left alone | loaded |
| `--all` | everything it finds, loaded or not | everything again |
| `--clear` first | everything that's loaded loads anew | forgets what it loaded, so everything loads again, which gets it past a reload that keeps failing |

Either way neorepl says which namespaces it reloaded, or how many when
there are more than ten, and edn and JSON have them all as `reloaded`, next
to their `count`.

Your project's own clj-reload, once `clj-reload.core/init` has run, is the
one cider-nrepl calls, with the directories and the namespaces to keep that
it was given.

That's with cider-nrepl 0.65, which jack-in brings. An older one differs for
clj-reload: it only says how many namespaces it reloaded, so there's a
`count` and no `reloaded`, and `--clear` does nothing a reload doesn't. It
also notes what changes from its first reload on. neorepl does that one as
soon as a server it starts is up, but on a server started another way, the
first `neorepl reload` finds nothing changed, whatever did, which `--all`
gets around. A cider-nrepl too old to have clj-reload gets tools.namespace.

## Running tests

`neorepl test` runs tests, in the namespaces you name, the tests you name or,
without either, the whole project's, and prints what didn't pass and where,
with the stack trace of each error down to the test that hit it. With
cider-nrepl 0.63 or later it says which namespace it's testing as it goes.
`neorepl retest` reruns the ones that didn't. They're `,test` and `,retest`
in the REPL. cider-nrepl or babashka on the server runs them, and so does
plain `clojure.test`, given the namespaces:

```shell
neorepl test
neorepl test my.app-test my.app.db-test
neorepl test --format json my.app-test/start-test
```

`neorepl test --watch` stays around and runs them again whenever you save a
Clojure file. It reloads what changed first, as `neorepl reload` does, then
reruns the tests that didn't pass the last time and, once they do, all the
ones you asked for:

```shell
neorepl test --watch
neorepl test --watch my.app-test
```

When a file doesn't balance or compile, it says so and waits for the next
save. It watches the directories on the server's classpath, like `src` and
`test`, for `.clj`, `.cljc` and `.bb` files, and goes on until you press
Ctrl-C or the server goes away, when it exits with 3. The tests run in a server that's already
up, so there's no JVM to wait for. It's for Clojure sessions, and only
prints text. A test that writes Clojure files into those directories sets it
off again each time.

Without cider-nrepl, as on babashka, it starts with the code the server has
loaded, so reload what you changed before that yourself. After that it
reloads the files that changed, when their namespaces are loaded, but not
the namespaces that use them, so one that uses a macro you changed needs
saving too.

In a session in ClojureScript they run the ClojureScript tests, which takes
cider-nrepl, 0.64 or later on shadow-cljs. An error there has its frames
from the JavaScript stack, like `pst`'s.

{{< cast "tests" >}}

## Checking delimiters

`neorepl check` finds parens, brackets and braces that don't match, the most
common way for an edit (or a coding agent) to break a Clojure file. It
doesn't need a server:

```shell
$ neorepl check src/my/app.clj
src/my/app.clj:12:1: Unclosed (
```

`--fix` repairs them the way parinfer's indent mode would, trusting the
indentation over the delimiters: a line closes the forms opened at its
column or right of it. It only touches the top-level forms that don't
balance, writes the files back, and leaves alone the ones it can't tell how
to repair, like a string that never ends:

```shell
$ neorepl check --fix src/my/app.clj
src/my/app.clj:12:1: Unclosed (, repaired from the indentation
```
