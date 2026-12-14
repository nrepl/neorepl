---
title: Inspecting and debugging
weight: 50
description: The inspector, stack traces, tracing, the debugger and the profiler.
---

## The inspector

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

{{< cast "inspector" >}}

## Stack traces

`,stacktrace` shows the last error full-screen the same way: Enter on a frame
opens its source in your `$EDITOR` at that line, coming back to the view
after, and `a` brings back the frames `,pst` leaves out, the ones of the
REPL's own machinery and the repeats of the same function. In ClojureScript
the frames come from the JavaScript stack, with ClojureScript's names for the
functions and the source's lines, which for piggieback neorepl reads from
the source maps next to the compiled files. With cider-nrepl,
`i` inspects the cause the frame's in and `d` its ex-data, and `q` brings you
back. After a `,test` with errors it shows those, each under the test it's
from, until an evaluation fails.

{{< cast "errors" >}}

## Tracing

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

{{< cast "trace" >}}

## The debugger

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

{{< cast "debugger" >}}

## The profiler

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
