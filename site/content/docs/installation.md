---
title: Installation
weight: 10
description: Installing neorepl with bbin, Homebrew, as a Clojure CLI tool on the JVM, or as a jar.
---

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
 {:neorepl {:replace-deps {io.github.nrepl/neorepl {:git/tag "v0.7.0" :git/sha "80972a3"}}
            :jvm-opts ["--enable-native-access=ALL-UNNAMED"]
            :main-opts ["-m" "neorepl.main"]}}}
```

```shell
clojure -M:neorepl eval '(+ 1 2)'
```

From 0.7.0 on, each [release](https://github.com/nrepl/neorepl/releases)
also has `neorepl.jar`, with everything neorepl needs in it, for a machine
that has Java 17 or newer and nothing else:

```shell
java -jar neorepl.jar eval '(+ 1 2)'
```

[Homebrew](https://brew.sh) installs that jar as a `neorepl` command, with
its own OpenJDK, from [nREPL's tap](https://github.com/nrepl/homebrew-tap):

```shell
brew install nrepl/tap/neorepl
```

The jar is compiled, so it starts in about a third of a second. The tool
and the alias take about a second to start on the JVM, against a fraction
of that on babashka, which a coding agent running one command after another
notices.

## As a dependency

neorepl is on [Clojars](https://clojars.org/org.nrepl/neorepl) as
`org.nrepl/neorepl`, from 0.7.0 on, for what can't take it from git, like a
Leiningen project:

```clojure
[org.nrepl/neorepl "0.7.0"]
```

With it among a project's dependencies, `lein run -m neorepl.main` runs the
command line, as in `lein run -m neorepl.main eval '(+ 1 2)'`. Without
changing the project, this does the same:

```shell
lein update-in :dependencies conj '[org.nrepl/neorepl "0.7.0"]' -- run -m neorepl.main --version
```
