#!/usr/bin/env bash
# Records the tapes here into ../static/casts, against a server jack-in
# starts in a copy of the demo project, with this checkout's neorepl:
#
#   site/casts/record-all.sh            every tape
#   site/casts/record-all.sh docs cli   just these
#
# theme-NAME, for each of neorepl's themes, is theme.tape with that theme,
# on the background it was made for.
#
# neorepl runs on babashka 1.13.227 or newer: $BB, or the bb on the PATH.
# The server needs the Clojure CLI. The recordings get a home of their own,
# so neither your config nor your history shows up in them.
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
out="$repo/site/static/casts"
bb=${BB:-$(command -v bb || true)}
[ -n "$bb" ] || { echo "neorepl needs babashka 1.13.227 or newer, on the PATH or in \$BB" >&2; exit 1; }

# Outside the repo, so a failed recording, which record.py leaves next to
# where the cast would go, doesn't end up on the site.
work=/tmp/neorepl-casts
demo="$work/coffee"
rm -rf "$work"
mkdir -p "$work/bin" "$work/home" "$demo"

cat > "$work/bin/neorepl" <<EOF
#!/bin/sh
exec "$bb" -cp "$repo/src" -m neorepl.main "\$@"
EOF
chmod +x "$work/bin/neorepl"
export PATH="$work/bin:$PATH"

restore() {
  rm -rf "$demo/src" "$demo/test"
  cp -R "$here/demo/." "$demo"
}

restore
cd "$demo"

# The server gets your environment, for the Clojure CLI's caches, and stops
# with the script, however it ends.
server=
trap '[ -n "$server" ] && kill "$server" 2> /dev/null; wait' EXIT
neorepl server > "$work/server.log" 2>&1 &
server=$!
until [ -s .nrepl-port ]; do
  kill -0 "$server" 2> /dev/null || { cat "$work/server.log"; exit 1; }
  sleep 0.5
done

# cider-nrepl loads the clojure.test extensions that report what an =
# expected and got with its test middleware, on the first test op, so a test
# namespace loaded before that reports the forms instead (cider-nrepl#1079).
# One test run goes first, so the namespaces the tapes reload report the
# values.
neorepl test demo.core-test > /dev/null || true

# The terminal each theme was made for, in a cast's header, where the
# player takes its colors from: the background, the text's color, and the
# sixteen colors the theme leaves to the terminal.
theme_terminal() {
  case "$1" in
    catppuccin-mocha) echo '#1e1e2e #cdd6f4 #45475a:#f38ba8:#a6e3a1:#f9e2af:#89b4fa:#f5c2e7:#94e2d5:#bac2de:#585b70:#f38ba8:#a6e3a1:#f9e2af:#89b4fa:#f5c2e7:#94e2d5:#a6adc8' ;;
    tokyo-night) echo '#1a1b26 #c0caf5 #15161e:#f7768e:#9ece6a:#e0af68:#7aa2f7:#bb9af7:#7dcfff:#a9b1d6:#414868:#f7768e:#9ece6a:#e0af68:#7aa2f7:#bb9af7:#7dcfff:#c0caf5' ;;
    dracula) echo '#282a36 #f8f8f2 #21222c:#ff5555:#50fa7b:#f1fa8c:#bd93f9:#ff79c6:#8be9fd:#f8f8f2:#6272a4:#ff6e6e:#69ff94:#ffffa5:#d6acff:#ff92df:#a4ffff:#ffffff' ;;
    solarized-dark) echo '#002b36 #839496 #073642:#dc322f:#859900:#b58900:#268bd2:#d33682:#2aa198:#eee8d5:#002b36:#cb4b16:#586e75:#657b83:#839496:#6c71c4:#93a1a1:#fdf6e3' ;;
    solarized-light) echo '#fdf6e3 #657b83 #073642:#dc322f:#859900:#b58900:#268bd2:#d33682:#2aa198:#eee8d5:#002b36:#cb4b16:#586e75:#657b83:#839496:#6c71c4:#93a1a1:#fdf6e3' ;;
    gruvbox) echo '#282828 #ebdbb2 #282828:#cc241d:#98971a:#d79921:#458588:#b16286:#689d6a:#a89984:#928374:#fb4934:#b8bb26:#fabd2f:#83a598:#d3869b:#8ec07c:#ebdbb2' ;;
    nord) echo '#2e3440 #d8dee9 #3b4252:#bf616a:#a3be8c:#ebcb8b:#81a1c1:#b48ead:#88c0d0:#e5e9f0:#4c566a:#bf616a:#a3be8c:#ebcb8b:#81a1c1:#b48ead:#8fbcbb:#eceff4' ;;
    *) echo "There's no terminal for the theme $1 in record-all.sh" >&2; return 1 ;;
  esac
}

tapes=("$@")
if [ ${#tapes[@]} -eq 0 ]; then
  # The order the site shows them in, with cli last, where the test still
  # fails.
  tapes=(overview docs inspector errors hints debugger trace tests reload
         theme-catppuccin-mocha theme-dracula theme-gruvbox theme-nord
         theme-solarized-dark theme-solarized-light theme-tokyo-night cli)
fi

for name in "${tapes[@]}"; do
  echo "Recording $name"
  restore
  # What the last tape changed goes back to how the project has it, and
  # nothing's profiled. unprofile fails when nothing is.
  neorepl reload > /dev/null
  neorepl unprofile demo.core > /dev/null 2>&1 || true
  neorepl profile --clear > /dev/null
  # A theme's tape is theme.tape, with the theme in the config file, every
  # kind of symbol colored, and a terminal that says it has all the colors,
  # which JLine goes by.
  tape=$name
  colorterm=
  height=24
  config="$work/home/.config/neorepl/config.edn"
  rm -f "$config"
  case "$name" in
    theme-*)
      tape=theme
      colorterm=truecolor
      height=20
      terminal=$(theme_terminal "${name#theme-}")
      mkdir -p "$(dirname "$config")"
      echo "{:theme \"${name#theme-}\" :semantic-kinds [:macro :function :var :class]}" > "$config"
      neorepl eval "(ns-unmap 'user 'brew)" > /dev/null
      ;;
  esac
  env -i \
    PATH="$work/bin:/usr/bin:/bin" \
    HOME="$work/home" \
    XDG_CONFIG_HOME="$work/home/.config" \
    XDG_STATE_HOME="$work/home/.local/state" \
    XDG_DATA_HOME="$work/home/.local/share" \
    XDG_CACHE_HOME="$work/home/.cache" \
    INPUTRC=/dev/null \
    HISTFILE=/dev/null \
    LANG=en_US.UTF-8 \
    COLORTERM="$colorterm" \
    CAST_HEIGHT="$height" \
    PS1='$ ' \
    BASH_SILENCE_DEPRECATION_WARNING=1 \
    python3 -I "$here/record.py" "$here/$tape.tape" "$work/$name.cast"
  if [ "$tape" = theme ]; then
    python3 -I - "$work/$name.cast" $terminal <<'PY'
import json, sys
cast, bg, fg, palette = sys.argv[1:]
lines = open(cast).read().split("\n", 1)
header = dict(json.loads(lines[0]), theme={"fg": fg, "bg": bg, "palette": palette})
open(cast, "w").write(json.dumps(header) + "\n" + lines[1])
PY
  fi
  cp "$work/$name.cast" "$out/$name.cast"
done

# The README's screencast is the overview as a GIF, which GitHub shows, in
# the colors the site gives the recordings (main.css). It takes agg.
case " ${tapes[*]} " in
  *" overview "*)
    if command -v agg > /dev/null; then
      agg --theme 0b1016,d8dfe7,1e2934,ff8f8f,6be6a6,e9c47f,3cb2ff,f2a66b,84c9ff,d8dfe7,74828f,ffb3b3,96fd9a,f5d9a3,6cc6ff,f7bf8f,b3dcff,eef2f6 \
        --font-size 16 --rows 20 --last-frame-duration 4 \
        "$out/overview.cast" "$repo/doc/images/overview.gif" > /dev/null
    else
      echo "There's no agg on the PATH, so doc/images/overview.gif stays as it was" >&2
    fi
    ;;
esac
