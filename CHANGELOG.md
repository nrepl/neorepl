# Changelog

## main (unreleased)

### Features

- [#140](https://github.com/nrepl/neorepl/pull/140): Releases carry `neorepl.jar`, neorepl with all it needs, compiled, for `java -jar` on Java 17 or newer.
- [#141](https://github.com/nrepl/neorepl/pull/141): neorepl installs with Homebrew, as `brew install nrepl/tap/neorepl`, and is on Clojars as `org.nrepl/neorepl`, for Leiningen projects.
- [#143](https://github.com/nrepl/neorepl/pull/143): `pst`, `,pst` and `,stacktrace` show a ClojureScript error's frames, from the JavaScript stack, with ClojureScript's names and the source's lines.
- [#144](https://github.com/nrepl/neorepl/pull/144): `test` and `,test` show the frames of a ClojureScript test's error, down to the test, the way `pst` has them.
- [#145](https://github.com/nrepl/neorepl/pull/145): On Windows, `neorepl` and `neorepl server` start the Clojure CLI when it's the PowerShell module, through PowerShell.
- [#153](https://github.com/nrepl/neorepl/pull/153): `neorepl test --watch` reloads what changed whenever you save a file, reruns the tests that didn't pass and, once they do, the rest.
- [#155](https://github.com/nrepl/neorepl/pull/155): `neorepl examples`, `,examples` and an MCP tool show ClojureDocs' examples of a var, with cider-nrepl or babashka on the server.

### Changes

- [#146](https://github.com/nrepl/neorepl/pull/146): With `--format edn` and `json` every command prints one map with a `status`, which is `ok` when it exits with 0, and the manual's Scripting page says what's in it for each command, the contract 1.0 keeps.
  - `complete`, `apropos`, `refs`, `pst`, `sessions`, `ports` and `check` printed a list, which is now under `completions`, `vars`, `refs`, `causes`, `sessions`, `ports` and `problems`.
  - `interrupt` and `sessions close` say `ok` where they said `interrupted` and `closed`, a `check` that finds problems says `failed`, and so do `trace` and `profile` for something they can't do.
  - A lookup the server doesn't answer in time exits with 124, like an evaluation that times out, where it exited with 3.
  - A command line that doesn't parse, or names no command there is, says so in the format it asks for.
  - The MCP tools' structured content is the same map, so it has the `status` too.
- [#152](https://github.com/nrepl/neorepl/pull/152): In edn and JSON a key there's no value for is left out, rather than `nil`, and `ex` and `root-ex` are just the class's name, without `class` in front.
- [#152](https://github.com/nrepl/neorepl/pull/152): The MCP tools fail with the status the command has, like `no-server`, `timeout` or `usage`, rather than `error`, and `neorepl mcp` checks its connection options when it starts.

### Bug fixes

- [#142](https://github.com/nrepl/neorepl/pull/142): On Windows, `neorepl` and `neorepl server` start servers with Leiningen and the Clojure CLI, where only babashka's started.
- [#142](https://github.com/nrepl/neorepl/pull/142): A failed test's file on babashka on Windows shows as a path there, not as `/C:/...`.
- [#145](https://github.com/nrepl/neorepl/pull/145): On Windows, `neorepl` and `neorepl server` start shadow-cljs, taking `npx.cmd` where they took the `npx` next to it, which Windows can't run.
- [#150](https://github.com/nrepl/neorepl/pull/150): The first evaluation to stop at a breakpoint after `,break`, `,break-at`, `,debug` or `#dbg` no longer hangs now and then.
- [#153](https://github.com/nrepl/neorepl/pull/153): On babashka, `neorepl reload` of a namespace that failed to load the last time has what uses it use the new one, rather than the old code.

## 0.7.0 (2026-12-12)

Structural editing and semantic colors.

### Features

- [#109](https://github.com/nrepl/neorepl/pull/109): The REPL's colors are themable: the `theme` setting picks one of `catppuccin-mocha`, `dracula`, `gruvbox`, `nord`, `solarized-dark`, `solarized-light` and `tokyo-night` instead of the terminal's own colors, and `:colors` in the config file changes single styles.
- [#110](https://github.com/nrepl/neorepl/pull/110), [#116](https://github.com/nrepl/neorepl/pull/116): The REPL colors symbols by what they name where it is: macros and classes to start with, and functions, vars, the names the input binds and Java's methods as features that `,highlight` and `:highlight` in the config file turn on and off.
- [#116](https://github.com/nrepl/neorepl/pull/116), [#128](https://github.com/nrepl/neorepl/pull/128): It highlights type hints, docstrings and `*earmuffed*` names too, and what's special in a string: its escapes, a regex's syntax and the directives of `format`.
- [#116](https://github.com/nrepl/neorepl/pull/116): Deprecated vars show struck through, and the functions that are traced or that the debugger stops in underlined.
- [#124](https://github.com/nrepl/neorepl/pull/124), [#127](https://github.com/nrepl/neorepl/pull/127): The `unresolved` and `occurrences` highlight features, both off by default, show the symbols that name nothing, like a typo, and where else the symbol at the cursor is.
- [#112](https://github.com/nrepl/neorepl/pull/112), [#114](https://github.com/nrepl/neorepl/pull/114), [#116](https://github.com/nrepl/neorepl/pull/116): Delimiters and the names a `def` or a `defn` defines have styles of their own, `delimiter` and `definition`, and the `delimiters` setting dims the delimiters or colors them by how deep they're nested.
- [#111](https://github.com/nrepl/neorepl/pull/111), [#116](https://github.com/nrepl/neorepl/pull/116): What an evaluation prints to stdout has a style of its own, `out`, and the code `,doc`, `,source` and `,macroexpand` print is highlighted as the input is.
- [#117](https://github.com/nrepl/neorepl/pull/117), [#120](https://github.com/nrepl/neorepl/pull/120), [#123](https://github.com/nrepl/neorepl/pull/123), [#125](https://github.com/nrepl/neorepl/pull/125): The REPL edits by form, with Emacs's keys and in vi's command mode:
  - C-M-f, C-M-b, C-M-u and C-M-d move by form, and C-M-k kills the one after the cursor.
  - paredit's slurp and barf, forward and backward, splice, raise, wrap, split, join and transpose.
  - M-; puts `#_` in front of the form at the cursor, or takes it away.
- [#118](https://github.com/nrepl/neorepl/pull/118), [#131](https://github.com/nrepl/neorepl/pull/131): The REPL closes parentheses, brackets, braces and quotes as they're typed, steps over a closer that's there and deletes an empty pair whole, and Enter before the closers it put in goes on to a new line, unless the `autopair` setting is off.
- [#131](https://github.com/nrepl/neorepl/pull/131): M-Enter goes on to a new line where Enter would evaluate.
- [#121](https://github.com/nrepl/neorepl/pull/121), [#126](https://github.com/nrepl/neorepl/pull/126): TAB completes the REPL's commands and what they take, a command's argument and what it does show under the input, and `,keys` lists the REPL's keys and the line editor's worth knowing.

### Changes

- [#105](https://github.com/nrepl/neorepl/issues/105), [#132](https://github.com/nrepl/neorepl/pull/132), [#133](https://github.com/nrepl/neorepl/pull/133): `neorepl reload`, `,reload` and the MCP tool reload what changed with clj-reload, as `eval --reload` does, so they keep what `defonce` defined and leave alone the namespaces nothing loaded.
  - `--all`, `all` for the MCP tool, reloads everything, loaded before or not, and `--clear` forgets what's loaded first, so that it all loads anew.
  - `--with tools.namespace` and the REPL's `reload-tool` setting reload the way they did.
  - With cider-nrepl 0.65 it's the one `cider/reload` op, which names the namespaces. Before it clj-reload says how many, not which: `count` in edn and JSON, with `reloaded` only when they're named.
- [#133](https://github.com/nrepl/neorepl/pull/133), [#136](https://github.com/nrepl/neorepl/pull/136): Jack-in brings cider-nrepl 0.65.0, which has the `cider/reload` op.
- [#116](https://github.com/nrepl/neorepl/pull/116): Input stays highlighted, with arglists and undo, up to 10000 characters, where JLine's own limit is 1000.

### Bug fixes

- [#113](https://github.com/nrepl/neorepl/pull/113): A form `#_` discards shows as discarded in the REPL, all of it, not only the `#_` before it.
- [#119](https://github.com/nrepl/neorepl/pull/119): The REPL waits until the server has it as its debugger's client before going on, where a breakpoint reached first failed with "Debugger not initialized!", or waited on the client before.
- [#119](https://github.com/nrepl/neorepl/pull/119): `,break` and `,unbreak` leave a function at the line it's defined at on babashka, where each of them moved it up a line, until `,break` couldn't find it and calling it waited for good.
- [#134](https://github.com/nrepl/neorepl/pull/134): A breakpoint waiting on a thread of its own goes on when the REPL exits, where now and then the server closed the debugger's session first and it waited for good.
- [#138](https://github.com/nrepl/neorepl/pull/138): Ctrl-C typed as soon as the debugger's prompt shows quits the evaluation, where it could come too early to be a key and left the REPL waiting.
- [#129](https://github.com/nrepl/neorepl/pull/129): With an emoji before the cursor, the arglists under the input, C-x C-d and its like, and a new line's indentation go by where the cursor is, not two characters before it.

## 0.6.0 (2026-11-28)

Errors made easy (to fix).

### Features

- [#89](https://github.com/nrepl/neorepl/pull/89): neorepl installs as a Clojure CLI tool, from git, with `clojure -Ttools install-latest :lib io.github.nrepl/neorepl :as neorepl`, and each command is a function of the tool, as in `clojure -Tneorepl repl`.
- [#90](https://github.com/nrepl/neorepl/pull/90): `neorepl apropos --tooling` and the REPL's `tooling` setting keep the namespaces of nREPL, cider-nrepl and its libraries in apropos, and, for the setting, in the namespace browser's list of every namespace.
- [#93](https://github.com/nrepl/neorepl/pull/93): The REPL follows an error with what to try: for code naming something that isn't there, the name marked in the input and the requires, imports and corrected names that could fix it, numbered for `,fix N`, and for the first few other errors, `,pst` and `,stacktrace`, which the `hints` setting turns off.
- [#94](https://github.com/nrepl/neorepl/pull/94): `,break` has a function stop at each step, through cider-nrepl's debugger, as `#dbg` in the input does, with CIDER's keys at each breakpoint, `,breaks` to list what stops and `,unbreak` to take it out.
- [#95](https://github.com/nrepl/neorepl/pull/95): Other errors in the REPL get what they say past their message: an ex-info's data as fields, the arglists of a function called with the wrong number of arguments, what the commonest errors tend to mean, and the line of the project's code they came from.
- [#96](https://github.com/nrepl/neorepl/pull/96): `neorepl eval` and the MCP `eval` tool follow an error about a name that isn't there with the fixes to try, which `--format edn` and `json` and the tool's structured content have as `suggestions`, each with the code to evaluate for it.
- [#97](https://github.com/nrepl/neorepl/pull/97): `,debug` runs the input that failed last again, stopping where it throws, with the locals, and what the REPL instrumented runs as it is again once it exits, rather than leaving breakpoints no one answers.
- [#98](https://github.com/nrepl/neorepl/pull/98): A breakpoint on a thread of its own, like an HTTP handler's, waits with a note above the prompt, rather than going on, until `,stop` goes to it.
- [#99](https://github.com/nrepl/neorepl/pull/99): `,break-at FILE LINE` has what starts at a line of a file stop at each step, in a method or a `def` too, and `,unbreak-at` takes the line out.

### Changes

- [#84](https://github.com/nrepl/neorepl/pull/84): Locations in text, as `where`, `refs`, `deps` and `check` print them, are relative to the directory neorepl runs in, when they're in it.
- [#85](https://github.com/nrepl/neorepl/pull/85): The profile summary fits in a terminal, without the columns only CIDER's inspector needs.
- [#85](https://github.com/nrepl/neorepl/pull/85): `neorepl profile --format edn` and `json` give the summary as a list of maps, one for each function, rather than the text table.
- [#87](https://github.com/nrepl/neorepl/pull/87): Jack-in brings cider-nrepl 0.64.1, whose reloads point the aliases and refers on the namespaces they make anew at the new ones, and keep the session in its namespace, which neorepl now does itself only for an older cider-nrepl.
- [#90](https://github.com/nrepl/neorepl/pull/90): `,ns` takes the namespaces whose sources are under the directory the server runs in for the project's, as CIDER does, where it took any whose source wasn't in a jar, git and `:local/root` dependencies' too.
- [#90](https://github.com/nrepl/neorepl/pull/90): `,apropos`, `neorepl apropos` and the namespace browser's list of every namespace leave out the REPL tooling's: nREPL's, cider-nrepl's and those of the libraries cider-nrepl uses, like compliment and orchard, unless their sources are the project's, as they are when one of them is the project.
- [#91](https://github.com/nrepl/neorepl/pull/91): `,apropos` and C-x C-a fit what they list to the terminal: a name longer than a third of its width gets its doc on the next line, and the docs are cut to fit.

### Bug fixes

- [#87](https://github.com/nrepl/neorepl/pull/87): `,reload` leaves `*1` as it was, rather than setting it to the REPL's namespace.
- [#94](https://github.com/nrepl/neorepl/pull/94): Ctrl-C stops code that won't stop on JDK 20 and later in the servers `neorepl server` starts for the Clojure CLI and Leiningen, which get `-Djdk.attach.allowAttachSelf` for nREPL's agent.
- [#100](https://github.com/nrepl/neorepl/pull/100): Each form of code evaluated together, as `eval -f` and pasted input are, gets the line and column it starts at, so the errors, stack frames and definitions of the forms after the first point at them rather than somewhere above.

## 0.5.1 (2026-11-05)

Spec examples with cider-nrepl.

### Bug fixes

- [#81](https://github.com/nrepl/neorepl/pull/81): `x` in the spec browser shows an example with cider-nrepl, rather than saying there's no such spec.

## 0.5.0 (2026-11-05)

CIDER in a terminal.

### Features

- [#45](https://github.com/nrepl/neorepl/pull/45): The REPL shows the delimiter that pairs with the one at the cursor, and a closer that pairs with nothing, or with the wrong kind, in red, rather than JLine moving the cursor to the opener for half a second.
- [#48](https://github.com/nrepl/neorepl/pull/48): The REPL says when the server it started runs another cider-nrepl than the one jack-in adds, as when a Leiningen project's `:plugins` or `~/.lein/profiles.clj` has one.
- [#49](https://github.com/nrepl/neorepl/pull/49): The REPL takes readline's settings from `~/.inputrc`, or the file `$INPUTRC` names, so `set editing-mode vi` there picks the vi keymap, and `$if neorepl` holds what's for neorepl alone.
- [#50](https://github.com/nrepl/neorepl/pull/50): The completion menu shows a candidate's namespace next to its type, unless the candidate names it already.
- [#51](https://github.com/nrepl/neorepl/pull/51): Enter in an unfinished form starts a line indented for it, the way cljfmt indents by default.
- [#52](https://github.com/nrepl/neorepl/pull/52): The REPL highlights its commands as they're typed, `,doc` and the like, and a command name that isn't one in red.
- [#53](https://github.com/nrepl/neorepl/pull/53): C-x C-e in the REPL opens what's typed in `$EDITOR` and brings back what's saved, and `,edit` without a name opens the current namespace's file.
- [#55](https://github.com/nrepl/neorepl/pull/55): `neorepl refs` lists the functions that use a var, or with `--deps`, the ones it uses, as `,refs` and `,deps` do in the REPL and the `refs` tool does for MCP, with cider-nrepl.
- [#59](https://github.com/nrepl/neorepl/pull/59): `neorepl eval --ns NS` evaluates in a namespace, loading it first unless it's there, and leaves the session in its own, as the MCP `eval` tool's `ns` does.
- [#59](https://github.com/nrepl/neorepl/pull/59): `neorepl eval -f FILE --line N:COL` evaluates only the top-level form at that spot, in the file's namespace, after its `ns` form, and with `-` takes FILE's text from standard input, so an editor can evaluate the form at the cursor in a buffer it hasn't saved.
- [#59](https://github.com/nrepl/neorepl/pull/59): `doc/editors.md` sets up Neovim, Emacs and Helix to evaluate in neorepl, with the REPL beside them.
- [#60](https://github.com/nrepl/neorepl/pull/60): Eldoc shows under the input, wherever the cursor is, with the parameter the argument at the cursor goes into in bold and the arglists that can't take that many arguments faint.
- [#60](https://github.com/nrepl/neorepl/pull/60): Eldoc matches the arguments of macros and special forms by their shape, so in `defn` a docstring goes to `doc-string?` and a map after it to `attr-map?`.
- [#64](https://github.com/nrepl/neorepl/pull/64): `neorepl eval --reload`, and the MCP eval tool's `reload`, reload the namespaces whose files changed before evaluating, with cider-nrepl's clj-reload, which keeps what `defonce` defined, and don't evaluate when that fails.
- [#64](https://github.com/nrepl/neorepl/pull/64): `,autoreload` has the REPL reload what changed before each evaluation, and before `,test`, `,inspect` and `,ns`.
- [#65](https://github.com/nrepl/neorepl/pull/65): `,ns` without a name browses the namespaces, the project's or every loaded one, filtering them as their names are typed, and their public vars and docs, switching to a namespace or opening a var in `$EDITOR`.
- [#66](https://github.com/nrepl/neorepl/pull/66): `,spec` browses the specs, filtering them as their names are typed, a spec's form with the specs it names to go to, and examples generated from it.
- [#69](https://github.com/nrepl/neorepl/pull/69): The REPL shows what the server's own threads print, like a web server's handlers, above the prompt, with nREPL 1.5 or later and babashka.
- [#71](https://github.com/nrepl/neorepl/pull/71): The REPL shows the values sent to `tap>` above the prompt, and `,tap` opens the last one in the inspector, with cider-nrepl 0.64 or later.
- [#70](https://github.com/nrepl/neorepl/pull/70): `neorepl profile` and `,profile` time every call of the functions named, or of a namespace's, and show what was measured, with `unprofile` to stop and `--clear`, or `,profile-clear`, to start over, on cider-nrepl's profiler.
- [#74](https://github.com/nrepl/neorepl/pull/74): `,set` lists the REPL's settings and turns them on or off, C-x C-h and C-x C-q toggle eldoc and quiet, and `~/.config/neorepl/config.edn` says what they start as.
- [#75](https://github.com/nrepl/neorepl/pull/75): The REPL's `pretty` setting, on C-x C-p, prints values pretty or plain, and `print-length` and `print-level` limit how much of them it shows.
- [#77](https://github.com/nrepl/neorepl/pull/77): C-x Enter in the REPL evaluates only the form at the cursor, or the one right before it, and brings back what's typed, with the cursor where it was.
- [#77](https://github.com/nrepl/neorepl/pull/77): The REPL's prompt shows whether the last evaluation worked, and how long it took, at its right, unless the `outcome` setting's off.

### Changes

- [#63](https://github.com/nrepl/neorepl/pull/63): neorepl takes babashka 1.13.227 or newer, which has the JLine and socket classes it went without, and a test failure on a babashka server from 1.13.227 keeps its own file, as one in a helper does.
- [#60](https://github.com/nrepl/neorepl/pull/60): Eldoc looks names up in the background, so typing no longer waits up to half a second on the server for a function it hasn't looked up yet.
- [#45](https://github.com/nrepl/neorepl/pull/45): The REPL shows more of what reads like a special form as one: the forms macros expand into, like `let*`, and the defining, binding and threading macros, `deftest`, `->` and `with-open` among them.

### Bug fixes

- [#54](https://github.com/nrepl/neorepl/pull/54): `neorepl mcp` sends a session's evaluations one at a time, so cancelling one no longer has nREPL drop the calls queued behind it, and a call cancelled while it waits is never sent.
- [#56](https://github.com/nrepl/neorepl/pull/56): A ClojureScript test's error outside an assertion shows up at the test's line, rather than at line `NaN`.
- [#56](https://github.com/nrepl/neorepl/pull/56): Running a ClojureScript namespace's tests, or switching to them with `,ns`, from the namespace they test no longer fails on piggieback as a circular dependency, and `,ns` loading a namespace no longer leaves a `nil` in `*2`.
- [#58](https://github.com/nrepl/neorepl/pull/58): Lookups take an empty list in a server's answer for the nil it stands for, so `doc` no longer prints `[]` for what nbb doesn't find, and `doc` and `where` no longer fail on a var made with `intern` without cider-nrepl.
- [#58](https://github.com/nrepl/neorepl/pull/58): Code that throws on nbb fails the evaluation, which nbb's server says only with an `:ex`, so `neorepl eval` exits 1 and the MCP `eval` tool reports an error.
- [#58](https://github.com/nrepl/neorepl/pull/58): `source`, `macroexpand` and `apropos` work on Basilisp.
- [#58](https://github.com/nrepl/neorepl/pull/58): `,ns` switches namespaces on nbb, whose server takes no notice of `in-ns`.
- [#67](https://github.com/nrepl/neorepl/pull/67): `neorepl server` says the server's up once its port file is there, rather than as nREPL says where it listens, before writing the file, so a command run right after finds it.
- [#70](https://github.com/nrepl/neorepl/pull/70): `neorepl untrace` and `,untrace` leave alone the functions the server's own tools call, which untracing traced first, taking the server down.
- [#74](https://github.com/nrepl/neorepl/pull/74): A reload right after jack-in, by `,autoreload` or `neorepl eval --reload`, waits for the one jack-in starts in the background, rather than racing it.

## 0.4.1 (2026-10-31)

Catching up with cider-nrepl 0.64.

### Features

- [#40](https://github.com/nrepl/neorepl/pull/40): `,trace` shows a traced call that throws, as `└─✗` and the exception, with an orchard that sends it.

### Changes

- [#41](https://github.com/nrepl/neorepl/pull/41): Jack-in brings cider-nrepl 0.64.0, with which `neorepl test` shows what the tests print, and ClojureScript tests run on shadow-cljs.
- [#40](https://github.com/nrepl/neorepl/pull/40): The REPL takes its trace subscription without waiting for its `done`, which cider-nrepl is to send when the subscription ends, rather than straight away.

### Bug fixes

- [#39](https://github.com/nrepl/neorepl/pull/39): `doc` of a Java class or member lays its Javadoc out with its lists, tables and code blocks, and entities like `&#92;` spelled out, where tables used to come out as runs of blank lines.

## 0.4.0 (2026-10-24)

The REPL, round two.

### Features

- [#17](https://github.com/nrepl/neorepl/pull/17): `,trace` and `neorepl trace` trace functions, or whole namespaces, with cider-nrepl, and the REPL shows calls from other threads too.
- [#18](https://github.com/nrepl/neorepl/pull/18): `,ns` switches namespaces, loading the one named if it isn't yet, and lists the project's loaded namespaces without a name.
- [#23](https://github.com/nrepl/neorepl/pull/23): `,sessions` lists the named sessions and switches the REPL into one, such as an agent's, with `,sessions -` going back and the session's name in the prompt.
- [#24](https://github.com/nrepl/neorepl/pull/24): `d` in the full-screen inspector, and `neorepl inspect --def NAME`, define what's being inspected as a var in the session's namespace.
- [#28](https://github.com/nrepl/neorepl/pull/28): `--session` has the CLI's lookups, and `session` the MCP tools', look things up as a session sees them, in its language and namespace.
- [#32](https://github.com/nrepl/neorepl/pull/32): C-x C-s in the REPL shows the source of what's at the cursor, and C-x C-a the vars whose names have it in them, as rebel-readline does.

### Changes

- [#26](https://github.com/nrepl/neorepl/pull/26): The MCP tools use the session called `agent` unless a call names another, the one the skill has agents use with the CLI, rather than `default`.
- [#26](https://github.com/nrepl/neorepl/pull/26): `neorepl mcp --max-output` cuts what an evaluation prints and returns as a whole, not only each value and stream.
- [#29](https://github.com/nrepl/neorepl/pull/29): Test failures show their files relative to the directory neorepl runs in, when they're in it.
- [#34](https://github.com/nrepl/neorepl/pull/34): The help fits in 80 columns, the options' descriptions wrapping under one another.
- [#34](https://github.com/nrepl/neorepl/pull/34): `neorepl complete` exits 1 when nothing completes, saying so, or with a `not-found` result in edn and json rather than an empty list, as `apropos` does when nothing matches.

### Bug fixes

- [#20](https://github.com/nrepl/neorepl/pull/20): Interrupting an evaluation the moment it's sent, with Ctrl-C, `--timeout` or an MCP cancellation, no longer fails because the server hasn't started running it yet.
- [#21](https://github.com/nrepl/neorepl/pull/21): The REPL no longer shows what an interrupted evaluation prints or returns after the next one starts, like the report of a `,test` run that clojure.test finished despite the Ctrl-C.
- [#25](https://github.com/nrepl/neorepl/pull/25): `--timeout`, Ctrl-C and MCP cancellations stop the forms after the one they interrupt, which used to run anyway, and piggieback evaluates every form of an eval, rather than only the first, since the forms now go to the server one at a time.
- [#25](https://github.com/nrepl/neorepl/pull/25): A ClojureScript exception on shadow-cljs fails the evaluation, with exit status 1 and an MCP error, instead of passing as the value `:repl/exception!`.
- [#25](https://github.com/nrepl/neorepl/pull/25): A read from `*in*` no longer keeps `neorepl eval` waiting past `--timeout`.
- [#25](https://github.com/nrepl/neorepl/pull/25): Output on stderr that doesn't end its line no longer runs into the value or the prompt after it.
- [#26](https://github.com/nrepl/neorepl/pull/26): The MCP `pst` and `apropos` tools return an object as structured content, which the official MCP SDK insists on, rather than a list.
- [#26](https://github.com/nrepl/neorepl/pull/26): Code that reads `*in*` through the MCP tools gets end of input, instead of the next message the agent sends.
- [#26](https://github.com/nrepl/neorepl/pull/26): The MCP `reload` tool gives up once its time is up, so a namespace that never finishes loading can't keep the call, or `neorepl mcp` ending, waiting for good.
- [#26](https://github.com/nrepl/neorepl/pull/26): `neorepl mcp` checks a call's arguments against its tool's schema, and answers a line it can't read with a parse error, where an id past a long, for one, used to end it.
- [#26](https://github.com/nrepl/neorepl/pull/26): `neorepl mcp` reconnects on the first call after its nREPL server restarts, which used to fail.
- [#26](https://github.com/nrepl/neorepl/pull/26): The MCP `ports` tool says there are no port files, rather than failing.
- [#27](https://github.com/nrepl/neorepl/pull/27): Connecting to a host that doesn't answer gives up after 10 seconds, rather than after a minute or more.
- [#27](https://github.com/nrepl/neorepl/pull/27): An evaluation on Linux no longer waits 40ms on the server's socket, nor 40ms a form for several, with neorepl on the JVM.
- [#28](https://github.com/nrepl/neorepl/pull/28): `source`, and `doc` and `macroexpand` without cider-nrepl, work from a namespace that doesn't refer `clojure.core`, like one `in-ns` made.
- [#28](https://github.com/nrepl/neorepl/pull/28): `doc`, and the REPL's arglists, cover Java methods, fields and classes with cider-nrepl, with their Javadoc as text, and `doc` of a namespace names it once.
- [#28](https://github.com/nrepl/neorepl/pull/28): `source` reads a definition from where cider-nrepl or nREPL say it is, so it finds those in a file loaded from outside the classpath, and in ClojureScript.
- [#28](https://github.com/nrepl/neorepl/pull/28): `,macroexpand` with cider-nrepl no longer replaces the session's `*1`.
- [#29](https://github.com/nrepl/neorepl/pull/29): A whole-project `neorepl test` with cider-nrepl says which of the project's namespaces don't load, where it used to wait for good, and a test namespace that doesn't load says so, every run.
- [#29](https://github.com/nrepl/neorepl/pull/29): A test error's location is its test's, rather than the file of the frame that threw with the test's line, and on babashka every failure's is.
- [#29](https://github.com/nrepl/neorepl/pull/29): `neorepl test --timeout` covers loading the tests too, and running out of time there exits 124, rather than 3.
- [#29](https://github.com/nrepl/neorepl/pull/29): `neorepl test` of a namespace without tests says so and exits 1, rather than passing.
- [#30](https://github.com/nrepl/neorepl/pull/30): Symbols that start with a dash, like `->` and `-main`, are arguments to `doc`, `where` and the other lookups, rather than unknown options.
- [#30](https://github.com/nrepl/neorepl/pull/30): `--format edn` and `json` have failures too, like no server to talk to or a usage mistake, as their status and message, where stdout used to be empty.
- [#30](https://github.com/nrepl/neorepl/pull/30): A named session the server lost, as when it restarts, says so: where a new one takes its place, on stderr or in the MCP result, and where it doesn't, like `pst` and `sessions close`.
- [#30](https://github.com/nrepl/neorepl/pull/30): A timeout while an evaluation from before still runs in the session says so, rather than that interrupting failed.
- [#30](https://github.com/nrepl/neorepl/pull/30): `eval -f`, `load` and the MCP `load` tool check a file's delimiters first, saying where they don't balance rather than the reader's `REPL:9:1`, and say when a file can't be read.
- [#30](https://github.com/nrepl/neorepl/pull/30): A namespace that isn't there, a regex that doesn't parse and inspected code that throws get a message saying so, rather than the server's exception.
- [#31](https://github.com/nrepl/neorepl/pull/31): `pst` and `,stacktrace` show the frames that matter on every server: without cider-nrepl, not the REPL's own, and with it and babashka, not hiding a REPL's functions as duplicates, nor showing babashka's cider-nrepl frames.
- [#31](https://github.com/nrepl/neorepl/pull/31): `reload` recovers from a namespace whose file is gone, which cider-nrepl kept trying to reload until it restarted.
- [#31](https://github.com/nrepl/neorepl/pull/31): `,trace` and `neorepl trace` won't trace what the server's own tools call, like `clojure.core/map`, which took the server down.
- [#32](https://github.com/nrepl/neorepl/pull/32): What another thread prints without ending its line shows up above the prompt, rather than once the line is done or stuck to the start of the next value.
- [#32](https://github.com/nrepl/neorepl/pull/32): Ctrl-R and Ctrl-S show the history search's prompt, which eldoc's tip used to hide.
- [#32](https://github.com/nrepl/neorepl/pull/32): `,stacktrace` stays open on a frame it can't open, saying why, and comes back after the editor exits, rather than leaving for the prompt either way.
- [#32](https://github.com/nrepl/neorepl/pull/32): `,edit`, and opening a frame in `,stacktrace`, open a definition in a jar as a copy, rather than saying they can't.
- [#32](https://github.com/nrepl/neorepl/pull/32): What's typed while an evaluation or a command like `,reload` runs shows up at the next prompt only, rather than in its output too.
- [#32](https://github.com/nrepl/neorepl/pull/32): The REPL without a line editor leaves out the inspector's `[N]` marks, which only the full-screen inspector has a use for.
- [#32](https://github.com/nrepl/neorepl/pull/32): The REPL without a line editor says what a Ctrl-C did on the line after the `^C` the terminal shows, rather than right after it.
- [#32](https://github.com/nrepl/neorepl/pull/32): The arglists eldoc shows after the cursor get cut to fit the line, rather than wrapping onto the lines below it.
- [#32](https://github.com/nrepl/neorepl/pull/32): `NO_COLOR` takes the color out of the completion menu too.
- [#33](https://github.com/nrepl/neorepl/pull/33): Starting a server says when the build tool it takes isn't installed, rather than passing on the shell's `exec: lein: not found`.
- [#33](https://github.com/nrepl/neorepl/pull/33): A port file pointing at something that isn't an nREPL server gets given up on after 3 seconds, rather than 10.
- [#33](https://github.com/nrepl/neorepl/pull/33): The REPL's `--tool` connects only to a server that tool started, going by its port file, rather than to whatever server is up, and `neorepl server` starts a shadow-cljs server next to a Clojure one, and the other way around.
- [#33](https://github.com/nrepl/neorepl/pull/33): A server neorepl started that dies says how it ended, and takes the port file it leaves behind with it, rather than leaving it to point at nothing.
- [#33](https://github.com/nrepl/neorepl/pull/33): Ctrl-C while a server starts no longer has neorepl say the server ended before it started.
- [#33](https://github.com/nrepl/neorepl/pull/33): The REPL in a project inside another one says when it's using the other project's server, its own having none, which it used to without a word.
- [#36](https://github.com/nrepl/neorepl/pull/36): Eldoc shows a special form's whole shape, like `(if test then else?)`, which used to lose its first word once the arguments were being typed.

## 0.3.0 (2026-10-17)

Coding agents.

### Features

- [#16](https://github.com/nrepl/neorepl/pull/16): `doc/agents.md` says how to set up the skill and `neorepl mcp` with Claude Code, Codex, Gemini CLI, Cursor and VS Code.
- [#14](https://github.com/nrepl/neorepl/pull/14): A skill, `skills/neorepl/SKILL.md`, teaches coding agents to check, load, test and debug Clojure code with the CLI.
- [#13](https://github.com/nrepl/neorepl/pull/13): `neorepl check --fix`, and the MCP `check` tool's `fix`, repair unbalanced delimiters from the indentation, as parinfer's indent mode does.
- [#12](https://github.com/nrepl/neorepl/pull/12): `neorepl mcp` serves MCP on stdio for coding agents, with a curated set of tools that share the CLI's named sessions.

## 0.2.0 (2026-10-16)

Tests and inspection.

### Features

- [#11](https://github.com/nrepl/neorepl/pull/11): `,stacktrace` inspects the selected cause, or its ex-data, with cider-nrepl.
- [#10](https://github.com/nrepl/neorepl/pull/10): `,inspect` pages big collections a screenful at a time.
- [#9](https://github.com/nrepl/neorepl/pull/9): `,stacktrace` in the REPL shows the errors of the last test run, until an evaluation fails.
- [#8](https://github.com/nrepl/neorepl/pull/8): `neorepl test` and `,test` run ClojureScript tests in a session in ClojureScript, through cider-nrepl and piggieback.
- [#7](https://github.com/nrepl/neorepl/pull/7): `neorepl test` and `,test` say which namespace they're testing as the tests run, with cider-nrepl 0.63 or later.
- [#6](https://github.com/nrepl/neorepl/pull/6): `neorepl test` and `,test` show the stack trace of each test error.
- [#5](https://github.com/nrepl/neorepl/pull/5): `,stacktrace` in the REPL shows the last error full-screen and opens the source of the frame you pick in your `$EDITOR`.
- [#4](https://github.com/nrepl/neorepl/pull/4): `neorepl inspect`, and `,inspect` in the REPL, show values in cider-nrepl or babashka's inspector, full-screen in the REPL.
- [#3](https://github.com/nrepl/neorepl/pull/3): `neorepl test` and `neorepl retest`, and `,test` and `,retest` in the REPL, run tests through cider-nrepl or babashka's server, or plain `clojure.test` without either.

## 0.1.0 (2026-10-10)

Initial release.

### Features

- An interactive REPL with a line editor: multi-line input, highlighting, completion, the arglists of the function you're calling after the cursor, docs on C-x C-d, pretty printed values, history per project and Ctrl-C that interrupts the evaluation.
- REPL commands the CIDER way: `,doc`, `,source`, `,apropos`, `,macroexpand`, `,pst`, `,where`, `,edit`, `,reload` and `,help`.
- Jack-in: with no server to connect to, the REPL starts one for the project with cider-nrepl, through Leiningen, the Clojure CLI, babashka or shadow-cljs, and stops it when it ends. `neorepl server` starts one that stays up.
- ClojureScript REPLs through shadow-cljs and piggieback, which jack-in adds to deps.edn and Leiningen projects.
- `neorepl eval` and `neorepl load`, with sessions that carry `*ns*`, `*1` and `*e` from one call to the next, `--format edn` and `json`, `--timeout` and `--max-output`.
- `neorepl doc`, `source`, `apropos`, `complete`, `macroexpand`, `where`, `reload`, `pst`, `interrupt`, `sessions` and `ports`.
- `neorepl check`, which finds unbalanced delimiters without a server.
- Runs on the JVM (Java 17+, Clojure 1.10+) and on babashka 1.13.225+.
