#!/usr/bin/env bash
# Run a jolt-libretro task. The buildbot core links libstdc++.so.6, which the
# nix-linked jolt does not have on its default search path; point ld.so at the
# nix gcc runtime that matches this host's glibc.
set -euo pipefail
cd "$(dirname "$0")"
export JOLT_LIBRETRO_HOME="$(pwd)"

GCC_LIB=$(find /nix/store -maxdepth 3 -name 'libstdc++.so.6' -path '*gcc*-lib*' 2>/dev/null | head -1 | xargs -r dirname)
export LD_LIBRARY_PATH="${GCC_LIB:+$GCC_LIB:}${LD_LIBRARY_PATH:-}"

JOLT_BIN="$(command -v jolt 2>/dev/null || true)"
[ -n "$JOLT_BIN" ] || JOLT_BIN="$HOME/.local/bin/jolt"
if [ ! -x "$JOLT_BIN" ]; then
  echo "jolt not found on PATH or at ~/.local/bin/jolt. Install it once with:" >&2
  echo "  curl -sL https://raw.githubusercontent.com/jolt-lang/jolt/main/install | bash" >&2
  exit 1
fi

# jolt's static terminfo knows only the classic terminal names; modern TERM
# values (xterm-256color, alacritty, kitty, *-256color) make term-open? answer
# false and the TUI report "no terminal". The TUI emits raw truecolor ANSI and
# needs only cursor motion, so xterm is a safe stand-in for it.
task="${1:-}"

# No arguments: just play the bundled Super Tilt Bro. ROM in the terminal.
if [ $# -eq 0 ]; then
  task=play-tui
  ROM=roms/super-tilt-bro.nes
  [ -s "$ROM" ] || ROM='roms/tilt_no_network_unrom_(E).nes'
  set -- play-tui -- "$ROM"
fi

case "$task" in
  play-tui) export TERM=xterm ;;
esac

exec "$JOLT_BIN" "$@"
