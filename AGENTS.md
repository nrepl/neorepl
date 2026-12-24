# Working on neorepl

This is for agents working on neorepl itself. To use neorepl from an agent,
see [doc/agents.md](doc/agents.md) and the skill in
[skills/neorepl/SKILL.md](skills/neorepl/SKILL.md).

## Where things are

[PLAN.md](PLAN.md) has the design, the milestones and, under "What we
verified", what real servers actually do, with a gotcha for every surprise.
Read the part that covers a feature before changing it, and add what you
find: the server versions you checked against, what they answered, and the
upstream issue if there is one. The open questions at the end track the
issues filed upstream.

`src/neorepl`:

- `main.clj`: the command line: the table of commands, the help and what
  `neorepl` exits with. The commands and their help are under `commands`:
  `code.clj` has the ones that run code in a session (`eval`, `load`,
  `test`, `retest`, `inspect`, `interrupt`, `sessions`), `lookup.clj` the ones that
  ask about code (`doc`, `source`, `refs`, `reload`, `trace` and so on),
  `servers.clj` has `ports`, `server` and `repl`, `check.clj` has `check`,
  and `watch.clj` is `test --watch`. `command.clj` has what they share: the common options,
  connecting, and reporting a result in the format asked for.
- `repl.clj`: the REPL, with the line editor on a terminal and plain lines
  elsewhere. Under `repl`, `breakpoints.clj` has the commands that have the
  debugger stop somewhere, and `open.clj` opens things in the user's editor.
  `editor.cljc` is the line editor, and the only namespace that touches
  JLine.
- `nrepl.clj`: the client on top of `nrepl.core`'s transports, one reader
  thread per connection handing responses to the handler for their id.
- `evaluation.clj`: following an eval's responses, stdin and interrupts.
- `nrepl`: everything else asked of a server, a namespace for each kind
  of thing: `symbols.clj` (info, source, references, completion, apropos,
  macroexpansion), `errors.clj`, `tests.clj`, `reload.clj`,
  `namespaces.clj`, `inspect.clj`, `trace.clj`, `profile.clj`, `debug.clj`
  and `specs.clj`. `ops.clj` has what they share: asking a server,
  evaluating code outside the user's sessions, and `::failed`. A namespace
  there requires the ones it builds on, never the other way round, and
  `ops.clj` requires none of them. `javadoc.clj` turns a Javadoc's
  HTML into text.
- `watch.clj` notices that the project's files changed.
- `lookups.clj` is what the commands and the REPL share, `render.clj`
  turns it into text, and `hints.clj` finds what could fix an error.
- `mcp.clj`: the MCP server, over the same features as the commands.
- `inspector.clj`, `stacktrace.clj`, `ns_browser.clj`, `spec_browser.clj` and
  `browser.clj`: the full-screen views. `debugger.clj` is the REPL's side of
  cider-nrepl's debugger.
- `js_stack.clj`: the frames of a ClojureScript error, from the JavaScript
  stack and the compiler's source maps.
- `lexer.clj`: tells finished forms from unfinished ones and classifies
  tokens. It doesn't read code, on purpose. `repair.clj` fixes delimiters
  from indentation, and `paredit.clj` has the edits that move them.
- `jack_in.clj`, `discovery.clj`, `sessions.clj`, `settings.clj`,
  `shutdown.clj`, `cli.clj`, `json.clj`, `xdg.clj`: starting servers,
  finding them, named sessions, the REPL's settings and its config file,
  cleaning up on exit, and the small parts done without libraries.
- `theme.clj`: the styles there are and the themes, as data. `editor.cljc`
  turns them into JLine's.
- `tool.cljc`: neorepl as a Clojure CLI tool, a function for each command,
  which `clojure -T` calls with a map.

`site` is [neorepl's site](https://nrepl.github.io/neorepl/), built with
Hugo. Its `content/docs` is the manual, a page for each part of neorepl, and
the README only has the essentials and links there. A change to what a
command, a key or a setting does goes in the manual's page for it.
`site/casts` has the recordings and the script that makes them, the README's
GIF included, which takes [agg](https://github.com/asciinema/agg). `hugo
server` in `site` previews the site. CI builds it with `--panicOnWarning`,
so a warning there is a failed deploy.

## Running things

```shell
bb test                          # on babashka
bb test neorepl.repl-test        # just these namespaces
bb test:jvm                      # on the JVM, Clojure 1.12
bb test:jvm :1.10                # or :1.11
clojure -M:test neorepl.repl-test  # just these namespaces, on the JVM
bb test:integration              # against real servers, on babashka
bb test:integration:jvm          # and on the JVM
clj-kondo --lint src test integration build build.clj
clojure -T:build jar             # the library's jar, for Clojars
clojure -T:build uber            # the uberjar a release carries
```

Run both runtimes before pushing. CI runs the JVM on Java 17, 21 and 25 with
Clojure 1.10 to 1.12, and bb 1.13.227 and the latest, on Linux, macOS and
Windows.

The tests run against an in-process nREPL server from
`test/neorepl/test_server.clj`, with fakes for the cider-nrepl ops (the tests
under `nrepl` are in `test/neorepl/nrepl`, a file for each namespace, and
`ops_test.clj` has the shared part's and the ones that take a server with
cider-nrepl's ops ahead of nREPL's), and
`test/orchard/namespace.clj` stands in for orchard. On bb they start servers
with the `bb` on the PATH, so putting another build first on the PATH tests
that one. `skill-test` and `agents-doc-test` run every command the skill and
doc/agents.md show with `--help`, so renaming a command or option means
updating them too.

A few things in the tests break in ways that look unrelated to the change:

- A new setting widens the columns of the `,set` listing, which
  `render_test.clj` and `repl_test.clj` compare exactly.
- A new style goes in `theme/terminal`, which is also the list of the styles
  `:colors` takes, in `palette`, so the themes have a color for it, and in
  the table of styles in `site/content/docs/repl.md`.
- JLine only writes what changed from the style before, so a color shows up
  as `33;22m` as often as `33m`. Tests of the line editor's output match
  colors with a regex like `\u001b\[33[;0-9]*m`.

Some CI jobs fail now and then without anything being wrong: `kill-test`
timing out on bb 1.13.227 on macOS, a lookup or a server's start outlasting
its wait in the integration jobs on Windows, and macOS jobs cancelled before
they start, when GitHub has no runner for them. Rerun the failed jobs once
before believing them. The source lookups timing out on bb were babashka
downloading its own dependencies the first time it's asked for a built-in
var's source, which the workflow has it do before the tests now.

The test runner helps tell which it is. A test that runs for five minutes,
or a namespace's fixtures for ten, is taken for hung: it prints what the
runs of neorepl it was waiting for had printed, and every thread's stack.
And a failure comes with what the run of neorepl before it exited with and
printed to stderr, as `test-server/run-in` keeps it. When a flake shows up
again with that in the log, fix it or add what it said here.

`kill-test` did, on bb 1.13.227 on macOS: the eval after the kill printed its
value, `1`, and then timed out after 5 seconds, as did interrupting it. So
the session was free again, and what went missing was the server's `done`,
which makes a slow machine an unlikely cause.

On bb, `SocketException` traces from `nREPL-session` show up in the test
output. They're [babashka#2227](https://github.com/babashka/babashka/issues/2227),
not a failure.

## Rules the code keeps to

- The same source runs on the JVM and on babashka 1.13.227+. That means no
  `gen-class` or AOT in `src` (the uberjar's main class is in `build`, and
  only `build.clj` compiles anything), `reify` only of interfaces bb has, and only the JLine
  classes bb exposes (PLAN.md lists them). Before using a class, check that
  the oldest supported bb has it. Where the runtimes differ, `.cljc` with
  `:bb` and `:clj` reader conditionals, as in `editor.cljc`.
- Clojure 1.10 APIs only, so no `parse-long`, `update-vals` and friends:
  in-process mode runs this code inside the project's JVM.
- The runtime dependencies are Clojure, nREPL and JLine, all of which bb
  ships. No new ones: CLI parsing and JSON are done by hand for that reason.
- The client is thin. A feature uses cider-nrepl's op when there is one,
  nREPL's built-in op next, and evaluating code last. Code neorepl evaluates
  runs outside the user's sessions, so `*1` and `*e` stay put, and qualifies
  everything (`clojure.core/require`), since the session can be in a
  namespace that doesn't refer `clojure.core`. ClojureScript needs reader
  conditionals there, as its `require` only works unqualified.
- Without a terminal there's no line editor and no ANSI, only plain text,
  edn or JSON.
- Windows: output ends lines with `\r\n` (the tests compare through `lf`),
  and there's no SIGTERM.
- What the commands exit with, what they print with `--format edn` and
  `json`, and the MCP tools and their arguments are a contract, the manual's
  Scripting page: a command prints one map with a `status`, `ok` exactly
  when it exits with 0. Keys, commands and statuses for failures can be
  added, and nothing there gets renamed, removed or a new type.
  `contract-test` and the tools' table in `mcp_test.clj` check it.
- Every behaviour change gets a test, on both runtimes.

## Real servers

The fakes behave like today's cider-nrepl, which says nothing about the next
one, so anything that depends on a server gets checked against real ones:
nREPL with cider-nrepl (`neorepl server` jacks one in), `bb nrepl-server`,
shadow-cljs, piggieback with Node, nbb and Basilisp. Write down the versions
in PLAN.md.

The integration tests in `integration/` do that for all of them, each in a
project of its own: nREPL with the cider-nrepl jack-in brings, started by
the Clojure CLI and by Leiningen, and the server of the `bb` on the PATH,
in `cljs_servers_test.clj`, ClojureScript sessions on Node, through
piggieback and shadow-cljs, and in `dialects_test.clj`, nbb's and
Basilisp's servers, which jack-in doesn't start, with nbb from npm and
Basilisp in a venv. `servers.clj` starts them. They need the Clojure CLI, Leiningen, Node
and npm, and Python 3. A feature that depends on what a server answers gets
a test there as well as against the fakes. CI also runs
`real_servers_test.clj` and `cljs_servers_test.clj` on Windows, where
jack-in starts the build tools another way, and the first once more with
the Clojure CLI as its PowerShell module.

Before a release, run [proof](https://github.com/nrepl/proof) against
neorepl: `proof proxy` between neorepl and a server, and the `proof serve`
scenarios.

Some behaviour only shows on Linux, like TCP's delayed ACKs (the reason for
`quickack` in `nrepl.clj`) or a write to a closed socket succeeding once. On
macOS, check it in Docker:

```shell
docker run --rm --init -v "$PWD":/neorepl:ro -v /path/to/linux-bb:/bb \
  clojure:temurin-21-tools-deps bash -c '
    apt-get update -qq && apt-get install -y -qq procps >/dev/null
    cp -r /neorepl /tmp/neorepl && cd /tmp/neorepl && PATH=/bb:$PATH bb test'
```

The image has no bb, so mount a Linux build from bb's releases. `--init`
reaps the processes `stop-test` leaves behind, and procps has the `kill` the
jack-in tests use. Working on a copy keeps the container out of the checkout.

## Upstream

A good share of what neorepl works around is a server's bug. When a
workaround goes in, the issue goes in the code next to it and in PLAN.md, so
it can come out once a fixed release is the oldest one supported. Issues
follow the project's template, with the smallest reproduction there is, and
say they came up working on neorepl. babashka's tracker gets a few at a
time, grouped by theme, not a batch.

## Commits, changelog and releases

- One logical change per commit, with a subject saying why. `[Fix #N]` only
  when the commit fixes all of #N, `[#N]` otherwise. A commit never names
  its own PR.
- The CHANGELOG entry goes in the same commit as the change, under
  `main (unreleased)`, starting with a link to the PR:
  `- [#34](https://github.com/nrepl/neorepl/pull/34): The help fits in 80 columns.`
  Open the PR first, then amend the link in.
- PRs get rebase-merged, for a linear history. A change that's only to
  PLAN.md goes straight to main, without a PR.
- [CodeRabbit](https://coderabbit.ai) reviews pull requests, by
  `.coderabbit.yaml`: what to look for in each part of the code, and checks
  for the CHANGELOG entry, tests on both runtimes, the scripting contract
  and new dependencies. A rule added here that a reviewer could check goes
  there too.
- The help fits in 80 columns, which a test checks. Prose in docs,
  docstrings and comments doesn't use `--` as a dash.
- `neorepl.main/version` reads `X.Y.Z-snapshot` between releases. A release
  bumps it and adds the CHANGELOG section in a "Release X.Y.Z" commit, gets
  tagged `vX.Y.Z` with a GitHub release titled "neorepl X.Y.Z" that carries
  that section, and bumps the version to the next snapshot straight after.
  Once the tag's there, the manual's `-M` alias gets its tag and commit.
  The release workflow attaches `neorepl.jar` to the GitHub release. Then
  `clojure -T:build deploy`, from the tag, puts the library on Clojars, with
  `CLOJARS_USERNAME` and `CLOJARS_PASSWORD` set, and the formula in
  [nrepl/homebrew-tap](https://github.com/nrepl/homebrew-tap) gets the new
  jar's URL and `sha256`. The manual's installation page names the version
  on Clojars.
