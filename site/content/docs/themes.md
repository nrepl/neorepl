---
title: Themes
weight: 25
description: The themes neorepl comes with, each in a recording on the background it was made for.
---

By default neorepl uses the terminal's own sixteen colors, so it looks like
the rest of your terminal. The `theme` setting picks one of the themes below
instead. `,set theme dracula` changes it while the REPL runs, and the config
file (`~/.config/neorepl/config.edn`) has what it starts as:

```clojure
{:theme "dracula"}
```

A theme's colors are its own, so it only looks right on the background it
was made for (e.g. `solarized-light` on a dark terminal is hard to read).
The recordings here have the terminal each theme expects. They also color
every kind of symbol, functions and vars included, which takes
`:highlight {:function true :var true}` in the config file. [The REPL's page]({{< relref "repl#colors" >}})
has the details on that, along with the styles you can change one at a time.

## catppuccin-mocha

{{< cast "theme-catppuccin-mocha" >}}

## dracula

{{< cast "theme-dracula" >}}

## gruvbox

{{< cast "theme-gruvbox" >}}

## nord

{{< cast "theme-nord" >}}

## solarized-dark

{{< cast "theme-solarized-dark" >}}

## solarized-light

{{< cast "theme-solarized-light" >}}

## tokyo-night

{{< cast "theme-tokyo-night" >}}
