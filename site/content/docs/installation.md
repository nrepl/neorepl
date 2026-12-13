---
title: Installation
weight: 10
description: Installing neorepl with bbin, as a Clojure CLI tool on the JVM, or as a jar.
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

From 0.8.0 on, each [release](https://github.com/nrepl/neorepl/releases)
also has `neorepl.jar`, with everything neorepl needs in it, for a machine
that has Java 17 or newer and nothing else:

```shell
java -jar neorepl.jar eval '(+ 1 2)'
```

It's compiled, so it starts in about a third of a second. The other two
take about a second to start on the JVM, against a fraction
of that on babashka, which a coding agent running one command after another
notices.
