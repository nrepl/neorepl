# neorepl

A terminal REPL for Clojure (and friends) built on nREPL. It's meant as a
successor to [REPLy](https://github.com/trptcolin/reply), with a proper line
editor, the core of CIDER's tooling and a CLI that works just as well for
scripts and coding agents as it does for people. [Its
site](https://nrepl.github.io/neorepl/) shows it in action.

It's not at 1.0 yet, but most of what's planned for it is already there: the
REPL, jack-in, CIDER's inspector, test runner and debugger, and a command
line for scripts and agents. [PLAN.md](PLAN.md) has the details on where this
is going.

## Installation

[bbin](https://github.com/babashka/bbin) installs the latest release as a
`neorepl` command, which runs on [babashka](https://babashka.org) 1.13.227
or newer:

```shell
bbin install io.github.nrepl/neorepl
```

From a checkout, `bbin install .` installs that instead.

From 0.6.0 on, it installs on the JVM as a Clojure CLI tool too, from git:

```shell
clojure -Ttools install-latest :lib io.github.nrepl/neorepl :as neorepl
```

`clojure -Tneorepl repl` starts the REPL, and each of the other commands is
a function of the tool too, taking its long options as keys and its
arguments under `:args`, one or a vector of them. So these are `neorepl
eval --session agent '(+ 1 2)'` and `neorepl doc map`:

```shell
clojure -Tneorepl eval :session agent :args '["(+ 1 2)"]'
clojure -Tneorepl doc :args map
```

Java 22 and newer warn about the native code JLine calls unless the JVM gets
`--enable-native-access=ALL-UNNAMED`, which an installed tool can't pass, so
the tool's REPL takes the terminal JLine drives with `stty` instead, except
on Windows, which keeps the warning. `clojure
-J--enable-native-access=ALL-UNNAMED -Tneorepl repl` passes it. An alias in
`~/.clojure/deps.edn` runs the command line as it is, the JVM option
included, with the latest release's tag and commit:

```clojure
{:aliases
 {:neorepl {:replace-deps {io.github.nrepl/neorepl {:git/tag "v0.6.0" :git/sha "99012f6"}}
            :jvm-opts ["--enable-native-access=ALL-UNNAMED"]
            :main-opts ["-m" "neorepl.main"]}}}
```

```shell
clojure -M:neorepl eval '(+ 1 2)'
```

Either way it takes about a second to start on the JVM, against a fraction
of that on babashka, which a coding agent running one command after another
notices.

## The REPL

`neorepl` connects to the nREPL server whose `.nrepl-port` file is in the
current directory or one of its parents (`neorepl ports` lists the ones it
can see) and starts a REPL. Enter evaluates the input once its forms are
complete, and before that starts a line indented for the form it's in, Ctrl-C
interrupts an evaluation and Ctrl-D exits. Code gets highlighted, along with
the delimiter that pairs with the one at the cursor, values get pretty
printed and the history is kept per project. What gets printed after an
evaluation's done shows up above the prompt, and that includes what the
server's own threads print, like a web server's handlers, with nREPL 1.5 or
later and babashka. So do the values sent to `tap>` in Clojure, with
cider-nrepl 0.64 or later, and `,tap` opens the last one in the inspector.

TAB completes, and the arglists of the function you're calling show up under
the input, with the parameter the argument at the cursor goes into in bold,
and a macro's, like `defn`'s, matched by their shape. C-x C-d shows the
documentation of what's at the cursor, C-x C-s its source and C-x C-a the
vars whose names have it in them. C-x C-e opens what you've typed in your
`$EDITOR`, as it does in bash, and brings back what you save, and C-x Enter
evaluates only the form at the cursor, or the one right before it, then
brings back what you'd typed. After an evaluation, the prompt shows at its
right whether it worked, `✓` or `✗`, and how long it took, until you press
Enter.

Commands start with a comma, the CIDER way: `,doc`, `,source`, `,apropos`,
`,macroexpand`, `,pst` for the last error's stack trace, `,stacktrace` to
browse it, `,reload`, `,autoreload` to reload what changed before each
evaluation, `,test`, `,inspect`, `,trace`, `,profile`, `,edit` to open a
definition in your `$EDITOR`, a copy of it for one in a jar, or with
cider-nrepl, the namespace's file without a name, `,ns` to switch namespaces,
loading the one you name if it isn't yet, or without a name, to browse them,
their vars and their docs, `,spec` to browse the specs, from one to those its
form names, `,sessions` to step into another session, like an agent's, and
`,help` for the rest.

Without a terminal, say in a pipe or Emacs' `M-x shell`, it works like
`clojure.main`'s REPL instead.

### Errors and fixes

When code names something that isn't there, the REPL marks the name in what
you typed and lists what could fix it, each with the `,fix` that tries it:
the requires and imports cider-nrepl 0.64 or babashka 1.13.230 finds for it,
which `,fix` runs before the form again, and the names it's a typo of, which
it runs the form with. Other errors get what they say past their message:
an ex-info's data as fields, the arglists of a function called with the
wrong number of arguments, a line on what the commonest errors tend to
mean, like arithmetic getting nil, and the line of the project's code the
error came from, and the first few get where to see more of them.

```
user=> (join ", " ["a" "b"])
Syntax error compiling at (REPL:1:1).
Unable to resolve symbol: join in this context
  (join ", " ["a" "b"])
   ^^^^
  ,fix 1  (require '[clojure.set :refer [join]])
  ,fix 2  (require '[clojure.string :refer [join]])
user=> ,fix 2
nil
"a, b"
```

### The line editor

The line editor, JLine, takes the readline settings it knows from
`~/.inputrc`, or the file `$INPUTRC` names, so `set editing-mode vi` there
gets you vi's keys, and what's for neorepl alone goes under `$if neorepl`.
Input longer than 1000 characters, like a big pasted form, shows up plain,
with no arglists, no matching delimiter and no undo, since JLine stops doing
all that past its `features-max-buffer-size`, which the inputrc can raise:

```
$if neorepl
  set features-max-buffer-size 10000
$endif
```

### Settings

`,set` lists the REPL's settings and turns them on or off: `eldoc`, the
arglists under the input, `color`, `pretty`, for values pretty printed as
wide as the terminal, `server-output`, what the server's System/out and
System/err get, and `taps`, for what shows up above the prompt, `quiet`,
which leaves all of that out for a while, `outcome`, for how the last
evaluation went at the right of the prompt, `hints`, for what could fix an
error and where to see more of it, `tooling`, for the namespaces of nREPL,
cider-nrepl and its libraries in `,apropos` and `,ns`, which are left out
unless they're the project's, and `autoreload`. `print-length` and
`print-level` take a number, how many items of a collection a value shows and
how deep it goes, or `off`, which leaves that to the session's
`*print-length*` and `*print-level*`. Pretty printing counts a map's entries
as a level, as `clojure.pprint` does, so at level 1 `{:a 1}` is `{#}`. C-x
C-h toggles eldoc, C-x C-p pretty printing and C-x C-q quiet, and every
setting that's on or off, but autoreload, has a widget the inputrc can bind a
key to, named `neorepl-toggle-` and the setting, like `"\C-xt":
neorepl-toggle-taps`. What they start as goes in
`~/.config/neorepl/config.edn`, or under `$XDG_CONFIG_HOME` if that's set,
and `NO_COLOR` turns colors off whatever it says:

```clojure
{:eldoc false
 :print-length 100
 :autoreload true}
```

nbb and Basilisp print values their own way, not pretty and without the
limits. babashka before 1.13.230 takes the limits only when it pretty
prints, and ignores the session's own `*print-length*` and `*print-level*`.

## Servers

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

### Starting a server

With no server to connect to, `neorepl` starts one for the project, the way
CIDER's jack-in does, and stops it when the REPL ends. The project's build
tool runs it, with cider-nrepl: Leiningen for a `project.clj`, the Clojure
CLI for a `deps.edn`, babashka, which has CIDER's essentials built in, for a
`bb.edn` and shadow-cljs for a `shadow-cljs.edn`. `--tool` picks another one
and `--aliases` adds deps.edn aliases or Leiningen profiles. In a Leiningen
project, `:init-ns` and `:init` in `:repl-options` work, `:prompt` and
`:welcome` don't, being for `lein repl`'s own client, and a cider-nrepl in
its `:plugins` or in `~/.lein/profiles.clj` takes the place of the one
jack-in adds, which the REPL says when it starts. `neorepl server` starts
one that stays up until you stop it, for editors, coding agents and
`neorepl eval` to share:

```shell
neorepl --aliases :dev:test
neorepl server --port 7888
```

### ClojureScript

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

## The command line

Most of what the REPL does is a `neorepl` command too, for scripts, editors
and agents. The commands print text by default, and edn or JSON with
`--format`. They exit with 0 when they worked and 1 when they didn't (e.g. an
evaluation that throws, or a lookup that finds nothing), 2 on usage errors
and 3 when there's no server to talk to. `neorepl COMMAND --help` has each
command's options.

### Evaluating code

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
[doc/editors.md](doc/editors.md) has setups for Neovim, Emacs and Helix.
`--reload` first reloads the namespaces whose files changed, and the ones
that use them, so code edited anywhere is what runs, keeping what `defonce`
defined. That takes cider-nrepl, whose clj-reload notes what changes from
the first reload on, which neorepl does as soon as a server it starts is up.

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

### Looking things up

`neorepl doc`, `neorepl source`, `neorepl apropos` and `neorepl pst` do what
their `clojure.repl` counterparts do, `neorepl macroexpand` expands macros,
`neorepl complete` lists completions, `neorepl where` says where something's
defined, `neorepl refs` which functions use it, or with `--deps`, which it
uses, and `neorepl reload` reloads code, all using cider-nrepl when the
server has it, which `refs` takes. `neorepl apropos` leaves out the vars of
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

### Running tests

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

In a session in ClojureScript they run the ClojureScript tests, which takes
cider-nrepl, 0.64 or later on shadow-cljs.

### Checking delimiters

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

## Inspecting and debugging

### The inspector

`,inspect` shows a value, or the last one without code, in cider-nrepl's
inspector, full-screen: the arrow keys (or `j` and `k`) move between the
values in it, Enter or the right arrow digs into one, Backspace or the left
arrow goes back, `[` and `]` page through big collections, `v` shows the
object's fields, `P` turns pretty printing on and off, `g` shows the value
again, for one that changes, like an atom's, `d` defines what's being
inspected as a var in the REPL's namespace, under the name you type, and `q`
takes you back to the REPL. `neorepl inspect` pushes, pops, pages and defines
the same way for scripts and agents, one step at a time, since the inspector
stays in the session. Both take cider-nrepl or babashka on the server:

```shell
neorepl inspect '(System/getProperties)'
neorepl inspect --push 3
neorepl inspect --pop
neorepl inspect --def props
```

### Stack traces

`,stacktrace` shows the last error full-screen the same way: Enter on a frame
opens its source in your `$EDITOR` at that line, coming back to the view
after, and `a` brings back the frames `,pst` leaves out, the ones of the
REPL's own machinery and the repeats of the same function. With cider-nrepl,
`i` inspects the cause the frame's in and `d` its ex-data, and `q` brings you
back. After a `,test` with errors it shows those, each under the test it's
from, until an evaluation fails.

### Tracing

`,trace` traces functions, or every function in a namespace, so each call
shows its arguments and what it returns, nested in the calls it's in.
`,trace` without a name lists what's traced and `,untrace` stops, for the
functions named or everything. In the REPL, calls on other threads, like an
HTTP handler's, show up above the prompt too. `neorepl trace` and `neorepl
untrace` do the same for scripts and agents, the calls showing up in the
output of the `neorepl eval` that makes them. Tracing takes cider-nrepl on
the server:

```shell
neorepl trace my.app/handler my.app.db
neorepl eval '(my.app/handler {:uri "/"})'
neorepl untrace
```

### The debugger

`,break` has a function stop at each step, through cider-nrepl's debugger,
CIDER's, which babashka has too since 1.13.230: it evaluates the function's
source again with `#dbg` in front, the file's as it is now, which `#dbg` or
`#break` typed in front of a form does too. When an evaluation gets there,
the REPL shows the form it stopped at, marked on its line, and its value, and
the keys act at once: `n` for the next step, `i` and `o` to step in and out,
`c` to go on to the next breakpoint, `l` for the locals, `e` or `(` for an
expression evaluated with them, `j` for one to return in place of the form,
`p` to inspect the value, `q` to stop, and `?` for the rest. Enter repeats
the last step. Without a terminal they're lines.

`,break-at FILE LINE` has what starts at a line of a file stop at each step,
evaluating the top-level form it's in again, as the file has it now, with
`#dbg` in front of the forms on that line, so a method, a function in a `def`
or a line in the middle of a long function can stop too, and a definition's
first line has all of it stop, as `,break` does. The methods of a `defrecord`
or a `deftype` can't, as cider-nrepl's debugger leaves them alone, and
neither can ClojureScript. `,breaks` lists the functions and the lines that
stop, `,unbreak` evaluates the source again without `#dbg`, and `,unbreak-at
FILE LINE` takes one line out. After an error, `,debug` runs the input again,
stopping where it throws: the first of the project's functions in the stack
trace gets `#dbg!` for that evaluation, which stops only at the form that
throws, with its locals, where `j` returns a value in its place. When the
REPL exits, what it instrumented runs as it is again. A server's debugger has
one client, the last to start it, so CIDER's stops getting the breakpoints
once the REPL starts it, and a breakpoint on a thread of its own, like an
HTTP handler's, waits, with a note above the prompt, until `,stop` goes to
it, and to the ones that come after it, or the REPL exits. `q` takes JDK 19
or older, or `-Djdk.attach.allowAttachSelf`, which the servers `neorepl
server` starts have, for nREPL to stop the evaluation.

```
user=> ,break demo.cart/line-total
The server's breakpoints stop in this REPL now, the last client to start its debugger
demo.cart/line-total stops at each step now
user=> (demo.cart/total [{:price 3 :qty 4}])
● demo.cart/line-total  src/demo/cart.clj:5
    (* price qty))
       ^^^^^
  => 3
debug> locals
  price  3
  qty    4
debug> continue
12
```

### The profiler

`,profile` times every call of a function, or of every function in a
namespace, and without a name shows what it measured: how many calls each
function had, and how long they took, on average, in all, at the shortest
and the longest. `,unprofile` stops and `,profile-clear` forgets what was
measured, for the next try. `neorepl profile` does the same from the shell,
with `--clear`, and it takes cider-nrepl on the server too:

```shell
neorepl profile my.app.db
neorepl eval '(my.app/import "data.csv")'
neorepl profile
```

## Coding agents

Agents can drive the CLI like anyone else: every command takes `--format
json`, and named sessions keep `*ns*`, `*1` and `*e` from one call to the
next. [`skills/neorepl/SKILL.md`](skills/neorepl/SKILL.md) is a skill that
teaches them the workflow: check an edited file's parens, load it, run its
tests, look at the stack trace when something fails. Agents that read
skills load it when they work on Clojure code.
[`doc/agents.md`](doc/agents.md) says where to put it for Claude Code,
Codex, Gemini CLI, Cursor and VS Code, and how to set up `neorepl mcp` with
each.

For an agent without skills, a few lines in the project's `AGENTS.md` (or
`CLAUDE.md`, `GEMINI.md`) cover the essentials:

```markdown
This project has an nREPL server you can reach with `neorepl`. After
editing a Clojure file, run `neorepl check --fix FILE`, then
`neorepl load -s agent FILE`, then `neorepl test -s agent NS`. Try code
with `neorepl eval -s agent 'CODE'` and read errors with
`neorepl pst -s agent`. `neorepl COMMAND --help` has the details.
```

### The MCP server

For agents that speak MCP, `neorepl mcp` serves the same features as
MCP tools over standard input and output, through the server it finds the
way the other commands do. With Claude Code:

```shell
claude mcp add neorepl -- neorepl mcp
```

Its tools are `eval`, `load`, `doc`, `source`, `where`, `refs`, `apropos`,
`macroexpand`, `reload`, `test`, `retest`, `pst`, `interrupt`, `check` and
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

## What works where

neorepl follows CIDER, so it does the most with cider-nrepl on the server,
which jack-in adds. Without it, a good part still works through nREPL's
built-in ops and evaluating code, and in ClojureScript, about what CIDER
does there:

| | With cider-nrepl | nREPL alone | In ClojureScript |
|---|---|---|---|
| Completion, arglists as you type | yes | yes, with nREPL 0.8 or later | yes |
| `,doc`, `,source`, `,where` | yes | yes | yes |
| `,apropos` | yes | yes | Clojure's vars only |
| `,macroexpand` | yes | yes | yes |
| Errors, `,pst`, `,stacktrace` | yes | yes | the message, without JavaScript frames |
| `,fix` and what an error says past its message | yes, requires and imports with 0.64 or later | typos only | no, ClojureScript only warns |
| `,inspect` | yes | no | the value, read back as data |
| `,test` | yes | the namespaces you name | yes |
| `,retest` | yes | no | yes |
| `,reload` | yes, and what changed | the namespaces you name | Clojure's only |
| `,autoreload` | yes | no | no |
| `,break`, `,break-at`, `,debug` | yes | no | no |
| `,trace`, `,profile` | yes | no | no |
| `,refs`, `,deps` | yes | no | no |
| `,ns` and its browser | yes | yes | yes |
| `,spec` | yes | yes | Clojure's specs only |
| `,tap` | yes, 0.64 or later | no | no |

The ClojureScript column is with cider-nrepl, through piggieback or
shadow-cljs. babashka's server, 1.13.230 or later, does everything in the
first column but `,refs`, `,deps`, reloading what changed and `,tap`. Checked
in November 2026, with cider-nrepl 0.64.1, nREPL 1.8.0, babashka 1.13.230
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
| Structural editing | no | yes | no |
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
