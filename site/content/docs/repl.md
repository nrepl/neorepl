---
title: The REPL
weight: 20
description: The keys, the commands, what errors show, the line editor and the settings.
---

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

{{< cast "overview" >}}

## Keys

TAB completes, and the arglists of the function you're calling show up under
the input, with the parameter the argument at the cursor goes into in bold,
and a macro's, like `defn`'s, matched by their shape. Commands work the same
way: TAB completes their names, and the settings and features `,set` and
`,highlight` take, and while you type one you see its argument and what it
does under the input.

C-x C-d shows the documentation of what's at the cursor, C-x C-s its source
and C-x C-a the vars whose names have it in them. C-x C-e opens what you've
typed in your `$EDITOR`, as it does in bash, and brings back what you save,
and C-x Enter evaluates only the form at the cursor, or the one right before
it, then brings back what you'd typed. [Enter](#enter-and-new-lines) goes on
to a new line in a form that isn't finished, and M-Enter does anywhere.
After an evaluation, the prompt shows at its right whether it worked, `✓` or `✗`, and how long it took, until you
press Enter.

`,keys` lists all the keys here with what they do, as they're bound right
now, so it shows the keys your inputrc added too. After them come the line
editor's own that are worth knowing, like the ones that search the history,
undo and yank.

### Editing by form

You can move around by form, the way Emacs does it, and a good part of
paredit is there too: the edits that move delimiters around without
unbalancing them. Each is a widget, so your inputrc can bind it to another
key as well. The keys neorepl binds itself stay its own, though: it binds
them after the inputrc is read.

| Emacs | vi | Widget | |
|---|---|---|---|
| C-M-f | `)` | `neorepl-forward-sexp` | Forward over a form, or out of the one you're in when there's nothing left to go over |
| C-M-b | `(` | `neorepl-backward-sexp` | Backward, the same way |
| C-M-u | `\u` | `neorepl-backward-up-list` | Up to the start of the form the cursor is in |
| C-M-d | `\d` | `neorepl-down-list` | Down into the next form |
| C-M-k | `\k` | `neorepl-kill-sexp` | Kill the form after the cursor (C-y brings it back) |
| `C-x )` | `>)` | `neorepl-slurp-forward` | Slurp the form after the list into it |
| `C-x }` | `<)` | `neorepl-barf-forward` | Barf the list's last form out |
| `C-x (` | `<(` | `neorepl-slurp-backward` | Slurp the form before the list into it |
| `C-x {` | `>(` | `neorepl-barf-backward` | Barf the list's first form out |
| M-s | `\s` | `neorepl-splice-sexp` | Splice the list, taking its delimiters away |
| M-r | `\r` | `neorepl-raise-sexp` | Raise the form at the cursor in place of the list it's in |
| M-( | `\w` | `neorepl-wrap-round` | Wrap the form at the cursor in parentheses |
| M-S | `\S` | `neorepl-split-sexp` | Split the list at the cursor |
| M-J | `\J` | `neorepl-join-sexps` | Join the two lists the cursor's between |
| C-M-t | `\t` | `neorepl-transpose-sexps` | Swap the forms before and after the cursor |
| M-; | `\c` | `neorepl-toggle-discard` | Put `#_` in front of the form at the cursor, or take it away |

Most terminals send C-M-f as Escape followed by C-f, so that works too.
Paredit has slurp and barf on C-) and C-}, which a terminal can't send, so
here they go after C-x. The vi keys are for command mode, with
`set editing-mode vi` in your inputrc: `>)` and friends are vim-sexp's, and
the rest go after a backslash. Insert mode has none of them, as most start
with the Escape that leaves it.

### Pairs that close themselves

Typing `(`, `[`, `{` or `"` puts in what closes it too, typing the closer
steps over the one that's already there, and Backspace on an empty pair
deletes both. None of that happens inside a string or a comment, or right
before another form, where you're more likely wrapping what's there.

That's the `autopair` setting, which is on by default. `,set autopair off`
turns it off, and `{:autopair false}` in the config file keeps it off.

### Enter and new lines

Enter evaluates what you've typed once its forms are finished, and goes on
to a new line, indented for the form you're in, while they aren't. A form
that closes itself is finished as soon as it's opened, though, so with
`autopair` on what Enter does also depends on where the cursor is:

| The cursor | Enter |
|---|---|
| at the end, or with a form after it, as in `(+ 1 \|2)` | evaluates |
| in a form, with only closers after it, as in `(defn f [x]\|)` | goes on to a new line |

So you can type `(defn f [x]`, press Enter and carry on with the body, as
you would without pairs, and a line from the history that you've changed in
the middle still evaluates from where you are. To evaluate from before the
closers, type them, which steps over them, or go to the end with C-e.

M-Enter goes on to a new line wherever the cursor is, in a finished form
too, with `autopair` on or off. vi's command mode, where the cursor sits on
the last closer, always evaluates what's finished.

rebel-readline's Enter works much the same way, and Emacs has
`ielm-dynamic-return` and `geiser-repl-send-on-return-p` for it. C-j, the
key for a new line in CIDER's REPL, evaluates here: it's the line feed that
an Enter typed ahead of the prompt comes as.

## Commands

Commands start with a comma, the CIDER way: `,doc`, `,source`,
`,examples` for ClojureDocs' examples of a var, `,apropos`, `,macroexpand`, `,pst` for the last error's stack trace, `,stacktrace` to
browse it, `,reload` for what changed, with `--all` for everything and `--clear` to forget what's loaded first,
`,autoreload` to reload what changed before each evaluation, `,test`, `,inspect`, `,trace`, `,profile`, `,edit` to open a
definition in your `$EDITOR`, a copy of it for one in a jar, or with
cider-nrepl, the namespace's file without a name, `,ns` to switch namespaces,
loading the one you name if it isn't yet, or without a name, to browse them,
their vars and their docs, `,spec` to browse the specs, from one to those its
form names, `,sessions` to step into another session, like an agent's, `,highlight` for
what gets highlighted, and `,help` for the rest.

Without a terminal, say in a pipe or Emacs' `M-x shell`, it works like
`clojure.main`'s REPL instead.

## Errors and fixes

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

{{< cast "hints" >}}

## The line editor

The line editor, JLine, takes the readline settings it knows from
`~/.inputrc`, or the file `$INPUTRC` names, so `set editing-mode vi` there
gets you vi's keys, and what's for neorepl alone goes under `$if neorepl`.
Input longer than 10000 characters, like a whole pasted file, shows up
plain, with no arglists, no matching delimiter and no undo, since JLine stops
doing all that past its `features-max-buffer-size`, which the inputrc can
change:

```
$if neorepl
  set features-max-buffer-size 50000
$endif
```

## Settings

`,set` lists the REPL's settings, `,set NAME` toggles one that's on or off,
and `,set NAME VALUE` sets it:

| Setting | | Starts |
|---|---|---|
| `autopair` | Close parentheses, brackets, braces and quotes as you type | on |
| `autoreload` | Reload what changed before each evaluation | off |
| `color` | Colors | on |
| `delimiters` | How parentheses and the like look: `plain`, `dim` or `rainbow` | `plain` |
| `eldoc` | The arglists under the input, and a command's argument there | on |
| `hints` | What could fix an error, and where to see more of it | on |
| `outcome` | How the last evaluation went, at the right of the prompt | on |
| `pretty` | Values pretty printed, as wide as the terminal | on |
| `print-length` | How many items of a collection a value shows: a number, or `off` | off |
| `print-level` | How deep into collections a value goes: a number, or `off` | off |
| `quiet` | Leave out server output, taps and trace events for a while | off |
| `reload-tool` | What `,reload` reloads what changed with: `clj-reload` or `tools.namespace`, as [Reloading code]({{< relref "command-line#reloading-code" >}}) tells apart | `clj-reload` |
| `semantic` | Symbols colored by what they name | on |
| `server-output` | What the server's System/out and System/err get | on |
| `taps` | The values sent to `tap>`, above the prompt | on |
| `theme` | Whose colors they are: `terminal` or a theme's name | `terminal` |
| `tooling` | The namespaces of nREPL, cider-nrepl and its libraries in `,apropos` and `,ns`, which are left out unless they're the project's | off |

With `print-length` and `print-level` off, that's left to the session's
`*print-length*` and `*print-level*`. Pretty printing counts a map's entries
as a level, as `clojure.pprint` does, so at level 1 `{:a 1}` is `{#}`.

C-x C-h toggles eldoc, C-x C-p pretty printing and C-x C-q quiet, and every
setting that's on or off, but autoreload, has a widget the inputrc can bind a
key to, named `neorepl-toggle-` and the setting, like `"\C-xt":
neorepl-toggle-taps`.

What they start as goes in `~/.config/neorepl/config.edn`, or under
`$XDG_CONFIG_HOME` if that's set, with `:delimiters`, `:reload-tool` and
`:theme` as strings. `NO_COLOR` turns colors off whatever it says:

```clojure
{:eldoc false
 :print-length 100
 :delimiters "rainbow"
 :autoreload true}
```

nbb and Basilisp print values their own way, not pretty and without the
limits. babashka before 1.13.230 takes the limits only when it pretty
prints, and ignores the session's own `*print-length*` and `*print-level*`.

## Colors

Code gets its colors from what it's made of: strings, keywords, numbers,
comments and so on. On top of that come the highlight features, each of
which you can turn on or off. `,highlight` lists them, and `,highlight
function on` (or `off`) changes one while the REPL runs:

| Feature | What it colors | Starts |
|---|---|---|
| `breakpoint` | functions the debugger stops in | on |
| `class` | symbols that name classes | on |
| `definition` | the name after `def`, `defn` and the like | on |
| `deprecated` | deprecated vars, struck through | on |
| `docstring` | docstrings, apart from other strings | on |
| `dynamic` | `*earmuffed*` names, as vars | on |
| `escape` | escapes like `\n` in strings and regexes, what's special in a regex, and the directives of a `format` string | on |
| `function` | symbols that name functions | off |
| `interop` | Java's methods and classes, as in `.trim`, `Foo.` and `Math/PI` | on |
| `local` | the names the input binds, like parameters | off |
| `macro` | symbols that name macros | on |
| `occurrences` | where else the symbol at the cursor is in the input | off |
| `traced` | functions that are traced | on |
| `type-hint` | type hints, as classes | on |
| `unresolved` | symbols that name nothing where the REPL is | off |
| `var` | symbols that name other vars | off |

The config file has what they start as under `:highlight`, which only needs
the ones you'd like to change:

```clojure
{:highlight {:function true :var true :definition false}}
```

`class`, `function`, `macro` and `var` go by what a symbol names where the
REPL is, the way CIDER's dynamic font-locking does it, which takes asking
the server. So do `breakpoint`, `traced` and `deprecated`, which show what's
up with a var instead of its kind: underlined after `,trace` or `,break`,
and struck through when its metadata says it's deprecated. Functions and
vars start off, since together they're about a third of the symbols in most
code.

A name you bind yourself in what you're typing (e.g. a parameter called
`name`, or `type` in a `let`) is a local and stays plain, and so does a
qualified name without an alias, like `clojure.string/join`. neorepl asks
the server what the names mean after each evaluation, so something you've
just defined gets its color at the next prompt. The code `,source`,
`,examples` and `,macroexpand` print gets the same colors, where values stay data.

`unresolved` goes by the same names to show the symbols that aren't any of
them, which is a typo more often than not: `(mapp inc xs)` has `mapp` in
italic red before you press Enter. It only marks what it can tell about, so
classes, methods, anything after a namespace that isn't an alias, quoted
forms and the symbol you're still typing are left alone. It goes by what's
loaded, so in input with several forms, a name an earlier one brings in,
with a `require` or a `defprotocol`, is marked in the later ones. A macro that binds
names of its own, like `core.match`'s or a `deftest`-style DSL's, gets them
marked, which is why it starts off.

The `semantic` setting turns all of those off at once. They work on Clojure,
babashka and Basilisp. In ClojureScript and on nbb they show nothing, and
the other features work everywhere, as they only go by the code's shape.

`occurrences` is one of those: it shows where else the symbol at the cursor
is in what you've typed, bold and underlined, which helps follow a local
through a longer form.

What your code prints to stdout has a color of its own (cyan with the
terminal's colors), so it doesn't run into the values, which are
highlighted as code, or into stderr's red. `,doc` shows the name in bold
and the arglists as code.

By default neorepl uses the terminal's own sixteen colors, so it follows
whatever theme your terminal has. The `theme` setting picks other colors:
`catppuccin-mocha`, `dracula`, `gruvbox`, `nord`, `solarized-dark`,
`solarized-light` or `tokyo-night`, and `terminal` goes back to the
terminal's. [Themes]({{< relref "themes" >}}) has a recording of each. A theme's colors are its own, so they only look right on the
background they were made for. `,set theme dracula` changes it while the
REPL runs. The config file has what it starts as, and under `:colors` the
styles you'd like to change from the theme's:

```clojure
{:theme "tokyo-night"
 :colors {:string "#9ece6a"
          :special "bold magenta"
          :comment "faint italic"}}
```

Parentheses, brackets and braces are half of what Clojure code is made of,
and the `delimiters` setting says how they look. `plain`, the default, leaves
them in the terminal's color. `dim` makes them stand back from the code, and
`rainbow` gives each level of nesting a color of its own, six of them before
they start over, with a closer that closes nothing in red. You can try them
out with `,set delimiters rainbow`.

A style is a color, one of the terminal's by name (e.g. `blue` or
`bright-blue`) or any as `#rrggbb`, with `bold`, `faint`, `italic`,
`underline`, `inverse` or `strikethrough` next to it if you like. A terminal without that
many colors gets the nearest it has. Here are the styles:

| Style | What gets it |
|---|---|
| `comment`, `discard` | comments, and forms after `#_` |
| `string`, `regex`, `char`, `open-string` | strings, regexes and characters, and a string that isn't closed yet |
| `keyword` | keywords |
| `number`, `constant` | numbers, and `nil`, `true` and `false` |
| `special` | special forms, and the macros that read like them |
| `macro`, `function`, `var`, `class` | symbols, by what they name |
| `breakpoint`, `traced`, `deprecated` | symbols, by what's up with what they name |
| `unresolved` | symbols that name nothing |
| `occurrence` | the other places the symbol at the cursor is in the input |
| `definition` | the name after `def`, `defn` and the like |
| `docstring`, `escape` | docstrings, and what's special in a string or a regex: escapes, a regex's groups and quantifiers, `format`'s directives |
| `method`, `local` | Java's methods, and the names the input binds |
| `reader-macro`, `macro-char` | `#(`, `#'` and the like, and quotes, `@` and `^` |
| `delimiter`, `delimiter-dim` | parentheses, brackets and braces, and how they look when dim |
| `rainbow-1` to `rainbow-6` | delimiters in a rainbow, from the outside in |
| `command` | the REPL's commands |
| `match` | the delimiter that pairs with the one at the cursor |
| `out` | what an evaluation prints to stdout |
| `err` | errors, and what's printed to stderr |
| `doc` | docstrings, in `,doc` |
| `notice` | the REPL's own messages |
| `heading` | the headings of full-screen views, and the name in `,doc` |
| `eldoc-arg`, `eldoc-faint` | the arglists under the input |
| `success` | the check mark after an evaluation |
