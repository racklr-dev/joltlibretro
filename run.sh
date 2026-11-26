#!/usr/bin/env bash
# Run a jolt-libretro task. The buildbot core links libstdc++.so.6, which the
# nix-linked jolt does not have on its default search path; point ld.so at the
# nix gcc runtime that matches this host's glibc.
set -euo pipefail
cd "$(dirname "$0")"

GCC_LIB=$(find /nix/store -maxdepth 3 -name 'libstdc++.so.6' -path '*gcc*-lib*' 2>/dev/null | head -1 | xargs -r dirname)
export LD_LIBRARY_PATH="${GCC_LIB:+$GCC_LIB:}${LD_LIBRARY_PATH:-}"

# jolt's static terminfo knows only the classic terminal names; modern TERM
# values (xterm-256color, alacritty, kitty, *-256color) make term-open? answer
# false and the TUI report "no terminal". The TUI emits raw truecolor ANSI and
# needs only cursor motion, so xterm is a safe stand-in for it.
case "${1:-}" in
  play-tui) export TERM=xterm ;;
esac

exec ~/.local/bin/jolt "$@"
